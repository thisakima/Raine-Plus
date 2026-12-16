#!/usr/bin/env python3
"""
Real-time Telegram 1:1 Voice Call Bridge using ntgcalls (WebRTC)
Full human agency: natural interruptions (barge-in), trailing off, laughter, shouting, 
and continuous multi-turn dialogue memory.
"""

import sys
import os
import io
import collections
import json
import re
import datetime
import socket
import select
import signal
import threading
import asyncio
import uuid
import queue
import subprocess
import time
import base64
from concurrent.futures import Future, ThreadPoolExecutor
import requests
import numpy as np
import soundfile as sf
import ntgcalls

def _int_env(name, fallback):
    try:
        value = int(os.environ.get(name, "") or fallback)
        return value if 1 <= value <= 65535 else fallback
    except (TypeError, ValueError):
        return fallback


BRIDGE_PORT = _int_env("CALL_BRIDGE_PORT", 19876)

# ntgcalls отдаёт и принимает звук кусками по 10 мс при 48 кГц, моно, s16le.
# Это не настройка, а формат обмена: другой размер кадра WebRTC просто не
# проиграет, а голос получится дёрганым.
CALL_RATE = 48000
FRAME_SECONDS = 0.01
FRAME_BYTES = int(CALL_RATE * FRAME_SECONDS) * 2

# Порог «это голос, а не шум» по среднеквадратичной громкости int16.
# Тихая комната даёт десятки, речь — тысячи. Без порога любой шум в микрофоне
# считался бы речью и постоянно обрывал её на полуслове.
VAD_RMS = _int_env("CALL_VAD_RMS", 350) if "CALL_VAD_RMS" in os.environ else 350
# Камера в видеочате: статичная картинка из галереи, которую ffmpeg гонит
# кадрами yuv420p. Живой камеры у неё нет — но «показать лицо» можно.
CAMERA_WIDTH = _int_env("CALL_CAMERA_WIDTH", 640) if "CALL_CAMERA_WIDTH" in os.environ else 640
CAMERA_HEIGHT = _int_env("CALL_CAMERA_HEIGHT", 360) if "CALL_CAMERA_HEIGHT" in os.environ else 360
# yuv420p кодирует хрому блоками 2×2: при нечётной стороне ffmpeg дополняет
# кадр, и frame_size ниже не совпадает с реальным — видеопоток рассыпается.
# Заодно держим размеры в разумных пределах: 65535×65535 из env — это
# кадр на гигабайты, а не камера.
CAMERA_WIDTH = max(64, min(1920, CAMERA_WIDTH - (CAMERA_WIDTH % 2)))
CAMERA_HEIGHT = max(64, min(1080, CAMERA_HEIGHT - (CAMERA_HEIGHT % 2)))
CAMERA_FPS = _int_env("CALL_CAMERA_FPS", 15) if "CALL_CAMERA_FPS" in os.environ else 15
CAMERA_FPS = max(1, min(30, CAMERA_FPS))
GALLERY_DIR = os.environ.get("CALL_GALLERY_DIR", "")
# 0.45 с: как в config.properties.example и живом конфиге — пауза в речи ещё
# не обрывает фразу, но ответ приходит ощутимо быстрее. Раньше дефолт был
# 0.35 при документированных 0.45: без явного ключа мост отвечал заметно
# резче, чем обещала настройка.
try:
    VAD_SILENCE_SECONDS = float(os.environ.get("CALL_VAD_SILENCE", "0.45"))
    if not (0.05 <= VAD_SILENCE_SECONDS <= 5.0):
        VAD_SILENCE_SECONDS = 0.45
except Exception:
    VAD_SILENCE_SECONDS = 0.45
# Сколько ждём, пока клиент примет строку в сокет. Это НЕ пауза тишины:
# 5 с — предел, после которого отправка считается сорванной и сокет
# закрывается. Пауза перед ответом — VAD_SILENCE_SECONDS ниже.
try:
    SEND_TIMEOUT_SECONDS = float(os.environ.get("CALL_SEND_TIMEOUT", "5"))
    # мусорная строка или ноль/отрицательное значение роняли бы мост на старте
    # либо делали отправку мгновенно сорванной
    if not (0.5 <= SEND_TIMEOUT_SECONDS <= 60.0):
        SEND_TIMEOUT_SECONDS = 5.0
except (TypeError, ValueError):
    SEND_TIMEOUT_SECONDS = 5.0
PRE_ROLL_FRAMES = 40
MAX_UTTERANCE_SECONDS = 30

# Все записи в клиентский сокет — под одним локом: их делают и поток-обработчик
# запросов, и колбэки сессий, а без него строки JSON перемешаются, и Java не
# разберёт ответ.
conn_write_lock = threading.Lock()

# send_json ходит в сокет до 5 с под общим локом. Корутины и колбэки ntgcalls
# живут на общем event loop: зависший читатель на Java-стороне тормозил бы
# весь цикл — включая ритм отправки звука во всех активных звонках. Поэтому
# блокирующие отправки и close() из корутин/колбэков уходят в однопоточный
# пул: он один, значит и порядок строк в сокете сохраняется.
_send_pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="sock-send")


def _looks_like_mp3(body):
    """ID3 или валидный MPEG-заголовок — не оборачивать это в WAV как PCM."""
    if body[:3] == b"ID3":
        return True
    if len(body) < 4 or body[0] != 0xFF or body[1] & 0xE0 != 0xE0:
        return False
    version = (body[1] >> 3) & 0x03   # 1 зарезервирован, 0 = MPEG 2.5
    layer = (body[1] >> 1) & 0x03
    bitrate = (body[2] >> 4) & 0x0F
    rate = (body[2] >> 2) & 0x03
    return version != 1 and layer != 0 and bitrate not in (0, 15) and rate != 3


def _looks_like_text(body):
    if not body:
        return False
    try:
        text = body.decode("utf-8")
    except UnicodeDecodeError:
        return False
    sample = text[:2000]
    if not sample.strip():
        return False
    printable = sum(1 for ch in sample if ch.isprintable() or ch in "\n\r\t")
    return printable * 100 >= len(sample) * 98


def _pcm_as_wav(pcm, rate=24000, channels=1):
    """Сырые 16-битные отсчёты → WAV.

    При voice_format=pcm OpenAI-совместимый шлюз присылает звук без
    RIFF-заголовка, и soundfile такой поток не читает. Java-путь
    (VoiceGenerator → Sound.decode) это учитывает, а мост раньше молча
    терял голос: в трубке была тишина при рабочем синтезе в чате.
    """
    import wave
    buf = io.BytesIO()
    with wave.open(buf, "wb") as out:
        out.setnchannels(channels)
        out.setsampwidth(2)
        out.setframerate(rate)
        out.writeframes(pcm)
    return buf.getvalue()


def _send_json_bg(session, obj):
    """Fire-and-forget отправка из колбэков ntgcalls (не-async контекст)."""
    try:
        loop.call_soon_threadsafe(_send_pool.submit, session.send_json, obj)
    except RuntimeError:
        # цикл уже погашен — процесс завершается, слать некуда
        pass


def respond(conn, obj):
    """Ответ клиенту с тем же локом и таймаутом, что у сессий."""
    data = (json.dumps(obj) + "\n").encode("utf-8")
    try:
        with conn_write_lock:
            conn.settimeout(SEND_TIMEOUT_SECONDS)
            conn.sendall(data)
            conn.settimeout(None)
    except Exception as e:
        print(f"[CallBridge] socket send error: {e}", flush=True)
        try:
            conn.settimeout(None)
        except Exception:
            pass
        try:
            conn.close()
        except Exception:
            pass

# Какая модель распознавания реально работает на этом шлюзе. Настроенная
# модель часто оказывается чат-моделью, и /audio/transcriptions её отвергает.
_stt_working_model = None
_stt_lock = threading.Lock()


def _is_speechless(text):
    """True, когда «транскрипт» — описание звуков, а не слова собеседника.

    Чат-модели слуха вместо речи иногда приносят «Sound of keys jingling»
    или «no intelligible speech». Это не реплика: если такое отдать в
    диалог, она отвечает лязгу ключей и рассказывает человеку, что он
    «наливал воду», хотя он говорил. Слова в скобках, звуковые описания
    и слова-маркеры отсутствия речи — всё это не речь.
    """
    if not text:
        return True
    t = text.strip().lower()
    # пусто или только скобки-описание
    if not t or t.startswith("[") and t.endswith("]"):
        return True
    # Сравнение — только с «описательными» конструкциями целиком, а не
    # подстрокой: живая реплика «включи музыку» или «я слышу тишину» не
    # должна теряться только из-за совпадения слова
    phrase_starters = (
        "sound of", "sounds of", "[sound", "[the audio", "the audio contains",
        "no intelligible speech", "non-speech", "no speech", "only background",
        "only non-speech", "handling sounds", "no words", "[silence",
        "слышно только",
    )
    stripped = t.strip("[] ().")
    if t.startswith(phrase_starters) or stripped.startswith(phrase_starters):
        return True
    # Русские описания звука — только в явных конструкциях. Голый префикс
    # «фон» ловил живую реплику «Фонарик есть?», а «проигрывает» — вопрос
    # «Проигрывает он?»: такие слова должны быть частью описания.
    return _RU_SOUND_DESCRIPTION.match(stripped) is not None


_RU_SOUND_DESCRIPTION = re.compile(
    r"^(?:"
    r"фон\s*[:\-—]"
    r"|на фоне\s+(?:слышн|шум|музык|голос)"
    r"|фонов\w*\s+(?:шум|звук)"
    r"|проигрывает\s+(?:музык|песн|мелоди)"
    r"|играет\s+(?:музык|песн|мелоди)"
    r"|звучит\s+(?:музык|песн|мелоди)"
    r"|только\s+(?:шум|фонов)"
    r")"
)

# ntgcalls планирует работу во внутреннем пуле и не забирает исключения
# «соединения уже нет». Это не наш сбой, но asyncio печатает по этому поводу
# длинный traceback на каждый завершённый звонок. Гасим именно этот шум.
import logging
logging.getLogger("concurrent.futures").setLevel(logging.CRITICAL)
logging.getLogger("asyncio").setLevel(logging.CRITICAL)

def load_config(cfg_file=None):
    cfg = {}
    if cfg_file is None:
        cfg_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "config.properties")
    if os.path.exists(cfg_file):
        with open(cfg_file, "r", encoding="utf-8-sig") as f:
            for raw in f:
                line = raw.strip()
                if not line or line.startswith(("#", "!")):
                    continue
                entry = re.fullmatch(r"([^:=\s]+)\s*(?:[:=]\s*)?(.*)", line)
                if entry is not None:
                    key, value = entry.groups()
                    cfg[key] = value
    return cfg

props = load_config()


# Java читает настройки с префиксом RAINE_ (Settings.get), а мост раньше
# смотрел только голое имя/файл. Из-за этого RAINE_VOICE_API_KEY работал бы
# в голосовых сообщениях и не работал в звонке. Смотрим RAINE_-env → env →
# config.properties, пустое значение = умолчание (как в Java).
def _setting(name, fallback):
    # Пустая строка в env/файле значит «как по умолчанию» (как Settings.get в
    # Java): пустой RAINE_* НЕ должен блокировать значение из файла и уходить
    # в fallback молча — иначе один пустой экспорт в окружении убивал весь
    # звонок при живом ключе в конфиге.
    for value in (os.environ.get("RAINE_" + name.upper()),
                  os.environ.get(name.upper()),
                  props.get(name, "")):
        value = (value or "").strip()
        if value:
            return value
    return fallback


def _setting_allow_blank(name, fallback):
    """Ключ, где явно пустое значение в файле/env — тоже осмысленно («нет»,
    а не «как по умолчанию»): как Settings.getAllowingBlank в Java.
    Нужен фамилии и дню рождения: пустая строка там значит «не упоминается»."""
    value = os.environ.get("RAINE_" + name.upper())
    if value is not None:
        return value.strip()
    value = os.environ.get(name.upper())
    if value is not None:
        return value.strip()
    if name in props:
        return (props.get(name, "") or "").strip()
    return fallback


# Пул соединений на каждый звонок: без него каждый STT/LLM/TTS-запрос
# заново проходит TCP+TLS, а это сотни миллисекунд на каждую реплику.
# Отдельные сессии для «мозга» и для синтеза: они работают одновременно
# (модель ещё печатает, а первые фразы уже озвучиваются).
from requests.adapters import HTTPAdapter


def new_http_session():
    session = requests.Session()
    adapter = HTTPAdapter(pool_connections=4, pool_maxsize=8)
    session.mount("https://", adapter)
    session.mount("http://", adapter)
    return session


def _split_llm_keys(raw):
    """Ключи модели: несколько через запятую, как в Java Config.Llm.apiKeys."""
    keys = []
    for part in re.split(r"[,;\s]+", raw or ""):
        key = part.strip()
        if key and key not in keys:
            keys.append(key)
    return keys


def _billing_refusal(status, text):
    """Отказ ключа при 401/402, биллинговом 403 или исчерпанной квоте при 429.

    403 бывает и модерационным, и географическим — выключать ключ из-за
    отказа на конкретный запрос нельзя, поэтому ищем явный биллинг/quota.
    """
    if status in (401, 402):
        return True
    low = (text or "").lower()
    if status == 429:
        return "insufficient_quota" in low or "quota exceeded" in low
    if status == 403:
        return any(word in low for word in ("quota", "billing", "balance", "payment", "credit",
                                             "баланс", "оплат", "средств", "квот", "кредит"))
    return False


def _first_choice(packet):
    choices = packet.get("choices") if isinstance(packet, dict) else None
    if isinstance(choices, list) and choices and isinstance(choices[0], dict):
        return choices[0]
    return {}


def _embedded_billing_failure(packet):
    """Отказ ключа может прийти и в самом выборе при HTTP 200."""
    if not isinstance(packet, dict):
        return False
    error = packet.get("error") or _first_choice(packet).get("error")
    if not isinstance(error, dict):
        return False
    code = str(error.get("code", "")).lower()
    if {code, str(error.get("type", "")).lower()} & {"invalid_api_key", "insufficient_quota"}:
        return True
    try:
        status = int(error.get("status") or code)
    except (ValueError, TypeError):
        return False
    return _billing_refusal(status, str(error))


def _failed_completion(packet, choice):
    """Текст отказа, чужая роль и незаконченная реплика не являются речью."""
    if packet.get("error") or choice.get("error"):
        return True
    reason = str(choice.get("finish_reason") or "").strip().lower()
    if reason and reason not in ("stop", "end_turn"):
        return True
    for part in (choice.get("message"), choice.get("delta")):
        if isinstance(part, dict) and (part.get("role") not in (None, "assistant")
                                      or part.get("refusal") or part.get("tool_calls")):
            return True
    return False


def _auth_headers(key):
    return {"Authorization": f"Bearer {key}"} if key else {}


