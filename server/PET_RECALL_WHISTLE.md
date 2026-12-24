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
| `/pet status` | Prints active mode, protection state (`ON`/`OFF`/`LOCKED`), and loaded/sitting/leashed/riding/shoulder/not-loaded companion breakdown (read-only; safe even when saved NBT is locked). |
| `/pet recall` | Safely recalls eligible loaded, standing companions in your current dimension and reports a detailed breakdown (5s cooldown when at least 1 pet moves; zero-pet recalls state `"none loaded in this world"` and `"Pets in unloaded areas can't be recalled"`). |
| `/pet list [page]` | Lists eligible loaded companions in the current dimension (`12` per page) with sanitized name, species, sit/stand/leash/mount state, distance, and shoulder parrot / not-loaded counts. |
| `/pet sit` | Orders eligible loaded companions in the current dimension to sit. |
| `/pet stand` | Orders eligible loaded companions in the current dimension to stand. |
| `/pet protect <on\|off\|toggle\|status>` | Sets, toggles (`toggle` offers a quick command for Bedrock/iPad touch play), or inspects mode-scoped owner friendly-fire protection for your tamed companions (`OFF` by default). |

### Bedrock Touch-Friendly 27-Slot Menu

- Actions: **Recall**, **Protection ON/OFF**, **Sit**, **Stand**, **Breakdown/Refresh**, and **Close**.
- Accepts only `PICKUP` / `QUICK_MOVE` clicks on valid menu slots with an empty cursor; explicitly rejects `QUICK_CRAFT` (drag), `SWAP` (including offhand slot `40`), player-inventory `QUICK_MOVE`, `CLONE`, `THROW`, `PICKUP_ALL` (double-click), non-empty cursor, invalid slots/buttons, and stale sessions (`canTakeItemForPickAll` and `canDragTo` disabled).
- Binds every menu session to its owner, container instance, active connection, mode, world, and `openGameType`, closing or refusing interactions if any of those change. Foreign or replaced sessions silently ignore clicks (no resync sent into a replacement menu), while invalid same-session clicks resync via `sendAllDataToRemote()`.
- Applies a **10-tick double-tap debounce** on the protection toggle button and displays accurate live status labels (`LOCKED`, `READY`, `COOLDOWN`, `NO SAFE SPACE`).
- Emits a single `sendAllDataToRemote()` sync per valid click (no redundant double sync), and resyncs on invalid same-session clicks.
- Skips redundant action-bar overlays while the menu is open to avoid overlay clashes with other action-bar overlays such as `WorldInspect`.

## Defaults & Mode-Keyed Persistence

- **Opt-in defaults:** `protect = false` (`OFF`), `last_recall_tick` unset/inactive.
- Saved per player in `GameModes.state(player)` under `"pet_recall_whistle_v1"` with **strict key allowlists**:
  - Top-level compound allows **only** `format` (`IntTag`, must be `1`) and `modes` (`CompoundTag`).
  - `modes.<MODE>` strictly isolates **Survival**, **Hardcore**, and **Creative** settings and cooldowns, and each mode entry allows **only**:
    - `protect`: strict `ByteTag` (`0` or `1`, default `false`)
    - `last_recall_tick`: strict `LongTag` using overworld `getGameTime()`
  - A wrong-type `"active"` mode tag also fails closed.
- Persistence uses a single coherent `PlayerPersistence.save(player)` snapshot. Idempotent toggles (setting protection to its already-active state) skip no-op `PlayerPersistence.save(player)` calls.
- **Fail-closed NBT policy:** when saved `"pet_recall_whistle_v1"` data is unknown/future (`format != 1`), contains unexpected keys, has malformed field types, or `"active"` has the wrong type, **all mutating `/pet` commands (`/pet recall`, `/pet sit`, `/pet stand`, `/pet protect on|off|toggle`) fail closed** without modifying or overwriting NBT, leaving the raw compound byte-for-byte untouched. Read-only inspection (`/pet status`, `/pet list`, `/pet help`, and opening the menu with protection displayed as `LOCKED`) remains safe, and `ALLOW_DAMAGE` fails closed (does not block damage).

## Safety, Anti-Grief & Accessibility Rules

