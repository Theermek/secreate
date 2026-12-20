package secreate.app.exchange;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.time.AppTime;

/** Сигналы по времени: доставка задерживается, результата долго нет. */
@Component
class Alerts {

    private final JdbcClient jdbc;
    private final ExchangeSettings settings;
    private final Problems problems;
    private final AppTime time;

    Alerts(JdbcClient jdbc, ExchangeSettings settings, Problems problems, AppTime time) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.problems = problems;
        this.time = time;
    }

    /** Задания, по которым пора предупредить оператора. */
    List<UUID> due() {
        var now = time.now();
        return jdbc.sql(
                        """
                        SELECT e.task_id FROM exchange e
                        WHERE e.result IS NULL
                          AND ((e.delivery = 'QUEUED' AND e.alert_since <= :delivery)
                               OR (e.delivery = 'CONFIRMED' AND e.alert_since <= :result))
                          AND NOT EXISTS (
                              SELECT FROM problem p
                              WHERE p.task_id = e.task_id AND p.status IN ('OPEN', 'DISMISSED')
                                AND p.kind = CASE e.delivery WHEN 'QUEUED' THEN 'DELIVERY_DELAYED'
                                             ELSE 'RESULT_OVERDUE' END)
                        """)
                .param("delivery", now.minus(settings.deliveryAlertAfter()))
                .param("result", now.minus(settings.resultAlertAfter()))
                .query(UUID.class)
                .list();
    }

    /** Условие проверяется заново под блокировкой: задание могло измениться после выборки. */
    @Transactional
    public void raise(UUID task) {
        var now = time.now();
        var exchange = Locked.task(jdbc, task);
        if (exchange.delivery() == Delivery.QUEUED
                && isOver(exchange, settings.deliveryAlertAfter(), now)) {
            problems.openDelivery(task, ProblemKind.DELIVERY_DELAYED, lastCause(task), now);
        } else if (exchange.waitsForResult()
                && isOver(exchange, settings.resultAlertAfter(), now)) {
            problems.open(
                    task,
                    ProblemKind.RESULT_OVERDUE,
                    exchange.externalCause(),
                    ProblemKind.RESULT_OVERDUE.title(),
                    TaskEvent.CLARIFYING,
                    "Результата долго нет, разбирается оператор",
                    now);
        }
    }

    private static boolean isOver(Locked exchange, Duration limit, OffsetDateTime now) {
        return !exchange.alertSince().plus(limit).isAfter(now);
    }

    /** Причина последней неудачи: попытки или запроса статуса, который идёт перед следующей. */
    private Cause lastCause(UUID task) {
        return jdbc.sql(
                        """
                        SELECT CASE WHEN e.external_outcome = 'ERROR'
                                         AND e.external_asked_at >= a.finished_at
                                    THEN e.external_cause ELSE coalesce(a.cause, 'NONE') END
                        FROM attempt a JOIN exchange e ON e.task_id = a.task_id
                        WHERE a.task_id = ? AND a.outcome IS NOT NULL
                        ORDER BY a.number DESC LIMIT 1
                        """)
                .param(task)
                .query(Cause.class)
                .optional()
                .orElse(Cause.NONE);
    }
}
