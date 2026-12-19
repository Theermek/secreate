package secreate.emulator;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Содержание операции. Две отправки с равным содержанием — повтор, с разным — ошибка. */
record OperationContent(String kind, String subject, String description, LocalDate dueDate) {

    private static final Set<String> KINDS = Set.of("REPAIR", "DELIVERY", "DOCUMENT_CHECK");

    /**
     * Разбирает тело вручную, а не привязкой к записи: привязка молча превратила бы число в строку,
     * и запрос не по контракту был бы принят.
     */
    static OperationContent parse(JsonMapper json, byte[] body) {
        JsonNode node;
        try {
            node = json.readTree(body);
        } catch (JacksonException e) {
            throw ProblemException.malformed("Тело не разобрать как JSON");
        }
        if (node == null || !node.isObject()) {
            throw ProblemException.malformed("Тело должно быть объектом JSON");
        }
        var kind = text(node, "kind", 100);
        if (!KINDS.contains(kind)) {
            throw ProblemException.malformed("Неизвестный вид работы в поле kind");
        }
        return new OperationContent(
                kind, text(node, "subject", 200), text(node, "description", 4000), date(node));
    }

    /** Правила самой внешней системы: запрос верный, но исполнить такое она не берётся. */
    void checkRules() {
        if (kind.equals("DELIVERY") && dueDate == null) {
            throw new ProblemException(
                    422, "DUE_DATE_REQUIRED", "Для доставки нужно указать желаемый срок");
        }
    }

    private static String text(JsonNode node, String field, int maxLength) {
        var value = node.path(field);
        if (!value.isString()) {
            throw ProblemException.malformed("Поле " + field + " должно быть строкой");
        }
        var text = value.stringValue();
        // Длину JSON Schema считает в символах, а String.length() — в половинах пар.
        var length = text.codePointCount(0, text.length());
        if (length < 1 || length > maxLength) {
            throw ProblemException.malformed(
                    "Длина поля %s должна быть от 1 до %d".formatted(field, maxLength));
        }
        // Нулевой символ и половину пары PostgreSQL не сохранит.
        if (text.codePoints().anyMatch(c -> c == 0 || (c >= 0xD800 && c <= 0xDFFF))) {
            throw ProblemException.malformed("В поле " + field + " недопустимый символ");
        }
        return text;
    }

    private static LocalDate date(JsonNode node) {
        var value = node.path("dueDate");
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        // LocalDate понимает и годы длиннее четырёх цифр, формат date — нет.
        if (value.isString() && value.stringValue().length() == 10) {
            try {
                return LocalDate.parse(value.stringValue());
            } catch (DateTimeParseException e) {
                // Отвечаем так же, как на любой другой неверный формат.
            }
        }
        throw ProblemException.malformed("Поле dueDate должно быть датой ГГГГ-ММ-ДД");
    }
}
