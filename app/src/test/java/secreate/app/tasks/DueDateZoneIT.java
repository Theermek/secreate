package secreate.app.tasks;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import secreate.app.ApiTest;

/** U04 через настоящее создание: в 23:30 UTC в Бишкеке уже 21 декабря. */
@TestPropertySource(properties = "secreate.time-zone=Asia/Bishkek")
@Import(DueDateZoneIT.LateEvening.class)
class DueDateZoneIT extends ApiTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class LateEvening {

        @Bean
        @Primary
        Clock lateEvening() {
            return Clock.fixed(Instant.parse("2026-12-20T23:30:00Z"), ZoneOffset.UTC);
        }
    }

    @Test
    void todayIsTakenInApplicationZone() {
        var client = initiator();
        var form = form("Срок");

        form.put("dueDate", "2026-12-20");
        client.createTask(UUID.randomUUID(), form).expect(400, "VALIDATION");
        form.put("dueDate", "2026-12-21");
        client.createTask(UUID.randomUUID(), form).expect(201);
    }
}
