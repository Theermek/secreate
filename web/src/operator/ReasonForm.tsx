import type { FormEvent, ReactNode } from 'react';

interface Props {
  title: string;
  /** К чему приведёт действие. */
  warning: string;
  confirm: string;
  sending: boolean;
  onSubmit: (reason: string) => void;
  onCancel: () => void;
  children?: ReactNode;
  /** Причину хранит вызывающий: после отказа сервера её не набирают заново. */
  reason: string;
  onReason: (reason: string) => void;
}

export function ReasonForm({
  title,
  warning,
  confirm,
  sending,
  onSubmit,
  onCancel,
  children,
  reason,
  onReason,
}: Props) {
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (reason.trim()) onSubmit(reason.trim());
  };

  return (
    <form onSubmit={submit} className="card card-attention" aria-label={title}>
      <h2>{title}</h2>
      <p>{warning}</p>
      <fieldset disabled={sending}>
        {children}
        <label>
          Причина
          <textarea
            required
            rows={3}
            maxLength={1000}
            value={reason}
            onChange={({ target }) => onReason(target.value)}
          />
        </label>
        <button type="submit" className="primary" disabled={!reason.trim()}>
          {confirm}
        </button>{' '}
        <button type="button" onClick={onCancel}>
          Отмена
        </button>
      </fieldset>
    </form>
  );
}
