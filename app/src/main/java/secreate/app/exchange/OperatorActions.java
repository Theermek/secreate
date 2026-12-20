package secreate.app.exchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.api.ApiProblem.FieldError;
import secreate.app.api.ErrorCode;
import secreate.app.api.Inputs;
import secreate.app.exchange.ExchangeDetails.Action;
import secreate.app.exchange.Journal.Entry;
import secreate.app.time.AppTime;

/**
 * Действия оператора из docs/spec/states.md. Сами ничего не отправляют: меняют расписание или
 * решение, дальше работает автоматика. Каждое проверяет, что оператор видел нынешнее состояние.
 */
@Service
class OperatorActions {

    private static final int MAX_REASON = 1000;
    private static final DateTimeFormatter MINUTES =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm VV", Locale.ROOT);

    private final JdbcClient jdbc;
    private final Journal journal;
    private final Problems problems;
    private final AppTime time;

    OperatorActions(JdbcClient jdbc, Journal journal, Problems problems, AppTime time) {
        this.jdbc = jdbc;
        this.journal = journal;
        this.problems = problems;
        this.time = time;
    }

    /** Тело действия над проблемой. Поля проверяются здесь, чтобы назвать все ошибки сразу. */
    record Decision(Long revision, String reason) {

        Decision checked() {
            var errors = new ArrayList<FieldError>();
            if (revision == null) {
                errors.add(new FieldError("revision", "Обязательное поле"));
            }
            var text = Inputs.text("reason", reason, MAX_REASON, errors);
            if (!errors.isEmpty()) {
                throw ApiException.invalid(errors);
            }
            return new Decision(revision, text);
        }

        /** Только причина: неразобранное сообщение закрывают без revision. */
        static String requireReason(String reason) {
            return new Decision(0L, reason).checked().reason();
        }
    }

    private record Target(UUID taskId, ProblemKind kind, TaskProblem.Status status) {}

    private record Final(ExternalStatus status, OffsetDateTime occurredAt) {}

