"""Очищенный архив агентских сессий для сдачи. Запуск: tools/sessions.py archive.

Журналы только читаются. В архив попадают известные виды записей, остальные
заменяются пометкой: новый служебный вид не утечёт сам собой. Готовый каталог
проверяется отдельно, и при любой находке архив не создаётся.
"""
import json
import re
import shutil
import subprocess
import tarfile
import tempfile
from collections import Counter
from datetime import datetime
from pathlib import Path

import sessions

NAME = "agent-sessions"
KEPT_ROWS = {"user", "assistant", "system", "attachment", "ai-title", "queue-operation",
             "pr-link", "cost-state", "mode", "permission-mode"}
KEPT_ATTACHMENTS = {
    "queued_command", "model", "model_call", "date", "environment", "file", "instructions",
    "plan_mode", "plan_mode_exit", "plan_file_reference", "auto_mode", "auto_mode_rules",
    "edited_text_file", "compact_file_reference", "command_permissions", "invoked_skills",
    "total_tokens_reminder", "remote_session_change"}
# По этим полям строки связаны между собой, поэтому они остаются и у вырезанных.
ENVELOPE = ("type", "uuid", "parentUuid", "logicalParentUuid", "sessionId", "agentId",
            "timestamp", "isSidechain", "version")
ACCOUNT_KEYS = ("accountUuid", "organizationUuid")
DROPPED_KEYS = {"signature", "account", "credential", "betas", *ACCOUNT_KEYS}
THINKING = {"thinking", "redacted_thinking"}
# Проблемы, которые исправляются. Остальные (пропавший журнал, прошлый сбой хука)
# задним числом не исправить: они остаются в реестре и названы в README архива.
BLOCKING = ("sessions_without_outcome", "commits_without_trailer", "commits_with_unknown_session")

EMAIL = re.compile(r"[\w.+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}")
# Журнал, прочитанный агентом, лежит внутри строки как JSON с экранированными
# кавычками или как вывод Python с одинарными. Значение кончается кавычкой того же
# уровня экранирования или обрывом.
NESTED_KEYS = "thinking|signature|accountUuid|organizationUuid"
NESTED = re.compile(rf"""(?P<e>\\*)(?P<q>["'])(?P<key>{NESTED_KEYS})(?P=e)(?P=q)(?P<sep>\s*:\s*)"""
                    r"""(?P=e)(?P<v>["']).*?(?:(?<!\\)(?P=e)(?P=v)|\Z)""", re.S)
# Кавычки разного уровня: где кончается значение, не понять, убирается вся строка.
NESTED_LEFT = re.compile(rf"""(["'](?:{NESTED_KEYS})\\*["']\s*:\s*\\*["'])"""
                         r"""(?!\[удалено)(?!\\*["'])[^\n]+""")
# Вместе с остатком строки: внутри значения бывают и кавычки, и списки. Список
# убирается до скобки, даже если он на нескольких строках, а строка Python, которую
# pprint перенёс, вместе с продолжением. Имя без значения, например в шаблоне
# поиска, не считается. Перевод строки бывает настоящим и записанным как «\n».
HEADER_NAME = r"(?i)\b(?:(?:set-)?cookie|authorization)"
LINE = r"(?:(?!\\+n)[^\n])"
HEADER = re.compile(rf"{HEADER_NAME}\\*[\"']?\s*:[ \t]*"
                    rf"(?:\[(?=[^\]]*\w)[^\]]*(?:\]|\Z){LINE}*|(?={LINE}*\w){LINE}+)"
                    rf"(?:(?<=[\"'])(?:\n|\\+n)[ \t]*\\*[\"']{LINE}*)*")
HEADER_KEY = re.compile(rf"{HEADER_NAME}[\\\"':\s]*$")
LONG_BASE64 = re.compile(r"[A-Za-z0-9+/_-]{400,}={0,2}")
WRAPPED_BASE64 = re.compile(r"(?:[A-Za-z0-9+/_-]{60,}(?:\\+n|\r?\n)){4,}[A-Za-z0-9+/_-]*={0,2}")
SECRETS = (
    ("private_key", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(?:-----END [A-Z ]*"
                               r"PRIVATE KEY-----|\Z)", re.S)),
    ("token", re.compile(r"\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_\w{20,}|sk-[\w-]{20,}"
                         r"|xox[a-z]-[\w-]{10,}|(?:AKIA|ASIA)[A-Z0-9]{16}|npm_[A-Za-z0-9]{30,}"
                         r"|AIza[\w-]{30,}|eyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]*)")),
    ("header", HEADER),
    ("url_password", re.compile(r"(?<=://)[^\s/:@\"']+:[^\s/@\"']+(?=@)")),
    # Картинку ни шаблоны, ни gitleaks не прочитают.
    ("binary", LONG_BASE64),
    ("binary", WRAPPED_BASE64),
)


