package secreate.app.exchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;
import secreate.app.api.TaskLink;

/** Чтение необязательных значений из строки запроса. */
final class Rows {

    private Rows() {}

    /** null, если связанного задания нет. Столбцы — prefix_id и prefix_number. */
    static TaskLink link(ResultSet row, String prefix) throws SQLException {
        var id = row.getObject(prefix + "_id", UUID.class);
        return id == null ? null : new TaskLink(id, row.getLong(prefix + "_number"));
    }

    static ExternalStatus status(ResultSet row, String column) throws SQLException {
        var value = row.getString(column);
        return value == null ? null : ExternalStatus.valueOf(value);
    }

    static OffsetDateTime time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class);
    }
}
