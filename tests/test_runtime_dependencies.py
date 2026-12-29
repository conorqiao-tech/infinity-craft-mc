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
from unittest.mock import patch
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
import check_crossplay
import benchmark_helpers
import prepare_crossplay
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

    def test_prepare_refuses_linked_ancestor_before_any_mutation(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            outside = temp / "outside"
            outside_mods = outside / "mods"
            outside_mods.mkdir(parents=True)
            sentinel_old = outside_mods / "Infinity-Armor-0.0.1.jar"
            sentinel_via = outside_mods / "ViaFabric-old.jar"
            sentinel_old.write_bytes(b"keep-old-mod")
            sentinel_via.write_bytes(b"keep-old-via")

            fake_root = temp / "checkout"
            (fake_root / "server").mkdir(parents=True)
            (fake_root / "server/fabric").symlink_to(outside)

            with patch.object(prepare_crossplay, "ROOT", fake_root):
                with self.assertRaisesRegex(ValueError, "symbolic-link"):
                    prepare_crossplay.prepare()

            self.assertEqual(sentinel_old.read_bytes(), b"keep-old-mod")
            self.assertEqual(sentinel_via.read_bytes(), b"keep-old-via")
            self.assertEqual(sorted(p.name for p in outside_mods.iterdir()), [
                "Infinity-Armor-0.0.1.jar",
                "ViaFabric-old.jar",
            ])

    def test_check_crossplay_refuses_linked_disposable_runtime_and_mods_with_sentinels_intact(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            outside_runtime = temp / "outside_runtime"
            (outside_runtime / "world").mkdir(parents=True)
            world_sentinel = outside_runtime / "world/level.dat"
            world_sentinel.write_bytes(b"keep-world")
            root_one = temp / "checkout_one"
            (root_one / "research").mkdir(parents=True)
            (root_one / "research/integration").symlink_to(outside_runtime)
            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                check_crossplay.clean_disposable_runtime(root_one, ["default", "exclusive-0"])
            self.assertEqual(world_sentinel.read_bytes(), b"keep-world")

            outside_mods = temp / "outside_mods"
            outside_mods.mkdir(parents=True)
            jar_sentinel = outside_mods / "sentinel.jar"
            jar_sentinel.write_bytes(b"keep-jar")
            root_two = temp / "checkout_two"
            (root_two / "research/integration").mkdir(parents=True)
            (root_two / "research/integration/mods").symlink_to(outside_mods)
            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                check_crossplay.clean_disposable_runtime(root_two, ["default", "exclusive-0"])
            self.assertEqual(jar_sentinel.read_bytes(), b"keep-jar")

    def test_check_crossplay_refuses_linked_group_launcher_before_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            external_sentinel = temp / "external-launcher.jar"
            external_sentinel.write_bytes(b"keep-external-launcher")
            fake_root = temp / "checkout"
            group_dir = fake_root / "research/integration-exclusive-0"
            (group_dir / "world").mkdir(parents=True)
            world_sentinel = group_dir / "world/level.dat"
            world_sentinel.write_bytes(b"keep-group-world")
            group_launcher = group_dir / "fabric-server-launch.jar"
            group_launcher.symlink_to(external_sentinel)

            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                check_crossplay.validate_disposable_runtime(fake_root, ["default", "exclusive-0"])
            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                check_crossplay.clean_disposable_runtime(fake_root, ["default", "exclusive-0"])
            self.assertEqual(external_sentinel.read_bytes(), b"keep-external-launcher")
            self.assertEqual(world_sentinel.read_bytes(), b"keep-group-world")

            source_runtime = temp / "source_runtime"
            source_runtime.mkdir()
            (source_runtime / "fabric-server-launch.jar").write_bytes(b"new-launcher")
            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                benchmark_helpers.copy_cached_runtime(source_runtime, group_dir, root=fake_root)
            self.assertEqual(external_sentinel.read_bytes(), b"keep-external-launcher")

    def test_check_crossplay_refuses_directory_group_launcher_and_file_removal_target_before_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            fake_root = temp / "checkout"
            default_world = fake_root / "research/integration/world"
            default_world.mkdir(parents=True)
            default_world_sentinel = default_world / "level.dat"
            default_world_sentinel.write_bytes(b"keep-default-world")
            group_dir = fake_root / "research/integration-exclusive-0"
            (group_dir / "world").mkdir(parents=True)
            group_world_sentinel = group_dir / "world/level.dat"
            group_world_sentinel.write_bytes(b"keep-group-world")
            group_launcher_dir = group_dir / "fabric-server-launch.jar"
            group_launcher_dir.mkdir()
            group_launcher_sentinel = group_launcher_dir / "keep.txt"
            group_launcher_sentinel.write_bytes(b"keep-dir")

            with self.assertRaisesRegex(ValueError, "non-regular"):
                check_crossplay.validate_disposable_runtime(fake_root, ["default", "exclusive-0"])
            with self.assertRaisesRegex(ValueError, "non-regular"):
                check_crossplay.clean_disposable_runtime(fake_root, ["default", "exclusive-0"])
            self.assertEqual(default_world_sentinel.read_bytes(), b"keep-default-world")
            self.assertEqual(group_world_sentinel.read_bytes(), b"keep-group-world")
            self.assertEqual(group_launcher_sentinel.read_bytes(), b"keep-dir")

            fake_root_two = temp / "checkout_two"
            default_world_two_dir = fake_root_two / "research/integration/world"
            default_world_two_dir.mkdir(parents=True)
            default_world_two = default_world_two_dir / "level.dat"
            default_world_two.write_bytes(b"keep-default-world-2")
            group_dir_two = fake_root_two / "research/integration-exclusive-0"
            (group_dir_two / "world").mkdir(parents=True)
            group_world_two = group_dir_two / "world/level.dat"
            group_world_two.write_bytes(b"keep-group-world-2")
            bad_libraries = group_dir_two / "libraries"
            bad_libraries.write_bytes(b"not-a-directory")

            with self.assertRaisesRegex(ValueError, "non-directory"):
                check_crossplay.validate_disposable_runtime(fake_root_two, ["default", "exclusive-0"])
            with self.assertRaisesRegex(ValueError, "non-directory"):
                check_crossplay.clean_disposable_runtime(fake_root_two, ["default", "exclusive-0"])
            self.assertEqual(default_world_two.read_bytes(), b"keep-default-world-2")
            self.assertEqual(group_world_two.read_bytes(), b"keep-group-world-2")
            self.assertEqual(bad_libraries.read_bytes(), b"not-a-directory")

    def test_prepare_preserves_lock_and_old_jars_when_last_prune_candidate_is_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            fake_root = Path(directory) / "checkout"
            mods = fake_root / "server/fabric/mods"
            mods.mkdir(parents=True)
            old_mod = mods / "Infinity-Armor-0.0.1.jar"
            old_mod.write_bytes(b"old-mod")
            bad_dir = mods / "ViaVersion-old.jar"
            bad_dir.mkdir()
            lock_path = fake_root / "server/dependencies.lock.json"
            lock_path.write_text('{"keep": true}\n', encoding="utf-8")
            with patch.object(prepare_crossplay, "ROOT", fake_root):
                with self.assertRaisesRegex(ValueError, "non-regular"):
                    prepare_crossplay.prepare()
            self.assertEqual(old_mod.read_bytes(), b"old-mod")
            self.assertEqual(lock_path.read_text(encoding="utf-8"), '{"keep": true}\n')
            self.assertTrue(bad_dir.is_dir())

    def test_prepare_preserves_old_jars_on_malformed_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            fake_root = Path(directory) / "checkout"
            mods = fake_root / "server/fabric/mods"
            mods.mkdir(parents=True)
            old_mod = mods / "Infinity-Armor-0.0.1.jar"
            old_via = mods / "ViaFabric-old.jar"
            old_mod.write_bytes(b"old-mod")
            old_via.write_bytes(b"old-via")
            (fake_root / "server/dependencies.lock.json").write_text("{malformed", encoding="utf-8")
            with patch.object(prepare_crossplay, "ROOT", fake_root):
                with self.assertRaises(json.JSONDecodeError):
                    prepare_crossplay.prepare()
            self.assertEqual(old_mod.read_bytes(), b"old-mod")
            self.assertEqual(old_via.read_bytes(), b"old-via")

    def test_prepare_preserves_all_old_jars_when_last_prune_candidate_is_symlink(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            external_sentinel = temp / "external.jar"
            external_sentinel.write_bytes(b"keep-external")
            fake_root = temp / "checkout"
            mods = fake_root / "server/fabric/mods"
            mods.mkdir(parents=True)
            old_mod = mods / "Infinity-Armor-0.0.1.jar"
            old_mod.write_bytes(b"old-mod")
            linked_last = mods / "ViaVersion-old.jar"
            linked_last.symlink_to(external_sentinel)
            (fake_root / "server/dependencies.lock.json").write_text("{}", encoding="utf-8")
            with patch.object(prepare_crossplay, "ROOT", fake_root):
                with self.assertRaisesRegex(ValueError, "symbolic-link"):
                    prepare_crossplay.prepare()
            self.assertEqual(old_mod.read_bytes(), b"old-mod")
            self.assertEqual(external_sentinel.read_bytes(), b"keep-external")

    def test_runtime_mod_inputs_refuses_linked_ancestor(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            outside = temp / "outside"
            (outside / "mods").mkdir(parents=True)
            fake_root = temp / "checkout"
            (fake_root / "server").mkdir(parents=True)
            (fake_root / "server/fabric").symlink_to(outside)
            with self.assertRaisesRegex(ValueError, "symbolic-link"):
                pins.runtime_mod_inputs(fake_root, allow_download=False)

    def test_check_crossplay_rejects_same_count_wrong_case_id(self):
        manifest = json.loads((ROOT / "java/src/gametest/resources/fabric.mod.json").read_text(encoding="utf-8"))
        declared = sorted(check_crossplay.expected_case_ids(
            ROOT / "java/src",
            manifest["entrypoints"]["fabric-gametest"],
            mod_id=manifest["id"],
        ))
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            good_xml = temp / "good.xml"
            good_body = "".join(f'<testcase name="{name}"/>' for name in ["minecraft:always_pass", *declared])
            good_xml.write_text(f"<testsuites><testsuite>{good_body}</testsuite></testsuites>", encoding="utf-8")
            self.assertEqual(len(check_crossplay.verify_aggregate_report(good_xml, ROOT)), len(declared))

            bad_ids = ["convergence_tests:substituted_fake_case", *declared[1:]]
            self.assertEqual(len(bad_ids), len(declared))
            bad_xml = temp / "bad.xml"
            bad_body = "".join(f'<testcase name="{name}"/>' for name in ["minecraft:always_pass", *bad_ids])
            bad_xml.write_text(f"<testsuites><testsuite>{bad_body}</testsuite></testsuites>", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "differ from declared cases"):
                check_crossplay.verify_aggregate_report(bad_xml, ROOT)

    def test_release_checks_survive_optimized_python_mode(self):
        manifest = json.loads((ROOT / "java/src/gametest/resources/fabric.mod.json").read_text(encoding="utf-8"))
        declared = sorted(check_crossplay.expected_case_ids(
            ROOT / "java/src",
            manifest["entrypoints"]["fabric-gametest"],
            mod_id=manifest["id"],
        ))
        with tempfile.TemporaryDirectory() as directory:
            bad_xml = Path(directory) / "bad.xml"
            bad_ids = ["convergence_tests:substituted_fake_case", *declared[1:]]
            bad_body = "".join(f'<testcase name="{name}"/>' for name in ["minecraft:always_pass", *bad_ids])
            bad_xml.write_text(f"<testsuites><testsuite>{bad_body}</testsuite></testsuites>", encoding="utf-8")
            code = "\n".join([
                "import sys",
                "from pathlib import Path",
                "sys.path.insert(0, 'tools')",
                "import check_crossplay, package_crossplay, prepare_crossplay, runtime_dependencies",
                "if __debug__:",
                "    raise SystemExit('EXPECTED_OPTIMIZED_MODE')",
                "for mod, name in ((check_crossplay, 'CHECK'), (package_crossplay, 'PACKAGE'), (prepare_crossplay, 'PREPARE')):",
                "    try:",
                "        mod._require(False, 'boom')",
                "        raise SystemExit(name + '_FAILED_TO_RAISE')",
                "    except RuntimeError:",
                "        pass",
                "try:",
                "    runtime_dependencies.verify_lock({'minecraft': '26.4.1', 'version': '2.13.0-explore.52', 'downloads': [], 'bundled': []})",
                "    raise SystemExit('LOCK_FAILED_TO_RAISE')",
                "except ValueError:",
                "    pass",
                "try:",
                f"    check_crossplay.verify_aggregate_report(Path({str(bad_xml)!r}), Path.cwd())",
                "    raise SystemExit('ID_FAILED_TO_RAISE')",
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
