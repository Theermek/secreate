#!/usr/bin/env python3
"""Можно ли влить PR без пользователя по решению 029.

merge_policy.py <база> <коммит> <номер PR>: код 0 — можно, 3 — PR ждёт, причины
напечатаны. Любой другой код — сбой самой проверки, вливать тоже нельзя.

Разрешено только перечисленное в FREE, остальное ждёт: новый файл настроек не
пройдёт лишь потому, что о нём здесь забыли.
"""
import re
import subprocess
import sys

WAIT = 3

JOURNAL = re.compile(r"docs/merges/(core|emulator|ui|main)\.md$")
FREE = re.compile(
    r"(app|emulator|web)/src/|web/(index\.html$|public/)|README\.md$|docs/backlog\.md$"
    rf"|{JOURNAL.pattern}")

# Первое совпадение объясняет отказ. Имена файлов сборки и настроек действуют
# в любом каталоге, в том числе внутри FREE.
PROTECTED = [(reason, re.compile(pattern)) for reason, pattern in (
    ("контракт или спецификация", r"docs/spec/"),
    ("решения", r"docs/decisions\.md$"),
    ("зависимости, образы или сборка",
     r"(.*/)?(pom\.xml|package(-lock)?\.json|\.npmrc|\.nvmrc|Dockerfile|\.dockerignore"
     r"|compose[^/]*\.ya?ml)$|\.mvn/|mvnw|ops/|web/api-types/"),
    ("правила процесса и проверок",
     r"(.*/)?(CLAUDE\.md|AGENTS\.md|biome\.jsonc?|tsconfig[^/]*\.json|[^/]+\.config\.[jt]s"
     r"|junit-platform\.properties|\.editorconfig|\.gitattributes|\.gitignore)$"
     r"|(.*/)?\.claude/|\.githooks/|\.github/|dev$|tools/|contract/|docs/process\.md$"
     r"|docs/merges/README\.md$"),
)]

TEST_FILE = re.compile(r"(^|/)src/test/|\.(test|spec)\.[jt]sx?$|(^|/)__(tests|snapshots)__/|\.snap$")

# Пропажа таких строк ничего не говорит о тесте.
NEUTRAL = re.compile(r"import\b.*|[\s(){}\[\];,]*")

# Добавленные строки, которые ослабляют тест.
SKIP = re.compile(
    r"@Disabled|@Enabled(If|On|For)|\bassum(e|ing)\w*\(|\bAssumptions\b"
    r"|\.(skip|skipIf|runIf|todo|only|fails)\b|\bx(it|test|describe)\("
    r"|^/\*(?!\*)|\.ignoring\w*\(|^return;")
IMAGE = re.compile(r"Container(<[^>]*>)?\(|DockerImageName")
# В новом тесте свой срок ничего не смягчает, в существующем — да.
LIMIT = re.compile(r"@Timeout|\b(test|hook)Timeout\b|\bretry:|\},\s*[\d_]+\s*\)")


def git(*args):
    # Ошибки git видны пользователю и прерывают проверку.
    return subprocess.run(["git", "-c", "core.quotePath=false", *args], check=True,
                          stdout=subprocess.PIPE, text=True).stdout


def protected(path):
    for reason, pattern in PROTECTED:
        if pattern.match(path):
            return reason
    return None if FREE.match(path) else "вне кода треков, журнала и бэклога"


def lines(changes, path):
    """Добавленные и удалённые строки файла."""
    diff = git("diff", "--no-renames", "--no-ext-diff", "--no-color", "-U0", changes,
               "--", f":(literal){path}")
    body = diff.partition("\n@@")[2].split("\n")[1:]
    return tuple([line[1:].strip() for line in body if line[:1] == sign] for sign in "+-")


def weakened(status, added, removed):
    for line in added:
        if SKIP.search(line):
            yield f"тест пропущен или ослаблен: {line}"
        elif IMAGE.search(line):
            yield f"образ в тесте: {line}"
        elif status != "A" and LIMIT.search(line):
            yield f"изменён срок или число повторов: {line}"
    # Исправление от смягчения по строке не отличить, поэтому ждёт и то и другое.
    for line in removed:
        if not NEUTRAL.fullmatch(line):
            yield f"из теста удалено или изменено: {line}"


def reasons(base, head, pr):
    changes = f"{base}...{head}"
    # Без поиска переименований перенос виден как удаление по старому пути.
    entries = git("diff", "--no-renames", "--name-status", "-z", changes).split("\0")[:-1]
    recorded = False
    for status, path in zip(entries[::2], entries[1::2]):
        if reason := protected(path):
            yield f"{path}: {reason}"
        if JOURNAL.match(path):
            added, _ = lines(changes, path)
            recorded |= any(re.match(rf"## PR {pr}\b", line) for line in added)
        if TEST_FILE.search(path):
            if status == "D":
                yield f"{path}: файл теста удалён"
            else:
                for problem in weakened(status, *lines(changes, path)):
                    yield f"{path}: {problem}"
    if not recorded:
        yield f"в docs/merges/<трек>.md нет новой записи «## PR {pr}»"


def main():
    base, head, pr = sys.argv[1:]
    found = list(reasons(base, head, pr))
    for reason in found:
        print(f"- {reason}", file=sys.stderr)
    return WAIT if found else 0


if __name__ == "__main__":
    sys.exit(main())
