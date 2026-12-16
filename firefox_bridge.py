#!/usr/bin/env python3
"""
Camoufox-мост: антидетект Firefox для тела браузера Raine.
Java подключается по TCP-сокету и шлёт JSON-команды — мост выполняет их
через Camoufox (playwright API) и возвращает результат. По протоколу —
простые однострочные JSON, как в call_bridge.
"""
import sys, os, json, socket, threading, base64, traceback, time, select, math, tempfile
import io
import hmac
import secrets
import urllib.parse
import pathlib
import re as _re
import shutil
import subprocess as _subprocess

try:
    import camoufox
    from playwright.sync_api import sync_playwright
except ImportError as e:
    print(f"[ffbridge] camoufox/playwright не установлен: {e}", flush=True)
    sys.exit(1)

try:
    from PIL import Image
except ImportError:
    Image = None  # попапы не вклеятся в снимок окна, но мост будет работать

# Предел строки протокола (1 МБ): скриншот в base64 проходит, мусор — нет.
MAX_LINE = 1 << 20
# Сколько может длиться один жест мышью. Java ждёт ответ моста не дольше
# 120 с, а мост однопоточный: жест дольше этого продолжался бы уже без
# слушателя, а следующий запрос стоял бы в очереди. Бюджет с запасом.
GESTURE_BUDGET_SECONDS = 60.0
PROFILE_DIR = os.environ.get("FF_BRIDGE_PROFILE", os.path.expanduser("~/.camoufox_profile"))

# ── токен канала команд ──
# 127.0.0.1 не является границей доверия: любой локальный процесс (и страница,
# отправившая форму на loopback) иначе мог бы читать файлы и жать кнопки чужим
# браузером. Токен создаёт Java перед запуском моста и кладёт в env; файл нужен,
# чтобы переподключение после рестарта Java видело тот же секрет.
TOKEN_FILE = pathlib.Path(__file__).resolve().parent / "data" / "browser" / "bridge.token"


def _load_bridge_token():
    env_token = os.environ.get("FF_BRIDGE_TOKEN", "").strip()
    if env_token:
        return env_token
    try:
        saved = TOKEN_FILE.read_text(encoding="utf-8").strip()
        if saved:
            return saved
    except OSError:
        pass
    token = secrets.token_hex(32)
    try:
        TOKEN_FILE.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            out.write(token)
    except OSError as e:
        print(f"[ffbridge] не удалось сохранить токен канала: {e}", flush=True)
    return token


COMMAND_TOKEN = _load_bridge_token()
# Настройки браузера из Java-конфига: раньше читались, но не применялись.
_LOCALE = os.environ.get("FF_BRIDGE_LOCALE") or "ru-RU"
_TIMEZONE = os.environ.get("FF_BRIDGE_TIMEZONE") or ""


def _int_env(name, fallback):
    """Размер окна из окружения: мусорная строка — не повод падать на старте.

    Java шлёт FF_BRIDGE_WIDTH/HEIGHT из BrowserOptions (0 — «как по умолчанию»),
    а значение из конфига проходит через Settings.integer с диапазоном; ручная
    правка окружения могла дать int() упасть сырым ValueError до bind сокета.
    """
    try:
        value = int(os.environ.get(name, "") or fallback)
    except (TypeError, ValueError):
        return fallback
    return value if value > 0 else fallback


def _port_env(name, fallback):
    """Порт — строго 1..65535: 70000 проходит int(), но bind падает сырым
    OverflowError ещё до accept-цикла и убивает мост."""
    try:
        value = int(os.environ.get(name, "") or fallback)
    except (TypeError, ValueError):
        return fallback
    return value if 1 <= value <= 65535 else fallback


# Порт через отдельный валидатор: мусор/70000 в FF_BRIDGE_PORT не должны
# ронять импорт или bind сырым исключением.
BRIDGE_PORT = _port_env("FF_BRIDGE_PORT", 19879)


_WIDTH = _int_env("FF_BRIDGE_WIDTH", 1280)
_HEIGHT = _int_env("FF_BRIDGE_HEIGHT", 800)
_USER_AGENT = os.environ.get("FF_BRIDGE_UA") or ""

# Дисплей браузера: Java поднимает Xvfb и передаёт FF_BRIDGE_DISPLAY — тогда
# окно невидимо на экране и его курсор/фокус на клики не влияют. Без
# переменной живём на реальном дисплее, как раньше.
_X_DISPLAY = os.environ.get("FF_BRIDGE_DISPLAY") or os.environ.get("DISPLAY") or ":0"
# Браузер живёт под XWayland: тогда xdotool/import видят его окно и она может
# кликать по рамке браузера и всплывающим вопросам сайта (разрешения и т.п.),
# куда синтетическая мышь playwright не достаёт.
BROWSER_ENV = {**os.environ, "MOZ_ENABLE_WAYLAND": "0", "DISPLAY": _X_DISPLAY}
# Библиотеки Firefox (browser_firefox_library_dir в конфиге): раньше ключ
# читался Java и никуда не применялся. Теперь каталог уходит в LD_LIBRARY_PATH
# браузера и его подпроцессов — рабочий Firefox на неподходящей системе.
_LIBRARY_DIR = os.environ.get("FF_BRIDGE_LIBRARY_DIR", "").strip()
if _LIBRARY_DIR:
    _existing = BROWSER_ENV.get("LD_LIBRARY_PATH", "")
    BROWSER_ENV["LD_LIBRARY_PATH"] = _LIBRARY_DIR + (":" + _existing if _existing else "")

# ── звук браузера ───────────────────────────────────────────────────────────
# Человек, смотрящий видео, его СЛЫШИТ. Раньше браузер был беззвучен
# (media.volume_scale=0), и она могла судить о ролике только по картинке:
# «кто-то говорит в камеру» — и всё. Теперь звук выводится не в колонки, а в
# отдельное виртуальное устройство, откуда его забирает Java и отдаёт слуху:
# слова, музыка, интонация, фон — всё, что человек слышит.
#
# Устройство своё, а не общий выход: иначе на машине с колонками она
# заговорила бы вслух в комнате пользователя, а в наушниках подслушала бы
# чужую музыку. Null-sink глушит звук в никуда и позволяет его записать.
AUDIO_SINK = os.environ.get("FF_BRIDGE_AUDIO_SINK", "raine_capture").strip()
_AUDIO_SINK_LOADED = False


def ensure_audio_sink():
    """Поднимает виртуальный выход, если его ещё нет. Идемпотентно.

    Возвращает True, только если звук действительно можно и направить, и
    забрать: устройство существует и parec на месте. Проверка на parec не
    формальность — без него браузер был бы направлен в выход, из которого
    никто не читает, то есть звук пропадал бы молча. При любой неудаче —
    False, и тогда браузер остаётся беззвучным, как раньше: молчаливый
    браузер лучше падающего.
    """
    global _AUDIO_SINK_LOADED
    if _AUDIO_SINK_LOADED:
        return True
    if not AUDIO_SINK or not shutil.which("parec"):
        return False
    try:
        # «short» печатает колонки через табуляцию: индекс, имя, драйвер...
        # Сравнение по имени, а не подстрокой: sink raine_capture_2 не должен
        # сойти за raine_capture и оставить браузер без звука.
        listing = _subprocess.run(["pactl", "list", "short", "sinks"],
                                  capture_output=True, timeout=10).stdout.decode("utf-8", "replace")
        names = {line.split(maxsplit=2)[1] for line in listing.splitlines()
                 if len(line.split(maxsplit=2)) >= 2}
        if AUDIO_SINK not in names:
            _subprocess.run(["pactl", "load-module", "module-null-sink",
                             f"sink_name={AUDIO_SINK}", "rate=48000", "channels=2"],
                            capture_output=True, timeout=10)
            # load-module может ответить успехом, ничего не создав (нет
            # сервера звука) — тогда честно считаем, что выхода нет
            listing = _subprocess.run(["pactl", "list", "short", "sinks"],
                                      capture_output=True, timeout=10).stdout.decode("utf-8", "replace")
            names = {line.split(maxsplit=2)[1] for line in listing.splitlines()
                     if len(line.split(maxsplit=2)) >= 2}
        if AUDIO_SINK not in names:
            print("[ffbridge] виртуальный выход звука не создался — браузер будет беззвучным", flush=True)
            return False
        _AUDIO_SINK_LOADED = True
        print(f"[ffbridge] звук браузера идёт в {AUDIO_SINK}", flush=True)
        return True
    except Exception as e:
        print(f"[ffbridge] виртуальный выход звука не поднялся: {e}", flush=True)
        return False


