package secreate.app.exchange;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.Journal.Entry;
import secreate.app.exchange.MessageRules.Decision;
import secreate.app.exchange.MessageRules.Disposition;

/**
 * Применяет состояние операции, сообщённое внешней системой. Правила одни для входящих сообщений и
 * ответов на наши запросы, вызывающий держит блокировку обмена.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class Facts {

    private final JdbcClient jdbc;
    private final Journal journal;
    private final Problems problems;
    private final Schedule schedule;

    Facts(JdbcClient jdbc, Journal journal, Problems problems, Schedule schedule) {
        this.jdbc = jdbc;
        this.journal = journal;
        this.problems = problems;
        this.schedule = schedule;
    }

    /**
     * @param attemptId попытка, на которую это ответ, или null
     */
    Decision apply(
            Locked exchange,
            ExternalState state,
            MessageSource source,
            UUID attemptId,
            OffsetDateTime now) {
        var task = exchange.taskId();
        var decision =
                MessageRules.decide(
                        isSeen(task, state),
                        exchange.result(),
                        exchange.appliedVersion(),
                        state.status(),
                        state.version());
        var disposition = decision.disposition();
        var repeated = disposition == Disposition.DUPLICATE;
        Long message = null;
        if (!(repeated && source.isPolling())) {
            message = save(task, state, source, disposition, now);
            var text =
                    "%s: %s, версия %d, %s"
                            .formatted(
                                    source.title(),
                                    state.status().title(),
                                    state.version(),
                                    disposition.title());
            journal.add(
                    task,
                    now,
                    new Entry(Journal.EXTERNAL, HistoryType.MESSAGE_RECEIVED, capitalized(text))
                            .about(attemptId, message));
        }
        jdbc.sql(
                        """
                        UPDATE exchange SET applied_version = greatest(applied_version, :version)
                        WHERE task_id = :task
                        """)
                .param("version", state.version())
                .param("task", task)
                .update();

        // Запоздавшее входящее могло уйти ещё до потери сведений и ничего не доказывает.
        var old = repeated || disposition == Disposition.STALE;
        if (source.answersUs() || !old) {
            confirm(exchange, message, now);
            problems.resolve(task, now, ProblemKind.OPERATION_LOST);
        }
        if (decision.recordsResult()) {
            recordResult(task, state, message, now);
        }
        if (decision.conflict()) {
            problems.open(
                    task,
                    ProblemKind.RESULT_CONFLICT,
                    Cause.NONE,
                    ProblemKind.RESULT_CONFLICT.title(),
                    TaskEvent.CLARIFYING,
                    "Внешняя система прислала противоречивые сведения, результат уточняется",
                    now);
        }
        return decision;
    }

    private void confirm(Locked exchange, Long message, OffsetDateTime now) {
        var task = exchange.taskId();
        var before = exchange.delivery();
        if (before == Delivery.CONFIRMED) {
            return;
        }
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET delivery = 'CONFIRMED', revision = revision + 1, rejection_reason = NULL,
                            next_attempt_at = NULL, next_attempt_by = 'AUTO', failures = 0,
                            checks = 0, next_check_at = :check, alert_since = :now
                        WHERE task_id = :task
                        """)
                .param("check", now.plus(schedule.check(0, null)))
                .param("now", now)
                .param("task", task)
                .update();
        journal.add(
                task,
                now,
                new Entry(
                                Journal.AUTO,
                                HistoryType.DELIVERY_CHANGED,
                                "Приём подтверждён внешней системой")
                        .about(null, message)
                        .shown(TaskEvent.CONFIRMED, "Внешняя система приняла задание"));
        problems.resolve(task, now, ProblemKind.DELIVERY_DELAYED, ProblemKind.DELIVERY_STOPPED);
        if (before.correctable()) {
            unexpected(
                    task,
                    before == Delivery.LOST
                            ? "операция, признанная потерянной, нашлась"
                            : "внешняя система приняла операцию, которую отвергала",
                    now);
        }
    }

    private void recordResult(UUID task, ExternalState state, Long message, OffsetDateTime now) {
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET result = :result, result_message_id = :message, result_at = :at,
                            revision = revision + 1, next_check_at = NULL
                        WHERE task_id = :task
                        """)
                .param("result", state.status().name())
                .param("message", message)
                .param("at", state.occurredAt())
                .param("task", task)
                .update();
        var succeeded = state.status() == ExternalStatus.SUCCEEDED;
        journal.add(
                task,
                now,
                new Entry(
                                Journal.AUTO,
                                HistoryType.RESULT_CHANGED,
                                "Записан результат: " + state.status().title())
                        .about(null, message)
                        .shown(
                                succeeded ? TaskEvent.SUCCEEDED : TaskEvent.FAILED,
                                succeeded
                                        ? "Работа исполнена"
                                        : "Внешняя система не выполнила работу"));
        problems.resolve(task, now, ProblemKind.RESULT_OVERDUE);
        if (!succeeded && problems.wereDismissed(task)) {
            unexpected(task, "не выполнено задание, снятое с контроля", now);
        }
    }

    /** Если уже есть новое задание, работа может исполниться дважды: оператор должен это видеть. */
    private void unexpected(UUID task, String what, OffsetDateTime now) {
        var next =
                jdbc.sql("SELECT number FROM task WHERE corrects_task_id = ?")
                        .param(task)
                        .query(Long.class)
                        .optional();
        var text =
                next.map(number ->
                                what
                                        + ". Вместо него уже создано № "
                                        + number
                                        + ", работа может исполниться дважды")
                        .orElse(what);
        problems.open(task, ProblemKind.UNEXPECTED_MESSAGE, Cause.NONE, text, null, null, now);
    }

    private boolean isSeen(UUID task, ExternalState state) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT FROM external_message
                                       WHERE task_id = ? AND version = ? AND status = ?)
                        """)
                .params(task, state.version(), state.status().name())
                .query(Boolean.class)
                .single();
    }

    private long save(
            UUID task,
            ExternalState state,
            MessageSource source,
            Disposition disposition,
            OffsetDateTime now) {
        return jdbc.sql(
                        """
                        INSERT INTO external_message (task_id, source, version, status, occurred_at,
                                                      received_at, details, disposition)
                        VALUES (:task, :source, :version, :status, :occurred, :now, :details,
                                :disposition)
                        RETURNING id
                        """)
                .param("task", task)
                .param("source", source.name())
                .param("version", state.version())
                .param("status", state.status().name())
                .param("occurred", state.occurredAt())
                .param("now", now)
                .param("details", state.details(), Types.VARCHAR)
                .param("disposition", disposition.name())
                .query(Long.class)
                .single();
    }

    private static String capitalized(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
