import type { TaskKind, TaskState, TaskSummary } from '../api/client';

type Tone = 'success' | 'failure' | 'attention' | 'progress' | 'muted';

/** Зелёный `success` только у «Выполнено»: он означает полученный результат. */
export const STATES: Record<TaskState, { label: string; tone: Tone }> = {
  ACTION_REQUIRED: { label: 'Нужно ваше действие', tone: 'attention' },
  SENDING: { label: 'Отправляем', tone: 'progress' },
  IN_PROGRESS: { label: 'В работе', tone: 'progress' },
  CLARIFYING: { label: 'Уточняем результат', tone: 'progress' },
  DONE: { label: 'Выполнено', tone: 'success' },
  FAILED: { label: 'Не выполнено', tone: 'failure' },
  REPLACED: { label: 'Заменено', tone: 'muted' },
};

export const KINDS: Record<TaskKind, string> = {
  REPAIR: 'Ремонт',
  DELIVERY: 'Доставка',
  DOCUMENT_CHECK: 'Проверка документов',
};

type Props = Pick<
  TaskSummary,
  'state' | 'underReview' | 'actionRequired' | 'explanation'
>;

/** Чем сейчас кончилось дело и нужно ли что-то от инициатора. */
export function TaskStatus({
  state,
  underReview,
  actionRequired,
  explanation,
}: Props) {
  const { label, tone } = STATES[state];
  return (
    <div className="status">
      <span className={`badge badge-${tone}`}>{label}</span>
      {underReview && <span className="badge badge-muted">уточняется</span>}
      <p>{explanation}</p>
      <p className={actionRequired ? 'answer answer-required' : 'answer'}>
        {actionRequired
          ? 'Без вашего решения задание не продолжится.'
          : 'От вас ничего не нужно.'}
      </p>
    </div>
  );
}
