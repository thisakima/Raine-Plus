#!/usr/bin/env bash
#
# Снапшот рабочего дерева: полностью восстановимая копия того, что сейчас на
# диске — включая незакоммиченные правки, новые файлы и то, что в git не
# попадает (prompts/, config.properties). Нужен, чтобы любую работу можно было
# откатить, даже если кто-то (агент или человек) что-то перезапишет.
#
# Использование:
#   bash scripts/snapshot.sh                # имя по времени
#   bash scripts/snapshot.sh перед-подпиской # имя по времени + метка
#   bash scripts/snapshot.sh --list         # что уже есть
#
# Куда кладёт: <репозиторий>/.snapshots/<дата-время>[-метка]/
# Внутри:
#   worktree.tar.gz  — всё дерево (кроме build/.gradle/.git/.snapshots/data/logs)
#   HEAD.txt         — ветка, коммит, время
#   git-status.txt   — какие файлы изменены/новые
#   git-diff.patch   — правки отслеживаемых файлов
#   MANIFEST.txt     — список файлов в архиве
#
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SNAPDIR="$REPO/.snapshots"

if [ "${1:-}" = "--list" ]; then
    if [ ! -d "$SNAPDIR" ]; then
        echo "Снапшотов ещё нет."
        exit 0
    fi
    echo "Снапшоты (новые сверху):"
    find "$SNAPDIR" -mindepth 2 -maxdepth 2 -type f -name worktree.tar.gz -printf '%T@ %h\0' |
        LC_ALL=C sort -z -k1,1nr -k2 |
        while IFS= read -r -d '' item; do
            name="${item##*/}"
            size=$(du -sh "$SNAPDIR/$name" 2>/dev/null | cut -f1)
            label=$(sed -n 's/^label: //p' "$SNAPDIR/$name/HEAD.txt" 2>/dev/null | head -1)
            echo "  $name  ($size)${label:+  — $label}"
        done
    exit $?
fi

LABEL="${1:-}"
# Архив и diff могут содержать ключи и личные настройки.
umask 077
# Метка идёт прямо в имя каталога: «/» или «../» увели бы снапшот (и
# последующий rm -rf при сбое) за пределы .snapshots.
case "$LABEL" in
    *$'\n'*|*$'\r'*) echo "В метке не должно быть переносов строк" >&2; exit 2 ;;
    */*) echo "Метка не должна содержать '/': $LABEL" >&2; exit 2 ;;
esac
STAMP="$(date +%Y%m%d-%H%M%S)"
NAME="$STAMP"
[ -n "$LABEL" ] && NAME="$STAMP-$LABEL"
DEST="$SNAPDIR/$NAME"

# Не перезаписываем соседнюю копию с той же меткой в ту же секунду.
# Только создатель каталога вправе убирать его при неудаче tar.
mkdir -p "$SNAPDIR" || exit 1
if ! mkdir "$DEST" 2>/dev/null; then
    DEST="$(mktemp -d "$SNAPDIR/$NAME-XXXXXXXX")" || exit 1
    NAME="${DEST##*/}"
fi

# Что не кладём в архив: тяжёлое и восстановимое (сборка, кэши, рантайм-данные).
EXCLUDES=(
    --exclude="./build"
    --exclude="./.gradle"
    --exclude="./.git"
    --exclude="./.snapshots"
    --exclude="./data"
    --exclude="./logs"
    --exclude="./cache"
    --exclude="./session"
    --exclude="./.idea"
    --exclude="./node_modules"
    # venv, байткод и дампы JVM к делу не относятся, а весят десятки МБ
    --exclude="./venv_calls"
    --exclude="./__pycache__"
    --exclude="./.pytest_cache"
    --exclude="./hs_err_pid*.log"
)

# Архив дерева. Путь внутри архива относительный (./...), чтобы распаковывать в корень.
# Код возврата проверяется: при полном диске или нехватке прав tar молча
# оставлял обрезанный архив, а скрипт рапортовал «снапшот готов».
if ! tar -czf "$DEST/worktree.tar.gz.partial" -C "$REPO" "${EXCLUDES[@]}" .; then
    echo "tar не смог собрать архив — снапшот неполный: $DEST" >&2
    rm -rf "$DEST"
    exit 1
fi

# Провенанс: где мы в истории и что менялось.
{
    echo "label: ${LABEL:-}"
    echo "date: $(date -Iseconds)"
    echo "branch: $(git -C "$REPO" rev-parse --abbrev-ref HEAD 2>/dev/null || echo '?')"
    echo "commit: $(git -C "$REPO" rev-parse HEAD 2>/dev/null || echo '?')"
    echo "commit_subject: $(git -C "$REPO" log -1 --pretty=%s 2>/dev/null || echo '?')"
} > "$DEST/HEAD.txt"

git -C "$REPO" status --short > "$DEST/git-status.txt" 2>/dev/null || true
# diff только отслеживаемых файлов; новые файлы уже лежат в архиве
git -C "$REPO" diff --binary > "$DEST/git-diff.patch" 2>/dev/null || true
git -C "$REPO" diff --cached --binary > "$DEST/git-diff-staged.patch" 2>/dev/null || true

# Манифест: что именно сохранено, чтобы можно было проверить целостность.
if ! tar -tzf "$DEST/worktree.tar.gz.partial" > "$DEST/MANIFEST.txt"; then
    echo "Не удалось проверить архив: $DEST" >&2
    rm -rf "$DEST"
    exit 1
fi

COUNT=$(wc -l < "$DEST/MANIFEST.txt" 2>/dev/null || echo 0)
if [ "${COUNT:-0}" -eq 0 ]; then
    echo "Архив пуст — снапшот негоден: $DEST" >&2
    rm -rf "$DEST"
    exit 1
fi
# latest должен видеть только уже проверенные архивы.
if ! mv "$DEST/worktree.tar.gz.partial" "$DEST/worktree.tar.gz"; then
    echo "Не удалось завершить снапшот: $DEST" >&2
    exit 1
fi
SIZE=$(du -sh "$DEST" 2>/dev/null | cut -f1)
echo "Снапшот готов: .snapshots/$NAME ($COUNT файлов, $SIZE)"
printf 'Восстановить: bash scripts/restore-snapshot.sh %q\n' "$NAME"
