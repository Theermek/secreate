import { listProblemGroups } from '../api/operator';
import { formatDateTime } from '../format';
import { withQuery } from '../Pager';
import { Link } from '../router';
import { REFRESH_MS, useLoaded } from '../useLoaded';
import { problemTitle } from './labels';

/**
 * Сводка над списком. Ошибку не показывает: список под ней работает и без групп,
 * а о недоступности сервера он скажет сам.
 */
export function ProblemGroups() {
  const { data } = useLoaded(listProblemGroups, REFRESH_MS);
  if (!data?.length) return null;
  return (
    <ul className="groups card" aria-label="Группы проблем">
      {data.map(({ kind, cause, count, oldestOpenedAt }) => (
        <li key={`${kind}:${cause}`}>
          <Link to={withQuery('/', { kind, cause })}>
            {problemTitle(kind, cause)}
          </Link>{' '}
          — заданий: {count}
          <small>, самое старое с {formatDateTime(oldestOpenedAt)}</small>
        </li>
      ))}
    </ul>
  );
}
