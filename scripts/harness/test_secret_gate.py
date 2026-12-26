"""커밋 전 비밀값 검사(LLD-0236) 회귀 테스트.

실행: python3 -m unittest discover -s scripts/harness -p 'test_*.py'

CI 러너에 gitleaks 가 없으므로 PATH 앞에 가짜 gitleaks 를 둔다. 가짜는 진짜처럼 스테이징된 diff 를 읽어
LEAKED 가 더해졌으면 종료 코드 3 을 낸다. 무엇을 검사 대상으로 삼는지(임시 인덱스)를 확인하는 테스트다.
"""
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

GUARD = Path(__file__).resolve().parent / "pre-bash-guard.sh"
FAKE_GITLEAKS = """#!/bin/bash
if [[ -n "${FAKE_BROKEN:-}" ]]; then exit 1; fi
if git -C "$2" diff --staged | grep -q '^+.*LEAKED'; then
  echo '[{"File":"config.txt","StartLine":1,"RuleID":"fake-rule","Secret":"REDACTED"}]'
  exit 3
fi
echo '[]'
"""


class SecretGateTest(unittest.TestCase):

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp()).resolve()
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        self.git("init", "-q")
        (self.repo / "config.txt").write_text("safe\n")
        self.git("add", ".")
        self.git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "init")
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        (self.bin / "gitleaks").write_text(FAKE_GITLEAKS)
        (self.bin / "gitleaks").chmod(0o755)

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.repo), *args], check=True, capture_output=True, text=True).stdout

    def guard(self, command, cwd=None, **env):
        payload = json.dumps({"session_id": "t", "cwd": str(cwd or self.repo), "tool_input": {"command": command}})
        path = f"{self.bin}:{os.environ['PATH']}"
        return subprocess.run(["bash", str(GUARD)], input=payload, capture_output=True, text=True,
                              env={**os.environ, "PATH": path, **env})

    def assert_blocked(self, command, cwd=None):
        result = self.guard(command, cwd)
        self.assertEqual(result.returncode, 2, command + result.stderr)
        self.assertIn("config.txt:1(fake-rule)", result.stderr)

    def test_staged_secret_is_blocked(self):
        (self.repo / "config.txt").write_text("LEAKED\n")
        self.git("add", ".")
        self.assert_blocked("git commit -m x")
        self.assert_blocked(f"git -C {self.repo} commit -m x", cwd=self.tmp)

    def test_secret_added_in_the_same_command_is_blocked_without_touching_index(self):
        (self.repo / "new.txt").write_text("LEAKED\n")
        self.assert_blocked("git add new.txt && git commit -m x")
        self.assert_blocked(f"git -C {self.repo} add -A; git -C {self.repo} commit -m x", cwd=self.tmp)
        self.assertEqual(self.git("diff", "--staged", "--name-only"), "")

    def test_commit_all_and_commit_path_include_unstaged_changes(self):
        (self.repo / "config.txt").write_text("LEAKED\n")
        self.assert_blocked("git commit -am x")
        self.assert_blocked("git commit --all -m x")
        self.assert_blocked("git commit -F /tmp config.txt")

    def test_changes_outside_the_commit_do_not_block(self):
        (self.repo / "config.txt").write_text("LEAKED\n")
        (self.repo / "ok.txt").write_text("safe\n")
        result = self.guard("git add ok.txt && git commit -m x")
        self.assertEqual((result.returncode, result.stderr), (0, ""))

    def test_broken_or_missing_gitleaks_warns_and_passes(self):
        (self.repo / "config.txt").write_text("LEAKED\n")
        self.git("add", ".")
        result = self.guard("git commit -m x", FAKE_BROKEN="1")
        self.assertEqual(result.returncode, 0)
        self.assertIn("gitleaks 실행이 실패", result.stderr)

        # gitleaks 만 빠진 PATH. 개발자 PC 에 설치돼 있어도 없는 상황을 만든다.
        (self.bin / "gitleaks").unlink()
        for tool in ("bash", "git", "python3", "cat", "dirname"):
            (self.bin / tool).symlink_to(shutil.which(tool))
        result = self.guard("git commit -m x", PATH=str(self.bin))
        self.assertEqual(result.returncode, 0)
        self.assertIn("gitleaks 가 없습니다", result.stderr)


if __name__ == "__main__":
    unittest.main()
