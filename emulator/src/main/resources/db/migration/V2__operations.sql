-- Операции, журнал исполнений и исходящие сообщения: docs/spec/data.md, раздел «Эмулятор».

-- Режимы. Одна строка: её блокировка упорядочивает приём операций.
CREATE TABLE settings (
    id                 boolean PRIMARY KEY DEFAULT true CHECK (id),
    execution_delay_ms bigint  NOT NULL DEFAULT 1000 CHECK (execution_delay_ms >= 0)
);
INSERT INTO settings DEFAULT VALUES;

CREATE TABLE operation (
    -- Порядок приёма, по нему листается список для сверки.
    position         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Уникальность отсекает и одновременные дубли.
    operation_id     uuid        NOT NULL UNIQUE,
    kind             text        NOT NULL,
    subject          text        NOT NULL,
    description      text        NOT NULL,
    due_date         date,
    status           text        NOT NULL
        CHECK (status IN ('ACCEPTED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED')),
    version          bigint      NOT NULL CHECK (version >= 1),
    occurred_at      timestamptz NOT NULL,
    details          text,
    first_attempt_id uuid        NOT NULL,
    execute_at       timestamptz NOT NULL
);
CREATE INDEX operation_unfinished ON operation (execute_at)
    WHERE status IN ('ACCEPTED', 'IN_PROGRESS');

-- Намеренно без уникальности и внешнего ключа: иначе журнал не смог бы показать
-- повторное исполнение (решение 024).
CREATE TABLE execution (
    execution_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation_id uuid        NOT NULL,
    attempt_id   uuid        NOT NULL,
    outcome      text        NOT NULL CHECK (outcome IN ('SUCCEEDED', 'FAILED')),
    executed_at  timestamptz NOT NULL
);
CREATE INDEX execution_operation ON execution (operation_id);

CREATE TABLE outgoing_message (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation_id uuid        NOT NULL,
    recipient    text        NOT NULL,
    body         text        NOT NULL,
    -- Время ближайшей отправки. На время отправки сдвигается вперёд, как захват.
    send_at      timestamptz NOT NULL,
    failures     integer     NOT NULL DEFAULT 0,
    delivered_at timestamptz
);
CREATE INDEX outgoing_message_waiting ON outgoing_message (send_at) WHERE delivered_at IS NULL;
-- Следующее сообщение операции ждёт, пока не доставлено предыдущее.
CREATE INDEX outgoing_message_order ON outgoing_message (operation_id, id)
    WHERE delivered_at IS NULL;
