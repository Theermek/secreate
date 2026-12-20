package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import secreate.app.exchange.ExternalAnswer.NoResponse;
import secreate.app.exchange.ExternalAnswer.Response;
import secreate.app.exchange.ExternalStub.Answer;
import secreate.app.exchange.ExternalStub.Hold;
import secreate.contract.OpenApiContract;
import tools.jackson.databind.json.JsonMapper;

/** Настоящие вызовы по HTTP: C03 и то, что U02 получает на вход при сбоях соединения. */
class ExternalSystemTest {

    private final UUID operation = UUID.randomUUID();
    private final ExternalStub stub = new ExternalStub();
    private final ExternalSystem external = system(stub.url() + "/");

    @AfterEach
    void close() {
        external.close();
        stub.close();
    }

    @Test
    void requestsFollowTheContract() {
        var attempt = UUID.randomUUID();
        var content = new OperationContent("REPAIR", "Кран", "Течёт", LocalDate.of(2026, 12, 31));

        assertThat(external.submit(operation, attempt, content)).isInstanceOf(Response.class);
        assertThat(external.ask(operation)).isInstanceOf(Response.class);

        var submission = stub.calls("PUT", operation).getFirst();
        OpenApiContract.external()
                .assertRequest("submitOperation", submission.contentType(), submission.body());
        assertThat(submission.body()).contains("\"2026-12-31\"");
        var withoutDate = new OperationContent("REPAIR", "Кран", "Течёт", null);
        external.submit(operation, UUID.randomUUID(), withoutDate);
        var second = stub.calls("PUT", operation).getLast();
        OpenApiContract.external()
                .assertRequest("submitOperation", second.contentType(), second.body());
        assertThat(submission.attemptId()).isEqualTo(attempt.toString());
        assertThat(submission.authorization()).isEqualTo("Bearer app-key");
        assertThat(stub.calls("GET", operation).getFirst().authorization())
                .isEqualTo("Bearer app-key");
    }

    @Test
    void refusedConnectionMeansNothingWasDelivered() {
        stub.close();

        assertThat(external.ask(operation))
                .isInstanceOfSatisfying(
                        NoResponse.class,
                        none -> {
                            assertThat(none.connected()).isFalse();
                            assertThat(none.cause()).isEqualTo(Cause.CONNECTION_FAILED);
                        });
    }

    /** Чтение JDK сам повторяет один раз, отправку — нет: каждая обязана иметь свою попытку. */
    @Test
    void brokenConnectionMayHaveDelivered() {
        stub.answer(operation, Answer.disconnect());
        var content = new OperationContent("REPAIR", "Кран", "Течёт", null);

        var answer = external.submit(operation, UUID.randomUUID(), content);

        assertThat(stub.calls("PUT", operation)).hasSize(1);
        assertThat(answer)
                .isInstanceOfSatisfying(
                        NoResponse.class, none -> assertThat(none.connected()).isTrue());
    }

    @Test
    void silenceEndsWithTimeout() {
        var hold = new Hold();
        stub.answer(operation, Answer.held(hold, Answer.disconnect()));

        assertThat(external.ask(operation))
                .isInstanceOfSatisfying(
                        NoResponse.class,
                        none -> {
                            assertThat(none.connected()).isTrue();
                            assertThat(none.cause()).isEqualTo(Cause.TIMEOUT);
                        });
        hold.release();
    }

    @Test
    void retryAfterIsReadInSeconds() {
        stub.answer(operation, Answer.retryLater(503, 7));

        assertThat(external.ask(operation))
                .isInstanceOfSatisfying(
                        Response.class,
                        response ->
                                assertThat(response.retryAfter()).isEqualTo(Duration.ofSeconds(7)));
    }

    private static ExternalSystem system(String url) {
        return new ExternalSystem(TestSettings.with(url), new JsonMapper());
    }
}
