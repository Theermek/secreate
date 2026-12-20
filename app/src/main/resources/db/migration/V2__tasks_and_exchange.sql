-- Таблицы из docs/spec/data.md. Правила состояний — в docs/spec/states.md.

CREATE FUNCTION forbid_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Строки таблицы % не меняются и не удаляются', TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END
$$;

CREATE TABLE app_user (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    login         text NOT NULL UNIQUE,
    name          text NOT NULL,
    role          text NOT NULL CHECK (role IN ('INITIATOR', 'OPERATOR')),
    password_hash text NOT NULL
);

CREATE TABLE task (
    id               uuid PRIMARY KEY,
    number           bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    author_id        bigint NOT NULL REFERENCES app_user,
    form_key         uuid NOT NULL,
    operation_id     uuid NOT NULL UNIQUE,
    kind             text NOT NULL CHECK (kind IN ('REPAIR', 'DELIVERY', 'DOCUMENT_CHECK')),
    subject          text NOT NULL CHECK (char_length(subject) BETWEEN 1 AND 200),
    description      text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 4000),
    due_date         date,
    corrects_task_id uuid UNIQUE REFERENCES task CHECK (corrects_task_id <> id),
    created_at       timestamptz NOT NULL,
    UNIQUE (author_id, form_key)
);
CREATE INDEX task_by_author ON task (author_id, number);

CREATE TRIGGER task_is_immutable
    BEFORE UPDATE OR DELETE ON task
    FOR EACH ROW EXECUTE FUNCTION forbid_change();

CREATE TABLE attempt (
    id           uuid PRIMARY KEY,
    task_id      uuid NOT NULL REFERENCES task,
    number       integer NOT NULL CHECK (number >= 1),
    started_at   timestamptz NOT NULL,
    finished_at  timestamptz,
    initiated_by text NOT NULL,
    outcome      text CHECK (outcome IN
        ('CONFIRMED', 'REJECTED', 'NOT_DELIVERED', 'UNKNOWN', 'UNREADABLE', 'STOPPED')),
    cause        text CHECK (cause IN
        ('CONNECTION_FAILED', 'TIMEOUT', 'UNAVAILABLE', 'SERVER_ERROR', 'UNREADABLE_RESPONSE',
         'ACCESS_DENIED', 'CONTRACT_VIOLATION', 'NONE')),
    http_status  integer,
    error        text,
    UNIQUE (task_id, number),
    UNIQUE (task_id, id),
    CHECK ((outcome IS NULL) = (finished_at IS NULL))
);
-- Для представления task_state: при долгом сбое попыток у задания тысячи.
CREATE INDEX attempt_uncertain ON attempt (task_id) WHERE outcome IN ('UNKNOWN', 'UNREADABLE');

CREATE TABLE external_message (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id     uuid NOT NULL REFERENCES task,
    source      text NOT NULL CHECK (source IN
        ('MESSAGE', 'SUBMIT_RESPONSE', 'STATUS_CHECK', 'RECONCILIATION')),
    version     bigint NOT NULL CHECK (version >= 1),
    status      text NOT NULL CHECK (status IN
        ('ACCEPTED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED')),
    occurred_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL,
    details     text,
    disposition text NOT NULL CHECK (disposition IN
        ('APPLIED', 'DUPLICATE', 'STALE', 'CONFLICT')),
    -- Цель внешнего ключа из exchange: задание и состояние обязаны совпасть.
    UNIQUE (task_id, id, status)
);

