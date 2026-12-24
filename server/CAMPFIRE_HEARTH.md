# Campfire Hearth — Vanilla+ Campfire Resting Comfort

A 100% server-side Vanilla+ resting comfort system that lets injured Survival players recover gently near a lit campfire or soul campfire. It uses zero mixins, spawns zero entities, and requires no client mod; Java and Bedrock (Geyser) players get the exact same behavior through vanilla commands, optional empty-handed interaction, status effects, and server-side particles.

> **Naming note:** **Campfire Hearth** (`/hearth`) is the Vanilla+ campfire resting comfort system and is completely distinct from the musical `HearthWindow` and `HearthPostcard` features.

Source: [`CampfireHearth.java`](../java/src/main/java/dev/convergence/CampfireHearth.java). Tests: [`CampfireHearthGameTests.java`](../java/src/gametest/java/dev/convergence/CampfireHearthGameTests.java).

> **Testing status:** automated server GameTests pass. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending**; treat real-client particle/overlay feel and crossplay presentation as unverified until tested on live devices.

## Commands & Interaction

| Command | Effect |
|---|---|
| `/hearth` | Shows current Campfire Hearth status. |
| `/hearth status` | Shows `ON`/`OFF` state, cooldown status, combat-lock status, and nearby warmth eligibility. |
| `/hearth rest` | Attempts resting comfort near a lit, non-waterlogged campfire. |
| `/hearth on` | Turns Campfire Hearth comfort `ON` (no-op skips saving if already `ON`). |
| `/hearth off` | Turns Campfire Hearth comfort `OFF` (no-op skips saving if already `OFF`). |
| `/hearth toggle` | Toggles Campfire Hearth comfort `ON` or `OFF`. |
| `/hearth help` | Displays a concise summary of Campfire Hearth commands and rules. |

- **Optional campfire shortcut (`UseBlockCallback`):** `MAIN_HAND`-only handling (Geyser dual-hand packet safe) with an explicit Spectator guard; sneaking with **both hands empty** and right-clicking a lit, non-waterlogged campfire triggers resting comfort.
- **Vanilla cooking untouched:** all non-sneaking, non-empty-hand, or unrelated clicks always return `InteractionResult.PASS` so normal campfire cooking (`CommunityEssentials` → `VanillaPlusCraft` → `CropHarvesterHoe` → vanilla) is 100% untouched.
- **Refusal rate-limiting & Spectators:** refusal messages are rate-limited to at most `1` message per second (`20` ticks) per player. Spectators are refused silently and receive no messages.

## Mechanics & Defaults

- **Default ON (`enabled = true`):** automatically warms eligible injured players near a valid campfire unless toggled off with `/hearth off` or `/hearth toggle`.
- **Eligible campfire:** a lit, non-waterlogged `CAMPFIRE` or `SOUL_CAMPFIRE` within `4` blocks horizontal and `2` blocks vertical (`<= 4.5` blocks Euclidean distance) with an unobstructed line of sight.
- **Comfort reward:** grants `Regeneration I` (`amplifier 0`) for `6s` (`120` ticks) plus subtle server-side flame, soul-fire, and heart particles. Zero entities are spawned.
- **Effect safety:** never downgrades or overwrites stronger or longer existing Regeneration effects, and does **not** consume cooldown when skipped.
- **Cooldown:** `60s` (`1200` ticks) tracked per game mode against canonical overworld monotonic `getGameTime()`, making it immune to `/time set` and relog resets.
- **Combat-lock:** `10s` (`200` ticks) combat-lock on taking or dealing combat damage, scoped per game mode and retained across reconnect while expired entries are pruned cleanly. Survival cooldowns and combat locks never leak into Hardcore or other modes.

## Persistence & Forward Compatibility

