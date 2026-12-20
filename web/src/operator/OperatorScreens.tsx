import { Link, useLocation } from '../router';
import { ExchangeCard } from './ExchangeCard';
import { ExchangeList } from './ExchangeList';
import { ProblemQueue } from './ProblemQueue';
import { ReconciliationCard, Reconciliations } from './Reconciliation';
import { Unprocessed } from './Unprocessed';

export function OperatorNav() {
  return (
    <nav className="sections" aria-label="Разделы">
      <Link to="/">Очередь проблем</Link>
      <Link to="/exchanges">Обмен</Link>
      <Link to="/unprocessed">Неразобранные</Link>
      <Link to="/reconciliations">Сверка</Link>
    </nav>
  );
}

export function OperatorScreens() {
  const { path, query } = useLocation();
  const [, taskId] = /^\/exchanges\/([^/]+)$/.exec(path) ?? [];
  const [, runId] = /^\/reconciliations\/(\d+)$/.exec(path) ?? [];
  return (
    <>
      <OperatorNav />
      {path === '/' ? (
        <ProblemQueue query={query} />
      ) : path === '/exchanges' ? (
        <ExchangeList query={query} />
      ) : path === '/unprocessed' ? (
        <Unprocessed query={query} />
      ) : path === '/reconciliations' ? (
        <Reconciliations />
      ) : runId ? (
        <ReconciliationCard key={runId} id={Number(runId)} query={query} />
      ) : taskId ? (
        <ExchangeCard key={taskId} taskId={taskId} />
      ) : (
        <p>Такой страницы нет.</p>
      )}
    </>
  );
}
