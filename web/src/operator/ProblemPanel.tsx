import { useState } from 'react';
import type { ExchangeDetails, TaskProblem } from '../api/client';
import { declareLost, dismissProblem, resolveConflict } from '../api/operator';
import { formatDateTime } from '../format';
import {
  DELIVERY,
  EXTERNAL_STATUS,
  PROBLEM_STATUS,
  problemTitle,
  RESULTS,
} from './labels';
import { ReasonForm } from './ReasonForm';
import type { useAction } from './useAction';

type Action = TaskProblem['allowedActions'][number];

const ACTIONS: Record<Action, { label: string; warning: string }> = {
  DISMISS: {
    label: 'Снять с контроля',
    warning:
      'Состояние задания не изменится, в отчёт оно не попадёт, повторы продолжатся.',
  },
  RESOLVE_CONFLICT: {
    label: 'Выбрать результат',
    warning:
      'Выбранный итог увидит инициатор и он попадёт в отчёт. Оба сообщения останутся в истории.',
  },
  DECLARE_LOST: {
    label: 'Признать потерянной',
    warning:
      'Работа могла быть исполнена. Результат не появится, инициатор увидит, что от него нужно действие, и может создать задание заново.',
  },
};

interface Props {
  exchange: ExchangeDetails;
  problem: TaskProblem;
  action: ReturnType<typeof useAction>;
}

export function ProblemPanel({ exchange, problem, action }: Props) {
  // Ревизия запоминается при открытии: оператор решает по тому, что видел тогда.
  const [open, setOpen] = useState<{ kind: Action; revision: number }>();
  const [chosen, setChosen] = useState<number>();
  // Причина одного действия не должна подставиться в другое.
  const [typed, setTyped] = useState<{ kind: Action; reason: string }>();
  const { dismissal } = problem;
  // Действие перестало быть доступным: форма не должна вернуться со старой ревизией.
  if (open && !problem.allowedActions.includes(open.kind)) setOpen(undefined);
  const finals = exchange.messages.filter(
    ({ status, disposition }) =>
      (status === 'SUCCEEDED' || status === 'FAILED') &&
      (disposition === 'APPLIED' || disposition === 'CONFLICT'),
  );

  const submit = async (reason: string) => {
    if (!open) return;
    const { kind, revision } = open;
    if (kind === 'RESOLVE_CONFLICT' && chosen === undefined) return;
    const finished = await action.run(() => {
      if (kind === 'DISMISS') {
        return dismissProblem(problem.id, revision, reason);
      }
      if (kind === 'DECLARE_LOST') {
        return declareLost(problem.id, revision, reason);
      }
      return resolveConflict(problem.id, revision, chosen as number, reason);
    });
    if (finished) setOpen(undefined);
    // Набранное остаётся, только если действие не прошло.
    if (finished && !action.failed()) setTyped(undefined);
  };

  return (
    <div className="problem">
      <p>
        <strong>{problemTitle(problem.kind, problem.cause)}</strong> —{' '}
        {PROBLEM_STATUS[problem.status]}, с {formatDateTime(problem.openedAt)}
      </p>
      {dismissal && (
        <p className="answer">
          Снял {dismissal.by} {formatDateTime(dismissal.at)}: {dismissal.reason}
          . Тогда было известно: {DELIVERY[dismissal.known.delivery]},{' '}
          {RESULTS[dismissal.known.result ?? 'NONE']}
          {dismissal.known.externalStatus &&
            `, у внешней системы «${EXTERNAL_STATUS[dismissal.known.externalStatus]}»`}
          {dismissal.known.lastError &&
            `, последняя ошибка: ${dismissal.known.lastError}`}
          .
        </p>
      )}
      {problem.allowedActions.map((kind) => (
        <button
          key={kind}
          type="button"
          disabled={action.sending}
          onClick={() => {
            setChosen(undefined);
            setOpen({ kind, revision: exchange.revision });
          }}
        >
          {ACTIONS[kind].label}
        </button>
      ))}
      {open && problem.allowedActions.includes(open.kind) && (
        <ReasonForm
          reason={typed?.kind === open.kind ? typed.reason : ''}
          onReason={(reason) => setTyped({ kind: open.kind, reason })}
          title={ACTIONS[open.kind].label}
          warning={
            // С результатом задание уже в отчёте и повторов нет.
            open.kind === 'DISMISS' && exchange.result
              ? 'Состояние задания и отчёт не изменятся.'
              : ACTIONS[open.kind].warning
          }
          confirm={ACTIONS[open.kind].label}
          sending={action.sending}
          onSubmit={submit}
          onCancel={() => setOpen(undefined)}
        >
          {open.kind === 'RESOLVE_CONFLICT' && (
            <div className="choices">
              {finals.map((message) => (
                <label key={message.id} className="card">
                  <input
                    type="radio"
                    name={`result-${problem.id}`}
                    required
                    checked={chosen === message.id}
                    onChange={() => setChosen(message.id)}
                  />
                  <strong>{EXTERNAL_STATUS[message.status]}</strong>
                  <p className="text">
                    {message.details ?? 'Без подробностей'}
                  </p>
                  <small>
                    версия {message.version},{' '}
                    {formatDateTime(message.occurredAt)}
                    {message.id === exchange.resultMessageId &&
                      ', записан сейчас'}
                  </small>
                </label>
              ))}
            </div>
          )}
        </ReasonForm>
      )}
    </div>
  );
}
