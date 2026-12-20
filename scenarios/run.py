"""Стендовые сценарии из docs/spec/verification.md. Запускает ./dev scenario.

Первый же провал останавливает прогон: незавершённые задания и режимы
упавшего сценария исказили бы следующие.
"""
import sys

from stand import Emulator, User, expect, kill_app, start_app, step, wait


def lose_three_responses(deduplication):
    """Задание, ответы на три отправки которого потеряны. Возвращает карточку и эмулятор."""
    emulator = Emulator()
    # Без этого сообщение о результате подтвердило бы доставку и прекратило повторы.
    emulator.set(dropMessages=True, loseResponses=3, deduplication=deduplication)
    initiator = User("initiator1")
    task = initiator.create_task("Потеря ответа")
    step("Инициатор создал задание №{}".format(task["number"]))
    wait("задание выполнено", lambda: initiator.get("/api/tasks/" + task["id"])["state"] == "DONE")
    step("Инициатор видит «Выполнено»")
    card = User("operator1").get("/api/operator/exchanges/" + task["id"])
    expect([a["outcome"] for a in reversed(card["attempts"])],
           ["UNKNOWN", "UNKNOWN", "UNKNOWN", "CONFIRMED"], "исходы попыток отправки")
    return card, emulator


def s03():
    card, emulator = lose_three_responses(deduplication=True)
    expect(emulator.executions(card["operationId"]), 1, "исполнений по журналу эмулятора")


def s04():
    card, emulator = lose_three_responses(deduplication=False)
    expect(emulator.executions(card["operationId"]), 4, "исполнений по журналу эмулятора")


def s13():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")

    def card(task):
        return operator.get("/api/operator/exchanges/" + task["id"])

    emulator.set(executionDelayMs=8000)
    accepted = [initiator.create_task("Перезапуск, принято {}".format(i)) for i in range(10)]
    wait("первые десять приняты", lambda: all(card(t)["delivery"] == "CONFIRMED" for t in accepted))
    emulator.set(availability="HANGING")
    sending = [initiator.create_task("Перезапуск, отправляется {}".format(i)) for i in range(10)]
    tasks = accepted + sending
    wait("идёт отправка без ответа",
         lambda: any(a.get("finishedAt") is None for t in sending for a in card(t)["attempts"]))

    cards = [card(t) for t in tasks]
    expect(sum(c["result"] is None for c in cards), 20, "заданий без результата перед остановкой")
    expect(sum(c["delivery"] == "QUEUED" for c in cards), 10, "из них ещё не доставлены")
    kill_app()
    emulator.set(availability="AVAILABLE")
    start_app()

    initiator = User("initiator1")
    operator = User("operator1")
    ids = {t["id"] for t in tasks}

    def done():
        page = initiator.get("/api/tasks?state=DONE&size=100")
        return ids <= {t["id"] for t in page["items"]}

    wait("все двадцать заданий выполнены", done)
    step("✓ все 20 заданий «Выполнено»")
    counts = [emulator.executions(card(t)["operationId"]) for t in tasks]
    expect(counts, [1] * 20, "исполнений по каждому заданию")


SCENARIOS = {
    "S03": ("Ответ потерян трижды после приёма: повторы не дают второго исполнения", s03),
    "S04": ("То же без защиты от дублей: счётчик показывает четыре исполнения", s04),
    "S13": ("Приложение убито во время обмена: задания не потеряны и не исполнены дважды", s13),
}


def main(arguments):
    check_only = arguments[:1] == ["--check"]
    names = [a.upper() for a in arguments[int(check_only):]]
    unknown = [n for n in names if n not in SCENARIOS]
    if unknown:
        print("Нет сценария {}. Есть:".format(", ".join(unknown)), file=sys.stderr)
        for name, (title, _) in SCENARIOS.items():
            print("  {}  {}".format(name, title), file=sys.stderr)
        return 2
    if check_only:
        return 0
    for name in names or SCENARIOS:
        title, scenario = SCENARIOS[name]
        print("{}. {}".format(name, title), flush=True)
        try:
            Emulator().reset()
            scenario()
        except Exception as error:
            print("{} не пройден: {}".format(name, error), file=sys.stderr)
            return 1
        finally:
            Emulator().reset()
    print("Сценарии пройдены: {}".format(", ".join(names or SCENARIOS)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
