"""Средства сценариев: приложение и эмулятор только через HTTP, как их видит человек.

Адреса и настройки compose задаёт ./dev scenario.
"""
import json
import os
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from http.cookiejar import CookieJar

# Общий срок ожидания одного условия, секунды.
DEADLINE = 60


def step(text):
    print("   " + text, flush=True)


def expect(actual, expected, what):
    if actual != expected:
        raise AssertionError("{}: ожидалось {!r}, получено {!r}".format(what, expected, actual))
    step("✓ {}: {}".format(what, actual))


def wait(what, condition):
    """Опрашивает условие, пока оно не вернёт истинное значение, и возвращает его."""
    end = time.monotonic() + DEADLINE
    while True:
        value = condition()
        if value:
            return value
        if time.monotonic() > end:
            raise AssertionError("за {} с не дождались: {}".format(DEADLINE, what))
        time.sleep(0.2)


def call(opener, method, url, body=None, headers=None):
    request = urllib.request.Request(url, method=method, headers=dict(headers or {}))
    if body is not None:
        request.data = json.dumps(body).encode()
        request.add_header("Content-Type", "application/json")
    try:
        with opener.open(request, timeout=10) as response:
            text = response.read()
    except urllib.error.HTTPError as error:
        raise AssertionError("{} {}: {} {}".format(
            method, url, error.code, error.read().decode(errors="replace"))) from None
    return json.loads(text) if text else None


class User:
    """Один браузер: свои cookie и токен CSRF."""

    def __init__(self, login):
        self.base = os.environ["WEB_URL"]
        self.cookies = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))
        try:
            # Ответ 401, нужна только cookie с токеном, которую он приносит.
            self.opener.open(self.base + "/api/session", timeout=10).close()
        except urllib.error.HTTPError as error:
            error.close()
        self.post("/api/session", {"login": login, "password": "demo"})

    def get(self, path):
        return call(self.opener, "GET", self.base + path)

    def post(self, path, body, headers=None):
        token = next(c.value for c in self.cookies if c.name == "XSRF-TOKEN")
        return call(self.opener, "POST", self.base + path, body,
                    dict(headers or {}, **{"X-XSRF-TOKEN": token}))

    def create_task(self, subject):
        form = {"kind": "REPAIR", "subject": subject, "description": "Демонстрационное задание"}
        return self.post("/api/tasks", form, {"Idempotency-Key": str(uuid.uuid4())})


class Emulator:
    def __init__(self):
        self.base = os.environ["EMULATOR_URL"]
        self.opener = urllib.request.build_opener()

    def reset(self):
        call(self.opener, "POST", self.base + "/control/reset")

    def set(self, **modes):
        call(self.opener, "PATCH", self.base + "/control/settings", modes)
        step("Эмулятор: " + ", ".join("{}={}".format(k, v) for k, v in modes.items()))

    def executions(self, operation_id=None):
        """Число исполнений: по операции или всего в журнале."""
        query = "?operationId=" + operation_id if operation_id else ""
        return call(self.opener, "GET", self.base + "/control/executions" + query)["total"]


def compose(*arguments):
    result = subprocess.run(["docker", "compose", *arguments], capture_output=True, text=True)
    if result.returncode != 0:
        raise AssertionError("docker compose {}: {}".format(" ".join(arguments), result.stderr))


def kill_app():
    compose("kill", "app")
    step("Приложение убито")


def start_app():
    compose("up", "-d", "--wait", "app")

    def answers():
        try:
            with urllib.request.urlopen(os.environ["WEB_URL"] + "/api/health", timeout=5):
                return True
        except OSError:
            return False

    wait("приложение отвечает после запуска", answers)
    step("Приложение снова работает")
