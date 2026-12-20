package secreate.emulator;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Связь с приложением. Режимы сбоев здесь не задаются: они хранятся в базе эмулятора.
 *
 * @param appToken ключ, с которым приложение вызывает эмулятор
 * @param externalToken ключ, с которым эмулятор вызывает приложение
 * @param messageRetryDelay пауза перед первым повтором сообщения, дальше вдвое больше
 */
@ConfigurationProperties("secreate.emulator")
public record EmulatorSettings(
        URI appUrl,
        String appToken,
        String externalToken,
        Duration messageRetryDelay,
        Duration maxMessageRetryDelay) {

    public EmulatorSettings {
        if (appToken.isBlank() || externalToken.isBlank()) {
            throw new IllegalArgumentException("Ключи обмена не заданы");
        }
        if (messageRetryDelay == null
                || maxMessageRetryDelay == null
                || !messageRetryDelay.isPositive()
                || maxMessageRetryDelay.compareTo(messageRetryDelay) < 0) {
            throw new IllegalArgumentException(
                    "Паузы повтора сообщений: первая больше нуля, потолок не меньше первой");
        }
    }
}
