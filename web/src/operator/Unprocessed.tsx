import { useCallback, useState } from 'react';
import type { UnprocessedMessage } from '../api/client';
import { closeUnprocessed, listUnprocessed } from '../api/operator';
import { formatDateTime } from '../format';
import { LoadError } from '../LoadError';
import { Pager, pageNumber, withQuery } from '../Pager';
import { Link } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { UNPROCESSED } from './labels';
import { ReasonForm } from './ReasonForm';
import { useAction } from './useAction';

const PAGE_SIZE = 20;

export function Unprocessed({ query }: { query: URLSearchParams }) {
  const closed = query.get('closed') === 'true';
  const page = pageNumber(query);
  const load = useCallback(
    (signal: AbortSignal) =>
      listUnprocessed({ closed, page, size: PAGE_SIZE }, signal),
    [closed, page],
  );
  const { data, error, reload } = useLoaded(load, REFRESH_MS);
  const action = useAction(reload);

  return (
    <>
      <h1>Неразобранные сообщения</h1>
      <p>
        {closed ? (
          <Link to="/unprocessed">Показать открытые</Link>
        ) : (
          <Link to="/unprocessed?closed=true">Показать закрытые</Link>
        )}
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
      {data?.items.length === 0 && (
        <p>{closed ? 'Закрытых записей нет.' : 'Всё разобрано.'}</p>
      )}
      <ul className="tasks">
        {data?.items.map((message) => (
          <Message key={message.id} message={message} action={action} />
        ))}
      </ul>
      {data && (
        <Pager
          page={page}
          size={PAGE_SIZE}
          total={data.total}
          address={(next) =>
            withQuery('/unprocessed', {
              closed: closed ? 'true' : undefined,
              page: next,
            })
          }
        />
      )}
    </>
  );
}

function Message({
  message,
  action,
}: {
  message: UnprocessedMessage;
  action: ReturnType<typeof useAction>;
}) {
  const [closing, setClosing] = useState(false);
  const [reason, setReason] = useState('');
  const { closure } = message;
  return (
    <li className="card">
      <strong>{UNPROCESSED[message.problem]}</strong>
      <small> получено {formatDateTime(message.receivedAt)}</small>
      {message.error && <p>{message.error}</p>}
      <pre className="raw">{message.body}</pre>
      {closure ? (
        <p>
          Закрыл {closure.by} {formatDateTime(closure.at)}: {closure.reason}
        </p>
      ) : closing ? (
        <ReasonForm
          title="Закрыть запись"
          warning="Запись уйдёт из открытых, но сохранится."
          confirm="Закрыть"
          sending={action.sending}
          reason={reason}
          onReason={setReason}
          onSubmit={async (reason) => {
            if (await action.run(() => closeUnprocessed(message.id, reason))) {
              setClosing(false);
            }
          }}
          onCancel={() => setClosing(false)}
        />
      ) : (
        <button type="button" onClick={() => setClosing(true)}>
          Закрыть
        </button>
      )}
    </li>
  );
}
