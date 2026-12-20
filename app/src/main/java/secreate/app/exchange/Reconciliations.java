package secreate.app.exchange;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.api.ErrorCode;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.api.TaskLink;
import secreate.app.time.AppTime;

/** Запуски сверки и их находки. */
@Component
class Reconciliations {

    private static final String SELECT =
            """
            SELECT r.*, f.* FROM reconciliation r
            CROSS JOIN LATERAL (
                SELECT count(*) FILTER (WHERE type = 'UPDATED') AS updated,
                       count(*) FILTER (WHERE type = 'CONFLICT') AS conflict,
                       count(*) FILTER (WHERE type = 'MISSING_EXTERNALLY') AS missing_externally,
                       count(*) FILTER (WHERE type = 'UNKNOWN_TO_US') AS unknown_to_us
                FROM reconciliation_finding WHERE reconciliation_id = r.id) f
            """;

    private final JdbcClient jdbc;
    private final AppTime time;

    Reconciliations(JdbcClient jdbc, AppTime time) {
        this.jdbc = jdbc;
        this.time = time;
    }

    enum Status {
        RUNNING,
        COMPLETED,
        FAILED
    }

    enum FindingType {
        UPDATED,
        CONFLICT,
        MISSING_EXTERNALLY,
        UNKNOWN_TO_US
    }

    record Counts(long updated, long conflict, long missingExternally, long unknownToUs) {}

    /**
     * Схема Reconciliation из app.openapi.yaml.
     *
     * @param error почему сверка не закончилась, иначе null
     */
    record Run(
            long id,
            Status status,
            String startedBy,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            long compared,
            String error,
            Counts counts) {}

    /** Схема Finding из app.openapi.yaml. */
    record Finding(FindingType type, UUID operationId, TaskLink task, String text) {}

    record Details(Run run, @JsonUnwrapped PageResult<Finding> findings) {}

    /** Пусто, если уже идёт другая. */
    Optional<Run> start(String operator) {
        return jdbc.sql(
                        """
                        INSERT INTO reconciliation (started_by, started_at) VALUES (:by, :now)
                        ON CONFLICT (status) WHERE status = 'RUNNING' DO NOTHING
                        RETURNING id
                        """)
                .param("by", operator)
                .param("now", time.now())
                .query(Long.class)
                .optional()
                .map(this::run);
    }

    void complete(long id) {
        finish(id, Status.COMPLETED, null);
    }

    void fail(long id, String error) {
        finish(id, Status.FAILED, error);
    }

    private void finish(long id, Status status, String error) {
        jdbc.sql(
                        """
                        UPDATE reconciliation
                        SET status = :status, finished_at = :now, error = :error
                        WHERE id = :id AND status = 'RUNNING'
                        """)
                .param("status", status.name())
                .param("now", time.now())
                .param("error", error, Types.VARCHAR)
                .param("id", id)
                .update();
    }

    /** Сверку, которую некому закончить, закрывает: иначе новую не начать. */
    void closeAbandoned() {
        jdbc.sql(
                        """
                        UPDATE reconciliation
                        SET status = 'FAILED', finished_at = :now,
                            error = 'Сверка прервана перезапуском или сбоем приложения'
                        WHERE status = 'RUNNING'
                        """)
                .param("now", time.now())
                .update();
    }

    void countCompared(long id) {
        jdbc.sql("UPDATE reconciliation SET compared = compared + 1 WHERE id = ?")
                .param(id)
                .update();
    }

    /**
     * @param taskId null, если операция известна только внешней системе
     */
    void add(long id, FindingType type, UUID operationId, UUID taskId, String text) {
        jdbc.sql(
                        """
                        INSERT INTO reconciliation_finding (reconciliation_id, type, operation_id,
                                                            task_id, text)
                        VALUES (:run, :type, :operation, :task, :text)
                        """)
                .param("run", id)
                .param("type", type.name())
                .param("operation", operationId)
                .param("task", taskId, Types.OTHER)
                .param("text", text)
                .update();
    }

    List<Run> latest() {
        return jdbc.sql(SELECT + " ORDER BY r.id DESC LIMIT 20")
                .query((row, index) -> read(row))
                .list();
    }

    /** Один снимок: идущая сверка успела бы добавить находки между запросами. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details get(long id, PageQuery page) {
        var run = run(id);
        var counts = run.counts();
        var total =
                counts.updated()
                        + counts.conflict()
                        + counts.missingExternally()
                        + counts.unknownToUs();
        var findings =
                jdbc.sql(
                                """
                                SELECT f.type, f.operation_id, f.text, f.task_id,
                                       t.number AS task_number
                                FROM reconciliation_finding f LEFT JOIN task t ON t.id = f.task_id
                                WHERE f.reconciliation_id = :run
                                ORDER BY f.id LIMIT :limit OFFSET :offset
                                """)
                        .param("run", id)
                        .param("limit", page.size())
                        .param("offset", page.offset())
                        .query((row, index) ->
                                new Finding(
                                        FindingType.valueOf(row.getString("type")),
                                        row.getObject("operation_id", UUID.class),
                                        Rows.link(row, "task"),
                                        row.getString("text")))
                        .list();
        return new Details(run, PageResult.of(page, total, findings));
    }

    private Run run(long id) {
        return jdbc.sql(SELECT + " WHERE r.id = ?")
                .param(id)
                .query((row, index) -> read(row))
                .optional()
                .orElseThrow(() -> ApiException.of(ErrorCode.NOT_FOUND, "Сверка не найдена"));
    }

    private static Run read(ResultSet row) throws SQLException {
        return new Run(
                row.getLong("id"),
                Status.valueOf(row.getString("status")),
                row.getString("started_by"),
                Rows.time(row, "started_at"),
                Rows.time(row, "finished_at"),
                row.getLong("compared"),
                row.getString("error"),
                new Counts(
                        row.getLong("updated"),
                        row.getLong("conflict"),
                        row.getLong("missing_externally"),
                        row.getLong("unknown_to_us")));
    }
}
