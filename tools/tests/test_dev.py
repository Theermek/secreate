"""Команды ./dev с настоящим git и подставным gh."""
import shutil
import socket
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


# Записывает вызовы. inspect находит том или образ, только если он назван
# в переменной.
FAKE_DOCKER = """#!/bin/sh
echo "[${COMPOSE_PROJECT_NAME:-}] $*" >>"$FAKE_LOG"
[ -z "${FAKE_ENV_LOG:-}" ] || echo "${APP_PORT:-unset} ${COMPOSE_FILE:-unset}" >>"$FAKE_ENV_LOG"
[ "$1" != ps ] || printf '%s' "${FAKE_DOCKER_PS:-}"
[ "$2" != inspect ] || case " ${FAKE_DOCKER_HAS:-} " in *" $3 "*) ;; *) exit 1 ;; esac
"""

FAKE_DF = """#!/bin/sh
echo header
echo "disk 0 0 $((${FAKE_FREE_GB:-50} * 1048576)) 0% /"
"""


class DevCase(TempCase):
    """Репозиторий с ./dev, удалённой копией и подставными gh, docker, df."""

    def setUp(self):
        super().setUp()
        self.git("config", "core.hooksPath", "/dev/null")
        tools = self.tmp / "bin"
        tools.mkdir()
        for name, text in (("gh", FAKE_GH), ("docker", FAKE_DOCKER), ("df", FAKE_DF)):
            (tools / name).write_text(text)
            (tools / name).chmod(0o755)
        self.log = self.tmp / "docker.log"
        self.env["PATH"] = f"{tools}:{self.env['PATH']}"
        self.env["FAKE_LOG"] = str(self.log)
        shutil.copy(ROOT / "dev", self.repo / "dev")
        (self.repo / ".gitignore").write_text(".env\n/docs/TASK.md\n")
        (self.repo / "docs").mkdir()
        (self.repo / "docs/decisions.md").write_text("x\n")
        self.git("add", "dev", ".gitignore", "docs")
        self.git("commit", "-q", "-m", "chore: first")
        self.git("init", "-q", "--bare", str(self.tmp / "origin.git"))
        self.git("remote", "add", "origin", str(self.tmp / "origin.git"))
        self.git("push", "-q", "origin", "main")

    def dev(self, *args, cwd=None, **env):
        return subprocess.run(["./dev", *args], cwd=cwd or self.repo,
                              env={**self.env, **env}, capture_output=True, text=True)


