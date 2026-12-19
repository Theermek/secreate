package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
class EmulatorApplicationIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class Database {

        // Версия та же, что в compose.yaml.
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18.7-alpine");
        }
    }

    @Autowired JdbcClient jdbc;

    @Test
    void startsAndMigratesRealPostgres() {
        var comment =
                jdbc.sql("SELECT obj_description('public'::regnamespace)")
                        .query(String.class)
                        .single();

        assertThat(comment).startsWith("Эмулятор внешней системы");
    }
}
