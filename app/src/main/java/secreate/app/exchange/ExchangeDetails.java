package secreate.app.exchange;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import secreate.app.api.TaskLink;

/** Схема ExchangeDetails из app.openapi.yaml. */
record ExchangeDetails(
        UUID id,
        long number,
        String subject,
        String author,
        Delivery delivery,
        ExternalStatus result,
        List<ProblemKind> openProblems,
        OffsetDateTime createdAt,
        long revision,
        UUID operationId,
        OperationContent content,
        String rejectionReason,
        TaskLink corrects,
        TaskLink correctedBy,
        long appliedVersion,
        Long resultMessageId,
        boolean attemptInProgress,
        OffsetDateTime nextAttemptAt,
        OffsetDateTime nextCheckAt,
        List<Action> allowedActions,
        External external,
        List<String> differences,
        List<TaskProblem> problems,
        List<Attempt> attempts,
        long attemptsTotal,
        List<Message> messages,
        List<HistoryEntry> history) {

    enum Action {
        SEND_NOW,
        CHECK_STATUS
    }

    /** Последний ответ на запрос статуса или сверку. */
    record External(
            ExternalAnswer.Knowledge outcome,
            OffsetDateTime askedAt,
            ExternalStatus status,
            Long version,
            OffsetDateTime occurredAt,
            String details,
            String error) {}

    record Attempt(
            UUID id,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            String initiatedBy,
            ExternalAnswer.Outcome outcome,
            Integer httpStatus,
            String error) {}

    record Message(
            long id,
            MessageSource source,
            OffsetDateTime receivedAt,
            long version,
            ExternalStatus status,
            OffsetDateTime occurredAt,
            String details,
            MessageRules.Disposition disposition) {}

    record HistoryEntry(
            OffsetDateTime at,
            String actor,
            String type,
            String text,
            String reason,
            UUID attemptId,
            Long messageId) {}
}
