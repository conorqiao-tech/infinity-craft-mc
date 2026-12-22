# WorldInspect — Server-Side Block & Entity Inspector

A lightweight, read-only, server-side **Jade / WTHIT**-style inspector for **Java Edition** and **Bedrock / iPad (Geyser + Floodgate)**. Players require no client mod or resource pack; everything renders over vanilla action-bar overlays and private chat messages. Source: [`WorldInspect.java`](../java/src/main/java/dev/convergence/WorldInspect.java). Tests: [`WorldInspectGameTests.java`](../java/src/gametest/java/dev/convergence/WorldInspectGameTests.java).

> **Testing status:** Automated headless Java GameTests pass on the server. Live Java client, Bedrock/Geyser client, and iPad touch layout testing have **not** yet been run for this feature.

## Commands

- `/inspect` — Toggle the live action-bar HUD **ON / OFF** (default **OFF** so the action bar stays uncluttered until opted in).
- `/inspect on` / `/inspect off` — Explicitly enable or disable the live HUD (skips saving when the setting is already in the requested state).
- `/inspect now` — Run a one-shot inspection of the aimed block or visible living entity within **5 blocks** (sends to both action bar and private chat).

Your toggle preference is persisted per player in `world_inspect_v1` (`format = 1`). Unknown or future-format saved compounds are preserved untouched rather than overwritten.

## What It Shows

- **Crops (`Wheat`, `Carrots`, `Potatoes`, `Beetroot`, `Nether Wart`, `Cocoa`, `Sweet Berry Bush`):** `Mature ✓` or growth percentage and age (`age/max`).
- **Beehives & Bee Nests:** occupant count (`Bees x/3`), honey level (`Honey x/5`), and `Sedated` status.
- **Furnaces / Blast Furnaces / Smokers:** `Lit` / `Idle` plus input/fuel/output item summary (only when unlocked; preserves base item labels under the 120-code-point cap).
- **Brewing Stands:** actual occupied bottle slots (`x/3 bottles`), reagent, and fuel summary (only when unlocked; preserves base item labels under the 120-code-point cap).
- **Note Blocks:** pitch (`F#3`–`F#5` standard two-octave note scale) for tunable instruments, instrument name, and `Powered` state. Non-tunable mob-head instruments display the instrument name only.
- **Composters, Respawn Anchors, Layered Cauldrons, Chiseled Bookshelves:** fill, charge, or book counts.
- **Redstone Wire, Repeaters & Comparators:** wire signal power (`0–15`), repeater delay in **redstone ticks** + lock state, and comparator mode (`Compare` / `Subtract`).
- **Chests, Double Chests, Barrels, Shulker Boxes, Hoppers, Dispensers & Droppers:** slot usage (`used/total`) and top 3 distinct item stacks (grouped by item identity and components, never merged solely by custom name). Custom-renamed items and signed written books append their base item name (`(Dirt)`, `(Written Book)`) so items cannot masquerade as another item; long container summaries omit trailing entries instead of slicing off the base item label.
- **Horses, Donkeys & Mules:** HP, approximate movement speed (`~Speed` in blocks/sec), approximate jump height (`~Jump` in blocks), and `Tamed` status. Llamas and Camels show HP and `Tamed` status only (no horse jump/speed estimate).
- **Tamed Pets:** HP, `Tamed (yours)` / `Tamed` / `Wild`, and `Sitting` status (never leaks raw owner UUIDs).
- **Villagers:** custom name (if set), profession (`Villager` when unemployed), level, and HP.
- **Other Players:** display name only (no HP or armor; hidden while sneaking).
- **Other Living Mobs:** HP (positive HP under `0.1` displays as `0.1`) and armor (if > 0).

## Safety & Anti-Leak Guarantees

- **Strictly read-only & chunk-boundary preflight:** Never modifies blocks, inventories, entities, or world state. Preflights every chunk along the 5-block ray (including the `1e-7` traversal boundary nudge) with `getChunkNow` before raycasting to avoid loading unloaded chunks.
- **Zero loot-table generation:** Checks `getLootTable() != null` before reading any container slot (including both halves of a double chest, barrels, and shulker boxes) and reports `Unopened loot container` without unpacking loot.
- **Locks, obstructions & traps enforced:** Checks `isLocked()` / `canOpen(player)` on furnaces, brewing stands, single containers, shulker boxes, and **both halves** of a double chest independently (locked containers stay masked until unlocked). Blocked chests and obstructed shulker boxes report `Blocked` without exposing slots. **Trapped chests** display simply as `Chest` without reading slots (vanilla already distinguishes them visually, and contents remain hidden without triggering the trap).
- **Disguised & technical blocks:** Infested blocks display as their host block (`Stone`, `Cobblestone`, etc.). Invisible technical blocks (`Barrier`, `Structure Void`, `Light`) stay hidden outside Creative.
- **Line-of-sight & stealth safety:** Lava occludes targets behind it even when looking through water (uses lava-specific ray traversal). Entity raycasts are clipped to the block/lava hit distance (`<= 5.0` blocks), require loaded chunks + world border + `mayInteract`, skip spectators, dead entities, and invisible entities (both `isInvisible()` and same-tick `MobEffects.INVISIBILITY`), and pass straight through sneaking players so they never act as a HUD stealth side-channel.
- **Text sanitization & Bedrock HUD cap:** Strips formatting codes (`§`), C0/C1 control characters, invisible formatting controls (`U+00AD`, `U+034F`, `U+061C`, `U+180E`), zero-width characters, bidirectional overrides/isolates, line/paragraph separators, and BOM from custom entity/item names, truncates by Unicode code point (never splitting emoji surrogate pairs) to `28` code points per name and `120` code points total.
- **Mode & overlay coordination:** Requires `ServerMenu.allowed(player)` (blocking stale sessions, `PENDING`, `OPERATOR_TRANSFERS`, and `TRANSITIONS`), matching `SURVIVAL`/`HARDCORE`/`CREATIVE` mode and world, alive, non-spectator, non-Adventure. Live HUD updates every `5` ticks (refreshing unchanged text every `30` ticks) only when no container/menu screen is open (`InfinityJourney.emptyScreen`) and no `BannerConcert` (`ConcertStage`) performance is active. Note: while active, the live HUD shares the vanilla action bar and may overwrite other transient overlays (such as sleep votes).

## Manual QA Checklist

1. Toggle `/inspect on`, aim at wheat, beehives, note blocks (including mob-head instruments), repeaters, and a horse; confirm smooth action-bar updates without chat spam and verify `BannerConcert` pauses the HUD.
2. Disconnect and reconnect; confirm `/inspect` preference persists.
3. Aim at an unopened dungeon loot chest/barrel, locked chest/furnace/brewing stand, blocked chest/shulker box, half-locked double chest, trapped chest, and infested stone; confirm contents/disguises are never revealed and loot tables remain intact.
4. Aim through stone walls or lava, at an unlocked chest containing Dirt renamed `"Diamond"` (verify `Diamond (Dirt)`), at another player (standing and sneaking), and at an invisible player/mob; confirm anti-leak and anti-spoof behavior.
5. Check live Bedrock / iPad action-bar readability (`<= 120` chars) and touch-friendly command flow.
