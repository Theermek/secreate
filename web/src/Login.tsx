import { type FormEvent, useState } from 'react';
import { isOutcomeUnknown, login, type User } from './api/client';

export function Login({ onLogin }: { onLogin: (user: User) => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    setBusy(true);
    setError(null);
    try {
      onLogin(
        await login(String(data.get('login')), String(data.get('password'))),
      );
    } catch (failure) {
      setError(
        !isOutcomeUnknown(failure) && failure instanceof Error
          ? failure.message
          : 'Сервер не отвечает, попробуйте ещё раз.',
      );
      setBusy(false);
    }
  };

  return (
    <main className="login">
      <h1>Обмен заданиями</h1>
      <form onSubmit={submit} className="card">
        <label>
          Логин
          <input name="login" autoComplete="username" required />
        </label>
        <label>
          Пароль
          <input
            name="password"
            type="password"
            autoComplete="current-password"
            required
          />
        </label>
        {error && (
          <p role="alert" className="notice notice-warning">
            {error}
          </p>
        )}
        <button type="submit" className="primary" disabled={busy}>
          Войти
        </button>
      </form>
    </main>
  );
}
