import { type FormEvent, useCallback } from 'react';
import type { User } from './api/client';
import { getReport } from './api/report';
import { formatDateTime } from './format';
import { KINDS } from './initiator/TaskStatus';
import { LoadError } from './LoadError';
import { Pager, pageNumber, withQuery } from './Pager';
import { Link, navigate } from './router';
import { REFRESH_MS, useLoaded } from './useLoaded';

const PAGE_SIZE = 20;

const RESULTS = { SUCCEEDED: 'Выполнено', FAILED: 'Не выполнено' } as const;
type ResultFilter = keyof typeof RESULTS;

const isDay = (value: string | null): value is string =>
  value !== null && /^\d{4}-\d{2}-\d{2}$/.test(value);

/** День по часам браузера со сдвигом от сегодняшнего. */
function dayFromToday(shift: number): string {
  const date = new Date();
  date.setDate(date.getDate() + shift);
  const month = String(date.getMonth() + 1).padStart(2, '0');
  const day = String(date.getDate()).padStart(2, '0');
  return `${date.getFullYear()}-${month}-${day}`;
}

/**
 * Период по умолчанию: с начала месяца по сегодня, с запасом в день в обе стороны.
 * Сервер считает дни в своём часовом поясе, и он может не совпадать с браузером.
 */
function defaultPeriod(): { from: string; to: string } {
  return {
    from: `${dayFromToday(-1).slice(0, 8)}01`,
    to: dayFromToday(1),
  };
}

export function Report({
  role,
  query,
}: {
  role: User['role'];
  query: URLSearchParams;
}) {
  const fallback = defaultPeriod();
  const rawFrom = query.get('from');
  const rawTo = query.get('to');
  const from = isDay(rawFrom) ? rawFrom : fallback.from;
  const to = isDay(rawTo) ? rawTo : fallback.to;
  const rawResult = query.get('result') ?? '';
  const result = Object.hasOwn(RESULTS, rawResult)
    ? (rawResult as ResultFilter)
    : undefined;
  const page = pageNumber(query);

  const load = useCallback(
    (signal: AbortSignal) =>
      getReport({ from, to, result, page, size: PAGE_SIZE }, signal),
    [from, to, result, page],
  );
  const { data, error } = useLoaded(load, REFRESH_MS);
  const address = (change: Record<string, string | number | undefined>) =>
    withQuery('/report', { from, to, result, ...change });

  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    navigate(
      address({ from: String(form.get('from')), to: String(form.get('to')) }),
    );
  };
  const card = role === 'OPERATOR' ? '/exchanges' : '/tasks';

  return (
    <>
      <h1>Отчёт</h1>
      <p className="answer">
        Только задания с результатом от внешней системы, по дате результата.
      </p>
      <form onSubmit={submit} className="filters">
        <label>
          С
          <input
            type="date"
            name="from"
            required
            key={from}
            defaultValue={from}
          />
        </label>
        <label>
          По
          <input type="date" name="to" required key={to} defaultValue={to} />
        </label>
        <label>
          В списке
          <select
            value={result ?? ''}
            onChange={({ target }) =>
              navigate(address({ result: target.value }))
            }
          >
            <option value="">Все</option>
            {Object.entries(RESULTS).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <button type="submit">Показать</button>
      </form>
      {error !== undefined && (
        <LoadError error={error} stale={data !== undefined} />
      )}
      {!data && error === undefined && <p>Загрузка…</p>}
      {data && (
        <>
          <section className="card" aria-label="Итоги">
            <span className="badge badge-success">
              Выполнено: {data.succeeded}
            </span>
            <span className="badge badge-failure">
              Не выполнено: {data.failed}
            </span>
            <span className="badge badge-muted">
              из них уточняется: {data.underReview}
            </span>
            <p className="answer">
              Границы дней — в часовом поясе {data.timeZone}.
            </p>
          </section>
          {data.items.length === 0 && <p>За этот период результатов нет.</p>}
          <ul className="tasks">
            {data.items.map((item) => (
              <li key={item.taskId} className="card">
                <Link to={`${card}/${item.taskId}`} className="subject">
                  №{item.number}. {item.subject}
                </Link>
                <div>
                  {RESULTS[item.result]}
                  {item.underReview && ', уточняется'}
                </div>
                <small>
                  {KINDS[item.kind]}, {item.author}, результат{' '}
                  {formatDateTime(item.resultAt)}
                </small>
              </li>
            ))}
          </ul>
          <Pager
            page={page}
            size={PAGE_SIZE}
            total={data.total}
            address={(next) => address({ page: next })}
          />
        </>
      )}
    </>
  );
}
