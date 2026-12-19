#!/bin/sh
# Проверяет все коммиты, достижимые из указанной ревизии: формат, трейлер
# сессии и отсутствие личной почты. Локальные хуки можно не включить,
# поэтому CI повторяет их правила.
#
# Сам личный адрес здесь не назван: репозиторий публичный. Разрешены только
# noreply-адреса, всё остальное считается личным.
set -eu

rev=${1:-HEAD}
hook="$(cd "$(dirname "$0")/.." && pwd)/.githooks/commit-msg"
message=$(mktemp)
trap 'rm -f "$message"' EXIT
failed=0

problem() {
    echo "$(git log -1 --format='%h %s' "$sha"): $1" >&2
    failed=1
}

for sha in $(git rev-list "$rev"); do
    git log -1 --format=%B "$sha" >"$message"

    if [ "$(git rev-list --no-walk --count --merges "$sha")" = 0 ]; then
        "$hook" "$message" || problem 'неверный формат сообщения'
    fi

    trailers=$(git log -1 --format='%(trailers:only,unfold)' "$sha")
    printf '%s\n' "$trailers" |
        grep -Eq '^(Claude-Session: [0-9a-f-]{36}|Manual-Edit: true)$' ||
        problem 'нет трейлера Claude-Session или Manual-Edit'

    # Адрес не печатается: журнал CI публичный.
    foreign=$({ git log -1 --format='%ae%n%ce' "$sha"; cat "$message"; } |
        grep -Eo '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}' |
        grep -Evc '^(.+@users\.noreply\.github\.com|noreply@(github|anthropic)\.com)$' || true)
    [ "$foreign" = 0 ] || problem 'личная почта в авторе, коммитере или сообщении'
done

[ "$failed" = 0 ] && echo "Коммиты проверены: $(git rev-list --count "$rev")"
exit "$failed"
