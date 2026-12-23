# TradeCycle — Novice Villager Trade Reroller

A server-side crossplay utility that lets players reroll unlocked Novice Villager trades without breaking and replacing workstations. Everything runs on the server with vanilla items, sounds, particles, and action-bar overlays, so Java players need no client mod and Bedrock players joining through Geyser can use both the Sneak + Emerald interaction and the `/rerolltrade` command fallback.

Source: [`TradeCycle.java`](../java/src/main/java/dev/convergence/TradeCycle.java). Tests: [`TradeCycleGameTests.java`](../java/src/gametest/java/dev/convergence/TradeCycleGameTests.java).

> **Testing status:** automated server GameTests pass. Live **Java**, **Bedrock/Geyser**, and **iPad** playtests remain **pending** — treat touch-screen sneak-use ergonomics and Bedrock action-bar display as unverified until checked on real devices.

## How to Use

1. **Sneak + Right-Click (Java & Bedrock):** Hold a **plain vanilla Emerald** in your main hand, sneak, and right-click (or tap) an eligible Novice Villager within **4.5 blocks**. The emerald is **not consumed**.
2. **Command Fallback (Bedrock/iPad friendly):** Look directly at an eligible Novice Villager within **5 blocks** with a clear line of sight and run `/rerolltrade`.

When a reroll succeeds:
- The villager's Novice trade offers regenerate cleanly from its vanilla profession trade pool.
- A Librarian workstation sound (`VILLAGER_WORK_LIBRARIAN`) and `HAPPY_VILLAGER` particles play at the villager.
- Your action bar previews the first rolled offer (`Reroll • <OfferSummary>`, sanitized and capped at 120 Unicode code points).

## Commands

| Command | Effect |
|---|---|
| `/rerolltrade` | Rerolls the eligible Novice Villager you are looking at within 5 blocks (unobstructed line of sight). |
| `/rerolltrade on` | Enables TradeCycle (default: ON) and saves your choice immediately. |
| `/rerolltrade off` | Pauses TradeCycle so sneak-right-clicking villagers and `/rerolltrade` do nothing. |
| `/rerolltrade status` | Shows whether TradeCycle is ON or OFF and any remaining cooldown ticks. |

Preferences are stored per player under `villager_cycle_v1` (`format = 1`) in Infinity's per-player state (`GameModes.state(player)`) and persisted immediately via `PlayerPersistence.save(player)`. Unknown, newer, or malformed saved formats fail closed (disabled) and are preserved untouched rather than overwritten.

## Zero-Exploit Safety Rules

TradeCycle refuses any action unless **every** check passes:

- **Player & Mode Gates:** Active, connected player identity (`isCurrentPlayer`), `ServerMenu.allowed(player)`, alive, non-spectator, **not in `GameType.ADVENTURE`**, and standing in your active **Survival**, **Hardcore**, or **Creative** world (`GameModes.current(player) == GameModes.of(level)`).
- **World & Permission Gates:** Target chunk must already be loaded (`getChunkNow`), inside world bounds and the world border, and pass both `level.mayInteract(player, pos)` and `player.mayInteract(level, pos)`. Unloaded chunks are never loaded by raycasting or entity checks.
- **Line of Sight:** `/rerolltrade` raycasts strictly within loaded chunks and stops at solid collider blocks (such as stone walls).
- **Novice Unlocked Villagers Only:** Must be an alive, non-removed adult `Villager` with `villagerXp == 0`, level `<= 1`, zero used offers, an active trading profession (not `NONE` and not `NITWIT`), not sleeping, not currently trading with anyone, and not tagged as `convergence_friend` or `infinity_agent`.
- **Plain Emerald Only (for Sneak + Right-Click):** Must be a plain `minecraft:emerald` with an empty component patch (no custom name, lore, or `CUSTOM_DATA`), not a server/navigator item, and stack count within `1..maxStackSize` (oversized stacks are rejected without mutation).
- **Vanilla Interactions Preserved:** `UseEntityCallback` returns `InteractionResult.PASS` on non-villager entities (such as Chest Boats, Armor Stands, and Item Frames), non-sneaking clicks, modified/oversized items, disabled players, or ineligible/locked villagers so vanilla trading and interactions are never swallowed.
- **Cooldowns:** A **20-tick (1 second)** cooldown applies to both the player and the villager and is retained across disconnect/reconnect (cleared only when the server stops).
- **Overlay Sanitization:** All action-bar previews strip `§.` formatting pairs, stray `§`, ISO control characters, and Unicode `Character.FORMAT` code points, and cap output at `<= 120` code points.

## Verification

Automated GameTests in `TradeCycleGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) run inside connected native sessions (`NativeSessionFixture.startSerialized`) and verify:

1. Rerolling Novice Librarian and Armorer trades via real `UseEntityCallback.EVENT.invoker()` (Sneak + Emerald) and `/rerolltrade` without consuming the emerald, producing valid offers and clean action-bar previews.
2. Strict `InteractionResult.PASS` refusals on traded (`xp > 0`), used-offer (`uses > 0`), level `>= 2`, Nitwit, unemployed (`NONE`), baby, sleeping, currently-trading, `convergence_friend`, and `infinity_agent` villagers, plus Chest Boats, Armor Stands, and Item Frames.
3. 20-tick per-player and per-villager cooldown enforcement (retained across disconnect/reconnect) and solid stone wall raycast blocking.
4. Refusals for non-sneaking clicks, custom-named, `CUSTOM_DATA`, oversized (`count > maxStackSize`), navigator, and `convergence:*` items with zero stack mutation.
5. `/rerolltrade off` persistence across full disconnect/reconnect reload, strict preservation of unknown future-format NBT (`format = 2`), Adventure / wrong-mode / invalid-mode / stale-player refusals, and overlay sanitization (`<= 120` code points).

Still pending: live Java, Bedrock/Geyser, and iPad client playtests.
