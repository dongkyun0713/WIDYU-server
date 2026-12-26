"""LLD-0227: 가짜 bws로 받은 값이 실제 Compose 검증을 거쳐 서버 환경 파일을 바꾸는지 확인한다."""
import base64
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
PROJECT_ID = "00000000-0000-0000-0000-000000000000"
OLD = b"OLD_VALUE='kept byte for byte'\r\n# comment\n"
SPECIAL = {
    "dollar": "p$HOME${PATH}$$", "hash": "a #b#c", "space": "  lead and trail  ",
    "quotes": "it's \"quoted\"", "backslash": "a\\nb\\", "escaped": "\\$x\\'y\\\"",
    "lines": "-----BEGIN FAKE-----\nAb+/=\r\n-----END FAKE-----\n", "etc": "=a:b`c`!%41\t{}한글",
}


def production_values(**overrides):
    text = (ROOT / "docker-compose.yml").read_text() + (ROOT / "docker-compose.prod.yml").read_text()
    values = {key: "synthetic-test-value" for key in re.findall(r"\$\{([A-Z0-9_]+)", text)}
    for key in ("PROD_DOMAIN", "DOCKER_IMAGE_NAME", "IMAGE_TAG"):  # 배포 명령이 넘기는 값
        del values[key]
    values.update(NGINX_HTTP_PORT="80", NGINX_HTTPS_PORT="443", RDS_PORT="3306", REDIS_PORT="6379",
                  MYSQL_PORT="3306", FIREBASE_CREDENTIALS_FILE="/dev/null",
                  JWT_ACCESS_TOKEN_EXPIRATION_TIME="3600", JWT_REFRESH_TOKEN_EXPIRATION_TIME="1209600",
                  JWT_TEMPORARY_TOKEN_EXPIRATION_TIME="1800000",
                  JWT_ACCESS_TOKEN_SECRET="a" * 32, JWT_REFRESH_TOKEN_SECRET="r" * 32,
                  JWT_TEMPORARY_TOKEN_SECRET="t" * 32, OAUTH_KAKAO_APP_ID="123456",
                  WIDYU_ENCRYPTION_AES_KEY=base64.b64encode(b"k" * 32).decode(), COOLSMS_VERIFICATION_CODE_LENGTH="6",
                  COOLSMS_VERIFICATION_CODE_TTL="300", AUTH_PROXY_TRUSTEDCIDRS="192.0.2.10/32",
                  AUTH_LIMITS_SMSGLOBALDAY="1000",
                  DISCORD_WEBHOOK_URL="https://discord.com/api/webhooks/0/synthetic-test-value")
    values.update(overrides)
    return values


def as_secrets(values):
    return [{"id": f"id-{index}", "key": key, "value": value} for index, (key, value) in enumerate(values.items())]


class ProductionEnvironmentTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.fetched = self.root / "fetched.env"
        self.home = self.root / "home"
        self.home.mkdir()
        self.env_file = self.home / ".env"
        self.previous = self.home / ".env.previous"
        self.candidate = self.home / ".env.next-1-1"
        self.log = self.root / "commands.log"
        self.log.touch()
        self.release = self.root / "release"
        (self.release / "scripts/docker").mkdir(parents=True)
        (self.release / "admin/dist").mkdir(parents=True)
        (self.release / "admin/dist/index.html").write_text("built admin asset")
        for name in ("docker-compose.yml", "docker-compose.prod.yml",
                     "scripts/docker/prod-up.sh", "scripts/docker/validate-prod.py"):
            shutil.copyfile(ROOT / name, self.release / name)

    def executable(self, name, body):
        path = self.bin / name
        path.write_text("#!/usr/bin/env bash\nset -eu\n" + body)
        path.chmod(0o755)
        return path

    def fetch(self, response, code=0, **environment):
        payload = self.root / "response.json"
        payload.write_text(response if isinstance(response, str) else json.dumps(response))
        bws = self.executable("bws", f"printf '%s\\n' \"$*\" > '{self.root}/bws.args'\n"
                                     f"mkdir -p \"$HOME/.config/bws/state\"; printf '%s' \"$HOME\" > '{self.root}/bws.home'\n"
                                     f"cat '{payload}'\nexit {code}\n")
        self.fetched.unlink(missing_ok=True)
        return subprocess.run(
            [sys.executable, str(ROOT / "scripts/docker/fetch-prod-env.py"), str(bws), str(self.fetched)],
            env={"PATH": os.environ["PATH"], "BWS_ACCESS_TOKEN": "fake-token",
                 "BWS_PROJECT_ID": PROJECT_ID} | environment, capture_output=True, text=True)

    def deploy(self, fail_on="never-matches"):
        """config는 실제 Compose와 실제 validate-prod.py로 확인하고 나머지 docker 명령은 기록만 한다."""
        docker = shutil.which("docker")
        self.assertIsNotNone(docker, "docker compose가 필요합니다")
        self.executable("docker", f"printf '%s\\n' \"$*\" >> '{self.log}'\n"
                                  f"case \"$*\" in *' config '*) exec '{docker}' \"$@\";; *'{fail_on}'*) exit 1;; esac\n")
        self.executable("curl", "exit 0\n")
        self.executable("flock", "exit 0\n")
        return subprocess.run(
            ["bash", str(self.release / "scripts/docker/prod-up.sh")],
            env={"PATH": f"{self.bin}:{os.environ['PATH']}", "HOME": os.environ["HOME"],
                 "PROD_ENV_FILE": str(self.env_file), "PROD_ENV_CANDIDATE": str(self.candidate),
                 "PROD_DEPLOY_LOCK_FILE": str(self.root / "deploy.lock"), "DOCKER_IMAGE_NAME": "example/api",
                 "IMAGE_TAG": "a" * 40, "PROD_DOMAIN": "prod.example.com"}, capture_output=True, text=True)

    def fetch_and_deploy(self, values, **options):
        result = self.fetch(as_secrets(values))
        self.assertEqual(result.returncode, 0, result.stderr)
        shutil.copyfile(self.fetched, self.candidate)
        return self.deploy(**options)

    def assert_existing_file_kept(self, result):
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.env_file.read_bytes(), OLD)
        self.assertEqual([path.name for path in self.home.iterdir()], [".env"])
        self.assertNotIn(" up ", self.log.read_text())

    def test_fetched_values_replace_file_and_keep_previous(self):
        self.env_file.write_bytes(OLD)
        result = self.fetch_and_deploy(production_values(RDS_PASSWORD=SPECIAL["dollar"]))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.env_file.read_bytes(), self.fetched.read_bytes())
        self.assertEqual(self.previous.read_bytes(), OLD)
        for path in (self.env_file, self.previous, self.fetched):
            self.assertEqual(path.stat().st_mode & 0o777, 0o600, path.name)
        self.assertFalse(self.candidate.exists())
        started = [line for line in self.log.read_text().splitlines() if " up " in line]
        self.assertTrue(started)
        for line in started:
            self.assertIn(f"--env-file {self.env_file} ", line)
        self.assertNotIn(SPECIAL["dollar"], result.stdout + result.stderr)

        # 같은 값으로 다시 배포해도 직전 파일이 남는다.
        self.env_file.chmod(0o644)
        result = self.fetch_and_deploy(production_values(RDS_PASSWORD=SPECIAL["dollar"]))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.previous.read_bytes(), OLD)
        self.assertEqual(self.env_file.stat().st_mode & 0o777, 0o600)

        # 문서의 복원 절차: 직전 파일의 사본을 새 파일로 넘긴다.
        deployed = self.env_file.read_bytes()
        restored = production_values()
        self.previous.write_text("".join(f"{key}={value}\n" for key, value in restored.items()))
        expected = self.previous.read_bytes()
        shutil.copyfile(self.previous, self.candidate)
        self.assertEqual(self.deploy().returncode, 0)
        self.assertEqual(self.env_file.read_bytes(), expected)
        self.assertEqual(self.previous.read_bytes(), deployed)

    def test_first_deployment_creates_file(self):
        result = self.fetch_and_deploy(production_values())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.env_file.is_file())
        self.assertFalse(self.previous.exists())

    def test_fetch_failure_creates_nothing(self):
        for name, response, code in (
                ("bws failure", "", 1), ("partial output then failure", as_secrets({"A": "leak-check"}), 1),
                ("no organization", "", 0), ("empty project", [], 0), ("not a list", {"error": "leak-check"}, 0),
                ("invalid name", as_secrets({"BAD-NAME": "leak-check"}), 0),
                ("duplicate name", as_secrets({"A": "leak-check"}) * 2, 0),
                ("nul", as_secrets({"A": "leak-check\0"}), 0),
                ("missing value", [{"id": "id-0", "key": "A"}], 0)):
            with self.subTest(name):
                result = self.fetch(response, code)
                self.assertEqual(result.returncode, 1)
                self.assertFalse(self.fetched.exists())
                self.assertNotIn("Traceback", result.stderr)
                self.assertNotIn("leak-check", result.stdout + result.stderr)
        for environment in ({"BWS_ACCESS_TOKEN": ""}, {"BWS_PROJECT_ID": ""}):
            with self.subTest(environment):
                self.assertEqual(self.fetch(as_secrets({"A": "b"}), **environment).returncode, 1)
                self.assertFalse(self.fetched.exists())

    def test_missing_candidate_keeps_existing_file(self):
        self.env_file.write_bytes(OLD)
        self.assert_existing_file_kept(self.deploy())

    def test_missing_required_value_keeps_existing_file(self):
        self.env_file.write_bytes(OLD)
        # 첫 항목은 Compose가, 나머지는 validate-prod.py가 막는다.
        for key in ("RDS_PASSWORD", "PAYMENT_SECRET_KEY", "WIDYU_ENCRYPTION_AES_KEY", "OAUTH_KAKAO_APP_ID"):
            with self.subTest(key):
                values = production_values()
                del values[key]
                result = self.fetch_and_deploy(values)
                self.assert_existing_file_kept(result)
                self.assertIn(key, result.stderr)
                self.assertNotIn("synthetic-test-value", result.stdout + result.stderr)

    def test_validation_failure_keeps_existing_file(self):
        self.env_file.write_bytes(OLD)
        for overrides in ({"GRAFANA_ADMIN_PASSWORD": "admin"}, {"RDS_PORT": "65536"},
                          {"JWT_TEMPORARY_TOKEN_EXPIRATION_TIME": "1800"}, {"JWT_ACCESS_TOKEN_SECRET": "short"}):
            with self.subTest(overrides):
                self.assert_existing_file_kept(self.fetch_and_deploy(production_values(**overrides)))

    def started_services(self):
        """기동 명령 줄 끝의 서비스 이름. 앞선 배포의 기록은 지운다."""
        started = [line.split("--no-deps ")[-1] for line in self.log.read_text().splitlines() if " up " in line]
        self.log.write_text("")
        return started

    def test_stage0_starts_before_api_only_with_image(self):
        for image in ("example/stage0:tag", "", None):
            with self.subTest(image=image):
                values = production_values(STAGE0_IMAGE=image, AI_STAGE0_URL="")
                if image is None:
                    del values["STAGE0_IMAGE"]
                result = self.fetch_and_deploy(values)
                self.assertEqual(result.returncode, 0, result.stderr)
                expected = ["redis widyu-ai", "widyu-stage0", "widyu-api"] if image else ["redis widyu-ai", "widyu-api"]
                self.assertEqual(self.started_services()[:len(expected)], expected)
                self.assertNotIn("widyu-stage0", result.stderr)

    def test_stage0_failure_does_not_stop_api_deployment(self):
        result = self.fetch_and_deploy(production_values(AI_STAGE0_URL="http://widyu-stage0:5000"),
                                       fail_on="--no-deps widyu-stage0")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started_services()[:3], ["redis widyu-ai", "widyu-stage0", "widyu-api"])
        self.assertIn("widyu-stage0 did not become healthy", result.stderr)
        self.assertIn("Production deployment succeeded", result.stdout)

    def test_stage0_url_without_image_keeps_existing_file(self):
        self.env_file.write_bytes(OLD)
        for image in ("", None):
            with self.subTest(image=image):
                values = production_values(STAGE0_IMAGE=image, AI_STAGE0_URL="http://widyu-stage0:5000")
                if image is None:
                    del values["STAGE0_IMAGE"]
                result = self.fetch_and_deploy(values)
                self.assert_existing_file_kept(result)
                self.assertIn("AI_STAGE0_URL requires STAGE0_IMAGE", result.stderr)

    def test_precheck_failure_keeps_existing_file(self):
        self.env_file.write_bytes(OLD)
        for command in ("pull widyu-api", "nginx nginx -t"):
            with self.subTest(command):
                self.assert_existing_file_kept(self.fetch_and_deploy(production_values(), fail_on=command))

    def test_broken_file_content_is_not_printed(self):
        self.env_file.write_bytes(OLD)
        self.candidate.write_text("A='x\\'\nleak-check'\n")
        result = self.deploy()
        self.assert_existing_file_kept(result)
        self.assertNotIn("leak-check", result.stdout + result.stderr)

    def test_special_characters_survive_compose(self):
        values = {f"K_{name.upper()}": value for name, value in SPECIAL.items()}
        self.assertEqual(self.fetch(as_secrets(values)).returncode, 0)
        compose = self.root / "special.yml"
        compose.write_text("services:\n  s:\n    image: x\n    environment:\n"
                           + "".join(f"      {key}: ${{{key}}}\n" for key in values))
        result = subprocess.run(["docker", "compose", "--env-file", str(self.fetched), "-f", str(compose),
                                 "config", "--format", "json"], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0)
        actual = json.loads(result.stdout)["services"]["s"]["environment"]
        # config 출력은 컨테이너에 넘길 $ 하나를 $$로 적는다.
        self.assertEqual({key: value.replace("$$", "$") for key, value in actual.items()},
                         {key: value for key, value in values.items()})

    def test_values_are_only_printed_as_github_masks(self):
        secrets = as_secrets({"A": "secret%value", "B": "first-line\nsecond-line", "C": "443"})
        outside = self.fetch(secrets)
        self.assertNotIn("::add-mask::", outside.stdout)
        self.assertNotIn("secret%value", outside.stdout + outside.stderr)
        lines = self.fetch(secrets, GITHUB_ACTIONS="true").stdout.splitlines()
        self.assertEqual(lines[:3], ["::add-mask::secret%25value", "::add-mask::first-line", "::add-mask::second-line"])
        self.assertEqual(len(lines), 4)
        self.assertNotIn("443", lines[3])

    def test_token_stays_out_of_arguments_and_disk(self):
        self.assertEqual(self.fetch(as_secrets({"A": "b"})).returncode, 0)
        self.assertEqual((self.root / "bws.args").read_text().split()[:3], ["secret", "list", PROJECT_ID])
        self.assertNotIn("fake-token", (self.root / "bws.args").read_text())
        self.assertFalse(Path((self.root / "bws.home").read_text()).exists())
        workflow = (ROOT / ".github/workflows/deploy-prod.yml").read_text()
        self.assertEqual(workflow.count("secrets.PROD_BWS_ACCESS_TOKEN"), 1)
        self.assertNotRegex(workflow, r"set -\w*x|continue-on-error: true\n        env:\n          BWS")
        self.assertRegex(workflow, r"BWS_SHA256: [0-9a-f]{64}\n")


if __name__ == "__main__":
    unittest.main()
