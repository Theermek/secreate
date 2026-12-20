import {
  type Answer,
  type ExchangeDetails,
  type ProblemGroup,
  request,
} from './client';
import type { operations } from './schema';

type Query<O extends keyof operations> = NonNullable<
  operations[O]['parameters']['query']
>;

/** Пустые значения в адрес не попадают. */
function search(query: Record<string, string | number | boolean | undefined>) {
  const params = new URLSearchParams();
  for (const [name, value] of Object.entries(query)) {
    if (value !== undefined && value !== '') params.set(name, String(value));
  }
  return params.toString();
}

export async function listProblemGroups(
  signal: AbortSignal,
): Promise<ProblemGroup[]> {
  return (await request('GET', '/api/operator/problems/groups', {
    signal,
  })) as Answer<'listProblemGroups'>;
}

export async function listProblems(
  query: Query<'listProblems'>,
  signal: AbortSignal,
): Promise<Answer<'listProblems'>> {
  return (await request('GET', `/api/operator/problems?${search(query)}`, {
    signal,
  })) as Answer<'listProblems'>;
}

export async function listExchanges(
  query: Query<'listExchanges'>,
  signal: AbortSignal,
): Promise<Answer<'listExchanges'>> {
  return (await request('GET', `/api/operator/exchanges?${search(query)}`, {
    signal,
  })) as Answer<'listExchanges'>;
}

const exchangePath = (taskId: string) =>
  `/api/operator/exchanges/${encodeURIComponent(taskId)}`;

export async function getExchange(
  taskId: string,
  signal: AbortSignal,
): Promise<ExchangeDetails> {
  return (await request('GET', exchangePath(taskId), {
    signal,
  })) as Answer<'getExchange'>;
}

export async function sendNow(taskId: string, revision: number): Promise<void> {
  await request('POST', `${exchangePath(taskId)}/send-now`, {
    body: { revision },
  });
}

export async function checkStatus(taskId: string): Promise<void> {
  await request('POST', `${exchangePath(taskId)}/check-status`);
}

export async function dismissProblem(
  problemId: number,
  revision: number,
  reason: string,
): Promise<void> {
  await request('POST', `/api/operator/problems/${problemId}/dismiss`, {
    body: { revision, reason },
  });
}

export async function resolveConflict(
  problemId: number,
  revision: number,
  messageId: number,
  reason: string,
): Promise<void> {
  await request('POST', `/api/operator/problems/${problemId}/resolve`, {
    body: { revision, messageId, reason },
  });
}

export async function declareLost(
  problemId: number,
  revision: number,
  reason: string,
): Promise<void> {
  await request('POST', `/api/operator/problems/${problemId}/declare-lost`, {
    body: { revision, reason },
  });
}

export async function listUnprocessed(
  query: Query<'listUnprocessedMessages'>,
  signal: AbortSignal,
): Promise<Answer<'listUnprocessedMessages'>> {
  return (await request(
    'GET',
    `/api/operator/unprocessed-messages?${search(query)}`,
    { signal },
  )) as Answer<'listUnprocessedMessages'>;
}

export async function startReconciliation(): Promise<
  Answer<'startReconciliation'>
> {
  return (await request(
    'POST',
    '/api/operator/reconciliations',
  )) as Answer<'startReconciliation'>;
}

export async function listReconciliations(
  signal: AbortSignal,
): Promise<Answer<'listReconciliations'>> {
  return (await request('GET', '/api/operator/reconciliations', {
    signal,
  })) as Answer<'listReconciliations'>;
}

export async function getReconciliation(
  reconciliationId: number,
  query: Query<'getReconciliation'>,
  signal: AbortSignal,
): Promise<Answer<'getReconciliation'>> {
  return (await request(
    'GET',
    `/api/operator/reconciliations/${reconciliationId}?${search(query)}`,
    { signal },
  )) as Answer<'getReconciliation'>;
}

export async function closeUnprocessed(
  messageId: number,
  reason: string,
): Promise<void> {
  await request(
    'POST',
    `/api/operator/unprocessed-messages/${messageId}/close`,
    { body: { reason } },
  );
}
