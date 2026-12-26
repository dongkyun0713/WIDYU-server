"""LLD-0234: 운영 관측 구성이 실제 Compose, Java 로그 문구와 어긋나지 않는지 확인한다."""
from pathlib import Path
import re
import unittest

import test_prod_config

ROOT = Path(__file__).resolve().parents[2]
ALERTING = ROOT / "monitoring/grafana/alerting-prod"
JAVA = ROOT / "backend/widyu-api/src/main/java"


class ProductionMonitoringTest(unittest.TestCase):
    config = test_prod_config.ProductionComposeTest.config

    def test_every_production_container_has_a_log_limit_and_name_tag(self):
        services = self.config()["services"]
        for name, service in services.items():
            with self.subTest(service=name):
                options = service["logging"]["options"]
                self.assertTrue(options.get("max-size") and options.get("max-file"))
        promtail = (ROOT / "monitoring/promtail/promtail-config.prod.yml").read_text()
        collected = re.search(r'service!~"([^"]+)"', promtail).group(1).split("|")
        names = {service.get("container_name"): service for service in services.values()}
        for container in collected:
            if container == "widyu-stage0":  # 이미지가 있을 때만 켜지는 profile
                continue
            self.assertEqual(names[container]["logging"]["options"]["tag"], "{{.Name}}")

    def test_production_uses_only_production_monitoring_files(self):
        services = self.config()["services"]
        sources = [mount["source"] for name in ("grafana", "prometheus", "promtail", "loki")
                   for mount in services[name]["volumes"] if mount["type"] == "bind"]
        self.assertTrue(any(source.endswith("monitoring/grafana/alerting-prod") for source in sources))
        for source in sources:
            self.assertFalse(source.endswith(("provisioning/alerting", "provisioning/dashboards", "docker.sock")), source)
        self.assertNotIn("alert-relay", services)

    def test_discord_webhook_is_required_without_printing_it(self):
        for value in ("https://example.com/api/webhooks/1/secret-part", "http://discord.com/api/webhooks/1/secret-part"):
            with self.subTest(value=value):
                with self.assertRaisesRegex(ValueError, "DISCORD_WEBHOOK_URL") as raised:
                    test_prod_config.validator.validate(self.config(DISCORD_WEBHOOK_URL=value))
                self.assertNotIn("secret-part", str(raised.exception))

    def test_log_alerts_match_messages_in_java(self):
        rules = (ALERTING / "rules.yml").read_text()
        java = "\n".join(path.read_text() for path in JAVA.rglob("*.java"))
        for text, message in (
                ("[FCM_FAILED]", 'log.error("[FCM_FAILED] Type={} Emergency={} Related={} Recipient={} Attempts={} Reason={}"'),
                ("심박 위급 사건 열기 실패", 'log.error("심박 위급 사건 열기 실패, 심박 저장은 유지: memberId={}"'),
                ("인시던트 열기 실패", 'log.warn("인시던트 열기 실패: memberId={},'),
                ("SCHEDULER", '"[SCHEDULER] Task='), ("WS_EXCEPTION", '"[WS_EXCEPTION] Api='),
                ("websocket_work_rejected_total", '"websocket.work.rejected"'),
                ("heart_ai_request_seconds_count", '"heart.ai.request"'),
                ("fcm_degraded_(dropped|skipped)_total", '"fcm.degraded.dropped"'),
                ("fcm_degraded_(dropped|skipped)_total", '"fcm.degraded.skipped"')):
            with self.subTest(text=text):
                self.assertIn(text, rules)
                self.assertIn(message, java)

    def test_certificate_metric_names_match_the_renewal_script(self):
        script = (ROOT / "scripts/ssl/prod-cert.sh").read_text()
        rules = (ALERTING / "rules.yml").read_text()
        for name in set(re.findall(r"widyu_tls_\w+", rules)):
            self.assertIn(f"\n{name} ", script)
        directory = re.search(r"METRICS_DIR:-([^}]+)}", script).group(1)
        self.assertIn(f"--collector.textfile.directory=/rootfs{directory}", self.config()["services"]["node-exporter"]["command"])


if __name__ == "__main__":
    unittest.main()
