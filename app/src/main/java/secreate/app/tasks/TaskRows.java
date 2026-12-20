package secreate.app.tasks;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;
import secreate.app.api.TaskLink;
import secreate.app.exchange.Delivery;

/** Чтение строк запросов в объекты ответа. */
final class TaskRows {

    /** Всё, что нужно списку и карточке. Таблица task названа t, состояние — s. */
    static final String SELECT =
            """
            SELECT t.id, t.number, t.kind, t.subject, t.description, t.due_date, t.created_at,
                   e.delivery, e.rejection_reason, e.result_at, e.updated_at,
                   m.details AS result_details,
                   s.state, s.delayed, s.under_review,
                   previous.id AS previous_id, previous.number AS previous_number,
                   next.id AS next_id, next.number AS next_number
            FROM task t
            JOIN exchange e ON e.task_id = t.id
            JOIN task_state s ON s.task_id = t.id
            LEFT JOIN external_message m ON m.id = e.result_message_id
            LEFT JOIN task previous ON previous.id = t.corrects_task_id
            LEFT JOIN task next ON next.corrects_task_id = t.id
            """;

    private TaskRows() {}

    static TaskContent content(ResultSet row) throws SQLException {
        return new TaskContent(
                TaskKind.valueOf(row.getString("kind")),
                row.getString("subject"),
                row.getString("description"),
                row.getObject("due_date", LocalDate.class));
    }

    static TaskSummary summary(ResultSet row) throws SQLException {
        var state = TaskState.valueOf(row.getString("state"));
        var delayed = row.getBoolean("delayed");
        var underReview = row.getBoolean("under_review");
        var explanation =
                Explanation.of(
                        state,
                        Delivery.valueOf(row.getString("delivery")),
                        delayed,
                        underReview,
                        row.getString("rejection_reason"),
                        row.getString("result_details"),
                        link(row, "next"));
        return new TaskSummary(
                row.getObject("id", UUID.class),
                row.getLong("number"),
                TaskKind.valueOf(row.getString("kind")),
                row.getString("subject"),
                state,
                underReview,
                state == TaskState.ACTION_REQUIRED,
                delayed,
                explanation,
                instant(row, "created_at"),
                instant(row, "updated_at"));
    }

    /** null, если связанного задания нет. */
    static TaskLink link(ResultSet row, String prefix) throws SQLException {
        var id = row.getObject(prefix + "_id", UUID.class);
        return id == null ? null : new TaskLink(id, row.getLong(prefix + "_number"));
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
