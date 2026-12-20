package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static secreate.emulator.EmulatorClient.CONTRACT;
import static secreate.emulator.EmulatorClient.DEADLINE;
import static secreate.emulator.EmulatorClient.JSON;
import static secreate.emulator.EmulatorClient.assertProblem;
import static secreate.emulator.EmulatorClient.content;
import static secreate.emulator.EmulatorClient.json;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** Каждый режим сбоя из contract.md, управление только через /control. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "secreate.emulator.message-retry-delay=50ms",
            "secreate.emulator.max-message-retry-delay=200ms"
        })
@Import(TestDatabase.class)
class ModesIT {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Queue<String> RECEIVED = new ConcurrentLinkedQueue<>();
    private static final HttpServer APP = startApp();

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired EmulatorSettings settings;
    @LocalServerPort int port;

    private EmulatorClient emulator;

    @DynamicPropertySource
    static void appUrl(DynamicPropertyRegistry registry) {
        registry.add(
                "secreate.emulator.app-url",
                () -> "http://127.0.0.1:" + APP.getAddress().getPort());
    }

    @AfterAll
    static void stopApp() {
        APP.stop(0);
    }

    @BeforeEach
    void setUp() {
        emulator = new EmulatorClient(port, settings.appToken());
        control("resetSettings", "POST", "/control/reset", null);
        control("forgetOperations", "POST", "/control/forget-operations", null);
        set("{\"executionDelayMs\": 0}");
        RECEIVED.clear();
    }

