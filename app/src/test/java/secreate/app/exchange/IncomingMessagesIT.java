package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import secreate.app.exchange.ExternalStub.Answer;
import secreate.contract.OpenApiContract;

/** Входящие сообщения: D04, D10, D18 и их действие на проблемы. */
class IncomingMessagesIT extends ExchangeTest {

    private record Sent(long version, String status) {}

    private record Kept(String problem, byte[] body) {}

    /** D04: все 24 порядка прихода одного набора. */
    @Test
    void conflictDoesNotDependOnTheOrder() {
        var set =
                List.of(
                        new Sent(1, "ACCEPTED"),
                        new Sent(2, "IN_PROGRESS"),
                        new Sent(3, "SUCCEEDED"),
                        new Sent(4, "FAILED"));
        for (var order : permutations(set)) {
            var task = newTask();
            order.forEach(sent -> receive(task, sent.version(), sent.status()));

            assertThat(openProblems(task)).as("%s", order).containsExactly("RESULT_CONFLICT");
            var first =
                    order.stream().filter(sent -> sent.version() >= 3).findFirst().orElseThrow();
            assertThat(exchange(task).path("result").asString()).isEqualTo(first.status());
            assertThat(card(author, task).body().path("underReview").asBoolean()).isTrue();
        }
    }

    @Test
    void repeatedMessageIsOneTransition() {
        var task = newTask();
        receive(task, 3, "SUCCEEDED");
        var revision = exchange(task).path("revision").asLong();

        receive(task, 3, "SUCCEEDED");
        receive(task, 1, "ACCEPTED");

        var card = exchange(task);
        assertThat(texts(card.path("messages"), "disposition"))
                .containsExactly("STALE", "DUPLICATE", "APPLIED");
        assertThat(card.path("revision").asLong()).isEqualTo(revision);
        assertThat(texts(card(author, task).body().path("events"), "type"))
                .containsExactly("CREATED", "CONFIRMED", "SUCCEEDED");
        work();
        assertThat(submissions(task)).as("сообщение доказало приём").isZero();
    }

    @Test
    void resultKeepsTheFirstTextAndDate() {
        var task = newTask();
        receive(task, 3, "FAILED");
        var first = card(author, task);
        receive(task, 5, "FAILED");

        assertThat(card(author, task).text("resultAt")).isEqualTo(first.text("resultAt"));
        assertThat(card(author, task).text("resultDetails")).isEqualTo("Подробности FAILED");
        assertThat(exchange(task).path("appliedVersion").asLong()).isEqualTo(5);
        assertThat(openProblems(task)).isEmpty();
    }

    /** D10. */
    @Test
    void unreadableBodiesAreKeptAsTheyCame() {
        var huge = new byte[IncomingMessages.MAX_BODY * 50];
        Arrays.fill(huge, (byte) 'x');
        var zeroInText =
                message(UUID.randomUUID(), 1, "ACCEPTED").replace("Подробности", "\\u0000");
        var withoutId = ExternalStub.stateBody(UUID.randomUUID(), 1, "ACCEPTED");

        expectKept(new byte[] {'{', 0, '}'}, "UNREADABLE");
        expectKept(new byte[] {'"', (byte) 0xC3, (byte) 0x28, '"'}, "UNREADABLE");
        expectKept(new byte[0], "UNREADABLE");
        expectKept(zeroInText.getBytes(StandardCharsets.UTF_8), "UNREADABLE");
        expectKept(withoutId.getBytes(StandardCharsets.UTF_8), "UNREADABLE");
        expectKept(huge, "TOO_LARGE");
        expectKept(
                message(UUID.randomUUID(), 1, "ACCEPTED").getBytes(StandardCharsets.UTF_8),
                "UNKNOWN_OPERATION");
    }

    /** D10: сервер не должен разобрать тело раньше контроллера, каким бы ни был его тип. */
    @Test
    void bodyIsKeptWhateverItsType() {
        var body = "a=1&b=2".getBytes(StandardCharsets.UTF_8);
        for (var type :
                List.of(
                        "multipart/form-data; boundary=x",
                        "application/x-www-form-urlencoded",
                        "text/plain; charset=unknown")) {
            var response = post(body, "Bearer " + settings.externalToken(), type);

            assertThat(response.statusCode()).as(type).isEqualTo(202);
            assertThat(kept().getLast().body()).as(type).isEqualTo(body);
        }
    }

    /** 202 означает «сохранено»: пока записать нельзя, внешняя система должна повторять. */
    @Test
    void messageThatCannotBeSavedIsAskedForAgain() {
        var task = newTask();
        var message = message(operation(task), 3, "SUCCEEDED").getBytes(StandardCharsets.UTF_8);
        jdbc.sql("ALTER TABLE external_message RENAME TO external_message_away").update();
        try {
            var refused = post(message);

            assertThat(refused.statusCode()).isEqualTo(503);
            OpenApiContract.external().assertResponse("receiveMessage", refused);
        } finally {
            jdbc.sql("ALTER TABLE external_message_away RENAME TO external_message").update();
        }
        expectDelivery(task, "QUEUED");

        assertThat(post(message).statusCode()).isEqualTo(202);
        expectState(task, "DONE");
    }

