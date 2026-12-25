# TrailShrine — Vanilla+ Trail Shrine Generator & Discovery Rewards

A 100% server-side Vanilla+ compact **`3×4×3` Trail Shrine** structure generator and discovery reward system built strictly from ordinary vanilla blocks (no display entities, no custom player heads, no block entities, and zero new mixins). Designed for Java and Bedrock (Geyser) servers via ordinary vanilla blocks, right-click claiming, and plain-text `/shrine` commands.

Source: [`TrailShrine.java`](../java/src/main/java/dev/convergence/TrailShrine.java). Tests: [`TrailShrineGameTests.java`](../java/src/gametest/java/dev/convergence/TrailShrineGameTests.java).

> **Testing status:** Automated server GameTests pass. Live Java, Bedrock/Geyser, and iPad client playtests remain pending.

## Blueprint (`3×4×3`)

The Trail Shrine uses only ordinary vanilla blocks (`12` placed blocks total, no block entities):

| Block | Count | Role |
|---|---|---|
| Chiseled Stone Bricks | `4` | Base corners (`y = 0`) |
| Stone Brick Slabs (bottom) | `4` | Base side edges (`y = 0`) |
| Mossy Stone Bricks | `1` | Center anchor (`y = 0`) |
| Stone Brick Walls | `2` | Center pillar (`y = 1..2`) |
| Lantern (standing) | `1` | Top crown light (`y = 3`) |

## Commands

| Command | Access | Effect |
|---|---|---|
| `/shrine`, `/shrine status` | Player | Shows mode-scoped `ON`/`OFF` click-claim state (or `Locked (newer save)` if saved state is unreadable), active mode, claimed count (`/ 512`), nearest loaded unclaimed shrine distance & 8-way direction (zero chunk loads), and `Registry: Locked (newer save)` if the world registry is unreadable. |
| `/shrine near` | Player | Shows nearest loaded unclaimed shrine distance and cardinal direction (loaded chunks only). |
| `/shrine on` / `/shrine off` | Player | Mode-keyed toggle (`modes.<MODE>.interact_claim`) requiring an empty screen and matching mode/world. Idempotent (skips redundant saves when unchanged). |
| `/shrine claim`, `/shrine discover` | Player | Bedrock/touch-friendly command equivalent to right-clicking a registered shrine within `CLAIM_RADIUS = 5` horizontally and `3` blocks vertically. There is **no** passive proximity claiming. |
| `/shrine list [page]` | Player | Paginated list of claimed shrine IDs for your current game mode (`8` IDs per page with `(+N more)` indicator and nearest loaded unclaimed shrine hint `· Near: <label> <dist>m <dir>`; never truncates mid-ID). |
| `/shrine blueprint` | Player | Displays the exact `3×4×3` layout and vanilla block bill. |
| `/shrine help` | Player | Plain-text usage summary. |
| `/shrine place [label]` | OP2+ direct player | Generates a `3×4×3` shrine in natural terrain with rollback safety and registers a persistent saved shrine ID. |
| `/shrine remove <id>` | OP2+ direct player | Requires an empty screen and matching mode/world. Unregisters the saved shrine ID only — **physical blocks remain in the world and player claim history is preserved**. |

## Persistence & Mode Isolation

- **World shrine registry:** stored in overworld `SavedData` (`convergence:trail_shrines`, `format = 1`, capped at `512` shrines), assigning monotonic saved shrine IDs (`shrine-1`, `shrine-2`, ...). Read-only lookups use `DataStorage.get` (never initializing or overwriting unreadable registry storage via `computeIfAbsent`). Enforces a strict key allowlist: top-level `format`, `next_id`, `shrines`; per-entry `id` (with numeric shrine-ID range validation), `mode`, `dimension`, `x`, `y`, `z`, `label` with bounded X/Z (`[-29_999_980, 29_999_980]`) and packed 12-bit Y (`origin.y` in `[-2047, 2044]`). `ShrineRegistry` caches validated records and an O(1) footprint spatial index (`(mode, dimension, BlockPos) -> record`) with automatic invalidation on updates so unrelated block clicks perform O(1) lookups with zero repeated NBT parsing.
- **Per-player state:** stored in `GameModes.state(player)` under `trail_shrine_v1` with a strict key allowlist:
  - `format = 1` (`IntTag`)
  - Mode-keyed `modes.{SURVIVAL,HARDCORE,CREATIVE}` buckets containing:
    - `interact_claim` (strict `ByteTag` `0` or `1`, per mode)
    - `claimed` ID list (capped at `512`, `MAX_CLAIMED_PER_MODE = MAX_WORLD_SHRINES`, numeric shrine-ID range validated)
    - `last_claim_tick` (`LongTag` using overworld `getGameTime()`)
  - Player mode claim buckets must contain **both** `claimed` and `last_claim_tick` together; incomplete claim history fails closed.
- **Fail-closed validation:** any unknown key, unknown/future format, or malformed field type fails closed (reported as `Locked (newer save)` for player state or `Registry: Locked (newer save)` for the world registry) and remains **byte-for-byte untouched** instead of being overwritten. A wrong-type `"active"` mode tag also fails closed (`safeMode == null`) instead of silently falling back to `SURVIVAL`.
- **Clock-skew & rate-limit guards:** cooldown checks on `last_claim_tick` fail closed on clock skew (`now < lastTick`). Refusal rate limiting (`1/s`) is keyed by `(player, mode)`.

## Anti-Exploit, Spatial & Crossplay Safety

