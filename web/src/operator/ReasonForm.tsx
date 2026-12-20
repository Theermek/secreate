import { type FormEvent, type ReactNode, useState } from 'react';

interface Props {
  title: string;
  /** К чему приведёт действие. */
  warning: string;
  confirm: string;
  sending: boolean;
  onSubmit: (reason: string) => void;
  onCancel: () => void;
  children?: ReactNode;
}

export function ReasonForm({
  title,
  warning,
  confirm,
  sending,
  onSubmit,
  onCancel,
  children,
}: Props) {
  const [reason, setReason] = useState('');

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
            onChange={({ target }) => setReason(target.value)}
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