-- Одна строка на задание, единственное место блокировки всех изменений по нему.
CREATE TABLE exchange (
    task_id              uuid PRIMARY KEY REFERENCES task,
    delivery             text NOT NULL DEFAULT 'QUEUED' CHECK (delivery IN
        ('QUEUED', 'CONFIRMED', 'REJECTED', 'STOPPED', 'LOST')),
    rejection_reason     text,
    result               text CHECK (result IN ('SUCCEEDED', 'FAILED')),
    result_message_id    bigint,
    -- Дата результата от внешней системы: по ней строится отчёт.
    result_at            timestamptz,
    applied_version      bigint NOT NULL DEFAULT 0 CHECK (applied_version >= 0),
    revision             bigint NOT NULL DEFAULT 1,
    next_attempt_at      timestamptz,
    next_attempt_by      text NOT NULL DEFAULT 'AUTO',
    next_check_at        timestamptz,
    lease_token          uuid,
    lease_until          timestamptz,
    -- Начало отсчёта сигналов: вход в QUEUED или CONFIRMED, в том числе повторный.
    alert_since          timestamptz NOT NULL,
    external_outcome     text NOT NULL DEFAULT 'NEVER_ASKED' CHECK (external_outcome IN
        ('NEVER_ASKED', 'FOUND', 'NOT_FOUND', 'ERROR')),
    external_asked_at    timestamptz,
    external_status      text CHECK (external_status IN
        ('ACCEPTED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED')),
    external_version     bigint,
    external_occurred_at timestamptz,
    external_details     text,
    external_error       text,
    -- Последнее изменение, видимое инициатору.
    updated_at           timestamptz NOT NULL,
    CHECK (num_nonnulls(result, result_message_id, result_at) IN (0, 3)),
    -- Сообщение о результате доказывает и приём.
    CHECK (result IS NULL OR delivery = 'CONFIRMED'),
    CHECK (delivery <> 'REJECTED' OR rejection_reason IS NOT NULL),
    CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
    -- Результат равен состоянию из сообщения этого же задания, придумать его нельзя.
    FOREIGN KEY (task_id, result_message_id, result)
        REFERENCES external_message (task_id, id, status)
);
CREATE INDEX exchange_to_send ON exchange (next_attempt_at) WHERE delivery = 'QUEUED';
CREATE INDEX exchange_to_check ON exchange (next_check_at) WHERE next_check_at IS NOT NULL;
CREATE INDEX exchange_by_result ON exchange (result_at) WHERE result IS NOT NULL;

CREATE TABLE problem (
    id                       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id                  uuid NOT NULL REFERENCES task,
    kind                     text NOT NULL CHECK (kind IN
        ('DELIVERY_DELAYED', 'DELIVERY_STOPPED', 'RESULT_OVERDUE', 'OPERATION_LOST',
         'RESULT_CONFLICT', 'UNEXPECTED_MESSAGE')),
    cause                    text NOT NULL DEFAULT 'NONE' CHECK (cause IN
        ('CONNECTION_FAILED', 'TIMEOUT', 'UNAVAILABLE', 'SERVER_ERROR', 'UNREADABLE_RESPONSE',
         'ACCESS_DENIED', 'CONTRACT_VIOLATION', 'NONE')),
    status                   text NOT NULL DEFAULT 'OPEN' CHECK (status IN
        ('OPEN', 'DISMISSED', 'RESOLVED')),
    opened_at                timestamptz NOT NULL,
    resolved_at              timestamptz,
    -- Снятие с контроля и то, что было известно в тот момент. Остаётся и после закрытия.
    dismissed_by             text,
    dismissed_at             timestamptz,
    dismissal_reason         text CHECK (dismissal_reason ~ '\S'),
    known_delivery           text,
    known_result             text,
    known_error              text,
    known_external_status    text,
    known_external_status_at timestamptz,
    CHECK ((status = 'RESOLVED') = (resolved_at IS NOT NULL)),
    CHECK (num_nonnulls(dismissed_by, dismissed_at, dismissal_reason, known_delivery) IN (0, 4)),
    CHECK (status <> 'DISMISSED' OR dismissed_by IS NOT NULL),
    CHECK (dismissed_by IS NULL OR kind NOT IN ('RESULT_CONFLICT', 'DELIVERY_STOPPED'))
);
CREATE UNIQUE INDEX problem_one_unresolved ON problem (task_id, kind)
    WHERE status IN ('OPEN', 'DISMISSED');
CREATE INDEX problem_queue ON problem (kind, cause, opened_at) WHERE status = 'OPEN';
CREATE INDEX problem_by_task ON problem (task_id, id);

CREATE INDEX external_message_by_task ON external_message (task_id, id);

CREATE TABLE history (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id    uuid NOT NULL REFERENCES task,
    at         timestamptz NOT NULL,
    actor      text NOT NULL,
    type       text NOT NULL CHECK (type IN
        ('TASK_CREATED', 'ATTEMPT_FINISHED', 'MESSAGE_RECEIVED', 'STATUS_CHECKED',
         'DELIVERY_CHANGED', 'RESULT_CHANGED', 'PROBLEM_OPENED', 'PROBLEM_DISMISSED',
         'PROBLEM_RESOLVED', 'OPERATION_DECLARED_LOST', 'SEND_REQUESTED', 'CHECK_REQUESTED',
         'CORRECTION_CREATED')),
    text       text NOT NULL,
    reason     text,
    attempt_id uuid,
    message_id bigint REFERENCES external_message,
    -- То же событие для инициатора, обычными словами. NULL — ему оно не показывается.
    task_event text CHECK (task_event IN
        ('CREATED', 'DELAYED', 'CONFIRMED', 'REJECTED', 'LOST', 'CLARIFYING', 'SUCCEEDED',
         'FAILED', 'REPLACED', 'RESULT_CHANGED')),
    task_text  text,
    CHECK ((task_event IS NULL) = (task_text IS NULL)),
    FOREIGN KEY (task_id, attempt_id) REFERENCES attempt (task_id, id)
);
CREATE INDEX history_by_task ON history (task_id, id);

