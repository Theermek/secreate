package secreate.app.tasks;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import secreate.app.api.ApiException;
import secreate.app.api.ApiProblem.FieldError;
import secreate.app.api.Inputs;

/**
 * Заполненная форма. Поля приходят строками, чтобы ответить сразу обо всех ошибках, а не только о
 * первой, на которой остановился разбор JSON.
 */
record NewTask(
        String kind, String subject, String description, String dueDate, String correctsTaskId) {

    /**
     * Разобранная форма.
     *
     * @param errors ошибки, при которых сохранить форму нельзя никогда; прошедший срок сюда не
     *     входит: вчера та же форма могла быть принята
     */
    record Draft(TaskContent content, UUID corrects, List<FieldError> errors) {

        void requireValid(LocalDate today) {
            var all = new ArrayList<>(errors);
            if (content.dueDate() != null && content.dueDate().isBefore(today)) {
                all.add(new FieldError("dueDate", "Срок не может быть раньше сегодняшнего дня"));
            }
            if (!all.isEmpty()) {
                throw ApiException.invalid(all);
            }
        }
    }

    Draft parse() {
        var errors = new ArrayList<FieldError>();
        var content =
                new TaskContent(
                        parseKind(errors),
                        Inputs.text("subject", subject, 200, errors),
                        Inputs.text("description", description, 4000, errors),
                        dueDate == null ? null : Inputs.date("dueDate", dueDate, errors));
        return new Draft(content, parseCorrects(errors), List.copyOf(errors));
    }

    private TaskKind parseKind(List<FieldError> errors) {
        for (var known : TaskKind.values()) {
            if (known.name().equals(kind)) {
                return known;
            }
        }
        errors.add(new FieldError("kind", "Выберите вид работы"));
        return null;
    }

    private UUID parseCorrects(List<FieldError> errors) {
        if (correctsTaskId == null) {
            return null;
        }
        var id = parseUuid(correctsTaskId);
        if (id == null) {
            errors.add(new FieldError("correctsTaskId", "Неверный номер прежнего задания"));
        }
        return id;
    }

    /** null, если это не UUID. {@link UUID#fromString} принимает и «1-1-1-1-1». */
    static UUID parseUuid(String text) {
        return text.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
                ? UUID.fromString(text)
                : null;
    }
}
