import type {
  NewTask,
  Problem,
  TaskDetails,
  TaskState,
  TaskSummary,
  User,
} from './client';
import {
  handleOperator,
  type OperatorState,
  sampleOperatorState,
} from './fakeOperator';
import { type Reportable, report } from './fakeReport';
import { json, problem } from './fakeResponses';

/**
 * Поддельный API для тестов и для `npx vite --mode fake`. Данные проверяет компилятор
 * по типам из контракта. В рабочую сборку не попадает. CSRF он не проверяет:
 * это делает настоящий сервер.
 */

const USERS: (User & { password: string })[] = [
  { login: 'anna', name: 'Анна', role: 'INITIATOR', password: 'anna' },
  { login: 'boris', name: 'Борис', role: 'INITIATOR', password: 'boris' },
  { login: 'operator1', name: 'Ольга', role: 'OPERATOR', password: 'demo' },
];

interface StoredTask {
  author: string;
  task: TaskDetails;
}

interface State {
  user: string | null;
  tasks: StoredTask[];
  keys: Record<string, { body: string; taskId: string }>;
  operator?: OperatorState;
}

type Failure = 'lost' | 'unavailable' | 'internal';

export interface FakeRequest {
  method: string;
  path: string;
  key: string | null;
}

interface FakeOptions {
  /** Вошедший пользователь. */
  user?: string;
  /** Здесь данные переживают перезагрузку страницы. */
  storage?: Storage;
}

export class FakeApi {
  /** Все принятые запросы, по порядку. */
  readonly requests: FakeRequest[] = [];
  private nextFailure: Failure | null = null;
  private readonly storage: Storage | undefined;
  private state: State;

  constructor({ user, storage }: FakeOptions = {}) {
    this.storage = storage;
    const saved = storage?.getItem('fake-api');
    this.state = saved
      ? JSON.parse(saved)
      : { user: user ?? null, tasks: sampleTasks(), keys: {} };
  }

  /**
   * Следующее создание задания: `lost` — создано, но ответ потерян; `unavailable` —
   * до сервера не дошло, ответил прокси; `internal` — сервер ответил 500.
   */
  failNextCreate(failure: Failure): void {
    this.nextFailure = failure;
  }

  get creations(): FakeRequest[] {
    return this.requests.filter(
      ({ method, path }) => method === 'POST' && path === '/api/tasks',
    );
  }

  private loseNextAction = false;

  private reportable({ login, role }: User): Reportable[] {
    if (role === 'INITIATOR') {
      return this.state.tasks
        .filter(({ author }) => author === login)
        .flatMap(({ author, task }) => {
          if (task.state !== 'DONE' && task.state !== 'FAILED') return [];
          const { id, number, subject, kind, underReview } = task;
          const result = task.state === 'DONE' ? 'SUCCEEDED' : 'FAILED';
          const resultAt = task.resultAt ?? task.updatedAt;
          return [
            {
              id,
              number,
              subject,
              kind,
              author,
              result,
              resultAt,
              underReview,
            },
          ];
        });
    }
    return this.operatorState.exchanges.flatMap((exchange) => {
      const { id, number, subject, author, result, content } = exchange;
      if (!result) return [];
      return [
        {
          id,
          number,
          subject,
          author,
          result,
          kind: content.kind,
          resultAt:
            exchange.messages.find(
              (message) => message.id === exchange.resultMessageId,
            )?.occurredAt ?? exchange.createdAt,
          underReview: exchange.openProblems.includes('RESULT_CONFLICT'),
        },
      ];
    });
  }

  /** Следующее действие оператора выполнится, а ответ на него потеряется. */
  loseNextActionAnswer(): void {
    this.loseNextAction = true;
  }

  /** Задание изменилось без участия этого оператора. */
  changeElsewhere(taskNumber: number): void {
    const exchange = this.operatorState.exchanges.find(
      ({ number }) => number === taskNumber,
    );
    if (exchange) {
      exchange.revision += 1;
      exchange.history.unshift({
        at: new Date().toISOString(),
        actor: 'AUTO',
        type: 'DELIVERY_CHANGED',
        text: 'Изменено без оператора',
      });
    }
    this.save();
  }

