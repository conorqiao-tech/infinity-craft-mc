# Deepslate Illager Base

The **Deepslate Illager Base** is an explorable, crossplay-safe **`19×14×19` fortified Deepslate Illager Keep** placed on demand by operators. Every block, workstation, banner, loot item, and garrison mob is 100% vanilla so Java and Bedrock/iPad clients render and interact with it identically.

## Commands

| Command | Effect |
| --- | --- |
| `/illagerbase place` | Places the `19×14×19` fortified keep starting `3` blocks ahead of you (ground floor flush with your feet Y), populates all `3` loot containers, and spawns the `5` persistent garrison Illagers (unless the world is on `PEACEFUL`). |
| `/illagerbase place empty` | Places the exact same `19×14×19` keep and populates all `3` loot containers, with `0` mobs spawned. |

The grand entrance gatehouse faces south (`+Z`). Facing north when running the command places the keep directly ahead with the gatehouse facing you.

## Permissions & Safety Rules

- **OP2+ only (`PermissionLevel.GAMEMASTERS`):** checked on both the command source and the executing player (forged or stale sources are denied).
- **Allowed modes:** only `SURVIVAL`, `HARDCORE`, or `CREATIVE`, and the player's active Infinity mode must match the current world mode (`GameModes.current(player) == GameModes.of(level)`).
- **Refused modes:** `HUB`, `MINIGAMES`, and `ADVENTURE` (including `GameType.ADVENTURE`), plus dead or Spectator players.
- **Atomic pre-placement validation** checks the entire `19×14×19` footprint before modifying any block or spawning any entity:
  - Y range `[originY .. originY + 13]` must stay inside the world's build height (`[minY .. maxY]`).
  - All four footprint corners must lie inside the world border.
  - Every chunk intersecting the footprint must already be loaded (chunks are never force-loaded).
  - No player's bounding box may overlap the footprint.
  - No `Blocks.BEDROCK` block may exist anywhere inside the footprint.

If any check fails, the command refuses cleanly with a descriptive error and leaves the world unchanged.

## Architecture (`19×14×19`)

Built strictly from vanilla blocks (`POLISHED_DEEPSLATE`, `DEEPSLATE_BRICKS`, `CRACKED_DEEPSLATE_BRICKS`, `COBBLED_DEEPSLATE`, `CHISELED_DEEPSLATE`, `DEEPSLATE_TILES`, `DEEPSLATE_TILE_STAIRS`, `DEEPSLATE_TILE_SLAB`, `DEEPSLATE_BRICK_WALL`, `DARK_OAK_PLANKS`, `DARK_OAK_LOG`, `DARK_OAK_SLAB`, `DARK_OAK_FENCE`, `DARK_OAK_DOOR`, `IRON_BARS`, `IRON_CHAIN`, `SOUL_LANTERN`, `LANTERN`, `LADDER`, and carpets), with deterministic weathering and `9` ominous banners (`8` wall banners across the gatehouse, keep entrance, war room, and vault, plus `1` standing banner in the courtyard):

- **Foundation & Curtain Walls (`dy = 0..5`):** Cobbled deepslate base with polished border, tiled approach paths, chiseled medallions, battlement walkways, and a crenellated south gatehouse with iron-bar portcullis teeth and flanking lanterns.
- **Four Corner Watchtowers (`5×5` each):** Corner bastions (`NW`, `NE`, `SW`, `SE`) with chiseled corner bases, polished pilasters, iron-bar arrow slits, interior dark-oak floors, ladders mounted on solid corner masonry up to crenellated roof decks, and corner lanterns.
- **Courtyard & Covered Armory:** West courtyard stairs climb up to the curtain walkway. East courtyard features a timber-framed covered Armory with `SMITHING_TABLE`, `FLETCHING_TABLE`, floor-mounted `GRINDSTONE`, hanging `LANTERN`, and the **Armory Chest**.
- **Central Keep — Ground Level (`dy = 1..3`):**
  - West bay: **Iron-Bars Brig Cell** with a `DARK_OAK_DOOR`, dungeon chains, and hanging `SOUL_LANTERN`.
  - East bay: **Sub-Cellar Alchemy Store** with `BREWING_STAND`, `CAULDRON`, hanging `SOUL_LANTERN`, and the **Sub-Cellar Barrel**.
  - East wall staircase ascends to the War Room.
- **Central Keep — Dark Oak War Room (`dy = 5..8`):** Dark oak floor and timber columns, stairwell railing, tactical slab war table with carpets, `CARTOGRAPHY_TABLE`, `LECTERN`, iron-chain `SOUL_LANTERN` chandelier, arrow-slit windows, ominous banners, and a west wall staircase ascending to the Upper Vault.
- **Central Keep — Upper Commander's Vault (`dy = 9..13`):** Vaulted chamber under a rain-tight pitched deepslate-tile roof with hanging `SOUL_LANTERN` chandelier, corner roof soul lanterns, chiseled niche framing the **Commander's Vault Chest**, and the Evoker's dais.

## Loot Containers

1. **Armory Chest** (`(16, 1, 11)` local, covered east courtyard armory):
   - Enchanted `CROSSBOW` (`Quick Charge II`, `Piercing II`, `Unbreaking II`)
   - `ARROW` × 48
   - Full Iron armor set (`IRON_HELMET`, `IRON_CHESTPLATE`, `IRON_LEGGINGS`, `IRON_BOOTS`)
   - `IRON_SWORD`, `IRON_AXE`
   - `EMERALD` × 12
2. **Commander's Vault** (`(9, 9, 2)` local, upper keep vault):
   - Enchanted `DIAMOND_SWORD` (`Sharpness III`, `Unbreaking III`)
   - Enchanted `DIAMOND_CHESTPLATE` (`Protection III`, `Unbreaking III`)
   - Enchanted `DIAMOND_PICKAXE` (`Efficiency III`, `Unbreaking II`)
   - Enchanted `IRON_HELMET` (`Protection II`)
   - `GOLDEN_APPLE` × 4
   - `EXPERIENCE_BOTTLE` × 16
   - `EMERALD` × 24
   - `ENCHANTED_BOOK` (`Mending I`)
3. **Sub-Cellar Barrel** (`(13, 1, 2)` local, keep ground-floor alchemy store):
   - `SOUL_SAND` × 16, `NETHER_WART` × 12, `BLAZE_POWDER` × 8, `GLOWSTONE_DUST` × 12, `REDSTONE` × 12, `GLASS_BOTTLE` × 12
   - `SPIDER_EYE` × 6, `FERMENTED_SPIDER_EYE` × 4, `GHAST_TEAR` × 2
   - `AMETHYST_SHARD` × 10, `ECHO_SHARD` × 1

## Garrison

Unless `empty` is passed or the world difficulty is `PEACEFUL`, placement spawns `5` persistent vanilla Illagers (`setPersistenceRequired()`, initialized via `finalizeSpawn(..., EntitySpawnReason.STRUCTURE, null)`):

- **2 Pillagers** on the south watchtowers: `SW` (`(2, 10, 16)` local) and `SE` (`(16, 10, 16)` local).
- **2 Vindicators** in the courtyard: west (`(6, 1, 12)` local) and east (`(11, 1, 12)` local).
- **1 Evoker** in the Upper Commander's Vault (`(9, 9, 4)` local).
