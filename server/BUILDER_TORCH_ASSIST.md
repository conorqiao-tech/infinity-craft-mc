# BuilderTorchAssist — Smart Torch Placement & Dual-Layer Light Checker

An opt-in, 100% server-side Vanilla+ smart torch placement helper and dual-layer (`LightLayer.BLOCK` + `LightLayer.SKY`) light-level checker designed for builders and redstone engineers. No client mod or resource pack is required; Java Edition and Bedrock / iPad (Geyser + Floodgate) players get full command parity through vanilla chat commands and sanitized plain-text overlays.

Source: [`BuilderTorchAssist.java`](../java/src/main/java/dev/convergence/BuilderTorchAssist.java). Tests: [`BuilderTorchAssistGameTests.java`](../java/src/gametest/java/dev/convergence/BuilderTorchAssistGameTests.java).

> **Testing status:** Automated native Fabric GameTests (`BuilderTorchAssistGameTests`) and packaging checks validate the server-side logic. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending**; treat real-client placement feel, touch command ergonomics, and ghost-block/latency behavior as unverified until tested on live devices.

## Commands

BuilderTorchAssist passive assist is **OFF by default** (opt-in) per game mode so building and redstone workflows stay uncluttered until enabled. On-demand commands — **`/torchassist place`**, **`/torchassist place feet`**, **`/torchassist check`**, and **`/torchassist scan`** — work even while passive assist (`enabled`) is `OFF`.

| Command | Action |
|---|---|
| `/torchassist` | Show current status for your active game mode (read-only, idempotent). |
| `/torchassist help` | Show a concise plain-text command reference (silent for Spectators). |
| `/torchassist status` | Show current enabled state, auto-place state, `skipSky=ON`/`skipSky=OFF` display state, threshold, and torch-stock readiness. |
| `/torchassist toggle` | Toggle TorchAssist `ON` or `OFF` for the current game mode. |
| `/torchassist on` | Enable TorchAssist for the current game mode (skips disk save if already `ON`). |
| `/torchassist off` | Disable TorchAssist for the current game mode (skips disk save if already `OFF`). |
| `/torchassist auto` | Toggle automatic dark-spot torch placement `ON` or `OFF` (rate-limited with a `10`-tick cooldown). |
| `/torchassist auto on` | Enable automatic dark-spot torch placement for the current game mode. |
| `/torchassist auto off` | Disable automatic dark-spot torch placement for the current game mode. |
| `/torchassist skipsky` | Toggle skipping open-sky positions during placement (`skipSky=ON`/`skipSky=OFF`; **OFF by default**). |
| `/torchassist skipsky on` | Skip torch placement where open sky light is present. **Note:** this skips outdoor **nighttime** placement as well because vanilla `LightLayer.SKY` remains positive outdoors. |
| `/torchassist skipsky off` | Allow torch placement even under open sky (default, so outdoor nighttime torch placement works). |
| `/torchassist threshold <0..13>` | Set the dark block-light threshold (default `0`, matching hostile mob spawn darkness in modern Minecraft). A position counts as dark when `LightLayer.BLOCK <= threshold`. |
| `/torchassist check` | Works on-demand even when `enabled` is `OFF`. Run a loaded-chunk-safe raycast check (falling back to your feet position if no target is hit). Always reports **both** `LightLayer.BLOCK` and `LightLayer.SKY`, reports `"Block light 0 · potential night spawn risk"` when block light is zero, and warns on sky-lit-only spots that turn spawnable at night. |
| `/torchassist scan [1..8]` | Works on-demand even when `enabled` is `OFF`. Scan a bounded area around you (default radius `6`, strict max `8`, vertical `+-2`, loaded chunks only). Reports dark spots, night-unsafe spots, sky-lit-only traps, skipped unloaded chunks, and the nearest dark coordinates. |
| `/torchassist place` | Works on-demand even when `enabled` is `OFF`. Explicit Bedrock/Geyser-friendly smart torch placement on the aimed block/face (floor or wall torch on a valid support face; skips already-lit spots). Refuses invalid, protected, or unloaded aimed targets instead of silently falling back to feet; falls back to feet **only** on a genuine raycast miss. |
| `/torchassist place feet` | Works on-demand even when `enabled` is `OFF`. Explicitly attempt smart torch placement at your feet position (subject to the same light, support, protection, border, and reach checks). |

## Dual-Layer Light Rules

In modern Minecraft, hostile overworld mobs spawn at `LightLayer.BLOCK == 0` once sky light drops at night. Inspecting only combined light during the day hides dangerous rooftops, courtyards, and redstone halls that look bright under sunlight.