- **OP2+ direct-player placement & removal:** `/shrine place` and `/shrine remove` reuse `DeepslateIllagerBase`'s OP2+ direct-player check (`PermissionLevel.GAMEMASTERS` plus non-delegated source).
- **Explicit dimension-key matching:** validates the exact level dimension key per mode (`Level.OVERWORLD` for `SURVIVAL`, `convergence:hardcore` for `HARDCORE`, `convergence:creative` for `CREATIVE`) and explicitly rejects Nether, End, Hub, Minigames, Adventure, and any unrecognized dimensions.
- **Natural-terrain allowlist & rollback:** placement uses a fixed, audited allowlist of vanilla natural blocks (not extensible via datapack block tags; vines excluded to avoid orphaning neighbors) that explicitly refuses containers/block entities, unbreakable blocks (bedrock, portals, barriers, command blocks), ores, liquids, and non-natural blocks, with full snapshot rollback on any write or verification failure. Rollback uses `Block.UPDATE_SKIP_ON_PLACE` so restored sand/gravel does not trigger delayed falling-block ticks, verifies every restored block state against the pre-placement snapshot, and explicitly reports any failing coordinates (`TrailShrine rollback incomplete at ... · inspect blocks manually.`) instead of falsely claiming a clean rollback. *Honest limitation:* a block-ID terrain allowlist cannot distinguish player-placed natural stone or dirt from naturally generated terrain, so inspect the site before placing.
- **Zero synchronous chunk loads & spatial preflight:** verifies every footprint chunk **plus a 4-block neighbor halo** is already loaded via `getChunkNow`, and runs a separate entity-storage preflight (`areEntitiesLoaded`) before footprint checks and block placement. Requires solid non-container natural-terrain support at `dy == -1` across the full `3×3` base (refusing floating placement over air, fluids, void, or containers/block entities), and checks above-roof clearance at `dy == HEIGHT` when clearing top ground cover. Placement (`/shrine place`) enforces `level.mayInteract` and `player.mayInteract` because it modifies world blocks, whereas read-only claiming (`/shrine claim` and right-click) omits block-build `mayInteract` so non-OP players can claim shrines inside the Overworld's default 32-block spawn protection (while preserving world bounds, world border, loaded chunks, reach, and mode/dimension guards). Placement also checks all online players (`level.players()`) and already-loaded entities (`level.getAllEntities()`) against the footprint box so oversized scaled players/helpers (`scale` up to `16`) crossing chunk boundaries are rejected with zero chunk loads.
- **Connection & reach validation:** requires an active accepting connection (`connection.isAcceptingMessages()`), and enforces the identical `CLAIM_RADIUS = 5` horizontal / `3`-block vertical reach check on both right-click interactions and `/shrine claim`.
- **One claim per shrine per mode:** claiming is strictly limited to `1` claim per `(player, saved shrine ID, mode)`. Breaking or rebuilding a shrine cannot refarm rewards. Claims enforce a `40`-tick (`2s`) overworld-time cooldown (`getGameTime()`), failing closed if `now < lastTick`.
- **Simulated-copy reward transaction & zero item loss:**
  - `SURVIVAL` / `HARDCORE`: `2 Bread + 1 Emerald + 25 XP` (preflights `totalExperience + 25 <= Integer.MAX_VALUE` to prevent integer wrap).
  - `CREATIVE`: records discovery without modifying inventory.
  - When multiple shrines are in range, `/shrine claim` prefers the nearest unclaimed intact shrine.
  - Simulates reward insertion on copied main-inventory slots `0..35` (`BountyBoard` pattern), rejecting zero/partial capacity as well as protected or oversized items (checked across main inventory `0..35`, offhand, and carried cursor) before touching live inventory, XP, or NBT. Preserves inventory, cursor, equipment, offhand, and drops identically whether `ItemMagnet` is `ON` or `OFF`, leaves the reward completely unclaimed on refusal, and never calls `Inventory.add()`.
- **Geyser dual-hand `UseBlockCallback` & off-hand torch protection:** on an intact registered shrine within reach with click-claim `ON`, `MAIN_HAND` claims (even while holding a tool such as a pickaxe) and returns `InteractionResult.SUCCESS` on claim or `InteractionResult.FAIL` on refusal so held blocks cannot damage the shrine, while `OFF_HAND` returns `InteractionResult.FAIL` silently so off-hand torches or blocks cannot be placed onto the intact shrine. Damaged shrines (`!isIntact`), non-structural air cells, out-of-reach clicks, click-claim `OFF`, and spectators all return `InteractionResult.PASS` (allowing repairs and normal interaction), and spectators remain completely silent.
- **Crossplay-safe text & feedback:** strips `§.` formatting pairs, stray `§`, ISO control characters, Unicode `FORMAT` characters, and Bedrock Private Use Area controller icons (`U+E000–U+F8FF`). Uses plain text separated by `·` with explicit `ON`/`OFF` states, caps action-bar overlays to `<= 120` Unicode code points without splitting surrogate pairs, sends a compact Bedrock/iPad claim overlay (`Shrine claimed · +2 Bread · +1 Emerald · +25 XP`) with the full shrine ID and label in chat plus a gentle amethyst chime and End Rod / Happy Villager particles, rate-limits refusal messages to `1/s` per `(player, mode)`, and sends spectators **no** messages.

## Verification

Automated server-side verification lives in [`TrailShrineGameTests.java`](../java/src/gametest/java/dev/convergence/TrailShrineGameTests.java) (registered in both `fabric-gametest` and `infinity-exclusive-gametests` in `java/src/gametest/resources/fabric.mod.json`).

**Automated server GameTests pass. Live Java, Bedrock/Geyser, and iPad client playtests remain pending.**
