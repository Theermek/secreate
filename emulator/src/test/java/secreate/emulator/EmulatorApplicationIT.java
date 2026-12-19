package secreate.emulator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestDatabase.class)
class EmulatorApplicationIT {

    @Autowired JdbcClient jdbc;
    @Autowired EmulatorSettings settings;

    @Test
    void startsAndMigratesRealPostgres() {
        var comment =
                jdbc.sql("SELECT obj_description('public'::regnamespace)")
                        .query(String.class)
                        .single();

        assertThat(comment).startsWith("Эмулятор внешней системы");
    }

    @Test
    void usesDifferentKeysForEachDirection() {
        assertThat(settings.appToken()).isNotEqualTo(settings.externalToken());
    }
}
