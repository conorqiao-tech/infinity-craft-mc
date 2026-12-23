# Bounty Board — Personal Slayer, Miner, and Harvester Contracts

A server-side personal quest board for **Survival** and **Hardcore** worlds. Players earn **Emeralds** and **Experience Points** by completing rotating Slayer, Miner, and Harvester contracts, managed through a guarded 27-slot vanilla chest menu or simple slash commands. No client mod is required for Java, and Bedrock players joining through Geyser use the same chest screen and commands.

- Source: [`BountyBoard.java`](../java/src/main/java/dev/convergence/BountyBoard.java)
- Tests: [`BountyBoardGameTests.java`](../java/src/gametest/java/dev/convergence/BountyBoardGameTests.java)

> **Testing status:** automated native GameTests pass on the server. Live Java, Bedrock/Geyser, and iPad touch-client playtests have **not** been run yet; treat Bedrock/iPad chest-screen touch ergonomics and particle/sound feel as **unverified** until checked on real devices.

## Commands

| Command | Behavior |
|---|---|
| `/bounty` | Opens the guarded 27-slot **Bounty Board** chest screen (requires no other open screen and an empty cursor). |
| `/bounty status` | Prints all 3 active contracts with progress, rewards, completed count, and reroll cooldown in chat + action bar. |
| `/bounty claim` | Bedrock/iPad-friendly fallback that claims all completed contracts whose Emerald rewards fit cleanly into your inventory (skipping a contract with `NO_ROOM` so smaller completed rewards can still be claimed). |
| `/bounty reroll` | Resets current uncompleted contract progress and rolls fresh non-duplicate contracts while preserving completed, unclaimed contracts (refused without consuming cooldown when all 3 are complete; 5-minute / `6000`-tick cooldown per mode). |

## Mode & Eligibility Rules

Bounty Board is strictly scoped to **Survival** and **Hardcore**:

- You must be an active, alive, non-spectator player in **Survival** or **Hardcore**, standing in that mode's own world, with `GameType.SURVIVAL` (not `CREATIVE`, `ADVENTURE`, or `SPECTATOR`), and not switching modes (`ServerMenu.allowed`).
- **Creative**, **Hub**, **Minigames**, **Adventure**, spectators, dead players, and stale sessions are refused without mutating any data.
- **Strict mode isolation:** Survival and Hardcore boards — including active contracts, partial progress, total `completed` count, and reroll cooldown — are stored separately under `bounty_board_v1.survival` and `bounty_board_v1.hardcore`.

## Contract Pools & Anti-Exploit Rules

Each mode board always maintains **3 active contracts** (one per category). Deterministic seeded selection avoids immediately rolling the same contract twice in a row on claim or reroll.

### 1. Slayer (`ServerLivingEntityEvents.AFTER_DEATH`)

| Target | Goal | Reward |
|---|---|---|
| Zombies | 6 | 4 Emeralds + 40 XP |
| Skeletons | 6 | 5 Emeralds + 45 XP |
| Spiders | 6 | 4 Emeralds + 40 XP |
| Creepers | 5 | 5 Emeralds + 50 XP |
| Endermen | 4 | 6 Emeralds + 60 XP |

- Counts only when the killer (`source.getEntity()`) is an eligible active `ServerPlayer` in the same dimension as the mob.
- Player victims, mobs tagged `convergence_friend`, AI companions tagged `infinity_agent`, non-player kills, Creative/Adventure kills, and wrong-mode kills never count.

### 2. Miner (`PlayerBlockBreakEvents.AFTER`)

| Ore Family (Stone or Deepslate) | Goal | Reward |
|---|---|---|
| Coal Ore | 12 | 3 Emeralds + 35 XP |
| Iron Ore | 10 | 4 Emeralds + 45 XP |
| Copper Ore | 12 | 3 Emeralds + 35 XP |
| Gold Ore | 8 | 5 Emeralds + 50 XP |
| Redstone Ore | 8 | 4 Emeralds + 45 XP |
| Lapis Ore | 6 | 5 Emeralds + 55 XP |

- Requires a loaded chunk, world-border and `mayInteract` permission, `GameRules.BLOCK_DROPS = true`, and a main-hand tool where `isCorrectToolForDrops(state)` is true (wrong pickaxe tiers and bare hands do not count).
- **Anti-exploit (Silk Touch blocked):** any tool carrying `Enchantments.SILK_TOUCH` (checked via both `EnchantmentHelper` and `DataComponents.ENCHANTMENTS`) is rejected to prevent place-and-break ore loops.

### 3. Harvester (`PlayerBlockBreakEvents.AFTER`)

