-- Счётчики расписания из docs/spec/states.md: неудачные попытки подряд и сделанные запросы
-- статуса. Причина последнего неудачного запроса нужна, чтобы писать в историю только её смену.
ALTER TABLE exchange
    ADD COLUMN failures integer NOT NULL DEFAULT 0 CHECK (failures >= 0),
    ADD COLUMN checks integer NOT NULL DEFAULT 0 CHECK (checks >= 0),
    ADD COLUMN external_cause text NOT NULL DEFAULT 'NONE' CHECK (external_cause IN
        ('CONNECTION_FAILED', 'TIMEOUT', 'UNAVAILABLE', 'SERVER_ERROR', 'UNREADABLE_RESPONSE',
         'ACCESS_DENIED', 'CONTRACT_VIOLATION', 'NONE'));

-- Для сигналов по времени и для закрытия прерванных попыток.
CREATE INDEX exchange_to_alert ON exchange (delivery, alert_since)
    WHERE result IS NULL AND delivery IN ('QUEUED', 'CONFIRMED');
CREATE INDEX attempt_unfinished ON attempt (task_id) WHERE outcome IS NULL;
