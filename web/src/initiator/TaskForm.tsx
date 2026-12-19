import { type FormEvent, useEffect, useRef, useState } from 'react';
import {
  ApiError,
  createTask,
  isOutcomeUnknown,
  type Problem,
  type TaskDetails,
} from '../api/client';
import { Link, navigate } from '../router';
import {
  type Draft,
  type FormContent,
  openDraft,
  removeDraft,
  saveDraft,
} from './draft';
import { KINDS } from './TaskStatus';

interface Props {
  login: string;
  /** Отвергнутое или потерянное задание, вместо которого создаётся новое. */
  corrects?: TaskDetails;
}

const FIELDS: string[] = [
  'kind',
  'subject',
  'description',
  'dueDate',
] satisfies (keyof FormContent)[];

export function TaskForm({ login, corrects }: Props) {
  const [draft, setDraft] = useState(() => openDraft(login, corrects));
  const [sending, setSending] = useState(false);
  const [problem, setProblem] = useState<Problem | null>(null);
  // Второе нажатие может прийти раньше, чем React заблокирует форму.
  const busy = useRef(false);
  const mounted = useRef(false);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const update = (next: Draft) => {
    saveDraft(login, corrects?.id, next);
    setDraft(next);
  };

  const edit = (change: Partial<FormContent>) =>
    update({ ...draft, content: { ...draft.content, ...change } });

  const open = (taskId: string) => {
    removeDraft(login, corrects?.id);
    // Пользователь мог уйти с формы, не дождавшись ответа.
    if (mounted.current) navigate(`/tasks/${taskId}`);
  };

  const send = async (key: string) => {
    const { kind, dueDate, ...text } = draft.content;
    if (busy.current || !kind) return;
    busy.current = true;
    setSending(true);
    setProblem(null);
    // Записывается до запроса: страницу могут закрыть, не дождавшись ответа.
    const sent: Draft = { ...draft, key, unconfirmed: true };
    update(sent);
    try {
      const task = await createTask(
        {
          ...text,
          kind,
          dueDate: dueDate || null,
          correctsTaskId: corrects?.id ?? null,
        },
        key,
      );
      open(task.id);
    } catch (error) {
      if (error instanceof ApiError && !isOutcomeUnknown(error)) {
        // Ключ занят созданным заданием, поэтому вопрос о нём остаётся открытым.
        const unconfirmed =
          error.problem.code === 'KEY_REUSED' ||
          (draft.unconfirmed && key === draft.key);
        update({ ...sent, unconfirmed });
        setProblem(error.problem);
      }
    } finally {
      busy.current = false;
      setSending(false);
    }
  };

  const submit = (event: FormEvent) => {
    event.preventDefault();
    send(draft.key);
  };

  const { content } = draft;
  const fieldErrors = (field: keyof FormContent) =>
    problem?.fields
      ?.filter((error) => error.field === field)
      .map(({ message }) => (
        <span key={message} role="alert" className="field-error">
          {message}
        </span>
      ));
  const otherErrors = problem?.fields?.filter(
    ({ field }) => !FIELDS.includes(field),
  );

  return (
    <form onSubmit={submit} className="card">
      <fieldset disabled={sending}>
        <label>
          Вид работы
          <select
            required
            value={content.kind}
            onChange={({ target }) =>
              edit({ kind: target.value as FormContent['kind'] })
            }
          >
            <option value="">Выберите</option>
            {Object.entries(KINDS).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
          {fieldErrors('kind')}
        </label>
        <label>
          Тема
          <input
            required
            maxLength={200}
            value={content.subject}
            onChange={({ target }) => edit({ subject: target.value })}
          />
          {fieldErrors('subject')}
        </label>
        <label>
          Описание
          <textarea
            required
            rows={6}
            maxLength={4000}
            value={content.description}
            onChange={({ target }) => edit({ description: target.value })}
          />
          {fieldErrors('description')}
        </label>
        <label>
          Желаемый срок, если есть
          <input
            type="date"
            value={content.dueDate}
            onChange={({ target }) => edit({ dueDate: target.value })}
          />
          {fieldErrors('dueDate')}
        </label>

        {draft.unconfirmed && !problem && !sending && (
          <p role="alert" className="notice notice-warning">
            Ответ на отправку не получен, задание могло уже создаться. Отправьте
            ещё раз: второго такого же не появится.
          </p>
        )}
        {problem && (
          <div role="alert" className="notice notice-warning">
            <p>{problem.detail}</p>
            {otherErrors?.map(({ field, message }) => (
              <p key={field + message}>{message}</p>
            ))}
            {problem.code === 'KEY_REUSED' && problem.task && (
              <KeyReused
                task={problem.task}
                onOpen={open}
                onSendAnother={
                  corrects ? undefined : () => send(crypto.randomUUID())
                }
              />
            )}
            {corrects &&
              (problem.code === 'ALREADY_CORRECTED' ||
                problem.code === 'NOT_CORRECTABLE') && (
                <Link to={`/tasks/${corrects.id}`}>
                  Посмотреть задание №{corrects.number}
                </Link>
              )}
          </div>
        )}

        <button type="submit" className="primary">
          {sending
            ? 'Отправляем…'
            : draft.unconfirmed
              ? 'Отправить ещё раз'
              : 'Отправить'}
        </button>
      </fieldset>
    </form>
  );
}

function KeyReused({
  task,
  onOpen,
  onSendAnother,
}: {
  task: NonNullable<Problem['task']>;
  onOpen: (taskId: string) => void;
  onSendAnother: (() => void) | undefined;
}) {
  return (
    <>
      <p>
        Прежний текст уже отправлен, по нему создано задание №{task.number}.
        Изменения в него не попали.
      </p>
      <button type="button" onClick={() => onOpen(task.id)}>
        Открыть №{task.number}
      </button>{' '}
      {onSendAnother && (
        <button type="button" onClick={onSendAnother}>
          Отправить изменённое как ещё одно задание
        </button>
      )}
    </>
  );
}
