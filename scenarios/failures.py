"""Сбои обмена: недоступность, отказы, неразборчивые тела, перезапуск эмулятора."""
import datetime

from stand import Emulator, User, expect, problem, restart_emulator, step, wait


def s05():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    emulator.set(availability="UNAVAILABLE")
    task = initiator.create_task("Недоступность")
    operator.wait_problem(task, "DELIVERY_DELAYED")
    expect(task["id"] in operator.queue("DELIVERY_DELAYED"), True, "задание в очереди проблем")
    emulator.set(availability="AVAILABLE")
    initiator.wait_state(task, "DONE")
    card = operator.wait_problem(task, "DELIVERY_DELAYED", "RESOLVED")
    expect(emulator.executions(card["operationId"]), 1, "исполнений этой операции")


def s06():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    # Правило эмулятора: доставке нужен желаемый срок.
    task = initiator.create_task("Доставка без срока", kind="DELIVERY")
    seen = initiator.wait_state(task, "ACTION_REQUIRED")
    expect(seen["canCorrect"], True, "можно исправить")
    due = (datetime.date.today() + datetime.timedelta(days=7)).isoformat()
    fixed = initiator.create_task("Доставка со сроком", kind="DELIVERY", dueDate=due,
                                  correctsTaskId=task["id"])
    step("Инициатор отправил исправление")
    initiator.wait_state(fixed, "DONE")
    initiator.wait_state(task, "REPLACED")
    card = operator.exchange(task)
    expect([a["outcome"] for a in card["attempts"]], ["REJECTED"], "попытки отвергнутого")
    expect(emulator.executions(card["operationId"]), 0, "исполнений отвергнутого")
    expect(emulator.executions(operator.exchange(fixed)["operationId"]), 1,
           "исполнений исправленного")


def s07():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    emulator.set(denyAccess=True)
    task = initiator.create_task("Отказ в доступе")
    card = operator.wait_problem(task, "DELIVERY_STOPPED")
    expect(card["delivery"], "STOPPED", "доставка")
    stopped = problem(card, "DELIVERY_STOPPED")
    status, answer = operator.request(
        "POST", "/api/operator/problems/{}/dismiss".format(stopped["id"]),
        {"revision": card["revision"], "reason": "Попробую убрать"})
    expect((status, answer["code"]), (409, "ACTION_NOT_ALLOWED"), "снятие с контроля")
    emulator.set(denyAccess=False)
    card = operator.exchange(task)
    operator.post("/api/operator/exchanges/{}/send-now".format(task["id"]),
                  {"revision": card["revision"]})
    step("Оператор нажал «Отправить сейчас»")
    initiator.wait_state(task, "DONE")
    card = operator.wait_problem(task, "DELIVERY_STOPPED", "RESOLVED")
    expect([(a["initiatedBy"], a["outcome"]) for a in reversed(card["attempts"])],
           [("AUTO", "STOPPED"), ("operator1", "CONFIRMED")], "попытки")
    expect(emulator.executions(card["operationId"]), 1, "исполнений этой операции")


def s08():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")

    def dismiss_during_outage(subject):
        emulator.set(availability="UNAVAILABLE")
        task = initiator.create_task(subject)
        card = operator.wait_problem(task, "DELIVERY_DELAYED")
        before = initiator.task(task)["state"]
        delayed = problem(card, "DELIVERY_DELAYED")
        operator.post("/api/operator/problems/{}/dismiss".format(delayed["id"]),
                      {"revision": card["revision"], "reason": "Известный сбой связи"})
        step("Оператор снял проблему с контроля")
        expect(initiator.task(task)["state"], before, "состояние после снятия")
        expect(initiator.report(task), None, "строка отчёта после снятия")
        expect(task["id"] in operator.queue("DELIVERY_DELAYED"), False, "задание в очереди")
        return task

    task = dismiss_during_outage("Снято с контроля, потом выполнено")
    emulator.set(availability="AVAILABLE")
    initiator.wait_state(task, "DONE")
    card = operator.wait_problem(task, "DELIVERY_DELAYED", "RESOLVED")
    dismissal = problem(card, "DELIVERY_DELAYED", "RESOLVED")["dismissal"]
    expect(dismissal["reason"], "Известный сбой связи", "причина снятия сохранена")
    expect("UNEXPECTED_MESSAGE" in [p["kind"] for p in card["problems"]], False,
           "новая проблема после «выполнено»")

    task = dismiss_during_outage("Снято с контроля, потом не выполнено")
    emulator.set(availability="AVAILABLE", failExecutions=1)
    initiator.wait_state(task, "FAILED")
    operator.wait_problem(task, "UNEXPECTED_MESSAGE")


def s11():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    path = "/api/operator/unprocessed-messages"
    before = {m["id"] for m in operator.every(path)}
    emulator.set(garbleResponses=1, garbleMessages=1)
    task = initiator.create_task("Неразборчивые тела")
    initiator.wait_state(task, "DONE")
    card = operator.exchange(task)
    expect("UNREADABLE" in [a["outcome"] for a in card["attempts"]], True,
           "неразборчивый ответ в попытках")

    def unreadable():
        return [m for m in operator.every(path)
                if m["id"] not in before and m["problem"] == "UNREADABLE"]

    wait("сообщение в списке неразобранных", unreadable)
    expect(len(unreadable()), 1, "новых неразобранных сообщений")
    expect(emulator.executions(card["operationId"]), 1, "исполнений этой операции")


def s14():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    # Запись, которая уже есть в журнале до перезапуска и должна его пережить.
    initiator.wait_state(initiator.create_task("Исполнено до перезапуска"), "DONE")
    before = emulator.executions()
    emulator.set(executionDelayMs=15000)
    task = initiator.create_task("Перезапуск эмулятора")
    card = operator.wait_exchange(task, "приём подтверждён",
                                  lambda c: c["delivery"] == "CONFIRMED")
    expect(emulator.executions(card["operationId"]), 0, "исполнений до перезапуска")
    restart_emulator()
    emulator = Emulator()
    initiator.wait_state(task, "DONE")
    expect(emulator.executions(card["operationId"]), 1, "исполнений этой операции")
    expect(emulator.executions() - before, 1, "новых записей во всём журнале эмулятора")
