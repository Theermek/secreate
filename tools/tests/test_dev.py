"""Команды ./dev с настоящим git и подставным gh."""
import shutil
import subprocess
import unittest

from test_sessions import ROOT, TempCase

# Печатает подсказку в stderr, как настоящий gh, и список PR из переменной.
FAKE_GH = """#!/bin/sh
cat >&2 <<'TEXT'
hint: if you need to wait for this pull request, use this instead of polling:
    gh event listen --resource x
  - It prints the first event
TEXT
if [ -n "${FAKE_GH_ERROR:-}" ]; then
    echo "$FAKE_GH_ERROR" >&2
    exit 4
fi
printf '%s' "${FAKE_DEPENDENTS:-}"
"""


class DropBranchTest(TempCase):
    def setUp(self):
        super().setUp()
        self.git("config", "core.hooksPath", "/dev/null")
        tools = self.tmp / "bin"
        tools.mkdir()
        (tools / "gh").write_text(FAKE_GH)
        (tools / "gh").chmod(0o755)
        self.env["PATH"] = f"{tools}:{self.env['PATH']}"
        shutil.copy(ROOT / "dev", self.repo / "dev")
        self.git("add", "dev")
        self.git("commit", "-q", "-m", "chore: first")
        self.git("init", "-q", "--bare", str(self.tmp / "origin.git"))
        self.git("remote", "add", "origin", str(self.tmp / "origin.git"))
        self.git("switch", "-q", "-c", "topic")
        self.git("commit", "-q", "--allow-empty", "-m", "feat: a")
        self.git("push", "-q", "origin", "main", "topic")
        self.git("switch", "-q", "main")

    def merge_topic(self):
        self.git("merge", "-q", "--no-ff", "topic", "-m", "Merge")
        self.git("push", "-q", "origin", "main")

    def drop(self, branch="topic", **env):
        return subprocess.run(["./dev", "drop", branch], cwd=self.repo,
                              env={**self.env, **env}, capture_output=True, text=True)

    def remote_branches(self):
        return self.git("ls-remote", "--heads", "origin").stdout

    def test_merged_branch_is_removed_everywhere(self):
        self.merge_topic()
        result = self.drop()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("topic", self.remote_branches())
        self.assertNotIn("topic", self.git("branch").stdout)

    def test_branch_with_dependent_pr_is_kept_with_warning(self):
        self.merge_topic()
        result = self.drop(FAKE_DEPENDENTS="#5")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("#5", result.stderr)
        self.assertIn("topic", self.remote_branches())
        self.assertIn("topic", self.git("branch").stdout)

    def test_unknown_dependents_keep_branch(self):
        self.merge_topic()
        result = self.drop(FAKE_GH_ERROR="error connecting to api.github.com")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("topic", self.remote_branches())

    def test_unmerged_branch_is_kept_even_without_local_copy(self):
        # Без локальной копии git branch -d уже не подстрахует.
        self.git("branch", "-D", "topic")
        result = self.drop()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("не влита", result.stderr)
        self.assertIn("topic", self.remote_branches())

    def test_merged_branch_without_local_copy_is_removed(self):
        self.merge_topic()
        self.git("branch", "-D", "topic")
        self.assertEqual(self.drop().returncode, 0)
        self.assertNotIn("topic", self.remote_branches())

    def test_branch_absent_on_github_is_explained(self):
        self.merge_topic()
        self.git("push", "-q", "origin", "--delete", "topic")
        result = self.drop()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("нет на GitHub", result.stderr)
        self.assertNotIn("fatal", result.stderr)

    def test_main_is_refused_by_name(self):
        self.git("switch", "-q", "topic")
        result = self.drop("main")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("main не удаляется", result.stderr)

    def test_gh_hints_are_hidden_but_errors_are_not(self):
        self.merge_topic()
        self.assertEqual(self.drop().stderr, "")
        failed = self.drop(FAKE_GH_ERROR="error connecting to api.github.com")
        self.assertEqual(failed.stderr, "error connecting to api.github.com\n")


if __name__ == "__main__":
    unittest.main()