def browser_audio_env():
    """Переменные окружения для браузера, чтобы его звук шёл в наш выход."""
    env = dict(BROWSER_ENV)
    if ensure_audio_sink():
        env["PULSE_SINK"] = AUDIO_SINK
        # PipeWire читает и это: надёжнее задать оба имени
        env["PIPEWIRE_NODE"] = AUDIO_SINK
    return env


# Громкость звука: 0 — полная тишина (она смотрит видео без звука), 1 — как
# у человека. Уровень задаёт конфиг Java через FF_BRIDGE_VOLUME. Нулевая
# громкость в prefs — без зависимости от Pulse/PipeWire. ВАЖНО: camoufox.cfg
# применяет все префы через setStringPref и падает (NS_ERROR_UNEXPECTED) на
# числовых значениях, роняя весь старт браузера — поэтому только строковые.
def _volume_scale():
    try:
        value = float(os.environ.get("FF_BRIDGE_VOLUME", "0"))
    except (TypeError, ValueError):
        return 0.0
    return min(1.0, max(0.0, value))


# Громкость для самого браузера больше не вычисляется на импорте: импорт не
# должен поднимать null-sink (scripts/camoufox-login.py только входит в
# аккаунты). Живой запуск решает это в bot_launch_options(), где одновременно
# известны и громкость, и наличие захвата.
_VOLUME = _volume_scale()
# ВАЖНО: camoufox.cfg применяет ВСЕ префы через nsIPrefBranch.setStringPref,
# а он принимает только НАСТОЯЩИЕ строковые префы. Любой булев или целый
# (media.autoplay.default=0, media.block-autoplay-until-in-foreground=false)
# роняет старт браузера с NS_ERROR_UNEXPECTED. Проверено на живом запуске.
# Поэтому здесь остаётся только media.volume_scale — он строковый по типу.
#
# Автовоспроизведение и звук включаются не префами, а действием: cmd_unmute
# нажимает play и снимает mute так же, как это делает человек, открывший видео.
QUIET_PREFS = {"media.volume_scale": f"{_VOLUME}"}


def _run(cmd, timeout=10):
    try:
        return _subprocess.run(cmd, capture_output=True, timeout=timeout,
                               env=BROWSER_ENV).stdout.decode("utf-8", "replace")
    except Exception:
        return ""


def browser_pids():
    """Процессы-браузеры по пути профиля: содержимое -contentproc — внуки,
    живущие в своих окнах только в памяти, нам нужен главный процесс."""
    # Пустой профиль превращал бы шаблон в "camoufox.*" — под него попали бы
    # ВСЕ запущенные Camoufox, и запуск браузера убил бы чужие окна.
    if not PROFILE_DIR.strip():
        return []
    # Граница после пути обязательна: pgrep ищет подстроку, и профиль
    # «~/.camoufox_profile» иначе совпал бы с «~/.camoufox_profile_backup» —
    # запуск браузера убил бы чужой Camoufox вместе с его окном.
    escaped = _re.escape(PROFILE_DIR.rstrip("/") or PROFILE_DIR)
    out = _run(["pgrep", "-af", f"camoufox.*{escaped}([[:space:]\"']|$)"])
    pids = []
    for line in out.splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2 and "-contentproc" not in parts[1]:
            try:
                pids.append(int(parts[0]))
            except ValueError:
                pass
    return pids


def browser_window():
    wins = []
    for pid in browser_pids():
        out = _run(["xdotool", "search", "--pid", str(pid), "--onlyvisible"])
        wins += [w.strip() for w in out.splitlines() if w.strip()]
    if not wins:
        return None
    # наибольшее окно: поиск по pid возвращает и временные попапы (меню,
    # тултипы), и wins[-1] попадал в попап вместо главного окна
    best, best_area = None, -1
    for w in wins:
        geo = window_geometry(w)
        if geo and geo[2] * geo[3] > best_area:
            best, best_area = w, geo[2] * geo[3]
    return best


def window_geometry(win=None):
    """Положение и размер окна в координатах экрана: (x, y, width, height)."""
    win = win or browser_window()
    if not win:
        return None
    out = _run(["xdotool", "getwindowgeometry", "--shell", win])
    vals = {}
    for line in out.splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            vals[k.strip()] = v.strip()
    try:
        return (int(vals["X"]), int(vals["Y"]), int(vals["WIDTH"]), int(vals["HEIGHT"]))
    except (KeyError, ValueError):
        return None


def _geometry_shell(win):
    return _run(["xdotool", "getwindowgeometry", "--shell", win])


def win_pid(win):
    """X11 window → pid процесса-владельца (через xdotool)."""
    out = _run(["xdotool", "getwindowpid", win])
    try:
        return int(out.strip())
    except ValueError:
        return None

def composite_popups(win, png_bytes):
    """Вклеить в снимок окна всплывающие окна сайта (разрешения, alert):
    они живут отдельными X11-окнами и в снимке главного окна не видны."""
    if Image is None:
        return png_bytes
    geo = window_geometry(win)
    if not geo:
        return png_bytes
    with Image.open(io.BytesIO(png_bytes)) as opened:
        base = opened.convert("RGB")
    try:
        # Camoufox не матчится по --class firefox (WM_CLASS = Camoufox):
        # ищем по pid главного процесса, исключая главное окно
        owner = win_pid(win)
        if owner is None:
            raise RuntimeError("не удалось определить pid окна браузера")
        out = _run(["xdotool", "search", "--pid", str(owner), "--onlyvisible"])
        children = [w.strip() for w in out.splitlines() if w.strip() and w.strip() != win]
        for child in children:
            child_geo = window_geometry(child)
            if not child_geo:
                continue
            img = _subprocess.run(["import", "-window", child, "png:-"], capture_output=True,
                                  timeout=10, env=BROWSER_ENV).stdout
            if not img.startswith(b"\x89PNG"):
                continue
            with Image.open(io.BytesIO(img)) as popup_file:
                popup = popup_file.convert("RGB")
            x = child_geo[0] - geo[0]
            y = child_geo[1] - geo[1]
            base.paste(popup, (x, y))
    except Exception:
        traceback.print_exc()
    buf = io.BytesIO()
    base.save(buf, format="PNG")
    return buf.getvalue()


def window_chrome_height():
    """Высота рамки браузера над страницей (вкладки, адресная строка):
    клики по странице идут в координатах окна, а playwright считает от
    содержимого — разницу вычитаем."""
    win = browser_window()
    if not win:
        return 0
    geo = window_geometry(win)
    if not geo:
        return 0
    try:
        pg = current_page if (current_page and not current_page.is_closed()) else (context.pages[0] if context.pages else None)
        inner = pg.evaluate("() => window.innerHeight") if pg else 0
    except Exception:
        inner = 0
    height = geo[3]
    if inner and inner < height:
        return height - inner
    return 0


def ensure_google_search(profile_dir=None):
    """Убрать из профиля заглушку поиска «None»: после чистки Firefox не
    открывает пустую страницу вместо поиска в адресной строке."""
    drop_profile_search_stub(profile_dir or PROFILE_DIR)


def drop_profile_search_stub(profile_dir):
    """Камоуфокс иногда оставляет в профиле пустой поисковик с именем None."""
    try:
        candidates = [pathlib.Path(profile_dir) / "settings" / "search.json.mozlz4",
                      pathlib.Path(profile_dir) / "search.json.mozlz4"]
        settings = next((c for c in candidates if c.exists()), candidates[0])
        if not settings.exists():
            return
        import lz4.block
        raw = settings.read_bytes()
        if not raw.startswith(b"mozLz40\x00"):
            return
        size = int.from_bytes(raw[8:12], "little")
        data = json.loads(lz4.block.decompress(raw[12:], uncompressed_size=size).decode("utf-8"))
        engines = data.get("engines", {})
        # форма бывает разной: dict (старые профили) или list (современные) —
        # чистим заглушку «None» только там, где структура позволяет
        if isinstance(engines, dict):
            stub = [k for k, v in engines.items() if isinstance(v, dict) and v.get("_name") == "None"]
            if not stub:
                return
            for k in stub:
                engines.pop(k, None)
            if data.get("defaultEngine") in stub:
                data["defaultEngine"] = "google"
        else:
            return
        blob = json.dumps(data, ensure_ascii=False).encode("utf-8")
        settings.write_bytes(b"mozLz40\0" + len(blob).to_bytes(4, "little")
                             + lz4.block.compress(blob, store_size=False))
        print(f"[ffbridge] заглушка «None» убрана из профиля ({settings})", flush=True)
    except Exception as e:
        print(f"[ffbridge] не удалось почистить поиск профиля: {e}", flush=True)


