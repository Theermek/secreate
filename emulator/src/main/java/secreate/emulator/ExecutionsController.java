package secreate.emulator;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Журнал фактических исполнений. Приложение в подсчёте не участвует (решение 024). */
@RestController
class ExecutionsController {

    private final JdbcClient jdbc;

    ExecutionsController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Execution(
            long executionId,
            UUID operationId,
            UUID attemptId,
            OperationState.Status outcome,
            OffsetDateTime executedAt) {}

    record Journal(long total, List<Execution> items) {}

    @GetMapping("/control/executions")
    Journal list(
            @RequestParam(required = false) String operationId,
            @RequestParam(defaultValue = "100") int limit) {
        Parameters.limit(limit);
        var id = operationId == null ? null : Parameters.uuid("operationId", operationId);
        var where = id == null ? "" : " WHERE operation_id = :operationId";
        var items =
                jdbc.sql(
                                "SELECT execution_id, operation_id, attempt_id, outcome, executed_at"
                                        + " FROM execution"
                                        + where
                                        + " ORDER BY execution_id DESC LIMIT :limit")
                        .param("operationId", id)
                        .param("limit", limit)
                        .query(Execution.class)
                        .list();
        // Считается после чтения: число может только опередить список, но не отстать от него.
        var total =
                jdbc.sql("SELECT count(*) FROM execution" + where)
                        .param("operationId", id)
                        .query(Long.class)
                        .single();
        return new Journal(total, items);
    }
}
