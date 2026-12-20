import type {
  ExchangeDetails,
  ExchangeSummary,
  ExternalMessage,
  ProblemGroup,
  ProblemKind,
  ProblemListItem,
  TaskProblem,
  UnprocessedMessage,
} from './client';
import { json, problem } from './fakeResponses';
import type { components } from './schema';

/**
 * Операторская часть поддельного API. Правила состояний повторены лишь настолько,
 * чтобы на экранах было видно последствие действия.
 */

type Run = components['schemas']['Reconciliation'];

export interface OperatorState {
  exchanges: ExchangeDetails[];
  unprocessed: UnprocessedMessage[];
  /** Новые первыми. */
  runs?: Run[];
}

/** Сверка «идёт» несколько секунд, чтобы на экране был виден ход. */
const RUN_MS = 4_000;

function reconciliations(state: OperatorState): Run[] {
  state.runs ??= [];
  for (const run of state.runs) {
    if (
      run.status === 'RUNNING' &&
      Date.now() - Date.parse(run.startedAt) >= RUN_MS
    ) {
      run.status = 'COMPLETED';
      run.finishedAt = new Date().toISOString();
      run.compared = state.exchanges.length + 1;
      run.counts = {
        updated: 0,
        conflict: 0,
        missingExternally: 1,
        unknownToUs: 1,
      };
    }
  }
  return state.runs;
}

function findings(state: OperatorState): components['schemas']['Finding'][] {
  const lost = state.exchanges.find(({ openProblems }) =>
    openProblems.includes('OPERATION_LOST'),
  );
  return [
    ...(lost
      ? [
          {
            type: 'MISSING_EXTERNALLY' as const,
            operationId: lost.operationId,
            task: { id: lost.id, number: lost.number },
            text: 'У нас приём подтверждён, у внешней системы операции нет',
          },
        ]
      : []),
    {
      type: 'UNKNOWN_TO_US',
      operationId: '00000000-0000-4000-8000-000000000001',
      task: null,
      text: 'Операция есть только во внешней системе',
    },
  ];
}

const REASON_LIMIT = 1000;

