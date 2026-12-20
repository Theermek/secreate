package secreate.app.exchange;

import java.util.Arrays;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.ExternalState.UnreadableException;
import secreate.app.time.AppTime;
import tools.jackson.databind.json.JsonMapper;

/** Сообщения внешней системы. Непонятное сохраняется отдельно: повторная доставка не поможет. */
@Component
class IncomingMessages {

    static final int MAX_BODY = 64 * 1024;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Facts facts;
    private final AppTime time;

    IncomingMessages(JdbcClient jdbc, JsonMapper json, Facts facts, AppTime time) {
        this.jdbc = jdbc;
        this.json = json;
        this.facts = facts;
        this.time = time;
    }

    /**
     * Возвращается только после записи в БД.
     *
     * @param body не больше чем на байт длиннее предела: этого достаточно, чтобы узнать превышение
     */
    @Transactional
    public void receive(byte[] body) {
        if (body.length > MAX_BODY) {
            keep("TOO_LARGE", "Тело больше 64 КБ", Arrays.copyOf(body, MAX_BODY));
            return;
        }
        ExternalState state;
        try {
            state = ExternalState.parseMessage(json, body);
        } catch (UnreadableException e) {
            keep("UNREADABLE", e.getMessage(), body);
            return;
        }
        Locked.operation(jdbc, state.operationId())
                .ifPresentOrElse(
                        exchange ->
                                facts.apply(
                                        exchange, state, MessageSource.MESSAGE, null, time.now()),
                        () -> keep("UNKNOWN_OPERATION", "Такой операции у нас нет", body));
    }

    private void keep(String problem, String error, byte[] body) {
        jdbc.sql(
                        """
                        INSERT INTO unprocessed_message (received_at, problem, error, body)
                        VALUES (:now, :problem, :error, :body)
                        """)
                .param("now", time.now())
                .param("problem", problem)
                .param("error", error)
                .param("body", body)
                .update();
    }
}
