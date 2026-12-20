package secreate.emulator;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** Состояние операции. Одно и то же в ответах, списке и сообщениях. */
record OperationState(
        UUID operationId, long version, Status status, OffsetDateTime occurredAt, String details) {

    enum Status {
        ACCEPTED,
        IN_PROGRESS,
        SUCCEEDED,
        FAILED
    }

    /** С точностью PostgreSQL: иначе первый ответ и повторный различались бы временем. */
    static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
