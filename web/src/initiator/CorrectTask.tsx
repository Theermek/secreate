import { useCallback } from 'react';
import { getMyTask } from '../api/client';
import { LoadError } from '../LoadError';
import { Link } from '../router';
import { useLoaded } from '../useLoaded';
import { TaskForm } from './TaskForm';

export function CorrectTask({
  login,
  taskId,
}: {
  login: string;
  taskId: string;
}) {
  // Без обновления: оно сменило бы экран под руками, пока форма отправляется.
  const load = useCallback(
    (signal: AbortSignal) => getMyTask(taskId, signal),
    [taskId],
  );
  const { data: task, error } = useLoaded(load);

  if (error !== undefined) {
    return (
      <>
        <LoadError error={error} stale={false} />
        <Link to={`/tasks/${taskId}`}>Вернуться к заданию</Link>
      </>
    );
  }
  if (!task) return <p>Загрузка…</p>;

  const lost = task.correctionReason === 'LOST';
  return (
    <>
      <p>
        <Link to={`/tasks/${task.id}`}>Задание №{task.number}</Link>
      </p>
      <h1>{lost ? 'Создать заново' : 'Исправить'}</h1>
      {task.correctedBy ? (
        <p>
          Новое задание уже создано:{' '}
          <Link to={`/tasks/${task.correctedBy.id}`}>
            №{task.correctedBy.number}
          </Link>
        </p>
      ) : task.canCorrect ? (
        <>
          <p className="notice notice-warning">{task.explanation}</p>
          <TaskForm login={login} corrects={task} />
        </>
      ) : (
        <p>Это задание исправлять не нужно.</p>
      )}
    </>
  );
}
