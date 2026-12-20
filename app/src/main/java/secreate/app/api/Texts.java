package secreate.app.api;

/** Правила для текста, введённого пользователем. Длина считается в символах, как в схеме и БД. */
public final class Texts {

    private Texts() {}

    /** В отличие от {@link String#strip()} убирает и неразрывные пробелы: поле из них пустое. */
    public static String trim(String text) {
        var start = 0;
        var end = text.length();
        while (start < end && isSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    public static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    /** PostgreSQL не хранит в text нулевой байт, а половину суррогатной пары не закодировать. */
    public static boolean storable(String text) {
        return text.codePoints()
                .noneMatch(c ->
                        c == 0 || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE));
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
