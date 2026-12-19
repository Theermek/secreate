package secreate.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import secreate.app.exchange.ExchangeSettings;
import secreate.contract.OpenApiContract;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestDatabase.class)
class ApplicationIT {

    @Autowired JdbcClient jdbc;
    @Autowired ExchangeSettings exchange;
    @LocalServerPort int port;

    @Test
    void startsAndMigratesRealPostgres() {
        var comment =
                jdbc.sql("SELECT obj_description('public'::regnamespace)")
                        .query(String.class)
                        .single();

        assertThat(comment).startsWith("Основной сервис");
    }

    @Test
    void onlyHealthIsOpenWithoutLogin() throws Exception {
        assertThat(get("/actuator/health").statusCode()).isEqualTo(200);

        var session = get("/api/session");

        assertThat(session.statusCode()).isEqualTo(401);
        OpenApiContract.app().assertResponse("getSession", 401, session.body());
    }

    /** Захват короче тайм-аутов допустил бы две одновременные отправки одного задания. */
    @Test
    void defaultLeaseOutlivesOneCall() {
        assertThat(exchange.lease())
                .isGreaterThan(exchange.connectTimeout().plus(exchange.responseTimeout()));
        assertThat(exchange.deliveryAlertAfter()).isEqualTo(Duration.ofMinutes(15));
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
            return client.send(request, BodyHandlers.ofString());
        }
    }
}
