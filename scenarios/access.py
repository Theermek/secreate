"""Роли: каждая операция API приложения без входа, под чужой ролью и над чужим заданием."""
import pathlib
import re
import uuid

from stand import User, expect

CONTRACT = pathlib.Path(__file__).parent.parent / "docs/spec/app.openapi.yaml"
TODAY = "from=2026-01-01&to=2026-01-01"

# Операция контракта: метод, адрес и кому она разрешена.
INITIATOR, OPERATOR, BOTH, ANYONE = "INITIATOR", "OPERATOR", "BOTH", "ANYONE"
OPERATIONS = {
    "getSession": ("GET", "/api/session", BOTH),
    "login": ("POST", "/api/session", ANYONE),
    "logout": ("DELETE", "/api/session", BOTH),
    "createTask": ("POST", "/api/tasks", INITIATOR),
    "listMyTasks": ("GET", "/api/tasks", INITIATOR),
    "getMyTask": ("GET", "/api/tasks/{task}", INITIATOR),
    "getReport": ("GET", "/api/report?" + TODAY, BOTH),
    "listProblemGroups": ("GET", "/api/operator/problems/groups", OPERATOR),
    "listProblems": ("GET", "/api/operator/problems", OPERATOR),
    "dismissProblem": ("POST", "/api/operator/problems/1/dismiss", OPERATOR),
    "resolveConflict": ("POST", "/api/operator/problems/1/resolve", OPERATOR),
    "declareLost": ("POST", "/api/operator/problems/1/declare-lost", OPERATOR),
    "listExchanges": ("GET", "/api/operator/exchanges", OPERATOR),
    "getExchange": ("GET", "/api/operator/exchanges/{task}", OPERATOR),
    "sendNow": ("POST", "/api/operator/exchanges/{task}/send-now", OPERATOR),
    "checkStatus": ("POST", "/api/operator/exchanges/{task}/check-status", OPERATOR),
    "listUnprocessedMessages": ("GET", "/api/operator/unprocessed-messages", OPERATOR),
    "closeUnprocessedMessage": ("POST", "/api/operator/unprocessed-messages/1/close", OPERATOR),
    "startReconciliation": ("POST", "/api/operator/reconciliations", OPERATOR),
    "listReconciliations": ("GET", "/api/operator/reconciliations", OPERATOR),
    "getReconciliation": ("GET", "/api/operator/reconciliations/1", OPERATOR),
}


def refused(user, names, task):
    """Статус ответа по каждой названной операции."""
    answers = {}
    for name in names:
        method, path, _ = OPERATIONS[name]
        body = {} if method == "POST" else None
        answers[name] = user.request(method, path.format(task=task["id"]), body)[0]
    return answers


def s17():
    described = re.findall(r"^\s+operationId: (\w+)$", CONTRACT.read_text(encoding="utf-8"), re.M)
    expect(sorted(OPERATIONS), sorted(described), "проверяются все операции контракта")

    owner = User("initiator1")
    other = User("initiator2")
    operator = User("operator1")
    task = owner.create_task("Чужим не видно")
    own = other.create_task("Своё задание второго инициатора")
    owner.wait_state(task, "DONE")
    other.wait_state(own, "DONE")

    closed = [n for n, o in OPERATIONS.items() if o[2] != ANYONE]
    expect(refused(User(), closed, task), {n: 401 for n in closed}, "без входа")
    for user, role, title in ((owner, OPERATOR, "инициатор"), (operator, INITIATOR, "оператор")):
        names = [n for n, o in OPERATIONS.items() if o[2] == role]
        expect(refused(user, names, task), {n: 403 for n in names}, title + " в чужих операциях")

    expect(other.request("GET", "/api/tasks/" + task["id"])[0], 404, "чужое задание")
    form = {"kind": "REPAIR", "subject": "Чужое", "description": "Исправление чужого",
            "correctsTaskId": task["id"]}
    expect(other.request("POST", "/api/tasks", form, {"Idempotency-Key": str(uuid.uuid4())})[0],
           404, "исправление чужого задания")

    listed = {t["id"] for t in other.every("/api/tasks")}
    expect((own["id"] in listed, task["id"] in listed), (True, False), "свой список")
    expect((other.report(own) is not None, other.report(task)), (True, None), "свой отчёт")
    authors = {i["author"] for i in other.every("/api/report?from=2000-01-01&to=2100-01-01")}
    expect(len(authors), 1, "авторов в отчёте инициатора")
    expect(operator.report(task) is not None, True, "оператор видит в отчёте все задания")
