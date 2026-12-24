# Campfire Hearth — Vanilla+ Campfire Resting Comfort

A 100% server-side Vanilla+ resting comfort system that lets injured Survival players recover gently near a lit campfire or soul campfire. It uses zero mixins, spawns zero entities, and requires no client mod; Java and Bedrock (Geyser) players get the exact same behavior through vanilla commands, optional empty-handed interaction, status effects, and server-side particles/sounds.

> **Naming note:** **Campfire Hearth** (`/hearth`) is the Vanilla+ campfire resting comfort system and is completely distinct from the musical `HearthWindow` and `HearthPostcard` features.

Source: [`CampfireHearth.java`](../java/src/main/java/dev/convergence/CampfireHearth.java). Tests: [`CampfireHearthGameTests.java`](../java/src/gametest/java/dev/convergence/CampfireHearthGameTests.java).

> **Testing status:** automated server GameTests pass. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending**; treat real-client particle/audio/overlay feel and crossplay presentation as unverified until tested on live devices.

## Commands & Interaction

| Command | Effect |
|---|---|
| `/hearth` | Shows current Campfire Hearth status. |
| `/hearth status` | Shows active mode, `ON`/`OFF` state, remaining cooldown/combat lock, and nearby campfire type & distance (`campfire X.Xm` / `soul X.Xm` / `protected campfire` / `no campfire`). |
| `/hearth rest` | Attempts resting comfort near a lit, non-waterlogged campfire (sends chat + compact overlay). |
| `/hearth on` | Turns Campfire Hearth comfort `ON` for the active mode (no-op skips saving if already `ON`). |
| `/hearth off` | Turns Campfire Hearth comfort `OFF` for the active mode (no-op skips saving if already `OFF`). |
| `/hearth toggle` | Toggles Campfire Hearth comfort `ON` or `OFF` for the active mode. |
| `/hearth help` | Displays a concise summary of Campfire Hearth commands and rules. |

- **Mutation command guards:** `/hearth on`, `/hearth off`, and `/hearth toggle` require being alive, `InfinityJourney.emptyScreen(player)`, `ServerMenu.allowed(player)`, and explicit mode/dimension agreement; corrupt-NBT refusals are rate-limited.
- **Optional campfire shortcut (`UseBlockCallback`):** `MAIN_HAND`-only handling (Geyser dual-hand packet safe) with an explicit Spectator guard; sneaking with **both hands empty** and right-clicking a lit, non-waterlogged campfire triggers resting comfort and sends chat + compact overlay.
- **Silent pass-through & vanilla cooking untouched:** `UseBlockCallback` silently returns `InteractionResult.PASS` (zero nag messages) when Hearth is `OFF`, in Creative/Adventure/Peaceful/unsupported worlds, or for all non-sneaking, non-empty-hand, or unrelated clicks — so normal campfire cooking (`CommunityEssentials` → `VanillaPlusCraft` → `CropHarvesterHoe` → vanilla) is 100% untouched.
- **Passive vs explicit feedback:** passive resting comfort uses the action-bar overlay only (no chat log spam); explicit `/hearth rest` and sneak-empty-hand clicks send chat + compact overlay.
- **Per-mode refusal rate-limiting & Spectators:** refusal messages are rate-limited per mode (`CombatKey(UUID, Mode)`) to at most `1` message per second (`20` ticks). Spectators are refused silently and receive no messages.

## Mechanics & Defaults

- **Default ON (`enabled = true` per mode):** automatically warms eligible injured players near a valid campfire unless toggled off for that mode with `/hearth off` or `/hearth toggle`.
- **Eligible campfire (`isWithinHearthRange`):** a lit, non-waterlogged `CAMPFIRE` or `SOUL_CAMPFIRE` with an unobstructed line of sight that satisfies horizontal radius (`<= 4` blocks), vertical radius (`<= 2` blocks), **and** Euclidean distance (`<= 4.5` blocks). The centralized `isWithinHearthRange` predicate enforces these bounds identically across passive ticks, `/hearth rest`, `/hearth status`, `UseBlockCallback`, and `applyComfort` (so a campfire 3+ blocks below cannot bypass vertical range via direct click).
- **Comfort reward & distinct warmth cues:** grants `Regeneration I` (`amplifier 0`) for `6s` (`120` ticks) with subtle, chunk-guarded feedback and zero entities spawned:
  - Regular `CAMPFIRE`: `FLAME` particles + subtle `CAMPFIRE_CRACKLE` sound.
  - `SOUL_CAMPFIRE`: `SOUL_FIRE_FLAME` + `SOUL` particles + subtle `SOUL_ESCAPE` sound.
  - Player heart particles and campfire particles/sounds both verify `isChunkLoaded` before emitting.
