package secreate.contract;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Проверка, которая всё пропускает, хуже отсутствующей: здесь важны прежде всего отказы. */
class OpenApiContractTest {

    private static final String STATE =
            """
            {"operationId": "7b0d6c5e-2f0e-4a53-9a4e-0f4f0c2b1a11", "version": 3,
             "status": "SUCCEEDED", "occurredAt": "2026-12-20T10:00:00Z", "details": null}
            """;

    private final OpenApiContract external = OpenApiContract.external();
    private final OpenApiContract app = OpenApiContract.app();

    @Test
    void acceptsBodiesThatFollowTheContract() {
        assertThatCode(
                        () -> {
                            external.assertResponse("getOperation", 200, STATE);
                            external.assertResponse("receiveMessage", 202, "");
                            // Ответ описан ссылкой, страница собрана через allOf.
                            app.assertResponse("getMyTask", 404, problem("NOT_FOUND"));
                            app.assertResponse(
                                    "listMyTasks",
                                    200,
                                    "{\"page\": 0, \"size\": 20, \"total\": 0, \"items\": []}");
                        })
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsMessageWithItsOwnField() {
        var message =
                STATE.replace("{", "{\"messageId\": \"0d1f4f0e-5d1c-4b65-8f3e-6a7b8c9d0e1f\", ");

        assertThatCode(() -> external.assertRequest("receiveMessage", message))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> external.assertRequest("receiveMessage", STATE))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("messageId");
    }

    @Test
    void rejectsWrongValues() {
        rejectsState(STATE.replace("\"version\": 3,", ""), "version");
        rejectsState(STATE.replace("SUCCEEDED", "DONE"), "status");
        rejectsState(STATE.replace("7b0d6c5e-", ""), "operationId");
        rejectsState(STATE.replace("2026-12-20T10:00:00Z", "вчера"), "occurredAt");
    }

    @Test
    void rejectsFieldMissingFromTheContract() {
        rejectsState(STATE.replace("details", "detials"), "detials");
    }

    @Test
    void rejectsUndescribedStatusAndBody() {
        assertThatThrownBy(() -> external.assertResponse("getOperation", 418, STATE))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("418");
        assertThatThrownBy(() -> external.assertResponse("receiveMessage", 202, "{}"))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> external.assertResponse("getOperation", 200, ""))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> app.assertResponse("getMyTask", 404, problem("NO_SUCH_CODE")))
                .isInstanceOf(AssertionError.class);
    }

    private void rejectsState(String body, String field) {
        assertThatThrownBy(() -> external.assertResponse("getOperation", 200, body))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(field);
    }

    private static String problem(String code) {
        return "{\"status\": 404, \"code\": \"%s\", \"detail\": \"Задание не найдено\"}"
                .formatted(code);
    }
}
