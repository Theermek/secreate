package secreate.app.tasks;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.util.List;
import secreate.app.api.TaskLink;
import secreate.app.exchange.Delivery;
import secreate.app.exchange.TaskEvent;

/**
 * Схема TaskDetails из app.openapi.yaml.
 *
 * @param correctionReason REJECTED или LOST, если можно создать новое задание вместо этого
 */
record TaskDetails(
        @JsonUnwrapped TaskSummary summary,
        TaskContent content,
        String resultDetails,
        Instant resultAt,
        boolean canCorrect,
        Delivery correctionReason,
        TaskLink corrects,
        TaskLink correctedBy,
        List<Event> events) {

    record Event(Instant at, TaskEvent type, String text) {}
}
