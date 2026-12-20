package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static secreate.emulator.EmulatorClient.DEADLINE;
import static secreate.emulator.EmulatorClient.assertProblem;
import static secreate.emulator.EmulatorClient.content;
import static secreate.emulator.EmulatorClient.json;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** D13 и C02: каждый ответ и каждое сообщение сверяются с external.openapi.yaml. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "secreate.emulator.message-retry-delay=50ms",
            "secreate.emulator.max-message-retry-delay=200ms"
        })
@Import(TestDatabase.class)
class OperationsIT {

    private static final AppStub APP = new AppStub();

    @Autowired JdbcClient jdbc;
    @Autowired EmulatorSettings settings;
    @LocalServerPort int port;

    private EmulatorClient emulator;

    @DynamicPropertySource
    static void appUrl(DynamicPropertyRegistry registry) {
        registry.add("secreate.emulator.app-url", APP::url);
    }

    @AfterAll
    static void stopApp() {
        APP.close();
    }

    @BeforeEach
    void setUp() {
        emulator = new EmulatorClient(port, settings.appToken());
        executionDelay(0);
    }

    // Приём

    @Test
    void executesOnceWhenTwoAttemptsComeTogether() throws Exception {
        for (var round = 0; round < 20; round++) {
            var id = UUID.randomUUID();
            var first = UUID.randomUUID();
            var second = UUID.randomUUID();

            var responses =
                    together(
                            () -> emulator.submit(id, first, content("Насос")),
                            () -> emulator.submit(id, second, content("Насос")));

            assertThat(responses)
                    .extracting(HttpResponse::statusCode)
                    .containsExactlyInAnyOrder(202, 200);
            emulator.awaitStatus(id, "SUCCEEDED");
            var journal = emulator.executions("?operationId=" + id);
            assertThat(journal.path("total").longValue()).isEqualTo(1);
            var accepted = responses.getFirst().statusCode() == 202 ? first : second;
            assertThat(journal.at("/items/0/attemptId").stringValue())
                    .isEqualTo(accepted.toString());
        }
    }

    @Test
    void acceptsOneOfTwoDifferentContentsThatComeTogether() throws Exception {
        for (var round = 0; round < 20; round++) {
            var id = UUID.randomUUID();

            var responses =
                    together(
                            () -> emulator.submit(id, UUID.randomUUID(), content("Насос")),
                            () -> emulator.submit(id, UUID.randomUUID(), content("Котёл")));

            assertThat(responses)
                    .extracting(HttpResponse::statusCode)
                    .containsExactlyInAnyOrder(202, 409);
            emulator.awaitStatus(id, "SUCCEEDED");
            assertThat(emulator.executionsOf(id)).isEqualTo(1);
        }
    }

    @Test
    void answersRepeatWithCurrentStateAndDoesNotExecuteAgain() {
        var id = UUID.randomUUID();
        var accepted = emulator.submit(id, UUID.randomUUID(), content("Насос"));
        assertThat(accepted.statusCode()).isEqualTo(202);
        assertThat(json(accepted).path("status").stringValue()).isEqualTo("ACCEPTED");
        assertThat(json(accepted).path("version").longValue()).isEqualTo(1);
        emulator.awaitStatus(id, "SUCCEEDED");

        var repeated = emulator.submit(id, UUID.randomUUID(), content("Насос"));

        assertThat(repeated.statusCode()).isEqualTo(200);
        assertThat(repeated.body()).isEqualTo(emulator.get(id).body());
        assertThat(json(repeated).path("status").stringValue()).isEqualTo("SUCCEEDED");
        assertThat(emulator.executionsOf(id)).isEqualTo(1);
    }

    @Test
    void comparesEveryFieldOfContent() {
        var id = UUID.randomUUID();
        var original = body("REPAIR", "Насос", "Течёт", "\"2027-01-10\"");
        assertThat(emulator.submit(id, UUID.randomUUID(), original).statusCode()).isEqualTo(202);

        for (var other :
                List.of(
                        body("DELIVERY", "Насос", "Течёт", "\"2027-01-10\""),
                        body("REPAIR", "Котёл", "Течёт", "\"2027-01-10\""),
                        body("REPAIR", "Насос", "Шумит", "\"2027-01-10\""),
                        body("REPAIR", "Насос", "Течёт", "\"2027-01-11\""),
                        body("REPAIR", "Насос", "Течёт", "null"),
                        // Известная операция проверяется раньше правила о сроке доставки.
                        body("DELIVERY", "Насос", "Течёт", "null"))) {
            assertProblem(emulator.submit(id, UUID.randomUUID(), other), 409, "CONTENT_MISMATCH");
        }
        assertThat(emulator.submit(id, UUID.randomUUID(), original).statusCode()).isEqualTo(200);
    }

