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
| `/hud` | Opens the guarded 27-slot Chest Menu settings panel (requires an empty screen/cursor, not sleeping, and an eligible mode). |
| `/hud menu` | Same as `/hud`: opens the guarded 27-slot Chest Menu settings panel. |
| `/hud on` | Turns the master HUD switch ON for the active mode. |
| `/hud off` | Turns the master HUD switch OFF for the active mode. |
| `/hud toggle` | Toggles the master HUD switch ON/OFF for the active mode. |
| `/hud all` | Turns the HUD ON and enables all 5 modules while preserving your current `compact` preference (exact command equivalent of the Chest Menu's Enable All button). |
| `/hud preset <compact\|full\|minimal>` | Applies a one-command setup preset: `compact` (HUD ON, compact Bedrock mode `<= 45` code points, all 5 modules ON), `full` (HUD ON, standard Java mode `<= 120` code points, all 5 modules ON), or `minimal` (HUD ON, compact mode, Coordinates + Clock only). |
| `/hud compact` | Toggles compact Bedrock/mobile mode (`<= 45` Unicode code points) ON/OFF for the active mode. |
| `/hud compact <on\|off>` | Explicitly enables or disables compact Bedrock/mobile mode (`<= 45` vs `<= 120` code points). |
| `/hud set <coords\|biome\|clock\|compass\|armor> <on\|off>` | Enables or disables an individual HUD module without needing to open the Chest Menu. |
| `/hud status` | Displays the active mode, compact state, enabled modules, and current sanitized HUD preview. |
| `/hud reset` | Resets settings for the active mode to defaults (`enabled = false`, `compact = false`, all 5 modules enabled). |
| `/hud help` | Prints the in-game command summary. |

## HUD Modules & Privacy Rules

1. **Coordinates (`coords`)** — Current block position (`XYZ`). Hidden automatically when `reducedDebugInfo` is active.
2. **Biome (`biome`)** — Current biome name, read in a **loaded-chunk-safe** way so it never triggers synchronous chunk loads. Hidden automatically when `reducedDebugInfo` is active.
3. **Clock (`clock`)** — 24-hour in-game world time. Dimensions without a default clock or with fixed time (such as the Nether and End) display `--:--` instead of a bogus `06:00`.
4. **Facing / Compass (`compass`)** — 8-way cardinal/intercardinal facing direction.
5. **Armor Durability (`armor`)** — Aggregate remaining armor durability percentage computed with overflow-safe `long` math.

- **Reduced debug info respected:** Whenever `GameRules.REDUCED_DEBUG_INFO` or `player.isReducedDebugInfo()` is enabled, coordinates and biome are omitted from the rendered HUD.
- **No world-seed leaks:** `QuickHudPanel` never displays slime chunks or any other seed-derived information.

## Compact Bedrock Mode

- `/hud compact` and `/hud compact <on|off>` (plus an in-place toggle inside the 27-slot Chest Menu) switch between standard and compact formatting:
  - **Compact mode:** capped at `<= 45` Unicode code points for Bedrock/mobile screens.
  - **Standard (Java) mode:** capped at `<= 120` Unicode code points.
- **Whole-module compact layout:** Compact mode preserves whole numeric modules (`coords`, `clock`, `compass`, `armor`) and trims or omits `biome` (or trailing whole modules) cleanly rather than slicing mid-clock or mid-token. Truncation respects Unicode code-point boundaries, never splits supplementary surrogate pairs, and trims dangling trailing `·` separators/whitespace in compact Bedrock lines.

## Security, Persistence & Crossplay Hardening

- **Sanitized action-bar and menu text:** Strips Minecraft formatting pairs (`§.`), stray `§`, isolated/unpaired UTF-16 surrogates, ISO control characters (`Character.isISOControl`), Unicode format characters (`Character.FORMAT`, such as bidi/zero-width controls), and Private Use Area characters (`U+E000–U+F8FF`, including Bedrock controller icons). UI text uses explicit `ON`/`OFF` labels and `·` separators rather than color alone.
- **Guarded 27-slot Chest Menu:** Accepts only empty-cursor `PICKUP` and `QUICK_MOVE` clicks on valid menu button slots (preserving Geyser/Bedrock touch compatibility while `quickMoveStack` returns empty and never transfers items). Strictly blocks player-inventory shift-click deposits, `SWAP` (hotbar/offhand), `THROW`, `PICKUP_ALL`, `CLONE`, `QUICK_CRAFT`, and non-empty cursor clicks, as well as item theft. Opening or keeping open the 27-slot Chest Menu is blocked while sleeping in a bed (`!isSleeping()`), and opening/validation requires `connection.isAcceptingMessages()`, an empty screen, an empty cursor, and an eligible player mode. Every click action has command parity (including `/hud all` for the Enable All button and `/hud preset <compact|full|minimal>`). Toggle clicks update icons **in place** (never closing and reopening the screen, for Geyser stability), play a subtle private UI click sound cue on settings changes (`SoundEvents.UI_BUTTON_CLICK`, heard only by the player), emit a rate-limited refusal if a save is refused, and resend menu state after every refused action. Open menu previews automatically refresh if `reducedDebugInfo` changes or if a `/hud` command updates settings behind an open menu.
- **Eligible modes & privacy:** `QuickHudPanel` supports **`Survival`, `Hardcore`, and `Creative`** (excluding `Adventure`, `Spectator`, `Hub`, and `Minigames`). Eligibility requires `connection.isAcceptingMessages()`, a valid `safeMode` (failing closed if `"active"` in `GameModes.state(player)` is a non-`StringTag`), an explicit recognized-dimension check (`minecraft:overworld`, `minecraft:the_nether`, or `minecraft:the_end` for `Survival`; `convergence:hardcore` for `Hardcore`; `convergence:creative` for `Creative`), `mode == GameModes.of(level)`, and exact `GameType`-to-`Mode` agreement (`GameType.SURVIVAL` for `Survival`/`Hardcore`, `GameType.CREATIVE` for `Creative`).
- **Refresh cadence & overlay arbitration:**
  - Uses overflow-safe `long` overworld `getGameTime()` timing for refresh cadence, yield windows, and refusal rate-limiting (zero 32-bit tick wrap lockout).
  - Minimum **10-tick send gap** (`MIN_SEND_INTERVAL_TICKS`) even when rendered text changes (so transient action-bar notices from other features are not wiped within `<= 4` ticks while walking), alongside steady **25-tick** unchanged-text refresh and immediate first send on enable, menu close, or post-yield reclaim.
  - Pre-send `WorldInspect` target check on non-5th-tick sends (bounded by the 10-tick send gap — zero idle raycasts and zero `% 5` tick-phase stomps), aligned with `WorldInspect.inspectAllowed` and `InfinityJourney.emptyScreen` for exact agreement.
  - HUD tick updates pause whenever a container/menu screen is open or the inventory cursor is non-empty (`InfinityJourney.emptyScreen`), and yield for **40 ticks** during active `ConcertStage` performances, active `WorldInspect` targets, or priority notifications via the cross-feature arbitration hooks `QuickHudPanel.yieldHud(player)` (default 40-tick convenience hook) and `QuickHudPanel.yieldHud(player, ticks)` (without modifying `WorldInspect.java`). Cross-feature integration with post-merge action-bar producers (`WaystoneCompass`, one-shot notices) will wire through `QuickHudPanel.yieldHud(player)`.
  - Resumes immediately once a yield expires (including short yields `< 25` ticks). Stale-HUD clearing only clears an action-bar overlay still owned by `QuickHudPanel` (within the fade window and not yielding to `ConcertStage` or active `WorldInspect`) when turned off or when a player becomes ineligible/disabled during tick.
  - Refusal messages are rate-limited to at most **1 per second**.
  - **Silent spectators:** no HUD or refusal messages are sent to spectators.
- **Strict mode-keyed NBT persistence:** Saved inside `GameModes.state(player)` under `"quick_hud_panel_v1"` with a strict `format = 1` `IntTag` and strictly per-mode sub-compounds for `survival`, `hardcore`, and `creative` containing strict `ByteTag` `0`/`1` flags (including `"compact"`). Validation enforces a strict v1 schema (rejecting empty mode compounds, root booleans, disallowed or wrong-case mode keys, and unknown keys while preserving them untouched). Writes revalidate full player/mode/dimension eligibility inside `saveSettings()` (including `mode == GameModes.of(level)`), flush through a single atomic `PlayerPersistence.save(player)` call, and **skip no-op saves** when nothing changed. Rapid 27-slot menu toggle clicks coalesce synchronous `PlayerPersistence.save(player)` disk flushes across a **10-tick** window (flushing immediately on the first click, on tick cooldown expiry, on menu close, on disconnect, and on `SERVER_STOPPING`) to defend against click-spam disk-save amplification without losing any setting change. Unknown, future-format, or malformed saved compounds fail closed and are preserved untouched rather than overwritten.
- **Clean lifecycle teardown:** Per-player runtime state is cleared cleanly on disconnect and mode change, with lifecycle cleanup registered on `SERVER_STARTED`, `SERVER_STOPPING`, and `SERVER_STOPPED`.
- **Zero mixins, zero Polymer warnings:** Uses no custom mixins and introduces no Polymer resource-pack warnings on Java or Bedrock/Geyser clients.

## Verification

Automated native GameTests in `QuickHudPanelGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) cover:

- Default-OFF opt-in behavior and all command toggles (`/hud`, `/hud menu`, `/hud on`, `/hud off`, `/hud toggle`, `/hud all`, `/hud preset <compact|full|minimal>`, `/hud compact`, `/hud compact <on|off>`, `/hud set <module> <on|off>`, `/hud status`, `/hud reset`, `/hud help`).
- All 5 HUD modules (coordinates, loaded-chunk-safe biome lookup, 24h clock with `--:--` for dimensions lacking a default clock or using fixed time such as Nether/End, 8-way compass, and overflow-safe `long` armor durability %), plus `reducedDebugInfo` suppression (`GameRules.REDUCED_DEBUG_INFO` and `player.isReducedDebugInfo()`).
- Compact (`<= 45`) vs standard (`<= 120`) Unicode code-point caps with whole-module compact layout (preserving numeric modules and trimming/omitting `biome` or trailing whole modules rather than slicing mid-token, with no dangling trailing `·` separators or split surrogate pairs), explicit `ON`/`OFF` and `·` formatting, and sanitization (`§.`, stray `§`, isolated/unpaired UTF-16 surrogates, `Character.isISOControl`, `Character.FORMAT`, and Private Use Area `U+E000–U+F8FF`).
- Guarded 27-slot Chest Menu protections (sleeping guard `!isSleeping()`, in-place icon updates without close/reopen, automatic preview refresh when `reducedDebugInfo` changes or `/hud` updates settings behind an open menu, private `SoundEvents.UI_BUTTON_CLICK` feedback on settings changes, empty-cursor `PICKUP`/`QUICK_MOVE` only on valid menu button slots with empty `quickMoveStack`, resend on refusal, blocking item theft, player-inventory shift-click deposits, `SWAP`, `THROW`, `PICKUP_ALL`, `CLONE`, `QUICK_CRAFT`, and non-empty cursor clicks).
- Mode-keyed `"quick_hud_panel_v1"` persistence (strict v1 schema with `format = 1` `IntTag`, strictly non-empty `survival`/`hardcore`/`creative` sub-compounds, rejecting root booleans, disallowed/wrong-case mode keys, and unknown keys while preserving them untouched, strict `ByteTag` `0`/`1` flags including `"compact"`), full player/mode/dimension eligibility revalidation in `saveSettings()`, recognized-dimension and exact `GameType`-to-`Mode` agreement (`Adventure`, `Spectator`, `Hub`, and `Minigames` excluded), fail-closed preservation of unknown/future/malformed data, atomic `PlayerPersistence.save(player)` with no-op save skipping and coalesced menu-save flushing on cooldown expiry/menu close/disconnect/`SERVER_STOPPING`, overflow-safe `long` overworld `getGameTime()` timing, 10-tick minimum send gap (`MIN_SEND_INTERVAL_TICKS`) + 25-tick unchanged-text refresh with immediate first send on enable/menu close/post-yield reclaim, pre-send `WorldInspect` check on non-5th-tick sends (aligned with `inspectAllowed` + `InfinityJourney.emptyScreen`), open-screen and non-empty-cursor pausing (`InfinityJourney.emptyScreen`), 40-tick `ConcertStage`/`WorldInspect`/`QuickHudPanel.yieldHud` yield window with immediate post-yield resume (including short yields `< 25` ticks), owned-overlay-only stale HUD clearing (within the fade window and not yielding to `ConcertStage` or active `WorldInspect`), 1/s refusal rate-limiting, silent spectators, and disconnect/mode-change/`SERVER_STARTED`/`SERVER_STOPPING`/`SERVER_STOPPED` cleanup.

Pending: live Java, Bedrock/Geyser, and iPad client playtests (including Geyser menu/touch behavior).
