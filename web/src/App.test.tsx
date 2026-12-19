// @vitest-environment jsdom
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import { App } from './App';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

test('не утверждает, что сервер работает, пока тот не ответил', async () => {
  let answer = (_: Response) => {};
  const response = new Promise<Response>((resolve) => {
    answer = resolve;
  });
  vi.stubGlobal('fetch', () => response);
  render(<App />);

  expect(screen.getByText('Сервер: проверяем…')).toBeDefined();

  answer(new Response());

  expect(await screen.findByText('Сервер: работает')).toBeDefined();
});
