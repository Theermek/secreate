#!/usr/bin/env python3
"""Нагрузочная проверка: данные, этапы, проверки и запись результатов. Запускает ./dev load.

Профиль и критерии записаны в docs/load/report.md (разделы 1–3) и продублированы
в CRITERIA ниже. Критерии менять нельзя: они закоммичены до первого замера.
Стенд уже поднят командой ./dev load: адреса и имя проекта compose приходят из окружения.
Данные создаются только через HTTP (решение 028); пользователи нагрузки добавляются в базу
копией хеша пароля демонстрационного инициатора, потому что в API их создать нельзя.
"""
import argparse
import csv
import datetime
import gzip
import json
import os
import platform
import random
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scenarios"))

import stand  # noqa: E402  (путь добавлен строкой выше)
from stand import Emulator, User, step  # noqa: E402

INITIATORS = 15
OPERATORS = 5
SUBJECTS = json.loads((ROOT / "load" / "subjects.json").read_text())

# Зеркало разделов 3.1–3.5 report.md. Числа те же, ничего не добавлено после замера.
LATENCY = {"card": ("Д1", 200), "list": ("Д2", 300), "search": ("Д3", 300),
           "create": ("Д4", 300), "status": ("Д5", 1000)}
KIND_NAMES = {"card": "карточка", "list": "список", "search": "поиск", "create": "создание",
              "status": "запрос статуса"}


# ---------------------------------------------------------------- базы и стенд

def psql(database, sql):
    out = stand.compose("exec", "-T", "postgres", "psql", "-U", database, "-d", database,
                        "-tA", "-F", "|", "-v", "ON_ERROR_STOP=1", "-c", sql)
    return [line.split("|") for line in out.splitlines() if line]


def scalar(database, sql):
    rows = psql(database, sql)
    return rows[0][0] if rows else None


def db_now():
    return scalar("app", "SELECT to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')")


def create_users():
    """Пользователи нагрузки: хеш пароля берётся у demo-инициатора, пароль тот же."""
    rows = []
    for number in range(1, INITIATORS + 1):
        rows.append("('load-initiator-{0:02d}', 'Нагрузка, инициатор {0}', 'INITIATOR')".format(number))
    for number in range(1, OPERATORS + 1):
        rows.append("('load-operator-{0:02d}', 'Нагрузка, оператор {0}', 'OPERATOR')".format(number))
    psql("app", "INSERT INTO app_user (login, name, role, password_hash) "
                "SELECT v.login, v.name, v.role, d.password_hash FROM (VALUES {}) AS v(login, name, role), "
                "(SELECT password_hash FROM app_user WHERE login = 'initiator1') AS d "
                "ON CONFLICT (login) DO NOTHING".format(", ".join(rows)))


class Stats(threading.Thread):
    """Загрузка контейнеров стенда раз в 5 секунд: docker stats."""

    def __init__(self):
        super().__init__(daemon=True)
        self.rows = []
        self.stop_flag = threading.Event()
        self.ids = {}

    def run(self):
        while not self.stop_flag.is_set():
            started = time.time()
            # Контейнер app пересоздаётся на этапе восстановления, поэтому список заново.
            self.ids = {}
            for line in stand.compose("ps", "--format", "{{.ID}}|{{.Service}}").splitlines():
                identifier, service = line.split("|")
                self.ids[identifier] = service
            result = subprocess.run(
                ["docker", "stats", "--no-stream", "--format", "{{.ID}}|{{.CPUPerc}}|{{.MemUsage}}",
                 *self.ids], capture_output=True, text=True)
            for line in result.stdout.splitlines():
                identifier, cpu, memory = line.split("|")
                service = next((s for i, s in self.ids.items() if i.startswith(identifier[:12])), None)
                if service:
                    self.rows.append((started, service, float(cpu.rstrip("%")), mebibytes(memory)))
            self.stop_flag.wait(max(0, 5 - (time.time() - started)))

    def window(self, start, end):
        """Среднее и максимум загрузки процессора и максимум памяти по службам."""
        answer = {}
        for service in {row[1] for row in self.rows}:
            chosen = [r for r in self.rows if r[1] == service and start <= r[0] <= end]
            if chosen:
                cpu = [r[2] for r in chosen]
                answer[service] = {"cpu_mean": statistics.mean(cpu), "cpu_max": max(cpu),
                                   "mem_max_mib": max(r[3] for r in chosen), "samples": len(chosen)}
        return answer


def mebibytes(usage):
    value = usage.split("/")[0].strip()
    number = float(re.match(r"[\d.]+", value).group())
    if value.endswith("GiB"):
        number *= 1024
    elif value.endswith("KiB"):
        number /= 1024
    elif value.endswith("B") and not value.endswith("iB"):
        number /= 1048576
    return number


