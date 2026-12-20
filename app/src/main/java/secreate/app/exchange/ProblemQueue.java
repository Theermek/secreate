package secreate.app.exchange;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.api.TaskLink;
import secreate.app.api.TaskSearch;

/** Очередь оператора: только открытые проблемы. */
@Component
class ProblemQueue {

    private final JdbcClient jdbc;

    ProblemQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Схема ProblemGroup из app.openapi.yaml. */
    record Group(ProblemKind kind, Cause cause, long count, OffsetDateTime oldestOpenedAt) {}

    /** Схема ProblemListItem из app.openapi.yaml. */
    record Item(@JsonUnwrapped TaskProblem problem, TaskLink task, String subject) {}

    /** Крупные группы сверху: одна причина часто объясняет сотни заданий. */
    List<Group> groups() {
        return jdbc.sql(
                        """
                        SELECT kind, cause, count(*) AS count, min(opened_at) AS oldest_opened_at
                        FROM problem WHERE status = 'OPEN'
                        GROUP BY kind, cause
                        ORDER BY count DESC, oldest_opened_at, kind, cause
                        """)
                .query(Group.class)
                .list();
    }

    /**
     * @param kind null, если любой
     * @param cause null, если любая
     */
    PageResult<Item> list(ProblemKind kind, Cause cause, TaskSearch search, PageQuery page) {
        var from =
                new StringBuilder(
                        """
                         FROM problem p
                        JOIN task t ON t.id = p.task_id
                        JOIN exchange e ON e.task_id = p.task_id
                        WHERE p.status = 'OPEN'
                        """);
        var parameters = new HashMap<String, Object>();
        if (kind != null) {
            from.append(" AND p.kind = :kind");
            parameters.put("kind", kind.name());
        }
        if (cause != null) {
            from.append(" AND p.cause = :cause");
            parameters.put("cause", cause.name());
        }
        if (search != null) {
            from.append(" AND ").append(TaskSearch.CONDITION);
            search.addTo(parameters);
        }
        var total =
                jdbc.sql("SELECT count(*)" + from).params(parameters).query(Long.class).single();
        var items =
                jdbc.sql(
                                "SELECT p.*, t.number, t.subject, e.result"
                                        + from
                                        + " ORDER BY p.opened_at, p.id LIMIT :limit OFFSET :offset")
                        .params(parameters)
                        .param("limit", page.size())
                        .param("offset", page.offset())
                        .query((row, index) ->
                                new Item(
                                        TaskProblem.read(row, Rows.status(row, "result")),
                                        new TaskLink(
                                                row.getObject("task_id", UUID.class),
                                                row.getLong("number")),
                                        row.getString("subject")))
                        .list();
        return PageResult.of(page, total, items);
    }
}
