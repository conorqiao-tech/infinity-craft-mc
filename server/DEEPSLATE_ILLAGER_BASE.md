# Deepslate Illager Base

The **Deepslate Illager Base** is an explorable **`19×14×19` fortified Deepslate Illager Keep** placed on demand by operators. It uses only vanilla blocks, workstations, banners, loot items, and mobs. (Note: server-side automated tests verify Java Snapshot 5 behavior and NBT validation; physical Bedrock/iPad client rendering has not yet been playtested.)

## Commands

| Command | Effect |
| --- | --- |
| `/illagerbase place` | Places the `19×14×19` fortified keep starting `3` blocks ahead of you (ground floor flush with your feet Y), populates all `3` loot containers, and spawns the `5` persistent garrison Illagers (unless the world is on `PEACEFUL`). |
| `/illagerbase place empty` | Places the exact same `19×14×19` keep and populates all `3` loot containers, with `0` mobs spawned. |

The keep is **always placed in a fixed orientation** (not rotated to match player yaw): its grand entrance gatehouse faces south (`+Z`). Facing north when running the command places the keep directly ahead with the gatehouse facing you; facing south, east, or west places its rear or side wall toward you.

## Permissions & Safety Rules

- **Direct OP2+ player only (`PermissionLevel.GAMEMASTERS`):** checked on both the command source and the executing player, `source.getEntity() == player` is required, and the underlying `CommandSource` must equal `player.commandSource()` (checked via `AgentConsoleSourceAccess`), so console-only, forged, downgraded, and real delegated `execute as <OP2>` sources are all refused. The player must also be an active session in the server player list.
- **Allowed modes:** only `SURVIVAL`, `HARDCORE`, or `CREATIVE`, and the player's active Infinity mode must match the current world mode (`GameModes.current(player) == GameModes.of(level)`).
- **Refused modes & states:** `HUB`, `MINIGAMES`, and `ADVENTURE` (including `GameType.ADVENTURE`), mode mismatches, plus dead or Spectator players.
- **Atomic pre-placement validation** checks the entire `19×14×19` footprint before modifying any block or spawning any entity:
  - Y range `[originY .. originY + 13]` must stay inside the world's build height (`[minY .. maxY]`).
  - The full footprint `AABB` (including fractional edges) must lie inside the world border.
  - Every chunk intersecting the footprint **plus a 4-block neighbor halo** must already be materialized (`getChunkNow(cx, cz) != null`, covering container `setChanged()` → conductor → comparator → double-chest/wire reads; banners use `blockEntityChanged()` + `sendBlockUpdated()` and emit no comparator signal), and every chunk intersecting the exact `EntitySectionStorage` horizontal query margin (`SectionPos.posToSectionCoord(box.min - 2.0 .. box.max + 2.0)`) must report `areEntitiesLoaded(...) == true`. Chunks are not force-loaded during validation.
  - **No entity of any kind** (players, pets, villagers, armor stands, helpers, items, vehicles, or existing Illagers) may overlap the footprint.
  - **No block entity** (chests, barrels, command blocks, signs, banners, etc.) may exist in the footprint.
  - **No unbreakable block** (`destroySpeed < 0`, e.g., bedrock, barrier, command/structure/jigsaw blocks, end portal frames/portals/gateways, light blocks) may exist in the footprint.
  - **Narrow natural-terrain allowlist:** every existing block must be air, source/flowing water, snow layers (1–8), natural stone/deepslate/dirt/sand/gravel/clay/ores, non-persistent leaves (`PERSISTENT=false`), flowers, moss, vines, or replaceable surface plants. `BLUE_ICE`, `PACKED_ICE`, `ICE`, `SNOW_BLOCK`, persistent leaves (`PERSISTENT=true`), `REINFORCED_DEEPSLATE` (hardness 55 — caught by the allowlist, not negative hardness), player builds, and server infrastructure are refused rather than overwritten. Note: a block-ID allowlist cannot distinguish player-built stone/deepslate/sandstone structures or ore displays from naturally generated terrain, so inspect the site before placing.
