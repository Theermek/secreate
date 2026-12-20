package secreate.app.identity;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import secreate.app.api.ApiProblem;
import secreate.app.api.ErrorCode;
import tools.jackson.databind.json.JsonMapper;

/** Роли из product.md. Новый адрес вне /api закрыт, пока его не откроют здесь. */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    private static final String SESSION = "/api/session";

    private final JsonMapper json;

    SecurityConfiguration(JsonMapper json) {
        this.json = json;
    }

    @Bean
    SecurityFilterChain access(HttpSecurity http, SecurityContextRepository contexts) {
        return http.securityContext(context -> context.securityContextRepository(contexts))
                .authorizeHttpRequests(requests ->
                        requests.requestMatchers("/actuator/health")
                                .permitAll()
                                // Иначе сбой сервера до контроллера выглядел бы как 401.
                                .dispatcherTypeMatchers(DispatcherType.ERROR)
                                .permitAll()
                                .requestMatchers(HttpMethod.POST, SESSION)
                                .permitAll()
                                .requestMatchers("/api/tasks/**")
                                .hasRole(Role.INITIATOR.name())
                                .requestMatchers("/api/operator/**")
                                .hasRole(Role.OPERATOR.name())
                                .requestMatchers("/api/**")
                                .authenticated()
                                .anyRequest()
                                .denyAll())
                .csrf(csrf ->
                        csrf.csrfTokenRepository(csrfCookie())
                                .csrfTokenRequestHandler(eagerToken()))
                .exceptionHandling(errors ->
                        errors.authenticationEntryPoint(
                                        (request, response, cause) -> unauthenticated(response))
                                .accessDeniedHandler((request, response, cause) ->
                                        denied(request, response, cause instanceof CsrfException)))
                // Вход и выход — в SessionController. Иначе каждый 401 создавал бы сессию.
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .build();
    }

    /** Подозрительный адрес отклоняется раньше всех правил, но с телом из контракта. */
    @Bean
    RequestRejectedHandler suspiciousRequests() {
        return (request, response, cause) ->
                write(response, ErrorCode.VALIDATION, "Запрос не разобрать");
    }

    @Bean
    SecurityContextRepository securityContexts() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    AuthenticationManager authentication(Accounts accounts) {
        var provider = new DaoAuthenticationProvider(accounts);
        provider.setPasswordEncoder(PasswordEncoderFactories.createDelegatingPasswordEncoder());
        return new ProviderManager(provider);
    }

    /** Интерфейс читает cookie сам, поэтому она не HttpOnly. Вход её не меняет. */
    private static CookieCsrfTokenRepository csrfCookie() {
        var repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieCustomizer(cookie -> cookie.sameSite("Strict"));
        return repository;
    }

    /** Без имени атрибута cookie выдаётся сразу, в том числе вместе с 401. */
    private static CsrfTokenRequestAttributeHandler eagerToken() {
        var handler = new CsrfTokenRequestAttributeHandler();
        handler.setCsrfRequestAttributeName(null);
        return handler;
    }

    private void unauthenticated(HttpServletResponse response) throws IOException {
        write(response, ErrorCode.UNAUTHENTICATED, "Войдите в систему");
    }

    /** Токен проверяется раньше входа, но без входа ответом всё равно должен быть 401. */
    private void denied(HttpServletRequest request, HttpServletResponse response, boolean csrf)
            throws IOException {
        var login = request.getMethod().equals("POST") && request.getRequestURI().equals(SESSION);
        if (!csrf) {
            write(response, ErrorCode.FORBIDDEN, "Это действие вам недоступно");
        } else if (login || SecurityContextHolder.getContext().getAuthentication() != null) {
            write(response, ErrorCode.CSRF, "Обновите страницу и повторите действие");
        } else {
            unauthenticated(response);
        }
    }

    private void write(HttpServletResponse response, ErrorCode code, String detail)
            throws IOException {
        var problem = ApiProblem.of(code, detail);
        response.setStatus(problem.status());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8);
        response.getWriter().write(json.writeValueAsString(problem));
    }
}
