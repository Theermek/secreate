import { useRef, useState } from 'react';
import { isOutcomeUnknown, isProblem } from '../api/client';
import { errorText } from '../LoadError';

/**
 * Одно действие оператора. Повторно само не отправляется: после отказа или
 * потерянного ответа оператор смотрит на свежие данные и решает заново.
 */
export function useAction(reload: () => void) {
  const [sending, setSending] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  // Второе нажатие может прийти раньше, чем React заблокирует кнопку.
  const busy = useRef(false);
  const lastFailed = useRef(false);

  /** `true`, если больше спрашивать оператора не о чем. */
  const run = async (action: () => Promise<void>): Promise<boolean> => {
    if (busy.current) return false;
    busy.current = true;
    setSending(true);
    setMessage(null);
    let finished = true;
    lastFailed.current = false;
    try {
      await action();
    } catch (error) {
      lastFailed.current = true;
      if (isOutcomeUnknown(error)) {
        setMessage(
          'Ответ не получен, действие могло выполниться. Проверьте состояние.',
        );
      } else if (isProblem(error, 'VALIDATION')) {
        setMessage(errorText(error));
        finished = false;
      } else {
        setMessage(`${errorText(error)}. Данные обновлены, решите заново.`);
      }
    }
    busy.current = false;
    setSending(false);
    reload();
    return finished;
  };

  /** Последнее действие не прошло или его исход неизвестен. */
  const failed = () => lastFailed.current;

  return { sending, message, run, failed };
}
