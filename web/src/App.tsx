import { useEffect, useState } from 'react';

type Health = 'checking' | 'up' | 'down';

const labels: Record<Health, string> = {
  checking: 'проверяем…',
  up: 'работает',
  down: 'недоступен',
};

/** Заглушка каркаса: показывает, что страница видит сервер через прокси. */
export function App() {
  const [health, setHealth] = useState<Health>('checking');

  useEffect(() => {
    const controller = new AbortController();
    fetch('/api/health', { signal: controller.signal })
      .then((response) => setHealth(response.ok ? 'up' : 'down'))
      .catch(() => {
        if (!controller.signal.aborted) setHealth('down');
      });
    return () => controller.abort();
  }, []);

  return (
    <main>
      <h1>Обмен заданиями</h1>
      <p>Сервер: {labels[health]}</p>
    </main>
  );
}
