# Soul Graves — Server-Side Survival Death Graves

Native server-side equivalent to Universal Graves (`server/RECOMMENDED_MODS.md`). Soul Graves run completely on the server with vanilla **Soul Lantern** markers and per-player NBT persistence. Java players need no client mod, and Bedrock/iPad players joining through Geyser see the same markers and can reclaim graves with either a tap or `/grave claim`.

Source: [`SoulGraves.java`](../java/src/main/java/dev/convergence/SoulGraves.java). Tests: [`SoulGravesGameTests.java`](../java/src/gametest/java/dev/convergence/SoulGravesGameTests.java).

> **Testing status:** automated GameTests verify capture, claiming, persistence/rehydrate, break protection, Hardcore/`KEEP_INVENTORY` exclusion, toggle persistence, max-5 refusal, and forward-compatible NBT preservation on the server. Live Java, Bedrock/Geyser, and iPad touch-client verification has **not** yet been run.

## How It Works

### Capture on Survival Death
When a player dies in **Survival**, Soul Graves seals their eligible inventory into a personal grave entry before vanilla drops loot:

- **Mode & rule gates:** Runs only for active, non-Creative, non-Spectator, non-Adventure players whose `GameModes` mode **and** current world mode are both `SURVIVAL`, with `KEEP_INVENTORY` disabled and the player's Soul Graves toggle ON.
- **Hardcore is excluded:** Hardcore deaths remain lethal and never create a grave.
- **Totem of Undying safe:** Because Fabric's `ALLOW_DEATH` callback runs before vanilla's `checkTotemDeathProtection`, Soul Graves explicitly checks both hands for `DataComponents.DEATH_PROTECTION` (unless the damage bypasses invulnerability). A Totem save (vanilla or `convergence:totem`) never triggers grave capture.
- **What is sealed:** Main inventory (`0..35`), armor slots (`36..39`), and offhand (`40`), preserving full item components and enchantments.
- **What is excluded:**
  - Items with Curse of Vanishing (`EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP`) are left for vanilla vanishing.
  - Personal Infinity Menu compasses (`ServerMenu.isNavigator`) are left untouched.
- **Safety checks before mutation:**
  - Maximum **5 active graves** per player. If full, no grave is created and vanilla death drops run so items are never silently lost.
  - Oversized stacks (`count < 1 || count > maxStackSize`) abort grave capture cleanly and fall back to vanilla drops.
  - Item serialization via `TagValueOutput` + `ItemStack.OPTIONAL_CODEC.listOf()` checks `ProblemReporter` before clearing any inventory slot.
- **Marker placement:** Searches within a 2-block radius (clamped to `[minY + 1, maxY - 2]`, loaded chunk via `getChunkNow`, world border, `mayInteract`) for an air or dry replaceable block (never overwriting block entities, bedrock, portals, or existing Soul Lanterns) with sturdy support below. If found, places a standing `Blocks.SOUL_LANTERN` (`hanging=false`, `waterlogged=false`). If no safe spot exists, items are still sealed with `marker_placed=false` and can be claimed with `/grave claim`.
- **Private notification:** Sends a private chat message with the grave ID, dimension, exact coordinates, item/stack counts, and `/grave claim` instructions.

### Reclaiming a Grave
Claim your own grave in either of two ways while alive in Survival with no open container screen (`InfinityJourney.emptyScreen`):

- **Right-click / tap** the grave's standing Soul Lantern marker (main hand, within reach, loaded, world border, `mayInteract`).
- **`/grave claim`** within **5 blocks** in the same dimension (Bedrock/iPad fallback; works even if no marker could be placed or if the marker was destroyed by an explosion).

Claiming is single-file atomic: Soul Graves moves only as many stacks as fit into empty main slots (`0..35`), leaves any remaining stacks inside the grave record, queues completed marker removals in `pending_markers`, and writes everything in a single `PlayerPersistence.save(player)` call (never spawning overflow drops into the world). If all 36 main slots are full, the claim is refused with zero state change. Loaded Soul Lantern markers are cleared immediately after the final stack is reclaimed, and unloaded markers are cleaned on `JOIN` / `CHUNK_LOAD` without force-loading chunks.

### Marker Protection
Active grave Soul Lanterns are protected from breaking by **both non-owners and owners** via `PlayerBlockBreakEvents.BEFORE` so neither griefers nor owners can destroy graves or farm free Soul Lanterns. Ordinary player-placed Soul Lanterns outside the active marker index behave completely normally.

## Commands

| Command | Description |
|---|---|
| `/grave` | Shows Soul Graves toggle state (`ON`/`OFF`), active grave count (`N/5`), and quick help. |
| `/grave list` | Lists active Survival graves with ID, dimension, coordinates, item/stack counts, marker status, and same-dimension distance. |
| `/grave claim` | Claims the nearest own grave within 5 blocks in the current dimension. |
| `/grave on` | Enables Soul Graves for future Survival deaths (persisted, default `ON`). |
| `/grave off` | Disables Soul Graves so future deaths drop items normally (persisted). |

All commands verify exact active-player identity before reading or mutating state.

## Persistence & Known Limitations
- **Per-player NBT (`soul_graves_v1`, `format = 1`):** Stored inside `GameModes.state(player)` and saved immediately via `PlayerPersistence.save(player)`. Unknown, future-format, or malformed compounds are preserved untouched rather than overwritten.
- **Restart marker rehydration:** Because graves live in per-player NBT rather than a separate global world database, an active grave's Soul Lantern protection is rehydrated into the in-memory marker index when its owner joins (`ServerPlayConnectionEvents.JOIN`). Between a server restart and the owner's next login, that lantern position is not yet in the in-memory protection index (the owner's sealed items remain safely stored in player NBT).
- **Explosions / pistons:** Marker break protection blocks player breaks; environmental destruction (such as explosions) can remove the lantern block, but the owner's items remain safely stored in NBT and reclaimable via `/grave claim`.
- **Single-dimension command range:** `/grave claim` requires being in the same dimension within 5 blocks of the grave coordinates.
