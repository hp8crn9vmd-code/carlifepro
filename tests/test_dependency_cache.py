"""Unit checks for the test-only dependency prefetcher; no network."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from dependency_cache import fetch, MAVEN

class CacheTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name) / "test.jar"
        self.data = b"synthetic dependency"
        self.digest = hashlib.sha256(self.data).hexdigest()
        self.url = MAVEN + "test.jar"

    def test_verified_cache_needs_no_network(self):
        self.path.write_bytes(self.data)
        with patch("dependency_cache.subprocess.run") as run:
            fetch(self.url, self.path, self.digest, offline=True)
            run.assert_not_called()

    def test_corruption_fails_closed(self):
        self.path.write_bytes(b"corrupt")
        with patch("dependency_cache.subprocess.run") as run:
            with self.assertRaisesRegex(ValueError, "mismatch"):
                fetch(self.url, self.path, self.digest)
            run.assert_not_called()
        self.assertEqual(self.path.read_bytes(), b"corrupt")

    def test_offline_missing_fails(self):
        with patch("dependency_cache.subprocess.run") as run:
            with self.assertRaisesRegex(ValueError, "Offline"):
                fetch(self.url, self.path, self.digest, offline=True)
            run.assert_not_called()

    def test_download_verified_before_promotion_and_retry_configured(self):
        def download(cmd, check):
            self.assertTrue(check)
            self.assertEqual(cmd[cmd.index("--retry") + 1], "5")
            self.assertIn("--retry-max-time", cmd)
            Path(cmd[-1]).write_bytes(self.data)
        with patch("dependency_cache.subprocess.run", side_effect=download):
            fetch(self.url, self.path, self.digest)
        self.assertEqual(self.path.read_bytes(), self.data)

    def test_invalid_download_never_promoted(self):
        def download(cmd, check):
            Path(cmd[-1]).write_bytes(b"wrong")
        with patch("dependency_cache.subprocess.run", side_effect=download):
            with self.assertRaisesRegex(ValueError, "mismatch"):
                fetch(self.url, self.path, self.digest)
        self.assertFalse(self.path.exists())
        self.assertEqual(list(self.path.parent.iterdir()), [])

    def test_network_failure_never_promoted(self):
        with patch("dependency_cache.subprocess.run", side_effect=subprocess.CalledProcessError(22, ["curl"])):
            with self.assertRaises(subprocess.CalledProcessError):
                fetch(self.url, self.path, self.digest)
        self.assertFalse(self.path.exists())

if __name__ == "__main__":
    unittest.main()
