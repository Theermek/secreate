package secreate.app.exchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.api.TaskLink;
import secreate.app.exchange.ExchangeDetails.Action;
import secreate.app.exchange.ExchangeDetails.Attempt;
import secreate.app.exchange.ExchangeDetails.External;
import secreate.app.exchange.ExchangeDetails.HistoryEntry;
import secreate.app.exchange.ExchangeDetails.Message;
import secreate.app.exchange.ExternalAnswer.Knowledge;
import secreate.app.time.AppTime;

/** Карточка обмена глазами оператора. */
@Component
class ExchangeCards {

    private final JdbcClient jdbc;
    private final AppTime time;

    ExchangeCards(JdbcClient jdbc, AppTime time) {
        this.jdbc = jdbc;
        this.time = time;
    }

    /** Всё, что читается из основной строки; списки добавляются отдельными запросами. */
    private record Row(
            UUID id,
            long number,
            String author,
            OffsetDateTime createdAt,
            UUID operationId,
            OperationContent content,
            Delivery delivery,
            ExternalStatus result,
            String rejectionReason,
            TaskLink corrects,
            TaskLink correctedBy,
            long appliedVersion,
            Long resultMessageId,
            long revision,
            OffsetDateTime nextAttemptAt,
            OffsetDateTime nextCheckAt,
            External external,
            boolean attemptInProgress,
            long attemptsTotal,
            OffsetDateTime knownSince) {}

    /** Один снимок на все запросы: иначе части карточки показали бы разные моменты. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ExchangeDetails get(UUID taskId) {
        var row = row(taskId);
        var problems = problems(taskId, row.result());
        return new ExchangeDetails(
                row.id(),
                row.number(),
                row.content().subject(),
                row.author(),
                row.delivery(),
                row.result(),
                problems.stream()
                        .filter(problem -> problem.status() == TaskProblem.Status.OPEN)
                        .map(TaskProblem::kind)
                        .toList(),
                row.createdAt(),
                row.revision(),
                row.operationId(),
                row.content(),
                row.rejectionReason(),
                row.corrects(),
                row.correctedBy(),
                row.appliedVersion(),
                row.resultMessageId(),
                row.attemptInProgress(),
                row.nextAttemptAt(),
                row.nextCheckAt(),
                allowed(row.delivery()),
                row.external(),
                Differences.of(
                        row.external(),
                        row.delivery(),
                        row.result(),
                        row.appliedVersion(),
                        row.knownSince()),
                problems,
                attempts(taskId),
                row.attemptsTotal(),
                messages(taskId),
                history(taskId));
    }

    /** Таблица «Действия оператора» из docs/spec/states.md. */
    static List<Action> allowed(Delivery delivery) {
        return switch (delivery) {
            case QUEUED, STOPPED -> List.of(Action.SEND_NOW);
            case CONFIRMED, LOST -> List.of(Action.CHECK_STATUS);
            case REJECTED -> List.of();
        };
    }

    private Row row(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT t.id, t.number, u.name AS author, t.created_at, t.operation_id,
                               t.kind, t.subject, t.description, t.due_date, e.*,
                               previous.id AS previous_id, previous.number AS previous_number,
                               next.id AS next_id, next.number AS next_number,
                               EXISTS (SELECT FROM attempt a
                                       WHERE a.task_id = t.id AND a.outcome IS NULL
                                         AND e.lease_until > :now) AS attempt_in_progress,
                               (SELECT count(*) FROM attempt a WHERE a.task_id = t.id)
                                   AS attempts_total,
                               (SELECT max(received_at) FROM external_message m
                                WHERE m.task_id = t.id
                                  AND (m.source <> 'MESSAGE'
                                       OR m.disposition IN ('APPLIED', 'CONFLICT'))) AS known_since
                        FROM task t
                        JOIN app_user u ON u.id = t.author_id
                        JOIN exchange e ON e.task_id = t.id
                        LEFT JOIN task previous ON previous.id = t.corrects_task_id
                        LEFT JOIN task next ON next.corrects_task_id = t.id
                        WHERE t.id = :task
                        """)
                .param("task", taskId)
                .param("now", time.now())
                .query((row, index) -> read(row))
                .optional()
                .orElseThrow(ApiException::taskNotFound);
    }

    private static Row read(ResultSet row) throws SQLException {
        return new Row(
                row.getObject("id", UUID.class),
                row.getLong("number"),
                row.getString("author"),
                time(row, "created_at"),
                row.getObject("operation_id", UUID.class),
                new OperationContent(
                        row.getString("kind"),
                        row.getString("subject"),
                        row.getString("description"),
                        row.getObject("due_date", LocalDate.class)),
                Delivery.valueOf(row.getString("delivery")),
                status(row, "result"),
                row.getString("rejection_reason"),
                link(row, "previous"),
                link(row, "next"),
                row.getLong("applied_version"),
                row.getObject("result_message_id", Long.class),
                row.getLong("revision"),
                time(row, "next_attempt_at"),
                time(row, "next_check_at"),
                new External(
                        Knowledge.valueOf(row.getString("external_outcome")),
                        time(row, "external_asked_at"),
                        status(row, "external_status"),
                        row.getObject("external_version", Long.class),
                        time(row, "external_occurred_at"),
                        row.getString("external_details"),
                        row.getString("external_error")),
                row.getBoolean("attempt_in_progress"),
                row.getLong("attempts_total"),
                time(row, "known_since"));
    }

    private List<TaskProblem> problems(UUID taskId, ExternalStatus result) {
        return jdbc.sql("SELECT * FROM problem WHERE task_id = ? ORDER BY id DESC")
                .param(taskId)
                .query((row, index) -> TaskProblem.read(row, result))
                .list();
    }

    private List<Attempt> attempts(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT id, started_at, finished_at, initiated_by, outcome, http_status, error
                        FROM attempt WHERE task_id = ? ORDER BY number DESC LIMIT 50
                        """)
                .param(taskId)
                .query(Attempt.class)
                .list();
    }

    /** Окончательные присутствуют всегда: из них оператор выбирает результат. */
    private List<Message> messages(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT id, source, received_at, version, status, occurred_at, details,
                               disposition
                        FROM external_message
                        WHERE task_id = :task
                          AND ((status IN ('SUCCEEDED', 'FAILED')
                                AND disposition IN ('APPLIED', 'CONFLICT'))
                               OR id IN (SELECT id FROM external_message
                                         WHERE task_id = :task ORDER BY id DESC LIMIT 50))
                        ORDER BY id DESC
                        """)
                .param("task", taskId)
                .query(Message.class)
                .list();
    }

    private List<HistoryEntry> history(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT at, actor, type, text, reason, attempt_id, message_id
                        FROM history WHERE task_id = ? ORDER BY id DESC LIMIT 200
                        """)
                .param(taskId)
                .query(HistoryEntry.class)
                .list();
    }

    private static TaskLink link(ResultSet row, String prefix) throws SQLException {
        var id = row.getObject(prefix + "_id", UUID.class);
        return id == null ? null : new TaskLink(id, row.getLong(prefix + "_number"));
    }

    private static ExternalStatus status(ResultSet row, String column) throws SQLException {
        var value = row.getString(column);
        return value == null ? null : ExternalStatus.valueOf(value);
    }

    private static OffsetDateTime time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class);
    }
}