class LeakFound(Exception):
    pass


def public_email(address):
    local, _, domain = address.lower().rpartition("@")
    return (local in ("git", "noreply", "no-reply")
            or domain in ("users.noreply.github.com", "example.com", "example.org"))


def private_email(match):
    r"""Личный ли адрес. В экранированном тексте перед ним стоит «\n», и буква
    из этой пары попадает в совпадение."""
    address = match.group()
    if public_email(address):
        return False
    escaped = match.string[:match.start()].endswith("\\") and address[0] in "nrt"
    return not (escaped and public_email(address[1:]))


def spellings(term):
    """Слово и то, как оно выглядит внутри JSON с экранированием."""
    return {term, json.dumps(term)[1:-1]}


def account_ids(paths):
    """Идентификаторы аккаунта из самих журналов: их убираем отовсюду."""
    found = set()
    for path in paths:
        for row in sessions.read_lines(path):
            found.update(row[key] for key in ACCOUNT_KEYS if isinstance(row.get(key), str))
    return {value for value in found if value}


class Cleaner:
    """Убирает секреты, почту, слова из списка, id аккаунта и рассуждения модели.

    Имя пользователя, пути, промпты и ход работы остаются: метаданные не обезличиваются
    (решение 043)."""

    def __init__(self, terms):
        terms = {spelling for term in terms for spelling in spellings(term)}
        self.terms = [t.lower() for t in terms]
        # Длинные раньше: короткое слово может быть началом длинного.
        ordered = sorted(terms, key=len, reverse=True)
        self.term_pattern = re.compile("|".join(map(re.escape, ordered)), re.I) if terms else None
        self.counts = Counter()
        self.removed_rows = Counter()

    def text(self, value):
        value = NESTED.sub(self._nested, value)
        value, hits = NESTED_LEFT.subn(r"\1[удалено до конца строки]", value)
        self.counts["nested_unclear"] += hits
        for name, pattern in SECRETS:
            value, hits = pattern.subn(f"[удалено: {name}]", value)
            self.counts[name] += hits
        value = EMAIL.sub(self._email, value)
        if self.term_pattern:
            value, hits = self.term_pattern.subn("[удалено]", value)
            self.counts["private_term"] += hits
        return value

    def _email(self, match):
        if not private_email(match):
            return match.group()
        self.counts["email"] += 1
        return "[удалено: email]"

    def _nested(self, match):
        key, quote_key, quote_value = match["key"], match["e"] + match["q"], match["e"] + match["v"]
        self.counts["thinking" if key in ("thinking", "signature") else "service_field"] += 1
        return f"{quote_key}{key}{quote_key}{match['sep']}{quote_value}[удалено]{quote_value}"

    def path(self, relative):
        """Имена файлов тоже могут содержать личное."""
        return Path(*(self.text(part).replace("/", "_") for part in relative.parts))

    def value(self, item):
        if isinstance(item, str):
            return self.text(item)
        if isinstance(item, list):
            return [self.value(x) for x in item]
        if not isinstance(item, dict):
            return item
        if item.get("type") in THINKING:
            self.counts["thinking"] += 1
            return {"type": item["type"], "removed": "скрытые рассуждения модели"}
        if item.get("type") in ("image", "document") and "source" in item:
            self.counts["binary"] += 1
            return {"type": item["type"], "removed": "вложение: его содержимое не проверить"}
        result = {}
        for key, inner in item.items():
            if key in DROPPED_KEYS:
                self.counts["service_field"] += 1
            elif HEADER_KEY.search(key):
                self.counts["header"] += 1
                result[self.text(key)] = "[удалено: header]"
            elif key == "thinking" and isinstance(inner, str):
                self.counts["thinking"] += 1
                result[key] = "[удалено]"
            else:
                result[self.text(key)] = self.value(inner)
        return result

    def row(self, row):
        """Очищенная строка журнала или None, если в ней нет события."""
        kind = row.get("type")
        if kind not in KEPT_ROWS:
            self.removed_rows[str(kind)] += 1
            if not row.get("uuid"):
                return None
            row = {k: row[k] for k in ENVELOPE if k in row}
            row["removed"] = "служебная запись Claude Code"
        elif kind == "attachment":
            subtype = (row.get("attachment") or {}).get("type")
            if subtype not in KEPT_ATTACHMENTS:
                self.removed_rows[f"attachment:{subtype}"] += 1
                row = {k: row[k] for k in ENVELOPE if k in row}
                row["attachment"] = {"type": subtype, "removed": "служебная запись Claude Code"}
        return self.value(row)


