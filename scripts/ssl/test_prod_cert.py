"""LLD-0234: 갱신 스크립트가 Nginx가 실제로 내보내는 인증서를 확인한 뒤에만 성공을 기록하는지 확인한다."""
import os
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SCRIPT = Path(__file__).with_name("prod-cert.sh")


class ProductionCertificateTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.metric = self.root / "widyu_tls.prom"
        self.log = self.root / "commands.log"
        for name in ("old", "new"):
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30",
                            "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
                            "-keyout", self.root / f"{name}.key", "-out", self.root / f"{name}.pem"],
                           check=True, capture_output=True)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(self.root / "old.pem", self.root / "old.key")
        server = ThreadingHTTPServer(("127.0.0.1", 0), BaseHTTPRequestHandler)
        server.handle_error = lambda *_: None
        server.socket = context.wrap_socket(server.socket, server_side=True)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        self.port = server.server_address[1]

    def renew(self, file_on_disk, renew_code=0):
        fake = self.root / "docker"
        fake.write_text(f"#!/usr/bin/env bash\necho \"$*\" >> '{self.log}'\n"
                        f"case \"$*\" in run*) exit {renew_code};; *' cat '*) cat '{self.root}/{file_on_disk}.pem';; esac\n")
        fake.chmod(0o755)
        return subprocess.run(["bash", str(SCRIPT), "renew", "localhost"], capture_output=True, text=True, env={
            "PATH": f"{self.root}:{os.environ['PATH']}", "METRICS_DIR": str(self.root),
            "HTTPS_PORT": str(self.port), "SSL_CERT_FILE": str(self.root / "old.pem")})

    def test_records_success_without_reload_when_the_certificate_is_served(self):
        result = self.renew("old")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("widyu_tls_cert_not_after_seconds ", self.metric.read_text())
        self.assertNotIn("reload", self.log.read_text())

    def test_reload_that_keeps_the_old_certificate_is_a_failure(self):
        result = self.renew("new")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("nginx -s reload", self.log.read_text())
        self.assertFalse(self.metric.exists())

    def test_failed_renewal_keeps_the_last_success(self):
        self.metric.write_text("before")
        self.assertNotEqual(self.renew("old", renew_code=1).returncode, 0)
        self.assertEqual(self.metric.read_text(), "before")


if __name__ == "__main__":
    unittest.main()