class KeyRing:
    """Ключи основной модели по кругу.

    Отказ по балансу/доступу — свойство ключа, а не модели: такой ключ
    остывает на пять минут, а запрос уходит следующим. Пока живой ключ есть,
    запросы идут им, остывшие не тревожатся вовсе — иначе каждый вызов платил
    бы за лишний отказ. Через пять минут мёртвый ключ пробуется снова: баланс
    могли пополнить.
    """

    COOLDOWN_SECONDS = 5 * 60

    def __init__(self, keys):
        self._keys = list(keys) or [""]
        self._active = 0
        self._cooling = {}
        self._lock = threading.Lock()

    def order(self):
        """Индексы в порядке попытки: рабочий первым, остывшие не участвуют."""
        with self._lock:
            now = time.monotonic()
            count = len(self._keys)
            order = []
            for shift in range(count):
                index = (self._active + shift) % count
                if self._cooling.get(index, 0.0) <= now:
                    order.append(index)
            return order

    def key(self, index):
        return self._keys[index]

    def mark_ok(self, index):
        with self._lock:
            self._active = index

    def mark_dead(self, index):
        with self._lock:
            self._cooling[index] = time.monotonic() + self.COOLDOWN_SECONDS


# Держим ответы короткими: в трубке не нужен монолог, а каждый лишний
# сгенерированный токен — это задержка перед голосом. Читаем через общее
# _setting() ниже (RAINE_-env → голое env → config.properties): раньше
# RAINE_CALL_LLM_MAX_TOKENS в звонке игнорировался, а в Java работал.
try:
    CALL_LLM_MAX_TOKENS = int(_setting("call_llm_max_tokens", "200"))
    # Отрицательный/огромный предел шлюз встречает 400 на каждом запросе:
    # тогда звонок молчит навсегда при живом конфиге с опечаткой
    CALL_LLM_MAX_TOKENS = min(8192, max(16, CALL_LLM_MAX_TOKENS))
except Exception:
    CALL_LLM_MAX_TOKENS = 200

# Тишина между репликами настраивается из config.properties (call_vad_silence).
try:
    _vad = float(_setting("call_vad_silence", str(VAD_SILENCE_SECONDS)))
    # Диапазон как в Java Settings не задан, но разумный: отрицательная тишина
    # обрывала бы каждую фразу на первом же кадре, NaN — никогда не срабатывала
    if 0.05 <= _vad <= 5.0:
        VAD_SILENCE_SECONDS = _vad
except Exception:
    pass

# Голос для звонка берётся из тех же настроек, что и голосовые сообщения.
# Поддерживаются оба провайдера: fish (reference_id) и openai-совместимый
# (/audio/speech), иначе звонок зависел бы от одного сервиса.
#
# Значения читаются с оглядкой на Java (Settings.get): пустая строка в
# config.properties значит «как по умолчанию», а не «пустой адрес». Без этого
# `voice_base_url=` давал бы запрос на "/audio/speech" и в трубке была бы
# тишина при живом ключе. Умолчания совпадают с Config.java: провайдер —
# openai, а адрес синтеза по умолчанию — адрес модели.
#
VOICE_PROVIDER = _setting("voice_provider", "openai").lower()
# Умолчания ниже повторяют Config.java один в один — и для openai, и для fish.
# Java не меняет их по провайдеру: адрес по умолчанию — адрес модели, ключ —
# ключ модели, модель и голос — те же. Своё «правильное для fish» умолчание
# здесь дало бы расхождение: в чате голосовое не ушло бы, а в звонке тот же
# ключ молча не принялся бы. Пользователь fish задаёт свои значения в конфиге
# (так и написано в config.properties.example) — и тогда оба пути совпадают.
# Ключи основной модели: несколько через запятую в llm_api_key. Первый —
# основной: его наследуют синтез и слух, когда у них нет своего ключа.
LLM_API_KEYS = _split_llm_keys(_setting("llm_api_key", ""))
LLM_API_KEY = LLM_API_KEYS[0] if LLM_API_KEYS else ""
LLM_KEYS = KeyRing(LLM_API_KEYS)
VOICE_API_KEY = _setting("voice_api_key", LLM_API_KEY)
VOICE_BASE_URL = _setting("voice_base_url", _setting("llm_base_url", "")).rstrip("/")
VOICE_MODEL = _setting("voice_model", "google/gemini-3.1-flash-tts-preview")
VOICE_NAME = _setting("voice_name", "Leda")
VOICE_LANGUAGE = _setting("voice_language", "ru")
# Формат синтеза тот же, что в чате: VoiceGenerator шлёт config.format().
# Fish не отдаёт сырые PCM — для него pcm превращается в wav.
# Дефолт как в Config.java: пустой voice_format там означает pcm.
VOICE_FORMAT = _setting("voice_format", "pcm")
try:
    VOICE_SPEED = float(_setting("voice_speed", "1.2"))
    # Диапазон как в Java (Settings.fraction 0.1..10): NaN шлюз встречает 400
    if not (0.1 <= VOICE_SPEED <= 10.0):
        VOICE_SPEED = 1.2
except Exception:
    VOICE_SPEED = 1.2
# Температура звонка — та же, что в переписке (llm_temperature): раньше здесь
# стоял захардкоженный 0.85, и правка конфига/живая температура на звонок не
# влияли вовсе. Дефолт 0.2 — как llm_temperature в Config.java (0.7 был
# запасным для нечисловой температуры в клиенте, а не обычным значением).
try:
    LLM_TEMPERATURE = min(2.0, max(0.0, float(_setting("llm_temperature", "0.2"))))
except Exception:
    LLM_TEMPERATURE = 0.2
# Фолбэки без конфига: пустые, а не конкретные продакшен-адреса/модель —
# иначе мост без config.properties молча стучался бы в чужой шлюз с пустым
# ключом. В норме llm_base_url/llm_model обязательны в Java (require), так
# что пустой фолбэк здесь означает «конфиг не задан» и честно умирает выше.
LLM_BASE_URL = _setting("llm_base_url", "").rstrip("/")
LLM_MODEL = _setting("llm_model", "")
# Слух по умолчанию ходит на тот же шлюз и с тем же ключом, что и модель:
# Config.java делает hearing_api_key = llm_api_key, если ключ не задан.
# Раньше здесь стояло "", и при незаданном hearing_api_key мост слал
# «Bearer » — распознавание в звонке отвечало отказом при живом ключе модели,
# хотя голосовые сообщения в чате работали.
HEARING_API_KEY = _setting("hearing_api_key", LLM_API_KEY)
# Слух по умолчанию ходит на тот же шлюз, что и модель (Config.java делает так же).
HEARING_BASE_URL = _setting("hearing_base_url", LLM_BASE_URL).rstrip("/")
HEARING_MODEL = _setting("hearing_model", "openai/whisper-1")
HEARING_LANGUAGE = _setting("hearing_language", "ru")

print(f"[CallBridge] Initializing human voice call bridge on 127.0.0.1:{BRIDGE_PORT}...", flush=True)

loop = asyncio.new_event_loop()
asyncio.set_event_loop(loop)


def _quiet_loop_errors(loop_obj, context):
    """
    Внутри ntgcalls остаются неполученные futures: «соединения уже нет» —
    обычный конец звонка. Такие сообщения не ошибка приложения, поэтому
    не засоряем ими лог; всё остальное печатаем как есть.
    """
    exc = context.get("exception")
    if isinstance(exc, ntgcalls.ConnectionNotFound):
        return
    if isinstance(exc, ntgcalls.ConnectionError):
        return
    print(f"[CallBridge] loop error: {context.get('message')}: {exc}", flush=True)


loop.set_exception_handler(_quiet_loop_errors)
rtc = ntgcalls.NTgCalls()

active_calls = {}
# Все составные операции с active_calls (гасим старую → ставим новую) идут
# под одним локом: без него два connect_call по одному user_id оставляли
# побеждённую сессию без close(), и её outbound-поток лил тишину в чужой
# звонок до конца разговора
active_calls_lock = threading.Lock()

# ─────────────────────── её настоящий характер для звонка ───────────────────────
#
# В звонке она должна быть собой, а не отдельным «телефонным ботом». Поэтому
# системный промпт собирается из тех же файлов, что и в переписке:
# характер + манера речи, плюс её рабочая память, свежий дневник и то, где она
# сейчас. Справочник инструментов из system.md отрезается: в звонке их нет, и
# упоминание #send_telegram_message только путало бы.

# Пути резолвим от корня Raine, а не от CWD: конфиг и так берётся от каталога
# скрипта, а промпты при запуске из systemd с другим WorkingDirectory иначе
# молча не находились бы — характер подменялся бы на запасной без ошибки в логе
ROOT = os.path.dirname(os.path.abspath(__file__))


def rooted(path):
    """Абсолютный путь остаётся как есть, относительный считается от корня."""
    return path if os.path.isabs(path) else os.path.join(ROOT, path)


# Галерея камеры: тот же путь, что у Java, — от корня репозитория, а не от
# текущего каталога процесса (иначе при другом WorkingDirectory камера пустая)
GALLERY_DIR = GALLERY_DIR or rooted(_setting("camera_gallery", "data/gallery"))

PROMPTS_DIR = rooted(os.environ.get("CALL_PROMPTS_DIR") or _setting("prompts_dir", "prompts"))
WORKING_MEMORY_FILE = rooted(os.environ.get("CALL_WORKING_MEMORY") or _setting("working_memory_file", "data/working_memory.md"))
# Журнал в Java лежит РЯДОМ с дневником (diaryDir.resolveSibling("journal")
# в RaineApp), а не внутри него: data/journal, а не data/diary/journal.
# Старый join давал несуществующий путь — в звонке дневника не было вовсе.
_diary_dir = _setting("diary_dir", "data/diary")
JOURNAL_DIR = rooted(os.environ.get("CALL_JOURNAL_DIR") or os.path.join(
    os.path.dirname(_diary_dir.rstrip("/") or "."), "journal"))
# around_enabled больше не конфиг: состояние всегда включено (env CALL_AROUND_ENABLED=0 — явный оверрайд для отладки)
AROUND_ENABLED = os.environ.get("CALL_AROUND_ENABLED", "1") != "0"

NAME = _setting("character_name", "Yukiko")
SURNAME = _setting_allow_blank("character_surname", "Shirakawa")
PROMPT_VARS = {
    "CHARACTER_NAME": NAME,
    "CHARACTER_SURNAME": SURNAME,
    "CHARACTER_FULL_NAME": (NAME + " " + SURNAME).strip(),
    "CHARACTER_NICKNAME": _setting("character_nickname", "@your_username"),
    "CHARACTER_BIRTHDAY": _setting_allow_blank("character_birthday", "2007-03-14"),
}

def _birth_vars():
    today = datetime.date.today()
    value = PROMPT_VARS["CHARACTER_BIRTHDAY"].strip()
    if re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value):
        try:
            birth = datetime.date.fromisoformat(value)
            if birth <= today:
                age = today.year - birth.year - ((today.month, today.day) < (birth.month, birth.day))
                return {"CHARACTER_AGE": str(age), "CHARACTER_BIRTH_INFO": f"I was born on {birth}. "}
        except ValueError:
            pass
    return {"CHARACTER_AGE": "19", "CHARACTER_BIRTH_INFO": ""}


HEADER_RE = re.compile(r"\A---[ \t]*\r?\n.*?^---[ \t]*(?:\r?\n|\Z)", re.S | re.M)
TOOL_REFERENCE_RE = re.compile(r"<tool_reference>.*?</tool_reference>\s*", re.S)
TELEGRAM_ONLY_RE = re.compile(r"<(telegram_text_only|telegram_tools_only)>.*?</\1>\s*", re.S)
# Поддержка старых локальных промптов, где разделы помечались заголовками.
EPILOGUE_TOOL_SECTION_RE = re.compile(
    r"^#\s+[^\n]*(?:только через tool-call|only through a tool call|reflexes before text)[^\n]*\n"
    r".*?(?=^#\s|\Z)", re.S | re.M | re.I)

WEEKDAYS_EN = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"]

CALL_INSTRUCTIONS = """
<phone_call>
Сейчас звонок. В выводе только то, что я говорю вслух. Говорю своими словами на языке разговора, со знаками для интонации. Если я просто слушаю или разговор уже закончился, вывожу ровно [SILENCE]. Это пауза, её не произносят.

Подхватываю то, что расслышала. На простой вопрос можно ответить сразу. Если меня перебили, слушаю, что сказали сейчас. Когда рассказываю историю, оставляю собеседнику место вклиниться. Печатный смех, ссылки, эмодзи и ремарки остаются в переписке.
</phone_call>
"""

CALL_IDENTITY = f"Я {NAME}. Мне {_birth_vars()['CHARACTER_AGE']}, я на втором курсе и учусь программированию. О себе говорю в женском роде."
FALLBACK_VOICE = (
    "Говорю просто и сразу по разговору. Иногда хватает пары слов. Если есть что рассказать, "
    "рассказываю своим языком. С близкими могу посмеяться или выругаться по делу. "
    "Если знаю только кусок, говорю его. Когда не знаю, так и говорю."
)
FALLBACK_PROMPT = "\n\n".join((CALL_IDENTITY, FALLBACK_VOICE, CALL_INSTRUCTIONS))


def _strip_header(text):
    """Срезает служебный заголовок между строками --- : он для людей, не для модели."""
    # BOM (редактор на Windows) иначе остаётся перед «---» и заголовок не срезается
    if text.startswith("\ufeff"):
        text = text[1:]
    return HEADER_RE.sub("", text, count=1).strip()


def _rules_for_call():
    """Правила из system.md без справочника инструментов: в звонке инструментов нет."""
    return TELEGRAM_ONLY_RE.sub("", TOOL_REFERENCE_RE.sub("", _read_prompt("system.md"))).strip()


def _epilogue_for_call():
    """В голосе остаётся общая манера речи без письменных привычек и инструментов."""
    style = TELEGRAM_ONLY_RE.sub("", _read_prompt("messages_epilogue.md"))
    return EPILOGUE_TOOL_SECTION_RE.sub("\n", style).strip()


def _read_prompt(name):
    for directory in (PROMPTS_DIR, os.path.join(ROOT, "prompts-example")):
        try:
            with open(os.path.join(directory, name), "r", encoding="utf-8") as f:
                text = _strip_header(f.read())
        except FileNotFoundError:
            continue
        except (OSError, UnicodeError) as e:
            print(f"[CallBridge] prompt {name} read error: {e}", flush=True)
            continue
        if text:
            break
    else:
        return ""
    variables = {**PROMPT_VARS, **_birth_vars()}
    return re.sub(r"\$\{([A-Z_]+)}", lambda m: variables.get(m[1], m[0]), text)


def _part_of_day(hour):
    if hour < 5:
        return "late night"
    if hour < 11:
        return "morning"
    if hour < 17:
        return "afternoon"
    if hour < 23:
        return "evening"
    return "night"


def _location_activity(now):
    """Расписания по часам больше нет (как в Java Surroundings): где она —
    только из её собственных заметок/сцены, время само по себе это не говорит."""
    return "wherever you are", "whatever your notes and scene say"


def _base_energy(hour):
    """Энергия больше не таблица по часу (как в Mood.java): фон ровный,
    двигают её сон, бодрствование и события — их знает Java и шлёт в mood."""
    return 0.65


def _energy_label(value):
    if value < 0.2:
        return "very low"
    if value < 0.4:
        return "low"
    if value < 0.6:
        return "medium-low"
    if value < 0.8:
        return "medium"
    return "high"


def _around_block():
    # Состояние вокруг теперь всегда включено (around_enabled убран из конфига):
    # время — факт, место — только из её заметок/сцены, энергия — из Java mood.
    now = datetime.datetime.now()
    text = (f"<around_you>\nNow: {WEEKDAYS_EN[now.weekday()]}, {_part_of_day(now.hour)}, "
            f"{now.strftime('%H:%M')}.\n"
            "Where you are is whatever your notes and scene say — the time alone doesn't say where you are or how you feel.\n</around_you>\n")
    return text