export function handleOperator(
  state: OperatorState,
  author: string,
  method: string,
  url: URL,
  body: { revision?: number; reason?: string; messageId?: number } | undefined,
): Response {
  const path = url.pathname.slice('/api/operator/'.length);
  const query = url.searchParams;
  const at = new Date().toISOString();

  if (path === 'reconciliations' && method === 'POST') {
    const runs = reconciliations(state);
    if (runs.some(({ status }) => status === 'RUNNING')) {
      return problem(409, 'RECONCILIATION_RUNNING', 'Сверка уже идёт');
    }
    const run: Run = {
      id: runs.length + 1,
      status: 'RUNNING',
      startedBy: author,
      startedAt: at,
      compared: 0,
      counts: {
        updated: 0,
        conflict: 0,
        missingExternally: 0,
        unknownToUs: 0,
      },
    };
    runs.unshift(run);
    return json<'startReconciliation'>(202, run);
  }
  if (method === 'GET') {
    if (path === 'reconciliations') {
      return json<'listReconciliations'>(200, reconciliations(state));
    }
    if (path.startsWith('reconciliations/')) {
      const run = reconciliations(state).find(
        ({ id }) => path === `reconciliations/${id}`,
      );
      if (!run) return notFound();
      const items = run.status === 'COMPLETED' ? findings(state) : [];
      return json<'getReconciliation'>(200, { run, ...page(items, query) });
    }
    if (path === 'problems/groups') {
      return json<'listProblemGroups'>(200, groups(state));
    }
    if (path === 'problems') {
      return json<'listProblems'>(200, page(problemItems(state, query), query));
    }
    if (path === 'exchanges') {
      return json<'listExchanges'>(200, page(found(state, query), query));
    }
    if (path === 'unprocessed-messages') {
      const closed = query.get('closed') === 'true';
      const items = state.unprocessed.filter(
        (message) => Boolean(message.closure) === closed,
      );
      return json<'listUnprocessedMessages'>(200, page(items, query));
    }
    const exchange = state.exchanges.find(
      ({ id }) => path === `exchanges/${id}`,
    );
    return exchange ? json<'getExchange'>(200, exchange) : notFound();
  }

  const reason = body?.reason?.trim() ?? '';
  const needsReason = !/\/(send-now|check-status)$/.test(path);
  if (needsReason && (!reason || reason.length > REASON_LIMIT)) {
    return problem(400, 'VALIDATION', 'Укажите причину');
  }

  const [, messageId] = /^unprocessed-messages\/(\d+)\/close$/.exec(path) ?? [];
  if (messageId) {
    const message = state.unprocessed.find(
      ({ id }) => id === Number(messageId),
    );
    if (!message) return notFound();
    if (message.closure) {
      return problem(409, 'STATE_CHANGED', 'Запись уже закрыта');
    }
    message.closure = { by: author, at, reason };
    return new Response(null, { status: 204 });
  }

  const [, taskId, command] =
    /^exchanges\/([^/]+)\/(send-now|check-status)$/.exec(path) ?? [];
  const [, problemId, verb] =
    /^problems\/(\d+)\/(dismiss|resolve|declare-lost)$/.exec(path) ?? [];
  const exchange = state.exchanges.find(
    ({ id, problems }) =>
      id === taskId || problems.some((item) => item.id === Number(problemId)),
  );
  if (!exchange) return notFound();
  const record = (type: ExchangeDetails['history'][number]['type']) =>
    exchange.history.unshift({
      at,
      actor: author,
      type,
      text: HISTORY[type] ?? type,
      reason: reason || null,
    });

  if (command === 'check-status') {
    if (!exchange.allowedActions.includes('CHECK_STATUS')) return notAllowed();
    exchange.external = { ...exchange.external, askedAt: at };
    record('CHECK_REQUESTED');
    return json<'checkStatus'>(200, exchange);
  }
  if (body?.revision !== exchange.revision) {
    return problem(409, 'STATE_CHANGED', 'Состояние задания изменилось');
  }
  if (command === 'send-now') {
    if (!exchange.allowedActions.includes('SEND_NOW')) return notAllowed();
    exchange.delivery = 'QUEUED';
    exchange.nextAttemptAt = at;
    exchange.revision += 1;
    record('SEND_REQUESTED');
    return json<'sendNow'>(200, exchange);
  }

  const target = exchange.problems.find(({ id }) => id === Number(problemId));
  if (!target) return notFound();
  if (verb === 'dismiss') {
    if (!target.allowedActions.includes('DISMISS')) return notAllowed();
    target.status = 'DISMISSED';
    target.dismissal = {
      by: author,
      at,
      reason,
      known: { delivery: exchange.delivery, result: exchange.result },
    };
    target.allowedActions = target.allowedActions.filter(
      (a) => a !== 'DISMISS',
    );
    record('PROBLEM_DISMISSED');
  } else if (verb === 'resolve') {
    if (!target.allowedActions.includes('RESOLVE_CONFLICT')) {
      return notAllowed();
    }
    const chosen = exchange.messages.find(({ id }) => id === body.messageId);
    if (chosen?.status !== 'SUCCEEDED' && chosen?.status !== 'FAILED') {
      return problem(400, 'VALIDATION', 'Выберите окончательное сообщение');
    }
    exchange.result = chosen.status;
    exchange.resultMessageId = chosen.id;
    close(target, at);
    record('RESULT_CHANGED');
  } else {
    if (!target.allowedActions.includes('DECLARE_LOST')) return notAllowed();
    exchange.delivery = 'LOST';
    close(target, at);
    record('OPERATION_DECLARED_LOST');
  }
  exchange.revision += 1;
  exchange.openProblems = openKinds(exchange.problems);
  return json<'getExchange'>(200, exchange);
}

const HISTORY: Partial<
  Record<ExchangeDetails['history'][number]['type'], string>
> = {
  CHECK_REQUESTED: 'Запрошен статус',
  SEND_REQUESTED: 'Отправить сейчас',
  PROBLEM_DISMISSED: 'Проблема снята с контроля',
  RESULT_CHANGED: 'Выбран результат',
  OPERATION_DECLARED_LOST: 'Операция признана потерянной',
};

const notFound = () => problem(404, 'NOT_FOUND', 'Не найдено');
const notAllowed = () =>
  problem(409, 'ACTION_NOT_ALLOWED', 'Действие сейчас недоступно');

