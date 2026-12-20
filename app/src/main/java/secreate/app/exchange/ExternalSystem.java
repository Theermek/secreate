package secreate.app.exchange;

import jakarta.annotation.PreDestroy;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;
import secreate.app.exchange.ExternalAnswer.NoResponse;
import secreate.app.exchange.ExternalAnswer.Response;
import tools.jackson.databind.json.JsonMapper;

/** Вызовы внешней системы по docs/spec/external.openapi.yaml. Всегда вне транзакции. */
@Component
class ExternalSystem {

    /** Ответ контракта намного меньше: предел защищает память, а не проверяет содержание. */
    private static final int MAX_BODY = 1 << 20;

    /** Страница из 500 операций с самым длинным details, даже записанным как \\uXXXX. */
    private static final int MAX_PAGE = 8 << 20;

    private static final int PAGE_SIZE = 500;

    private final ExchangeSettings settings;
    private final JsonMapper json;
    private final HttpClient http;

    ExternalSystem(ExchangeSettings settings, JsonMapper json) {
        this.settings = settings;
        this.json = json;
        this.http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(settings.connectTimeout())
                        .build();
    }

    ExternalAnswer submit(UUID operationId, UUID attemptId, OperationContent content) {
        return call(
                request("/" + operationId)
                        .header("Attempt-Id", attemptId.toString())
                        .header("Content-Type", "application/json")
                        .PUT(BodyPublishers.ofByteArray(json.writeValueAsBytes(content))),
                MAX_BODY);
    }

    ExternalAnswer ask(UUID operationId) {
        return call(request("/" + operationId).GET(), MAX_BODY);
    }

    /**
     * Страница всех операций.
     *
     * @param after next предыдущей страницы, 0 для первой
     */
    ExternalAnswer list(long after) {
        return call(request("?after=" + after + "&limit=" + PAGE_SIZE).GET(), MAX_PAGE);
    }

    @PreDestroy
    void close() {
        http.close();
    }

    private HttpRequest.Builder request(String suffix) {
        return HttpRequest.newBuilder(
                        URI.create(
                                settings.url().toString().replaceAll("/+$", "")
                                        + "/api/v1/operations"
                                        + suffix))
                .header("Authorization", "Bearer " + settings.appToken());
    }

    private ExternalAnswer call(HttpRequest.Builder request, int maxBody) {
        var limit = settings.connectTimeout().plus(settings.responseTimeout());
        var pending =
                http.sendAsync(
                        request.build(),
                        BodyHandlers.limiting(BodyHandlers.ofByteArray(), maxBody));
        try {
            // Общий срок, а не тайм-аут запроса: тот не ограничивает чтение тела.
            var response = pending.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            return new Response(response.statusCode(), response.body(), retryAfter(response));
        } catch (TimeoutException e) {
            return new NoResponse(true, Cause.TIMEOUT, "Нет ответа за отведённое время");
        } catch (ExecutionException e) {
            return switch (e.getCause()) {
                case HttpConnectTimeoutException _ ->
                        new NoResponse(
                                false,
                                Cause.CONNECTION_FAILED,
                                "Соединение не установлено вовремя");
                case ConnectException _ ->
                        new NoResponse(false, Cause.CONNECTION_FAILED, "Соединение не установлено");
                default ->
                        new NoResponse(
                                true, Cause.CONNECTION_FAILED, "Соединение прервано до ответа");
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new NoResponse(true, Cause.NONE, "Ожидание ответа прервано");
        } finally {
            // Разрывает зависшее соединение, для завершённого запроса ничего не делает.
            pending.cancel(true);
        }
    }

    /** Контракт допускает только секунды, остальное не учитываем. */
    private static Duration retryAfter(HttpResponse<?> response) {
        return response.headers()
                .firstValue("Retry-After")
                .filter(value -> value.matches("\\d{1,9}"))
                .map(value -> Duration.ofSeconds(Long.parseLong(value)))
                .orElse(null);
    }
}