- **Effect safety:** checks `canBeAffected` before saving cooldown, never downgrades or overwrites stronger or longer existing Regeneration effects, and does **not** consume cooldown when skipped.
- **Cooldown & honest formatting:** `60s` (`1200` ticks) tracked per game mode against canonical overworld monotonic `getGameTime()`, making it immune to `/time set` and relog resets. Remaining cooldown renders honestly as `Xs`, `Xm Ys`, `Xh Ym`, or `>99h` without masking clock-rewind anomalies as a stuck `60s`.
- **Refined combat-lock:** `10s` (`200` ticks) combat-lock scoped per game mode and retained across reconnect while expired entries are pruned cleanly. `recordCombat` enforces the explicit recognized-dimension allowlist so combat in unrecognized dimensions never records a Survival combat lock. `AttackEntityCallback` ignores invulnerable entities, Creative/Spectator targets, PvP-disallowed players, tamed `TamableAnimal` pets (so friendly swings cancelled by pet protection never trigger a false 10-second combat lock), `ArmorStand`, `convergence_friend`, and `infinity_agent`. Survival cooldowns and combat locks never leak into Hardcore or other modes.

## Persistence & Forward Compatibility

- Saved per player in `GameModes.state(player)` under `campfire_hearth_v1` with:
  - `format = 1` (`IntTag`)
  - `enabled_modes` (`CompoundTag` keyed by valid `GameModes.Mode` name -> strict `ByteTag` `0` or `1`, default `ON`)
  - `enabled` (optional legacy top-level `ByteTag` `0`/`1` from Round 1, still supported for backward compatibility)
  - `cooldowns` (`CompoundTag` keyed by valid `GameModes.Mode` name -> non-negative `LongTag` canonical overworld `getGameTime()` expiry tick)
- **Strict key allowlisting & forward compatibility:** unrecognized top-level keys, unknown mode keys, unknown/future `format != 1`, or malformed field types fail closed and remain byte-for-byte untouched instead of being overwritten.
- **Save-before-buff invariant, immediate re-validation & rollback:** immediately before persisting cooldown and applying `Regeneration I`, the target block is re-validated as a `CampfireBlock` (`CAMPFIRE` or `SOUL_CAMPFIRE`) with `LIT == true` and `WATERLOGGED == false`, and `canBeAffected` is checked. The mode-keyed cooldown is then persisted via `PlayerPersistence.save(player)` **before** applying `Regeneration I` (anti-relog / anti-crash exploit). If `addEffect` unexpectedly returns `false`, the cooldown snapshot is automatically rolled back.
- **No-op save avoidance:** `/hearth on` and `/hearth off` skip `PlayerPersistence.save(player)` when the active mode's setting is already unchanged.

## Safety & Anti-Exploit Guards

- **Explicit allowed dimensions & mode agreement:** `safeMode()` rejects non-`StringTag` `"active"` NBT entries instead of falling back to `SURVIVAL`, and enforces recognized dimension IDs instead of relying on `GameModes.of(level)`'s default fallback for unknown/custom dimensions:
  - **Survival:** `minecraft:overworld`, `minecraft:the_nether`, `minecraft:the_end`, `convergence:survival`
  - **Hardcore:** `convergence:hardcore`
  - Requires exact `GameType.SURVIVAL` (no spam in Creative, Spectator, or Adventure).
