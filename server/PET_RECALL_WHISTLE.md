# PetRecallWhistle — Tamed Companion Recall & Friendly-Fire Toggle

A 100% server-side Vanilla+ recall whistle and friendly-fire protection toggle for your tamed wolves, cats, and parrots via `/pet` and a Bedrock touch-friendly 27-slot menu. No client mod and no mixins are required; Java and Bedrock/Geyser players receive the exact same behavior through vanilla commands and server-side checks.

Source: [`PetRecallWhistle.java`](../java/src/main/java/dev/convergence/PetRecallWhistle.java). Tests: [`PetRecallWhistleGameTests.java`](../java/src/gametest/java/dev/convergence/PetRecallWhistleGameTests.java).

> **Testing status:** automated server GameTests (`PetRecallWhistleGameTests`) verify behavior, while **live Java, Bedrock/Geyser, and iPad client playtests remain pending**; treat real-client audio/HUD feel, teleport visuals, and Bedrock touch-menu/controller UX as unverified until tested on live devices.

## Commands & Menu

Every menu action has a `/pet ...` command equivalent.

| Command | Effect |
|---|---|
| `/pet` | Opens the guarded 27-slot Pet Whistle menu (Recall, Protection ON/OFF, Sit, Stand, Breakdown/Refresh, Close). |
| `/pet menu` | Opens the guarded 27-slot Pet Whistle menu. |
| `/pet help` | Prints available `/pet` subcommands and usage rules. |
| `/pet recall` | Safely recalls eligible loaded, standing companions in your current dimension and reports a detailed breakdown (5s cooldown when at least 1 pet moves). |
| `/pet list` | Lists eligible loaded companions in the current dimension with sanitized name, species, sit/stand/leash/mount state, distance, and shoulder parrot counts. |
| `/pet sit` | Orders eligible loaded companions in the current dimension to sit. |
| `/pet stand` | Orders eligible loaded companions in the current dimension to stand. |
| `/pet protect <on\|off\|status>` | Toggles or inspects mode-scoped owner friendly-fire protection for your tamed companions (`OFF` by default). |

### Bedrock Touch-Friendly 27-Slot Menu

- Actions: **Recall**, **Protection ON/OFF**, **Sit**, **Stand**, **Breakdown/Refresh**, and **Close**.
- Accepts only `PICKUP` / `QUICK_MOVE` clicks with an empty cursor; explicitly rejects `QUICK_CRAFT` (drag), `SWAP`, `CLONE`, `THROW`, `PICKUP_ALL` (double-click), non-empty cursor, invalid slots/buttons, and stale sessions (`canTakeItemForPickAll` disabled).
- Validates menu owner, container instance, and active connection on every interaction, and calls `sendAllDataToRemote()` to resync after every refusal.

## Defaults & Mode-Keyed Persistence

- **Opt-in defaults:** `protect = false` (`OFF`), `last_recall_tick` unset/inactive.
- Saved per player in `GameModes.state(player)` under `"pet_recall_whistle_v1"`:
  - `format`: `IntTag` (`1`)
  - `modes.<MODE>`: per-mode compound strictly isolating **Survival**, **Hardcore**, and **Creative** settings and cooldowns:
    - `protect`: strict `ByteTag` (`0` or `1`, default `false`)
    - `last_recall_tick`: strict `LongTag` using overworld `getGameTime()`
- Persistence uses a single coherent `PlayerPersistence.save(player)` snapshot. Idempotent toggles (setting protection to its already-active state) skip no-op `PlayerPersistence.save(player)` calls.
- **Fail-closed NBT handling:** unknown/future format compounds (`format != 1`) or malformed field types fail closed and remain byte-for-byte untouched rather than being overwritten.

## Safety, Anti-Grief & Accessibility Rules

- **Live-entity UUID resolution only (never NBT reconstruction):** recalls **only** existing living (`isAlive() && !isRemoved()`), already-loaded, standing, non-leashed, non-riding/non-vehicle tamed `Wolf`, `Cat`, and `Parrot` entities in the player's current `ServerLevel` matched by owner UUID. Never spawns, clones, or reconstructs missing or unloaded pets from NBT. Uses `getChunkNow` only and **never** calls `CommunityServer.safe()` or forces synchronous chunk loads.
- **Protected entity exclusions:** skips entities tagged `convergence_friend` or `infinity_agent`.
- **Sitting, lead, mount & shoulder handling:**
  - **Sitting (`isOrderedToSit()`), leashed, and riding/vehicle companions are cleanly skipped** so sitting guards, leads, mounts, and rider states are never disturbed, corrupted, or duped. Use `/pet stand` first if you want sitting companions recalled.
  - **Shoulder parrots** (`getShoulderEntityLeft()` / `getShoulderEntityRight()`) are detected and reported separately in the breakdown (for example: `"2 recalled · 1 sitting · 1 leashed · 1 riding · 1 on shoulder"`).
