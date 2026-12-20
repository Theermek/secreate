package secreate.emulator;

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

    /** Ключ блокировки PostgreSQL между приёмом и чтением списка. */
    static final long LISTING_LOCK = 1;

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Modes modes;
    private final Executor executor;

    Operations(JdbcClient jdbc, TransactionTemplate transaction, Modes modes, Executor executor) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.modes = modes;
        this.executor = executor;
    }

    /** Что сделать с ответом на отправку. */
    enum Answer {
        NORMAL,
        LOST,
        GARBLED
    }

    /**
     * @param accepted операция принята этой отправкой, а не известна раньше
     */
    record Submission(boolean accepted, OperationState state, Answer answer) {}

    /**
     * @param next с какого места читать следующую страницу, null — эта последняя
     */
    record Page(List<OperationState> items, Long next) {}

    /**
     * Разные операции принимаются одновременно. Дубли одной отсекает уникальный operation_id:
     * вторая вставка ждёт первую и ничего не делает.
     */
    Submission submit(UUID operationId, UUID attemptId, OperationContent content) {
        return transaction.execute(_ -> {
            // Общая с другими приёмами блокировка: её ждёт только чтение списка.
            jdbc.sql("SELECT pg_advisory_xact_lock_shared(:key)")
                    .param("key", LISTING_LOCK)
                    .query((_, _) -> true)
                    .single();
            modes.lockIfArmed();
            var settings = modes.read();
            var known = findSame(operationId, content);
            var accepted = false;
            if (known.isEmpty()) {
                // Известная операция отвечает раньше проверки правил: они могли измениться.
                content.checkRules();
                accepted = accept(operationId, attemptId, content, settings.executionDelayMs());
                if (!accepted) {
                    // Одновременная отправка успела раньше, содержание могло отличаться.
                    findSame(operationId, content);
                }
            }
            if (!accepted && !settings.deduplication()) {
                executor.executeAgain(operationId, attemptId);
            }
            var answer = Answer.NORMAL;
            if (modes.take(Modes.Counter.LOSE_RESPONSES)) {
                // Ответ теряется после исполнения, поэтому задержка здесь не действует.
                executor.completeNow(operationId);
                answer = Answer.LOST;
            } else if (modes.take(Modes.Counter.GARBLE_RESPONSES)) {
                answer = Answer.GARBLED;
            }
            return new Submission(accepted, find(operationId).orElseThrow(), answer);
        });
    }

    Optional<OperationState> find(UUID operationId) {
        return jdbc.sql("SELECT " + STATE + " FROM operation WHERE operation_id = :operationId")
                .param("operationId", operationId)
                .query(OperationState.class)
                .optional();
    }

    /**
     * Номер приёма выдаётся до конца транзакции, поэтому меньший мог бы появиться позже большего и
     * выпасть из постраничного чтения. Список ждёт уже начатые приёмы и на время чтения задерживает
     * новые.
     */
    Page list(long after, int limit) {
        return transaction.execute(_ -> {
            lockListing();
            return read(after, limit);
        });
    }

    private void lockListing() {
        jdbc.sql("SELECT pg_advisory_xact_lock(:key)")
                .param("key", LISTING_LOCK)
                .query((_, _) -> true)
                .single();
    }

    private Page read(long after, int limit) {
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

    /** Стирает память об операциях вместе с несделанным по ним. Журнал исполнений остаётся. */
    void forget() {
        transaction.executeWithoutResult(_ -> {
            lockListing();
            jdbc.sql("DELETE FROM operation").update();
            jdbc.sql("DELETE FROM outgoing_message WHERE delivered_at IS NULL").update();
        });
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

    /** false — эту операцию уже принял одновременный запрос. */
    private boolean accept(
            UUID operationId, UUID attemptId, OperationContent content, long delayMs) {
        var now = OperationState.now();
        return jdbc.sql(
                                """
                                INSERT INTO operation (operation_id, kind, subject, description,
                                    due_date, status, version, occurred_at, first_attempt_id, execute_at)
                                VALUES (:operationId, :kind, :subject, :description,
                                    CAST(:dueDate AS date), 'ACCEPTED', 1, :now, :attemptId, :executeAt)
                                ON CONFLICT (operation_id) DO NOTHING
                                """)
                        .param("operationId", operationId)
                        .param("kind", content.kind())
                        .param("subject", content.subject())
                        .param("description", content.description())
                        .param("dueDate", content.dueDate())
                        .param("now", now)
                        .param("attemptId", attemptId)
                        .param("executeAt", now.plus(Modes.delay(delayMs)))
                        .update()
                == 1;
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
