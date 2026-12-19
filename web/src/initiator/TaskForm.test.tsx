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
  api = new FakeApi({ user: 'anna' });
  vi.stubGlobal('fetch', api.fetch);
  vi.stubGlobal('scrollTo', () => {});
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  sessionStorage.clear();
});

function openPage(path: string) {
  window.history.replaceState(null, '', path);
  render(<App />);
}

/** Страница исчезает и открывается заново, остаётся только хранилище вкладки. */
function reload() {
  cleanup();
  render(<App />);
}

function field(name: string) {
  return screen.getByLabelText<HTMLInputElement>(name);
}

async function fill(subject: string) {
  fireEvent.change(await screen.findByLabelText('Вид работы'), {
    target: { value: 'REPAIR' },
  });
  fireEvent.change(field('Тема'), { target: { value: subject } });
  fireEvent.change(field('Описание'), { target: { value: 'Течёт кран' } });
}

function submit(name = 'Отправить') {
  fireEvent.click(screen.getByRole('button', { name }));
}

const sentKeys = () => api.creations.map(({ key }) => key);

test('W01: черновик и ключ переживают перезагрузку до отправки', async () => {
  openPage('/tasks/new');
  await fill('Починить кран');
  const before = sessionStorage.getItem('draft:anna:new');

  reload();

  await screen.findByLabelText('Тема');
  expect(field('Тема').value).toBe('Починить кран');
  expect(field('Описание').value).toBe('Течёт кран');
  expect(field('Вид работы').value).toBe('REPAIR');
  expect(sessionStorage.getItem('draft:anna:new')).toBe(before);
  submit();
  await screen.findByRole('heading', { name: /Починить кран/ });
  expect(sentKeys()).toEqual([JSON.parse(before ?? '').key]);
});

test('W01: после успеха форма пустая, такое же задание уходит с новым ключом', async () => {
  for (const _ of [1, 2]) {
    openPage('/tasks/new');
    await screen.findByLabelText('Тема');
    expect(field('Тема').value).toBe('');
    await fill('Починить кран');
    submit();
    await screen.findByRole('heading', { name: /Починить кран/ });
    cleanup();
  }

  const [first, second] = sentKeys();
  expect(first).toBeTruthy();
  expect(second).toBeTruthy();
  expect(second).not.toBe(first);
});

test('W01: черновик не виден другому пользователю и не смешивается с исправлением', async () => {
  openPage('/tasks/new');
  await fill('Секрет Анны');
  cleanup();

  openPage('/');
  fireEvent.click(await screen.findByText(/Доставить документы в филиал/));
  fireEvent.click(await screen.findByText('Исправить'));
  await screen.findByLabelText('Тема');
  expect(field('Тема').value).toBe('Доставить документы в филиал');
  cleanup();

  api = new FakeApi({ user: 'boris' });
  vi.stubGlobal('fetch', api.fetch);
  openPage('/tasks/new');
  await screen.findByLabelText('Тема');
  expect(field('Тема').value).toBe('');
});

test('W02: двойное нажатие даёт один запрос', async () => {
  openPage('/tasks/new');
  await fill('Починить кран');
  const button = screen.getByRole('button', { name: 'Отправить' });

  // Оба нажатия до того, как React успел заблокировать форму.
  act(() => {
    button.click();
    button.click();
  });

  await screen.findByRole('heading', { name: /Починить кран/ });
  expect(sentKeys()).toHaveLength(1);
});

test.each(['lost', 'unavailable', 'internal'] as const)(
  'W02: повтор после сбоя «%s» и перезагрузки уходит с тем же ключом',
  async (failure) => {
    openPage('/tasks/new');
    await fill('Починить кран');
    api.failNextCreate(failure);
    submit();
    expect(await screen.findByText(/второго такого же не появится/));

    api.failNextCreate(failure);
    submit('Отправить ещё раз');
    await vi.waitFor(() => expect(sentKeys()).toHaveLength(2));
    await screen.findByText(/второго такого же не появится/);

    reload();
    expect(await screen.findByText(/второго такого же не появится/));
    submit('Отправить ещё раз');

    await screen.findByRole('heading', { name: /Починить кран/ });
    expect(sentKeys()).toHaveLength(3);
    expect(new Set(sentKeys()).size).toBe(1);
  },
);
