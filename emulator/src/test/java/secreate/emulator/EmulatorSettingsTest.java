package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class EmulatorSettingsTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    @Test
    void acceptsEqualDelays() {
        assertThatCode(() -> settings(SECOND, SECOND)).doesNotThrowAnyException();
    }

    @Test
    void refusesMissingOrMeaninglessRetryDelays() {
        rejects(null, SECOND);
        rejects(SECOND, null);
        rejects(Duration.ZERO, SECOND);
        rejects(SECOND.negated(), SECOND);
        rejects(SECOND.multipliedBy(2), SECOND);
    }

    private static void rejects(Duration first, Duration max) {
        assertThatThrownBy(() -> settings(first, max))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Паузы");
    }

    private static EmulatorSettings settings(Duration first, Duration max) {
        return new EmulatorSettings(URI.create("http://localhost"), "a", "b", first, max);
    }
}
