package secreate.emulator;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Приём операций и ответы об их состоянии. */
@Component
class Operations {

    private static final String STATE = "operation_id, version, status, occurred_at, details";

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    Operations(JdbcClient jdbc, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /**
     * @param accepted операция принята этой отправкой, а не известна раньше
     */
    record Submission(boolean accepted, OperationState state) {}

    /**
     * @param next с какого места читать следующую страницу, null — эта последняя
     */
    record Page(List<OperationState> items, Long next) {}

    /** Известная операция отвечает раньше проверки правил: они могли измениться после приёма. */
    Submission submit(UUID operationId, UUID attemptId, OperationContent content) {
        var known = findSame(operationId, content);
        if (known.isPresent()) {
            return new Submission(false, known.get());
        }
        content.checkRules();
        return accept(operationId, attemptId, content)
                .map(state -> new Submission(true, state))
                // Одновременная отправка той же операции успела раньше.
                .orElseGet(
                        () -> new Submission(false, findSame(operationId, content).orElseThrow()));
    }

    Optional<OperationState> find(UUID operationId) {
        return jdbc.sql("SELECT " + STATE + " FROM operation WHERE operation_id = :operationId")
                .param("operationId", operationId)
                .query(OperationState.class)
                .optional();
    }

    Page list(long after, int limit) {
        // Лишняя строка показывает, есть ли следующая страница.
        var rows =
                jdbc.sql(
                                "SELECT position, "
                                        + STATE
                                        + " FROM operation WHERE position > :after"
                                        + " ORDER BY position LIMIT :limit")
                        .param("after", after)
                        .param("limit", limit + 1)
                        .query(Row.class)
                        .list();
        var items = rows.stream().limit(limit).toList();
        return new Page(
                items.stream().map(Row::state).toList(),
                rows.size() > limit ? items.getLast().position() : null);
    }

    private Optional<OperationState> findSame(UUID operationId, OperationContent content) {
        var known =
                jdbc.sql(
                                """
                                SELECT kind, subject, description, due_date
                                FROM operation WHERE operation_id = :operationId
                                """)
                        .param("operationId", operationId)
                        .query(OperationContent.class)
                        .optional();
        if (known.isPresent() && !known.get().equals(content)) {
            throw new ProblemException(
                    409, "CONTENT_MISMATCH", "Операция уже известна с другим содержанием");
        }
        return known.isPresent() ? find(operationId) : Optional.empty();
    }

    private Optional<OperationState> accept(
            UUID operationId, UUID attemptId, OperationContent content) {
        return transaction.execute(_ -> {
            // Блокировка строки упорядочивает приём: без неё операция с меньшим номером
            // могла бы появиться позже, и чтение списка по страницам её пропустило бы.
            var delay =
                    Duration.ofMillis(
                            jdbc.sql("SELECT execution_delay_ms FROM settings FOR UPDATE")
                                    .query(Long.class)
                                    .single());
            var now = OperationState.now();
            return jdbc.sql(
                            """
                            INSERT INTO operation (operation_id, kind, subject, description,
                                due_date, status, version, occurred_at, first_attempt_id,
                                execute_at)
                            VALUES (:operationId, :kind, :subject, :description,
                                CAST(:dueDate AS date), 'ACCEPTED', 1, :now, :attemptId,
                                :executeAt)
                            ON CONFLICT (operation_id) DO NOTHING
                            RETURNING\s\
                            """
                                    + STATE)
                    .param("operationId", operationId)
                    .param("kind", content.kind())
                    .param("subject", content.subject())
                    .param("description", content.description())
                    .param("dueDate", content.dueDate())
                    .param("now", now)
                    .param("attemptId", attemptId)
                    .param("executeAt", now.plus(delay))
                    .query(OperationState.class)
                    .optional();
        });
    }

    private record Row(
            long position,
            UUID operationId,
            long version,
            OperationState.Status status,
            OffsetDateTime occurredAt,
            String details) {

        OperationState state() {
            return new OperationState(operationId, version, status, occurredAt, details);
        }
    }
}
