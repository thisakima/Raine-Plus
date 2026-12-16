import asyncio
import json
import pathlib
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import AsyncMock, Mock, patch

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))

try:
    import call_bridge as bridge
    HAVE_BRIDGE = True
except (ImportError, OSError):
    # без зависимостей моста (ntgcalls/soundfile/…) в чистом CI импорт падает:
    # soundfile кидает OSError, когда нет libsndfile, а ntgcalls — когда не
    # загрузилась нативная библиотека. Раньше ловился только ImportError, и
    # такой прогон не пропускался, а падал ошибкой сборки тестов.
    HAVE_BRIDGE = False
    bridge = None


class StreamingResponse:
    status_code = 200

    def __init__(self, chunks):
        self.chunks = chunks

    def __enter__(self):
        return self

    def __exit__(self, *args):
        pass

    def iter_lines(self, decode_unicode=False):
        for chunk in self.chunks:
            data = json.dumps({'choices': [{'delta': {'content': chunk}}]}, ensure_ascii=False)
            line = f'data: {data}'.encode('utf-8')
            yield line.decode('latin-1') if decode_unicode else line
        yield b'data: [DONE]'


@unittest.skipUnless(HAVE_BRIDGE, "нет зависимостей моста (ntgcalls/soundfile/…) — только локально и в venv")
class MultiKeyTests(unittest.TestCase):
    """Несколько ключей модели: перебор при отказе по балансу или доступу."""

    def test_keys_are_split_like_java(self):
        self.assertEqual(['a', 'b', 'c'], bridge._split_llm_keys(' a , b;c\na '))
        self.assertEqual([], bridge._split_llm_keys(''))
        self.assertEqual([], bridge._split_llm_keys(' , ; '))

    def test_reads_bom_and_plain_property_delimiters(self):
        with tempfile.TemporaryDirectory() as directory:
            config = pathlib.Path(directory, "config.properties")
            config.write_text("\ufeffllm_model: foo\n! note\nllm_api_key bar=baz\nllm_model = newer\n",
                              encoding="utf-8")
            self.assertEqual({"llm_model": "newer", "llm_api_key": "bar=baz"}, bridge.load_config(config))

    def test_billing_refusal_is_about_the_key_only(self):
        self.assertTrue(bridge._billing_refusal(401, ''))
        self.assertTrue(bridge._billing_refusal(402, ''))
        self.assertTrue(bridge._billing_refusal(403, 'insufficient balance'))
        self.assertFalse(bridge._billing_refusal(403, 'moderation: prohibited content'))
        self.assertFalse(bridge._billing_refusal(400, 'bad request'))

    def test_ring_switches_and_skips_cooling_keys(self):
        ring = bridge.KeyRing(['k1', 'k2'])
        self.assertEqual([0, 1], ring.order())
        ring.mark_dead(0)
        self.assertEqual([1], ring.order(), 'остывший ключ не тревожится')
        ring.mark_ok(1)
        self.assertEqual([1], ring.order())
        self.assertEqual('k2', ring.key(1))
        # после остывания мёртвый ключ снова в игре, но рабочий идёт первым
        ring._cooling[0] = 0.0
        self.assertEqual([1, 0], ring.order())

    def test_ring_with_empty_key_is_still_one_attempt(self):
        # локальный шлюз без ключа: пустой ключ — «без авторизации»
        ring = bridge.KeyRing([])
        self.assertEqual([0], ring.order())
        self.assertEqual('', ring.key(0))

    def test_reply_switches_to_another_key_on_balance_failure(self):
        # Тот же отказ, что у основного клиента: первый ключ — 402, второй
        # отвечает. Разговор не должен оборваться из-за пустого баланса.
        session = CallBridgeTests.session(self)
        used = []

        class Reply:
            def __init__(self, status, payload=None, text=''):
                self.status_code = status
                self._payload = payload or {}
                self.text = text

            def json(self):
                return self._payload

        def post(url, headers=None, json=None, timeout=None, **kwargs):
            auth = headers["Authorization"]
            used.append(auth)
            if 'k1' in auth:
                return Reply(402, text='{"error":"insufficient balance"}')
            return Reply(200, {"choices": [{"message": {"content": "ну да"}}]})

        ring = bridge.KeyRing(['k1', 'k2'])
        with patch.object(bridge, 'LLM_KEYS', ring), \
                patch.object(bridge, 'LLM_BASE_URL', 'http://example.invalid'), \
                patch.object(session, 'refresh_prompt_if_stale'):
            session.http.post = post
            self.assertEqual('ну да', session.generate_reply('привет'))
        self.assertEqual(['Bearer k1', 'Bearer k2'], used)
        self.assertEqual([1], ring.order(), 'рабочий ключ запомнился')


