package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static secreate.emulator.EmulatorClient.DEADLINE;
import static secreate.emulator.EmulatorClient.content;

import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Состояние эмулятора живёт в базе: сервис останавливается и запускается с той же базой. */
class RestartIT {

    private static final PostgreSQLContainer POSTGRES = new TestDatabase().postgres();

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopDatabase() {
        POSTGRES.stop();
    }

    @Test
    void executesOnceAfterRestartBetweenAcceptanceAndExecution() {
        var id = UUID.randomUUID();
        try (var app = new AppStub()) {
            try (var context = start(app)) {
                executionDelay(context, 3_600_000);
                client(context).submit(id, UUID.randomUUID(), content("Насос"));
                client(context).awaitStatus(id, "IN_PROGRESS");
            }
            try (var context = start(app)) {
                assertThat(client(context).executionsOf(id)).isZero();
                context.getBean(JdbcClient.class)
                        .sql("UPDATE operation SET execute_at = now() WHERE operation_id = :id")
                        .param("id", id)
                        .update();
                client(context).awaitStatus(id, "SUCCEEDED");
            }
            try (var context = start(app)) {
                assertThat(client(context).executionsOf(id)).isEqualTo(1);
            }
        }
    }

    @Test
    void deliversMessageAfterRestartWithoutSecondExecution() {
        var id = UUID.randomUUID();
        try (var app = new AppStub()) {
            app.answerAlways(503);
            try (var context = start(app)) {
                executionDelay(context, 0);
                client(context).submit(id, UUID.randomUUID(), content("Насос"));
                await().atMost(DEADLINE).until(() -> resultMessages(app, id) > 0);
            }
            var refused = resultMessages(app, id);
            app.answerAlways(202);

            try (var context = start(app)) {
                await().atMost(DEADLINE).until(() -> resultMessages(app, id) > refused);

                assertThat(app.about(id).stream().filter(m -> m.version() == 3))
                        .extracting(AppStub.Delivery::messageId)
                        .containsOnly(
                                app.about(id).stream()
                                        .filter(m -> m.version() == 3)
                                        .findFirst()
                                        .orElseThrow()
                                        .messageId());
                assertThat(client(context).executionsOf(id)).isEqualTo(1);
            }
        }
    }

    private static long resultMessages(AppStub app, UUID id) {
        return app.about(id).stream().filter(m -> m.version() == 3).count();
    }

    private static ConfigurableApplicationContext start(AppStub app) {
        return new SpringApplicationBuilder(EmulatorApplication.class)
                .run(
                        "--server.port=0",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--secreate.emulator.app-url=" + app.url(),
                        "--secreate.emulator.message-retry-delay=50ms",
                        "--secreate.emulator.max-message-retry-delay=200ms");
    }

    private static EmulatorClient client(ConfigurableApplicationContext context) {
        return new EmulatorClient(
                context.getEnvironment().getRequiredProperty("local.server.port", Integer.class),
                context.getBean(EmulatorSettings.class).appToken());
    }

    private static void executionDelay(ConfigurableApplicationContext context, long millis) {
        context.getBean(JdbcClient.class)
                .sql("UPDATE settings SET execution_delay_ms = :delay")
                .param("delay", millis)
                .update();
    }
}
