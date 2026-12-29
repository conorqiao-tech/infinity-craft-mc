#!/usr/bin/env python3
"""Run every regular Fabric GameTest in its declared disposable group."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from benchmark_helpers import copy_cached_runtime, runtime_inputs
from check_crossplay import selected_test_jar, test_groups
from prepare_crossplay import VERSION, expected_native_tests
from runtime_dependencies import FRAMEWORK, FRAMEWORK_SHA256, runtime_mod_inputs

ROOT = Path(__file__).resolve().parents[1]
VANILLA = "minecraft:always_pass"
GAMETEST_METHOD_RE = re.compile(
    r"@GameTest(?:\([^)]*\))?\s+(?:(?:public|protected|private|static|final)\s+)*void\s+([A-Za-z_][A-Za-z0-9_]*)\s*\("
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, type=Path, help="Path to a Java 25 executable")
    parser.add_argument("--cached-runtime", required=True, type=Path,
                        help="Existing prepared research runtime; only launcher and dependency caches are read")
    parser.add_argument("--jobs", type=int, default=1, help="Concurrent test worlds (1–3)")
    parser.add_argument("--offline", action="store_true",
                        help="Pass --offline to Gradle and forbid network downloads for runtime mods")
    parser.add_argument("--group", action="append", dest="selected_groups",
                        help="Optional repeatable group label to run instead of the full suite")
    args = parser.parse_args()
    if not 1 <= args.jobs <= 3:
        parser.error("--jobs must be between 1 and 3")
    java = args.java.resolve(strict=True)
    cached = args.cached_runtime.resolve(strict=True)
    # Validate pinned launcher, loader, classpath and framework before copying any files.
    cache_before = runtime_inputs(cached)
    manifest_path = ROOT / "java/src/gametest/resources/fabric.mod.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    mod_id = manifest["id"]
    all_groups = test_groups(manifest)
    if args.selected_groups:
        by_label = dict(all_groups)
        missing = [label for label in args.selected_groups if label not in by_label]
        if missing:
            parser.error("Unknown --group label(s): " + ", ".join(missing))
        groups = [(label, by_label[label]) for label in dict.fromkeys(args.selected_groups)]
    else:
        groups = all_groups
    expected = expected_native_tests()
    source = ROOT / "java/src"
    before = {path: digest(path) for path in source.rglob("*") if path.is_file()}
    output = Path(tempfile.mkdtemp(prefix="infinity-native-"))
    print(f"Native test reports: {output}", flush=True)

    gradle_cmd = [str(ROOT / "java/gradlew"), "-p", str(ROOT / "java"), "--no-daemon"]
    if args.offline:
        gradle_cmd.append("--offline")
    gradle_cmd.extend(["jar", "gametestJar"])
    subprocess.run(gradle_cmd, env={**os.environ, "JAVA_HOME": str(java.parent.parent)}, check=True)
    jars = ROOT / "java/build/libs"
    test_jar = jars / f"Infinity-Armor-{VERSION}-gametest.jar"
    resolved_mods = runtime_mod_inputs(
        ROOT,
        search_dirs=(cached / "mods", ROOT / "server/fabric/mods"),
        allow_download=not args.offline,
        cache_dir=output / "deps",
    )
    framework = cached / "mods" / FRAMEWORK
    if digest(framework) != FRAMEWORK_SHA256:
        raise RuntimeError("Pinned GameTest framework changed")
    mods = [
        (f"Infinity-Armor-{VERSION}.jar", jars / f"Infinity-Armor-{VERSION}.jar"),
        *resolved_mods,
        (FRAMEWORK, framework),
    ]
    hashes = {path: digest(path) for _, path in mods}
    hashes[test_jar] = digest(test_jar)

    def run_group(group):
        label, classes = group
        target = output / label
        target.mkdir()
        copy_cached_runtime(cached, target)
        (target / "mods").mkdir()
        (target / "config/polymer").mkdir(parents=True)
        (target / "config/polymer/auto-host.json").write_text('{"enabled":false}')
        (target / "server.properties").write_text("server-ip=127.0.0.1\nserver-port=0\n")
        for filename, mod in mods:
            shutil.copy2(mod, target / "mods" / filename)
            if digest(target / "mods" / filename) != hashes[mod]:
                raise RuntimeError(f"Mod input changed while preparing {label}: {filename}")
        selected_test_jar(test_jar, target / "mods" / test_jar.name, classes)
        report, log = output / (label + ".xml"), output / (label + ".log")
        declared_ids = expected_case_ids(source, classes, mod_id=mod_id)
        count = 1 + len(declared_ids)
        try:
            with log.open("w") as sink:
                run = subprocess.run([str(java), "-Xmx2G",
                    "-XX:ActiveProcessorCount=" + ("4" if label == "default" else "2"),
                    *(["-Dinfinity.gametest.paced=true"] if label.startswith("exclusive-") else []),
                    "-Dfabric-api.gametest", f"-Dfabric-api.gametest.report-file={report}",
                    "-jar", "fabric-server-launch.jar", "nogui"], cwd=target,
                    stdout=sink, stderr=subprocess.STDOUT, timeout=300)
            names = group_cases(report, count, expected_names=declared_ids)
            if run.returncode:
                raise ValueError(f"GameTest process exited {run.returncode}")
        except (OSError, ValueError, ET.ParseError, subprocess.TimeoutExpired) as exc:
            raise RuntimeError(f"Native group {label} failed; see {log}: {exc}") from exc
        shutil.rmtree(target)  # This run's passing disposable world only.
        print(f"{label}: {count} passed", flush=True)
        return names

    # The large default group checks bounded asynchronous chunk preparation.
    # Do not compete with another test JVM while it is exercising those bounds.
    results, failures = [], []
    parallel = []
    for group in groups:
        if group[0] == "default":
            results.append(run_group(group))
        else:
            parallel.append(group)
    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        for task in [pool.submit(run_group, group) for group in parallel]:
            try:
                results.append(task.result())
            except Exception as exc:
                failures.append(str(exc))
    if failures:
        raise SystemExit("\n".join(failures))
    expected_ids = expected_case_ids(source, [cls for _, classes in groups for cls in classes], mod_id=mod_id)
    if args.selected_groups:
        total = validate_total(results, 1 + len(expected_ids), expected_names=expected_ids)
    else:
        total = validate_total(results, expected, expected_names=expected_ids)
    if (before != {path: digest(path) for path in source.rglob("*") if path.is_file()}
            or hashes != {path: digest(path) for path in hashes}
            or runtime_inputs(cached) != cache_before):
        raise RuntimeError("Source, runtime cache or test inputs changed; rerun native checks")
    if args.selected_groups:
        print(f"Selected {total} native GameTests passed across {len(groups)} disposable worlds.")
    else:
        print(f"All {total} native GameTests passed across {len(groups)} disposable worlds.")


if __name__ == "__main__":
    main()
