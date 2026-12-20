package secreate.app.exchange;

import java.time.LocalDate;

/** Содержание операции. Схема одна и для внешней системы, и для карточки оператора. */
record OperationContent(String kind, String subject, String description, LocalDate dueDate) {}