- **Placement condition:** Places only when `LightLayer.BLOCK <= threshold` (default `0`).
- **Always-visible sky light:** `LightLayer.SKY` is **always** reported in `/torchassist check` and `/torchassist scan` alongside `"Block light 0 · potential night spawn risk"` warnings so sky-lit-only traps are never hidden.
- **Optional `skipSky` gate:** Sky light only skips placement when `/torchassist skipsky on` is explicitly enabled (`skipSky=ON`; **OFF by default**). Enabling `skipSky` skips **both daytime and outdoor nighttime** placement under open sky because vanilla `LightLayer.SKY` stays positive outdoors regardless of time of day.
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
- **Partial entries & fail-closed forward compatibility:** partial `format = 1` mode entries may omit optional known keys and cleanly fall back to defaults. Any unknown/future `format` version, unknown key, unexpected tag type, or malformed value under `"builder_torch_assist_v1"` **fails closed** (assistant stays disabled) and leaves the existing NBT compound **byte-for-byte untouched** rather than overwriting it.
- **No-op save elision:** setting toggles that leave the active value unchanged skip disk saves.

## Placement Path, Safety & Bedrock/Crossplay Guarantees

- **Vanilla `ItemStack.useOn` placement semantics:** invokes vanilla `ItemStack.useOn` / `UseOnContext` placement semantics (vanilla `canPlace`, sounds, `GameEvent.BLOCK_PLACE`, `CriteriaTriggers.PLACED_BLOCK`, and `Stats.ITEM_USED`) combined with TorchAssist's explicit spatial, `WorldBorder`, dual `mayInteract`, and support-block guards. Internal `useOn` does not replay the full incoming packet or Fabric callback pipeline, so all TorchAssist protection checks run explicitly before and around placement. Re-looks up the vanilla torch slot at the exact moment of use for full compatibility with `AutoToolSwap`.
- **Optional sneak-right-click assist (`MAIN_HAND` only):** when `enabled` is `ON`, `UseBlockCallback` handles only `MAIN_HAND` sneak-right-clicks while holding a mining tool (pickaxe, shovel, or axe — never hoes) to avoid Geyser dual-hand dispatch and preserve `CommunityEssentials`, `VanillaPlusCraft`, and `CropHarvesterHoe` interactions. Also supports direct replaceable-grass click targeting (`SHORT_GRASS`, `FERN`, `DEAD_BUSH`). Whenever no torch is placed, it returns `InteractionResult.PASS` so all other block-click mechanics and mods cooperate cleanly.
- **Vanilla tool-action preservation:** `UseBlockCallback` returns `InteractionResult.PASS` when holding an axe on strippable logs, wood, bamboo, or copper (preserving log stripping, copper scraping, and unwaxing) or a shovel on flattenable dirt/grass or campfires (preserving path flattening and campfire dousing).
- **No block-break hook spam:** never hooks `PlayerBlockBreakEvents`, so block breaks (including `VanillaPlusCraft` Timber recursive breaks and cancelled breaks) never trigger unbounded torch placements; automatic and assisted placements stay gated by the `10`-tick per-mode cooldown.
- **Exception-safe transactional placement, stock pre-validation & Creative save elision:** consumes only plain `minecraft:torch` stacks with no custom data (`CUSTOM_DATA`), no custom name, no enchantments, and valid stack counts (`count <= maxStackSize`). Custom items, `convergence:*` items, `ServerMenu` navigator compasses, `CreativeGearPicker` items, and oversized stacks are never touched or consumed. Stock is pre-validated before placement, and placement, consumption, and rollback run transactionally with exception safety:
  - On failure, rollback attempts log **`ROLLED_BACK`** vs **`ROLLBACK_INCOMPLETE`** for operators.
  - On rollback failure/incompleteness, TorchAssist sends an unthrottled warning to the player, automatically pauses the player's session, and returns a non-`PASS` interaction result to block follow-through.
  - Creative players place without consuming stock and skip no-op disk saves while obeying the same spatial and protection checks.
