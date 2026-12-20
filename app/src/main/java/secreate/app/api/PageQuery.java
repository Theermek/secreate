package secreate.app.api;

import java.util.ArrayList;
import secreate.app.api.ApiProblem.FieldError;

/** Страница списка. Границы заданы в app.openapi.yaml. */
public record PageQuery(int page, int size) {

    /** Параметры приходят строками: пустое число Spring молча заменил бы значением по умолчанию. */
    public static PageQuery of(String page, String size) {
        var query = new PageQuery(number(page, 0), number(size, 20));
        var errors = new ArrayList<FieldError>();
        if (query.page < 0) {
            errors.add(new FieldError("page", "Целое число не меньше 0"));
        }
        if (query.size < 1 || query.size > 100) {
            errors.add(new FieldError("size", "Целое число от 1 до 100"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
        return query;
    }

    /** Нечисло становится -1: для обоих параметров это недопустимое значение. */
    private static int number(String text, int absent) {
        if (text == null) {
            return absent;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public long offset() {
        return (long) page * size;
    }
}
