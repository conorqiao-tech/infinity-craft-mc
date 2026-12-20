# Community Essentials

Built-in, server-side Vanilla+ quality-of-life features for InfinityCraft MC. Everything runs natively on the Fabric server using vanilla blocks, sounds, particles, overlays, and commands, so **Java Edition** and **Bedrock / iPad (Geyser + Floodgate)** players get the same behavior with no client mods or extra resource packs.

## Features

### 1. Right-Click Crop Harvest & Auto-Replant
- Right-click (tap-use on Bedrock) a mature **wheat, carrots, potatoes, beetroot, torchflower, nether wart, or cocoa pod** while **not sneaking**.
- Allowed held items: **empty hand**, any **hoe** (`#minecraft:hoes`), or that crop's own **seed/item**. Custom `convergence:*` items, the Infinity Menu navigator, and other tools/items pass through normally.
- Drops are calculated with vanilla `Block.getDrops` using your held tool (so **Fortune** applies).
- Replants at age `0` while preserving directional properties (for example `CocoaBlock.FACING`).
- Non-Creative hoes take `1` durability damage via `hurtAndBreak`.
- Plays crop break + replant sounds and subtle `HAPPY_VILLAGER` particles.
- **Toggle:** `/qol harvest <on|off>` (default `ON`).

### 2. Synchronized Double-Door Opening
- Right-click either half of a paired hand-openable door (oak, spruce, birch, etc.) while **not sneaking** to open or close both doors together.
- **Iron doors stay redstone-only** (`canOpenByHand()` is enforced).
- **Sneak + right-click** opens or closes only the single clicked door.
- Only pairs matching door blocks on `LOWER`/`UPPER` halves with the same `FACING`, opposite `HINGE`, and valid interaction permissions on both positions.
- Triggers `DoorBlock.setOpen` once for the clicked door and syncs the twin cleanly via `setBlock` + `gameEvent` (no double-toggle or double-sound).
- **Toggle:** `/qol doors <on|off>` (default `ON`).

### 3. Inventory Sort, Chest Sort & Quick-Stack
- `/sort` — Merges identical compatible stacks (`ItemStack.isSameItemSameComponents`) and deterministically sorts main inventory slots **9–35 only**. Hotbar (`0–8`), armor, and offhand are never modified.
- `/sort chest` — Raycasts up to **5 blocks** for an unlocked, accessible `ChestBlockEntity` (including double chests via `ChestBlock.getContainer`) or `BarrelBlockEntity` and merges/sorts its slots.
- `/quickstack` — Scans unlocked, accessible chests and barrels within **6 blocks** (double chests deduplicated). Deposits matching items (`ItemStack.isSameItemSameComponents`) from main inventory slots **9–35 only** into containers that already hold a matching item, filling partial stacks first and then empty slots. Hotbar (`0–8`), armor, offhand, and `ServerMenu` / `CreativeGearPicker` navigation items are never moved.

### 4. Private Death Coordinates, Portal-Aware `/coords` & `/qol`
- On death in **Survival** or **Hardcore**, your last death `(dimension, x, y, z)` is saved privately to your player data (`GameModes.state(p)` under `community_essentials_v1` with immediate `PlayerPersistence.save(p)`). Automatic death chat notices respect `/qol death_coords`.
- `/coords` — Privately displays your current dimension, `X, Y, Z`, and exact linked Overworld↔Nether portal coordinates (`floor(x/8), y, floor(z/8)` and `x*8, y, z*8`).
- `/coords death` — Privately displays your saved last death coordinates, plus distance in blocks when you are in the same dimension.
- `/coords share` — Broadcasts your current coordinates to server chat (rate-limited with a 5-second / 100-tick cooldown per player).
- `/qol` — Shows your current toggle states (`harvest`, `doors`, `death_coords`).
- `/qol <harvest|doors|death_coords> <on|off>` — Persists per-player toggles in `community_essentials_v1` inside your player save.

## Java & Bedrock Parity
- All interactions run through server-side Fabric callbacks (`UseBlockCallback`, `ServerLivingEntityEvents.AFTER_DEATH`, and Brigadier commands) with vanilla sounds, particles, action-bar overlays, and chat messages.
- Bedrock touch players trigger harvest and double-doors using the normal Interact/Use action, and run `/sort`, `/sort chest`, `/quickstack`, `/coords`, and `/qol` in chat (or command shortcuts).
- Sneaking cleanly opts out of both crop auto-replant and double-door sync on both editions.

## Safety & Anti-Dupe Guarantees
- **Mode & world isolation:** Harvest and double-doors require `SURVIVAL`, `HARDCORE`, or `CREATIVE` with matching active mode and dimension (`GameModes.current(p) == GameModes.of(level)`), alive, non-spectator, non-Adventure, loaded chunk, within world border, and `level.mayInteract(p, pos)`.
- **Container & inventory guards:** `/sort`, `/sort chest`, and `/quickstack` require `BackpackStorage.storageAllowed(p)`, `InfinityJourney.emptyScreen(p)` (no open container or cursor item), matching active mode/dimension, and non-Adventure mode. Lobby, minigames, transitions, and pending mode switches are blocked.
- **Zero-duplication crop replant:** Non-Creative replanting consumes `1` seed/item from vanilla drops first or a plain (unmodified) stack in player inventory `0–35`. If neither has a seed, the callback returns `PASS` without breaking, dropping loot, damaging tools, or conjuring a seed. World state is updated before popping remaining drops or damaging hoes.
- **Strict item conservation:** `mergeAndSort` verifies exact component-aware multisets (`ItemStack.isSameItemSameComponents` + total counts) before mutating slots. `/quickstack` snapshots player main inventory + candidate containers before moving items and rolls back atomically if totals ever disagree.
- **Locked & loot-table container safety:** `/sort chest` and `/quickstack` reject locked containers (`isLocked()` / `!canOpen(p)`), blocked chests (`ChestBlock.getContainer(..., false)`), ungenerated loot-table containers (`getLootTable() != null`), and containers failing `mayInteract` or `stillValid`. Both halves of a double chest are checked independently.
- **Privacy & forward-compatible saves:** Death coordinates are stored per player and only printed to that player (never broadcast unless they explicitly run `/coords share`). Malformed or future-format `community_essentials_v1` compounds are preserved untouched rather than overwritten.

## Manual QA Checklist
1. **Crop harvest (Java + iPad):** Right-click mature wheat with empty hand, Fortune hoe, and wheat seeds; confirm age resets to `0`, drops match Fortune without extra seeds, and hoe loses 1 durability. Sneak-click confirms single vanilla behavior. Remove/block seed source in Survival to verify `PASS`. Test mature cocoa pod facing and nether wart.
2. **Double doors:** Right-click both lower and upper halves of paired oak doors; confirm both halves of both doors toggle together with a single sound. Sneak-click toggles only one door. Confirm iron doors ignore hand clicks.
3. **Sort & quick-stack:** Scramble slots `9–35` with partial stacks and custom-named tools while keeping items in hotbar `0–8`, armor, offhand, and the Infinity Menu compass; run `/sort` and confirm only `9–35` sort and merge identically. Look at a double chest and run `/sort chest`. Place matching/non-matching items in nearby chests/barrels (plus one locked chest) and run `/quickstack`; confirm locked chest is untouched, double chest is deduplicated, and total counts match.
4. **Death coords & toggles:** Die in Survival with two players online; confirm only the dying player receives the coordinates, `/coords death` reports distance in the same dimension, `/coords` shows exact negative-coord `floorDiv` portal math, `/coords share` enforces cooldown, and `/qol harvest off` persists across relog.
