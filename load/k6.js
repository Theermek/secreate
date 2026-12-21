// Нагрузка для ./dev load. Профиль и критерии: docs/load/report.md, разделы 1–3.
// Параметры из окружения: STAGE (day | reserve | recovery), DURATION (секунды), SEED.
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import { sleep } from 'k6';

const BASE = __ENV.BASE_URL || 'http://web';
const STAGE = __ENV.STAGE || 'day';
const DURATION = Number(__ENV.DURATION || 600);
const SEED = Number(__ENV.SEED || 1);
const SUBJECTS = JSON.parse(open('/load/subjects.json'));
const INITIATORS = 15;
const OPERATORS = 5;
// Интерфейс обновляет открытый экран раз в 5 секунд (web/src/useLoaded.ts).
const REFRESH_S = 5;
const NO_PAUSES = STAGE === 'reserve';

const errors = new Counter('load_errors');
const created = new Counter('load_created');
const replays = new Counter('load_replays');
const replaysBad = new Counter('load_replays_bad');
const actions = new Counter('load_actions');
// Успешные ответы: отделяют пропускную способность от потока, где часть ответов — ошибки.
const okResponses = new Counter('load_ok');

// Критерии из report.md, раздел 3. Пороги только помечают результат, прогон они не прерывают.
const strict = STAGE === 'day';
const limits = strict
  ? {
      card: 200,
      list: 300,
      search: 300,
      create: 300,
      status: 1000,
    }
  : { card: 1000, list: 1000, search: 1000, create: 1000, status: 1000 };
const thresholds = { load_errors: ['count==0'] };
for (const [kind, ms] of Object.entries(limits)) {
  thresholds[`http_req_duration{kind:${kind}}`] = strict ? [`p(95)<=${ms}`, 'p(99)<=1000'] : [`p(95)<=${ms}`];
  // Всегда истинный порог нужен только затем, чтобы k6 записал число запросов этого вида.
  thresholds[`http_reqs{kind:${kind}}`] = ['count>=0'];
}

export const options = {
  scenarios: {
    users: {
      executor: 'per-vu-iterations',
      vus: INITIATORS + OPERATORS,
      iterations: 1,
      maxDuration: `${DURATION + 120}s`,
    },
  },
  thresholds,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  noConnectionReuse: false,
};