# ---------------------------------------------------------------- данные

class Seeder:
    def __init__(self, seed):
        self.random = random.Random(seed)
        self.lock = threading.Lock()
        self.users = [User("load-initiator-{:02d}".format(n)) for n in range(1, INITIATORS + 1)]

    def subject(self):
        with self.lock:
            return "{} {}".format(self.random.choice(SUBJECTS), self.random.randint(1000, 9999))

    def create(self, count, **fields):
        """count заданий поровну от всех инициаторов, по одному потоку на инициатора."""
        shares = [count // INITIATORS + (1 if i < count % INITIATORS else 0) for i in range(INITIATORS)]
        failures = []

        def work(user, share):
            try:
                for _ in range(share):
                    user.create_task(self.subject(), description="Нагрузочные данные", **fields)
            except Exception as error:  # noqa: BLE001 — любая причина должна остановить посев
                failures.append(error)

        threads = [threading.Thread(target=work, args=(u, s)) for u, s in zip(self.users, shares)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        if failures:
            raise AssertionError("посев остановлен: {}".format(failures[0]))


def total(operator, query):
    return operator.get("/api/operator/exchanges?size=1&" + query)["total"]


def seed(scale, seeder, operator, emulator):
    """Пять тысяч заданий: 4600 выполнены, 200 не выполнены, 100 отвергнуты, 100 остановлены."""
    done, failed, rejected, stopped = (max(1, round(n / scale)) for n in (4600, 200, 100, 100))
    stand.DEADLINE = 3600
    emulator.reset()
    # Исполнение без задержки: данных много, а измерения ещё не идут.
    emulator.set(executionDelayMs=50)
    step("посев: {} выполненных".format(done))
    seeder.create(done)
    stand.wait("выполненные", lambda: total(operator, "result=SUCCEEDED") == done)
    step("посев: {} не выполненных".format(failed))
    emulator.set(failExecutions=failed)
    seeder.create(failed)
    stand.wait("не выполненные", lambda: total(operator, "result=FAILED") == failed)
    emulator.reset()
    emulator.set(executionDelayMs=50)
    step("посев: {} отвергнутых".format(rejected))
    seeder.create(rejected, kind="DELIVERY")
    stand.wait("отвергнутые", lambda: total(operator, "delivery=REJECTED") == rejected)
    step("посев: {} остановленных".format(stopped))
    emulator.set(denyAccess=True)
    seeder.create(stopped)
    stand.wait("остановленные", lambda: total(operator, "delivery=STOPPED") == stopped)
    emulator.reset()
    return done + failed + rejected + stopped


# ---------------------------------------------------------------- k6

def run_k6(stage, duration, out_dir, seed_number, name=None, base=None):
    """Запускает k6 и ждёт его конца. Выход 99 — пороги не выполнены, это результат, не сбой.

    name — имя файлов результата, если оно не совпадает с этапом; base — адрес вместо web.
    """
    name = name or stage
    # Своё зерно у каждого этапа: иначе пользователь повторил бы ключи форм предыдущего этапа,
    # и сервер ответил бы «уже создано» вместо создания.
    seed_number = seed_number * 10 + ["day", "reserve", "reserve-direct", "recovery"].index(name) + 1
    env = dict(os.environ, LOAD_OUT=str(out_dir))
    log = out_dir / "k6-{}.log".format(name)
    command = ["docker", "compose", "run", "--rm", "-T", "k6", "run", "--quiet",
               "-e", "STAGE=" + stage, "-e", "DURATION=" + str(duration), "-e", "SEED=" + str(seed_number),
               "-e", "OUT_NAME=" + name, *(["-e", "BASE_URL=" + base] if base else []),
               "--out", "csv=/out/raw-{}.csv".format(name), "/load/k6.js"]
    with log.open("w") as handle:
        result = subprocess.run(command, env=env, stdout=handle, stderr=subprocess.STDOUT)
    if result.returncode not in (0, 99):
        raise AssertionError("k6 завершился с кодом {}, журнал: {}".format(result.returncode, log))
    # Журнал k6 — строка на каждую ошибку, их могут быть десятки тысяч: остаются счётчики и начало.
    lines = log.read_text().splitlines()
    codes = {}
    for line in lines:
        found = re.search(r": (\d{3}) ", line)
        if "level=error" in line and found:
            codes[found.group(1)] = codes.get(found.group(1), 0) + 1
    if len(lines) > 60:
        log.write_text("\n".join(lines[:60] + ["… ещё {} строк; ошибок по статусам: {}".format(len(lines) - 60, codes)]) + "\n")
    raw = out_dir / "raw-{}.csv".format(name)
    if raw.exists():
        # Полный файл k6 — десятки мегабайт: остаются время каждого ответа и ошибки.
        keep = {"http_req_duration", "load_errors", "load_created"}
        columns = ["metric_name", "timestamp", "metric_value", "method", "status", "extra_tags", "error_code"]
        with raw.open(newline="") as source, gzip.open(str(raw) + ".gz", "wt", compresslevel=9, newline="") as target:
            reader = csv.DictReader(source)
            writer = csv.writer(target)
            writer.writerow(columns)
            for row in reader:
                if row["metric_name"] in keep:
                    writer.writerow([row.get(column, "") for column in columns])
        raw.unlink()
    summary = json.loads((out_dir / "summary-{}.json".format(name)).read_text())
    summary["error_statuses"] = codes
    return summary


def metric(summary, name, stat):
    found = summary["metrics"].get(name)
    return None if found is None else found["values"].get(stat)


# ---------------------------------------------------------------- проверки

class Verdicts:
    def __init__(self):
        self.items = []

    def add(self, code, text, value, ok):
        # None — справочное измерение без критерия.
        ok = None if ok is None else bool(ok)
        self.items.append({"id": code, "criterion": text, "value": value, "ok": ok})
        step("{} {}: {} — {}".format("·" if ok is None else "✓" if ok else "✗", code, text, value))


def check_latency(verdicts, summary, limits, with_p99, prefix=None):
    for kind, (code, limit) in limits.items():
        p95 = metric(summary, "http_req_duration{{kind:{}}}".format(kind), "p(95)")
        p99 = metric(summary, "http_req_duration{{kind:{}}}".format(kind), "p(99)")
        requests = metric(summary, "http_reqs{{kind:{}}}".format(kind), "count") or 0
        if not requests:
            p95 = p99 = None
        name = KIND_NAMES[kind]
        verdicts.add(prefix or code, "{}: p95 ≤ {} мс".format(name, limit),
                     "нет запросов" if p95 is None else "{:.0f} мс, запросов {:.0f}".format(p95, requests),
                     p95 is not None and p95 <= limit)
        if with_p99:
            verdicts.add("Д6", "{}: p99 ≤ 1000 мс".format(name),
                         "нет запросов" if p99 is None else "{:.0f} мс".format(p99),
                         p99 is not None and p99 <= 1000)


def check_errors(verdicts, summary, code):
    errors = metric(summary, "load_errors", "count") or 0
    dropped = metric(summary, "dropped_iterations", "count") or 0
    users = metric(summary, "iterations", "count")
    verdicts.add(code, "ошибок 0, отброшенных итераций 0, завершили этап все 20 пользователей",
                 "ошибок {:.0f}, отброшено {:.0f}, пользователей {}".format(errors, dropped, users),
                 errors == 0 and dropped == 0 and users == INITIATORS + OPERATORS)


def integrity(verdicts, expected_tasks, created_summary=None):
    """Ц1–Ц3 по базам обоих сервисов."""
    count = int(scalar("app", "SELECT count(*) FROM task"))
    no_exchange = int(scalar("app", "SELECT count(*) FROM task t LEFT JOIN exchange e ON e.task_id = t.id "
                                   "WHERE e.task_id IS NULL"))
    verdicts.add("Ц2", "заданий в приложении ровно {} и у каждого есть строка обмена".format(expected_tasks),
                 "заданий {}, без обмена {}".format(count, no_exchange),
                 count == expected_tasks and no_exchange == 0)
    app = dict(psql("app", "SELECT t.operation_id, e.delivery FROM task t JOIN exchange e ON e.task_id = t.id"))
    runs = {r[0]: int(r[1]) for r in psql("emulator", "SELECT operation_id, count(*) FROM execution GROUP BY 1")}
    known = {r[0] for r in psql("emulator", "SELECT operation_id FROM operation")}
    duplicates = [o for o, n in runs.items() if n > 1]
    verdicts.add("Ц1", "ни у одной операции больше одного исполнения",
                 "дублей {}".format(len(duplicates)), not duplicates)
    wrong = [o for o, delivery in app.items()
             if runs.get(o, 0) != (1 if delivery == "CONFIRMED" else 0)]
    foreign = known - set(app)
    missing = [o for o, delivery in app.items() if delivery == "CONFIRMED" and o not in known]
    verdicts.add("Ц3", "исполнение ровно одно у доставленных, ни одного у остальных; чужих операций нет",
                 "расхождений {}, чужих {}, без операции {}".format(len(wrong), len(foreign), len(missing)),
                 not wrong and not foreign and not missing)


def emulator_checks(verdicts, stats, start_iso, end_iso, t_start, t_end):
    rows = psql("app", "SELECT percentile_cont(0.95) WITHIN GROUP (ORDER BY ms), "
                       "percentile_cont(0.99) WITHIN GROUP (ORDER BY ms), count(*) FROM "
                       "(SELECT extract(epoch FROM finished_at - started_at) * 1000 AS ms FROM attempt "
                       "WHERE outcome = 'CONFIRMED' AND started_at BETWEEN '{}' AND '{}') a".format(start_iso, end_iso))
    p95, p99, count = rows[0]
    ok = count != "0" and float(p95) <= 100 and float(p99) <= 500
    verdicts.add("Э1", "отправка в эмулятор: p95 ≤ 100 мс, p99 ≤ 500 мс",
                 "нет попыток" if count == "0" else "p95 {:.0f} мс, p99 {:.0f} мс, попыток {}".format(
                     float(p95), float(p99), count), ok)
    window = stats.window(t_start, t_end)
    emulator, app = window.get("emulator"), window.get("app")
    if emulator and app:
        verdicts.add("Э2", "процессор эмулятора: среднее ≤ 50 % ядра и меньше, чем у app",
                     "эмулятор {:.0f} %, app {:.0f} %".format(emulator["cpu_mean"], app["cpu_mean"]),
                     emulator["cpu_mean"] <= 50 and emulator["cpu_mean"] < app["cpu_mean"])
        verdicts.add("Э3", "память эмулятора ≤ 80 % лимита 512 МиБ",
                     "максимум {:.0f} МиБ".format(emulator["mem_max_mib"]), emulator["mem_max_mib"] <= 410)
    else:
        verdicts.add("Э2", "процессор эмулятора", "нет замеров docker stats", False)
        verdicts.add("Э3", "память эмулятора", "нет замеров docker stats", False)
    return window


def queue_empty(verdicts, wait_seconds=300):
    """Э4: очередь эмулятора пуста, просроченных операций нет."""
    end = time.time() + wait_seconds
    late = None
    while time.time() < end:
        late = int(scalar("emulator", "SELECT count(*) FROM operation WHERE status IN ('ACCEPTED', 'IN_PROGRESS') "
                                      "AND execute_at < now() - interval '30 seconds'"))
        if late == 0:
            break
        time.sleep(5)
    open_count = int(scalar("emulator", "SELECT count(*) FROM operation WHERE status IN ('ACCEPTED', 'IN_PROGRESS')"))
    verdicts.add("Э4", "в очереди эмулятора нет просроченных больше чем на 30 с",
                 "просрочено {}, ждут {}".format(late, open_count), late == 0)


def wait_results(start_iso, limit_seconds):
    """Ждёт результатов у заданий, созданных после start_iso; возвращает секунды ожидания."""
    started = time.time()
    while time.time() - started < limit_seconds:
        waiting = int(scalar("app", "SELECT count(*) FROM task t JOIN exchange e ON e.task_id = t.id "
                                    "WHERE t.created_at >= '{}' AND e.result IS NULL AND e.delivery <> 'STOPPED'".format(start_iso)))
        if waiting == 0:
            break
        time.sleep(3)
    return time.time() - started


def unfinished(start_iso):
    return int(scalar("app", "SELECT count(*) FROM task t JOIN exchange e ON e.task_id = t.id "
                             "WHERE t.created_at >= '{}' AND e.result IS NULL".format(start_iso)))


# ---------------------------------------------------------------- этапы

def day_stage(ctx):
    verdicts = Verdicts()
    summary, start_iso, end_iso, t0, t1 = measure(ctx, "day", ctx.day_seconds)
    check_latency(verdicts, summary, LATENCY, True)
    check_errors(verdicts, summary, "Д7")
    waited = wait_results(start_iso, 130)
    rows = psql("app", "SELECT extract(epoch FROM e.result_at - t.created_at) FROM task t JOIN exchange e "
                       "ON e.task_id = t.id WHERE t.created_at >= '{}' AND e.result_at IS NOT NULL".format(start_iso))
    delays = sorted(float(r[0]) for r in rows)
    rest = unfinished(start_iso)
    if delays:
        p95 = delays[min(len(delays) - 1, int(0.95 * len(delays)))]
        verdicts.add("Д8", "время до результата: p95 ≤ 30 с, максимум ≤ 120 с, без результата 0",
                     "p95 {:.1f} с, максимум {:.1f} с, без результата {}, заданий {}".format(
                         p95, delays[-1], rest, len(delays)), p95 <= 30 and delays[-1] <= 120 and rest == 0)
    else:
        verdicts.add("Д8", "время до результата", "созданных заданий нет", False)
    opened = psql("app", "SELECT kind, count(*) FROM problem WHERE opened_at >= '{}' GROUP BY 1".format(start_iso))
    verdicts.add("Д9", "новых проблем за этап 0", "новых: {}".format(dict(opened) or 0), not opened)
    finish(ctx, verdicts, summary, start_iso, t0, t1, "day")
    return verdicts


def reserve_stage(ctx):
    verdicts = Verdicts()
    summary, start_iso, end_iso, t0, t1 = measure(ctx, "reserve", ctx.reserve_seconds)
    limits = {kind: (code, 1000) for kind, (code, _) in LATENCY.items()}
    check_latency(verdicts, summary, limits, False, "З1")
    check_errors(verdicts, summary, "З2")
    seconds = ctx.reserve_seconds
    verdicts.add("З3", "пропускная способность записана",
                 "{:.0f} запросов/с, из них успешных {:.0f}, создано {:.0f} заданий ({:.1f}/с)".format(
                     metric(summary, "http_reqs", "rate") or 0, metric(summary, "load_ok", "rate") or 0,
                     metric(summary, "load_created", "count") or 0,
                     (metric(summary, "load_created", "count") or 0) / seconds), None)
    waited = wait_results(start_iso, 300)
    rest = unfinished(start_iso)
    verdicts.add("З4", "все созданные за этап задания доходят до результата за 5 минут после этапа",
                 "без результата {}, ждали {:.0f} с".format(rest, waited), rest == 0)
    finish(ctx, verdicts, summary, start_iso, t0, t1, "reserve")
    return verdicts


def reserve_direct_stage(ctx):
    """Справочно, критериев нет. Добавлен после первого запуска «Запаса», где ответы 502 дал nginx
    (report.md, раздел 5): тот же этап в обход `web`, прямо в приложение, показывает, чего
    стоит само приложение."""
    verdicts = Verdicts()
    summary, start_iso, end_iso, t0, t1 = measure(ctx, "reserve", ctx.reserve_seconds, "reserve-direct",
                                                  "http://app:8080")
    for kind in LATENCY:
        name = "http_req_duration{{kind:{}}}".format(kind)
        verdicts.add("С", "{}: p95 / p99".format(KIND_NAMES[kind]),
                     "{:.0f} / {:.0f} мс, запросов {:.0f}".format(
                         metric(summary, name, "p(95)") or 0, metric(summary, name, "p(99)") or 0,
                         metric(summary, "http_reqs{{kind:{}}}".format(kind), "count") or 0), None)
    created_now = metric(summary, "load_created", "count") or 0
    verdicts.add("С", "ошибок / пропускная способность",
                 "ошибок {:.0f}, {:.0f} запросов/с, создано {:.0f} ({:.1f}/с), статусы ошибок {}".format(
                     metric(summary, "load_errors", "count") or 0, metric(summary, "http_reqs", "rate") or 0,
                     created_now, created_now / ctx.reserve_seconds, summary.get("error_statuses") or "нет"), None)
    waited = wait_results(start_iso, 300)
    verdicts.add("С", "созданные за этап доходят до результата",
                 "без результата {}, ждали {:.0f} с".format(unfinished(start_iso), waited), None)
    finish(ctx, verdicts, summary, start_iso, t0, t1, "reserve-direct")
    return verdicts


def recovery_stage(ctx):
    verdicts = Verdicts()
    count = ctx.recovery_tasks
    outage = ctx.outage_seconds
    # Порог недоставки 3 минуты только на этом этапе (verification.md).
    os.environ["SECREATE_EXCHANGE_DELIVERYALERTAFTER"] = "3m"
    stand.compose("up", "-d", "--wait", "app")
    # nginx переспрашивает адрес app раз в 5 секунд (web/nginx.conf): до этого он шлёт на прежний.
    time.sleep(10)
    # Сессии хранятся в памяти приложения и после пересоздания пропали: входим заново.
    ctx.seeder = Seeder(ctx.seed_number)
    ctx.emulator.set(availability="UNAVAILABLE")
    start_iso = db_now()
    t0 = time.time()
    step("{} заданий при недоступной внешней системе".format(count))
    ctx.seeder.create(count)
    ctx.expected += count
    step("ждём {} с".format(outage))
    time.sleep(max(0, outage - (time.time() - t0)))
    delayed = int(scalar("app", "SELECT count(*) FROM problem p JOIN task t ON t.id = p.task_id WHERE p.kind = "
                                "'DELIVERY_DELAYED' AND p.status = 'OPEN' AND t.created_at >= '{}'".format(start_iso)))
    attempts = psql("app", "SELECT min(n) FROM (SELECT count(*) AS n FROM attempt a JOIN task t ON t.id = a.task_id "
                           "WHERE t.created_at >= '{}' GROUP BY a.task_id) x".format(start_iso))
    least = int(attempts[0][0] or 0)
    # Пауза достигает потолка после пяти неудач подряд: 5 с, 10, 20, 40, 80, затем 120.
    verdicts.add("В0", "перед включением связи открыто ≥ {} проблем недоставки, у каждого задания ≥ 6 попыток".format(count),
                 "проблем {}, меньше всего попыток {}".format(delayed, least), delayed >= count and least >= 6)
    t_restore = time.time()
    restore_iso = db_now()
    ctx.emulator.set(availability="AVAILABLE")
    marks = {}

    def poll():
        try:
            watch()
        except Exception as error:  # noqa: BLE001 — иначе поток молча остановился бы
            marks["error"] = repr(error)
            print("опрос восстановления остановлен: {!r}".format(error), file=sys.stderr)

    def watch():
        while time.time() - t_restore < ctx.recovery_seconds and len(marks) < 3:
            queued = int(scalar("app", "SELECT count(*) FROM exchange e JOIN task t ON t.id = e.task_id "
                                       "WHERE t.created_at >= '{}' AND t.created_at < '{}' AND e.delivery <> 'CONFIRMED'"
                                .format(start_iso, restore_iso)))
            open_problems = int(scalar("app", "SELECT count(*) FROM problem WHERE kind = 'DELIVERY_DELAYED' AND status = 'OPEN'"))
            no_result = int(scalar("app", "SELECT count(*) FROM exchange e JOIN task t ON t.id = e.task_id "
                                         "WHERE t.created_at >= '{}' AND t.created_at < '{}' "
                                         "AND e.result IS DISTINCT FROM 'SUCCEEDED'".format(start_iso, restore_iso)))
            now = time.time() - t_restore
            for key, done in (("delivered", queued == 0), ("closed", open_problems == 0), ("result", no_result == 0)):
                if done and key not in marks:
                    marks[key] = now
            time.sleep(2)

    thread = threading.Thread(target=poll)
    thread.start()
    summary = run_k6("recovery", ctx.recovery_seconds, ctx.out, ctx.seed_number)
    thread.join()
    t1 = time.time()
    end_iso = db_now()
    show = lambda key: "не наступило" if key not in marks else "{:.0f} с".format(marks[key])  # noqa: E731
    verdicts.add("В1", "все {} заданий доставлены ≤ 180 с после включения связи".format(count), show("delivered"),
                 marks.get("delivered", 1e9) <= 180)
    verdicts.add("В2", "проблемы недоставки закрыты ≤ 240 с", show("closed"), marks.get("closed", 1e9) <= 240)
    check_errors(verdicts, summary, "В3")
    check_latency(verdicts, summary, {kind: (code, 1000) for kind, (code, _) in LATENCY.items()}, False, "В3")
    verdicts.add("В4", "все задания дошли до результата ≤ 300 с", show("result"), marks.get("result", 1e9) <= 300)
    ctx.expected += int(metric(summary, "load_created", "count") or 0)
    ctx.extra_replays = ctx.extra_replays + (metric(summary, "load_replays_bad", "count") or 0)
    # Загрузка — только за время работы пользователей, без десяти минут ожидания.
    finish(ctx, verdicts, summary, start_iso, t_restore, t1, "recovery", counted=True)
    return verdicts


def measure(ctx, stage, seconds, name=None, base=None):
    start_iso = db_now()
    t0 = time.time()
    step("этап {}: {} с".format(name or stage, seconds))
    summary = run_k6(stage, seconds, ctx.out, ctx.seed_number, name, base)
    return summary, start_iso, db_now(), t0, time.time()


def finish(ctx, verdicts, summary, start_iso, t0, t1, stage, counted=False):
    """Общие проверки этапа: Ц1–Ц4 и Э1–Э4."""
    if not counted:
        ctx.expected += int(metric(summary, "load_created", "count") or 0)
    replays = metric(summary, "load_replays", "count") or 0
    bad = metric(summary, "load_replays_bad", "count") or 0
    verdicts.add("Ц4", "повтор формы с тем же ключом не создаёт второго задания, повторов не меньше 20",
                 "повторов {:.0f}, неверных {:.0f}".format(replays, bad), replays >= 20 and bad == 0)
    integrity(verdicts, ctx.expected)
    end_iso = db_now()
    ctx.window[stage] = emulator_checks(verdicts, ctx.stats, start_iso, end_iso, t0, t1)
    queue_empty(verdicts)
    ctx.states[stage] = containers(ctx, stage, start_iso, summary)


def containers(ctx, stage, start_iso, summary):
    """Что случилось с контейнерами и что писали их журналы: нужно, чтобы объяснить ошибки."""
    state = {}
    for line in stand.compose("ps", "-a", "--format", "{{.ID}}|{{.Service}}").splitlines():
        identifier, service = line.split("|")
        info = subprocess.run(["docker", "inspect", "--format",
                               "{{.RestartCount}}|{{.State.OOMKilled}}|{{.State.StartedAt}}", identifier],
                              capture_output=True, text=True).stdout.strip().split("|")
        state[service] = {"restarts": int(info[0]), "oom_killed": info[1] == "true", "started_at": info[2]}
    logs = stand.compose("logs", "--no-color", "--no-log-prefix", "--since", start_iso, "web", "app", "emulator")
    marks = re.compile(r"\[(crit|error|warn|emerg)\]|\b(ERROR|WARN)\b|Exception|not available|refused|timed out")
    lines = [line for line in logs.splitlines() if marks.search(line)]
    kinds = {}
    for line in lines:
        key = re.sub(r"[0-9a-f]{8}-[0-9a-f-]{27}|\d+", "N", line)[:110]
        kinds[key] = kinds.get(key, 0) + 1
    top = sorted(kinds.items(), key=lambda item: -item[1])[:8]
    (ctx.out / "logs-{}.txt".format(stage)).write_text(
        "Строки журналов web, app и emulator с ошибками и предупреждениями за этап ({} всего).\n"
        "Частые виды:\n{}\n\nПервые 100 строк:\n{}\n".format(
            len(lines), "\n".join("{:6d}  {}".format(n, k) for k, n in top), "\n".join(lines[:100])))
    return {"containers": state, "log_lines": len(lines), "log_kinds": top,
            "error_statuses": summary.get("error_statuses", {})}


class Context:
    pass


# ---------------------------------------------------------------- среда и отчёт

def environment(ctx):
    def run(*command):
        result = subprocess.run(command, capture_output=True, text=True, cwd=ROOT)
        return result.stdout.strip()

    docker = json.loads(run("docker", "info", "--format", "{{json .}}") or "{}")
    return {
        "date_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
        "commit": run("git", "rev-parse", "HEAD"),
        "tree_dirty": bool(run("git", "status", "--porcelain")),
        "machine": {"model": run("sysctl", "-n", "machdep.cpu.brand_string") or platform.processor(),
                    "cpus": os.cpu_count(), "memory_gib": round(int(run("sysctl", "-n", "hw.memsize") or 0) / 2**30, 1),
                    "os": platform.platform()},
        "docker": {"server": docker.get("ServerVersion"), "cpus": docker.get("NCPU"),
                   "memory_gib": round((docker.get("MemTotal") or 0) / 2**30, 1), "os": docker.get("OperatingSystem")},
        "k6": run("docker", "compose", "run", "--rm", "-T", "k6", "version"),
        "images": stand.compose("ps", "--format", "{{.Service}} {{.Image}}").splitlines(),
        "limits": {"app": "512m", "emulator": "512m", "web": "64m"},
        "database": "в памяти (tmpfs)" if os.environ.get("LOAD_MEMORY") else "на диске, том Docker, как на основном стенде",
        "other_containers_running": run("docker", "ps", "--format", "{{.Names}}").splitlines(),
        "profile": {"seed": ctx.seed_number, "scale": ctx.scale, "day_seconds": ctx.day_seconds,
                    "reserve_seconds": ctx.reserve_seconds, "outage_seconds": ctx.outage_seconds,
                    "recovery_seconds": ctx.recovery_seconds, "recovery_tasks": ctx.recovery_tasks},
    }


def tally(all_verdicts):
    """Сколько критериев выполнено из оценённых (справочные без критерия не считаются) и какие нет."""
    items = [(stage, i) for stage, v in all_verdicts.items() for i in v.items if i["ok"] is not None]
    failed = ["{} ({}): {}".format(i["id"], stage, i["value"]) for stage, i in items if not i["ok"]]
    return len(items) - len(failed), len(items), failed


def write_results(ctx, all_verdicts):
    (ctx.out / "results.json").write_text(json.dumps(
        {"environment": ctx.env, "verdicts": {k: v.items for k, v in all_verdicts.items()},
         "resources": ctx.window, "containers": ctx.states}, ensure_ascii=False, indent=2))
    with (ctx.out / "resources.csv").open("w", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["unix_time", "service", "cpu_percent", "memory_mib"])
        writer.writerows((round(r[0], 1), r[1], r[2], round(r[3], 1)) for r in ctx.stats.rows)
    times = sorted(r[0] for r in ctx.stats.rows)
    gaps = [round(b - a) for a, b in zip(times, times[1:]) if b - a > 20]
    lines = ["# Результаты запуска {}\n".format(ctx.out.name), "Коммит `{}`{}.\n".format(
        ctx.env["commit"], ", **рабочее дерево не чистое**" if ctx.env["tree_dirty"] else ""),
        "Провалов в замерах загрузки дольше 20 с: {}{}.\n".format(
            len(gaps), " ({} с) — машина могла засыпать, запуск недействителен".format(gaps) if gaps else ""),
        "База: {}.\n".format(ctx.env["database"])]
    passed, judged, failed = tally(all_verdicts)
    lines += ["**Критериев выполнено {} из {}.**\n".format(passed, judged)]
    lines += ["Не выполнены:\n"] + ["- " + text for text in failed] + [""] if failed else []
    for stage, verdicts in all_verdicts.items():
        lines += ["\n## {}\n".format(stage), "| № | Критерий | Результат | |", "|---|---|---|---|"]
        for item in verdicts.items:
            lines.append("| {} | {} | {} | {} |".format(item["id"], item["criterion"], item["value"],
                                                        "—" if item["ok"] is None else "✅" if item["ok"] else "❌"))
    for stage, services in ctx.window.items():
        lines += ["\n### Ресурсы, этап {}\n".format(stage), "| Служба | CPU среднее, % | CPU макс., % | Память макс., МиБ |",
                  "|---|---|---|---|"]
        for service, row in sorted(services.items()):
            lines.append("| {} | {:.0f} | {:.0f} | {:.0f} |".format(
                service, row["cpu_mean"], row["cpu_max"], row["mem_max_mib"]))
    for stage, state in ctx.states.items():
        lines += ["\n### Контейнеры и журналы, этап {}\n".format(stage),
                  "Перезапусков: {}. Убито по памяти: {}. Ошибки k6 по статусам: {}. Строк с ошибками в журналах: {}.\n".format(
                      {s: v["restarts"] for s, v in state["containers"].items()},
                      [s for s, v in state["containers"].items() if v["oom_killed"]] or "нет",
                      state["error_statuses"] or "нет", state["log_lines"])]
        lines += ["- `{}` × {}".format(kind, count) for kind, count in state["log_kinds"]]
    (ctx.out / "results.md").write_text("\n".join(lines) + "\n")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-id", default=datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d-%H%M"))
    parser.add_argument("--quick", action="store_true", help="уменьшенный прогон для проверки самого средства")
    parser.add_argument("--seed", type=int, default=1)
    options = parser.parse_args()

    ctx = Context()
    ctx.quick = options.quick
    ctx.scale = 50 if options.quick else 1
    ctx.seed_number = options.seed
    ctx.day_seconds = 75 if options.quick else 600
    ctx.reserve_seconds = 20 if options.quick else 120
    ctx.outage_seconds = 60 if options.quick else 600
    ctx.recovery_seconds = 200 if options.quick else 300
    ctx.recovery_tasks = 20 if options.quick else 500
    ctx.window = {}
    ctx.states = {}
    ctx.extra_replays = 0
    ctx.out = ROOT / "docs" / "load" / "runs" / (options.run_id + ("-quick" if options.quick else ""))
    ctx.out.mkdir(parents=True, exist_ok=False)

    create_users()
    ctx.stats = Stats()
    ctx.stats.start()
    emulator = ctx.emulator = Emulator()
    operator = User("operator1")
    ctx.seeder = Seeder(options.seed)
    ctx.expected = seed(ctx.scale, ctx.seeder, operator, emulator)
    ctx.env = environment(ctx)
    all_verdicts = {}
    seeded = Verdicts()
    integrity(seeded, ctx.expected)
    all_verdicts["посев"] = seeded
    queue_empty(seeded, 60)
    try:
        for name, stage in (("рабочий день", day_stage), ("запас", reserve_stage),
                             ("запас без nginx (справочно)", reserve_direct_stage), ("восстановление", recovery_stage)):
            all_verdicts[name] = stage(ctx)
    finally:
        ctx.stats.stop_flag.set()
        write_results(ctx, all_verdicts)
    passed, judged, failed = tally(all_verdicts)
    print("Критериев выполнено {} из {}. Результаты: {}".format(passed, judged, ctx.out))
    # Невыполненный критерий — результат, а не сбой: код выхода о нём не говорит.
    return 0


if __name__ == "__main__":
    sys.exit(main())
