# Community Essentials

Built-in, server-side Vanilla+ quality-of-life features for InfinityCraft MC. Everything runs natively on the Fabric server using vanilla blocks, sounds, particles, overlays, and commands, designed for **Java Edition** and **Bedrock / iPad (Geyser + Floodgate)** without extra client mods or resource packs. Automated verification runs on the headless Java GameTest server; live iPad touch verification has not yet been run for these features.

## Features

### 1. Right-Click Crop Harvest & Auto-Replant
- Right-click (tap-use on Bedrock) a mature **wheat, carrots, potatoes, beetroot, nether wart, or cocoa pod** while **not sneaking**.
- Allowed held items: **empty hand**, any **hoe** (`#minecraft:hoes`), or that crop's own **seed/item**. Custom `convergence:*` items, the Infinity Menu navigator, and other tools/items pass through normally.
- Respects `GameRules.BLOCK_DROPS`: when block drops are disabled, the callback returns `PASS` so crops are not reset and hoes are not damaged while drops are suppressed.
- Drops are calculated with vanilla `Block.getDrops` using your held tool (so **Fortune** applies).
- Replants at age `0` while preserving directional properties (for example `CocoaBlock.FACING`).
- Outside Creative, harvesting updates `Stats.BLOCK_MINED`, applies vanilla mining exhaustion (`0.005F`), and damages hoes by `1` via `hurtAndBreak`.
- Right-click harvesting mature wheat also advances the Commons **Infinity Wheat Harvest** goal via `CommonsEvents.recordWheatHarvest`.
- Suppresses same-tick follow-up offhand interactions (such as bone meal on the freshly replanted crop) after a successful main-hand harvest.
- Plays crop break + replant sounds and subtle `HAPPY_VILLAGER` particles.
- **Toggle:** `/qol harvest <on|off>` (default `ON`).

### 2. Synchronized Double-Door Opening
- Right-click either half of a paired hand-openable door (oak, spruce, birch, etc.) while **not sneaking** to open or close both doors together.
- **Iron doors stay redstone-only** (`canOpenByHand()` is enforced).
- **Sneak + right-click** passes through to vanilla single-door behavior (hands must be empty on vanilla clients when you want to toggle rather than place an item).
- Only pairs matching door blocks on `LOWER`/`UPPER` halves with the same `FACING`, opposite `HINGE`, and valid interaction permissions on both positions.
- Triggers `DoorBlock.setOpen` once for the clicked door and syncs the twin cleanly via `setBlock` + `gameEvent` (no double-toggle or double-sound).
- **Toggle:** `/qol doors <on|off>` (default `ON`).

### 3. Inventory Sort, Chest Sort & Quick-Stack
- `/sort` — Merges identical compatible stacks (`ItemStack.isSameItemSameComponents`) and deterministically sorts main inventory slots **9–35 only**. Hotbar (`0–8`), armor, and offhand are never modified.
- `/sort chest` — Raycasts up to **5 blocks** for an unlocked, unoccupied, accessible `ChestBlockEntity` (including double chests via `ChestBlock.getContainer`) or `BarrelBlockEntity` and merges/sorts its slots. Because it operates on any unlocked, accessible container within reach, shared unlocked chests can be organized too.
- `/quickstack` — Scans unlocked, unoccupied, accessible chests and barrels within **6 blocks** that pass a **line-of-sight clip** from the player's eye position (double chests deduplicated; no depositing through solid walls). Runs a **partial-stack fill pass across all eligible containers first**, then fills empty slots in containers that already hold a matching item. Only main inventory slots **9–35** are deposited; hotbar (`0–8`), armor, offhand, and `ServerMenu` / `CreativeGearPicker` navigation items are never moved.

### 4. Private Death Coordinates, Scaled Portal-Target `/coords` & `/qol`
- On death in **Survival** or **Hardcore**, your last death `(dimension, x, y, z)` is saved privately to your player data (`GameModes.state(p)` under `community_essentials_v1` with immediate `PlayerPersistence.save(p)`). Stale-player death callbacks are ignored via exact player-list identity checks. Automatic death chat notices respect `/qol death_coords`.
- `/coords` — Refused in `MINIGAMES` and `ADVENTURE`. Privately displays your current dimension, `X, Y, Z`, and the **scaled** Overworld↔Nether portal target (`floor(x/8), y, floor(z/8)` or `x*8, y, z*8`). Note that actual portal linking searches nearby existing portals and safe terrain rather than guaranteeing a portal exists at those exact numbers.
- `/coords death` — Privately displays your saved last death coordinates, plus distance in blocks when you are in the same dimension.
- `/coords share` — Refused in `MINIGAMES` and `ADVENTURE`. Gated by `CommunityServer.allowChat()` (respects public-chat mute and throttle) and a persistent 5-second (`100`-tick) cooldown that survives disconnect/reconnect. Sends coordinates **only to players in the same `GameModes` mode** (never a global broadcast).
- `/qol` — Shows your current toggle states (`harvest`, `doors`, `death_coords`).
- `/qol <harvest|doors|death_coords> <on|off>` — Persists per-player toggles in `community_essentials_v1` inside your player save (rejecting stale player instances).

