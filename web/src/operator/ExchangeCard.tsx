import { useCallback } from 'react';
import type { ExchangeDetails, TaskLink } from '../api/client';
import { checkStatus, getExchange, sendNow } from '../api/operator';
import { formatDateTime, formatDay } from '../format';
import { KINDS } from '../initiator/TaskStatus';
import { LoadError } from '../LoadError';
import { Link } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import {
  actorName,
  DELIVERY,
  DISPOSITIONS,
  EXTERNAL_OUTCOMES,
  EXTERNAL_STATUS,
  OUTCOMES,
  RESULTS,
  SOURCES,
} from './labels';
import { ProblemPanel } from './ProblemPanel';
import { useAction } from './useAction';

export function ExchangeCard({ taskId }: { taskId: string }) {
  const load = useCallback(
    (signal: AbortSignal) => getExchange(taskId, signal),
    [taskId],
  );
  const { data, error, reload } = useLoaded(load, REFRESH_MS);
  const action = useAction(reload);

  return (
    <>
      <p>
        <Link to="/">Очередь проблем</Link>
      </p>
      {error !== undefined && (
        <LoadError error={error} stale={data !== undefined} />
      )}
      {!data && error === undefined && <p>Загрузка…</p>}
      {action.message && (
        <p role="alert" className="notice notice-warning">
          {action.message}
        </p>
      )}
      {data && <Exchange exchange={data} action={action} />}
    </>
  );
}

function Related({ label, task }: { label: string; task: TaskLink }) {
  return (
    <p>
      {label} <Link to={`/exchanges/${task.id}`}>№{task.number}</Link>
    </p>
  );
}

const time = (value: string | null | undefined) =>
  value ? formatDateTime(value) : '—';

function Exchange({
  exchange,
  action,
}: {
  exchange: ExchangeDetails;
  action: ReturnType<typeof useAction>;
}) {
  const { external, content } = exchange;
  return (
    <>
      <h1>
        №{exchange.number}. {exchange.subject}
      </h1>

      <section className="card">
        <dl>
          <dt>Автор</dt>
          <dd>{exchange.author}</dd>
          <dt>Операция</dt>
          <dd>{exchange.operationId}</dd>
          <dt>Доставка</dt>
          <dd>{DELIVERY[exchange.delivery]}</dd>
          <dt>Результат</dt>
          <dd>{RESULTS[exchange.result ?? 'NONE']}</dd>
          {exchange.rejectionReason && (
            <>
              <dt>Причина отказа</dt>
              <dd>{exchange.rejectionReason}</dd>
            </>
          )}
        </dl>
        {exchange.corrects && (
          <Related label="Создано вместо" task={exchange.corrects} />
        )}
        {exchange.correctedBy && (
          <Related label="Новое задание:" task={exchange.correctedBy} />
        )}
        {exchange.attemptInProgress && <p>Отправка идёт прямо сейчас.</p>}
        {exchange.nextAttemptAt && (
          <p>Следующая попытка: {time(exchange.nextAttemptAt)}</p>
        )}
        {exchange.nextCheckAt && (
          <p>Следующий запрос статуса: {time(exchange.nextCheckAt)}</p>
        )}
        {exchange.allowedActions.includes('SEND_NOW') && (
          <button
            type="button"
            disabled={action.sending}
            onClick={() =>
              action.run(() => sendNow(exchange.id, exchange.revision))
            }
          >
            Отправить сейчас
          </button>
        )}{' '}
        {exchange.allowedActions.includes('CHECK_STATUS') && (
          <button
            type="button"
            disabled={action.sending}
            onClick={() => action.run(() => checkStatus(exchange.id))}
          >
            Запросить статус
          </button>
        )}
      </section>

      {exchange.problems.length > 0 && (
        <section className="card">
          <h2>Проблемы</h2>
          {exchange.problems.map((problem) => (
            <ProblemPanel
              key={problem.id}
              exchange={exchange}
              problem={problem}
              action={action}
            />
          ))}
        </section>
      )}

      <section className="card">
        <h2>Ответ внешней системы</h2>
        <p>
          {EXTERNAL_OUTCOMES[external.outcome]}
          {external.askedAt && `, спрашивали ${time(external.askedAt)}`}
        </p>
        {external.status && (
          <p>
            {EXTERNAL_STATUS[external.status]}, версия {external.version} (у нас
            обработана {exchange.appliedVersion})
            {external.occurredAt && `, от ${time(external.occurredAt)}`}
          </p>
        )}
        {external.details && <p className="text">{external.details}</p>}
        {external.error && <p>{external.error}</p>}
        {exchange.differences.length > 0 && (
          <div className="notice notice-warning">
            {exchange.differences.map((text) => (
              <p key={text}>{text}</p>
            ))}
          </div>
        )}
      </section>

      <section className="card">
        <h2>Содержание</h2>
        <dl>
          <dt>Вид работы</dt>
          <dd>{KINDS[content.kind]}</dd>
          <dt>Желаемый срок</dt>
          <dd>{content.dueDate ? formatDay(content.dueDate) : 'не указан'}</dd>
          <dt>Описание</dt>
          <dd className="text">{content.description}</dd>
        </dl>
      </section>

      <section className="card">
        <h2>
          Попытки: {exchange.attempts.length} из {exchange.attemptsTotal}
        </h2>
        <ul className="events">
          {exchange.attempts.map((attempt) => (
            <li key={attempt.id}>
              <time>{time(attempt.startedAt)}</time>{' '}
              {attempt.outcome ? OUTCOMES[attempt.outcome] : 'идёт'},{' '}
              {actorName(attempt.initiatedBy)}
              {attempt.httpStatus && `, код ${attempt.httpStatus}`}
              {attempt.error && `: ${attempt.error}`}
              <br />
              <small>{attempt.id}</small>
            </li>
          ))}
        </ul>
      </section>

      <section className="card">
        <h2>Сообщения</h2>
        <ul className="events">
          {exchange.messages.map((message) => (
            <li key={message.id}>
              <time>{time(message.receivedAt)}</time>{' '}
              {EXTERNAL_STATUS[message.status]}, версия {message.version},{' '}
              {SOURCES[message.source]} — {DISPOSITIONS[message.disposition]}
              {message.details && `: ${message.details}`}
            </li>
          ))}
        </ul>
      </section>

      <section className="card">
        <h2>История</h2>
        <ul className="events">
          {exchange.history.map((entry, index) => (
            // biome-ignore lint/suspicious/noArrayIndexKey: у записей нет номера
            <li key={index}>
              <time>{time(entry.at)}</time> {actorName(entry.actor)}:{' '}
              {entry.text}
              {entry.reason && ` — ${entry.reason}`}
            </li>
          ))}
        </ul>
      </section>
    </>
  );
}
