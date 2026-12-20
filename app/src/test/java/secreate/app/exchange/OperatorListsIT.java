package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import secreate.app.ApiClient.Reply;
import secreate.app.exchange.ExternalStub.Answer;
import tools.jackson.databind.JsonNode;

/** Очередь, список обмена и неразобранные сообщения. Ответы сверяются с контрактом (C01). */
class OperatorListsIT extends ExchangeTest {

    private UUID named(String subject, Answer... answers) {
        var task = create(author, subject);
        answer(task, answers);
        return task;
    }

    private JsonNode list(String operationId, String path) {
        return operator.get(operationId, "/api/operator/" + path).expect(200).body();
    }

    private JsonNode group(String kind, String cause) {
        return list("listProblemGroups", "problems/groups")
                .valueStream()
                .filter(group ->
                        group.path("kind").asString().equals(kind)
                                && group.path("cause").asString().equals(cause))
                .findFirst()
                .orElseThrow();
    }

    /** База общая, поэтому свои задания находятся по уникальной теме. */
    @Test
    void queueIsGroupedByKindAndCause() {
        var mark = "Очередь-" + UUID.randomUUID();
        var denied = Answer.problem(403, "FORBIDDEN", "Нет доступа");
        var first = named(mark + " 1", denied);
        work();
        clock.advance(Duration.ofSeconds(1));
        named(mark + " 2", denied);
        named(mark + " 3", Answer.problem(400, "MALFORMED_REQUEST", "Не разобрать"));
        work();

        assertThat(group("DELIVERY_STOPPED", "ACCESS_DENIED").path("count").asLong())
                .isGreaterThanOrEqualTo(2);
        assertThat(group("DELIVERY_STOPPED", "CONTRACT_VIOLATION").path("count").asLong())
                .isPositive();
        var counts =
                list("listProblemGroups", "problems/groups")
                        .valueStream()
                        .map(group -> group.path("count").asLong())
                        .toList();
        assertThat(counts).isSortedAccordingTo((a, b) -> Long.compare(b, a));

        var all = list("listProblems", "problems?q=" + mark);
        assertThat(texts(all.path("items"), "subject")).first().isEqualTo(mark + " 1");
        assertThat(all.path("total").asLong()).isEqualTo(3);
        assertThat(all.path("items").get(0).path("task").path("id").asString())
                .isEqualTo(first.toString());
        var filtered =
                list(
                        "listProblems",
                        "problems?kind=DELIVERY_STOPPED&cause=ACCESS_DENIED&q=" + mark);
        assertThat(texts(filtered.path("items"), "subject"))
                .containsExactly(mark + " 1", mark + " 2");
        var page = list("listProblems", "problems?page=1&size=2&q=" + mark);
        assertThat(page.path("items")).hasSize(1);
        assertThat(page.path("total").asLong()).isEqualTo(3);
    }

    @Test
    void dismissedProblemLeavesTheQueue() {
        var mark = "Снятие-" + UUID.randomUUID();
        var task = named(mark, Answer.retryLater(503, 600), Answer.retryLater(503, 600));
        work();
        workAfter(Duration.ofMinutes(15));
        assertThat(list("listProblems", "problems?q=" + mark).path("items")).hasSize(1);

        dismissed(task, "DELIVERY_DELAYED");

        assertThat(list("listProblems", "problems?q=" + mark).path("items")).isEmpty();
        var summary = list("listExchanges", "exchanges?q=" + mark).path("items").get(0);
        assertThat(summary.path("openProblems")).isEmpty();
    }

