package secreate.app.exchange;

/** Виды проблем, правила открытия и закрытия — в docs/spec/states.md. */
enum ProblemKind {
    DELIVERY_DELAYED("доставка задерживается"),
    DELIVERY_STOPPED("отправка остановлена"),
    RESULT_OVERDUE("результата долго нет"),
    OPERATION_LOST("внешняя система не знает принятую операцию"),
    RESULT_CONFLICT("сведения о результате противоречивы"),
    UNEXPECTED_MESSAGE("неожиданное сообщение");

    private final String title;

    ProblemKind(String title) {
        this.title = title;
    }

    String title() {
        return title;
    }
}
