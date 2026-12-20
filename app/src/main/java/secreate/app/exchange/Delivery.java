package secreate.app.exchange;

/** Доставка задания, значения объяснены в docs/spec/states.md. */
public enum Delivery {
    QUEUED,
    CONFIRMED,
    REJECTED,
    STOPPED,
    LOST;

    /** Вместо такого задания инициатор может создать новое. */
    public boolean correctable() {
        return this == REJECTED || this == LOST;
    }
}
