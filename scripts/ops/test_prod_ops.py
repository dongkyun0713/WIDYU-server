"""가짜 ssh로 prod-*.sh가 보내는 명령과 표준 입력, SQL 거절, 토큰 가림을 확인한다. 서버에 접속하지 않는다."""
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
TRICKY = """sum(rate(x{uri=~"/a.*",m!='b'}[5m])) # $HOME `id` $(id) \\ * 한글"""
FAKE_SSH = """#!/bin/sh
printf '%s\\n' "$@" > "$FAKE_DIR/args"
cat > "$FAKE_DIR/stdin"
cat "$FAKE_DIR/reply"
exit "${FAKE_EXIT:-0}"
"""


class ProdOpsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        self.ssh = self.dir / "fake-ssh"
        self.ssh.write_text(FAKE_SSH)
        self.ssh.chmod(0o755)
        self.reply({"resultType": "vector", "result": []})

    def reply(self, data):
        (self.dir / "reply").write_text(json.dumps({"status": "success", "data": data}))

    def run_script(self, name, *args, shell="bash", **env):
        return subprocess.run(
            [shell, str(HERE / name), *args], capture_output=True, text=True,
            env={**os.environ, "FAKE_DIR": str(self.dir), "WIDYU_PROD_SSH": f"{self.ssh} -F config host", **env})

    def sent(self, name):
        return (self.dir / name).read_text()

    def test_조회문은_명령줄이_아닌_표준_입력으로_그대로_간다(self):
        for shell in filter(shutil.which, ("bash", "zsh")):
            for script in ("prod-prom.sh", "prod-logs.sh"):
                with self.subTest(shell=shell, script=script):
                    result = self.run_script(script, TRICKY, shell=shell)
                    self.assertEqual((0, "결과 없음\n"), (result.returncode, result.stdout), result.stderr)
                    self.assertEqual(TRICKY, self.sent("stdin"))
                    args = self.sent("args").splitlines()
                    self.assertEqual(["-F", "config", "host"], args[:3])
                    self.assertEqual(4, len(args))
                    self.assertNotIn("rate", args[3])

    def test_기간과_개수를_숫자로_바꿔_보내고_틀린_값은_보내지_않는다(self):
        self.run_script("prod-logs.sh", "{}", "--since", "2h", "--limit", "7")
        self.assertIn("-d since=7200s -d limit=7 ", self.sent("args"))
        self.run_script("prod-prom.sh", "up", "--range", "1h")
        self.assertIn("-d step=120 http://127.0.0.1:9090/api/v1/query_range", self.sent("args"))
        (self.dir / "args").unlink()
        for script, args in (("prod-logs.sh", ("{}", "--since", "1h;id")), ("prod-logs.sh", ("{}", "--limit", "$(id)")),
                             ("prod-logs.sh", ("{}", "--since")), ("prod-prom.sh", ("up", "--range", "1w")),
                             ("prod-prom.sh", ()), ("prod-status.sh", ("10;id",))):
            with self.subTest(script=script, args=args):
                result = self.run_script(script, *args)
                self.assertEqual(2, result.returncode)
                self.assertIn(script, result.stderr)
                self.assertFalse((self.dir / "args").exists())

    def test_조회_SQL만_표준_입력으로_보낸다(self):
        sql = "select \"a'b\", '$HOME', `id`\nFROM member WHERE name LIKE '%\\_%'"
        result = self.run_script("prod-db-ro.sh", f"\n {sql} ; ")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(f"{sql} ;\n", self.sent("stdin"))
        self.assertNotIn("member", self.sent("args"))
        self.assertIn("--binary-mode", self.sent("args"))

    def test_조회가_아닌_SQL은_보내지_않는다(self):
        for sql in ("DELETE FROM member", "update member set name=1", "SELECT 1; DROP TABLE member", "SELECTED",
                    "/* SELECT */ DELETE FROM member", "", "source /ro.cnf", "\\! cat /ro.cnf"):
            with self.subTest(sql=sql):
                self.assertEqual(2, self.run_script("prod-db-ro.sh", sql).returncode)
                self.assertFalse((self.dir / "args").exists())

    def test_로그의_토큰을_가리고_추적값과_경로는_남긴다(self):
        jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl"
        secrets = [jwt, "a" * 40, "Ab1/" * 12 + "==", "/api/v1/reset/" + "0a" * 32, "a" * 21 + "/" + "b" * 22]
        kept = ["traceId=" + "0a" * 16, "traceId=0a1b2c3d-0a1b-4c2d-8e3f-0a1b2c3d4e5f", "/api/v1/families/seniors/123/health-schedules/today", "b" * 39,
                "com.widyu.incident.application.IncidentAlertExportService"]
        at = "1798300800000000000"
        self.reply({"resultType": "streams", "result": [
            {"stream": {"service": "widyu-api-prod"}, "values": [[at, " ".join(secrets)], [at, " ".join(kept)]]}]})
        output = self.run_script("prod-logs.sh", "{}").stdout
        for secret in secrets:
            self.assertNotIn(secret, output)
        self.assertEqual(len(secrets), output.count("[가림]"))
        for text in kept:
            self.assertIn(text, output)

    def test_접속이나_조회가_실패하면_실패로_끝난다(self):
        self.assertEqual(3, self.run_script("prod-db-ro.sh", "SELECT 1", FAKE_EXIT="3").returncode)
        self.assertEqual(3, self.run_script("prod-status.sh", FAKE_EXIT="3").returncode)
        (self.dir / "reply").write_text("parse error at line 1")
        result = self.run_script("prod-logs.sh", "{")
        self.assertEqual(1, result.returncode)
        self.assertIn("parse error at line 1", result.stderr)

    def test_상태_점검은_분을_인자로_넘긴다(self):
        self.assertEqual(0, self.run_script("prod-status.sh", "30").returncode)
        self.assertEqual("bash -s -- 30", self.sent("args").splitlines()[-1])
        subprocess.run(["bash", "-n"], input=self.sent("stdin"), text=True, check=True)


if __name__ == "__main__":
    unittest.main()
