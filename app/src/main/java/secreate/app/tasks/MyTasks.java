package secreate.app.tasks;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import secreate.app.api.ApiException;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.api.TaskSearch;
import secreate.app.exchange.Delivery;
import secreate.app.exchange.TaskEvent;
import secreate.app.identity.CurrentUser;

/** Задания глазами инициатора. Автор — условие каждого запроса. */
@Component
class MyTasks {

    private final JdbcClient jdbc;

    MyTasks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    PageResult<TaskSummary> list(
            CurrentUser author, List<TaskState> states, TaskSearch search, PageQuery page) {
        var where = new StringBuilder(" WHERE t.author_id = :author");
        var parameters = new HashMap<String, Object>();
        parameters.put("author", author.id());
        if (!states.isEmpty()) {
            where.append(" AND s.state IN (:states)");
            parameters.put("states", states.stream().map(Enum::name).toList());
        }
        if (search != null) {
            where.append(" AND ").append(TaskSearch.CONDITION);
            search.addTo(parameters);
        }

        var total =
                jdbc.sql(
                                "SELECT count(*) FROM task t JOIN task_state s ON s.task_id = t.id"
                                        + where)
                        .params(parameters)
                        .query(Long.class)
                        .single();
        var items =
                jdbc.sql(
                                TaskRows.SELECT
                                        + where
                                        + """
                                         ORDER BY s.state = 'ACTION_REQUIRED' DESC, t.number DESC
                                        LIMIT :limit OFFSET :offset
                                        """)
                        .params(parameters)
                        .param("limit", page.size())
                        .param("offset", page.offset())
                        .query((row, index) -> TaskRows.summary(row))
                        .list();
        return PageResult.of(page, total, items);
    }

    TaskDetails get(CurrentUser author, UUID taskId) {
        var events =
                jdbc.sql(
                                """
                                SELECT at, task_event, task_text FROM history
                                WHERE task_id = ? AND task_event IS NOT NULL ORDER BY id
                                """)
                        .param(taskId)
                        .query((row, index) ->
                                new TaskDetails.Event(
                                        TaskRows.instant(row, "at"),
                                        TaskEvent.valueOf(row.getString("task_event")),
                                        row.getString("task_text")))
                        .list();
        return jdbc.sql(TaskRows.SELECT + " WHERE t.id = :id AND t.author_id = :author")
                .param("id", taskId)
                .param("author", author.id())
                .query((row, index) -> {
                    var delivery = Delivery.valueOf(row.getString("delivery"));
                    var correctedBy = TaskRows.link(row, "next");
                    var canCorrect = delivery.correctable() && correctedBy == null;
                    return new TaskDetails(
                            TaskRows.summary(row),
                            TaskRows.content(row),
                            row.getString("result_details"),
                            TaskRows.instant(row, "result_at"),
                            canCorrect,
                            canCorrect ? delivery : null,
                            TaskRows.link(row, "previous"),
                            correctedBy,
                            events);
                })
                .optional()
                .orElseThrow(ApiException::taskNotFound);
    }
}
