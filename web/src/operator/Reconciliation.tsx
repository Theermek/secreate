import { useCallback, useState } from 'react';
import {
  getReconciliation,
  listReconciliations,
  startReconciliation,
} from '../api/operator';
import type { components } from '../api/schema';
import { formatDateTime } from '../format';
import { LoadError } from '../LoadError';
import { Pager, pageNumber, withQuery } from '../Pager';
import { Link } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { useAction } from './useAction';

type Run = components['schemas']['Reconciliation'];
type FindingType = components['schemas']['Finding']['type'];

const PAGE_SIZE = 20;

const STATUSES: Record<Run['status'], string> = {
  RUNNING: 'Идёт',
  COMPLETED: 'Завершена',
  FAILED: 'Не удалась',
};

const FINDINGS: Record<FindingType, string> = {
  UPDATED: 'Обновлено: наши сведения отставали',
  CONFLICT: 'Расхождение результатов',
  MISSING_EXTERNALLY: 'Нет во внешней системе',
  UNKNOWN_TO_US: 'Нет у нас',
};

function Summary({ run }: { run: Run }) {
  const { counts } = run;
  return (
    <>
      <div>
        {STATUSES[run.status]}. Просмотрено операций: {run.compared}
      </div>
      <div>
        Обновлено: {counts.updated}, расхождений: {counts.conflict}, нет у них:{' '}
        {counts.missingExternally}, нет у нас: {counts.unknownToUs}
      </div>
      {run.error && <p className="notice notice-warning">{run.error}</p>}
      <small>
        Запустил {run.startedBy} {formatDateTime(run.startedAt)}
        {run.finishedAt && `, закончена ${formatDateTime(run.finishedAt)}`}
      </small>
    </>
  );
}

export function Reconciliations() {
  const { data, error, reload } = useLoaded(listReconciliations, REFRESH_MS);
  const action = useAction(reload);
  // Запущенная сверка считается идущей, пока не появилась в списке.
  const [startedId, setStartedId] = useState<number>();
  // Увиденную в списке забываем: позже она может выпасть из последних двадцати.
  if (data?.some(({ id }) => id === startedId)) setStartedId(undefined);
  const running =
    data?.some(({ status }) => status === 'RUNNING') || startedId !== undefined;
  const start = () =>
    action.run(async () => setStartedId((await startReconciliation()).id));

  return (
    <>
      <h1>Сверка</h1>
      <p>Сравнивает все операции у нас и во внешней системе.</p>
      <p>
        <button
          type="button"
          className="primary"
          disabled={action.sending || running}
          onClick={start}
        >
          {running ? 'Сверка идёт' : 'Запустить сверку'}
        </button>
      </p>
      {action.message && (
        <p role="alert" className="notice notice-warning">
          {action.message}
        </p>
      )}
      {error !== undefined && (
        <LoadError error={error} stale={data !== undefined} />
      )}
      {!data && error === undefined && <p>Загрузка…</p>}
      {data?.length === 0 && <p>Сверок ещё не было.</p>}
      <ul className="tasks">
        {data?.map((run) => (
          <li key={run.id} className="card">
            <Link to={`/reconciliations/${run.id}`} className="subject">
              Сверка №{run.id}
            </Link>
            <Summary run={run} />
          </li>
        ))}
      </ul>
    </>
  );
}

export function ReconciliationCard({
  id,
  query,
}: {
  id: number;
  query: URLSearchParams;
}) {
  const page = pageNumber(query);
  const load = useCallback(
    (signal: AbortSignal) =>
      getReconciliation(id, { page, size: PAGE_SIZE }, signal),
    [id, page],
  );
  const { data, error } = useLoaded(load, REFRESH_MS);

  return (
    <>
      <h1>Сверка №{id}</h1>
      <p>
        <Link to="/reconciliations">Все сверки</Link>
      </p>
      {error !== undefined && (
        <LoadError error={error} stale={data !== undefined} />
      )}
      {!data && error === undefined && <p>Загрузка…</p>}
      {data && (
        <>
          <section className="card">
            <Summary run={data.run} />
          </section>
          {data.items.length === 0 && <p>Находок нет.</p>}
          <ul className="tasks">
            {data.items.map((finding) => (
              <li
                key={`${finding.type}:${finding.operationId}`}
                className="card"
              >
                <strong>{FINDINGS[finding.type]}</strong>
                <p>{finding.text}</p>
                {finding.task ? (
                  <Link to={`/exchanges/${finding.task.id}`}>
                    Задание №{finding.task.number}
                  </Link>
                ) : (
                  <small>Операция {finding.operationId}</small>
                )}
              </li>
            ))}
          </ul>
          <Pager
            page={page}
            size={PAGE_SIZE}
            total={data.total}
            address={(next) =>
              withQuery(`/reconciliations/${id}`, { page: next })
            }
          />
        </>
      )}
    </>
  );
}
