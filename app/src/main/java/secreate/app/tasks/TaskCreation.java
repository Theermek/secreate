package secreate.app.tasks;

import java.sql.Types;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import secreate.app.api.ApiException;
import secreate.app.api.ErrorCode;
import secreate.app.api.TaskLink;
import secreate.app.exchange.Exchanges;
import secreate.app.identity.CurrentUser;
import secreate.app.tasks.NewTask.Draft;
import secreate.app.time.AppTime;

/**
 * Создание задания. Повтор той же формы узнаётся по её ключу (решение 020), границы транзакции и
 * защита от гонок — в docs/spec/data.md.
 */
@Service
class TaskCreation {

    private final JdbcClient jdbc;
    private final Exchanges exchanges;
    private final AppTime time;

    TaskCreation(JdbcClient jdbc, Exchanges exchanges, AppTime time) {
        this.jdbc = jdbc;
        this.exchanges = exchanges;
        this.time = time;
    }

    /**
     * @param isNew false, если задание уже было создано этой же формой
     */
    record Outcome(UUID taskId, boolean isNew) {}

    private record Existing(TaskLink link, TaskContent content, UUID corrects) {}

    @Transactional
    public Outcome create(CurrentUser author, UUID formKey, Draft draft) {
        // Ключ первым: повтор получает своё задание, даже если срок в форме уже прошёл.
        var existing = find(author, formKey);
        if (existing.isPresent()) {
            return repeated(existing.get(), draft);
        }
        draft.requireValid(time.today());
        TaskLink previous = null;
        if (draft.corrects() != null) {
            previous = own(author, draft.corrects());
            var delivery = exchanges.lock(previous.id());
            // Пока ждали блокировку, первое нажатие могло уже создать это задание.
            existing = find(author, formKey);
            if (existing.isPresent()) {
                return repeated(existing.get(), draft);
            }
            requireNotCorrected(previous);
            if (!delivery.correctable()) {
                throw ApiException.of(
                        ErrorCode.NOT_CORRECTABLE,
                        "Задание № %d не отвергнуто, создавать его заново не нужно"
                                .formatted(previous.number()));
            }
        }

        var created = insert(author, formKey, draft);
        if (created.isEmpty()) {
            return repeated(find(author, formKey).orElseThrow(), draft);
        }
        var task = created.get();
        var now = time.now();
        if (previous == null) {
            exchanges.open(task.id(), author.login(), "Задание создано", now);
        } else {
            exchanges.open(
                    task.id(),
                    author.login(),
                    "Задание создано вместо № " + previous.number(),
                    now);
            exchanges.replaced(
                    previous.id(),
                    author.login(),
                    "Вместо этого задания создано № " + task.number(),
                    now);
        }
        return new Outcome(task.id(), true);
    }

    private static Outcome repeated(Existing existing, Draft draft) {
        var same =
                draft.errors().isEmpty()
                        && existing.content().equals(draft.content())
                        && Objects.equals(existing.corrects(), draft.corrects());
        if (!same) {
            throw ApiException.keyReused(existing.link());
        }
        return new Outcome(existing.link().id(), false);
    }

    private Optional<Existing> find(CurrentUser author, UUID formKey) {
        return jdbc.sql(
                        """
                        SELECT id, number, kind, subject, description, due_date, corrects_task_id
                        FROM task WHERE author_id = :author AND form_key = :key
                        """)
                .param("author", author.id())
                .param("key", formKey)
                .query((row, index) ->
                        new Existing(
                                new TaskLink(
                                        row.getObject("id", UUID.class), row.getLong("number")),
                                TaskRows.content(row),
                                row.getObject("corrects_task_id", UUID.class)))
                .optional();
    }

    /** Чужое задание неотличимо от несуществующего. */
    private TaskLink own(CurrentUser author, UUID taskId) {
        return jdbc.sql("SELECT id, number FROM task WHERE id = :id AND author_id = :author")
                .param("id", taskId)
                .param("author", author.id())
                .query(TaskLink.class)
                .optional()
                .orElseThrow(ApiException::taskNotFound);
    }

    private void requireNotCorrected(TaskLink previous) {
        jdbc.sql("SELECT number FROM task WHERE corrects_task_id = ?")
                .param(previous.id())
                .query(Long.class)
                .optional()
                .ifPresent(number -> {
                    throw ApiException.of(
                            ErrorCode.ALREADY_CORRECTED,
                            "Вместо задания № %d уже создано № %d"
                                    .formatted(previous.number(), number));
                });
    }

    /**
     * Пусто, если одновременный запрос с тем же ключом успел раньше. INSERT дожидается его конца,
     * поэтому следующее чтение видит созданное им задание.
     */
    private Optional<TaskLink> insert(CurrentUser author, UUID formKey, Draft draft) {
        var content = draft.content();
        return jdbc.sql(
                        """
                        INSERT INTO task (id, author_id, form_key, operation_id, kind, subject,
                                          description, due_date, corrects_task_id, created_at)
                        VALUES (:id, :author, :key, :operation, :kind, :subject,
                                :description, :dueDate, :corrects, :now)
                        ON CONFLICT (author_id, form_key) DO NOTHING
                        RETURNING id, number
                        """)
                .param("id", UUID.randomUUID())
                .param("author", author.id())
                .param("key", formKey)
                .param("operation", UUID.randomUUID())
                .param("kind", content.kind().name())
                .param("subject", content.subject())
                .param("description", content.description())
                .param("dueDate", content.dueDate(), Types.DATE)
                .param("corrects", draft.corrects(), Types.OTHER)
                .param("now", time.now())
                .query(TaskLink.class)
                .optional();
    }
}
