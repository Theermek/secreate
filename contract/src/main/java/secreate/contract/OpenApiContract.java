package secreate.contract;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Сверяет настоящие запросы и ответы с файлами OpenAPI из docs/spec. Операция задаётся своим
 * operationId, в том числе для входящих сообщений из раздела webhooks.
 *
 * <p>Поле, которого нет в контракте, считается ошибкой на любой глубине: иначе опечатка в
 * необязательном поле осталась бы незамеченной.
 */
public final class OpenApiContract {

    private static final SchemaRegistry SCHEMAS =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final YAMLMapper YAML = new YAMLMapper();

    private final JsonNode document;

    /** Ответы, общие для всех операций: статус и допустимые коды ошибки. */
    private final Map<Integer, List<String>> commonErrors;

    /** Единственный код ответа 400. */
    private final String invalidRequestCode;

    private OpenApiContract(
            JsonNode document, String invalidRequestCode, Map<Integer, List<String>> commonErrors) {
        this.document = document;
        this.invalidRequestCode = invalidRequestCode;
        this.commonErrors = commonErrors;
        closeObjects(document, false);
    }

    /** API приложения для интерфейса. Общие 401, 403 и 500 описаны в начале файла, в info. */
    public static OpenApiContract app() {
        return new OpenApiContract(
                load("app.openapi.yaml"),
                "VALIDATION",
                Map.of(
                        401, List.of("UNAUTHENTICATED"),
                        403, List.of("FORBIDDEN", "CSRF"),
                        500, List.of("INTERNAL")));
    }

    /** Внешняя система и управление эмулятором. */
    public static OpenApiContract external() {
        return new OpenApiContract(load("external.openapi.yaml"), "MALFORMED_REQUEST", Map.of());
    }

    public void assertRequest(String operationId, String contentType, String body) {
        check(
                operationId + ", запрос",
                operation(operationId).path("requestBody"),
                contentType,
                body);
    }

    public void assertResponse(String operationId, HttpResponse<String> response) {
        assertResponse(
                operationId,
                response.statusCode(),
                response.headers().firstValue("Content-Type").orElse(null),
                response.body());
    }

    /** Пустое тело допустимо, только если контракт его не описывает. */
    public void assertResponse(String operationId, int status, String contentType, String body) {
        var what = operationId + ", ответ " + status;
        var responses = operation(operationId).path("responses");
        var response = responses.path(String.valueOf(status));
        // Описание операции важнее общего: у входа 401 означает BAD_CREDENTIALS.
        var codes = commonErrors.get(status);
        if (!response.isMissingNode()) {
            check(what, response, contentType, body);
            codes = status == 400 ? List.of(invalidRequestCode) : List.of();
        } else if (codes != null) {
            check(what, document.at("/components/responses/Error"), contentType, body);
        } else {
            throw new AssertionError(
                    what + ": такого ответа нет в контракте, есть " + responses.propertyNames());
        }
        if (status >= 400 && body != null && !body.isEmpty()) {
            checkProblem(what, status, codes, YAML.readTree(body));
        }
    }

    /** То, что контракт говорит словами, а схема выразить не может. */
    private static void checkProblem(
            String what, int status, List<String> codes, JsonNode problem) {
        var code = problem.path("code").asString();
        if (!codes.isEmpty() && !codes.contains(code)) {
            throw new AssertionError(what + ": код " + code + ", ожидался один из " + codes);
        }
        if (problem.path("status").asInt() != status) {
            throw new AssertionError(what + ": в теле другой статус, " + problem.path("status"));
        }
    }

    private void check(String what, JsonNode described, String contentType, String body) {
        var content = resolve(described).path("content");
        if (content.isEmpty()) {
            if (body != null && !body.isEmpty()) {
                throw new AssertionError(what + ": контракт не описывает тело, получено: " + body);
            }
            return;
        }
        if (body == null || body.isEmpty()) {
            throw new AssertionError(what + ": контракт требует тело, получено пустое");
        }
        // Параметры вроде charset контракт не описывает.
        var type = contentType == null ? "" : contentType.split(";")[0].strip();
        var media = content.path(type);
        if (media.isMissingNode()) {
            throw new AssertionError(
                    "%s: тип содержимого «%s», в контракте %s"
                            .formatted(what, type, content.propertyNames()));
        }
        var errors =
                compile(media.path("schema"))
                        .validate(
                                body,
                                InputFormat.JSON,
                                context ->
                                        context.executionConfig(
                                                config -> config.formatAssertionsEnabled(true)));
        if (!errors.isEmpty()) {
            throw new AssertionError(what + " не соответствует контракту: " + errors + "\n" + body);
        }
    }

    /** Ссылки вида #/components/… ищутся внутри самой схемы, поэтому components кладутся рядом. */
    private Schema compile(JsonNode schema) {
        ObjectNode root = YAML.createObjectNode();
        root.putArray("allOf").add(schema);
        root.put("unevaluatedProperties", false);
        root.set("components", document.path("components"));
        return SCHEMAS.getSchema(root);
    }

    /**
     * Запрещает неописанные поля там, где схема используется: в значениях полей и элементах
     * массивов. Сами components и части allOf закрывать нельзя: они видят только свои поля и
     * отвергли бы поля соседних частей.
     */
    private static void closeObjects(JsonNode node, boolean used) {
        for (var entry : node.properties()) {
            var usesSchemas = entry.getKey().equals("properties");
            var usesSchema = entry.getKey().equals("items");
            if (usesSchemas) {
                entry.getValue().forEach(property -> closeObjects(property, true));
            } else {
                closeObjects(entry.getValue(), usesSchema);
            }
        }
        if (node.isArray()) {
            node.forEach(element -> closeObjects(element, false));
        }
        if (used && node instanceof ObjectNode schema) {
            schema.put("unevaluatedProperties", false);
        }
    }

    private JsonNode operation(String operationId) {
        for (var section : List.of("paths", "webhooks")) {
            for (var path : document.path(section)) {
                for (var operation : path) {
                    if (operation.path("operationId").asString("").equals(operationId)) {
                        return operation;
                    }
                }
            }
        }
        throw new IllegalArgumentException("В контракте нет операции " + operationId);
    }

    private JsonNode resolve(JsonNode node) {
        var reference = node.path("$ref");
        return reference.isMissingNode()
                ? node
                : document.at(reference.asString().substring(1)); // без ведущего #
    }

    private static JsonNode load(String file) {
        // Тесты запускаются и из каталога модуля, и из корня.
        for (var dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            var path = dir.resolve("docs/spec").resolve(file);
            if (Files.exists(path)) {
                try {
                    return YAML.readTree(Files.readString(path));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        throw new IllegalStateException("Не найден docs/spec/" + file);
    }
}