def _working_memory_block():
    try:
        if not os.path.exists(WORKING_MEMORY_FILE):
            return ""
        with open(WORKING_MEMORY_FILE, "r", encoding="utf-8") as f:
            content = f.read().strip()
        if not content:
            return ""
        return "<things_to_remember>\n" + content + "\n</things_to_remember>\n"
    except Exception as e:
        print(f"[CallBridge] working memory read error: {e}", flush=True)
        return ""


def _journal_block(pages=2):
    try:
        if not os.path.isdir(JOURNAL_DIR):
            return ""
        names = sorted(n for n in os.listdir(JOURNAL_DIR) if n.endswith(".md"))[-pages:]
        parts = []
        for name in names:
            try:
                with open(os.path.join(JOURNAL_DIR, name), "r", encoding="utf-8") as f:
                    parts.append("## " + name[:-3] + "\n" + f.read().strip())
            except Exception:
                continue
        if not parts:
            return ""
        return ("<your_personal_diary>\nThese are private reflections you wrote for yourself "
                "about the past few days.\n" + "\n\n".join(parts)
                + "\n</your_personal_diary>\n")
    except Exception as e:
        print(f"[CallBridge] journal read error: {e}", flush=True)
        return ""


def build_system_prompt(caller_name="", caller_context="", mood="", residue="",
                        group_title="", around="", is_outgoing=False):
    """Её характер + состояние на сейчас. Собирается заново, чтобы правки
    промптов и свежая память подхватывались без перезапуска моста."""
    parts = [_read_prompt("character_base.md") or CALL_IDENTITY]
    # Та же база, что и в переписке: правила из system.md + character_base.md +
    # messages_epilogue.md. Иначе в трубке звучит «другая Юкико».
    appearance = _read_prompt("character_appearance.md")
    if appearance:
        parts.append("<your_appearance>\n" + appearance + "\n</your_appearance>")
    style = _epilogue_for_call() or FALLBACK_VOICE
    parts.append("<conversation_voice>\n" + style + "\n</conversation_voice>")
    rules = _rules_for_call()
    if rules:
        parts.append(rules)
    parts.append(CALL_INSTRUCTIONS)

    if group_title:
        parts.append("<group_call>\nТы в голосовом чате «" + group_title
                     + "». Слушай, кому говорят. Вступай, если обращаются к тебе или тебе есть "
                     "что добавить. Имя уместно, если непонятно, кому ты отвечаешь, и ты уверена, кто говорит.\n</group_call>\n")
    if caller_name:
        call_context = (f"Ты позвонила {caller_name}." if is_outgoing
                        else f"Тебе позвонил(а) {caller_name}.")
    elif is_outgoing:
        # имя не пришло (GetUser и GetChat могли упасть), но направление —
        # факт: без блока она приняла бы свой звонок за входящий
        call_context = "Ты позвонила собеседнику."
    else:
        # входящий без имени уже описан самим фактом звонка; в групповом
        # звонке caller_name пуст всегда, и «тебе звонят» там было бы ложью
        call_context = ""
    if call_context:
        parts.append(f"<who_is_calling>\n{call_context}\n"
                     + (caller_context.strip() + "\n" if caller_context and caller_context.strip() else "")
                     + "</who_is_calling>\n")

    # Настроение и эмоциональный след — те же, что в переписке. В звонке она
    # не «свежая голова»: если её только что что-то задело, это слышно и здесь.
    if residue and residue.strip():
        parts.append(residue.strip())
    if mood and mood.strip():
        parts.append(mood.strip())

    # Состояние (время, место, погода) приходит из Java — то же самое, что
    # видит она в переписке. Локальный расчёт остаётся запасным путём.
    # CALL_AROUND_ENABLED=0 — отладочный оверрайд: блок окружения не
    # подмешивается вовсе (раньше переменная ни на что не влияла).
    situation = ""
    if AROUND_ENABLED:
        situation = around.strip() if around and around.strip() else _around_block()
    for block in (situation, _working_memory_block(), _journal_block()):
        if block:
            parts.append(block)

    return "\n\n".join(parts)


