"""Стендовые сценарии из docs/spec/verification.md. Запускает ./dev scenario.

Первый же провал останавливает прогон: незавершённые задания и режимы
упавшего сценария исказили бы следующие.
"""
import sys

from access import s17
from failures import s05, s06, s07, s08, s11, s14
from recovery import s15, s16
from results import s01, s02, s09, s10, s12
from stand import Emulator, User, expect, kill_app, start_app, step, wait


def lose_three_responses(deduplication):
    """Задание, ответы на три отправки которого потеряны. Возвращает карточку и эмулятор."""
    emulator = Emulator()
    before = emulator.executions()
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
    return card, emulator, before


def check_executions(deduplication, times):
    card, emulator, before = lose_three_responses(deduplication)
    expect(emulator.executions(card["operationId"]), times, "исполнений этой операции")
    # Повтор под новым номером операции по старому номеру не виден, а в общем числе виден.
    expect(emulator.executions() - before, times, "новых записей во всём журнале эмулятора")


def s03():
    check_executions(deduplication=True, times=1)


def s04():
    check_executions(deduplication=False, times=4)


def s13():
    emulator = Emulator()
    initiator = User("initiator1")
    operator = User("operator1")

    def card(task):
        return operator.get("/api/operator/exchanges/" + task["id"])

    before = emulator.executions()
    # Защита от дублей выключена: с ней эмулятор скрыл бы лишнюю отправку принятой операции,
    # и проверка исполнений не могла бы упасть. Задержка велика, чтобы и на медленной машине
    # до остановки приложения ничего не исполнилось.
    emulator.set(executionDelayMs=20000, deduplication=False)
    accepted = [initiator.create_task("Перезапуск, принято {}".format(i)) for i in range(10)]
    wait("первые десять приняты", lambda: all(card(t)["delivery"] == "CONFIRMED" for t in accepted))
    emulator.set(availability="HANGING")
    sending = [initiator.create_task("Перезапуск, отправляется {}".format(i)) for i in range(10)]
    tasks = accepted + sending
    cards = [card(t) for t in tasks]
    expect(sum(c["result"] is None for c in cards), 20, "заданий без результата перед остановкой")
    expect(sum(c["delivery"] == "QUEUED" for c in cards), 10, "из них ещё не доставлены")
    # Последнее перед остановкой, чтобы попытка не успела закончиться.
    wait("идёт отправка без ответа",
         lambda: any(a.get("finishedAt") is None for t in sending for a in card(t)["attempts"]))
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
    expect(emulator.executions() - before, 20, "новых записей во всём журнале эмулятора")


SCENARIOS = {
    "S01": ("Результат задержан: в отчёт задание попадает только с ним", s01),
    "S02": ("Исполнение неудачно: «Выполнено» не появляется", s02),
    "S03": ("Ответ потерян трижды после приёма: повторы не дают второго исполнения", s03),
    "S04": ("То же без защиты от дублей: счётчик показывает четыре исполнения", s04),
    "S05": ("Недоступность дольше порога: проблема оператору, потом задание доезжает само", s05),
    "S06": ("Отказ по содержанию: инициатор исправляет новым заданием", s06),
    "S07": ("Отказ в доступе: отправка остановлена до «Отправить сейчас»", s07),
    "S08": ("Снятие с контроля не меняет состояния и не создаёт результата", s08),
    "S09": ("Повторы и обратный порядок сообщений дают один результат", s09),
    "S10": ("Противоречивый результат: выбирает оператор", s10),
    "S11": ("Неразборчивые ответ и сообщение не мешают завершить задание", s11),
    "S12": ("Сообщения не приходят: результат приносит запрос статуса", s12),
    "S13": ("Приложение убито во время обмена: задания не потеряны и не исполнены дважды", s13),
    "S14": ("Эмулятор перезапущен между приёмом и исполнением: исполнение одно", s14),
    "S15": ("Внешняя система забыла операцию: повторной отправки нет", s15),
    "S16": ("Сверка находит пропавшую и неизвестную нам операции", s16),
    "S17": ("Чужая роль и чужое задание не проходят", s17),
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
            try:
                Emulator().reset()
            except Exception as error:
                # Не должно заслонить причину провала самого сценария.
                print("Эмулятор не сброшен: {}".format(error), file=sys.stderr)
    print("Сценарии пройдены: {}".format(", ".join(names or SCENARIOS)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