// Генератор с зерном: повторный запуск повторяет последовательность действий.
function rng(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function uuid(random) {
  const hex = (n) => Array.from({ length: n }, () => Math.floor(random() * 16).toString(16)).join('');
  return `${hex(8)}-${hex(4)}-4${hex(3)}-a${hex(3)}-${hex(12)}`;
}

function pick(random, list) {
  return list[Math.floor(random() * list.length)];
}

function weighted(random, choices) {
  let point = random() * choices.reduce((sum, c) => sum + c[0], 0);
  for (const [weight, value] of choices) {
    point -= weight;
    if (point < 0) return value;
  }
  return choices[choices.length - 1][1];
}

function searchWord(random) {
  const words = pick(random, SUBJECTS).split(' ').filter((w) => w.length >= 5);
  return encodeURIComponent(pick(random, words).toLowerCase());
}

class Session {
  constructor(login, random) {
    this.login = login;
    this.random = random;
    this.jar = http.cookieJar();
  }

  token() {
    const found = this.jar.cookiesForURL(BASE + '/')['XSRF-TOKEN'];
    return found ? found[0] : '';
  }

  // Статус вне ожидаемых — ошибка этапа, кроме перечисленных. Сбой соединения даёт статус 0.
  request(method, path, kind, body, headers, ok) {
    const params = {
      tags: { kind },
      timeout: '15s',
      headers: Object.assign({ Accept: 'application/json' }, headers || {}),
    };
    let payload = null;
    if (body !== undefined) {
      payload = JSON.stringify(body);
      params.headers['Content-Type'] = 'application/json';
    }
    if (method !== 'GET') params.headers['X-XSRF-TOKEN'] = this.token();
    const response = http.request(method, BASE + path, payload, params);
    const allowed = ok || [200];
    if (!allowed.includes(response.status)) {
      errors.add(1);
      console.error(`${this.login} ${method} ${path}: ${response.status} ${String(response.body).slice(0, 200)}`);
      return null;
    }
    okResponses.add(1);
    try {
      return { status: response.status, json: response.body ? response.json() : null };
    } catch (e) {
      errors.add(1);
      console.error(`${this.login} ${method} ${path}: тело не разобрано`);
      return null;
    }
  }

  signIn() {
    // Без входа сервер отвечает 401, но выдаёт cookie с токеном.
    http.get(BASE + '/api/session', { tags: { kind: 'login' }, responseCallback: http.expectedStatuses(200, 401) });
    this.request('POST', '/api/session', 'login', { login: this.login, password: 'demo' }, {}, [200]);
  }
}

// Экран — это один запрос, который повторяется каждые 5 секунд.
function initiator(session, random, step) {
  let screen = { kind: 'list', path: '/api/tasks?size=20&page=0' };
  let ids = [];
  const show = (response) => {
    if (response && response.json && Array.isArray(response.json.items)) {
      ids = response.json.items.map((item) => item.id);
    }
  };
  const open = (path, kind) => {
    screen = { kind, path };
    return session.request('GET', path, kind);
  };
  show(session.request('GET', screen.path, 'list'));
  let created_n = 0;

  step(() => show(session.request('GET', screen.path, screen.kind)), () => {
    const action = weighted(random, [[20, 'create'], [25, 'search'], [35, 'card'], [20, 'list']]);
    actions.add(1);
    if (action === 'create') {
      const key = uuid(random);
      const body = {
        kind: random() < 0.7 ? 'REPAIR' : 'DOCUMENT_CHECK',
        subject: `${pick(random, SUBJECTS)} ${Math.floor(random() * 9000) + 1000}`,
        description: 'Нагрузочное задание. ' + pick(random, SUBJECTS),
      };
      const headers = { 'Idempotency-Key': key };
      const response = session.request('POST', '/api/tasks', 'create', body, headers, [201]);
      if (response) {
        created.add(1);
        created_n += 1;
        ids = [response.json.id].concat(ids);
        screen = { kind: 'card', path: '/api/tasks/' + response.json.id };
        // Повтор той же формы: заданий должно остаться столько же (критерий Ц4 требует
        // не меньше 20 повторов за этап, поэтому повторяется каждое созданное задание).
        const again = session.request('POST', '/api/tasks', 'replay', body, headers, [200]);
        replays.add(1);
        if (!again || again.json.id !== response.json.id) replaysBad.add(1);
      }
    } else if (action === 'search') {
      show(open(`/api/tasks?q=${searchWord(random)}&size=20&page=0`, 'search'));
    } else if (action === 'card' && ids.length > 0) {
      open('/api/tasks/' + pick(random, ids), 'card');
    } else {
      show(open('/api/tasks?size=20&page=0', 'list'));
    }
  });
}

function operator(session, random, step) {
  const kinds = ['DELIVERY_DELAYED', 'DELIVERY_STOPPED', 'RESULT_OVERDUE', 'OPERATION_LOST'];
  const deliveries = ['', '&delivery=CONFIRMED', '&delivery=STOPPED', '&delivery=REJECTED', '&result=FAILED', '&result=NONE'];
  let screen = { kind: 'list', path: '/api/operator/problems?size=20&page=0' };
  let ids = [];
  const show = (response) => {
    if (!response || !response.json || !Array.isArray(response.json.items)) return;
    ids = response.json.items.map((item) => (item.task ? item.task.id : item.id));
  };
  const open = (path, kind) => {
    screen = { kind, path };
    return session.request('GET', path, kind);
  };
  show(session.request('GET', screen.path, 'list'));
  let sinceStatus = 0;

  // Раз в минуту (на этапе без пауз — раз в 15 запросов) оператор запрашивает статус.
  const statusDue = (seconds) => (NO_PAUSES ? false : seconds >= 60);

  const status = () => {
    if (ids.length === 0) return;
    actions.add(1);
    // 409 ожидаем: обмен успел измениться.
    session.request('POST', `/api/operator/exchanges/${pick(random, ids)}/check-status`, 'status', undefined, {}, [200, 409]);
  };

  step(() => show(session.request('GET', screen.path, screen.kind)), () => {
    const action = weighted(random, [[25, 'queue'], [30, 'exchanges'], [30, 'card'], [15, 'groups']]);
    actions.add(1);
    if (action === 'queue') {
      const filter = random() < 0.5 ? `&kind=${pick(random, kinds)}` : '';
      show(open(`/api/operator/problems?size=20&page=0${filter}`, 'list'));
    } else if (action === 'exchanges') {
      if (random() < 1 / 3) {
        show(open(`/api/operator/exchanges?q=${searchWord(random)}&size=20&page=0`, 'search'));
      } else {
        show(open(`/api/operator/exchanges?size=20&page=0${pick(random, deliveries)}`, 'list'));
      }
    } else if (action === 'card' && ids.length > 0) {
      open('/api/operator/exchanges/' + pick(random, ids), 'card');
    } else {
      open('/api/operator/problems/groups', 'list');
    }
  }, status, statusDue, () => sinceStatus, (value) => { sinceStatus = value; });
}

// Общий цикл: обновление экрана каждые 5 секунд, действие раз в 10–30 секунд.
// Без пауз: 4 обновления и одно действие подряд, как в том же профиле без простоев.
function drive(random, deadline, refresh, act, extra, extraDue, getSince, setSince) {
  let nextAction = Date.now() + (10 + random() * 20) * 1000;
  let tick = Date.now();
  let burst = 0;
  while (Date.now() < deadline) {
    const now = Date.now();
    if (NO_PAUSES) {
      burst += 1;
      if (burst % 5 === 0) act();
      else refresh();
      if (extra && burst % 15 === 0) extra();
      continue;
    }
    if (now >= nextAction) {
      act();
      nextAction = Date.now() + (10 + random() * 20) * 1000;
    } else {
      refresh();
    }
    if (extra && extraDue(getSince())) {
      extra();
      setSince(0);
    }
    tick += REFRESH_S * 1000;
    const pause = (tick - Date.now()) / 1000;
    if (pause > 0) sleep(pause);
    else tick = Date.now();
    if (extra) setSince(getSince() + REFRESH_S);
  }
}

export default function () {
  const vu = __VU;
  const random = rng(SEED * 1000 + vu);
  const isInitiator = vu <= INITIATORS;
  const index = isInitiator ? vu : vu - INITIATORS;
  const login = (isInitiator ? 'load-initiator-' : 'load-operator-') + String(index).padStart(2, '0');
  const session = new Session(login, random);
  session.signIn();
  // Начало разнесено по времени, чтобы 20 пользователей не просыпались в одну секунду.
  if (!NO_PAUSES) sleep(random() * REFRESH_S);
  const deadline = Date.now() + DURATION * 1000;
  const step = (refresh, act, extra, extraDue, getSince, setSince) =>
    drive(random, deadline, refresh, act, extra, extraDue, getSince, setSince);
  if (isInitiator) initiator(session, random, step);
  else operator(session, random, step);
}

export function handleSummary(data) {
  return { [`/out/summary-${__ENV.OUT_NAME || STAGE}.json`]: JSON.stringify(data, null, 2) };
}