state_lock = threading.Lock()
context = None       # persistent context
PW = None            # playwright instance для оживления браузера
current_page = None


def page_raw():
    global current_page
    with state_lock:
        if context is None:
            raise RuntimeError("контекст ещё не поднят")
        if current_page is None or current_page.is_closed():
            # adopt начальную about:blank вместо создания второй — иначе
            # tabs вечно показывал лишнюю пустую вкладку и tab_switch сбивался
            pages = [pg for pg in context.pages if not pg.is_closed()]
            active = [pg for pg in pages if pg.url not in ("about:blank", "")]
            # Если текущая вкладка закрыта, а реальные страницы остались —
            # подхватываем одну из них, а не открываем пустую поверх.
            target = active[0] if active else (pages[0] if pages else context.new_page())
            if len(pages) > 1:
                target.bring_to_front()
            current_page = target
            _mouse_state["known"] = False
        return current_page

def page():
    """Страница с оживлением: умерший браузер поднимается заново.
    Без этого один краш Camoufox означал, что ВК и сайты «не грузятся»
    до ручного перезапуска моста."""
    try:
        return page_raw()
    except Exception as e:
        if "TargetClosed" not in str(e) and "has been closed" not in str(e):
            raise
        print("[ffbridge] браузер мёртв — поднимаю заново", flush=True)
        global current_page
        with state_lock:
            current_page = None
            try:
                context.close()
            except Exception:
                pass
            launch_browser(PW)
        return page_raw()



def b64(data):
    return base64.b64encode(data).decode()


# ────────────────────────── команды ──────────────────────────

_C0_CHARS = "".join(chr(code) for code in range(0x21)) + "\x7f"


def _forbidden_scheme(url):
    """Схема после нормализации так, как её нормализует сам URL-парсер.

    Проверять сырую строку нельзя: и Firefox, и Python-парсер вырезают табы и
    переводы строк где угодно, а ведущие C0-символы — по краям. Поэтому
    «file\\n:///etc/passwd» и «java\\tscript:...» — это настоящие file: и
    javascript:, мимо запрета сырым regex они проходили.
    """
    probe = url.replace("\t", "").replace("\r", "").replace("\n", "")
    probe = probe.strip(_C0_CHARS)
    return _re.match(r"(?i)^(file|view-source|javascript):", probe) is not None


def _with_scheme(url):
    """Дополнить схему адреса; слова без адреса уходят в поиск.

    file:///, view-source: и javascript: запрещены: браузер — глаза и руки в
    интернете, а не читалка локальных файлов с ключами. about:/data:/blob:
    схемы без «//» иначе превращались в https://about:blank и навигация падала.
    """
    url = url.strip()
    if _forbidden_scheme(url):
        raise ValueError("browser navigation to local or script URLs is disabled")
    if url.startswith("//"):
        return "https:" + url
    if "://" not in url and not _re.match(
            r"(?i)^(about|blob|data|chrome|moz-extension|mailto|tel):", url):
        # «погода в москве» — это поисковый запрос, а не хост с пробелами
        if " " in url or "." not in url:
            return "https://www.google.com/search?q=" + urllib.parse.quote_plus(url)
        return "https://" + url
    return url


def _page_title(tab):
    # При переходе между документами заголовок временно недоступен.
    # Это не отменяет переход и не должно скрывать остальные вкладки.
    try:
        return tab.title()
    except Exception:
        return ""


def cmd_navigate(req):
    url = _with_scheme(req["url"])
    p = page()
    p.goto(url, wait_until="domcontentloaded", timeout=30000)
    return {"ok": True, "url": p.url, "title": _page_title(p)}


def cmd_screenshot(req):
    # space=window — снимок всего окна через X11 (вкладки, адресная строка,
    # всплывающие вопросы сайта); иначе — только содержимое страницы
    if req.get("space") == "window":
        win = browser_window()
        if not win:
            # Camoufox живёт в песочнице bubblewrap: окно есть, но xdotool
            # снаружи его не видит. Снимок страницы всё равно информативен,
            # поэтому отдаём его вместо ошибки — без строки вкладок и рамки.
            img = page().screenshot(type="jpeg", quality=80)
            return {"ok": True, "img": b64(img), "space": "page",
                    "note": "window capture unavailable (sandboxed browser): page screenshot instead"}
        img = _subprocess.run(["import", "-window", win, "png:-"], capture_output=True,
                              timeout=15, env=BROWSER_ENV).stdout
        if not img.startswith(b"\x89PNG"):
            raise RuntimeError("снимок окна не удался")
        try:
            img = composite_popups(win, img)
        except Exception:
            traceback.print_exc()  # без вклейки снимок всё равно полезен
        chrome = window_chrome_height()
        return {"ok": True, "img": b64(img), "space": "window", "chrome": chrome}
    p = page()
    # jpeg вместо png: в 5-10 раз меньше байт — быстрее кодирование,
    # передача по сокету и decode на стороне Java
    opts = {"type": "jpeg", "quality": 80}
    if any(k in req for k in ("x", "y", "width", "height")):
        missing = [k for k in ("x", "y", "width", "height") if k not in req]
        if missing:
            raise ValueError("для фрагмента нужны все четыре поля, нет: " + ", ".join(missing))
        opts["clip"] = {"x": req["x"], "y": req["y"], "width": req["width"], "height": req["height"]}
    img = p.screenshot(**opts)
    return {"ok": True, "img": b64(img)}


def cmd_click(req):
    p = page()
    if req.get("space") == "window":
        # координаты пикселями полного окна: рамка сверху отнимается сама
        chrome = window_chrome_height()
        x, y = req["x"], req["y"] - chrome
        if y < 0:
            raise ValueError("точка в рамке браузера (вкладки/адресная строка) — для неё camoufox_ui_click")
    elif req.get("scale") == "0..1000":
        # при no_viewport playwright viewport_size == None — берём реальный размер окна
        w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
        x = req["x"] / 1000 * w
        y = req["y"] / 1000 * h
    else:
        x, y = req["x"], req["y"]
    button = str(req.get("button", "left"))
    if button not in ("left", "right", "middle"):
        raise ValueError("button: left, right или middle")
    # к цели идём живым движением, а не прыжком: наведение само по себе
    # открывает меню и подсказки, и клик по ним попадает
    start = _current_mouse() if _mouse_state["known"] else None
    if start is None:
        w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
        start = (w / 2, h / 2)
    _human_move(p, start[0], start[1], x, y)
    _mouse_state.update({"x": x, "y": y, "known": True})
    if req.get("double"):
        p.mouse.dblclick(x, y, button=button)
    else:
        p.mouse.click(x, y, button=button)
    return {"ok": True}


def cmd_ui_click(req):
    """Клик по рамке браузера или всплывающему вопросу сайта («разрешить
    уведомления?», вкладки, адресная строка): настоящий клик ОС через
    xdotool — плейрайтовская синтетическая мышь туда не достаёт."""
    win = browser_window()
    if not win:
        raise RuntimeError("браузер в песочнице: клик по рамке окна недоступен. "
                           "Кликай по самой странице через camoufox_click.")
    origin = window_geometry(win)
    if not origin:
        raise RuntimeError("не удалось узнать положение окна")
    x, y = int(req["x"]), int(req["y"])
    button = {"left": "1", "middle": "2", "right": "3"}.get(str(req.get("button", "left")), "1")
    ax, ay = origin[0] + x, origin[1] + y
    # windowactivate — отдельно и best-effort: без оконного менеджера (голый
    # Xvfb) он завершается с ошибкой и оборвал бы всю цепочку. Критичное —
    # подъём окна → движение → клик — одной командой: разбивать нельзя, между
    # вызовами реальный курсор успевает уехать, и клик падает мимо цели.
    # windowraise обязателен на голом Xvfb: окно-предзагрузчик лежит поверх
    # окна страницы в той же позиции, и без подъёма клики уходят в него
    _run(["xdotool", "windowactivate", win], timeout=10)
    args = ["xdotool", "windowraise", win,
            "mousemove", "--sync", str(ax), str(ay)]
    if req.get("double"):
        args += ["click", "--repeat", "2", "--delay", "90", button]
    else:
        args += ["click", button]
    # Код возврата важен: раньше провалившийся xdotool всё равно отвечал
    # «клик сделан», и модель считала кнопку нажатой.
    result = _subprocess.run(args, capture_output=True, timeout=15, env=BROWSER_ENV)
    if result.returncode != 0:
        raise RuntimeError("xdotool click failed: "
                           + result.stderr.decode("utf-8", "replace").strip()[:300])
    time.sleep(0.15)
    return {"ok": True}


