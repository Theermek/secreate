import { type FormEvent, useCallback } from 'react';
import type { Cause, ProblemKind } from '../api/client';
import { listProblems } from '../api/operator';
import { formatDateTime } from '../format';
import { LoadError } from '../LoadError';
import { Pager, pageNumber, withQuery } from '../Pager';
import { Link, navigate } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { CAUSES, PROBLEMS, problemTitle } from './labels';
import { ProblemGroups } from './ProblemGroups';

const PAGE_SIZE = 20;

export function ProblemQueue({ query }: { query: URLSearchParams }) {
  const rawKind = query.get('kind') ?? '';
  const rawCause = query.get('cause') ?? '';
  const kind = Object.hasOwn(PROBLEMS, rawKind)
    ? (rawKind as ProblemKind)
    : undefined;
  // `NONE` без вида проблемы ничего не уточняет.
  const cause =
    Object.hasOwn(CAUSES, rawCause) && (kind || rawCause !== 'NONE')
      ? (rawCause as Cause)
      : undefined;
  const q = (query.get('q') ?? '').slice(0, 200);
  const page = pageNumber(query);

  const load = useCallback(
    (signal: AbortSignal) =>
      listProblems({ kind, cause, q, page, size: PAGE_SIZE }, signal),
    [kind, cause, q, page],
  );
  const { data, error } = useLoaded(load, REFRESH_MS);
  const address = (next: number) =>
    withQuery('/', { kind, cause, q, page: next });

  const search = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const text = String(new FormData(event.currentTarget).get('q')).trim();
    navigate(withQuery('/', { kind, cause, q: text }));
  };

  return (
    <>
      <h1>Очередь проблем</h1>
      <ProblemGroups />
      <form onSubmit={search} className="filters">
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
      {(kind || cause) && (
        <p>
          Показаны только:{' '}
          {kind ? problemTitle(kind, cause ?? 'NONE') : CAUSES[cause ?? 'NONE']}
          . <Link to={withQuery('/', { q })}>Показать все</Link>
        </p>
      )}
      {error !== undefined && (
        <LoadError error={error} stale={data !== undefined} />
      )}
      {!data && error === undefined && <p>Загрузка…</p>}
      {data?.items.length === 0 && <p>Проблем нет.</p>}
      <ul className="tasks">
        {data?.items.map((item) => (
          <li key={item.id} className="card">
            <Link to={`/exchanges/${item.task.id}`} className="subject">
              №{item.task.number}. {item.subject}
            </Link>
            <div>{problemTitle(item.kind, item.cause)}</div>
            <small>с {formatDateTime(item.openedAt)}</small>
          </li>
        ))}
      </ul>
      {data && (
        <Pager
          page={page}
          size={PAGE_SIZE}
          total={data.total}
          address={address}
        />
      )}
    </>
  );
}
