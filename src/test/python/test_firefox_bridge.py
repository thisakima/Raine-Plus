"""Проверки чистых мест firefox_bridge: звук браузера и запуск префов.

Браузер здесь не поднимается — тесты не должны открывать окно. Проверяется
то, что ломалось на живых запусках и чинилось потом: тип значений в префах
(их применяет camoufox.cfg через setStringPref и падает на числах) и
разбор громкости из окружения.
"""
import importlib
import os
import pathlib
import signal
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, Mock, call, patch

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))

try:
    import camoufox  # noqa: F401
    # Именно sync_api: мост импортирует playwright.sync_api, а он тянет
    # скомпилированный greenlet. Голый import playwright проходит и при
    # сломанном greenlet, после чего каждый тест падал в setUp вместо skip.
    from playwright.sync_api import sync_playwright  # noqa: F401
    HAVE_BROWSER = True
except (ImportError, OSError):
    HAVE_BROWSER = False


@unittest.skipUnless(HAVE_BROWSER, "нет camoufox/playwright — мост не импортируется")
class PrefsTests(unittest.TestCase):
    def setUp(self):
        # Импорт тянет за собой pactl (ensure_audio_sink): в тестах он не
        # нужен, а на машине без PipeWire ещё и печатал бы ошибку
        with patch.dict(os.environ, {"FF_BRIDGE_AUDIO_SINK": ""}, clear=False):
            self.bridge = importlib.import_module("firefox_bridge")

    def test_download_uses_context_event_and_preserves_existing_file(self):
        from playwright.sync_api import BrowserContext
        target = Mock()
        target.context = MagicMock(spec=BrowserContext)
        download = Mock(suggested_filename="test.txt")
        target.context.expect_event.return_value.__enter__.return_value.value = download
        with tempfile.TemporaryDirectory() as dest, patch.object(self.bridge, "page", return_value=target):
            original = pathlib.Path(dest, "test.txt")
            original.write_text("first")
            result = self.bridge.cmd_download({"selector": "#file", "dir": dest})
            target.context.expect_event.assert_called_once_with("download", timeout=20000)
            self.assertEqual("test-2.txt", result["filename"])
            download.save_as.assert_called_once_with(str(original.with_name("test-2.txt")))
            self.assertEqual("first", original.read_text())
            with self.assertRaises(ValueError):
                self.bridge.cmd_download({"selector": "#file", "dir": dest, "timeout": 0})

    def test_closed_tab_falls_back_to_real_page_before_blank(self):
        blank, live, closed = Mock(url="about:blank"), Mock(url="https://example.org"), Mock()
        blank.is_closed.return_value = live.is_closed.return_value = False
        closed.is_closed.return_value = True
        with patch.object(self.bridge, "context", Mock(pages=[blank, live])), \
                patch.object(self.bridge, "current_page", closed):
            self.assertIs(live, self.bridge.page_raw())

    def test_long_text_and_punctuation_reach_the_field_unchanged(self):
        target = Mock()
        el = target.locator.return_value.first
        text = "написано — «сегодня».\n" + "а" * 100
        request = {"selector": "#message", "text": text}
        with patch.object(self.bridge, "page", return_value=target):
            self.assertTrue(self.bridge.cmd_type(request)["ok"])
            target.keyboard.type.assert_called_once()
            self.assertEqual(text, target.keyboard.type.call_args.args[0])
            self.assertTrue(self.bridge.cmd_fill(request)["ok"])
            el.fill.assert_called_once_with(text, timeout=10000)
            el.evaluate.assert_not_called()

    def test_prefs_are_strings_only(self):
        """camoufox.cfg применяет префы через setStringPref.

        Число или булево там роняет старт браузера с NS_ERROR_UNEXPECTED —
        окно не открывается вовсе. Это уже случалось, поэтому значения
        проверяются на тип, а не на смысл.
        """
        for key, value in self.bridge.QUIET_PREFS.items():
            self.assertIsInstance(value, str, f"{key} должен быть строкой")

    def test_volume_is_a_string_number(self):
        value = self.bridge.QUIET_PREFS["media.volume_scale"]
        self.assertGreaterEqual(float(value), 0.0)
        self.assertLessEqual(float(value), 1.0)