  private get operatorState(): OperatorState {
    this.state.operator ??= sampleOperatorState();
    return this.state.operator;
  }

  /** Вход закончился, например после перезапуска сервера. */
  expireSession(): void {
    this.state.user = null;
    this.save();
  }

  fetch = async (
    input: RequestInfo | URL,
    init: RequestInit = {},
  ): Promise<Response> => {
    const url = new URL(String(input), 'http://fake');
    const method = init.method ?? 'GET';
    const headers = new Headers(init.headers);
    this.requests.push({
      method,
      path: url.pathname,
      key: headers.get('Idempotency-Key'),
    });
    // Потерянный ответ не отменяет записанное на сервере.
    try {
      return this.handle(method, url, headers, init.body);
    } finally {
      this.save();
    }
  };

  private save(): void {
    this.storage?.setItem('fake-api', JSON.stringify(this.state));
  }

  private handle(
    method: string,
    url: URL,
    headers: Headers,
    rawBody: BodyInit | null | undefined,
  ): Response {
    const body = rawBody ? JSON.parse(String(rawBody)) : undefined;
    if (url.pathname === '/api/session' && method === 'POST') {
      return this.login(body);
    }
    const user = USERS.find(({ login }) => login === this.state.user);
    if (!user) return problem(401, 'UNAUTHENTICATED', 'Войдите в систему');
    if (url.pathname === '/api/session') {
      if (method === 'GET') return json<'getSession'>(200, publicUser(user));
      this.state.user = null;
      return new Response(null, { status: 204 });
    }
    if (url.pathname === '/api/report') {
      return report(this.reportable(user), url.searchParams);
    }
    const forOperator = url.pathname.startsWith('/api/operator/');
    if (forOperator && user.role === 'OPERATOR') {
      const answer = handleOperator(
        this.operatorState,
        user.login,
        method,
        url,
        body,
      );
      if (method === 'POST' && this.loseNextAction) {
        this.loseNextAction = false;
        throw new TypeError('Failed to fetch');
      }
      return answer;
    }
    if (forOperator || user.role !== 'INITIATOR') {
      return problem(403, 'FORBIDDEN', 'Недостаточно прав');
    }
    const own = this.state.tasks
      .filter(({ author }) => author === user.login)
      .map(({ task }) => advance(task));
    if (url.pathname === '/api/tasks') {
      return method === 'POST'
        ? this.create(user.login, own, body, headers)
        : list(own, url.searchParams);
    }
    const task = own.find(({ id }) => url.pathname === `/api/tasks/${id}`);
    return task
      ? json<'getMyTask'>(200, task)
      : problem(404, 'NOT_FOUND', 'Задание не найдено');
  }

  private login(body: { login: string; password: string }): Response {
    const user = USERS.find(
      ({ login, password }) =>
        login === body.login && password === body.password,
    );
    if (!user) {
      return problem(401, 'BAD_CREDENTIALS', 'Неверный логин или пароль');
    }
    this.state.user = user.login;
    return json<'login'>(200, publicUser(user));
  }

  private create(
    author: string,
    own: TaskDetails[],
    body: NewTask,
    headers: Headers,
  ): Response {
    const failure = this.nextFailure;
    this.nextFailure = null;
    if (failure === 'unavailable') {
      return new Response('<h1>502 Bad Gateway</h1>', { status: 502 });
    }
    if (failure === 'internal') {
      return problem(500, 'INTERNAL', 'Внутренняя ошибка');
    }
    const response = this.createOnce(author, own, body, headers);
    if (failure === 'lost') throw new TypeError('Failed to fetch');
    return response;
  }