    @Test
    void treatsMissingDueDateAsNull() {
        var id = UUID.randomUUID();
        var without = "{\"kind\": \"REPAIR\", \"subject\": \"Насос\", \"description\": \"Течёт\"}";

        assertThat(emulator.submit(id, UUID.randomUUID(), without).statusCode()).isEqualTo(202);

        var withNull = body("REPAIR", "Насос", "Течёт", "null");
        assertThat(emulator.submit(id, UUID.randomUUID(), withNull).statusCode()).isEqualTo(200);
    }

    @Test
    void rejectedContentLeavesNoTrace() {
        var id = UUID.randomUUID();

        var rejected =
                emulator.submit(id, UUID.randomUUID(), body("DELIVERY", "Стол", "В офис", "null"));

        assertProblem(rejected, 422, "DUE_DATE_REQUIRED");
        assertProblem(emulator.get(id), 404, "OPERATION_NOT_FOUND");
        assertThat(emulator.executionsOf(id)).isZero();

        var fixed = body("DELIVERY", "Стол", "В офис", "\"2027-01-10\"");
        assertThat(emulator.submit(id, UUID.randomUUID(), fixed).statusCode()).isEqualTo(202);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "{",
                "[]",
                "null",
                "{\"subject\": \"Насос\", \"description\": \"Течёт\"}",
                "{\"kind\": \"OTHER\", \"subject\": \"Насос\", \"description\": \"Течёт\"}",
                "{\"kind\": \"REPAIR\", \"subject\": 5, \"description\": \"Течёт\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"\", \"description\": \"Течёт\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"Насос\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"a\\u0000b\", \"description\": \"Течёт\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"\\ud83d\", \"description\": \"Течёт\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"a\", \"description\": \"b\","
                        + " \"dueDate\": \"2027-02-30\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"a\", \"description\": \"b\","
                        + " \"dueDate\": \"10.01.2027\"}",
                "{\"kind\": \"REPAIR\", \"subject\": \"a\", \"description\": \"b\", \"dueDate\": 5}"
            })
    void refusesMalformedBody(String body) {
        var id = UUID.randomUUID();

        assertProblem(emulator.submit(id, UUID.randomUUID(), body), 400, "MALFORMED_REQUEST");
        assertProblem(emulator.get(id), 404, "OPERATION_NOT_FOUND");
    }

    @Test
    void refusesMalformedIdsAndContentType() {
        var id = UUID.randomUUID().toString();
        var json = "application/json";

        for (var response :
                List.of(
                        emulator.submitRaw(id, null, json, content("Насос")),
                        emulator.submitRaw(id, "1", json, content("Насос")),
                        // UUID.fromString принял бы такую запись.
                        emulator.submitRaw(id, "1-1-1-1-1", json, content("Насос")),
                        emulator.submitRaw("1-1-1-1-1", id, json, content("Насос")),
                        emulator.submitRaw(id, id, "text/plain", content("Насос")),
                        emulator.submitRaw(id, id, null, content("Насос")))) {
            assertProblem(response, 400, "MALFORMED_REQUEST");
        }
    }

    @Test
    void countsLengthInCharactersNotInUtf16Units() {
        var longest = body("REPAIR", "🔧".repeat(200), "я".repeat(4000), "null");
        var tooLongSubject = body("REPAIR", "я".repeat(201), "Течёт", "null");
        var tooLongText = body("REPAIR", "Насос", "я".repeat(4001), "null");

        assertThat(emulator.submit(UUID.randomUUID(), UUID.randomUUID(), longest).statusCode())
                .isEqualTo(202);
        assertProblem(
                emulator.submit(UUID.randomUUID(), UUID.randomUUID(), tooLongSubject),
                400,
                "MALFORMED_REQUEST");
        assertProblem(
                emulator.submit(UUID.randomUUID(), UUID.randomUUID(), tooLongText),
                400,
                "MALFORMED_REQUEST");
    }

    // Доступ

    @Test
    void refusesWrongKeyAndStoresNothing() {
        var id = UUID.randomUUID();

        for (var token : new String[] {null, "wrong", settings.externalToken()}) {
            var stranger = new EmulatorClient(port, token);
            assertProblem(
                    stranger.submit(id, UUID.randomUUID(), content("Насос")), 401, "UNAUTHORIZED");
            assertProblem(stranger.get(id), 401, "UNAUTHORIZED");
            assertProblem(stranger.list(""), 401, "UNAUTHORIZED");
            assertThat(stranger.executionsOf(id)).isZero();
        }
        assertProblem(emulator.get(id), 404, "OPERATION_NOT_FOUND");
    }

    // Исполнение и журнал

    @Test
    void waitsForExecutionDelay() {
        executionDelay(3_600_000);
        var id = UUID.randomUUID();
        emulator.submit(id, UUID.randomUUID(), content("Насос"));

        emulator.awaitStatus(id, "IN_PROGRESS");

        assertThat(json(emulator.get(id)).path("version").longValue()).isEqualTo(2);
        assertThat(emulator.executionsOf(id)).isZero();
    }

    /** Журнал обязан уметь показать повторное исполнение, иначе D13 ничего не доказывает. */
    @Test
    void journalShowsRepeatedExecutions() {
        var id = UUID.randomUUID();
        for (var i = 0; i < 2; i++) {
            jdbc.sql(
                            """
                            INSERT INTO execution (operation_id, attempt_id, outcome, executed_at)
                            VALUES (:operationId, :attemptId, 'SUCCEEDED', now())
                            """)
                    .param("operationId", id)
                    .param("attemptId", UUID.randomUUID())
                    .update();
        }

        var journal = emulator.executions("?operationId=" + id + "&limit=1");

        assertThat(journal.path("total").longValue()).isEqualTo(2);
        assertThat(journal.path("items").size()).isEqualTo(1);
        var all = emulator.executions("?operationId=" + id);
        assertThat(all.path("items").size()).isEqualTo(2);
        // Новые сверху.
        assertThat(all.at("/items/0/executionId").longValue())
                .isGreaterThan(all.at("/items/1/executionId").longValue());
        assertThat(emulator.executions("").path("total").longValue()).isGreaterThanOrEqualTo(2);
    }

    // Сообщения

    @Test
    void reportsProgressAndResult() {
        var id = UUID.randomUUID();
        emulator.submit(id, UUID.randomUUID(), content("Насос"));

        awaitDelivered(id);

        var messages = APP.about(id);
        assertThat(messages).extracting(AppStub.Delivery::version).containsExactly(2L, 3L);
        for (var message : messages) {
            EmulatorClient.CONTRACT.assertRequest(
                    "receiveMessage", message.contentType(), message.body());
            assertThat(message.method()).isEqualTo("POST");
            assertThat(message.path()).isEqualTo("/exchange/v1/messages");
            assertThat(message.authorization()).isEqualTo("Bearer " + settings.externalToken());
        }
        assertThat(messages).extracting(AppStub.Delivery::messageId).doesNotHaveDuplicates();
        var result = messages.stream().filter(m -> m.version() == 3).findFirst().orElseThrow();
        var state = json(emulator.get(id));
        for (var field : List.of("operationId", "version", "status", "occurredAt", "details")) {
            assertThat(result.json().path(field)).as(field).isEqualTo(state.path(field));
        }
    }

    @Test
    void repeatsMessageUntilItIsAccepted() {
        executionDelay(3_600_000);
        var id = UUID.randomUUID();
        // 200 — тоже не подтверждение: контракт требует 202.
        APP.answer(id, 503, 401, AppStub.DISCONNECT, 200);
        emulator.submit(id, UUID.randomUUID(), content("Насос"));

        awaitDelivered(id);

        var messages = APP.about(id);
        assertThat(messages).hasSize(5);
        assertThat(messages)
                .extracting(AppStub.Delivery::body)
                .containsOnly(messages.getFirst().body());
    }

    @Test
    void holdsResultUntilProgressIsAccepted() {
        var id = UUID.randomUUID();
        APP.answer(id, 503, 503, 503);

        emulator.submit(id, UUID.randomUUID(), content("Насос"));

        awaitDelivered(id);
        assertThat(APP.about(id))
                .extracting(AppStub.Delivery::version)
                .containsExactly(2L, 2L, 2L, 2L, 3L);
    }

    @Test
    void givesUpOnResponseWhoseBodyNeverComes() {
        executionDelay(3_600_000);
        var id = UUID.randomUUID();
        APP.answer(id, AppStub.STALL_BODY);

        emulator.submit(id, UUID.randomUUID(), content("Насос"));

        await().atMost(Duration.ofSeconds(30)).until(() -> APP.about(id).size() == 2);
        awaitDelivered(id);
        // Первая отправка завершилась неудачей, а не осталась висеть до конца захвата.
        assertThat(
                        jdbc.sql("SELECT failures FROM outgoing_message WHERE operation_id = :id")
                                .param("id", id)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    // Список для сверки

    @Test
    void listsOperationsInOrderOfAcceptanceWithoutGaps() {
        var before = lastPosition();
        var accepted = new ArrayList<String>();
        for (var i = 0; i < 5; i++) {
            var id = UUID.randomUUID();
            emulator.submit(id, UUID.randomUUID(), content("Насос " + i));
            accepted.add(id.toString());
        }

        var listed = new ArrayList<String>();
        var sizes = new ArrayList<Integer>();
        Long after = before;
        while (after != null) {
            var page = json(emulator.list("?after=" + after + "&limit=2"));
            page.path("items").forEach(i -> listed.add(i.path("operationId").stringValue()));
            sizes.add(page.path("items").size());
            after = page.path("next").isNull() ? null : page.path("next").longValue();
        }

        assertThat(listed).isEqualTo(accepted);
        assertThat(sizes).containsExactly(2, 2, 1);
        // Ровно заполненная последняя страница не обещает следующей.
        var full = json(emulator.list("?after=" + before + "&limit=5"));
        assertThat(full.path("items").size()).isEqualTo(5);
        assertThat(full.path("next").isNull()).isTrue();
        var empty = json(emulator.list("?after=" + Long.MAX_VALUE));
        assertThat(empty.path("items").size()).isZero();
    }

    @ParameterizedTest
    @CsvSource({
        "getOperation, /api/v1/operations/1",
        "listOperations, /api/v1/operations?after=-1",
        "listOperations, /api/v1/operations?after=x",
        "listOperations, /api/v1/operations?limit=0",
        "listOperations, /api/v1/operations?limit=501",
        "listExecutions, /control/executions?operationId=1",
        "listExecutions, /control/executions?limit=0",
        "listExecutions, /control/executions?limit=x"
    })
    void refusesMalformedParameters(String operation, String path) {
        assertProblem(emulator.call(operation, path), 400, "MALFORMED_REQUEST");
    }

    private void executionDelay(long millis) {
        jdbc.sql("UPDATE settings SET execution_delay_ms = :delay").param("delay", millis).update();
    }

    private long lastPosition() {
        return jdbc.sql("SELECT coalesce(max(position), 0) FROM operation")
                .query(Long.class)
                .single();
    }

    /** Ждёт, пока доставлено всё, что операция уже должна была сообщить. */
    private void awaitDelivered(UUID id) {
        var delayed =
                jdbc.sql("SELECT execution_delay_ms > 0 FROM settings")
                        .query(Boolean.class)
                        .single();
        await().atMost(DEADLINE)
                .until(
                        () ->
                                jdbc.sql(
                                                """
                                                SELECT count(*) FROM outgoing_message
                                                WHERE operation_id = :id
                                                  AND delivered_at IS NOT NULL
                                                """)
                                        .param("id", id)
                                        .query(Long.class)
                                        .single(),
                        count -> count == (delayed ? 1 : 2));
    }

    private static List<HttpResponse<String>> together(
            Callable<HttpResponse<String>> first, Callable<HttpResponse<String>> second)
            throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<HttpResponse<String>>();
            var started =
                    List.of(first, second).stream()
                            .map(call ->
                                    threads.submit(() -> {
                                        barrier.await();
                                        return call.call();
                                    }))
                            .toList();
            for (var future : started) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static String body(String kind, String subject, String description, String dueDate) {
        return "{\"kind\": \"%s\", \"subject\": \"%s\", \"description\": \"%s\", \"dueDate\": %s}"
                .formatted(kind, subject, description, dueDate);
    }
}
