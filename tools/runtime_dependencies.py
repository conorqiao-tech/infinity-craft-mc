"""Official Minecraft 26.4.1 runtime pins and SHA-256-verified artifact resolution.

Every runtime dependency for 26.4.1 is an official upstream release pinned by
HTTPS URL and SHA-256 digest, requiring no local fork builds or vendor/ files.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
MINECRAFT = "26.4.1"
PROTOCOL = 779
DATA_VERSION = 5141
LOADER = "0.20.1"
INSTALLER = "2.0.1"

FABRIC_SERVER_LAUNCH = "fabric-server-launch.jar"
FABRIC_SERVER_LAUNCH_URL = (
    f"https://meta.fabricmc.net/v2/versions/loader/{MINECRAFT}/{LOADER}/{INSTALLER}/server/jar"
)
FABRIC_SERVER_LAUNCH_SHA256 = "4915a5af8af1ee618b7a7efc7d8cb9fb123fa1675e5cc77faea2876d362903ed"

GEYSER_VERSION = "2.13.0-b1354"
GEYSER = "Geyser-Standalone.jar"
GEYSER_URL = "https://download.geysermc.org/v2/projects/geyser/versions/2.13.0/builds/1354/downloads/standalone"
GEYSER_SHA256 = "4bf5b58ff1b56508c1df0059f2954d31611305d7f7ca622cbb28bc578206c2be"

FABRIC_API_VERSION = "0.170.1+26.4.1"
FABRIC_API = f"fabric-api-{FABRIC_API_VERSION}.jar"
FABRIC_API_URL = (
    f"https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/{FABRIC_API_VERSION}/{FABRIC_API}"
)
FABRIC_API_SHA256 = "f12968c58ba86ada3840f3cab59db7e695974498b7aa85f7b8c759201a1f977b"

POLYMER_VERSION = "0.19.1+26.4.1"
POLYMER = f"polymer-bundled-{POLYMER_VERSION}.jar"
POLYMER_URL = (
    f"https://maven.nucleoid.xyz/eu/pb4/polymer-bundled/{POLYMER_VERSION}/{POLYMER}"
)
POLYMER_SHA256 = "e651a6c055bac1ed8b12f3b8b4433ac09a75de75fe290ff3d98611261e7a971d"

FLOODGATE_VERSION = "2.2.8-b72"
FLOODGATE = f"Floodgate-Fabric-{FLOODGATE_VERSION}.jar"
FLOODGATE_MODRINTH_ID = "B2A3nP6t"
FLOODGATE_URL = f"https://cdn.modrinth.com/data/bWrNNfkb/versions/{FLOODGATE_MODRINTH_ID}/{FLOODGATE}"
FLOODGATE_SHA256 = "9b14ec94c1a49afc6e14f20709f92781b7da9eb280ee4b62a78940a161fa0794"

FRAMEWORK_VERSION = "4.0.57+d014d2f6ed"
FRAMEWORK = f"fabric-gametest-api-v1-{FRAMEWORK_VERSION}.jar"
FRAMEWORK_URL = (
    "https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-gametest-api-v1/"
    f"{FRAMEWORK_VERSION}/{FRAMEWORK}"
)
FRAMEWORK_SHA256 = "d548d039b5a8ba6f3398506425bb2b11d1a3e5dda32ec2e6a6279d15677c0bea"

BEDROCK_PROTOCOLS = [2168, 2193, 2225, 2259]

UPSTREAM_MODS = (
    {
        "filename": FABRIC_API,
        "path": f"fabric/mods/{FABRIC_API}",
        "version": FABRIC_API_VERSION,
        "url": FABRIC_API_URL,
        "sha256": FABRIC_API_SHA256,
        "gradle_glob": f"net.fabricmc.fabric-api/fabric-api/{FABRIC_API_VERSION}/*/{FABRIC_API}",
    },
    {
        "filename": POLYMER,
        "path": f"fabric/mods/{POLYMER}",
        "version": POLYMER_VERSION,
        "url": POLYMER_URL,
        "sha256": POLYMER_SHA256,
        "gradle_glob": f"eu.pb4/polymer-bundled/{POLYMER_VERSION}/*/{POLYMER}",
    },
    {
        "filename": FLOODGATE,
        "path": f"fabric/mods/{FLOODGATE}",
        "version": FLOODGATE_VERSION,
        "url": FLOODGATE_URL,
        "sha256": FLOODGATE_SHA256,
        "gradle_glob": f"maven.modrinth/floodgate/{FLOODGATE_MODRINTH_ID}/*/floodgate-{FLOODGATE_MODRINTH_ID}.jar",
    },
)

LOCK_DOWNLOADS = (
    {
        "path": f"fabric/{FABRIC_SERVER_LAUNCH}",
        "url": FABRIC_SERVER_LAUNCH_URL,
        "sha256": FABRIC_SERVER_LAUNCH_SHA256,
        "version": f"Loader {LOADER} / installer {INSTALLER}",
    },
    {
        "path": f"geyser/{GEYSER}",
        "url": GEYSER_URL,
        "sha256": GEYSER_SHA256,
        "version": GEYSER_VERSION,
    },
    *(
        {
            "path": entry["path"],
            "url": entry["url"],
            "sha256": entry["sha256"],
            "version": entry["version"],
        }
        for entry in UPSTREAM_MODS
    ),
)

SHA256_HEX = re.compile(r"[0-9a-f]{64}")


def digest(path: Path, limit: int = 256 * 1024 * 1024) -> str:
    if not path.is_file() or not 0 < path.stat().st_size <= limit:
        raise ValueError("Missing or oversized runtime dependency input: " + str(path))
    result = hashlib.sha256()
    with path.open("rb") as stream:
        total = 0
        for block in iter(lambda: stream.read(65_536), b""):
            total += len(block)
            if total > limit:
                raise ValueError("Runtime dependency exceeded bounded read: " + str(path))
            result.update(block)
    return result.hexdigest()


def download_verified(url: str, destination: Path, expected_sha256: str, *, limit: int = 256 * 1024 * 1024) -> Path:
    if not url.startswith("https://"):
        raise ValueError("Runtime dependency downloads must use HTTPS: " + url)
    if not SHA256_HEX.fullmatch(expected_sha256):
        raise ValueError("Invalid expected SHA-256 digest: " + expected_sha256)
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_suffix(destination.suffix + ".download")
    try:
        request = urllib.request.Request(url, headers={"User-Agent": "InfinityArmor-Crossplay/2.13.0"})
        hasher = hashlib.sha256()
        total = 0
        with urllib.request.urlopen(request, timeout=90) as response, temporary.open("wb") as output:
            for block in iter(lambda: response.read(65_536), b""):
                total += len(block)
                if total > limit:
                    raise ValueError("Downloaded runtime dependency exceeded bounded size: " + destination.name)
                hasher.update(block)
                output.write(block)
        actual = hasher.hexdigest()
        if actual != expected_sha256:
            raise ValueError(
                f"Checksum mismatch for {destination.name}: expected {expected_sha256}, got {actual}"
            )
        temporary.replace(destination)
        return destination
    finally:
        temporary.unlink(missing_ok=True)


def _gradle_cache_root() -> Path:
    gradle = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    return gradle / "caches/modules-2/files-2.1"


def resolve_artifact(
    filename: str,
    url: str,
    expected_sha256: str,
    *,
    search_dirs: tuple[Path, ...] = (),
    gradle_glob: str | None = None,
    cache_dir: Path | None = None,
    allow_download: bool = True,
) -> Path:
    candidates: list[Path] = [Path(directory) / filename for directory in search_dirs]
    if gradle_glob:
        cache = _gradle_cache_root()
        if cache.is_dir():
            candidates.extend(sorted(cache.glob(gradle_glob)))
    for candidate in candidates:
        if candidate.is_file() and digest(candidate) == expected_sha256:
            return candidate
    if not allow_download:
        raise RuntimeError(
            f"Missing verified {MINECRAFT} runtime artifact {filename} ({expected_sha256}) in offline mode"
        )
    target_dir = cache_dir if cache_dir is not None else (ROOT / "server/fabric/mods")
    return download_verified(url, target_dir / filename, expected_sha256)


def runtime_mod_inputs(
    root: Path = ROOT,
    *,
    search_dirs: tuple[Path, ...] = (),
    allow_download: bool = True,
    cache_dir: Path | None = None,
) -> list[tuple[str, Path]]:
    dirs = (*search_dirs, root / "server/fabric/mods")
    target = cache_dir if cache_dir is not None else (root / "server/fabric/mods")
    resolved: list[tuple[str, Path]] = []
    for entry in UPSTREAM_MODS:
        path = resolve_artifact(
            entry["filename"],
            entry["url"],
            entry["sha256"],
            search_dirs=dirs,
            gradle_glob=entry["gradle_glob"],
            cache_dir=target,
            allow_download=allow_download,
        )
        resolved.append((entry["filename"], path))
    return resolved


def fabric_api_input(
    root: Path = ROOT,
    *,
    search_dirs: tuple[Path, ...] = (),
    allow_download: bool = True,
    cache_dir: Path | None = None,
) -> Path:
    entry = UPSTREAM_MODS[0]
    return resolve_artifact(
        entry["filename"],
        entry["url"],
        entry["sha256"],
        search_dirs=(*search_dirs, root / "server/fabric/mods"),
        gradle_glob=entry["gradle_glob"],
        cache_dir=cache_dir if cache_dir is not None else (root / "server/fabric/mods"),
        allow_download=allow_download,
    )


def framework_input(
    root: Path = ROOT,
    *,
    search_dirs: tuple[Path, ...] = (),
    allow_download: bool = True,
    cache_dir: Path | None = None,
) -> Path:
    pin_file = root / "tools/gametest-framework.sha256"
    expected = pin_file.read_text(encoding="utf-8").split()[0]
    if expected != FRAMEWORK_SHA256:
        raise ValueError("tools/gametest-framework.sha256 differs from pinned 26.4.1 GameTest framework")
    return resolve_artifact(
        FRAMEWORK,
        FRAMEWORK_URL,
        FRAMEWORK_SHA256,
        search_dirs=search_dirs,
        gradle_glob=f"net.fabricmc.fabric-api/fabric-gametest-api-v1/{FRAMEWORK_VERSION}/*/{FRAMEWORK}",
        cache_dir=cache_dir,
        allow_download=allow_download,
    )


def stage_downloads(root: Path = ROOT, *, allow_download: bool = True) -> dict[str, str]:
    """Ensure every pinned upstream 26.4.1 download exists in server/ with exact SHA-256."""
    server = root / "server"
    gradle_globs = {entry["path"]: entry["gradle_glob"] for entry in UPSTREAM_MODS}
    staged: dict[str, str] = {}
    for entry in LOCK_DOWNLOADS:
        destination = server / entry["path"]
        if destination.is_file() and digest(destination) == entry["sha256"]:
            staged[entry["path"]] = entry["sha256"]
            continue
        source = resolve_artifact(
            destination.name,
            entry["url"],
            entry["sha256"],
            search_dirs=(),
            gradle_glob=gradle_globs.get(entry["path"]),
            cache_dir=destination.parent,
            allow_download=allow_download,
        )
        if source.resolve() != destination.resolve():
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, destination)
            if digest(destination) != entry["sha256"]:
                raise RuntimeError("Copied artifact failed SHA-256 verification: " + entry["path"])
        staged[entry["path"]] = entry["sha256"]
    return staged


def runtime_inputs_manifest(root: Path = ROOT) -> dict[str, str]:
    files = (root / "tools/runtime_dependencies.py", root / "tools/gametest-framework.sha256")
    return {path.relative_to(root).as_posix(): digest(path, 16 * 1024 * 1024) for path in files}


def verify_lock(lock: dict, root: Path = ROOT) -> None:
    if not isinstance(lock, dict):
        raise ValueError("Dependency lock must be a JSON object")
    if lock.get("minecraft") != MINECRAFT:
        raise ValueError(f"Dependency lock targets {lock.get('minecraft')!r}, expected {MINECRAFT!r}")
    if "snapshot5" in lock:
        raise ValueError("Minecraft 26.4.1 dependency lock must not include legacy snapshot5 metadata")
    downloads = lock.get("downloads")
    bundled = lock.get("bundled")
    if not isinstance(downloads, list) or not isinstance(bundled, list):
        raise ValueError("Dependency lock requires downloads and bundled lists")
    by_path = {entry.get("path"): entry for entry in downloads if isinstance(entry, dict)}
    if len(by_path) != len(downloads):
        raise ValueError("Dependency lock contains duplicate or malformed download entries")
    for expected in LOCK_DOWNLOADS:
        actual = by_path.get(expected["path"])
        if actual is None:
            raise ValueError("Dependency lock is missing pinned upstream download: " + expected["path"])
        if actual.get("url") != expected["url"] or actual.get("sha256") != expected["sha256"]:
            raise ValueError("Dependency lock differs from pinned upstream artifact: " + expected["path"])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--stage-downloads",
        action="store_true",
        help="Stage and SHA-256-verify all pinned 26.4.1 upstream jars into server/ without vendor/",
    )
    parser.add_argument(
        "--offline",
        action="store_true",
        help="Resolve only from local server/ or Gradle caches; never download",
    )
    parser.add_argument(
        "--verify-lock",
        action="store_true",
        help="Verify server/dependencies.lock.json matches official 26.4.1 pins",
    )
    args = parser.parse_args()
    if args.stage_downloads:
        staged = stage_downloads(ROOT, allow_download=not args.offline)
        print(json.dumps({"minecraft": MINECRAFT, "staged": staged}, indent=2))
    if args.verify_lock:
        lock = json.loads((ROOT / "server/dependencies.lock.json").read_text(encoding="utf-8"))
        verify_lock(lock, ROOT)
        print(f"Verified server/dependencies.lock.json for Minecraft {MINECRAFT}.")
    if not args.stage_downloads and not args.verify_lock:
        parser.error("Specify --stage-downloads and/or --verify-lock")


if __name__ == "__main__":
    main()
