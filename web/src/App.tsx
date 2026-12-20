import { useCallback, useEffect, useRef, useState } from 'react';
import {
  getSession,
  isProblem,
  logout,
  onSessionDoubt,
  type User,
} from './api/client';
import { InitiatorScreens } from './initiator/InitiatorScreens';
import { Login } from './Login';
import { OperatorNav, OperatorScreens } from './operator/OperatorScreens';
import { Report } from './Report';
import { Link, navigate, useLocation } from './router';

type Session =
  | { status: 'loading' }
  | { status: 'failed' }
  | { status: 'out' }
  | { status: 'in'; user: User };

const RETRY_MS = 5_000;

export function App() {
  const [session, setSession] = useState<Session>({ status: 'loading' });
  const [logoutFailed, setLogoutFailed] = useState(false);
  // Опоздавший ответ о прежнем входе не должен отменить новый.
  const turn = useRef(0);
  const { path, query } = useLocation();

  const refresh = useCallback(async () => {
    turn.current += 1;
    const mine = turn.current;
    let next: Session;
    try {
      next = { status: 'in', user: await getSession() };
    } catch (error) {
      next = {
        status: isProblem(error, 'UNAUTHENTICATED') ? 'out' : 'failed',
      };
    }
    if (mine !== turn.current) return;
    setSession((previous) =>
      next.status === 'failed' &&
      (previous.status === 'in' || previous.status === 'out')
        ? previous
        : next,
    );
  }, []);

  const enter = (next: Session) => {
    turn.current += 1;
    setLogoutFailed(false);
    setSession(next);
  };

  useEffect(() => {
    refresh();
    const unsubscribe = onSessionDoubt(refresh);
    // В соседней вкладке мог войти другой пользователь: cookie у них общая.
    window.addEventListener('focus', refresh);
    return () => {
      unsubscribe();
      window.removeEventListener('focus', refresh);
    };
  }, [refresh]);

  useEffect(() => {
    if (session.status !== 'failed') return;
    const timer = setTimeout(refresh, RETRY_MS);
    return () => clearTimeout(timer);
  }, [session, refresh]);

  if (session.status === 'loading') return <main>Загрузка…</main>;
  if (session.status === 'failed') {
    return (
      <main>
        <p role="alert" className="notice notice-warning">
          Сервер сейчас недоступен. Страница откроется сама, когда он снова
          ответит.
        </p>
      </main>
    );
  }
  if (session.status === 'out') {
    return <Login onLogin={(user) => enter({ status: 'in', user })} />;
  }

  const { user } = session;
  const leave = async () => {
    try {
      await logout();
    } catch (error) {
      if (!isProblem(error, 'UNAUTHENTICATED')) {
        setLogoutFailed(true);
        return;
      }
    }
    navigate('/');
    enter({ status: 'out' });
  };

  return (
    <>
      <header>
        <Link to="/" className="brand">
          Обмен заданиями
        </Link>
        <Link to="/report">Отчёт</Link>
        <span>{user.name}</span>
        <button type="button" onClick={leave}>
          Выйти
        </button>
      </header>
      <main>
        {logoutFailed && (
          <p role="alert" className="notice notice-warning">
            Выйти не удалось. Попробуйте ещё раз.
          </p>
        )}
        {path === '/report' ? (
          <>
            {user.role === 'OPERATOR' && <OperatorNav />}
            <Report key={user.login} role={user.role} query={query} />
          </>
        ) : user.role === 'INITIATOR' ? (
          <InitiatorScreens key={user.login} login={user.login} />
        ) : (
          <OperatorScreens />
        )}
      </main>
    </>
  );
}
