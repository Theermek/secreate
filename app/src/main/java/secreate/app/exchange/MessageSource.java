package secreate.app.exchange;

/** Откуда стало известно состояние операции. */
enum MessageSource {
    MESSAGE("сообщение"),
    SUBMIT_RESPONSE("ответ на отправку"),
    STATUS_CHECK("ответ на запрос статуса"),
    RECONCILIATION("сверка");

    private final String title;

    MessageSource(String title) {
        this.title = title;
    }

    String title() {
        return title;
    }

    /** Ответ на наш запрос доказывает, что операция известна сейчас, даже если он повторный. */
    boolean answersUs() {
        return this != MESSAGE;
    }

    /** Одинаковые ответы на опрос не сохраняются: история состояла бы из них. */
    boolean isPolling() {
        return this == STATUS_CHECK || this == RECONCILIATION;
    }
}
