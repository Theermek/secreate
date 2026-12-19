package secreate.emulator;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Связь с приложением. Режимы сбоев здесь не задаются: они хранятся в базе эмулятора.
 *
 * @param appToken ключ, с которым приложение вызывает эмулятор
 * @param externalToken ключ, с которым эмулятор вызывает приложение
 */
@ConfigurationProperties("secreate.emulator")
public record EmulatorSettings(URI appUrl, String appToken, String externalToken) {

    public EmulatorSettings {
        if (appToken.isBlank() || externalToken.isBlank()) {
            throw new IllegalArgumentException("Ключи обмена не заданы");
        }
    }
}