- **Live-entity UUID resolution only (never NBT reconstruction):** recalls **only** existing living (`isAlive() && !isRemoved()`), already-loaded, standing, non-leashed, non-riding/non-vehicle tamed `Wolf`, `Cat`, and `Parrot` entities in the player's current `ServerLevel` matched by owner UUID. Never spawns, clones, or reconstructs missing or unloaded pets from NBT. Uses `getChunkNow` only and **never** calls `CommunityServer.safe()` or forces synchronous chunk loads. Owned companions detected in unloaded or border chunks are counted separately as `"N not loaded"` (never touched, never forcing chunk loads); when zero pets are recalled, `/pet recall` states `"none loaded in this world"` and explicitly notes `"Pets in unloaded areas can't be recalled"`.
- **Protected entity exclusions:** skips entities tagged `convergence_friend` or `infinity_agent`.
- **Sitting, bidirectional lead, mount & shoulder handling:**
  - **Sitting (`isOrderedToSit()`), leashed, and riding/vehicle companions are cleanly skipped** so sitting guards, leads, mounts, and rider states are never disturbed, corrupted, or duped. Leash detection is **bidirectional** (`isLeashed()`, `getLeashData()`, **and** `Leashable.leashableLeashedTo(pet)`), so pets acting as leash holders are also skipped. Use `/pet stand` first if you want sitting companions recalled.
  - **Shoulder parrots** (`getShoulderEntityLeft()` / `getShoulderEntityRight()`), **nearby companions**, and **unloaded/border companions** are detected and reported separately in the breakdown (for example: `"2 recalled · 1 already here · 1 sitting · 1 leashed · 1 riding · 1 on shoulder · 1 not loaded"`).
