import { Link } from './router';

interface Props {
  page: number;
  size: number;
  total: number;
  address: (page: number) => string;
}

export function Pager({ page, size, total, address }: Props) {
  if (page === 0 && total <= size) return null;
  return (
    <nav className="pages" aria-label="Страницы">
      {page > 0 && (
        <Link to={address(page - 1)} className="button">
          Назад
        </Link>
      )}
      <span>
        Страница {page + 1} из {Math.max(1, Math.ceil(total / size))}
      </span>
      {(page + 1) * size < total && (
        <Link to={address(page + 1)} className="button">
          Вперёд
        </Link>
      )}
    </nav>
  );
}

/** Номер страницы из адреса: мусор означает первую. */
export function pageNumber(query: URLSearchParams): number {
  const page = Math.trunc(Number(query.get('page')) || 0);
  return Number.isSafeInteger(page) ? Math.max(0, page) : 0;
}

/** Адрес с непустыми значениями фильтра. */
export function withQuery(
  path: string,
  query: Record<string, string | number | undefined>,
): string {
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(query)) {
    if (value !== undefined && value !== '' && value !== 0) {
      params.set(name, String(value));
    }
  }
  const text = params.toString();
  return text ? `${path}?${text}` : path;
}
