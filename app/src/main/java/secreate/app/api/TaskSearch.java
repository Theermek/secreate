package secreate.app.api;

import java.util.Map;

/** Параметр q: номер задания целиком или часть темы без учёта регистра. */
public final class TaskSearch {

    /** Условие для запроса, где таблица task названа t. */
    public static final String CONDITION =
            "(t.number = CAST(:searchNumber AS bigint) OR t.subject ILIKE :searchPattern)";

    private static final int MAX_LENGTH = 200;

    private final String text;

    private TaskSearch(String text) {
        this.text = text;
    }

    /** null, если искать нечего. */
    public static TaskSearch of(String q) {
        if (q == null) {
            return null;
        }
        if (Texts.length(q) > MAX_LENGTH) {
            throw ApiException.invalid("q", "Не больше " + MAX_LENGTH + " символов");
        }
        if (!Texts.storable(q)) {
            throw ApiException.invalid("q", "Недопустимые символы");
        }
        var text = Texts.trim(q);
        return text.isEmpty() ? null : new TaskSearch(text);
    }

    public void addTo(Map<String, Object> parameters) {
        // 18 цифр всегда помещаются в bigint.
        parameters.put("searchNumber", text.matches("[0-9]{1,18}") ? Long.valueOf(text) : null);
        // % и _ в запросе пользователя — обычные символы.
        parameters.put("searchPattern", "%" + text.replaceAll("([\\\\%_])", "\\\\$1") + "%");
    }
}
