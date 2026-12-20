package secreate.emulator;

import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableScheduling
class EmulatorConfiguration {

    @Bean
    AvailabilityFilter availabilityFilter(Modes modes) {
        return new AvailabilityFilter(modes);
    }

    /** Недоступная система не проверяет и ключ, поэтому этот фильтр идёт первым. */
    @Bean
    FilterRegistrationBean<AvailabilityFilter> availability(AvailabilityFilter filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/*");
        registration.setOrder(1);
        return registration;
    }

    @Bean
    FilterRegistrationBean<AccessFilter> accessFilter(
            EmulatorSettings settings, JsonMapper json, Modes modes) {
        var registration =
                new FilterRegistrationBean<>(new AccessFilter(settings.appToken(), json, modes));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(2);
        return registration;
    }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> dropConnections() {
        return factory -> factory.addContextValves(new Connections.DropValve());
    }
}
