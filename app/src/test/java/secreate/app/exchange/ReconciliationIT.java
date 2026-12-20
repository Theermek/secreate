package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import secreate.app.ApiClient.Reply;
import secreate.app.exchange.ExternalStub.Answer;
import secreate.app.exchange.ExternalStub.Hold;
import secreate.app.time.AppTime;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * D12. Своё свойство даёт свою БД: сверка касается всех заданий, чужие здесь помешали бы. Один
 * одновременный вызов заодно показывает, что сверка возвращает занятое место.
 */
@TestPropertySource(properties = "secreate.exchange.max-concurrent-calls=1")
class ReconciliationIT extends ExchangeTest {

    private static final String PATH = "/api/operator/reconciliations";

    @Autowired Reconciler reconciler;
    @Autowired Reconciliations reconciliations;
    @Autowired Comparison comparison;
    @Autowired CallSlots slots;
    @Autowired JsonMapper json;
    @Autowired AppTime time;

    private Reply start() {
        return operator.postRaw("startReconciliation", PATH, "", Map.of());
    }

    private JsonNode details(long id) {
        return operator.get("getReconciliation", PATH + "/" + id + "?size=100").expect(200).body();
    }

    private JsonNode await(Reply started) throws InterruptedException {
        return await(started.expect(202).body().path("id").asLong());
    }

    private JsonNode await(long id) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            var details = details(id);
            if (!details.path("run").path("status").asString().equals("RUNNING")) {
                return details;
            }
            assertThat(System.nanoTime()).as("Не дождались за 30 секунд").isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    private JsonNode reconcile(Answer... pages) throws InterruptedException {
        EXTERNAL.listing(pages);
        return await(start());
    }

    private static void expectStatus(JsonNode details, String status) {
        assertThat(details.path("run").path("status").asString())
                .as(details.toString())
                .isEqualTo(status);
    }

    /** Виды находок об одном задании. */
    private List<String> findings(JsonNode details, UUID task) {
        return details.path("items")
                .valueStream()
                .filter(item ->
                        item.path("operationId").asString().equals(operation(task).toString()))
                .map(item -> item.path("type").asString())
                .toList();
    }

    private String state(UUID task, long version, String status) {
        return ExternalStub.stateBody(operation(task), version, status);
    }

    private UUID accepted() {
        var task = newTask();
        work();
        return task;
    }

    private UUID finished(String status) {
        var task = accepted();
        receive(task, 3, status);
        return task;
    }

    @Test
    void everyKindOfFindingIsReported() throws Exception {
        var same = finished("SUCCEEDED");
        var behind = accepted();
        var different = finished("FAILED");
        var missing = accepted();
        answer(missing, Answer.unknownOperation());
        var waiting = newTask();
        var unknown = UUID.randomUUID();
        clock.advance(Duration.ofSeconds(1));

        var result =
                reconcile(
                        ExternalStub.page(
                                7L,
                                state(same, 3, "SUCCEEDED"),
                                state(behind, 3, "SUCCEEDED"),
                                state(different, 4, "SUCCEEDED")),
                        ExternalStub.page(null, ExternalStub.stateBody(unknown, 2, "IN_PROGRESS")));

        expectStatus(result, "COMPLETED");
        assertThat(EXTERNAL.listQueries())
                .containsExactly("after=0&limit=500", "after=7&limit=500");
        assertThat(findings(result, same)).isEmpty();
        assertThat(findings(result, behind)).containsExactly("UPDATED");
        assertThat(findings(result, different)).containsExactly("CONFLICT");
        assertThat(findings(result, missing)).containsExactly("MISSING_EXTERNALLY");
        assertThat(findings(result, waiting)).as("обычное ожидание").isEmpty();
        var foreign =
                result.path("items")
                        .valueStream()
                        .filter(item ->
                                item.path("operationId").asString().equals(unknown.toString()))
                        .findFirst()
                        .orElseThrow();
        assertThat(foreign.path("type").asString()).isEqualTo("UNKNOWN_TO_US");
        assertThat(foreign.path("task").isNull()).isTrue();
        var counts = result.path("run").path("counts");
        assertThat(counts.path("updated").asLong()).isEqualTo(1);
        assertThat(counts.path("conflict").asLong()).isEqualTo(1);
        assertThat(counts.path("missingExternally").asLong()).isEqualTo(1);
        assertThat(counts.path("unknownToUs").asLong()).isEqualTo(1);
        assertThat(result.path("total").asLong()).isEqualTo(4);
        assertThat(result.path("run").path("compared").asLong()).isGreaterThanOrEqualTo(4);

        expectState(behind, "DONE");
        assertThat(openProblems(different)).containsExactly("RESULT_CONFLICT");
        expectState(different, "FAILED");
        assertThat(exchange(different).path("differences")).hasSize(1);
        assertThat(openProblems(missing)).containsExactly("OPERATION_LOST");
        work();
        expectDelivery(waiting, "CONFIRMED");
    }

