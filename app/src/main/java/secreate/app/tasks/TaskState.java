package secreate.app.tasks;

/** Вычисляет представление task_state в БД, здесь только имена. */
enum TaskState {
    SENDING,
    IN_PROGRESS,
    CLARIFYING,
    ACTION_REQUIRED,
    REPLACED,
    DONE,
    FAILED
}