class CallSession:
    def __init__(self, call_id, user_id, is_outgoing, sock,
                 caller_name="", caller_context="", is_group=False, group_title="",
                 around=""):
        self.call_id = call_id
        self.user_id = user_id
        self.is_outgoing = is_outgoing
        self.is_group = is_group
        self.group_title = group_title or ""
        self.around = around or ""
        # Один идентификатор на весь звонок: по нему провайдер переиспользует
        # кэш системного промпта и истории между репликами.
        self.llm_session = "call-%s-%s" % (call_id, uuid.uuid4().hex[:12])
        self.http = new_http_session()       # STT + LLM (последовательно)
        self.http_tts = new_http_session()   # синтез (параллельно с LLM)
        self.camera_proc = None
        self.camera_stop = threading.Event()
        self.sock = sock
        self.active = True
        self.caller_name = caller_name or ""
        self.caller_context = caller_context or ""
        self.mood = ""
        self.residue = ""
        self.system_prompt = build_system_prompt(
            self.caller_name, self.caller_context, group_title=self.group_title,
            around=self.around, is_outgoing=self.is_outgoing)
        self.prompt_built_at = time.monotonic()
        # Расшифровка звонка для её памяти: что было сказано, кто и когда.
        self.turns = []
        self.started_at = time.monotonic()
        self.transcript_sent = False
        # WebRTC поднялся: только тогда имеет смысл rtc.stop(). Остановка
        # несостоявшегося звонка роняет нативную библиотеку.
        self.rtc_ready = False
        # close() идемпотентен: остановка, reap и discard_call приходят
        # независимо и не должны гасить сессию дважды
        self.closed = False
        self._close_lock = threading.Lock()
        # расшифровка может отправиться из повторного close(), если первая
        # отправка сорвалась: без отдельного лока два закрывающих потока
        # отправили бы её дважды
        self._transcript_lock = threading.Lock()
        # WebRTC поднимается асинхронно, а сигналинг от Java приходит сразу.
        # До готовности соединения его складываем, иначе ntgcalls ответит
        # ConnectionNotFound и первый обмен ключами потеряется.
        self.ready = threading.Event()
        self.pending_signaling = []
        self.pending_lock = threading.Lock()
        
        self.incoming_pcm = bytearray()
        self.caller_speaking = False
        self.last_voice_monotonic = time.monotonic()
        # немного звука ДО начала речи: без него первое слово срезается
        self.pre_roll = collections.deque(maxlen=PRE_ROLL_FRAMES)
        
        # Индикаторы воспроизведения речи бота
        self.bot_is_speaking = False
        # Модель ещё думает/печатает ответ: если человек заговорит в этот
        # момент, это тоже перебивание — отвечать на старую реплику уже поздно.
        self.thinking = False
        # Идёт синтез уже готовой фразы: ответа модели уже нет, thinking
        # выключен, а голоса в очереди ещё нет. Без этого флага перебивание
        # в окне синтеза терялось, и фраза начинала звучать поверх человека.
        self.tts_pending = False
        self.current_bot_text = ""
        self.interrupted = False
        # бarge-in засчитывается только после нескольких громких кадров подряд:
        # одиночный щелчок не должен обрывать реплику на полуслове
        self.loud_streak = 0
        # Номер её текущей реплики. Перебивание его увеличивает, и запоздавший
        # синтез уже не вылезает поверх собеседника.
        self.speech_generation = 0
        self.failure_reported = False
        # CLOSED уже обработан: не гасить сессию повторно
        self.reaped = False
        self.pending_utterances = 0
        self.stt_failure_reported = False
        self.stt_blocked_until = 0.0
        
        # История диалога на протяжении всего звонка. Ограничена: иначе
        # к концу длинного звонка запрос растёт и его начинает отвергать шлюз
        self.dialog_history = []
        self.max_history = 16
        self.lock = threading.Lock()
        # сокет пишут и поток-обработчик, и колбэк сигналинга — записи
        # сериализует общий conn_write_lock (см. send_json)
        # реплики обрабатываются строго по одной: иначе два параллельных
        # ответа перепутают историю диалога и наложатся голосами
        self.process_lock = threading.Lock()
        # Голос наружу в ntgcalls 3.x идёт не файлом, а кадрами в поток CAPTURE.
        # Очередь — реплика целиком; отдельный поток выдаёт её по 10 мс, а в
        # паузах гонит тишину, чтобы дорожка не замолкала и звонок не рвался.
        self.out_queue = queue.Queue(maxsize=20000)
        self.out_stop = threading.Event()
        self.out_thread = None
        self.out_errors = 0
        self.speech_ends_at = 0.0
        # Очередь предложений на синтез: пока модель дописывает ответ, первые
        # фразы уже озвучиваются. Иначе голос ждал бы весь текст целиком.
        self.tts_queue = queue.Queue(maxsize=64)
        self.tts_thread = None
        self.tts_stop = threading.Event()

    def send_json(self, obj):
        # sock читаем один раз под локом: другой поток мог обнулить его
        # между проверкой и использованием (AttributeError маскировался
        # под "socket send error" и шумел в лог)
        with conn_write_lock:
            sock = self.sock
            if not sock:
                return False
            line = (json.dumps(obj) + "\n").encode("utf-8")
            try:
                # Общий лок и таймаут — под ним: таймаут общесокетный, поставленный
                # снаружи, успевает сбросить чужая отправка, и sendall блокируется
                # навсегда. Один лок на все записи в conn: строки от разных
                # потоков не перемешаются.
                sock.settimeout(SEND_TIMEOUT_SECONDS)
                sock.sendall(line)
                sock.settimeout(None)
                return True
            except Exception as e:
                print(f"[CallSession {self.call_id}] socket send error: {e}", flush=True)
                try:
                    sock.settimeout(None)
                except Exception:
                    pass
                try:
                    sock.close()
                except Exception:
                    pass
                self.sock = None
                return False
        
    @staticmethod
    def _rms(data):
        if len(data) < 2:
            return 0.0
        arr = np.frombuffer(data[: len(data) // 2 * 2], dtype=np.int16)
        if arr.size == 0:
            return 0.0
        return float(np.sqrt(np.mean(arr.astype(np.float64) ** 2)))

    def add_audio_frame(self, data):
        """Копит речь звонящего, отсекая тишину и шум по громкости."""
        if not self.active or not data:
            return
        loud = self._rms(data) >= VAD_RMS
        with self.lock:
            if self.caller_speaking:
                # пока человек говорит, берём всё подряд: паузы внутри фразы
                # нужны распознаванию, чтобы не склеить слова
                self.incoming_pcm.extend(data)
                if loud:
                    self.last_voice_monotonic = time.monotonic()
                    if self.bot_is_speaking or self.thinking or self.tts_pending:
                        self.handle_caller_interruption()
            elif loud:
                # дебаунс: два громких кадра за 20 мс подряд — уверенное начало
                # речи; одиночный щелчок игнорируется
                self.loud_streak += 1
                if self.loud_streak < 2:
                    # Если следующий кадр подтвердит речь, не потеряем её начало.
                    self.pre_roll.append(bytes(data))
                    return
                self.loud_streak = 0
                self.caller_speaking = True
                self.last_voice_monotonic = time.monotonic()
                self.incoming_pcm = bytearray(b"".join(self.pre_roll))
                self.pre_roll.clear()
                self.incoming_pcm.extend(data)
                print(f"[CallSession {self.call_id}] Caller started speaking", flush=True)
                if self.bot_is_speaking or self.thinking or self.tts_pending:
                    self.handle_caller_interruption()
            else:
                self.loud_streak = 0
                self.pre_roll.append(bytes(data))

            # Слишком долгая «речь» — значит порог не сработал или человек
            # читает лекцию. Отдаём кусок, иначе буфер растёт без предела.
            if self.caller_speaking and len(self.incoming_pcm) > CALL_RATE * 2 * MAX_UTTERANCE_SECONDS:
                self._finish_utterance()

    def warm_connections(self):
        """Прогрев HTTP-соединений до первой реплики.

        Первый TLS-handshake к STT/LLM/TTS стоит 200-500 мс; делаем его заранее,
        пока человек ещё говорит, — соединения остаются открытыми (keep-alive).
        """
        def _warm(session_pool, url, headers=None):
            try:
                session_pool.get(url.rstrip('/') + '/models', timeout=3, headers=headers or {})
            except Exception:
                # прогрев не важен: любой ответ уже установил соединение в пуле
                pass

        threading.Thread(target=_warm, args=(self.http, HEARING_BASE_URL,
                                             _auth_headers(HEARING_API_KEY)),
                         daemon=True, name=f"warm-stt-{self.call_id}").start()
        threading.Thread(target=_warm, args=(self.http, LLM_BASE_URL,
                                             _auth_headers(LLM_API_KEY)),
                         daemon=True, name=f"warm-llm-{self.call_id}").start()
        threading.Thread(target=_warm, args=(self.http_tts, VOICE_BASE_URL,
                                             _auth_headers(VOICE_API_KEY)),
                         daemon=True, name=f"warm-tts-{self.call_id}").start()

    def _finish_utterance(self):
        """Вызывается под self.lock: забирает накопленное и запускает разбор."""
        # если шлюз деградировал и реплики копятся — свежие важнее старых:
        # bump поколения гасит уже разобранные (они выйдут из process_utterance),
        # а текущий буфер (самая свежая речь) сохраняется и разберётся
        if self.pending_utterances >= 3:
            print(f"[CallSession {self.call_id}] utterance queue full — dropping stale, keeping fresh", flush=True)
            self.speech_generation += 1
            # счётчик НЕ сбрасываем: старые воркеры всё ещё живы и уменьшат
            # его в finally; сброс позволял им «съесть» место свежих реплик,
            # и ограничение очереди переставало работать
            # буфер не чистим (свежие слова разберутся), но и не даём ему расти
            # без предела, пока говорящий не замолчит: оставляем хвост 3 секунды
            max_bytes = CALL_RATE * 2 * 3
            if len(self.incoming_pcm) > max_bytes:
                del self.incoming_pcm[:-max_bytes]
            # pre_roll — deque с maxlen, он ограничен сам: слайс-удаление на нём
            # бросило бы TypeError
            return
        audio = bytes(self.incoming_pcm)
        self.incoming_pcm.clear()
        self.caller_speaking = False
        self.pre_roll.clear()
        # ~0.25 с — ниже этого распознавать нечего
        if len(audio) > CALL_RATE * 2 // 4:
            # счётчик растёт только после успешного старта: если поток не
            # создался (кончились ресурсы), он навсегда остался бы посчитанным,
            # и после трёх таких сбоев звонок оглох бы совсем
            # поколение фиксируем в момент конца реплики: если, пока worker
            # ждёт process_lock, её перебьют или очередь переполнится, он
            # обязан увидеть старое поколение и не отвечать на выброшенный звук
            worker = threading.Thread(target=self._process_and_count,
                                      args=(audio, self.speech_generation), daemon=True)
            # lock уже держим (метод зовётся под self.lock): повторный захват
            # нереентерабельного Lock повесил бы звонок на первой же реплике
            self.pending_utterances += 1
            try:
                worker.start()
            except RuntimeError as e:
                self.pending_utterances = max(0, self.pending_utterances - 1)
                print(f"[CallSession {self.call_id}] utterance thread failed: {e}", flush=True)

    def _process_and_count(self, audio, generation):
        try:
            self.process_utterance(audio, generation)
        finally:
            with self.lock:
                self.pending_utterances = max(0, self.pending_utterances - 1)

    def handle_caller_interruption(self):
        """Собеседник перебил бота в реальном времени."""
        # Каждый громкий кадр (10 мс) снова и снова звал этот метод, пока
        # tts_pending ждал синтез: сотни строк BARGE-IN и лишние поколения.
        # Пометка о прошлой фразе живёт до запроса модели. Новое распознавание
        # уже можно перебить, даже если пометка ещё не прочитана.
        if self.interrupted and not self.thinking and not self.bot_is_speaking:
            return
        print(f"[CallSession {self.call_id}] BARGE-IN: Caller interrupted {PROMPT_VARS['CHARACTER_NAME']}!", flush=True)
        # Текст предыдущего ответа не «перебит», если новая реплика ещё
        # только думалась: иначе модель получала чужую фразу в аннотации.
        if not self.bot_is_speaking and not self.interrupted:
            self.current_bot_text = ""
        self.interrupted = True
        self.bot_is_speaking = False
        self.thinking = False
        self.speech_ends_at = 0.0
        self.speech_generation += 1
        # Выбрасываем ещё не отправленные кадры её реплики: в очереди остаётся
        # только тишина, поэтому её голос обрывается в тот же миг.
        self._clear_outbound()
        # И всё, что ещё не успело уйти в синтез: не тратим на это время.
        self._drop_tts_queue()

    @staticmethod
    def _external_audio():
        # EXTERNAL — значит «кадры приходят из нашего кода», а не из файла или
        # устройства. Поток живёт весь звонок, поэтому keep_open не нужен.
        return ntgcalls.AudioDescription(
            ntgcalls.MediaSource.EXTERNAL, CALL_RATE, 1, "", False)

    def _external_media(self):
        # В ntgcalls 3.x входящий звук приходит в слот microphone режима
        # PLAYBACK, а не в speaker. Это неочевидно, но иначе on_frames молчит.
        return ntgcalls.MediaDescription(self._external_audio(), None, None, None)

    def _capture_media(self, video=False):
        camera = None
        if video:
            camera = ntgcalls.VideoDescription(
                ntgcalls.MediaSource.EXTERNAL, CAMERA_WIDTH, CAMERA_HEIGHT,
                CAMERA_FPS, "", False)
        return ntgcalls.MediaDescription(self._external_audio(), None, camera, None)

    @staticmethod
    def newest_gallery_image():
        try:
            if not os.path.isdir(GALLERY_DIR):
                return None
            names = [n for n in os.listdir(GALLERY_DIR)
                     if n.lower().endswith((".jpg", ".jpeg", ".png", ".webp"))]
            if not names:
                return None
            names.sort(key=lambda n: os.path.getmtime(os.path.join(GALLERY_DIR, n)),
                       reverse=True)
            return os.path.join(GALLERY_DIR, names[0])
        except Exception as e:
            print(f"[CallBridge] gallery scan error: {e}", flush=True)
            return None

    def start_camera(self):
        """Гонит картинку из галереи в камеру видеочата, пока звонок идёт."""
        image = self.newest_gallery_image()
        if image is None:
            return False
        frame_size = CAMERA_WIDTH * CAMERA_HEIGHT * 3 // 2
        cmd = [
            "ffmpeg", "-nostdin", "-loglevel", "error",
            # -re и -framerate: без них ffmpeg читает бесконечно
            # зацикленную картинку так быстро, как успевает писать пайп
            # (замерено ~1000 fps при 640×360) и жжёт CPU впустую.
            "-re", "-loop", "1", "-framerate", str(CAMERA_FPS), "-i", image,
            "-vf", f"scale={CAMERA_WIDTH}:{CAMERA_HEIGHT},format=yuv420p",
            "-r", str(CAMERA_FPS), "-f", "rawvideo", "-",
        ]
        try:
            self.camera_proc = subprocess.Popen(
                cmd, stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        except Exception as e:
            print(f"[CallSession {self.call_id}] camera ffmpeg error: {e}", flush=True)
            return False
        self.camera_stop.clear()
        threading.Thread(target=self._camera_loop, args=(frame_size,), daemon=True,
                         name=f"call-cam-{self.call_id}").start()
        return True

    def _camera_loop(self, frame_size):
        proc = self.camera_proc
        if proc is None or proc.stdout is None:
            return
        frame_interval = 1.0 / max(1, CAMERA_FPS)
        next_frame = time.monotonic()
        while not self.camera_stop.is_set() and self.active:
            try:
                # read(n) у pipe может отдать меньше n без EOF: короткие куски
                # дочитываем, иначе кадр режется и картинка плывёт/рвётся
                frame = b""
                while len(frame) < frame_size and not self.camera_stop.is_set() and self.active:
                    chunk = proc.stdout.read(frame_size - len(frame))
                    if not chunk:
                        break
                    frame += chunk
            except Exception:
                break
            if not frame or len(frame) < frame_size:
                break
            loop.call_soon_threadsafe(self._send_camera_frame, frame)
            # ffmpeg без -re отдаёт кадры так быстро, как успевает писать
            # пайп: без темпа мост жёг бы CPU и event loop десятками кадров
            # в секунду вместо CAMERA_FPS.
            next_frame += frame_interval
            delay = next_frame - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            else:
                next_frame = time.monotonic()
        self.stop_camera()

    def _send_camera_frame(self, frame):
        if self.out_stop.is_set() or not self.active:
            return
        try:
            data = ntgcalls.FrameData(
                int(time.monotonic() * 1000),
                ntgcalls.VideoRotation.VIDEO_ROTATION_0,
                CAMERA_WIDTH, CAMERA_HEIGHT)
            future = rtc.send_external_frame(
                self.user_id, ntgcalls.StreamDevice.CAMERA, frame, data)
            if hasattr(future, "add_done_callback"):
                # без этого «Future exception was never retrieved» засоряет лог
                future.add_done_callback(self._ignore_future)
        except ntgcalls.ConnectionNotFound:
            self.out_stop.set()
        except Exception as e:
            self.out_errors += 1
            if self.out_errors <= 3:
                print(f"[CallSession {self.call_id}] camera frame error: {e}", flush=True)

    def stop_camera(self):
        self.camera_stop.set()
        proc = self.camera_proc
        self.camera_proc = None
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=2)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=2)
                except Exception:
                    pass

    def _clear_outbound(self):
        while True:
            try:
                self.out_queue.get_nowait()
            except queue.Empty:
                return

    def start_outbound(self):
        if self.out_thread is not None and self.out_thread.is_alive():
            return
        self.out_stop.clear()
        self.out_thread = threading.Thread(
            target=self._outbound_loop, daemon=True,
            name=f"call-out-{self.call_id}")
        self.out_thread.start()

    def _send_frame_on_loop(self, chunk, generation):
        """Кадр мог дождаться своей очереди в asyncio уже после перебивания."""
        if self.out_stop.is_set() or not self.active or generation != self.speech_generation:
            return
        try:
            frame_data = ntgcalls.FrameData(
                int(time.monotonic() * 1000),
                ntgcalls.VideoRotation.VIDEO_ROTATION_0, 0, 0)
            future = rtc.send_external_frame(
                self.user_id, ntgcalls.StreamDevice.MICROPHONE,
                chunk, frame_data)
            if hasattr(future, "add_done_callback"):
                future.add_done_callback(self._frame_done)
        except ntgcalls.ConnectionNotFound:
            self.out_stop.set()
        except Exception as e:
            self._frame_error(e)

    def _frame_done(self, future):
        try:
            error = future.exception()
        except Exception:
            return
        if error is None:
            return
        if isinstance(error, ntgcalls.ConnectionNotFound):
            self.out_stop.set()
            return
        self._frame_error(error)

    @staticmethod
    def _ignore_future(future):
        try:
            future.exception()
        except Exception:
            pass

    def _frame_error(self, error):
        # не заливаем лог: при обрыве звонка это повторяется каждый кадр
        self.out_errors += 1
        if self.out_errors <= 3:
            print(f"[CallSession {self.call_id}] outbound frame error: {error}",
                  flush=True)

    def _outbound_loop(self):
        """Выдаёт её голос (и тишину в паузах) ровно по 10 мс."""
        silence = b"\x00" * FRAME_BYTES
        next_tick = time.perf_counter()
        while not self.out_stop.is_set() and self.active:
            now = time.perf_counter()
            if now < next_tick:
                time.sleep(min(next_tick - now, FRAME_SECONDS))
                continue
            try:
                with self.lock:
                    generation = self.speech_generation
                    chunk = self.out_queue.get_nowait()
            except queue.Empty:
                chunk = silence
                # thinking=True, пока идёт синтез запасного пути: bot_is_speaking
                # выставлен до него, а speech_ends_at ещё старый. Без этой
                # проверки флаг гас уже через 10 мс, и перебивание стирало
                # current_bot_text — модель не знала, что её перебили.
                if self.bot_is_speaking and not self.thinking \
                        and time.monotonic() >= self.speech_ends_at:
                    self.bot_is_speaking = False
            if len(chunk) != FRAME_BYTES:
                chunk = (chunk + silence)[:FRAME_BYTES]
            # Сам вызов обязан идти в потоке цикла: биндинг ntgcalls берёт
            # текущий event loop, а в этом потоке его нет.
            loop.call_soon_threadsafe(self._send_frame_on_loop, chunk, generation)
            next_tick += FRAME_SECONDS
            # отстали больше чем на полсекунды — не пытаемся «догнать» рывком
            if time.perf_counter() - next_tick > 0.5:
                next_tick = time.perf_counter()

    def enqueue_speech(self, wav_bytes, generation=None):
        """Разбирает wav из синтеза и кладёт его в исходящую очередь кадрами."""
        try:
            samples, rate = sf.read(io.BytesIO(wav_bytes), dtype="int16",
                                    always_2d=True)
        except Exception as e:
            print(f"[CallSession {self.call_id}] TTS decode error: {e}", flush=True)
            return False
        if samples.size == 0:
            return False
        mono = samples.astype(np.int32).mean(axis=1)
        if rate != CALL_RATE:
            # линейная передискретизация: для речи этого достаточно, а тянуть
            # scipy/librosa в мост ради 24к -> 48к незачем
            n_out = max(1, int(round(len(mono) * CALL_RATE / rate)))
            old_x = np.linspace(0.0, 1.0, num=len(mono), endpoint=False)
            new_x = np.linspace(0.0, 1.0, num=n_out, endpoint=False)
            mono = np.interp(new_x, old_x, mono)
        pcm = np.clip(mono, -32768, 32767).astype(np.int16).tobytes()

        # её перебили, пока шёл синтез: не вылезаем поверх собеседника и не
        # раздуваем speech_ends_at мёртвым звуком (иначе «она говорит» висит
        # дольше реального звука и гасит перебивания). Проверка и продление
        # срока — под self.lock: handle_caller_interruption тоже держит его.
        # Иначе перебивание между проверкой и прибавлением оставляло бы
        # speech_ends_at в будущем для уже выброшенного звука.
        with self.lock:
            if not self.active or (generation is not None and generation != self.speech_generation):
                return False
            # новая реплика встаёт в очередь после уже сказанного, а не поверх
            # monotonic: скачок NTP не должен зажимать/отпускать «она говорит»
            self.speech_ends_at = max(self.speech_ends_at, time.monotonic()) \
                + len(pcm) / 2 / CALL_RATE

        def rollback(queued_frames):
            # Срок продлён на ВЕСЬ клип ещё до очереди. Если очередью принята
            # только часть (переполнение/конец звонка), несыгранное время
            # обязано вернуться: иначе «она говорит» висит после реальной
            # речи, и следующая реплика собеседника считается перебиванием.
            unplayed = len(pcm) / 2 / CALL_RATE - queued_frames * FRAME_SECONDS
            if unplayed <= 0:
                return
            with self.lock:
                if self.active and (generation is None or generation == self.speech_generation):
                    self.speech_ends_at = max(time.monotonic(), self.speech_ends_at - unplayed)

        queued_frames = 0
        for start in range(0, len(pcm), FRAME_BYTES):
            chunk = pcm[start:start + FRAME_BYTES]
            if len(chunk) < FRAME_BYTES:
                chunk += b"\x00" * (FRAME_BYTES - len(chunk))
            # Перебивание очищает очередь под тем же lock. Проверка поколения
            # и вставка кадра неделимы, ожидание свободного места вне lock.
            deadline = time.monotonic() + 1.0
            while True:
                with self.lock:
                    if not self.active or self.out_stop.is_set() or (
                            generation is not None and generation != self.speech_generation):
                        return False
                    try:
                        self.out_queue.put_nowait(chunk)
                        break
                    except queue.Full:
                        pass
                if time.monotonic() >= deadline:
                    print(f"[CallSession {self.call_id}] outbound queue full, dropping", flush=True)
                    rollback(queued_frames)
                    return False
                self.out_stop.wait(FRAME_SECONDS)
            queued_frames += 1
        return True

    def _enqueue_tts(self, sentence, generation):
        """Синтез продолжается параллельно с генерацией. Результат нужен истории звонка."""
        delivered = Future()
        if not self.active or generation != self.speech_generation:
            delivered.set_result(False)
            return delivered
        self._ensure_tts_worker()
        try:
            self.tts_queue.put((sentence, generation, delivered), timeout=2.0)
        except queue.Full:
            delivered.set_result(False)
            print(f"[CallSession {self.call_id}] tts queue full, dropping sentence", flush=True)
        return delivered

    def _delivered_reply(self, original, receipts, generation):
        """В историю попадают только фразы, для которых звук принят исходящей очередью."""
        spoken = []
        for sentence, delivered in receipts:
            while self.active and generation == self.speech_generation:
                try:
                    if delivered.result(timeout=0.05):
                        spoken.append(sentence)
                    break
                except TimeoutError:
                    continue
            else:
                return ""
        if not self.active or generation != self.speech_generation:
            return ""
        if self._is_silence(original):
            return original
        if not spoken:
            return ""
        return original if len(spoken) == len(receipts) else " ".join(spoken)

    def check_silence(self):
        """Заканчивает реплику, когда собеседник замолчал."""
        failures = 0
        while self.active:
            try:
                # 50 мс: детект тишины срабатывает сразу после порога, а не
                # добавляет к нему до 80 мс ожидания цикла
                time.sleep(0.05)
                with self.lock:
                    # Тишина считается от последнего ГРОМКОГО кадра, а не от
                    # последнего вообще: поток тишины идёт непрерывно.
                    if self.caller_speaking and (time.monotonic() - self.last_voice_monotonic > VAD_SILENCE_SECONDS):
                        self._finish_utterance()
                failures = 0
            except Exception as e:
                # Одна и та же ошибка каждые 50 мс забьёт журнал двадцатью
                # строками в секунду. Замедляемся и в конце концов отпускаем
                # цикл: зависший детектор тишины лучше, чем бесконечный спам.
                failures += 1
                if failures <= 5 or failures % 100 == 0:
                    print(f"[CallSession {self.call_id}] silence loop error (kept): {e}", flush=True)
                if failures > 1000:
                    print(f"[CallSession {self.call_id}] silence loop gave up after repeated errors", flush=True)
                    return
                time.sleep(min(1.0, 0.05 * failures))

    def process_utterance(self, pcm_bytes, generation=None):
        # Ни одна ошибка распознавания, модели или синтеза не должна обрывать
        # звонок: в худшем случае она просто промолчит, как задумавшийся человек.
        with self.process_lock:
            if not self.active:
                return
            if generation is None:
                generation = self.speech_generation
            elif generation != self.speech_generation:
                # пока реплика ждала очередь, её погасили (перебивание или
                # переполнение) — отвечать на выброшенный звук поздно
                return
            try:
                self.thinking = True
                text = self.transcribe(pcm_bytes)
                if generation != self.speech_generation or not self.active:
                    return
                if not text or len(text.strip()) == 0:
                    return
                print(f"[CallSession {self.call_id}] Caller said: {text}", flush=True)
                if not self._record_transcript_turn("caller", text):
                    return

                reply = self.respond(text, generation)
                if not reply or len(reply.strip()) == 0:
                    # модели не удалось ответить — молчим, но трубку не бросаем
                    return
                print(f"[CallSession {self.call_id}] {PROMPT_VARS['CHARACTER_NAME']} replies: {reply}", flush=True)
                self._record_transcript_turn("raine", reply)
                # Голос уже отдан в respond: потоковый путь ставит фразы в
                # очередь синтеза по мере генерации, запасной — говорит целиком.
            except Exception as e:
                print(f"[CallSession {self.call_id}] utterance failed (call kept): {e}", flush=True)
            finally:
                # сброс строго под process_lock: если гасить флаг после выхода
                # из блокировки, следующая реплика уже успеет выставить его
                # заново, и мы погасим чужой флаг — перебивания перестанут
                # детектиться до конца её обработки
                self.thinking = False

    def _hearing_account_unavailable(self):
        # Оба пути распознавания используют один ключ. Его отказ относится
        # ко всему звонку, повторно посылать тот же звук бессмысленно.
        self.stt_blocked_until = time.monotonic() + KeyRing.COOLDOWN_SECONDS
        if not self.stt_failure_reported:
            self.stt_failure_reported = True
            self.send_json({"event": "call_hearing_failed", "call_id": self.call_id,
                            "user_id": self.user_id, "is_group": self.is_group,
                            "reason": "Speech recognition unavailable; check the key and balance"})
        return ""

    def transcribe(self, pcm_bytes):
        if time.monotonic() < self.stt_blocked_until:
            return ""
        try:
            arr = np.frombuffer(pcm_bytes, dtype=np.int16)
            # 16 кГц вместо 48: распознаванию этого достаточно, а на шлюз
            # уходит втрое меньше байт — ответ приходит быстрее.
            if arr.size > 1:
                # простейший ФНЧ (скользящее среднее) перед децимацией: без него
                # частоты выше 8 кГц алиасятся в полосу речи и портят свистящие
                f32 = arr.astype(np.float32)
                if f32.size >= 3:
                    kernel = np.ones(3, dtype=np.float32) / 3.0
                    f32 = np.convolve(f32, kernel, mode='same')
                n_out = max(1, int(round(arr.size * 16000 / CALL_RATE)))
                old_x = np.linspace(0.0, 1.0, num=arr.size, endpoint=False)
                new_x = np.linspace(0.0, 1.0, num=n_out, endpoint=False)
                arr = np.interp(new_x, old_x, f32).astype(np.int16)
            buf = io.BytesIO()
            sf.write(buf, arr, 16000, format='WAV', subtype='PCM_16')
            wav = buf.getvalue()
        except Exception as e:
            print(f"[CallSession {self.call_id}] STT encode error: {e}", flush=True)
            return ""

        headers = _auth_headers(HEARING_API_KEY)
        model_name = HEARING_MODEL.lower()
        if "gemini" in model_name or ("qwen" in model_name and "omni" in model_name):
            payload = {
                "model": HEARING_MODEL,
                "max_tokens": 256,
                "temperature": 0.2,
                "messages": [{"role": "user", "content": [
                    {"type": "text", "text": "Transcribe the words spoken in this call accurately, in the original language. "
                     "Keep the reply concise. If tone is clear, add a short note about intonation in brackets. "
                     "Do not invent words or emotions. If nothing intelligible is audible, return an empty string."},
                    {"type": "input_audio", "input_audio": {
                        "data": base64.b64encode(wav).decode("ascii"), "format": "wav"}},
                ]}],
            }
            if "qwen" in model_name:
                payload["reasoning_effort"] = "none"
            try:
                res = self.http.post(f"{HEARING_BASE_URL.rstrip('/')}/chat/completions",
                                     headers=headers, json=payload, timeout=30)
                if res.status_code == 200:
                    data = res.json()
                    if _embedded_billing_failure(data):
                        return self._hearing_account_unavailable()
                    choice = _first_choice(data)
                    if not choice or _failed_completion(data, choice):
                        return self._transcribe_wav(wav, headers)
                    message = choice.get("message") or {}
                    # Модель могла не принять аудио вовсе: шлюз отвечает 200,
                    # но звук молча выбрасывает, и модель сочиняет правдоподобное
                    # описание. Проверено на gemini-3.1-flash-lite: на чистой
                    # тишине — «слышно женский голос», на реальной речи ни
                    # слова не разобрала, usage: audio_tokens=0 при 191
                    # текстовом. Такой ответ в разговор пускать нельзя:
                    # собеседник говорил одно, а она «услышала» другое.
                    usage = data.get("usage") or {}
                    audio_tokens = (usage.get("prompt_tokens_details") or {}).get("audio_tokens")
                    if isinstance(audio_tokens, (int, float)) and audio_tokens == 0:
                        print(f"[CallSession {self.call_id}] audio model {HEARING_MODEL} "
                              f"got no audio (audio_tokens=0) — answer would be invented, "
                              f"falling back to transcription", flush=True)
                        return self._transcribe_wav(wav, headers)
                    # Реплика — это слова. Описание звуков («keys jingling»,
                    # «no intelligible speech») — не ответ собеседника: когда
                    # omni вместо речи приносит звуки, она «слышит» лязг и
                    # шум, которого не было. Пробуем whisper на том же куске.
                    text = (message.get("content") or "").strip()
                    if text and not _is_speechless(text):
                        self.stt_failure_reported = False
                        return text
                    print(f"[CallSession {self.call_id}] hearing returned noise, "
                          f"falling back to transcription: {text[:80]}", flush=True)
                    return self._transcribe_wav(wav, headers)
                if _billing_refusal(res.status_code, res.text):
                    return self._hearing_account_unavailable()
                print(f"[CallSession {self.call_id}] audio model {HEARING_MODEL} -> HTTP {res.status_code}: "
                      f"{res.text[:200]}", flush=True)
            except Exception as e:
                print(f"[CallSession {self.call_id}] audio model {HEARING_MODEL} error: {e}", flush=True)
            # таймаут/шум у omni — не повод молчать: тот же кусок идёт в
            # транскрипционный путь, он надёжнее и отвечает быстрее
            try:
                return self._transcribe_wav(wav, headers)
            except Exception as e:
                print(f"[CallSession {self.call_id}] fallback transcription error: {e}", flush=True)
            if not self.stt_failure_reported:
                self.stt_failure_reported = True
                self.send_json({"event": "call_hearing_failed", "call_id": self.call_id,
                                "user_id": self.user_id, "is_group": self.is_group,
                                "reason": "Configured audio model failed; check call-bridge.log"})
            return ""
        return self._transcribe_wav(wav, headers)

    def _transcribe_wav(self, wav, headers):
        """Транскрипционный путь (whisper и совместимые): надёжнее чат-моделей.

        Сначала пробуем настроенную модель, затем рабочие транскрипционные
        модели шлюза: не все шлюзы принимают одну и ту же модель для
        распознавания и для чата. whisper-1 оставлен последним — на plusvibe
        он есть в каталоге, но /audio/transcriptions его не обслуживает.
        Рабочую модель запоминаем, чтобы не биться в нерабочую на каждой реплике.
        """
        global _stt_working_model
        with _stt_lock:
            working = _stt_working_model
        models = [m for m in (working, HEARING_MODEL, "whisper-large-v3-turbo",
                              "gpt-4o-mini-transcribe", "whisper-1", "openai/whisper-1")
                  if m and "omni" not in m.lower() and "gemini" not in m.lower()]
        seen = set()
        stop_models = False
        # Общий бюджет: шесть моделей по две попытки по 15 с держали
        # process_lock до трёх минут, и вся речь за это время терялась.
        deadline = time.monotonic() + 25.0
        for model in models:
            if model in seen:
                continue
            seen.add(model)
            if time.monotonic() >= deadline:
                stop_models = True
                break
            # 5xx у шлюза — временная беда, повторяем; 4xx — модель не подходит
            for attempt in (1, 2):
                if time.monotonic() >= deadline:
                    stop_models = True
                    break
                try:
                    files = {"file": ("audio.wav", wav, "audio/wav")}
                    data = {"model": model, "language": HEARING_LANGUAGE}
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        stop_models = True
                        break
                    res = self.http.post(f"{HEARING_BASE_URL}/audio/transcriptions",
                                        headers=headers, files=files, data=data, timeout=min(15, remaining))
                    if res.status_code == 200:
                        payload = res.json()
                        if _embedded_billing_failure(payload):
                            return self._hearing_account_unavailable()
                        text = payload.get("text") if isinstance(payload, dict) else None
                        if not isinstance(text, str) or payload.get("error"):
                            # Отсутствие поля text — некорректный ответ. Пустая строка — тишина.
                            break
                        with _stt_lock:
                            _stt_working_model = model
                        self.stt_failure_reported = False
                        # whisper на шуме/музыке выдаёт «[BLANK_AUDIO]» и
                        # галлюцинации: в LLM это уходить не должно
                        return "" if _is_speechless(text) else text
                    print(f"[CallSession {self.call_id}] STT {model} -> HTTP {res.status_code}: "
                          f"{res.text[:200]}", flush=True)
                    # 401/402 и биллинговый 403 относятся к ключу, а не к
                    # модели: перебор ещё пяти моделей тем же ключом — это
                    # минуты ожидания в process_lock и потерянная реплика.
                    if _billing_refusal(res.status_code, res.text):
                        return self._hearing_account_unavailable()
                    if res.status_code >= 500 and attempt == 1:
                        time.sleep(0.3)
                        continue
                    break
                except Exception as e:
                    print(f"[CallSession {self.call_id}] STT {model} error "
                          f"(attempt {attempt}): {e}", flush=True)
                    # Сеть/таймаут не зависит от модели: перебор остальных
                    # пяти — это ещё несколько минут под process_lock.
                    if isinstance(e, (requests.exceptions.ConnectionError,
                                      requests.exceptions.Timeout)) \
                            or "timed out" in str(e).lower():
                        stop_models = True
                        break
                    if attempt == 1:
                        time.sleep(0.3)
                        continue
                    break
            if stop_models:
                break
        if not self.stt_failure_reported:
            self.stt_failure_reported = True
            self.send_json({"event": "call_hearing_failed", "call_id": self.call_id,
                            "user_id": self.user_id, "is_group": self.is_group,
                            "reason": "All configured speech-to-text models failed; check call-bridge.log"})
        return ""

    def set_state(self, mood="", residue="", around=None):
        self.mood = mood or ""
        self.residue = residue or ""
        if around is not None:
            self.around = around or ""
        self.system_prompt = build_system_prompt(
            self.caller_name, self.caller_context, self.mood, self.residue,
            self.group_title, self.around, self.is_outgoing)
        self.prompt_built_at = time.monotonic()

    def _record_transcript_turn(self, speaker, text):
        with self._close_lock:
            if self.closed:
                return False
            self.turns.append({"who": speaker, "text": text.strip()})
            if len(self.turns) > 500:
                del self.turns[:-500]
            return True

    def send_transcript(self):
        """Отдаёт Java расшифровку звонка: он положит её в память и отношения."""
        with self._transcript_lock:
            if self.transcript_sent or not self.turns:
                return
            try:
                sent = self.send_json({
                    "event": "group_transcript" if self.is_group else "call_transcript",
                    "call_id": self.call_id,
                    "user_id": 0 if self.is_group else self.user_id,
                    "chat_id": self.user_id if self.is_group else 0,
                    "duration_seconds": int(time.monotonic() - self.started_at),
                    # копия: последняя реплика может дописываться из другого
                    # потока прямо во время json.dumps
                    "turns": list(self.turns),
                })
                if not sent:
                    # сокет закрыт или отправка сорвалась: флаг не ставим, чтобы
                    # повторный close() (остановка, reap) попробовал ещё раз
                    print(f"[CallSession {self.call_id}] transcript not delivered", flush=True)
                    return
                # флаг ставим только после того, как строка ушла: иначе _shutdown
                # считал бы расшифровку отправленной ещё до отправки и обрывал её
                self.transcript_sent = True
                print(f"[CallSession {self.call_id}] transcript sent ({len(self.turns)} turns)", flush=True)
            except Exception as e:
                print(f"[CallSession {self.call_id}] transcript send error: {e}", flush=True)

    def refresh_prompt_if_stale(self):
        """Правки промптов и свежая память подхватываются и посреди длинного звонка."""
        if time.monotonic() - self.prompt_built_at < 600:
            return
        try:
            fresh = build_system_prompt(self.caller_name, self.caller_context, self.mood,
                                        self.residue, self.group_title, self.around, self.is_outgoing)
            if fresh.strip():
                self.system_prompt = fresh
                self.prompt_built_at = time.monotonic()
        except Exception as e:
            print(f"[CallSession {self.call_id}] prompt refresh failed: {e}", flush=True)

    def _user_content(self, caller_text, generation=None):
        """Помечает перебивание, чтобы модель понимала, на что отвечает."""
        user_content = caller_text
        # interrupted и current_bot_text крутит аудио-поток под self.lock —
        # читаем/снимаем флаг под тем же локом, иначе пометка уедет не в свой ход
        with self.lock:
            if not self.active or (generation is not None and generation != self.speech_generation):
                return None
            interrupted = self.interrupted
            interrupted_text = self.current_bot_text
            self.interrupted = False
        if interrupted:
            if interrupted_text:
                user_content = (f"[The caller started speaking during your reply. They may have heard only part "
                                f"of this phrase: \"{interrupted_text}\"]: {caller_text}")
            # флаг сняли всегда: иначе пометка о перебивании уехала бы в
            # следующий, уже не связанный с ней ответ
        return user_content

    def _payload(self, messages, stream=False):
        payload = {
            "model": LLM_MODEL,
            "temperature": LLM_TEMPERATURE,  # из конфига, как в переписке
            "max_tokens": CALL_LLM_MAX_TOKENS,
            # стабильный id звонка: провайдер переиспользует кэш промпта
            "session_id": self.llm_session,
            "messages": messages,
        }
        if stream:
            payload["stream"] = True
        return payload

    def _remember_dialogue(self, caller_text, reply):
        self.dialog_history.append({"role": "user", "content": caller_text})
        self.dialog_history.append({"role": "assistant", "content": reply})
        if len(self.dialog_history) > self.max_history:
            self.dialog_history = self.dialog_history[-self.max_history:]

    @staticmethod
    def _is_silence(text):
        return re.fullmatch(r"\s*\[SILENCE\][.!…\s]*", text, re.IGNORECASE) is not None

    def _ensure_tts_worker(self):
        if self.tts_thread is not None and self.tts_thread.is_alive():
            return
        self.tts_stop.clear()
        self.tts_thread = threading.Thread(
            target=self._tts_worker, daemon=True,
            name=f"call-tts-{self.call_id}")
        self.tts_thread.start()

    def _tts_worker(self):
        """Синтезирует фразы по одной, пока модель ещё дописывает ответ."""
        while not self.tts_stop.is_set() and self.active:
            try:
                sentence, generation, delivered = self.tts_queue.get(timeout=0.2)
            except queue.Empty:
                continue
            try:
                # Обе ветки одинаково проверяют поколение до и после синтеза.
                delivered.set_result(self.speak_reply(sentence, generation))
            except Exception as error:
                print(f"[CallSession {self.call_id}] TTS worker error: {error}", flush=True)
                delivered.set_result(False)
            finally:
                self.tts_queue.task_done()

    def _drop_tts_queue(self):
        while True:
            try:
                _, _, delivered = self.tts_queue.get_nowait()
            except queue.Empty:
                return
            delivered.set_result(False)
            self.tts_queue.task_done()

    def respond(self, caller_text, generation=None):
        """Ответ на реплику: поток модели + синтез первых фраз без ожидания."""
        # Поколение передаёт process_utterance: если реплику уже погасили
        # (перебивание или переполнение очереди), отвечать на неё поздно.
        # Без этого respond захватывал бы НОВОЕ поколение и озвучивал старый
        # текст (между проверкой в process_utterance и этим вызовом).
        if generation is None:
            generation = self.speech_generation
        elif generation != self.speech_generation:
            return ""
        self.refresh_prompt_if_stale()
        # Прошлую реплику больше не «перебивают»: если человек заговорит
        # сейчас, она ещё ничего не сказала в этом ответе.
        self.thinking = True
        try:
            # Снимаем флаг перебивания один раз на обе попытки. В истории
            # сохраняем слова человека без служебного описания.
            user_content = self._user_content(caller_text, generation)
            if user_content is None:
                return ""
            streamed = self.generate_reply_streaming(user_content, generation)
            if generation != self.speech_generation or not self.active:
                return ""
            if streamed is not None:
                if self._is_silence(streamed):
                    self._remember_dialogue(caller_text, "[SILENCE]")
                    return ""
                if streamed.strip():
                    self._remember_dialogue(caller_text, streamed.strip())
                return streamed
            # Провайдер не умеет stream или он сломался — обычный путь.
            reply = self.generate_reply(user_content)
            if generation != self.speech_generation or not self.active:
                return ""
            if self._is_silence(reply):
                self._remember_dialogue(caller_text, "[SILENCE]")
                return ""
            if reply and reply.strip():
                if not self.speak_reply(reply, generation):
                    return ""
                self._remember_dialogue(caller_text, reply.strip())
            return reply
        finally:
            self.thinking = False

    def generate_reply_streaming(self, caller_text, generation=None):
        """Потоковый ответ. Возвращает полный текст или None, если не вышло."""
        # Поколение приходит из respond и относится к началу реплики: если её
        # перебили уже после проверки в respond (например, пока перечитывались
        # промпты), поток не должен захватить новое поколение и озвучить старый
        # ответ своими же enqueue_tts.
        if generation is None:
            generation = self.speech_generation
        elif generation != self.speech_generation:
            return None
        system = self.system_prompt or FALLBACK_PROMPT
        messages = [{"role": "system", "content": system}]
        for h in self.dialog_history[-self.max_history:]:
            messages.append(h)
        messages.append({"role": "user", "content": caller_text})
        # Поток идёт текущим ключом: если он отказал, ответ подхватит
        # generate_reply, который перебирает ключи и доберётся до живого.
        key_order = LLM_KEYS.order()
        if not key_order:
            print(f"[CallSession {self.call_id}] все ключи модели остывают — реплика пропущена", flush=True)
            return None
        key_index = key_order[0]
        headers = {**_auth_headers(LLM_KEYS.key(key_index)), "Content-Type": "application/json"}
        receipts = []

        def queue_sentence(sentence):
            receipts.append((sentence, self._enqueue_tts(sentence, generation)))

        def partial_or_retry():
            # Повтор допустим только до первой поставленной в очередь фразы.
            # Оборванное последнее слово нельзя озвучить или записать в историю.
            if not receipts:
                return None
            complete = " ".join(sentence for sentence, _ in receipts)
            return self._delivered_reply(complete, receipts, generation)

        full = []
        buf = ""
        finished = False
        # Шлюз мог проигнорировать stream и ответить обычным completions:
        # тогда content лежит в message, а не в delta. Без этого запасного
        # чтения ответа не было бы вовсе — ни звука, ни реплики в памяти.
        fallback_reply = ""
        try:
            with self.http.post(f"{LLM_BASE_URL}/chat/completions", headers=headers,
                           json=self._payload(messages, True), stream=True,
                           timeout=(5, 20)) as res:
                if res.status_code != 200:
                    print(f"[CallSession {self.call_id}] LLM stream -> HTTP {res.status_code}: "
                          f"{res.text[:160]}", flush=True)
                    if _billing_refusal(res.status_code, res.text):
                        LLM_KEYS.mark_dead(key_index)
                        print(f"[CallSession {self.call_id}] ключ модели #{key_index + 1} отказал — "
                              f"следующая реплика пойдёт другим", flush=True)
                    return None
                # SSE всегда в UTF-8, а requests для text/event-stream может
                # выбрать ISO-8859-1, если сервер не прислал charset.
                for raw in res.iter_lines():
                    if generation != self.speech_generation:
                        # её перебили: остаток ответа уже не нужен
                        break
                    if not raw:
                        continue
                    line = raw.decode("utf-8") if isinstance(raw, bytes) else raw
                    line = line.strip()
                    event_data = line.startswith("data:")
                    if event_data:
                        line = line[5:].strip()
                    if line == "[DONE]":
                        finished = True
                        break
                    if not line or line.startswith(":"):
                        continue
                    try:
                        obj = json.loads(line)
                    except ValueError:
                        # Повреждённая дельта могла содержать часть слова или отрицание.
                        if event_data:
                            return partial_or_retry()
                        continue
                    if not isinstance(obj, dict):
                        continue
                    if _embedded_billing_failure(obj):
                        LLM_KEYS.mark_dead(key_index)
                        return partial_or_retry()
                    choice = _first_choice(obj)
                    if _failed_completion(obj, choice):
                        return partial_or_retry()
                    if not choice:
                        continue
                    if choice.get("finish_reason"):
                        finished = True
                    LLM_KEYS.mark_ok(key_index)
                    message = choice.get("message")
                    message_content = message.get("content") if isinstance(message, dict) else None
                    if isinstance(message_content, str) and message_content and not fallback_reply:
                        fallback_reply = message_content
                    packet = choice.get("delta")
                    delta = packet.get("content") if isinstance(packet, dict) else None
                    if not isinstance(delta, str) or not delta:
                        continue
                    full.append(delta)
                    buf += delta
                    # отказ политики может прийти в потоке: не озвучиваем его,
                    # как только увидели маркер — остальное тоже молчание
                    if "could not be submitted" in buf or "Prohibited Use policy" in buf:
                        break
                    while True:
                        # Граница сетевого фрагмента не является концом фразы:
                        # следом может прийти цифра после точки или ещё один «!».
                        m = re.search(r"[.!?…]+(?=\s)", buf)
                        if not m:
                            break
                        end = m.end()
                        sentence = buf[:end].strip()
                        buf = buf[end:].lstrip()
                        if sentence and not self._is_silence(sentence):
                            queue_sentence(sentence)
                    # Граница пакета часто проходит посреди слова. Оставляем его начало
                    # в буфере, чтобы синтезатор получил слово целиком со следующим пакетом.
                    while len(buf) > 220:
                        split = buf.rfind(" ", 0, 221)
                        if split <= 0:
                            split = buf.find(" ", 220)
                        if split <= 0:
                            break
                        sentence = buf[:split].strip()
                        buf = buf[split:].lstrip()
                        if sentence and not self._is_silence(sentence):
                            queue_sentence(sentence)
                reply = "".join(full).strip()
                if not reply and fallback_reply.strip():
                    # не-SSE ответ: произносим его целиком, как обычную реплику
                    reply = fallback_reply.strip()
                    buf = reply
                if not reply:
                    # Пустой SSE (включая один [DONE]) не дал реплики.
                    # None включает обычный запрос, а явный [SILENCE] остаётся тишиной.
                    return None
                if "could not be submitted" in reply or "Prohibited Use policy" in reply:
                    # отказ: гасим поколением ВСЁ её звучание — и очередь фраз,
                    # и уже синтезированный звук в out_queue, — иначе отказ
                    # договаривал вслух
                    print(f"[CallSession {self.call_id}] LLM stream policy refusal", flush=True)
                    with self.lock:
                        if generation == self.speech_generation:
                            self.speech_generation += 1
                            self._drop_tts_queue()
                            self.bot_is_speaking = False
                            self.speech_ends_at = 0.0
                            self._clear_outbound()
                    return ""
                if full and not finished:
                    return partial_or_retry()
                if (buf.strip() and generation == self.speech_generation
                        and not self._is_silence(buf)):
                    queue_sentence(buf.strip())
                return self._delivered_reply(reply, receipts, generation)
        except Exception as e:
            print(f"[CallSession {self.call_id}] LLM stream error: {e}", flush=True)
            return partial_or_retry()

    def generate_reply(self, caller_text):
        self.refresh_prompt_if_stale()
        system = self.system_prompt or FALLBACK_PROMPT
        messages = [{"role": "system", "content": system}]
        for h in self.dialog_history[-self.max_history:]:
            messages.append(h)
        messages.append({"role": "user", "content": caller_text})
        payload = self._payload(messages, False)

        last_error = ""
        key_order = LLM_KEYS.order()
        if not key_order:
            print(f"[CallSession {self.call_id}] все ключи модели остывают (call kept)", flush=True)
            return ""
        # С одним ключом — до трёх попыток, как раньше (сеть, 5xx). С
        # несколькими важнее перебор: отказ по балансу повтором не лечится.
        attempts_per_key = 3 if len(key_order) == 1 else 1
        stop = False
        for key_index in key_order:
            headers = {**_auth_headers(LLM_KEYS.key(key_index)), "Content-Type": "application/json"}
            for attempt in range(1, attempts_per_key + 1):
                try:
                    res = self.http.post(f"{LLM_BASE_URL}/chat/completions",
                                    headers=headers, json=payload, timeout=20)
                    if res.status_code == 200:
                        data = res.json()
                        if _embedded_billing_failure(data):
                            LLM_KEYS.mark_dead(key_index)
                            last_error = "account unavailable"
                            break
                        choice = _first_choice(data)
                        if not choice or _failed_completion(data, choice):
                            last_error = "missing or incomplete reply"
                            continue
                        reply = (choice.get("message", {}).get("content") or "").strip()
                        if not reply:
                            # модель вернула только размышления — это не ответ для голоса
                            last_error = "empty content"
                            continue
                        # Google иногда отвечает 200 с текстом-отказом фильтра
                        if "could not be submitted" in reply or "Prohibited Use policy" in reply:
                            print(f"[CallSession {self.call_id}] LLM policy refusal, retrying", flush=True)
                            last_error = "policy refusal"
                            continue
                        LLM_KEYS.mark_ok(key_index)
                        return reply
                    last_error = f"HTTP {res.status_code}: {res.text[:200]}"
                    print(f"[CallSession {self.call_id}] LLM attempt {attempt} -> {last_error}", flush=True)
                    if _billing_refusal(res.status_code, res.text):
                        LLM_KEYS.mark_dead(key_index)
                        print(f"[CallSession {self.call_id}] ключ модели #{key_index + 1} отказал — "
                              f"беру следующий", flush=True)
                        break
                    # 400/401/403/404 повторять бессмысленно, но и обрывать звонок нельзя
                    if res.status_code in (400, 401, 403, 404):
                        stop = True
                        break
                except Exception as e:
                    last_error = str(e)
                    print(f"[CallSession {self.call_id}] LLM attempt {attempt} error: {e}", flush=True)
                if attempt < attempts_per_key:
                    time.sleep(0.4 * attempt)
            if stop:
                break
        print(f"[CallSession {self.call_id}] LLM gave up: {last_error} (call kept)", flush=True)
        return ""

    def speak_reply(self, text, generation=None):
        if generation is None:
            generation = self.speech_generation
        if generation != self.speech_generation or not self.active:
            return False
        self.tts_pending = True
        try:
            audio = self.synthesize(text)
            if not audio or generation != self.speech_generation or not self.active:
                return False
            if not self.enqueue_speech(audio, generation):
                return False
            with self.lock:
                if generation != self.speech_generation or not self.active:
                    return False
                self.current_bot_text = text
                self.bot_is_speaking = True
                return True
        except Exception as e:
            print(f"[CallSession {self.call_id}] TTS error: {e}", flush=True)
            return False
        finally:
            self.tts_pending = False

    def synthesize(self, text):
        """Синтез голоса в WAV. Поддерживает fish и openai-совместимый эндпоинт."""
        if VOICE_PROVIDER == "fish":
            payload = {"text": text, "reference_id": VOICE_NAME,
                       "format": "wav" if VOICE_FORMAT.lower() == "pcm" else VOICE_FORMAT}
            headers = {
                **_auth_headers(VOICE_API_KEY),
                "Content-Type": "application/json",
            }
            # Fish требует заголовок model: без него платный ключ отвечает 402
            # даже когда на счёте есть кредит.
            if VOICE_MODEL:
                headers["model"] = VOICE_MODEL
            url = f"{VOICE_BASE_URL}/tts"
        else:
            payload = {
                "model": VOICE_MODEL,
                "voice": VOICE_NAME,
                "input": text,
                "response_format": VOICE_FORMAT,
            }
            if VOICE_LANGUAGE:
                payload["language"] = VOICE_LANGUAGE
            if VOICE_SPEED:
                payload["speed"] = VOICE_SPEED
            headers = {
                **_auth_headers(VOICE_API_KEY),
                "Content-Type": "application/json",
            }
            url = f"{VOICE_BASE_URL}/audio/speech"

        try:
            res = self.http_tts.post(url, headers=headers, json=payload, timeout=30)
            if res.status_code == 200 and res.content:
                body = res.content
                if body[:4] == b"RIFF":
                    return body
                # response_format=pcm — это сырые 24-кГц моно-отсчёты. Их
                # надо обернуть в WAV до soundfile; mp3/ogg трогать нельзя,
                # даже если формат в конфиге указан как pcm (шлюз мог его
                # проигнорировать) — их пробуем читать как контейнер.
                # 200 с текстом/JSON — это ошибка шлюза, а не звук: раньше
                # её оборачивали как PCM и в трубке звучал громкий шум.
                content_type = (res.headers.get("content-type") or "").lower()
                if "json" in content_type or "text/" in content_type \
                        or _looks_like_text(body):
                    print(f"[CallSession {self.call_id}] TTS returned a text body: "
                          f"{body[:200]!r}", flush=True)
                    return None
                if VOICE_FORMAT.lower() == "pcm" and not body.startswith(b"OggS") \
                        and not _looks_like_mp3(body):
                    return _pcm_as_wav(body)
                # Шлюз может проигнорировать response_format и вернуть mp3/ogg
                # вместо wav. Java-путь (VoiceGenerator) такие контейнеры
                # разбирает, а мост раньше отбрасывал их молча — и в трубке
                # была тишина при живом голосе в чате. Пробуем раскодировать.
                try:
                    sf.read(io.BytesIO(body), dtype="int16", always_2d=True)
                    return body
                except Exception:
                    print(f"[CallSession {self.call_id}] TTS returned an undecodable "
                          f"{len(body)}-byte body ({body[:12]!r})", flush=True)
                    return None
            print(f"[CallSession {self.call_id}] TTS {VOICE_PROVIDER} -> HTTP "
                  f"{res.status_code}: {res.text[:200]}", flush=True)
        except Exception as e:
            print(f"[CallSession {self.call_id}] TTS {VOICE_PROVIDER} error: {e}", flush=True)
        return None

    def close(self):
        # идемпотентно: _shutdown, reap_dead_session и discard_call могут
        # прийти одновременно, и второй проход не должен слать расшифровку
        # повторно или гасить чужие ресурсы
        with self._close_lock:
            already = self.closed
            self.closed = True
            self.active = False
        if already:
            self.send_transcript()
            return
        self.bot_is_speaking = False
        self.speech_ends_at = 0.0
        self.out_stop.set()
        self.tts_stop.set()
        self._drop_tts_queue()
        self._clear_outbound()
        self.send_transcript()
        self.stop_camera()
        for session in (getattr(self, "http", None), getattr(self, "http_tts", None)):
            try:
                if session is not None:
                    session.close()
            except Exception:
                pass

def on_frames_callback(chat_id, mode, device, frames):
    # PLAYBACK — это то, что слышим мы (голос собеседника). CAPTURE — её
    # собственный голос; если его тоже считать речью, она будет перебивать сама
    # себя и замолкать на полуслове.
    if mode != ntgcalls.StreamMode.PLAYBACK:
        return
    # В PLAYBACK приходят и кадры чужой камеры (видеозвонок группы): это
    # картинка, а не звук, и RMS по ней принял бы видео за речь. Слушаем
    # только аудиоустройства; входящий звук у ntgcalls идёт в слот микрофона.
    if device not in (ntgcalls.StreamDevice.MICROPHONE, ntgcalls.StreamDevice.SPEAKER):
        return
    session = active_calls.get(chat_id)
    if session and frames:
        for f in frames:
            try:
                if f.data:
                    session.add_audio_frame(f.data)
            except Exception as e:
                print(f"[CallBridge] frame error: {e}", flush=True)

def on_signaling_callback(chat_id, data):
    session = active_calls.get(chat_id)
    # У групповых звонков в этой сборке TDLib нет запроса «переслать сигналинг»:
    # соединение поднимается целиком через JoinGroupCall. Пересылать нечего —
    # Java такое событие только проигнорирует.
    if session and session.is_group:
        return
    if session and session.sock:
        try:
            # send_json блокируется до 5 с: с event loop не шлём (см. _send_pool)
            _send_json_bg(session, {
                "event": "send_signaling",
                "call_id": session.call_id,
                "data": base64.b64encode(data).decode('ascii')
            })
        except Exception as e:
            print(f"[CallBridge] signaling forward error: {e}", flush=True)

def on_stream_end_callback(chat_id, stream_type, device):
    # когда бот закончил проигрывать свой голос — он больше не «говорит»,
    # иначе любая следующая фраза собеседника считалась бы перебиванием
    session = active_calls.get(chat_id)
    if session and stream_type == ntgcalls.StreamType.AUDIO and device == ntgcalls.StreamDevice.MICROPHONE:
        # её голос шлётся кадрами в MICROPHONE (SPEAKER — это входящий поток
        # собеседника): конец её потока = она больше не говорит
        session.bot_is_speaking = False

def reap_dead_session(session, reason):
    """Сессия умерла, но сокет жив: гасим её сами, иначе потоки и WebRTC
    остаются в active_calls навсегда (сокет вечно не закроется сам)."""
    if session is None:
        return
    with active_calls_lock:
        if active_calls.get(session.user_id) is not session:
            return   # её уже заменили или закрыли — не лезем
        active_calls.pop(session.user_id, None)
    print(f"[CallSession {session.call_id}] reaped: {reason}", flush=True)
    session.close()
    # звонок жил — WebRTC поднимался: гасим нативный объект, иначе он висит
    # до следующего звонка этому же user_id
    _stop_rtc(session)

def on_connection_change_callback(chat_id, info):
    # Диагностика: без этого «failed to connect» на стороне Telegram виден
    # только как молчание, и непонятно, где оборвалось — сигналинг или ICE.
    session = active_calls.get(chat_id)
    state = getattr(info, "state", info)
    name = getattr(state, "name", str(state))
    if session is not None:
        print(f"[CallSession {session.call_id}] connection state: {name}", flush=True)
        # Пока сессия не создала свой WebRTC-объект, событие по этому user_id
        # может принадлежать прошлому соединению: setup_call новой сессии как
        # раз гасит его через rtc.stop(uid). Принять это CLOSED/FAILED за
        # событие нового звонка — значит молча убить его в момент рукопожатия.
        if not session.rtc_ready:
            return
        # FAILED/TIMEOUT — не «человек положил трубку», а мы не смогли
        # соединиться. Сообщаем Java, чтобы она знала правду и не думала,
        # что разговор состоялся.
        if name in ("FAILED", "TIMEOUT") and not session.failure_reported:
            session.failure_reported = True
            # send_json блокируется до 5 с: с event loop не шлём (см. _send_pool)
            _send_json_bg(session, {
                "event": "call_failed",
                "call_id": session.call_id,
                "user_id": chat_id,
                "reason": "WebRTC connection " + name.lower(),
            })
        # CLOSED — собеседник положил трубку. Транскрипт уходит как обычно
        # (send_transcript внутри close), а сама сессия гасится сразу:
        # раньше она ждала, пока Java закроет сокет, и на полумёртвом
        # сокете оставалась в active_calls навсегда.
        if name == "CLOSED" and not session.reaped:
            session.reaped = True
            # close() внутри reap ходит в сеть — с event loop только в пул
            try:
                loop.call_soon_threadsafe(_send_pool.submit,
                                          reap_dead_session, session, "WebRTC CLOSED")
            except RuntimeError:
                pass
    else:
        print(f"[CallBridge] connection state for {chat_id}: {name}", flush=True)

rtc.on_frames(on_frames_callback)
rtc.on_signaling_data(on_signaling_callback)
rtc.on_stream_end(on_stream_end_callback)
rtc.on_connection_change(on_connection_change_callback)

MAX_LINE = 1 << 20  # 1 МБ: строка протокола длиннее — мусор, а не данные


def handle_client(conn):
    sessions_here = []
    # Читаем сырым recv под select, а не conn.makefile(): SocketIO запоминает
    # первый таймаут и после него НАВСЕГДА отвечает "cannot read from timed out
    # object". send_json ставит общесокетный таймаут на время отправки, и одно
    # такое окно, совпавшее с чтением, убивало соединение вместе со всеми
    # звонками на нём. recv таймаута не боится — его просто повторяем.
    buffer = b""
    # Сколько подряд секунд чтение не приносило ни байта. Когда Java умерла
    # жёстко (kill -9, без FIN), сокет не закрыт и не отвечает никогда: без
    # предела поток и его сессии висели бы в active_calls навсегда.
    silent_seconds = 0.0
    try:
        while True:
            try:
                ready, _, _ = select.select([conn], [], [], 1.0)
            except (OSError, ValueError):
                # сокет закрыли из другого потока
                break
            if not ready:
                silent_seconds += 1.0
                # Молчащий сокет — норма для долгого звонка: после рукопожатия
                # сигналинг по нему не идёт, а разговор может длиться час.
                # Смерть Java-процесса видна как EOF (recv вернул b""), поэтому
                # сторож нужен только сокету без живых звонков, который иначе
                # висел бы вечно (например, Java открыла сокет и уснула).
                if silent_seconds >= 1500 and not any(s.active for s in sessions_here):
                    print("[bridge] client silent for 25+ min without live calls — treating as dead", flush=True)
                    break
                continue
            try:
                chunk = conn.recv(65536)
            except socket.timeout:
                # таймаут отправки из другого потока: не конец связи
                silent_seconds += 1.0
                continue
            if not chunk:
                break
            silent_seconds = 0.0
            buffer += chunk
            while b"\n" in buffer:
                raw, buffer = buffer.split(b"\n", 1)
                # Строка длиннее предела — это не протокол, а мусор: разбор
                # обрезанного куска рассинхронизировал бы парсинг и следующий
                # обрывок уехал бы отдельным «запросом».
                if len(raw) > MAX_LINE:
                    raise ConnectionError("protocol line exceeds MAX_LINE")
                line = raw.decode("utf-8").strip()
                if line and _handle_line(conn, line, sessions_here) is False:
                    return
            if len(buffer) > MAX_LINE:
                raise ConnectionError("protocol line exceeds MAX_LINE")
    except UnicodeDecodeError as e:
        print(f"[bridge] client stream broken (encoding): {e}", flush=True)
    except (ConnectionResetError, BrokenPipeError, OSError):
        # Java закрыл сокет раньше, чем мы дочитали: это штатный конец звонка,
        # а не сбой моста. ConnectionError — наш собственный сигнал о
        # переросшей строке протокола, сюда же.
        pass
    finally:
        # Java закрыл сокет (звонок завершён) — гасим связанные сессии,
        # иначе они остаются висеть в active_calls и держат WebRTC.
        # Гасим только ту, что всё ещё числится активной: устаревшую уже закрыли
        # при замене, и _stop_rtc по её user_id уронил бы WebRTC нового звонка
        # тому же пользователю.
        for session in sessions_here:
            with active_calls_lock:
                if active_calls.get(session.user_id) is not session:
                    continue
                active_calls.pop(session.user_id, None)
            session.close()
            _stop_rtc(session)
        # дескрипторы протекали при каждом переподключении Java
        try:
            conn.close()
        except Exception:
            pass


def _run_async(coro, label):
    """
    Планирует корутину в общем цикле и обязательно забирает её исключение.
    <p>
    Без add_done_callback исключение из future остаётся «никем не полученным»,
    и Python печатает длинный traceback. А после завершения звонка ntgcalls
    законно отвечает ConnectionNotFound — это не сбой, а «соединения уже нет».
    """
    future = asyncio.run_coroutine_threadsafe(coro, loop)

    def _done(f):
        # .exception() обязателен: он помечает исключение полученным, иначе
        # Python печатает «Future exception was never retrieved» при сборке мусора
        try:
            error = f.exception()
        except Exception as e:  # отменённая задача
            print(f"[CallBridge] {label} cancelled: {e}", flush=True)
            return
        if error is None:
            return
        if isinstance(error, ntgcalls.ConnectionNotFound):
            # соединение уже закрыто — нормальный конец звонка
            print(f"[CallBridge] {label}: connection already closed", flush=True)
        else:
            print(f"[CallBridge] {label} error: {error}", flush=True)

    future.add_done_callback(_done)
    return future


def _stop_rtc(session):
    """Гасит WebRTC. Ошибку «соединения нет» глушим: это обычный конец звонка."""
    if session is None:
        return
    was_ready = session.rtc_ready
    session.rtc_ready = False
    session.out_stop.set()
    session._clear_outbound()
    if not was_ready:
        # WebRTC так и не поднялся: rtc.stop по несуществующему соединению
        # роняет нативную библиотеку — зовём только для живых звонков
        return
    uid = session.user_id

    async def stop_call():
        with active_calls_lock:
            current = active_calls.get(uid)
            if current is not None and current is not session:
                return
        try:
            await rtc.stop(uid)
        except ntgcalls.ConnectionNotFound:
            pass
        except Exception:
            pass

    _run_async(stop_call(), f"stop {uid}")


def _owns_call(session):
    # Нативный мост адресует звонок по собеседнику, а не по call_id.
    # После каждого ожидания этим же адресом уже может владеть новый звонок.
    with active_calls_lock:
        return session.active and active_calls.get(session.user_id) is session


def _handle_line(conn, line, sessions_here):
    try:
        req = json.loads(line)
        action = req.get("action")

        if action == "connect_call":
            call_id = req["call_id"]
            user_id = req["user_id"]
            key = base64.b64decode(req["encryption_key"])
            servers_json = req.get("servers", [])

            rtc_servers = []
            for s in servers_json:
                peer_tag = base64.b64decode(s["peer_tag"]) if s.get("peer_tag") else None
                rtc_servers.append(ntgcalls.RTCServer(
                    s["id"], s["ip"], s.get("ipv6", ""), s["port"],
                    s.get("username", ""), s.get("password", ""),
                    s.get("turn", False), s.get("stun", False), s.get("tcp", False),
                    peer_tag
                ))

            # Повторный connect_call по тому же пользователю (Telegram прислал
            # новый Ready) не должен плодить соединения: старый гасим.
            # Замена — под ОДНИМ локом: pop и insert в разных секциях оставляли
            # окно, где две конкурентные замены создавали две сессии, и одна
            # оставалась с живым нативным звонком и outbound-потоком
            print(f"[CallBridge] Connecting P2P call {call_id} for user {user_id} "
                  f"with {len(rtc_servers)} servers...", flush=True)
            caller_name = req.get("caller_name", "") or ""
            caller_context = req.get("caller_context", "") or ""
            # что уже согласовано с сервером Telegram: версии библиотеки, можно
            # ли P2P и параметры новых версий сигналинга. Не выдумываем их сами.
            versions = [str(v) for v in (req.get("versions") or [])
                        if v is not None and str(v).strip()] or ["8.0.0", "9.0.0", "12.0.0", "13.0.0"]
            p2p_allowed = bool(req.get("p2p_allowed", True))
            custom_parameters = (req.get("custom_parameters") or "").strip() or None
            session = CallSession(call_id, user_id, bool(req.get("is_outgoing", False)), conn,
                                  caller_name=caller_name, caller_context=caller_context,
                                  around=req.get("around", "") or "")
            session.set_state(req.get("mood", "") or "", req.get("residue", "") or "",
                              req.get("around", "") or "")
            print(f"[CallBridge] call {call_id}: caller={caller_name or user_id}, "
                  f"prompt {len(session.system_prompt)} chars", flush=True)
            with active_calls_lock:
                previous = active_calls.get(user_id)
                active_calls[user_id] = session
            # close() шлёт расшифровку в сокет и ждёт ffmpeg: под общим локом
            # это останавливало бы разбор всех остальных звонков на секунды
            if previous is not None and previous is not session:
                print(f"[CallBridge] call {call_id}: closing previous session for {user_id}", flush=True)
                previous.close()
                _stop_rtc(previous)
            sessions_here.append(session)

            # параметры захвачены через default-аргументы: иначе следующая
            # итерация цикла перезапишет user_id/key/rtc_servers, и звонок
            # уйдёт не тому или с чужим ключом
            async def setup_call(uid=user_id, k=key, srvs=rtc_servers, sess=session,
                                 vers=versions, allow_p2p=p2p_allowed, custom=custom_parameters):
                try:
                    # Все вызовы ntgcalls асинхронные: их обязательно нужно
                    # дождаться. Без await работа идёт «когда-нибудь», порядок
                    # теряется, а ошибки не видно — именно из-за этого звонок
                    # мог уйти в «failed to connect».
                    if not _owns_call(sess):
                        return
                    try:
                        await rtc.stop(uid)
                    except ntgcalls.ConnectionNotFound:
                        pass
                    await asyncio.sleep(0.2)
                    for attempt in range(5):
                        if not _owns_call(sess):
                            return
                        try:
                            await rtc.create_p2p_call(uid)
                            break
                        except Exception:
                            if attempt == 4:
                                raise
                            await asyncio.sleep(0.25 * (attempt + 1))
                    # Нативный объект звонка создан уже здесь. Флаг ставим
                    # сразу, а не после connect_p2p: иначе сбой skip_exchange
                    # или connect оставлял объект, который _stop_rtc считал
                    # несуществующим, и соединение жило до следующего звонка
                    # тому же пользователю.
                    sess.rtc_ready = True
                    if not _owns_call(sess):
                        _stop_rtc(sess)
                        return

                    # КРИТИЧНО для ntgcalls 3.x: дорожка, которую она отправляет,
                    # должна быть зарегистрирована ДО connect_p2p. Без неё в
                    # SDP нет аудио, и звонок на стороне собеседника уходит в
                    # «connecting» -> «failed to connect».
                    await rtc.set_stream_sources(
                        uid, ntgcalls.StreamMode.CAPTURE, sess._external_media())

                    if not _owns_call(sess):
                        return
                    await rtc.skip_exchange(uid, k, sess.is_outgoing)
                    if not _owns_call(sess):
                        return
                    await rtc.connect_p2p(uid, srvs, vers, allow_p2p, custom)
                    # пока шёл connect, Java могла закрыть сокет и погасить
                    # сессию: тогда поднимать её дальше нельзя — иначе нативный
                    # звонок останется жить без владельца
                    if not _owns_call(sess):
                        print(f"[CallBridge] call {sess.call_id}: session closed during setup",
                              flush=True)
                        _stop_rtc(sess)
                        return

                    # Входящий звук регистрируется уже ПОСЛЕ connect_p2p, иначе
                    # on_frames молчит. Слот — microphone, не speaker.
                    try:
                        await rtc.set_stream_sources(
                            uid, ntgcalls.StreamMode.PLAYBACK, sess._external_media())
                    except Exception as ex:
                        print(f"[CallBridge] call {sess.call_id}: playback source "
                              f"failed: {ex}", flush=True)
                        raise
                    for step in ("unmute", "resume"):
                        try:
                            if not _owns_call(sess):
                                return
                            await getattr(rtc, step)(uid)
                        except Exception:
                            pass

                    # сначала дренируем отложенный сигналинг, потом открываем
                    # fast-path. Дренаж и ready.set() — под одним pending_lock:
                    # иначе пакет, пришедший между опустошением и ready,
                    # застревал в очереди навсегда (никто его больше не достал)
                    while True:
                        with sess.pending_lock:
                            queued = list(sess.pending_signaling)
                            sess.pending_signaling.clear()
                            if not queued:
                                sess.ready.set()
                                break
                        for d in queued:
                            try:
                                if not _owns_call(sess):
                                    return
                                await rtc.send_signaling_data(uid, d)
                            except ntgcalls.ConnectionNotFound:
                                break
                    if not _owns_call(sess):
                        return
                    sess.start_outbound()
                    print(f"[CallBridge] call {sess.call_id}: P2P connected", flush=True)
                except Exception as ex:
                    if not _owns_call(sess):
                        return
                    print(f"[CallBridge] setup_call error for {uid}: {ex}", flush=True)
                    # сообщаем Java, что звонок не поднялся: она перезвонит/отклонит
                    await loop.run_in_executor(
                        _send_pool, sess.send_json,
                        {"event": "call_failed", "call_id": sess.call_id,
                         "user_id": uid, "reason": str(ex)})
                    # звонок не поднялся — освобождаем слот и гасим половину
                    # сессии: иначе мёртвая сессия держала бы user_id до
                    # закрытия сокета Java-стороны
                    with active_calls_lock:
                        if active_calls.get(uid) is sess:
                            active_calls.pop(uid, None)
                    # close() ходит в сеть (транскрипт): только не на event loop
                    await loop.run_in_executor(_send_pool, sess.close)
                    _stop_rtc(sess)

            _run_async(setup_call(), f"setup {user_id}")
            threading.Thread(target=session.check_silence, daemon=True).start()
            session.warm_connections()
            session.send_json({"status": "ok", "call_id": call_id})

        elif action == "group_offer":
            chat_id = int(req["chat_id"])
            video = bool(req.get("video", False))
            title = req.get("title", "") or ""
            print(f"[CallBridge] Joining group call in chat {chat_id} "
                  f"(video={video})...", flush=True)
            session = CallSession(chat_id, chat_id, False, conn,
                                  is_group=True, group_title=title,
                                  around=req.get("around", "") or "")
            session.set_state(req.get("mood", "") or "", req.get("residue", "") or "",
                              req.get("around", "") or "")
            # Замена — под одним локом: pop и insert в разных секциях оставляли
            # окно, где конкурентная замена создавала вторую сессию и одна
            # оставалась с живым нативным звонком
            with active_calls_lock:
                previous = active_calls.get(chat_id)
                active_calls[chat_id] = session
            # close() ходит в сеть (transcript): из-под лока — иначе он до 5 с
            # держал replace/reap всем остальным звонкам
            if previous is not None and previous is not session:
                previous.close()
                _stop_rtc(previous)
            sessions_here.append(session)
            session.warm_connections()   # групповое первое слово не платит за TLS
            want_video = video and session.newest_gallery_image() is not None

            async def group_offer(uid=chat_id, sess=session, want=want_video):
                try:
                    # Остаток прошлого соединения на тот же chat_id роняет
                    # create_call («Connection cannot be initialized more than
                    # once»): гасим его до создания нового.
                    if not _owns_call(sess):
                        return
                    try:
                        await rtc.stop(uid)
                    except Exception:
                        pass
                    # create_call отдаёт offer для Telegram, connect ждёт ответ.
                    if not _owns_call(sess):
                        return
                    payload = await rtc.create_call(uid)
                    # нативный объект звонка уже создан: с этого момента
                    # _stop_rtc обязан уметь его погасить, даже если connect
                    # не придёт никогда (иначе утечка до следующего звонка)
                    sess.rtc_ready = True
                    # сессию могли погасить, пока поднимался нативный объект
                    if not _owns_call(sess):
                        print(f"[CallBridge] group offer {uid}: session closed during setup",
                              flush=True)
                        _stop_rtc(sess)
                        return
                    await rtc.set_stream_sources(
                        uid, ntgcalls.StreamMode.CAPTURE, sess._capture_media(want))
                    if not _owns_call(sess):
                        return
                    if want and not sess.start_camera():
                        # ffmpeg не поднялся: в SDP уже была камера, убираем её,
                        # иначе собеседники ждут видео, которого не будет
                        want = False
                        try:
                            await rtc.set_stream_sources(
                                uid, ntgcalls.StreamMode.CAPTURE, sess._capture_media(False))
                        except Exception as ex:
                            print(f"[CallBridge] camera reset failed: {ex}", flush=True)
                    await loop.run_in_executor(
                        _send_pool, sess.send_json,
                        {"event": "group_offer", "chat_id": uid,
                         "payload": payload, "video": want})
                except Exception as ex:
                    if not _owns_call(sess):
                        return
                    print(f"[CallBridge] group_offer error for {uid}: {ex}", flush=True)
                    # мёртвая сессия не должна держать chat_id: убираем её, как
                    # это делает setup_call при провале, иначе signaling уезжал
                    # бы в неё до закрытия сокета
                    with active_calls_lock:
                        if active_calls.get(uid) is sess:
                            active_calls.pop(uid, None)
                    # close() и send_json ходят в сеть: только не на event loop
                    await loop.run_in_executor(_send_pool, sess.close)
                    _stop_rtc(sess)
                    await loop.run_in_executor(
                        _send_pool, sess.send_json,
                        {"event": "call_failed", "call_id": sess.call_id,
                         "user_id": uid, "reason": str(ex)})

            _run_async(group_offer(), f"group-offer {chat_id}")
            threading.Thread(target=session.check_silence, daemon=True).start()

        elif action == "group_connect":
            chat_id = int(req["chat_id"])
            payload = req.get("payload", "")
            with active_calls_lock:
                session = active_calls.get(chat_id)
            if session is None or session.sock is not conn:
                print(f"[CallBridge] group_connect for unknown chat {chat_id}", flush=True)
                # Java ждёт ответа на group_connect с таймаутом: молчание
                # подвешивало вход на 20 секунд. Шлём тот же call_failed, что
                # и при любом другом сбое соединения.
                respond(conn, {"event": "call_failed", "call_id": chat_id,
                               "user_id": chat_id,
                               "reason": "group call session no longer exists"})
                return

            async def group_connect(uid=chat_id, sess=session, p=payload):
                try:
                    if not _owns_call(sess):
                        return
                    await rtc.connect(uid, p, False)
                    # нативное соединение уже есть — теперь его можно погасить
                    sess.rtc_ready = True
                    if not _owns_call(sess):
                        print(f"[CallBridge] group connect {uid}: session closed during setup",
                              flush=True)
                        _stop_rtc(sess)
                        return
                    try:
                        await rtc.set_stream_sources(
                            uid, ntgcalls.StreamMode.PLAYBACK, sess._external_media())
                    except Exception as ex:
                        print(f"[CallBridge] group playback source failed: {ex}", flush=True)
                        raise
                    for step in ("unmute", "resume"):
                        try:
                            if not _owns_call(sess):
                                return
                            await getattr(rtc, step)(uid)
                        except Exception:
                            pass
                    # дренируем отложенный сигналинг до fast-path, как в 1:1,
                    # и под тем же pending_lock ставим ready: иначе пакет между
                    # опустошением и ready застревал навсегда
                    while True:
                        with sess.pending_lock:
                            queued = list(sess.pending_signaling)
                            sess.pending_signaling.clear()
                            if not queued:
                                sess.rtc_ready = True
                                sess.ready.set()
                                break
                        for d in queued:
                            try:
                                if not _owns_call(sess):
                                    return
                                await rtc.send_signaling_data(uid, d)
                            except ntgcalls.ConnectionNotFound:
                                break
                    if not _owns_call(sess):
                        return
                    sess.start_outbound()
                    print(f"[CallBridge] group call {uid}: connected", flush=True)
                    await loop.run_in_executor(
                        _send_pool, sess.send_json,
                        {"event": "group_joined", "chat_id": uid})
                except Exception as ex:
                    if not _owns_call(sess):
                        return
                    print(f"[CallBridge] group_connect error for {uid}: {ex}", flush=True)
                    await loop.run_in_executor(
                        _send_pool, sess.send_json,
                        {"event": "call_failed", "call_id": sess.call_id,
                         "user_id": uid, "reason": str(ex)})
                    # вход не состоялся — убираем сессию, как это делают
                    # setup_call и group_offer: иначе она остаётся в
                    # active_calls с check_silence, двумя HTTP-сессиями и
                    # нативным звонком до закрытия сокета Java-стороны
                    with active_calls_lock:
                        if active_calls.get(uid) is sess:
                            active_calls.pop(uid, None)
                    await loop.run_in_executor(_send_pool, sess.close)
                    _stop_rtc(sess)

            _run_async(group_connect(), f"group-connect {chat_id}")

        elif action == "group_leave":
            chat_id = int(req["chat_id"])
            with active_calls_lock:
                session = active_calls.get(chat_id)
                if session is not None and session.sock is conn:
                    del active_calls[chat_id]
                else:
                    session = None
            if session is not None:
                session.close()
                _stop_rtc(session)
            respond(conn, {"status": "ok"})
            return False

        elif action == "signaling_data":
            user_id = req["user_id"]
            data = base64.b64decode(req["data"])
            with active_calls_lock:
                session = active_calls.get(user_id)
            if session is None or session.sock is not conn:
                print(f"[CallBridge] signaling for unknown or replaced call {user_id} ignored", flush=True)
                return
            # атомарность с flush'ем в setup_call: иначе пакет, отправленный
            # fast-path, мог уехать раньше уже отложенных и сломать порядок
            # handshake'а
            with session.pending_lock:
                if not session.ready.is_set():
                    # соединение ещё поднимается — придержим, потом отправим разом
                    if len(session.pending_signaling) < 256:
                        session.pending_signaling.append(data)
                    else:
                        print(f"[CallBridge] pending signaling overflow for {user_id}, dropping",
                              flush=True)
                    return

            async def send_sig(uid=user_id, d=data, expected=session):
                with active_calls_lock:
                    if active_calls.get(uid) is not expected:
                        return
                await rtc.send_signaling_data(uid, d)

            _run_async(send_sig(), f"signaling {user_id}")

        elif action == "discard_call":
            user_id = req.get("user_id")
            with active_calls_lock:
                session = active_calls.get(user_id)
                if session is not None and session.sock is conn:
                    del active_calls[user_id]
                else:
                    session = None
            if session is not None:
                session.close()
                _stop_rtc(session)
            respond(conn, {"status": "ok"})
            return False

        else:
            # без ответа Java ждёт эту строку до сокетного таймаута (20 с):
            # неизвестная/опечатанная action обязана отвечать ошибкой сразу,
            # как это делает firefox_bridge («unknown action»)
            print(f"[CallBridge] unknown action: {action!r}", flush=True)
            respond(conn, {"status": "error", "message": f"unknown action: {action}"})

    except Exception as e:
        print(f"[CallBridge] Error handling request: {e}", flush=True)
        respond(conn, {"status": "error", "message": str(e)})

def run_loop():
    loop.run_forever()

def _shutdown(*_):
    """
    Гасим сессии и выходим. rtc.stop на выходе не зовём: нативная библиотека
    при завершении процесса падает в дамп, а звонок Telegram всё равно сбросит.
    """
    print("[CallBridge] shutting down...", flush=True)
    with active_calls_lock:
        sessions = list(active_calls.values())
    for session in sessions:
        try:
            session.close()   # отправит расшифровку Java
        except Exception:
            pass
    # close() уже дождался отправки или ошибки сокета. Отдельное ожидание
    # после ошибки не поможет доставить расшифровку по закрытому соединению.
    sys.stdout.flush()
    os._exit(0)


def main():
    if not LLM_BASE_URL or not LLM_MODEL:
        print("[CallBridge] llm_base_url/llm_model missing in config.properties — "
              "мост не может думать и не поднимает порт", flush=True)
        return
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(sig, _shutdown)
        except Exception:
            pass
    threading.Thread(target=run_loop, daemon=True).start()
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", BRIDGE_PORT))
    server.listen(5)
    print(f"[CallBridge] Listening on 127.0.0.1:{BRIDGE_PORT}...", flush=True)
    while True:
        try:
            conn, addr = server.accept()
        except OSError as e:
            # EMFILE (утечка fd) или EBADF не должны ронять main-поток молча:
            # мост умирает, а Java остаётся без call_failed
            print(f"[bridge] accept failed: {e}", flush=True)
            time.sleep(0.5)
            continue
        threading.Thread(target=handle_client, args=(conn,), daemon=True).start()

if __name__ == "__main__":
    main()
