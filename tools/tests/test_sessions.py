import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import sessions  # noqa: E402

SID = "11111111-1111-4111-8111-111111111111"
OTHER = "22222222-2222-4222-8222-222222222222"


def write_jsonl(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")


def assistant(message_id, at, output, tool=None):
    content = [{"type": "tool_use", "id": f"t-{message_id}", "name": tool}] if tool else []
    return {"type": "assistant", "timestamp": at, "version": "2.1.0", "gitBranch": "main",
            "message": {"id": message_id, "model": "claude-haiku-5-5", "content": content,
                        "usage": {"input_tokens": 1, "output_tokens": output}}}


class TempCase(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name).resolve()
        self.data = self.tmp / "data"
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        self.env = {k: v for k, v in os.environ.items()
                    if not k.startswith(("CLAUDE", "SECREATE", "GIT_"))}
        self.env["SECREATE_SESSIONS_DIR"] = str(self.data)
        self.git("init", "-q", "-b", "main")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.com")
        # Без pre-commit: он запускает эти же тесты.
        hooks = self.tmp / "hooks"
        hooks.mkdir()
        for name in ("prepare-commit-msg", "commit-msg"):
            (hooks / name).symlink_to(ROOT / ".githooks" / name)
        self.git("config", "core.hooksPath", str(hooks))

    def git(self, *args, check=True, **env):
        return subprocess.run(["git", *args], cwd=self.repo, env={**self.env, **env},
                              capture_output=True, text=True, check=check)

    def register(self, session_id, *events):
        rows = events or ({"ts": sessions.now(), "event": "SessionStart"},)
        write_jsonl(self.data / "events" / f"{session_id}.jsonl", rows)


class CommitTrailerTest(TempCase):
    def commit(self, *args, check=True, **env):
        return self.git("commit", "-q", "--allow-empty", "-m", "chore: x", *args,
                        check=check, **env)

    def body(self):
        return self.git("log", "-1", "--format=%B").stdout

    def test_without_session_variable_commit_is_manual(self):
        self.commit()
        self.assertIn("Manual-Edit: true", self.body())
        self.assertNotIn("Claude-Session", self.body())

    def test_registered_session_gets_trailer(self):
        self.register(SID)
        self.commit(CLAUDE_CODE_SESSION_ID=SID)
        self.assertIn(f"Claude-Session: {SID}", self.body())
        self.assertNotIn("Manual-Edit", self.body())

    def test_unregistered_session_blocks_commit_even_with_no_verify(self):
        for flags in ((), ("--no-verify",)):
            result = self.commit(*flags, check=False, CLAUDE_CODE_SESSION_ID=SID)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("нет в реестре", result.stderr)
        self.assertNotEqual(self.git("rev-parse", "HEAD", check=False).returncode, 0)

    def test_amend_does_not_duplicate_and_keeps_both_authors(self):
        self.register(SID)
        self.commit(CLAUDE_CODE_SESSION_ID=SID)
        self.git("commit", "-q", "--amend", "--no-edit", "--allow-empty",
                 CLAUDE_CODE_SESSION_ID=SID)
        self.assertEqual(self.body().count("Claude-Session"), 1)
        self.git("commit", "-q", "--amend", "--no-edit", "--allow-empty")
        self.assertIn("Claude-Session", self.body())
        self.assertIn("Manual-Edit: true", self.body())

    def test_merge_commit_keeps_subject_and_trailer_apart(self):
        # При слиянии git отдаёт хуку сообщение без перевода строки в конце.
        self.register(SID)
        self.commit()
        for number, message in enumerate(([], ["-m", "Merge main", "-m", "Why"])):
            self.git("switch", "-q", "-c", f"side{number}")
            self.commit("-m", "side")
            self.git("switch", "-q", "main")
            self.commit("-m", "main")
            self.git("merge", "-q", "--no-edit", *message, f"side{number}",
                     CLAUDE_CODE_SESSION_ID=SID)
            parents, subject, trailer = self.git(
                "log", "-1", "--format=%p%n%s%n%(trailers:key=Claude-Session,valueonly)",
            ).stdout.splitlines()[:3]
            self.assertEqual(len(parents.split()), 2)
            self.assertNotIn("Claude-Session", subject)
            self.assertEqual(trailer, SID)

    def test_registry_is_shared_between_worktrees(self):
        env = {"CLAUDE_CODE_SESSION_ID": SID, "SECREATE_SESSIONS_DIR": ""}
        write_jsonl(self.tmp / "secreate-sessions/events" / f"{SID}.jsonl", [{"event": "Stop"}])
        self.commit(**env)
        self.git("worktree", "add", "-q", "-b", "track", str(self.tmp / "wt/track"))
        self.git("-C", str(self.tmp / "wt/track"), "commit", "-q", "--allow-empty",
                 "-m", "chore: y", **env)
        self.assertIn(SID, self.git("log", "-1", "--format=%B", "track").stdout)


class HookTest(TempCase):
    def run_hook(self, text, **env):
        return subprocess.run([sys.executable, str(ROOT / "tools/sessions.py"), "hook"],
                              input=text, env={**self.env, **env},
                              capture_output=True, text=True)

    def test_event_has_metadata_but_no_content(self):
        payload = {"session_id": SID, "hook_event_name": "PostToolUse", "tool_name": "Bash",
                   "tool_input": {"command": "SECRET"}, "tool_response": "SECRET",
                   "prompt": "SECRET", "error": "SECRET"}
        self.assertEqual(self.run_hook(json.dumps(payload), CLAUDE_PID="42").returncode, 0)
        text = (self.data / "events" / f"{SID}.jsonl").read_text()
        event = json.loads(text)
        self.assertEqual((event["tool_name"], event["pid"]), ("Bash", 42))
        self.assertNotIn("SECRET", text)
        self.assertRegex(event["ts"], r"[+-]\d\d:\d\d$")

    def test_test_session_is_labelled_at_start(self):
        payload = {"session_id": SID, "hook_event_name": "SessionStart", "source": "startup"}
        self.run_hook(json.dumps(payload), SECREATE_SESSION_KIND="test",
                      SECREATE_SESSION_TASK="2")
        event = json.loads((self.data / "events" / f"{SID}.jsonl").read_text())
        self.assertEqual((event["kind"], event["task"]), ("test", "2"))

    def test_broken_input_never_fails_but_is_logged(self):
        bad_id = json.dumps({"session_id": "../../escape", "hook_event_name": "Stop"})
        for text in ("not json", "{}", bad_id):
            result = self.run_hook(text)
            self.assertEqual((result.returncode, result.stdout), (0, ""))
        self.assertEqual(len(sessions.read_lines(self.data / "hook-errors.jsonl")), 3)
        self.assertFalse((self.data / "events").exists())


class BuildTest(TempCase):
    def setUp(self):
        super().setUp()
        self.projects = self.tmp / "projects"
        self.slug = self.projects / sessions.re.sub(r"[^A-Za-z0-9]", "-", str(self.repo))
        self.git("commit", "-q", "--allow-empty", "-m", "chore: first")

    def transcript(self, session_id=SID, folder=None):
        path = (folder or self.slug) / f"{session_id}.jsonl"
        write_jsonl(path, [
            {"type": "user", "timestamp": "2026-01-01T00:00:00.000Z", "origin": {"kind": "human"},
             "message": {"content": "hi"}},
            assistant("m1", "2026-01-01T00:00:05.000Z", 10, "Bash"),
            assistant("m1", "2026-01-01T00:00:05.000Z", 10),
            assistant("m2", "2026-01-01T00:00:09.000Z", 5),
        ])
        return path

    def build(self, alive=False):
        registry = sessions.build_registry(self.data, self.projects, self.repo, lambda pid: alive)
        return registry, {s["id"]: s for s in registry["sessions"]}

    def test_backfill_counts_each_message_once(self):
        self.transcript()
        _, found = self.build()
        session = found[SID]
        self.assertEqual(session["capture"], "backfill")
        self.assertEqual(session["tokens"]["output"], 15)
        self.assertEqual(session["tool_calls"], {"Bash": 1})
        self.assertEqual([a["kind"] for a in session["human_actions"]], ["message"])
        self.assertEqual(session["models"], ["claude-haiku-5-5"])
        self.assertIsNone(session["cost"])
        self.assertRegex(session["started_at"], r"[+-]\d\d:\d\d$")

    def test_subagent_links_to_parent_and_inherits_kind(self):
        path = self.transcript()
        child = path.parent / SID / "subagents" / "agent-abc.jsonl"
        write_jsonl(child, [assistant("c1", "2026-01-01T00:00:06.000Z", 7)])
        child.with_suffix(".meta.json").write_text('{"agentType": "Explore", "description": "d"}')
        self.register(SID, {"ts": sessions.now(), "event": "SessionStart", "kind": "test"},
                      {"ts": sessions.now(), "event": "SubagentStop", "agent_id": "abc"})
        _, found = self.build()
        agent = found["abc"]
        self.assertEqual((agent["parent_id"], agent["kind"], agent["status"], agent["task"]),
                         (SID, "test", "ended", "d"))
        self.assertEqual(found[SID]["tokens"]["output"], 15)

    def subagent(self, agent_id, *rows):
        """Журнал сабагента в настоящей форме: сначала идут копии прошлых
        сообщений пользователя из родительской сессии с исходным временем."""
        inherited = [
            {"type": "attachment", "timestamp": at, "isSidechain": True, "agentId": agent_id,
             "attachment": {"type": "queued_command", "origin": {"kind": "unclassified"}}}
            for at in ("2025-12-31T23:00:00.000Z", "2025-12-31T23:30:00.000Z")]
        path = self.slug / SID / "subagents" / f"agent-{agent_id}.jsonl"
        write_jsonl(path, [*inherited, *rows])

    def test_subagent_time_ignores_messages_inherited_from_parent(self):
        self.transcript()
        for agent_id, start, end in (("one", "00:01:00", "00:01:20"),
                                     ("two", "00:02:00", "00:02:05")):
            self.subagent(agent_id,
                          {"type": "user", "timestamp": f"2026-01-01T{start}.000Z",
                           "message": {"content": "do"}},
                          assistant(agent_id, f"2026-01-01T{end}.000Z", 1))
        _, found = self.build()
        for agent_id, start, seconds in (("one", "00:01:00", 20), ("two", "00:02:00", 5)):
            agent = found[agent_id]
            self.assertEqual(agent["started_at"],
                             sessions.local_time(f"2026-01-01T{start}.000Z"))
            self.assertEqual(agent["active_ms"], seconds * 1000)
            self.assertEqual(agent["human_actions"], [])

    def test_resumed_subagent_has_runs_without_idle_time(self):
        self.transcript()
        self.subagent("abc",
                      {"type": "user", "timestamp": "2026-01-01T00:01:00.000Z",
                       "message": {"content": "do"}},
                      assistant("c1", "2026-01-01T00:05:10.000Z", 1))
        events = [("SubagentStart", "00:01:00"), ("SubagentStop", "00:01:30"),
                  ("SubagentStart", "00:05:00"), ("SubagentStop", "00:05:10")]
        self.register(SID, *({"ts": f"2026-01-01T{at}.000+00:00", "event": event,
                              "agent_id": "abc", "agent_type": "x"} for event, at in events))
        registry, found = self.build()
        self.assertEqual(len(found["abc"]["runs"]), 2)
        self.assertEqual(found["abc"]["active_ms"], 40_000)
        self.assertEqual(found["abc"]["status"], "ended")
        self.assertEqual(registry["problems"]["time_conflicts"], [])

    def agent_with_events(self, *events, hooks_from="00:00:00"):
        """В журнале два отрезка: 01:00–01:30 и 05:00–05:10. События задаёт тест."""
        self.transcript()
        self.subagent("abc", *(
            row for number, (start, end) in enumerate((("01:00", "01:30"), ("05:00", "05:10")))
            for row in ({"type": "user", "timestamp": f"2026-01-01T00:{start}.000Z",
                         "message": {"content": "do"}},
                        assistant(f"c{number}", f"2026-01-01T00:{end}.000Z", 1))))
        rows = [{"ts": f"2026-01-01T{hooks_from}.000+00:00", "event": "Stop"}]
        rows += [{"ts": f"2026-01-01T{at}.000+00:00", "event": f"Subagent{kind}",
                  "agent_id": "abc", "agent_type": "x"} for kind, at in events]
        self.register(SID, *rows)
        registry, found = self.build()
        return found["abc"], registry["problems"]["time_conflicts"]

    def test_subagent_still_running_after_resume_has_no_end(self):
        agent, conflicts = self.agent_with_events(
            ("Start", "00:01:00"), ("Stop", "00:01:30"), ("Start", "00:05:00"))
        self.assertEqual((agent["status"], agent["ended_at"], agent["active_ms"], conflicts),
                         ("unknown", None, None, []))

    def test_missing_hook_event_is_restored_from_journal(self):
        # Второй случай настоящий: Claude Code продолжает сабагента без Start.
        for events in ((("Start", "00:01:00"), ("Start", "00:05:00"), ("Stop", "00:05:10")),
                       (("Start", "00:01:00"), ("Stop", "00:01:30"), ("Stop", "00:05:10"))):
            agent, conflicts = self.agent_with_events(*events)
            self.assertEqual((len(agent["runs"]), agent["active_ms"], conflicts),
                             (2, 40_000, []), events)

    def test_boundary_missing_everywhere_is_reported_not_guessed(self):
        agent, conflicts = self.agent_with_events(
            ("Start", "00:01:00"), ("Start", "00:01:20"), ("Stop", "00:05:10"))
        self.assertEqual((agent["active_ms"], conflicts), (None, ["abc"]))

    def test_subagent_started_before_hooks_keeps_first_run(self):
        agent, conflicts = self.agent_with_events(
            ("Start", "00:05:00"), ("Stop", "00:05:10"), hooks_from="00:04:00")
        self.assertEqual((len(agent["runs"]), agent["active_ms"], conflicts), (2, 40_000, []))
        agent, conflicts = self.agent_with_events(("Stop", "00:05:10"), hooks_from="00:04:00")
        self.assertEqual((agent["active_ms"], conflicts), (250_000, []))

    def test_parent_set_by_hand_may_start_later(self):
        self.transcript()
        later = self.slug / f"{OTHER}.jsonl"
        write_jsonl(later, [assistant("z", "2026-02-01T00:00:00.000Z", 1)])
        self.subagent("abc", assistant("c1", "2026-01-01T00:00:06.000Z", 1))
        write_jsonl(self.data / "notes.jsonl", [{"session_id": SID, "parent": OTHER},
                                                {"session_id": "abc", "parent": OTHER}])
        self.assertEqual(self.build()[0]["problems"]["time_conflicts"], [])
        write_jsonl(self.data / "notes.jsonl", [{"session_id": "abc", "parent": "missing"}])
        self.assertEqual(self.build()[1]["abc"]["parent_id"], "missing")

    def test_subagent_continued_without_start_is_not_finished(self):
        agent, conflicts = self.agent_with_events(("Start", "00:01:00"), ("Stop", "00:01:30"))
        self.assertEqual((agent["status"], len(agent["runs"]), agent["active_ms"], conflicts),
                         ("unknown", 2, None, []))

    def test_subagent_start_as_first_hook_event_is_one_run(self):
        self.transcript()
        self.subagent("abc", assistant("c1", "2026-01-01T00:01:00.000Z", 1),
                      assistant("c2", "2026-01-01T00:01:10.000Z", 1))
        self.register(SID, *({"ts": f"2026-01-01T00:{at}+00:00", "event": event,
                              "agent_id": "abc", "agent_type": "x"}
                             for event, at in (("SubagentStart", "01:00.050"),
                                               ("SubagentStop", "01:10.050"))))
        registry, found = self.build()
        self.assertEqual((found["abc"]["active_ms"], registry["problems"]["time_conflicts"]),
                         (10_000, []))

    def test_journal_time_that_contradicts_hooks_is_reported(self):
        self.transcript()
        self.subagent("abc", assistant("c1", "2026-01-01T00:01:00.000Z", 1))
        self.register(SID, {"ts": "2026-01-01T00:00:00.000+00:00", "event": "SessionStart"},
                      {"ts": "2026-01-01T00:12:00.000+00:00", "event": "SubagentStart",
                       "agent_id": "abc", "agent_type": "x"})
        registry, found = self.build()
        self.assertEqual(registry["problems"]["time_conflicts"], ["abc"])
        self.assertEqual(found["abc"]["status"], "unknown")

    def test_every_kind_of_human_action_is_counted(self):
        def call(tool_id, name):
            return {"type": "assistant", "message": {"id": tool_id, "content": [
                {"type": "tool_use", "id": tool_id, "name": name}]}}

        def result(tool_id, error=False, **extra):
            return {"type": "user", "message": {"content": [
                {"type": "tool_result", "tool_use_id": tool_id, "is_error": error}]}, **extra}

        def decided(source):
            return {"decision": "accept", "source": source}

        def queued(kind):
            return {"type": "attachment", "attachment": {"type": "queued_command",
                                                         "origin": {"kind": kind}}}

        write_jsonl(self.slug / f"{SID}.jsonl", [
            {"type": "user", "origin": {"kind": "human"}, "message": {"content": "hi"}},
            call("q", "AskUserQuestion"),
            result("q", permissionDecision=decided("user_temporary")),
            call("p1", "ExitPlanMode"), result("p1", True, toolDenialKind="user-rejected"),
            call("p2", "ExitPlanMode"),
            result("p2", permissionDecision=decided("user_temporary")),
            {"type": "user", "message": {"content": "<bash-input>ls</bash-input>"}},
            {"type": "user", "message": {"content": "<bash-stdout>x</bash-stdout>"}},
            call("b1", "Bash"), result("b1", True, toolDenialKind="user-rejected"),
            call("b2", "Bash"), result("b2", True),
            # Разрешение по настройкам человек не давал, «один раз» — давал.
            call("b3", "Bash"), result("b3", permissionDecision=decided("config")),
            call("b4", "Bash"), result("b4", permissionDecision=decided("user_temporary")),
            call("b5", "Bash"), result("b5", True, permissionDecision=decided("user_temporary")),
            queued("human"), queued("task-notification"),
        ])
        actions = self.build()[1][SID]["human_actions"]
        self.assertEqual([a["kind"] for a in actions],
                         ["message", "answer", "plan_rejected", "plan_approved",
                          "shell_command", "tool_rejected", "tool_approved", "tool_approved",
                          "message"])

    def test_agents_known_only_from_events_are_not_lost(self):
        self.transcript()
        self.register(
            SID, {"ts": sessions.now(), "event": "SessionStart"},
            {"ts": sessions.now(), "event": "SubagentStop", "agent_id": "int", "agent_type": ""},
            {"ts": sessions.now(), "event": "SubagentStart", "agent_id": "lost",
             "agent_type": "Explore"})
        write_jsonl(self.data / "notes.jsonl", [{"session_id": "lost", "outcome": "неизвестен"}])
        registry, found = self.build()
        calls = registry["internal_calls"]["calls"]
        self.assertEqual([(c["id"], c["parent_id"]) for c in calls], [("int", SID)])
        self.assertNotIn("int", found)
        self.assertEqual(found["lost"]["type"], "subagent")
        self.assertEqual(found["lost"]["outcome"], "неизвестен")
        self.assertEqual(registry["problems"]["subagents_without_transcript"], ["lost"])

    def test_cost_is_cumulative_and_marked_incomplete_after_more_work(self):
        path = self.transcript()
        rows = sessions.read_lines(path)

        def state(amount):
            return {"type": "cost-state", "totalCostUSD": amount,
                    "modelUsage": {"claude-haiku-5-5": {"costUSD": amount}}}
        write_jsonl(path, [*rows[:2], state(0.1), *rows[2:], state(0.25)])
        cost = self.build()[1][SID]["cost"]
        self.assertEqual((cost["amount"], cost["currency"], cost["complete"]), (0.25, "USD", True))
        write_jsonl(path, [*rows, state(0.25), assistant("m3", "2026-01-01T00:01:00.000Z", 1)])
        cost = self.build()[1][SID]["cost"]
        self.assertEqual((cost["amount"], cost["complete"]), (0.25, False))
        self.assertEqual(cost["covers_until"], sessions.local_time("2026-01-01T00:00:09.000Z"))

    def test_run_before_hooks_is_restored_from_transcript(self):
        self.transcript()
        self.register(SID, {"ts": "2026-01-01T00:00:07.000+00:00", "event": "Stop"},
                      {"ts": "2026-01-01T00:00:10.000+00:00", "event": "SessionEnd"},
                      {"ts": "2026-01-01T00:05:00.000+00:00", "event": "SessionStart",
                       "source": "resume"})
        runs = self.build()[1][SID]["runs"]
        self.assertEqual([r["source"] for r in runs], ["transcript", "resume"])
        self.assertEqual(runs[0]["started_at"], sessions.local_time("2026-01-01T00:00:00.000Z"))
        self.assertEqual(runs[0]["ended_at"], "2026-01-01T00:00:10.000+00:00")

    def test_subagent_outcome_comes_from_its_report_unless_noted(self):
        self.transcript()
        report = {"type": "assistant", "timestamp": "2026-01-01T00:00:08.000Z", "message": {
            "id": "c2", "content": [{"type": "tool_use", "id": "t", "name": "SubagentHandback",
                                     "input": {"message": "Вердикт:\nвсё хорошо"}}]}}
        self.subagent("abc", assistant("c1", "2026-01-01T00:00:06.000Z", 7), report)
        agent = self.build()[1]["abc"]
        self.assertEqual((agent["outcome"], agent["outcome_source"]),
                         ("Вердикт: всё хорошо", "report"))
        write_jsonl(self.data / "notes.jsonl", [{"session_id": "abc", "outcome": "принято"}])
        agent = self.build()[1]["abc"]
        self.assertEqual((agent["outcome"], agent["outcome_source"]), ("принято", "note"))

    def test_interrupted_subagent_has_no_invented_outcome(self):
        self.transcript()
        said = {"type": "assistant", "timestamp": "2026-01-01T00:00:08.000Z", "message": {
            "id": "c1", "content": [{"type": "text", "text": "Сейчас посмотрю файл"}]}}
        self.subagent("abc", said)
        registry, found = self.build()
        self.assertIsNone(found["abc"]["outcome"])
        self.assertIn("abc", registry["problems"]["sessions_without_outcome"])
        meta = self.slug / SID / "subagents/agent-abc.meta.json"
        meta.write_text('{"finished": true}')
        agent = self.build()[1]["abc"]
        self.assertEqual((agent["outcome"], agent["outcome_source"]),
                         ("Сейчас посмотрю файл", "last_message"))

    def test_long_outcome_is_cut_between_words(self):
        stats = sessions.transcript_stats(self.tmp / "нет")
        stats["report"] = "а" * 290 + " someone@private.test и дальше"
        outcome = sessions.subagent_record("abc", SID, stats, [])["outcome"]
        self.assertEqual(outcome, "а" * 290 + " …")

    def test_committed_files_are_listed(self):
        self.transcript()
        self.register(SID)
        for name in ("a.txt", "имя.txt"):
            (self.repo / name).write_text("x")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "feat: files", CLAUDE_CODE_SESSION_ID=SID)
        self.assertEqual(self.build()[1][SID]["files_committed"], ["a.txt", "имя.txt"])

    def test_resumed_session_keeps_both_runs(self):
        self.transcript()
        events = [("SessionStart", {"source": "startup"}), ("SessionEnd", {"reason": "other"}),
                  ("SessionStart", {"source": "resume"}), ("SessionEnd", {"reason": "other"})]
        self.register(SID, *({"ts": sessions.now(), "event": e, "pid": 1, **f} for e, f in events))
        _, found = self.build()
        self.assertEqual([r["source"] for r in found[SID]["runs"]], ["startup", "resume"])
        self.assertTrue(all(r["ended_at"] for r in found[SID]["runs"]))
        self.assertEqual(found[SID]["status"], "ended")

    def test_session_without_end_is_active_or_interrupted(self):
        self.transcript()
        self.register(SID, {"ts": sessions.now(), "event": "SessionStart", "pid": 7})
        self.assertEqual(self.build(alive=True)[1][SID]["status"], "active")
        self.assertEqual(self.build(alive=False)[1][SID]["status"], "interrupted")

    def test_note_overrides_labels(self):
        self.transcript()
        self.transcript(OTHER)
        self.data.mkdir()
        (self.data / "registry.json").write_text(json.dumps(self.build()[0]))
        with mock.patch.dict(os.environ, {"SECREATE_SESSIONS_DIR": str(self.data)}):
            sessions.main(["note", SID[:8], "--task", "2", "--outcome", "done",
                           "--parent", OTHER[:8]])
            with self.assertRaises(SystemExit):
                sessions.main(["note", SID, "--parent", "typo"])
        session = self.build()[1][SID]
        self.assertEqual((session["task"], session["outcome"], session["parent_id"]),
                         ("2", "done", OTHER))

    def test_note_for_unknown_or_ambiguous_session_is_refused(self):
        self.data.mkdir()
        (self.data / "registry.json").write_text(
            json.dumps({"sessions": [{"id": "abc1"}, {"id": "abc2"}]}))
        with mock.patch.dict(os.environ, {"SECREATE_SESSIONS_DIR": str(self.data)}):
            for prefix in ("zzz", "abc"):
                with self.assertRaises(SystemExit):
                    sessions.main(["note", prefix, "--outcome", "done"])
        self.assertFalse((self.data / "notes.jsonl").exists())

    def test_commits_link_both_ways_and_problems_are_reported(self):
        self.transcript()
        self.register(SID)
        self.git("commit", "-q", "--allow-empty", "-m", "feat: a", CLAUDE_CODE_SESSION_ID=SID)
        sha = self.git("rev-parse", "HEAD").stdout.strip()
        self.git("-c", "core.hooksPath=/dev/null", "commit", "-q", "--allow-empty", "-m", "bare")
        bare = self.git("rev-parse", "HEAD").stdout.strip()
        self.git("-c", "core.hooksPath=/dev/null", "commit", "-q", "--allow-empty",
                 "-m", f"x\n\nClaude-Session: {OTHER}")
        unknown = self.git("rev-parse", "HEAD").stdout.strip()
        registry, found = self.build()
        self.assertEqual(found[SID]["commits"], [sha])
        by_sha = {c["sha"]: c for c in registry["commits"]}
        self.assertEqual(by_sha[sha]["sessions"], [SID])
        self.assertEqual(registry["problems"]["commits_without_trailer"], [bare])
        self.assertEqual(registry["problems"]["commits_with_unknown_session"], [unknown])

    def test_worktree_transcripts_are_found_and_foreign_are_not(self):
        base = self.slug.name
        self.transcript(SID, self.projects / f"{base}-wt-api")
        self.transcript(OTHER, self.projects / f"{base}-unrelated")
        self.assertEqual(set(self.build()[1]), {SID})

    def test_torn_last_line_is_skipped(self):
        with open(self.transcript(), "a") as out:
            out.write('{"type": "assis')
        self.assertEqual(self.build()[1][SID]["tokens"]["output"], 15)

    def test_manual_session_is_marked_and_invents_nothing(self):
        self.transcript()
        write_jsonl(self.data / "manual-sessions.jsonl", [{
            "id": "web-chat", "tool": "веб-чат", "models": ["claude-opus-5-5"],
            "started_at": "2025-12-31T23:00:00+00:00", "task": "советы", "outcome": "без кода"}])
        registry, found = self.build()
        chat = found["web-chat"]
        self.assertEqual(registry["sessions"][0]["id"], "web-chat")  # раньше агента
        self.assertEqual((chat["capture"], chat["outcome_source"], chat["status"]),
                         ("manual", "manual", "unknown"))
        for field in ("ended_at", "tokens", "active_ms", "cost", "transcript"):
            self.assertIsNone(chat[field], field)
        self.assertEqual(chat["commits"], [])
        self.assertNotIn("web-chat", registry["problems"]["sessions_without_outcome"])
        self.assertEqual(registry["problems"]["time_conflicts"], [])

    def test_manual_session_without_required_field_is_refused(self):
        write_jsonl(self.data / "manual-sessions.jsonl", [{"id": "web-chat", "tool": "чат"}])
        with self.assertRaisesRegex(SystemExit, "started_at"):
            self.build()

    def test_manual_session_time_needs_offset(self):
        for value in ("2026-12-19T12:11:00", "вчера"):
            write_jsonl(self.data / "manual-sessions.jsonl", [{
                "id": "web-chat", "tool": "чат", "started_at": value, "task": "т",
                "outcome": "и"}])
            with self.assertRaisesRegex(SystemExit, "со смещением"):
                self.build()

    def test_build_command_writes_registry(self):
        with mock.patch.dict(os.environ, {"SECREATE_SESSIONS_DIR": str(self.data),
                                          "CLAUDE_CONFIG_DIR": str(self.tmp)}), \
                mock.patch("sys.stdout", io.StringIO()):
            self.assertEqual(sessions.main(["build"]), 0)
        self.assertIn("sessions", json.loads((self.data / "registry.json").read_text()))


class SettingsTest(unittest.TestCase):
    def test_hook_command_survives_missing_script(self):
        settings = json.loads((ROOT / ".claude/settings.json").read_text())
        for event, groups in settings["hooks"].items():
            for hook in (h for g in groups for h in g["hooks"]):
                result = subprocess.run(["sh", "-c", hook["command"]], input="{}", text=True,
                                        capture_output=True,
                                        env={**os.environ, "CLAUDE_PROJECT_DIR": "/nonexistent"})
                self.assertEqual(result.returncode, 0, event)


if __name__ == "__main__":
    unittest.main()
