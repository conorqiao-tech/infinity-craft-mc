"""Official Minecraft 26.4.1 runtime pins and SHA-256-verified artifact resolution.

Every runtime dependency for 26.4.1 is an official upstream release pinned by
HTTPS URL and SHA-256 digest, requiring no local fork builds or vendor/ files.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import tempfile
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

UPSTREAM_MOD_SHAS: dict[str, str] = {entry["filename"]: entry["sha256"] for entry in UPSTREAM_MODS}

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
VERSION_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")


class _HttpsOnlyRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Refuse any redirect to a non-HTTPS URL before following it."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not isinstance(newurl, str) or not newurl.startswith("https://"):
            raise ValueError("Runtime dependency redirect must use HTTPS: " + repr(newurl))
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def validate_relative_path(path: object) -> PurePosixPath:
    if not isinstance(path, str):
        raise ValueError("Dependency path must be a canonical relative POSIX string: " + repr(path))
    parts = PurePosixPath(path).parts
    if (
        not parts
        or path.startswith("/")
        or "\\" in path
        or ".." in parts
        or "." in parts
        or PurePosixPath(*parts).as_posix() != path
    ):
        raise ValueError("Unsafe or non-canonical dependency path: " + repr(path))
    return PurePosixPath(*parts)


def require_regular_destination(destination: Path) -> None:
    if destination.is_symlink():
        raise ValueError("Refusing symbolic-link destination: " + str(destination))
    if destination.parent.is_symlink():
        raise ValueError("Refusing symbolic-link destination directory: " + str(destination.parent))


def _check_destination(destination: Path, root: Path | None = None) -> Path:
    if root is not None:
        try:
            relative = destination.relative_to(root).as_posix()
        except ValueError as exc:
            raise ValueError("Refusing destination outside base directory: " + str(destination)) from exc
        return require_contained_regular_path(root, relative)
    require_regular_destination(destination)
    return destination


def require_contained_regular_path(base: Path, relative: str) -> Path:
    if base.is_symlink():
        raise ValueError("Refusing symbolic-link base directory: " + str(base))
    rel = validate_relative_path(relative)
    current = base
    for part in rel.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("Refusing symbolic-link path segment: " + str(current))
    resolved_base = base.resolve()
    resolved_target = current.resolve()
    if not resolved_target.is_relative_to(resolved_base):
        raise ValueError("Refusing path outside base directory: " + relative)
    return current


def expected_bundled_paths(version: str) -> set[str]:
    if not isinstance(version, str) or not VERSION_RE.fullmatch(version):
        raise ValueError("Invalid mod version string: " + repr(version))
    return {
        f"fabric/mods/Infinity-Armor-{version}.jar",
        "geyser/packs/Infinity_Armor_Crossplay.mcpack",
        "geyser/extensions/InfinityCreativeBridge.jar",
    }


def digest(path: Path, limit: int = 256 * 1024 * 1024) -> str:
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= limit:
        raise ValueError("Missing, symlinked, or oversized runtime dependency input: " + str(path))
    result = hashlib.sha256()
    with path.open("rb") as stream:
        total = 0
        for block in iter(lambda: stream.read(65_536), b""):
            total += len(block)
            if total > limit:
                raise ValueError("Runtime dependency exceeded bounded read: " + str(path))
            result.update(block)
    return result.hexdigest()


def atomic_write_bytes(
    destination: Path,
    data: bytes,
    *,
    mode: int = 0o644,
    root: Path | None = None,
) -> Path:
    _check_destination(destination, root)
    destination.parent.mkdir(parents=True, exist_ok=True)
    _check_destination(destination, root)
    tmp_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="wb",
            dir=destination.parent,
            prefix=f".{destination.name}.",
            suffix=".tmp",
            delete=False,
        ) as handle:
            tmp_path = Path(handle.name)
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(tmp_path, mode)
        os.replace(tmp_path, destination)
        tmp_path = None
        return destination
    finally:
        if tmp_path is not None:
            tmp_path.unlink(missing_ok=True)


def atomic_copy_verified(
    source: Path,
    destination: Path,
    expected_sha256: str | None = None,
    *,
    mode: int = 0o644,
    limit: int = 256 * 1024 * 1024,
    root: Path | None = None,
) -> Path:
    if source.is_symlink() or not source.is_file():
        raise ValueError("Refusing missing or symbolic-link source artifact: " + str(source))
    if expected_sha256 is not None and not SHA256_HEX.fullmatch(expected_sha256):
        raise ValueError("Invalid expected SHA-256 digest: " + expected_sha256)
    _check_destination(destination, root)
    destination.parent.mkdir(parents=True, exist_ok=True)
    _check_destination(destination, root)
    tmp_path: Path | None = None
    try:
        hasher = hashlib.sha256()
        total = 0
        with (
            source.open("rb") as reader,
            tempfile.NamedTemporaryFile(
                mode="wb",
                dir=destination.parent,
                prefix=f".{destination.name}.",
                suffix=".tmp",
                delete=False,
            ) as writer,
        ):
            tmp_path = Path(writer.name)
            for block in iter(lambda: reader.read(65_536), b""):
                total += len(block)
                if total > limit:
                    raise ValueError("Copied runtime dependency exceeded bounded size: " + destination.name)
                hasher.update(block)
                writer.write(block)
            writer.flush()
            os.fsync(writer.fileno())
        actual = hasher.hexdigest()
        if expected_sha256 is not None and actual != expected_sha256:
            raise ValueError(
                f"Checksum mismatch for {destination.name}: expected {expected_sha256}, got {actual}"
            )
        os.chmod(tmp_path, mode)
        os.replace(tmp_path, destination)
        tmp_path = None
        return destination
    finally:
        if tmp_path is not None:
            tmp_path.unlink(missing_ok=True)


def download_verified(
    url: str,
    destination: Path,
    expected_sha256: str,
    *,
    limit: int = 256 * 1024 * 1024,
    opener: urllib.request.OpenerDirector | None = None,
    root: Path | None = None,
) -> Path:
    if not isinstance(url, str) or not url.startswith("https://"):
        raise ValueError("Runtime dependency downloads must use HTTPS: " + repr(url))
    if not SHA256_HEX.fullmatch(expected_sha256):
        raise ValueError("Invalid expected SHA-256 digest: " + expected_sha256)
    _check_destination(destination, root)
    destination.parent.mkdir(parents=True, exist_ok=True)
    _check_destination(destination, root)
    client = opener if opener is not None else urllib.request.build_opener(_HttpsOnlyRedirectHandler())
    tmp_path: Path | None = None
    try:
        request = urllib.request.Request(url, headers={"User-Agent": "InfinityArmor-Crossplay/2.13.0"})
        hasher = hashlib.sha256()
        total = 0
        with (
            client.open(request, timeout=90) as response,
            tempfile.NamedTemporaryFile(
                mode="wb",
                dir=destination.parent,
                prefix=f".{destination.name}.",
                suffix=".tmp",
                delete=False,
            ) as output,
        ):
            tmp_path = Path(output.name)
            final_url = response.geturl()
            if not isinstance(final_url, str) or not final_url.startswith("https://"):
                raise ValueError("Runtime dependency final URL must use HTTPS: " + repr(final_url))
            for block in iter(lambda: response.read(65_536), b""):
                total += len(block)
                if total > limit:
                    raise ValueError("Downloaded runtime dependency exceeded bounded size: " + destination.name)
                hasher.update(block)
                output.write(block)
            output.flush()
            os.fsync(output.fileno())
        actual = hasher.hexdigest()
        if actual != expected_sha256:
            raise ValueError(
                f"Checksum mismatch for {destination.name}: expected {expected_sha256}, got {actual}"
            )
        os.chmod(tmp_path, 0o644)
        os.replace(tmp_path, destination)
        tmp_path = None
        return destination
    finally:
        if tmp_path is not None:
            tmp_path.unlink(missing_ok=True)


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
    root: Path | None = None,
) -> Path:
    candidates: list[Path] = [Path(directory) / filename for directory in search_dirs]
    if gradle_glob:
        cache = _gradle_cache_root()
        if cache.is_dir():
            candidates.extend(sorted(cache.glob(gradle_glob)))
    for candidate in candidates:
        if not candidate.is_symlink() and candidate.is_file() and digest(candidate) == expected_sha256:
            return candidate
    if not allow_download:
        raise RuntimeError(
            f"Missing verified {MINECRAFT} runtime artifact {filename} ({expected_sha256}) in offline mode"
        )
    target_dir = cache_dir if cache_dir is not None else (ROOT / "server/fabric/mods")
    target_root = root if root is not None else (ROOT if cache_dir is None else None)
    return download_verified(url, target_dir / filename, expected_sha256, root=target_root)


def runtime_mod_inputs(
    root: Path = ROOT,
    *,
    search_dirs: tuple[Path, ...] = (),
    allow_download: bool = True,
    cache_dir: Path | None = None,
) -> list[tuple[str, Path]]:
    mods_dir = require_contained_regular_path(root, "server/fabric/mods")
    for entry in UPSTREAM_MODS:
        require_contained_regular_path(root, f"server/{entry['path']}")
    target_root: Path | None = None
    if cache_dir is None:
        target = mods_dir
        target_root = root
    else:
        target = cache_dir
        try:
            rel_cache = target.relative_to(root).as_posix()
        except ValueError:
            if target.is_symlink():
                raise ValueError("Refusing symbolic-link cache directory: " + str(target))
            for entry in UPSTREAM_MODS:
                require_regular_destination(target / entry["filename"])
        else:
            require_contained_regular_path(root, rel_cache)
            target_root = root
            for entry in UPSTREAM_MODS:
                require_contained_regular_path(root, f"{rel_cache}/{entry['filename']}")
    dirs = (*search_dirs, mods_dir)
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
            root=target_root,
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
    if server.is_symlink():
        raise ValueError("Refusing symbolic-link server directory: " + str(server))
    gradle_globs = {entry["path"]: entry["gradle_glob"] for entry in UPSTREAM_MODS}
    staged: dict[str, str] = {}
    for entry in LOCK_DOWNLOADS:
        destination = require_contained_regular_path(server, entry["path"])
        if not destination.is_symlink() and destination.is_file() and digest(destination) == entry["sha256"]:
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
            root=root,
        )
        if source.resolve() != destination.resolve():
            atomic_copy_verified(source, destination, entry["sha256"], root=root)
        elif destination.is_symlink() or digest(destination) != entry["sha256"]:
            raise RuntimeError("Staged artifact failed symlink or SHA-256 verification: " + entry["path"])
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
    version = lock.get("version")
    expected_bundled = expected_bundled_paths(version)
    downloads = lock.get("downloads")
    bundled = lock.get("bundled")
    if not isinstance(downloads, list) or not isinstance(bundled, list):
        raise ValueError("Dependency lock requires downloads and bundled lists")

    by_path: dict[str, dict] = {}
    for entry in downloads:
        if not isinstance(entry, dict):
            raise ValueError("Dependency lock download entry must be an object")
        path = entry.get("path")
        validate_relative_path(path)
        url = entry.get("url")
        sha = entry.get("sha256")
        if not isinstance(url, str) or not url.startswith("https://"):
            raise ValueError("Dependency lock download URL must use HTTPS: " + repr(path))
        if not isinstance(sha, str) or not SHA256_HEX.fullmatch(sha):
            raise ValueError("Dependency lock download SHA-256 is invalid: " + repr(path))
        if path in by_path:
            raise ValueError("Dependency lock contains duplicate download path: " + path)
        by_path[path] = entry

    expected_download_paths = {entry["path"] for entry in LOCK_DOWNLOADS}
    if set(by_path) != expected_download_paths:
        missing = sorted(expected_download_paths - set(by_path))
        extra = sorted(set(by_path) - expected_download_paths)
        raise ValueError(
            f"Dependency lock download set mismatch (missing={missing}, extra={extra})"
        )
    for expected in LOCK_DOWNLOADS:
        actual = by_path[expected["path"]]
        if actual.get("url") != expected["url"] or actual.get("sha256") != expected["sha256"]:
            raise ValueError("Dependency lock differs from pinned upstream artifact: " + expected["path"])

    bundled_by_path: dict[str, dict] = {}
    for entry in bundled:
        if not isinstance(entry, dict):
            raise ValueError("Dependency lock bundled entry must be an object")
        path = entry.get("path")
        validate_relative_path(path)
        sha = entry.get("sha256")
        if not isinstance(sha, str) or not SHA256_HEX.fullmatch(sha):
            raise ValueError("Dependency lock bundled SHA-256 is invalid: " + repr(path))
        if path in by_path:
            raise ValueError("Dependency lock bundled path overlaps downloads: " + path)
        if path in bundled_by_path:
            raise ValueError("Dependency lock contains duplicate bundled path: " + path)
        bundled_by_path[path] = entry

    if set(bundled_by_path) != expected_bundled:
        missing = sorted(expected_bundled - set(bundled_by_path))
        extra = sorted(set(bundled_by_path) - expected_bundled)
        raise ValueError(
            f"Dependency lock bundled set mismatch (missing={missing}, extra={extra})"
        )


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