    /** D10: ровно 64 КБ ещё помещаются. */
    @Test
    void messageOfExactlyTheLimitIsApplied() {
        var task = newTask();
        var message = message(operation(task), 1, "ACCEPTED").getBytes(StandardCharsets.UTF_8);
        var padded = Arrays.copyOf(message, IncomingMessages.MAX_BODY);
        Arrays.fill(padded, message.length, padded.length, (byte) ' ');

        assertThat(post(padded).statusCode()).isEqualTo(202);

        expectDelivery(task, "CONFIRMED");
    }

    /** D18. */
    @Test
    void wrongKeySavesNothing() {
        var task = newTask();
        var message = message(operation(task), 3, "SUCCEEDED").getBytes(StandardCharsets.UTF_8);
        var before = kept().size();

        for (var key :
                Arrays.asList(null, "Bearer wrong", "Bearer " + settings.appToken(), "Bearer ")) {
            for (var body : List.of(message, new byte[] {1})) {
                var response = post(body, key);
                assertThat(response.statusCode()).isEqualTo(401);
                OpenApiContract.external().assertResponse("receiveMessage", response);
            }
        }

        assertThat(kept()).hasSize(before);
        assertThat(exchange(task).path("messages")).isEmpty();
        expectDelivery(task, "QUEUED");
    }

    @Test
    void acceptedMessageAnswersWithTheContract() {
        var task = newTask();
        var message = message(operation(task), 1, "ACCEPTED").getBytes(StandardCharsets.UTF_8);

        OpenApiContract.external().assertResponse("receiveMessage", post(message));
    }

    /** Отвергнутое задание исправили, а прежнее неожиданно приняли: возможна двойная работа. */
    @Test
    void acceptanceAfterRejectionWarnsAboutTheNewTask() {
        var task = newTask();
        answer(task, Answer.problem(422, "DUE_DATE_REQUIRED", "Нет"));
        work();
        var next =
                created(author.createTask(UUID.randomUUID(), correction("Заново", task)))
                        .body()
                        .path("number")
                        .asLong();

        receive(task, 1, "ACCEPTED");

        expectDelivery(task, "CONFIRMED");
        assertThat(openProblems(task)).containsExactly("UNEXPECTED_MESSAGE");
        var card = exchange(task);
        assertThat(card.path("correctedBy").path("number").asLong()).isEqualTo(next);
        assertThat(texts(card.path("history"), "text"))
                .anyMatch(text -> text.contains("№ " + next) && text.contains("дважды"));
    }

    @Test
    void messageResumesStoppedDelivery() {
        var task = newTask();
        answer(task, Answer.problem(409, "CONTENT_MISMATCH", "Другое содержание"));
        work();
        assertThat(openProblems(task)).containsExactly("DELIVERY_STOPPED");

        receive(task, 2, "IN_PROGRESS");

        expectDelivery(task, "CONFIRMED");
        assertThat(openProblems(task)).isEmpty();
    }

    /** Решение 019: неудача после снятия с контроля не должна пройти незамеченной. */
    @Test
    void failureAfterDismissalReturnsToOperator() {
        var task = newTask();
        answer(task, Answer.problem(403, "UNAUTHORIZED", "Нет"));
        work();
        // Снять можно не всякую проблему, поэтому вид меняется вместе со снятием.
        jdbc.sql("UPDATE problem SET kind = 'DELIVERY_DELAYED' WHERE task_id = ?")
                .param(task)
                .update();
        dismissed(task, "DELIVERY_DELAYED");

        receive(task, 3, "FAILED");

        assertThat(openProblems(task)).containsExactly("UNEXPECTED_MESSAGE");
        expectState(task, "FAILED");
    }

    private void expectKept(byte[] body, String problem) {
        var response = post(body);
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(kept().getLast().problem()).isEqualTo(problem);
        assertThat(kept().getLast().body())
                .isEqualTo(Arrays.copyOf(body, Math.min(body.length, IncomingMessages.MAX_BODY)));
    }

    private List<Kept> kept() {
        return jdbc.sql("SELECT problem, body FROM unprocessed_message ORDER BY id")
                .query((row, index) -> new Kept(row.getString("problem"), row.getBytes("body")))
                .list();
    }

    private static <T> List<List<T>> permutations(List<T> items) {
        if (items.isEmpty()) {
            return List.of(List.of());
        }
        var result = new ArrayList<List<T>>();
        for (var first : items) {
            var rest = new ArrayList<>(items);
            rest.remove(first);
            for (var tail : permutations(rest)) {
                var order = new ArrayList<T>();
                order.add(first);
                order.addAll(tail);
                result.add(order);
            }
        }
        return result;
    }
}
