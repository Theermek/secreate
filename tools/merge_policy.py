#!/usr/bin/env python3
"""Можно ли влить изменения без пользователя по решению 029.

merge_policy.py <база> <коммит>: печатает причины отказа, код 1, если они есть.

Разрешено только перечисленное в FREE, остальное ждёт: новый файл настроек не
пройдёт лишь потому, что о нём здесь забыли. Смысл тестов скрипт не понимает,
поэтому ждёт любое исчезновение строки с тестом, ожиданием или сроком.
"""
import re
import subprocess
import sys
from collections import Counter

FREE = re.compile(
    r"(app|emulator|web)/src/|web/(index\.html$|public/)|README\.md$|docs/backlog\.md$"
    r"|docs/merges/(core|emulator|ui|main)\.md$")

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
     r"|\.editorconfig|\.gitattributes|\.gitignore)$"
     r"|(.*/)?\.claude/|\.githooks/|\.github/|dev$|tools/|contract/|docs/process\.md$"
     r"|docs/merges/README\.md$"),
)]

TEST_FILE = re.compile(r"(^|/)src/test/|\.(test|spec)\.[jt]sx?$|(^|/)__tests__/|^tools/tests/")

SKIP = re.compile(
    r"@Disabled|@EnabledIf|@EnabledOn|@EnabledFor|\bassum(e|ing)\w*\(|\bAssumptions\b"
    r"|\.(skip|skipIf|runIf|todo|only|fails)\b|\bx(it|test|describe)\(|@(unittest\.)?skip")

CHECK = re.compile(
    r"@(Test|ParameterizedTest|RepeatedTest|TestFactory|\w+Source)\b"  # сам тест и его данные
    r"|\b(test|it|describe)(\.\w+)*\(|\bdef test_"
    r"|\b(assert\w*|expect|verify|fail|rejects\w*)\s*\("  # ожидание
    r"|\.(is|has|contains|does|to|starts|ends|matches|all)[A-Z]\w*\("
    r"|\b(Duration|atMost|timeout)\b",  # срок
)


def git(*args):
    return subprocess.run(["git", "-c", "core.quotePath=false", *args], check=True,
                          capture_output=True, text=True).stdout


def protected(path):
    for reason, pattern in PROTECTED:
        if pattern.match(path):
            return reason
    return None if FREE.match(path) else "вне кода треков, журнала и бэклога"


def weakened(diff):
    """Ослабления в изменениях одного файла тестов."""
    removed, added = Counter(), Counter()
    for line in diff.partition("\n@@")[2].splitlines():
        if line[:1] in "+-" and line[1:].strip():
            (added if line[0] == "+" else removed)[line[1:].strip()] += 1
    for line in added - removed:
        if SKIP.search(line):
            yield f"тест пропущен: {line}"
    # Строка, которую только переставили, есть с обеих сторон.
    for line in removed - added:
        if CHECK.search(line):
            yield f"из теста пропало или изменено: {line}"


def reasons(base, head):
    changes = f"{base}...{head}"
    # Без поиска переименований перенос виден как удаление по старому пути.
    entries = git("diff", "--no-renames", "--name-status", "-z", changes).split("\0")[:-1]
    if not entries:
        yield "изменений нет"
        return
    paths = entries[1::2]
    for status, path in zip(entries[::2], paths):
        if reason := protected(path):
            yield f"{path}: {reason}"
        if not TEST_FILE.search(path):
            continue
        if status == "D":
            yield f"{path}: файл теста удалён"
            continue
        diff = git("diff", "--no-renames", "--no-ext-diff", "--no-color", "-U0", changes,
                   "--", f":(literal){path}")
        for problem in weakened(diff):
            yield f"{path}: {problem}"
    if not any(re.match(r"docs/merges/\w+\.md$", path) for path in paths):
        yield "нет записи в docs/merges/<трек>.md"


def main():
    found = list(reasons(*sys.argv[1:3]))
    for reason in found:
        print(f"- {reason}", file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