    @Test
    void changesOnlyPassedModesAndResetsThem() {
        set("{\"messageCopies\": 3, \"denyAccess\": true}");
        var changed = set("{\"dropMessages\": true}");

        assertThat(changed.path("messageCopies").intValue()).isEqualTo(3);
        assertThat(changed.path("denyAccess").booleanValue()).isTrue();
        assertThat(changed.path("dropMessages").booleanValue()).isTrue();
        var read = json(control("getSettings", "GET", "/control/settings", null));
        assertThat(read).isEqualTo(changed);

        var reset = json(control("resetSettings", "POST", "/control/reset", null));

        assertThat(reset.path("messageCopies").intValue()).isEqualTo(1);
        assertThat(reset.path("denyAccess").booleanValue()).isFalse();
        assertThat(reset.path("executionDelayMs").intValue()).isEqualTo(1000);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "[]",
                "{\"availability\": \"OFF\"}",
                "{\"denyAccess\": 1}",
                "{\"loseResponses\": -1}",
                "{\"executionDelayMs\": 1.5}",
                "{\"messageCopies\": 0}",
                "{\"messageCopies\": 11}",
                "{\"unknown\": true}",
                "{\"denyAccess\": true, \"messageCopies\": 0}"
            })
    void refusesWrongSettingsAndChangesNothing(String patch) {
        var response = control("changeSettings", "PATCH", "/control/settings", patch);

        assertProblem(response, 400, "MALFORMED_REQUEST");
        var read = json(control("getSettings", "GET", "/control/settings", null));
        assertThat(read.path("denyAccess").booleanValue()).isFalse();
    }

    @Test
    void unavailableSystemKeepsWorkingOnAcceptedOperations() {
        var id = UUID.randomUUID();
        set("{\"executionDelayMs\": 500}");
        submit(id);

        set("{\"availability\": \"UNAVAILABLE\"}");

        assertThat(submit(id).statusCode()).isEqualTo(503);
        assertThat(emulator.get(id).statusCode()).isEqualTo(503);
        assertThat(emulator.list("").statusCode()).isEqualTo(503);
        await().atMost(DEADLINE).until(() -> about(id).size() == 2);
        assertThat(emulator.executionsOf(id)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"availability\": \"HANGING\"}", "{\"denyAccess\": true}"})
    void finishesAcceptedOperationWhileRefusingCalls(String mode) {
        var id = UUID.randomUUID();
        set("{\"executionDelayMs\": 500}");
        submit(id);

        set(mode);

        await().atMost(DEADLINE).until(() -> about(id).size() == 2);
        assertThat(emulator.executionsOf(id)).isEqualTo(1);
    }

    @Test
    void hangingSystemGivesNoAnswerAndAcceptsNothing() {
        var id = UUID.randomUUID();
        set("{\"availability\": \"HANGING\"}");
        var request =
                HttpRequest.newBuilder(uri("/api/v1/operations/" + id))
                        .timeout(Duration.ofSeconds(1))
                        .header("Authorization", "Bearer " + settings.appToken())
                        .header("Attempt-Id", UUID.randomUUID().toString())
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(content("Насос")))
                        .build();

        assertThatThrownBy(() -> HTTP.send(request, HttpResponse.BodyHandlers.ofString()))
                .isInstanceOf(HttpTimeoutException.class);

        set("{\"availability\": \"AVAILABLE\"}");
        assertProblem(emulator.get(id), 404, "OPERATION_NOT_FOUND");
    }

    @Test
    void deniesAccessWithTheRightKey() {
        set("{\"denyAccess\": true}");

        assertProblem(submit(UUID.randomUUID()), 401, "UNAUTHORIZED");
        assertProblem(emulator.list(""), 401, "UNAUTHORIZED");
    }

    @Test
    void losesResponsesAfterExecution() {
        var id = UUID.randomUUID();
        set("{\"loseResponses\": 3, \"executionDelayMs\": 3600000}");

        for (var i = 0; i < 3; i++) {
            assertThatThrownBy(() -> submit(id)).hasCauseInstanceOf(IOException.class);
        }

        assertThat(submit(id).statusCode()).isEqualTo(200);
        assertThat(json(emulator.get(id)).path("status").stringValue()).isEqualTo("SUCCEEDED");
        assertThat(emulator.executionsOf(id)).isEqualTo(1);
    }

    @Test
    void garblesResponseButAcceptsOperation() {
        var id = UUID.randomUUID();
        set("{\"garbleResponses\": 1}");

        // Ответ намеренно не по контракту, поэтому без сверки.
        var garbled = send(submitRequest(id));

        assertThat(garbled.statusCode()).isEqualTo(202);
        assertThatThrownBy(() -> JSON.readTree(garbled.body())).isInstanceOf(Exception.class);
        assertThat(submit(id).statusCode()).isEqualTo(200);
        emulator.awaitStatus(id, "SUCCEEDED");
    }

    @Test
    void delaysExecution() {
        var id = UUID.randomUUID();
        set("{\"executionDelayMs\": 3600000}");
        submit(id);

        emulator.awaitStatus(id, "IN_PROGRESS");

        assertThat(emulator.executionsOf(id)).isZero();
    }

    @Test
    void delaysMessagesButAnswersStatusAtOnce() {
        var id = UUID.randomUUID();
        set("{\"messageDelayMs\": 3000}");
        submit(id);

        emulator.awaitStatus(id, "SUCCEEDED");

        assertThat(about(id)).isEmpty();
        await().atMost(DEADLINE).until(() -> about(id).size() == 2);
    }

    @Test
    void holdsMessagesWhileSendingIsOff() {
        var id = UUID.randomUUID();
        set("{\"dropMessages\": true}");
        submit(id);

        emulator.awaitStatus(id, "SUCCEEDED");
        staysSilentAbout(id);

        set("{\"dropMessages\": false}");

        await().atMost(DEADLINE).until(() -> about(id).size() == 2);
        assertThat(versions(id)).containsExactly(2L, 3L);
    }

    @Test
    void holdsMessagesQueuedBeforeSendingWasOff() {
        var id = UUID.randomUUID();
        set("{\"messageDelayMs\": 3000}");
        submit(id);
        emulator.awaitStatus(id, "SUCCEEDED");

        set("{\"dropMessages\": true}");
        // Молчим дольше задержки: иначе сообщениям просто не подошло бы время.
        await().during(Duration.ofSeconds(4)).atMost(DEADLINE).until(() -> about(id).isEmpty());

        set("{\"dropMessages\": false}");
        await().atMost(DEADLINE).until(() -> about(id).size() == 2);
    }

    /** Общей блокировки на приём нет: занятая строка режимов не задерживает чужие операции. */
    @Test
    void acceptsAndExecutesWithoutLockingSettings() {
        var id = UUID.randomUUID();

        transaction.executeWithoutResult(_ -> {
            jdbc.sql("SELECT id FROM settings FOR UPDATE").query(Boolean.class).single();

            assertThat(submit(id).statusCode()).isEqualTo(202);
            emulator.awaitStatus(id, "SUCCEEDED");
        });
    }

    /** Иначе операция с меньшим номером могла бы появиться после чтения и выпасть из страниц. */
    @Test
    void listWaitsForAcceptanceInProgress() throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var list =
                    transaction.execute(_ -> {
                        jdbc.sql("SELECT pg_advisory_xact_lock_shared(:key)")
                                .param("key", Operations.LISTING_LOCK)
                                .query((_, _) -> true)
                                .single();
                        var started = threads.submit(() -> emulator.list(""));
                        await().during(Duration.ofSeconds(1)).until(() -> !started.isDone());
                        return started;
                    });

            assertThat(list.get().statusCode()).isEqualTo(200);
        }
    }

    /** Вторая половина того же: приём берёт блокировку, которую ждёт список. */
    @Test
    void acceptanceWaitsForListing() throws Exception {
        var id = UUID.randomUUID();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var submission =
                    transaction.execute(_ -> {
                        jdbc.sql("SELECT pg_advisory_xact_lock(:key)")
                                .param("key", Operations.LISTING_LOCK)
                                .query((_, _) -> true)
                                .single();
                        var started = threads.submit(() -> submit(id));
                        await().during(Duration.ofSeconds(1)).until(() -> !started.isDone());
                        return started;
                    });

            assertThat(submission.get().statusCode()).isEqualTo(202);
        }
    }

    private void staysSilentAbout(UUID id) {
        await().during(Duration.ofSeconds(2)).until(() -> about(id).isEmpty());
    }

    @Test
    void sendsEveryMessageSeveralTimes() {
        var id = UUID.randomUUID();
        set("{\"messageCopies\": 3}");

        submit(id);

        await().atMost(DEADLINE).until(() -> about(id).size() == 6);
        assertThat(versions(id)).containsExactly(2L, 2L, 2L, 3L, 3L, 3L);
        assertThat(about(id).stream().distinct()).hasSize(2);
    }

    @Test
    void sendsProgressAfterResult() {
        set("{\"reverseMessages\": true, \"executionDelayMs\": 300}");

        var id = UUID.randomUUID();

        submit(id);

        await().atMost(DEADLINE).until(() -> about(id).size() == 2);
        assertThat(versions(id)).containsExactly(3L, 2L);
        about(id).forEach(m -> CONTRACT.assertRequest("receiveMessage", "application/json", m));
    }

    @Test
    void failsNextExecutions() {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        set("{\"failExecutions\": 1}");

        submit(first);
        emulator.awaitStatus(first, "FAILED");
        submit(second);
        emulator.awaitStatus(second, "SUCCEEDED");

        var journal = emulator.executions("?operationId=" + first);
        assertThat(journal.at("/items/0/outcome").stringValue()).isEqualTo("FAILED");
    }

    @Test
    void followsResultWithOppositeOne() {
        var id = UUID.randomUUID();
        set("{\"contradictResults\": 1}");

        submit(id);

        await().atMost(DEADLINE).until(() -> about(id).size() == 3);
        assertThat(versions(id)).containsExactly(2L, 3L, 4L);
        assertThat(about(id).stream().map(m -> JSON.readTree(m).path("status").stringValue()))
                .containsExactly("IN_PROGRESS", "SUCCEEDED", "FAILED");
        assertThat(json(emulator.get(id)).path("status").stringValue()).isEqualTo("FAILED");
        assertThat(emulator.executionsOf(id)).isEqualTo(1);
    }

    @Test
    void garblesNextMessages() {
        var id = UUID.randomUUID();
        set("{\"garbleMessages\": 1}");

        submit(id);

        await().atMost(DEADLINE)
                .until(() -> about(id).size() == 1 && RECEIVED.stream().anyMatch(ModesIT::broken));
        CONTRACT.assertRequest("receiveMessage", "application/json", about(id).getFirst());
    }

    @Test
    void executesEverySubmissionWithoutDeduplication() {
        var id = UUID.randomUUID();
        set("{\"deduplication\": false}");
        submit(id);
        emulator.awaitStatus(id, "SUCCEEDED");
        var before = emulator.get(id).body();

        assertThat(submit(id).statusCode()).isEqualTo(200);
        assertThat(submit(id).statusCode()).isEqualTo(200);

        assertThat(emulator.executionsOf(id)).isEqualTo(3);
        assertThat(emulator.get(id).body()).isEqualTo(before);
    }

    @Test
    void forgetsOperationsButKeepsJournal() {
        var done = UUID.randomUUID();
        var waiting = UUID.randomUUID();
        submit(done);
        emulator.awaitStatus(done, "SUCCEEDED");
        set("{\"executionDelayMs\": 3600000}");
        submit(waiting);

        control("forgetOperations", "POST", "/control/forget-operations", null);

        assertProblem(emulator.get(done), 404, "OPERATION_NOT_FOUND");
        assertProblem(emulator.get(waiting), 404, "OPERATION_NOT_FOUND");
        assertThat(emulator.executionsOf(done)).isEqualTo(1);
        assertThat(emulator.executionsOf(waiting)).isZero();

        set("{\"executionDelayMs\": 0}");
        assertThat(submit(done).statusCode()).isEqualTo(202);
        emulator.awaitStatus(done, "SUCCEEDED");
        assertThat(emulator.executionsOf(done)).isEqualTo(2);
    }

    @Test
    void servesControlPage() {
        var page = send(HttpRequest.newBuilder(uri("/")).build());

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("Эмулятор внешней системы", "control/settings");
    }

    private HttpResponse<String> submit(UUID id) {
        return emulator.submit(id, UUID.randomUUID(), content("Насос"));
    }

    private HttpRequest submitRequest(UUID id) {
        return HttpRequest.newBuilder(uri("/api/v1/operations/" + id))
                .header("Authorization", "Bearer " + settings.appToken())
                .header("Attempt-Id", UUID.randomUUID().toString())
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(content("Насос")))
                .build();
    }

    private tools.jackson.databind.JsonNode set(String patch) {
        var response = control("changeSettings", "PATCH", "/control/settings", patch);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private HttpResponse<String> control(
            String operation, String method, String path, String body) {
        var request =
                HttpRequest.newBuilder(uri(path))
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        var response = send(request.build());
        CONTRACT.assertResponse(operation, response);
        return response;
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static HttpResponse<String> send(HttpRequest request) {
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Только об операции этого теста: сообщения прошлых могут ещё лететь. */
    private static List<String> about(UUID id) {
        return RECEIVED.stream().filter(m -> m.contains(id.toString()) && !broken(m)).toList();
    }

    private static List<Long> versions(UUID id) {
        return about(id).stream().map(m -> JSON.readTree(m).path("version").longValue()).toList();
    }

    private static boolean broken(String message) {
        try {
            JSON.readTree(message);
            return false;
        } catch (tools.jackson.core.JacksonException e) {
            return true;
        }
    }

    private static HttpServer startApp() {
        try {
            var server =
                    HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext(
                    "/",
                    exchange -> {
                        try (exchange) {
                            var body = exchange.getRequestBody().readAllBytes();
                            RECEIVED.add(new String(body, StandardCharsets.UTF_8));
                            exchange.sendResponseHeaders(202, -1);
                        }
                    });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
