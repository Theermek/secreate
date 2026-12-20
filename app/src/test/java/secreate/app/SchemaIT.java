package secreate.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** D08 и ограничения, которые не даёт обойти сама БД. */
class SchemaIT extends ApiTest {

    private UUID task;

    @BeforeEach
    void createTask() {
        task = create(initiator(), "Ограничения");
    }

    @Test
    void historyCannotBeChangedOrDeleted() {
        refuses("UPDATE history SET text = 'иначе' WHERE task_id = '%s'", "не меняются");
        refuses("DELETE FROM history WHERE task_id = '%s'", "не меняются");
        refuses("TRUNCATE history", "не меняются");

        assertThat(
                        jdbc.sql("SELECT text FROM history WHERE task_id = ?")
                                .param(task)
                                .query(String.class)
                                .list())
                .containsExactly("Задание создано");
    }

    @Test
    void taskContentCannotBeChanged() {
        refuses("UPDATE task SET subject = 'иначе' WHERE id = '%s'", "не меняются");
    }

    @Test
    void resultRequiresMessageOfTheSameTaskAndStatus() {
        var other = create(initiator(), "Другое");
        var foreign = message(other, "SUCCEEDED");
        var failed = message(task, "FAILED");

        refuses(
                "UPDATE exchange SET delivery = 'CONFIRMED', result = 'SUCCEEDED'"
                        + " WHERE task_id = '%s'",
                "check");
        for (var id : new long[] {foreign, failed}) {
            refuses(
                    "UPDATE exchange SET delivery = 'CONFIRMED', result = 'SUCCEEDED',"
                            + " result_at = now(), result_message_id = "
                            + id
                            + " WHERE task_id = '%s'",
                    "foreign key");
        }
    }

    @Test
    void oneUnresolvedProblemOfEachKind() {
        var insert =
                "INSERT INTO problem (task_id, kind, opened_at)"
                        + " VALUES ('%s', 'DELIVERY_DELAYED', now())";
        jdbc.sql(insert.formatted(task)).update();

        refuses(insert, "problem_one_unresolved");
        jdbc.sql("UPDATE problem SET status = 'RESOLVED', resolved_at = now() WHERE task_id = ?")
                .param(task)
                .update();
        jdbc.sql(insert.formatted(task)).update();
    }

    private long message(UUID owner, String status) {
        return jdbc.sql(
                        """
                        INSERT INTO external_message (task_id, source, version, status, occurred_at,
                            received_at, disposition)
                        VALUES (?, 'MESSAGE', 3, ?, now(), now(), 'APPLIED') RETURNING id
                        """)
                .params(owner, status)
                .query(Long.class)
                .single();
    }

    private void refuses(String sql, String reason) {
        assertThatThrownBy(() -> jdbc.sql(sql.formatted(task)).update())
                .hasMessageContaining(reason);
    }
}
