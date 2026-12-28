# XP Vault — Lossless XP Storage, Bottle Crafting & Enchantment Extractor

Server-side XP banking, Bottle o' Enchanting crafting, and non-curse enchantment extraction for Java and Bedrock (Geyser) players with no client mod required. Source: [`XpVault.java`](../java/src/main/java/dev/convergence/XpVault.java). Tests: [`XpVaultGameTests.java`](../java/src/gametest/java/dev/convergence/XpVaultGameTests.java).

> **Testing status:** automated GameTests pass on the server. Live Java, Bedrock/Geyser and iPad touch playtests have not been run yet — treat client layout and touch UX on Bedrock as **unverified** until checked on a real device.

## Opening the XP Vault

- **Enchanting Table:** sneak + right-click (or tap) a vanilla **Enchanting Table** with an **empty main hand and empty offhand**. Polymer is notified (`POLYMER_BLOCK_INTERACTION_CHECK`) so follow-up use packets are suppressed cleanly.
- **Command fallback:** run `/xpvault` directly (works great on Bedrock/iPad touch devices).

Access is restricted to active, alive, non-spectator players who are **not in Adventure game type**, in **Survival** or **Hardcore** mode matching the world they stand in, with no other screen open and not in the middle of a mode transition. Creative, Hub, Minigames and Adventure modes are refused so Creative XP can never leak into Survival or Hardcore.

## Commands

| Command | Action |
|---|---|
| `/xpvault` | Opens the 27-slot XP Vault chest menu |
| `/xpvault balance` | Prints stored XP (`0..50,000`), equivalent level, and carried XP |
| `/xpvault deposit <all\|points>` | Deposits all carried XP (up to cap) or an exact positive integer amount |
| `/xpvault withdraw <all\|points>` | Withdraws all stored XP or an exact positive integer amount |

Explicit `<points>` arguments validate positive integers (`1..50,000`) and refuse atomically if you lack enough XP or the deposit would exceed the 50,000 cap.

## 27-Slot Menu Layout

| Slot | Action | Details |
|---|---|---|
| `4` | Guide | Summary of rules, cap and XP costs |
| `10` | **Deposit 1 Level** | Moves current partial level progress first, or the full top level when on an exact boundary (capped at `50,000`) |
| `11` | **Deposit All XP** | Moves all carried XP up to the `50,000` cap; overflow stays on your bar |
| `12` | **Withdraw 1 Level** | Moves exact XP needed to reach the next level (or remaining vault XP if smaller) |
| `13` | **Balance Display** | Shows mode-scoped vault balance, equivalent level, and carried XP; click to refresh |
| `14` | **Withdraw All XP** | Returns all stored XP to your bar |
| `15` | **Bottle XP** | `1` plain Glass Bottle + `11` stored XP -> `1` Bottle o' Enchanting |
| `16` | **Extract Enchantment to Book** | Eligible enchanted vanilla gear + `1` plain Book + `30` XP -> Enchanted Book |
| `22` | **Close** | Returns to your inventory |

## Exact Lossless XP Math

Matches MC `26.4-snapshot-5` `Player.getXpNeededForNextLevel()`:

- Levels `0..14`: `7 + level * 2`
- Levels `15..29`: `37 + (level - 15) * 5`
- Levels `30+`: `112 + (level - 30) * 9`

Cumulative XP formulas use `long` integer arithmetic internally (`0..16`: `L² + 6L`; `17..31`: `(5L² - 81L + 720) / 2`; `32+`: `(9L² - 325L + 4440) / 2`). Setting XP updates `experienceLevel`, `experienceProgress`, and `totalExperience` together so deposits and withdrawals have **0 point drift**.

## Bottle XP (Atomic)

- Requires `1` plain `minecraft:glass_bottle` (no custom name, custom data or modified components) and `11` stored XP in your vault.
- Plans the change on a snapshot copy of inventory slots `0..35` first, taking from the smallest matching stack so a single bottle in a full inventory frees its own slot for the `minecraft:experience_bottle`.
- Rejects oversized stacks (`count > maxStackSize`), modified bottles, insufficient vault XP and full inventories with zero item or XP loss.

## Enchanted-Book Extractor (Atomic)

- Chooses your **selected hotbar item** if eligible, otherwise the first eligible enchanted vanilla item in slots `0..35`.
- Moves **all non-curse enchantments** (`!holder.is(EnchantmentTags.CURSE)`) onto `minecraft:enchanted_book` (`DataComponents.STORED_ENCHANTMENTS`) and removes only those non-curse enchantments from the source item. Any curses stay on the source item. When no curses remain, `DataComponents.ENCHANTMENTS` is cleared cleanly.
- Costs `30` XP: drawn from the **vault first** when `vault >= 30`, otherwise from your **XP bar** when `bar >= 30`.
- Rejects `convergence:*` items, `ServerMenu` navigators, items with `CUSTOM_DATA`, already-enchanted books, stacked gear (`count != 1`), curse-only items, non-plain books (named/custom-data), oversized `BOOK` / `ENCHANTED_BOOK` stacks, and full inventories.

## Persistence & Forward Compatibility

Stored per-player inside `GameModes.state(player)` under key `xp_vault_v1` with `PlayerPersistence.save(player)`:

```json
{ "format": 1, "survival": 0, "hardcore": 0 }
```

- `survival` and `hardcore` balances are strictly isolated (`50,000` XP cap each).
- Unknown/future `format` values (or non-compound values) are treated as read-only and **preserved untouched** rather than overwritten.

## Screen Security & Safety

- Every click verifies the exact menu owner, active connection, matching world and mode, `ServerMenu.allowed(player)`, non-Adventure game type, writable NBT format, and empty cursor.
- Only `PICKUP` and `QUICK_MOVE` clicks with button `0..1` are accepted; `SWAP`, `CLONE`, `THROW`, `PICKUP_ALL`, `QUICK_CRAFT` and outside clicks are ignored.
- When opened from an Enchanting Table, each click also verifies the player is within `8` blocks, the chunk is loaded, `mayInteract` / world border pass, and the Enchanting Table is still in place.
- Action-bar overlays strip `§` formatting codes and control characters and clamp to `<= 120` Unicode code points.

## Verification Scope

Covered by `XpVaultGameTests` (5 `@GameTest` methods registered in `fabric-gametest` and `infinity-exclusive-gametests`):
1. Lossless XP round-trip conservation (levels `0, 1, 7, 15, 22, 30, 35` + partial bars), deposit/withdraw 1 level, disk reload persistence, and `50,000` cap clamping.
2. Survival/Hardcore realm isolation, Creative/Hub/Minigames/Adventure/Spectator/transition/stale-player refusals, and future `format = 2` / non-compound NBT preservation.
3. Bottle XP atomic crafting (missing, named, custom-data, oversized, `< 11` XP, full-inventory `NO_ROOM`, exact-fit single bottle, persistence).
4. Book extractor moving non-curse enchantments while retaining curses, hotbar preference, vault-first vs bar XP fallback, and refusing `convergence:*`, `CUSTOM_DATA`, curse-only, `ENCHANTED_BOOK`, stacked gear, non-plain/oversized books, and full inventory.
5. Menu security guards (sneak+empty-hands open, Polymer check, foreign click, blocked actions, cursor/icon theft, distance > 8, broken table, replaced connection, `/xpvault` command fallback, overlay sanitization).

Still pending: live Java, Bedrock/Geyser and iPad playtests.
