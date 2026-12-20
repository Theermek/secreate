package secreate.app.exchange;

import java.sql.Types;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.ExternalAnswer.Checked;
import secreate.app.exchange.ExternalAnswer.Knowledge;
import secreate.app.exchange.Journal.Entry;

/** Последний ответ внешней системы на запрос статуса или сверку. Обмен уже заблокирован. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class LastAnswer {

    private final JdbcClient jdbc;
    private final Journal journal;

    LastAnswer(JdbcClient jdbc, Journal journal) {
        this.jdbc = jdbc;
        this.journal = journal;
    }

    /**
     * Более поздний ответ не заменяется: запрос статуса и сверка могут идти одновременно.
     *
     * @param askedAt к какому времени относится ответ
     */
    void remember(Locked before, Checked answer, OffsetDateTime askedAt, OffsetDateTime now) {
        var task = before.taskId();
        var state = answer.state();
        var remembered =
                jdbc.sql(
                                """
                                UPDATE exchange
                                SET external_outcome = :outcome, external_cause = :cause,
                                    external_error = :error, external_asked_at = :asked,
                                    external_status = :status, external_version = :version,
                                    external_occurred_at = :occurred, external_details = :details
                                WHERE task_id = :task
                                  AND (external_asked_at IS NULL OR external_asked_at <= :asked)
                                """)
                        .param("outcome", answer.knowledge().name())
                        .param("cause", answer.cause().name())
                        .param("error", answer.error(), Types.VARCHAR)
                        .param("asked", askedAt)
                        .param(
                                "status",
                                state == null ? null : state.status().name(),
                                Types.VARCHAR)
                        .param("version", state == null ? null : state.version(), Types.BIGINT)
                        .param(
                                "occurred",
                                state == null ? null : state.occurredAt(),
                                Types.TIMESTAMP_WITH_TIMEZONE)
                        .param("details", state == null ? null : state.details(), Types.VARCHAR)
                        .param("task", task)
                        .update();
        // Найденное состояние запишется как сообщение, повторы той же неудачи — нет.
        var changed =
                answer.knowledge() != before.externalOutcome()
                        || answer.cause() != before.externalCause();
        if (remembered == 1 && changed && answer.knowledge() != Knowledge.FOUND) {
            journal.add(
                    task,
                    now,
                    new Entry(
                            Journal.AUTO,
                            HistoryType.STATUS_CHECKED,
                            answer.knowledge() == Knowledge.NOT_FOUND
                                    ? "Запрос статуса: внешняя система не знает операцию"
                                    : "Запрос статуса не удался: " + answer.error()));
        }
    }
}