- Saved per player in `GameModes.state(player)` under `campfire_hearth_v1` with:
  - `format = 1` (`IntTag`)
  - `enabled` (`ByteTag`, `0` or `1`, default `1` = `ON`)
  - `cooldowns` (`CompoundTag` keyed by `GameModes.Mode` name, e.g. `SURVIVAL`, `HARDCORE`, mapping to `LongTag` canonical overworld `getGameTime()` expiry tick)
- **Save-before-buff invariant & immediate re-validation:** immediately before persisting cooldown and applying `Regeneration I`, the target block is re-validated as a `CampfireBlock` (`CAMPFIRE` or `SOUL_CAMPFIRE`) with `LIT == true` and `WATERLOGGED == false`. Only then is the mode-keyed cooldown persisted via `PlayerPersistence.save(player)` **before** applying `Regeneration I` to prevent relog or crash-reset exploits.
- **No-op save avoidance:** `/hearth on` and `/hearth off` skip `PlayerPersistence.save(player)` when the setting is already unchanged.
- **Forward compatibility:** unknown/future `format != 1` or malformed field types fail closed and remain byte-for-byte untouched instead of being overwritten.

## Safety & Anti-Exploit Guards

- **Mode & world agreement:** requires `SURVIVAL` or `HARDCORE` mode/world agreement and exact `GameType.SURVIVAL` (no spam in Creative, Spectator, or Adventure).
- **Mode isolation:** Survival cooldowns and combat locks never leak into Hardcore or other modes.
- **Difficulty guard:** pauses safely under `Difficulty.PEACEFUL`.
- **Session & UI eligibility:** requires `ServerMenu.allowed(player)` and `InfinityJourney.emptyScreen(player)`.
- **Player state checks:** injured-only; requires the player to be alive, non-spectator, non-sleeping, non-mounted, non-underwater, and non-burning.
- **Cold chunk boundary safety (zero synchronous chunk loads):** runs a `getChunkNow` preflight before every block read and raycast, and applies `Mth.lerp(-1.0E-7, ...)` before `level.clip` so walls block comfort without forcing synchronous chunk loads.
- **Universal refusal invariant:** every refusal path produces zero state, cooldown, effect, or chunk-loading side effects.
- **World bounds & permissions:** enforces world bounds, world border, and `mayInteract` checks.
- **Text sanitization & crossplay clarity:** strips Minecraft formatting pairs (`§.`), stray `§`, `Character.isISOControl`, `Character.FORMAT`, and Private Use Area `U+E000–U+F8FF` (Bedrock controller icons). Uses explicit `ON`/`OFF` labels and plain text separated with `·` — never relying on color alone — and caps overlays at `<= 120` Unicode code points without splitting surrogate pairs.
- **Zero orphan entities:** pure effect and particle comfort system; spawns no entities.

## Verification

Covered by `CampfireHearthGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`), exercising the full adversarial test matrix:

- Campfire detection and immediate re-validation (`CampfireBlock`, `CAMPFIRE` and `SOUL_CAMPFIRE`, `LIT == true`, `WATERLOGGED == false`, LOS raycast).
- Alternating between two campfires without bypassing the shared mode-keyed cooldown.
- `UseBlockCallback` `MAIN_HAND`-only handling, explicit Spectator guard, empty-hand sneak interaction, and vanilla cooking preservation (`InteractionResult.PASS` through `CommunityEssentials` → `VanillaPlusCraft` → `CropHarvesterHoe` → vanilla).
- Regeneration non-downgrade behavior, save-before-buff persistence, simulated restart / reconnect retention, mode-keyed cooldown & combat-lock isolation, no-op save skipping, and unknown/malformed NBT preservation.
- Universal refusal invariant (zero state/cooldown/effect/chunk side effects), mode/world/state safety guards, refusal rate-limiting, silent Spectator refusal, cold-chunk zero-load check (`getChunkNow` preflight), and text sanitization (including PUA `U+E000–U+F8FF`).

Pending: live Java, Bedrock/Geyser, and iPad client playtests.
