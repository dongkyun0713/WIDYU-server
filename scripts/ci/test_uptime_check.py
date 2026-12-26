"""가짜 curl과 gh로 상태 확인 스크립트를 실행해 알림이 상태가 바뀔 때만 나가는지 확인한다."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parent / "uptime-check.sh"
WORKFLOW = SCRIPT.parents[2] / ".github/workflows/uptime.yml"
WEBHOOK = "https://discord.invalid/hook"

# 상태 확인은 HEALTH_RESPONSES를 한 줄씩 돌려주고("FAIL"은 접속 실패), 웹훅 호출은 본문을 파일에 남긴다.
FAKE_CURL = """#!/usr/bin/env bash
if [[ "${@: -1}" == "$DISCORD_DEPLOY_WEBHOOK_URL" ]]; then
  if [[ -n "${WEBHOOK_FAILS:-}" ]]; then exit 22; fi
  while [[ "$1" != "-d" ]]; do shift; done
  printf '%s' "$2" > "$TMP_DIR/sent"
  exit 0
fi
count=$(cat "$TMP_DIR/count" 2>/dev/null || echo 0)
echo $((count + 1)) > "$TMP_DIR/count"
line=$(sed -n "$((count + 1))p" <<< "$HEALTH_RESPONSES")
if [[ "$line" == "FAIL" ]]; then exit 7; fi
echo "$line"
"""
# 실제 gh처럼 --jq 식을 응답에 적용한다.
FAKE_GH = """#!/usr/bin/env bash
if [[ -n "${GH_FAILS:-}" ]]; then exit 1; fi
case "$2" in
  *workflows/uptime.yml/runs*) printf '%s' "$RUNS" | jq -r "$4" ;;
  *runs/7/jobs) printf '%s' "$JOBS" | jq -r "$4" ;;
  *) exit 1 ;;
esac
"""
UP = '{"status":"UP"}'
DOWN = "\n".join(["FAIL"] * 4)


class UptimeCheckTest(unittest.TestCase):

    def run_check(self, responses, previous=None, **env):
        with tempfile.TemporaryDirectory() as tmp:
            for name, body in (("curl", FAKE_CURL), ("gh", FAKE_GH)):
                Path(tmp, name).write_text(body)
                Path(tmp, name).chmod(0o755)
            runs = {"workflow_runs": []}
            if previous:
                runs = {"workflow_runs": [{"id": 7}]}
            conclusion = {"down": "success"}.get(previous, "skipped")
            jobs = {"jobs": [{"steps": [{"name": "Check health and notify on change", "conclusion": "success"},
                                        {"name": "Record down state", "conclusion": conclusion}]}]}
            result = subprocess.run(["bash", str(SCRIPT)], capture_output=True, text=True, env={
                "PATH": f"{tmp}:{os.environ['PATH']}", "TMP_DIR": tmp, "GITHUB_OUTPUT": f"{tmp}/output",
                "GITHUB_REPOSITORY": "o/r", "HEALTH_URL": "https://example.invalid/actuator/health",
                "DISCORD_DEPLOY_WEBHOOK_URL": WEBHOOK, "RUN_URL": "https://example.invalid/run", "UPTIME_RETRY_DELAY": "0",
                "HEALTH_RESPONSES": responses, "RUNS": json.dumps(runs), "JOBS": json.dumps(jobs), **env})
            sent, output = Path(tmp, "sent"), Path(tmp, "output")
            title = None
            if sent.exists():
                title = json.loads(sent.read_text())["embeds"][0]["title"]
            state = None
            if output.exists():
                state = output.read_text().strip()
            return result.returncode, state, title

    def test_notifies_only_when_state_changes(self):
        cases = [
            (UP, None, "state=up", None),
            (DOWN, None, "state=down", "❌ [PROD] 서버 응답 없음"),
            (UP, "up", "state=up", None),
            (DOWN, "up", "state=down", "❌ [PROD] 서버 응답 없음"),
            (DOWN, "down", "state=down", None),
            (UP, "down", "state=up", "✅ [PROD] 서버 응답 복구"),
        ]
        for responses, previous, state, title in cases:
            with self.subTest(previous=previous, state=state):
                self.assertEqual(self.run_check(responses, previous), (0, state, title))

    def test_transient_failure_is_retried(self):
        self.assertEqual(self.run_check(f"FAIL\nFAIL\nFAIL\n{UP}", "up"), (0, "state=up", None))

    def test_response_that_is_not_up_counts_as_failure(self):
        for body in ('{"status":"DOWN"}', "<html>점검 중</html>", ""):
            with self.subTest(body=body):
                self.assertEqual(self.run_check("\n".join([body] * 4), "up")[1], "state=down")

    def test_run_fails_without_state_when_notification_or_lookup_fails(self):
        for env in ({"WEBHOOK_FAILS": "1"}, {"GH_FAILS": "1"}):
            with self.subTest(env=env):
                code, state, title = self.run_check(DOWN, "up", **env)
                self.assertNotEqual(code, 0)
                self.assertIsNone(state)
                self.assertIsNone(title)

    def test_workflow_uses_the_names_the_script_reads(self):
        self.assertEqual(WORKFLOW.name, "uptime.yml")
        workflow = WORKFLOW.read_text()
        self.assertIn("- name: Record down state\n        if: steps.check.outputs.state == 'down'", workflow)
        self.assertIn('"Record down state"', SCRIPT.read_text())


if __name__ == "__main__":
    unittest.main()
