import { type FormEvent, useCallback } from 'react';
import { isProblem, listMyTasks, type TaskState } from '../api/client';
import { formatDateTime } from '../format';
import { LoadError } from '../LoadError';
import { Link, navigate } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { KINDS, STATES, TaskStatus } from './TaskStatus';

const PAGE_SIZE = 20;

function isTaskState(value: string | null): value is TaskState {
  return value !== null && Object.hasOwn(STATES, value);
}

function address(state: TaskState | undefined, q: string, page: number) {
  const query = new URLSearchParams();
  if (state) query.set('state', state);
  if (q) query.set('q', q);
  if (page > 0) query.set('page', String(page));
  const text = query.toString();
  return text ? `/?${text}` : '/';
}

/** Фильтр живёт в адресе, поэтому переживает переход в карточку и обратно. */
export function TaskList({ query }: { query: URLSearchParams }) {
  const rawState = query.get('state');
  const state = isTaskState(rawState) ? rawState : undefined;
  const q = query.get('q') ?? '';
  const page = Math.max(0, Math.trunc(Number(query.get('page')) || 0));

  const load = useCallback(
    (signal: AbortSignal) =>
      listMyTasks(
        { state: state && [state], q, page, size: PAGE_SIZE },
        signal,
      ),
    [state, q, page],
  );
  const { data, error } = useLoaded(load, REFRESH_MS);

  const search = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const text = new FormData(event.currentTarget).get('q');
    navigate(address(state, String(text).trim(), 0));
  };

  const filtered = state !== undefined || q !== '';
  return (
    <>
      <div className="title">
        <h1>Мои задания</h1>
        <Link to="/tasks/new" className="button primary">
          Новое задание
        </Link>
      </div>
      <form onSubmit={search} className="filters">
        <label>
          Состояние
          <select
            value={state ?? ''}
            onChange={({ target: { value } }) =>
              navigate(address(isTaskState(value) ? value : undefined, q, 0))
            }
          >
            <option value="">Все</option>
            {Object.entries(STATES).map(([value, { label }]) => (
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
      {isProblem(error, 'VALIDATION') && <Link to="/">Сбросить фильтр</Link>}
      {!data && error === undefined && <p>Загрузка…</p>}
      {data?.items.length === 0 && (
        <p>
          {filtered || page > 0
            ? 'Ничего не найдено.'
            : 'Заданий пока нет. Создайте первое.'}
        </p>
      )}
      <ul className="tasks">
        {data?.items.map((task) => (
          <li
            key={task.id}
            className={task.actionRequired ? 'card card-attention' : 'card'}
          >
            <Link to={`/tasks/${task.id}`} className="subject">
              №{task.number}. {task.subject}
            </Link>
            <small>
              {KINDS[task.kind]}, создано {formatDateTime(task.createdAt)}
            </small>
            <TaskStatus {...task} />
          </li>
        ))}
      </ul>
      {data && (page > 0 || data.total > PAGE_SIZE) && (
        <nav className="pages" aria-label="Страницы">
          {page > 0 && (
            <Link to={address(state, q, page - 1)} className="button">
              Назад
            </Link>
          )}
          <span>
            Страница {page + 1} из{' '}
            {Math.max(1, Math.ceil(data.total / PAGE_SIZE))}
          </span>
          {(page + 1) * PAGE_SIZE < data.total && (
            <Link to={address(state, q, page + 1)} className="button">
              Вперёд
            </Link>
          )}
        </nav>
      )}
    </>
  );
}
