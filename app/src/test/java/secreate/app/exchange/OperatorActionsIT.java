package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import secreate.app.ApiClient;
import secreate.app.ApiClient.Reply;
import secreate.app.exchange.ExternalStub.Answer;
import tools.jackson.databind.JsonNode;

/** Действия оператора: D03, D07, D11, D14, D16 после остановки и потери, D17. */
class OperatorActionsIT extends ExchangeTest {

    private static final Duration CHECK = Duration.ofMinutes(5);
    private static final Answer LATER = Answer.retryLater(503, 600);

    @Autowired Calls calls;

    private long revision(UUID task) {
        return exchange(task).path("revision").asLong();
    }

    private Reply sendNow(ApiClient client, UUID task, long revision) {
        return client.post(
                "sendNow",
                "/api/operator/exchanges/" + task + "/send-now",
                Map.of("revision", revision),
                Map.of());
    }

    private Reply checkStatus(UUID task) {
        return operator.postRaw(
                "checkStatus", "/api/operator/exchanges/" + task + "/check-status", "", Map.of());
    }

    private JsonNode problem(UUID task, String kind) {
        return exchange(task)
                .path("problems")
                .valueStream()
                .filter(problem -> problem.path("kind").asString().equals(kind))
                .findFirst()
                .orElseThrow();
    }

    private Reply decide(String operationId, String action, JsonNode problem, Object body) {
        return operator.post(
                operationId,
                "/api/operator/problems/" + problem.path("id").asLong() + "/" + action,
                body,
                Map.of());
    }

    private static Map<String, Object> decision(long revision, String reason) {
        var body = new HashMap<String, Object>();
        body.put("revision", revision);
        body.put("reason", reason);
        return body;
    }

    private Reply dismiss(UUID task, String kind, String reason) {
        return decide(
                "dismissProblem", "dismiss", problem(task, kind), decision(revision(task), reason));
    }

    private Reply declareLost(UUID task) {
        return decide(
                "declareLost",
                "declare-lost",
                problem(task, "OPERATION_LOST"),
                decision(revision(task), "У них сменили базу"));
    }

    private Reply choose(UUID task, long message) {
        var body = decision(revision(task), "Подтвердили по телефону");
        body.put("messageId", message);
        return decide("resolveConflict", "resolve", problem(task, "RESULT_CONFLICT"), body);
    }

    private long message(UUID task, String status) {
        return exchange(task)
                .path("messages")
                .valueStream()
                .filter(message -> message.path("status").asString().equals(status))
                .findFirst()
                .orElseThrow()
                .path("id")
                .asLong();
    }

    private JsonNode history(UUID task, String type) {
        return exchange(task)
                .path("history")
                .valueStream()
                .filter(entry -> entry.path("type").asString().equals(type))
                .findFirst()
                .orElseThrow();
    }

    private String operatorLogin() {
        return operator.get("getSession", "/api/session").text("login");
    }

    private UUID delayed() {
        var task = newTask();
        answer(task, LATER, LATER, LATER, LATER, LATER, LATER);
        work();
        workAfter(Duration.ofMinutes(15));
        assertThat(openProblems(task)).containsExactly("DELIVERY_DELAYED");
        return task;
    }

    private UUID forgotten(Answer... later) {
        var task = newTask();
        var answers = new Answer[later.length + 2];
        answers[0] = Answer.state(1, "ACCEPTED");
        answers[1] = Answer.unknownOperation();
        System.arraycopy(later, 0, answers, 2, later.length);
        answer(task, answers);
        work();
        workAfter(CHECK);
        assertThat(openProblems(task)).containsExactly("OPERATION_LOST");
        return task;
    }

    private UUID conflicting() {
        var task = newTask();
        work();
        receive(task, 2, "SUCCEEDED");
        receive(task, 3, "FAILED");
        assertThat(openProblems(task)).containsExactly("RESULT_CONFLICT");
        return task;
    }

    /** База общая: вместе с нужным могло наступить время и для заданий прошлых тестов. */
    private Calls.Claim claimCheckOf(UUID task) {
        while (true) {
            var claim = calls.claimCheck().orElseThrow();
            if (claim.taskId().equals(task)) {
                return claim;
            }
            worker.execute(claim);
        }
    }

