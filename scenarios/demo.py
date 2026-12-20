"""Демонстрационные ситуации из docs/spec/verification.md. Запускает ./dev demo.

Всё создаётся через HTTP, как это сделал бы человек: задания — инициаторы, сбои — режимы
эмулятора, действия — оператор.
"""
import datetime
import sys

from stand import Emulator, User, problem, step, wait


def act(operator, task, kind, action, reason):
    """Действие над открытой проблемой. Повторяется, если обмен успел измениться."""

    def done():
        card = operator.exchange(task)
        found = problem(card, kind)
        if not found:
            raise AssertionError("{}: открытой проблемы {} уже нет".format(action, kind))
        path = "/api/operator/problems/{}/{}".format(found["id"], action)
        status, answer = operator.request(
            "POST", path, {"revision": card["revision"], "reason": reason})
        if status == 409 and isinstance(answer, dict) and answer.get("code") in (
                "STATE_CHANGED", "ATTEMPT_IN_PROGRESS"):
            return False
        if status >= 300:
            raise AssertionError("{}: {} {}".format(action, status, answer))
        return True

    wait("действие " + action, done)


def forgotten(emulator, initiator, operator):
    """Идёт первым: эмулятор забывает все операции, и задеть ещё нечего."""
    emulator.set(executionDelayMs=600000)
    tasks = [initiator.create_task(subject) for subject in
             ("Заменить картридж в бухгалтерии", "Настроить доступ новому сотруднику")]
    for task in tasks:
        operator.wait_exchange(task, "приём подтверждён",
                               lambda c: c["delivery"] == "CONFIRMED")
    emulator.forget()
    for task in tasks:
        operator.wait_problem(task, "OPERATION_LOST")
    emulator.reset()
    # Одну оператор уже признал потерянной, вторая ждёт его в очереди.
    operator.wait_problem(tasks[0], "RESULT_OVERDUE")
    act(operator, tasks[0], "OPERATION_LOST", "declare-lost",
        "Внешняя система подтвердила потерю данных")
    initiator.wait_state(tasks[0], "ACTION_REQUIRED")
    operator.wait_problem(tasks[1], "RESULT_OVERDUE")


def ordinary(emulator, initiator, operator):
    initiator.wait_state(initiator.create_task("Починить принтер на втором этаже"), "DONE")


def lost_responses(emulator, initiator, operator):
    emulator.set(dropMessages=True, loseResponses=3)
    initiator.wait_state(initiator.create_task("Заменить лампу в переговорной"), "DONE")


def outage(emulator, initiator, operator):
    for subject, failures, state in (("Проверить кондиционер в серверной", 0, "DONE"),
                                     ("Восстановить пропуск сотрудника", 1, "FAILED")):
        emulator.set(availability="UNAVAILABLE")
        task = initiator.create_task(subject)
        operator.wait_problem(task, "DELIVERY_DELAYED")
        act(operator, task, "DELIVERY_DELAYED", "dismiss", "Плановые работы на стороне исполнителя")
        emulator.set(availability="AVAILABLE", failExecutions=failures)
        initiator.wait_state(task, state)
    # Неудача после снятия с контроля не должна пройти незамеченной.
    operator.wait_problem(task, "UNEXPECTED_MESSAGE")


def rejected(emulator, initiator, operator):
    # Правило эмулятора: доставке нужен желаемый срок.
    task = initiator.create_task("Доставить бумагу в офис", kind="DELIVERY")
    initiator.wait_state(task, "ACTION_REQUIRED")
    due = (datetime.date.today() + datetime.timedelta(days=7)).isoformat()
    fixed = initiator.create_task("Доставить бумагу в офис", kind="DELIVERY", dueDate=due,
                                  correctsTaskId=task["id"])
    initiator.wait_state(fixed, "DONE")
    initiator.wait_state(task, "REPLACED")
    # Это ждёт инициатора: его можно исправить на показе.
    waiting = User("initiator2").create_task("Доставить воду в приёмную", kind="DELIVERY")
    User("initiator2").wait_state(waiting, "ACTION_REQUIRED")


def conflict(emulator, initiator, operator):
    emulator.set(contradictResults=1)
    task = initiator.create_task("Переустановить рабочую станцию")
    operator.wait_problem(task, "RESULT_CONFLICT")


def stopped(emulator, initiator, operator):
    emulator.set(denyAccess=True)
    task = User("initiator2").create_task("Выдать ноутбук стажёру")
    operator.wait_problem(task, "DELIVERY_STOPPED")


def unprocessed(emulator, initiator, operator):
    """Неразборчивое сообщение и операция, о которой приложение не знает."""
    path = "/api/operator/unprocessed-messages"
    emulator.set(garbleMessages=1)
    initiator.wait_state(initiator.create_task("Подключить телефон в кабинете"), "DONE")
    emulator.submit_foreign()
    wait("две записи в неразобранных", lambda: len(operator.every(path)) >= 2)


SITUATIONS = (
    ("Забытые операции: одна признана потерянной, вторая в очереди", forgotten),
    ("Обычное задание", ordinary),
    ("Ответ на отправку потерян трижды, исполнение одно", lost_responses),
    ("Недоступность, снятие с контроля, поздний результат", outage),
    ("Отказ по содержанию и исправление", rejected),
    ("Два разных результата, выбор за оператором", conflict),
    ("Отказ в доступе: отправка остановлена", stopped),
    ("Неразобранные сообщения", unprocessed),
)


def main():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")
    try:
        for title, situation in SITUATIONS:
            step(title)
            emulator.reset()
            situation(emulator, initiator, operator)
    except Exception as error:
        print("Демонстрационные данные не созданы: {}".format(error), file=sys.stderr)
        return 1
    finally:
        try:
            emulator.reset()
        except Exception as error:
            # Не должно заслонить причину сбоя.
            print("Эмулятор не сброшен: {}".format(error), file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
