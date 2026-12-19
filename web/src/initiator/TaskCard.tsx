import { useCallback } from 'react';
import { getMyTask } from '../api/client';
import { formatDateTime, formatDay } from '../format';
import { LoadError } from '../LoadError';
import { Link } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { KINDS, TaskStatus } from './TaskStatus';

export function TaskCard({ taskId }: { taskId: string }) {
  const load = useCallback(
    (signal: AbortSignal) => getMyTask(taskId, signal),
    [taskId],
  );
  const { data: task, error } = useLoaded(load, REFRESH_MS);

  return (
    <>
      <p>
        <Link to="/">Мои задания</Link>
      </p>
      {error !== undefined && (
        <LoadError error={error} stale={task !== undefined} />
      )}
      {!task && error === undefined && <p>Загрузка…</p>}
      {task && (
        <>
          <h1>
            №{task.number}. {task.subject}
          </h1>
          <section className="card">
            <TaskStatus {...task} />
            {task.canCorrect && (
              <Link to={`/tasks/${task.id}/correct`} className="button primary">
                {task.correctionReason === 'LOST'
                  ? 'Создать заново'
                  : 'Исправить'}
              </Link>
            )}
            {task.correctedBy && (
              <p>
                Новое задание:{' '}
                <Link to={`/tasks/${task.correctedBy.id}`}>
                  №{task.correctedBy.number}
                </Link>
              </p>
            )}
            {task.corrects && (
              <p>
                Создано вместо{' '}
                <Link to={`/tasks/${task.corrects.id}`}>
                  №{task.corrects.number}
                </Link>
              </p>
            )}
          </section>
          {task.resultAt && (
            <section className="card">
              <h2>Результат</h2>
              <p className="text">
                {task.resultDetails ??
                  'Внешняя система не сообщила подробностей.'}
              </p>
              <small>Получен {formatDateTime(task.resultAt)}</small>
            </section>
          )}
          <section className="card">
            <h2>Содержание</h2>
            <dl>
              <dt>Вид работы</dt>
              <dd>{KINDS[task.content.kind]}</dd>
              <dt>Желаемый срок</dt>
              <dd>
                {task.content.dueDate
                  ? formatDay(task.content.dueDate)
                  : 'не указан'}
              </dd>
              <dt>Описание</dt>
              <dd className="text">{task.content.description}</dd>
            </dl>
          </section>
          <section className="card">
            <h2>Ход событий</h2>
            <ol className="events">
              {task.events.map((event, index) => (
                // biome-ignore lint/suspicious/noArrayIndexKey: у событий нет номера, а список только дополняется
                <li key={index}>
                  <time dateTime={event.at}>{formatDateTime(event.at)}</time>{' '}
                  {event.text}
                </li>
              ))}
            </ol>
          </section>
        </>
      )}
    </>
  );
}
