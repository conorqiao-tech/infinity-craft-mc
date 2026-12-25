# WaystoneCompass — Personal Wayfinding Bookmarks & Live Compass Guide

A 100% server-side Vanilla+ personal bookmarking, live action-bar compass guide, and opt-in vanilla compass attunement system. **WaystoneCompass is strictly for pointing and wayfinding — it does NOT teleport**, so it complements `/home` cleanly instead of competing with it. No client mod is required; Java and Bedrock (Geyser) players share the same slash commands and guarded 27-slot vanilla chest menu.

- Source: [`WaystoneCompass.java`](../java/src/main/java/dev/convergence/WaystoneCompass.java) (zero mixins required)
- Tests: [`WaystoneCompassGameTests.java`](../java/src/gametest/java/dev/convergence/WaystoneCompassGameTests.java)

> **Testing status:** automated server GameTests cover `WaystoneCompass` (pass status verified by the native GameTest suite). **Live Java, Bedrock/Geyser, and iPad client playtests remain pending**; treat real-client touch-screen ergonomics, compass needle rendering in custom dimensions, and action-bar readability on phones/tablets as **unverified** until checked on live devices.

## Commands (Java & Bedrock/iPad)

Java and Bedrock (Geyser/iPad) players use the exact same `/waystone` commands:

