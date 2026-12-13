"""QA-03: real curl against a controlled local HTTPS fixture (no external network)."""
import hashlib
import http.server
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from dependency_cache import fetch, MAVEN

HOST = "repo.maven.apache.org"
BODY = b"QA-03 synthetic dependency"
DIGEST = hashlib.sha256(BODY).hexdigest()


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.requests.append(time.monotonic())
        code = self.server.codes[min(len(self.server.requests) - 1, len(self.server.codes) - 1)]
        self.send_response(code)
        if code == 429:
            self.send_header("Retry-After", "1")
        body = BODY if code == 200 else b"rate limited"
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class RateLimitTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.root = Path(cls.tmp.name)
        cls.cert = cls.root / "cert.pem"
        cls.key = cls.root / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048",
                        "-nodes", "-days", "1", "-subj", "/CN=" + HOST,
                        "-addext", "subjectAltName=DNS:" + HOST,
                        "-keyout", str(cls.key), "-out", str(cls.cert)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def run_fixture(self, codes, expect_success, digest=DIGEST):
        with tempfile.TemporaryDirectory(dir=self.root) as tmp:
            dest = Path(tmp) / "dependency.jar"
            server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(self.cert, self.key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            server.codes = codes
            server.requests = []
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            real_run = subprocess.run

            def redirected_run(cmd, **kwargs):
                self.assertEqual(cmd[0], "curl")
                self.assertIn("--retry", cmd)
                self.assertIn("=https", cmd)
                # Keep real production curl arguments intact; route only this
                # fixture hostname to loopback, with its own trusted certificate.
                extra = ["--noproxy", "*", "--connect-to",
                         f"{HOST}:443:127.0.0.1:{server.server_port}",
                         "--cacert", str(self.cert)]
                return real_run(cmd[:1] + extra + cmd[1:], **kwargs)

            try:
                with patch("dependency_cache.subprocess.run", side_effect=redirected_run):
                    if expect_success:
                        fetch(MAVEN + "qa03-fixture.jar", dest, digest)
                    elif codes[-1] == 200:
                        with self.assertRaisesRegex(ValueError, "mismatch"):
                            fetch(MAVEN + "qa03-fixture.jar", dest, digest)
                    else:
                        with self.assertRaises(subprocess.CalledProcessError) as error:
                            fetch(MAVEN + "qa03-fixture.jar", dest, digest)
                        self.assertEqual(error.exception.returncode, 22)
                if expect_success:
                    self.assertEqual(dest.read_bytes(), BODY)
                else:
                    self.assertFalse(dest.exists())
                    self.assertEqual(list(Path(tmp).iterdir()), [])
                return list(server.requests)
            finally:
                server.shutdown()
                server.server_close()
                worker.join(timeout=5)

    def test_two_429_then_success(self):
        calls = self.run_fixture([429, 429, 200], True)
        self.assertEqual(len(calls), 3)
        self.assertTrue(all(b - a >= 0.9 for a, b in zip(calls, calls[1:])))
        print("QA-03 actual HTTPS: 429, 429, 200; verified dependency installed", flush=True)

    def test_retry_budget_exhausted(self):
        calls = self.run_fixture([429], False)
        self.assertEqual(len(calls), 6)
        self.assertTrue(all(b - a >= 0.9 for a, b in zip(calls, calls[1:])))
        print("QA-03 actual HTTPS: six 429 responses; failed closed, no partial dependency", flush=True)

    def test_recovered_download_with_invalid_digest(self):
        calls = self.run_fixture([429, 200], False, "0" * 64)
        self.assertEqual(len(calls), 2)
        print("QA-03 actual HTTPS: recovered response with wrong hash rejected", flush=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
