// @vitest-environment jsdom
import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import { REFRESH_MS, useLoaded } from './useLoaded';

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

test('ответ загрузки, начатой до reload, не ложится поверх свежего', async () => {
  const answers: ((value: string) => void)[] = [];
  const load = () =>
    new Promise<string>((resolve) => {
      answers.push(resolve);
    });
  const { result } = renderHook(() => useLoaded(load));

  act(() => result.current.reload());
  await act(async () => answers[1]?.('после действия'));
  await act(async () => answers[0]?.('до действия'));

  expect(result.current.data).toBe('после действия');
});

test('обновляет по расписанию, в том числе после reload, одним таймером', async () => {
  vi.useFakeTimers();
  const load = vi.fn(async () => 'данные');
  const { result } = renderHook(() => useLoaded(load, REFRESH_MS));
  await act(() => vi.advanceTimersByTimeAsync(0));

  await act(async () => result.current.reload());
  expect(load).toHaveBeenCalledTimes(2);
  await act(() => vi.advanceTimersByTimeAsync(REFRESH_MS));

  expect(load).toHaveBeenCalledTimes(3);
});
