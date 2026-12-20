package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import secreate.contract.OpenApiContract;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Вызывает эмулятор по HTTP, как приложение, и сверяет каждый ответ с контрактом (C02). */
class EmulatorClient {

    static final Duration DEADLINE = Duration.ofSeconds(15);
    static final JsonMapper JSON = new JsonMapper();
    static final OpenApiContract CONTRACT = OpenApiContract.external();

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final String url;
    private final String token;

    EmulatorClient(int port, String token) {
        this.url = "http://localhost:" + port;
        this.token = token;
    }

    static String content(String subject) {
        return """
        {"kind": "REPAIR", "subject": "%s", "description": "Не включается", "dueDate": null}
        """
                .formatted(subject);
    }

    HttpResponse<String> submit(UUID operationId, UUID attemptId, String body) {
        return submitRaw(operationId.toString(), attemptId.toString(), "application/json", body);
    }

    HttpResponse<String> submitRaw(
            String operationId, String attemptId, String contentType, String body) {
        var request =
                request("/api/v1/operations/" + operationId)
                        .PUT(HttpRequest.BodyPublishers.ofString(body));
        if (attemptId != null) {
            request.header("Attempt-Id", attemptId);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return checked("submitOperation", request);
    }

    HttpResponse<String> get(UUID operationId) {
        return checked("getOperation", request("/api/v1/operations/" + operationId));
    }

    HttpResponse<String> list(String query) {
        return checked("listOperations", request("/api/v1/operations" + query));
    }

    JsonNode executions(String query) {
        var response = checked("listExecutions", request("/control/executions" + query));
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response);
    }

    long executionsOf(UUID operationId) {
        return executions("?operationId=" + operationId).path("total").longValue();
    }

    /** GET с произвольными параметрами, ответ сверяется с указанной операцией. */
    HttpResponse<String> call(String operation, String path) {
        return checked(operation, request(path));
    }

    void awaitStatus(UUID operationId, String status) {
        await().atMost(DEADLINE)
                .until(() -> json(get(operationId)).path("status").asString(""), status::equals);
    }

    static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json(response).path("code").stringValue()).isEqualTo(code);
        assertThat(json(response).path("status").intValue()).isEqualTo(status);
    }

    private static HttpResponse<String> checked(String operation, HttpRequest.Builder request) {
        var response = send(request);
        CONTRACT.assertResponse(operation, response);
        return response;
    }

    private HttpRequest.Builder request(String path) {
        var request = HttpRequest.newBuilder(URI.create(url + path)).timeout(DEADLINE);
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new AssertionError("Эмулятор не ответил", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