@unittest.skipUnless(HAVE_BROWSER, "нет camoufox/playwright — мост не импортируется")
class VolumeTests(unittest.TestCase):
    def setUp(self):
        with patch.dict(os.environ, {"FF_BRIDGE_AUDIO_SINK": ""}, clear=False):
            self.bridge = importlib.import_module("firefox_bridge")

    def test_default_is_silent(self):
        with patch.dict(os.environ, {}, clear=False):
            os.environ.pop("FF_BRIDGE_VOLUME", None)
            self.assertEqual(self.bridge._volume_scale(), 0.0)

    def test_clamped_to_one(self):
        with patch.dict(os.environ, {"FF_BRIDGE_VOLUME": "3.5"}, clear=False):
            self.assertEqual(self.bridge._volume_scale(), 1.0)

    def test_negative_is_zero(self):
        with patch.dict(os.environ, {"FF_BRIDGE_VOLUME": "-2"}, clear=False):
            self.assertEqual(self.bridge._volume_scale(), 0.0)

    def test_garbage_falls_back_to_silent(self):
        with patch.dict(os.environ, {"FF_BRIDGE_VOLUME": "громко"}, clear=False):
            self.assertEqual(self.bridge._volume_scale(), 0.0)

    def test_bridge_port_rejects_out_of_range_and_garbage(self):
        with patch.dict(os.environ, {"FF_BRIDGE_PORT": "70000"}, clear=False):
            self.assertEqual(self.bridge._port_env("FF_BRIDGE_PORT", 19879), 19879)
        with patch.dict(os.environ, {"FF_BRIDGE_PORT": "abc"}, clear=False):
            self.assertEqual(self.bridge._port_env("FF_BRIDGE_PORT", 19879), 19879)
        with patch.dict(os.environ, {"FF_BRIDGE_PORT": "19999"}, clear=False):
            self.assertEqual(self.bridge._port_env("FF_BRIDGE_PORT", 19879), 19999)


@unittest.skipUnless(HAVE_BROWSER, "нет camoufox/playwright — мост не импортируется")
class SchemeTests(unittest.TestCase):
    def setUp(self):
        with patch.dict(os.environ, {"FF_BRIDGE_AUDIO_SINK": ""}, clear=False):
            self.bridge = importlib.import_module("firefox_bridge")

    def test_plain_host_gets_https(self):
        self.assertEqual(self.bridge._with_scheme("vk.com"), "https://vk.com")

    def test_existing_scheme_is_kept(self):
        self.assertEqual(self.bridge._with_scheme("http://127.0.0.1:8099"),
                         "http://127.0.0.1:8099")

    def test_about_pages_are_kept(self):
        self.assertEqual(self.bridge._with_scheme("about:blank"), "about:blank")

    def test_nested_and_relative_schemes(self):
        # file:/view-source:/javascript: — не навигация браузера, а чтение
        # локальных файлов/исполнение скрипта: канал должен их отвергать
        with self.assertRaises(ValueError):
            self.bridge._with_scheme("view-source:about:blank")
        with self.assertRaises(ValueError):
            self.bridge._with_scheme("file:///etc/passwd")
        self.assertEqual(self.bridge._with_scheme(" //example.org "), "https://example.org")

    def test_control_characters_do_not_bypass_forbidden_schemes(self):
        # URL-парсер вырезает табы/переводы строк и обрезает C0-символы по
        # краям: сырой regex видел «file\n:///...», а браузер — настоящий file:.
        for url in ("file\n:///etc/passwd", "file\t:///etc/passwd",
                    "\x00file:///etc/passwd", "java\tscript:alert(1)",
                    "view-source\n:http://example.org", "JAVA\nSCRIPT:alert(1)"):
            with self.assertRaises(ValueError, msg=url):
                self.bridge._with_scheme(url)

    def test_plain_words_become_a_search(self):
        self.assertIn("google.com/search?q=", self.bridge._with_scheme("погода в москве"))


