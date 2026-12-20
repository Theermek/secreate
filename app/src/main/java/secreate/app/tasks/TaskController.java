package secreate.app.tasks;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiException;
import secreate.app.api.PageQuery;
import secreate.app.api.PageResult;
import secreate.app.api.TaskSearch;
import secreate.app.identity.CurrentUser;

@RestController
@RequestMapping("/api/tasks")
class TaskController {

    private static final String FORM_KEY = "Idempotency-Key";

    private final TaskCreation creation;
    private final MyTasks tasks;

    TaskController(TaskCreation creation, MyTasks tasks) {
        this.creation = creation;
        this.tasks = tasks;
    }

    @PostMapping
    ResponseEntity<TaskDetails> create(
            @AuthenticationPrincipal CurrentUser user,
            @RequestHeader(FORM_KEY) String formKey,
            @RequestBody NewTask form) {
        var key = NewTask.parseUuid(formKey);
        if (key == null) {
            throw ApiException.invalid(FORM_KEY, "Ключ формы должен быть UUID");
        }
        var outcome = creation.create(user, key, form.parse());
        return ResponseEntity.status(outcome.isNew() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(tasks.get(user, outcome.taskId()));
    }

    @GetMapping
    PageResult<TaskSummary> list(
            @AuthenticationPrincipal CurrentUser user,
            @RequestParam(name = "state", required = false) List<TaskState> states,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String page,
            @RequestParam(required = false) String size) {
        // Одно пустое значение Spring превращает в пустой список, среди нескольких — в null.
        if (states != null && (states.isEmpty() || states.stream().anyMatch(Objects::isNull))) {
            throw ApiException.invalid("state", "Недопустимое значение");
        }
        return tasks.list(
                user,
                states == null ? List.of() : states,
                TaskSearch.of(q),
                PageQuery.of(page, size));
    }

    @GetMapping("/{taskId}")
    TaskDetails get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID taskId) {
        return tasks.get(user, taskId);
    }
}
