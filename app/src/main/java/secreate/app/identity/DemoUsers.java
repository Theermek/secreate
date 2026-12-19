package secreate.app.identity;

import java.util.stream.Stream;
import org.flywaydb.core.api.Location;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Добавляет миграцию с демонстрационными пользователями, без настройки её для Flyway нет. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("secreate.demo-users")
class DemoUsers {

    @Bean
    FlywayConfigurationCustomizer demoUsersMigration() {
        return flyway ->
                flyway.locations(
                        Stream.concat(
                                        Stream.of(flyway.getLocations()),
                                        Stream.of(Location.fromPath("classpath:", "db/demo")))
                                .toArray(Location[]::new));
    }
}