    @Test
    void exchangesAreFilteredByDeliveryAndResult() {
        var mark = "Обмен-" + UUID.randomUUID();
        named(mark + " принято");
        var done = named(mark + " готово");
        named(mark + " отвергнуто", Answer.problem(422, "CONTENT_REJECTED", "Укажите срок"));
        named(mark + " остановлено", Answer.problem(401, "UNAUTHORIZED", "Неверный ключ"));
        work();
        receive(done, 2, "SUCCEEDED");

        var all = list("listExchanges", "exchanges?q=" + mark).path("items");
        assertThat(texts(all, "subject"))
                .as("новые сверху")
                .containsExactly(
                        mark + " остановлено",
                        mark + " отвергнуто",
                        mark + " готово",
                        mark + " принято");
        assertThat(texts(all.get(0).path("openProblems"), "")).containsExactly("DELIVERY_STOPPED");
        assertFound(mark, "delivery=REJECTED", " отвергнуто");
        assertFound(mark, "delivery=CONFIRMED&result=NONE", " принято");
        assertFound(mark, "result=SUCCEEDED", " готово");
        assertFound(mark, "result=FAILED");
        var number = all.get(1).path("number").asLong();
        assertThat(texts(list("listExchanges", "exchanges?q=" + number).path("items"), "number"))
                .contains(String.valueOf(number));
    }

    private void assertFound(String mark, String filter, String... endings) {
        var found = list("listExchanges", "exchanges?" + filter + "&q=" + mark).path("items");
        assertThat(texts(found, "subject"))
                .containsExactlyElementsOf(
                        List.of(endings).stream().map(ending -> mark + ending).toList());
    }

    /** Пустое или неизвестное значение фильтра не превращается молча в «показать всё». */
    @Test
    void wrongParametersAreRefused() {
        for (var query : List.of("kind=", "kind=LOST", "cause=X", "cause=", "page=-1", "size=0")) {
            operator.get("listProblems", "/api/operator/problems?" + query)
                    .expect(400, "VALIDATION");
        }
        for (var query : List.of("delivery=", "delivery=queued", "result=", "size=x")) {
            operator.get("listExchanges", "/api/operator/exchanges?" + query)
                    .expect(400, "VALIDATION");
        }
        for (var query : List.of("closed=", "closed=yes", "page=x")) {
            operator.get("listUnprocessedMessages", "/api/operator/unprocessed-messages?" + query)
                    .expect(400, "VALIDATION");
        }
    }

    private Reply close(String id, String reason) {
        return operator.post(
                "closeUnprocessedMessage",
                "/api/operator/unprocessed-messages/" + id + "/close",
                Map.of("reason", reason),
                Map.of());
    }

    @Test
    void unprocessedMessageIsClosedOnceAndKept() {
        var text = "<b>не JSON</b> " + UUID.randomUUID();
        post(text.getBytes(StandardCharsets.UTF_8));
        var message = list("listUnprocessedMessages", "unprocessed-messages").path("items").get(0);
        assertThat(message.path("body").asString()).isEqualTo(text);
        assertThat(message.path("problem").asString()).isEqualTo("UNREADABLE");
        assertThat(message.path("closure").isNull()).isTrue();
        var id = message.path("id").asString();

        close(id, "  ").expect(400, "VALIDATION");
        close(id, "Проверка связи").expect(204);
        close(id, "Ещё раз").expect(409, "STATE_CHANGED");
        close("999999999", "Нет").expect(404, "NOT_FOUND");

        var open = list("listUnprocessedMessages", "unprocessed-messages?closed=false");
        assertThat(texts(open.path("items"), "body")).doesNotContain(text);
        var kept =
                list("listUnprocessedMessages", "unprocessed-messages?closed=true")
                        .path("items")
                        .get(0);
        assertThat(kept.path("body").asString()).isEqualTo(text);
        var closure = kept.path("closure");
        assertThat(closure.path("reason").asString()).isEqualTo("Проверка связи");
        assertThat(closure.path("by").asString())
                .isEqualTo(operator.get("getSession", "/api/session").text("login"));
    }

    @Test
    void initiatorSeesNoOperatorScreens() {
        author.get("listProblemGroups", "/api/operator/problems/groups").expect(403, "FORBIDDEN");
        author.get("listExchanges", "/api/operator/exchanges").expect(403, "FORBIDDEN");
        author.get("listUnprocessedMessages", "/api/operator/unprocessed-messages")
                .expect(403, "FORBIDDEN");
    }
}
