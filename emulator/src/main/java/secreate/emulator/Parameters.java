package secreate.emulator;

import java.util.UUID;

/** Параметры, которые Spring проверяет слабее, чем требует контракт. */
final class Parameters {

    private Parameters() {}

    /** UUID.fromString принимает и сокращённую запись вроде 1-1-1-1-1. */
    static UUID uuid(String name, String value) {
        if (value.length() == 36) {
            try {
                return UUID.fromString(value);
            } catch (IllegalArgumentException e) {
                // Отвечаем так же, как на неверную длину.
            }
        }
        throw ProblemException.malformed(name + " должен быть в формате UUID");
    }

    static int limit(int value) {
        if (value < 1 || value > 500) {
            throw ProblemException.malformed("Параметр limit должен быть от 1 до 500");
        }
        return value;
    }
}
