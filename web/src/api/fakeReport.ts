import type { TaskKind } from './client';
import { json, problem } from './fakeResponses';

export interface Reportable {
  id: string;
  number: number;
  subject: string;
  kind: TaskKind;
  author: string;
  result: 'SUCCEEDED' | 'FAILED';
  resultAt: string;
  underReview: boolean;
}

/** `all` — задания с результатом, уже отобранные по роли. Дни считаются по UTC. */
export function report(all: Reportable[], query: URLSearchParams): Response {
  const from = query.get('from') ?? '';
  const to = query.get('to') ?? '';
  if (!from || !to || from > to) {
    return problem(400, 'VALIDATION', 'Начало периода позже конца');
  }
  const period = all.filter(({ resultAt }) => {
    const day = resultAt.slice(0, 10);
    return day >= from && day <= to;
  });
  const result = query.get('result');
  const listed = period.filter((item) => !result || item.result === result);
  const page = Number(query.get('page') ?? 0);
  const size = Number(query.get('size') ?? 20);
  return json<'getReport'>(200, {
    page,
    size,
    total: listed.length,
    succeeded: period.filter((item) => item.result === 'SUCCEEDED').length,
    failed: period.filter((item) => item.result === 'FAILED').length,
    underReview: period.filter((item) => item.underReview).length,
    timeZone: 'UTC',
    items: listed
      .slice(page * size, (page + 1) * size)
      .map(({ id, ...item }) => ({ taskId: id, ...item })),
  });
}
