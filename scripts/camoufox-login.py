#!/usr/bin/env python3
"""
Ручной вход в аккаунты для её антидетект-браузера (Camoufox).
Открывает ТОТ ЖЕ браузер с ТЕМ ЖЕ профилем и теми же опциями запуска,
что и firefox_bridge.py: все входы остаются ей.
Запускать, когда Raine выключена и мост не поднят: профиль (из
browser_profile_dir, как у живого моста) один, живой браузер держит его
заблокированным.
"""
import os
import sys
import socket
import pathlib

from playwright.sync_api import sync_playwright

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import firefox_bridge

PROFILE = os.environ.get("FF_BRIDGE_PROFILE", os.path.expanduser("~/.camoufox_profile"))
# Порт берём у моста: у него уже есть безопасный разбор (мусор/70000 не
# роняют скрипт сырым ValueError/OverflowError).
PORT = firefox_bridge.BRIDGE_PORT


def bridge_is_up():
    try:
        with socket.create_connection(("127.0.0.1", PORT), timeout=1):
            return True
    except OSError:
        return False


def main():
    if bridge_is_up() and os.environ.get("FF_LOGIN_ALLOW") != "1":
        print(f"[login] мост Camoufox уже поднят на :{PORT} — он держит профиль {PROFILE}.", flush=True)
        print("[login] останови Raine и повтори (или FF_LOGIN_ALLOW=1, если это чужой порт).", flush=True)
        sys.exit(1)
    headless = os.environ.get("FF_LOGIN_HEADLESS", "false") == "true"
    # Тот же профиль, что у моста, но мост сейчас опущен (иначе мы бы сюда не
    # дошли). После жёсткого kill прежний Camoufox мог остаться зомби и
    # держать лок профиля: гасим его до запуска, ровно как живой мост.
    firefox_bridge.kill_stale_browsers()
    firefox_bridge.ensure_google_search()
    with sync_playwright() as pw:
        # опции берём у самого моста, а не дублируем: профиль и отпечаток
        # должны совпадать с тем, с чем она ходит по сайтам. Раньше локаль,
        # окно, таймзона и UA были прописаны здесь отдельно — и при
        # нестандартных browser_locale/timezone/user_agent вход выполнялся
        # с другим браузером, чем у неё
        context = pw.firefox.launch_persistent_context(
            PROFILE, **firefox_bridge.bot_launch_options(headless))
        print(f"[login] профиль {PROFILE}: окно открыто, войди в нужные аккаунты.", flush=True)
        print("[login] закончишь — закрой окно (или Ctrl+C). Входы сохранятся ей.", flush=True)
        try:
            context.wait_for_event("close", timeout=0)
        except KeyboardInterrupt:
            pass
        finally:
            try:
                context.close()
            except Exception:
                pass
        print("[login] браузер закрыт, профиль сохранён.", flush=True)


if __name__ == "__main__":
    main()
