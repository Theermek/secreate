package secreate.app.exchange;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Обмен с внешней системой. Смысл значений и их величины — в docs/spec/states.md, раздел
 * «Расписание».
 *
 * @param automatic обращаться к внешней системе по расписанию; выключается только в тестах
 * @param url адрес внешней системы
 * @param appToken ключ, с которым приложение вызывает внешнюю систему
 * @param externalToken ключ, с которым внешняя система вызывает приложение
 * @param lease на сколько одно задание захватывает один исполнитель
 */
@ConfigurationProperties("secreate.exchange")
public record ExchangeSettings(
        boolean automatic,
        URI url,
        String appToken,
        String externalToken,
        Duration connectTimeout,
        Duration responseTimeout,
        int maxConcurrentCalls,
        Duration lease,
        Duration firstRetryDelay,
        Duration maxRetryDelay,
        Duration maxRetryAfter,
        Duration firstStatusCheckDelay,
        Duration maxStatusCheckDelay,
        Duration deliveryAlertAfter,
        Duration resultAlertAfter) {

    public ExchangeSettings {
        if (appToken.isBlank() || externalToken.isBlank()) {
            throw new IllegalArgumentException("Ключи обмена не заданы");
        }
    }
}
