package secreate.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import secreate.contract.OpenApiContract;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Один браузер: свои cookie, токен CSRF. Каждый ответ сверяется с контрактом (C01). */
public class ApiClient {

    private static final OpenApiContract CONTRACT = OpenApiContract.app();
    private static final JsonMapper JSON = new JsonMapper();

    private final String base;
    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

    public ApiClient(int port) {
        base = "http://localhost:" + port;
    }

    public record Reply(int status, JsonNode body, HttpResponse<String> raw) {

        public Reply expect(int expected) {
            assertThat(status).as(raw.body()).isEqualTo(expected);
            return this;
        }

        public Reply expect(int expected, String code) {
            expect(expected);
            assertThat(text("code")).isEqualTo(code);
            return this;
        }

        public String text(String field) {
            return body.path(field).asString();
        }
    }

    public ApiClient login(String login) {
        get("getSession", "/api/session");
        login(login, "demo").expect(200);
        return this;
    }

    public Reply login(String login, String password) {
        return post(
                "login", "/api/session", Map.of("login", login, "password", password), Map.of());
    }

    public Reply get(String operationId, String path) {
        return send(operationId, request(path).GET());
    }

    public Reply post(String operationId, String path, Object body, Map<String, String> headers) {
        return postRaw(operationId, path, JSON.writeValueAsString(body), headers);
    }

    public Reply postRaw(
            String operationId, String path, String body, Map<String, String> headers) {
        var request =
                withToken(request(path))
                        .header("Content-Type", "application/json")
                        .POST(BodyPublishers.ofString(body));
        headers.forEach(request::setHeader);
        return send(operationId, request);
    }

    public Reply delete(String operationId, String path) {
        return send(operationId, withToken(request(path)).DELETE());
    }

    public Reply createTask(UUID key, Object form) {
        return post("createTask", "/api/tasks", form, Map.of("Idempotency-Key", key.toString()));
    }

    /** Только статус, без сверки с контрактом: для адресов, которых в нём нет. */
    public int status(String path) {
        try {
            return http.send(request(path).build(), BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    public Optional<String> cookie(String name) {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals(name))
                .map(HttpCookie::getValue)
                .findFirst();
    }

    public void forgetCookie(String name) {
        var store = cookies.getCookieStore();
        store.getCookies().stream()
                .filter(cookie -> cookie.getName().equals(name))
                .toList()
                .forEach(cookie -> store.remove(null, cookie));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path));
    }

    private HttpRequest.Builder withToken(HttpRequest.Builder request) {
        cookie("XSRF-TOKEN").ifPresent(token -> request.setHeader("X-XSRF-TOKEN", token));
        return request;
    }

    private Reply send(String operationId, HttpRequest.Builder request) {
        try {
            var response = http.send(request.build(), BodyHandlers.ofString());
            CONTRACT.assertResponse(operationId, response);
            var text = response.body();
            return new Reply(
                    response.statusCode(), JSON.readTree(text.isEmpty() ? "null" : text), response);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
