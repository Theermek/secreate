#!/usr/bin/env python3
"""Запускает тесты инструментов, каждый класс в своём процессе параллельно.

Тесты почти всё время ждут git, последовательно они не укладываются
в проверку перед коммитом.
"""
import subprocess
import sys
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

TESTS = Path(__file__).parent / "tests"


def classes(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            yield from classes(item)
        else:
            # Файл с ошибкой импорта попадает сюда как _FailedTest.
            yield type(item)


def run(name):
    return subprocess.run([sys.executable, "-m", "unittest", name], cwd=TESTS,
                          capture_output=True, text=True)


def main():
    loader = unittest.TestLoader()
    suite = loader.discover(str(TESTS))
    if loader.errors:
        print("\n".join(loader.errors), file=sys.stderr)
        return 1
    names = sorted({f"{cls.__module__}.{cls.__qualname__}" for cls in classes(suite)})
    if not names:
        print("Тесты инструментов не найдены.", file=sys.stderr)
        return 1
    with ThreadPoolExecutor() as pool:
        results = list(pool.map(run, names))
    failed = [result for result in results if result.returncode != 0]
    for result in failed:
        print(result.stdout + result.stderr, file=sys.stderr)
    print(f"Тесты инструментов: {suite.countTestCases()}, классов с падениями: {len(failed)}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
