"""Результат работы: когда он появляется и каким его видят инициатор и оператор."""
from stand import Emulator, User, expect, problem, step


def s01():
    emulator = Emulator()
    initiator = User("initiator1")
    # Задержка с запасом: отчёт должен успеть проверяться до результата и на медленной машине.
    emulator.set(executionDelayMs=6000)
    task = initiator.create_task("Результат задержан")
    initiator.wait_state(task, "IN_PROGRESS")
    expect(initiator.report(task), None, "строка отчёта до результата")
    initiator.wait_state(task, "DONE")
    expect(initiator.report(task)["result"], "SUCCEEDED", "результат в отчёте")


def s02():
    emulator = Emulator()
    initiator = User("initiator1")
    emulator.set(failExecutions=1)
    task = initiator.create_task("Неудачное исполнение")
    seen = initiator.wait_state(task, "FAILED")
    expect("SUCCEEDED" in [e["type"] for e in seen["events"]], False,
           "«Выполнено» в ходе событий")
    expect(initiator.report(task)["result"], "FAILED", "результат в отчёте")
    operation = User("operator1").exchange(task)["operationId"]
    expect(emulator.executions(operation), 1, "исполнений этой операции")


def s09():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    emulator.set(messageCopies=3, reverseMessages=True)
    task = initiator.create_task("Повторы и обратный порядок")

    def incoming(card):
        return [m for m in card["messages"] if m["source"] == "MESSAGE"]

    # Два сообщения («в работе» и результат), каждое по три раза.
    card = operator.wait_exchange(task, "все шесть сообщений", lambda c: len(incoming(c)) == 6)
    first = {}
    for message in sorted(incoming(card), key=lambda m: m["id"]):
        first.setdefault(message["status"], message["id"])
    expect(first["SUCCEEDED"] < first["IN_PROGRESS"], True, "результат пришёл раньше «в работе»")
    expect(card["result"], "SUCCEEDED", "результат")
    expect([h["type"] for h in card["history"]].count("RESULT_CHANGED"), 1, "смен результата")
    # Задержка результата на медленной машине — не предмет сценария, расхождение — предмет.
    expect("RESULT_CONFLICT" in [p["kind"] for p in card["problems"]], False, "расхождение")
    initiator.wait_state(task, "DONE")
    expect(emulator.executions(card["operationId"]), 1, "исполнений этой операции")


def s10():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    emulator.set(contradictResults=1)
    task = initiator.create_task("Противоречивый результат")
    card = operator.wait_problem(task, "RESULT_CONFLICT")

    def other(c):
        return next((m for m in c["messages"]
                     if m["status"] in ("SUCCEEDED", "FAILED") and m["status"] != c["result"]), None)

    # Какой из двух итогов пришёл первым, зависит от запроса статуса: выбираем другой.
    card = operator.wait_exchange(task, "второй результат в карточке", other)
    chosen = other(card)
    seen = initiator.task(task)
    expect(seen["underReview"], True, "пометка «уточняется»")
    expect(initiator.report(task)["underReview"], True, "пометка в отчёте")
    conflict = problem(card, "RESULT_CONFLICT")
    operator.post("/api/operator/problems/{}/resolve".format(conflict["id"]),
                  {"revision": card["revision"], "messageId": chosen["id"],
                   "reason": "Проверено по телефону"})
    step("Оператор выбрал результат {}".format(chosen["status"]))
    expected = "DONE" if chosen["status"] == "SUCCEEDED" else "FAILED"
    seen = initiator.wait_state(task, expected)
    expect(seen["underReview"], False, "пометка «уточняется» после выбора")
    line = initiator.report(task)
    expect((line["result"], line["underReview"]), (chosen["status"], False), "отчёт")


def s12():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    emulator.set(dropMessages=True)
    task = initiator.create_task("Сообщения не приходят")
    initiator.wait_state(task, "DONE")
    card = operator.exchange(task)
    sources = [m["source"] for m in card["messages"] if m["status"] == "SUCCEEDED"]
    expect("MESSAGE" in sources, False, "входящие сообщения о результате")
    expect("STATUS_CHECK" in sources, True, "результат получен запросом статуса")
