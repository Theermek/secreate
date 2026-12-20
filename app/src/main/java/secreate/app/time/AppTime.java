package secreate.app.time;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** Всё время берётся отсюда, а не из БД: тесты подменяют часы. */
public record AppTime(Clock clock, ZoneId zone) {

    /** Точность как у PostgreSQL, иначе записанное и прочитанное время различались бы. */
    public OffsetDateTime now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    /** Сегодняшний день в часовом поясе приложения. */
    public LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), zone);
    }
}
