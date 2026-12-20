package secreate.app.exchange;

import java.net.URI;
import java.time.Duration;

/** Настройки обмена для тестов без Spring: расписание как в states.md, тайм-ауты короткие. */
final class TestSettings {

    private TestSettings() {}

    static ExchangeSettings with(String url) {
        return new ExchangeSettings(
                false,
                URI.create(url),
                "app-key",
                "external-key",
                Duration.ofMillis(300),
                Duration.ofMillis(300),
                8,
                Duration.ofSeconds(30),
                Duration.ofSeconds(5),
                Duration.ofMinutes(2),
                Duration.ofMinutes(10),
                Duration.ofSeconds(30),
                Duration.ofMinutes(5),
                Duration.ofMinutes(15),
                Duration.ofMinutes(30));
    }
}
