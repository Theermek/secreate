"""Расхождение двух систем: внешняя забыла операцию, сверка."""
from stand import Emulator, User, expect, problem, step, wait


def s15():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    before = emulator.executions()
    # Исполнение не должно успеть до того, как операцию забудут.
    emulator.set(executionDelayMs=60000)
    task = initiator.create_task("Забытая операция")
    operator.wait_exchange(task, "приём подтверждён", lambda c: c["delivery"] == "CONFIRMED")
    emulator.forget()
    operator.wait_problem(task, "OPERATION_LOST")
    # Сигнал о задержке результата тоже меняет revision, поэтому действие — после него.
    card = operator.wait_problem(task, "RESULT_OVERDUE")
    expect(len(card["attempts"]), 1, "попыток отправки")
    lost = problem(card, "OPERATION_LOST")
    operator.post("/api/operator/problems/{}/declare-lost".format(lost["id"]),
                  {"revision": card["revision"], "reason": "Внешняя система подтвердила потерю"})
    step("Оператор признал операцию потерянной")
    seen = initiator.wait_state(task, "ACTION_REQUIRED")
    expect(seen["correctionReason"], "LOST", "почему нужно действие")
    emulator.reset()
    again = initiator.create_task("Забытая операция, заново", correctsTaskId=task["id"])
    initiator.wait_state(again, "DONE")
    initiator.wait_state(task, "REPLACED")
    card = operator.exchange(task)
    expect(len(card["attempts"]), 1, "попыток отправки забытой операции")
    expect(card["result"], None, "результат забытой операции")
    expect(emulator.executions(card["operationId"]), 0, "исполнений забытой операции")
    expect(emulator.executions() - before, 1, "новых записей во всём журнале эмулятора")


def s16():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    task = initiator.create_task("Сверка: пропавшая")
    initiator.wait_state(task, "DONE")
    emulator.forget()
    foreign = emulator.submit_foreign()
    path = "/api/operator/reconciliations"
    run = operator.post(path, None)
    step("Оператор запустил сверку")
    path += "/{}".format(run["id"])

    def finished():
        status = operator.get(path)["run"]["status"]
        return status if status != "RUNNING" else None

    expect(wait("сверка закончилась", finished), "COMPLETED", "статус сверки")
    findings = {f["operationId"]: f for f in operator.every(path)}
    ours = findings[operator.exchange(task)["operationId"]]
    expect((ours["type"], ours["task"]["id"]), ("MISSING_EXTERNALLY", task["id"]), "пропавшая")
    unknown = findings[foreign]
    expect((unknown["type"], unknown.get("task")), ("UNKNOWN_TO_US", None), "неизвестная нам")
    expect(initiator.task(task)["state"], "DONE", "состояние задания после сверки")
