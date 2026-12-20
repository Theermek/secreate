package secreate.app.report;

import java.time.LocalDate;
import java.util.HashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.identity.CurrentUser;
import secreate.app.identity.Role;
import secreate.app.report.Report.Item;
import secreate.app.report.Report.Result;
import secreate.app.time.AppTime;

/** Отчёт по результатам, полученным от внешней системы. Остальные задания в него не входят. */
@Component
class Reports {

    private final JdbcClient jdbc;
    private final AppTime time;

    Reports(JdbcClient jdbc, AppTime time) {
        this.jdbc = jdbc;
        this.time = time;
    }

    private record Totals(long succeeded, long failed, long underReview) {}

    /**
     * Один снимок: итоги и список не должны разойтись.
     *
     * @param from первый день включительно, в часовом поясе приложения
     * @param to последний день включительно
     * @param result null, если любой
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report get(
            CurrentUser user, LocalDate from, LocalDate to, Result result, PageQuery page) {
        var rows =
                new StringBuilder(
                        """
                         FROM exchange e
                        JOIN task t ON t.id = e.task_id
                        JOIN app_user u ON u.id = t.author_id
                        JOIN task_state s ON s.task_id = e.task_id
                        WHERE e.result IS NOT NULL AND e.result_at >= :start AND e.result_at < :end
                        """);
        var parameters = new HashMap<String, Object>();
        parameters.put("start", from.atStartOfDay(time.zone()).toOffsetDateTime());
        parameters.put("end", to.plusDays(1).atStartOfDay(time.zone()).toOffsetDateTime());
        // Всё, что видит не оператор, ограничено своими заданиями.
        if (user.role() != Role.OPERATOR) {
            rows.append(" AND t.author_id = :author");
            parameters.put("author", user.id());
        }
        var totals =
                jdbc.sql(
                                """
                                SELECT count(*) FILTER (WHERE e.result = 'SUCCEEDED') AS succeeded,
                                       count(*) FILTER (WHERE e.result = 'FAILED') AS failed,
                                       count(*) FILTER (WHERE s.under_review) AS under_review
                                """
                                        + rows)
                        .params(parameters)
                        .query(Totals.class)
                        .single();
        long listed = totals.succeeded() + totals.failed();
        if (result != null) {
            rows.append(" AND e.result = :result");
            parameters.put("result", result.name());
            listed = result == Result.SUCCEEDED ? totals.succeeded() : totals.failed();
        }
        var items =
                jdbc.sql(
                                """
                                SELECT t.id AS task_id, t.number, t.subject, t.kind,
                                       u.name AS author, e.result, e.result_at, s.under_review
                                """
                                        + rows
                                        + """
                                         ORDER BY e.result_at DESC, t.number DESC
                                        LIMIT :limit OFFSET :offset
                                        """)
                        .params(parameters)
                        .param("limit", page.size())
                        .param("offset", page.offset())
                        .query(Item.class)
                        .list();
        return new Report(
                totals.succeeded(),
                totals.failed(),
                totals.underReview(),
                time.zone().getId(),
                PageResult.of(page, listed, items));
    }
}
