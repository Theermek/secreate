package secreate.emulator;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Сообщения приложению. Повторяются с тем же messageId, пока приложение не ответит 202. Сообщения
 * одной операции идут строго по очереди: обратный порядок должен появляться только режимом сбоя.
 */
@Component
class Messages {

    private static final Logger LOG = LoggerFactory.getLogger(Messages.class);

    private static final int MAX_CONCURRENT = 8;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);

    /** Вся отправка вместе с телом ответа: тайм-аут запроса тело не ограничивает. */
    private static final Duration SEND_TIMEOUT = CONNECT_TIMEOUT.plus(RESPONSE_TIMEOUT);

    /** Больше тайм-аутов: иначе сообщение ушло бы второй раз, пока идёт первая отправка. */
    private static final Duration LEASE = Duration.ofSeconds(15);

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final EmulatorSettings settings;
    private final URI recipient;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(CONNECT_TIMEOUT)
                    .build();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore free = new Semaphore(MAX_CONCURRENT);
    private final Modes modes;

    Messages(JdbcClient jdbc, JsonMapper json, EmulatorSettings settings, Modes modes) {
        this.modes = modes;
        this.jdbc = jdbc;
        this.json = json;
        this.settings = settings;
        this.recipient = settings.appUrl().resolve("/exchange/v1/messages");
    }

    /** Порядок полей как в контракте: состояние операции и номер сообщения. */
    private record Message(
            UUID messageId,
            UUID operationId,
            long version,
            OperationState.Status status,
            OffsetDateTime occurredAt,
            String details) {}

    /**
     * @param sendAt конец захвата, по нему отправитель узнаёт, что захват ещё его
     */
    private record Waiting(
            long id, String recipient, String body, int failures, OffsetDateTime sendAt) {}

    /** Вызывается в транзакции, которая изменила состояние операции. */
    void add(OperationState state) {
        var mode = modes.read();
        if (mode.dropMessages()) {
            jdbc.sql("DELETE FROM outgoing_message WHERE operation_id = :operationId AND held")
                    .param("operationId", state.operationId())
                    .update();
            return;
        }
        var sendAt = state.occurredAt().plus(Modes.delay(mode.messageDelayMs()));
        var held = mode.reverseMessages() && state.status() == OperationState.Status.IN_PROGRESS;
        var message =
                new Message(
                        UUID.randomUUID(),
                        state.operationId(),
                        state.version(),
                        state.status(),
                        state.occurredAt(),
                        state.details());
        var body = json.writeValueAsString(message);
        if (modes.take(Modes.Counter.GARBLE_MESSAGES)) {
            body = body.substring(0, body.length() / 2);
        }
        jdbc.sql(
                        """
                        INSERT INTO outgoing_message
                            (operation_id, recipient, body, send_at, copies_left, held)
                        VALUES (:operationId, :recipient, :body, :sendAt, :copies, :held)
                        """)
                .param("operationId", state.operationId())
                .param("recipient", recipient.toString())
                .param("body", body)
                .param("sendAt", sendAt)
                .param("copies", mode.messageCopies())
                .param("held", held)
                .update();
        if (state.status() != OperationState.Status.IN_PROGRESS) {
            release(state.operationId(), sendAt);
        }
    }

    /** Придержанное «в работе» встаёт в очередь после результата. */
    private void release(UUID operationId, OffsetDateTime sendAt) {
        jdbc.sql(
                        """
                        WITH waiting AS (
                            DELETE FROM outgoing_message
                            WHERE operation_id = :operationId AND held
                            RETURNING operation_id, recipient, body, copies_left)
                        INSERT INTO outgoing_message
                            (operation_id, recipient, body, send_at, copies_left)
                        SELECT operation_id, recipient, body, :sendAt, copies_left FROM waiting
                        """)
                .param("operationId", operationId)
                .param("sendAt", sendAt)
                .update();
    }

    /** Только раздаёт работу: ждать ответов здесь нельзя, поток расписания общий с исполнением. */
    @Scheduled(fixedDelay = 100)
    void sendWaiting() {
        while (free.tryAcquire()) {
            var started = false;
            try {
                var message = claim();
                if (message == null) {
                    return;
                }
                workers.execute(() -> {
                    try {
                        send(message);
                    } finally {
                        free.release();
                    }
                });
                started = true;
            } finally {
                if (!started) {
                    free.release();
                }
            }
        }
    }

    @PreDestroy
    void finishSending() {
        workers.close();
        http.close();
    }

    private Waiting claim() {
        var now = OperationState.now();
        return jdbc.sql(
                        """
                        UPDATE outgoing_message SET send_at = :until
                        WHERE id = (
                            SELECT id FROM outgoing_message AS candidate
                            WHERE delivered_at IS NULL AND send_at <= :now AND NOT held
                              AND NOT EXISTS (
                                  SELECT 1 FROM outgoing_message AS earlier
                                  WHERE earlier.operation_id = candidate.operation_id
                                    AND earlier.delivered_at IS NULL AND NOT earlier.held
                                    AND earlier.id < candidate.id)
                            ORDER BY send_at, id
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                        RETURNING id, recipient, body, failures, send_at
                        """)
                .param("until", now.plus(LEASE))
                .param("now", now)
                .query(Waiting.class)
                .optional()
                .orElse(null);
    }

    private void send(Waiting message) {
        if (isDelivered(message)) {
            // Пока остались копии, сообщение остаётся в очереди и уходит снова.
            jdbc.sql(
                            """
                            UPDATE outgoing_message
                            SET copies_left = copies_left - 1, send_at = :now,
                                delivered_at = CASE WHEN copies_left <= 1
                                    THEN CAST(:now AS timestamptz) END
                            WHERE id = :id AND delivered_at IS NULL
                            """)
                    .param("now", OperationState.now())
                    .param("id", message.id())
                    .update();
            return;
        }
        // Показатель ограничен, чтобы сдвиг не переполнился при долгой недоступности.
        var pause =
                settings.messageRetryDelay().multipliedBy(1L << Math.min(message.failures(), 20));
        if (pause.compareTo(settings.maxMessageRetryDelay()) > 0) {
            pause = settings.maxMessageRetryDelay();
        }
        // Если захват истёк и сообщение взял другой отправитель, его захват не трогаем.
        jdbc.sql(
                        """
                        UPDATE outgoing_message SET send_at = :next, failures = failures + 1
                        WHERE id = :id AND send_at = :lease AND delivered_at IS NULL
                        """)
                .param("next", OperationState.now().plus(pause))
                .param("id", message.id())
                .param("lease", message.sendAt())
                .update();
    }

    private boolean isDelivered(Waiting message) {
        var request =
                HttpRequest.newBuilder(URI.create(message.recipient()))
                        .timeout(RESPONSE_TIMEOUT)
                        .header("Authorization", "Bearer " + settings.externalToken())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(message.body()))
                        .build();
        var response = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            var status = response.get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).statusCode();
            if (status != 202) {
                LOG.warn("Сообщение {} не принято, ответ {}", message.id(), status);
            }
            return status == 202;
        } catch (ExecutionException | TimeoutException e) {
            LOG.warn("Сообщение {} не доставлено: {}", message.id(), e.toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            // Разрывает зависшее соединение, для завершённого запроса ничего не делает.
            response.cancel(true);
        }
    }
}