| Mature Crop | Goal | Reward |
|---|---|---|
| Mature Wheat | 12 | 3 Emeralds + 35 XP |
| Mature Carrots | 10 | 4 Emeralds + 40 XP |
| Mature Potatoes | 14 | 5 Emeralds + 50 XP |

- **Anti-exploit (full maturity required):** `CropBlock.isMaxAge(state)` is strictly required, preventing instant plant-and-break farming.
- Requires `GameRules.BLOCK_DROPS = true`, loaded chunk, world border, and `mayInteract`.

## Atomic Claiming & Inventory Safety

Before mutating any contract state, the server simulates inserting the exact Emerald stack into a copy of your 36 main inventory slots (`0..35`):

- **Oversized emerald stacks** (`count > maxStackSize` or `< 1`) block the claim until split.
- **Full or insufficient space** refuses the claim cleanly (`NO_ROOM`); Emeralds never overflow onto the ground and your completed contract stays intact.
- **Custom items protected:** reward Emeralds only merge into matching plain Emerald stacks (`ItemStack.isSameItemSameComponents`), never touching named/custom Emeralds, `convergence:*` items, or `ServerMenu` navigator compasses.
- **Commit order (single coherent save):** once space is verified, the server stages the replacement contract and incremented `completed` count in player state, inserts the exact Emerald stack, awards XP (`giveExperiencePoints`), and flushes a **single** `PlayerPersistence.save(player)` snapshot so contract state, emeralds, and XP are persisted together, then plays `UI_TOAST_CHALLENGE_COMPLETE`, spawns `HAPPY_VILLAGER` particles, and sends a sanitized action-bar summary (`<= 120` Unicode code points).

## Guarded 27-Slot Chest Menu

Opening `/bounty` shows a 3-row (`27`-slot) vanilla chest menu:

- **Slot 4 (Book):** Guide and active mode summary.
- **Slots 11 / 13 / 15 (Iron Sword / Iron Pickaxe / Golden Hoe):** Slayer, Miner, and Harvester contract cards with progress (`x/target`) and rewards; completed contracts glow and can be clicked to claim.
- **Slot 20 (Clock):** Reroll Contracts button showing ready state or remaining cooldown.
- **Slot 22 (Emerald):** Total Completed Bounties summary for the current mode.
- **Slot 24 (Barrier):** Close button.

**Screen security:** accepts clicks only from the exact opening player on the same connection, in the same world and mode, with an empty cursor and `PICKUP`/`QUICK_MOVE` buttons `0..1` only. Foreign clicks, `SWAP`/`CLONE`/`THROW`/`PICKUP_ALL`/`QUICK_CRAFT`, outside clicks, cursor clicks, icon theft, replaced connections, and mode/world changes are blocked and resynced (closing the screen when invalid).

## Persistence & Forward Compatibility

- Saved in `GameModes.state(player)` under key `bounty_board_v1` with integer `format = 1`.
- Partial progress, completed counts, and reroll timestamps are flushed immediately via `PlayerPersistence.save(player)` so restarts and reconnects retain exact progress.
- **Future-format and strict schema safety:** if a player save contains `bounty_board_v1` with an unknown or newer `format` version, negative counters, unknown contract IDs, or missing/mismatched `format = 1` contract fields (`target`, `emeralds`, `xp`, `progress`), `BountyBoard` fails closed and preserves the compound untouched rather than overwriting it.

## Verification

`BountyBoardGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) verifies:

1. Real `AFTER_DEATH` and `PlayerBlockBreakEvents.AFTER` progression for Slayer, Miner (stone + deepslate), and Harvester; exact Emerald + XP claiming via both the Chest Menu and `/bounty claim`; non-duplicate contract rolling; disk persistence; and action-bar sanitization (`<= 120` code points).
2. Anti-exploit battery: Silk Touch ore refusal, wrong pickaxe tier refusal, `BLOCK_DROPS=false` refusal, immature Wheat/Carrots/Potatoes refusal, and `convergence_friend`/`infinity_agent`/non-player/Creative/Adventure/wrong-mode Slayer refusals.
3. Full-inventory, partial-space, custom-named emerald, and oversized (`65`) emerald stack claim refusals preserving the completed contract untouched with zero drops and zero duplication, plus exact-fit merge preserving `ServerMenu.navigator` and `convergence:*` items.
4. `6000`-tick reroll cooldown (exact `5999` vs `6000` boundary), non-duplicate rerolling, progress reset, and Chest Menu guards (foreign click, swap/clone/throw/drag/double-click/cursor/outside clicks, icon non-stealability, replaced connection, mode-change close, close button).
5. Survival/Hardcore mode isolation (real Hardcore realm entry and independent cooldowns/counters), partial-progress disk reload persistence, unknown future `format` NBT preservation, and Creative/Adventure/Spectator/wrong-mode/transition/stale-player refusals.
