package secreate.emulator;

/** Тело ошибки по контракту. ProblemDetail не подходит: он добавляет поля, которых там нет. */
record Problem(int status, String code, String detail) {}
