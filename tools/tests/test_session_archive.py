"""Архив сессий: что удаляется, что сохраняется и когда он не создаётся."""
import io
import json
import os
import tarfile
from contextlib import redirect_stdout
from unittest import mock

# test_sessions добавляет tools/ в пути поиска модулей, поэтому идёт первым.
from test_sessions import SID, TempCase, assistant, sessions, write_jsonl

import session_archive

HOME = "/Users/ivan"
# Собраны из частей, чтобы сам тест не выглядел утечкой.
TOKEN = "gh" + "p_" + "a1B2" * 9
MAIL = "ivan.petrov" + "@" + "mail.test"
KEY = "-----BEGIN " + "PRIVATE KEY-----\nMIIabc\n-----END " + "PRIVATE KEY-----"
PRIVATE = (TOKEN, MAIL, "MIIabc", "тайный ход мысли", "podpis", "acc-1",
           "Другой-Проект", "внутренняя инструкция")


class ArchiveTest(TempCase):
    def setUp(self):
        super().setUp()
        self.git("commit", "-q", "--allow-empty", "-m", "feat: a\n\nManual-Edit: true")
        self.git("remote", "add", "origin", "git@github.com:user/repo.git")
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")
        self.tools = self.tmp / "bin"
        self.tools.mkdir()
        self.gitleaks("exit 0")
        self.projects = self.tmp / "projects"
        slug = sessions.re.sub(r"[^A-Za-z0-9]", "-", str(self.repo))
        self.folder = self.projects / slug
        self.data.mkdir()
        (self.data / "redact.txt").write_text("# слова\nдругой-проект\n", encoding="utf-8")
        self.register(SID)
        write_jsonl(self.folder / f"{SID}.jsonl", self.rows())
        write_jsonl(self.folder / SID / "subagents/agent-abc.jsonl",
                    [assistant("c1", "2026-01-01T00:00:06.000Z", 7)])
        results = self.folder / SID / "tool-results"
        results.mkdir()
        # Агент читал журнал: записи лежат внутри строк, на разной глубине.
        raw = json.dumps({"type": "thinking", "thinking": 'тайный "ход" мысли',
                          "signature": "podpis", "accountUuid": "acc-1", "note": "видно"},
                         ensure_ascii=False)
        (results / "big.txt").write_text("\\n".join((
            f"{HOME}/x {TOKEN}", raw, json.dumps(raw, ensure_ascii=False), "свободно acc-1",
            json.dumps("другой-проект"), HOME.replace("/", "%2F"),
            "{'Cookie': 'sid=qwerty'}", '\\"Authorization\\": \\"Bearer xyz123\\"',
            "noreply@anthropic.com legit@mail.test",
            raw[:raw.index("мысли")])), encoding="utf-8")
        (results / "другой-проект.txt").write_text("x", encoding="utf-8")

    def gitleaks(self, body):
        path = self.tools / "gitleaks"
        path.write_text(f"#!/bin/sh\n{body}\n")
        path.chmod(0o755)

    def rows(self):
        def row(uuid, parent, **fields):
            return {"uuid": uuid, "parentUuid": parent, "sessionId": SID,
                    "timestamp": "2026-01-01T00:00:01.000Z", **fields}
        answer = assistant("m1", "2026-01-01T00:00:05.000Z", 10)
        answer["message"]["content"] = [
            {"type": "thinking", "thinking": "тайный ход мысли", "signature": "podpis"},
            {"type": "text", "text": f"готово {KEY}"},
            {"type": "tool_use", "id": "t1", "name": "Bash", "input": {
                "command": f"cd {HOME}/Другой-Проект && curl -H 'Authorization: Bearer xyz123'"}}]
        return [
            row("u1", None, type="user", origin={"kind": "human"},
                message={"content": f"Моя почта {MAIL}, токен {TOKEN}"}),
            row("u2", "u1", type="attachment",
                attachment={"type": "session_context", "context": {"userEmail": MAIL}}),
            row("u3", "u2", type="new-kind", text="внутренняя инструкция"),
            row("u4", "u3", **answer),
            {"type": "session-owner", "accountUuid": "acc-1", "sessionId": SID},
            row("u5", "u4", type="user", accountUuid="acc-1",
                permissionDecision={"decision": "accept", "source": "user_temporary"},
                toolUseResult={f"{HOME}/a.txt": "noreply@anthropic.com",
                               "headers": {"Cookie": "sid=qwerty"}, "base64": "QUJD" * 200},
                message={"content": [{"type": "image", "source": {"data": "снимок"}},
                                     {"type": "tool_result", "tool_use_id": "t1",
                                      "content": f"https://u:{'pw' * 4}@host.test {HOME}"}]}),
            {"type": "cost-state", "totalCostUSD": 0.5, "modelUsage": {}},
        ]

    def archive(self, *args):
        env = {"SECREATE_SESSIONS_DIR": str(self.data), "HOME": HOME,
               "CLAUDE_CONFIG_DIR": str(self.tmp),
               "PATH": f"{self.tools}:{os.environ['PATH']}"}
        with mock.patch.dict(os.environ, env), redirect_stdout(io.StringIO()), \
                mock.patch.object(sessions, "main_checkout", lambda cwd=None: self.repo):
            return sessions.main(["archive", *args])

    @property
    def target(self):
        return self.data / "agent-sessions.tar.gz"

    def contents(self):
        with tarfile.open(self.target) as tar:
            return {m.name.split("/", 1)[1]: tar.extractfile(m).read().decode()
                    for m in tar.getmembers() if m.isfile()}

    def test_private_data_is_removed_everywhere(self):
        self.assertEqual(self.archive(), 0)
        files = self.contents()
        for name, text in files.items():
            for secret in (*PRIVATE, "xyz123", "pw" * 4, "qwerty", "QUJDQUJD", "снимок", "мысли",
                           "legit@", json.dumps("другой")[1:-1]):
                self.assertNotIn(secret.lower(), f"{name}\n{text}".lower(), name)
        self.assertIn("noreply@anthropic.com", files[f"transcripts/{SID}.jsonl"])
        big = files[f"transcripts/{SID}/tool-results/big.txt"]
        # Метаданные не обезличены: пути и слова человека на месте.
        self.assertIn(f"{HOME}/x", big)
        self.assertIn(HOME.replace("/", "%2F"), big)
        self.assertIn("Моя почта", files[f"transcripts/{SID}.jsonl"])
        self.assertIn("\\nnoreply@anthropic.com", big)
        self.assertEqual(big.count("видно"), 2)  # соседние поля не пострадали
        counted = json.loads(files["redaction.json"])
        for rule in ("token", "email", "private_key", "header", "url_password", "thinking",
                     "private_term", "service_field", "binary"):
            self.assertGreater(counted["replaced"][rule], 0, rule)
        self.assertEqual(counted["removed_rows"], {
            "attachment:session_context": 1, "new-kind": 1, "session-owner": 1})

    def test_links_between_events_and_sessions_survive(self):
        self.archive()
        files = self.contents()
        rows = [json.loads(line) for line in files[f"transcripts/{SID}.jsonl"].splitlines()]
        uuids = {r["uuid"] for r in rows if "uuid" in r}
        self.assertEqual(uuids, {"u1", "u2", "u3", "u4", "u5"})
        self.assertLessEqual({r["parentUuid"] for r in rows if r.get("parentUuid")}, uuids)
        registry = json.loads(files["registry.json"])
        for record in registry["sessions"]:
            self.assertIn(record["transcript"], files)
        agent = next(r for r in registry["sessions"] if r["id"] == "abc")
        self.assertEqual(agent["parent_id"], SID)
        self.assertEqual(registry["commit"], self.git("rev-parse", "HEAD").stdout.strip())
        self.assertEqual(registry["repository"], "https://github.com/user/repo.git")
        actions = json.loads(files["interventions.json"])
        message, approval = actions["actions"]
        self.assertEqual((message["kind"], message["uuid"]), ("message", "u1"))
        self.assertIn("Моя почта", message["text"])
        self.assertEqual((approval["kind"], approval["tool"]), ("tool_approved", "Bash"))
        self.assertTrue(approval["command"].startswith(f"cd {HOME}/"))
        self.assertEqual(len(actions["manual_commits"]), 1)
        self.assertEqual(json.loads(files["usage.json"])["cost"]["amount"], 0.5)
        basis = registry["cost_basis"]
        self.assertTrue(basis["estimate"])
        for text in ("**оценка**: 0.5 USD", basis["price_source"], basis["price_checked_at"],
                     "по подписке"):
            self.assertIn(text, files["README.md"])

    def test_source_transcripts_are_not_changed(self):
        before = {p: p.read_bytes() for p in self.projects.rglob("*") if p.is_file()}
        self.archive()
        self.assertEqual(before, {p: p.read_bytes() for p in self.projects.rglob("*")
                                  if p.is_file()})

    def test_tricky_values_are_removed_and_neighbours_survive(self):
        empty = json.dumps({"thinking": "", "signature": "тайна", "note": "видно"},
                           ensure_ascii=False)
        wrapped = "\n".join(["QUJD" * 19] * 5)
        for text, visible in (
                (empty, "видно"), (json.dumps(empty, ensure_ascii=False), "видно"),
                (str({"thinking": "тайна", "signature": "тайна", "note": "видно"}), "видно"),
                ('"set-cookie": ["sid=тайна"]\nвидно', "видно"),
                ('Cookie: a="1"; sid=тайна\\nвидно', "видно"),
                ('Authorization: Digest username="u", response="тайна"\nвидно', "видно"),
                (wrapped + "\nвидно", "видно"),
                ('\\"thinking": \\\\"тайна\\"\nвидно', "видно"),  # уровни не совпадают
                ('"thinking": "\\nтайна"\nвидно', "видно"),
                ('{"pattern": "set-cookie:"}', "set-cookie:"), ("Cookie:\nвидно", "Cookie:\nвидно")):
            cleaned = session_archive.Cleaner([]).text(text)
            self.assertNotIn("тайна", cleaned, text)
            self.assertNotIn("QUJDQUJD", cleaned)
            self.assertIn(visible, cleaned, text)

    def test_values_on_several_lines_are_removed_and_seen_by_the_check(self):
        cleaner = session_archive.Cleaner([])
        root = self.tmp / "ready"
        root.mkdir()
        pretty = json.dumps({"set-cookie": ["sid=тайна", "b=тайна"], "host": "видно"},
                            ensure_ascii=False, indent=2)
        wrapped = "{'cookie': 'a=1; '\n           'sid=тайна',\n 'host': 'видно'}"
        base64 = "\n".join(["QUJD" * 16] * 5) + "\nвидно"
        thinking = '\\"thinking": \\\\"ход\\\\nтайна\\"\nвидно'
        for text in (pretty, wrapped, base64, thinking):
            for variant in (text, text.replace("\n", "\\n")):
                if text is thinking and variant != text:
                    continue  # настоящего перевода строки нет, убирается всё
                (root / "a.txt").write_text(variant, encoding="utf-8")
                self.assertEqual(len(self.leaks(root, cleaner)), 1, variant)
                cleaned = cleaner.text(variant)
                self.assertNotIn("тайна", cleaned)
                self.assertNotIn("QUJDQUJD", cleaned)
                self.assertIn("видно", cleaned)
                (root / "a.txt").write_text(cleaned, encoding="utf-8")
                self.assertEqual(self.leaks(root, cleaner), [], variant)

    def test_words_that_only_look_like_headers_do_not_block_archive(self):
        cleaner = session_archive.Cleaner([])
        root = self.tmp / "ready"
        root.mkdir()
        rows = [{"pattern": "set-cookie:", "path": "x"}, {"text": "Cookie:\nдалее"},
                {"thinking": "мысль"}, {"thinking": {"type": "adaptive"}},
                {"Proxy-Authorization": "Basic x", "Где хранить cookie": "в базе"}]
        write_jsonl(root / "a.jsonl", map(cleaner.value, rows))
        self.assertEqual(self.leaks(root, cleaner), [])
        write_jsonl(root / "a.jsonl", [{"thinking": "мысль"}])
        self.assertEqual(len(self.leaks(root, cleaner)), 1)

    def test_own_check_sees_each_kind_of_leak(self):
        cleaner = session_archive.Cleaner(["другой-проект"])
        root = self.tmp / "ready"
        root.mkdir()
        (root / "a.txt").write_text(f"{HOME}/secreate", encoding="utf-8")
        self.assertEqual(self.leaks(root, cleaner), [])  # путь — не утечка
        for text in (MAIL, "Другой-Проект", '{\\"thinking\\": \\"мысль\\"}',
                     '"accountUuid":"1f"', "Cookie: sid=1", "'Authorization': 'Basic x'"):
            (root / "a.txt").write_text(text, encoding="utf-8")
            self.assertEqual(len(self.leaks(root, cleaner)), 1, text)
        (root / "a.txt").write_text(cleaner.text("Cookie: sid=1"), encoding="utf-8")
        self.assertEqual(self.leaks(root, cleaner), [])
        (root / "другой-проект.txt").write_text("", encoding="utf-8")
        self.assertIn("имя файла", self.leaks(root, cleaner)[0])

    def leaks(self, root, cleaner):
        with mock.patch.dict(os.environ, {"PATH": f"{self.tools}:{os.environ['PATH']}"}):
            return session_archive.leaks(root, cleaner)

    def test_finding_leaves_no_archive(self):
        self.archive()
        self.assertTrue(self.target.exists())  # прошлый архив тоже не должен остаться
        self.gitleaks("""while [ $# -gt 0 ]; do [ "$1" != --report-path ] || out=$2; shift; done
echo '[{"File": "/x/a.jsonl", "StartLine": 3, "RuleID": "some-key"}]' >"$out"; exit 1""")
        with self.assertRaisesRegex(session_archive.LeakFound, "a.jsonl:3: gitleaks some-key"):
            self.archive()
        self.assertFalse(self.target.exists())

    def test_own_check_works_when_cleaning_misses(self):
        with mock.patch.object(session_archive.Cleaner, "text", lambda self, value: value), \
                self.assertRaisesRegex(session_archive.LeakFound, "email"):
            self.archive()
        self.assertFalse(self.target.exists())

    def test_missing_word_list_stops_archive(self):
        (self.data / "redact.txt").unlink()
        with self.assertRaisesRegex(SystemExit, "redact.txt"):
            self.archive()

    def test_manual_session_is_described_and_does_not_move_calendar(self):
        write_jsonl(self.data / "manual-sessions.jsonl", [{
            "id": "web-chat", "tool": "веб-чат", "models": ["claude-opus-5-5"],
            "started_at": "2025-12-31T23:00:00+00:00", "task": "советы",
            "outcome": "Код там не писался."}])
        self.assertEqual(self.archive(), 0)
        files = self.contents()
        self.assertIn("web-chat", files["manual-sessions.jsonl"])
        section = files["README.md"].split("## Вмешательства человека")[1].split("##")[0]
        self.assertIn("сведения внесены вручную (`web-chat`): веб-чат, модель claude-opus-5-5, "
                      "с 2025-12-31T23:00:00+00:00. советы. Код там не писался.", section)
        usage = json.loads(files["usage.json"])
        self.assertTrue(usage["calendar"]["from"].startswith("2026-01-01"))
        self.assertIn("web-chat", usage["cost"]["unknown_for"])

    def test_commit_must_be_published(self):
        self.git("commit", "-q", "--allow-empty", "-m", "feat: local\n\nManual-Edit: true")
        with self.assertRaisesRegex(SystemExit, "origin/main"):
            self.archive("HEAD")

    def test_final_archive_requires_finished_sessions_and_outcomes(self):
        self.assertEqual(self.archive("--final"), 1)
        self.assertFalse(self.target.exists())
        self.register(SID, {"ts": sessions.now(), "event": "SessionStart"},
                      {"ts": sessions.now(), "event": "SessionEnd"})
        write_jsonl(self.data / "notes.jsonl", [{"session_id": s, "outcome": "готово"}
                                                for s in (SID, "abc")])
        # Прошлый сбой хука не исправить, он описан в архиве и не мешает.
        write_jsonl(self.data / "hook-errors.jsonl", [{"error": "x"}])
        self.assertEqual(self.archive("--final"), 0)

    def test_final_archive_ends_manual_session_at_build_time(self):
        self.register(SID, {"ts": sessions.now(), "event": "SessionStart"},
                      {"ts": sessions.now(), "event": "SessionEnd"})
        write_jsonl(self.data / "notes.jsonl", [{"session_id": s, "outcome": "готово"}
                                                for s in (SID, "abc")])
        write_jsonl(self.data / "manual-sessions.jsonl", [{
            "id": "web-chat", "tool": "веб-чат", "started_at": "2025-12-31T23:00:00+00:00",
            "task": "советы", "outcome": "без кода"}])
        self.assertEqual(self.archive(), 0)
        chat = next(r for r in json.loads(self.contents()["registry.json"])["sessions"]
                    if r["id"] == "web-chat")
        self.assertIsNone(chat["ended_at"])  # черновой архив ничего не дописывает
        self.assertEqual(self.archive("--final"), 0)
        files = self.contents()
        registry = json.loads(files["registry.json"])
        chat = next(r for r in registry["sessions"] if r["id"] == "web-chat")
        built = json.loads(files["usage.json"])["calendar"]["to"]
        self.assertEqual((chat["ended_at"], chat["status"]), (built, "ended"))
        self.assertIn("сведения внесены вручную", chat["ended_at_source"])
        self.assertEqual(chat["capture"], "manual")
        self.assertIn("время сборки архива", files["README.md"])
