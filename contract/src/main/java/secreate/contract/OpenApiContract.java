package secreate.contract;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Сверяет настоящие запросы и ответы с файлами OpenAPI из docs/spec. Операция задаётся своим
 * operationId, в том числе для входящих сообщений из раздела webhooks.
 *
 * <p>Поле верхнего уровня, которого нет в контракте, считается ошибкой: иначе опечатка в
 * необязательном поле осталась бы незамеченной. Во вложенных объектах лишние поля не ищутся.
 */
public final class OpenApiContract {

    private static final SchemaRegistry SCHEMAS =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    private final JsonNode document;

    private OpenApiContract(JsonNode document) {
        this.document = document;
    }

    /** API приложения для интерфейса. */
    public static OpenApiContract app() {
        return load("app.openapi.yaml");
    }

    /** Внешняя система и управление эмулятором. */
    public static OpenApiContract external() {
        return load("external.openapi.yaml");
    }

    public void assertRequest(String operationId, String body) {
        check(operationId + ", запрос", operation(operationId).path("requestBody"), body);
    }

    /** Пустое тело допустимо, только если контракт его не описывает. */
    public void assertResponse(String operationId, int status, String body) {
        var responses = operation(operationId).path("responses");
        var response = responses.path(String.valueOf(status));
        if (response.isMissingNode()) {
            throw new AssertionError(
                    "%s: ответа %d нет в контракте, есть %s"
                            .formatted(operationId, status, responses.propertyNames()));
        }
        check(operationId + ", ответ " + status, response, body);
    }

    private void check(String what, JsonNode described, String body) {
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
        var schema = content.iterator().next().path("schema");
        var errors =
                compile(schema)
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
        ObjectNode root = new YAMLMapper().createObjectNode();
        root.putArray("allOf").add(schema);
        root.put("unevaluatedProperties", false);
        root.set("components", document.path("components"));
        return SCHEMAS.getSchema(root);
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

    private static OpenApiContract load(String file) {
        // Тесты запускаются и из каталога модуля, и из корня.
        for (var dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            var path = dir.resolve("docs/spec").resolve(file);
            if (Files.exists(path)) {
                try {
                    return new OpenApiContract(new YAMLMapper().readTree(Files.readString(path)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        throw new IllegalStateException("Не найден docs/spec/" + file);
    }
}
