package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import secreate.app.exchange.ExternalAnswer.Checked;
import secreate.app.exchange.ExternalAnswer.Knowledge;
import secreate.app.exchange.ExternalAnswer.NoResponse;
import secreate.app.exchange.ExternalAnswer.Outcome;
import secreate.app.exchange.ExternalAnswer.Response;
import secreate.app.exchange.ExternalAnswer.Submitted;
import tools.jackson.databind.json.JsonMapper;

/** U02: смысл каждого ответа внешней системы. */
class ExternalAnswerTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final UUID OPERATION = UUID.randomUUID();
    private static final String STATE =
            """
            {"operationId": "%s", "version": 2, "status": "IN_PROGRESS",
             "occurredAt": "2026-12-20T10:00:00+06:00", "details": null, "extra": 1}
            """
                    .formatted(OPERATION);
    private static final String PROBLEM =
            """
            {"status": 0, "code": "SOME_CODE", "detail": "Подробности"}
            """;

    @ParameterizedTest
    @CsvSource({
        "422, REJECTED,      NONE",
        "429, NOT_DELIVERED, UNAVAILABLE",
        "503, NOT_DELIVERED, UNAVAILABLE",
        "500, UNKNOWN,       SERVER_ERROR",
        "502, UNKNOWN,       SERVER_ERROR",
        "504, UNKNOWN,       SERVER_ERROR",
        "301, UNREADABLE,    UNREADABLE_RESPONSE",
        "204, UNREADABLE,    UNREADABLE_RESPONSE",
        "400, STOPPED,       CONTRACT_VIOLATION",
        "401, STOPPED,       ACCESS_DENIED",
        "403, STOPPED,       ACCESS_DENIED",
        "404, STOPPED,       CONTRACT_VIOLATION",
        "409, STOPPED,       CONTRACT_VIOLATION",
        "418, STOPPED,       CONTRACT_VIOLATION"
    })
    void submissionWithoutConfirmation(int status, Outcome outcome, Cause cause) {
        var answer = submitted(status, PROBLEM);

        assertThat(answer.outcome()).isEqualTo(outcome);
        assertThat(answer.cause()).isEqualTo(cause);
        assertThat(answer.httpStatus()).isEqualTo(status);
        assertThat(answer.error()).isEqualTo("HTTP " + status + ": Подробности");
        assertThat(answer.state()).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 202})
    void understoodStateConfirmsSubmission(int status) {
        var answer = submitted(status, STATE);

        assertThat(answer.outcome()).isEqualTo(Outcome.CONFIRMED);
        assertThat(answer.state().version()).isEqualTo(2);
        assertThat(answer.state().occurredAt()).isEqualTo("2026-12-20T04:00:00Z");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "<html>",
                "[]",
                "{}",
                "\"version\": 2 | \"version\": 0",
                "\"version\": 2 | \"version\": 2.5",
                "\"version\": 2 | \"version\": \"2\"",
                "IN_PROGRESS | DONE",
                "+06:00 | ",
                "2026-12-20 | +999999-12-20",
                "null | 5",
                "null | \"\\u0000\"",
                "operationId | id"
            })
    void unreadableBodyOfSuccessIsNotConfirmation(String change) {
        var parts = change.split(" \\| ", -1);
        var body = parts.length == 2 ? STATE.replace(parts[0], parts[1]) : change;

        var submitted = submitted(202, body);
        assertThat(submitted.outcome()).isEqualTo(Outcome.UNREADABLE);
        assertThat(submitted.cause()).isEqualTo(Cause.UNREADABLE_RESPONSE);
        var checked = checked(200, body);
        assertThat(checked.knowledge()).isEqualTo(Knowledge.ERROR);
        assertThat(checked.cause()).isEqualTo(Cause.UNREADABLE_RESPONSE);
    }

    @Test
    void answerAboutAnotherOperationIsUnreadable() {
        var other = STATE.replace(OPERATION.toString(), UUID.randomUUID().toString());

        assertThat(submitted(202, other).outcome()).isEqualTo(Outcome.UNREADABLE);
        assertThat(checked(200, other).knowledge()).isEqualTo(Knowledge.ERROR);
    }

    @Test
    void rejectionAlwaysHasReason() {
        assertThat(submitted(422, PROBLEM).rejection()).isEqualTo("Подробности");
        assertThat(submitted(422, "не JSON").rejection()).contains("не назвала причину");
        assertThat(submitted(422, "{\"detail\": \" \"}").rejection())
                .contains("не назвала причину");
    }

    @Test
    void withoutResponseOnlyTheConnectionMatters() {
        var refused = new NoResponse(false, Cause.CONNECTION_FAILED, "нет соединения");
        var timeout = new NoResponse(true, Cause.TIMEOUT, "нет ответа");

        assertThat(ExternalAnswer.submitted(refused, OPERATION, JSON).outcome())
                .isEqualTo(Outcome.NOT_DELIVERED);
        assertThat(ExternalAnswer.submitted(timeout, OPERATION, JSON).outcome())
                .isEqualTo(Outcome.UNKNOWN);
        assertThat(ExternalAnswer.checked(timeout, OPERATION, JSON).cause())
                .isEqualTo(Cause.TIMEOUT);
    }

    @Test
    void onlyOwnCodeMeansThatOperationIsUnknown() {
        assertThat(checked(200, STATE).state().status()).isEqualTo(ExternalStatus.IN_PROGRESS);
        assertThat(checked(404, "{\"code\": \"OPERATION_NOT_FOUND\"}").knowledge())
                .isEqualTo(Knowledge.NOT_FOUND);

        for (var body : new String[] {PROBLEM, "<html>", ""}) {
            var wrongAddress = checked(404, body);
            assertThat(wrongAddress.knowledge()).isEqualTo(Knowledge.ERROR);
            assertThat(wrongAddress.cause()).isEqualTo(Cause.CONTRACT_VIOLATION);
        }
        assertThat(checked(401, PROBLEM).cause()).isEqualTo(Cause.ACCESS_DENIED);
    }

    private static Submitted submitted(int status, String body) {
        return ExternalAnswer.submitted(response(status, body), OPERATION, JSON);
    }

    private static Checked checked(int status, String body) {
        return ExternalAnswer.checked(response(status, body), OPERATION, JSON);
    }

    private static Response response(int status, String body) {
        return new Response(status, body.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(1));
    }
}