- **Mode, session, screen & Bedrock form guards:** requires the active current player session, `ServerMenu.allowed(player)`, alive, non-spectator, non-Adventure (`GameType.ADVENTURE` refused), matching `GameModes.current(player)` and `GameModes.of(level)` (wrapped safely against `IllegalStateException`), and `InfinityJourney.emptyScreen(player)` before placing. Suspends activity while an active Bedrock form ticket is open (`InfinityJourney.ACTIVE`). **Sends NO messages to Spectators.**
- **Unified support-block protection across ALL paths:** `onUseBlock`, `/torchassist place`, `/torchassist place feet`, and silent skips in `autoPlace` share one unified protection check that refuses attaching torches onto:
  - signal sources, block entities, and containers;
  - workstations (`ANVIL`, `STONECUTTER`, `GRINDSTONE`, `LOOM`, `CARTOGRAPHY_TABLE`, `SMITHING_TABLE`, `FLETCHING_TABLE`, `CRAFTING_TABLE`);
  - interactive utilities (`COMPOSTER`, cauldrons, beds, candles, `RESPAWN_ANCHOR`, cake, flower pots, `DRAGON_EGG`, `END_PORTAL_FRAME`, campfires, note blocks, levers, doors, trapdoors, fence gates, buttons, and pressure plates);
  - redstone components (pistons, redstone lamps, copper bulbs, TNT, rails, observers, repeaters, comparators, wire, tripwire, target blocks, and sculk sensors).
- **Full spatial, permission, chunk & reach safety:** preflight-checks **both** target and support chunks (plus entity-loaded state) and every chunk along a raycast (with `-1.0E-7` boundary expansion) or scan volume via `getChunkNow` before reads or writes — never triggers synchronous chunk loads. Enforces `isInWorldBounds`, `getWorldBorder().isWithinBounds`, `level.mayInteract`, and `player.mayInteract` on **both** target `pos` and `supportPos`, enforces bounded player reach (`<= 7.5` blocks), and validates `StandingAndWallBlockItem` resolved placement orientation before and after `ItemStack.useOn` so torches never attach onto unvalidated, protected, or out-of-border neighbors. Refuses invalid faces and fluids; supports floor torches and wall torches only on valid supporting surfaces; skips spots already above the configured light threshold.
- **Canonical cooldowns & pending-light coordination:** uses canonical overworld `getGameTime()` (`long`-tick arithmetic) for per-mode placement cooldowns (`10` ticks so the light engine can settle) and refusal feedback rate-limiting (`20` ticks, i.e., `<= 1/s`). Active cooldowns are preserved across disconnect/reconnect with expired-only pruning on disconnect. A short local pending-light reservation (`10` ticks) coordinates across nearby players to prevent multi-player double-spend before light levels update.
- **Independent one-shot out-of-torch notice:** auto-place tracks an independent depletion notice latch per mode, notifying **once** when vanilla torches run out and staying silent until torches return to inventory.
- **Lightweight saves & open-screen settings feedback:** per-torch placement updates vanilla inventory cleanly without forcing a synchronous `.dat` flush every `10` ticks (`PlayerPersistence.save` runs only when persistent preferences change); open-screen settings attempts return a rate-limited refusal (still silent for Spectators).
- **Deduplicated Bedrock ghost-torch & slot recovery:** after placement refusals, the server resends the target block state plus deduplicated slot recovery packets (`selected`, `source`, and `offhand 45`) so Bedrock/Geyser clients do not linger with phantom torches or desynced hotbar counts.
- **Sanitized plain-text crossplay output:** strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, Unicode `Character.FORMAT` code points (bidi/zero-width), and Private Use Area code points `U+E000–U+F8FF` (Bedrock controller icons). Uses plain text separated by `·` with explicit `ON`/`OFF` labels, capped at `<= 120` Unicode code points without splitting surrogate pairs.
- **Zero mixins:** implemented purely with server-side Fabric APIs and vanilla Minecraft hooks.

## Verification

- Automated native Fabric GameTests: `dev.convergence.BuilderTorchAssistGameTests` (registered in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests` in `java/src/gametest/resources/fabric.mod.json`).
- Crossplay packaging manifest: `BUILDER_TORCH_ASSIST.md` is bundled in the server package manifest (`tools/package_crossplay.py`). Packaging and world-preservation behavior is covered by the `tests/test_package_world_preservation.py` unit test suite (which does not explicitly assert `BUILDER_TORCH_ASSIST.md`).
- **Pending manual QA:** live Java Edition, Bedrock/Geyser, and iPad touch-client playtests (including `"Block light 0 · potential night spawn risk"` warnings, `skipSky` outdoor night behavior, `/torchassist place` vs `/torchassist place feet`, sneak-right-click mining-tool assist, `AutoToolSwap` compatibility, deduplicated ghost-torch/slot resync on refusals, Bedrock form ticket suspension, redstone proximity safety, and `·`-separated plain-text action-bar readability).