@unittest.skipUnless(HAVE_BRIDGE, "нет зависимостей моста (ntgcalls/soundfile/…) — только локально и в venv")
class CallBridgeTests(unittest.TestCase):
    def session(self, group=False):
        with patch.object(bridge, 'build_system_prompt', return_value='test'):
            session = bridge.CallSession(1, 2, False, None, is_group=group)
        self.addCleanup(session.close)
        return session

    def test_queued_setup_cannot_stop_a_newer_call_to_the_same_peer(self):
        for req, uid in [({"action": "connect_call", "call_id": 1, "user_id": 2,
                           "encryption_key": ""}, 2), ({"action": "group_offer", "chat_id": -10}, -10)]:
            with self.subTest(action=req["action"]):
                session = Mock(user_id=uid, active=True)
                calls, tasks = {}, []
                with patch.object(bridge, 'active_calls', calls), patch.object(bridge, 'rtc', AsyncMock()) as rtc, \
                        patch.object(bridge, 'CallSession', return_value=session), \
                        patch.object(bridge, '_run_async', side_effect=lambda coro, _: tasks.append(coro)), \
                        patch.object(bridge.threading, 'Thread'):
                    session.system_prompt = 'test'
                    bridge._handle_line(object(), json.dumps(req), [])
                    self.assertIs(session, calls[uid])
                    calls[uid] = Mock()
                    session.active = False
                    asyncio.run(tasks.pop())
                    rtc.stop.assert_not_awaited()
                    rtc.create_p2p_call.assert_not_awaited()
                    rtc.create_call.assert_not_awaited()

    def test_replacement_during_initial_stop_prevents_new_group_setup(self):
        old = Mock(user_id=-10, active=True)
        calls, tasks = {}, []

        async def replace_call(uid):
            calls[uid] = Mock()
            old.active = False

        with patch.object(bridge, 'active_calls', calls), patch.object(bridge, 'rtc', AsyncMock()) as rtc, \
                patch.object(bridge, 'CallSession', return_value=old), \
                patch.object(bridge, '_run_async', side_effect=lambda coro, _: tasks.append(coro)):
            rtc.stop.side_effect = replace_call
            bridge._handle_line(object(), json.dumps({"action": "group_offer", "chat_id": -10}), [])
            asyncio.run(tasks.pop())
            rtc.create_call.assert_not_awaited()

    def test_discard_from_an_old_socket_leaves_replacement_call_active(self):
        session = self.session()
        old_socket, session.sock = object(), object()
        request = json.dumps({"action": "discard_call", "user_id": session.user_id})
        with patch.dict(bridge.active_calls, {session.user_id: session}), \
                patch.object(bridge, 'respond'), patch.object(bridge, '_stop_rtc') as stop_rtc:
            self.assertIs(bridge._handle_line(old_socket, request, []), False)
            self.assertIs(bridge.active_calls[session.user_id], session)
            self.assertTrue(session.active)
            stop_rtc.assert_not_called()

            self.assertIs(bridge._handle_line(session.sock, request, []), False)
            self.assertNotIn(session.user_id, bridge.active_calls)
            self.assertFalse(session.active)
            stop_rtc.assert_called_once_with(session)

    def test_quota_is_not_a_rate_limit(self):
        self.assertTrue(bridge._billing_refusal(429, 'insufficient_quota'))
        self.assertTrue(bridge._billing_refusal(403, 'недостаточно средств на балансе'))
        self.assertFalse(bridge._billing_refusal(429, 'rate limit exceeded'))

    def test_stream_error_inside_http_success_rotates_before_fallback(self):
        session = self.session()
        class FailedStream(StreamingResponse):
            def iter_lines(self):
                yield b'data: {"error":{"status":429,"code":"insufficient_quota"}}'
        reply = Mock(status_code=200)
        reply.json.return_value = {"choices": [{"message": {"content": "слушаю"}}]}
        session.http.post = Mock(side_effect=[FailedStream([]), reply])
        ring = bridge.KeyRing(["one", "two"])
        with patch.object(bridge, "LLM_KEYS", ring), patch.object(session, "speak_reply", return_value=True):
            self.assertEqual("слушаю", session.respond("привет"))
        self.assertEqual(["Bearer one", "Bearer two"],
                         [r.kwargs["headers"].get("Authorization") for r in session.http.post.call_args_list])
        self.assertEqual([1], ring.order())

    def test_non_streaming_embedded_error_and_local_no_auth(self):
        session = self.session()
        failure = Mock(status_code=200)
        failure.json.return_value = {"error": {"code": "invalid_api_key"}}
        reply = Mock(status_code=200)
        reply.json.return_value = {"choices": [{"message": {"content": "слушаю"}}]}
        session.http.post = Mock(side_effect=[failure, reply, reply])
        ring = bridge.KeyRing(["one", "two"])
        with patch.object(bridge, "LLM_KEYS", ring):
            self.assertEqual("слушаю", session.generate_reply("привет"))
            self.assertEqual([1], ring.order())
        with patch.object(bridge, "LLM_KEYS", bridge.KeyRing([])):
            self.assertEqual("слушаю", session.generate_reply("привет"))
            self.assertNotIn("Authorization", session.http.post.call_args.kwargs["headers"])

    def test_stt_success_without_text_does_not_pin_a_broken_model(self):
        session = self.session()
        error = Mock(status_code=200)
        error.json.return_value = {"error": {"message": "model unsupported"}}
        good = Mock(status_code=200)
        good.json.return_value = {"text": "у входа"}
        session.http.post = Mock(side_effect=[error, good])
        with patch.object(bridge, "_stt_working_model", None), patch.object(bridge, "HEARING_MODEL", "test"):
            self.assertEqual("у входа", session._transcribe_wav(b"test", {}))
            self.assertEqual("whisper-large-v3-turbo", bridge._stt_working_model)

    def test_interrupted_stream_does_not_speak_or_remember_an_unfinished_word(self):
        for ending in ("length", "exception", "eof", "error", "malformed"):
            with self.subTest(ending=ending):
                class Broken(StreamingResponse):
                    def iter_lines(self):
                        yield next(StreamingResponse(["Уже иду. Встре"]).iter_lines())
                        if ending == "malformed":
                            yield b'data: {"choices":['
                            yield from StreamingResponse(["чаемся"]).iter_lines()
                        if ending == "exception":
                            raise OSError("network")
                        if ending == "length":
                            yield b'data: {"choices":[{"finish_reason":"length"}]}'
                        if ending == "error":
                            yield b'data: {"error":{"status":502}}'
                session = self.session()
                session.http.post = Mock(return_value=Broken([]))
                with patch.object(session, "_enqueue_tts") as speak, patch.object(session, "generate_reply") as retry:
                    self.assertEqual("Уже иду.", session.respond("где ты"))
                    speak.assert_called_once_with("Уже иду.", session.speech_generation)
                    retry.assert_not_called()
                    self.assertEqual("Уже иду.", session.dialog_history[-1]["content"])

    def test_stream_lost_before_speech_falls_back_once(self):
        class Broken(StreamingResponse):
            def iter_lines(self):
                yield next(StreamingResponse(["оборв"]).iter_lines())
                raise OSError("network")
        session = self.session()
        session.http.post = Mock(return_value=Broken([]))
        with patch.object(session, "_enqueue_tts") as stream, patch.object(session, "generate_reply", return_value="целый ответ"), \
                patch.object(session, "speak_reply", return_value=True) as speak:
            self.assertEqual("целый ответ", session.respond("где ты"))
            stream.assert_not_called()
            speak.assert_called_once()

    def test_wrong_role_partial_and_error_are_not_replies(self):
        session = self.session()
        for bad in [{"finish_reason": "length", "message": {"content": "обрыв"}},
                    {"message": {"role": "user", "content": "чужие слова"}},
                    {"message": {"refusal": "blocked", "content": "отказ"}}]:
            failure = Mock(status_code=200)
            failure.json.return_value = {"choices": [bad]}
            good = Mock(status_code=200)
            good.json.return_value = {"choices": [{"message": {"content": "привет"}}]}
            session.http.post = Mock(side_effect=[failure, good])
            with patch.object(bridge, "LLM_KEYS", bridge.KeyRing(["one"])):
                self.assertEqual("привет", session.generate_reply("привет"))

    def test_audio_completion_uses_transcription_when_cut_off(self):
        session = self.session()
        response = Mock(status_code=200)
        response.json.return_value = {"choices": [{"finish_reason": "length", "message": {"content": "да"}}]}
        session.http.post = Mock(return_value=response)
        with patch.object(bridge, "HEARING_MODEL", "gemini"), \
                patch.object(session, "_transcribe_wav", return_value="да нет") as transcribe:
            self.assertEqual("да нет", session.transcribe(bytes(960)))
            transcribe.assert_called_once()

    def test_hearing_key_refusal_pauses_both_paths_until_cooldown_expires(self):
        for model in ("gemini", "whisper-1"):
            for status in (200, 402):
                with self.subTest(model=model, status=status):
                    session = self.session()
                    denied = Mock(status_code=status, text="payment required")
                    denied.json.return_value = {"error": {"type": "insufficient_quota"}}
                    valid = Mock(status_code=200)
                    valid.json.return_value = {"choices": [{"message": {"content": "у входа"}}], "text": "у входа"}
                    session.http.post = Mock(side_effect=[denied, valid])
                    with patch.object(bridge, "HEARING_MODEL", model), patch.object(session, "send_json") as event, \
                            patch.object(bridge, "_stt_working_model", None):
                        self.assertEqual("", session.transcribe(bytes(960)))
                        self.assertEqual("", session.transcribe(bytes(960)))
                        self.assertEqual(1, session.http.post.call_count)
                        event.assert_called_once()
                        self.assertEqual("call_hearing_failed", event.call_args.args[0]["event"])
                        session.stt_blocked_until = 0
                        self.assertEqual("у входа", session.transcribe(bytes(960)))
                        self.assertFalse(session.stt_failure_reported)

    def test_billing_error_in_choice_uses_error_type(self):
        self.assertTrue(bridge._embedded_billing_failure({"choices": [{"error": {"type": "insufficient_quota"}}]}))

    def test_empty_stream_preserves_interruption_for_fallback(self):
        session = self.session()
        session.interrupted = True
        session.current_bot_text = 'первая фраза'
        with patch.object(session.http, 'post', return_value=StreamingResponse([])) as post, \
                patch.object(session, 'generate_reply', return_value='слушаю') as fallback, \
                patch.object(session, 'speak_reply') as speak:
            self.assertEqual('слушаю', session.respond('погоди'))
            annotated = post.call_args.kwargs['json']['messages'][-1]['content']
            self.assertIn('первая фраза', annotated)
            fallback.assert_called_once_with(annotated)
            speak.assert_called_once()
            self.assertEqual('погоди', session.dialog_history[0]['content'])

    def test_non_text_delta_does_not_break_partial_reply(self):
        session = self.session()
        session.http.post = lambda *a, **kw: StreamingResponse(['один', [1], ' два'])
        with patch.object(session, '_enqueue_tts') as speak:
            self.assertEqual('один два', session.respond('скажи'))
            speak.assert_called_once_with('один два', session.speech_generation)

    def test_long_stream_never_splits_a_word_at_packet_boundary(self):
        session = self.session()
        prefix = "просто " * 31
        session.http.post = lambda *a, **kw: StreamingResponse([prefix + "встре", "чаемся у входа"])
        with patch.object(session, '_enqueue_tts') as speak:
            reply = session.respond('где')
        self.assertEqual(prefix + "встречаемся у входа", reply)
        self.assertEqual([prefix.strip(), "встречаемся у входа"],
                         [entry.args[0] for entry in speak.call_args_list])

    def test_bad_packet_does_not_drop_later_words(self):
        session = self.session()
        class BrokenPacket(StreamingResponse):
            def iter_lines(self, decode_unicode=False):
                yield next(StreamingResponse(['жди ']).iter_lines())
                yield b'data: {"choices":[{"delta":"bad packet"}]}'
                yield from StreamingResponse(['меня']).iter_lines()
        session.http.post = lambda *a, **kw: BrokenPacket([])
        with patch.object(session, '_enqueue_tts') as speak:
            self.assertEqual('жди меня', session.respond('когда'))
            speak.assert_called_once_with('жди меня', session.speech_generation)

    def test_any_call_can_pause_without_synthesis(self):
        for group in (False, True):
            with self.subTest(group=group):
                session = self.session(group=group)
                session.http.post = lambda *a, **kw: StreamingResponse(['[SIL', 'ENCE].'])
                with patch.object(session, '_enqueue_tts') as speak:
                    self.assertEqual('', session.respond('кто-то говорит'))
                    speak.assert_not_called()
                self.assertEqual([
                    {'role': 'user', 'content': 'кто-то говорит'},
                    {'role': 'assistant', 'content': '[SILENCE]'},
                ], session.dialog_history)

    def test_private_pause_is_silent_with_non_streaming_reply_too(self):
        session = self.session()
        with patch.object(session, 'generate_reply_streaming', return_value=None), \
                patch.object(session, 'generate_reply', return_value='[SILENCE]'), \
                patch.object(session, 'speak_reply') as speak:
            self.assertEqual('', session.respond('погоди секунду'))
            speak.assert_not_called()

    def test_replaced_group_socket_cannot_connect_or_close_current_session(self):
        stale = object()
        current = object()
        session = Mock(sock=current)
        calls = {-100: session}
        with patch.object(bridge, 'active_calls', calls), patch.object(bridge, 'respond') as respond, \
                patch.object(bridge, '_run_async') as schedule, patch.object(bridge, '_stop_rtc') as stop:
            connect = json.dumps({'action': 'group_connect', 'chat_id': -100})
            bridge._handle_line(stale, connect, [])
            schedule.assert_not_called()
            self.assertEqual('call_failed', respond.call_args.args[1]['event'])

            leave = json.dumps({'action': 'group_leave', 'chat_id': -100})
            self.assertIs(False, bridge._handle_line(stale, leave, []))
            self.assertIs(session, calls[-100])
            session.close.assert_not_called()

            self.assertIs(False, bridge._handle_line(current, leave, []))
            self.assertEqual({}, calls)
            session.close.assert_called_once()
            stop.assert_called_once_with(session)

    def test_recognized_speech_reaches_the_model_and_the_transcript(self):
        session = self.session()
        session.transcribe = lambda audio: 'у меня поезд в восемь'
        with patch.object(session.http, 'post', return_value=StreamingResponse(['Утра или вечера?'])) as post, \
                patch.object(session, '_enqueue_tts') as speak, \
                patch.object(session, 'send_json', return_value=True) as deliver:
            session.process_utterance(b'audio')
            self.assertEqual({'role': 'user', 'content': 'у меня поезд в восемь'},
                             post.call_args.kwargs['json']['messages'][-1])
            speak.assert_called_once_with('Утра или вечера?', session.speech_generation)
            session.send_transcript()
            transcript = deliver.call_args.args[0]
            self.assertEqual('call_transcript', transcript['event'])
            self.assertEqual([
                {'who': 'caller', 'text': 'у меня поезд в восемь'},
                {'who': 'raine', 'text': 'Утра или вечера?'},
            ], transcript['turns'])

    def test_wall_clock_change_does_not_change_call_duration_or_prompt_age(self):
        with patch.object(bridge.time, 'monotonic', return_value=100), patch.object(bridge.time, 'time', return_value=5000):
            session = self.session()
        session.turns.append({'who': 'caller', 'text': 'привет'})
        with patch.object(bridge.time, 'monotonic', return_value=720), patch.object(bridge.time, 'time', return_value=4000), \
                patch.object(bridge, 'build_system_prompt', return_value='fresh'), \
                patch.object(session, 'send_json', return_value=True) as deliver:
            session.send_transcript()
            self.assertEqual(620, deliver.call_args.args[0]['duration_seconds'])
            session.refresh_prompt_if_stale()
            self.assertEqual('fresh', session.system_prompt)

    def test_outgoing_prompt_identifies_who_initiated_call(self):
        with patch.object(bridge, '_read_prompt', return_value=''), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            outgoing = bridge.build_system_prompt('Alex', is_outgoing=True)
            incoming = bridge.build_system_prompt('Alex', is_outgoing=False)
        self.assertIn('Ты позвонила Alex', outgoing)
        self.assertIn('Тебе позвонил(а) Alex', incoming)
        self.assertNotIn('Тебе позвонил', outgoing)

    def test_outgoing_direction_survives_a_name_lookup_failure(self):
        # Telegram.nameOf может вернуть пустую строку при сбое GetUser/GetChat:
        # направление звонка — факт, и оно не должно исчезать вместе с именем
        with patch.object(bridge, '_read_prompt', return_value=''), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            outgoing = bridge.build_system_prompt('', is_outgoing=True,
                                                  caller_context='знакомы по работе')
            group = bridge.build_system_prompt('', is_outgoing=False, group_title='Чат')
        self.assertIn('Ты позвонила собеседнику', outgoing)
        self.assertIn('знакомы по работе', outgoing)
        self.assertNotIn('who_is_calling', group)

    def test_connect_call_passes_direction_into_the_session(self):
        session = Mock(user_id=2, active=True)
        session.system_prompt = 'test'
        calls = {}
        with patch.object(bridge, 'active_calls', calls), \
                patch.object(bridge, 'rtc', AsyncMock()), \
                patch.object(bridge, 'CallSession', return_value=session) as ctor, \
                patch.object(bridge, '_run_async', side_effect=lambda coro, _: coro.close()), \
                patch.object(bridge.threading, 'Thread'):
            bridge._handle_line(object(), json.dumps({
                'action': 'connect_call', 'call_id': 1, 'user_id': 2,
                'encryption_key': '', 'is_outgoing': True, 'caller_name': 'Alex',
            }), [])
        self.assertIs(True, ctor.call_args.args[2])
        self.assertEqual('Alex', ctor.call_args.kwargs['caller_name'])

    def test_prompt_refresh_keeps_direction_and_state(self):
        with patch.object(bridge, 'build_system_prompt', return_value='p') as build, \
                patch.object(bridge.time, 'monotonic', return_value=1000):
            session = bridge.CallSession(1, 2, True, None,
                                        caller_name='Alex', caller_context='ctx')
            session.mood, session.residue = 'calm', 'warm'
            session.prompt_built_at = 1000 - 601
            session.refresh_prompt_if_stale()
        self.assertEqual(('Alex', 'ctx', 'calm', 'warm', '', '', True),
                         build.call_args.args)

    def test_closed_from_previous_connection_does_not_kill_a_connecting_session(self):
        # setup_call новой сессии гасит прошлое соединение через rtc.stop(uid);
        # его CLOSED/FAILED прилетает раньше, чем у новой сессии появится
        # собственный WebRTC-объект, и не должен её закрывать
        session = Mock(user_id=2, active=True, rtc_ready=False, reaped=False,
                       failure_reported=False, call_id=1)
        with patch.dict(bridge.active_calls, {2: session}), \
                patch.object(bridge, '_send_json_bg') as send, \
                patch.object(bridge.loop, 'call_soon_threadsafe') as schedule:
            bridge.on_connection_change_callback(2, 'CLOSED')
            bridge.on_connection_change_callback(2, 'FAILED')
        self.assertFalse(session.reaped)
        schedule.assert_not_called()
        send.assert_not_called()

    def test_closed_on_a_live_session_is_still_a_hangup(self):
        session = Mock(user_id=2, active=True, rtc_ready=True, reaped=False,
                       failure_reported=False, call_id=1)
        with patch.dict(bridge.active_calls, {2: session}), \
                patch.object(bridge.loop, 'call_soon_threadsafe') as schedule:
            bridge.on_connection_change_callback(2, 'CLOSED')
        self.assertTrue(session.reaped)
        schedule.assert_called_once()

    def test_failed_on_a_live_session_is_reported_once(self):
        session = Mock(user_id=2, active=True, rtc_ready=True, reaped=False,
                       failure_reported=False, call_id=1)
        with patch.dict(bridge.active_calls, {2: session}), \
                patch.object(bridge, '_send_json_bg') as send:
            bridge.on_connection_change_callback(2, 'FAILED')
            bridge.on_connection_change_callback(2, 'FAILED')
        self.assertTrue(session.failure_reported)
        send.assert_called_once()
        self.assertEqual('call_failed', send.call_args.args[1]['event'])

    def test_call_prompt_keeps_her_rules_but_drops_the_tool_reference(self):
        prompts = {
            'system.md': ('<instructions>\nBe yourself.\n</instructions>\n'
                          '<telegram_tools_only>Plain text stays in your thoughts.</telegram_tools_only>\n'
                          '<tool_reference>\n# Tool reference\n- `#send_telegram_message` sends text.\n</tool_reference>'),
            'character_base.md': 'My name is ${CHARACTER_NAME}.',
            'character_appearance.md': 'wine-red bob',
            'messages_epilogue.md': 'lowercase, short',
        }
        with patch.object(bridge, '_read_prompt', side_effect=lambda name: prompts.get(name, '')), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            prompt = bridge.build_system_prompt()
        self.assertIn('Be yourself.', prompt)
        self.assertIn('My name is ${CHARACTER_NAME}.', prompt)
        self.assertNotIn('send_telegram_message', prompt)
        self.assertNotIn('Plain text stays in your thoughts', prompt)
        self.assertNotIn('tool_reference', prompt)
        self.assertNotIn('developers', prompt)

    def test_call_prompt_drops_epilogue_tool_call_section(self):
        # Эпилог вклеивается в звонок целиком, но раздел «Каждое сообщение —
        # только через tool-call» в голосе заставляет модель либо молчать,
        # либо произносить имя инструмента: инструментов на звонке нет.
        # Живой промпт на английском («Every message — only through a tool
        # call»), поэтому regex обязан ловить оба языка: раньше ловился
        # только русский, и английский раздел уезжал в звонок целиком.
        epilogue = (
            '# Every message — only through a tool call\n'
            'A thought goes out ONLY as a #send_telegram_message call. '
            'Ordinary text is my thoughts to myself.\n\n'
            '# How I write\nlowercase, short\n\n'
            '<telegram_text_only>quiet lowercase typing only</telegram_text_only>\n\n'
            '# Reflexes before text\nUse #sticker_list when something is funny.\n\n'
            '# How a conversation flows in time\nA pause needs no explanation.\n'
        )
        prompts = {
            'system.md': 'Be yourself.',
            'character_base.md': 'My name is ${CHARACTER_NAME}.',
            'character_appearance.md': 'wine-red bob',
            'messages_epilogue.md': epilogue,
        }
        with patch.object(bridge, '_read_prompt', side_effect=lambda name: prompts.get(name, '')), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            prompt = bridge.build_system_prompt()
        self.assertIn('lowercase, short', prompt)
        self.assertIn('A pause needs no explanation.', prompt)
        self.assertNotIn('only through a tool call', prompt)
        self.assertNotIn('send_telegram_message', prompt)
        self.assertNotIn('sticker_list', prompt)
        self.assertNotIn('quiet lowercase typing only', prompt)
        self.assertNotIn('Ordinary text is my thoughts', prompt)

    def test_call_profile_follows_configured_birthday(self):
        today = bridge.datetime.date.today()
        birth = today.replace(year=today.year - 20, day=1).isoformat()
        with tempfile.TemporaryDirectory() as directory, patch.object(bridge, 'PROMPTS_DIR', directory):
            with patch.dict(bridge.PROMPT_VARS, CHARACTER_BIRTHDAY=birth):
                profile = bridge._read_prompt('character_base.md')
                self.assertIn("I'm 20,", profile)
                self.assertIn("I was born on " + birth, profile)
            with patch.dict(bridge.PROMPT_VARS, CHARACTER_BIRTHDAY=''):
                profile = bridge._read_prompt('character_base.md')
                self.assertIn("I'm 19,", profile)
                self.assertNotIn("I was born on", profile)
            self.assertEqual('', bridge._strip_header('---\r\nheader\r\n---'))

    def test_empty_local_voice_uses_bundled_profile_without_text_only_rules(self):
        with tempfile.TemporaryDirectory() as directory:
            pathlib.Path(directory, 'messages_epilogue.md').write_text('   ', encoding='utf-8')
            with patch.object(bridge, 'PROMPTS_DIR', directory), \
                    patch.object(bridge, '_around_block', return_value=''), \
                    patch.object(bridge, '_working_memory_block', return_value=''), \
                    patch.object(bridge, '_journal_block', return_value=''):
                voice = bridge._epilogue_for_call()
                prompt = bridge.build_system_prompt()

        self.assertIn('# Как я говорю', voice)
        self.assertIn('# Что мне смешно', voice)
        self.assertIn('<conversation_voice>\n' + voice + '\n</conversation_voice>', prompt)
        self.assertNotIn('# Как пишу', voice)
        self.assertNotIn('reply_to_message_id', voice)
        self.assertNotIn('#wait', voice)
        self.assertNotIn('<telegram_tools_only>', voice)

    def test_missing_voice_files_keep_personal_speech_fallback(self):
        with patch.object(bridge, '_read_prompt', return_value=''), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            prompt = bridge.build_system_prompt(group_title='Группа')
        self.assertIn(bridge.CALL_IDENTITY, prompt)
        self.assertIn('<conversation_voice>\n' + bridge.FALLBACK_VOICE, prompt)
        self.assertIn('[SILENCE]', prompt)

    def test_streamed_reply_is_synthesized_once(self):
        session = self.session()
        session.http.post = lambda *a, **kw: StreamingResponse(['Версия 1.', '5 доступна.', ' Как дела?'])
        spoken = []
        session.synthesize = lambda text: spoken.append(text) or b'fake'
        session.enqueue_speech = lambda audio, generation: True
        self.assertEqual('Версия 1.5 доступна. Как дела?', session.respond('привет'))
        deadline = time.monotonic() + 2
        while len(spoken) < 2 and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertEqual(['Версия 1.5 доступна.', 'Как дела?'], spoken)
        self.assertEqual(2, len(session.dialog_history))

    def test_interruption_during_fallback_does_not_speak_stale_answer(self):
        session = self.session()
        started, finish = threading.Event(), threading.Event()
        session.generate_reply_streaming = lambda text, generation=None: None

        def fallback(text):
            started.set()
            finish.wait(2)
            return 'устаревший ответ'

        session.generate_reply = fallback
        with patch.object(session, 'speak_reply') as speak:
            thread = threading.Thread(target=session.respond, args=('привет',))
            thread.start()
            self.assertTrue(started.wait(2))
            session.handle_caller_interruption()
            finish.set()
            thread.join(2)
            self.assertFalse(thread.is_alive())
            speak.assert_not_called()

    def test_failed_streamed_synthesis_is_absent_from_history_and_transcript(self):
        session = self.session()
        session.transcribe = lambda audio: 'ты где'
        session.http.post = lambda *a, **kw: StreamingResponse(['на остановке'])
        session.synthesize = lambda text: None
        with patch.object(session, 'send_json', return_value=True):
            session.process_utterance(b'audio')
            session.close()
        self.assertEqual([{'who': 'caller', 'text': 'ты где'}], session.turns)
        self.assertEqual([], session.dialog_history)

    def test_stream_keeps_only_successfully_queued_sentences(self):
        session = self.session()
        session.http.post = lambda *a, **kw: StreamingResponse(['я вышла. ', 'ща буду'])
        session.synthesize = Mock(side_effect=[RuntimeError('tts down'), b'audio'])
        session.enqueue_speech = Mock(return_value=True)
        self.assertEqual('ща буду', session.respond('где ты'))
        self.assertEqual('ща буду', session.dialog_history[-1]['content'])
        session.enqueue_speech.assert_called_once()

    def test_interruption_unblocks_turn_while_synthesis_is_still_running(self):
        session = self.session()
        session.http.post = lambda *a, **kw: StreamingResponse(['уже иду'])
        started, finish = threading.Event(), threading.Event()

        def slow_tts(text):
            started.set()
            finish.wait(3)
            return b'audio'

        session.synthesize = slow_tts
        session.enqueue_speech = Mock(return_value=True)
        result = []
        thread = threading.Thread(target=lambda: result.append(session.respond('ты где')))
        thread.start()
        try:
            self.assertTrue(started.wait(1))
            session.handle_caller_interruption()
            thread.join(1)
            self.assertEqual([''], result)
            self.assertEqual([], session.dialog_history)
        finally:
            finish.set()
            thread.join(2)
        session.enqueue_speech.assert_not_called()

    def test_first_voiced_frame_survives_debounce(self):
        session = self.session()
        first = b'\x11\x40' * 480
        second = b'\x33\x40' * 480
        with patch.object(bridge, 'VAD_RMS', 350):
            session.add_audio_frame(first)
            self.assertFalse(session.caller_speaking)
            session.add_audio_frame(second)
        self.assertEqual(first + second, bytes(session.incoming_pcm))

    def test_pcm_is_not_identified_by_its_first_byte(self):
        session = self.session()
        with patch.object(bridge, 'VOICE_FORMAT', 'pcm'), patch.object(bridge, 'VOICE_PROVIDER', 'openai'):
            for start in (b'{\x00', b'[\x00', b'\xff\x02\x11\x00'):
                body = start + b'\x00\x01' * 500
                session.http_tts.post = Mock(return_value=Mock(status_code=200, content=body, headers={}))
                wav = session.synthesize('да')
                self.assertEqual(b'RIFF', wav[:4])
                self.assertTrue(wav.endswith(body))
            session.http_tts.post = Mock(return_value=Mock(status_code=200, content=b'{"error":"text"}', headers={}))
            self.assertIsNone(session.synthesize('да'))

    def test_failed_fallback_synthesis_leaves_no_spoken_reply_in_memory(self):
        session = self.session()
        session.transcribe = lambda audio: 'встречаемся у входа?'
        session.generate_reply_streaming = lambda *args: None
        session.generate_reply = lambda text: 'давай у метро'
        session.synthesize = lambda text: None

        with patch.object(session, 'send_json', return_value=True):
            session.process_utterance(b'audio')
            session.close()

        self.assertEqual([{'who': 'caller', 'text': 'встречаемся у входа?'}], session.turns)
        self.assertEqual('', session.current_bot_text)
        self.assertFalse(session.bot_is_speaking)

    def test_two_successive_interruptions_cancel_both_old_turns(self):
        session = self.session()
        session.bot_is_speaking = True
        session.current_bot_text = 'первая фраза'
        session.handle_caller_interruption()
        after_first = session.speech_generation
        session.transcribe = Mock(side_effect=lambda audio: (
            session.handle_caller_interruption() or 'вторая фраза'))
        session.respond = Mock(return_value='')
        session.process_utterance(b'audio', after_first)
        self.assertGreater(session.speech_generation, after_first)
        session.respond.assert_not_called()
        self.assertEqual([], session.turns)

    def test_interruption_also_drops_frames_waiting_in_the_event_loop(self):
        session = self.session()
        session.bot_is_speaking = True
        session.out_queue.put_nowait(b'x' * bridge.FRAME_BYTES)
        scheduled = []
        def schedule(callback, *args):
            scheduled.append((callback, args))
            session.out_stop.set()
        with patch.object(bridge.loop, "call_soon_threadsafe", side_effect=schedule):
            session._outbound_loop()
        session.out_stop.clear()
        session.handle_caller_interruption()
        with patch.object(bridge, 'rtc') as rtc:
            for callback, args in scheduled:
                callback(*args)
            self.assertEqual(1, len(scheduled))
            rtc.send_external_frame.assert_not_called()

    def test_interruption_during_prompt_refresh_is_kept_for_the_next_turn(self):
        session = self.session()
        session.bot_is_speaking = True
        session.current_bot_text = 'ещё говорю'
        session.refresh_prompt_if_stale = session.handle_caller_interruption
        self.assertEqual('', session.respond('старое'))
        self.assertIn('ещё говорю', session._user_content('новое'))

    def test_new_speech_during_transcription_cancels_old_turn(self):
        session = self.session()
        started, finish = threading.Event(), threading.Event()

        def transcribe(audio):
            started.set()
            finish.wait(2)
            return 'старая реплика'

        session.transcribe = transcribe
        with patch.object(session, 'respond') as respond:
            thread = threading.Thread(target=session.process_utterance, args=(b'audio',))
            thread.start()
            self.assertTrue(started.wait(2))
            session.handle_caller_interruption()
            finish.set()
            thread.join(2)
            self.assertFalse(thread.is_alive())
            respond.assert_not_called()


if __name__ == '__main__':
    unittest.main()
