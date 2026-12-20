package secreate.app.exchange;

/** Состояние операции во внешней системе. Последние два окончательные и служат результатом. */
enum ExternalStatus {
    ACCEPTED("принято"),
    IN_PROGRESS("в работе"),
    SUCCEEDED("выполнено"),
    FAILED("не выполнено");

    private final String title;

    ExternalStatus(String title) {
        this.title = title;
    }

    String title() {
        return title;
    }

    boolean isFinal() {
        return this == SUCCEEDED || this == FAILED;
    }
}
