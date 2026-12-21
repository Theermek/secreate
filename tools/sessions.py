#!/usr/bin/env python3
"""Реестр агентских сессий.

hook   принимает событие хука Claude Code из stdin и дописывает его в
       events/<session_id>.jsonl. Никогда не завершается с ошибкой.
note   добавляет пояснение к сессии: вид, задача, исход, родитель.
build  собирает registry.json из событий, журналов Claude Code и git log.
archive  собирает очищенный agent-sessions.tar.gz для сдачи.

Данные лежат вне репозитория: ../secreate-sessions рядом с основной копией,
одинаково для всех worktree. Другое место задаёт SECREATE_SESSIONS_DIR.
Сессии вне Claude Code, о которых нет журнала, человек записывает сам
в manual-sessions.jsonl, по строке на сессию (MANUAL_FIELDS).
Только стандартная библиотека, Python 3.9+.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import textwrap
import traceback
from datetime import datetime
from pathlib import Path

# Содержимое запросов, параметров и ответов инструментов не копируется:
# там могут быть секреты, а полный текст и так есть в журнале сессии.
EVENT_FIELDS = (
    "session_id", "transcript_path", "cwd", "source", "reason", "model",
    "agent_id", "agent_type", "agent_transcript_path", "prompt_id",
    "tool_name", "tool_use_id", "duration_ms", "is_interrupt",
)
TOKEN_FIELDS = {
    "input": "input_tokens",
    "output": "output_tokens",
    "cache_write": "cache_creation_input_tokens",
    "cache_read": "cache_read_input_tokens",
}
SESSION_ID = re.compile(r"[0-9a-fA-F-]{36}")
COST_NOTE = "оценка по токенам и прайсу API, а не оплаченная сумма; подробности в cost_basis"
# При смене версии Claude Code или моделей сверку повторить и обновить дату.
COST_BASIS = {
    "estimate": True,
    "method": "считает сам Claude Code: токены × цены API, вместе с сабагентами "
              "и служебными вызовами",
    "price_source": "https://platform.claude.com/docs/en/about-claude/pricing",
    "price_checked_at": "2026-12-21",
    "price_check": "суммы Claude Code 2.1.352 по Opus 5.5, Sonnet 5.5 и Haiku 5.5 "
                   "пересчитаны по этому прайсу и совпали",
    "billing": "работа шла по подписке Claude: эта сумма отдельно не оплачивалась",
}
COST_MISSING = "недоступно: Claude Code пишет стоимость при завершении процесса, записи нет"
COST_IN_PARENT = "отдельно недоступно, входит в стоимость родительской сессии"
MANUAL_FIELDS = ("id", "tool", "started_at", "task", "outcome")  # обязательные
MANUAL_NOTE = "сведения внесены вручную: журнала, хуков и показателей расхода нет"
MAX_CLOCK_GAP = 5  # секунд между событием хука и первой строкой журнала
INTERNAL_NOTE = ("Служебные вызовы, которые Claude Code делает сам. О них приходит только событие "
                 "окончания: журнала нет, начало, модель и токены недоступны. Стоимость входит "
                 "в стоимость родительской сессии.")


def now():
    return datetime.now().astimezone().isoformat(timespec="milliseconds")


def local_time(value):
    """Приводит время к местному часовому поясу со смещением."""
    if not value:
        return None
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    return parsed.astimezone().isoformat(timespec="milliseconds")


def git(*args, cwd=None):
    result = subprocess.run(
        ["git", *args], cwd=cwd, capture_output=True, text=True, check=True)
    return result.stdout


def main_checkout(cwd=None):
    """Основная рабочая копия, даже если запуск идёт из worktree."""
    common = git("rev-parse", "--path-format=absolute", "--git-common-dir", cwd=cwd)
    return Path(common.strip()).parent


def data_dir():
    override = os.environ.get("SECREATE_SESSIONS_DIR")
    if override:
        return Path(override)
    return main_checkout(Path(__file__).parent).parent / "secreate-sessions"


def append_line(path, record):
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "a", encoding="utf-8") as out:
        out.write(json.dumps(record, ensure_ascii=False) + "\n")


def read_lines(path):
    """Читает JSONL. Оборванная при сбое строка пропускается."""
    records = []
    if not path.is_file():
        return records
    with open(path, encoding="utf-8", errors="replace") as source:
        for line in source:
            try:
                record = json.loads(line)
            except ValueError:
                continue
            if isinstance(record, dict):
                records.append(record)
    return records


# --- hook -------------------------------------------------------------------

def record_hook(payload, env):
    session_id = payload["session_id"]
    if not SESSION_ID.fullmatch(session_id):
        raise ValueError("неожиданный session_id")
    event = {"ts": now(), "event": payload["hook_event_name"]}
    event.update({k: payload[k] for k in EVENT_FIELDS if payload.get(k) is not None})
    if env.get("CLAUDE_PID", "").isdigit():
        event["pid"] = int(env["CLAUDE_PID"])
    if event["event"] == "SessionStart":
        # Метки задаются при запуске, поэтому тестовая сессия помечена с рождения.
        for field, name in (("kind", "SECREATE_SESSION_KIND"),
                            ("task", "SECREATE_SESSION_TASK"),
                            ("parent", "SECREATE_SESSION_PARENT")):
            if env.get(name):
                event[field] = env[name]
    append_line(data_dir() / "events" / f"{session_id}.jsonl", event)


def cmd_hook(_args):
    try:
        record_hook(json.load(sys.stdin), os.environ)
    except Exception:  # сбой реестра не должен останавливать работу агента
        try:
            append_line(data_dir() / "hook-errors.jsonl",
                        {"ts": now(), "error": traceback.format_exc(limit=3)})
        except Exception:
            pass
    return 0


# --- note -------------------------------------------------------------------

def resolve_id(prefix):
    """Полный id по началу. Иначе пояснение записалось бы и молча потерялось."""
    registry = data_dir() / "registry.json"
    known = []
    if registry.is_file():
        known = [s["id"] for s in json.loads(registry.read_text(encoding="utf-8"))["sessions"]]
    matches = [known_id for known_id in known if known_id.startswith(prefix)]
    if len(matches) != 1:
        reason = "подходит несколько" if matches else "нет такой"
        raise SystemExit(f"Сессия {prefix}: {reason}. Обновите реестр: tools/sessions.py build")
    return matches[0]


def cmd_note(args):
    note = {"ts": now(), "session_id": resolve_id(args.session)}
    for field in ("kind", "task", "outcome", "parent", "comment"):
        if getattr(args, field):
            note[field] = getattr(args, field)
    if args.parent:
        note["parent"] = resolve_id(args.parent)
    append_line(data_dir() / "notes.jsonl", note)
    return 0


# --- build ------------------------------------------------------------------

def human_action(row, blocks, tools):
    """Вид вмешательства человека в строке журнала или None.

    Сообщением считается не всё: ответы в диалогах, решения по плану,
    разрешения на команды и команды через «!» журнал хранит в строках
    другого вида.
    """
    attachment = row.get("attachment") or {}
    if attachment.get("type") == "queued_command":
        return "message" if (attachment.get("origin") or {}).get("kind") == "human" else None
    if row.get("type") != "user":
        return None
    if (row.get("origin") or {}).get("kind") == "human":
        return "message"
    content = (row.get("message") or {}).get("content")
    if isinstance(content, str):
        return "shell_command" if content.startswith("<bash-input>") else None
    result = next((b for b in blocks if b.get("type") == "tool_result"), {})
    tool = tools.get(result.get("tool_use_id"))
    rejected = row.get("toolDenialKind") == "user-rejected"
    if tool == "ExitPlanMode" and (rejected or not result.get("is_error")):
        return "plan_rejected" if rejected else "plan_approved"
    if rejected:
        return "tool_rejected"
    if tool == "AskUserQuestion":
        return None if result.get("is_error") else "answer"
    # Сама команда могла и упасть: вмешательство — это разрешение на неё.
    decision = row.get("permissionDecision") or {}
    if decision.get("decision") == "accept" and str(decision.get("source")).startswith("user"):
        return "tool_approved"
    return None


def work_times(rows):
    """Время строк журнала по возрастанию, без вложений.

    Журнал сабагента начинается с копий прошлых сообщений пользователя с их
    исходным временем. Они приходят как attachment, работы в них нет.
    """
    return [local_time(t) for t in sorted(
        r["timestamp"] for r in rows if r.get("timestamp") and r.get("type") != "attachment")]


def session_cost(rows):
    """Последняя запись о стоимости: она накопительная, с начала сессии.

    Времени в ней нет, поэтому охват определяется по соседним строкам. Работа
    после неё в сумму не вошла, и такая стоимость помечается неполной.
    """
    state = covers = latest = None
    for row in rows:
        if row.get("type") == "cost-state":
            state, covers = row, latest
        elif row.get("type") == "assistant" and row.get("timestamp"):
            latest = row["timestamp"]
    if not state:
        return None
    return {"amount": state.get("totalCostUSD"), "currency": "USD",
            "covers_until": local_time(covers),
            "complete": covers == latest and not state.get("hasUnknownModelCost"),
            "by_model": {model: used.get("costUSD")
                         for model, used in (state.get("modelUsage") or {}).items()}}


def transcript_stats(path):
    """Сводка по журналу одной сессии или одного сабагента."""
    models, versions, branches = set(), set(), set()
    usage, tools, tool_errors = {}, {}, 0
    actions, active_ms = [], 0
    title = last_words = report = None
    rows = read_lines(path)
    times = work_times(rows)
    for row in rows:
        kind = row.get("type")
        if row.get("version"):
            versions.add(row["version"])
        if row.get("gitBranch"):
            branches.add(row["gitBranch"])
        message = row.get("message") if isinstance(row.get("message"), dict) else {}
        content = message.get("content")
        blocks = [b for b in content if isinstance(b, dict)] if isinstance(content, list) else []
        if kind == "ai-title":
            title = row.get("aiTitle") or title
        elif kind == "system" and row.get("subtype") == "turn_duration":
            active_ms += row.get("durationMs") or 0
        elif kind == "assistant":
            model = message.get("model")
            if model and model != "<synthetic>":
                models.add(model)
            # Одно сообщение записано по строке на блок, расход в них повторяется.
            if message.get("id") and message.get("usage"):
                usage[message["id"]] = message["usage"]
            for block in blocks:
                if block.get("type") == "tool_use":
                    tools[block.get("id")] = block.get("name")
                    # Так сабагент возвращает отчёт, обычного текста в конце нет.
                    if block.get("name") == "SubagentHandback":
                        report = (block.get("input") or {}).get("message") or report
                elif block.get("type") == "text":
                    last_words = block.get("text") or last_words
        elif kind == "user":
            tool_errors += sum(1 for b in blocks if b.get("is_error"))
        action = human_action(row, blocks, tools)
        if action:
            actions.append({"at": local_time(row.get("timestamp")), "kind": action,
                            "uuid": row.get("uuid")})
    by_tool = {}
    for name in tools.values():
        by_tool[name] = by_tool.get(name, 0) + 1
    tokens = None
    if usage:
        tokens = {name: sum(u.get(field) or 0 for u in usage.values())
                  for name, field in TOKEN_FIELDS.items()}
    return {
        "started_at": times[0] if times else None,
        "ended_at": times[-1] if times else None,
        "models": sorted(models),
        "versions": sorted(versions),
        "branches": sorted(branches),
        "title": title,
        "tokens": tokens,
        "active_ms": active_ms or None,
        "tool_calls": dict(sorted(by_tool.items())),
        "tool_errors": tool_errors,
        "human_actions": actions,
        "last_words": last_words,
        "report": report,
        "cost": session_cost(rows),
    }


def process_alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def session_runs(events, first_row=None):
    """Запуски одной сессии: возобновление продолжает её под тем же id.

    Хуки могли появиться уже после начала сессии. Тогда первый запуск
    восстанавливается по первой строке журнала.
    """
    runs = []
    if first_row and capture_mode(events) != "hooks":
        runs.append({"started_at": first_row, "source": "transcript",
                     "ended_at": None, "end_reason": None})
    for event in events:
        if event["event"] == "SessionStart" and event.get("source") != "compact":
            runs.append({"started_at": event["ts"], "source": event.get("source"),
                         "ended_at": None, "end_reason": None})
        elif event["event"] == "SessionEnd" and runs:
            runs[-1].update(ended_at=event["ts"], end_reason=event.get("reason"))
    return runs


def agent_runs(agent_id, events, times):
    """Отрезки работы сабагента: между ними он простаивает, иногда долго.

    Границы дают хуки. Если события нет, граница берётся из журнала: Claude Code
    может сразу продолжить сабагента после SubagentStop без нового SubagentStart.
    Если и в журнале пусто, остаётся None.
    """
    def journal(after, before, margin=0):
        return [t for t in times
                if (not after or seconds_between(after, t) > 0)
                and seconds_between(t, before) > margin]

    runs = []
    for event in events:
        if event.get("agent_id") != agent_id:
            continue
        at = local_time(event["ts"])
        is_open = bool(runs) and not runs[-1]["ended_at"]
        if event["event"] == "SubagentStart":
            if not runs and times and seconds_between(times[0], events[0]["ts"]) > 1:
                runs.append({"started_at": times[0], "ended_at": None})  # начат до хуков
                is_open = True
            if is_open:
                # Первая строка нового отрезка может опередить событие хука.
                rows = journal(runs[-1]["started_at"], at, margin=1)
                runs[-1]["ended_at"] = rows[-1] if rows else None
            runs.append({"started_at": at, "ended_at": None})
        elif event["event"] == "SubagentStop":
            if not is_open:
                rows = journal(runs[-1]["ended_at"] if runs else None, at)
                runs.append({"started_at": rows[0] if rows else None, "ended_at": None})
            runs[-1]["ended_at"] = at
    if not runs and times:
        runs.append({"started_at": times[0], "ended_at": times[-1]})
    last_end = runs[-1]["ended_at"] if runs else None
    if last_end and times and seconds_between(last_end, times[-1]) > 1:
        # Продолжен без SubagentStart и ещё не остановлен.
        resumed = next(t for t in times if seconds_between(last_end, t) > 0)
        runs.append({"started_at": resumed, "ended_at": None})
    return runs


def active_time(runs):
    """Сумма отрезков в мс. Неполная сумма хуже честного «неизвестно»."""
    if not runs or not all(r["started_at"] and r["ended_at"] for r in runs):
        return None
    return round(1000 * sum(seconds_between(r["started_at"], r["ended_at"]) for r in runs))


def seconds_between(start, end):
    return (datetime.fromisoformat(end) - datetime.fromisoformat(start)).total_seconds()


def time_conflicts(records):
    """Записи, где время журнала спорит с хуками или с самим собой."""
    def apart(first, second):
        return bool(first and second) and abs(seconds_between(first, second)) > MAX_CLOCK_GAP

    by_id = {r["id"]: r for r in records}
    for record in records:
        start, end = record["started_at"], record["ended_at"]
        bad = bool(start and end) and seconds_between(start, end) < 0
        # Сверка идёт с сессией, где лежит журнал: parent_id можно задать
        # вручную, и порядок времени там не обязан совпадать.
        if record["type"] == "subagent" and record["transcript"]:
            parent = by_id[record["session_id"]]["started_at"]
            runs = record["runs"]
            lost = (any(not r["started_at"] for r in runs)
                    or any(not r["ended_at"] for r in runs[:-1]))
            bad = (bad or lost
                   or bool(start and parent) and seconds_between(parent, start) < 0
                   or bool(runs) and (apart(runs[0]["started_at"], start)
                                      or apart(runs[-1]["ended_at"], end)))
        if bad:
            yield record["id"]


def session_status(events, runs, alive):
    if not events:
        return "unknown"
    last_end = max((i for i, e in enumerate(events) if e["event"] == "SessionEnd"), default=-1)
    if last_end >= 0 and not any(e["event"] == "SessionStart" for e in events[last_end:]):
        return "ended"
    pids = [e["pid"] for e in events if e.get("pid")]
    if not pids:
        return "unknown"
    return "active" if alive(pids[-1]) else "interrupted"


def capture_mode(events):
    """Чем подтверждена сессия: хуками с начала, частично или только журналом."""
    if not events:
        return "backfill"
    return "hooks" if events[0]["event"] == "SessionStart" else "backfill+hooks"


def base_record(session_id, parent, stats, notes):
    record = {"id": session_id, "parent_id": parent, "tool": "Claude Code", **stats}
    del record["last_words"], record["report"]
    record.update(kind="work", task=stats["title"], outcome=None, comments=[])
    for note in notes:
        record.update({k: note[k] for k in ("kind", "task", "outcome") if note.get(k)})
        if note.get("parent"):
            record["parent_id"] = note["parent"]
        if note.get("comment"):
            record["comments"].append(note["comment"])
    record["outcome_source"] = "note" if record["outcome"] else None
    record["cost_note"] = COST_NOTE if record["cost"] else COST_MISSING
    return record


def subagent_record(agent_id, session_id, stats, notes, finished=False):
    """Запись сабагента: исход по умолчанию — начало его собственного отчёта.

    У прерванного отчёта нет, и последняя фраза на полпути исходом не считается.
    Обрезка идёт по словам: от половины адреса или ключа очистка архива не спасёт.
    """
    record = base_record(agent_id, session_id, stats, notes)
    report = stats["report"] or (stats["last_words"] if finished else None)
    if not record["outcome"] and report:
        record["outcome"] = textwrap.shorten(report, 300, placeholder=" …")
        record["outcome_source"] = "report" if stats["report"] else "last_message"
    record["cost"], record["cost_note"] = None, COST_IN_PARENT
    return record


def build_session(session_id, transcript, events, notes, alive):
    stats = transcript_stats(transcript)
    start = next((e for e in events if e["event"] == "SessionStart"), {})
    labels = {k: start[k] for k in ("kind", "task", "parent") if start.get(k)}
    record = base_record(session_id, None, stats, [labels, *notes])
    runs = session_runs(events, stats["started_at"])
    times = [t for t in (stats["started_at"], stats["ended_at"]) if t]
    times += [local_time(e["ts"]) for e in events]
    times.sort(key=datetime.fromisoformat)
    record.update(
        type="session", capture=capture_mode(events), runs=runs,
        hooks_since=events[0]["ts"] if events else None,
        status=session_status(events, runs, alive),
        started_at=times[0] if times else None,
        ended_at=times[-1] if times else None,
        transcript=str(transcript) if transcript.is_file() else None)
    if record["status"] == "active":
        record["ended_at"] = None
    return record


def build_subagents(session_id, transcript, events, notes, kind):
    seen = {e.get("agent_id") for e in events if e["event"].startswith("Subagent")}
    for path in sorted((transcript.parent / session_id / "subagents").glob("agent-*.jsonl")):
        agent_id = path.stem[len("agent-"):]
        meta = next(iter(read_meta(path.with_suffix(".meta.json"))), {})
        own_notes = [{"kind": kind}, *notes.get(agent_id, [])]
        stats = transcript_stats(path)
        runs = agent_runs(agent_id, events, work_times(read_lines(path)))
        hooked = agent_id in seen
        finished = bool(runs and runs[-1]["ended_at"]) if hooked else meta.get("finished")
        record = subagent_record(agent_id, session_id, stats, own_notes, finished)
        record["task"] = record["task"] or meta.get("description")
        record.update(type="subagent", session_id=session_id, agent_type=meta.get("agentType"),
                      capture="hooks" if hooked else "backfill", runs=runs,
                      active_ms=active_time(runs),
                      ended_at=stats["ended_at"] if finished else None,
                      status="ended" if finished else "unknown", transcript=str(path))
        yield record
    yield from build_untracked_agents(session_id, transcript, events, notes, kind)


def build_untracked_agents(session_id, transcript, events, notes, kind):
    """Агенты, о которых известно только из событий: журнала на диске нет."""
    agents = {}
    for event in events:
        if event.get("agent_id"):
            agents.setdefault(event["agent_id"], []).append(event)
    folder = transcript.parent / session_id / "subagents"
    for agent_id, rows in agents.items():
        if (folder / f"agent-{agent_id}.jsonl").is_file():
            continue
        agent_type = next((e["agent_type"] for e in rows if e.get("agent_type")), None)
        record = subagent_record(agent_id, session_id, transcript_stats(Path()),
                                 [{"kind": kind}, *notes.get(agent_id, [])])
        record.update(
            type="subagent" if agent_type else "internal", agent_type=agent_type,
            capture="hooks", transcript=None,
            # Для служебного вызова известен только конец, начало не выдумывается.
            started_at=next((e["ts"] for e in rows if e["event"] != "SubagentStop"), None),
            ended_at=rows[-1]["ts"],
            status="ended" if rows[-1]["event"] == "SubagentStop" else "unknown")
        yield record


def manual_records(data):
    """Сессии вне Claude Code со слов человека. Чего он не указал, остаётся null."""
    for entry in read_lines(data / "manual-sessions.jsonl"):
        missing = [k for k in MANUAL_FIELDS if not entry.get(k)]
        if missing:
            raise SystemExit(f"manual-sessions.jsonl, {entry.get('id')}: нет полей {missing}")
        ended = entry.get("ended_at")
        for value in filter(None, (entry["started_at"], ended)):
            try:
                aware = datetime.fromisoformat(value).tzinfo is not None
            except ValueError:
                aware = False
            if not aware:
                raise SystemExit(f"manual-sessions.jsonl, {entry['id']}: время {value} нужно "
                                 "в ISO 8601 со смещением, например 2026-12-19T12:11:00+06:00")
        yield {
            "id": entry["id"], "parent_id": None, "tool": entry["tool"], "type": "session",
            "kind": "work", "capture": "manual", "manual_entry": True,
            "started_at": entry["started_at"], "ended_at": ended,
            "status": "ended" if ended else "unknown",
            "models": entry.get("models", []), "versions": [], "branches": [], "title": None,
            "task": entry["task"], "outcome": entry["outcome"], "outcome_source": "manual",
            "comments": entry.get("comments", []), "tokens": None, "active_ms": None,
            "tool_calls": {}, "tool_errors": 0, "human_actions": [], "cost": None,
            "cost_note": MANUAL_NOTE, "runs": [], "hooks_since": None, "transcript": None}


def read_meta(path):
    try:
        yield json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return


def commits(repo):
    """Коммиты всех веток с трейлерами сессий."""
    fmt = "%x1e%H%x1f%cI%x1f%s%x1f%(trailers:key=Claude-Session,valueonly,separator=%x2C)" \
          "%x1f%(trailers:key=Manual-Edit,valueonly,separator=%x2C)%x1f"
    log = git("-c", "core.quotePath=false", "log", "--all", "--reverse", "--name-only",
              f"--format={fmt}", cwd=repo)
    for row in log.split("\x1e"):
        if row.strip():
            sha, date, subject, sessions, manual, files = row.split("\x1f")
            yield {"sha": sha, "date": date, "subject": subject,
                   "sessions": [s.strip() for s in sessions.split(",") if s.strip()],
                   "manual_edit": manual.strip() == "true",
                   "files": [name for name in files.split("\n") if name]}


def find_transcripts(projects, checkout, events):
    """Журналы основной копии, её worktree и проверочного клона."""
    slug = re.sub(r"[^A-Za-z0-9]", "-", str(checkout))
    found = {}
    for folder in (slug, f"{slug}-wt-*", f"{slug}-check*"):
        for path in projects.glob(f"{folder}/*.jsonl"):
            if SESSION_ID.fullmatch(path.stem):
                found[path.stem] = path
    for session_id, rows in events.items():
        paths = [Path(r["transcript_path"]) for r in rows if r.get("transcript_path")]
        if paths:
            found[session_id] = paths[-1]
    return found


def build_registry(data, projects, checkout, alive=process_alive):
    events = {p.stem: read_lines(p) for p in sorted((data / "events").glob("*.jsonl"))}
    notes = {}
    for note in read_lines(data / "notes.jsonl"):
        notes.setdefault(note["session_id"], []).append(note)
    transcripts = find_transcripts(projects, checkout, events)
    records = []
    for session_id in sorted(set(events) | set(transcripts)):
        transcript = transcripts.get(session_id, projects / "missing" / f"{session_id}.jsonl")
        rows = events.get(session_id, [])
        session = build_session(session_id, transcript, rows, notes.get(session_id, []), alive)
        records.append(session)
        records.extend(build_subagents(session_id, transcript, rows, notes, session["kind"]))
    records.extend(manual_records(data))
    records.sort(key=lambda r: datetime.fromisoformat(r["started_at"] or r["ended_at"] or now()))
    internal = [r for r in records if r["type"] == "internal"]
    records = [r for r in records if r["type"] != "internal"]

    history = list(commits(checkout))
    known = {r["id"] for r in records}
    for record in records:
        own = [c for c in history if record["id"] in c["sessions"]]
        record["commits"] = [c["sha"] for c in own]
        # Файлы создаются и через Bash, поэтому счётчик Write их число не показывает.
        record["files_committed"] = sorted({name for c in own for name in c["files"]})
    return {
        "generated_at": now(),
        "cost_basis": COST_BASIS,
        "sessions": records,
        "internal_calls": {
            "note": INTERNAL_NOTE,
            "calls": [{"id": r["id"], "parent_id": r["parent_id"], "kind": r["kind"],
                       "ended_at": r["ended_at"], "comments": r["comments"]} for r in internal]},
        "commits": history,
        "problems": {
            "commits_without_trailer": [
                c["sha"] for c in history if not c["sessions"] and not c["manual_edit"]],
            "commits_with_unknown_session": [
                c["sha"] for c in history if set(c["sessions"]) - known],
            "subagents_without_transcript": [
                r["id"] for r in records if r["type"] == "subagent" and not r["transcript"]],
            "sessions_without_outcome": [
                r["id"] for r in records if not r["outcome"] and r["status"] != "active"],
            "time_conflicts": list(time_conflicts(records)),
            "hook_errors": len(read_lines(data / "hook-errors.jsonl")),
        },
    }


def write_registry():
    data = data_dir()
    projects = Path(os.environ.get("CLAUDE_CONFIG_DIR") or Path.home() / ".claude") / "projects"
    registry = build_registry(data, projects, main_checkout(Path(__file__).parent))
    data.mkdir(parents=True, exist_ok=True)
    target = data / "registry.json"
    draft = target.with_suffix(".tmp")
    draft.write_text(json.dumps(registry, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    draft.replace(target)
    return registry, target


def cmd_archive(args):
    import session_archive  # нужен только здесь, хуку лишняя загрузка ни к чему
    registry, _ = write_registry()
    return session_archive.run(registry, data_dir(), main_checkout(Path(__file__).parent),
                               args.commit, args.final)


def cmd_build(_args):
    registry, target = write_registry()
    for s in registry["sessions"]:
        output = (s["tokens"] or {}).get("output", "-")
        print(f"{s['id'][:8]:8}  {s['type']:8}  {s['kind']:4}  {s['status']:11}  "
              f"{s['capture']:14}  out={output!s:7}  commits={len(s['commits'])}  "
              f"files={len(s['files_committed'])}  human={len(s['human_actions'])}  "
              f"{s['task'] or ''}")
    print(f"служебных вызовов: {len(registry['internal_calls']['calls'])}")
    print(f"problems: {json.dumps(registry['problems'], ensure_ascii=False)}")
    print(target)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("hook").set_defaults(run=cmd_hook)
    commands.add_parser("build").set_defaults(run=cmd_build)
    archive = commands.add_parser("archive")
    archive.add_argument("commit", nargs="?", default="origin/main")
    archive.add_argument("--final", action="store_true",
                         help="отказать, если есть незавершённые сессии или проблемы в реестре")
    archive.set_defaults(run=cmd_archive)
    note = commands.add_parser("note")
    note.add_argument("session")
    note.add_argument("--kind", choices=("work", "test"))
    for option in ("--task", "--outcome", "--parent", "--comment"):
        note.add_argument(option)
    note.set_defaults(run=cmd_note)
    args = parser.parse_args(argv)
    return args.run(args)


if __name__ == "__main__":
    sys.exit(main())
