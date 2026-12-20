package secreate.app.report;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.OffsetDateTime;
import java.util.UUID;
import secreate.app.api.PageResult;

/**
 * Ответ getReport из app.openapi.yaml.
 *
 * @param succeeded итоги относятся ко всему периоду, фильтр по результату их не меняет
 * @param underReview сколько из них с нерешённым расхождением
 */
record Report(
        long succeeded,
        long failed,
        long underReview,
        String timeZone,
        @JsonUnwrapped PageResult<Item> tasks) {

    enum Result {
        SUCCEEDED,
        FAILED
    }

    /** Схема ReportItem. */
    record Item(
            UUID taskId,
            long number,
            String subject,
            String kind,
            String author,
            Result result,
            OffsetDateTime resultAt,
            boolean underReview) {}
}
