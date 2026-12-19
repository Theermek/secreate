import subprocess
import tempfile
import unittest
from pathlib import Path

from test_sessions import OTHER, ROOT, SID, TempCase

NOREPLY = "1+user@users.noreply.github.com"


class CommitMessageTest(unittest.TestCase):
    def accepted(self, message):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "message"
            path.write_text(message, encoding="utf-8")
            result = subprocess.run([str(ROOT / ".githooks/commit-msg"), str(path)],
                                    cwd=folder, capture_output=True)
        return result.returncode == 0

    def test_conventional_messages_pass(self):
        for message in ("feat: add x\n", "fix(web): y\n\nbody\n", "refactor(api)!: z\n",
                        "# comment\nchore: after comment\n"):
            self.assertTrue(self.accepted(message), message)

    def test_other_messages_are_rejected(self):
        for message in ("add x\n", "feat add x\n", "Feat: x\n", "feat:x\n", "feat: \n",
                        "feature: x\n", "feat: x\nno blank line\n", "Merge branch x\n",
                        "feat: " + "x" * 100 + "\n", "\n"):
            self.assertFalse(self.accepted(message), message)


class PreCommitTest(TempCase):
    def setUp(self):
        super().setUp()
        self.git("config", "user.email", NOREPLY)
        # Вместо ./dev check: проходит всегда, проверяется только сам хук.
        dev = Path(self.repo) / "dev"
        dev.write_text("#!/bin/sh\n", encoding="utf-8")
        dev.chmod(0o755)
        self.file = Path(self.repo) / "file.txt"
        self.file.write_text("старое\n", encoding="utf-8")
        self.git("add", "file.txt")

    def hook(self):
        return subprocess.run([str(ROOT / ".githooks/pre-commit")], cwd=self.repo,
                              env=self.env, capture_output=True, text=True)

    def test_file_changed_after_add_stops_commit(self):
        self.file.write_text("исправлено\n", encoding="utf-8")
        result = self.hook()
        self.assertEqual(result.returncode, 1)
        self.assertIn("file.txt", result.stderr)
        self.git("add", "file.txt")
        self.assertEqual(self.hook().returncode, 0)

    def test_unrelated_unstaged_change_does_not_stop_commit(self):
        self.git("add", "dev")
        self.git("-c", "core.hooksPath=/dev/null", "commit", "-q", "-m", "feat: a")
        self.file.write_text("не для этого коммита\n", encoding="utf-8")
        other = Path(self.repo) / "other.txt"
        other.write_text("x\n", encoding="utf-8")
        self.git("add", "other.txt")
        result = self.hook()
        self.assertEqual(result.returncode, 0, result.stderr)


class CheckCommitsTest(TempCase):
    def setUp(self):
        super().setUp()
        self.git("config", "user.email", NOREPLY)
        self.git("config", "core.hooksPath", "/dev/null")

    def commit(self, message=f"feat: a\n\nClaude-Session: {SID}", **env):
        self.git("commit", "-q", "--allow-empty", "-m", message, **env)

    def check(self):
        return subprocess.run([str(ROOT / "tools/check-commits.sh"), "HEAD"], cwd=self.repo,
                              env=self.env, capture_output=True, text=True)

    def assertProblem(self, text):
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(text, result.stderr)
        return result

    def test_good_history_passes(self):
        self.commit()
        self.commit("docs: b\n\nManual-Edit: true\nCo-Authored-By: C <noreply@anthropic.com>")
        self.git("switch", "-q", "-c", "side", "HEAD~1")
        self.commit(f"fix: c\n\nClaude-Session: {OTHER}")
        self.git("merge", "-q", "--no-ff", "main",
                 "-m", f"Merge pull request #1: x\n\nClaude-Session: {SID}")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_or_malformed_trailer_is_found(self):
        self.commit("feat: a")
        self.assertProblem("нет трейлера")
        self.commit("feat: a\n\nClaude-Session: unknown")
        self.assertProblem("нет трейлера")

    def test_wrong_format_is_found_in_older_commits(self):
        self.commit(f"wrong\n\nClaude-Session: {SID}")
        self.commit()
        self.assertProblem("неверный формат")

    def test_personal_email_is_found_and_not_printed(self):
        personal = "someone@example.com"
        for env in ({"GIT_AUTHOR_EMAIL": personal}, {"GIT_COMMITTER_EMAIL": personal}):
            self.git("update-ref", "-d", "HEAD")
            self.commit(**env)
            result = self.assertProblem("личная почта")
            self.assertNotIn(personal, result.stdout + result.stderr)
        self.git("update-ref", "-d", "HEAD")
        self.commit(f"feat: a\n\nask {personal}\n\nClaude-Session: {SID}")
        self.assertProblem("личная почта")

    def test_personal_email_in_merge_commit_is_found(self):
        self.commit()
        self.git("switch", "-q", "-c", "side")
        self.commit()
        self.git("switch", "-q", "main")
        self.git("merge", "-q", "--no-ff", "side", "-m", f"Merge x\n\nClaude-Session: {SID}",
                 GIT_AUTHOR_EMAIL="someone@example.com")
        self.assertProblem("личная почта")


if __name__ == "__main__":
    unittest.main()
