package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import secreate.app.ApiClient;
import secreate.app.ApiClient.Reply;
import secreate.app.exchange.ExternalStub.Answer;
import tools.jackson.databind.JsonNode;

/** U04, дни отчёта: границы в часовом поясе приложения. Каждый тест берёт свой период. */
@TestPropertySource(properties = "secreate.time-zone=Asia/Bishkek")
class ReportIT extends ExchangeTest {

    /** Результат с датой, которую назвала внешняя система. */
    private UUID finished(ApiClient client, String subject, String status, String at) {
        var task = create(client, subject);
        work();
        receive(task, 3, status, at);
        return task;
    }

    private void receive(UUID task, long version, String status, String at) {
        var body = message(operation(task), version, status).replace("2026-12-20T10:00:00Z", at);
        assertThat(post(body.getBytes(StandardCharsets.UTF_8)).statusCode()).isEqualTo(202);
    }

    private static Reply report(ApiClient client, String query) {
        return client.get("getReport", "/api/report?" + query);
    }

    private static JsonNode period(ApiClient client, String from, String to) {
        return report(client, "from=" + from + "&to=" + to).expect(200).body();
    }

    private static List<String> subjects(JsonNode report) {
        return texts(report.path("items"), "subject");
    }

    /** Бишкек — UTC+6: сутки 10 марта идут с 18:00 9 марта до 18:00 10 марта по UTC. */
    @Test
    void daysFollowTheZoneOfTheApplication() {
        finished(author, "до", "SUCCEEDED", "2025-03-09T17:59:59.999999Z");
        finished(author, "начало", "SUCCEEDED", "2025-03-09T18:00:00Z");
        finished(author, "конец", "SUCCEEDED", "2025-03-10T17:59:59.999999Z");
        finished(author, "после", "SUCCEEDED", "2025-03-10T18:00:00Z");

        var day = period(author, "2025-03-10", "2025-03-10");

        assertThat(subjects(day)).containsExactly("конец", "начало");
        assertThat(day.path("timeZone").asString()).isEqualTo("Asia/Bishkek");
        assertThat(subjects(period(author, "2025-03-09", "2025-03-11")))
                .containsExactly("после", "конец", "начало", "до");
    }

    @Test
    void onlyReceivedResultsAreCounted() {
        finished(author, "выполнено", "SUCCEEDED", "2025-04-01T10:00:00Z");
        finished(author, "не выполнено", "FAILED", "2025-04-02T10:00:00Z");
        var disputed = finished(author, "спорное", "SUCCEEDED", "2025-04-03T10:00:00Z");
        receive(disputed, 4, "FAILED", "2025-04-20T10:00:00Z");
        create(author, "ожидает");
        var rejected = create(author, "отвергнуто");
        answer(rejected, Answer.problem(422, "CONTENT_REJECTED", "Укажите срок"));
        work();
        var lost = create(author, "потеряно");
        work();
        jdbc.sql("UPDATE exchange SET delivery = 'LOST', next_check_at = NULL WHERE task_id = ?")
                .param(lost)
                .update();

        var report = period(author, "2025-04-01", "2025-04-30");

        assertThat(report.path("succeeded").asLong()).isEqualTo(2);
        assertThat(report.path("failed").asLong()).isEqualTo(1);
        assertThat(report.path("underReview").asLong()).isEqualTo(1);
        assertThat(subjects(report)).containsExactly("спорное", "не выполнено", "выполнено");
        assertThat(report.path("items").get(0).path("underReview").asBoolean()).isTrue();
        assertThat(report.path("items").get(0).path("result").asString()).isEqualTo("SUCCEEDED");
        assertThat(subjects(period(author, "2000-01-01", "9999-12-31")))
                .doesNotContain("ожидает", "отвергнуто", "потеряно");
    }

    /** Фильтр и страницы меняют список, но не итоги. */
    @Test
    void filterLimitsOnlyTheList() {
        for (var day : List.of("01", "02", "03")) {
            finished(author, "успех " + day, "SUCCEEDED", "2025-05-" + day + "T10:00:00Z");
        }
        finished(author, "неудача", "FAILED", "2025-05-04T10:00:00Z");
        var dates = "from=2025-05-01&to=2025-05-31";

        var failed = report(author, dates + "&result=FAILED").expect(200).body();
        assertThat(subjects(failed)).containsExactly("неудача");
        assertThat(failed.path("total").asLong()).isEqualTo(1);
        assertThat(failed.path("succeeded").asLong()).isEqualTo(3);

        var second = report(author, dates + "&result=SUCCEEDED&page=1&size=2").expect(200).body();
        assertThat(subjects(second)).containsExactly("успех 01");
        assertThat(second.path("total").asLong()).isEqualTo(3);
        assertThat(second.path("failed").asLong()).isEqualTo(1);
    }

    @Test
    void initiatorSeesOnlyOwnTasksAndOperatorSeesAll() {
        var other = initiator();
        finished(author, "своё", "SUCCEEDED", "2025-06-01T10:00:00Z");
        finished(other, "чужое", "FAILED", "2025-06-02T10:00:00Z");

        var own = period(author, "2025-06-01", "2025-06-30");
        assertThat(subjects(own)).containsExactly("своё");
        assertThat(own.path("failed").asLong()).isZero();

        var all = period(operator, "2025-06-01", "2025-06-30");
        assertThat(subjects(all)).containsExactly("чужое", "своё");
        assertThat(all.path("failed").asLong()).isEqualTo(1);
        report(anonymous(), "from=2025-06-01&to=2025-06-30").expect(401, "UNAUTHENTICATED");
    }

    @Test
    void wrongParametersAreRefused() {
        for (var query :
                List.of(
                        "",
                        "from=2025-01-01",
                        "from=&to=2025-01-01",
                        "from=2025-02-30&to=2025-03-01",
                        "from=2025-01-02&to=2025-01-01",
                        "from=01.01.2025&to=2025-03-01",
                        "from=2025-01-01&to=2025-01-01&result=",
                        "from=2025-01-01&to=2025-01-01&result=NONE",
                        "from=2025-01-01&to=2025-01-01&size=101")) {
            report(author, query).expect(400, "VALIDATION");
        }
        var both = report(author, "").raw().body();
        assertThat(both).contains("\"from\"", "\"to\"");
    }
}
