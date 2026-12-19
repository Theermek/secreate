package secreate.app.tasks;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import secreate.app.ApiClient;
import secreate.app.ApiTest;

/** D06: каждая строка таблицы «Что видит инициатор» из states.md. */
class TaskStateIT extends ApiTest {

    private ApiClient client;
    private UUID task;

    @BeforeEach
    void createTask() {
        client = initiator();
        task = create(client, "Состояние");
    }

    @Test
    void succeeded() {
        result("SUCCEEDED");

        expect("DONE", false, false);
    }

    @Test
    void failedShowsReasonFromExternalSystem() {
        result("FAILED");

        expect("FAILED", false, false);
        assertThat(card(client, task).text("explanation")).contains("Подробности");
    }

    /** Результат важнее любых проблем, нерешённое расхождение только помечает его. */
    @Test
    void conflictMarksResultAsUnderReview() {
        result("SUCCEEDED");
        problem("RESULT_CONFLICT", "OPEN");
        problem("RESULT_OVERDUE", "OPEN");
        expect("DONE", false, true);

        jdbc.sql("UPDATE problem SET status = 'RESOLVED', resolved_at = now() WHERE task_id = ?")
                .param(task)
                .update();
        expect("DONE", false, false);
    }

    @Test
    void rejectedAndLostNeedAction() {
        reject(task);
        expect("ACTION_REQUIRED", false, false);

        delivery("LOST");
        expect("ACTION_REQUIRED", false, false);
        var card = card(client, task);
        assertThat(card.text("correctionReason")).isEqualTo("LOST");
        assertThat(card.text("explanation")).contains("исполнена ли работа — неизвестно");
    }

    @Test
    void lostWithNewTaskIsReplacedUntilOperationIsFound() {
        delivery("LOST");
        client.createTask(UUID.randomUUID(), correction("Заново", task)).expect(201);
        expect("REPLACED", false, false);

        delivery("CONFIRMED");
        expect("IN_PROGRESS", false, false);
    }

    @Test
    void confirmed() {
        delivery("CONFIRMED");

        expect("IN_PROGRESS", false, false);
    }

    /** Снятие с контроля не меняет того, что видит инициатор. */
    @Test
    void confirmedWithOverdueOrLostOperationIsClarified() {
        delivery("CONFIRMED");
        problem("RESULT_OVERDUE", "DISMISSED");
        expect("CLARIFYING", false, false);
        resolveProblems();
        expect("IN_PROGRESS", false, false);

        problem("OPERATION_LOST", "OPEN");
        expect("CLARIFYING", false, false);
    }

    @Test
    void queuedIsSendingEvenAfterUncertainAttempt() {
        expect("SENDING", false, false);

        attempt("UNKNOWN");
        expect("SENDING", false, false);
    }

    @Test
    void delayedAfterUncertainAttemptIsClarified() {
        problem("DELIVERY_DELAYED", "DISMISSED");
        attempt("NOT_DELIVERED");
        expect("SENDING", true, false);
        assertThat(card(client, task).text("explanation")).contains("создавать заново не нужно");

        attempt("UNREADABLE");
        expect("CLARIFYING", true, false);
    }

    @Test
    void stoppedAfterUncertainAttemptIsClarified() {
        delivery("STOPPED");
        attempt("STOPPED");
        expect("SENDING", true, false);

        attempt("UNKNOWN");
        expect("CLARIFYING", true, false);
    }

    private void expect(String state, boolean delayed, boolean underReview) {
        var card = card(client, task).expect(200);
        assertThat(card.text("state")).isEqualTo(state);
        assertThat(card.body().path("delayed").asBoolean()).isEqualTo(delayed);
        assertThat(card.body().path("underReview").asBoolean()).isEqualTo(underReview);
        assertThat(card.body().path("actionRequired").asBoolean())
                .isEqualTo(state.equals("ACTION_REQUIRED"));
    }

    private void delivery(String delivery) {
        jdbc.sql("UPDATE exchange SET delivery = ? WHERE task_id = ?")
                .params(delivery, task)
                .update();
    }

    private void result(String result) {
        jdbc.sql(
                        """
                        WITH message AS (
                            INSERT INTO external_message (task_id, source, version, status,
                                occurred_at, received_at, details, disposition)
                            VALUES (:task, 'MESSAGE', 3, :result, now(), now(), 'Подробности',
                                'APPLIED')
                            RETURNING id)
                        UPDATE exchange SET delivery = 'CONFIRMED', result = :result,
                            result_message_id = message.id, result_at = now(), applied_version = 3
                        FROM message WHERE task_id = :task
                        """)
                .param("task", task)
                .param("result", result)
                .update();
    }

    private void problem(String kind, String status) {
        var dismissed = status.equals("DISMISSED");
        jdbc.sql(
                        """
                        INSERT INTO problem (task_id, kind, status, opened_at, dismissed_by,
                            dismissed_at, dismissal_reason, known_delivery)
                        VALUES (:task, :kind, :status, now(), :by,
                            CASE WHEN :by IS NOT NULL THEN now() END, :by, :by)
                        """)
                .param("task", task)
                .param("kind", kind)
                .param("status", status)
                .param("by", dismissed ? "operator1" : null, java.sql.Types.VARCHAR)
                .update();
    }

    private void resolveProblems() {
        jdbc.sql("UPDATE problem SET status = 'RESOLVED', resolved_at = now() WHERE task_id = ?")
                .param(task)
                .update();
    }

    private void attempt(String outcome) {
        jdbc.sql(
                        """
                        INSERT INTO attempt (id, task_id, number, started_at, finished_at,
                            initiated_by, outcome)
                        SELECT gen_random_uuid(), :task, count(*) + 1, now(), now(), 'AUTO', :outcome
                        FROM attempt WHERE task_id = :task
                        """)
                .param("task", task)
                .param("outcome", outcome)
                .update();
    }
}