def cmd_type(req):
    text = req["text"]
    target = page()
    # пауза между клавишами человеческая для короткого текста, но суммарный
    # набор длинного не должен тянуться десятками секунд
    delay = max(4, min(35, 2000 // max(1, len(text))))
    target.keyboard.type(text, delay=delay)
    return {"ok": True}

def cmd_key(req):
    page().keyboard.press(req["key"])
    return {"ok": True}


def cmd_scroll(req):
    dx, dy = req.get("dx", 0), req.get("dy", 0)
    p = page()
    # крутим под текущим курсором; не знаем позицию — центр вьюпорта.
    # Телепорт в фикс (640,400) ломал скролл внутренних контейнеров
    # (лента TikTok) и рассинхронизировал _mouse_state
    if _mouse_state["known"]:
        p.mouse.move(_mouse_state["x"], _mouse_state["y"])
    elif context.pages:
        try:
            w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
            p.mouse.move(w / 2, h / 2)
        except Exception:
            pass
    p.mouse.wheel(dx, dy)
    return {"ok": True}


def cmd_drag(req):
    p = page()
    pts = req["points"]
    if len(pts) < 2:
        raise ValueError("drag требует минимум две точки")
    if req.get("space") == "window":
        # точки с полного окна: рамка браузера сверху отнимается
        chrome = window_chrome_height()
        pts = [{**pt, "y": pt["y"] - chrome} for pt in pts]
        if any(pt["y"] < 0 for pt in pts):
            raise ValueError("точка в рамке браузера — капча живёт на странице")
    # Мост однопоточный, а Java ждёт ответ не дольше 120 с: жест, который
    # дольше, обрывается по таймауту на стороне Java, а мост продолжал бы
    # водить мышью вслепую. Поэтому бюджет времени на весь жест.
    deadline = time.monotonic() + GESTURE_BUDGET_SECONDS
    p.mouse.move(pts[0]["x"], pts[0]["y"])
    _mouse_state.update({"x": pts[0]["x"], "y": pts[0]["y"], "known": True})
    p.mouse.down()
    # кнопка обязана вернуться при любом сбое посреди drag: оставленная
    # зажатой, она превращает все последующие клики в drag до перезапуска
    try:
        for i, pt in enumerate(pts[1:], start=1):
            prev = pts[i - 1]
            # шаг интерполяции от расстояния текущего сегмента (не от первой точки),
            # иначе длинный первый сегмент превращает короткий второй в сотни микрошагов
            dist = max(abs(pt["x"] - prev["x"]), abs(pt["y"] - prev["y"]))
            steps = min(120, max(3, int(dist / 6)))
            for s in range(1, steps + 1):
                if time.monotonic() >= deadline:
                    return {"error": "Истекло время, перетаскивание прервано. Проверь экран.",
                            "points": i}
                t = s / steps
                x = prev["x"] + (pt["x"] - prev["x"]) * t
                y = prev["y"] + (pt["y"] - prev["y"]) * t
                p.mouse.move(x, y)
                _mouse_state.update(x=x, y=y)
            time.sleep(0.12)
            _mouse_state.update(x=pt["x"], y=pt["y"])
    finally:
        p.mouse.up()
    return {"ok": True}


# ── рисование ──
# Человеческое ведение пера: мелкие непрерывные шаги, сглаживание на входе и
# выходе сегмента, лёгкое дрожание руки и микропаузы. Отличается от drag тем,
# что путь не заканчивается на первом сегменте и шаги мельче: линии выходят
# плавными, и сайты рисования их принимают.

import random as _drawrandom


def cmd_draw(req):
    p = page()
    pts = req["points"]
    if len(pts) < 2:
        raise ValueError("draw требует минимум две точки")
    # Каждая точка — до 300 шагов по 8 мс, всё на единственном потоке моста.
    # Нельзя молча отбросить хвост и подтвердить весь штрих.
    MAX_DRAW_POINTS = 400
    if len(pts) > MAX_DRAW_POINTS:
        raise ValueError(f"не больше {MAX_DRAW_POINTS} точек за один штрих")
    if req.get("space") == "window":
        chrome = window_chrome_height()
        pts = [{**pt, "y": pt["y"] - chrome} for pt in pts]
        if any(pt["y"] < 0 for pt in pts):
            raise ValueError("точка в рамке браузера — рисование живёт на странице")
    # Тот же бюджет, что у drag: дольше Java не ждёт ответа моста, и штрих
    # продолжался бы уже без слушателя
    deadline = time.monotonic() + GESTURE_BUDGET_SECONDS
    # точный старт: курсор обязан стоять в первой точке до нажатия
    p.mouse.move(pts[0]["x"], pts[0]["y"])
    _mouse_state.update({"x": pts[0]["x"], "y": pts[0]["y"], "known": True})
    p.mouse.down()
    try:
        time.sleep(0.06)   # перо коснулось: прижать до ведения, как кисть
        for i, pt in enumerate(pts[1:], start=1):
            prev = pts[i - 1]
            dist = max(abs(pt["x"] - prev["x"]), abs(pt["y"] - prev["y"]))
            # мельче, чем в drag: линия не должна состоять из заметных углов
            steps = max(4, min(300, int(dist / 3)))
            for s in range(1, steps + 1):
                if time.monotonic() >= deadline:
                    return {"error": "Истекло время, рисование прервано. Проверь экран.",
                            "points": i}
                t = s / steps
                # сглаживание на входе/выходе сегмента — рука не стартует рывком
                eased = 0.5 - 0.5 * math.cos(math.pi * t)
                # лёгкое дрожание, как у живой руки
                jitter = 1.2
                x = prev["x"] + (pt["x"] - prev["x"]) * eased + _drawrandom.uniform(-jitter, jitter)
                y = prev["y"] + (pt["y"] - prev["y"]) * eased + _drawrandom.uniform(-jitter, jitter)
                p.mouse.move(x, y)
                _mouse_state.update(x=x, y=y)
                time.sleep(0.008)
            p.mouse.move(pt["x"], pt["y"])
            _mouse_state.update(x=pt["x"], y=pt["y"])
        time.sleep(0.04)
    finally:
        p.mouse.up()
    return {"ok": True, "points": len(pts)}


def cmd_fill(req):
    # playwright fill сам ждёт элемент, фокусирует и dispatch'ит input-события:
    # отдельный клик и sleep перед ним только добавляли задержку
    el = page().locator(req["selector"]).first
    el.fill(req["text"], timeout=10000)
    return {"ok": True}


def _evaluate_with_timeout(js, timeout_s=10.0):
    """evaluate с таймаутом на стороне страницы.

    Раньше здесь запускался отдельный Python-поток: Playwright sync API
    привязан к greenlet-потоку запуска и из чужого потока падает с
    «Cannot switch to a different thread» — то есть camoufox_eval не работал
    вообще, а именно им ищут CSS-селекторы. Теперь JS выполняется там же, где
    всё остальное, а зависание ловим Promise.race прямо в странице.
    Бесконечный синхронный цикл внутри JS всё равно заклинит вкладку — тогда
    перезагрузите страницу (camoufox_history reload) или откройте новую.
    """
    wrapped = ("() => Promise.race(["
               "Promise.resolve().then(() => (" + js + ")),"
               "new Promise((_, reject) => setTimeout(() => reject("
               "new Error('evaluate не уложился в %d с')), %d))"
               "])" % (int(timeout_s), int(timeout_s * 1000)))
    return page().evaluate(wrapped)


def cmd_eval(req):
    r = _evaluate_with_timeout(req["js"])
    try:
        dumped = json.dumps(r, ensure_ascii=False, allow_nan=False, default=str)
    except ValueError:
        dumped = "null"   # NaN/Infinity невалидны для Jackson на Java-стороне
    return {"ok": True, "value": dumped}


def cmd_html(req):
    # срез на стороне страницы: не сериализуем и не гоняем весь DOM через juggler
    h = page().evaluate("() => document.documentElement ? document.documentElement.outerHTML.slice(0, 100000) : ''")
    return {"ok": True, "html": h}


def cmd_text(req):
    return {"ok": True, "text": page().inner_text("body")[:100000]}


def cmd_tabs(req):
    # После краша браузера context закрыт: остальные команды через page()
    # оживают, а вкладки падали «мост недоступен» и не восстанавливались.
    page()
    with state_lock:
        pages = list(context.pages)
        # помечаем активную: она одна знает, чей текст вернёт text()/read
        marked = [{"url": pg.url, "title": _page_title(pg), "current": pg is current_page}
                  for pg in pages]
    return {"ok": True, "pages": marked}


def cmd_close(req):
    if current_page is None or current_page.is_closed():
        return {"ok": True}
    return cmd_tab_close({})


# ── свободная мышь ──
# Человек не телепортирует курсор: он едет по дуге с ускорением и затуханием,
# с мелким дрожанием руки и микропаузами. Этими же движениями ходят к кнопке,
# чтобы навестись и «зависнуть» (hover) — меню, подсказки, кнопки, реагирующие
# на наведение, открываются только от настоящего движения.

import random as _mouserandom

_mouse_state = {"x": 0, "y": 0, "known": False}


def _human_move(p, x0, y0, x1, y1, steps=None, jitter=0.9):
    """Плавный проход курсора из точки в точку по дуге с замедлением."""
    dist = math.hypot(x1 - x0, y1 - y0)
    if steps is None:
        # мелкие перемещения — коротко, длинные — больше шагов, но с потолком
        steps = max(6, min(60, int(dist / 18)))
    # лёгкая дуга: контрольная точка сбоку от прямой, как у руки
    cx = (x0 + x1) / 2 + _mouserandom.uniform(-1, 1) * min(60, dist * 0.18)
    cy = (y0 + y1) / 2 + _mouserandom.uniform(-1, 1) * min(60, dist * 0.18)
    for i in range(1, steps + 1):
        t = i / steps
        # ease-in-out: старт и финиш мягче, середина быстрее
        e = t * t * (3 - 2 * t)
        # квадратичная Безье по контрольной точке
        bx = (1 - e) ** 2 * x0 + 2 * (1 - e) * e * cx + e * e * x1
        by = (1 - e) ** 2 * y0 + 2 * (1 - e) * e * cy + e * e * y1
        p.mouse.move(bx + _mouserandom.uniform(-jitter, jitter),
                     by + _mouserandom.uniform(-jitter, jitter))
        time.sleep(_mouserandom.uniform(0.004, 0.012))
    # финальная доводка без дрожания: курсор обязан стоять точно на цели
    p.mouse.move(x1, y1)


def _to_page_coords(p, req):
    """Точка из запроса в координаты страницы: пиксели окна или шкала 0..1000."""
    if req.get("space") == "window":
        chrome = window_chrome_height()
        y = req["y"] - chrome
        if y < 0:
            raise ValueError("точка в рамке браузера (вкладки/адресная строка) — для неё camoufox_ui_click")
        return req["x"], y
    if req.get("scale") == "0..1000":
        w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
        return req["x"] / 1000 * w, req["y"] / 1000 * h
    return req["x"], req["y"]


def _current_mouse():
    """Где сейчас курсор по мнению браузера; не знаем — None."""
    if not _mouse_state["known"]:
        return None
    return _mouse_state["x"], _mouse_state["y"]


def cmd_move(req):
    """Довести курсор до точки живым движением — без клика."""
    p = page()
    x1, y1 = _to_page_coords(p, req)
    start = _current_mouse()
    if start is None or not _mouse_state["known"]:
        # первое движение: начинаем из центра, как будто рука подняла мышь
        w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
        start = (w / 2, h / 2)
    _human_move(p, start[0], start[1], x1, y1)
    _mouse_state.update({"x": x1, "y": y1, "known": True})
    return {"ok": True, "x": x1, "y": y1}


def cmd_hover(req):
    """Навести курсор и задержаться: меню и подсказки открываются от наведения."""
    p = page()
    x1, y1 = _to_page_coords(p, req)
    start = _current_mouse()
    if start is None or not _mouse_state["known"]:
        w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
        start = (w / 2, h / 2)
    _human_move(p, start[0], start[1], x1, y1)
    _mouse_state.update({"x": x1, "y": y1, "known": True})
    # задержаться: часть меню открывается только через 200–400 мс
    # задержка приходит от модели: без предела одно «наведи и подожди» на
    # час блокировало бы единственный поток моста
    hold = max(0.0, min(10.0, float(req.get("hold", 0.35))))
    time.sleep(hold)
    return {"ok": True, "x": x1, "y": y1}


def cmd_press(req):
    """Нажать кнопку мыши и НЕ отпускать — выделение, перетаскивание, ползунки."""
    p = page()
    button = str(req.get("button", "left"))
    p.mouse.down(button=button)
    return {"ok": True, "button": button}


def cmd_release(req):
    """Отпустить кнопку мыши."""
    p = page()
    button = str(req.get("button", "left"))
    p.mouse.up(button=button)
    return {"ok": True, "button": button}


def cmd_select(req):
    """Выбрать пункт в нативном выпадающем списке <select>."""
    el = page().locator(req["selector"]).first
    if "value" in req:
        el.select_option(value=req["value"], timeout=10000)
    elif "label" in req:
        el.select_option(label=req["label"], timeout=10000)
    elif "index" in req:
        el.select_option(index=int(req["index"]), timeout=10000)
    else:
        raise ValueError("нужно value, label или index")
    return {"ok": True}


def cmd_history(req):
    """Назад, вперёд или перезагрузить — как кнопки в самом браузере."""
    p = page()
    direction = str(req.get("direction", "back"))
    if direction == "back":
        p.go_back(wait_until="domcontentloaded", timeout=20000)
    elif direction == "forward":
        p.go_forward(wait_until="domcontentloaded", timeout=20000)
    elif direction == "reload":
        p.reload(wait_until="domcontentloaded", timeout=30000)
    else:
        raise ValueError("direction: back, forward или reload")
    return {"ok": True, "url": p.url, "title": _page_title(p)}


def cmd_tab_open(req):
    """Открыть новую вкладку и переключиться на неё."""
    global current_page
    page()   # оживить браузер, если он упал
    with state_lock:
        pg = context.new_page()
        try:
            if req.get("url"):
                pg.goto(_with_scheme(req["url"]), wait_until="domcontentloaded", timeout=30000)
        except Exception:
            # При повторе не оставляем вкладку с ошибкой и старую активную в фоне.
            try:
                pg.close()
                if current_page is not None and not current_page.is_closed():
                    current_page.bring_to_front()
            except Exception:
                pass
            raise
        current_page = pg
        _mouse_state["known"] = False
    return {"ok": True, "url": pg.url, "title": _page_title(pg)}


def _tab_index(value, count):
    if isinstance(value, str) and value.strip().isascii() and value.strip().isdecimal():
        value = int(value.strip())
    if type(value) is not int or not 0 <= value < count:
        raise ValueError(f"нет вкладки {value}: всего {count}")
    return value


def cmd_tab_switch(req):
    """Переключиться на вкладку по номеру из списка tabs (с нуля)."""
    global current_page
    page()   # оживить браузер, если он упал
    with state_lock:
        pages = list(context.pages)
        idx = _tab_index(req.get("index"), len(pages))
        target = pages[idx]
        target.bring_to_front()
        if target is not current_page:
            _mouse_state["known"] = False
        current_page = target
    return {"ok": True, "url": target.url, "title": _page_title(target)}


def cmd_tab_close(req):
    """Закрыть вкладку по номеру; без номера — текущую."""
    global current_page
    page()   # оживить браузер, если он упал
    with state_lock:
        pages = list(context.pages)
        if "index" in req:
            idx = _tab_index(req["index"], len(pages))
            target = pages[idx]
        else:
            target = current_page or (pages[-1] if pages else None)
        if target is None:
            raise ValueError("нет открытых вкладок")
        was_current = current_page is None or target is current_page
        position = pages.index(target)
        target.close()
        remaining = [pg for pg in context.pages if not pg.is_closed()]
        if was_current:
            # Закрытие фоновой вкладки не должно менять текущую; при закрытии
            # текущей берём соседнюю и реально выводим её вперёд.
            current_page = None
            _mouse_state["known"] = False
            if remaining:
                neighbour = remaining[min(position, len(remaining) - 1)]
                try:
                    neighbour.bring_to_front()
                except Exception as error:
                    return {"error": f"Вкладка закрыта, переключиться не удалось: {error}",
                            "remaining": len(remaining)}
                current_page = neighbour
    return {"ok": True, "remaining": len(remaining)}


def cmd_upload(req):
    """Приложить файл к полю загрузки на сайте (input[type=file])."""
    el = page().locator(req["selector"]).first
    el.set_input_files(req["path"], timeout=15000)
    return {"ok": True}


def cmd_unmute(req):
    """Разбудить звук на странице: настоящий клик, play, снять mute.

    Человек, открывший видео, нажимает play — и слышит. Браузер разрешает
    звук только после ДОВЕРЕННОГО жеста, и это не формальность: play() из
    evaluate() отклоняется с NotAllowedError, ролик остаётся на паузе, а
    запись выходит тишиной. Проверено на живом Firefox: paused оставался
    true, пока по странице не кликнули мышью playwright.

    Поэтому жест делается по-настоящему, но по-разному для двух случаев:
    ролик на паузе — клик по нему самому (он же его и запускает), ролик
    играет беззвучно — клик по пустому месту (по играющему клик его бы
    остановил), а mute снимается уже из скрипта. Второй случай — обычный
    для лент и YouTube: они автовоспроизводят именно беззвучно.
    """
    p = page()
    # Где на странице лежат media-элементы, играют ли они и слышно ли их.
    # Клик по стоящему на паузе ролику запускает его; клик по играющему —
    # ставит на паузу, а нам нужен звук, а не пауза. Поэтому смотрим на
    # состояние, а не кликаем вслепую.
    boxes = p.evaluate("""() => {
        const out = [];
        for (const el of document.querySelectorAll('video, audio')) {
            const r = el.getBoundingClientRect();
            if (r.width > 8 && r.height > 8) {
                out.push({tag: el.tagName.toLowerCase(), paused: el.paused,
                          muted: el.muted || el.volume === 0,
                          x: r.x + r.width / 2, y: r.y + r.height / 2});
            }
        }
        return out;
    }""") or []
    clicked = []
    # Жест нужен в двух случаях, и делается по-разному:
    #  • ролик стоит на паузе — кликаем по нему самому: этот клик его и
    #    запускает, и засчитывается как действие человека;
    #  • ролик играет беззвучно (так автовоспроизводит YouTube и почти все
    #    ленты) — по нему НЕ кликаем, иначе он встанет; активацию документу
    #    даёт клик по пустому месту, а mute снимается уже из скрипта.
    needs_document_gesture = any(box.get("muted") for box in boxes)
    for box in boxes[:2]:
        # два элемента — предел только для КЛИКОВ: у плееров бывает по
        # несколько <video>, и кликать по каждому подряд значит гонять курсор
        # без пользы. Решение о жесте выше смотрит на все элементы: беззвучный
        # третий ролик иначе оставался бы без активации документа.
        if not box.get("paused"):
            continue
        try:
            x, y = float(box["x"]), float(box["y"])
            start = _current_mouse() if _mouse_state["known"] else None
            if start is None:
                w, h = p.evaluate("() => [window.innerWidth, window.innerHeight]")
                start = (w / 2, h / 2)
            _human_move(p, start[0], start[1], x, y)
            _mouse_state.update({"x": x, "y": y, "known": True})
            p.mouse.click(x, y)
            clicked.append(box["tag"])
        except Exception:
            continue
    if needs_document_gesture or not boxes:
        # Клик по пустому месту, где нет ссылки, кнопки и самого ролика:
        # иначе жест увёл бы на другую страницу или остановил воспроизведение.
        # Активации документа хватает и на снятие mute, и на пробуждение
        # контекста WebAudio у плееров-«радио».
        try:
            spot = p.evaluate("""() => {
                const w = window.innerWidth, h = window.innerHeight;
                for (let gy = 0.25; gy <= 0.75; gy += 0.25) {
                    for (let gx = 0.25; gx <= 0.75; gx += 0.25) {
                        const x = w * gx, y = h * gy;
                        const el = document.elementFromPoint(x, y);
                        if (!el) continue;
                        if (el.closest('a, button, input, select, textarea, [onclick]')) continue;
                        // по самому ролику не кликаем даже здесь: у него
                        // могут быть контролы, и клик его остановит
                        if (el.closest('video, audio')) continue;
                        return {x: x, y: y};
                    }
                }
                return null;
            }""")
            if spot:
                p.mouse.click(float(spot["x"]), float(spot["y"]))
                clicked.append("document")
        except Exception:
            pass
    # Теперь, когда документ активирован, звук можно включить из скрипта
    js = """(() => {
        const started = [];
        for (const el of document.querySelectorAll('video, audio')) {
            try {
                el.muted = false;
                el.volume = 1;
                if (el.paused) {
                    const r = el.play();
                    if (r && r.catch) r.catch(() => {});
                }
                started.push(el.tagName.toLowerCase());
            } catch (e) {}
        }
        // WebAudio: усыплённый контекст надо разбудить явно
        try {
            if (window.__raineAudio) window.__raineAudio.resume();
            for (const key of Object.keys(window)) {
                const v = window[key];
                if (v instanceof AudioContext && v.state !== 'running') v.resume();
            }
        } catch (e) {}
        return started.join(',');
    })()"""
    r = _evaluate_with_timeout(js)
    return {"ok": True, "started": r if isinstance(r, str) else "",
            "clicked": ",".join(clicked)}


def cmd_audio(req):
    """Записать звук, который сейчас играет браузер, и отдать WAV.

    Видео, музыка, голос в ролике — всё это человек слышит, и она тоже
    должна. Браузер выводит звук в виртуальный выход (см. ensure_audio_sink),
    а здесь мы записываем его monitor тем же parec, что пишет и системный
    звук. Длительность ограничена: 15 секунд по умолчанию, 60 максимум —
    дольше держать единственный поток моста нельзя.

    Если захвата нет (нет PipeWire/Pulse, нет parec) — честная ошибка, а не
    тишина: пустой WAV выглядел бы как «в ролике ничего не звучит».
    """
    if not ensure_audio_sink():
        raise RuntimeError("звук браузера недоступен: нет виртуального выхода "
                           "(нужны PipeWire или PulseAudio и parec)")
    try:
        seconds = float(req.get("seconds", 15))
    except (TypeError, ValueError):
        seconds = 15.0
    seconds = max(1.0, min(60.0, seconds))
    # Что на странице вообще звучит: тишина в записи значит разное в двух
    # случаях. Ничего не играет — она не нажала play; играет, но беззвучно —
    # это ответ сайта, а не сбой захвата. Без этой разницы оба случая
    # выглядели одинаково, и она говорила «в ролике тихо» про ролик,
    # который просто стоял на паузе.
    playing = 0
    try:
        playing = page().evaluate("""() => {
            let n = 0;
            for (const el of document.querySelectorAll('video, audio')) {
                if (!el.paused && !el.ended) n++;
            }
            return n;
        }""") or 0
    except Exception:
        pass
    with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as handle:
        path = handle.name
    process = None
    try:
        # parec пишет непрерывно и сам не останавливается: срок задаётся
        # сигналом. Иначе запись висела бы, пока не кончится таймаут
        # subprocess, и звук не отдавался вовсе.
        process = _subprocess.Popen(
            ["parec", f"--device={AUDIO_SINK}.monitor", "--format=s16le",
             "--rate=16000", "--channels=1", "--file-format=wav",
             "--latency-msec=50", path],
            stdout=_subprocess.DEVNULL, stderr=_subprocess.PIPE)
        try:
            process.wait(timeout=seconds)
        except _subprocess.TimeoutExpired:
            # записали ровно столько, сколько просили
            process.terminate()
            try:
                process.wait(timeout=5)
            except _subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        error = process.stderr.read().decode("utf-8", "replace").strip() if process.stderr else ""
        if process.returncode not in (0, -15, 143):
            raise RuntimeError("parec не записал звук: " + error[:200])
        data = pathlib.Path(path).read_bytes()
    finally:
        # wait(timeout) после kill мог бросить TimeoutExpired повторно, а
        # interrupt главного потока — оставить parec писать в файл вечно:
        # процесс и временный файл убираем в любом выходе, не только счастливом
        try:
            if process is not None and process.poll() is None:
                process.kill()
                process.wait(timeout=5)
        except Exception:
            pass
        try:
            if process is not None and process.stderr:
                process.stderr.close()
        except Exception:
            pass
        # Файл — тоже в finally: ошибка parec/чтения раньше уносила исключение
        # мимо удаления, и /tmp копил осиротевшие WAV.
        try:
            os.unlink(path)
        except OSError:
            pass
    if len(data) < 100:
        raise RuntimeError("звука не записалось — возможно, в браузере сейчас тишина")
    return {"ok": True, "audio": base64.b64encode(data).decode(),
            "seconds": seconds, "playing": int(playing)}


def cmd_download(req):
    """Кликнуть по ссылке/кнопке и дождаться скачанного файла."""
    p = page()
    timeout = float(req.get("timeout", 20))
    if not 0.001 <= timeout < float("inf"):
        raise ValueError("таймаут скачивания должен быть не меньше миллисекунды")
    try:
        # Слушаем событие контекста: ссылки, открывающие файл в новой
        # вкладке, раньше терялись — событие ловилось только на этой странице
        with p.context.expect_event("download", timeout=int(timeout * 1000)) as dl_info:
            if req.get("selector"):
                p.locator(req["selector"]).first.click(timeout=15000)
            else:
                x, y = _to_page_coords(p, req)
                if _current_mouse() is not None:
                    _human_move(p, *_current_mouse(), x, y)
                else:
                    p.mouse.move(x, y)
                _mouse_state.update({"x": x, "y": y, "known": True})
                p.mouse.click(x, y)
        download = dl_info.value
    except Exception as e:
        # отличаем таймаут ожидания файла (элемент не ведёт на файл) от
        # таймаута клика по селектору (плохой селектор) — причины разные
        if type(e).__name__ == "TimeoutError" and "download" in str(e).lower():
            raise RuntimeError(f"за {int(timeout)} с файл не начал скачиваться — "
                               "похоже, этот элемент не ведёт на файл") from e
        raise
    try:
        suggested = download.suggested_filename or "download"
        name = os.path.basename(suggested.replace("\\", "/")) or "download"
        if name in (".", ".."):
            name = "download"
        base = pathlib.Path(req.get("dir") or os.path.expanduser("~/Downloads")).expanduser().resolve()
        base.mkdir(parents=True, exist_ok=True)
        # Резервируем имя без перезаписи: параллельная загрузка могла занять
        # его между exists() и save_as(). Ссылки тоже считаются занятыми.
        target = base / name
        stem, suffix = target.stem, target.suffix
        for n in range(1, 1001):
            if n > 1:
                target = base / f"{stem}-{n if n < 1000 else time.time_ns()}{suffix}"
            try:
                target.touch(mode=0o600, exist_ok=False)
                break
            except FileExistsError:
                continue
        else:
            raise FileExistsError("не удалось подобрать имя скачанного файла")
        try:
            download.save_as(str(target))
        except BaseException:
            target.unlink(missing_ok=True)
            raise
        return {"ok": True, "path": str(target), "filename": target.name}
    finally:
        # Убираем временную копию Playwright и при ошибке сохранения.
        try:
            download.delete()
        except Exception:
            pass


# ── закладки ──
# Управляемый файл рядом с профилем: живой Firefox держит Places DB залоченной,
# писать в неё из моста нельзя. Человеку закладка нужна для быстрого возврата —
# её и решает «bookmark: сохранить адрес текущей страницы» + «bookmarks: список».
BOOKMARKS_FILE = pathlib.Path(os.environ.get("FF_BRIDGE_BOOKMARKS",
    os.path.expanduser("~/.camoufox_bookmarks.txt")))


def load_bookmarks():
    try:
        lines = BOOKMARKS_FILE.read_text(encoding="utf-8").splitlines()
    except FileNotFoundError:
        return []
    # При ошибке чтения не выдаём пустой список: добавление закладки
    # перезаписало бы весь файл одной новой строкой.
    bookmarks = []
    for line in lines:
        if not line.strip():
            continue
        if "\t" in line:
            title, url = line.split("\t", 1)
            if url.strip():
                bookmarks.append((title.strip(), url.strip()))
        elif not line.lstrip().startswith("#"):
            bookmarks.append(("", line.strip()))
    return bookmarks


def save_bookmarks(bookmarks):
    # Tab/перевод строки в названии сдвигает разделитель и создаёт лишнюю
    # запись при следующем чтении — закладка теряется.
    def clean(value):
        return " ".join(str(value or "").replace("\t", " ").splitlines()).strip()
    lines = [f"{clean(t)}\t{clean(u)}" for t, u in bookmarks]
    content = "\n".join(lines) + ("\n" if lines else "")
    # атомарно, как остальная память Java: падение посреди записи оставило бы
    # обрезанный файл, и все закладки пропали бы разом
    target = BOOKMARKS_FILE.resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=target.parent,
                                         prefix=".bookmarks-", delete=False) as handle:
            tmp = pathlib.Path(handle.name)
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, target)
    finally:
        if tmp is not None:
            tmp.unlink(missing_ok=True)


