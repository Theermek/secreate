// @vitest-environment jsdom
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { App } from '../App';
import { FakeApi } from '../api/fake';

let api: FakeApi;

beforeEach(() => {
  api = new FakeApi({ user: 'operator1' });
  vi.stubGlobal('fetch', api.fetch);
  vi.stubGlobal('scrollTo', () => {});
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

async function openCard(subject: RegExp) {
  window.history.replaceState(null, '', '/');
  render(<App />);
  fireEvent.click(await screen.findByText(subject));
  await screen.findByRole('heading', { name: subject });
}

const posts = () => api.requests.filter(({ method }) => method === 'POST');

test('двойное нажатие действия даёт один запрос', async () => {
  await openCard(/Починить кондиционер/);
  const button = screen.getByRole('button', { name: 'Отправить сейчас' });

  // Оба нажатия до того, как React успел заблокировать кнопку.
  act(() => {
    button.click();
    button.click();
  });

  await vi.waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  expect(posts()).toHaveLength(1);
});

test('после 409 действие не повторяется само, а карточка обновляется', async () => {
  await openCard(/Починить кондиционер/);
  fireEvent.click(screen.getByRole('button', { name: 'Снять с контроля' }));
  fireEvent.change(screen.getByLabelText('Причина'), {
    target: { value: 'Известный сбой связи' },
  });
  api.changeElsewhere(201);
  const loadsBefore = api.requests.length;

  fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));

  await screen.findByText(/решите заново/);
  expect(screen.queryByRole('form')).toBeNull();
  expect(posts()).toHaveLength(1);
  await vi.waitFor(() =>
    expect(api.requests.slice(loadsBefore).map((r) => r.method)).toContain(
      'GET',
    ),
  );

  // Новое решение принимается уже по свежей ревизии.
  fireEvent.click(screen.getByRole('button', { name: 'Снять с контроля' }));
  fireEvent.change(screen.getByLabelText('Причина'), {
    target: { value: 'Всё ещё сбой' },
  });
  fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));
  expect(await screen.findByText(/Всё ещё сбой\./)).toBeDefined();
});
