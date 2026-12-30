# infinity-companion

Read-only native companion CLI for the InfinityCraft Minecraft `26.4.1` crossplay server, written in **Blood `0.0.26`**.

It uses Blood's typed capability system (`needs { std.sys.Fs, std.sys.Stdio, std.sys.Env, std.sys.Process, std.sys.Net, std.sys.Clock }`) so every command — including stale/recycled `launcher.lock` PID liveness verification via `std.sys.Process.kill(pid, 0)` and `/bin/ps` command check — is deterministic and tested completely in-memory with `std.sys.MemFs`, `std.sys.Stdio.Capture`, `std.sys.Env.Test`, and `std.sys.Process.Test` (zero live filesystem mutation).

## Toolchain Setup (macOS)

```bash
export PATH="$HOME/.blood/bin:$PATH"
export BLOOD_CC="$PWD/scripts/blood-cc.sh"
```

`scripts/blood-cc.sh` passes `-isysroot .../MacOSX26.0.sdk` from Xcode because CommandLineTools `MacOSX27.2.sdk` emits `arm64e.x1-macos` TBDs that `ld-1221.4` rejects.

## Build & Verify

```bash
blood test
blood check
blood lint
mkdir -p bin && blood build -o bin/infinity-companion
```

## Usage

Pass `--root "/path/to/server"` or set `INFINITY_SERVER_ROOT="/path/to/server"` (defaults to the current directory `.`):

```bash
export INFINITY_SERVER_ROOT="/path/to/server"
./bin/infinity-companion status
./bin/infinity-companion status --json
./bin/infinity-companion probe
./bin/infinity-companion probe --json
./bin/infinity-companion doctor
./bin/infinity-companion doctor --json
./bin/infinity-companion serve --port 8787
./bin/infinity-companion watch --interval 3 --count 3
./bin/infinity-companion catalogue --category equipment
./bin/infinity-companion catalogue --category blocks
./bin/infinity-companion worlds
./bin/infinity-companion snapshot --json
./bin/infinity-companion audit
./bin/infinity-companion crashes
./bin/infinity-companion leaderboards
./bin/infinity-companion history --limit 12
./bin/infinity-companion realm
./bin/infinity-companion backup-check
./bin/infinity-companion crossplay
./bin/infinity-companion metrics
./bin/infinity-companion verify-lock
./bin/infinity-companion logs --lines 20
./bin/infinity-companion backups --limit 5
./bin/infinity-companion --root "/path/to/server" verify-lock --json
```

The loopback dashboard (`serve --port 8787`) is strictly read-only (`GET` only on `127.0.0.1`, strict CSP) and displays live Java/Bedrock probes with an inline SVG latency sparkline, Geyser & Creative Bridge telemetry parsed from the latest boot in `.owner-launch.log` (with STUN public WAN IPs redacted), live server tick time (`fabric/community-status.json`), Polymer/Bedrock pack & mod inventory, **World Dimensions & Storage** (`/api/worlds`, crash report count & `.mca` region storage bars), **Realm, World NBT & Roster** (`/api/realm`, pure-Blood gzipped `level.dat` NBT decoder with seed omitted, built-in lobbies/maps, helper agent breakdown, and UUID/IP-free roster counts), **Minigame Leaderboards** (`/api/leaderboards`, player UUIDs omitted), **Boot & Session History** (`/api/history`, native `std.compress.gzip` decompression of rotated `.log.gz` archives), a searchable **Crossplay Item & Block Catalogue** (`/api/catalogue`, including decoded `note_block` custom blocks), allowlisted **Config Audit** (`/api/audit`, secrets ignored), **Crash Forensics** (`/api/crashes`), **Verify Backup ZIP** (`/api/backup-check`, zero-copy `pread` ZIP central-directory integrity check wired into `doctor`), **Crossplay Sync** (`/api/crossplay`, allowlisted `geyser/config.yml`, Floodgate key digest parity without exposing keys, catalogue sync, bridge & pack checks wired into `doctor`'s 9th check `crossplay_sync`), **Prometheus /metrics** (`/metrics`, OpenMetrics 0.0.4 exposition), a one-click **Export JSON** download (`/api/snapshot`), total backup storage usage, SHA-256 lock verification, `doctor` diagnostics, and filterable log tabs (`All latest.log`, `Errors & Warns`, `Geyser & Bridge`).

You can also override the default server root via `INFINITY_SERVER_ROOT`.