CREATE TRIGGER history_is_immutable
    BEFORE UPDATE OR DELETE ON history
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER history_is_not_truncated
    BEFORE TRUNCATE ON history
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

CREATE TABLE unprocessed_message (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    received_at    timestamptz NOT NULL,
    problem        text NOT NULL CHECK (problem IN
        ('UNREADABLE', 'UNKNOWN_OPERATION', 'TOO_LARGE')),
    error          text,
    -- bytea: в text не записать нулевой байт и неверную кодировку.
    body           bytea NOT NULL,
    closed_by      text,
    closed_at      timestamptz,
    closure_reason text CHECK (closure_reason ~ '\S'),
    CHECK (num_nonnulls(closed_by, closed_at, closure_reason) IN (0, 3))
);

CREATE TABLE reconciliation (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    status      text NOT NULL DEFAULT 'RUNNING' CHECK (status IN
        ('RUNNING', 'COMPLETED', 'FAILED')),
    started_by  text NOT NULL,
    started_at  timestamptz NOT NULL,
    finished_at timestamptz,
    compared    integer NOT NULL DEFAULT 0,
    error       text,
    CHECK ((status = 'RUNNING') = (finished_at IS NULL))
);
CREATE UNIQUE INDEX reconciliation_one_running ON reconciliation (status)
    WHERE status = 'RUNNING';

CREATE TABLE reconciliation_finding (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reconciliation_id bigint NOT NULL REFERENCES reconciliation,
    type              text NOT NULL CHECK (type IN
        ('UPDATED', 'CONFLICT', 'MISSING_EXTERNALLY', 'UNKNOWN_TO_US')),
    operation_id      uuid NOT NULL,
    task_id           uuid REFERENCES task,
    text              text NOT NULL,
    CHECK ((type = 'UNKNOWN_TO_US') = (task_id IS NULL))
);
CREATE INDEX reconciliation_finding_by_run ON reconciliation_finding (reconciliation_id, id);

-- Что видит инициатор: таблица из states.md, первая подходящая строка. Другого описания
-- этого правила нет ни в Java, ни в интерфейсе. Снятая с контроля проблема состояние
-- не меняет, поэтому здесь важно только то, что она не RESOLVED.
CREATE VIEW task_state AS
SELECT e.task_id,
       CASE
           WHEN e.result = 'SUCCEEDED' THEN 'DONE'
           WHEN e.result = 'FAILED' THEN 'FAILED'
           WHEN e.delivery IN ('REJECTED', 'LOST') THEN
               CASE
                   WHEN EXISTS (SELECT FROM task next WHERE next.corrects_task_id = e.task_id)
                       THEN 'REPLACED'
                   ELSE 'ACTION_REQUIRED'
               END
           WHEN e.delivery = 'CONFIRMED' AND (p.result_overdue OR p.operation_lost)
               THEN 'CLARIFYING'
           WHEN e.delivery = 'CONFIRMED' THEN 'IN_PROGRESS'
           WHEN (e.delivery = 'STOPPED' OR p.delivery_delayed)
               AND EXISTS (SELECT FROM attempt a
                           WHERE a.task_id = e.task_id
                             AND a.outcome IN ('UNKNOWN', 'UNREADABLE'))
               THEN 'CLARIFYING'
           ELSE 'SENDING'
       END AS state,
       e.delivery = 'STOPPED' OR (e.delivery = 'QUEUED' AND p.delivery_delayed) AS delayed,
       e.result IS NOT NULL AND p.result_conflict AS under_review
FROM exchange e
CROSS JOIN LATERAL (
    SELECT coalesce(bool_or(kind = 'DELIVERY_DELAYED'), false) AS delivery_delayed,
           coalesce(bool_or(kind = 'RESULT_OVERDUE'), false)   AS result_overdue,
           coalesce(bool_or(kind = 'OPERATION_LOST'), false)   AS operation_lost,
           coalesce(bool_or(kind = 'RESULT_CONFLICT'), false)  AS result_conflict
    FROM problem
    WHERE task_id = e.task_id AND status IN ('OPEN', 'DISMISSED')
) p;
