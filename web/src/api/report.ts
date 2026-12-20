import { type Answer, request } from './client';
import type { operations } from './schema';

export type ReportQuery = operations['getReport']['parameters']['query'];

export async function getReport(
  { from, to, result, page, size }: ReportQuery,
  signal: AbortSignal,
): Promise<Answer<'getReport'>> {
  const query = new URLSearchParams({ from, to });
  if (result) query.set('result', result);
  if (page) query.set('page', String(page));
  if (size) query.set('size', String(size));
  return (await request('GET', `/api/report?${query}`, {
    signal,
  })) as Answer<'getReport'>;
}
