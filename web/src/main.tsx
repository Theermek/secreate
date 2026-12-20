import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import './styles.css';

const root = document.getElementById('root');
if (!root) throw new Error('В index.html нет элемента #root');

// Просмотр экранов без сервера: `npx vite --mode fake`. В консоли доступен `fakeApi`.
if (import.meta.env.MODE === 'fake') {
  const { FakeApi } = await import('./api/fake');
  const fakeApi = new FakeApi({ storage: localStorage });
  Object.assign(window, { fakeApi, fetch: fakeApi.fetch });
}

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
