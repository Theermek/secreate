package secreate.app.exchange;

/** Причина неудачи, по ней группируются проблемы. */
enum Cause {
    CONNECTION_FAILED,
    TIMEOUT,
    UNAVAILABLE,
    SERVER_ERROR,
    UNREADABLE_RESPONSE,
    ACCESS_DENIED,
    CONTRACT_VIOLATION,
    NONE
}
