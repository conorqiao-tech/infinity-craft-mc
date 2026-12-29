"""Verify official Minecraft 26.4.1 runtime pins and vendor-free artifact resolution."""
import copy
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
import runtime_dependencies as pins


class RuntimeDependencyTests(unittest.TestCase):
    def test_verify_lock_accepts_pinned_26_4_1_lock_and_rejects_drift(self):
        lock = {
            "minecraft": pins.MINECRAFT,
            "version": "2.13.0-explore.52",
            "downloads": [dict(entry) for entry in pins.LOCK_DOWNLOADS],
            "bundled": [],
        }
        pins.verify_lock(lock)

        wrong_version = copy.deepcopy(lock)
        wrong_version["minecraft"] = "26.4-snapshot-5"
        with self.assertRaisesRegex(ValueError, "26.4.1"):
            pins.verify_lock(wrong_version)

        legacy = copy.deepcopy(lock)
        legacy["snapshot5"] = {"experimental": True}
        with self.assertRaisesRegex(ValueError, "legacy snapshot5"):
            pins.verify_lock(legacy)

        missing = copy.deepcopy(lock)
        missing["downloads"].pop()
        with self.assertRaisesRegex(ValueError, "missing pinned upstream download"):
            pins.verify_lock(missing)

        altered_sha = copy.deepcopy(lock)
        altered_sha["downloads"][0]["sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "differs from pinned upstream artifact"):
            pins.verify_lock(altered_sha)

        altered_url = copy.deepcopy(lock)
        altered_url["downloads"][0]["url"] = "https://example.invalid/launch.jar"
        with self.assertRaisesRegex(ValueError, "differs from pinned upstream artifact"):
            pins.verify_lock(altered_url)

    def test_resolve_artifact_prefers_verified_local_cache_and_refuses_corrupt_or_insecure(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            payload = b"verified-26.4.1-runtime-bytes"
            expected = hashlib.sha256(payload).hexdigest()
            jar = temp / "example.jar"
            jar.write_bytes(payload)

            resolved = pins.resolve_artifact(
                "example.jar",
                "https://example.invalid/example.jar",
                expected,
                search_dirs=(temp,),
                allow_download=False,
            )
            self.assertEqual(resolved, jar)

            jar.write_bytes(b"corrupted-bytes")
            with self.assertRaisesRegex(RuntimeError, "offline mode"):
                pins.resolve_artifact(
                    "example.jar",
                    "https://example.invalid/example.jar",
                    expected,
                    search_dirs=(temp,),
                    allow_download=False,
                )

            with self.assertRaisesRegex(ValueError, "HTTPS"):
                pins.download_verified("http://example.invalid/example.jar", temp / "out.jar", expected)

    def test_checked_in_lock_and_framework_pin_match_26_4_1(self):
        lock = json.loads((ROOT / "server/dependencies.lock.json").read_text(encoding="utf-8"))
        pins.verify_lock(lock)
        pin_sha = (ROOT / "tools/gametest-framework.sha256").read_text(encoding="utf-8").split()[0]
        self.assertEqual(pin_sha, pins.FRAMEWORK_SHA256)
        self.assertEqual(pins.MINECRAFT, "26.4.1")
        self.assertEqual(pins.BEDROCK_PROTOCOLS, [2168, 2193, 2225, 2259])


if __name__ == "__main__":
    unittest.main()
