package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import secreate.app.ApiClient;
import secreate.app.ApiClient.Reply;
import secreate.app.ApiTest;
import tools.jackson.databind.JsonNode;

/**
 * Обмен с подменённой внешней системой. Автоматика выключена: тест сам делает шаги и двигает время.
 */
@Import(ExchangeTest.ManagedTime.class)
abstract class ExchangeTest extends ApiTest {

    static final ExternalStub EXTERNAL = new ExternalStub();

    @Autowired ExchangeWorker worker;
    @Autowired MutableClock clock;
    @Autowired ExchangeSettings settings;
    @LocalServerPort int port;

    ApiClient author;
    ApiClient operator;

    @DynamicPropertySource
    static void useStub(DynamicPropertyRegistry registry) {
        registry.add("secreate.exchange.url", EXTERNAL::url);
    }

    static final class MutableClock extends Clock {

        /** Точность как у PostgreSQL: лишнее он округлил бы вверх, и срок бы ещё не наступил. */
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        void advance(Duration step) {
            now = now.plus(step);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ManagedTime {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    @BeforeEach
    void logIn() {
        author = initiator();
        operator = operator();
        // Задания прошлых тестов не должны занимать исполнителя в этом.
        work();
    }

    /** Делает всё, что пора сделать к этому моменту. */
    void work() {
        for (var claim = worker.claim(); claim.isPresent(); claim = worker.claim()) {
            worker.execute(claim.get());
        }
        worker.watch();
    }

    void workAfter(Duration step) {
        clock.advance(step);
        work();
    }

    UUID newTask() {
        return create(author, "Обмен");
    }

    UUID operation(UUID task) {
        return jdbc.sql("SELECT operation_id FROM task WHERE id = ?")
                .param(task)
                .query(UUID.class)
                .single();
    }

    void answer(UUID task, ExternalStub.Answer... answers) {
        EXTERNAL.answer(operation(task), answers);
    }

    int submissions(UUID task) {
        return EXTERNAL.calls("PUT", operation(task)).size();
    }

    int checks(UUID task) {
        return EXTERNAL.calls("GET", operation(task)).size();
    }

    /** Карточка оператора, каждый раз сверяется с контрактом. */
    JsonNode exchange(UUID task) {
        return operator.get("getExchange", "/api/operator/exchanges/" + task).expect(200).body();
    }

    void expectDelivery(UUID task, String delivery) {
        assertThat(exchange(task).path("delivery").asString()).isEqualTo(delivery);
    }

    void expectState(UUID task, String state) {
        assertThat(card(author, task).text("state")).isEqualTo(state);
    }

    List<String> openProblems(UUID task) {
        return texts(exchange(task).path("openProblems"), "");
    }

    /** Значения поля у элементов списка; пустое имя — сами элементы. */
    static List<String> texts(JsonNode list, String field) {
        return list.valueStream()
                .map(item -> field.isEmpty() ? item.asString() : item.path(field).asString())
                .toList();
    }

    static String message(UUID operationId, long version, String status) {
        return ExternalStub.stateBody(operationId, version, status)
                .replaceFirst("\\{", "{\"messageId\": \"" + UUID.randomUUID() + "\",");
    }

    void receive(UUID task, long version, String status) {
        var sent = message(operation(task), version, status);
        assertThat(post(sent.getBytes(StandardCharsets.UTF_8)).statusCode()).isEqualTo(202);
    }

    HttpResponse<String> post(byte[] body) {
        return post(body, "Bearer " + settings.externalToken());
    }

    HttpResponse<String> post(byte[] body, String authorization) {
        return post(body, authorization, "application/json");
    }

    HttpResponse<String> post(byte[] body, String authorization, String contentType) {
        var request =
                HttpRequest.newBuilder(
                                URI.create("http://localhost:" + port + "/exchange/v1/messages"))
                        .header("Content-Type", contentType)
                        .POST(BodyPublishers.ofByteArray(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        try (var http = HttpClient.newHttpClient()) {
            return http.send(request.build(), BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Снятие с контроля: само действие появится в Я3. */
    void dismissed(UUID task, String kind) {
        jdbc.sql(
                        """
                        UPDATE problem SET status = 'DISMISSED', dismissed_by = 'operator1',
                            dismissed_at = now(), dismissal_reason = 'Знаем', known_delivery = 'QUEUED'
                        WHERE task_id = ? AND kind = ?
                        """)
                .params(task, kind)
                .update();
    }

    static Reply created(Reply reply) {
        return reply.expect(201);
    }
}
