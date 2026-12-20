package secreate.app.tasks;

import java.time.Instant;
import java.util.UUID;

/** Схема TaskSummary из app.openapi.yaml. */
record TaskSummary(
        UUID id,
        long number,
        TaskKind kind,
        String subject,
        TaskState state,
        boolean underReview,
        boolean actionRequired,
        boolean delayed,
        String explanation,
        Instant createdAt,
        Instant updatedAt) {}
