# BuilderTorchAssist — Smart Torch Placement & Dual-Layer Light Checker

An opt-in, 100% server-side Vanilla+ smart torch placement helper and dual-layer (`LightLayer.BLOCK` + `LightLayer.SKY`) light-level checker designed for builders and redstone engineers. No client mod or resource pack is required; Java Edition and Bedrock / iPad (Geyser + Floodgate) players get full command parity through vanilla chat commands and sanitized plain-text overlays.

Source: [`BuilderTorchAssist.java`](../java/src/main/java/dev/convergence/BuilderTorchAssist.java). Tests: [`BuilderTorchAssistGameTests.java`](../java/src/gametest/java/dev/convergence/BuilderTorchAssistGameTests.java).

> **Testing status:** Automated native Fabric GameTests (`BuilderTorchAssistGameTests`) and packaging checks validate the server-side logic. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending**; treat real-client placement feel, touch command ergonomics, and ghost-block/latency behavior as unverified until tested on live devices.

## Commands

BuilderTorchAssist is **OFF by default** (opt-in) per game mode so building and redstone workflows stay uncluttered until enabled.

| Command | Action |
|---|---|
| `/torchassist` | Show current status for your active game mode (read-only, idempotent). |
| `/torchassist status` | Show current enabled state, auto-place state, `skipsky` state, threshold, and torch-stock readiness. |
| `/torchassist toggle` | Toggle TorchAssist `ON` or `OFF` for the current game mode. |
| `/torchassist on` | Enable TorchAssist for the current game mode (skips disk save if already `ON`). |
| `/torchassist off` | Disable TorchAssist for the current game mode (skips disk save if already `OFF`). |
| `/torchassist auto` | Toggle automatic dark-spot torch placement `ON` or `OFF` (rate-limited with a `10`-tick cooldown). |
| `/torchassist auto on` | Enable automatic dark-spot torch placement for the current game mode. |
| `/torchassist auto off` | Disable automatic dark-spot torch placement for the current game mode. |
| `/torchassist skipsky` | Toggle skipping open-sky positions during placement `ON` or `OFF` (**OFF by default**). |
| `/torchassist skipsky on` | Skip torch placement where open sky light is present (useful for daytime roof/courtyard builds). |
| `/torchassist skipsky off` | Allow torch placement even under open sky (default, so outdoor nighttime torch placement works). |
| `/torchassist threshold <0..13>` | Set the dark block-light threshold (default `0`, matching hostile mob spawn darkness in modern Minecraft). A position counts as dark when `LightLayer.BLOCK <= threshold`. |
| `/torchassist check` | Run a loaded-chunk-safe raycast check (falling back to your feet position if no target is hit). Always reports **both** `LightLayer.BLOCK` and `LightLayer.SKY`, night spawn-safety, and warns on **sky-lit-only daytime spots** that turn spawnable at night. |
| `/torchassist scan [1..8]` | Scan a bounded area around you (default radius `6`, strict max `8`, vertical `+-2`, loaded chunks only). Reports dark spots, night-unsafe spots, sky-lit-only traps, skipped unloaded chunks, and the nearest dark coordinates. |
| `/torchassist place` | Explicit Bedrock/Geyser-friendly smart torch placement. Places a floor torch or wall torch on a valid support face and skips spots that are already sufficiently lit. |

## Dual-Layer Light Rules

In modern Minecraft, hostile overworld mobs spawn at `LightLayer.BLOCK == 0` once sky light drops at night. Inspecting only combined light during the day hides dangerous rooftops, courtyards, and redstone halls that look bright under sunlight.

- **Placement condition:** Places only when `LightLayer.BLOCK <= threshold` (default `0`).
- **Always-visible sky light:** `LightLayer.SKY` is **always** reported in `/torchassist check` and `/torchassist scan` so sky-lit-only daytime traps are never hidden.
- **Optional `skipsky` gate:** Sky light only skips placement when `/torchassist skipsky on` is explicitly enabled (**OFF by default**, ensuring outdoor nighttime lighting works out of the box).
- **Bounded scans:** `/torchassist scan [1..8]` inspects loaded chunks only (zero synchronous chunk loading) and reports any skipped unloaded chunks alongside the nearest dark coordinates.

## Defaults & Mode-Keyed Persistence Contract

- **Defaults per mode (opt-in):** `enabled = false`, `auto_place = false`, `skip_open_sky = false`, `threshold = 0`.
- **Storage path:** persisted per player inside `GameModes.state(player)` under compound key `"builder_torch_assist_v1"`.
- **Strict NBT schema:**
  - `format`: `IntTag` (`1`)
  - `modes`: `CompoundTag` keyed by mode name (`modes.<mode>`), isolating Survival, Hardcore, and Creative preferences (and runtime cooldowns) so settings and cooldowns never leak across modes.
  - Per-mode fields under `modes.<mode>`:
    - `enabled`: `ByteTag` (`0` or `1`)
    - `auto_place`: `ByteTag` (`0` or `1`)
    - `skip_open_sky`: `ByteTag` (`0` or `1`)
    - `threshold`: `IntTag` (`0..13`)
