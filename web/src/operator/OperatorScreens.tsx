import { Link, useLocation } from '../router';
import { ExchangeCard } from './ExchangeCard';
import { ExchangeList } from './ExchangeList';
import { ProblemQueue } from './ProblemQueue';
import { Unprocessed } from './Unprocessed';

export function OperatorScreens() {
  const { path, query } = useLocation();
  const [, taskId] = /^\/exchanges\/([^/]+)$/.exec(path) ?? [];
  return (
    <>
      <nav className="sections" aria-label="Разделы">
        <Link to="/">Очередь проблем</Link>
        <Link to="/exchanges">Обмен</Link>
        <Link to="/unprocessed">Неразобранные</Link>
      </nav>
      {path === '/' ? (
        <ProblemQueue query={query} />
      ) : path === '/exchanges' ? (
        <ExchangeList query={query} />
      ) : path === '/unprocessed' ? (
        <Unprocessed query={query} />
      ) : taskId ? (
        <ExchangeCard key={taskId} taskId={taskId} />
      ) : (
        <p>Такой страницы нет.</p>
      )}
    </>
  );
}
