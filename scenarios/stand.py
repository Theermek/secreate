"""Средства сценариев: приложение и эмулятор только через HTTP, как их видит человек.

Адреса и настройки compose задаёт ./dev scenario.
"""
import datetime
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


def send(opener, method, url, body=None, headers=None):
    """Статус и тело ответа; отказ сервера здесь не ошибка."""
    request = urllib.request.Request(url, method=method, headers=dict(headers or {}))
    if body is not None:
        request.data = json.dumps(body).encode()
        request.add_header("Content-Type", "application/json")
    try:
        with opener.open(request, timeout=10) as response:
            status, text = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, text = error.code, error.read()
    try:
        return status, json.loads(text) if text else None
    except ValueError:
        return status, text.decode(errors="replace")


def call(opener, method, url, body=None, headers=None):
    status, answer = send(opener, method, url, body, headers)
    if status >= 300:
        raise AssertionError("{} {}: {} {}".format(method, url, status, answer))
    return answer


class User:
    """Один браузер: свои cookie и токен CSRF. Без логина — посетитель без входа."""

    def __init__(self, login=None):
        self.base = os.environ["WEB_URL"]
        self.cookies = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))
        try:
            # Ответ 401, нужна только cookie с токеном, которую он приносит.
            self.opener.open(self.base + "/api/session", timeout=10).close()
        except urllib.error.HTTPError as error:
            error.close()
        if login:
            self.post("/api/session", {"login": login, "password": "demo"})

    def get(self, path):
        return call(self.opener, "GET", self.base + path)

    def _headers(self, headers=None):
        token = next(c.value for c in self.cookies if c.name == "XSRF-TOKEN")
        return dict(headers or {}, **{"X-XSRF-TOKEN": token})

    def post(self, path, body, headers=None):
        return call(self.opener, "POST", self.base + path, body, self._headers(headers))

    def request(self, method, path, body=None, headers=None):
        """Статус и тело, чтобы проверить отказ."""
        return send(self.opener, method, self.base + path, body, self._headers(headers))

    def create_task(self, subject, **fields):
        form = {"kind": "REPAIR", "subject": subject, "description": "Демонстрационное задание"}
        form.update(fields)
        return self.post("/api/tasks", form, {"Idempotency-Key": str(uuid.uuid4())})

    # Дальше — то, что видит инициатор.

    def task(self, task):
        return self.get("/api/tasks/" + task["id"])

    def wait_state(self, task, state):
        def reached():
            seen = self.task(task)
            return seen if seen["state"] == state else None

        seen = wait("состояние задания {}".format(state), reached)
        step("✓ инициатор видит {}".format(state))
        return seen

    def every(self, path):
        """Все элементы постраничного списка."""
        items, page = [], 0
        while True:
            separator = "&" if "?" in path else "?"
            answer = self.get("{}{}size=100&page={}".format(path, separator, page))
            items += answer["items"]
            page += 1
            if not answer["items"] or len(items) >= answer["total"]:
                return items

    def report(self, task):
        """Строка отчёта об этом задании или None."""
        today = datetime.date.today()
        day = datetime.timedelta(days=1)
        # С запасом в день: пояс приложения может не совпадать с поясом этой машины.
        items = self.every("/api/report?from={}&to={}".format(today - 2 * day, today + 2 * day))
        return next((i for i in items if i["taskId"] == task["id"]), None)

    # Дальше — то, что видит и делает оператор.

    def exchange(self, task):
        return self.get("/api/operator/exchanges/" + task["id"])

    def wait_exchange(self, task, what, condition):
        """Ждёт карточку обмена, для которой условие истинно."""

        def reached():
            card = self.exchange(task)
            return card if condition(card) else None

        return wait(what, reached)

    def wait_problem(self, task, kind, status="OPEN"):
        card = self.wait_exchange(
            task, "проблема {} в статусе {}".format(kind, status),
            lambda c: problem(c, kind, status))
        step("✓ оператор видит проблему {}: {}".format(kind, status))
        return card

    def queue(self, kind):
        """Номера заданий с открытой проблемой этого вида."""
        return [p["task"]["id"] for p in self.every("/api/operator/problems?kind=" + kind)]


def problem(card, kind, status="OPEN"):
    return next((p for p in card["problems"] if p["kind"] == kind and p["status"] == status), None)


class Emulator:
    def __init__(self):
        self.base = os.environ["EMULATOR_URL"]
        self.opener = urllib.request.build_opener()

    def reset(self):
        call(self.opener, "POST", self.base + "/control/reset")

    def forget(self):
        call(self.opener, "POST", self.base + "/control/forget-operations")
        step("Эмулятор забыл все операции, журнал исполнений остался")

    def submit_foreign(self):
        """Операция, о которой приложение не знает: отправлена в эмулятор напрямую."""
        operation = str(uuid.uuid4())
        content = {"kind": "REPAIR", "subject": "Чужая операция", "description": "Не из приложения"}
        call(self.opener, "PUT", "{}/api/v1/operations/{}".format(self.base, operation), content,
             {"Attempt-Id": str(uuid.uuid4()), "Authorization": "Bearer " + app_token()})
        step("В эмулятор напрямую отправлена неизвестная приложению операция")
        return operation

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
    return result.stdout


def app_token():
    """Ключ, с которым приложение ходит во внешнюю систему, из настроек стенда."""
    config = json.loads(compose("config", "--format", "json"))
    return config["services"]["emulator"]["environment"]["APP_TOKEN"]


def restart_emulator():
    compose("kill", "emulator")
    step("Эмулятор убит")
    compose("up", "-d", "--wait", "emulator")
    # Порт стенда случайный и после перезапуска может стать другим.
    os.environ["EMULATOR_URL"] = "http://" + compose("port", "emulator", "8080").strip()

    def answers():
        try:
            with urllib.request.urlopen(os.environ["EMULATOR_URL"] + "/control/settings",
                                        timeout=5):
                return True
        except OSError:
            return False

    wait("эмулятор отвечает после запуска", answers)
    step("Эмулятор снова работает")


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