- **Farthest-first recall & nearby skip:** eligible companions are processed **farthest-first** so groups larger than `16` never starve distant pets. Companions already within `<= 2.5` blocks are skipped and reported as `"N already here"` without consuming recall slots or wasting cooldowns.
- **Live pet bounding box, portal hazards, occupancy cap & dual chunk/entity-storage preflight:**
  - Validates destination (and source) safety using the **live pet bounding box** from `pet.getDimensions(pet.getPose())` — accounting for baby pets, poses, and the `SCALE` attribute — across world bounds including packed-`BlockPos` limits (`[-30M..29.999999M]` horizontal, `Y[-2048..2047]`), world border (checked against **both** the landing block **and** the pet's full bounding box), and dual `level.mayInteract` checks (refusals from spawn protection, such as inside the default 32-block Overworld spawn radius for non-ops, report `"spawn protected"` rather than opaque `"unsafe"`), plus **both** `getChunkNow` **and** `areEntitiesLoaded` across the full landing volume before collision checks (zero synchronous chunk loads or cold-chunk tickets).
  - Requires full-footprint solid non-hazardous support, breathable headroom, and a collision-free bounding box. **Portal blocks** (`NETHER_PORTAL`, `END_PORTAL`, `END_GATEWAY`, and portal-tagged blocks) are explicitly rejected as hazards at **both source and destination** so companions are never banished into portals.
  - Uses **distinct landing spots** with **reserved AABB overlap exclusion** and a living-entity occupancy cap (`< 2` other living mobs in the landing volume), never falling back to unlimited multi-pet stacking onto a single safe tile over hazards.
- **Arrival cleanup & subtle feedback:** recalled companions have `fallDistance`, navigation, target, and velocity reset on arrival, and **recalled wolves have anger cleared (`stopBeingAngry`)**. When `>= 1` companion arrives, plays a subtle vanilla chime and emits arrival particles (`HAPPY_VILLAGER`).
- **Narrow damage-event friendly-fire protection ONLY:** blocks **only** direct owner melee/sweeping and projectile damage matching `DamageTypeTags.IS_PLAYER_ATTACK` or `DamageTypeTags.IS_PROJECTILE` solely via `ServerLivingEntityEvents.ALLOW_DAMAGE`. It **never** sets `setInvulnerable(true)` on any pet entity. Also enforces `ServerMenu.allowed(player)`, exact `GameType` agreement with `GameModes.Mode`, recognized dimension/mode agreement, and writable NBT. Owner-attributed TNT, fireworks, thorns, indirect magic, environmental damage, administrative/void removal (`DamageTypeTags.BYPASSES_INVULNERABILITY` / `/kill`), hostile mobs, other players, and damage while protection is `OFF` still apply normally.
  - *Vanilla MC `26.4-snapshot-5` sit-order quirk:* `Wolf` and `Parrot` clear `orderedToSit` before Fabric's `ALLOW_DAMAGE` callback runs, so while HP is preserved by `ALLOW_DAMAGE`, a sitting wolf or parrot struck by its owner may still stand up.
- **Overflow-safe, commit-before-move recall cooldown:** uses overflow-safe `long` math against overworld `getGameTime()` with a `100`-tick (`5`-second) mode-scoped cooldown. Gracefully handles server restarts, negative ticks, future timestamps, or wrapped values without permanent lockout, and only consumes the cooldown when at least 1 pet is planned for recall. Cooldown persistence is staged and committed via `PlayerPersistence.save(player)` **before** teleporting planned pets — if persistence refuses, recall aborts with zero pet movement.
- **Player, explicit dimension/mode & screen guards:** requires `isCurrentPlayer`, `safeMode()`, `ServerMenu.allowed(player)`, alive, non-spectator, non-sleeping, exact `GameType` matching `GameModes.Mode`, explicit recognized dimension/mode agreement (`minecraft:overworld` / `minecraft:the_nether` / `minecraft:the_end` for Survival, `convergence:hardcore` for Hardcore, `convergence:creative` for Creative — preventing unrecognized dimensions from spoofing Survival), `mode == GameModes.of(level)`, and `InfinityJourney.emptyScreen`.
- **Accessibility, sanitization, silent spectators & anti-spam:**
  - Strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters, Unicode `Character.FORMAT` code points (bidi/zero-width), and Private Use Area **`U+E000–U+F8FF`** (Bedrock controller icons).
  - Uses explicit plain-text `ON`/`OFF`/`LOCKED` labels and middle-dot (`·`) separators (never relying on color alone).
  - Caps action-bar overlays to `<= 120` Unicode code points without splitting UTF-16 surrogate pairs, and skips redundant action-bar overlays while the Pet Whistle menu is open.
  - Rate-limits refusal messages to at most `1` per second; **spectators receive silent refusals** (no messages sent).

## Verification

Automated server-side verification is registered under `dev.convergence.PetRecallWhistleGameTests` in both `fabric-gametest` and `infinity-exclusive-gametests` in [`fabric.mod.json`](../java/src/gametest/resources/fabric.mod.json), covering:

- Mode-keyed `pet_recall_whistle_v1` persistence (strict top-level/mode NBT key allowlists, wrong-type `"active"` fail-closed handling, Survival/Hardcore/Creative isolation, idempotent no-op save elision verified via `saveCount`, commit-before-move cooldown persistence, and fail-closed byte-for-byte preservation of unknown/malformed NBT including unwritable-NBT refusals for `/pet recall`, `/pet sit`, `/pet stand`, `/pet protect`, and menu actions while keeping read-only `/pet status`/`/pet list`/`/pet help`/locked-menu inspection safe).
- Live-entity-only UUID resolution (`isAlive() && !isRemoved()`, never NBT reconstruction), loaded/standing/owner/species/`convergence_friend`/`infinity_agent` filtering, sitting/bidirectional-leash (`Leashable.leashableLeashedTo`)/riding/vehicle skipping, farthest-first recall and `<= 2.5`-block `"N already here"` skip, shoulder-parrot and `"N not loaded"` breakdown reporting, `"none loaded in this world"` zero-pet recall messaging, wolf anger clearing (`stopBeingAngry`), chime audio, and `HAPPY_VILLAGER` arrival particles.
- Dual `getChunkNow` + `areEntitiesLoaded` preflight (no `CommunityServer.safe()` or cold-chunk tickets), live `pet.getDimensions(pet.getPose())` bounding-box validation (packed-`BlockPos` `[-30M..29.999999M]`/`Y[-2048..2047]` bounds, full footprint support/hazard/world-border checks, reserved AABB overlap exclusion), `mayInteract`/fall-distance safety, portal hazard refusal at both source and destination (`NETHER_PORTAL`, `END_PORTAL`, `END_GATEWAY`, and portal-tagged blocks), and the 1-safe-tile multi-pet stacking cap (`< 2` other living mobs in the landing volume).
- Narrow `ALLOW_DAMAGE`-only friendly-fire protection (`IS_PLAYER_ATTACK` / `IS_PROJECTILE` only, never `setInvulnerable(true)`, respecting owner-attributed TNT/fireworks/thorns/magic/environment/`BYPASSES_INVULNERABILITY`/void/`/kill`, enforcing `ServerMenu.allowed` and exact `GameType` agreement with `GameModes.Mode`, and noting the MC `26.4-snapshot-5` `Wolf`/`Parrot` sit-order quirk).
- Overflow-safe `100`-tick overworld `getGameTime()` cooldowns.
- Guarded 27-slot menu (`canTakeItemForPickAll` and `canDragTo` disabled, `openGameType` binding, 10-tick protect double-tap debounce, `LOCKED`/`READY`/`COOLDOWN`/`NO SAFE SPACE` status states, single `sendAllDataToRemote()` sync per valid click, silent ignore on foreign/replaced sessions vs resync on invalid same-session clicks, skipping redundant action-bar overlays while open, accepting valid menu `PICKUP` and `QUICK_MOVE`, and rejecting `QUICK_CRAFT`, real-item `SWAP` including offhand slot `40`, player-inventory `QUICK_MOVE`, `CLONE`, `THROW`, `PICKUP_ALL`, non-empty cursor, invalid slots/buttons, and stale menu sessions).
- `/pet status`, `/pet list [page]` (`12` per page), and `/pet protect toggle`, explicit dimension/mode agreement plus player/screen guards, PUA/formatting/bidi sanitization, `<= 120` code-point capping, 1/sec refusal rate-limiting, and silent spectator refusals.

Pending: live Java, Bedrock/Geyser, and iPad client playtests.
