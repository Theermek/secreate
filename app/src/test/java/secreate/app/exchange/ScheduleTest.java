package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** U03: паузы, потолок, разброс и Retry-After. */
class ScheduleTest {

    private static final Schedule LONGEST = schedule(1);

    @Test
    void retryPauseDoublesUpToTheLimit() {
        assertThat(List.of(0, 1, 2, 3, 4, 5, 1_000_000))
                .extracting(failures -> LONGEST.retry(failures, null).toSeconds())
                .containsExactly(5L, 10L, 20L, 40L, 80L, 120L, 120L);
    }

    @Test
    void spreadIsHalfOfThePause() {
        assertThat(schedule(0).retry(0, null)).isEqualTo(Duration.ofMillis(2500));
        assertThat(schedule(0.5).retry(5, null)).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    void retryAfterOnlyProlongsThePauseAndHasItsOwnLimit() {
        assertThat(LONGEST.retry(0, Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(5));
        assertThat(LONGEST.retry(0, Duration.ofMinutes(5))).isEqualTo(Duration.ofMinutes(5));
        assertThat(LONGEST.retry(0, Duration.ofDays(1))).isEqualTo(Duration.ofMinutes(10));
        assertThat(LONGEST.check(0, Duration.ofDays(1))).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void statusIsAskedLessAndLessOften() {
        assertThat(List.of(0, 1, 2, 3, 4, 5))
                .extracting(checks -> LONGEST.check(checks, null).toSeconds())
                .containsExactly(30L, 60L, 120L, 240L, 300L, 300L);
    }

    private static Schedule schedule(double random) {
        return new Schedule(TestSettings.with("http://localhost"), () -> random);
    }
}
