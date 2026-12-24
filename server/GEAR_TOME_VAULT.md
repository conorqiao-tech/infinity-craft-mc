# GearTomeVault — Enchantment Extraction & Book Transfer

A 100% server-side Vanilla+ utility that extracts enchantments from your held vanilla gear onto blank books via `/tome`. No client mod or resource pack is required; both Java and Bedrock/Geyser clients use the same guarded 27-slot Chest Menu and full short-command equivalents with tab-suggestions.

Source: [`GearTomeVault.java`](../java/src/main/java/dev/convergence/GearTomeVault.java). Tests: [`GearTomeVaultGameTests.java`](../java/src/gametest/java/dev/convergence/GearTomeVaultGameTests.java).

> **Validation status:** automated server-side Fabric GameTests in `GearTomeVaultGameTests` cover extraction mechanics, preview/confirm anti-dupe guards, Creative parity, and mode-keyed persistence. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending.**

## Two-Step Preview + Confirm Menu

Running bare `/tome` (or `/tome menu`) opens a guarded **27-slot Chest Menu** with:

- **Source gear preview** — the single-count vanilla item currently being extracted from.
- **Extraction summary / mode selector** — click in place to cycle between individual eligible enchantments or **Strip All** without closing or reopening the menu.
- **Output Enchanted Book preview** — displays the resulting vanilla Enchanted Book (`STORED_ENCHANTMENTS` + plain-text `LORE`).
- **Separate Confirm button**, plus **Cancel**, **Refresh**, and **Toggle ON/OFF** controls.

**Menu interaction rules:**
- Accepts **only `PICKUP` and `QUICK_MOVE` with an empty cursor**.
- Virtual menu theft guards explicitly reject `QUICK_CRAFT` (drag), `SWAP`, `CLONE`, `THROW`, `PICKUP_ALL` (double-click), invalid slots, and non-empty cursor clicks.
- Strictly validates owner, container, and active connection on every click, and resyncs full menu state after any refusal.
- Closing the menu or disconnecting cancels any pending preview cleanly.

## Commands

Every menu action has a Bedrock/Geyser-friendly command equivalent (with tab-suggestions where applicable):

| Command | Effect |
|---|---|
| `/tome` | Opens the guarded 27-slot GearTomeVault Chest Menu. |
| `/tome menu` | Opens the guarded 27-slot GearTomeVault Chest Menu. |
| `/tome help` | Shows the GearTomeVault help summary. |
| `/tome status` | Shows current `ON`/`OFF` state, pending preview status, and cooldown state. |
| `/tome stats` | Displays your saved GearTomeVault usage statistics for the active mode. |
| `/tome on` | Enables GearTomeVault (idempotent; skips no-op saves). |
| `/tome off` | Disables GearTomeVault across Survival, Hardcore, and Creative alike (idempotent; skips no-op saves). |
| `/tome toggle` | Toggles GearTomeVault `ON` or `OFF` for your player (`OFF` pauses extraction in all modes). |
| `/tome toggle on` | Alias for `/tome on` (idempotent; skips no-op saves). |
| `/tome toggle off` | Alias for `/tome off` (idempotent; skips no-op saves). |
| `/tome inspect` | Lists enchantments on the held item, curse flags, over-max-level warnings, and extraction XP costs. |
| `/tome preview [enchant\|strip]` | Creates or updates a pending preview for one enchantment or Strip All without executing immediately. |
| `/tome extract [enchant]` | Stages a two-step preview to extract the named (or first eligible) non-curse enchantment from the held gear onto 1 vanilla `minecraft:enchanted_book` (requires `/tome confirm` or `/tome cancel`). |
| `/tome strip` | Stages a two-step preview to strip all eligible non-curse enchantments from the held gear onto 1 combined vanilla `minecraft:enchanted_book` (curses remain on the gear; requires `/tome confirm` or `/tome cancel`). |
| `/tome confirm` | Re-validates and atomically executes the pending preview. |
| `/tome cancel` | Cancels any pending preview cleanly (idempotent; skips no-op saves). |

## Bedrock Lore Clarity & Text Accessibility

- **Plain-text `LORE` on books and previews:** extracted Enchanted Books and menu previews write plain-text enchantment names and levels into `DataComponents.LORE` alongside vanilla `STORED_ENCHANTMENTS`, without adding `CUSTOM_DATA`, so Bedrock/Geyser clients always see exact enchantments clearly.
- **Sanitization:** strips Minecraft `§.` formatting pairs, stray `§`, ISO control characters, Unicode `Character.FORMAT` code points, and Bedrock Private Use Area characters (`U+E000–U+F8FF`).
- **Accessible status & feedback:** uses explicit `ON`/`OFF` text with `·` separators (never color-only indicators) and caps action-bar overlays at `<= 120` Unicode code points.
- **Quiet & bounded refusals:** spectators receive a silent refusal (no messages), and refusal messages are rate-limited to at most `1/s`.

