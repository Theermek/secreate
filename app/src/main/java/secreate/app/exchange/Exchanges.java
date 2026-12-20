package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.Journal.Entry;

/**
 * Что модуль заданий может сделать с обменом. Все методы входят в транзакцию вызывающего: задание
 * без строки обмена никогда бы не отправилось.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class Exchanges {

    private final JdbcClient jdbc;
    private final Journal journal;

    Exchanges(JdbcClient jdbc, Journal journal) {
        this.jdbc = jdbc;
        this.journal = journal;
    }

    /** Ставит новое задание в очередь на отправку. */
    public void open(UUID taskId, String author, String text, OffsetDateTime now) {
        jdbc.sql(
                        """
                        INSERT INTO exchange (task_id, next_attempt_at, alert_since, updated_at)
                        VALUES (:task, :now, :now, :now)
                        """)
                .param("task", taskId)
                .param("now", now)
                .update();
        var entry = new Entry(author, HistoryType.TASK_CREATED, text);
        journal.add(taskId, now, entry.shown(TaskEvent.CREATED, text));
    }

    /** Блокирует обмен до конца транзакции: пока она идёт, доставка не изменится. */
    public Delivery lock(UUID taskId) {
        return jdbc.sql("SELECT delivery FROM exchange WHERE task_id = ? FOR UPDATE")
                .param(taskId)
                .query(Delivery.class)
                .single();
    }

    /** Отмечает у прежнего задания, что вместо него создано новое. Строка уже заблокирована. */
    public void replaced(UUID taskId, String author, String text, OffsetDateTime now) {
        var entry = new Entry(author, HistoryType.CORRECTION_CREATED, text);
        journal.add(taskId, now, entry.shown(TaskEvent.REPLACED, text));
    }
}