    @Transactional
    public void sendNow(UUID taskId, Long revision, String operator) {
        if (revision == null) {
            throw ApiException.invalid("revision", "Обязательное поле");
        }
        var exchange = lock(taskId);
        requireSeen(exchange, revision);
        requireAllowed(ExchangeCards.allowed(exchange.delivery()).contains(Action.SEND_NOW));
        var now = time.now();
        if (isAttemptInProgress(taskId, now)) {
            throw ApiException.of(
                    ErrorCode.ATTEMPT_IN_PROGRESS, "Отправка уже идёт, дождитесь её исхода");
        }
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET next_attempt_at = :now, next_attempt_by = :operator,
                            next_check_at = NULL, revision = revision + 1
                        WHERE task_id = :task
                        """)
                .param("now", now)
                .param("operator", operator)
                .param("task", taskId)
                .update();
        journal.add(
                taskId, now, new Entry(operator, HistoryType.SEND_REQUESTED, "Отправить сейчас"));
        if (exchange.delivery() == Delivery.STOPPED) {
            resume(taskId, operator, now);
        }
    }

    /** Отсчёт сигнала о задержке начинается заново. Инициатор видит, что задержки больше нет. */
    private void resume(UUID taskId, String operator, OffsetDateTime now) {
        jdbc.sql(
                        """
                        UPDATE exchange SET delivery = 'QUEUED', alert_since = :now, updated_at = :now
                        WHERE task_id = :task
                        """)
                .param("now", now)
                .param("task", taskId)
                .update();
        journal.add(
                taskId,
                now,
                new Entry(operator, HistoryType.DELIVERY_CHANGED, "Отправка возобновлена"));
        problems.resolve(taskId, now, ProblemKind.DELIVERY_STOPPED);
    }

    /** На отправку не влияет, поэтому revision не нужна. */
    @Transactional
    public void checkStatus(UUID taskId, String operator) {
        var exchange = lock(taskId);
        requireAllowed(ExchangeCards.allowed(exchange.delivery()).contains(Action.CHECK_STATUS));
        var now = time.now();
        jdbc.sql("UPDATE exchange SET next_check_at = :now WHERE task_id = :task")
                .param("now", now)
                .param("task", taskId)
                .update();
        journal.add(
                taskId, now, new Entry(operator, HistoryType.CHECK_REQUESTED, "Запросить статус"));
    }

    /** Состояние задания не меняется, автоматика продолжает работу (решение 019). */
    @Transactional
    public UUID dismiss(long problemId, Decision decision, String operator) {
        var target = begin(problemId, decision, TaskProblem.Action.DISMISS);
        var now = time.now();
        problems.dismiss(target.taskId(), problemId, operator, decision.reason(), now);
        journal.add(
                target.taskId(),
                now,
                new Entry(
                                operator,
                                HistoryType.PROBLEM_DISMISSED,
                                "Снято с контроля: " + target.kind().title())
                        .because(decision.reason()));
        return target.taskId();
    }

    /** Придумать результат нельзя, только выбрать одно из полученных окончательных сообщений. */
    @Transactional
    public UUID chooseResult(long problemId, Long messageId, Decision decision, String operator) {
        if (messageId == null) {
            throw ApiException.invalid("messageId", "Выберите сообщение");
        }
        var target = begin(problemId, decision, TaskProblem.Action.RESOLVE_CONFLICT);
        var task = target.taskId();
        var chosen =
                jdbc.sql(
                                """
                                SELECT status, occurred_at FROM external_message
                                WHERE id = ? AND task_id = ? AND status IN ('SUCCEEDED', 'FAILED')
                                """)
                        .params(messageId, task)
                        .query(Final.class)
                        .optional()
                        .orElseThrow(() ->
                                ApiException.invalid(
                                        "messageId", "Нет такого окончательного сообщения"));
        var now = time.now();
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET result = :result, result_message_id = :message, result_at = :at,
                            revision = revision + 1
                        WHERE task_id = :task
                        """)
                .param("result", chosen.status().name())
                .param("message", messageId)
                .param("at", chosen.occurredAt())
                .param("task", task)
                .update();
        var title = chosen.status().title();
        journal.add(
                task,
                now,
                new Entry(operator, HistoryType.RESULT_CHANGED, "Выбран результат: " + title)
                        .because(decision.reason())
                        .about(null, messageId)
                        .shown(TaskEvent.RESULT_CHANGED, "Результат уточнён: " + title));
        problems.close(task, problemId, target.kind(), operator, decision.reason(), now);
        return task;
    }

    /** Результат остаётся пустым: исполнена ли работа, неизвестно (решение 026). */
    @Transactional
    public UUID declareLost(long problemId, Decision decision, String operator) {
        var target = begin(problemId, decision, TaskProblem.Action.DECLARE_LOST);
        var task = target.taskId();
        var now = time.now();
        var known = problems.known(task);
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET delivery = 'LOST', next_check_at = NULL, revision = revision + 1
                        WHERE task_id = :task
                        """)
                .param("task", task)
                .update();
        var last =
                known.externalStatus() == null
                        ? ""
                        : ". Последнее известное состояние: «%s», %s"
                                .formatted(
                                        known.externalStatus().title(),
                                        known.externalStatusAt()
                                                .atZoneSameInstant(time.zone())
                                                .format(MINUTES));
        journal.add(
                task,
                now,
                new Entry(
                                operator,
                                HistoryType.OPERATION_DECLARED_LOST,
                                "Операция признана потерянной" + last)
                        .because(decision.reason())
                        .shown(
                                TaskEvent.LOST,
                                "Внешняя система потеряла сведения о задании, исполнена ли работа —"
                                        + " неизвестно"));
        problems.close(task, problemId, target.kind(), operator, decision.reason(), now);
        problems.resolve(task, now, ProblemKind.RESULT_OVERDUE);
        return task;
    }

    /** Блокирует обмен и проверяет, что действие ещё возможно. */
    private Target begin(long problemId, Decision decision, TaskProblem.Action action) {
        var task =
                jdbc.sql("SELECT task_id FROM problem WHERE id = ?")
                        .param(problemId)
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(
                                () -> ApiException.of(ErrorCode.NOT_FOUND, "Проблема не найдена"));
        var exchange = lock(task);
        requireSeen(exchange, decision.revision());
        // Статус читается уже под блокировкой: пока её ждали, проблема могла закрыться.
        var target =
                jdbc.sql("SELECT task_id, kind, status FROM problem WHERE id = ?")
                        .param(problemId)
                        .query(OperatorActions::target)
                        .single();
        requireAllowed(
                TaskProblem.allowed(target.kind(), target.status(), exchange.result())
                        .contains(action));
        return target;
    }

    private static Target target(ResultSet row, int index) throws SQLException {
        return new Target(
                row.getObject("task_id", UUID.class),
                ProblemKind.valueOf(row.getString("kind")),
                TaskProblem.Status.valueOf(row.getString("status")));
    }

    private Locked lock(UUID taskId) {
        return Locked.find(jdbc, taskId).orElseThrow(ApiException::taskNotFound);
    }

    private static void requireSeen(Locked exchange, long revision) {
        if (exchange.revision() != revision) {
            throw ApiException.of(
                    ErrorCode.STATE_CHANGED,
                    "Состояние изменилось, пока вы смотрели. Проверьте карточку и повторите");
        }
    }

    private static void requireAllowed(boolean allowed) {
        if (!allowed) {
            throw ApiException.of(
                    ErrorCode.ACTION_NOT_ALLOWED, "В этом состоянии действие недоступно");
        }
    }

    private boolean isAttemptInProgress(UUID taskId, OffsetDateTime now) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT FROM attempt a JOIN exchange e ON e.task_id = a.task_id
                                       WHERE a.task_id = :task AND a.outcome IS NULL
                                         AND e.lease_until > :now)
                        """)
                .param("task", taskId)
                .param("now", now)
                .query(Boolean.class)
                .single();
    }
}
