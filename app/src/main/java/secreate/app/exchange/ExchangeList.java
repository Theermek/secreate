package secreate.app.exchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.api.TaskSearch;

/** Обмен по всем заданиям, в том числе без проблем. */
@Component
class ExchangeList {

    private final JdbcClient jdbc;

    ExchangeList(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Значения фильтра, NONE — результата ещё нет. */
    enum ResultFilter {
        NONE,
        SUCCEEDED,
        FAILED
    }

    /** Схема ExchangeSummary из app.openapi.yaml. */
    record Summary(
            UUID id,
            long number,
            String subject,
            String author,
            Delivery delivery,
            ExternalStatus result,
            List<ProblemKind> openProblems,
            OffsetDateTime createdAt) {}

    /**
     * @param delivery null, если любая
     * @param result null, если любой
     */
    PageResult<Summary> list(
            Delivery delivery, ResultFilter result, TaskSearch search, PageQuery page) {
        var from =
                new StringBuilder(
                        """
                         FROM task t
                        JOIN exchange e ON e.task_id = t.id
                        JOIN app_user u ON u.id = t.author_id
                        WHERE true
                        """);
        var parameters = new HashMap<String, Object>();
        if (delivery != null) {
            from.append(" AND e.delivery = :delivery");
            parameters.put("delivery", delivery.name());
        }
        if (result == ResultFilter.NONE) {
            from.append(" AND e.result IS NULL");
        } else if (result != null) {
            from.append(" AND e.result = :result");
            parameters.put("result", result.name());
        }
        if (search != null) {
            from.append(" AND ").append(TaskSearch.CONDITION);
            search.addTo(parameters);
        }
        var total =
                jdbc.sql("SELECT count(*)" + from).params(parameters).query(Long.class).single();
        var items =
                jdbc.sql(
                                """
                                SELECT t.id, t.number, t.subject, u.name AS author, e.delivery,
                                       e.result, t.created_at,
                                       ARRAY(SELECT p.kind FROM problem p
                                             WHERE p.task_id = t.id AND p.status = 'OPEN'
                                             ORDER BY p.id DESC) AS open_problems
                                """
                                        + from
                                        + " ORDER BY t.number DESC LIMIT :limit OFFSET :offset")
                        .params(parameters)
                        .param("limit", page.size())
                        .param("offset", page.offset())
                        .query(ExchangeList::summary)
                        .list();
        return PageResult.of(page, total, items);
    }

    private static Summary summary(ResultSet row, int index) throws SQLException {
        var open = (String[]) row.getArray("open_problems").getArray();
        return new Summary(
                row.getObject("id", UUID.class),
                row.getLong("number"),
                row.getString("subject"),
                row.getString("author"),
                Delivery.valueOf(row.getString("delivery")),
                Rows.status(row, "result"),
                Stream.of(open).map(ProblemKind::valueOf).toList(),
                Rows.time(row, "created_at"));
    }
}
