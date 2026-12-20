package secreate.app.exchange;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** История задания. Запись идёт в той же транзакции, что и само изменение. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class Journal {

    static final String AUTO = "AUTO";
    static final String EXTERNAL = "EXTERNAL";

    private final JdbcClient jdbc;

    Journal(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param reason почему оператор так решил, null у автоматики
     * @param event то же событие для инициатора, null — ему оно не показывается
     * @param eventText обычными словами, без технических подробностей
     */
    record Entry(
            String actor,
            HistoryType type,
            String text,
            String reason,
            UUID attemptId,
            Long messageId,
            TaskEvent event,
            String eventText) {

        Entry(String actor, HistoryType type, String text) {
            this(actor, type, text, null, null, null, null, null);
        }

        Entry because(String why) {
            return new Entry(actor, type, text, why, attemptId, messageId, event, eventText);
        }

        Entry about(UUID attempt, Long message) {
            return new Entry(actor, type, text, reason, attempt, message, event, eventText);
        }

        Entry shown(TaskEvent as, String words) {
            return new Entry(actor, type, text, reason, attemptId, messageId, as, words);
        }
    }

    void add(UUID taskId, OffsetDateTime now, Entry entry) {
        jdbc.sql(
                        """
                        INSERT INTO history (task_id, at, actor, type, text, reason, attempt_id,
                                             message_id, task_event, task_text)
                        VALUES (:task, :now, :actor, :type, :text, :reason, :attempt,
                                :message, :event, :eventText)
                        """)
                .param("task", taskId)
                .param("now", now)
                .param("actor", entry.actor())
                .param("type", entry.type().name())
                .param("text", entry.text())
                .param("reason", entry.reason(), Types.VARCHAR)
                .param("attempt", entry.attemptId(), Types.OTHER)
                .param("message", entry.messageId(), Types.BIGINT)
                .param("event", entry.event() == null ? null : entry.event().name(), Types.VARCHAR)
                .param("eventText", entry.eventText(), Types.VARCHAR)
                .update();
        if (entry.event() != null) {
            jdbc.sql("UPDATE exchange SET updated_at = :now WHERE task_id = :task")
                    .param("now", now)
                    .param("task", taskId)
                    .update();
        }
    }
}