def cmd_bookmark(req):
    """Сохранить адрес текущей страницы (или заданный URL) в закладки."""
    url = (req.get("url") or "").strip()
    if not url:
        url = page().url
    title = (req.get("title") or "").strip()
    if not title:
        try:
            current = page()
            title = current.title() if current.url == url else ""
        except Exception:
            title = ""
    if not url or url in ("about:blank", ""):
        return {"error": "no page to bookmark"}
    bookmarks = load_bookmarks()
    if any(existing == url for _, existing in bookmarks):
        return {"ok": True, "url": url, "note": "already bookmarked",
                "total": len(bookmarks)}
    bookmarks.append((title, url))
    save_bookmarks(bookmarks)
    return {"ok": True, "url": url, "title": title, "total": len(bookmarks)}


def cmd_bookmarks(req):
    """Список закладок: адрес → название. Открыть — через navigate."""
    bookmarks = load_bookmarks()
    return {"ok": True, "bookmarks": [{"title": t, "url": u} for t, u in bookmarks]}


def cmd_bookmark_remove(req):
    """Убрать закладку по URL (или текущей страницы, если URL не задан)."""
    url = (req.get("url") or "").strip() or page().url
    bookmarks = load_bookmarks()
    before = len(bookmarks)
    bookmarks = [(t, u) for t, u in bookmarks if u != url]
    if len(bookmarks) == before:
        return {"error": f"no bookmark for {url}"}
    save_bookmarks(bookmarks)
    return {"ok": True, "total": len(bookmarks)}


