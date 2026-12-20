package secreate.app.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import secreate.app.exchange.ExternalStub.Answer;

/** Запросы статуса и сигналы по времени: D16, потерянная операция, отличия на карточке. */
class StatusCheckIT extends ExchangeTest {

    private static final Duration CHECK = Duration.ofMinutes(5);

    @Autowired Calls calls;

    private UUID accepted(Answer... later) {
        var task = newTask();
        var answers = new Answer[later.length + 1];
        answers[0] = Answer.state(1, "ACCEPTED");
        System.arraycopy(later, 0, answers, 1, later.length);
        answer(task, answers);
        work();
        return task;
    }

    /** Сообщений нет: результат узнаётся запросом, после него запросы прекращаются. */
    @Test
    void resultIsFoundWithoutMessages() {
        var task = accepted(Answer.state(1, "ACCEPTED"), Answer.state(3, "SUCCEEDED"));
        workAfter(Duration.ofSeconds(29));
        assertThat(checks(task)).isZero();

        workAfter(Duration.ofSeconds(1));
        assertThat(checks(task)).isEqualTo(1);
        assertThat(exchange(task).path("messages")).as("повтор не сохраняется").hasSize(1);
        workAfter(Duration.ofSeconds(59));
        assertThat(checks(task)).isEqualTo(1);
        workAfter(Duration.ofSeconds(1));

        assertThat(checks(task)).isEqualTo(2);
        expectState(task, "DONE");
        workAfter(Duration.ofHours(1));
        assertThat(checks(task)).isEqualTo(2);
        var external = exchange(task).path("external");
        assertThat(external.path("outcome").asString()).isEqualTo("FOUND");
        assertThat(external.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(exchange(task).path("differences")).isEmpty();
    }

    /** Принятую и забытую операцию заново не отправляют: число исполнений неизвестно. */
    @Test
    void forgottenOperationIsNotSentAgain() {
        var task = accepted(Answer.unknownOperation(), Answer.unknownOperation());

        workAfter(CHECK);
        workAfter(CHECK);

        assertThat(submissions(task)).isEqualTo(1);
        assertThat(openProblems(task)).containsExactly("OPERATION_LOST");
        expectDelivery(task, "CONFIRMED");
        expectState(task, "CLARIFYING");
        var card = exchange(task);
        assertThat(card.path("differences")).hasSize(1);
        assertThat(texts(card.path("problems").get(0).path("allowedActions"), ""))
                .containsExactly("DISMISS", "DECLARE_LOST");
        assertThat(texts(card.path("history"), "type"))
                .filteredOn("STATUS_CHECKED"::equals)
                .as("одинаковые ответы пишутся один раз")
                .hasSize(1);

        workAfter(CHECK);
        assertThat(openProblems(task)).isEmpty();
        expectState(task, "IN_PROGRESS");
        assertThat(exchange(task).path("differences")).isEmpty();
    }

    /** Запоздавшее сообщение могло уйти до потери сведений, новое доказывает, что операция есть. */
    @Test
    void onlyFreshMessageFindsForgottenOperation() {
        var task = accepted(Answer.unknownOperation());
        workAfter(CHECK);

        receive(task, 1, "ACCEPTED");
        assertThat(openProblems(task)).containsExactly("OPERATION_LOST");

        receive(task, 2, "IN_PROGRESS");
        assertThat(openProblems(task)).isEmpty();
    }

    /** Пока шёл запрос, пришло сообщение: ответ 404 уже устарел. */
    @Test
    void messageDuringTheCheckOutweighsNotFound() {
        var task = accepted(Answer.unknownOperation());
        clock.advance(CHECK);
        var claim = calls.claimCheck().orElseThrow();
        assertThat(claim.taskId()).isEqualTo(task);
        receive(task, 2, "IN_PROGRESS");

        worker.execute(claim);

        assertThat(openProblems(task)).isEmpty();
    }

    /** Результат пришёл, пока шёл запрос: ответ отстал, но сведениям не противоречит. */
    @Test
    void answerOvertakenByMessageIsNotADifference() {
        for (var late : List.of(Answer.unknownOperation(), Answer.state(2, "IN_PROGRESS"))) {
            var task = accepted(late);
            clock.advance(CHECK);
            var claim = calls.claimCheck().orElseThrow();
            assertThat(claim.taskId()).isEqualTo(task);
            clock.advance(Duration.ofSeconds(1));
            receive(task, 3, "SUCCEEDED");
            clock.advance(Duration.ofSeconds(1));

            worker.execute(claim);

            assertThat(exchange(task).path("differences")).isEmpty();
            assertThat(openProblems(task)).isEmpty();
            expectState(task, "DONE");
        }
    }

    /** Причина задержки — последняя неудача, даже если это был запрос статуса. */
    @Test
    void delayTakesTheCauseOfTheFailedCheck() {
        var task = newTask();
        var denied = Answer.problem(401, "UNAUTHORIZED", "Неверный ключ");
        answer(task, Answer.raw(200, "<html>"), denied, denied);
        work();
        workAfter(Duration.ofMinutes(2));
        assertThat(checks(task)).isEqualTo(1);
        // Следующий запрос ещё не наступил бы, но сигнал уже пора подать.
        jdbc.sql("UPDATE exchange SET next_check_at = NULL WHERE task_id = ?").param(task).update();

        workAfter(Duration.ofMinutes(13));

        assertThat(exchange(task).path("problems").get(0).path("cause").asString())
                .isEqualTo("ACCESS_DENIED");
    }

    @Test
    void notFoundAfterResultIsOnlyADifference() {
        var task = accepted(Answer.unknownOperation());
        receive(task, 3, "SUCCEEDED");
        clock.advance(Duration.ofSeconds(1));
        // После результата статус запрашивает только оператор, его действие появится в Я3.
        jdbc.sql("UPDATE exchange SET next_check_at = :now WHERE task_id = :task")
                .param("now", clock.instant().atOffset(ZoneOffset.UTC))
                .param("task", task)
                .update();

        work();

        assertThat(checks(task)).isEqualTo(1);
        assertThat(openProblems(task)).isEmpty();
        expectState(task, "DONE");
        assertThat(exchange(task).path("differences")).hasSize(1);
        assertThat(texts(exchange(task).path("history"), "type")).contains("STATUS_CHECKED");
    }

    @Test
    void failedChecksAreRecordedOnlyWhenTheCauseChanges() {
        var denied = Answer.problem(401, "UNAUTHORIZED", "Неверный ключ");
        var task = accepted(denied, denied, Answer.retryLater(503, 1));

        workAfter(CHECK);
        workAfter(CHECK);
        workAfter(CHECK);

        assertThat(checks(task)).isEqualTo(3);
        assertThat(openProblems(task)).isEmpty();
        assertThat(texts(exchange(task).path("history"), "type"))
                .filteredOn("STATUS_CHECKED"::equals)
                .hasSize(2);
        assertThat(exchange(task).path("external").path("outcome").asString()).isEqualTo("ERROR");
    }

    /** D16: доставка. */
    @Test
    void deliveryDelayIsSignalledOnceAndClosesItself() {
        var task = newTask();
        answer(task, Answer.retryLater(503, 600), Answer.disconnect());
        work();
        workAfter(Duration.ofSeconds(599));
        assertThat(openProblems(task)).isEmpty();

        workAfter(Duration.ofSeconds(301));
        assertThat(openProblems(task)).containsExactly("DELIVERY_DELAYED");
        // К этому моменту прошла и вторая попытка, после неё неизвестно, дошло ли задание.
        expectState(task, "CLARIFYING");
        assertThat(card(author, task).body().path("delayed").asBoolean()).isTrue();

        workAfter(Duration.ofMinutes(2));
        assertThat(openProblems(task)).isEmpty();
        expectState(task, "IN_PROGRESS");
        assertThat(texts(card(author, task).body().path("events"), "type"))
                .containsExactly("CREATED", "CLARIFYING", "CONFIRMED");
    }

    /** Проблема уже открыта, причина меняется вместе с последней неудачей. */
    @Test
    void causeOfTheDelayIsTheLatestOne() {
        var task = newTask();
        answer(
                task,
                Answer.retryLater(503, 600),
                Answer.retryLater(503, 600),
                Answer.problem(500, "ERROR", "Сбой"));
        work();
        workAfter(Duration.ofMinutes(15));
        assertThat(exchange(task).path("problems").get(0).path("cause").asString())
                .isEqualTo("UNAVAILABLE");
        expectState(task, "SENDING");
        var revision = exchange(task).path("revision").asLong();

        workAfter(Duration.ofMinutes(10));

        assertThat(exchange(task).path("problems").get(0).path("cause").asString())
                .isEqualTo("SERVER_ERROR");
        assertThat(exchange(task).path("revision").asLong()).isEqualTo(revision);
        expectState(task, "CLARIFYING");
        assertThat(texts(card(author, task).body().path("events"), "type"))
                .containsExactly("CREATED", "DELAYED", "CLARIFYING");
    }

    /** D16: результат. Снятая проблема не возвращается, пока длится та же причина. */
    @Test
    void missingResultIsSignalledFromConfirmation() {
        var task = newTask();
        answer(task, Answer.retryLater(503, 600));
        work();
        workAfter(Duration.ofMinutes(14));
        expectDelivery(task, "CONFIRMED");

        workAfter(Duration.ofMinutes(29));
        assertThat(openProblems(task)).as("отсчёт от приёма, а не от создания").isEmpty();
        workAfter(Duration.ofMinutes(1));
        assertThat(openProblems(task)).containsExactly("RESULT_OVERDUE");
        expectState(task, "CLARIFYING");

        dismissed(task, "RESULT_OVERDUE");
        workAfter(Duration.ofMinutes(30));
        assertThat(openProblems(task)).isEmpty();
        assertThat(exchange(task).path("problems")).hasSize(1);

        receive(task, 3, "SUCCEEDED");
        assertThat(texts(exchange(task).path("problems"), "status")).containsExactly("RESOLVED");
        expectState(task, "DONE");
    }
}
