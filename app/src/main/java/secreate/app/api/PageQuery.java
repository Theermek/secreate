package secreate.app.api;

import java.util.ArrayList;
import secreate.app.api.ApiProblem.FieldError;

/** Страница списка. Границы заданы в app.openapi.yaml. */
public record PageQuery(int page, int size) {

    public PageQuery {
        var errors = new ArrayList<FieldError>();
        if (page < 0) {
            errors.add(new FieldError("page", "Не меньше 0"));
        }
        if (size < 1 || size > 100) {
            errors.add(new FieldError("size", "От 1 до 100"));
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }
    }

    public long offset() {
        return (long) page * size;
    }
}