    private static <T> List<T> together(List<Callable<T>> actions) throws Exception {
        var start = new CyclicBarrier(actions.size());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var running =
                    actions.stream()
                            .map(action ->
                                    threads.submit(() -> {
                                        start.await();
                                        return action.call();
                                    }))
                            .toList();
            var results = new ArrayList<T>();
            for (var one : running) {
                results.add(one.get());
            }
            return results;
        }
    }

    /** D03: следующая попытка ещё не наступила, поэтому отправляет только нажатие. */
    @Test
    void twoOperatorsAndAutomationSendOnce() throws Exception {
        for (var round = 0; round < 5; round++) {
            var task = newTask();
            answer(task, LATER);
            work();
            var seen = revision(task);
            var second = operator();

            var replies =
                    together(
                            List.<Callable<Reply>>of(
                                    () -> sendNow(operator, task, seen),
                                    () -> sendNow(second, task, seen),
                                    () -> {
                                        work();
                                        return null;
                                    }));
            work();

            assertThat(replies.subList(0, 2))
                    .extracting(Reply::status)
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(replies.subList(0, 2))
                    .filteredOn(reply -> reply.status() == 409)
                    .extracting(reply -> reply.text("code"))
                    .containsExactly("STATE_CHANGED");
            assertThat(submissions(task)).isEqualTo(2);
            expectDelivery(task, "CONFIRMED");
        }
    }

    /** D03: попытка наступила сама в тот же миг. Кто бы ни успел первым, отправка одна. */
    @Test
    void sendNowTogetherWithDueAttemptSendsOnce() throws Exception {
        for (var round = 0; round < 5; round++) {
            var task = newTask();
            answer(task, LATER);
            work();
            var seen = revision(task);
            clock.advance(Duration.ofMinutes(10));

            together(
                    List.<Callable<Reply>>of(
                            () -> sendNow(operator, task, seen),
                            () -> {
                                work();
                                return null;
                            }));
            work();

            assertThat(submissions(task)).isEqualTo(2);
            expectDelivery(task, "CONFIRMED");
        }
    }

    @Test
    void attemptSentByOperatorNamesThem() {
        var task = newTask();
        answer(task, LATER);
        work();

        sendNow(operator, task, revision(task)).expect(200);
        work();

        var attempts = exchange(task).path("attempts");
        assertThat(texts(attempts, "initiatedBy")).containsExactly(operatorLogin(), "AUTO");
        assertThat(history(task, "SEND_REQUESTED").path("actor").asString())
                .isEqualTo(operatorLogin());
    }

    @Test
    void sendNowWaitsForTheRunningAttempt() {
        var task = newTask();
        var claim = calls.claimSubmission().orElseThrow();
        assertThat(claim.taskId()).isEqualTo(task);

        sendNow(operator, task, revision(task)).expect(409, "ATTEMPT_IN_PROGRESS");

        worker.execute(claim);
        sendNow(operator, task, revision(task)).expect(409, "ACTION_NOT_ALLOWED");
        assertThat(submissions(task)).isEqualTo(1);
    }

    /** D16: после остановки отсчёт задержки начинается заново. */
    @Test
    void stoppedDeliveryResumesWithNewCountdown() {
        var task = newTask();
        answer(task, Answer.problem(401, "UNAUTHORIZED", "Неверный ключ"), LATER, LATER, LATER);
        work();
        assertThat(openProblems(task)).containsExactly("DELIVERY_STOPPED");
        dismiss(task, "DELIVERY_STOPPED", "Знаем").expect(409, "ACTION_NOT_ALLOWED");
        workAfter(Duration.ofHours(1));
        assertThat(submissions(task)).isEqualTo(1);

        sendNow(operator, task, revision(task)).expect(200);

        expectDelivery(task, "QUEUED");
        assertThat(openProblems(task)).isEmpty();
        assertThat(card(author, task).body().path("delayed").asBoolean()).isFalse();
        workAfter(Duration.ofMinutes(14));
        assertThat(submissions(task)).isGreaterThan(1);
        assertThat(openProblems(task)).isEmpty();
        workAfter(Duration.ofMinutes(1));
        assertThat(openProblems(task)).containsExactly("DELIVERY_DELAYED");
    }

    /** D17 */
    @Test
    void statusCanBeRequestedAfterAcceptanceAndAfterResult() {
        var task = newTask();
        checkStatus(task).expect(409, "ACTION_NOT_ALLOWED");
        work();
        answer(task, Answer.state(3, "SUCCEEDED"), Answer.state(3, "SUCCEEDED"));

        checkStatus(task).expect(200);
        work();
        expectState(task, "DONE");
        assertThat(checks(task)).isEqualTo(1);

        checkStatus(task).expect(200);
        work();
        assertThat(checks(task)).isEqualTo(2);
        workAfter(Duration.ofHours(1));
        assertThat(checks(task)).as("сами запросы не возобновились").isEqualTo(2);
        assertThat(history(task, "CHECK_REQUESTED").path("actor").asString())
                .isEqualTo(operatorLogin());
    }

    @Test
    void rejectedTaskHasNoExchangeActions() {
        var task = newTask();
        answer(task, Answer.problem(422, "CONTENT_REJECTED", "Укажите срок"));
        work();
        expectDelivery(task, "REJECTED");

        sendNow(operator, task, revision(task)).expect(409, "ACTION_NOT_ALLOWED");
        checkStatus(task).expect(409, "ACTION_NOT_ALLOWED");
    }

    /** D07, D14: состояние прежнее, повторы продолжаются, сохранено известное в тот момент. */
    @Test
    void dismissalOnlyClearsTheQueue() {
        var task = delayed();
        var before = card(author, task).text("state");

        dismiss(task, "DELIVERY_DELAYED", "  Плановые работы у них  ").expect(200);

        assertThat(openProblems(task)).isEmpty();
        assertThat(card(author, task).text("state")).isEqualTo(before);
        expectDelivery(task, "QUEUED");
        var dismissal = problem(task, "DELIVERY_DELAYED").path("dismissal");
        assertThat(dismissal.path("by").asString()).isEqualTo(operatorLogin());
        assertThat(dismissal.path("reason").asString()).isEqualTo("Плановые работы у них");
        assertThat(dismissal.path("known").path("delivery").asString()).isEqualTo("QUEUED");
        assertThat(dismissal.path("known").path("lastError").asString()).isNotBlank();
        assertThat(dismissal.path("known").path("externalStatus").isNull()).isTrue();
        var entry = history(task, "PROBLEM_DISMISSED");
        assertThat(entry.path("actor").asString()).isEqualTo(operatorLogin());
        assertThat(entry.path("reason").asString()).isEqualTo("Плановые работы у них");

        var sent = submissions(task);
        workAfter(Duration.ofMinutes(20));
        assertThat(submissions(task)).isGreaterThan(sent);
        assertThat(openProblems(task)).as("та же причина не возвращает проблему").isEmpty();
    }

    /** D07: снятая и уже закрытая проблема всё равно возвращает оператору «не выполнено». */
    @Test
    void failureAfterDismissalOpensNewProblemEachTime() {
        var task = delayed();
        dismiss(task, "DELIVERY_DELAYED", "Ждём").expect(200);

        receive(task, 2, "FAILED");

        assertThat(openProblems(task)).containsExactly("UNEXPECTED_MESSAGE");
        dismiss(task, "UNEXPECTED_MESSAGE", "Разобрались").expect(200);
        var unexpected = problem(task, "UNEXPECTED_MESSAGE");
        assertThat(unexpected.path("status").asString()).isEqualTo("RESOLVED");
        assertThat(unexpected.path("resolvedAt").isNull()).isFalse();
        assertThat(unexpected.path("dismissal").path("known").path("result").asString())
                .isEqualTo("FAILED");
        expectState(task, "FAILED");
    }

    @Test
    void successAfterDismissalNeedsNobody() {
        var task = delayed();
        dismiss(task, "DELIVERY_DELAYED", "Ждём").expect(200);

        receive(task, 2, "SUCCEEDED");

        assertThat(openProblems(task)).isEmpty();
        expectState(task, "DONE");
    }

    /** D14: последний ответ внешней системы виден в решении. */
    @Test
    void dismissalRemembersTheLastExternalStatus() {
        var task = newTask();
        work();
        answer(task, Answer.state(2, "IN_PROGRESS"));
        workAfter(Duration.ofMinutes(30));

        dismiss(task, "RESULT_OVERDUE", "Обещали завтра").expect(200);

        var known = problem(task, "RESULT_OVERDUE").path("dismissal").path("known");
        assertThat(known.path("delivery").asString()).isEqualTo("CONFIRMED");
        assertThat(known.path("externalStatus").asString()).isEqualTo("IN_PROGRESS");
        assertThat(known.path("externalStatusAt").isNull()).isFalse();
    }

    @Test
    void secondOperatorSeesThatTheStateChanged() {
        var task = delayed();
        var problem = problem(task, "DELIVERY_DELAYED");
        var seen = revision(task);
        var body = decision(seen, "Знаем");
        decide("dismissProblem", "dismiss", problem, body).expect(200);

        decide("dismissProblem", "dismiss", problem, body).expect(409, "STATE_CHANGED");
        dismiss(task, "DELIVERY_DELAYED", "Ещё раз").expect(409, "ACTION_NOT_ALLOWED");
    }

    @Test
    void decisionWithoutReasonChangesNothing() {
        var task = delayed();
        var seen = revision(task);
        for (var reason : new String[] {null, "", " \n\t", "я".repeat(1001), "а\u0000б"}) {
            var reply = dismiss(task, "DELIVERY_DELAYED", reason).expect(400, "VALIDATION");
            assertThat(reply.raw().body()).contains("\"reason\"");
        }
        decide("dismissProblem", "dismiss", problem(task, "DELIVERY_DELAYED"), Map.of())
                .expect(400, "VALIDATION");
        operator.postRaw("sendNow", "/api/operator/exchanges/" + task + "/send-now", "{}", Map.of())
                .expect(400, "VALIDATION");

        assertThat(revision(task)).isEqualTo(seen);
        assertThat(openProblems(task)).containsExactly("DELIVERY_DELAYED");
        dismiss(task, "DELIVERY_DELAYED", "я".repeat(1000)).expect(200);
    }

    /** Придумать результат нельзя, только выбрать полученный. */
    @Test
    void conflictIsResolvedByChoosingReceivedResult() {
        var task = conflicting();
        var other = conflicting();
        assertThat(card(author, task).body().path("underReview").asBoolean()).isTrue();
        dismiss(task, "RESULT_CONFLICT", "Неважно").expect(409, "ACTION_NOT_ALLOWED");
        choose(task, message(other, "FAILED")).expect(400, "VALIDATION");
        choose(task, message(task, "ACCEPTED")).expect(400, "VALIDATION");
        var failed = message(task, "FAILED");

        choose(task, failed).expect(200);

        var card = exchange(task);
        assertThat(card.path("result").asString()).isEqualTo("FAILED");
        assertThat(card.path("resultMessageId").asLong()).isEqualTo(failed);
        assertThat(card.path("openProblems")).isEmpty();
        expectState(task, "FAILED");
        assertThat(card(author, task).body().path("underReview").asBoolean()).isFalse();
        var entry = history(task, "RESULT_CHANGED");
        assertThat(entry.path("actor").asString()).isEqualTo(operatorLogin());
        assertThat(entry.path("reason").asString()).isEqualTo("Подтвердили по телефону");

        receive(task, 2, "SUCCEEDED");
        assertThat(openProblems(task)).as("рассмотренное не возвращается").isEmpty();
        expectState(task, "FAILED");
    }

    /** D11, D14 */
    @Test
    void lostOperationHasNoResultAndGoesBackToTheAuthor() {
        var task = forgotten(Answer.unknownOperation());
        clock.advance(CHECK);
        var late = claimCheckOf(task);

        declareLost(task).expect(200);
        worker.execute(late);

        expectDelivery(task, "LOST");
        assertThat(openProblems(task)).as("поздний 404 ничего не открывает").isEmpty();
        assertThat(exchange(task).path("result").isNull()).isTrue();
        expectState(task, "ACTION_REQUIRED");
        var entry = history(task, "OPERATION_DECLARED_LOST");
        assertThat(entry.path("actor").asString()).isEqualTo(operatorLogin());
        assertThat(entry.path("reason").asString()).isEqualTo("У них сменили базу");
        assertThat(entry.path("text").asString()).contains("Последнее известное состояние");

        receive(task, 1, "ACCEPTED");
        expectDelivery(task, "LOST");
        var asked = checks(task);
        workAfter(Duration.ofHours(1));
        assertThat(checks(task)).as("сами запросы прекращены").isEqualTo(asked);
    }

    /** Нажатие во время идущего запроса не теряется: после него уходит ещё один. */
    @Test
    void statusRequestedDuringTheCheckIsAskedAgain() {
        for (var lost : List.of(true, false)) {
            var task = forgotten(Answer.unknownOperation());
            clock.advance(CHECK);
            var running = claimCheckOf(task);
            if (lost) {
                declareLost(task).expect(200);
            }
            checkStatus(task).expect(200);

            worker.execute(running);
            work();

            assertThat(checks(task)).isEqualTo(3);
            expectDelivery(task, "CONFIRMED");
        }
    }

    /** Сообщение обогнало ответ на отправку: последним известным остаётся оно. */
    @Test
    void dismissalIgnoresOvertakenAnswers() {
        var task = newTask();
        answer(task, Answer.state(1, "ACCEPTED"), LATER, LATER, LATER, LATER);
        var claim = calls.claimSubmission().orElseThrow();
        assertThat(claim.taskId()).isEqualTo(task);
        receive(task, 2, "IN_PROGRESS");
        clock.advance(Duration.ofSeconds(1));
        worker.execute(claim);
        workAfter(Duration.ofMinutes(30));

        dismiss(task, "RESULT_OVERDUE", "Ждём").expect(200);

        var known = problem(task, "RESULT_OVERDUE").path("dismissal").path("known");
        assertThat(known.path("externalStatus").asString()).isEqualTo("IN_PROGRESS");
        assertThat(known.path("lastError").asString()).isNotBlank();
    }

    @Test
    void dismissalForgetsSubmissionErrorAfterAcceptance() {
        var task = newTask();
        answer(task, Answer.disconnect());
        work();
        receive(task, 2, "IN_PROGRESS");
        workAfter(Duration.ofMinutes(30));

        dismiss(task, "RESULT_OVERDUE", "Ждём").expect(200);

        var known = problem(task, "RESULT_OVERDUE").path("dismissal").path("known");
        assertThat(known.path("lastError").isNull()).isTrue();
    }

    /** D11, D16, D17: ответ на наш запрос оживляет, отсчёт до сигнала начинается заново. */
    @Test
    void requestedStatusFindsTheLostOperation() {
        var task = forgotten(Answer.state(1, "ACCEPTED"));
        declareLost(task).expect(200);
        workAfter(Duration.ofHours(2));
        expectDelivery(task, "LOST");

        checkStatus(task).expect(200);
        work();

        expectDelivery(task, "CONFIRMED");
        expectState(task, "IN_PROGRESS");
        assertThat(openProblems(task)).containsExactly("UNEXPECTED_MESSAGE");
        workAfter(Duration.ofMinutes(29));
        assertThat(openProblems(task)).containsExactly("UNEXPECTED_MESSAGE");
        workAfter(Duration.ofMinutes(1));
        assertThat(openProblems(task))
                .containsExactlyInAnyOrder("UNEXPECTED_MESSAGE", "RESULT_OVERDUE");
    }

    /** Снятие с контроля не мешает потом признать операцию потерянной. */
    @Test
    void dismissedLossCanStillBeDeclared() {
        var task = forgotten(Answer.unknownOperation());
        dismiss(task, "OPERATION_LOST", "Спросили их").expect(200);

        declareLost(task).expect(200);

        expectDelivery(task, "LOST");
        var dismissal = problem(task, "OPERATION_LOST").path("dismissal");
        assertThat(dismissal.path("reason").asString()).isEqualTo("Спросили их");
    }

    @Test
    void unknownTargetsAreNotFound() {
        var body = decision(1, "Нет такой");
        for (var id : List.of("999999999", "abc")) {
            var path = "/api/operator/problems/" + id;
            operator.post("dismissProblem", path + "/dismiss", body, Map.of())
                    .expect(404, "NOT_FOUND");
        }
        sendNow(operator, UUID.randomUUID(), 1).expect(404, "NOT_FOUND");
        checkStatus(UUID.randomUUID()).expect(404, "NOT_FOUND");
    }

    @Test
    void initiatorCannotAct() {
        var task = delayed();
        var id = problem(task, "DELIVERY_DELAYED").path("id").asLong();
        var body = decision(revision(task), "Хочу");

        sendNow(author, task, revision(task)).expect(403, "FORBIDDEN");
        for (var action :
                Map.of(
                                "dismissProblem", "dismiss",
                                "resolveConflict", "resolve",
                                "declareLost", "declare-lost")
                        .entrySet()) {
            var path = "/api/operator/problems/" + id + "/" + action.getValue();
            author.post(action.getKey(), path, body, Map.of()).expect(403, "FORBIDDEN");
        }
        assertThat(openProblems(task)).containsExactly("DELIVERY_DELAYED");
    }
}
