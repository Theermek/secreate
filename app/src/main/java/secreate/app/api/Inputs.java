package secreate.app.api;

import java.util.List;
import secreate.app.api.ApiProblem.FieldError;

/** Разбор значений от пользователя. Неверное не исправляется молча, а становится ошибкой поля. */
public final class Inputs {

    private Inputs() {}

    /** Обязательный текст без крайних пробелов. Ошибка добавляется в {@code errors}. */
    public static String text(String field, String value, int maxLength, List<FieldError> errors) {
        var text = value == null ? "" : Texts.trim(value);
        if (text.isEmpty()) {
            errors.add(new FieldError(field, "Заполните поле"));
        } else if (Texts.length(text) > maxLength) {
            errors.add(new FieldError(field, "Не больше " + maxLength + " символов"));
        } else if (!Texts.storable(text)) {
            errors.add(new FieldError(field, "Недопустимые символы"));
        }
        return text;
    }

    /**
     * Необязательный параметр запроса. Приходит строкой: пустое значение Spring принял бы за
     * отсутствующее, и фильтр пропал бы незаметно.
     *
     * @return null, если параметра нет
     */
    public static <E extends Enum<E>> E choice(String parameter, String value, Class<E> type) {
        if (value == null) {
            return null;
        }
        for (var known : type.getEnumConstants()) {
            if (known.name().equals(value)) {
                return known;
            }
        }
        throw ApiException.invalid(parameter, "Недопустимое значение");
    }

    /** Необязательный признак, без параметра — false. */
    public static boolean flag(String parameter, String value) {
        if (value == null || value.equals("false")) {
            return false;
        }
        if (value.equals("true")) {
            return true;
        }
        throw ApiException.invalid(parameter, "Недопустимое значение");
    }
}
