#!/usr/bin/env bash
#
# Восстановление рабочего дерева из снапшота.
#
# ВАЖНО: перед восстановлением сам делает снапшот текущего состояния, чтобы
# откат тоже можно было откатить. Ничего не удаляет из .git.
#
# Использование:
#   bash scripts/restore-snapshot.sh --list
#   bash scripts/restore-snapshot.sh latest
#   bash scripts/restore-snapshot.sh 20261114-120000
#   bash scripts/restore-snapshot.sh 20261114-120000 --only src/main/java
#
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SNAPDIR="$REPO/.snapshots"

if [ "${1:-}" = "--list" ] || [ $# -eq 0 ]; then
    exec bash "$REPO/scripts/snapshot.sh" --list
fi

WANT="$1"
shift || true
ONLY=""
while [ $# -gt 0 ]; do
    case "$1" in
        # shift 2 при единственном аргументе падает и НЕ сдвигает позицию:
        # цикл повторялся бы вечно, печатая ошибку
        --only)
            if [ -n "$ONLY" ]; then
                echo "Путь --only можно указать только один раз" >&2
                exit 2
            fi
            # пустое значение иначе означало бы полный откат всего дерева —
            # опаснее, чем явная ошибка аргумента
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "У --only нет значения" >&2
                exit 2
            fi
            ONLY="$2"; shift 2 ;;
        *)
            # неизвестный аргумент молча игнорировался (shift): опечатка в
            # ключе превращалась в ПОЛНЫЙ откат всего дерева вместо ошибки
            echo "Неизвестный аргумент: $1 (поддержан только --only <путь>)" >&2
            exit 2 ;;
    esac
done

if [ -n "$ONLY" ]; then
    # Частичный откат: только указанный префикс. Путь не должен начинаться с
    # «-» (GNU tar принял бы его за опцию) и не должен уводить за пределы дерева.
    case "$ONLY" in
        -*) echo "Недопустимый путь для --only: $ONLY" >&2; exit 2 ;;
        /*) echo "Путь для --only должен быть относительным: $ONLY" >&2; exit 2 ;;
    esac
    case "/${ONLY#./}/" in
        *"/../"*) echo "В пути для --only не должно быть «..»: $ONLY" >&2; exit 2 ;;
    esac
    # Сопоставляем с именами tar без обращения к текущим файлам и ссылкам.
    while [[ "$ONLY" == *//* ]]; do ONLY="${ONLY//\/\//\/}"; done
    while [[ "$ONLY" == ./* ]]; do ONLY="${ONLY#./}"; done
    while [[ "$ONLY" == */./* ]]; do ONLY="${ONLY//\/.\//\/}"; done
    ONLY="${ONLY%/}"
    ONLY="${ONLY%/.}"
    if [[ -z "$ONLY" || "$ONLY" == . ]]; then
        echo "Для --only нужен путь внутри проекта: корень восстановится целиком." >&2
        exit 2
    fi
fi

if [ ! -d "$SNAPDIR" ]; then
    echo "Снапшотов нет: $SNAPDIR"
    exit 1
fi

if [ "$WANT" = "latest" ]; then
    NAME=""
    for archive in "$SNAPDIR"/*/worktree.tar.gz; do
        [ -f "$archive" ] || continue
        if [ -z "$NAME" ] || [ "$archive" -nt "$SNAPDIR/$NAME/worktree.tar.gz" ]; then
            folder="${archive%/*}"
            NAME="${folder##*/}"
        fi
    done
    if [ -z "$NAME" ]; then
        echo "Снапшотов нет: $SNAPDIR" >&2
        exit 1
    fi
else
    NAME="$WANT"
fi

# Имя снапшота приходит из аргумента: без проверки «../../etc» увёл бы
# восстановление за пределы каталога снапшотов
case "$NAME" in
    ""|.|..|*/*)
        echo "Недопустимое имя снапшота: $NAME" >&2
        exit 2 ;;
esac
SRC="$SNAPDIR/$NAME"
if [ ! -f "$SRC/worktree.tar.gz" ]; then
    echo "Нет такого снапшота: $NAME"
    bash "$REPO/scripts/snapshot.sh" --list
    exit 1
fi
members=()
if [ -n "$ONLY" ]; then
    members=("./$ONLY")
fi
if ! tar -tzf "$SRC/worktree.tar.gz" -- "${members[@]}" >/dev/null; then
    echo "Архив не удалось прочитать или в нём нет запрошенного пути. Рабочее дерево не тронуто: $SRC" >&2
    exit 1
fi

echo "Перед откатом сохраняю текущее состояние (на случай ошибки):"
# Код возврата проверяется: если страховка не снялась (диск полон и т. п.),
# затирать дерево без пути назад нельзя — откат отменяется целиком
if ! bash "$REPO/scripts/snapshot.sh" "before-restore-$NAME" >/dev/null; then
    echo "Страховочный снапшот не удался — откат отменяю, дерево не тронуто." >&2
    exit 1
fi
echo "  готово"
echo

echo "Восстанавливаю из $NAME ..."
# Код возврата tar проверяется: раньше диск/права могли оборвать распаковку,
# а скрипт всё равно печатал «восстановлено», оставив дерево полупустым
if [ -n "$ONLY" ]; then
    # В архиве все имена с префиксом «./»: без него tar ищет точное имя,
    # не находит ни одного члена и --only не восстанавливает ничего.
    if ! tar -xzf "$SRC/worktree.tar.gz" -C "$REPO" -- "${members[@]}"; then
        echo "tar не смог восстановить $ONLY — восстановление неполное. Проверь архив и откатись из свежего снапшота." >&2
        exit 1
    fi
    echo "Восстановлено только: $ONLY"
else
    if ! tar -xzf "$SRC/worktree.tar.gz" -C "$REPO"; then
        echo "tar завершился с ошибкой — восстановление неполное, откатись из свежего снапшота." >&2
        exit 1
    fi
    echo "Восстановлено всё дерево."
    # tar только перезаписывает и добавляет: файлы, созданные ПОСЛЕ снапшота,
    # остаются. Для полного отката их придётся убрать руками (git status покажет).
    echo "Внимание: файлы, созданные после снапшота, не удалялись — git status покажет лишних."
fi

echo
echo "Готово. Проверить: git status --short | head"
echo "  (правки в отслеживаемых файлах появились как изменения — это ожидаемо)"