class WorktreeTest(DevCase):
    def setUp(self):
        super().setUp()
        (self.repo / "docs/TASK.md").write_text("задание\n")
        self.copies = self.tmp / "repo-wt"

    def add(self, branch="feat/one", **kwargs):
        result = self.dev("worktree", "add", branch, **kwargs)
        self.assertEqual(result.returncode, 0, result.stderr)
        return self.copies / branch.split("/")[1]

    def settings(self, copy):
        return dict(line.split("=") for line in (copy / ".env").read_text().splitlines())

    def test_copies_do_not_share_ports_or_names(self):
        first = self.add("feat/one")
        # Из другой копии результат тот же: всё считается от основной.
        second = self.add("fix/two", cwd=first)
        ports = [value for copy in (first, second)
                 for key, value in self.settings(copy).items() if key.endswith("_PORT")]
        self.assertEqual(len(set(ports)), 8)
        self.assertFalse({"8100", "8101", "8102", "8103"} & set(ports))
        names = {self.settings(copy)["COMPOSE_PROJECT_NAME"] for copy in (first, second)}
        self.assertEqual(names, {"secreate-one", "secreate-two"})
        self.assertEqual((second / "docs/TASK.md").read_text(), "задание\n")
        self.assertEqual(self.git("-C", str(second), "status", "--porcelain").stdout, "")

    def test_branch_starts_from_fresh_main_without_upstream(self):
        other = self.tmp / "other"
        self.git("clone", "-q", "-b", "main", str(self.tmp / "origin.git"), str(other))
        self.git("-C", str(other), "-c", "user.email=a@b.c", "-c", "user.name=A",
                 "commit", "-q", "--allow-empty", "-m", "feat: newer")
        self.git("-C", str(other), "push", "-q", "origin", "main")
        copy = self.add()
        self.assertIn("newer", self.git("-C", str(copy), "log", "-1", "--format=%s").stdout)
        upstream = self.git("config", "branch.feat/one.remote", check=False)
        self.assertEqual(upstream.stdout, "")

    def test_bad_names_are_refused(self):
        for branch in ("one", "feat/Верх", "feat/a/b", "feat/../x", "feat/verify", "feat/a-verify",
                       "feat/demo", "feat/a-demo", "feat/load", "feat/a-load"):
            self.assertNotEqual(self.dev("worktree", "add", branch).returncode, 0, branch)
        self.assertFalse(self.copies.exists())

    def test_low_disk_space_stops_new_copy(self):
        result = self.dev("worktree", "add", "feat/one", FAKE_FREE_GB="3")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("3 ГБ", result.stderr)
        self.assertFalse(self.copies.exists())

    def test_remove_stops_only_own_stack_and_keeps_data_and_branch(self):
        copy = self.add()
        # Имя проекта из окружения не должно увести команду к чужому стенду.
        result = self.dev("worktree", "remove", "one", COMPOSE_PROJECT_NAME="secreate",
                          COMPOSE_FILE="/other/compose.yaml", FAKE_DOCKER_HAS="secreate-one_postgres secreate-one-verify-app")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(copy.exists())
        self.assertIn("feat/one", self.git("branch").stdout)
        calls = self.log.read_text().splitlines()
        down = [call for call in calls if call.endswith(" down")]
        self.assertEqual(len(down), 1)
        self.assertIn(f"-p secreate-one -f {copy}/compose.yaml ", down[0])
        self.assertFalse([call for call in calls if " rm" in call or "-v" in call.split()])
        self.assertIn("docker volume rm secreate-one_postgres", result.stdout)
        self.assertIn("docker image rm secreate-one-verify-app\n", result.stdout)

    def test_remove_stops_demo_and_load_stacks_of_the_copy(self):
        copy = self.add()
        result = self.dev("worktree", "remove", "one", FAKE_DOCKER_PS="abc123")
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.log.read_text().splitlines()
        for mode in ("demo", "load"):
            self.assertTrue([c for c in calls if c.endswith(
                f"ps -aq --filter label=com.docker.compose.project=secreate-one-{mode}")], calls)
        down = [call for call in calls if call.endswith(" down")]
        self.assertEqual(len(down), 3)
        self.assertIn(f"-p secreate-one-demo -f {copy}/compose.yaml ", down[1])
        self.assertIn(f"-p secreate-one-load -f {copy}/compose.yaml ", down[2])

    def demo_stack(self, copy):
        functions = "/^env_value() {/,/^}/p;/^port_is_busy() {/,/^}/p;/^smoke() {/,/^}/p"
        script = f'set -eu; eval "$(sed -n \'{functions}\' dev)"; smoke demo'
        self.log.write_text("")
        return subprocess.run(["sh", "-c", script], cwd=copy, capture_output=True, text=True,
                              env={**self.env, "FAKE_ENV_LOG": str(self.tmp / "env.log")})

    def test_demo_stack_keeps_usual_ports_and_stays_running(self):
        copy = self.add()
        self.demo_stack(copy)
        calls = self.log.read_text().splitlines()
        self.assertEqual({call.split()[0] for call in calls}, {"[secreate-one-demo]"})
        # Единственный down — до сборки: пустые базы. После выхода стенд не гасится.
        self.assertEqual([call.split()[-1] for call in calls if call.endswith(" down")], ["down"])
        self.assertTrue(calls[0].endswith(" compose down"), calls)
        self.assertGreater(len(calls), 1)
        # Порты берёт compose из .env копии, команда их не подменяет.
        self.assertEqual(set((self.tmp / "env.log").read_text().splitlines()),
                         {"unset compose.yaml:ops/compose.demo.yaml"})

    def test_demo_stack_refuses_busy_ports(self):
        copy = self.add()
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", int(self.settings(copy)["APP_PORT"])))
            busy.listen()
            result = self.demo_stack(copy)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Порты стенда заняты", result.stderr)
        self.assertNotIn(" build", self.log.read_text())

    def test_copy_with_uncommitted_work_is_kept_running(self):
        copy = self.add()
        (copy / "new.txt").write_text("x")
        result = self.dev("worktree", "remove", "one")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("незакоммиченные", result.stderr)
        self.assertTrue((copy / "new.txt").exists())
        self.assertNotIn(" down", self.log.read_text())

    def test_copy_cannot_remove_itself(self):
        copy = self.add()
        result = self.dev("worktree", "remove", "one", cwd=copy)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(copy.exists())

    def test_only_listed_copies_can_be_removed(self):
        copy = self.add()
        (self.repo / ".env").write_text("COMPOSE_PROJECT_NAME=secreate\n")
        clone = self.copies / "clone"
        self.git("clone", "-q", str(self.tmp / "origin.git"), str(clone))
        for name in ("../repo", "clone", "missing"):
            result = self.dev("worktree", "remove", name, cwd=copy)
            self.assertNotEqual(result.returncode, 0, name)
        self.assertNotIn(" down", self.log.read_text())

    def test_copy_without_branch_is_kept(self):
        copy = self.add()
        self.git("-C", str(copy), "switch", "-q", "--detach")
        self.git("-C", str(copy), "commit", "-q", "--allow-empty", "-m", "feat: only here")
        result = self.dev("worktree", "remove", "one")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("не на ветке", result.stderr)
        self.assertTrue(copy.exists())

    def test_simultaneous_add_is_refused_and_lock_is_released(self):
        lock = self.repo / ".git/secreate-worktree.lock"
        lock.mkdir()
        self.assertNotEqual(self.dev("worktree", "add", "feat/one").returncode, 0)
        self.assertFalse(self.copies.exists())
        lock.rmdir()
        self.add()
        self.assertFalse(lock.exists())

    def test_busy_port_is_skipped(self):
        with socket.socket() as busy:
            # Порт может держать настоящий стенд или этот же тест в другой копии.
            # Тот тест скоро его отпустит, поэтому нужен свой, любой из четырёх.
            for port in range(8110, 8114):
                try:
                    busy.bind(("127.0.0.1", port))
                    busy.listen()
                    break
                except OSError:
                    continue
            self.assertNotEqual(self.settings(self.add())["APP_PORT"], "8110")

    def test_verify_stack_takes_name_from_copy_not_environment(self):
        copy = self.add()
        functions = "/^env_value() {/,/^}/p;/^smoke() {/,/^}/p"
        script = f'set -eu; eval "$(sed -n \'{functions}\' dev)"; smoke'
        self.log.write_text("")
        subprocess.run(["sh", "-c", script], cwd=copy, capture_output=True,
                       env={**self.env, "COMPOSE_PROJECT_NAME": "secreate"})
        names = {call.split()[0] for call in self.log.read_text().splitlines()}
        self.assertEqual(names, {"[secreate-one-verify]"})

    def test_load_stack_has_own_name_free_ports_and_is_stopped_on_exit(self):
        copy = self.add()
        docker = self.tmp / "bin/docker"
        # Тома нет, если FAKE_VOLUME не задан.
        docker.write_text('#!/bin/sh\necho "$COMPOSE_PROJECT_NAME $COMPOSE_FILE $APP_PORT $WEB_PORT $*" >> "$FAKE_LOG"\n'
                          '[ "$1 $2" = "volume inspect" ] && [ -z "$FAKE_VOLUME" ] && exit 1\n'
                          '[ "$1 $2" = "compose port" ] && echo 0.0.0.0:1\nexit 0\n')
        functions = "/^env_value() {/,/^}/p;/^smoke() {/,/^}/p"
        script = f'set -eu; eval "$(sed -n \'{functions}\' dev)"; smoke load'
        self.log.write_text("")
        subprocess.run(["sh", "-c", script], cwd=copy, capture_output=True,
                       env={**self.env, "COMPOSE_PROJECT_NAME": "secreate"})
        calls = [c for c in self.log.read_text().splitlines() if " volume inspect" not in c]
        self.assertEqual({call.split()[0] for call in calls}, {"secreate-one-load"})
        # База на диске по умолчанию: файла с tmpfs нет.
        self.assertEqual({call.split()[1] for call in calls}, {"compose.yaml:ops/compose.load.yaml"})
        # Порты свободные, как у verify: стенд нагрузки не занимает обычные.
        self.assertEqual({call.split()[2] for call in calls}, {"0"})
        # Единственный стенд: после выхода он гасится.
        self.assertTrue(calls[-1].endswith(" compose down"), calls[-1])

    def load_stack(self, copy, **env):
        docker = self.tmp / "bin/docker"
        docker.write_text('#!/bin/sh\necho "$COMPOSE_FILE $*" >> "$FAKE_LOG"\n'
                          '[ "$1 $2" = "volume inspect" ] && [ -z "$FAKE_VOLUME" ] && exit 1\nexit 0\n')
        functions = "/^env_value() {/,/^}/p;/^smoke() {/,/^}/p"
        script = f'set -eu; eval "$(sed -n \'{functions}\' dev)"; smoke load'
        self.log.write_text("")
        return subprocess.run(["sh", "-c", script], cwd=copy, capture_output=True, text=True,
                              env={**self.env, **env})

    def test_load_stack_in_memory_only_on_request(self):
        copy = self.add()
        self.load_stack(copy, LOAD_MEMORY="1", FAKE_VOLUME="1")
        files = {c.split()[0] for c in self.log.read_text().splitlines() if " volume inspect" not in c}
        self.assertEqual(files, {"compose.yaml:ops/compose.load.yaml:ops/compose.load-memory.yaml"})

    def test_load_on_disk_removes_only_its_own_leftover_volume(self):
        copy = self.add()
        result = self.load_stack(copy, FAKE_VOLUME="1", COMPOSE_PROJECT_NAME="secreate")
        self.assertIn("secreate-one-load_postgres", result.stderr)
        calls = self.log.read_text().splitlines()
        removed = [c.split(" ", 1)[1] for c in calls if " volume rm" in c]
        # Единственное удаление — том стенда нагрузки этой копии, не основного стенда и не других копий.
        self.assertEqual(removed, ["volume rm secreate-one-load_postgres"])
        # Контейнеры остановлены до удаления и до сборки.
        order = [i for i, c in enumerate(calls) if c.endswith(" compose down") or " volume rm" in c or " build" in c]
        self.assertTrue(calls[order[0]].endswith(" compose down"))

    def test_load_in_memory_removes_no_volume(self):
        copy = self.add()
        self.load_stack(copy, FAKE_VOLUME="1", LOAD_MEMORY="1")
        self.assertFalse([c for c in self.log.read_text().splitlines() if " volume rm" in c])

    def test_verify_stack_takes_maven_cache_only_when_given(self):
        docker = self.tmp / "bin/docker"
        docker.write_text('#!/bin/sh\necho "$COMPOSE_FILE"\nexit 1\n')
        script = 'set -eu; eval "$(sed -n \'/^env_value() {/,/^}/p;/^smoke() {/,/^}/p\' dev)"; smoke'
        base = "compose.yaml:ops/compose.verify.yaml"
        for seed, files in (("", base), ("/m2", base + ":ops/compose.seed.yaml")):
            result = subprocess.run(["sh", "-c", script], cwd=self.repo, capture_output=True,
                                    text=True, env={**self.env, "MAVEN_SEED": seed})
            self.assertEqual(result.stderr.splitlines()[0], files)

    def test_doctor_reports_environment_of_another_copy(self):
        copy = self.add()
        self.assertNotIn("чужой стенд", self.dev("doctor", cwd=copy).stderr)
        result = self.dev("doctor", cwd=copy, POSTGRES_PORT="8103")
        self.assertIn("чужой стенд. Выполните unset POSTGRES_PORT", result.stderr)

    def test_doctor_warns_about_leftover_environment_without_env_file(self):
        self.assertNotIn("unset", self.dev("doctor", POSTGRES_PORT="8103").stderr)
        result = self.dev("doctor", COMPOSE_PROJECT_NAME="secreate-one")
        self.assertIn("unset COMPOSE_PROJECT_NAME", result.stderr)

    def test_verify_shows_why_image_build_failed(self):
        docker = self.tmp / "bin/docker"
        docker.write_text("#!/bin/sh\necho 'причина сбоя'\nexit 1\n")
        script = 'set -eu; eval "$(sed -n \'/^env_value() {/,/^}/p;/^smoke() {/,/^}/p\' dev)"; smoke'
        result = subprocess.run(["sh", "-c", script], cwd=self.repo, env=self.env,
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 1)
        self.assertIn("причина сбоя", result.stderr)

    def test_leftover_volume_is_reported(self):
        result = self.dev("worktree", "add", "feat/one", FAKE_DOCKER_HAS="secreate-one_postgres")
        self.assertEqual(result.returncode, 0)
        self.assertIn("secreate-one_postgres", result.stderr)


