import { type FormEvent, useCallback } from 'react';
import type { Delivery } from '../api/client';
import { listExchanges } from '../api/operator';
import { formatDateTime } from '../format';
import { LoadError } from '../LoadError';
import { Pager, pageNumber, withQuery } from '../Pager';
import { Link, navigate } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { DELIVERY, PROBLEMS, RESULTS } from './labels';

const PAGE_SIZE = 20;

type ResultFilter = keyof typeof RESULTS;

const asDelivery = (value: string) =>
  Object.hasOwn(DELIVERY, value) ? (value as Delivery) : undefined;
const asResult = (value: string) =>
  Object.hasOwn(RESULTS, value) ? (value as ResultFilter) : undefined;

export function ExchangeList({ query }: { query: URLSearchParams }) {
  const delivery = asDelivery(query.get('delivery') ?? '');
  const result = asResult(query.get('result') ?? '');
  const q = (query.get('q') ?? '').slice(0, 200);
  const page = pageNumber(query);

  const load = useCallback(
    (signal: AbortSignal) =>
      listExchanges({ delivery, result, q, page, size: PAGE_SIZE }, signal),
    [delivery, result, q, page],
  );
  const { data, error } = useLoaded(load, REFRESH_MS);
  const address = (change: Record<string, string | number | undefined>) =>
    withQuery('/exchanges', { delivery, result, q, ...change });

  const search = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const text = String(new FormData(event.currentTarget).get('q')).trim();
    navigate(address({ q: text }));
  };

  return (
    <>
      <h1>Обмен</h1>
      <form onSubmit={search} className="filters">
        <label>
          Доставка
          <select
            value={delivery ?? ''}
            onChange={({ target }) =>
              navigate(address({ delivery: target.value }))
            }
          >
            <option value="">Любая</option>
            {Object.entries(DELIVERY).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label>
          Результат
          <select
            value={result ?? ''}
            onChange={({ target }) =>
              navigate(address({ result: target.value }))
            }
          >
            <option value="">Любой</option>
            {Object.entries(RESULTS).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label>
          Номер или тема
          <input
            name="q"
            type="search"
            key={q}
            defaultValue={q}
            maxLength={200}
          />
        </label>
        <button type="submit">Найти</button>
      </form>
      {error !== undefined && (
        <LoadError error={error} stale={data !== undefined} />
      )}
      {!data && error === undefined && <p>Загрузка…</p>}
      {data?.items.length === 0 && <p>Ничего не найдено.</p>}
      <ul className="tasks">
        {data?.items.map((item) => (
          <li key={item.id} className="card">
            <Link to={`/exchanges/${item.id}`} className="subject">
              №{item.number}. {item.subject}
            </Link>
            <div>
              {DELIVERY[item.delivery]}. {RESULTS[item.result ?? 'NONE']}.
            </div>
            {item.openProblems.map((kind) => (
              <span key={kind} className="badge badge-attention">
                {PROBLEMS[kind]}
              </span>
            ))}
            <small>
              {item.author}, создано {formatDateTime(item.createdAt)}
            </small>
          </li>
        ))}
      </ul>
      {data && (
        <Pager
          page={page}
          size={PAGE_SIZE}
          total={data.total}
          address={(next) => address({ page: next })}
        />
      )}
    </>
  );
}
