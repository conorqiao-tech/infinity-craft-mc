# ItemMagnet — Opt-In Item & XP Magnet

An opt-in, server-side quality-of-life magnet that gently pulls nearby loose items and experience orbs toward you when enabled. No client mod is required; Java and Bedrock (Geyser) players get the exact same behavior through vanilla commands and server-side velocity updates.

Source: [`ItemMagnet.java`](../java/src/main/java/dev/convergence/ItemMagnet.java), [`ItemEntityAccess.java`](../java/src/main/java/dev/convergence/mixin/ItemEntityAccess.java). Tests: [`ItemMagnetGameTests.java`](../java/src/gametest/java/dev/convergence/ItemMagnetGameTests.java).

> **Testing status:** automated server GameTests pass. Live Java, Bedrock/Geyser, and iPad playtests remain **pending**; treat real-client pickup feel and latency visuals as unverified until tested on live devices.

## Commands

| Command | Effect |
|---|---|
| `/magnet` | Toggles your magnet ON or OFF. |
| `/magnet on` | Turns your magnet ON. |
| `/magnet off` | Turns your magnet OFF. |
| `/magnet status` | Shows ON/OFF state, range, mode, and whether sneaking is pausing it. |
| `/magnet range <3..8>` | Sets pull radius between `3` and `8` blocks (default `6`). |
| `/magnet mode <all\|xp_only>` | Pulls both items and XP orbs (`all`, default) or only XP orbs (`xp_only`). |

## Defaults & Persistence

- **Opt-in (default OFF):** `enabled = false`, `range = 6`, `mode = "all"`.
- Saved per player in `GameModes.state(player)` under `item_magnet_v1` (`format = 1`) via `PlayerPersistence.save(player)`.
- Strict type and format validation preserves unknown/future-format compounds (`format != 1`) or malformed field types untouched instead of overwriting them, and fails closed (magnet stays disabled) until reviewed.

## Safety & Anti-Grief Rules

- **Tick cadence:** runs on `ServerTickEvents.END_SERVER_TICK` every `4` ticks (`0.2s`), skipping players with magnet OFF.
- **Eligible players:** active current session (`!isRemoved()`, `!hasDisconnected()`, `connection != null`, matches `PlayerList.getPlayer(uuid)`), passes `ServerMenu.allowed(player)`, alive, non-spectator, non-Adventure (`GameType.ADVENTURE` refused), in `SURVIVAL`, `HARDCORE`, or `CREATIVE` matching `GameModes.of(level)`.
- **Auto-pause while sneaking:** holding Shift/Sneak automatically pauses pulling so you can drop items cleanly.
- **Line of sight & no chunk forcing:** verifies every chunk along the player-eye-to-entity segment is already loaded via `getChunkNow` before running `level.clip` (`ClipContext.Block.COLLIDER`, `Fluid.NONE`). Solid walls block pulling so items and XP can never be stolen through walls or locked rooms.
- **World bounds & permissions:** requires entity positions inside world bounds, world border, loaded chunk, and `level.mayInteract(player, pos)`.
- **Pickup ownership & delays:** skips `ItemEntity` with active pickup delay (`hasPickUpDelay()`), infinite pickup delay (`32767`), or a `target` UUID belonging to a different player.
- **Protected items & oversized stacks:** skips `ServerMenu` navigator compasses, Creative gear pickers, `convergence:*` custom items, empty stacks, and oversized stacks (`count > maxStackSize`).
- **Inventory room check:** only pulls `ItemEntity` when main inventory slots `0..35` contain an empty slot or a matching partial stack (`isSameItemSameComponents` with `count < maxStackSize`). Never modifies your inventory directly; vanilla pickup handles collection. `ExperienceOrb` pulls even when your inventory is full or in `xp_only` mode.
- **Vanilla XP orb drift:** `ItemMagnet` never pulls XP orbs while disabled, sneaking, or blocked by a wall, but it does **not** suppress vanilla Minecraft's own `ExperienceOrb.followNearbyPlayer()` drift within 8 blocks.
- **Bounded velocity:** pulls gently toward waist/chest center with speed strictly clamped to `<= 0.45` blocks/tick (`MAX_PULL_SPEED`), capped at `24` entities per player per pull tick.
- **Text sanitization:** strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, and Unicode `Character.FORMAT` code points (bidi/zero-width), capping action-bar overlays to `<= 120` Unicode code points.

## Verification

Five `@GameTest` scenarios in `ItemMagnetGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`):

1. Unobstructed `ItemEntity` and `ExperienceOrb` pulled toward player via real `END_SERVER_TICK` with velocity strictly `<= 0.45` blocks/tick.
2. Sneaking pauses pulling; solid stone wall blocks LOS pulling; items targeted to a different player are skipped while an untargeted control item pulls.
3. Pickup-delay and infinite-pickup-delay (`32767`) items are ignored; full inventory skips `ItemEntity` while still pulling `ExperienceOrb`; partial stack room accepted and oversized stack (`> maxStackSize`) rejected.
4. `xp_only` mode skips items while pulling XP orbs; `/magnet range <3..8>` bounds and mode validation; persistence across real disconnect/save/reconnect; strict `format = 99` and bad-type NBT preservation.
5. Default-OFF behavior; Adventure, mismatched/invalid mode, `ServerMenu.allowed`, stale-player, navigator, and `convergence:*` refusals; sanitizer (`§.`, bidi/FORMAT, ISO control) and `120` code-point cap including supplementary surrogate pairs.

Pending: live Java, Bedrock/Geyser, and iPad playtests.