class DropBranchTest(DevCase):
    def setUp(self):
        super().setUp()
        self.git("switch", "-q", "-c", "topic")
        self.git("commit", "-q", "--allow-empty", "-m", "feat: a")
        self.git("push", "-q", "origin", "main", "topic")
        self.git("switch", "-q", "main")

    def merge_topic(self):
        self.git("merge", "-q", "--no-ff", "topic", "-m", "Merge")
        self.git("push", "-q", "origin", "main")

    def drop(self, branch="topic", **env):
        return self.dev("drop", branch, **env)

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


FAKE_GH_MERGE = """#!/bin/sh
echo "$*" >>"$FAKE_LOG"
case "$*" in
    *headRefOid*) echo "${FAKE_HEAD:-$(git rev-parse origin/topic)}" ;;
    *baseRefName*) echo "${FAKE_BASE:-main}" ;;
    *title*) echo "feat: a" ;;
    "pr checks"*) exit "${FAKE_CI:-0}" ;;
esac
"""

JAVA_TEST = "app/src/test/java/OneTest.java"
WEB_TEST = "web/src/App.test.tsx"


class MergePolicyTest(DevCase):
    def setUp(self):
        super().setUp()
        (self.tmp / "bin/gh").write_text(FAKE_GH_MERGE)
        self.git("config", "user.email", "1+a@users.noreply.github.com")
        self.write("tools/merge_policy.py", (ROOT / "tools/merge_policy.py").read_text())
        self.write("tools/check-commits.sh", "#!/bin/sh\n")
        (self.repo / "tools/check-commits.sh").chmod(0o755)
        self.write("app/src/main/java/One.java", "class One {}\n")
        self.write(JAVA_TEST, "@Test\nvoid a() {\n    assertThat(x).isEqualTo(1);\n}\n")
        self.write(WEB_TEST, "test('a', () => {\n  expect(1).toBe(1);\n});\n")
        self.commit("chore: base")
        self.git("push", "-q", "origin", "main")
        self.git("switch", "-q", "-c", "topic")
        self.write("docs/merges/core.md", "## PR 1\n")

    def write(self, path, text):
        file = self.repo / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def commit(self, message):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", message)

    def merge(self, command="merge", **env):
        self.commit("feat: a")
        self.git("push", "-q", "origin", "topic")
        return self.dev(command, "1", **env)

    def merged(self):
        return "pr merge 1" in self.log.read_text()

    def refused(self, *expected, **env):
        result = self.merge(**env)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.merged())
        for text in expected:
            self.assertIn(text, result.stderr)

    def test_track_code_with_journal_is_merged(self):
        self.write("app/src/main/java/One.java", "class One { int a; }\n")
        self.write("app/src/test/java/TwoTest.java", "@Test\nvoid b() { fail(); }\n")
        self.write(WEB_TEST, "import { b } from './b';\n" + (self.repo / WEB_TEST).read_text()
                   + "test('b', () => {\n  expect(b).toBe(1);\n});\n")
        result = self.merge()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.merged())

    def test_protected_files_wait_with_reason(self):
        for path in ("docs/spec/contract.md", "docs/decisions.md", "app/pom.xml", "web/package.json",
                     "compose.yaml", "CLAUDE.md", ".claude/settings.json", ".github/workflows/ci.yml",
                     "dev.toml", "web/src/biome.json"):
            self.write(path, "x = 1\n")
        self.refused("docs/spec/contract.md: контракт", "docs/decisions.md: решения",
                     "app/pom.xml: зависимости", "web/package.json: зависимости",
                     "compose.yaml: зависимости", "CLAUDE.md: правила",
                     ".claude/settings.json: правила", ".github/workflows/ci.yml: правила",
                     "dev.toml: вне кода", "web/src/biome.json: правила", "./dev merge-approved 1")

    def test_branch_cannot_relax_its_own_rules(self):
        self.write("tools/merge_policy.py", "")
        self.refused("tools/merge_policy.py: правила")

    def test_deleted_test_waits(self):
        self.git("rm", "-q", JAVA_TEST)
        self.refused(f"{JAVA_TEST}: файл теста удалён")

    def test_moved_test_waits(self):
        (self.repo / "app/src/main/java").mkdir(parents=True, exist_ok=True)
        self.git("mv", JAVA_TEST, "app/src/main/java/OneTest.java")
        self.refused(f"{JAVA_TEST}: файл теста удалён")

    def test_skipped_tests_wait(self):
        self.write(JAVA_TEST, '@Disabled("потом")\n' + (self.repo / JAVA_TEST).read_text())
        self.write(WEB_TEST, "test.skip('a', () => {\n  expect(1).toBe(1);\n});\n")
        self.refused("ослаблен: @Disabled", "ослаблен: test.skip")

    def test_removed_or_softened_expectation_waits(self):
        self.write(JAVA_TEST, "@Test\nvoid a() {\n    assertThat(x).isPositive();\n}\n")
        self.refused("изменено: assertThat(x).isEqualTo(1);")

    def test_replacing_a_test_with_a_similar_one_waits(self):
        # Все строки, кроме имени, остались в файле.
        self.write(JAVA_TEST, "@Test\nvoid b() {\n    assertThat(x).isEqualTo(1);\n}\n")
        self.refused("изменено: void a() {")

    def test_longer_limit_and_new_image_wait(self):
        self.write(WEB_TEST, "test('a', () => {\n  expect(1).toBe(1);\n}, 20000);\n")
        self.write("app/src/test/java/Db.java", 'new PostgreSQLContainer("postgres:1");\n'
                   'new GenericContainer<>("redis:8");\n')
        self.refused("срок или число повторов: }, 20000);", "образ в тесте: new PostgreSQL",
                     "образ в тесте: new Generic")

    def test_missing_journal_red_ci_and_other_base_wait(self):
        self.write("docs/merges/core.md", "## PR 12\n")
        self.refused("нет новой записи «## PR 1»")
        self.write("docs/merges/core.md", "## PR 1\n")
        self.refused("CI не зелёные", FAKE_CI="8")
        self.write("README.md", "x\n")
        self.refused("нацелен на other", FAKE_BASE="other")

    def test_failed_check_is_not_a_permission(self):
        self.refused("проверка не выполнилась", FAKE_HEAD="0" * 40)
        (self.tmp / "bin/gh").write_text('#!/bin/sh\necho "$*" >>"$FAKE_LOG"\nexit 4\n')
        self.write("README.md", "x\n")
        self.refused()

    def test_missing_rules_in_main_are_not_a_permission(self):
        self.git("switch", "-q", "main")
        self.git("rm", "-q", "tools/merge_policy.py")
        self.git("commit", "-q", "-m", "chore: no rules")
        self.git("push", "-q", "origin", "main")
        self.git("switch", "-q", "topic")
        self.refused("merge_policy.py")

    def test_approved_merge_skips_the_policy(self):
        self.write("CLAUDE.md", "x\n")
        result = self.merge("merge-approved")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.merged())


if __name__ == "__main__":
    unittest.main()
