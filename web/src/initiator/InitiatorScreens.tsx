import { Link, useLocation } from '../router';
import { CorrectTask } from './CorrectTask';
import { TaskCard } from './TaskCard';
import { TaskForm } from './TaskForm';
import { TaskList } from './TaskList';

export function InitiatorScreens({ login }: { login: string }) {
  const { path, query } = useLocation();
  if (path === '/') return <TaskList query={query} />;
  if (path === '/tasks/new') {
    return (
      <>
        <h1>Новое задание</h1>
        <TaskForm login={login} />
      </>
    );
  }
  const [, taskId, correct] = /^\/tasks\/([^/]+)(\/correct)?$/.exec(path) ?? [];
  if (taskId && correct) {
    return <CorrectTask key={taskId} login={login} taskId={taskId} />;
  }
  if (taskId) return <TaskCard key={taskId} taskId={taskId} />;
  return (
    <p>
      Такой страницы нет. <Link to="/">Мои задания</Link>
    </p>
  );
}