COMMANDS = {
    "navigate": cmd_navigate, "screenshot": cmd_screenshot, "click": cmd_click,
    "ui_click": cmd_ui_click,
    "fill": cmd_fill,
    "type": cmd_type, "key": cmd_key, "scroll": cmd_scroll, "drag": cmd_drag, "draw": cmd_draw,
    "eval": cmd_eval, "html": cmd_html, "text": cmd_text, "tabs": cmd_tabs, "close": cmd_close,
    "bookmark": cmd_bookmark, "bookmarks": cmd_bookmarks, "bookmark_remove": cmd_bookmark_remove,
    "move": cmd_move, "hover": cmd_hover, "press": cmd_press, "release": cmd_release,
    "select": cmd_select, "history": cmd_history,
    "tab_open": cmd_tab_open, "tab_switch": cmd_tab_switch, "tab_close": cmd_tab_close,
    "upload": cmd_upload, "download": cmd_download, "audio": cmd_audio,
    "unmute": cmd_unmute,
}


def send_json(sock, obj):
    # ensure_ascii=False + errors="replace": заголовки и innerText приходят
    # из UTF-16 DOM и могут содержать одиночный суррогат. json.dumps его
    # пропускает, а строгий .encode() падает — команда возвращала ошибку,
    # хотя страница уже открылась.
    data = (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8", "replace")
    # Сокет неблокирующий: sendall при полном буфере бросает BlockingIOError
    # уже после частичной отправки — хвост теряется, а большие ответы
    # (скриншоты, сотни КБ base64) рвут связь. Шлём циклом, ожидая
    # готовность сокета; не читает дольше 60 с — честная ошибка.
    deadline = time.monotonic() + 60
    data = memoryview(data)
    while data:
        # проверка на каждом витке: медленный, но постоянно читающий клиент
        # иначе держал бы отправку бесконечно (проверка была только в ветке
        # «сокет не готов»)
        if time.monotonic() > deadline:
            raise OSError("клиент не принимает ответ дольше 60 с")
        _, writable, _ = select.select([], [sock], [], 1.0)
        if not writable:
            continue
        try:
            sent = sock.send(data)
        except (BlockingIOError, InterruptedError):
            continue
        if sent == 0:
            raise ConnectionError("клиент закрыл соединение")
        data = data[sent:]


# Playwright sync API привязан к потоку запуска (greenlet), поэтому все
# команды выполняются в главном потоке. Клиентские сокеты читаются
# неблокирующе, команда исполняется сразу по прибытии, ответ уходит тому же
# сокету.

clients = set()


def process_buffer(sock, data):
    # Один recv может содержать конец длинной команды и начало следующей.
    # Ограничение относится к каждой строке по отдельности.
    while b"\n" in data:
        raw, data = data.split(b"\n", 1)
        if len(raw) > MAX_LINE or not process_line(sock, raw.decode("utf-8", errors="replace")):
            return False, b""
    return len(data) <= MAX_LINE, data


def process_line(sock, line):
    """Обрабатывает одну команду. Ошибка отправки наружу не выходит.

    Клиент мог умереть (Java убита, сокет закрыт) — тогда send_json бросает
    OSError, и раньше это исключение уносило главный цикл: мост падал вместе
    с браузером из-за одного мёртвого соединения.
    """
    line = line.strip()
    if not line:
        return True
    try:
        req = json.loads(line)
        # Без верного токена не выполняем ничего: команды приходят только от
        # Java, а не от любого локального клиента/страницы на loopback.
        token = req.get("token") if isinstance(req, dict) else None
        if not isinstance(token, str) or not hmac.compare_digest(token.encode(), COMMAND_TOKEN.encode()):
            result = {"error": "unauthorized"}
        else:
            action = req.get("action")
            fn = COMMANDS.get(action)
            if fn is None:
                result = {"error": f"unknown action: {action}"}
            else:
                result = fn(req)
                result["action"] = action
    except Exception as e:
        traceback.print_exc()
        result = {"error": str(e), "trace": traceback.format_exc()[-500:]}
    # Отправка — отдельно от выполнения. Если send_json упал уже после
    # частичной записи, повторная отправка объекта ошибки дописала бы в тот
    # же поток второй JSON: Java получила бы битую строку и ждала бы до
    # своего таймаута. Мёртвое соединение просто закрывается вызывающим.
    try:
        send_json(sock, result)
        return True
    except Exception:
        return False


def kill_stale_browsers():
    """Гасит зомби-браузеры этого профиля: после жёсткого краша они держат
    лок профиля, и новый запуск падает с profile-in-use. Общая функция для
    живого моста и ручного входа (scripts/camoufox-login.py): вход обязан
    работать именно тогда, когда прежний браузер умер не по-хорошему."""
    import signal as _signal
    zombies = browser_pids()
    for pid in zombies:
        try: os.kill(pid, _signal.SIGTERM)
        except OSError: pass
    if zombies:
        time.sleep(1.0)
        for pid in browser_pids():
            try: os.kill(pid, _signal.SIGKILL)
            except OSError: pass
        time.sleep(0.5)


def launch_browser(pw):
    """Поднимает Camoufox. Вызывается на старте и повторно — если браузер
    умер (краш, Xvfb упал, ручной kill): профиль персистентный, сессии ВК
    выживают, так что пересоздание контекста возвращает всё как было."""
    global context, PW, headless
    headless = os.environ.get("FF_BRIDGE_HEADLESS", "false") == "true"
    # зомби-камоуфокс от жёсткого краша держит лок профиля: гасим до запуска
    kill_stale_browsers()
    PW = pw
    try:
        drop_profile_search_stub(PROFILE_DIR)
    except Exception:
        traceback.print_exc()
    context = pw.firefox.launch_persistent_context(PROFILE_DIR, **bot_launch_options(headless))


def bot_launch_options(headless=False):
    """Опции запуска браузера — в одном месте для моста и для ручного входа
    (scripts/camoufox-login.py): профиль и отпечаток обязаны совпадать, иначе
    входы выполнены другим браузером, чем тот, которым она ходит по сайтам."""
    # Громкость и наличие захвата решаются В ОДИН момент — при запуске.
    # Раньше QUIET_PREFS считался на импорте, а PULSE_SINK проверялся здесь:
    # если захват появлялся позже, браузер молчал; если исчезал — звук уходил
    # в колонки пользователя. Оба исхода запрещены.
    audio_env = browser_audio_env()
    capture_ok = ensure_audio_sink()
    if capture_ok:
        audio_env["PULSE_SINK"] = AUDIO_SINK
        audio_env["PIPEWIRE_NODE"] = AUDIO_SINK
    else:
        # Наследованный из окружения PULSE_SINK — чужая колонка/наушники.
        # Без capture браузер обязан молчать, а не играть в комнату.
        audio_env.pop("PULSE_SINK", None)
        audio_env.pop("PIPEWIRE_NODE", None)
    prefs = {"media.volume_scale": f"{1.0 if capture_ok else _volume_scale()}"}
    options = camoufox.launch_options(
        os=["windows"],
        locale=[_LOCALE],
        headless=headless,
        humanize=True,
        i_know_what_im_doing=True,
        window=(_WIDTH, _HEIGHT),
        firefox_user_prefs=prefs,
        # P1: без env браузер наследовал реальный DISPLAY=:0 и открывал окно
        # на десктопе пользователя, пока вся window-логика смотрела в Xvfb
        # Явные ключи идут ПОСЛЕ audio_env: иначе унаследованный из окружения
        # GDK_BACKEND=wayland перебивал x11 и ломал координаты окна.
        env={**audio_env, "DISPLAY": _X_DISPLAY, "MOZ_ENABLE_WAYLAND": "0",
             "GDK_BACKEND": "x11"},
    )
    # Таймзона и UA — опции контекста Playwright, а не launch-аргументы:
    # раньше настройки браузера из конфига не применялись вовсе
    if _TIMEZONE:
        options["timezone_id"] = _TIMEZONE
    if _USER_AGENT:
        options["user_agent"] = _USER_AGENT
    return options


def main():
    # Гасим браузер по сигналу: Java закрывает мост SIGTERM-ом, и без
    # обработчика `with sync_playwright()` не срабатывает — camoufox
    # осиротевал с залоченным профилем и окном на Xvfb до ручного kill
    import signal

    def _graceful(signum, frame):
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, _graceful)
    signal.signal(signal.SIGINT, _graceful)

    headless = os.environ.get("FF_BRIDGE_HEADLESS", "false") == "true"
    print(f"[ffbridge] запуск Camoufox (headless={headless}, профиль {PROFILE_DIR}, дисплей {_X_DISPLAY})...",
          flush=True)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            server.bind(("127.0.0.1", BRIDGE_PORT))
        except (OSError, OverflowError) as e:
            print(f"[ffbridge] не удалось занять порт {BRIDGE_PORT}: {e}", flush=True)
            raise SystemExit(1) from e
        # Занимаем порт до запуска Firefox: второй мост не должен трогать
        # профиль работающего. Принимаем клиентов после готовности браузера.
        with sync_playwright() as pw:
            launch_browser(pw)
            server.listen(4)
            server.setblocking(False)
            print(f"[ffbridge] слушает 127.0.0.1:{BRIDGE_PORT}", flush=True)
            serve(server)


