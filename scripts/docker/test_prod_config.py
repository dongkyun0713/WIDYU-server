"""Production Compose regression checks using synthetic values, without a daemon."""
import base64
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("validate_prod", Path(__file__).with_name("validate-prod.py"))
validator = importlib.util.module_from_spec(spec)
spec.loader.exec_module(validator)


class ProductionComposeTest(unittest.TestCase):
    def config(self, *options, **overrides):
        text = (ROOT / "docker-compose.yml").read_text() + (ROOT / "docker-compose.prod.yml").read_text()
        env = {key: "synthetic-test-value" for key in re.findall(r"\$\{([A-Z0-9_]+)", text)}
        env.update(PATH=os.environ["PATH"], NGINX_HTTP_PORT="80", NGINX_HTTPS_PORT="443",
                   RDS_PORT="3306", REDIS_PORT="6379", MYSQL_PORT="3306",
                   PROD_DOMAIN="prod.example.com", DOCKER_IMAGE_NAME="example/api",
                   IMAGE_TAG="a" * 40, FIREBASE_CREDENTIALS_FILE="/dev/null",
                   JWT_ACCESS_TOKEN_EXPIRATION_TIME="3600",
                   JWT_REFRESH_TOKEN_EXPIRATION_TIME="1209600",
                   JWT_TEMPORARY_TOKEN_EXPIRATION_TIME="1800000",
                   JWT_ACCESS_TOKEN_SECRET="a" * 32, JWT_REFRESH_TOKEN_SECRET="r" * 32,
                   JWT_TEMPORARY_TOKEN_SECRET="t" * 32, OAUTH_KAKAO_APP_ID="123456",
                   WIDYU_ENCRYPTION_AES_KEY=base64.b64encode(b"k" * 32).decode(),
                   COOLSMS_VERIFICATION_CODE_LENGTH="6",
                   AUTH_PROXY_TRUSTEDCIDRS="192.0.2.10/32,2001:db8::/64",
                   AUTH_LIMITS_SMSGLOBALDAY="1000",
                   DISCORD_WEBHOOK_URL="https://discord.com/api/webhooks/0/synthetic-test-value",
                   COOLSMS_VERIFICATION_CODE_TTL="300")
        env.update(overrides)
        result = subprocess.run([
            "docker", "compose", "--env-file", "/dev/null", "--project-name", "widyu-prod",
            "-f", "docker-compose.yml", "-f", "docker-compose.prod.yml",
            *options, "config", "--format", "json"], cwd=ROOT, env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, "Synthetic Compose configuration failed")
        return json.loads(result.stdout)

    def test_production_is_isolated_and_uses_schema_validation(self):
        config = self.config()
        validator.validate(config)
        api = config["services"]["widyu-api"]
        self.assertEqual(api["ports"][0]["host_ip"], "127.0.0.1")
        self.assertEqual(api["environment"]["REDIS_HOST"], "redis")
        self.assertNotIn("ports", config["services"]["redis"])
        self.assertEqual(config["volumes"]["certbot_certs"]["name"], "widyu-prod_certbot_certs")
        self.assertEqual(api["environment"]["MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE"], "health,prometheus")
        for name in ("prometheus", "grafana", "loki", "node-exporter", "promtail"):
            service = config["services"][name]
            self.assertFalse(service.get("profiles"))
            self.assertEqual(service["container_name"], f"widyu-{name}-prod")
            for port in service.get("ports", []):
                self.assertEqual(port["host_ip"], "127.0.0.1")
        nginx_mounts = config["services"]["nginx"]["volumes"]
        main = [mount for mount in nginx_mounts if mount["target"] == "/etc/nginx/nginx.conf"]
        self.assertEqual(len(main), 1)
        self.assertTrue(main[0]["source"].endswith("/nginx/prod/nginx.conf"))
        self.assertNotIn("/var/run/docker.sock", str(config["services"]["promtail"].get("volumes", [])))
        loki_mounts = config["services"]["loki"]["volumes"]
        self.assertTrue(any(mount["source"].endswith("loki-config.prod.yml") for mount in loki_mounts))
        nginx_config = (ROOT / "nginx/prod/nginx.conf").read_text()
        self.assertIn("access_log /dev/stdout", nginx_config)
        self.assertIn("error_log /dev/stderr", nginx_config)

    def test_empty_jwt_is_rejected_before_container_replacement(self):
        config = self.config(JWT_ACCESS_TOKEN_SECRET="")
        with self.assertRaisesRegex(ValueError, "JWT_ACCESS_TOKEN_SECRET"):
            validator.validate(config)

    def test_media_is_served_with_signed_urls_only(self):
        config = self.config(S3_MEDIA_PUBLIC_READ="true", S3_MEDIA_READ_URL_TTL="")
        environment = config["services"]["widyu-api"]["environment"]
        self.assertEqual(environment["S3_MEDIA_PUBLIC_READ"], "false")
        self.assertEqual(environment["S3_MEDIA_READ_URL_TTL"], "48h")
        environment["S3_MEDIA_PUBLIC_READ"] = "true"
        with self.assertRaisesRegex(ValueError, "S3_MEDIA_PUBLIC_READ"):
            validator.validate(config)

    def test_default_grafana_password_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "GRAFANA_ADMIN_PASSWORD"):
            validator.validate(self.config(GRAFANA_ADMIN_PASSWORD="admin"))

    def test_approved_fcm_defaults_are_forwarded_without_overrides(self):
        config = self.config(FCM_DELIVERY_MAX_RETRIES="", FCM_DELIVERY_NORMAL_TTL="",
                             FCM_DELIVERY_EMERGENCY_TTL="")
        environment = config["services"]["widyu-api"]["environment"]
        self.assertEqual(environment["FCM_DELIVERY_MAX_RETRIES"], "5")
        self.assertEqual(environment["FCM_DELIVERY_NORMAL_TTL"], "86400s")
        self.assertEqual(environment["FCM_DELIVERY_EMERGENCY_TTL"], "300s")
        validator.validate(config)

    def test_sms_and_video_settings_are_required(self):
        for key in ("COOLSMS_API_KEY", "COOLSMS_API_SECRET", "COOLSMS_PHONE",
                    "FFMPEG_PATH", "FFPROBE_PATH"):
            with self.subTest(key=key):
                with self.assertRaisesRegex(ValueError, key):
                    validator.validate(self.config(**{key: ""}))

    def test_numeric_settings_are_validated_before_replacement(self):
        for key, value, message in (
                ("JWT_ACCESS_TOKEN_EXPIRATION_TIME", "1_000", "positive integer"),
                ("COOLSMS_VERIFICATION_CODE_LENGTH", "not-a-number", "positive integer"),
                ("RDS_PORT", "65536", "between 1 and 65535"),
                ("COOLSMS_VERIFICATION_CODE_TTL", "2147483648", "integer range")):
            with self.subTest(key=key):
                with self.assertRaisesRegex(ValueError, message):
                    validator.validate(self.config(**{key: value}))

    def test_values_the_app_needs_are_required(self):
        for key in ("WIDYU_ENCRYPTION_AES_KEY", "OAUTH_KAKAO_APP_ID", "OAUTH_KAKAO_ADMIN_KEY",
                    "OAUTH_NAVER_CLIENT_ID", "OAUTH_NAVER_CLIENT_SECRET", "OAUTH_APPLE_IOS_CLIENT_ID",
                    "OAUTH_APPLE_ANDROID_CLIENT_ID", "OAUTH_APPLE_TEAM_ID", "OAUTH_APPLE_KEY_ID",
                    "OAUTH_APPLE_PRIVATE_KEY", "OAUTH_APPLE_REDIRECT_URI", "OAUTH_ANDROID_PACKAGE",
                    "OAUTH_ANDROID_SCHEME_APPLE", "NGINX_HTTP_PORT", "NGINX_HTTPS_PORT"):
            with self.subTest(key=key):
                with self.assertRaisesRegex(ValueError, key):
                    validator.validate(self.config(**{key: ""}))

    def test_values_the_app_does_not_read_are_optional(self):
        validator.validate(self.config(OAUTH_KAKAO_CLIENT_ID="", OAUTH_KAKAO_REDIRECT_URI="",
                                       OAUTH_NAVER_REDIRECT_URI="", SWAGGER_URL="", SWAGGER_VERSION=""))

    def test_encryption_key_is_accepted_only_when_the_app_accepts_it(self):
        key = base64.b64encode(b"k" * 32).decode()
        for accepted in (key, key.rstrip("=")):
            with self.subTest(length=len(accepted)):
                validator.validate(self.config(WIDYU_ENCRYPTION_AES_KEY=accepted))
        for rejected in (key + "=", key + "==", key + "\n", "_" + key[1:], key[:20] + "=" + key[21:]):
            with self.subTest(length=len(rejected)):
                self.assert_rejected_without_value("WIDYU_ENCRYPTION_AES_KEY", rejected)

    def assert_rejected_without_value(self, key, value):
        with self.assertRaisesRegex(ValueError, key) as raised:
            validator.validate(self.config(**{key: value}))
        self.assertNotIn(value, str(raised.exception))

    def test_malformed_secrets_are_rejected_without_printing_them(self):
        for key, value in (
                ("WIDYU_ENCRYPTION_AES_KEY", "leak-check-not-base64!"),
                ("WIDYU_ENCRYPTION_AES_KEY", base64.b64encode(b"k" * 31).decode()),
                ("WIDYU_ENCRYPTION_AES_KEY", base64.b64encode(b"k" * 33).decode()),
                ("JWT_ACCESS_TOKEN_SECRET", "s" * 31), ("JWT_REFRESH_TOKEN_SECRET", "s" * 31),
                # Compose 출력에서는 $가 $$로 늘어나 32바이트로 보인다.
                ("JWT_TEMPORARY_TOKEN_SECRET", "s" * 30 + "$"),
                ("JWT_ACCESS_TOKEN_SECRET", "r" * 32), ("JWT_REFRESH_TOKEN_SECRET", "t" * 32),
                ("JWT_TEMPORARY_TOKEN_SECRET", "a" * 32), ("OAUTH_KAKAO_APP_ID", "leak-check")):
            with self.subTest(key=key, length=len(value)):
                self.assert_rejected_without_value(key, value)

    def test_verification_code_length_must_match_the_app(self):
        for value in ("5", "7"):
            with self.subTest(value=value):
                with self.assertRaisesRegex(ValueError, "COOLSMS_VERIFICATION_CODE_LENGTH must be 6"):
                    validator.validate(self.config(COOLSMS_VERIFICATION_CODE_LENGTH=value))

    def test_jwt_expirations_in_the_wrong_unit_are_rejected(self):
        access, refresh, temporary = (f"JWT_{name}_TOKEN_EXPIRATION_TIME" for name in ("ACCESS", "REFRESH", "TEMPORARY"))
        for key, value in ((access, "86401"), (access, "3600000"), (refresh, "31536001"),
                           (refresh, "1209600000"), (temporary, "1800"), (temporary, "59999")):
            with self.subTest(key=key, value=value):
                self.assert_rejected_without_value(key, value)
        # 경계값과 운영에 넣기로 한 값
        for values in (("86400", "31536000", "60000"), ("3600", "7776000", "1800000")):
            with self.subTest(values=values):
                validator.validate(self.config(**dict(zip((access, refresh, temporary), values))))

    def test_tuning_values_are_forwarded_only_when_set(self):
        environment = self.config()["services"]["widyu-api"]["environment"]
        for key in validator.TUNING:
            self.assertIsNone(environment.get(key), key)
        values = {key: str(index) for index, key in enumerate(validator.TUNING, 1)}
        config = self.config(**values)
        self.assertEqual(values, {key: config["services"]["widyu-api"]["environment"][key] for key in values})
        validator.validate(config)
        for key in validator.TUNING:
            for value in ("0", "", "many"):
                with self.subTest(key=key, value=value):
                    with self.assertRaisesRegex(ValueError, key):
                        validator.validate(self.config(**{key: value}))

    def test_tuning_names_exist_in_application_settings(self):
        resources = ROOT / "backend/widyu-api/src/main/resources"
        settings = (resources / "application.yml").read_text() + (resources / "application-datasource.yml").read_text()
        for key in validator.TUNING:
            self.assertIn("${" + key + ":", settings)

    def test_stage0_state_volume_belongs_to_the_production_project(self):
        self.assertNotIn("widyu-stage0", self.config()["services"])
        config = self.config("--profile", "stage0", STAGE0_IMAGE="example/stage0:tag")
        mount = config["services"]["widyu-stage0"]["volumes"][0]
        self.assertEqual((mount["type"], mount["source"], mount["target"]), ("volume", "stage0_data", "/data"))
        self.assertEqual(config["volumes"]["stage0_data"]["name"], "widyu-prod_stage0_data")

    def test_production_proxy_drops_client_forwarded_headers(self):
        template = (ROOT / "nginx/prod/templates/default.conf.template").read_text()
        self.assertNotIn("upstream spring_backend", template)
        self.assertIn("resolver 127.0.0.11", template)
        self.assertNotIn("$proxy_add_x_forwarded_for", template)
        for header in ("Forwarded \"\"", "X-Forwarded-For $remote_addr",
                       "X-Forwarded-Host $server_name", "X-Forwarded-Port $server_port",
                       "X-Forwarded-Prefix \"\"", "X-Forwarded-Ssl on"):
            self.assertGreaterEqual(template.count(header), 2, header)

    def test_nginx_request_id_reaches_the_app_and_the_access_log(self):
        for name, formats, proxies in (("nginx/prod/templates/default.conf.template", "nginx/prod/nginx.conf", None),
                                       ("nginx/nginx.conf", "nginx/nginx.conf", "http://spring_backend")):
            with self.subTest(name=name):
                for log_format in re.findall(r"log_format [^;]+;", (ROOT / formats).read_text()):
                    self.assertIn("rid=$request_id'", log_format)
                for location in re.findall(r"location [^{]+\{([^}]*)\}", (ROOT / name).read_text()):
                    # location에 proxy_set_header가 하나라도 있으면 server의 값이 통째로 사라진다.
                    if "proxy_set_header" in location and (proxies is None or proxies in location):
                        self.assertIn("proxy_set_header X-Trace-Id $request_id;", location)
        server = re.sub(r"location [^{]+\{[^}]*\}", "", (ROOT / "nginx/prod/templates/default.conf.template").read_text())
        self.assertIn("proxy_set_header X-Trace-Id $request_id;", server)
        # promtail은 로그의 tag로 컨테이너를 구분한다. 없으면 Nginx 줄이 Loki에 들어가지 않는다.
        self.assertEqual(self.config()["services"]["nginx"]["logging"]["options"]["tag"], "{{.Name}}")

    def test_api_trusts_exactly_the_fixed_docker_network(self):
        config = self.config(AUTH_PROXY_TRUSTEDCIDRS="0.0.0.0/0")
        network = config["networks"]["widyu-network"]
        self.assertEqual(config["services"]["widyu-api"]["environment"]["AUTH_PROXY_TRUSTEDCIDRS"],
                         network["ipam"]["config"][0]["subnet"])
        for service in ("widyu-api", "nginx"):
            self.assertIn("widyu-network", config["services"][service]["networks"])

    def test_nginx_replaces_spring_security_headers(self):
        template = (ROOT / "nginx/prod/templates/default.conf.template").read_text()
        hsts = re.search(r'add_header Strict-Transport-Security "([^"]+)" always;', template).group(1)
        self.assertRegex(hsts, r"^max-age=[0-9]+$")
        for header in ("Strict-Transport-Security", "X-Frame-Options", "X-Content-Type-Options"):
            self.assertIn(f"add_header {header} ", template)
            self.assertIn(f"proxy_hide_header {header};", template)
        # location에 add_header나 proxy_hide_header가 하나라도 있으면 server의 값이 통째로 사라진다.
        for location in re.findall(r"location [^{]+\{([^}]*)\}", template):
            self.assertNotIn("add_header", location)
            self.assertNotIn("proxy_hide_header", location)

    def test_auth_settings_are_required_for_deployment(self):
        config = self.config()
        for key in ("AUTH_PROXY_TRUSTEDCIDRS", "AUTH_LIMITS_SMSGLOBALDAY"):
            for value in (None, "", " "):
                with self.subTest(key=key, value=value):
                    candidate = json.loads(json.dumps(config))
                    candidate["services"]["widyu-api"]["environment"][key] = value
                    with self.assertRaisesRegex(ValueError, key):
                        validator.validate(candidate)

    def test_auth_cidrs_reject_invalid_addresses_and_prefixes(self):
        config = self.config()
        for value in ("proxy.example.com/24", "192.0.2.1", "192.0.2.1/33",
                      "2001:db8::/129", "300.0.0.1/24", "192.0.2.1/255.255.255.0",
                      "192.0.2.1/-1", "fe80::1%eth0/64", "192.0.2.1/32,",
                      "192.0.2.1/32,,::1/128"):
            with self.subTest(value=value):
                config["services"]["widyu-api"]["environment"]["AUTH_PROXY_TRUSTEDCIDRS"] = value
                with self.assertRaisesRegex(ValueError, "AUTH_PROXY_TRUSTEDCIDRS"):
                    validator.validate(config)

    def test_auth_budget_is_a_positive_java_integer(self):
        config = self.config()
        environment = config["services"]["widyu-api"]["environment"]
        for value in ("0", "-1", "1.5", "1_000", "abc", "2147483648"):
            with self.subTest(value=value):
                environment["AUTH_LIMITS_SMSGLOBALDAY"] = value
                with self.assertRaisesRegex(ValueError, "AUTH_LIMITS_SMSGLOBALDAY"):
                    validator.validate(config)
        for value in ("1", "2147483647"):
            environment["AUTH_LIMITS_SMSGLOBALDAY"] = value
            validator.validate(config)

    def test_auth_cidrs_accept_ipv4_ipv6_and_host_bits(self):
        config = self.config()
        for value in ("192.0.2.1/32", "2001:db8::1/128", "192.0.2.10/24, 2001:db8::1/64"):
            with self.subTest(value=value):
                config["services"]["widyu-api"]["environment"]["AUTH_PROXY_TRUSTEDCIDRS"] = value
                validator.validate(config)

    def run_prod_up_with_fakes(self, nginx_test_return=0, monitoring_return=0):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            release_root = temporary / "release"
            bin_directory = temporary / "bin"
            bin_directory.mkdir()
            log_file = temporary / "commands.log"
            release_script = release_root / "scripts/docker/prod-up.sh"
            release_script.parent.mkdir(parents=True)
            shutil.copyfile(ROOT / "scripts/docker/prod-up.sh", release_script)
            admin_index = release_root / "admin/dist/index.html"
            admin_index.parent.mkdir(parents=True)
            admin_index.write_text("built admin asset")
            environment_file = temporary / "production.env"
            environment_file.write_text("")
            for command, body in {
                    "docker": "printf '%s\\n' \"$*\" >> \"$FAKE_LOG\"\n"
                              "case \"$*\" in *'nginx nginx -t'*) exit \"${FAKE_NGINX_TEST_RC:-0}\";; "
                              "*'node-exporter prometheus loki promtail grafana'*) exit \"${FAKE_MONITOR_RC:-0}\";; esac\n",
                    "curl": "printf 'curl %s\\n' \"$*\" >> \"$FAKE_LOG\"\n",
                    "flock": "exit 0\n",
                    "python3": "exit 0\n",
            }.items():
                executable = bin_directory / command
                executable.write_text("#!/usr/bin/env bash\nset -eu\n" + body)
                executable.chmod(0o755)
            environment = os.environ | {
                "PATH": f"{bin_directory}:{os.environ['PATH']}", "FAKE_LOG": str(log_file),
                "FAKE_NGINX_TEST_RC": str(nginx_test_return),
                "FAKE_MONITOR_RC": str(monitoring_return), "PROD_ENV_FILE": str(environment_file),
                "PROD_DEPLOY_LOCK_FILE": str(temporary / "deploy.lock"),
                "DOCKER_IMAGE_NAME": "example/api", "IMAGE_TAG": "a" * 40,
                "PROD_DOMAIN": "prod.example.com",
            }
            result = subprocess.run(["bash", str(release_script)], cwd=release_root,
                                    env=environment, capture_output=True, text=True)
            commands = log_file.read_text().splitlines() if log_file.exists() else [result.stderr]
        return result, commands

    def test_monitoring_failure_keeps_api_and_nginx_recovery_complete(self):
        result, commands = self.run_prod_up_with_fakes(monitoring_return=1)
        self.assertNotEqual(result.returncode, 0)
        api = next((index for index, command in enumerate(commands)
                    if "up -d --wait --wait-timeout 240 --no-build --no-deps widyu-api" in command), None)
        self.assertIsNotNone(api, (commands, result.stdout, result.stderr))
        nginx = next(index for index, command in enumerate(commands) if "force-recreate nginx" in command)
        https_health = next(index for index, command in enumerate(commands)
                            if "https://prod.example.com/actuator/health" in command)
        monitoring = next(index for index, command in enumerate(commands) if "node-exporter" in command)
        self.assertLess(api, nginx)
        self.assertLess(nginx, https_health)
        self.assertLess(https_health, monitoring)
        self.assertNotIn("Production deployment succeeded", result.stdout)

    def test_nginx_precheck_failure_stops_before_api_replacement(self):
        result, commands = self.run_prod_up_with_fakes(nginx_test_return=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(any("nginx nginx -t" in command for command in commands), commands)
        self.assertFalse(any("up -d --wait --wait-timeout 240 --no-build --no-deps widyu-api" in command
                             for command in commands))


if __name__ == "__main__":
    unittest.main()
