package secreate.app;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import secreate.app.ApiClient.Reply;

/**
 * Приложение с настоящим PostgreSQL, вызовы только по HTTP. База общая на все тесты, поэтому каждый
 * тест заводит своих пользователей.
 */
@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = "secreate.demo-users=true")
@Import(TestDatabase.class)
public abstract class ApiTest {

    @Autowired protected JdbcClient jdbc;
    @LocalServerPort private int port;

    protected ApiClient anonymous() {
        return new ApiClient(port);
    }

    protected ApiClient initiator() {
        return newUser("INITIATOR");
    }

    protected ApiClient operator() {
        return newUser("OPERATOR");
    }

    protected ApiClient newUser(String role) {
        var login = "user-" + UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO app_user (login, name, role, password_hash)
                        SELECT :login, 'Тест', :role, password_hash
                        FROM app_user WHERE login = 'initiator1'
                        """)
                .param("login", login)
                .param("role", role)
                .update();
        return anonymous().login(login);
    }

    protected static Map<String, Object> form(String subject) {
        var form = new HashMap<String, Object>();
        form.put("kind", "REPAIR");
        form.put("subject", subject);
        form.put("description", "Описание");
        return form;
    }

    protected static Map<String, Object> correction(String subject, UUID previous) {
        var form = form(subject);
        form.put("correctsTaskId", previous.toString());
        return form;
    }

    /** Создаёт задание новой формой. */
    protected static UUID create(ApiClient client, String subject) {
        return id(client.createTask(UUID.randomUUID(), form(subject)).expect(201));
    }

    protected static UUID id(Reply task) {
        return UUID.fromString(task.text("id"));
    }

    protected static Reply card(ApiClient client, UUID task) {
        return client.get("getMyTask", "/api/tasks/" + task);
    }

    /** Отказ внешней системы: сам обмен появится в Я2. */
    protected void reject(UUID task) {
        jdbc.sql(
                        """
                        UPDATE exchange SET delivery = 'REJECTED', rejection_reason = 'Укажите срок'
                        WHERE task_id = ?
                        """)
                .param(task)
                .update();
    }
}