@unittest.skipUnless(HAVE_BROWSER, "нет camoufox/playwright")
class BridgeTests(unittest.TestCase):
    def setUp(self):
        self.bridge = importlib.import_module("firefox_bridge")

    def test_bookmark_save_preserves_the_link_and_an_unrelated_tmp_file(self):
        with tempfile.TemporaryDirectory() as temp:
            path = pathlib.Path(temp) / "bookmarks.txt"
            actual = path.with_name("real.txt")
            path.symlink_to(actual)
            other = path.with_name("bookmarks.txt.tmp")
            other.write_text("unrelated", encoding="utf-8")
            with patch.object(self.bridge, "BOOKMARKS_FILE", path):
                self.bridge.save_bookmarks([("title", "https://example.org")])
                self.assertTrue(path.is_symlink())
                self.assertEqual("title\thttps://example.org\n", actual.read_text())
                self.assertEqual("unrelated", other.read_text())
                with patch.object(self.bridge.os, "replace", side_effect=OSError("read only")):
                    with self.assertRaises(OSError):
                        self.bridge.save_bookmarks([])
                self.assertEqual([("title", "https://example.org")], self.bridge.load_bookmarks())
                self.assertEqual([], list(path.parent.glob(".bookmarks-*")))

    def test_expired_gesture_releases_button_and_reports_only_completed_points(self):
        for action in (self.bridge.cmd_drag, self.bridge.cmd_draw):
            page = Mock()
            state = {"known": False}
            with patch.object(self.bridge, "page", return_value=page), \
                    patch.object(self.bridge, "_mouse_state", state), \
                    patch.object(self.bridge.time, "sleep"), \
                    patch.object(self.bridge, "GESTURE_BUDGET_SECONDS", 1), \
                    patch.object(self.bridge.time, "monotonic", side_effect=[0, 0.1, 1.5]):
                result = action({"points": [{"x": 1, "y": 2}, {"x": 1000, "y": 700}]})
                self.assertIn("error", result)
                self.assertEqual(1, result["points"])
                page.mouse.up.assert_called_once()
                self.assertEqual(page.mouse.move.call_args.args, (state["x"], state["y"]))
                self.assertNotEqual(1000, state["x"])

    def test_excess_points_are_not_silently_discarded(self):
        page = Mock()
        with patch.object(self.bridge, "page", return_value=page):
            with self.assertRaises(ValueError):
                self.bridge.cmd_draw({"points": [{"x": 1, "y": 2}] * 401})
            page.mouse.down.assert_not_called()

    def test_close_switches_focus_and_forgets_the_old_scrolling_position(self):
        a, b, c = Mock(), Mock(), Mock()
        for tab in (a, b, c):
            tab.is_closed.return_value = False
        b.close.side_effect = lambda: setattr(b.is_closed, "return_value", True)
        with patch.object(self.bridge, "context", Mock(pages=[a, b, c])), \
                patch.object(self.bridge, "current_page", b), \
                patch.object(self.bridge, "_mouse_state", {"known": True, "x": 10, "y": 11}):
            self.assertTrue(self.bridge.cmd_close({})["ok"])
            self.assertIs(c, self.bridge.current_page)
            c.bring_to_front.assert_called_once()
            self.assertIsNone(self.bridge._current_mouse())

    def test_bookmark_titles_and_unreadable_file(self):
        with tempfile.TemporaryDirectory() as temp:
            path = pathlib.Path(temp) / "bookmarks.txt"
            with patch.object(self.bridge, "BOOKMARKS_FILE", path):
                self.bridge.save_bookmarks([("#1\u2028page", "https://a"), ("", "https://b")])
                self.assertEqual([("#1 page", "https://a"), ("", "https://b")], self.bridge.load_bookmarks())
                path.write_bytes(b"\xff")
                with self.assertRaises(UnicodeDecodeError):
                    self.bridge.cmd_bookmark({"url": "https://c", "title": "C"})
                self.assertEqual(b"\xff", path.read_bytes())

    def test_line_limit_applies_per_request(self):
        with patch.object(self.bridge, "MAX_LINE", 4), patch.object(self.bridge, "process_line") as process:
            self.assertEqual((True, b"z"), self.bridge.process_buffer(None, b"abcd\nxy\nz"))
            self.assertEqual([call(None, "abcd"), call(None, "xy")], process.call_args_list)
            self.assertFalse(self.bridge.process_buffer(None, b"abcde")[0])
            self.assertFalse(self.bridge.process_buffer(None, b"abcde\n")[0])
            self.assertEqual(2, process.call_count)

    def test_occupied_port_leaves_the_running_browser_alone(self):
        with patch.object(signal, 'signal'), patch.object(self.bridge.socket, 'socket') as create, \
                patch.object(self.bridge, 'sync_playwright') as playwright:
            server = create.return_value.__enter__.return_value
            server.bind.side_effect = OSError('port already in use')
            with self.assertRaises(SystemExit) as stopped:
                self.bridge.main()
            self.assertEqual(1, stopped.exception.code)
            playwright.assert_not_called()

    def test_send_handles_temporary_backpressure_and_disconnect(self):
        sock = Mock()
        sock.send.side_effect = [BlockingIOError(), 1, 2]
        with patch.object(self.bridge.select, "select", return_value=([], [sock], [])):
            self.bridge.send_json(sock, {})
            self.assertEqual(b"}\n", bytes(sock.send.call_args.args[0]))
            sock.send.side_effect = [0]
            with self.assertRaises(ConnectionError):
                self.bridge.send_json(sock, {})

    def test_fractional_or_boolean_tab_index_is_not_a_valid_selection(self):
        page = Mock()
        page.is_closed.return_value = False
        with patch.object(self.bridge, "context", Mock(pages=[page, page])), \
                patch.object(self.bridge, "current_page", page):
            for fn in (self.bridge.cmd_tab_close, self.bridge.cmd_tab_switch):
                for invalid in (0.5, True, False, None):
                    with self.assertRaises(ValueError):
                        fn({"index": invalid})
        page.close.assert_not_called()
        page.bring_to_front.assert_not_called()

    def test_incomplete_download_does_not_leave_a_file_or_occupy_the_name(self):
        page = MagicMock()
        download = page.context.expect_event.return_value.__enter__.return_value.value
        download.suggested_filename = "recording.ogg"
        def fail(target):
            pathlib.Path(target).write_bytes(b"partial")
            raise OSError("interrupted")
        download.save_as.side_effect = fail
        with tempfile.TemporaryDirectory() as dest, patch.object(self.bridge, "page", return_value=page):
            with self.assertRaises(OSError):
                self.bridge.cmd_download({"selector": "#save", "dir": dest})
            self.assertEqual([], list(pathlib.Path(dest).iterdir()))
            download.delete.assert_called_once()

    def test_disconnected_client_gets_no_second_json_reply(self):
        with patch.object(self.bridge, "send_json", side_effect=OSError("closed")) as send:
            self.assertFalse(self.bridge.process_line(None, '{}'))
            send.assert_called_once()

    def test_closing_middle_tab_uses_neighbour_and_keeps_background_tabs_in_place(self):
        tabs = [Mock() for _ in range(5)]
        for tab in tabs:
            tab.is_closed.return_value = False
            tab.close.side_effect = lambda tab=tab: setattr(tab.is_closed, "return_value", True)
        with patch.object(self.bridge, "context", Mock(pages=tabs)), \
                patch.object(self.bridge, "current_page", tabs[1]):
            self.assertEqual(4, self.bridge.cmd_tab_close({})["remaining"])
            self.assertIs(tabs[2], self.bridge.current_page)
            tabs[2].bring_to_front.assert_called_once()
            self.bridge.cmd_tab_close({"index": 0})
            self.assertIs(tabs[2], self.bridge.current_page)

    def test_switch_failure_after_close_does_not_report_the_tab_as_still_open(self):
        old, next_tab = Mock(), Mock()
        old.is_closed.return_value = next_tab.is_closed.return_value = False
        old.close.side_effect = lambda: setattr(old.is_closed, "return_value", True)
        next_tab.bring_to_front.side_effect = RuntimeError("no focus")
        with patch.object(self.bridge, "context", Mock(pages=[old, next_tab])), \
                patch.object(self.bridge, "current_page", old):
            result = self.bridge.cmd_tab_close({})
            self.assertIn("error", result)
            self.assertIn("закрыта", result["error"])
            self.assertIsNone(self.bridge.current_page)

    def test_failed_switch_does_not_redirect_subsequent_actions(self):
        old, target = Mock(), Mock()
        old.is_closed.return_value = False
        target.bring_to_front.side_effect = RuntimeError("tab unavailable")
        with patch.object(self.bridge, "context", Mock(pages=[old, target])), \
                patch.object(self.bridge, "current_page", old):
            with self.assertRaises(RuntimeError):
                self.bridge.cmd_tab_switch({"index": 1})
            self.assertIs(old, self.bridge.current_page)

    def test_missing_title_cannot_undo_navigation_or_hide_other_tabs(self):
        current = Mock(url="https://example.org")
        current.is_closed.return_value = False
        current.title.side_effect = RuntimeError("navigation in progress")
        other = Mock(url="https://example.com")
        other.title.return_value = "other"
        with patch.object(self.bridge, "context", Mock(pages=[current, other])), \
                patch.object(self.bridge, "current_page", current):
            result = self.bridge.cmd_navigate({"url": current.url})
            self.assertTrue(result["ok"])
            self.assertEqual("", result["title"])
            pages = self.bridge.cmd_tabs({})["pages"]
            self.assertEqual(["", "other"], [tab["title"] for tab in pages])
            self.assertTrue(pages[0]["current"])
            current.goto.assert_called_once()

    def test_failed_navigation_closes_new_tab(self):
        context = Mock()
        tab = context.new_page.return_value
        tab.goto.side_effect = TimeoutError()
        original = Mock()
        original.is_closed.return_value = False
        with patch.object(self.bridge, "context", context), patch.object(self.bridge, "current_page", original):
            with self.assertRaises(TimeoutError):
                self.bridge.cmd_tab_open({"url": "example.com"})
            tab.close.assert_called_once()
            self.assertIs(original, self.bridge.current_page)
            original.bring_to_front.assert_called_once()


if __name__ == "__main__":
    unittest.main()
