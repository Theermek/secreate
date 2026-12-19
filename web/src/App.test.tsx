import { renderToStaticMarkup } from 'react-dom/server';
import { expect, test } from 'vitest';
import { App } from './App';

test('до ответа сервера не утверждает, что он работает', () => {
  const html = renderToStaticMarkup(<App />);

  expect(html).toContain('проверяем…');
  expect(html).not.toContain('работает');
});
