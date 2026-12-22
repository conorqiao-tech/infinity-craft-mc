# Vein Miner — Sneak-Mining for Natural Ore Veins

A server-side companion to [Sneak-Timber](VANILLA_PLUS_CRAFT.md#sneak-timber-natural-trees-vanilla-axes-only) and Infinity Ore Survey (`InfinityOreSurvey.java`). It runs entirely on the server using vanilla blocks, tools, sounds, particles, and commands, so Java players need no client mod and Bedrock players joining through Geyser experience the exact same behavior.

Source: [`VeinMiner.java`](../java/src/main/java/dev/convergence/VeinMiner.java). Tests: [`VeinMinerGameTests.java`](../java/src/gametest/java/dev/convergence/VeinMinerGameTests.java).

> **Testing status:** automated server GameTests pass. Live Java, Bedrock/Geyser, and touch-device playtests have **not** been run yet.

## How to Use

Sneak while breaking an eligible natural ore with an ordinary **vanilla pickaxe** (wood, stone, copper, iron, gold, diamond, or netherite) to mine connected blocks in the same vein. Vein Miner is **ON by default**.

- `/vein` toggles Vein Miner on or off.
- `/vein on` enables Vein Miner.
- `/vein off` disables Vein Miner.
- `/vein status` reports your current setting and limits.

Your preference is saved on your character under `vein_miner_v1` (`format = 1`) and persists across reconnects, mode switches, and restarts.

## Eligible Ore Families

Search uses **26-neighbor connectivity** (orthogonal and diagonal steps, matching how vanilla ore veins generate) inside the **same ore family**, up to **Chebyshev radius 6** and **24 extra blocks** (**25 total** including the block you broke).

| Family | Included Blocks |
|---|---|
| Coal | `coal_ore`, `deepslate_coal_ore` |
| Iron | `iron_ore`, `deepslate_iron_ore` |
| Copper | `copper_ore`, `deepslate_copper_ore` |
| Gold | `gold_ore`, `deepslate_gold_ore` |
| Redstone | `redstone_ore`, `deepslate_redstone_ore` (both lit and unlit states) |
| Lapis | `lapis_ore`, `deepslate_lapis_ore` |
| Diamond | `diamond_ore`, `deepslate_diamond_ore` |
| Emerald | `emerald_ore`, `deepslate_emerald_ore` |
| Nether Quartz | `nether_quartz_ore` |
| Nether Gold | `nether_gold_ore` |

**Explicitly excluded:** **Ancient Debris** (`ancient_debris`) and all non-ore blocks never trigger Vein Miner.

## Safety & Vanilla Integrity

- **Pickaxe requirements:** only ordinary `minecraft:` pickaxes (`ItemTags.PICKAXES`) with normal stack size (`count <= maxStackSize`), not a server item (`convergence:*`), not a menu navigator, and with **no `CUSTOM_DATA` component**.
- **Harvest tier check:** `held.isCorrectToolForDrops(state)` is checked on both the origin ore and every connected extra ore, so a wooden pickaxe cannot vein-mine iron or diamond and a stone pickaxe cannot vein-mine diamond.
- **Durability protection:** outside Creative, Vein Miner reads `DataComponents.TOOL` (`damagePerBlock()`) and reserves wear for both the pending origin break and the next extra ore. Mining stops cleanly before the pickaxe can break.
- **Loaded & permitted blocks only:** unloaded chunks are never loaded (`getChunkNow`). Every mined block must lie inside world bounds and the world border and pass `level.mayInteract(player, pos)` and `player.mayInteract(level, pos)`.
- **Vanilla break path:** every extra ore is broken through `player.gameMode.destroyBlock(pos)` under a re-entrancy guard, so Fortune, Silk Touch, Unbreaking, XP drops, `Stats.BLOCK_MINED`, hunger exhaustion, and Infinity Ore Survey all behave identically to manual mining.
- **Gamerule & mode gates:** requires an active, alive, non-spectator, non-Adventure player in `SURVIVAL`, `HARDCORE`, or `CREATIVE` matching their world's mode (`ServerMenu.allowed`), sneaking (`isShiftKeyDown()`), and `GameRules.BLOCK_DROPS = true` (or Creative mode).
- **Forward-compatible saves:** if `vein_miner_v1` contains an unknown/future `format` or invalid field types, Vein Miner fails closed (disabled) and preserves the compound untouched rather than overwriting it.
- **Commands:** `/vein`, `/vein on`, `/vein off`, and `/vein status` verify active player identity before reading/mutating saved state.
- **Feedback:** when at least one extra ore is mined, Vein Miner plays a subtle amethyst chime, spawns brief `CRIT` and `HAPPY_VILLAGER` particles at mined blocks, and sends a sanitized action-bar summary (`Vein Miner • Mined N <Ore>`, capped to 120 Unicode code points).

## Known Limitations

- Without block-placement history, player-placed ore blocks adjacent to natural veins are treated as part of the vein.
- Diagonal veins longer than 25 blocks stop after the closest 24 extra ores in BFS order; sneak-break again to clear the remainder.
- Live Java, Bedrock/Geyser, and iPad visual/audio verification of the chime, particles, and action-bar summary is still pending.