- **Placement & dual chunk/entity-storage preflight:** validates both source and destination positions against world bounds, world border, and dual `level.mayInteract` checks, and verifies **both** `getChunkNow` **and** `areEntitiesLoaded` across the landing bounding volume before collision checks (zero synchronous chunk loads or cold-chunk tickets). Recall destinations require a solid non-hazardous floor, breathable headroom, and a collision-free bounding box. Recalled companions have `fallDistance` reset on arrival.
- **Damage-event friendly-fire protection ONLY:** blocks **only** accidental owner melee, sweeping, and projectile damage solely via `ServerLivingEntityEvents.ALLOW_DAMAGE`. It **never** sets `setInvulnerable(true)` on any pet entity. Administrative/void removal (`DamageTypeTags.BYPASSES_INVULNERABILITY` / `/kill`), hostile mobs, other players, and damage while protection is `OFF` still apply normally.
- **Overflow-safe recall cooldown:** uses overflow-safe `long` math against overworld `getGameTime()` with a `100`-tick (`5`-second) mode-scoped cooldown. Gracefully handles server restarts, negative ticks, future timestamps, or wrapped values without permanent lockout, and only consumes the cooldown when at least 1 pet is actually recalled.
- **Player, explicit dimension/mode & screen guards:** requires `isCurrentPlayer`, `safeMode()`, `ServerMenu.allowed(player)`, alive, non-spectator, non-sleeping, exact `GameType` matching `GameModes.Mode`, explicit recognized dimension/mode agreement (`minecraft:overworld` / `minecraft:the_nether` / `minecraft:the_end` for Survival, `convergence:hardcore` for Hardcore, `convergence:creative` for Creative — preventing unrecognized dimensions from spoofing Survival), `mode == GameModes.of(level)`, and `InfinityJourney.emptyScreen`.
- **Accessibility, sanitization, silent spectators & anti-spam:**
  - Strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, Unicode `Character.FORMAT` code points (bidi/zero-width), and Private Use Area **`U+E000–U+F8FF`** (Bedrock controller icons).
  - Uses explicit plain-text `ON`/`OFF` labels and middle-dot (`·`) separators (never relying on color alone).
  - Caps action-bar overlays to `<= 120` Unicode code points without splitting UTF-16 surrogate pairs.
  - Rate-limits refusal messages to at most `1` per second; **spectators receive silent refusals** (no messages sent).

## Verification

Automated server-side verification is registered under `dev.convergence.PetRecallWhistleGameTests` in both `fabric-gametest` and `infinity-exclusive-gametests` in [`fabric.mod.json`](../java/src/gametest/resources/fabric.mod.json), covering mode-keyed `pet_recall_whistle_v1` persistence (Survival/Hardcore/Creative isolation, idempotent no-op save skipping, fail-closed byte-for-byte preservation of unknown/malformed NBT), live-entity-only UUID resolution (`isAlive() && !isRemoved()`, never NBT reconstruction), loaded/standing/owner/species/`convergence_friend`/`infinity_agent` filtering, sitting/leashed/riding/vehicle skipping and shoulder-parrot breakdown reporting, dual `getChunkNow` + `areEntitiesLoaded` preflight (no `CommunityServer.safe()` or cold-chunk tickets) and `mayInteract`/world-border/placement/fall-distance safety, `ALLOW_DAMAGE`-only friendly-fire protection (never `setInvulnerable(true)`, respecting `BYPASSES_INVULNERABILITY`/void/`/kill`), overflow-safe `100`-tick overworld `getGameTime()` cooldowns, the guarded 27-slot menu (rejecting `QUICK_CRAFT`/`SWAP`/`CLONE`/`THROW`/`PICKUP_ALL`/non-empty cursor/invalid slots/buttons/stale sessions, `canTakeItemForPickAll` disabled, `sendAllDataToRemote()` resync on refusal), explicit dimension/mode agreement plus player/screen guards, PUA/formatting/bidi sanitization, `<= 120` code-point capping, 1/sec refusal rate-limiting, and silent spectator refusals.

Pending: live Java, Bedrock/Geyser, and iPad client playtests.
