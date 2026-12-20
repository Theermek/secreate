package secreate.contract;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Проверка, которая всё пропускает, хуже отсутствующей: здесь важны прежде всего отказы. */
class OpenApiContractTest {

    private static final String JSON = "application/json";
    private static final String PROBLEM = "application/problem+json";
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
                            external.assertResponse("getOperation", 200, JSON, STATE);
                            external.assertResponse(
                                    "listOperations", 200, JSON + ";charset=UTF-8", page(STATE));
                            external.assertResponse("receiveMessage", 202, null, "");
                            // Страница собрана через allOf.
                            app.assertResponse(
                                    "listMyTasks",
                                    200,
                                    JSON,
                                    "{\"page\": 0, \"size\": 20, \"total\": 0, \"items\": []}");
                        })
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsMessageWithItsOwnField() {
        var message =
                STATE.replace("{", "{\"messageId\": \"0d1f4f0e-5d1c-4b65-8f3e-6a7b8c9d0e1f\", ");

        assertThatCode(() -> external.assertRequest("receiveMessage", JSON, message))
                .doesNotThrowAnyException();
        rejects(() -> external.assertRequest("receiveMessage", JSON, STATE), "messageId");
    }

    @Test
    void rejectsWrongValues() {
        rejectsState(STATE.replace("\"version\": 3,", ""), "version");
        rejectsState(STATE.replace("SUCCEEDED", "DONE"), "/status");
        rejectsState(STATE.replace("7b0d6c5e-", ""), "/operationId");
        rejectsState(STATE.replace("2026-12-20T10:00:00Z", "вчера"), "/occurredAt");
    }

    @Test
    void rejectsFieldMissingFromTheContractAtAnyDepth() {
        var typo = STATE.replace("details", "detials");

        rejectsState(typo, "unevaluated");
        rejects(
                () -> external.assertResponse("listOperations", 200, JSON, page(typo)),
                "unevaluated");
    }

    @Test
    void rejectsUndescribedStatusBodyAndType() {
        rejects(() -> external.assertResponse("getOperation", 418, JSON, STATE), "418");
        rejects(() -> external.assertResponse("receiveMessage", 202, JSON, "{}"), "не описывает");
        rejects(() -> external.assertResponse("getOperation", 200, JSON, ""), "пустое");
        rejects(() -> external.assertResponse("getOperation", 200, "text/html", STATE), "html");
        rejects(() -> external.assertResponse("getOperation", 200, null, STATE), "тип");
        rejects(
                () -> app.assertResponse("getMyTask", 404, JSON, problem("NOT_FOUND")),
                "problem+json");
    }

    /** Problem есть в обоих файлах, но коды перечислены только у приложения. */
    @Test
    void keepsSchemasOfTwoFilesApart() {
        assertThatCode(
                        () -> {
                            external.assertResponse(
                                    "getOperation", 404, PROBLEM, problem("OPERATION_NOT_FOUND"));
                            app.assertResponse("getMyTask", 404, PROBLEM, problem("NOT_FOUND"));
                        })
                .doesNotThrowAnyException();
        rejects(
                () -> app.assertResponse("getMyTask", 404, PROBLEM, problem("OPERATION_NOT_FOUND")),
                "/code");
    }

    /** Эти ответы app.openapi.yaml описывает один раз для всех операций. */
    @Test
    void knowsErrorsCommonToAllOperations() {
        assertThatCode(
                        () -> {
                            app.assertResponse(
                                    "listMyTasks", 401, PROBLEM, problem(401, "UNAUTHENTICATED"));
                            app.assertResponse(
                                    "login", 401, PROBLEM, problem(401, "BAD_CREDENTIALS"));
                            app.assertResponse("createTask", 403, PROBLEM, problem(403, "CSRF"));
                            app.assertResponse("getReport", 500, PROBLEM, problem(500, "INTERNAL"));
                        })
                .doesNotThrowAnyException();
        rejects(
                () -> app.assertResponse("createTask", 403, PROBLEM, problem(403, "NOT_FOUND")),
                "ожидался");
        rejects(
                () -> app.assertResponse("getReport", 500, PROBLEM, problem(500, "NOT_FOUND")),
                "ожидался");
        rejects(() -> app.assertResponse("createTask", 403, PROBLEM, "{}"), "'code'");
        // У внешней системы общих ответов нет.
        rejects(
                () ->
                        external.assertResponse(
                                "getOperation", 500, PROBLEM, problem(500, "INTERNAL")),
                "такого ответа нет");
    }

    @Test
    void rejectsStatusInBodyThatDiffersFromTheAnswer() {
        rejects(
                () -> app.assertResponse("getMyTask", 404, PROBLEM, problem(400, "NOT_FOUND")),
                "другой статус");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "login",
                "listMyTasks",
                "listProblems",
                "listExchanges",
                "listUnprocessedMessages",
                "sendNow",
                "getReconciliation"
            })
    void appDescribesInvalidRequests(String operationId) {
        assertThatCode(() ->
                        app.assertResponse(operationId, 400, PROBLEM, problem(400, "VALIDATION")))
                .doesNotThrowAnyException();
        rejects(
                () -> app.assertResponse(operationId, 400, PROBLEM, problem(400, "NOT_FOUND")),
                "ожидался");
    }

    @ParameterizedTest
    @ValueSource(strings = {"getOperation", "listOperations", "listExecutions"})
    void externalSystemDescribesInvalidRequests(String operationId) {
        assertThatCode(() ->
                        external.assertResponse(
                                operationId, 400, PROBLEM, problem(400, "MALFORMED_REQUEST")))
                .doesNotThrowAnyException();
        rejects(
                () ->
                        external.assertResponse(
                                operationId, 400, PROBLEM, problem(400, "OPERATION_NOT_FOUND")),
                "ожидался");
    }

    private void rejectsState(String body, String reason) {
        rejects(() -> external.assertResponse("getOperation", 200, JSON, body), reason);
    }

    private static void rejects(Runnable check, String reason) {
        assertThatThrownBy(check::run)
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(reason);
    }

    private static String page(String item) {
        return "{\"next\": null, \"items\": [" + item + "]}";
    }

    private static String problem(String code) {
        return problem(404, code);
    }

    private static String problem(int status, String code) {
        return "{\"status\": %d, \"code\": \"%s\", \"detail\": \"Пояснение\"}"
                .formatted(status, code);
    }
}
