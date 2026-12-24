# QuickHudPanel — Opt-In Action-Bar HUD & Settings Menu

A 100% server-side Vanilla+ opt-in action-bar HUD widget and guarded 27-slot Chest Menu settings panel for Minecraft Java `26.4-snapshot-5` / Fabric `0.20.1` / Geyser `2.11.3-b1248`. No client mod or resource pack is required; Java and Bedrock/Geyser players get the same HUD output and controls through vanilla action bars, a guarded chest screen, and slash commands.

Source: [`QuickHudPanel.java`](../java/src/main/java/dev/convergence/QuickHudPanel.java). Tests: [`QuickHudPanelGameTests.java`](../java/src/gametest/java/dev/convergence/QuickHudPanelGameTests.java).

> **Testing status:** Automated native server GameTests cover the server-side logic, menu hardening, persistence, and sanitization. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending** — including Geyser chest-menu stability, touch ergonomics, compact mobile readability, and latency behavior.

## Default Behavior (Opt-In)

- **Opt-in by default (`OFF`):** `enabled = false`, `compact = false`, with all 5 modules enabled by default (`coords`, `biome`, `clock`, `compass`, `armor`). Players who have not turned `/hud` on never have their action bar overwritten by `QuickHudPanel`.
- **Non-color visual grammar:** Uses explicit `ON`/`OFF` labels and `·` separators rather than relying on color alone, so status stays readable across Java, Bedrock/mobile, and color-blind displays.
- **Zero mixins, zero Polymer warnings:** Built purely on Fabric/vanilla server APIs and guarded vanilla chest menus.

## Commands

All settings can be toggled either in the Chest Menu or directly via Java and Bedrock/Geyser-friendly slash commands:

| Command | Effect |
|---|---|
| `/hud` | Opens the guarded 27-slot Chest Menu settings panel (requires an empty screen/cursor and an eligible mode). |
| `/hud menu` | Same as `/hud`: opens the guarded 27-slot Chest Menu settings panel. |
| `/hud on` | Turns the master HUD switch ON for the active mode. |
| `/hud off` | Turns the master HUD switch OFF for the active mode. |
| `/hud toggle` | Toggles the master HUD switch ON/OFF for the active mode. |
| `/hud compact` | Toggles compact Bedrock/mobile mode (`<= 45` Unicode code points) ON/OFF for the active mode. |
| `/hud compact <on\|off>` | Explicitly enables or disables compact Bedrock/mobile mode (`<= 45` vs `<= 120` code points). |
| `/hud set <coords\|biome\|clock\|compass\|armor> <on\|off>` | Enables or disables an individual HUD module without needing to open the Chest Menu. |
| `/hud status` | Displays the active mode, compact state, enabled modules, and current sanitized HUD preview. |
| `/hud reset` | Resets settings for the active mode to defaults (`enabled = false`, `compact = false`, all 5 modules enabled). |
| `/hud help` | Prints the in-game command summary. |

## HUD Modules & Privacy Rules

1. **Coordinates (`coords`)** — Current block position (`XYZ`). Hidden automatically when `reducedDebugInfo` is active.
2. **Biome (`biome`)** — Current biome name, read in a **loaded-chunk-safe** way so it never triggers synchronous chunk loads. Hidden automatically when `reducedDebugInfo` is active.
3. **Clock (`clock`)** — 24-hour in-game world time.
4. **Facing / Compass (`compass`)** — 8-way cardinal/intercardinal facing direction.
5. **Armor Durability (`armor`)** — Aggregate remaining armor durability percentage computed with overflow-safe `long` math.

- **Reduced debug info respected:** Whenever `GameRules.REDUCED_DEBUG_INFO` or `player.isReducedDebugInfo()` is enabled, coordinates and biome are omitted from the rendered HUD.
- **No world-seed leaks:** `QuickHudPanel` never displays slime chunks or any other seed-derived information.

## Compact Bedrock Mode

- `/hud compact` and `/hud compact <on|off>` (plus an in-place toggle inside the 27-slot Chest Menu) switch between standard and compact formatting:
  - **Compact mode:** capped at `<= 45` Unicode code points for Bedrock/mobile screens.
  - **Standard (Java) mode:** capped at `<= 120` Unicode code points.
- Truncation always respects Unicode code-point boundaries and never splits supplementary surrogate pairs.

## Security, Persistence & Crossplay Hardening

