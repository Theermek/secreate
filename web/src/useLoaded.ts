import { useCallback, useEffect, useRef, useState } from 'react';

export const REFRESH_MS = 5_000;

interface Loaded<T> {
  data?: T;
  /** Последняя загрузка не удалась; `data` при этом прежние. */
  error?: unknown;
}

/**
 * Загружает данные и, если задан период, обновляет их, пока вкладка видна.
 * `load` должен быть стабильным: новая функция означает другие данные.
 * `reload` загружает заново сразу, ответ начатой раньше загрузки отбрасывается.
 */
export function useLoaded<T>(
  load: (signal: AbortSignal) => Promise<T>,
  refreshMs?: number,
): Loaded<T> & { reload: () => void } {
  const [state, setState] = useState<Loaded<T> & { load?: typeof load }>({});
  const restart = useRef(() => {});

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let loading = false;
    let latest = 0;

    const run = async () => {
      clearTimeout(timer);
      loading = true;
      latest += 1;
      const mine = latest;
      const outdated = () => signal.aborted || mine !== latest;
      try {
        const data = await load(signal);
        if (outdated()) return;
        setState({ load, data });
      } catch (error) {
        if (outdated()) return;
        setState((previous) => ({
          load,
          data: previous.load === load ? previous.data : undefined,
          error,
        }));
      }
      loading = false;
      if (refreshMs) timer = setTimeout(tick, refreshMs);
    };
    // Скрытая вкладка не нагружает сервер, а при возврате обновляется сразу.
    const tick = () => {
      if (!document.hidden && !loading) run();
    };

    restart.current = run;
    run();
    if (refreshMs) document.addEventListener('visibilitychange', tick);
    return () => {
      controller.abort();
      clearTimeout(timer);
      document.removeEventListener('visibilitychange', tick);
    };
  }, [load, refreshMs]);

  const reload = useCallback(() => {
    restart.current();
  }, []);
  const current = state.load === load ? state : {};
  return { data: current.data, error: current.error, reload };
}
