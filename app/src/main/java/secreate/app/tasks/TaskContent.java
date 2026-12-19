package secreate.app.tasks;

import java.time.LocalDate;

public record TaskContent(TaskKind kind, String subject, String description, LocalDate dueDate) {}
