package secreate.app.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import secreate.app.ApiTest;

class SessionIT extends ApiTest {

    @Autowired Flyway flyway;

    @Test
    void demoUsersLogInAndSeeTheirRole() {
        for (var login : List.of("initiator1", "initiator2", "operator1", "operator2")) {
            var client = anonymous().login(login);

            var user = client.get("getSession", "/api/session").expect(200);

            assertThat(user.text("login")).isEqualTo(login);
            assertThat(user.text("role"))
                    .isEqualTo(login.startsWith("initiator") ? "INITIATOR" : "OPERATOR");
        }
    }

    /** Демонстрационных пользователей выключили на базе, где они уже созданы. */
    @Test
    void startsWithoutDemoMigrationAfterItWasApplied() {
        var withoutDemo =
                Flyway.configure()
                        .configuration(flyway.getConfiguration())
                        .locations("classpath:db/migration")
                        .load();

        assertThat(withoutDemo.validateWithResult().validationSuccessful).isTrue();
    }

    @Test
    void wrongPasswordAndUnknownLoginLookTheSame() {
        var client = anonymous();
        client.get("getSession", "/api/session").expect(401, "UNAUTHENTICATED");

        var wrong = client.login("initiator1", "не тот").expect(401, "BAD_CREDENTIALS");
        var unknown = client.login("нет такого", "demo").expect(401, "BAD_CREDENTIALS");
        client.login("\0", "demo").expect(401, "BAD_CREDENTIALS");
        client.login("initiator1", "demo".repeat(50)).expect(401, "BAD_CREDENTIALS");

        assertThat(wrong.body()).isEqualTo(unknown.body());
        client.get("getSession", "/api/session").expect(401);
    }

    @Test
    void malformedLoginIsValidationError() {
        var client = anonymous();
        client.get("getSession", "/api/session");

        client.postRaw("login", "/api/session", "{", Map.of()).expect(400, "VALIDATION");
        var empty = client.postRaw("login", "/api/session", "{}", Map.of());

        assertThat(empty.expect(400, "VALIDATION").body().path("fields")).hasSize(2);
    }

    @Test
    void sessionIsReplacedOnLoginAndDeadAfterLogout() {
        var client = anonymous().login("initiator1");
        var first = client.cookie("JSESSIONID").orElseThrow();

        var login = client.login("initiator2", "demo").expect(200);

        assertThat(client.cookie("JSESSIONID").orElseThrow()).isNotEqualTo(first);
        assertThat(login.raw().headers().allValues("Set-Cookie"))
                .filteredOn(cookie -> cookie.startsWith("JSESSIONID"))
                .singleElement()
                .asString()
                .contains("HttpOnly", "SameSite=Strict");
        client.delete("logout", "/api/session").expect(204);
        client.get("getSession", "/api/session").expect(401);
    }

    @Test
    void changesRequireCsrfToken() {
        var client = initiator();
        client.forgetCookie("XSRF-TOKEN");

        client.createTask(UUID.randomUUID(), form("Без токена")).expect(403, "CSRF");
        client.login("initiator1", "demo").expect(200);

        var stranger = anonymous();
        stranger.login("initiator1", "demo").expect(403, "CSRF");
    }

    /** Без входа ответ 401 важнее отсутствующего токена. */
    @Test
    void everythingElseRequiresLogin() {
        var fresh = anonymous();
        fresh.createTask(UUID.randomUUID(), form("Без входа")).expect(401, "UNAUTHENTICATED");
        // Токен уже выдан вместе с 401.
        assertThat(fresh.cookie("XSRF-TOKEN")).isPresent();
        fresh.createTask(UUID.randomUUID(), form("Без входа")).expect(401, "UNAUTHENTICATED");
        fresh.delete("logout", "/api/session").expect(401, "UNAUTHENTICATED");
        fresh.get("listMyTasks", "/api/tasks").expect(401, "UNAUTHENTICATED");
        fresh.get("listProblems", "/api/operator/problems").expect(401, "UNAUTHENTICATED");
    }

    @Test
    void addressesOutsideTheApiStayClosed() {
        var client = initiator();

        assertThat(client.status("/api/unknown")).isEqualTo(404);
        assertThat(client.status("/actuator/env")).isEqualTo(403);
        assertThat(client.status("/error")).isEqualTo(403);
        // Отклонён до контроллера, вход ни при чём.
        client.get("listMyTasks", "/api/tasks;a=b").expect(400, "VALIDATION");
    }

    @Test
    void rolesDoNotMix() {
        var task = create(initiator(), "Чужая роль");
        var operator = operator();

        operator.get("listMyTasks", "/api/tasks").expect(403, "FORBIDDEN");
        card(operator, task).expect(403, "FORBIDDEN");
        operator.createTask(UUID.randomUUID(), form("Оператор")).expect(403, "FORBIDDEN");
        initiator().get("listProblems", "/api/operator/problems").expect(403, "FORBIDDEN");
    }
}
