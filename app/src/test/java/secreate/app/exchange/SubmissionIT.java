package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import secreate.app.exchange.Calls.Claim;
import secreate.app.exchange.ExternalStub.Answer;
import secreate.app.exchange.ExternalStub.Hold;

/** Отправка и захват: D02, D05, D15 и расписание повторов. */
class SubmissionIT extends ExchangeTest {

    private static final Duration RETRY = Duration.ofMinutes(2);

    @Autowired Calls calls;

    @Test
    void acceptedTaskIsNotSentAgain() {
        var task = newTask();

        work();
        workAfter(Duration.ofMinutes(10));

        assertThat(submissions(task)).isEqualTo(1);
        expectDelivery(task, "CONFIRMED");
        expectState(task, "IN_PROGRESS");
        var card = exchange(task);
        assertThat(texts(card.path("attempts"), "outcome")).containsExactly("CONFIRMED");
        assertThat(card.path("attempts").get(0).path("initiatedBy").asString()).isEqualTo("AUTO");
        assertThat(texts(card.path("messages"), "source")).containsExactly("SUBMIT_RESPONSE");
    }

    /** Ответ потерян: та же операция, новая попытка, выполненная работа не повторяется. */
    @Test
    void lostResponseIsRetriedWithTheSameOperation() {
        var task = newTask();
        answer(task, Answer.disconnect(), Answer.state(3, "SUCCEEDED"));

        work();
        expectDelivery(task, "QUEUED");
        expectState(task, "SENDING");
        work();
        assertThat(submissions(task)).as("до истечения паузы").isEqualTo(1);
        workAfter(RETRY);

        expectState(task, "DONE");
        var sent = EXTERNAL.calls("PUT", operation(task));
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).attemptId()).isNotEqualTo(sent.get(1).attemptId());
        assertThat(sent.get(0).body()).isEqualTo(sent.get(1).body());
        assertThat(texts(exchange(task).path("attempts"), "outcome"))
                .containsExactly("CONFIRMED", "UNKNOWN");
    }

    @Test
    void rejectedContentIsSentOnceAndReturnsToTheAuthor() {
        var task = newTask();
        answer(task, Answer.problem(422, "DUE_DATE_REQUIRED", "Укажите срок"));

        work();
        workAfter(Duration.ofHours(1));

        assertThat(submissions(task)).isEqualTo(1);
        expectDelivery(task, "REJECTED");
        expectState(task, "ACTION_REQUIRED");
        assertThat(card(author, task).text("explanation")).contains("Укажите срок");
        assertThat(openProblems(task)).isEmpty();
        assertThat(exchange(task).path("rejectionReason").asString()).isEqualTo("Укажите срок");
    }

    @Test
    void accessDenialStopsSubmissionAndCallsOperator() {
        var task = newTask();
        answer(task, Answer.problem(401, "UNAUTHORIZED", "Неверный ключ"));
        var revision = exchange(task).path("revision").asLong();

        work();
        workAfter(Duration.ofHours(1));

        assertThat(submissions(task)).isEqualTo(1);
        expectDelivery(task, "STOPPED");
        assertThat(openProblems(task)).containsExactly("DELIVERY_STOPPED");
        var card = exchange(task);
        assertThat(card.path("problems").get(0).path("cause").asString())
                .isEqualTo("ACCESS_DENIED");
        assertThat(card.path("revision").asLong()).isGreaterThan(revision);
        assertThat(texts(card.path("allowedActions"), "")).containsExactly("SEND_NOW");
    }

    @Test
    void failedAttemptDoesNotChangeRevision() {
        var task = newTask();
        answer(task, Answer.retryLater(503, 300));
        var revision = exchange(task).path("revision").asLong();

        work();

        assertThat(exchange(task).path("revision").asLong()).isEqualTo(revision);
        workAfter(Duration.ofSeconds(299));
        assertThat(submissions(task)).as("раньше Retry-After").isEqualTo(1);
        workAfter(Duration.ofSeconds(2));
        assertThat(submissions(task)).isEqualTo(2);
    }

    /** Ответ не разобрать: сначала спрашиваем, отправляем, только если операции там нет. */
    @Test
    void unreadableResponseIsFollowedByStatusCheck() {
        var known = newTask();
        answer(known, Answer.raw(200, "<html>"), Answer.state(2, "IN_PROGRESS"));
        var unknown = newTask();
        answer(unknown, Answer.raw(200, "<html>"), Answer.unknownOperation());

        work();
        workAfter(RETRY);

        assertThat(submissions(known)).isEqualTo(1);
        assertThat(checks(known)).isEqualTo(1);
        expectDelivery(known, "CONFIRMED");
        assertThat(checks(unknown)).isEqualTo(1);
        assertThat(submissions(unknown)).isEqualTo(2);
        expectDelivery(unknown, "CONFIRMED");
        assertThat(openProblems(unknown)).isEmpty();
    }

    /** D02. */
    @Test
    void simultaneousWorkersClaimTheTaskOnce() throws Exception {
        var task = newTask();

        var claims = new ArrayList<Claim>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Optional<Claim>>> attempts = new ArrayList<>();
            for (var i = 0; i < 8; i++) {
                attempts.add(calls::claimSubmission);
            }
            for (Future<Optional<Claim>> claim : threads.invokeAll(attempts)) {
                claim.get().ifPresent(claims::add);
            }
        }

        assertThat(claims).extracting(Claim::taskId).containsExactly(task);
        assertThat(exchange(task).path("attemptInProgress").asBoolean()).isTrue();
        worker.execute(claims.getFirst());
        assertThat(exchange(task).path("attemptInProgress").asBoolean()).isFalse();
        assertThat(exchange(task).path("attemptsTotal").asInt()).isEqualTo(1);
    }

    /** D02: приложение убито после отправки, задание захватывают снова. */
    @Test
    void expiredClaimBecomesUnknownOnTheNextClaim() {
        var task = newTask();
        calls.claimSubmission().orElseThrow();
        work();
        assertThat(submissions(task)).as("пока захват действует").isZero();

        workAfter(settings.lease());

        assertThat(texts(exchange(task).path("attempts"), "outcome"))
                .containsExactly("CONFIRMED", "UNKNOWN");
    }

    /** D02: результат уже есть, и захватывать задание больше никто не будет. */
    @Test
    void expiredClaimBecomesUnknownAfterResultToo() {
        var task = newTask();
        calls.claimSubmission().orElseThrow();
        receive(task, 3, "SUCCEEDED");

        workAfter(settings.lease());

        assertThat(submissions(task)).isZero();
        assertThat(texts(exchange(task).path("attempts"), "outcome")).containsExactly("UNKNOWN");
        expectState(task, "DONE");
    }

    /** D05. */
    @Test
    void resultBeforeResponseIsNotSpoiledByLateFailure() {
        for (var failure :
                List.of(
                        Answer.disconnect(),
                        Answer.problem(400, "MALFORMED_REQUEST", "Нет"),
                        Answer.problem(422, "DUE_DATE_REQUIRED", "Нет"))) {
            var task = newTask();
            var claim = calls.claimSubmission().orElseThrow();
            receive(task, 3, "SUCCEEDED");
            answer(task, failure);

            worker.execute(claim);
            workAfter(Duration.ofHours(1));

            expectDelivery(task, "CONFIRMED");
            expectState(task, "DONE");
            assertThat(openProblems(task)).isEmpty();
            assertThat(submissions(task)).isEqualTo(1);
        }
    }

    /** D05: сам ответ «принято», пришедший после результата, ничего не откатывает. */
    @Test
    void lateAcceptanceDoesNotRevertResult() {
        var task = newTask();
        var claim = calls.claimSubmission().orElseThrow();
        receive(task, 3, "SUCCEEDED");

        worker.execute(claim);

        expectState(task, "DONE");
        assertThat(texts(exchange(task).path("messages"), "disposition"))
                .containsExactly("STALE", "APPLIED");
    }

    /** D15: захват истёк раньше, чем внешняя система ответила. */
    @Test
    void lateResponseIsAppliedAfterTheClaimExpired() throws Exception {
        var task = newTask();
        var hold = new Hold();
        answer(task, Answer.held(hold, Answer.state(1, "ACCEPTED")), Answer.retryLater(503, 600));
        var first = calls.claimSubmission().orElseThrow();
        try (var thread = Executors.newSingleThreadExecutor()) {
            var late = thread.submit(() -> worker.execute(first));
            hold.awaitRequest();

            workAfter(settings.lease());
            var sent = EXTERNAL.calls("PUT", operation(task));
            assertThat(sent).hasSize(2);
            assertThat(sent.get(0).attemptId()).isNotEqualTo(sent.get(1).attemptId());
            expectDelivery(task, "QUEUED");

            hold.release();
            late.get();
        }

        expectDelivery(task, "CONFIRMED");
        assertThat(texts(exchange(task).path("attempts"), "outcome"))
                .containsExactly("NOT_DELIVERED", "UNKNOWN");
        workAfter(Duration.ofMinutes(10));
        assertThat(submissions(task)).isEqualTo(2);
    }

    /** Опоздавший отказ не трогает расписание нового владельца захвата. */
    @Test
    void lateFailureDoesNotReleaseTheNewClaim() {
        var task = newTask();
        answer(task, Answer.problem(400, "MALFORMED_REQUEST", "Нет"));
        var first = calls.claimSubmission().orElseThrow();
        clock.advance(settings.lease());
        var second = calls.claimSubmission().orElseThrow();

        worker.execute(first);

        expectDelivery(task, "QUEUED");
        assertThat(calls.claimSubmission()).isEmpty();
        worker.execute(second);
        expectDelivery(task, "CONFIRMED");
    }

    @Test
    void initiatorCannotOpenExchangeCard() {
        var task = newTask();

        author.get("getExchange", "/api/operator/exchanges/" + task).expect(403, "FORBIDDEN");
        operator.get("getExchange", "/api/operator/exchanges/" + UUID.randomUUID())
                .expect(404, "NOT_FOUND");
        operator.get("getExchange", "/api/operator/exchanges/x").expect(404, "NOT_FOUND");
    }
}
