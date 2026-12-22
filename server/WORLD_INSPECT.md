# WorldInspect — Server-Side Block & Entity Inspector

A lightweight, read-only, server-side **Jade / WTHIT**-style inspector for **Java Edition** and **Bedrock / iPad (Geyser + Floodgate)**. Players require no client mod or resource pack; everything renders over vanilla action-bar overlays and private chat messages. Source: [`WorldInspect.java`](../java/src/main/java/dev/convergence/WorldInspect.java). Tests: [`WorldInspectGameTests.java`](../java/src/gametest/java/dev/convergence/WorldInspectGameTests.java).

> **Testing status:** Automated headless Java GameTests pass on the server. Live Java client, Bedrock/Geyser client, and iPad touch layout testing have **not** yet been run for this feature.

## Commands

- `/inspect` — Toggle the live action-bar HUD **ON / OFF** (default **OFF** so the action bar stays uncluttered until opted in).
- `/inspect on` / `/inspect off` — Explicitly enable or disable the live HUD.
- `/inspect now` — Run a one-shot inspection of the aimed block or visible living entity within **5 blocks** (sends to both action bar and private chat).

Your toggle preference is persisted per player in `world_inspect_v1` (`format = 1`). Unknown or future-format saved compounds are preserved untouched rather than overwritten.

## What It Shows

- **Crops (`Wheat`, `Carrots`, `Potatoes`, `Beetroot`, `Nether Wart`, `Cocoa`, `Sweet Berry Bush`):** `Mature ✓` or exact growth percentage and age (`age/max`).
- **Beehives & Bee Nests:** occupant count (`Bees x/3`), honey level (`Honey x/5`), and `Sedated` status.
- **Furnaces / Blast Furnaces / Smokers:** `Lit` / `Idle` plus input/fuel/output item summary (only when unlocked).
- **Brewing Stands:** bottle count (`x/3 bottles`), reagent, and fuel summary (only when unlocked).
- **Note Blocks:** exact musical pitch (`F#3`–`F#5`), instrument name, and `Powered` state.
- **Composters, Respawn Anchors, Layered Cauldrons, Chiseled Bookshelves:** exact fill, charge, or book counts.
- **Redstone Wire, Repeaters & Comparators:** exact signal power (`0–15`), repeater delay/lock state, and comparator mode (`Compare` / `Subtract`).
- **Chests, Double Chests, Barrels, Shulker Boxes, Hoppers, Dispensers & Droppers:** slot usage (`used/total`) and top 3 item stacks.
- **Horses, Donkeys, Mules & Camels:** HP, exact movement speed in **blocks/sec**, jump height in **blocks**, and `Tamed` status.
- **Tamed Pets:** HP, `Tamed (yours)` / `Tamed` / `Wild`, and `Sitting` status (never leaks raw owner UUIDs).
- **Villagers:** profession, level, and HP.
- **Other living mobs:** HP and armor (if > 0).

## Safety & Anti-Leak Guarantees

- **Strictly read-only:** Never modifies blocks, inventories, entities, or world state.
- **Zero loot-table generation:** Checks `getLootTable() != null` before reading any container slot (including both halves of a double chest) and reports `Unopened loot container` without unpacking loot.
- **Locks & paired chests enforced:** Checks `isLocked()` and `canOpen(player)` on furnaces, brewing stands, single containers, and **both halves** of a double chest independently; blocked chests (`ChestBlock.getContainer(..., false) == null`) report `Blocked` without exposing slots.
- **Line-of-sight & stealth safety:** Entity raycasts are clipped to the block crosshair hit distance (`<= 5.0` blocks) and skip spectators, dead entities, and invisible entities (`isInvisible()`).
- **Mode isolation:** Available only in `SURVIVAL`, `HARDCORE`, or `CREATIVE` matching the active world mode, while alive, non-spectator, non-Adventure, and not switching modes. Live HUD updates every `5` ticks only when no container/menu screen is open (`InfinityJourney.emptyScreen`), deduplicates unchanged text (refreshing every `30` ticks), and clears per-player cache on disconnect and server stop.

## Manual QA Checklist

1. Toggle `/inspect on`, aim at wheat, beehives, note blocks, repeaters, and a horse; confirm smooth action-bar updates without chat spam.
2. Disconnect and reconnect; confirm `/inspect` preference persists.
3. Aim at an unopened dungeon loot chest, locked chest, blocked chest, and half-locked double chest; confirm contents are never revealed and the loot table remains intact.
4. Aim through stone walls or at an invisible player/mob; confirm nothing behind the wall or invisible is shown.
5. Check live Bedrock / iPad action-bar readability and touch-friendly command flow.
