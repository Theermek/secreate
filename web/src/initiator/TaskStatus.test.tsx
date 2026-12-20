// @vitest-environment jsdom
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, test } from 'vitest';
import type { TaskState } from '../api/client';
import { TaskStatus } from './TaskStatus';

afterEach(cleanup);

/**
 * Подписи и ответ «нужно ли действие» из states.md; полноту проверяет компилятор.
 * `actionRequired` вычисляет сервер, здесь проверяется только его вывод.
 */
const expected: Record<TaskState, [label: string, actionRequired: boolean]> = {
  SENDING: ['Отправляем', false],
  IN_PROGRESS: ['В работе', false],
  CLARIFYING: ['Уточняем результат', false],
  ACTION_REQUIRED: ['Нужно ваше действие', true],
  REPLACED: ['Заменено', false],
  DONE: ['Выполнено', false],
  FAILED: ['Не выполнено', false],
};

const cases = Object.entries(expected).flatMap(([state, [label, action]]) =>
  [false, true].map((underReview) => ({
    state: state as TaskState,
    label,
    action,
    underReview,
  })),
);

test.each(cases)(
  'W03: $state, уточняется: $underReview — «$label»',
  ({ state, label, action, underReview }) => {
    render(
      <TaskStatus
        state={state}
        underReview={underReview}
        actionRequired={action}
        explanation="Пояснение сервера"
      />,
    );

    const badge = screen.getByText(label);
    expect(badge.classList.contains('badge-success')).toBe(state === 'DONE');
    expect(document.querySelectorAll('.badge-success')).toHaveLength(
      state === 'DONE' ? 1 : 0,
    );
    expect(screen.queryAllByText('уточняется')).toHaveLength(
      underReview ? 1 : 0,
    );
    expect(screen.getByText('Пояснение сервера')).toBeDefined();
    expect(
      screen.getByText(
        action
          ? 'Без вашего решения задание не продолжится.'
          : 'От вас ничего не нужно.',
      ),
    ).toBeDefined();
  },
);
