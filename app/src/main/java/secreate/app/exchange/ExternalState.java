package secreate.app.exchange;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import secreate.app.api.Texts;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Состояние операции по контракту внешней системы. Незнакомые поля допустимы, нарушение известных
 * делает тело неразборчивым: догадываться о результате нельзя.
 */
record ExternalState(
        UUID operationId,
        long version,
        ExternalStatus status,
        OffsetDateTime occurredAt,
        String details) {

    static final class UnreadableException extends Exception {

        private static final long serialVersionUID = 1L;

        UnreadableException(String message) {
            super(message);
        }
    }

    static ExternalState parse(JsonMapper json, byte[] body) throws UnreadableException {
        return parse(tree(json, body));
    }

    /** Сообщение отличается от ответа только обязательным messageId. */
    static ExternalState parseMessage(JsonMapper json, byte[] body) throws UnreadableException {
        var message = tree(json, body);
        uuid(message, "messageId");
        return parse(message);
    }

    /**
     * Страница списка операций.
     *
     * @param next с чего начинается следующая, null у последней
     */
    record Page(List<ExternalState> items, Long next) {}

    /** Одна непонятная операция делает непонятной всю страницу: пропуск выглядел бы как потеря. */
    static Page parsePage(JsonMapper json, byte[] body, long after) throws UnreadableException {
        var page = tree(json, body);
        var list = page.path("items");
        if (!list.isArray()) {
            throw new UnreadableException("Поле items должно быть списком");
        }
        var items = new ArrayList<ExternalState>();
        for (var item : list) {
            items.add(parse(item));
        }
        var next = page.path("next");
        if (next.isNull()) {
            return new Page(items, null);
        }
        // Без роста next чтение списка никогда бы не закончилось.
        if (!next.isIntegralNumber() || !next.canConvertToLong() || next.longValue() <= after) {
            throw new UnreadableException("Поле next должно расти от страницы к странице");
        }
        return new Page(items, next.longValue());
    }

    private static JsonNode tree(JsonMapper json, byte[] body) throws UnreadableException {
        try {
            var tree = json.readTree(body);
            if (!tree.isObject()) {
                throw new UnreadableException("Тело не является объектом JSON");
            }
            return tree;
        } catch (JacksonException e) {
            throw new UnreadableException("Тело не разобрать как JSON");
        }
    }

    private static ExternalState parse(JsonNode body) throws UnreadableException {
        var version = body.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1) {
            throw new UnreadableException("Поле version должно быть целым числом не меньше 1");
        }
        var details = body.path("details");
        if (!details.isMissingNode() && !details.isNull()) {
            text(body, "details");
        }
        return new ExternalState(
                uuid(body, "operationId"),
                version.longValue(),
                status(body),
                time(body),
                details.isString() ? details.stringValue() : null);
    }

    private static ExternalStatus status(JsonNode body) throws UnreadableException {
        var text = text(body, "status");
        for (var status : ExternalStatus.values()) {
            if (status.name().equals(text)) {
                return status;
            }
        }
        throw new UnreadableException("Неизвестное значение поля status");
    }

    private static UUID uuid(JsonNode body, String field) throws UnreadableException {
        var text = text(body, field);
        try {
            var uuid = UUID.fromString(text);
            // fromString принимает и сокращённую запись.
            if (uuid.toString().equalsIgnoreCase(text)) {
                return uuid;
            }
        } catch (IllegalArgumentException e) {
            // Общий отказ ниже.
        }
        throw new UnreadableException("Поле " + field + " должно быть UUID");
    }

    private static OffsetDateTime time(JsonNode body) throws UnreadableException {
        try {
            var time =
                    OffsetDateTime.parse(text(body, "occurredAt"))
                            .withOffsetSameInstant(ZoneOffset.UTC);
            // Год вне этих границ не записать в БД или не показать в интерфейсе.
            if (time.getYear() >= 1 && time.getYear() <= 9999) {
                return time;
            }
        } catch (DateTimeException e) {
            // Общий отказ ниже.
        }
        throw new UnreadableException("Поле occurredAt должно быть временем с часовым поясом");
    }

    private static String text(JsonNode body, String field) throws UnreadableException {
        var value = body.path(field);
        if (!value.isString() || !Texts.storable(value.stringValue())) {
            throw new UnreadableException("Поле " + field + " должно быть текстом");
        }
        return value.stringValue();
    }
}
