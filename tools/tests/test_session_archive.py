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
PRIVATE = (TOKEN, MAIL, "MIIabc", HOME, "-Users-ivan", "тайный ход мысли", "podpis", "acc-1",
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
        (results / "big.txt").write_text(f"{HOME}/x {TOKEN}", encoding="utf-8")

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
                toolUseResult={f"{HOME}/a.txt": "noreply@anthropic.com"},
                message={"content": [{"type": "tool_result", "tool_use_id": "t1",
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
            for secret in (*PRIVATE, "xyz123", "pw" * 4):
                self.assertNotIn(secret.lower(), text.lower(), name)
        self.assertIn("noreply@anthropic.com", files[f"transcripts/{SID}.jsonl"])
        counted = json.loads(files["redaction.json"])
        for rule in ("token", "email", "private_key", "header", "url_password", "thinking",
                     "private_term", "home_path", "service_field"):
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
        self.assertTrue(approval["command"].startswith("cd /home/user/"))
        self.assertEqual(len(actions["manual_commits"]), 1)
        self.assertEqual(json.loads(files["usage.json"])["cost"]["amount"], 0.5)

    def test_source_transcripts_are_not_changed(self):
        before = {p: p.read_bytes() for p in self.projects.rglob("*") if p.is_file()}
        self.archive()
        self.assertEqual(before, {p: p.read_bytes() for p in self.projects.rglob("*")
                                  if p.is_file()})

    def test_finding_leaves_no_archive(self):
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
        self.assertEqual(self.archive("--final"), 0)
