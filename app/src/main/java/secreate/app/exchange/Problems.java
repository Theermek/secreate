package secreate.app.exchange;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.Journal.Entry;
import secreate.app.exchange.TaskProblem.Known;

/** Проблемы для оператора. Вызывающий уже держит блокировку обмена. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class Problems {

    static final String MAYBE_DELIVERED = "Задание могло дойти до внешней системы, проверяем";

    private final JdbcClient jdbc;
    private final Journal journal;

    Problems(JdbcClient jdbc, Journal journal) {
        this.jdbc = jdbc;
        this.journal = journal;
    }

    /**
     * Ничего не делает, если такая проблема уже не закрыта: снятая с контроля не возвращается, пока
     * длится та же причина.
     *
     * @param event что увидит инициатор, null — ничего
     */
    void open(
            UUID taskId,
            ProblemKind kind,
            Cause cause,
            String text,
            TaskEvent event,
            String eventText,
            OffsetDateTime now) {
        var opened =
                jdbc.sql(
                                """
                                INSERT INTO problem (task_id, kind, cause, opened_at)
                                VALUES (:task, :kind, :cause, :now)
                                ON CONFLICT (task_id, kind) WHERE status IN ('OPEN', 'DISMISSED')
                                DO NOTHING
                                """)
                        .param("task", taskId)
                        .param("kind", kind.name())
                        .param("cause", cause.name())
                        .param("now", now)
                        .update();
        if (opened == 1) {
            changed(taskId);
            var entry =
                    new Entry(
                            Journal.AUTO, HistoryType.PROBLEM_OPENED, "Открыта проблема: " + text);
            journal.add(taskId, now, entry.shown(event, eventText));
        }
    }

    /** Доставка задерживается или остановлена. Инициатору важно, могло ли задание дойти. */
    void openDelivery(UUID taskId, ProblemKind kind, Cause cause, OffsetDateTime now) {
        var uncertain = uncertainAttempts(taskId) > 0;
        open(
                taskId,
                kind,
                cause,
                kind.title(),
                uncertain ? TaskEvent.CLARIFYING : TaskEvent.DELAYED,
                uncertain
                        ? MAYBE_DELIVERED
                        : "Отправка задерживается. Задание сохранено, создавать заново не нужно",
                now);
    }

    /** Внешняя система не знает операцию, которую приняла. */
    void openLost(UUID taskId, OffsetDateTime now) {
        open(
                taskId,
                ProblemKind.OPERATION_LOST,
                Cause.NONE,
                ProblemKind.OPERATION_LOST.title(),
                TaskEvent.CLARIFYING,
                "Внешняя система потеряла сведения о задании, разбирается оператор",
                now);
    }

    /** Попытки, после которых неизвестно, дошло ли задание. */
    long uncertainAttempts(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT count(*) FROM attempt
                        WHERE task_id = ? AND outcome IN ('UNKNOWN', 'UNREADABLE')
                        """)
                .param(taskId)
                .query(Long.class)
                .single();
    }

    /** Закрывает те из проблем, что не закрыты, в том числе снятые с контроля. */
    void resolve(UUID taskId, OffsetDateTime now, ProblemKind... kinds) {
        var resolved = resolveRows(taskId, now, kinds);
        if (!resolved.isEmpty()) {
            changed(taskId);
        }
        for (var kind : resolved) {
            var entry =
                    new Entry(
                            Journal.AUTO,
                            HistoryType.PROBLEM_RESOLVED,
                            "Проблема закрыта: " + kind.title());
            // Состояние инициатора сменилось, а доставка и результат — нет: другой записи не будет.
            journal.add(
                    taskId,
                    now,
                    kind == ProblemKind.OPERATION_LOST
                            ? entry.shown(
                                    TaskEvent.CONFIRMED,
                                    "Внешняя система снова подтвердила задание")
                            : entry);
        }
    }

    private List<ProblemKind> resolveRows(UUID taskId, OffsetDateTime now, ProblemKind... kinds) {
        return jdbc.sql(
                        """
                        UPDATE problem SET status = 'RESOLVED', resolved_at = :now
                        WHERE task_id = :task AND kind IN (:kinds)
                          AND status IN ('OPEN', 'DISMISSED')
                        RETURNING kind
                        """)
                .param("task", taskId)
                .param("now", now)
                .param("kinds", Stream.of(kinds).map(Enum::name).toList())
                .query(ProblemKind.class)
                .list();
    }

    /** Причина — всегда последняя. revision не растёт: оператору новая неудача не мешает. */
    void updateCause(UUID taskId, ProblemKind kind, Cause cause) {
        jdbc.sql(
                        """
                        UPDATE problem SET cause = :cause
                        WHERE task_id = :task AND kind = :kind AND status IN ('OPEN', 'DISMISSED')
                          AND cause <> :cause
                        """)
                .param("task", taskId)
                .param("kind", kind.name())
                .param("cause", cause.name())
                .update();
    }

    boolean isUnresolved(UUID taskId, ProblemKind kind) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT FROM problem WHERE task_id = ? AND kind = ?
                                       AND status IN ('OPEN', 'DISMISSED'))
                        """)
                .params(taskId, kind.name())
                .query(Boolean.class)
                .single();
    }

    /** Оператор когда-либо снимал проблему этого задания с контроля, даже если она уже закрыта. */
    boolean wereDismissed(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT FROM problem
                                       WHERE task_id = ? AND dismissed_by IS NOT NULL)
                        """)
                .param(taskId)
                .query(Boolean.class)
                .single();
    }

    /**
     * Снимает с контроля и сохраняет, что было известно. Причина неожиданного сообщения — само
     * сообщение, поэтому такая проблема сразу закрыта, и следующее откроет новую.
     */
    void dismiss(UUID taskId, long problemId, String operator, String reason, OffsetDateTime now) {
        var known = known(taskId);
        jdbc.sql(
                        """
                        UPDATE problem
                        SET status = CASE kind WHEN 'UNEXPECTED_MESSAGE' THEN 'RESOLVED'
                                               ELSE 'DISMISSED' END,
                            resolved_at = CASE kind WHEN 'UNEXPECTED_MESSAGE'
                                                    THEN CAST(:now AS timestamptz) END,
                            dismissed_by = :operator, dismissed_at = :now,
                            dismissal_reason = :reason, known_delivery = :delivery,
                            known_result = :result, known_error = :error,
                            known_external_status = :status, known_external_status_at = :statusAt
                        WHERE id = :id
                        """)
                .param("now", now)
                .param("operator", operator)
                .param("reason", reason)
                .param("delivery", known.delivery().name())
                .param("result", name(known.result()), Types.VARCHAR)
                .param("error", known.lastError(), Types.VARCHAR)
                .param("status", name(known.externalStatus()), Types.VARCHAR)
                .param("statusAt", known.externalStatusAt(), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("id", problemId)
                .update();
        changed(taskId);
    }

    /** Закрывает проблему решением оператора. */
    void close(
            UUID taskId,
            long problemId,
            ProblemKind kind,
            String operator,
            String reason,
            OffsetDateTime now) {
        jdbc.sql("UPDATE problem SET status = 'RESOLVED', resolved_at = :now WHERE id = :id")
                .param("now", now)
                .param("id", problemId)
                .update();
        changed(taskId);
        journal.add(
                taskId,
                now,
                new Entry(
                                operator,
                                HistoryType.PROBLEM_RESOLVED,
                                "Проблема закрыта: " + kind.title())
                        .because(reason));
    }

    /**
     * Что известно сейчас: последняя ошибка обмена и последнее состояние операции, полученное любым
     * путём. Ошибка отправки не в счёт, если приём с тех пор подтверждён, состояние — если оно
     * пришло с опозданием.
     */
    Known known(UUID taskId) {
        return jdbc.sql(
                        """
                        SELECT e.delivery, e.result,
                               CASE WHEN e.external_outcome = 'ERROR'
                                         AND (e.delivery NOT IN ('QUEUED', 'STOPPED')
                                              OR a.finished_at IS NULL
                                              OR e.external_asked_at >= a.finished_at)
                                    THEN e.external_error
                                    WHEN e.delivery IN ('QUEUED', 'STOPPED')
                                    THEN a.error END AS last_error,
                               latest.status AS external_status, latest.at AS external_status_at
                        FROM exchange e
                        LEFT JOIN LATERAL (
                            SELECT error, finished_at FROM attempt
                            WHERE task_id = e.task_id AND outcome IS NOT NULL
                            ORDER BY number DESC LIMIT 1) a ON true
                        LEFT JOIN LATERAL (
                            SELECT status, at FROM (
                                SELECT status, received_at AS at, id FROM external_message
                                WHERE task_id = e.task_id AND disposition <> 'STALE'
                                  AND (source <> 'MESSAGE'
                                       OR disposition IN ('APPLIED', 'CONFLICT'))
                                UNION ALL
                                SELECT e.external_status, e.external_asked_at, 0
                                WHERE e.external_outcome = 'FOUND') heard
                            ORDER BY at DESC, id DESC LIMIT 1) latest ON true
                        WHERE e.task_id = ?
                        """)
                .param(taskId)
                .query(Known.class)
                .single();
    }

    private static String name(ExternalStatus status) {
        return status == null ? null : status.name();
    }

    private void changed(UUID taskId) {
        jdbc.sql("UPDATE exchange SET revision = revision + 1 WHERE task_id = ?")
                .param(taskId)
                .update();
    }
}