- **Mode isolation:** per-mode `enabled_modes`, per-mode `cooldowns`, per-mode combat locks, and per-mode refusal rate-limiting (`CombatKey(UUID, Mode)`). Survival state never leaks into Hardcore or other modes.
- **Difficulty guard:** pauses safely under `Difficulty.PEACEFUL`.
- **Session & UI eligibility:** verifies `p.connection.isAcceptingMessages()`, `ServerMenu.allowed(player)`, and `InfinityJourney.emptyScreen(player)`.
- **Player state checks:** injured-only; requires the player to be alive, non-spectator, non-sleeping, non-mounted, non-underwater, and non-burning.
- **Cold chunk boundary safety (zero synchronous chunk loads):** `allChunksLoaded` uses exact `BlockGetter.traverseBlocks(...)` chunk preflight (matching `level.clip` cell-for-cell, including negative-direction integer boundaries, with zero synchronous chunk loads), and checks `isChunkLoaded` before emitting campfire or player heart particles/sounds.
- **Universal refusal invariant:** every refusal path produces zero state, cooldown, effect, or chunk-loading side effects.
- **World bounds & spawn protection:** strictly enforces `level.mayInteract(player, pos)` and `player.mayInteract(level, pos)` alongside native packed `BlockPos` bounds (`X/Z` in `[-30_000_000, 29_999_999]`, `Y` in `[-2048, 2047]`), world bounds (`isInWorldBounds`), world border (`getWorldBorder().isWithinBounds`), loaded-chunk preflight (`getChunkNow`), and LOS (`BlockGetter.traverseBlocks` + `level.clip`). When a lit, unobstructed campfire is in range inside a spawn-protected or non-interactable area (e.g., default 32-block Overworld spawn protection), `/hearth rest` and sneak-empty-hand clicks explicitly report `"Campfire Hearth: nearby campfire is in a protected area."` (never falsely saying `"need lit campfire within 4m"`), and `/hearth status` displays `protected campfire`.
- **Text sanitization & crossplay clarity:** strips Minecraft formatting pairs (`§.`), stray `§`, `Character.isISOControl`, `Character.FORMAT`, and Private Use Area `U+E000–U+F8FF` (Bedrock controller icons). Uses compact Bedrock/iPad-friendly overlays with explicit `ON`/`OFF` labels and `·` separators — never relying on color alone — capped at `<= 120` Unicode code points without splitting surrogate pairs.
- **Zero orphan entities:** pure effect, particle, and sound comfort system; spawns no entities.

## Verification

Covered by `CampfireHearthGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`), exercising the full adversarial test matrix:

- Campfire detection and immediate re-validation (`CampfireBlock`, `CAMPFIRE` and `SOUL_CAMPFIRE`, `LIT == true`, `WATERLOGGED == false`, LOS raycast), plus distinct flame vs soul-fire particle/sound cues.
- Alternating between two campfires without bypassing the shared mode-keyed cooldown.
- `UseBlockCallback` `MAIN_HAND`-only handling, explicit Spectator guard, empty-hand sneak interaction, silent `PASS` when OFF or in unsupported modes/worlds, and vanilla cooking preservation (`InteractionResult.PASS` through `CommunityEssentials` → `VanillaPlusCraft` → `CropHarvesterHoe` → vanilla).
- Mutation command guards (`/hearth on`, `/hearth off`, `/hearth toggle`), `canBeAffected` pre-check, save-before-buff persistence, `addEffect` rollback safety, Regeneration non-downgrade behavior, simulated restart / reconnect retention, honest cooldown formatting (`Xs`/`Xm Ys`/`Xh Ym`/`>99h`), and refined `AttackEntityCallback` combat-lock filtering.
- Per-mode `enabled_modes` (plus legacy `enabled` compatibility), strict key allowlisting, mode-keyed cooldown & combat-lock isolation, per-mode refusal rate-limiting (`CombatKey(UUID, Mode)`), no-op save skipping, and unknown/malformed NBT preservation.
- Explicit allowed dimension IDs (rejecting unknown/custom dimensions in both comfort checks and `recordCombat`), `safeMode()` non-`StringTag` `"active"` NBT rejection, `isAcceptingMessages()` session guard, centralized `isWithinHearthRange` horizontal/vertical/Euclidean bounds, `mayInteract` spawn-protection reporting (`protected campfire` status / protected-area message), universal refusal invariant (zero state/cooldown/effect/chunk side effects), silent Spectator refusal, cold-chunk zero-load check (`allChunksLoaded` via `BlockGetter.traverseBlocks(...)`, packed `BlockPos` bounds, and `isChunkLoaded` particle guards), passive overlay-only vs explicit chat+overlay UX, `/hearth status` readout, and text sanitization (including PUA `U+E000–U+F8FF`).

Pending: live Java, Bedrock/Geyser, and iPad client playtests.
