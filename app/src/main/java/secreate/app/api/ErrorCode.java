package secreate.app.api;

import org.springframework.http.HttpStatus;

/** Коды ошибок из app.openapi.yaml. Интерфейс опирается на код, а не на текст. */
public enum ErrorCode {
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    BAD_CREDENTIALS(HttpStatus.UNAUTHORIZED),
    FORBIDDEN(HttpStatus.FORBIDDEN),
    CSRF(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    VALIDATION(HttpStatus.BAD_REQUEST),
    KEY_REUSED(HttpStatus.CONFLICT),
    NOT_CORRECTABLE(HttpStatus.CONFLICT),
    ALREADY_CORRECTED(HttpStatus.CONFLICT),
    STATE_CHANGED(HttpStatus.CONFLICT),
    ATTEMPT_IN_PROGRESS(HttpStatus.CONFLICT),
    ACTION_NOT_ALLOWED(HttpStatus.CONFLICT),
    RECONCILIATION_RUNNING(HttpStatus.CONFLICT),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    HttpStatus status() {
        return status;
    }
}
