package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Что модуль заданий может сделать с обменом. Все методы входят в транзакцию вызывающего: задание
 * без строки обмена никогда бы не отправилось.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class Exchanges {

    private final JdbcClient jdbc;

    Exchanges(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
        record(taskId, author, HistoryType.TASK_CREATED, TaskEvent.CREATED, text, now);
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
        jdbc.sql("UPDATE exchange SET updated_at = :now WHERE task_id = :task")
                .param("task", taskId)
                .param("now", now)
                .update();
        record(taskId, author, HistoryType.CORRECTION_CREATED, TaskEvent.REPLACED, text, now);
    }

    private void record(
            UUID taskId,
            String actor,
            HistoryType type,
            TaskEvent event,
            String text,
            OffsetDateTime now) {
        jdbc.sql(
                        """
                        INSERT INTO history (task_id, at, actor, type, text, task_event, task_text)
                        VALUES (:task, :now, :actor, :type, :text, :event, :text)
                        """)
                .param("task", taskId)
                .param("now", now)
                .param("actor", actor)
                .param("type", type.name())
                .param("event", event.name())
                .param("text", text)
                .update();
    }
}
