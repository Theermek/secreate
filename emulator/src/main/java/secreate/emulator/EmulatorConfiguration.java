package secreate.emulator;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableScheduling
class EmulatorConfiguration {

    @Bean
    FilterRegistrationBean<AccessFilter> accessFilter(EmulatorSettings settings, JsonMapper json) {
        var registration =
                new FilterRegistrationBean<>(new AccessFilter(settings.appToken(), json));
        registration.addUrlPatterns("/api/*");
        return registration;
    }
}
