import type { components, operations } from './schema';

type Schemas = components['schemas'];
export type User = Schemas['User'];
export type Problem = Schemas['Problem'];
export type NewTask = Schemas['NewTask'];
export type TaskContent = Schemas['TaskContent'];
export type TaskDetails = Schemas['TaskDetails'];
export type TaskKind = Schemas['TaskKind'];
export type TaskLink = Schemas['TaskLink'];
export type TaskState = Schemas['TaskState'];
export type TaskSummary = Schemas['TaskSummary'];
export type Cause = Schemas['Cause'];
export type Delivery = Schemas['Delivery'];
export type ExchangeDetails = Schemas['ExchangeDetails'];
export type ExchangeSummary = Schemas['ExchangeSummary'];
export type ExternalMessage = Schemas['ExternalMessage'];
export type ExternalStatus = Schemas['ExternalStatus'];
export type ProblemGroup = Schemas['ProblemGroup'];
export type ProblemKind = Schemas['ProblemKind'];
export type ProblemListItem = Schemas['ProblemListItem'];
export type TaskProblem = Schemas['TaskProblem'];
export type UnprocessedMessage = Schemas['UnprocessedMessage'];

type JsonOf<R> = R extends { content: { 'application/json': infer B } }
  ? B
  : never;

/** Тело успешного ответа операции из контракта. */
export type Answer<O extends keyof operations> = {
  [S in keyof operations[O]['responses']]: JsonOf<
    operations[O]['responses'][S]
  >;
}[keyof operations[O]['responses']];

/** Сервер ответил ошибкой по контракту. */
export class ApiError extends Error {
  constructor(readonly problem: Problem) {
    super(problem.detail);
  }
}

/** Понятного ответа нет: запрос мог выполниться, а мог и нет. */
export class NoAnswerError extends Error {}

export function isProblem(error: unknown, code: Problem['code']): boolean {
  return error instanceof ApiError && error.problem.code === code;
}

/** Исход неизвестен: ответа не было либо сервер сломался посреди работы. */
export function isOutcomeUnknown(error: unknown): boolean {
  return !(error instanceof ApiError) || error.problem.status >= 500;
}

const TIMEOUT_MS = 15_000;

let sessionDoubted = () => {};

/** Обработчик вызывается, когда ответ показал, что вход закончился или сменился. */
export function onSessionDoubt(handler: () => void): () => void {
  sessionDoubted = handler;
  return () => {
    sessionDoubted = () => {};
  };
}

interface Options {
  body?: unknown;
  headers?: Record<string, string>;
  signal?: AbortSignal;
}

async function call(
  method: string,
  path: string,
  { body, headers, signal }: Options,
): Promise<unknown> {
  const timeout = AbortSignal.timeout(TIMEOUT_MS);
  let response: Response;
  let answer: unknown;
  try {
    response = await fetch(path, {
      method,
      headers: {
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        ...headers,
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
    });
    if (response.status === 204) return undefined;
    answer = await response.json();
  } catch (cause) {
    throw new NoAnswerError('Сервер не ответил', { cause });
  }
  if (response.ok) return answer;
  // Прокси отвечает на недоступность сервера своим телом, а не по контракту.
  if (!isProblemBody(answer)) {
    throw new NoAnswerError(`Непонятный ответ, код ${response.status}`);
  }
  throw new ApiError(answer);
}

function isProblemBody(value: unknown): value is Problem {
  return (
    typeof value === 'object' &&
    value !== null &&
    'code' in value &&
    'detail' in value &&
    'status' in value
  );
}

function xsrfToken(): string | undefined {
  const value = document.cookie
    .split('; ')
    .find((cookie) => cookie.startsWith('XSRF-TOKEN='))
    ?.slice('XSRF-TOKEN='.length);
  return value && decodeURIComponent(value);
}

/** Сервер выдаёт cookie и вместе с 401, поэтому сам ответ здесь не важен. */
async function refreshXsrfToken(): Promise<void> {
  await call('GET', '/api/session', {}).catch(() => {});
}

/** Запрос с CSRF и реакцией на конец входа. */
export async function request(
  method: string,
  path: string,
  options: Options = {},
): Promise<unknown> {
  const send = () =>
    call(method, path, {
      ...options,
      headers:
        method === 'GET'
          ? options.headers
          : { ...options.headers, 'X-XSRF-TOKEN': xsrfToken() ?? '' },
    });
  try {
    if (method !== 'GET' && !xsrfToken()) await refreshXsrfToken();
    try {
      return await send();
    } catch (error) {
      // Запрос с устаревшим токеном отвергнут до обработки, повторять безопасно.
      if (!isProblem(error, 'CSRF')) throw error;
      await refreshXsrfToken();
      return await send();
    }
  } catch (error) {
    const doubted =
      isProblem(error, 'UNAUTHENTICATED') || isProblem(error, 'FORBIDDEN');
    if (doubted && !options.signal?.aborted) sessionDoubted();
    throw error;
  }
}

/** Мимо `request`: 401 здесь обычный ответ, а не повод проверить вход. */
export async function getSession(): Promise<User> {
  return (await call('GET', '/api/session', {})) as Answer<'getSession'>;
}

export async function login(name: string, password: string): Promise<User> {
  return (await request('POST', '/api/session', {
    body: { login: name, password },
  })) as Answer<'login'>;
}

export async function logout(): Promise<void> {
  await request('DELETE', '/api/session');
}

export type TaskQuery = NonNullable<
  operations['listMyTasks']['parameters']['query']
>;

export async function listMyTasks(
  { state, q, page, size }: TaskQuery,
  signal: AbortSignal,
): Promise<Answer<'listMyTasks'>> {
  const query = new URLSearchParams();
  for (const value of state ?? []) query.append('state', value);
  if (q) query.set('q', q);
  if (page) query.set('page', String(page));
  if (size) query.set('size', String(size));
  return (await request('GET', `/api/tasks?${query}`, {
    signal,
  })) as Answer<'listMyTasks'>;
}

export async function getMyTask(
  taskId: string,
  signal: AbortSignal,
): Promise<TaskDetails> {
  return (await request('GET', `/api/tasks/${encodeURIComponent(taskId)}`, {
    signal,
  })) as Answer<'getMyTask'>;
}

/** Повтор с тем же ключом возвращает уже созданное задание. */
export async function createTask(
  task: NewTask,
  key: string,
): Promise<TaskDetails> {
  return (await request('POST', '/api/tasks', {
    body: task,
    headers: { 'Idempotency-Key': key },
  })) as Answer<'createTask'>;
}
