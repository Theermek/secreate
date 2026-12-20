package secreate.app.exchange;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Внешняя система, которая отвечает, как велено тестом. Обычный ответ — «принято», версия 1. */
final class ExternalStub implements AutoCloseable {

    private final HttpServer server;
    private final Queue<Call> calls = new ConcurrentLinkedQueue<>();
    private final Map<UUID, Queue<Answer>> planned = new ConcurrentHashMap<>();
    private volatile Answer usual = Answer.state(1, "ACCEPTED");
    private final Queue<Answer> pages = new ConcurrentLinkedQueue<>();
    private final Queue<String> listQueries = new ConcurrentLinkedQueue<>();

    record Call(
            String method,
            UUID operationId,
            String authorization,
            String attemptId,
            String contentType,
            String body) {}

    interface Answer {

        void send(HttpExchange exchange, UUID operationId) throws IOException;

        static Answer state(long version, String status) {
            return (exchange, operationId) ->
                    reply(
                            exchange,
                            200,
                            "application/json",
                            stateBody(operationId, version, status));
        }

        static Answer problem(int status, String code, String detail) {
            return raw(
                    status,
                    """
                    {"status": %d, "code": "%s", "detail": "%s"}\
                    """
                            .formatted(status, code, detail));
        }

        static Answer unknownOperation() {
            return problem(404, "OPERATION_NOT_FOUND", "Операция неизвестна");
        }

        static Answer raw(int status, String body) {
            return (exchange, _) -> reply(exchange, status, "application/problem+json", body);
        }

        static Answer retryLater(int status, int seconds) {
            return (exchange, _) -> {
                exchange.getResponseHeaders().set("Retry-After", String.valueOf(seconds));
                exchange.sendResponseHeaders(status, -1);
            };
        }

        /** Соединение разорвано без ответа. */
        static Answer disconnect() {
            return (_, _) -> {};
        }

        /** Запрос дошёл, ответ ждёт, пока его не отпустят. */
        static Answer held(Hold hold, Answer answer) {
            return (exchange, operationId) -> {
                hold.reached.countDown();
                await(hold.released);
                answer.send(exchange, operationId);
            };
        }
    }

    static final class Hold {

        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void awaitRequest() {
            await(reached);
        }

        void release() {
            released.countDown();
        }
    }

    ExternalStub() {
        try {
            server =
                    HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/api/v1/operations/", this::receive);
        server.createContext("/api/v1/operations", this::list);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Ответы на ближайшие вызовы по операции, затем обычный ответ. */
    void answer(UUID operationId, Answer... answers) {
        planned.put(operationId, new ConcurrentLinkedQueue<>(List.of(answers)));
    }

    /** Ответ, когда для операции ничего не назначено. */
    void usually(Answer answer) {
        usual = answer;
    }

    List<Call> calls(String method, UUID operationId) {
        return calls.stream()
                .filter(call ->
                        call.method().equals(method) && call.operationId().equals(operationId))
                .toList();
    }

    /** Ответы на ближайшие запросы списка операций. */
    void listing(Answer... answers) {
        pages.clear();
        listQueries.clear();
        pages.addAll(List.of(answers));
    }

    List<String> listQueries() {
        return List.copyOf(listQueries);
    }

    /**
     * @param next null у последней страницы
     */
    static Answer page(Long next, String... states) {
        return Answer.raw(
                200, "{\"items\": [" + String.join(",", states) + "], \"next\": " + next + "}");
    }

    private void list(HttpExchange exchange) throws IOException {
        try (exchange) {
            listQueries.add(exchange.getRequestURI().getQuery());
            pages.remove().send(exchange, null);
        }
    }

    static String stateBody(UUID operationId, long version, String status) {
        return """
        {"operationId": "%s", "version": %d, "status": "%s",
         "occurredAt": "2026-12-20T10:00:00Z", "details": "Подробности %s"}\
        """
                .formatted(operationId, version, status, status);
    }

    private void receive(HttpExchange exchange) throws IOException {
        try (exchange) {
            var path = exchange.getRequestURI().getPath();
            var operationId = UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
            var headers = exchange.getRequestHeaders();
            calls.add(
                    new Call(
                            exchange.getRequestMethod(),
                            operationId,
                            headers.getFirst("Authorization"),
                            headers.getFirst("Attempt-Id"),
                            headers.getFirst("Content-Type"),
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8)));
            var answers = planned.get(operationId);
            var next = answers == null ? null : answers.poll();
            (next == null ? usual : next).send(exchange, operationId);
        }
    }

    private static void reply(HttpExchange exchange, int status, String type, String body)
            throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Не дождались");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
