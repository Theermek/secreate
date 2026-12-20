-- Режимы сбоев: docs/spec/contract.md, раздел «Эмулятор». Счётчики «следующие N»
-- уменьшаются в той же транзакции, где режим сработал.
ALTER TABLE settings
    ADD availability       text    NOT NULL DEFAULT 'AVAILABLE'
        CHECK (availability IN ('AVAILABLE', 'UNAVAILABLE', 'HANGING')),
    ADD deny_access        boolean NOT NULL DEFAULT false,
    ADD lose_responses     integer NOT NULL DEFAULT 0 CHECK (lose_responses >= 0),
    ADD garble_responses   integer NOT NULL DEFAULT 0 CHECK (garble_responses >= 0),
    ADD message_delay_ms   bigint  NOT NULL DEFAULT 0 CHECK (message_delay_ms >= 0),
    ADD drop_messages      boolean NOT NULL DEFAULT false,
    ADD message_copies     integer NOT NULL DEFAULT 1 CHECK (message_copies BETWEEN 1 AND 10),
    ADD reverse_messages   boolean NOT NULL DEFAULT false,
    ADD fail_executions    integer NOT NULL DEFAULT 0 CHECK (fail_executions >= 0),
    ADD contradict_results integer NOT NULL DEFAULT 0 CHECK (contradict_results >= 0),
    ADD garble_messages    integer NOT NULL DEFAULT 0 CHECK (garble_messages >= 0),
    ADD deduplication      boolean NOT NULL DEFAULT true;

ALTER TABLE outgoing_message
    ADD copies_left integer NOT NULL DEFAULT 1 CHECK (copies_left >= 0),
    -- «В работе» при обратном порядке ждёт, пока в очередь не встанет результат.
    ADD held        boolean NOT NULL DEFAULT false;