- **Bounded writes & best-effort snapshot rollback:** Registry dependencies (all enchantments and ominous banner template) are resolved before any mutation, and original `BlockState`s across the footprint are snapshotted beforehand. Writes use bounded flags (`UPDATE_CLIENTS | UPDATE_KNOWN_SHAPE | UPDATE_SUPPRESS_DROPS | UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS`) followed by an in-footprint `Block.updateFromNeighbourShapes` pass for iron bars, fences, walls, and stairs (checking post-write state on every write). Every spawned Illager is tracked immediately upon instantiation. On failure, best-effort rollback isolates each entity discard and block restore, attaching distinct secondary errors via `addSuppressed` so cleanup continues and reports any failed restore steps.

Note: Existing natural terrain inside the `19×14×19` footprint is replaced when all safety checks pass.

## Architecture (`19×14×19`)

Built strictly from vanilla blocks (`POLISHED_DEEPSLATE`, `DEEPSLATE_BRICKS`, `CRACKED_DEEPSLATE_BRICKS`, `COBBLED_DEEPSLATE`, `CHISELED_DEEPSLATE`, `DEEPSLATE_TILES`, `DEEPSLATE_TILE_STAIRS`, `DEEPSLATE_TILE_SLAB`, `DEEPSLATE_BRICK_WALL`, `DARK_OAK_PLANKS`, `DARK_OAK_LOG`, `DARK_OAK_SLAB`, `DARK_OAK_FENCE`, `DARK_OAK_DOOR`, `IRON_BARS`, `IRON_CHAIN`, `SOUL_LANTERN`, `LANTERN`, `LADDER`, and carpets), with deterministic weathering and `9` ominous banners (`8` wall banners across the gatehouse, keep entrance, war room, and vault, plus `1` standing banner in the courtyard):

- **Foundation & Curtain Walls (`dy = 0..5`):** Cobbled deepslate base with polished border, tiled approach paths, chiseled medallions, battlement walkways, and a crenellated south gatehouse with iron-bar portcullis teeth and flanking lanterns.
- **Four Corner Watchtowers (`5×5` each):** Corner bastions (`NW`, `NE`, `SW`, `SE`) with chiseled corner bases, polished pilasters, iron-bar arrow slits, interior dark-oak floors, ladders mounted on solid corner masonry up to crenellated roof decks, and corner lanterns.
- **Courtyard & Covered Armory:** West courtyard stairs climb up through open headroom (`dy = 4..5`) to the curtain walkway. East courtyard features a timber-framed covered Armory with a solid deepslate-tile ceiling over `dx = 14..16` (supporting the hanging lantern), `SMITHING_TABLE`, `FLETCHING_TABLE`, floor-mounted `GRINDSTONE`, and the **Armory Chest**.
- **Central Keep — Ground Level (`dy = 1..3`):**
  - West bay: **Iron-Bars Brig Cell** with a `DARK_OAK_DOOR`, dungeon chains, and hanging `SOUL_LANTERN`.
  - East bay: **Sub-Cellar Alchemy Store** with `BREWING_STAND`, `CAULDRON`, hanging `SOUL_LANTERN`, and the **Sub-Cellar Barrel**.
  - East wall staircase ascends to the War Room.
- **Central Keep — Dark Oak War Room (`dy = 5..8`):** Dark oak floor and timber columns, stairwell railing, tactical slab war table with carpets, `CARTOGRAPHY_TABLE`, `LECTERN`, iron-chain `SOUL_LANTERN` chandelier, arrow-slit windows, ominous banners, and a west wall staircase ascending to the Upper Vault.
- **Central Keep — Upper Commander's Vault (`dy = 9..13`):** Vaulted chamber under a rain-tight pitched deepslate-tile roof with hanging `SOUL_LANTERN` chandelier, solid polished-deepslate corner piers supporting the 4 roof corner soul lanterns, chiseled niche framing the **Commander's Vault Chest**, and a bare polished-deepslate Evoker spawn tile (clear of carpet collision).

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

Unless `empty` is passed or the world difficulty is `PEACEFUL`, placement spawns `5` persistent vanilla Illagers (`setPersistenceRequired()`, `setCanJoinRaid(false)` so guards remain independent of nearby village raids, initialized via `finalizeSpawn(..., EntitySpawnReason.STRUCTURE, null)`):

