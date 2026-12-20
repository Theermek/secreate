package secreate.app.exchange;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.exchange.ExternalAnswer.Checked;
import secreate.app.exchange.ExternalAnswer.Knowledge;
import secreate.app.exchange.ExternalAnswer.Outcome;
import secreate.app.exchange.ExternalAnswer.Submitted;
import secreate.app.exchange.Journal.Entry;
import secreate.app.time.AppTime;

/**
 * Начало и конец каждого вызова внешней системы. Сам вызов идёт между этими транзакциями, захват не
 * даёт двум исполнителям обратиться по одному заданию. Правила — в docs/spec/data.md, «Захват».
 */
@Component
class Calls {

    private final JdbcClient jdbc;
    private final ExchangeSettings settings;
    private final Schedule schedule;
    private final Journal journal;
    private final Problems problems;
    private final Facts facts;
    private final AppTime time;

    Calls(
            JdbcClient jdbc,
            ExchangeSettings settings,
            Schedule schedule,
            Journal journal,
            Problems problems,
            Facts facts,
            AppTime time) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.schedule = schedule;
        this.journal = journal;
        this.problems = problems;
        this.facts = facts;
        this.time = time;
    }

    /**
     * Захваченное задание.
     *
     * @param before что было известно до вызова: пока он шёл, могло прийти сообщение
     * @param attemptId null, если это запрос статуса
     */
    record Claim(
            Locked before,
            UUID token,
            OffsetDateTime at,
            UUID attemptId,
            OperationContent content) {

        UUID taskId() {
            return before.taskId();
        }

        UUID operationId() {
            return before.operationId();
        }
    }

    /** Пусто, если отправлять пока нечего. */
    @Transactional
    public Optional<Claim> claimSubmission() {
        return claim(
                "e.delivery = 'QUEUED' AND e.next_attempt_at <= :now", "e.next_attempt_at", true);
    }

    @Transactional
    public Optional<Claim> claimCheck() {
        return claim("e.next_check_at <= :now", "e.next_check_at", false);
    }

    private Optional<Claim> claim(String due, String order, boolean submission) {
        var now = time.now();
        var found =
                jdbc.sql(
                                """
                                SELECT e.task_id FROM exchange e
                                WHERE %s AND (e.lease_until IS NULL OR e.lease_until <= :now)
                                ORDER BY %s LIMIT 1
                                FOR UPDATE SKIP LOCKED
                                """
                                        .formatted(due, order))
                        .param("now", now)
                        .query(UUID.class)
                        .optional();
        return found.map(task -> {
            var exchange = Locked.task(jdbc, task);
            interruptUnfinished(task, now);
            var token = UUID.randomUUID();
            jdbc.sql(
                            """
                            UPDATE exchange SET lease_token = :token, lease_until = :until
                            WHERE task_id = :task
                            """)
                    .param("token", token)
                    .param("until", now.plus(settings.lease()))
                    .param("task", task)
                    .update();
            var attempt = submission ? startAttempt(task, now) : null;
            return new Claim(exchange, token, now, attempt, content(task));
        });
    }

    private UUID startAttempt(UUID task, OffsetDateTime now) {
        var id = UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO attempt (id, task_id, number, started_at, initiated_by)
                        SELECT :id, e.task_id,
                               1 + coalesce((SELECT max(number) FROM attempt a
                                             WHERE a.task_id = e.task_id), 0),
                               :now, e.next_attempt_by
                        FROM exchange e WHERE e.task_id = :task
                        """)
                .param("id", id)
                .param("now", now)
                .param("task", task)
                .update();
        jdbc.sql("UPDATE exchange SET next_attempt_by = 'AUTO' WHERE task_id = ?")
                .param(task)
                .update();
        return id;
    }

    private OperationContent content(UUID task) {
        return jdbc.sql("SELECT kind, subject, description, due_date FROM task WHERE id = ?")
                .param(task)
                .query(OperationContent.class)
                .single();
    }

    @Transactional
    public void finishSubmission(Claim claim, Submitted answer) {
        var now = time.now();
        var task = claim.taskId();
        var exchange = Locked.task(jdbc, task);
        var owner = release(exchange, claim);
        var text = describe(answer);
        if (closeAttempt(claim.attemptId(), answer, now)) {
            recordAttempt(
                    task,
                    claim.attemptId(),
                    "Попытка: " + text,
                    answer.outcome().isUncertain() && exchange.delivery() == Delivery.QUEUED,
                    now);
        } else {
            recordAttempt(
                    task,
                    claim.attemptId(),
                    "Поздний ответ прерванной попытке: " + text,
                    false,
                    now);
        }

        if (answer.state() != null) {
            // Факт применяется, даже если захват истёк и задание взял другой исполнитель.
            facts.apply(
                    exchange,
                    answer.state(),
                    MessageSource.SUBMIT_RESPONSE,
                    claim.attemptId(),
                    now);
        } else if (owner && exchange.delivery() == Delivery.QUEUED) {
            notConfirmed(exchange, claim.attemptId(), answer, now);
        }
    }

    private void notConfirmed(Locked exchange, UUID attempt, Submitted answer, OffsetDateTime now) {
        var task = exchange.taskId();
        switch (answer.outcome()) {
            case REJECTED -> {
                leaveQueue(task, Delivery.REJECTED, answer.rejection());
                journal.add(
                        task,
                        now,
                        new Entry(
                                        Journal.AUTO,
                                        HistoryType.DELIVERY_CHANGED,
                                        "Содержание отвергнуто: " + answer.rejection())
                                .about(attempt, null)
                                .shown(
                                        TaskEvent.REJECTED,
                                        "Внешняя система отвергла задание: " + answer.rejection()));
                problems.resolve(task, now, ProblemKind.DELIVERY_DELAYED);
            }
            case STOPPED -> {
                leaveQueue(task, Delivery.STOPPED, null);
                journal.add(
                        task,
                        now,
                        new Entry(
                                        Journal.AUTO,
                                        HistoryType.DELIVERY_CHANGED,
                                        "Отправка остановлена: " + answer.error())
                                .about(attempt, null));
                problems.resolve(task, now, ProblemKind.DELIVERY_DELAYED);
                problems.openDelivery(task, ProblemKind.DELIVERY_STOPPED, answer.cause(), now);
            }
            default -> {
                var next = now.plus(schedule.retry(exchange.failures(), answer.retryAfter()));
                // Если операция уже известна, запрос статуса узнает это без новой отправки.
                var askFirst = answer.outcome() == Outcome.UNREADABLE;
                plan(task, askFirst ? null : next, askFirst ? next : null);
                problems.updateCause(task, ProblemKind.DELIVERY_DELAYED, answer.cause());
            }
        }
    }

    private void leaveQueue(UUID task, Delivery delivery, String rejection) {
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET delivery = :delivery, rejection_reason = :rejection,
                            revision = revision + 1, next_attempt_at = NULL, next_check_at = NULL,
                            failures = 0
                        WHERE task_id = :task
                        """)
                .param("delivery", delivery.name())
                .param("rejection", rejection, Types.VARCHAR)
                .param("task", task)
                .update();
    }

    /** Следующий шаг после неудачи: попытка или запрос статуса. */
    private void plan(UUID task, OffsetDateTime attemptAt, OffsetDateTime checkAt) {
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET next_attempt_at = :attempt, next_check_at = :check,
                            failures = failures + 1
                        WHERE task_id = :task
                        """)
                .param("attempt", attemptAt, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("check", checkAt, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("task", task)
                .update();
    }

    @Transactional
    public void finishCheck(Claim claim, Checked answer) {
        var now = time.now();
        var task = claim.taskId();
        var exchange = Locked.task(jdbc, task);
        var owner = release(exchange, claim);
        if (owner) {
            // Отставший ответ датируется началом запроса: иначе он выглядел бы новее сообщения,
            // которое пришло, пока он шёл, и карточка показала бы ложное отличие.
            rememberAnswer(
                    exchange, answer, isOutdated(claim, exchange, answer) ? claim.at() : now);
        }
        if (answer.state() != null) {
            facts.apply(exchange, answer.state(), MessageSource.STATUS_CHECK, null, now);
        }
        if (!owner) {
            return;
        }
        // Сообщение, пришедшее во время запроса, новее его ответа 404.
        if (answer.knowledge() == Knowledge.NOT_FOUND
                && claim.before().waitsForResult()
                && exchange.waitsForResult()
                && exchange.appliedVersion() == claim.before().appliedVersion()) {
            problems.open(
                    task,
                    ProblemKind.OPERATION_LOST,
                    Cause.NONE,
                    ProblemKind.OPERATION_LOST.title(),
                    TaskEvent.CLARIFYING,
                    "Внешняя система потеряла сведения о задании, разбирается оператор",
                    now);
        }
        problems.updateCause(task, ProblemKind.RESULT_OVERDUE, answer.cause());
        planAfterCheck(claim.before(), answer, now);
    }

    private void planAfterCheck(Locked before, Checked answer, OffsetDateTime now) {
        var task = before.taskId();
        var exchange = Locked.task(jdbc, task);
        if (exchange.delivery() == Delivery.QUEUED) {
            if (answer.knowledge() == Knowledge.NOT_FOUND) {
                // Время, заданное оператором, пока шёл запрос, не меняется.
                jdbc.sql(
                                """
                                UPDATE exchange
                                SET next_attempt_at = coalesce(next_attempt_at, :now),
                                    next_check_at = NULL
                                WHERE task_id = :task
                                """)
                        .param("now", now)
                        .param("task", task)
                        .update();
            } else {
                var next = now.plus(schedule.retry(exchange.failures(), answer.retryAfter()));
                setNextCheck(task, next, "failures");
                problems.updateCause(task, ProblemKind.DELIVERY_DELAYED, answer.cause());
            }
        } else if (exchange.nextCheckAt() != null
                && !exchange.nextCheckAt().equals(before.nextCheckAt())) {
            // Новый запрос назначен, пока шёл этот: оператором или подтверждением приёма.
            return;
        } else if (!exchange.waitsForResult()) {
            setNextCheck(task, null, "checks");
        } else {
            var next = now.plus(schedule.check(exchange.checks() + 1, answer.retryAfter()));
            setNextCheck(task, next, "checks");
        }
    }

    private void setNextCheck(UUID task, OffsetDateTime at, String counter) {
        jdbc.sql(
                        "UPDATE exchange SET next_check_at = :at, %1$s = %1$s + 1 WHERE task_id = :task"
                                .formatted(counter))
                .param("at", at, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("task", task)
                .update();
    }

    /** Во время запроса пришло сообщение, и ответ говорит о состоянии до него. */
    private static boolean isOutdated(Claim claim, Locked exchange, Checked answer) {
        return exchange.appliedVersion() > claim.before().appliedVersion()
                && (answer.state() == null || answer.state().version() < exchange.appliedVersion());
    }

    private void rememberAnswer(Locked before, Checked answer, OffsetDateTime now) {
        var task = before.taskId();
        var state = answer.state();
        jdbc.sql(
                        """
                        UPDATE exchange
                        SET external_outcome = :outcome, external_cause = :cause,
                            external_error = :error, external_asked_at = :now,
                            external_status = :status, external_version = :version,
                            external_occurred_at = :occurred, external_details = :details
                        WHERE task_id = :task
                        """)
                .param("outcome", answer.knowledge().name())
                .param("cause", answer.cause().name())
                .param("error", answer.error(), Types.VARCHAR)
                .param("now", now)
                .param("status", state == null ? null : state.status().name(), Types.VARCHAR)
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
        if (changed && answer.knowledge() != Knowledge.FOUND) {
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

    /** Задания, чьи попытки прерваны, а захват истёк. */
    List<UUID> interrupted() {
        return jdbc.sql(
                        """
                        SELECT e.task_id FROM attempt a JOIN exchange e ON e.task_id = a.task_id
                        WHERE a.outcome IS NULL AND e.lease_until <= :now
                        """)
                .param("now", time.now())
                .query(UUID.class)
                .list();
    }

    /** Нужен заданиям, которые больше никто не захватит, например уже завершённым. */
    @Transactional
    public void closeInterrupted(UUID task) {
        var now = time.now();
        Locked.task(jdbc, task);
        var expired =
                jdbc.sql(
                                """
                                UPDATE exchange SET lease_token = NULL, lease_until = NULL
                                WHERE task_id = :task AND lease_until <= :now
                                """)
                        .param("task", task)
                        .param("now", now)
                        .update();
        if (expired == 1) {
            interruptUnfinished(task, now);
        }
    }

    private void interruptUnfinished(UUID task, OffsetDateTime now) {
        var interrupted =
                jdbc.sql(
                                """
                                UPDATE attempt
                                SET outcome = 'UNKNOWN', cause = 'NONE', finished_at = :now,
                                    error = 'Попытка прервана, ответ неизвестен'
                                WHERE task_id = :task AND outcome IS NULL
                                RETURNING id
                                """)
                        .param("task", task)
                        .param("now", now)
                        .query(UUID.class)
                        .list();
        for (var attempt : interrupted) {
            recordAttempt(task, attempt, "Попытка прервана, исход неизвестен", true, now);
        }
    }

    /** Захват снимает только его владелец. */
    private boolean release(Locked exchange, Claim claim) {
        if (!claim.token().equals(exchange.leaseToken())) {
            return false;
        }
        jdbc.sql("UPDATE exchange SET lease_token = NULL, lease_until = NULL WHERE task_id = ?")
                .param(exchange.taskId())
                .update();
        return true;
    }

    /** false, если попытку уже признали прерванной. */
    private boolean closeAttempt(UUID attempt, Submitted answer, OffsetDateTime now) {
        return jdbc.sql(
                                """
                                UPDATE attempt
                                SET outcome = :outcome, cause = :cause, http_status = :status,
                                    error = :error, finished_at = :now
                                WHERE id = :id AND outcome IS NULL
                                """)
                        .param("outcome", answer.outcome().name())
                        .param("cause", answer.cause().name())
                        .param("status", answer.httpStatus(), Types.INTEGER)
                        .param("error", answer.error(), Types.VARCHAR)
                        .param("now", now)
                        .param("id", attempt)
                        .update()
                == 1;
    }

    /**
     * @param uncertain задание могло дойти: при уже открытой задержке это меняет то, что видит
     *     инициатор
     */
    private void recordAttempt(
            UUID task, UUID attempt, String text, boolean uncertain, OffsetDateTime now) {
        var entry =
                new Entry(Journal.AUTO, HistoryType.ATTEMPT_FINISHED, text).about(attempt, null);
        var firstUncertain =
                uncertain
                        && problems.isUnresolved(task, ProblemKind.DELIVERY_DELAYED)
                        && problems.uncertainAttempts(task) == 1;
        journal.add(
                task,
                now,
                firstUncertain
                        ? entry.shown(TaskEvent.CLARIFYING, Problems.MAYBE_DELIVERED)
                        : entry);
    }

    private static String describe(Submitted answer) {
        return answer.error() == null
                ? answer.outcome().title()
                : answer.outcome().title() + ", " + answer.error();
    }
}