## Mechanics & Costs

- **Preserves gear metadata, enchantability & anvil work cost:** keeps durability (`DAMAGE`), custom name, armor trim, attributes, and anvil prior-work `REPAIR_COST` intact, and keeps `isEnchantable()` true for vanilla `AnvilMenu` reuse because GearTomeVault calls `set(DataComponents.ENCHANTMENTS, ...)` (never `remove`).
- **Curse protection:** enchantments in `EnchantmentTags.CURSE` (Curse of Binding and Curse of Vanishing) cannot be extracted and remain on the gear when non-curse enchantments are stripped.
- **Survival & Hardcore costs:**
  - Requires **1 plain vanilla blank `minecraft:book`** (no custom data, custom name, lore, or enchantments) in your main inventory (`0..35`) **per operation** — both `/tome extract [enchant]` and `/tome strip` consume 1 blank book and place the extracted non-curse enchantment(s) onto **1 vanilla `minecraft:enchanted_book`** (with `/tome strip` combining all extracted non-curse enchantments onto that single enchanted book).
  - Costs **`2 + enchant_level` XP levels** per extracted enchantment (summed across all stripped enchantments for Strip All).
  - Applies a **10-tick (`0.5s`) anti-spam cooldown** between extractions, tracked using overworld `getGameTime()`.
- **Creative parity:** Creative mode bypasses the XP cost, blank book requirement, and cooldown. It **still requires a free main-inventory slot (`0..35`) before any mutation** and never calls `Inventory.add()`, preventing Creative item deletion or loss.

## Anti-Dupe & Safety Rules

- **Simulated-copy atomic confirm & double-click protection:** at confirm time, GearTomeVault re-validates the source gear (exact item/component snapshot and `count == 1`), blank book availability, XP levels, and free main-inventory slot (`0..35`), then simulates the gear update, blank book consumption, output book placement, and NBT build on copied state before mutating live inventory, XP, and persistence atomically within 1 server tick with a single coherent `PlayerPersistence.save(player)` snapshot. Double-clicking Confirm is rejected with zero duplication or double-charging.
- **Strict item & enchantment validation:** accepts only single-count (`count == 1`) vanilla `minecraft:` gear. Refuses stacked gear, Convergence/custom items, `ServerMenu` navigators, `CreativeGearPicker` items, items with `CUSTOM_DATA`, books, and enchanted books. Requires every extracted enchantment to have registered `minecraft:` registry membership, vanilla `canEnchant` item support, mutual compatibility (`Enchantment.areCompatible`), vanilla max level (`<= getMaxLevel()`), and strict curse lock (refusing `EnchantmentTags.CURSE`).
- **Explicit dimension, mode & player checks:** requires an active, alive, non-spectator (silent refusal), **non-Adventure** player standing in a loaded chunk within the world border, with **no open container screen** (`InfinityJourney.emptyScreen`) when running non-menu commands. Enforces explicit dimension validation — Overworld/Nether/End for **Survival**, `convergence:hardcore` for **Hardcore**, and `convergence:creative` for **Creative**; unrecognized dimensions fail closed, and the player's exact `GameType` must agree with the active mode. When toggled `OFF`, extraction is paused across Survival, Hardcore, and Creative alike.

## Mode-Keyed Persistence

- Stored per player under `GameModes.state(player)` key `"gear_tome_vault_v1"` with strict `format = 1` (`IntTag`) validation.
- Holds a `"modes"` sub-compound keyed per mode (`SURVIVAL`, `HARDCORE`, `CREATIVE`), keeping settings, stats, and overworld `getGameTime()` cooldown timestamps isolated across modes.
- Unknown, future-format, or malformed NBT fails closed and is preserved untouched instead of being overwritten.
- State changes flush in a single `PlayerPersistence.save(player)` snapshot; idempotent `on`, `off`, and `cancel` calls skip no-op saves.

## Validation & Playtest Status

- **Automated server-side Fabric GameTests:** `GearTomeVaultGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) covers the two-step preview/confirm menu, command equivalents, `isEnchantable()` and `REPAIR_COST` preservation, curse and over-max-level refusals, Survival/Hardcore costs and cooldowns, Creative parity and free-slot checks, anti-dupe/atomic confirm and double-click protection, Bedrock lore/sanitizer rules, and `"gear_tome_vault_v1"` mode-keyed persistence.
- **Manual / live-client playtests (pending):** live **Java**, **Bedrock/Geyser**, and **iPad** client playtests have **not** been run yet. Treat menu click ergonomics, tab-completion UX, Bedrock lore rendering, and inventory sync feedback on real client devices as pending until tested live.