def read_terms(data):
    """Посторонние слова и то, что раскрывает секрет (например, хеш коммита с личной
    почтой), лежат вне репозитория: сам список их раскрывает."""
    path = data / "redact.txt"
    if not path.is_file():
        raise SystemExit(f"Нет {path}: перечислите там слова, которые нужно убрать, "
                         "или создайте пустой файл.")
    lines = (line.strip() for line in path.read_text(encoding="utf-8").splitlines())
    return [line for line in lines if line and not line.startswith("#")]


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def write_rows(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8") as out:
        for row in rows:
            out.write(json.dumps(row, ensure_ascii=False) + "\n")


def row_text(row):
    """Слова человека из строки журнала, для списка вмешательств."""
    attachment = row.get("attachment") or {}
    content = attachment.get("prompt") or (row.get("message") or {}).get("content") or ""
    if isinstance(content, list):
        parts = (b.get("text") or b.get("content") or "" for b in content if isinstance(b, dict))
        content = "\n".join(p if isinstance(p, str) else row_text({"message": {"content": p}})
                            for p in parts)
    return content if len(content) <= 500 else content[:500] + "…"


def collect_texts(rows, texts):
    """Текст каждой строки и вызовы инструментов, на которые она отвечает."""
    calls = {}
    for row in rows:
        content = (row.get("message") or {}).get("content")
        blocks = [b for b in content if isinstance(b, dict)] if isinstance(content, list) else []
        calls.update((b["id"], b) for b in blocks if b.get("type") == "tool_use" and b.get("id"))
        if row.get("uuid"):
            answered = next((calls[b["tool_use_id"]] for b in blocks
                             if b.get("tool_use_id") in calls), None)
            texts[row["uuid"]] = {"text": row_text(row)}
            if answered:
                call = answered.get("input") or {}
                texts[row["uuid"]].update(tool=answered.get("name"), command=call.get("command"))


def copy_session(record, root, cleaner, texts, skipped):
    """Копирует журнал сессии, её сабагентов и большие ответы инструментов."""
    source = Path(record["transcript"])
    files = [(source, Path(source.name))]
    folder = source.with_suffix("")
    if folder.is_dir():
        files += [(p, p.relative_to(source.parent)) for p in sorted(folder.rglob("*"))
                  if p.is_file()]
    copied = {}
    for path, relative in files:
        if path.name.endswith(".jsonl.record"):
            relative = relative.with_suffix("")
        target = root / "transcripts" / cleaner.path(relative)
        while target.exists():  # после очистки имена могли совпасть
            target = target.with_name(f"_{target.name}")
        if path.name.endswith((".jsonl", ".jsonl.record")):
            rows = [r for r in map(cleaner.row, sessions.read_lines(path)) if r]
            collect_texts(rows, texts)
            write_rows(target, rows)
        elif path.suffix == ".json":
            write_json(target, cleaner.value(json.loads(path.read_text(encoding="utf-8"))))
        elif path.suffix == ".txt":
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(cleaner.text(path.read_text(encoding="utf-8", errors="replace")),
                              encoding="utf-8")
        else:
            skipped.append(cleaner.text(str(relative)))
            continue
        copied[str(path)] = str(target.relative_to(root))
    return copied


def usage_summary(records, at):
    """Календарное время и сумма работы сессий — разные величины."""
    # Сессия вне Claude Code могла начаться раньше агента: отсчёт идёт от агента.
    starts = [r["started_at"] for r in records if r["started_at"] and r["capture"] != "manual"]
    first = min(starts, key=datetime.fromisoformat)
    main = [r for r in records if r["type"] == "session"]
    tokens, tools = Counter(), Counter()
    for record in records:
        tokens.update(record["tokens"] or {})
        tools.update(record["tool_calls"])
    priced = [r for r in main if r["cost"]]
    return {
        "calendar": {"from": first, "to": at,
                     "hours": round(sessions.seconds_between(first, at) / 3600, 2),
                     "note": "от первого запуска агента до сборки архива, вместе с простоями"},
        "active": {"hours": round(sum(r["active_ms"] or 0 for r in records) / 3_600_000, 2),
                   "unknown_for": [r["id"] for r in records if r["active_ms"] is None],
                   "note": "сумма по сессиям и сабагентам: параллельная работа и ожидание "
                           "сабагента внутри хода складываются"},
        "sessions": dict(Counter(f"{r['type']}:{r['kind']}:{r['status']}" for r in records)),
        "tokens": dict(tokens),
        "tokens_unknown_for": [r["id"] for r in records if r["tokens"] is None],
        "tool_calls": dict(sorted(tools.items())),
        "tool_errors": sum(r["tool_errors"] for r in records),
        "cost": {"amount": round(sum(r["cost"]["amount"] for r in priced), 4), "currency": "USD",
                 "basis": sessions.COST_BASIS,
                 "incomplete_for": [r["id"] for r in priced if not r["cost"]["complete"]],
                 "unknown_for": [r["id"] for r in main if not r["cost"]]},
        "human_actions": dict(Counter(a["kind"] for r in records for a in r["human_actions"])),
    }


def strings(value):
    """Все строки разобранного JSON. Пара «ключ: строка» отдаётся ещё и вместе,
    чтобы имя поля было видно рядом со значением."""
    if isinstance(value, str):
        yield value
    elif isinstance(value, list):
        for item in value:
            yield from strings(item)
    elif isinstance(value, dict):
        for key, item in value.items():
            yield f'"{key}": "{item}"' if isinstance(item, str) else key
            yield from strings(item)


def places(root):
    """Проверяемые тексты и где они находятся, вместе с именами файлов."""
    for order, path in enumerate(sorted(p for p in root.rglob("*") if p.is_file())):
        name, text = path.relative_to(root), path.read_text(encoding="utf-8")
        # Само имя в отчёт не попадает: оно может быть личным.
        yield f"имя файла № {order}", str(name)
        if path.suffix == ".json":
            for item in strings(json.loads(text)):
                yield str(name), item
            continue
        if path.suffix != ".jsonl":
            yield str(name), text  # целиком: значение бывает на нескольких строках
            continue
        for number, line in enumerate(text.splitlines(), 1):
            for item in strings(json.loads(line)):
                yield f"{name}:{number}", item


def leaks(root, cleaner):
    """Независимая проверка готовых файлов: по их значениям и через gitleaks."""
    found = []
    for place, text in places(root):
        lowered = text.lower()
        checks = (
            ("слово из списка", any(term in lowered for term in cleaner.terms)),
            ("email", any(map(private_email, EMAIL.finditer(text)))),
            ("рассуждения или id аккаунта", NESTED_LEFT.search(text)),
            ("cookie или authorization", any(
                "[удалено: header]" not in hit.group() for hit in HEADER.finditer(text))),
            ("двоичные данные", LONG_BASE64.search(text) or WRAPPED_BASE64.search(text)))
        for problem, hit in checks:
            if hit and f"{place}: {problem}" not in found:
                found.append(f"{place}: {problem}")
    if not shutil.which("gitleaks"):
        raise LeakFound("gitleaks не установлен, без него архив не проверить")
    report = root.parent / "gitleaks.json"
    result = subprocess.run(
        # Пометка gitleaks:allow в тексте журнала отключила бы проверку всей строки.
        ["gitleaks", "dir", str(root), "--no-banner", "--redact", "--log-level", "error",
         "--ignore-gitleaks-allow",
         "--report-format", "json", "--report-path", str(report)],
        capture_output=True, text=True)
    if result.returncode:
        rows = json.loads(report.read_text(encoding="utf-8")) if report.is_file() else []
        found += [f"{Path(r['File']).name}:{r['StartLine']}: gitleaks {r['RuleID']}" for r in rows]
        if not rows:
            found.append(f"gitleaks завершился с кодом {result.returncode}: {result.stderr}")
    return found


MANUAL_END = "время сборки итогового архива: окончание не записано, сведения внесены вручную"


def close_manual(records, at):
    """Ручная сессия без окончания шла до сдачи: в итоговом архиве она кончается сборкой."""
    for record in records:
        if record["capture"] == "manual" and not record["ended_at"]:
            record.update(ended_at=at, status="ended", ended_at_source=MANUAL_END)


def manual_sessions(registry):
    """Строки README о сессиях вне Claude Code: только то, что записал человек."""
    lines = []
    for record in registry["sessions"]:
        if record["capture"] != "manual":
            continue
        until = f" по {record['ended_at']}" if record["ended_at"] else ""
        if record.get("ended_at_source"):
            until += " (время сборки архива, окончание не записано)"
        models = f", модель {', '.join(record['models'])}" if record["models"] else ""
        lines.append(f"- Вне Claude Code, сведения внесены вручную (`{record['id']}`): "
                     f"{record['tool']}{models}, с {record['started_at']}{until}. "
                     f"{record['task']}. {record['outcome']}")
        lines += [f"  {comment}" for comment in record["comments"]]
    return "\n".join(lines) or "- Сессий вне Claude Code не записано."


def readme(meta, usage, registry):
    cost, problems = usage["cost"], {k: v for k, v in registry["problems"].items() if v}
    unfinished = [s["id"] for s in registry["sessions"] if s["status"] == "active"]
    partial, basis = cost["incomplete_for"] + cost["unknown_for"], cost["basis"]
    return f"""# Архив агентских сессий

- Репозиторий: {meta['repository']}
- Итоговый коммит: `{meta['commit']}`
- Собран: {meta['generated_at']}
- Инструмент: Claude Code {', '.join(meta['versions'])}

## Что внутри

| Файл | Содержание |
|---|---|
| `registry.json` | все сессии и сабагенты: родитель, модель, версия, время, задача, исход, токены, коммиты |
| `usage.json` | сводка: календарное и рабочее время, токены, стоимость, вызовы инструментов |
| `interventions.json` | вмешательства человека со словами и коммиты, сделанные вручную |
| `redaction.json` | что и сколько раз удалено при очистке |
| `transcripts/` | штатные журналы Claude Code: сессии, сабагенты, большие ответы инструментов |
| `events/` | события хуков: запуски, остановки, вызовы инструментов |
| `notes.jsonl` | пояснения к сессиям, добавленные во время работы |
| `manual-sessions.jsonl` | сессии вне Claude Code, записанные человеком вручную |

## Как читать

- Сессия находится по `id` в `registry.json`, её журнал указан в поле `transcript`.
- Родитель сабагента — `parent_id`. Строки журнала связаны через `uuid` и `parentUuid`.
- Коммиты сессии — `commits`; обратная связь — трейлер `Claude-Session` в коммите.
  `Manual-Edit: true` отмечает ручную правку.
- `runs` — отдельные запуски одной сессии. `source: transcript` означает, что запуск был
  до появления хуков и восстановлен по журналу; то же значит `capture: backfill`.
- `kind: test` — сессии для проверки самого реестра.
- `internal_calls` — служебные вызовы Claude Code, пояснение там же.
- `outcome_source`: `note` — исход записан вручную, `report` — начало отчёта самого
  сабагента, `last_message` — отчёта не было, взято его последнее сообщение.
- `capture: manual` и `outcome_source: manual` — сессия вне Claude Code, сведения о ней
  внесены вручную. Журнала и показателей расхода у неё нет.

## Вмешательства человека

- Сообщения человека и разрешения на действия — в `interventions.json`, там же коммиты
  с `Manual-Edit: true`.
{manual_sessions(registry)}

## Объём

- Календарно {usage['calendar']['hours']} ч, работа агентов в сумме {usage['active']['hours']} ч.
- Стоимость, **оценка**: {cost['amount']} USD. Её {basis['method']}.
  - Источник цен: {basis['price_source']}, сверено {basis['price_checked_at']}:
    {basis['price_check']}.
  - Оплата: {basis['billing']}.
  - Неполна или неизвестна для: {', '.join(partial) or 'нет таких'}.

## Ограничения

- Claude Code пишет стоимость только при завершении процесса.
- Недоступные показатели равны `null`, причина указана рядом.
- Не завершены к моменту сборки: {', '.join(unfinished) or 'нет таких'}.
- Незакрытые проблемы реестра: {json.dumps(problems, ensure_ascii=False) if problems else 'нет'}.

## Очистка

Метаданные не обезличены: промпты, ход работы, имя пользователя и пути остались.
Удалены только:

- секреты: токены, ключи, пароли в адресах, заголовки `Cookie` и `Authorization`;
- адреса почты, кроме noreply и тестовых;
- слова из отдельного списка, который сам их раскрывает: посторонние данные, не относящиеся
  к заданию (другие проекты на машине), и хеш коммита с личной почтой;
- идентификаторы аккаунта и организации Claude;
- скрытые рассуждения модели и их подписи;
- вложенные картинки: их содержимое не проверить на секреты.

Служебные записи Claude Code (системные инструкции, снимки запросов к API, резервные
копии файлов) вырезаны, но строки, на которые ссылаются другие, оставлены с пометкой
`removed`. Подсчёт — в `redaction.json`. Результат проверен поиском по словам и gitleaks.
"""


def run(registry, data, repo, commit, final):
    # Иначе после отказа рядом остался бы прошлый архив, и сдали бы его.
    target = data / f"{NAME}.tar.gz"
    target.unlink(missing_ok=True)
    if final:
        unfinished = [s["id"] for s in registry["sessions"] if s["status"] == "active"]
        problems = {k: registry["problems"][k] for k in BLOCKING if registry["problems"][k]}
        if unfinished or problems:
            print(f"Итоговый архив не создан. Не завершены: {unfinished}, проблемы: "
                  f"{json.dumps(problems, ensure_ascii=False)}")
            return 1
    sha = sessions.git("rev-parse", "--verify", f"{commit}^{{commit}}", cwd=repo).strip()
    pushed = subprocess.run(["git", "merge-base", "--is-ancestor", sha, "origin/main"], cwd=repo)
    if pushed.returncode:
        raise SystemExit(f"Коммита {sha} нет в origin/main: проверяющий его не увидит.")
    remote = sessions.git("remote", "get-url", "origin", cwd=repo).strip()
    remote = re.sub(r"^git@([^:]+):", r"https://\1/", remote)

    journals = [Path(r["transcript"]) for r in registry["sessions"] if r["transcript"]]
    cleaner = Cleaner({*read_terms(data), *account_ids(journals)})
    with tempfile.TemporaryDirectory() as draft:
        root = Path(draft) / NAME
        texts, skipped, copied = {}, [], {}
        for record in registry["sessions"]:
            if record["type"] == "session" and record["transcript"]:
                copied.update(copy_session(record, root, cleaner, texts, skipped))
        registry = json.loads(json.dumps(registry))
        for record in registry["sessions"]:
            record["transcript"] = copied.get(record["transcript"])
        meta = {"repository": remote, "commit": sha, "generated_at": sessions.now(),
                "versions": sorted({v for r in registry["sessions"] for v in r["versions"]})}
        if final:
            close_manual(registry["sessions"], meta["generated_at"])
        usage = usage_summary(registry["sessions"], meta["generated_at"])
        write_json(root / "registry.json", cleaner.value({**meta, **registry}))
        write_json(root / "usage.json", cleaner.value(usage))
        write_json(root / "interventions.json", cleaner.value({
            "actions": [{"session_id": r["id"], **a, **texts.get(a["uuid"], {})}
                        for r in registry["sessions"] for a in r["human_actions"]],
            "manual_commits": [c for c in registry["commits"] if c["manual_edit"]]}))
        for path in sorted((data / "events").glob("*.jsonl")):
            rows = sessions.read_lines(path)
            for row in rows:
                for key in ("transcript_path", "agent_transcript_path"):
                    if row.get(key):
                        row[key] = copied.get(row[key])
            write_rows(root / "events" / path.name, map(cleaner.value, rows))
        for name in ("notes.jsonl", "hook-errors.jsonl", "manual-sessions.jsonl"):
            if (data / name).is_file():
                write_rows(root / name, map(cleaner.value, sessions.read_lines(data / name)))
        (root / "README.md").write_text(cleaner.text(readme(meta, usage, registry)),
                                        encoding="utf-8")
        write_json(root / "redaction.json", {
            "replaced": dict(cleaner.counts), "removed_rows": dict(cleaner.removed_rows),
            "skipped_files": skipped})

        found = leaks(root, cleaner)
        if found:
            shown = "\n".join(found[:30])
            raise LeakFound(f"Архив не создан, найдено {len(found)}:\n{shown}")
        packed = Path(draft) / target.name
        with tarfile.open(packed, "w:gz") as tar:
            tar.add(root, NAME, filter=anonymous)
        shutil.move(str(packed), str(target))
    print(f"{target}: {target.stat().st_size / 1_048_576:.1f} МБ, коммит {sha}")
    print(f"удалено: {json.dumps(dict(cleaner.counts), ensure_ascii=False)}")
    return 0


def anonymous(info):
    info.uid = info.gid = 0
    info.uname = info.gname = ""
    return info