function close(target: TaskProblem, at: string): void {
  target.status = 'RESOLVED';
  target.resolvedAt = at;
  target.allowedActions = [];
}

function openKinds(problems: TaskProblem[]): ProblemKind[] {
  return problems
    .filter(({ status }) => status === 'OPEN')
    .map(({ kind }) => kind);
}

function matches(exchange: ExchangeSummary, q: string): boolean {
  return (
    String(exchange.number) === q || exchange.subject.toLowerCase().includes(q)
  );
}

const searchText = (query: URLSearchParams) =>
  query.get('q')?.trim().toLowerCase() ?? '';

function found(
  state: OperatorState,
  query: URLSearchParams,
): ExchangeSummary[] {
  const delivery = query.get('delivery');
  const result = query.get('result');
  return state.exchanges
    .filter(
      (exchange) =>
        (!delivery || exchange.delivery === delivery) &&
        (!result || (exchange.result ?? 'NONE') === result) &&
        matches(exchange, searchText(query)),
    )
    .sort((a, b) => b.number - a.number)
    .map((exchange) => ({
      id: exchange.id,
      number: exchange.number,
      subject: exchange.subject,
      author: exchange.author,
      delivery: exchange.delivery,
      result: exchange.result,
      openProblems: exchange.openProblems,
      createdAt: exchange.createdAt,
    }));
}

function problemItems(
  state: OperatorState,
  query: URLSearchParams,
): ProblemListItem[] {
  const kind = query.get('kind');
  const cause = query.get('cause');
  return state.exchanges
    .filter((exchange) => matches(exchange, searchText(query)))
    .flatMap((exchange) =>
      exchange.problems.map((item) => ({
        ...item,
        task: { id: exchange.id, number: exchange.number },
        subject: exchange.subject,
      })),
    )
    .filter(
      (item) =>
        item.status === 'OPEN' &&
        (!kind || item.kind === kind) &&
        (!cause || item.cause === cause),
    )
    .sort((a, b) => a.openedAt.localeCompare(b.openedAt));
}

function groups(state: OperatorState): ProblemGroup[] {
  const result: ProblemGroup[] = [];
  for (const item of problemItems(state, new URLSearchParams())) {
    const group = result.find(
      ({ kind, cause }) => kind === item.kind && cause === item.cause,
    );
    if (group) group.count += 1;
    else {
      const { kind, cause, openedAt } = item;
      result.push({ kind, cause, count: 1, oldestOpenedAt: openedAt });
    }
  }
  return result.sort((a, b) => b.count - a.count);
}

function page<T>(items: T[], query: URLSearchParams) {
  const number = Number(query.get('page') ?? 0);
  const size = Number(query.get('size') ?? 20);
  return {
    page: number,
    size,
    total: items.length,
    items: items.slice(number * size, (number + 1) * size),
  };
}

