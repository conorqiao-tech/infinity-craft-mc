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
| `/waystone bind <name>` | Bookmarks the looked-at loaded Lodestone (within `5` blocks), underfoot Lodestone, or your current loaded safe position. Max `8` bookmarks per mode (`[a-z0-9_-]`, max `20` chars after sanitization; `"on"`, `"off"`, `"status"`, and `"none"` are reserved). |
| `/waystone list` | Lists all bound waypoints in your current mode with coordinates, dimension, distance + cardinal direction (`N/NE/E/SE/S/SW/W/NW`), and `[GUIDE ON]` marker (zero chunk loads). |
| `/waystone guide <name>` | Enables live action-bar sanitized text guidance (distance, cardinal direction, height delta) toward `<name>` (idempotent; skips no-op saves). |
| `/waystone guide on` | Re-enables live guidance for your saved target (idempotent). |
| `/waystone guide off` | Turns off live guidance (idempotent; skips no-op saves). |
| `/waystone guide status` | Shows guide `ON`/`OFF`, target, distance, and cardinal direction (read-only). |
| `/waystone attune <name>` | **Explicit opt-in:** attunes a single plain vanilla `minecraft:compass` (`count == 1`, no `CUSTOM_DATA`, not a navigator/picker) in your main hand to `<name>` in your current dimension using `LodestoneTracker(..., false)` so vanilla never clears the target when no physical Lodestone is present or the chunk is unloaded. Plain compasses are **never** modified silently. |
| `/waystone remove <name>` | Removes `<name>` from the current mode (and stops the active guide if it was targeting `<name>`). |

## Guarded 27-Slot Chest Menu (Java & Bedrock/Geyser)

Opening `/waystone` or `/waystone menu` displays a guarded 3-row (`27`-slot) vanilla chest menu that updates **in-place** without closing or reopening the screen for Geyser reliability:

- **Slots `0..7` (Lodestone icons):** Bound waypoints for the current mode. An enchanted glint marks the active guide target. Clicking toggles/selects the live guide in-place. Lore displays `ON`/`OFF`, coordinates, distance + cardinal direction (`N`/`NE`/`E`/`SE`/`S`/`SW`/`W`/`NW`), and slash-command equivalents for touch clients (such as iPad/Bedrock).
- **Slot `18` (Guide status):** Shows guide `ON`/`OFF`; clicking toggles the live guide `ON`/`OFF` in-place (re-enabling a saved target when `OFF`, or turning it `OFF` when `ON`).
- **Slot `19` (Compass — Attune Held Compass):** Explicit opt-in button matching `/waystone attune <name>` for attuning a single plain vanilla `minecraft:compass` in your main hand.
- **Slot `20` (Bind / Remove hint):** Shows `/waystone bind <name>` and `/waystone remove <name>` usage hints.
- **Slot `22` (Summary Book):** Shows current mode, bookmark count (`n/8`), guide `ON`/`OFF` state, and a wayfinding-only note (no teleportation).
- **Slot `26` (Barrier):** Close button.

Clicks are guarded against stolen icons, non-empty cursors, invalid actions, stale connections, and mode or dimension changes.

## Persistence & Mode Isolation

- **Storage key:** Stored per player under `GameModes.state(player)` key `"waystone_compass_v1"` with strict `format = 1` (`IntTag`), strict `ByteTag` (`0`/`1`) booleans, and per-mode subcompounds (`SURVIVAL`, `HARDCORE`, `CREATIVE`). Validated dimension keys and bounded block coordinates are persisted independently of any `LodestoneTracker` compass component, so breaking a physical Lodestone or losing a compass never erases saved bookmarks.
- **Coherent saves & no-op skipping:** Staged mutations flush in a single `PlayerPersistence.save(player)` snapshot, and idempotent commands (such as redundant `guide on` / `guide off` / re-selecting the active guide) skip no-op saves.
- **Forward-compatible fail-closed parsing:** Unknown/future format versions (`format != 1`) or malformed NBT fail closed and remain byte-for-byte untouched instead of being overwritten.
- **Strict mode & dimension isolation:** Bookmarks are isolated per eligible mode (`SURVIVAL`, `HARDCORE`, `CREATIVE`). Every use validates `mode == GameModes.of(level)`, dimension match, and recognized server dimensions for the active mode (Overworld/Nether/End for Survival, `convergence:hardcore` for Hardcore, `convergence:creative` for Creative). `ADVENTURE`, `HUB`, `MINIGAMES`, and `SPECTATOR` are refused.

## Safety & Crossplay Guardrails

- **Pointing & wayfinding only (no teleportation):** Never moves the player, never overrides `/home`, and has no teleport cooldown or combat-lock mechanics.
- **Always-visible text bearing:** Always renders sanitized distance + cardinal direction text (`N`, `NE`, `E`, `SE`, `S`, `SW`, `W`, `NW`) alongside compass pointing — crucial on Bedrock/Geyser where custom worlds map to vanilla dimensions.
- **Zero synchronous chunk loads:** Every raycast segment (including `Mth.lerp(-1.0E-7, ...)` endpoint expansion), Lodestone block lookup, and safe-position lookup verifies `getChunkNow != null` before reading block data. Never calls `CommunityServer.safe()`. Live guidance and `/waystone list` are pure math with zero chunk reads.
- **Opt-in compass attunement safety:** `/waystone attune <name>` and menu slot `19` only modify a single plain vanilla `minecraft:compass` (`count == 1`, no `CUSTOM_DATA`, not a `ServerMenu` navigator or Creative gear picker). Uses `LodestoneTracker(..., false)` so vanilla preserves the target without requiring a loaded chunk or physical Lodestone. Plain compasses are never modified silently.
- **Rate-limited refusals & silent spectators:** Uses overworld `getGameTime()` (`long`) to rate-limit refusal feedback (max `1`/second per player). Spectators receive silent refusal with no messages.
- **Sanitized, accessible, mobile-friendly overlays:** Strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, Unicode `Character.FORMAT` code points (bidi/zero-width), and Bedrock private-use-area icons (`U+E000–U+F8FF`). Uses explicit `ON`/`OFF` labels, plain text, and `·` separators (never color alone), and caps overlays to `<= 120` Unicode code points without splitting surrogate pairs so readouts stay compact on phones and Bedrock clients.

## Packaging & Verification

- Registered in `Convergence.onInitialize()` via `WaystoneCompass.register()`.
- GameTests registered under `WaystoneCompassGameTests` in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests`.
- Included in crossplay packaging via `tools/package_crossplay.py`.
- **Pending:** live Java, Bedrock/Geyser, and iPad client playtests.