- **Sanitized action-bar and menu text:** Strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters (`Character.isISOControl`), Unicode format characters (`Character.FORMAT`, such as bidi/zero-width controls), and Private Use Area characters (`U+E000–U+F8FF`, including Bedrock controller icons). UI text uses explicit `ON`/`OFF` labels and `·` separators rather than color alone.
- **Guarded 27-slot Chest Menu:** Accepts only empty-cursor `PICKUP` and `QUICK_MOVE` clicks on valid menu button slots (preserving Geyser/Bedrock touch compatibility while `quickMoveStack` returns empty and never transfers items). Strictly blocks player-inventory shift-click deposits, `SWAP` (hotbar/offhand), `THROW`, `PICKUP_ALL`, `CLONE`, `QUICK_CRAFT`, and non-empty cursor clicks, as well as item theft. Opening requires an empty screen, an empty cursor, and an eligible player mode matching `mode == GameModes.of(level)`. Toggle clicks update icons **in place** (never closing and reopening the screen, for Geyser stability), and menu state is resent after every refused action.
- **Eligible modes & privacy:** `QuickHudPanel` excludes `Adventure` and `Spectator` modes (matching `WorldInspect`, `EnderPouch`, and `ItemMagnet`), requiring active `Survival` or `Creative` gameplay with mode/world agreement (`mode == GameModes.of(level)`).
- **Refresh cadence & overlay arbitration:**
  - Steady **25-tick** refresh cadence with early updates only when the rendered text actually changes.
  - HUD updates pause while container/menu screens are open, yield for **40 ticks** during active `ConcertStage` performances, active `WorldInspect` targets, or priority notifications via `QuickHudPanel.yieldHud` (without modifying `WorldInspect.java`), and clear stale HUD text cleanly when turned off from an active state.
  - Refusal messages are rate-limited to at most **1 per second**.
  - **Silent spectators:** no HUD or refusal messages are sent to spectators.
- **Strict mode-keyed NBT persistence:** Saved inside `GameModes.state(player)` under `"quick_hud_panel_v1"` with a strict `format = 1` `IntTag` and per-mode sub-compounds keyed by mode name containing strict `ByteTag` `0`/`1` flags (including `"compact"`). Writes verify `mode == GameModes.of(level)`, flush through a single atomic `PlayerPersistence.save(player)` call, and **skip no-op saves** when nothing changed. Unknown, future-format, or malformed saved compounds fail closed and are preserved untouched rather than overwritten.
- **Clean lifecycle teardown:** Per-player runtime state is cleared cleanly on disconnect and mode change.
- **Zero mixins, zero Polymer warnings:** Uses no custom mixins and introduces no Polymer resource-pack warnings on Java or Bedrock/Geyser clients.

## Verification

Automated native GameTests in `QuickHudPanelGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) cover:

- Default-OFF opt-in behavior and all command toggles (`/hud`, `/hud menu`, `/hud on`, `/hud off`, `/hud toggle`, `/hud compact`, `/hud compact <on|off>`, `/hud set <module> <on|off>`, `/hud status`, `/hud reset`, `/hud help`).
- All 5 HUD modules (coordinates, loaded-chunk-safe biome lookup, 24h clock, 8-way compass, and overflow-safe `long` armor durability %), plus `reducedDebugInfo` suppression (`GameRules.REDUCED_DEBUG_INFO` and `player.isReducedDebugInfo()`).
- Compact (`<= 45`) vs standard (`<= 120`) Unicode code-point caps without splitting surrogate pairs, explicit `ON`/`OFF` and `·` formatting, and sanitization (`§.`, stray `§`, `Character.isISOControl`, `Character.FORMAT`, and Private Use Area `U+E000–U+F8FF`).
- Guarded 27-slot Chest Menu protections (in-place icon updates without close/reopen, empty-cursor `PICKUP`/`QUICK_MOVE` only on valid menu button slots with empty `quickMoveStack`, resend on refusal, blocking item theft, player-inventory shift-click deposits, `SWAP`, `THROW`, `PICKUP_ALL`, `CLONE`, `QUICK_CRAFT`, and non-empty cursor clicks).
- Mode-keyed `"quick_hud_panel_v1"` persistence (`format = 1` `IntTag`, per-mode sub-compounds, strict `ByteTag` `0`/`1` flags including `"compact"`), `Adventure`/`Spectator` exclusion and `mode == GameModes.of(level)` verification, fail-closed preservation of unknown/future/malformed data, atomic `PlayerPersistence.save(player)` with no-op save skipping, 25-tick/change-based refresh, open-screen pausing, 40-tick `ConcertStage`/`WorldInspect`/`yieldHud` yield window, stale HUD clearing on disable, 1/s refusal rate-limiting, silent spectators, and disconnect/mode-change cleanup.

Pending: live Java, Bedrock/Geyser, and iPad client playtests (including Geyser menu/touch behavior).
