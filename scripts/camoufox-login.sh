#!/usr/bin/env bash
#
# Ручной вход в аккаунты её антидетект-браузера (Camoufox):
# открывает то же окно с тем же профилем, что и мост, так что все входы
# остаются ей. Не куки — сам браузер.
#
# Профиль берётся из config.properties (browser_profile_dir) — ТОТ ЖЕ, что
# использует живой мост через Java. Раньше здесь был захардкожен
# ~/.camoufox_profile, а мост при существующем data/browser/profile ходил
# в него: логины складывались в профиль, которого бот не использует.
#
# Важно: сначала останови Raine (и мост на :19879) — профиль один,
# живой браузер держит его заблокированным.
#
set -euo pipefail

cd "$(dirname "$0")/.."

PYTHON="venv_calls/bin/python"

if [[ ! -x "$PYTHON" ]]; then
    echo "Нет venv_calls — запусти Raine хотя бы раз (создаст его) и повтори." >&2
    exit 1
fi

# скрипту логина нужны camoufox и playwright; состав и версии — те же,
# что у call-bridge.sh (общий requirements-calls.txt), иначе логин и мост
# могли бы разойтись по версиям playwright
if ! "$PYTHON" -c "import camoufox, playwright" 2>/dev/null; then
    echo "В venv_calls нет camoufox/playwright — ставлю…"
    "$PYTHON" -m pip install --upgrade pip >/dev/null
    "$PYTHON" -m pip install -r requirements-calls.txt
    "$PYTHON" -m playwright install firefox
fi

# Импорт не проверяет версию: старый camoufox/playwright поднимется, но
# отпечаток и API будут другими, чем у живого моста. Сверяем пины из
# requirements-calls.txt и обновляемся при расхождении.
PINNED_CF="$(sed -n 's/^camoufox==//p' requirements-calls.txt | head -n1)"
PINNED_PW="$(sed -n 's/^playwright==//p' requirements-calls.txt | head -n1)"
INSTALLED_CF="$("$PYTHON" -c 'import importlib.metadata as md; print(md.version("camoufox"))' 2>/dev/null || true)"
INSTALLED_PW="$("$PYTHON" -c 'import importlib.metadata as md; print(md.version("playwright"))' 2>/dev/null || true)"
if [[ -n "$PINNED_CF" && "$INSTALLED_CF" != "$PINNED_CF" ]] \
        || [[ -n "$PINNED_PW" && "$INSTALLED_PW" != "$PINNED_PW" ]]; then
    echo "camoufox/playwright не совпадают с пинами — обновляю зависимости."
    "$PYTHON" -m pip install -r requirements-calls.txt
    "$PYTHON" -m playwright install firefox
fi

# Профиль — из config.properties (browser_profile_dir), как у живого моста
# в Java. Явный FF_BRIDGE_PROFILE снаружи имеет приоритет.
# Значение читается тем же _config_value, что локаль/таймзона ниже: прежний
# `tr -d ' '` удалял ВСЕ пробелы и превращал «My Profile» в «MyProfile»,
# молча открывая другой профиль.
_config_value() {
    # Java читает RAINE_<KEY> с приоритетом над файлом; вход обязан видеть
    # тот же профиль/локаль, иначе логины уходят в браузер с другим отпечатком.
    local env_name
    env_name="RAINE_$(printf '%s' "$1" | tr '[:lower:]' '[:upper:]')"
    if [[ -n "${!env_name:-}" ]]; then
        printf '%s\n' "${!env_name}"
        return
    fi
    LC_ALL=C sed -nE "1s/^\xef\xbb\xbf//;s/^[[:space:]]*$1([[:space:]]*[=:][[:space:]]*|[[:space:]]+)(.*)$/\2/p" \
        config.properties 2>/dev/null | tail -n 1 | sed 's/[[:space:]]*$//' || true
}
if [[ -z "${FF_BRIDGE_PROFILE:-}" ]]; then
    PROFILE_DIR="$(_config_value browser_profile_dir)"
    # пусто в конфиге = умолчание Config.java, а не чужой ~/.camoufox_profile
    PROFILE_DIR="${PROFILE_DIR:-data/browser/profile}"
    case "$PROFILE_DIR" in
        /*) ;;
        *) PROFILE_DIR="$PWD/$PROFILE_DIR" ;;
    esac
    export FF_BRIDGE_PROFILE="$PROFILE_DIR"
    echo "[login] профиль из config.properties: $FF_BRIDGE_PROFILE"
fi

# Локаль, таймзона, User-Agent и каталог библиотек Firefox — тоже из
# config.properties: Java передаёт их живому мосту (BrowserOptions.applyTo),
# и вход обязан выполняться с тем же отпечатком. Явные FF_BRIDGE_* снаружи
# имеют приоритет. Пустое значение в конфиге значит «как по умолчанию» —
# тогда переменную не ставим.
for pair in "FF_BRIDGE_LOCALE:browser_locale" \
            "FF_BRIDGE_TIMEZONE:browser_timezone" \
            "FF_BRIDGE_UA:browser_user_agent" \
            "FF_BRIDGE_LIBRARY_DIR:browser_firefox_library_dir"; do
    env_name="${pair%%:*}"
    key="${pair##*:}"
    if [[ -z "${!env_name:-}" ]]; then
        value="$(_config_value "$key")"
        if [[ -n "$value" ]]; then
            export "$env_name=$value"
            echo "[login] $key из config.properties: $value"
        fi
    fi
done

exec "$PYTHON" scripts/camoufox-login.py "$@"