## Java & Bedrock Notes
- All interactions run through server-side Fabric callbacks (`UseBlockCallback`, `ServerLivingEntityEvents.AFTER_DEATH`, and Brigadier commands) with vanilla sounds, particles, action-bar overlays, and chat messages.
- Automated verification covers headless Java GameTests (including `gameMode.useItemOn`, both hands, and packet inspection). Live iPad/Bedrock touch verification should still be performed before relying on full touch-screen parity.

## Safety & Anti-Dupe Guarantees
- **Mode & world isolation:** Harvest and double-doors require `SURVIVAL`, `HARDCORE`, or `CREATIVE` with matching active mode and dimension (`GameModes.current(p) == GameModes.of(level)`), alive, non-spectator, non-Adventure, loaded chunk, within world border, and `level.mayInteract(p, pos)`.
- **Container & inventory guards:** `/sort`, `/sort chest`, and `/quickstack` require `ServerMenu.allowed(p)` (blocking `OPERATOR_TRANSFERS` and stale sessions), `BackpackStorage.storageAllowed(p)`, `InfinityJourney.emptyScreen(p)` (no open container or cursor item), matching active mode/dimension, and non-Adventure mode.
- **Zero-duplication crop replant:** Non-Creative replanting consumes `1` seed/item from vanilla drops first or a plain (unmodified) stack in player inventory `0–35`. If neither has a seed, the callback returns `PASS` without breaking, dropping loot, damaging tools, or conjuring a seed. World state is updated before popping remaining drops or damaging hoes.
- **Oversized-stack & conservation guards:** Empty stacks are ignored; any non-empty stack with `count > maxStackSize` is rejected before mutating inventories or containers (preventing silent `setItem()` clamping loss such as `65 → 64`). Component-aware hash buckets (`ItemStack.hashItemAndComponents` + `isSameItemSameComponents`) verify exact multiset conservation in linear time; `/quickstack` rolls back atomically on mismatch.
- **Container locking & crash boundary:** `/sort chest` and `/quickstack` reject locked containers (`isLocked()` / `!canOpen(p)`), containers currently open by another non-spectator player (`getEntitiesWithContainerOpen()`), blocked chests (`ChestBlock.getContainer(..., false)`), ungenerated loot-table containers (`getLootTable() != null`), and containers failing `mayInteract` or `stillValid`. Both halves of a double chest are checked independently. Destination containers/chunks are marked dirty before `PlayerPersistence.save(player)` is invoked; chunks are not force-flushed synchronously per command.
- **Privacy & forward-compatible saves:** Death coordinates are stored per player and only printed to that player. Malformed or future-format `community_essentials_v1` compounds are preserved untouched rather than overwritten.

## Manual QA Checklist
1. **Crop harvest (Java + live iPad):** Right-click mature wheat with empty hand, Fortune hoe, and wheat seeds; confirm age resets to `0`, drops reflect Fortune without extra seeds, Commons Wheat Harvest increments, hoe loses 1 durability, and offhand bone meal does not fire on the same click. Confirm `BLOCK_DROPS=false` returns `PASS`. Test mature carrots, cocoa facing, and nether wart.
2. **Double doors:** Test paired oak doors across all 4 facings (`NORTH`, `SOUTH`, `EAST`, `WEST`) and both halves; confirm one sound and both halves synced. Sneak-click with empty hands toggles one door. Confirm iron doors ignore hand clicks.
3. **Sort & quick-stack:** Scramble slots `9–35` with partial stacks and custom-named tools while keeping items in hotbar `0–8`, armor, offhand, and Infinity Menu compass; confirm `/sort` only touches `9–35`. Verify `/sort chest` rejects locked and occupied-open containers. Verify `/quickstack` skips walls (LOS), tops up partial stacks across all visible chests before using empty slots, deduplicates double chests, and conserves totals.
4. **Death coords & toggles:** Die in Survival with two players online; confirm only the dying player receives coords, `/coords death` shows distance, `/coords` shows scaled negative-coord target, `/coords share` stays inside the same mode, respects chat mute/throttle, and keeps cooldown across reconnect.
