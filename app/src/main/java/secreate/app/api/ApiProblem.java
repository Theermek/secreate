package secreate.app.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** Схема Problem из app.openapi.yaml. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiProblem(
        int status, ErrorCode code, String detail, TaskLink task, List<FieldError> fields) {

    public record FieldError(String field, String message) {}

    public static ApiProblem of(ErrorCode code, String detail) {
        return new ApiProblem(code.status().value(), code, detail, null, null);
    }
}
