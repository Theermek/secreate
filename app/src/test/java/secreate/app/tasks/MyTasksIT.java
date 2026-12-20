package secreate.app.tasks;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import secreate.app.ApiClient;
import secreate.app.ApiClient.Reply;
import secreate.app.ApiTest;

class MyTasksIT extends ApiTest {

    @Test
    void actionRequiredFirstThenNewest() {
        var client = initiator();
        var first = create(client, "Первое");
        var second = create(client, "Второе");
        var third = create(client, "Третье");
        reject(first);

        assertThat(ids(list(client, ""))).containsExactly(first, third, second);
    }

    @Test
    void pagesKeepOrderAndTotal() {
        var client = initiator();
        var first = create(client, "Первое");
        var second = create(client, "Второе");
        var third = create(client, "Третье");

        var start = list(client, "?size=2");
        var rest = list(client, "?size=2&page=1");

        assertThat(ids(start)).containsExactly(third, second);
        assertThat(ids(rest)).containsExactly(first);
        assertThat(rest.body().path("total").asInt()).isEqualTo(3);
        assertThat(ids(list(client, "?page=2147483647&size=100"))).isEmpty();
    }

    @Test
    void filtersBySeveralStates() {
        var client = initiator();
        var sending = create(client, "Отправляется");
        var rejected = create(client, "Отвергнуто");
        reject(rejected);

        assertThat(ids(list(client, "?state=SENDING"))).containsExactly(sending);
        assertThat(ids(list(client, "?state=SENDING&state=ACTION_REQUIRED")))
                .containsExactly(rejected, sending);
        assertThat(ids(list(client, "?state=DONE"))).isEmpty();
    }

    @Test
    void searchesByWholeNumberOrPartOfSubject() {
        var client = initiator();
        var pump = create(client, "Ремонт НАСОСА 50%");
        var other = create(client, "Доставка ёлки_2 c:\\temp");
        var number = card(client, pump).text("number");

        assertThat(ids(search(client, "насос"))).containsExactly(pump);
        assertThat(ids(search(client, " Ёлки "))).containsExactly(other);
        assertThat(ids(search(client, number))).contains(pump);
        // Подстановочные знаки LIKE ищутся как обычные символы.
        assertThat(ids(search(client, "%"))).containsExactly(pump);
        assertThat(ids(search(client, "_"))).containsExactly(other);
        assertThat(ids(search(client, "c:\\"))).containsExactly(other);
        assertThat(ids(search(client, "9".repeat(30)))).isEmpty();
        assertThat(ids(search(client, " "))).hasSize(2);
    }

    @Test
    void foreignTaskLooksMissing() {
        var task = create(initiator(), "Чужое");
        var client = initiator();

        var foreign = card(client, task).expect(404, "NOT_FOUND");
        var missing = card(client, UUID.randomUUID()).expect(404, "NOT_FOUND");
        client.get("getMyTask", "/api/tasks/not-uuid").expect(404, "NOT_FOUND");

        assertThat(foreign.body()).isEqualTo(missing.body());
        assertThat(ids(list(client, ""))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "page=-1",
                "size=0",
                "size=101",
                "size=x",
                "page=99999999999",
                "state=UNKNOWN",
                "state=&state=DONE",
                "state=",
                "page=",
                "size=",
                "q=%00"
            })
    void invalidParametersAreRefused(String query) {
        initiator().get("listMyTasks", "/api/tasks?" + query).expect(400, "VALIDATION");
    }

    @Test
    void tooLongSearchIsRefused() {
        var client = initiator();

        search(client, "я".repeat(200)).expect(200);
        search(client, "я".repeat(201)).expect(400, "VALIDATION");
    }

    private static Reply list(ApiClient client, String query) {
        return client.get("listMyTasks", "/api/tasks" + query);
    }

    private static Reply search(ApiClient client, String text) {
        return list(client, "?q=" + URLEncoder.encode(text, StandardCharsets.UTF_8));
    }

    private static List<UUID> ids(Reply page) {
        return page.expect(200)
                .body()
                .path("items")
                .valueStream()
                .map(item -> UUID.fromString(item.path("id").asString()))
                .toList();
    }
}