| Command | Effect |
|---|---|
| `/waystone` | Opens the guarded 27-slot Waystone chest menu (requires no other open screen and an empty cursor). |
| `/waystone menu` | Opens the guarded 27-slot Waystone chest menu. |
| `/waystone status` | Shows current mode, bookmark count (`n/8`), guide `ON`/`OFF` state, and distance + cardinal direction when active (read-only, zero saves). |
| `/waystone help` | Lists all `/waystone` commands for Java and Bedrock/iPad clients. |
| `/waystone bind <name>` | Bookmarks the looked-at loaded Lodestone (within `5` blocks), underfoot Lodestone, or your current loaded, permitted block coordinates (not a "safe position" — WaystoneCompass is wayfinding-only and never teleports). Aiming across an unloaded chunk boundary refuses binding instead of silently falling back to your feet, and attempting to bind inside spawn-protected terrain (where `mayInteract` returns false for non-operators) emits a clear `"area is spawn protected"` refusal message. Max `8` bookmarks per mode (`[a-z0-9_-]`, max `20` chars after sanitization; `"on"`, `"off"`, `"status"`, and `"none"` are reserved). |
| `/waystone list` | Lists all bound waypoints in your current mode with coordinates, dimension, distance + cardinal direction (`N/NE/E/SE/S/SW/W/NW`), and `[GUIDE ON]` marker (zero chunk loads). |
| `/waystone guide` | Shows live guide status (same as `/waystone guide status`; convenient on Bedrock/iPad touch keyboards). |
| `/waystone guide <name>` | Enables live action-bar sanitized text guidance (distance, cardinal direction, height delta) toward `<name>` (idempotent; skips no-op saves). |
| `/waystone guide on` | Re-enables live guidance for your saved target (idempotent). |
| `/waystone guide off` | Turns off live guidance (idempotent; skips no-op saves). |
| `/waystone guide status` | Shows guide `ON`/`OFF`, target, distance, and cardinal direction (read-only). |
| `/waystone attune <name>` | **Explicit opt-in:** attunes a single completely unpatched plain vanilla `minecraft:compass` (`count == 1`, `getComponentsPatch().isEmpty()`) in your main hand to `<name>` in your current dimension using `LodestoneTracker(..., false)` so vanilla never clears the target when no physical Lodestone is present or the chunk is unloaded. Revalidates world bounds and world border at attunement time. Protects earned rewards (such as the Expedition Atlas **Wayfinder's Compass**), stacked, `CUSTOM_DATA`, navigator, picker, vanilla physical-Lodestone (`tracked == true`), enchanted, anvil-renamed, custom-lore, and custom-model compasses. Re-attuning is allowed only for WaystoneCompass-attuned compasses. Attuned compasses retain their saved coordinates independently until explicitly re-attuned. Plain compasses are **never** modified silently. |
| `/waystone remove <name>` | Removes `<name>` from the current mode (and stops the active guide if it was targeting `<name>`). |

## Guarded 27-Slot Chest Menu (Java & Bedrock/Geyser)

Opening `/waystone` or `/waystone menu` displays a guarded 3-row (`27`-slot) vanilla chest menu that updates **in-place** without closing or reopening the screen for Geyser reliability:

- **Slots `0..7` (Lodestone icons):** Bound waypoints for the current mode. An enchanted glint marks the active guide target. Clicking toggles/selects the live guide in-place. Lore displays `ON`/`OFF`, coordinates, distance + cardinal direction (`N`/`NE`/`E`/`SE`/`S`/`SW`/`W`/`NW`), and slash-command equivalents for touch clients (such as iPad/Bedrock).
- **Slot `18` (Guide status):** Shows guide `ON`/`OFF`; clicking toggles the live guide `ON`/`OFF` in-place (re-enabling a saved target when `OFF`, or turning it `OFF` when `ON`). If `active_guide` references a deleted or missing waypoint, it renders as `Guide: OFF (missing target)` with no glint.
- **Slot `19` (`ATTUNE_SLOT` — Compass, Attune Held Compass):** Explicit opt-in button matching `/waystone attune <name>` for attuning a single unpatched plain vanilla `minecraft:compass` (or re-attuning an existing WaystoneCompass-attuned compass) in your main hand. Requires a primary left-click (`PICKUP`, button `0`) and verifies that the selected hotbar slot, held item, and target waypoint have not changed since the menu rendered. Failed `ATTUNE_SLOT` clicks surface immediate Bedrock-visible feedback via a rate-limited overlay and an in-place error status in the slot's lore **without closing the menu**.
- **Slot `20` (Bind / Remove hint):** Shows `/waystone bind <name>` and `/waystone remove <name>` usage hints.
- **Slot `22` (Summary Book):** Shows current mode, bookmark count (`n/8`), guide `ON`/`OFF` state, and a wayfinding-only note (no teleportation).
- **Slot `26` (Barrier):** Close button.

Clicks are guarded against stolen icons, non-empty cursors, invalid actions, stale connections, and mode or dimension changes; repeated menu mutations are debounced (`10` ticks) to avoid synchronous disk-save spam. Refused clicks call `resetQuickCraft()` and `sendAllDataToRemote()` so client inventory state stays strictly synced (especially on Geyser/Bedrock).

## Overlay Arbitration & Mobile Guidance

- **Cadence & refresh:** Live action-bar guide polling runs every `20` ticks (`1s`), with a `30`-tick (`1.5s`) refresh cadence when the rendered readout is unchanged so Bedrock and Java action bars stay visible without spamming packets.
- **Automatic overlay yield & backoff:** Guide updates automatically yield to `WorldInspect` whenever `WorldInspect` is actively inspecting a target, yield to `ConcertStage` during music concerts, and apply a `40`-tick (`2s`) backoff after transient command or menu notices so important feedback is never immediately overwritten.
- **Compact mobile formatting:** Long waypoint names use compact formatting (`WS: <name> ...`) and stay capped to `<= 120` Unicode code points without splitting surrogate pairs for phone and iPad/Bedrock readability.
- **Vertical-only guidance:** When horizontal distance is `< 0.75` blocks and `|dy| > 3` blocks, guidance reports purely vertical direction (`above` / `below`) rather than flickering arbitrary cardinal bearings.
- **Unloaded chunk-boundary bind refusal:** If `/waystone bind <name>` is aimed across an unloaded chunk boundary, binding is refused instead of silently falling back to your feet.

## Persistence & Mode Isolation

- **Storage key:** Stored per player under `GameModes.state(player)` key `"waystone_compass_v1"` with strict `format = 1` (`IntTag`), strict `ByteTag` (`0`/`1`) booleans, and per-mode subcompounds (`SURVIVAL`, `HARDCORE`, `CREATIVE`). Dimensions must be canonical non-empty-path `Identifier` values, and coordinates are validated against exact Minecraft wire/packed `BlockPos` limits (`X/Z` in `[-30,000,000, 29,999,999]`, `Y` in `[-2048, 2047]`). Strict guide-target relationship validation requires `active_guide` to exist in `waypoints` and `guide_enabled` to reference a valid target. Coordinates are persisted independently of any `LodestoneTracker` compass component, so breaking a physical Lodestone or losing a compass never erases saved bookmarks (and attuned compasses retain their saved coordinates independently until explicitly re-attuned).
- **Coherent saves & no-op skipping:** Staged mutations flush in a single `PlayerPersistence.save(player)` snapshot, and idempotent commands (such as redundant `guide on` / `guide off` / re-selecting the active guide) skip no-op saves.
- **Forward-compatible fail-closed parsing & strict key allowlists:** Unknown/future format versions (`format != 1`), malformed NBT, or unexpected keys fail closed and remain byte-for-byte untouched instead of being overwritten. Strict allowlists are enforced on:
  - `waystone_compass_v1`: `format`, `modes`
  - Per-mode objects (`SURVIVAL`, `HARDCORE`, `CREATIVE`): `guide_enabled`, `active_guide`, `waypoints`
  - Waypoint entries: `dim`, `x`, `y`, `z`
- **Strict mode & dimension isolation:** Bookmarks are isolated per eligible mode (`SURVIVAL`, `HARDCORE`, `CREATIVE`). Every use validates `mode == GameModes.of(level)`, dimension match, and recognized server dimensions for the active mode (Overworld/Nether/End for Survival, `convergence:hardcore` for Hardcore, `convergence:creative` for Creative). `ADVENTURE`, `HUB`, `MINIGAMES`, and `SPECTATOR` are refused.

## Safety & Crossplay Guardrails

- **Pointing & wayfinding only (no teleportation):** Never moves the player, never overrides `/home`, and has no teleport cooldown or combat-lock mechanics.
- **Always-visible text bearing:** Always renders sanitized distance + cardinal direction text (`N`, `NE`, `E`, `SE`, `S`, `SW`, `W`, `NW`) alongside compass pointing — crucial on Bedrock/Geyser where custom worlds map to vanilla dimensions. Switches to purely vertical `above` / `below` when horizontal distance is `< 0.75` blocks and `|dy| > 3` blocks.
- **Zero synchronous chunk loads:** Raycast preflight uses `BlockGetter.traverseBlocks` checking `getChunkNow != null` on every traversed block cell (matching vanilla's exact traversal, including negative-direction `t == 1.0` chunk-boundary crossings). Every Lodestone block lookup and standing-block lookup also verifies `getChunkNow != null` before reading block data. Never calls `CommunityServer.safe()`. Aiming `/waystone bind <name>` across an unloaded chunk boundary refuses binding instead of silently falling back to your feet. Live guidance and `/waystone list` are pure math with zero chunk reads.
- **Opt-in compass attunement safety:** `/waystone attune <name>` and menu slot `19` (`ATTUNE_SLOT`) require initial attunement to target a single completely unpatched plain vanilla `minecraft:compass` (`count == 1`, `getComponentsPatch().isEmpty()`), protecting earned rewards such as the Expedition Atlas **Wayfinder's Compass**, vanilla tracked Lodestone compasses (`tracked == true`), `CUSTOM_DATA`, navigator/picker items, and enchanted/renamed/custom-lore/custom-model compasses. Re-attuning is allowed only for WaystoneCompass-attuned compasses. Attunement revalidates world bounds and world border, and uses `LodestoneTracker(..., false)` so vanilla preserves the target without requiring a loaded chunk or physical Lodestone. Attuned compasses retain their saved coordinates independently until explicitly re-attuned, and plain compasses are never modified silently.
- **Rate-limited refusals & silent spectators:** Uses overworld `getGameTime()` (`long`) to rate-limit refusal feedback (max `1`/second per player). Spectators receive silent refusal with no messages.
- **Sanitized, accessible, mobile-friendly overlays:** Strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, Unicode `Character.FORMAT` code points (bidi/zero-width), and Bedrock private-use-area icons (`U+E000–U+F8FF`). Uses explicit `ON`/`OFF` labels, plain text, and `·` separators (never color alone), compact `WS: <name> ...` formatting for long names, and caps overlays to `<= 120` Unicode code points without splitting surrogate pairs so readouts stay compact on phones and Bedrock clients.

## Packaging & Verification

- Registered in `Convergence.onInitialize()` via `WaystoneCompass.register()`.
- GameTests registered under `WaystoneCompassGameTests` in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests`.
- Included in crossplay packaging via `tools/package_crossplay.py`.
- **Pending:** live Java, Bedrock/Geyser, and iPad client playtests.
