package secreate.app.api;

import java.util.List;
import secreate.app.api.ApiProblem.FieldError;

/** Отказ, который пользователь должен увидеть. Откатывает текущую транзакцию. */
public class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient ApiProblem problem;

    private ApiException(ApiProblem problem) {
        super(problem.code() + ": " + problem.detail());
        this.problem = problem;
    }

    public static ApiException of(ErrorCode code, String detail) {
        return new ApiException(ApiProblem.of(code, detail));
    }

    public static ApiException taskNotFound() {
        return of(ErrorCode.NOT_FOUND, "Задание не найдено");
    }

    public static ApiException keyReused(TaskLink created) {
        return new ApiException(
                new ApiProblem(
                        ErrorCode.KEY_REUSED.status().value(),
                        ErrorCode.KEY_REUSED,
                        "Эта форма уже отправлена с другим содержанием, создано задание № "
                                + created.number(),
                        created,
                        null));
    }

    public static ApiException invalid(List<FieldError> fields) {
        return new ApiException(
                new ApiProblem(
                        ErrorCode.VALIDATION.status().value(),
                        ErrorCode.VALIDATION,
                        "Проверьте заполнение полей",
                        null,
                        List.copyOf(fields)));
    }

    public static ApiException invalid(String field, String message) {
        return invalid(List.of(new FieldError(field, message)));
    }

    public ApiProblem problem() {
        return problem;
    }
}
