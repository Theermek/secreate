// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { App } from './App';
import { FakeApi } from './api/fake';

beforeEach(() => {
  vi.stubGlobal('scrollTo', () => {});
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

function open(user: string, path: string) {
  const api = new FakeApi({ user });
  vi.stubGlobal('fetch', api.fetch);
  window.history.replaceState(null, '', path);
  render(<App />);
  return api;
}

test.each([
  ['anna', /Заменить лампы/, /^\/tasks\//],
  ['operator1', /Починить лифт/, /^\/exchanges\//],
])('отчёт %s ведёт на карточку своей роли', async (user, subject, address) => {
  // Период задан явно: тест не должен зависеть от числа месяца.
  open(user, '/report?from=2000-01-01&to=2999-12-31');

  const link = await screen.findByRole('link', { name: subject });

  expect(link.getAttribute('href')).toMatch(address);
});

test('неверный период: виден текст сервера', async () => {
  open('anna', '/report?from=2026-02-01&to=2026-01-01');

  expect(await screen.findByText('Начало периода позже конца')).toBeDefined();
});

test('идущую сверку нельзя запустить ещё раз', async () => {
  const api = open('operator1', '/reconciliations');
  const start = await screen.findByRole('button', { name: 'Запустить сверку' });

  fireEvent.click(start);

  const running = await screen.findByRole('button', { name: 'Сверка идёт' });
  expect(running.hasAttribute('disabled')).toBe(true);
  expect(api.requests.filter(({ method }) => method === 'POST')).toHaveLength(
    1,
  );
});
