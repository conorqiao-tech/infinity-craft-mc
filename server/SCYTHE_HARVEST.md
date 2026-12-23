# Scythe Harvest — Area Crop Harvesting with Vanilla Hoes

Server-side companion to [Community Essentials](COMMUNITY_ESSENTIALS.md) (which handles non-sneaking `1×1` right-click harvesting). Sneak and right-click (or tap) a mature crop while holding a vanilla Iron, Gold, Diamond, or Netherite hoe to harvest and replant an area in one swing. Runs entirely on the server with vanilla blocks, sounds, particles, and commands.

> **Testing status:** automated GameTests pass on the server. Live Java client, Bedrock/Geyser client, and iPad touch playtests remain **pending** and should be treated as unverified until checked on real devices.

## Controls & Range

| Hoe Tier | Area | Radius |
|---|---|---|
| **Iron Hoe**, **Golden Hoe** | `3×3` (9 tiles) | `1` |
| **Diamond Hoe**, **Netherite Hoe** | `5×5` (25 tiles) | `2` |
| Wood, Stone, Copper Hoes | Ignored (passes through) | — |

- **Trigger:** **Sneak + Right-Click** (`MAIN_HAND`) on a mature crop (`Wheat`, `Carrots`, `Potatoes`, `Beetroots`, or `Nether Wart`).
- **Same plane:** Only crops at the exact `y` level of the clicked crop are swept; the clicked center crop is processed first.
- **Excluded items:** Wooden, Stone, and Copper hoes, non-hoes, `convergence:*` items, menu compass/picker items, stacks with `count != 1`, and items carrying `DataComponents.CUSTOM_DATA` are all ignored cleanly.

## Commands & Persistence

- `/scythe` — Toggle Scythe Harvest on/off.
- `/scythe on` — Enable Scythe Harvest (default ON).
- `/scythe off` — Disable Scythe Harvest.
- `/scythe status` — Show current setting.

Preferences persist per player in `GameModes.state(player)` under `scythe_harvest_v1` (`format = 1`). Strict `IntTag` format and `ByteTag` boolean validation are enforced; unknown or future-format compounds are preserved untouched and fail closed without overwriting saved data.

## Safety & Zero-Dupe Rules

- **Eligibility:** Active current player instance (`!isRemoved()`, `!hasDisconnected()`, `connection != null`, matches `PlayerList.getPlayer(uuid)`), `ServerMenu.allowed(player)`, alive, non-spectator, non-Adventure (`GameType.ADVENTURE` refused), matching `SURVIVAL`, `HARDCORE`, or `CREATIVE` world mode, and `GameRules.BLOCK_DROPS` enabled (Creative still harvests/replants without dropping loot when `BLOCK_DROPS` is off).
- **Chunk & border guards:** Every candidate position checks `isInWorldBounds`, `getChunkNow != null` (never triggers chunk loading), world border bounds, `level.mayInteract`, and `player.mayInteract` before reading block state.
- **Zero-dupe replanting:** Drops are computed via `Block.getDrops` (so Fortune applies). Outside Creative, `1` plain unmodified seed/crop is consumed from the crop's drops first, or else from a plain, non-oversized (`count <= maxStackSize`) stack in inventory slots `0..35`. If no seed is available, the crop is skipped untouched. The block is reset to age `0` **before** popping remaining drops, awarding `Stats.BLOCK_MINED`, adding `0.005F` exhaustion, damaging the hoe, and calling `CommonsEvents.recordWheatHarvest` for wheat.
- **Durability reservation:** Outside Creative, `DataComponents.TOOL.damagePerBlock()` is inspected (reserving at least `1` for `hurtAndBreak(1)`), stopping the sweep cleanly while `damage + reserve >= maxDamage` so Scythe Harvest never breaks a hoe.
- **Creative mode:** Zero hoe wear, zero seed consumption, and no mining stats or exhaustion.
- **Offhand & Polymer suppression:** Returning `InteractionResult.SUCCESS_SERVER` registers the click with Polymer (`POLYMER_BLOCK_INTERACTION_CHECK`) and suppresses same-tick offhand follow-up clicks (such as offhand bone meal) on the harvested block position.
- **Sanitized feedback:** Action-bar overlays (`Scythe • Harvested N crops`) strip `§.` formatting pairs, stray `§`, ISO control characters, and Unicode `Character.FORMAT` code points, capped at `<= 120` code points.

## Automated Tests

`CropHarvesterHoeGameTests` (registered in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests`) verifies:

1. Iron `3×3` and Diamond `5×5` harvesting via `UseBlockCallback.EVENT.invoker()`, Fortune drops, exact zero-dupe seed conservation, `Stats.BLOCK_MINED`, and `CommonsEvents` wheat harvest tracking.
2. Durability reservation stopping before breaking (default and custom `TOOL.damagePerBlock()`), plus missing-seed skipping with zero dupe/loss.
3. Wood/Stone/Copper, `convergence:*`, `CUSTOM_DATA`, stacked hoes, non-sneak clicks, and immature crops passing through.
4. `BLOCK_DROPS=false`, same-tick offhand bone-meal suppression, Creative zero-wear/zero-seed-consume, and `mayInteract`/border/unloaded chunk guards.
5. `/scythe off` persistence across reconnect, strict future-format NBT preservation, Adventure / wrong-mode / stale-player refusals, and overlay sanitization (`<= 120` code points).

## Known Limitations

- Live Java, Bedrock/Geyser, and iPad client playtests remain pending.
- Area sweeps only inspect the exact `y` plane of the clicked crop and stop cleanly when a neighbor is unloaded or protected.