/** По заданию на каждый вид проблемы и одно отвергнутое. */
export function sampleOperatorState(): OperatorState {
  const at = (minutesAgo: number) =>
    new Date(Date.now() - minutesAgo * 60_000).toISOString();
  const message = (
    id: number,
    status: ExternalMessage['status'],
    version: number,
    disposition: ExternalMessage['disposition'],
  ): ExternalMessage => ({
    id,
    source: 'MESSAGE',
    receivedAt: at(20),
    version,
    status,
    occurredAt: at(21),
    details: status === 'FAILED' ? 'Нет запчастей' : null,
    disposition,
  });

  let problemId = 0;
  const open = (
    kind: ProblemKind,
    cause: TaskProblem['cause'],
    allowedActions: TaskProblem['allowedActions'],
  ): TaskProblem => {
    problemId += 1;
    return {
      id: problemId,
      kind,
      cause,
      status: 'OPEN',
      allowedActions,
      openedAt: at(60 - problemId),
    };
  };

  const make = (
    number: number,
    subject: string,
    extra: Partial<ExchangeDetails>,
  ): ExchangeDetails => ({
    id: crypto.randomUUID(),
    number,
    subject,
    author: 'anna',
    delivery: 'QUEUED',
    result: null,
    createdAt: at(90),
    revision: 1,
    operationId: crypto.randomUUID(),
    content: {
      kind: 'REPAIR',
      subject,
      description: 'Подробности в заявке.',
    },
    appliedVersion: 0,
    attemptInProgress: false,
    nextAttemptAt: null,
    nextCheckAt: null,
    allowedActions: ['SEND_NOW'],
    external: { outcome: 'NEVER_ASKED' },
    differences: [],
    problems: [],
    attempts: [],
    attemptsTotal: 0,
    messages: [],
    history: [
      { at: at(90), actor: 'anna', type: 'TASK_CREATED', text: 'Создано' },
    ],
    ...extra,
    openProblems: openKinds(extra.problems ?? []),
  });

  const attempt = (
    outcome: ExchangeDetails['attempts'][number]['outcome'],
    error: string,
  ) => ({
    attempts: [
      {
        id: crypto.randomUUID(),
        startedAt: at(5),
        finishedAt: at(5),
        initiatedBy: 'AUTO',
        outcome,
        httpStatus: null,
        error,
      },
    ],
    attemptsTotal: 7,
  });

  return {
    exchanges: [
      make(201, 'Починить кондиционер', {
        ...attempt('NOT_DELIVERED', 'Соединение не установлено'),
        nextAttemptAt: at(-1),
        problems: [open('DELIVERY_DELAYED', 'CONNECTION_FAILED', ['DISMISS'])],
      }),
      make(202, 'Заменить замок', {
        ...attempt('NOT_DELIVERED', 'Соединение не установлено'),
        problems: [open('DELIVERY_DELAYED', 'CONNECTION_FAILED', ['DISMISS'])],
      }),
      make(203, 'Доставить мебель', {
        ...attempt('STOPPED', 'Отказ в доступе'),
        delivery: 'STOPPED',
        problems: [open('DELIVERY_STOPPED', 'ACCESS_DENIED', [])],
      }),
      make(204, 'Проверить договор', {
        delivery: 'CONFIRMED',
        appliedVersion: 2,
        allowedActions: ['CHECK_STATUS'],
        nextCheckAt: at(-4),
        external: {
          outcome: 'FOUND',
          askedAt: at(2),
          status: 'IN_PROGRESS',
          version: 2,
        },
        messages: [message(1, 'IN_PROGRESS', 2, 'APPLIED')],
        problems: [open('RESULT_OVERDUE', 'NONE', ['DISMISS'])],
      }),
      make(205, 'Починить ворота', {
        delivery: 'CONFIRMED',
        appliedVersion: 1,
        allowedActions: ['CHECK_STATUS'],
        external: { outcome: 'NOT_FOUND', askedAt: at(3) },
        differences: ['Внешняя система не знает принятую операцию'],
        problems: [open('OPERATION_LOST', 'NONE', ['DISMISS', 'DECLARE_LOST'])],
      }),
      make(206, 'Починить лифт', {
        delivery: 'CONFIRMED',
        result: 'SUCCEEDED',
        resultMessageId: 2,
        appliedVersion: 4,
        allowedActions: ['CHECK_STATUS'],
        messages: [
          message(3, 'FAILED', 4, 'CONFLICT'),
          message(2, 'SUCCEEDED', 3, 'APPLIED'),
        ],
        problems: [open('RESULT_CONFLICT', 'NONE', ['RESOLVE_CONFLICT'])],
      }),
      make(207, 'Заменить окно', {
        delivery: 'CONFIRMED',
        result: 'FAILED',
        resultMessageId: 4,
        appliedVersion: 3,
        allowedActions: ['CHECK_STATUS'],
        messages: [message(4, 'FAILED', 3, 'APPLIED')],
        problems: [open('UNEXPECTED_MESSAGE', 'NONE', ['DISMISS'])],
      }),
      make(208, 'Доставить <b>пакет</b>', {
        delivery: 'REJECTED',
        rejectionReason: 'Для доставки нужен желаемый срок',
        allowedActions: [],
      }),
    ],
    unprocessed: [
      {
        id: 1,
        receivedAt: at(15),
        problem: 'UNREADABLE',
        error: 'Это не JSON',
        body: '<script>alert(1)</script>{ не json',
        closure: null,
      },
      {
        id: 2,
        receivedAt: at(40),
        problem: 'UNKNOWN_OPERATION',
        body: '{"operationId":"00000000-0000-0000-0000-000000000000"}',
        closure: null,
      },
    ],
  };
}
