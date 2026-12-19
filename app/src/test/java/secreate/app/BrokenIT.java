package secreate.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(ApplicationIT.Database.class)
class BrokenIT {

    @Autowired JdbcClient jdbc;

    @Test
    void failsOnPurpose() {
        assertThat(jdbc.sql("SELECT 1").query(Integer.class).single()).isEqualTo(2);
    }
}
