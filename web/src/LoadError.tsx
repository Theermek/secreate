import { ApiError } from './api/client';

/** Ответ по контракту, в том числе 500, несёт текст для пользователя. */
export function errorText(error: unknown): string {
  return error instanceof ApiError ? error.message : 'Сервер не отвечает.';
}

interface Props {
  error: unknown;
  /** На экране остались прежние данные. */
  stale: boolean;
}

export function LoadError({ error, stale }: Props) {
  return (
    <p role="alert" className="notice notice-warning">
      {errorText(error)}
      {stale && ' Показаны последние полученные данные.'}
    </p>
  );
}
