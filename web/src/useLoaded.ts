import { useEffect, useState } from 'react';

export const REFRESH_MS = 5_000;

interface Loaded<T> {
  data?: T;
  /** Последняя загрузка не удалась; `data` при этом прежние. */
  error?: unknown;
}

/**
 * Загружает данные и, если задан период, обновляет их, пока вкладка видна.
 * `load` должен быть стабильным: новая функция означает другие данные.
 */
export function useLoaded<T>(
  load: (signal: AbortSignal) => Promise<T>,
  refreshMs?: number,
): Loaded<T> {
  const [state, setState] = useState<Loaded<T> & { load?: typeof load }>({});

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let loading = false;

    const run = async () => {
      if (loading) return;
      clearTimeout(timer);
      loading = true;
      try {
        const data = await load(signal);
        if (!signal.aborted) setState({ load, data });
      } catch (error) {
        if (!signal.aborted) {
          setState((previous) => ({
            load,
            data: previous.load === load ? previous.data : undefined,
            error,
          }));
        }
      }
      loading = false;
      if (refreshMs && !signal.aborted) timer = setTimeout(tick, refreshMs);
    };
    // Скрытая вкладка не нагружает сервер, а при возврате обновляется сразу.
    const tick = () => {
      if (!document.hidden) run();
    };

    run();
    if (refreshMs) document.addEventListener('visibilitychange', tick);
    return () => {
      controller.abort();
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', tick);
    };
  }, [load, refreshMs]);

  return state.load === load ? state : {};
}
