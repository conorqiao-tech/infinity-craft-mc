# TrailShrine — Vanilla+ Trail Shrine Generator & Discovery Rewards

A 100% server-side Vanilla+ compact **`3×4×3` Trail Shrine** structure generator and discovery reward system built strictly from ordinary vanilla blocks (no display entities, no custom player heads, no block entities, and zero new mixins). Java and Bedrock (Geyser) players get the exact same behavior through vanilla blocks, right-click claiming, and plain-text `/shrine` commands.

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
| `/shrine`, `/shrine status` | Player | Shows `ON`/`OFF` click-claim state (or `Locked (newer save)` if saved state is unreadable), active mode, and claimed count (`/ 64`). |
| `/shrine on` / `/shrine off` | Player | Idempotently enables or disables right-click shrine claiming (skips redundant saves when unchanged). |
| `/shrine claim`, `/shrine discover` | Player | Bedrock/touch-friendly command equivalent to right-clicking a registered shrine within `5` blocks. There is **no** passive proximity claiming. |
| `/shrine list` | Player | Lists claimed shrine IDs for your current game mode. |
| `/shrine blueprint` | Player | Displays the exact `3×4×3` layout and vanilla block bill. |
| `/shrine help` | Player | Plain-text usage summary. |
| `/shrine place [label]` | OP2+ direct player | Generates a `3×4×3` shrine in natural terrain with rollback safety and registers a persistent saved shrine ID. |
| `/shrine remove <id>` | OP2+ direct player | Unregisters a saved shrine ID without erasing player claim history. |

## Persistence & Mode Isolation

- **World shrine registry:** stored in overworld `SavedData` (`convergence:trail_shrines`, `format = 1`, capped at `512` shrines), assigning monotonic saved shrine IDs (`shrine-1`, `shrine-2`, ...).
- **Per-player state:** stored in `GameModes.state(player)` under `trail_shrine_v1`:
  - `format = 1` (`IntTag`)
  - `interact_claim` (strict `ByteTag` `0` or `1`)
  - Mode-keyed `modes.{SURVIVAL,HARDCORE,CREATIVE}` buckets containing a `claimed` ID list (capped at `64`) and `last_claim_tick` (`LongTag` using overworld `getGameTime()`).
- **Fail-closed validation:** unknown/future formats or malformed field types fail closed (reported as `Locked (newer save)` in status) and remain **byte-for-byte untouched** instead of being overwritten.

## Anti-Exploit, Spatial & Crossplay Safety

- **OP2+ direct-player placement & removal:** `/shrine place` and `/shrine remove` reuse `DeepslateIllagerBase`'s OP2+ direct-player check (`PermissionLevel.GAMEMASTERS` plus non-delegated source).
- **Explicit dimension-key matching:** validates the exact level dimension key per mode (`Level.OVERWORLD` for `SURVIVAL`, `convergence:hardcore` for `HARDCORE`, `convergence:creative` for `CREATIVE`) and explicitly rejects Nether, End, Hub, Minigames, Adventure, and any unrecognized dimensions.
- **Natural-terrain allowlist & rollback:** placement uses a narrow natural-terrain allowlist that explicitly refuses containers/block entities, unbreakable blocks (bedrock, portals, barriers, command blocks), ores, liquids, and non-natural blocks, with full snapshot rollback on any write or verification failure. *Honest limitation:* a block-ID terrain allowlist cannot distinguish player-placed natural stone or dirt from naturally generated terrain, so inspect the site before placing.
- **Zero synchronous chunk loads & spatial preflight:** verifies every footprint chunk **plus a 4-block neighbor halo** is already loaded via `getChunkNow`, and runs a separate entity-storage preflight (`areEntitiesLoaded`) before footprint checks and block placement. Also checks world bounds, world border, `level.mayInteract` and `player.mayInteract`, and entity collision clearance.
- **One claim per shrine per mode:** claiming is strictly limited to `1` claim per `(player, saved shrine ID, mode)`. Breaking or rebuilding a shrine cannot refarm rewards. Claims enforce a `40`-tick (`2s`) overworld-time cooldown (`getGameTime()`).
- **Simulated-copy reward transaction & zero item loss:**
  - `SURVIVAL` / `HARDCORE`: `2 Bread + 1 Emerald + 25 XP`.
  - `CREATIVE`: records discovery without modifying inventory.
  - Simulates reward insertion on copied main-inventory slots `0..35` (`BountyBoard` pattern), rejecting zero/partial capacity as well as oversized or protected items before touching live inventory, XP, or NBT. Preserves inventory, cursor, equipment, offhand, and drops identically whether `ItemMagnet` is `ON` or `OFF`, leaves the reward completely unclaimed on refusal, and never calls `Inventory.add()`.
- **Geyser dual-hand `UseBlockCallback` safety:** processes `MAIN_HAND` interactions only; `OFF_HAND` events and unrelated blocks return `InteractionResult.PASS`, and spectators remain completely silent.
- **Crossplay-safe text & feedback:** strips `§.` formatting pairs, stray `§`, ISO control characters, Unicode `FORMAT` characters, and Bedrock Private Use Area controller icons (`U+E000–U+F8FF`). Uses plain text separated by `·` with explicit `ON`/`OFF` states, caps action-bar overlays to `<= 120` Unicode code points without splitting surrogate pairs, rate-limits refusal messages to `1/s`, and sends spectators **no** messages.

## Verification

Automated server-side verification lives in [`TrailShrineGameTests.java`](../java/src/gametest/java/dev/convergence/TrailShrineGameTests.java) (registered in both `fabric-gametest` and `infinity-exclusive-gametests` in `java/src/gametest/resources/fabric.mod.json`).

**Automated server GameTests pass. Live Java, Bedrock/Geyser, and iPad client playtests remain pending.**
