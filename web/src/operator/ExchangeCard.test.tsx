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

function openPage(path: string) {
  window.history.replaceState(null, '', path);
  render(<App />);
}

async function openCard(subject: RegExp) {
  openPage('/');
  fireEvent.click(await screen.findByText(subject, { selector: 'a' }));
  await screen.findByRole('heading', { name: subject });
}

const posts = () => api.requests.filter(({ method }) => method === 'POST');
const button = (name: string) => screen.getByRole('button', { name });
const queryButton = (name: string) => screen.queryByRole('button', { name });
const confirm = (name: string) =>
  screen
    .getByRole('form', { name })
    .querySelector<HTMLButtonElement>('button[type=submit]');

function typeReason(value: string) {
  fireEvent.change(screen.getByLabelText('Причина'), { target: { value } });
}

test('двойное нажатие действия даёт один запрос', async () => {
  await openCard(/Починить кондиционер/);
  const send = button('Отправить сейчас');

  // Оба нажатия до того, как React успел заблокировать кнопку.
  act(() => {
    send.click();
    send.click();
  });

  await vi.waitFor(() => expect(send.hasAttribute('disabled')).toBe(false));
  expect(posts()).toHaveLength(1);
});

test('после 409 действие не повторяется само, а карточка обновляется', async () => {
  await openCard(/Починить кондиционер/);
  fireEvent.click(button('Снять с контроля'));
  typeReason('Известный сбой связи');
  api.changeElsewhere(201);

  fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));

  await screen.findByText(/решите заново/);
  expect(await screen.findByText(/Изменено без оператора/)).toBeDefined();
  expect(screen.queryByRole('form')).toBeNull();
  expect(posts()).toHaveLength(1);

  // Новое решение принимается по свежей ревизии, причину не набирают заново.
  fireEvent.click(button('Снять с контроля'));
  expect(screen.getByLabelText<HTMLTextAreaElement>('Причина').value).toBe(
    'Известный сбой связи',
  );
  fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));
  expect(await screen.findByText(/Известный сбой связи\./)).toBeDefined();
});

test('действие несёт ревизию, которую оператор видел при открытии формы', async () => {
  await openCard(/Починить кондиционер/);
  fireEvent.click(button('Снять с контроля'));
  typeReason('Известный сбой связи');

  // Карточка под открытой формой успевает обновиться.
  api.changeElsewhere(201);
  fireEvent(document, new Event('visibilitychange'));
  await screen.findByText(/Изменено без оператора/);
  fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));

  expect(await screen.findByText(/решите заново/)).toBeDefined();
});

test('потерянный ответ: действие не повторяется, видно свежее состояние', async () => {
  await openCard(/Починить кондиционер/);
  fireEvent.click(button('Снять с контроля'));
  typeReason('Известный сбой связи');
  api.loseNextActionAnswer();

  fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));

  await screen.findByText(/действие могло выполниться/);
  expect(await screen.findByText(/Известный сбой связи\./)).toBeDefined();
  expect(posts()).toHaveLength(1);
});

test('причина одного действия не подставляется в другое', async () => {
  await openCard(/Починить ворота/);
  fireEvent.click(button('Снять с контроля'));
  typeReason('Известный сбой связи');

  fireEvent.click(button('Признать потерянной'));

  expect(screen.getByLabelText<HTMLTextAreaElement>('Причина').value).toBe('');
});

test('кнопки только по разрешённым действиям', async () => {
  await openCard(/Доставить мебель/);
  expect(queryButton('Отправить сейчас')).not.toBeNull();
  expect(queryButton('Запросить статус')).toBeNull();
  expect(queryButton('Снять с контроля')).toBeNull();
  cleanup();

  openPage('/exchanges?delivery=REJECTED');
  fireEvent.click(await screen.findByText(/Доставить <b>пакет<\/b>/));
  await screen.findByRole('heading', { name: /пакет/ });
  expect(queryButton('Отправить сейчас')).toBeNull();
  expect(queryButton('Запросить статус')).toBeNull();
});

test('снятие с контроля не обещает повторов заданию с результатом', async () => {
  await openCard(/Заменить окно/);
  fireEvent.click(button('Снять с контроля'));
  expect(screen.getByText(/отчёт не изменятся/)).toBeDefined();
  expect(screen.queryByText(/повторы продолжатся/)).toBeNull();
  cleanup();

  await openCard(/Починить кондиционер/);
  fireEvent.click(button('Снять с контроля'));
  expect(screen.getByText(/повторы продолжатся/)).toBeDefined();
});

test('без причины действие не подтвердить', async () => {
  await openCard(/Починить кондиционер/);
  fireEvent.click(button('Снять с контроля'));

  for (const value of ['', '   ']) {
    typeReason(value);
    expect(confirm('Снять с контроля')?.disabled).toBe(true);
    fireEvent.submit(screen.getByRole('form', { name: 'Снять с контроля' }));
  }
  expect(posts()).toHaveLength(0);
});

test('чужой текст выводится как текст', async () => {
  openPage('/unprocessed');

  expect(await screen.findByText(/<script>alert\(1\)<\/script>/)).toBeDefined();
  expect(document.querySelector('main script')).toBeNull();
});

test('очередь показывает список, даже когда группы недоступны', async () => {
  vi.stubGlobal('fetch', (input: RequestInfo | URL, init?: RequestInit) =>
    String(input).includes('/groups')
      ? Promise.resolve(new Response('', { status: 502 }))
      : api.fetch(input, init),
  );
  openPage('/');

  expect(await screen.findByText(/Починить кондиционер/)).toBeDefined();
  expect(screen.queryByRole('list', { name: 'Группы проблем' })).toBeNull();
  expect(screen.queryByRole('alert')).toBeNull();
});
