package secreate.emulator;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import secreate.emulator.OperationState.Status;

/**
 * Ведёт операции от приёма к результату: «в работе» сразу, исполнение — когда подошло время. Всё
 * расписание в базе, поэтому после перезапуска работа продолжается с того же места.
 */
@Component
class Executor {

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Messages messages;

    Executor(JdbcClient jdbc, TransactionTemplate transaction, Messages messages) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.messages = messages;
    }

    private record Work(UUID operationId, long version, Status status, UUID firstAttemptId) {}

    @Scheduled(fixedDelay = 100)
    void run() {
        while (Boolean.TRUE.equals(transaction.execute(_ -> advanceOne()))) {
            // Каждый шаг — своя транзакция.
        }
    }

    /** Журнал, новая версия и сообщение — одна транзакция: перезапуск не исполнит второй раз. */
    private boolean advanceOne() {
        var now = OperationState.now();
        var found =
                jdbc.sql(
                                """
                                SELECT operation_id, version, status, first_attempt_id
                                FROM operation
                                WHERE status = 'ACCEPTED'
                                   OR (status = 'IN_PROGRESS' AND execute_at <= :now)
                                ORDER BY execute_at
                                LIMIT 1
                                FOR UPDATE SKIP LOCKED
                                """)
                        .param("now", now)
                        .query(Work.class)
                        .optional();
        if (found.isEmpty()) {
            return false;
        }
        var work = found.get();
        if (work.status() == Status.ACCEPTED) {
            change(work, Status.IN_PROGRESS, now, null);
        } else {
            jdbc.sql(
                            """
                            INSERT INTO execution (operation_id, attempt_id, outcome, executed_at)
                            VALUES (:operationId, :attemptId, 'SUCCEEDED', :now)
                            """)
                    .param("operationId", work.operationId())
                    .param("attemptId", work.firstAttemptId())
                    .param("now", now)
                    .update();
            change(work, Status.SUCCEEDED, now, "Работа исполнена");
        }
        return true;
    }

    private void change(Work work, Status status, OffsetDateTime now, String details) {
        var state =
                new OperationState(work.operationId(), work.version() + 1, status, now, details);
        jdbc.sql(
                        """
                        UPDATE operation
                        SET status = :status, version = :version, occurred_at = :now,
                            details = CAST(:details AS text)
                        WHERE operation_id = :operationId
                        """)
                .param("status", status.name())
                .param("version", state.version())
                .param("now", now)
                .param("details", details)
                .param("operationId", state.operationId())
                .update();
        messages.add(state);
    }
}
