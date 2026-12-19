package secreate.app.exchange;

/** События, которые видит инициатор. Остальная история — только для оператора. */
public enum TaskEvent {
    CREATED,
    DELAYED,
    CONFIRMED,
    REJECTED,
    LOST,
    CLARIFYING,
    SUCCEEDED,
    FAILED,
    REPLACED,
    RESULT_CHANGED
}
