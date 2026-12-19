package secreate.app.api;

import java.util.List;

public record PageResult<T>(int page, int size, long total, List<T> items) {

    public static <T> PageResult<T> of(PageQuery query, long total, List<T> items) {
        return new PageResult<>(query.page(), query.size(), total, items);
    }
}