    /** Повторная сверка не открывает рассмотренное и не засоряет историю. */
    @Test
    void repeatedReconciliationAddsNothingToHistory() throws Exception {
        var task = finished("SUCCEEDED");
        var page = ExternalStub.page(null, state(task, 3, "SUCCEEDED"));
        reconcile(page);
        var before = exchange(task).path("history").size();

        var result = reconcile(page);

        assertThat(findings(result, task)).isEmpty();
        assertThat(exchange(task).path("history")).hasSize(before);
        assertThat(exchange(task).path("external").path("outcome").asString()).isEqualTo("FOUND");
    }

    /** Результат и признанная потерянной операция: только запись в сверке. */
    @Test
    void missingOperationWithoutExpectedResultIsOnlyRecorded() throws Exception {
        var done = finished("SUCCEEDED");
        var lost = accepted();
        jdbc.sql("UPDATE exchange SET delivery = 'LOST', next_check_at = NULL WHERE task_id = ?")
                .param(lost)
                .update();
        answer(done, Answer.unknownOperation());
        answer(lost, Answer.unknownOperation());

        var result = reconcile(ExternalStub.page(null));

        expectStatus(result, "COMPLETED");
        for (var task : List.of(done, lost)) {
            assertThat(findings(result, task)).containsExactly("MISSING_EXTERNALLY");
            assertThat(openProblems(task)).isEmpty();
        }
        expectState(done, "DONE");
        expectDelivery(lost, "LOST");
        // Следующие тесты не должны снова искать эту операцию.
        receive(lost, 5, "SUCCEEDED");
    }

    /** Пока читался список, операцию приняли: отдельный запрос это выясняет. */
    @Test
    void operationAbsentFromTheListIsAskedSeparately() throws Exception {
        var task = accepted();
        answer(task, Answer.state(4, "SUCCEEDED"));

        var result = reconcile(ExternalStub.page(null));

        assertThat(findings(result, task)).containsExactly("UPDATED");
        expectState(task, "DONE");
    }

    /** Список доказывает, что операция известна, даже если состояние в нём прежнее. */
    @Test
    void listedOperationIsNoLongerLost() throws Exception {
        var task = accepted();
        answer(task, Answer.unknownOperation());
        workAfter(Duration.ofMinutes(5));
        assertThat(openProblems(task)).containsExactly("OPERATION_LOST");

        var result = reconcile(ExternalStub.page(null, state(task, 1, "ACCEPTED")));

        assertThat(findings(result, task)).containsExactly("UPDATED");
        assertThat(openProblems(task)).isEmpty();
        receive(task, 3, "SUCCEEDED");
    }

    /** Список подтверждает приём задания, ответ на отправку которого потерян. */
    @Test
    void listedOperationConfirmsDelivery() throws Exception {
        var task = newTask();
        answer(task, Answer.disconnect());
        work();
        expectDelivery(task, "QUEUED");

        var result = reconcile(ExternalStub.page(null, state(task, 3, "SUCCEEDED")));

        assertThat(findings(result, task)).containsExactly("UPDATED");
        expectState(task, "DONE");
        workAfter(Duration.ofMinutes(5));
        assertThat(submissions(task)).isEqualTo(1);
    }

