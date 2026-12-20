package secreate.emulator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Включённые режимы сбоев, одна строка в базе. Порядок блокировок один: сначала эта строка, затем
 * операция.
 */
@Component
class Modes {

    enum Availability {
        AVAILABLE,
        UNAVAILABLE,
        HANGING
    }

    /** Счётчики «следующие N»: режим выключается сам. */
    enum Counter {
        LOSE_RESPONSES,
        GARBLE_RESPONSES,
        FAIL_EXECUTIONS,
        CONTRADICT_RESULTS,
        GARBLE_MESSAGES
    }

    record Settings(
            Availability availability,
            boolean denyAccess,
            int loseResponses,
            int garbleResponses,
            long executionDelayMs,
            long messageDelayMs,
            boolean dropMessages,
            int messageCopies,
            boolean reverseMessages,
            int failExecutions,
            int contradictResults,
            int garbleMessages,
            boolean deduplication) {}

    /** Задержка дольше этой неотличима от вечной, а большее время в базу не записать. */
    private static final long LONGEST_DELAY_MS = 1_000_000_000_000L;

    static Duration delay(long millis) {
        return Duration.ofMillis(Math.min(millis, LONGEST_DELAY_MS));
    }

    /** Поле контракта и столбец. */
    private static final Map<String, String> COLUMNS = columns();

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Modes(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Settings read() {
        return jdbc.sql("SELECT * FROM settings").query(Settings.class).single();
    }

    /**
     * Блокирует режимы, только если взведён хоть один счётчик: тогда они берутся раньше операции. В
     * обычной работе блокировки нет и разные операции друг друга не ждут.
     */
    void lockIfArmed() {
        var armed =
                jdbc.sql(
                                """
                                SELECT id FROM settings
                                WHERE greatest(lose_responses, garble_responses, fail_executions,
                                    contradict_results, garble_messages) > 0
                                FOR UPDATE
                                """)
                        .query(Boolean.class)
                        .optional()
                        .isPresent();
        if (armed && !TransactionSynchronizationManager.hasResource(this)) {
            TransactionSynchronizationManager.bindResource(this, true);
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            TransactionSynchronizationManager.unbindResource(Modes.this);
                        }
                    });
        }
    }

    /**
     * Срабатывает ли режим со счётчиком; если да, счётчик уменьшается. Без заранее взятой
     * блокировки не срабатывает: режим, взведённый посреди транзакции, достанется следующей. Иначе
     * строка режимов блокировалась бы после операции и возможна была бы взаимная блокировка.
     */
    boolean take(Counter counter) {
        if (!TransactionSynchronizationManager.hasResource(this)) {
            return false;
        }
        var column = counter.name().toLowerCase(java.util.Locale.ROOT);
        return jdbc.sql("UPDATE settings SET %1$s = %1$s - 1 WHERE %1$s > 0".formatted(column))
                        .update()
                > 0;
    }

    /** Меняет только переданные поля. */
    Settings change(byte[] body) {
        JsonNode patch;
        try {
            patch = json.readTree(body);
        } catch (JacksonException e) {
            throw ProblemException.malformed("Тело не разобрать как JSON");
        }
        if (patch == null || !patch.isObject()) {
            throw ProblemException.malformed("Тело должно быть объектом JSON");
        }
        var assignments = new ArrayList<String>();
        var values = new LinkedHashMap<String, Object>();
        for (var entry : patch.properties()) {
            var column = COLUMNS.get(entry.getKey());
            if (column == null) {
                throw ProblemException.malformed("Неизвестный режим " + entry.getKey());
            }
            assignments.add(column + " = :" + column);
            values.put(column, value(entry.getKey(), entry.getValue()));
        }
        if (!assignments.isEmpty()) {
            jdbc.sql("UPDATE settings SET " + String.join(", ", assignments))
                    .params(values)
                    .update();
        }
        return read();
    }

    Settings reset() {
        var assignments = COLUMNS.values().stream().map(c -> c + " = DEFAULT").toList();
        jdbc.sql("UPDATE settings SET " + String.join(", ", assignments)).update();
        return read();
    }

    private static Object value(String field, JsonNode node) {
        return switch (field) {
            case "availability" -> availability(node);
            case "denyAccess", "dropMessages", "reverseMessages", "deduplication" -> {
                if (!node.isBoolean()) {
                    throw ProblemException.malformed(
                            "Поле " + field + " должно быть true или false");
                }
                yield node.booleanValue();
            }
            case "executionDelayMs", "messageDelayMs" -> {
                // Верхней границы у задержек в контракте нет.
                if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 0) {
                    throw ProblemException.malformed(
                            "Поле " + field + " должно быть целым не меньше 0");
                }
                yield node.longValue();
            }
            default -> {
                var min = field.equals("messageCopies") ? 1 : 0;
                var max = field.equals("messageCopies") ? 10 : Integer.MAX_VALUE;
                if (!node.isIntegralNumber()
                        || !node.canConvertToInt()
                        || node.intValue() < min
                        || node.intValue() > max) {
                    throw ProblemException.malformed(
                            "Поле %s должно быть целым от %d до %d".formatted(field, min, max));
                }
                yield node.intValue();
            }
        };
    }

    private static String availability(JsonNode node) {
        var names = List.of(Availability.values()).stream().map(Enum::name).toList();
        if (!node.isString() || !names.contains(node.stringValue())) {
            throw ProblemException.malformed("Поле availability должно быть одним из " + names);
        }
        return node.stringValue();
    }

    private static Map<String, String> columns() {
        var columns = new LinkedHashMap<String, String>();
        for (var component : Settings.class.getRecordComponents()) {
            var field = component.getName();
            columns.put(
                    field, field.replaceAll("([A-Z])", "_$1").toLowerCase(java.util.Locale.ROOT));
        }
        return columns;
    }
}
