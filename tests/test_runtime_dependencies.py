"""Verify official Minecraft 26.4.1 runtime pins and vendor-free artifact resolution."""
import copy
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
import runtime_dependencies as pins


def valid_lock(version="2.13.0-explore.52"):
    return {
        "minecraft": pins.MINECRAFT,
        "version": version,
        "downloads": [dict(entry) for entry in pins.LOCK_DOWNLOADS],
        "bundled": [
            {"path": path, "sha256": "a" * 64}
            for path in sorted(pins.expected_bundled_paths(version))
        ],
    }


class RuntimeDependencyTests(unittest.TestCase):
    def test_verify_lock_accepts_exact_26_4_1_lock_and_rejects_drift_or_supersets(self):
        lock = valid_lock()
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
        with self.assertRaisesRegex(ValueError, "download set mismatch"):
            pins.verify_lock(missing)

        extra_download = copy.deepcopy(lock)
        extra_download["downloads"].append({
            "path": "fabric/mods/extra-unpinned.jar",
            "url": "https://example.invalid/extra.jar",
            "sha256": "b" * 64,
        })
        with self.assertRaisesRegex(ValueError, "download set mismatch"):
            pins.verify_lock(extra_download)

        dup_download = copy.deepcopy(lock)
        dup_download["downloads"].append(copy.deepcopy(lock["downloads"][0]))
        with self.assertRaisesRegex(ValueError, "duplicate download path"):
            pins.verify_lock(dup_download)

        altered_sha = copy.deepcopy(lock)
        altered_sha["downloads"][0]["sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "differs from pinned upstream artifact"):
            pins.verify_lock(altered_sha)

        altered_url = copy.deepcopy(lock)
        altered_url["downloads"][0]["url"] = "https://example.invalid/launch.jar"
        with self.assertRaisesRegex(ValueError, "differs from pinned upstream artifact"):
            pins.verify_lock(altered_url)

        missing_bundled = copy.deepcopy(lock)
        missing_bundled["bundled"].pop()
        with self.assertRaisesRegex(ValueError, "bundled set mismatch"):
            pins.verify_lock(missing_bundled)

        extra_bundled = copy.deepcopy(lock)
        extra_bundled["bundled"].append({"path": "fabric/mods/extra.jar", "sha256": "c" * 64})
        with self.assertRaisesRegex(ValueError, "bundled set mismatch"):
            pins.verify_lock(extra_bundled)

        overlap_bundled = copy.deepcopy(lock)
        overlap_bundled["bundled"][0] = {"path": lock["downloads"][0]["path"], "sha256": "d" * 64}
        with self.assertRaisesRegex(ValueError, "overlaps downloads"):
            pins.verify_lock(overlap_bundled)

        bad_bundled_path = copy.deepcopy(lock)
        bad_bundled_path["bundled"][0]["path"] = "../escape.jar"
        with self.assertRaisesRegex(ValueError, "Unsafe or non-canonical"):
            pins.verify_lock(bad_bundled_path)

        bad_bundled_sha = copy.deepcopy(lock)
        bad_bundled_sha["bundled"][0]["sha256"] = "not-hex"
        with self.assertRaisesRegex(ValueError, "SHA-256 is invalid"):
            pins.verify_lock(bad_bundled_sha)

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

    def test_https_only_redirect_handler_refuses_downgrade_before_following(self):
        handler = pins._HttpsOnlyRedirectHandler()
        request = urllib.request.Request("https://example.invalid/start.jar")
        with self.assertRaisesRegex(ValueError, "redirect must use HTTPS"):
            handler.redirect_request(request, io.BytesIO(), 302, "Found", {}, "http://example.invalid/downgraded.jar")
        with self.assertRaisesRegex(ValueError, "redirect must use HTTPS"):
            handler.redirect_request(request, io.BytesIO(), 302, "Found", {}, "file:///etc/passwd")
        redirected = handler.redirect_request(
            request, io.BytesIO(), 302, "Found", {}, "https://cdn.example.invalid/verified.jar"
        )
        self.assertEqual(redirected.full_url, "https://cdn.example.invalid/verified.jar")

    def test_download_and_stage_refuse_destination_symlinks(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            victim = temp / "victim.txt"
            victim.write_bytes(b"do-not-overwrite")
            link = temp / "out.jar"
            link.symlink_to(victim)
            payload = b"verified-bytes"
            expected = hashlib.sha256(payload).hexdigest()
            with self.assertRaisesRegex(ValueError, "symbolic-link destination"):
                pins.download_verified("https://example.invalid/out.jar", link, expected)
            self.assertEqual(victim.read_bytes(), b"do-not-overwrite")

            fake_root = temp / "repo"
            server_dir = fake_root / "server"
            (server_dir / "fabric").mkdir(parents=True)
            real_launch = temp / "real-launch.jar"
            real_launch.write_bytes(b"fake-launch")
            (server_dir / "fabric/fabric-server-launch.jar").symlink_to(real_launch)
            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                pins.stage_downloads(fake_root, allow_download=False)

    def test_release_checks_survive_optimized_python_mode(self):
        code = "\n".join([
            "import sys",
            "sys.path.insert(0, 'tools')",
            "import package_crossplay, prepare_crossplay, runtime_dependencies",
            "if __debug__:",
            "    raise SystemExit('EXPECTED_OPTIMIZED_MODE')",
            "try:",
            "    package_crossplay._require(False, 'boom')",
            "    raise SystemExit('FAILED_TO_RAISE')",
            "except RuntimeError:",
            "    pass",
            "try:",
            "    prepare_crossplay._require(False, 'boom')",
            "    raise SystemExit('PREPARE_FAILED_TO_RAISE')",
            "except RuntimeError:",
            "    pass",
            "try:",
            "    runtime_dependencies.verify_lock({'minecraft': '26.4.1', 'version': '2.13.0-explore.52', 'downloads': [], 'bundled': []})",
            "    raise SystemExit('LOCK_FAILED_TO_RAISE')",
            "except ValueError:",
            "    pass",
            "print('OPTIMIZED_OK')",
        ])
        run = subprocess.run([sys.executable, "-O", "-c", code], cwd=ROOT, text=True, capture_output=True, check=True)
        self.assertIn("OPTIMIZED_OK", run.stdout)

    def test_checked_in_lock_and_framework_pin_match_26_4_1(self):
        lock = json.loads((ROOT / "server/dependencies.lock.json").read_text(encoding="utf-8"))
        pins.verify_lock(lock)
        pin_sha = (ROOT / "tools/gametest-framework.sha256").read_text(encoding="utf-8").split()[0]
        self.assertEqual(pin_sha, pins.FRAMEWORK_SHA256)
        self.assertEqual(pins.MINECRAFT, "26.4.1")
        self.assertEqual(pins.BEDROCK_PROTOCOLS, [2168, 2193, 2225, 2259])


if __name__ == "__main__":
    unittest.main()
