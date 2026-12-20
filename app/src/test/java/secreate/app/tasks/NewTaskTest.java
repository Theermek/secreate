package secreate.app.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import secreate.app.api.ApiException;
import secreate.app.time.AppTime;

class NewTaskTest {

    /** U04: за полчаса до полуночи UTC в Бишкеке уже следующий день. */
    @Test
    void dueDateIsComparedWithTodayInApplicationZone() {
        var lateEvening = Clock.fixed(Instant.parse("2026-12-20T23:30:00Z"), ZoneOffset.UTC);
        var utc = new AppTime(lateEvening, ZoneOffset.UTC).today();
        var bishkek = new AppTime(lateEvening, ZoneId.of("Asia/Bishkek")).today();
        var today = due("2026-12-20");

        assertThatCode(() -> today.requireValid(utc)).doesNotThrowAnyException();
        assertThatThrownBy(() -> today.requireValid(bishkek)).isInstanceOf(ApiException.class);
        assertThatCode(() -> due("2026-12-21").requireValid(bishkek)).doesNotThrowAnyException();
        assertThatCode(() -> due(null).requireValid(bishkek)).doesNotThrowAnyException();
    }

    @Test
    void refusesDatesThatDatabaseOrContractCannotHold() {
        for (var wrong : new String[] {"+999999999-01-01", "2026-13-01", "2026-12-20T00:00", ""}) {
            assertThat(due(wrong).errors()).as(wrong).hasSize(1);
        }
    }

    /** Длина считается в символах, как в схеме: эмодзи — один символ, а не два. */
    @Test
    void countsCharactersNotUtf16Units() {
        assertThat(subject("😀".repeat(200)).errors()).isEmpty();
        assertThat(subject("😀".repeat(201)).errors()).hasSize(1);
        assertThat(subject("  " + "я".repeat(200) + "\n").errors()).isEmpty();
    }

    @Test
    void refusesTextThatDatabaseCannotStore() {
        assertThat(subject("ноль\0байт").errors()).hasSize(1);
        assertThat(subject("половина \ud83d пары").errors()).hasSize(1);
    }

    private static NewTask.Draft due(String dueDate) {
        return new NewTask("REPAIR", "Тема", "Описание", dueDate, null).parse();
    }

    private static NewTask.Draft subject(String subject) {
        return new NewTask("REPAIR", subject, "Описание", null, null).parse();
    }
}
