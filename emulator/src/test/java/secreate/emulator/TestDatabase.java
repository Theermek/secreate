package secreate.emulator;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Настоящий PostgreSQL для тестов *IT: {@code @Import(TestDatabase.class)}. */
@TestConfiguration(proxyBeanMethods = false)
public class TestDatabase {

    // Версия та же, что в compose.yaml.
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:18.7-alpine");
    }
}