def serve(server):
    buffers = {}
    try:
        while True:
            try:
                conn, _ = server.accept()
                conn.setblocking(False)
                clients.add(conn)
                buffers[conn] = b""
            except BlockingIOError:
                pass
            except OSError as e:
                print(f"[ffbridge] accept failed: {e}", flush=True)
            try:
                readable, _, _ = select.select(list(clients), [], [], 0.05)
            except (OSError, ValueError) as e:
                # закрытый извне дескриптор роняет select: мост не должен
                # из-за этого умирать вместе с браузером
                for sock in list(clients):
                    if sock.fileno() < 0:
                        clients.discard(sock)
                        buffers.pop(sock, None)
                print(f"[ffbridge] select failed: {e}", flush=True)
                time.sleep(0.05)
                continue
            for sock in readable:
                try:
                    data = sock.recv(65536)
                    if not data:
                        clients.discard(sock); buffers.pop(sock, None); sock.close(); continue
                    # буфер в байтах: многострочный UTF-8, разрезанный recv'ом
                    # пополам, иначе даёт U+FFFD в заголовках страниц
                    buffers[sock] = buffers.get(sock, b"") + data
                    alive, buffers[sock] = process_buffer(sock, buffers[sock])
                    if not alive:
                        # клиент не принял ответ: соединение мертво, закрываем,
                        # иначе следующий ответ снова упадёт на нём же
                        clients.discard(sock); buffers.pop(sock, None)
                        try:
                            sock.close()
                        except Exception:
                            pass
                except (ConnectionResetError, BrokenPipeError, OSError):
                    clients.discard(sock); buffers.pop(sock, None)
                    try:
                        sock.close()
                    except Exception:
                        pass
    finally:
        for sock in clients:
            sock.close()
        clients.clear()


if __name__ == "__main__":
    main()
