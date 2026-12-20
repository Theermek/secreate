package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.Journal.Entry;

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

    private void changed(UUID taskId) {
        jdbc.sql("UPDATE exchange SET revision = revision + 1 WHERE task_id = ?")
                .param(taskId)
                .update();
    }
}