- **Fail-closed forward compatibility:** any unknown/future `format` version, unexpected tag type, or malformed value under `"builder_torch_assist_v1"` **fails closed** (assistant stays disabled) and leaves the existing NBT compound **byte-for-byte untouched** rather than overwriting it.
- **No-op save elision:** setting toggles that leave the active value unchanged skip disk saves.

## Placement Path, Safety & Bedrock/Crossplay Guarantees

- **Normal vanilla item-use placement:** places through the normal vanilla item-use path (`ItemStack.useOn` / `UseOnContext`) so vanilla protection hooks, placement sounds, and player statistics apply naturally. Re-looks up the vanilla torch slot at the exact moment of use for full compatibility with `AutoToolSwap`.
- **Optional sneak-right-click assist (`MAIN_HAND` only):** when `enabled` is `ON`, `UseBlockCallback` handles only `MAIN_HAND` sneak-right-clicks while holding a mining tool (pickaxe, shovel, or axe — never hoes) to avoid Geyser dual-hand dispatch and preserve `CommunityEssentials`, `VanillaPlusCraft`, and `CropHarvesterHoe` interactions. Whenever no torch is placed, it returns `InteractionResult.PASS` so all other block-click mechanics and mods cooperate cleanly.
- **No block-break hook spam:** never hooks `PlayerBlockBreakEvents`, so block breaks (including `VanillaPlusCraft` Timber recursive breaks and cancelled breaks) never trigger unbounded torch placements; automatic and assisted placements stay gated by the `10`-tick per-mode cooldown.
- **Vanilla-only torch stock pre-validation & rollback safety:** consumes only plain `minecraft:torch` stacks with no custom data (`CUSTOM_DATA`), no custom name, no enchantments, and valid stack counts (`count <= maxStackSize`). Custom items, `convergence:*` items, `ServerMenu` navigator compasses, `CreativeGearPicker` items, and oversized stacks are never touched or consumed. Stock is pre-validated before placement and rolled back if placement or Survival consumption fails; Creative players place without consuming stock while obeying the same spatial and protection checks.
- **Mode, session & screen guards:** requires the active current player session, `ServerMenu.allowed(player)`, alive, non-spectator, non-Adventure (`GameType.ADVENTURE` refused), matching `GameModes.current(player)` and `GameModes.of(level)` (wrapped safely against `IllegalStateException`), and `InfinityJourney.emptyScreen(player)` before placing. **Sends NO messages to Spectators.**
- **Spatial, chunk & redstone protections:** preflight-checks **both** target and support chunks (plus entity-loaded state) and every chunk along a raycast (with `-1.0E-7` boundary expansion) or scan volume via `getChunkNow` before reads or writes — never triggers synchronous chunk loads. Enforces `isInWorldBounds`, `getWorldBorder().isWithinBounds`, `level.mayInteract(player, pos)`, and `player.mayInteract(level, pos)`. Refuses invalid faces, fluids, and sensitive redstone placements; supports floor torches and wall torches only on valid supporting surfaces; skips spots already above the configured light threshold.
- **Cooldown & refusal rate-limiting:** enforces a `10`-tick cooldown using `long`-tick arithmetic so the light engine can settle between placements without tick-wrap bugs. Refusal feedback is rate-limited to `<= 1/s`.
- **Bedrock ghost-torch prevention:** after placement refusals, the server resends both the target block state and the held slot so Bedrock/Geyser clients do not linger with phantom torches or desynced hotbar counts.
- **Sanitized plain-text crossplay output:** strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, Unicode `Character.FORMAT` code points (bidi/zero-width), and Private Use Area code points `U+E000–U+F8FF` (Bedrock controller icons). Uses plain text separated by `·` with explicit `ON`/`OFF` labels, capped at `<= 120` Unicode code points without splitting surrogate pairs.
- **Zero mixins:** implemented purely with server-side Fabric APIs and vanilla Minecraft hooks.

## Verification

- Automated native Fabric GameTests: `dev.convergence.BuilderTorchAssistGameTests` (registered in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests` in `java/src/gametest/resources/fabric.mod.json`).
- Crossplay packaging manifest: `BUILDER_TORCH_ASSIST.md` bundled in `tools/package_crossplay.py` and checked by `tests/test_package_world_preservation.py`.
- **Pending manual QA:** live Java Edition, Bedrock/Geyser, and iPad touch-client playtests (including daytime sky-lit-only warnings, `skipsky` outdoor night lighting, sneak-right-click mining-tool assist, `AutoToolSwap` compatibility, ghost-torch resync on refusals, redstone proximity safety, and `·`-separated plain-text action-bar readability).
