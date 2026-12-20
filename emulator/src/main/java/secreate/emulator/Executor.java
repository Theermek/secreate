package secreate.emulator;

import java.time.OffsetDateTime;
import java.util.Optional;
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

    private static final String WORK =
            "SELECT operation_id, version, status, first_attempt_id FROM operation";

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Messages messages;
    private final Modes modes;

    Executor(JdbcClient jdbc, TransactionTemplate transaction, Messages messages, Modes modes) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.messages = messages;
        this.modes = modes;
    }

    private record Work(UUID operationId, long version, Status status, UUID firstAttemptId) {}

    @Scheduled(fixedDelay = 100)
    void run() {
        while (Boolean.TRUE.equals(transaction.execute(_ -> advanceOne()))) {
            // Каждый шаг — своя транзакция.
        }
    }

    /** Доводит операцию до результата не дожидаясь срока. Вызывается под блокировкой режимов. */
    void completeNow(UUID operationId) {
        var work = find(operationId).orElseThrow();
        if (work.status() == Status.ACCEPTED) {
            change(work.operationId(), work.version(), Status.IN_PROGRESS, null);
            work = find(operationId).orElseThrow();
        }
        if (work.status() == Status.IN_PROGRESS) {
            execute(work);
        }
    }

    /** Без защиты от дублей: ещё одно исполнение в журнале, состояние операции не меняется. */
    void executeAgain(UUID operationId, UUID attemptId) {
        var failed = find(operationId).orElseThrow().status() == Status.FAILED;
        record(operationId, attemptId, failed ? Status.FAILED : Status.SUCCEEDED);
    }

    /** Журнал, новая версия и сообщение — одна транзакция: перезапуск не исполнит второй раз. */
    private boolean advanceOne() {
        modes.lock();
        var found =
                jdbc.sql(
                                WORK
                                        + """
                                         WHERE status = 'ACCEPTED'
                                            OR (status = 'IN_PROGRESS' AND execute_at <= :now)
                                        ORDER BY execute_at
                                        LIMIT 1
                                        FOR UPDATE
                                        """)
                        .param("now", OperationState.now())
                        .query(Work.class)
                        .optional();
        if (found.isEmpty()) {
            return false;
        }
        var work = found.get();
        if (work.status() == Status.ACCEPTED) {
            change(work.operationId(), work.version(), Status.IN_PROGRESS, null);
        } else {
            execute(work);
        }
        return true;
    }

    private Optional<Work> find(UUID operationId) {
        return jdbc.sql(WORK + " WHERE operation_id = :operationId FOR UPDATE")
                .param("operationId", operationId)
                .query(Work.class)
                .optional();
    }

    private void execute(Work work) {
        var outcome = modes.take(Modes.Counter.FAIL_EXECUTIONS) ? Status.FAILED : Status.SUCCEEDED;
        record(work.operationId(), work.firstAttemptId(), outcome);
        change(work.operationId(), work.version(), outcome, details(outcome));
        if (modes.take(Modes.Counter.CONTRADICT_RESULTS)) {
            // Нарушение контракта: после окончательного состояния приходит противоположное.
            var opposite = outcome == Status.FAILED ? Status.SUCCEEDED : Status.FAILED;
            change(work.operationId(), work.version() + 1, opposite, details(opposite));
        }
    }

    private static String details(Status outcome) {
        return outcome == Status.FAILED ? "Исполнитель сообщил о неудаче" : "Работа исполнена";
    }

    private void record(UUID operationId, UUID attemptId, Status outcome) {
        jdbc.sql(
                        """
                        INSERT INTO execution (operation_id, attempt_id, outcome, executed_at)
                        VALUES (:operationId, :attemptId, :outcome, :now)
                        """)
                .param("operationId", operationId)
                .param("attemptId", attemptId)
                .param("outcome", outcome.name())
                .param("now", OperationState.now())
                .update();
    }

    private void change(UUID operationId, long previous, Status status, String details) {
        OffsetDateTime now = OperationState.now();
        var state = new OperationState(operationId, previous + 1, status, now, details);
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
                .param("operationId", operationId)
                .update();
        messages.add(state);
    }
}