- **2 Pillagers** on the south watchtowers: `SW` (`(2, 10, 16)` local) and `SE` (`(16, 10, 16)` local).
- **2 Vindicators** in the courtyard: west (`(6, 1, 12)` local) and east (`(11, 1, 12)` local).
- **1 Evoker** in the Upper Commander's Vault (`(9, 9, 4)` local, on bare polished deepslate).

## Bedrock `.mcstructure` Citadel (`33×27×33`)

In addition to the live server's `/illagerbase place` `19×14×19` keep, this repository includes a larger standalone **Bedrock Edition `.mcstructure` Deepslate Illager Citadel** and its deterministic pure-Python generator/validator:

- **Structure file:** `bedrock/structures/deepslate_illager_base.mcstructure` (`267,969` bytes, SHA-256 `4f993531c9f1f1263667034dd37f4c723ad4d5596d74e9ad0e1619226a8bc9c9`)
- **Generator & round-trip validator:** `tools/build_deepslate_illager_citadel.py`

### Citadel Highlights

- **Dimensions & palette:** `33×27×33` (`29,403` blocks total; `8,460` non-air blocks; `6,568` deepslate blocks = `77.6%` of non-air; `104` palette entries).
- **Major areas:**
  - **Underground Secret Treasure Vault** (`y = 0..4`) accessed through a hidden trapdoor directly behind the Great Hall **Warlord Throne**, holding 3 chests + 2 barrels (`vault_sovereign`, `vault_aegis`, `vault_reliquary`, `vault_demolition`, `vault_hoard`).
  - **Curtain Wall, Gatehouse & Four Corner Watchtowers** framing a fortified courtyard.
  - **Courtyard Prisoner Cage** (hanging chain, soul lantern, `minecraft:web`, `prisoner_stash` barrel) and **Archery Range & Field Forge** (bottom-slab canopy `top_slot=0` flush with the hanging lantern, `forge_supply` chest).
  - **Great Hall, War Room & Evoker Library** (`y = 11..15`, using Bedrock-valid `minecraft:web` and bottom-half `top_slot=0` overhang slabs for hanging lanterns on the portico awning and gatehouse front) topped by a **Belfry Spire** (`y = 16..26`) with hanging raid alarm bell and `belfry_captain` stash chest.
- **Containers, spawners & banners:** `11` chests + `6` barrels = `17` loot containers (`164` loot stacks, with `saddle` and `flint_and_steel` split into stack-size-`1` slots), `2` mob spawners (`minecraft:pillager` at `(21, 7, 14)` and `minecraft:vindicator` at `(11, 13, 8)`), and `19` ominous banners.

### Rebuilding & Validating

```bash
python3 -O tools/build_deepslate_illager_citadel.py --output /tmp/check_citadel.mcstructure
shasum -a 256 /tmp/check_citadel.mcstructure bedrock/structures/deepslate_illager_base.mcstructure
rm -f /tmp/check_citadel.mcstructure
```

The default output (when `--output` is omitted) is `bedrock/structures/deepslate_illager_base.mcstructure`. The built-in validator uses explicit runtime errors (never bare `assert`s, so `python3 -O` enforces every check) and runs **before** writing the output file. It checks dimensions, palette integrity (including `top_slot_bit` in `{0, 1}` on every slab), Bedrock-valid `minecraft:web` (rejecting `minecraft:cobweb`), non-empty loot containers, max-stack-`1` and max-stack-`16` item limits, deepslate share (`>= 50%`), container count (`>= 17`), exact spawner pair (`1` pillager + `1` vindicator), exact ominous banner count (`19`), and strict whitelist support rules for lanterns (hanging from full solid blocks, vertical chains, or bottom slabs `top_slot=0`; standing on full solid blocks, walls, or top slabs `top_slot=1`), wall banners, ladders, standing banners, bells, and campfires before printing `=== VALIDATION PASSED ===`. (Import into a physical Bedrock/iPad client has not yet been tested.)