    @Test
    void tasksCreatedAfterTheStartDoNotTakePart() throws Exception {
        var hold = new Hold();
        EXTERNAL.listing(Answer.held(hold, ExternalStub.page(1L)));
        var started = start();
        hold.awaitRequest();
        clock.advance(Duration.ofSeconds(1));
        var absent = accepted();
        var listed = accepted();
        EXTERNAL.listing(ExternalStub.page(null, state(listed, 3, "SUCCEEDED")));
        hold.release();

        var result = await(started);

        assertThat(findings(result, absent)).isEmpty();
        assertThat(checks(absent)).isZero();
        assertThat(findings(result, listed)).isEmpty();
        expectState(listed, "IN_PROGRESS");
        receive(absent, 3, "SUCCEEDED");
        receive(listed, 3, "SUCCEEDED");
    }

    /** Пока сверка ждала ответа 404, пришло сообщение: операция не потеряна. */
    @Test
    void messageDuringTheQuestionOutweighsNotFound() throws Exception {
        var task = accepted();
        var hold = new Hold();
        answer(task, Answer.held(hold, Answer.unknownOperation()));
        EXTERNAL.listing(ExternalStub.page(null));
        var started = start();
        hold.awaitRequest();
        clock.advance(Duration.ofSeconds(1));
        receive(task, 2, "IN_PROGRESS");
        hold.release();

        var result = await(started);

        expectStatus(result, "COMPLETED");
        assertThat(findings(result, task)).isEmpty();
        assertThat(openProblems(task)).isEmpty();
        assertThat(exchange(task).path("differences")).isEmpty();
        receive(task, 3, "SUCCEEDED");
    }

    /** Список прочитан раньше, чем запрос статуса узнал более новое: оно и остаётся. */
    @Test
    void staleListDoesNotReplaceNewerAnswers() throws Exception {
        var forgotten = accepted();
        var advanced = accepted();
        answer(forgotten, Answer.unknownOperation());
        answer(advanced, Answer.state(2, "IN_PROGRESS"));
        var hold = new Hold();
        EXTERNAL.listing(
                Answer.held(
                        hold,
                        ExternalStub.page(
                                null,
                                state(forgotten, 1, "ACCEPTED"),
                                state(advanced, 1, "ACCEPTED"))));
        var started = start();
        hold.awaitRequest();
        workAfter(Duration.ofMinutes(5));
        assertThat(openProblems(forgotten)).containsExactly("OPERATION_LOST");
        hold.release();

        var result = await(started);

        expectStatus(result, "COMPLETED");
        assertThat(findings(result, forgotten)).isEmpty();
        assertThat(openProblems(forgotten)).containsExactly("OPERATION_LOST");
        assertThat(findings(result, advanced)).isEmpty();
        var external = exchange(advanced).path("external");
        assertThat(external.path("version").asLong()).isEqualTo(2);
        receive(forgotten, 3, "SUCCEEDED");
        receive(advanced, 3, "SUCCEEDED");
    }

    /** Операцию забыли после чтения списка, но результат в нём новый для нас: терять его нельзя. */
    @Test
    void resultFromTheListIsKeptEvenIfTheOperationIsForgotten() throws Exception {
        var task = accepted();
        answer(task, Answer.unknownOperation());
        var hold = new Hold();
        EXTERNAL.listing(Answer.held(hold, ExternalStub.page(null, state(task, 3, "SUCCEEDED"))));
        var started = start();
        hold.awaitRequest();
        workAfter(Duration.ofMinutes(5));
        assertThat(openProblems(task)).containsExactly("OPERATION_LOST");
        hold.release();

        var result = await(started);

        assertThat(findings(result, task)).containsExactly("UPDATED");
        expectState(task, "DONE");
        assertThat(openProblems(task)).isEmpty();
        assertThat(exchange(task).path("external").path("outcome").asString())
                .as("последним остаётся более поздний ответ")
                .isEqualTo("NOT_FOUND");
    }

