package secreate.app.exchange;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Паузы из раздела «Расписание» docs/spec/states.md. */
@Component
class Schedule {

    private final ExchangeSettings settings;
    private final DoubleSupplier random;

    @Autowired
    Schedule(ExchangeSettings settings) {
        this(settings, () -> ThreadLocalRandom.current().nextDouble());
    }

    /**
     * @param random число от 0 до 1
     */
    Schedule(ExchangeSettings settings, DoubleSupplier random) {
        this.settings = settings;
        this.random = random;
    }

    /**
     * Пауза перед повтором. Разброс нужен, чтобы после сбоя задания не пошли одной волной.
     *
     * @param failures сколько неудач подряд уже было до этой
     * @param retryAfter просьба внешней системы или null
     */
    Duration retry(int failures, Duration retryAfter) {
        var full = doubled(settings.firstRetryDelay(), failures, settings.maxRetryDelay());
        var pause = Duration.ofMillis((long) (full.toMillis() * (0.5 + random.getAsDouble() / 2)));
        return atLeast(pause, retryAfter);
    }

    /**
     * @param checks сколько запросов статуса уже сделано после подтверждения
     */
    Duration check(int checks, Duration retryAfter) {
        var pause =
                doubled(settings.firstStatusCheckDelay(), checks, settings.maxStatusCheckDelay());
        return atLeast(pause, retryAfter);
    }

    private Duration atLeast(Duration pause, Duration retryAfter) {
        if (retryAfter == null) {
            return pause;
        }
        return max(pause, min(retryAfter, settings.maxRetryAfter()));
    }

    private static Duration doubled(Duration first, int times, Duration limit) {
        // Показатель ограничен, чтобы сдвиг не переполнился после долгого сбоя.
        return min(first.multipliedBy(1L << Math.min(times, 20)), limit);
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) < 0 ? a : b;
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) > 0 ? a : b;
    }
}