  private createOnce(
    author: string,
    own: TaskDetails[],
    body: NewTask,
    headers: Headers,
  ): Response {
    const content = {
      kind: body.kind,
      subject: body.subject.trim(),
      description: body.description.trim(),
      dueDate: body.dueDate ?? null,
    };
    // Ключ проверяется раньше содержания: повтор возвращает созданное (contract.md).
    const key = `${author}:${headers.get('Idempotency-Key')}`;
    const sent = JSON.stringify([content, body.correctsTaskId ?? null]);
    const used = this.state.keys[key];
    const existing = own.find(({ id }) => id === used?.taskId);
    if (used && existing) {
      return used.body === sent
        ? json<'createTask'>(200, existing)
        : problem(409, 'KEY_REUSED', 'Форма уже отправлена с другим текстом', {
            task: { id: existing.id, number: existing.number },
          });
    }

    const fields: NonNullable<Problem['fields']> = [];
    if (!content.subject) {
      fields.push({ field: 'subject', message: 'Укажите тему' });
    }
    if (!content.description) {
      fields.push({ field: 'description', message: 'Укажите описание' });
    }
    const today = new Date().toISOString().slice(0, 10);
    if (content.dueDate && content.dueDate < today) {
      fields.push({ field: 'dueDate', message: 'Срок уже прошёл' });
    }
    if (fields.length > 0) {
      return problem(400, 'VALIDATION', 'Проверьте заполнение', { fields });
    }

    const corrected = own.find(({ id }) => id === body.correctsTaskId);
    if (body.correctsTaskId && !corrected) {
      return problem(404, 'NOT_FOUND', 'Задание не найдено');
    }
    if (corrected?.correctedBy) {
      return problem(409, 'ALREADY_CORRECTED', 'Новое задание уже создано');
    }
    if (corrected && !corrected.canCorrect) {
      return problem(409, 'NOT_CORRECTABLE', 'Это задание нельзя исправить');
    }

    const task = newTask(
      100 + this.state.tasks.length,
      content,
      'SENDING',
      new Date(),
    );
    if (corrected) {
      task.corrects = { id: corrected.id, number: corrected.number };
      corrected.correctedBy = { id: task.id, number: task.number };
      corrected.canCorrect = false;
      corrected.correctionReason = null;
      setState(corrected, 'REPLACED', `Вместо него создано №${task.number}`);
    }
    this.state.tasks.push({ author, task });
    this.state.keys[key] = { body: sent, taskId: task.id };
    return json<'createTask'>(201, task);
  }
}

function publicUser({ login, name, role }: User): User {
  return { login, name, role };
}

function list(own: TaskDetails[], query: URLSearchParams): Response {
  const states = query.getAll('state');
  const q = query.get('q')?.trim().toLowerCase() ?? '';
  const page = Number(query.get('page') ?? 0);
  const size = Number(query.get('size') ?? 20);
  const found = own
    .filter(({ state }) => states.length === 0 || states.includes(state))
    .filter(
      ({ number, subject }) =>
        String(number) === q || subject.toLowerCase().includes(q),
    )
    .sort(
      (a, b) =>
        Number(b.actionRequired) - Number(a.actionRequired) ||
        b.number - a.number,
    );
  return json<'listMyTasks'>(200, {
    page,
    size,
    total: found.length,
    items: found.slice(page * size, (page + 1) * size).map(summary),
  });
}

function summary(task: TaskDetails): TaskSummary {
  return {
    id: task.id,
    number: task.number,
    kind: task.kind,
    subject: task.subject,
    state: task.state,
    underReview: task.underReview,
    actionRequired: task.actionRequired,
    delayed: task.delayed,
    explanation: task.explanation,
    createdAt: task.createdAt,
    updatedAt: task.updatedAt,
  };
}

const EXPLANATIONS: Record<TaskState, string> = {
  SENDING: 'Передаём задание внешней системе',
  IN_PROGRESS: 'Внешняя система приняла задание',
  CLARIFYING: 'Результата долго нет, разбирается оператор',
  ACTION_REQUIRED: 'Отказано: для доставки нужен желаемый срок',
  REPLACED: 'Вместо него создано новое задание',
  DONE: 'Работа исполнена',
  FAILED: 'Исполнитель не смог выполнить работу',
};

