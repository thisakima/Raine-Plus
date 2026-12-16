#!/usr/bin/env bash
#
# Запуск голосового моста для входящих звонков Telegram.
#
# Пока этот процесс слушает 127.0.0.1:19876, Raine поднимает трубку и говорит
# в реальном времени: слышит собеседника (распознавание речи), думает (LLM) и
# отвечает голосом (синтез). Без моста входящий звонок отклоняется сразу.
#
# Ключи и модели берутся из config.properties (voice_*, hearing_*, llm_*).
# Зависимости уже стоят в venv_calls; если его нет — создаётся сам.

set -euo pipefail

cd "$(dirname "$0")/.."

PYTHON="venv_calls/bin/python"

if [[ ! -x "$PYTHON" ]]; then
    echo "Создаю venv_calls и ставлю зависимости…"
    python3 -m venv venv_calls
    "$PYTHON" -m pip install --upgrade pip >/dev/null
    # версии зафиксированы в requirements-calls.txt: ntgcalls 3.x имеет
    # жёсткие требования к API, «последняя» версия молча ломала бы звонки
    "$PYTHON" -m pip install -r requirements-calls.txt
    "$PYTHON" -m playwright install firefox
fi

if ! "$PYTHON" -c "import ntgcalls, numpy, soundfile, requests, camoufox, playwright" 2>/dev/null; then
    echo "В venv_calls не хватает зависимостей — ставлю по requirements-calls.txt."
    "$PYTHON" -m pip install -r requirements-calls.txt
    "$PYTHON" -m playwright install firefox
fi

# Проверка импортируемости не ловит старую версию: ntgcalls 2.x импортируется
# так же, но падает на API 3.x уже в рантайме звонка. Сверяем хотя бы
# критичную версию с пином и переустанавливаем при расхождении.
PINNED_NTG="$(sed -n 's/^ntgcalls==//p' requirements-calls.txt | head -n1)"
INSTALLED_NTG="$("$PYTHON" -c 'import importlib.metadata as md; print(md.version("ntgcalls"))' 2>/dev/null || true)"
if [[ -n "$PINNED_NTG" && "$INSTALLED_NTG" != "$PINNED_NTG" ]]; then
    echo "ntgcalls ${INSTALLED_NTG:-не установлен}, а нужен ${PINNED_NTG} — обновляю зависимости."
    "$PYTHON" -m pip install -r requirements-calls.txt
    "$PYTHON" -m playwright install firefox
fi

echo "Запускаю мост на 127.0.0.1:${CALL_BRIDGE_PORT:-19876}…"
# -u: без буферизации, иначе логи моста появляются с задержкой
exec "$PYTHON" -u call_bridge.py
