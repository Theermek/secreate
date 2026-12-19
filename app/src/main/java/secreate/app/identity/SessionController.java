package secreate.app.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiException;
import secreate.app.api.ApiProblem.FieldError;
import secreate.app.api.ErrorCode;

@RestController
@RequestMapping("/api/session")
class SessionController {

    private final AuthenticationManager authentication;
    private final SecurityContextRepository contexts;

    SessionController(AuthenticationManager authentication, SecurityContextRepository contexts) {
        this.authentication = authentication;
        this.contexts = contexts;
    }

    record Credentials(String login, String password) {

        /** Пароль не должен попасть в журнал. */
        @Override
        public String toString() {
            return "Credentials[" + login + "]";
        }
    }

    record UserView(String login, String name, Role role) {

        static UserView of(CurrentUser user) {
            return new UserView(user.login(), user.name(), user.role());
        }
    }

    @GetMapping
    UserView current(@AuthenticationPrincipal CurrentUser user) {
        return UserView.of(user);
    }

    @PostMapping
    UserView login(
            @RequestBody Credentials credentials,
            HttpServletRequest request,
            HttpServletResponse response) {
        requireFilled(credentials);
        var user = authenticate(credentials);

        // Номер сессии, известный до входа, после него не действует.
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(
                        user, null, Account.authorities(user.role())));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        return UserView.of(user);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        var session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    private CurrentUser authenticate(Credentials credentials) {
        try {
            var account =
                    authentication
                            .authenticate(
                                    UsernamePasswordAuthenticationToken.unauthenticated(
                                            credentials.login(), credentials.password()))
                            .getPrincipal();
            return ((Account) account).user();
        } catch (BadCredentialsException wrong) {
            // Остальные ошибки, например недоступная БД, на неверный пароль не похожи.
            throw ApiException.of(ErrorCode.BAD_CREDENTIALS, "Неверный логин или пароль");
        }
    }

    private static void requireFilled(Credentials credentials) {
        var errors = new ArrayList<FieldError>();
        if (credentials.login() == null) {
            errors.add(new FieldError("login", "Укажите логин"));
        }
        if (credentials.password() == null) {
            errors.add(new FieldError("password", "Укажите пароль"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
    }
}
