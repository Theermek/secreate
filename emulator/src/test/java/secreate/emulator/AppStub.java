package secreate.emulator;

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
import tools.jackson.databind.JsonNode;

/** Приложение, которое получает сообщения: хранит их и отвечает, как велено тестом. */
class AppStub implements AutoCloseable {

    /** Вместо ответа разорвать соединение. */
    static final int DISCONNECT = 0;

    /** Ответить 202 и заголовками, но не прислать тело. */
    static final int STALL_BODY = -1;

    private final HttpServer server;
    private final CountDownLatch closed = new CountDownLatch(1);
    private final Queue<Delivery> received = new ConcurrentLinkedQueue<>();
    private final Map<UUID, Queue<Integer>> answers = new ConcurrentHashMap<>();
    private volatile int defaultAnswer = 202;

    record Delivery(
            String method, String path, String authorization, String contentType, String body) {

        JsonNode json() {
            return EmulatorClient.JSON.readTree(body);
        }

        UUID operationId() {
            return UUID.fromString(json().path("operationId").stringValue());
        }

        String messageId() {
            return json().path("messageId").stringValue();
        }

        long version() {
            return json().path("version").longValue();
        }
    }

    AppStub() {
        try {
            server =
                    HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", this::receive);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Ответы на ближайшие сообщения об операции, затем обычный ответ. */
    void answer(UUID operationId, Integer... statuses) {
        answers.put(operationId, new ConcurrentLinkedQueue<>(List.of(statuses)));
    }

    void answerAlways(int status) {
        defaultAnswer = status;
    }

    List<Delivery> about(UUID operationId) {
        return received.stream().filter(d -> d.operationId().equals(operationId)).toList();
    }

    private void receive(HttpExchange exchange) throws IOException {
        try (exchange) {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var headers = exchange.getRequestHeaders();
            var delivery =
                    new Delivery(
                            exchange.getRequestMethod(),
                            exchange.getRequestURI().getPath(),
                            headers.getFirst("Authorization"),
                            headers.getFirst("Content-Type"),
                            body);
            received.add(delivery);
            var planned = answers.get(delivery.operationId());
            var next = planned == null ? null : planned.poll();
            var status = next == null ? defaultAnswer : next;
            if (status == STALL_BODY) {
                exchange.sendResponseHeaders(202, 1);
                exchange.getResponseBody().flush();
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (status != DISCONNECT) {
                exchange.sendResponseHeaders(status, -1);
            }
        }
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
    }
}
