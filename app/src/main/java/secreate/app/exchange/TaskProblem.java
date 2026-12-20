package secreate.app.exchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Схема TaskProblem из app.openapi.yaml.
 *
 * @param dismissal снятие с контроля, остаётся и после закрытия; null, если его не было
 */
record TaskProblem(
        long id,
        ProblemKind kind,
        Cause cause,
        Status status,
        OffsetDateTime openedAt,
        List<Action> allowedActions,
        Dismissal dismissal,
        OffsetDateTime resolvedAt) {

    enum Status {
        OPEN,
        DISMISSED,
        RESOLVED
    }

    enum Action {
        DISMISS,
        RESOLVE_CONFLICT,
        DECLARE_LOST
    }

    record Dismissal(String by, OffsetDateTime at, String reason, Known known) {}

    /** Что было известно в момент решения. */
    record Known(
            Delivery delivery,
            ExternalStatus result,
            String lastError,
            ExternalStatus externalStatus,
            OffsetDateTime externalStatusAt) {}

    /**
     * @param result текущий результат задания, от него зависят доступные действия
     */
    static TaskProblem read(ResultSet row, ExternalStatus result) throws SQLException {
        var kind = ProblemKind.valueOf(row.getString("kind"));
        var status = Status.valueOf(row.getString("status"));
        return new TaskProblem(
                row.getLong("id"),
                kind,
                Cause.valueOf(row.getString("cause")),
                status,
                time(row, "opened_at"),
                allowed(kind, status, result),
                row.getString("dismissed_by") == null ? null : dismissal(row),
                time(row, "resolved_at"));
    }

    /** Таблица «Действия оператора» из docs/spec/states.md. */
    static List<Action> allowed(ProblemKind kind, Status status, ExternalStatus result) {
        var allowed = new ArrayList<Action>();
        if (status == Status.OPEN && kind == ProblemKind.RESULT_CONFLICT) {
            allowed.add(Action.RESOLVE_CONFLICT);
        } else if (status == Status.OPEN && kind != ProblemKind.DELIVERY_STOPPED) {
            allowed.add(Action.DISMISS);
        }
        if (status != Status.RESOLVED && kind == ProblemKind.OPERATION_LOST && result == null) {
            allowed.add(Action.DECLARE_LOST);
        }
        return List.copyOf(allowed);
    }

    private static Dismissal dismissal(ResultSet row) throws SQLException {
        return new Dismissal(
                row.getString("dismissed_by"),
                time(row, "dismissed_at"),
                row.getString("dismissal_reason"),
                new Known(
                        Delivery.valueOf(row.getString("known_delivery")),
                        status(row, "known_result"),
                        row.getString("known_error"),
                        status(row, "known_external_status"),
                        time(row, "known_external_status_at")));
    }

    private static ExternalStatus status(ResultSet row, String column) throws SQLException {
        var value = row.getString(column);
        return value == null ? null : ExternalStatus.valueOf(value);
    }

    private static OffsetDateTime time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class);
    }
}
