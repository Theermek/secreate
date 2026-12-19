import { isOutcomeUnknown } from './api/client';

interface Props {
  error: unknown;
  /** На экране остались прежние данные. */
  stale: boolean;
}

export function LoadError({ error, stale }: Props) {
  const text =
    !isOutcomeUnknown(error) && error instanceof Error
      ? error.message
      : 'Сервер не отвечает.';
  return (
    <p role="alert" className="notice notice-warning">
      {text}
      {stale && ' Показаны последние полученные данные.'}
    </p>
  );
}
