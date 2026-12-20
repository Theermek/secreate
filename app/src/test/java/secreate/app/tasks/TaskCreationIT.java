package secreate.app.tasks;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import secreate.app.ApiClient;
import secreate.app.ApiClient.Reply;
import secreate.app.ApiTest;

/** D01, D09 и правила заполнения. */
class TaskCreationIT extends ApiTest {

    @Test
    void createdTaskIsQueuedWithHistory() {
        var client = initiator();

        var task = client.createTask(UUID.randomUUID(), form("  Насос\u00a0")).expect(201);

        assertThat(task.text("subject")).isEqualTo("Насос");
        assertThat(task.text("state")).isEqualTo("SENDING");
        assertThat(task.body().path("actionRequired").asBoolean()).isFalse();
        assertThat(task.body().path("events")).hasSize(1);
        assertThat(task.body().path("events").path(0).path("type").asString()).isEqualTo("CREATED");
        // Намерение отправить записано вместе с заданием.
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT count(*) FROM exchange
                                        WHERE task_id = ? AND delivery = 'QUEUED'
                                          AND next_attempt_at IS NOT NULL
                                        """)
                                .param(id(task))
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    @Test
    void twentySimultaneousRequestsWithOneKeyCreateOneTask() throws Exception {
        var client = initiator();
        var key = UUID.randomUUID();

        var replies = simultaneously(20, i -> client.createTask(key, form("Двойное нажатие")));

        assertThat(replies).extracting(Reply::status).containsOnly(200, 201);
        assertThat(replies).filteredOn(reply -> reply.status() == 201).hasSize(1);
        assertThat(replies).extracting(ApiTest::id).containsOnly(id(replies.getFirst()));
        assertThat(total(client)).isEqualTo(1);
    }

    @Test
    void simultaneousDifferentContentWithOneKeyIsKeyReused() throws Exception {
        var client = initiator();
        var key = UUID.randomUUID();

        var replies = simultaneously(10, i -> client.createTask(key, form("Вариант " + i)));

        var created = replies.stream().filter(reply -> reply.status() == 201).toList();
        assertThat(created).hasSize(1);
        assertThat(replies)
                .filteredOn(reply -> reply.status() != 201)
                .allSatisfy(reply -> {
                    reply.expect(409, "KEY_REUSED");
                    assertThat(reply.body().path("task").path("id").asString())
                            .isEqualTo(created.getFirst().text("id"));
                });
    }

    @Test
    void sameContentWithAnotherKeyIsAnotherTask() {
        var client = initiator();

        assertThat(create(client, "Одинаковые")).isNotEqualTo(create(client, "Одинаковые"));
        assertThat(total(client)).isEqualTo(2);
    }

    /** Ключ уникален только в пределах автора. */
    @Test
    void anotherAuthorMayUseTheSameKey() {
        var key = UUID.randomUUID();

        var first = initiator().createTask(key, form("Ключ")).expect(201);
        var second = initiator().createTask(key, form("Ключ")).expect(201);

        assertThat(id(first)).isNotEqualTo(id(second));
    }

    /** Задание создали вчера, ответ потерялся, повтор пришёл, когда срок уже прошёл. */
    @Test
    void repeatWorksAfterDueDateHasPassed() {
        var client = initiator();
        var key = UUID.randomUUID();
        var form = form("Вчерашнее");
        form.put("dueDate", "2020-01-01");
        client.createTask(key, form).expect(400, "VALIDATION");
        var author = author(create(client, "Чтобы узнать автора"));
        var task = UUID.randomUUID();
        jdbc.sql(
                        """
                        WITH created AS (
                            INSERT INTO task (id, author_id, form_key, operation_id, kind, subject,
                                              description, due_date, created_at)
                            VALUES (:id, :author, :key, gen_random_uuid(), 'REPAIR', 'Вчерашнее',
                                    'Описание', '2020-01-01', '2020-01-01T10:00Z')
                            RETURNING id)
                        INSERT INTO exchange (task_id, alert_since, updated_at)
                        SELECT id, now(), now() FROM created
                        """)
                .param("id", task)
                .param("author", author)
                .param("key", key)
                .update();

        assertThat(id(client.createTask(key, form).expect(200))).isEqualTo(task);
        form.put("dueDate", "не дата");
        client.createTask(key, form).expect(409, "KEY_REUSED");
    }

    @Test
    void reportsAllInvalidFieldsAtOnce() {
        var client = initiator();
        var form = form(" \u00a0 ");
        form.put("kind", "PARTY");
        form.put("description", "я".repeat(4001));
        form.put("dueDate", "2026-02-30");

        var refusal = client.createTask(UUID.randomUUID(), form).expect(400, "VALIDATION");

        assertThat(refusal.body().path("fields"))
                .extracting(field -> field.path("field").asString())
                .containsExactly("kind", "subject", "description", "dueDate");
        assertThat(total(client)).isZero();
    }

    @Test
    void malformedRequestIsValidationError() {
        var client = initiator();
        var key = Map.of("Idempotency-Key", UUID.randomUUID().toString());

        client.postRaw("createTask", "/api/tasks", "{", key).expect(400, "VALIDATION");
        client.postRaw("createTask", "/api/tasks", "null", key).expect(400, "VALIDATION");
        client.post("createTask", "/api/tasks", form("Без ключа"), Map.of())
                .expect(400, "VALIDATION");
        client.post(
                        "createTask",
                        "/api/tasks",
                        form("Ключ"),
                        Map.of("Idempotency-Key", "1-1-1-1-1"))
                .expect(400, "VALIDATION");
    }

    @Test
    void correctionReplacesRejectedTask() {
        var client = initiator();
        var old = create(client, "Отвергнутое");
        reject(old);
        var before = card(client, old);
        assertThat(before.text("state")).isEqualTo("ACTION_REQUIRED");
        assertThat(before.text("explanation")).contains("Укажите срок");
        assertThat(before.body().path("canCorrect").asBoolean()).isTrue();
        assertThat(before.text("correctionReason")).isEqualTo("REJECTED");

        var fresh = client.createTask(UUID.randomUUID(), correction("Новое", old)).expect(201);

        assertThat(fresh.body().path("corrects").path("id").asString()).isEqualTo(old.toString());
        var after = card(client, old);
        assertThat(after.text("state")).isEqualTo("REPLACED");
        assertThat(after.body().path("canCorrect").asBoolean()).isFalse();
        assertThat(after.body().path("correctedBy").path("id").asString())
                .isEqualTo(fresh.text("id"));
        assertThat(after.body().path("events"))
                .extracting(event -> event.path("type").asString())
                .containsExactly("CREATED", "REPLACED");
    }

    @Test
    void onlyOwnRejectedTaskCanBeCorrected() {
        var client = initiator();
        var queued = create(client, "В очереди");
        client.createTask(UUID.randomUUID(), correction("Рано", queued))
                .expect(409, "NOT_CORRECTABLE");

        var foreign = create(initiator(), "Чужое");
        reject(foreign);
        client.createTask(UUID.randomUUID(), correction("Чужое", foreign)).expect(404, "NOT_FOUND");
        client.createTask(UUID.randomUUID(), correction("Нет такого", UUID.randomUUID()))
                .expect(404, "NOT_FOUND");
    }

    /** Та же форма для другого прежнего задания — другое содержание. */
    @Test
    void keyBelongsToOneCorrection() {
        var client = initiator();
        var first = create(client, "Первое");
        var second = create(client, "Второе");
        reject(first);
        reject(second);
        var key = UUID.randomUUID();
        client.createTask(key, correction("Исправление", first)).expect(201);

        client.createTask(key, correction("Исправление", second)).expect(409, "KEY_REUSED");
        client.createTask(key, form("Исправление")).expect(409, "KEY_REUSED");
    }

    @Test
    void simultaneousCorrectionsWithDifferentKeysCreateOne() throws Exception {
        var client = initiator();
        var old = create(client, "Отвергнутое");
        reject(old);

        var replies =
                simultaneously(
                        10, i -> client.createTask(UUID.randomUUID(), correction("Новое", old)));

        assertThat(replies).filteredOn(reply -> reply.status() == 201).hasSize(1);
        assertThat(replies)
                .filteredOn(reply -> reply.status() != 201)
                .allSatisfy(reply -> reply.expect(409, "ALREADY_CORRECTED"));
        assertThat(total(client)).isEqualTo(2);
    }

    @Test
    void simultaneousCorrectionsWithOneKeyGetTheSameTask() throws Exception {
        var client = initiator();
        var old = create(client, "Отвергнутое");
        reject(old);
        var key = UUID.randomUUID();

        var replies = simultaneously(10, i -> client.createTask(key, correction("Новое", old)));

        assertThat(replies).extracting(Reply::status).containsOnly(200, 201);
        assertThat(replies).extracting(ApiTest::id).containsOnly(id(replies.getFirst()));
        assertThat(total(client)).isEqualTo(2);
    }

    private long author(UUID task) {
        return jdbc.sql("SELECT author_id FROM task WHERE id = ?")
                .param(task)
                .query(Long.class)
                .single();
    }

    private static int total(ApiClient client) {
        return client.get("listMyTasks", "/api/tasks").expect(200).body().path("total").asInt();
    }

    private interface Action {
        Reply run(int index);
    }

    /** Все запросы ждут общего старта, чтобы действительно столкнуться. */
    private static List<Reply> simultaneously(int count, Action action) throws Exception {
        var start = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Reply>> running =
                    IntStream.range(0, count)
                            .mapToObj(i ->
                                    threads.submit(
                                            (Callable<Reply>)
                                                    () -> {
                                                        start.await();
                                                        return action.run(i);
                                                    }))
                            .toList();
            start.countDown();
            var replies = new ArrayList<Reply>();
            for (var one : running) {
                replies.add(one.get());
            }
            return replies;
        }
    }
}
