#!/usr/bin/env python3
"""Run native GameTests with the exact release server mods, in an isolated test folder."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

from prepare_crossplay import VERSION, expected_native_tests
from runtime_dependencies import (
    FRAMEWORK,
    FRAMEWORK_SHA256,
    LOADER,
    MINECRAFT,
    atomic_copy_verified,
    atomic_write_bytes,
    digest as bounded_digest,
    framework_input,
    require_contained_regular_path,
    runtime_inputs_manifest,
)

ROOT = Path(__file__).resolve().parents[1]
VANILLA = "minecraft:always_pass"
GAMETEST_METHOD_RE = re.compile(
    r"@GameTest(?:\([^)]*\))?\s+(?:(?:public|protected|private|static|final)\s+)*void\s+([A-Za-z_][A-Za-z0-9_]*)\s*\("
)


def _require(condition, message):
    if not condition:
        raise RuntimeError(message)


def expected_case_ids(source_root, classes, mod_id="convergence_tests"):
    """Compute exact Fabric GameTest XML case identifiers declared in Java sources."""
    expected = set()
    for class_name in classes:
        java_file = source_root / "gametest/java" / (class_name.replace(".", "/") + ".java")
        text = java_file.read_text(encoding="utf-8")
        raw_count = len(re.findall(r"@GameTest\b", text))
        methods = GAMETEST_METHOD_RE.findall(text)
        if len(methods) != raw_count:
            raise ValueError(f"Could not parse every @GameTest method in {class_name}: {len(methods)} != {raw_count}")
        simple = class_name.rsplit(".", 1)[-1]
        for method in methods:
            snake = re.sub(r"([a-z])([A-Z])", r"\1_\2", f"{simple}_{method}").lower()
            identifier = f"{mod_id}:{snake}"
            if identifier in expected:
                raise ValueError(f"Duplicate declared GameTest identifier: {identifier}")
            expected.add(identifier)
    return expected


def group_cases(report, expected, expected_names=None):
    cases = list(ET.parse(report).getroot().iter("testcase"))
    names = [case.get("name") for case in cases]
    failed = [case.get("name") for case in cases
              if any(case.find(kind) is not None for kind in ("failure", "error", "skipped"))]
    if (len(cases) != expected or names.count(VANILLA) != 1 or None in names
            or len(set(names)) != len(names) or failed):
        raise ValueError(f"Expected {expected} unique passing cases with a vanilla control; "
                         f"found {len(cases)}, failing or skipped: {failed}")
    observed = [name for name in names if name != VANILLA]
    if expected_names is not None:
        expected_set = set(expected_names)
        if set(observed) != expected_set:
            missing = sorted(expected_set - set(observed))
            unexpected = sorted(set(observed) - expected_set)
            raise ValueError(
                f"Observed GameTest case IDs differ from declared cases (missing={missing[:5]}, unexpected={unexpected[:5]})"
            )
    return observed


def validate_total(groups, expected, expected_names=None):
    names = [name for group in groups for name in group]
    if len(names) + 1 != expected or len(set(names)) != len(names):
        raise ValueError(f"Expected {expected} unique cases including one vanilla control")
    if expected_names is not None and set(names) != set(expected_names):
        missing = sorted(set(expected_names) - set(names))
        unexpected = sorted(set(names) - set(expected_names))
        raise ValueError(
            f"Aggregated GameTest case IDs differ from declared suite (missing={missing[:5]}, unexpected={unexpected[:5]})"
        )
    return len(names) + 1


def verify_aggregate_report(report_path, root=ROOT):
    """Validate an aggregate GameTest XML report against exact declared case IDs."""
    manifest = json.loads((root / "java/src/gametest/resources/fabric.mod.json").read_text(encoding="utf-8"))
    classes = manifest["entrypoints"]["fabric-gametest"]
    declared_ids = expected_case_ids(root / "java/src", classes, mod_id=manifest["id"])
    return group_cases(report_path, 1 + len(declared_ids), expected_names=declared_ids)


def test_groups(manifest):
    registered = manifest["entrypoints"]["fabric-gametest"]
    isolated = manifest.get("custom", {}).get("infinity-isolated-gametests", [])
    exclusive = manifest.get("custom", {}).get("infinity-exclusive-gametests", [])
    if (not isinstance(isolated, list) or any(not isinstance(name, str) for name in isolated)
        or len(set(isolated)) != len(isolated) or not set(isolated) <= set(registered)):
        raise ValueError("Isolated tests must be unique registered native test classes")
    if (not isinstance(exclusive, list) or any(not isinstance(name, str) for name in exclusive)
        or len(set(exclusive)) != len(exclusive) or not set(exclusive) <= set(registered)
        or set(exclusive) & set(isolated)):
        raise ValueError("Exclusive tests must be unique registered classes outside the shared isolated group")
    regular = [name for name in registered if name not in isolated and name not in exclusive]
    shared = [(label, names) for label, names in (("default", regular), ("native-play", isolated)) if names]
    return shared + [("exclusive-" + str(i), [name]) for i, name in enumerate(exclusive)]


def selected_test_jar(source, destination, classes, *, root=None):
    buffer = io.BytesIO()
    with zipfile.ZipFile(source) as original, zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as result:
        for item in original.infolist():
            data = original.read(item.filename)
            if item.filename == "fabric.mod.json":
                manifest = json.loads(data)
                manifest["entrypoints"]["fabric-gametest"] = classes
                data = json.dumps(manifest, indent=2).encode()
            result.writestr(item, data)
    atomic_write_bytes(destination, buffer.getvalue(), root=root)


def _require_optional_dir(root, relative):
    checked = require_contained_regular_path(root, relative)
    if checked.is_symlink() or (checked.exists() and not checked.is_dir()):
        raise ValueError("Refusing symbolic-link or non-directory disposable path: " + str(checked))
    return checked


def _require_optional_file(root, relative):
    checked = require_contained_regular_path(root, relative)
    if checked.is_symlink() or (checked.exists() and not checked.is_file()):
        raise ValueError("Refusing symbolic-link or non-regular disposable file: " + str(checked))
    return checked


def validate_disposable_runtime(root, labels):
    """Validate every disposable runtime path, ancestor, and existing file type from root before any cleanup."""
    fixed_dirs = (
        "research",
        "research/integration",
        "research/integration/world",
        "research/integration/mods",
        "research/integration/config",
        "research/integration/config/polymer",
        "research/integration/libraries",
        "research/integration/versions",
        "research/integration/.fabric",
        "research/integration/.fabric/server",
    )
    fixed_files = (
        "research/integration/config/polymer/auto-host.json",
        "research/integration/fabric-server-launch.jar",
        "research/integration/results.xml",
        "research/integration/provenance.json",
        "research/integration/integration.log",
        f"research/integration/mods/{FRAMEWORK}",
        f"research/integration/.fabric/server/{MINECRAFT}-server.jar",
        f"research/integration/.fabric/server/fabric-loader-server-{LOADER}-minecraft-{MINECRAFT}.jar",
    )
    for relative in fixed_dirs:
        _require_optional_dir(root, relative)
    for relative in fixed_files:
        _require_optional_file(root, relative)
    mods = _require_optional_dir(root, "research/integration/mods")
    if mods.is_dir():
        for jar in sorted(mods.glob("*.jar")):
            checked = require_contained_regular_path(root, f"research/integration/mods/{jar.name}")
            if checked.is_symlink() or not checked.is_file():
                raise ValueError("Refusing symbolic-link or non-regular disposable jar: " + str(checked))
    for label in labels:
        _require_optional_file(root, f"research/integration/results-{label}.xml")
        _require_optional_file(root, f"research/integration/integration-{label}.log")
        if label != "default":
            base = f"research/integration-{label}"
            for suffix in (
                "",
                "/world",
                "/libraries",
                "/versions",
                "/.fabric",
                "/.fabric/server",
                "/mods",
                "/config",
                "/config/polymer",
            ):
                _require_optional_dir(root, base + suffix)
            for suffix in (
                "/fabric-server-launch.jar",
                f"/.fabric/server/{MINECRAFT}-server.jar",
                f"/.fabric/server/fabric-loader-server-{LOADER}-minecraft-{MINECRAFT}.jar",
                f"/mods/Infinity-Armor-{VERSION}-gametest.jar",
                "/config/polymer/auto-host.json",
            ):
                _require_optional_file(root, base + suffix)


def clean_disposable_runtime(root, labels):
    """Clean only root-contained disposable GameTest world and jar entries."""
    validate_disposable_runtime(root, labels)
    world = require_contained_regular_path(root, "research/integration/world")
    if world.exists():
        if world.is_symlink() or not world.is_dir():
            raise ValueError("Refusing symbolic-link or non-directory disposable world: " + str(world))
        shutil.rmtree(world)
    mods = require_contained_regular_path(root, "research/integration/mods")
    mods.mkdir(parents=True, exist_ok=True)
    mods = require_contained_regular_path(root, "research/integration/mods")
    jars = []
    for jar in sorted(mods.glob("*.jar")):
        checked = require_contained_regular_path(root, f"research/integration/mods/{jar.name}")
        if checked.is_symlink() or not checked.is_file():
            raise ValueError("Refusing symbolic-link or non-regular disposable jar: " + str(checked))
        jars.append(checked)
    for checked in jars:
        if checked.is_symlink() or not checked.is_file():
            raise ValueError("Refusing symbolic-link or non-regular disposable jar: " + str(checked))
        checked.unlink()
    return require_contained_regular_path(root, "research/integration"), mods


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, help="Java 25 executable")
    args = parser.parse_args()
    manifest = json.loads((ROOT / "java/src/gametest/resources/fabric.mod.json").read_text())
    mod_id = manifest["id"]
    groups = test_groups(manifest)
    labels = [label for label, _ in groups]
    validate_disposable_runtime(ROOT, labels)

    def source_hashes():
        return {p.relative_to(ROOT).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
                for p in (ROOT / "java/src").rglob("*") if p.is_file()}
    checked_sources = source_hashes()
    checked_runtime = runtime_inputs_manifest()
    # Vanilla's headless TestServer uses only the flat_all_dimensions preset and drops data-pack dimensions.
    # The test-only preset includes the exact production dimension JSON definitions.
    fixture = json.loads((ROOT / "java/src/gametest/resources/data/minecraft/worldgen/world_preset/flat_all_dimensions.json").read_text())["dimensions"]
    for file in (ROOT / "java/src/main/resources/data/convergence/dimension").glob("*.json"):
        _require(fixture["convergence:" + file.stem] == json.loads(file.read_text()), "Dimension test fixture drift")

    subprocess.run([str(ROOT / "java/gradlew"), "-p", str(ROOT / "java"), "--no-daemon", "build", "gametestJar"],
        env={**os.environ, "JAVA_HOME": str(Path(args.java).resolve().parents[1])}, check=True)
    subprocess.run([sys.executable, str(ROOT / "tools/prepare_crossplay.py")], check=True)
    subprocess.run([sys.executable, str(ROOT / "server/server.py"), "--setup"], check=True)
    lock_hash = hashlib.sha256((ROOT / "server/dependencies.lock.json").read_bytes()).hexdigest()
    release_dependencies = {p.relative_to(ROOT / "server/fabric").as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
                            for p in [ROOT / "server/fabric/fabric-server-launch.jar", *sorted((ROOT / "server/fabric/mods").glob("*.jar"))]}
    # Native tests must not inherit a generated lobby marker from an earlier build.
    # This is the disposable GameTest world, never the playable server/fabric/world.
    runtime, mods = clean_disposable_runtime(ROOT, labels)
    for file in (ROOT / "server/fabric/mods").glob("*.jar"):
        atomic_copy_verified(file, mods / file.name, bounded_digest(file), root=ROOT)
    release_mod = ROOT / f"server/fabric/mods/Infinity-Armor-{VERSION}.jar"
    tested_mod_sha = hashlib.sha256(release_mod.read_bytes()).hexdigest()
    _require(hashlib.sha256((mods / release_mod.name).read_bytes()).hexdigest() == tested_mod_sha, "Copied release mod hash mismatch")
    test_mod = ROOT / f"java/build/libs/Infinity-Armor-{VERSION}-gametest.jar"
    tested_test_sha = hashlib.sha256(test_mod.read_bytes()).hexdigest()
    atomic_copy_verified(test_mod, mods / test_mod.name, tested_test_sha, root=ROOT)
    expected = (ROOT / "tools/gametest-framework.sha256").read_text().split()[0]
    _require(expected == FRAMEWORK_SHA256, "GameTest framework pin differs from the pinned runtime")
    # Reuse Gradle's cached copy or download via the shared HTTPS-only bounded resolver.
    framework_src = framework_input(ROOT, allow_download=True, cache_dir=mods)
    framework_dst = _require_optional_file(ROOT, f"research/integration/mods/{FRAMEWORK}")
    if framework_src.resolve() != framework_dst.resolve():
        atomic_copy_verified(framework_src, framework_dst, FRAMEWORK_SHA256, root=ROOT)
    _require(not framework_dst.is_symlink() and bounded_digest(framework_dst) == FRAMEWORK_SHA256,
             "Pinned GameTest framework failed SHA-256 verification")
    launch_dst = _require_optional_file(ROOT, "research/integration/fabric-server-launch.jar")
    atomic_copy_verified(ROOT / "server/fabric/fabric-server-launch.jar", launch_dst,
                         release_dependencies["fabric-server-launch.jar"], root=ROOT)
    auto_host = _require_optional_file(ROOT, "research/integration/config/polymer/auto-host.json")
    atomic_write_bytes(auto_host, b'{"enabled":false}', root=ROOT)
    expected_count = expected_native_tests()
    results_path = _require_optional_file(ROOT, "research/integration/results.xml")
    provenance_path = _require_optional_file(ROOT, "research/integration/provenance.json")
    results_path.unlink(missing_ok=True)
    provenance_path.unlink(missing_ok=True)
    combined = ET.Element("testsuites")
    group_records = []
    group_results = []
    integration_log = _require_optional_file(ROOT, "research/integration/integration.log")
    with integration_log.open("w") as combined_log:
        for label, classes in groups:
            target = runtime
            if label != "default":
                from benchmark_helpers import copy_cached_runtime
                base = f"research/integration-{label}"
                target = _require_optional_dir(ROOT, base)
                target.mkdir(parents=True, exist_ok=True)
                target = _require_optional_dir(ROOT, base)
                # Validate every removal target and copy destination before removing anything in this disposable runtime.
                for suffix in ("/.fabric", "/config", "/config/polymer"):
                    _require_optional_dir(ROOT, base + suffix)
                rm_targets = [
                    _require_optional_dir(ROOT, f"{base}/{folder}")
                    for folder in ("world", "libraries", "versions", ".fabric/server", "mods")
                ]
                for suffix in (
                    "/fabric-server-launch.jar",
                    f"/.fabric/server/{MINECRAFT}-server.jar",
                    f"/.fabric/server/fabric-loader-server-{LOADER}-minecraft-{MINECRAFT}.jar",
                    "/config/polymer/auto-host.json",
                ):
                    _require_optional_file(ROOT, base + suffix)
                for rm_path in rm_targets:
                    if rm_path.exists():
                        _require(not rm_path.is_symlink() and rm_path.is_dir(), f"Refusing symbolic-link or non-directory disposable path: {rm_path}")
                        shutil.rmtree(rm_path)
                for suffix in (
                    "/fabric-server-launch.jar",
                    f"/.fabric/server/{MINECRAFT}-server.jar",
                    f"/.fabric/server/fabric-loader-server-{LOADER}-minecraft-{MINECRAFT}.jar",
                ):
                    _require_optional_file(ROOT, base + suffix)
                copy_cached_runtime(runtime, target, root=ROOT)
                shutil.copytree(mods, require_contained_regular_path(ROOT, f"{base}/mods"))
                group_auto_host = _require_optional_file(ROOT, f"{base}/config/polymer/auto-host.json")
                atomic_write_bytes(group_auto_host, b'{"enabled":false}', root=ROOT)
            _require(hashlib.sha256(test_mod.read_bytes()).hexdigest() == tested_test_sha, "Test jar changed between native groups")
            selected = _require_optional_file(ROOT, f"research/integration/mods/{test_mod.name}" if label == "default" else f"research/integration-{label}/mods/{test_mod.name}")
            selected_test_jar(test_mod, selected, classes, root=ROOT)
            selected_sha = hashlib.sha256(selected.read_bytes()).hexdigest()
            group_report = _require_optional_file(ROOT, f"research/integration/results-{label}.xml")
            group_report.unlink(missing_ok=True)
            group_log = _require_optional_file(ROOT, f"research/integration/integration-{label}.log")
            with group_log.open("w") as log:
                tmp = os.environ.get("GAMETEST_TMPDIR")
                paced = label.startswith("exclusive-")
                result = subprocess.run([args.java, "-Xmx2G", *(["-Djava.io.tmpdir=" + tmp] if tmp else []),
                    *(["-Dinfinity.gametest.paced=true"] if paced else []), "-Dfabric-api.gametest",
                    "-Dfabric-api.gametest.report-file=" + str(group_report), "-jar", "fabric-server-launch.jar", "nogui"],
                    cwd=target, stdout=log, stderr=subprocess.STDOUT, timeout=300)
            _require(all(hashlib.sha256((target / name).read_bytes()).hexdigest() == value
                         for name, value in release_dependencies.items()), "Executed release dependencies changed during native group")
            combined_log.write(group_log.read_text()); combined_log.flush()
            _require(group_report.exists(), f"Native group {label} did not produce a report; see {group_log}")
            declared_group_ids = expected_case_ids(ROOT / "java/src", classes, mod_id=mod_id)
            expected_group = 1 + len(declared_group_ids)
            if result.returncode:
                raise RuntimeError(f"Native group {label} exited {result.returncode}; see {group_log}")
            observed = group_cases(group_report, expected_group, expected_names=declared_group_ids)
            group_results.append(observed)
            _require(hashlib.sha256(selected.read_bytes()).hexdigest() == selected_sha, "Selected native test jar changed during its group")
            group_records.append(dict(name=label, registered_classes=classes, native_tests=expected_group, pacing_ms=50 if paced else 0,
                report_sha256=hashlib.sha256(group_report.read_bytes()).hexdigest(), selected_test_sha256=selected_sha))
            tree = ET.parse(group_report)
            cases = list(tree.getroot().iter("testcase"))
            # Each independent world runs Vanilla's same baseline. Verify it every
            # time, then include it once in the aggregate instead of inflating coverage.
            if len(group_records) > 1:
                baseline = [t for t in cases if t.get("name") == VANILLA]
                _require(len(baseline) == 1, f"Expected exactly one vanilla baseline in group {label}")
                for parent in tree.getroot().iter():
                    for child in list(parent):
                        if child is baseline[0]: parent.remove(child)
            combined.append(tree.getroot())
    all_declared_ids = expected_case_ids(ROOT / "java/src", manifest["entrypoints"]["fabric-gametest"], mod_id=mod_id)
    validate_total(group_results, expected_count, expected_names=all_declared_ids)
    report_bytes = ET.tostring(combined, encoding="utf-8", xml_declaration=True)
    atomic_write_bytes(results_path, report_bytes, root=ROOT)
    verify_aggregate_report(results_path, ROOT)
    if (source_hashes() != checked_sources or runtime_inputs_manifest() != checked_runtime
        or hashlib.sha256((ROOT / "server/dependencies.lock.json").read_bytes()).hexdigest() != lock_hash
        or any(hashlib.sha256((ROOT / "server/fabric" / name).read_bytes()).hexdigest() != value for name, value in release_dependencies.items())
        or hashlib.sha256(release_mod.read_bytes()).hexdigest() != tested_mod_sha
        or hashlib.sha256(test_mod.read_bytes()).hexdigest() != tested_test_sha):
        raise RuntimeError("Source or mod changed during native checks; rerun validation")
    provenance_data = json.dumps({"format": 1, "java_sources": checked_sources,
        "mod_sha256": tested_mod_sha, "report_sha256": hashlib.sha256(results_path.read_bytes()).hexdigest(),
        "native_tests": expected_count, "test_groups": group_records, "runtime_inputs": checked_runtime,
        "dependency_lock_sha256": lock_hash, "release_dependencies": release_dependencies,
        "test_mod_sha256": tested_test_sha}, indent=2) + "\n"
    atomic_write_bytes(provenance_path, provenance_data.encode("utf-8"), root=ROOT)
    print(f"All {expected_count} native tests passed with release dependencies.")


if __name__ == "__main__":
    main()