function setState(
  task: TaskDetails,
  state: TaskState,
  explanation = EXPLANATIONS[state],
): void {
  task.state = state;
  task.actionRequired = state === 'ACTION_REQUIRED';
  task.explanation = explanation;
  task.updatedAt = new Date().toISOString();
}

/** Новое задание само доходит до результата, чтобы экран было на чём смотреть. */
function advance(task: TaskDetails): TaskDetails {
  const age = Date.now() - Date.parse(task.createdAt);
  const at = new Date().toISOString();
  if (task.state === 'SENDING' && !task.delayed && age > 6_000) {
    if (task.kind === 'DELIVERY' && !task.content.dueDate) {
      setState(task, 'ACTION_REQUIRED');
      task.canCorrect = true;
      task.correctionReason = 'REJECTED';
      task.events.push({ at, type: 'REJECTED', text: task.explanation });
    } else {
      setState(task, 'IN_PROGRESS');
      task.events.push({ at, type: 'CONFIRMED', text: task.explanation });
    }
  } else if (task.state === 'IN_PROGRESS' && age > 15_000) {
    setState(task, 'DONE');
    task.resultAt = at;
    task.resultDetails = 'Сделано, замечаний нет';
    task.events.push({ at, type: 'SUCCEEDED', text: task.explanation });
  }
  return task;
}

function newTask(
  number: number,
  content: TaskDetails['content'],
  state: TaskState,
  created: Date,
): TaskDetails {
  const at = created.toISOString();
  return {
    id: crypto.randomUUID(),
    number,
    kind: content.kind,
    subject: content.subject,
    state,
    underReview: false,
    actionRequired: state === 'ACTION_REQUIRED',
    delayed: false,
    explanation: EXPLANATIONS[state],
    createdAt: at,
    updatedAt: at,
    content,
    canCorrect: state === 'ACTION_REQUIRED',
    correctionReason: state === 'ACTION_REQUIRED' ? 'REJECTED' : null,
    events: [{ at, type: 'CREATED', text: 'Задание создано' }],
  };
}

/** По заданию в каждом состоянии, кроме временного «В работе». */
export function sampleTasks(): StoredTask[] {
  const states: [TaskState, string, Partial<TaskDetails>][] = [
    [
      'SENDING',
      'Починить кондиционер',
      {
        delayed: true,
        explanation:
          'Связь задерживается. Задание сохранено и будет отправлено, создавать заново не нужно',
      },
    ],
    ['CLARIFYING', 'Проверить договор аренды', {}],
    ['ACTION_REQUIRED', 'Доставить документы в филиал', { kind: 'DELIVERY' }],
    [
      'ACTION_REQUIRED',
      'Отремонтировать <b>замок</b>',
      {
        correctionReason: 'LOST',
        explanation:
          'Внешняя система потеряла сведения о задании, исполнена ли работа — неизвестно. Уточните это и, если нужно, создайте задание заново',
      },
    ],
    [
      'DONE',
      'Заменить лампы в коридоре',
      { resultDetails: 'Заменено 12 ламп' },
    ],
    ['DONE', 'Проверить накладные', { underReview: true }],
    ['FAILED', 'Починить лифт', { resultDetails: 'Нет запчастей' }],
  ];
  const created = new Date(Date.now() - 3_600_000);
  return states.map(([state, subject, extra], index) => {
    const content = {
      kind: extra.kind ?? ('REPAIR' as const),
      subject,
      description: 'Подробности в заявке.\nПозвонить заранее.',
      dueDate: null,
    };
    const task = { ...newTask(index + 1, content, state, created), ...extra };
    if (state === 'DONE' || state === 'FAILED') task.resultAt = task.updatedAt;
    return { author: 'anna', task };
  });
}
