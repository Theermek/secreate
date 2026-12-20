import type {
  Cause,
  Delivery,
  ExchangeDetails,
  ExternalMessage,
  ExternalStatus,
  ProblemKind,
  TaskProblem,
  UnprocessedMessage,
} from '../api/client';

export const DELIVERY: Record<Delivery, string> = {
  QUEUED: 'Приём не подтверждён',
  CONFIRMED: 'Принято внешней системой',
  REJECTED: 'Содержание отвергнуто',
  STOPPED: 'Отправка остановлена',
  LOST: 'Операция потеряна',
};

export const RESULTS = {
  NONE: 'Результата нет',
  SUCCEEDED: 'Выполнено',
  FAILED: 'Не выполнено',
} as const;

export const EXTERNAL_STATUS: Record<ExternalStatus, string> = {
  ACCEPTED: 'Принято',
  IN_PROGRESS: 'Выполняется',
  SUCCEEDED: 'Выполнено',
  FAILED: 'Не выполнено',
};

export const PROBLEMS: Record<ProblemKind, string> = {
  DELIVERY_DELAYED: 'Доставка задерживается',
  DELIVERY_STOPPED: 'Отправка остановлена',
  RESULT_OVERDUE: 'Нет результата',
  OPERATION_LOST: 'Внешняя система не знает операцию',
  RESULT_CONFLICT: 'Расхождение результатов',
  UNEXPECTED_MESSAGE: 'Неожиданное сообщение',
};

export const CAUSES: Record<Cause, string> = {
  CONNECTION_FAILED: 'нет соединения',
  TIMEOUT: 'нет ответа вовремя',
  UNAVAILABLE: 'внешняя система не принимает запросы',
  SERVER_ERROR: 'ошибка внешней системы',
  UNREADABLE_RESPONSE: 'непонятный ответ',
  ACCESS_DENIED: 'отказ в доступе',
  CONTRACT_VIOLATION: 'запрос не соответствует договорённости',
  NONE: '',
};

export const PROBLEM_STATUS: Record<TaskProblem['status'], string> = {
  OPEN: 'открыта',
  DISMISSED: 'снята с контроля',
  RESOLVED: 'закрыта',
};

export const OUTCOMES: Record<
  NonNullable<ExchangeDetails['attempts'][number]['outcome']>,
  string
> = {
  CONFIRMED: 'принята',
  REJECTED: 'отвергнута',
  NOT_DELIVERED: 'не доставлена',
  UNKNOWN: 'исход неизвестен',
  UNREADABLE: 'ответ не разобран',
  STOPPED: 'отправка остановлена',
};

export const EXTERNAL_OUTCOMES: Record<
  ExchangeDetails['external']['outcome'],
  string
> = {
  NEVER_ASKED: 'Статус ещё не запрашивали',
  FOUND: 'Операция известна',
  NOT_FOUND: 'Операция неизвестна',
  ERROR: 'Запрос не удался',
};

export const SOURCES: Record<ExternalMessage['source'], string> = {
  MESSAGE: 'сообщение',
  SUBMIT_RESPONSE: 'ответ на отправку',
  STATUS_CHECK: 'запрос статуса',
  RECONCILIATION: 'сверка',
};

export const DISPOSITIONS: Record<ExternalMessage['disposition'], string> = {
  APPLIED: 'применено',
  DUPLICATE: 'повтор',
  STALE: 'устарело',
  CONFLICT: 'расхождение',
};

export const UNPROCESSED: Record<UnprocessedMessage['problem'], string> = {
  UNREADABLE: 'Не разобрать',
  UNKNOWN_OPERATION: 'Неизвестная операция',
  TOO_LARGE: 'Слишком большое',
};

export function actorName(actor: string): string {
  if (actor === 'AUTO') return 'автоматика';
  return actor === 'EXTERNAL' ? 'внешняя система' : actor;
}

export function problemTitle(kind: ProblemKind, cause: Cause): string {
  return CAUSES[cause] ? `${PROBLEMS[kind]}: ${CAUSES[cause]}` : PROBLEMS[kind];
}