    /** Одновременно идёт одна сверка. */
    @Test
    void secondReconciliationIsRefused() throws Exception {
        var hold = new Hold();
        EXTERNAL.listing(Answer.held(hold, ExternalStub.page(null)));
        var first = start();
        hold.awaitRequest();

        start().expect(409, "RECONCILIATION_RUNNING");

        hold.release();
        expectStatus(await(first), "COMPLETED");
        expectStatus(reconcile(ExternalStub.page(null)), "COMPLETED");
    }

    /** Уже применённые обновления остаются, причина видна оператору. */
    @Test
    void unavailableSystemFailsTheRunButKeepsUpdates() throws Exception {
        var task = accepted();

        var result =
                reconcile(
                        ExternalStub.page(5L, state(task, 3, "SUCCEEDED")),
                        Answer.retryLater(503, 1));

        expectStatus(result, "FAILED");
        assertThat(result.path("run").path("error").asString()).contains("503");
        assertThat(findings(result, task)).containsExactly("UPDATED");
        expectState(task, "DONE");
    }

    /** Непонятный список не выдаётся за полный. */
    @Test
    void unreadableListFailsTheRun() throws Exception {
        var task = accepted();
        for (var body :
                List.of(
                        "<html>",
                        "{\"items\": []}",
                        "{\"items\": [{}], \"next\": null}",
                        "{\"items\": [], \"next\": 0}")) {
            expectStatus(reconcile(Answer.raw(200, body)), "FAILED");
        }
        assertThat(openProblems(task)).isEmpty();
        receive(task, 3, "SUCCEEDED");
    }

    /** Любой сбой, даже ошибка JVM, не мешает начать следующую сверку без перезапуска. */
    @Test
    void nextRunStartsAfterAnyFailure() throws Exception {
        var failures =
                new ArrayDeque<Throwable>(
                        List.of(
                                new IllegalStateException("Сбой"),
                                new OutOfMemoryError("Имитация"),
                                new AssertionError("Сбой")));
        var failing =
                new ExternalSystem(settings, json) {
                    @Override
                    ExternalAnswer list(long after) {
                        switch (failures.poll()) {
                            case RuntimeException e -> throw e;
                            case Error e -> throw e;
                            case null, default -> {
                                return super.list(after);
                            }
                        }
                    }
                };
        var same = new Reconciler(reconciliations, comparison, failing, slots, json, time);
        EXTERNAL.listing(ExternalStub.page(null));

        while (!failures.isEmpty()) {
            var failed = await(same.start("operator1").id());
            expectStatus(failed, "FAILED");
            assertThat(failed.path("run").path("error").asString()).contains("Внутренняя ошибка");
        }

        expectStatus(await(same.start("operator1").id()), "COMPLETED");
        same.stop();
        failing.close();
    }

    /** Прерванная перезапуском сверка закрывается при запуске, затем можно начать новую. */
    @Test
    void interruptedRunIsClosedOnStartup() throws Exception {
        var id =
                jdbc.sql(
                                """
                                INSERT INTO reconciliation (started_by, started_at)
                                VALUES ('operator1', now()) RETURNING id
                                """)
                        .query(Long.class)
                        .single();

        reconciler.afterSingletonsInstantiated();

        expectStatus(details(id), "FAILED");
        expectStatus(reconcile(ExternalStub.page(null)), "COMPLETED");
        var latest = operator.get("listReconciliations", PATH).expect(200).body();
        assertThat(latest.size()).isBetween(2, 20);
        assertThat(latest.get(0).path("id").asLong()).isGreaterThan(id);
    }

    @Test
    void wrongRequestsAreRefused() {
        operator.get("getReconciliation", PATH + "/999999999").expect(404, "NOT_FOUND");
        var id =
                jdbc.sql(
                                """
                                INSERT INTO reconciliation (started_by, started_at, status, finished_at)
                                VALUES ('operator1', now(), 'COMPLETED', now()) RETURNING id
                                """)
                        .query(Long.class)
                        .single();
        operator.get("getReconciliation", PATH + "/" + id + "?page=").expect(400, "VALIDATION");
        author.postRaw("startReconciliation", PATH, "", Map.of()).expect(403, "FORBIDDEN");
        author.get("listReconciliations", PATH).expect(403, "FORBIDDEN");
    }
}
