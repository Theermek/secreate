import type { Answer, Problem } from './client';
import type { operations } from './schema';

export function json<O extends keyof operations>(
  status: number,
  body: Answer<O>,
): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

export function problem(
  status: number,
  code: Problem['code'],
  detail: string,
  extra: Pick<Problem, 'task' | 'fields'> = {},
): Response {
  const body: Problem = { status, code, detail, ...extra };
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/problem+json' },
  });
}
