package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.ExternalAnswer.Checked;
import secreate.app.exchange.ExternalAnswer.Knowledge;
import secreate.app.exchange.MessageRules.Disposition;
import secreate.app.exchange.Reconciliations.FindingType;
import secreate.app.exchange.Reconciliations.Run;
import secreate.app.time.AppTime;

/**
 * Сверка одной операции: отдельная транзакция, те же правила, что у входящего сообщения. Виды
 * находок — в docs/spec/states.md, «Сверка».
 */
@Component
class Comparison {

    private final JdbcClient jdbc;
    private final Reconciliations reconciliations;
    private final Facts facts;
    private final LastAnswer lastAnswer;
    private final Problems problems;
    private final AppTime time;

    Comparison(
            JdbcClient jdbc,
            Reconciliations reconciliations,
            Facts facts,
            LastAnswer lastAnswer,
            Problems problems,
            AppTime time) {
        this.jdbc = jdbc;
        this.reconciliations = reconciliations;
        this.facts = facts;
        this.lastAnswer = lastAnswer;
        this.problems = problems;
        this.time = time;
    }

    /** Операция, которую внешняя система приняла по нашим сведениям. */
    record Accepted(UUID taskId, UUID operationId) {}

    /** Задания, созданные после начала сверки, не участвуют. */
    List<Accepted> accepted(Run run) {
        return jdbc.sql(
                        """
                        SELECT t.id AS task_id, t.operation_id
                        FROM task t JOIN exchange e ON e.task_id = t.id
                        WHERE e.delivery IN ('CONFIRMED', 'LOST') AND t.created_at <= ?
                        ORDER BY t.number
                        """)
                .param(run.startedAt())
                .query(Accepted.class)
                .list();
    }

    /** Что известно о задании перед вызовом внешней системы. */
    @Transactional
    public Locked look(UUID taskId) {
        return Locked.task(jdbc, taskId);
    }

    /**
     * @param askedAt когда запрошены эти сведения: с тех пор могло прийти сообщение
     */
    @Transactional
    public void found(Run run, ExternalState state, OffsetDateTime askedAt) {
        reconciliations.countCompared(run.id());
        var operation = state.operationId();
        var known = Locked.operation(jdbc, operation).orElse(null);
        if (known == null) {
            reconciliations.add(
                    run.id(),
                    FindingType.UNKNOWN_TO_US,
                    operation,
                    null,
                    theirs(state) + ". У нас такой операции нет");
            return;
        }
        // Пока обрабатывался список, запрос статуса мог узнать, что операцию уже забыли.
        var forgottenSince =
                known.externalOutcome() == Knowledge.NOT_FOUND
                        && known.externalAskedAt().isAfter(askedAt);
        // Новое состояние или результат всё равно применяется, как и запоздавшее сообщение.
        var news =
                state.version() > known.appliedVersion()
                        || (state.status().isFinal() && known.result() == null);
        if (known.createdAt().isAfter(run.startedAt()) || (forgottenSince && !news)) {
            return;
        }
        var now = time.now();
        var wasLost = problems.isUnresolved(known.taskId(), ProblemKind.OPERATION_LOST);
        var overtaken = forgottenSince || known.appliedVersion() > state.version();
        lastAnswer.remember(
                known,
                new Checked(Knowledge.FOUND, Cause.NONE, null, state, null),
                overtaken ? askedAt : now,
                now);
        var decision = facts.apply(known, state, MessageSource.RECONCILIATION, null, now);

        var differs =
                state.status().isFinal()
                        && known.result() != null
                        && known.result() != state.status();
        var text = theirs(state) + ". У нас было: " + ours(known);
        if (decision.conflict() || differs) {
            reconciliations.add(run.id(), FindingType.CONFLICT, operation, known.taskId(), text);
        } else if (decision.disposition() == Disposition.APPLIED
                || known.delivery() != Delivery.CONFIRMED
                || wasLost) {
            reconciliations.add(run.id(), FindingType.UPDATED, operation, known.taskId(), text);
        }
    }

    /**
     * Операции нет ни в списке, ни в ответе на отдельный запрос.
     *
     * @param before что было известно до этого запроса
     */
    @Transactional
    public void missing(Run run, Locked before, OffsetDateTime askedAt) {
        var task = before.taskId();
        var known = Locked.task(jdbc, task);
        // Сообщение, пришедшее во время запроса, новее его ответа.
        var overtaken = known.appliedVersion() > before.appliedVersion();
        var now = time.now();
        lastAnswer.remember(
                known,
                new Checked(Knowledge.NOT_FOUND, Cause.NONE, null, null, null),
                overtaken ? askedAt : now,
                now);
        if (overtaken) {
            return;
        }
        if (known.waitsForResult()) {
            problems.openLost(task, now);
        }
        reconciliations.add(
                run.id(),
                FindingType.MISSING_EXTERNALLY,
                known.operationId(),
                task,
                "Внешняя система не знает операцию. У нас: " + ours(known));
    }

    private static String theirs(ExternalState state) {
        return "Внешняя система: %s, версия %d".formatted(state.status().title(), state.version());
    }

    private static String ours(Locked known) {
        if (known.result() != null) {
            return known.result().title() + ", версия " + known.appliedVersion();
        }
        return switch (known.delivery()) {
            case QUEUED -> "приём не подтверждён";
            case STOPPED -> "отправка остановлена";
            case REJECTED -> "содержание отвергнуто";
            case LOST -> "операция признана потерянной";
            case CONFIRMED -> "принято, результата нет, версия " + known.appliedVersion();
        };
    }
}
