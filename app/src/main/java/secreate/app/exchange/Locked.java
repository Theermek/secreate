package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;

/**
 * Строка обмена, прочитанная под блокировкой. После своих изменений её нужно прочитать заново.
 *
 * @param failures неудачные попытки подряд
 * @param checks запросы статуса после подтверждения
 * @param externalOutcome что ответил последний запрос статуса
 */
record Locked(
        UUID taskId,
        UUID operationId,
        OffsetDateTime createdAt,
        long revision,
        Delivery delivery,
        ExternalStatus result,
        long appliedVersion,
        int failures,
        int checks,
        UUID leaseToken,
        OffsetDateTime alertSince,
        OffsetDateTime nextCheckAt,
        ExternalAnswer.Knowledge externalOutcome,
        OffsetDateTime externalAskedAt,
        Cause externalCause) {

    private static final String SELECT =
            """
            SELECT e.task_id, t.operation_id, t.created_at, e.revision, e.delivery, e.result,
                   e.applied_version, e.failures, e.checks, e.lease_token, e.alert_since,
                   e.next_check_at, e.external_outcome, e.external_asked_at, e.external_cause
            FROM exchange e JOIN task t ON t.id = e.task_id
            """;

    static Locked task(JdbcClient jdbc, UUID taskId) {
        return find(jdbc, taskId).orElseThrow();
    }

    /** Пусто, если такого задания нет. */
    static Optional<Locked> find(JdbcClient jdbc, UUID taskId) {
        return lock(jdbc.sql(SELECT + "WHERE e.task_id = ? FOR UPDATE OF e").param(taskId));
    }

    /** Пусто, если такой операции у нас нет. */
    static Optional<Locked> operation(JdbcClient jdbc, UUID operationId) {
        return lock(
                jdbc.sql(SELECT + "WHERE t.operation_id = ? FOR UPDATE OF e").param(operationId));
    }

    private static Optional<Locked> lock(StatementSpec query) {
        return query.query(Locked.class).optional();
    }

    boolean waitsForResult() {
        return delivery == Delivery.CONFIRMED && result == null;
    }
}
