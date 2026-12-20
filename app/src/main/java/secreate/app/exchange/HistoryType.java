package secreate.app.exchange;

/** Виды записей истории. Действия оператора из app.openapi.yaml появятся вместе с ними. */
enum HistoryType {
    TASK_CREATED,
    CORRECTION_CREATED,
    ATTEMPT_FINISHED,
    MESSAGE_RECEIVED,
    STATUS_CHECKED,
    DELIVERY_CHANGED,
    RESULT_CHANGED,
    PROBLEM_OPENED,
    PROBLEM_RESOLVED
}
