package secreate.app.exchange;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.api.ErrorCode;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.time.AppTime;

/** Сообщения, которые не удалось применить. Закрытие — отметка оператора, запись сохраняется. */
@Service
class UnprocessedMessages {

    private final JdbcClient jdbc;
    private final AppTime time;

    UnprocessedMessages(JdbcClient jdbc, AppTime time) {
        this.jdbc = jdbc;
        this.time = time;
    }

    record Closure(String by, OffsetDateTime at, String reason) {}

    /**
     * Схема UnprocessedMessage из app.openapi.yaml.
     *
     * @param closure null, пока запись не закрыта
     */
    record Message(
            long id,
            OffsetDateTime receivedAt,
            String problem,
            String error,
            String body,
            Closure closure) {}

    PageResult<Message> list(boolean closed, PageQuery page) {
        var from = " FROM unprocessed_message WHERE (closed_by IS NOT NULL) = :closed";
        var total =
                jdbc.sql("SELECT count(*)" + from)
                        .param("closed", closed)
                        .query(Long.class)
                        .single();
        var items =
                jdbc.sql("SELECT *" + from + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
                        .param("closed", closed)
                        .param("limit", page.size())
                        .param("offset", page.offset())
                        .query(UnprocessedMessages::read)
                        .list();
        return PageResult.of(page, total, items);
    }

    @Transactional
    public void close(long messageId, String operator, String reason) {
        var closed =
                jdbc.sql(
                                """
                                UPDATE unprocessed_message
                                SET closed_by = :operator, closed_at = :now, closure_reason = :reason
                                WHERE id = :id AND closed_by IS NULL
                                """)
                        .param("operator", operator)
                        .param("now", time.now())
                        .param("reason", reason)
                        .param("id", messageId)
                        .update();
        if (closed == 1) {
            return;
        }
        var exists =
                jdbc.sql("SELECT EXISTS (SELECT FROM unprocessed_message WHERE id = ?)")
                        .param(messageId)
                        .query(Boolean.class)
                        .single();
        throw exists
                ? ApiException.of(ErrorCode.STATE_CHANGED, "Сообщение уже закрыто")
                : ApiException.of(ErrorCode.NOT_FOUND, "Сообщение не найдено");
    }

    private static Message read(ResultSet row, int index) throws SQLException {
        var by = row.getString("closed_by");
        return new Message(
                row.getLong("id"),
                Rows.time(row, "received_at"),
                row.getString("problem"),
                row.getString("error"),
                // Неверная кодировка видна как знак замены, исходные байты остаются в БД.
                new String(row.getBytes("body"), StandardCharsets.UTF_8),
                by == null
                        ? null
                        : new Closure(
                                by, Rows.time(row, "closed_at"), row.getString("closure_reason")));
    }
}
