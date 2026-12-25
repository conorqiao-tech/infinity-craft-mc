# GearTomeVault — Enchantment Extraction & Book Transfer

A 100% server-side Vanilla+ utility that extracts enchantments from your held vanilla gear onto blank books via `/tome`. No client mod or resource pack is required; both Java and Bedrock/Geyser clients use the same guarded 27-slot Chest Menu and full short-command equivalents with tab-suggestions.

Source: [`GearTomeVault.java`](../java/src/main/java/dev/convergence/GearTomeVault.java). Tests: [`GearTomeVaultGameTests.java`](../java/src/gametest/java/dev/convergence/GearTomeVaultGameTests.java).

> **Validation status:** automated server-side Fabric GameTests in `GearTomeVaultGameTests` cover extraction mechanics, preview/confirm anti-dupe guards, Creative parity, and mode-keyed persistence. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending.**

## Two-Step Preview + Confirm Menu

Running bare `/tome` (or `/tome menu`) opens a guarded **27-slot Chest Menu** with:

- **Source gear preview** — the single-count vanilla item currently being extracted from.
- **Extraction summary / mode selector** — click in place to cycle between individual eligible enchantments or **Strip All** without closing or reopening the menu.
- **Output Enchanted Book preview** — virtual preview icon showing the resulting `STORED_ENCHANTMENTS` with plain-text `LORE` for Bedrock/Geyser clarity (the actual delivered `minecraft:enchanted_book` carries pure vanilla `STORED_ENCHANTMENTS` with **no** static `LORE` and **no** `CUSTOM_DATA`).
- **Separate Confirm button**, plus **Cancel**, **Refresh**, and **Toggle ON/OFF** controls.

**Menu interaction rules:**
- Accepts **only `PICKUP` and `QUICK_MOVE` with an empty cursor**.
- Virtual menu theft guards explicitly reject `QUICK_CRAFT` (drag), `SWAP`, `CLONE`, `THROW`, `PICKUP_ALL` (double-click), invalid slots, and non-empty cursor clicks.
- Strictly validates owner, container, and active connection on every click, and resyncs full menu state after any refusal.
- A failed **Confirm** click inside the menu disarms Confirm until you explicitly click **Refresh** or **Mode**, preventing accidental extraction of swapped or unpreviewed items on touch double-taps.
- **Audio & visual cues:** plays a subtle vanilla page-turn sound when cycling extraction targets in the menu, and a subtle vanilla `ENCHANT` particle cue plus enchantment sound on confirmed extraction.
- **Preview lifecycle & origin isolation:** menu previews and command previews are strictly origin-isolated (a closed or failed menu preview cannot be executed via `/tome confirm`), a failed replacement `/tome preview`, `/tome extract`, or `/tome strip` invalidates any prior armed command preview, and previews are bound to the exact player entity (cleared on respawn, menu close, or disconnect).

## Commands

Every menu action has a Bedrock/Geyser-friendly command equivalent (with tab-suggestions where applicable):

| Command | Effect |
|---|---|
| `/tome` | Opens the guarded 27-slot GearTomeVault Chest Menu. |
| `/tome menu` | Opens the guarded 27-slot GearTomeVault Chest Menu. |
| `/tome help` | Shows the GearTomeVault help summary. |
| `/tome status` | Shows current `ON`/`OFF` state for the active mode, `preview pending` whenever a staged preview is active, and cooldown state. |
| `/tome stats` | Displays your saved GearTomeVault usage statistics for the active mode. |
| `/tome on` | Enables GearTomeVault for the **active mode** only (Survival, Hardcore, and Creative are stored independently; idempotent, skips no-op saves). Requires an empty screen or your own open `Gear Tome Vault` menu with an empty cursor (refreshing icons immediately). |
| `/tome off` | Disables GearTomeVault for the **active mode** only (Survival, Hardcore, and Creative are stored independently; idempotent, skips no-op saves). Requires an empty screen or your own open `Gear Tome Vault` menu with an empty cursor (refreshing icons immediately). |
| `/tome toggle` | Toggles GearTomeVault `ON` or `OFF` for the **active mode** only (`OFF` pauses extraction in that mode). Requires an empty screen or your own open `Gear Tome Vault` menu with an empty cursor (refreshing icons immediately). |
| `/tome toggle on` | Alias for `/tome on` for the **active mode** (idempotent; skips no-op saves). |
| `/tome toggle off` | Alias for `/tome off` for the **active mode** (idempotent; skips no-op saves). |
| `/tome inspect` | Lists enchantments on the held item, curse flags, over-max-level warnings, and extraction XP costs. |
| `/tome preview [enchant\|strip]` | Creates or updates a pending preview for one enchantment or Strip All without executing immediately (enforces the 10-tick cooldown upfront). |
| `/tome extract [enchant]` | Stages a two-step preview to extract the named (or first eligible) non-curse enchantment from the held gear onto 1 vanilla `minecraft:enchanted_book` (enforces the 10-tick cooldown upfront; requires `/tome confirm` or `/tome cancel`). |
| `/tome strip` | Stages a two-step preview to strip all eligible non-curse enchantments from the held gear onto 1 combined vanilla `minecraft:enchanted_book` (curses remain on the gear; enforces the 10-tick cooldown upfront; requires `/tome confirm` or `/tome cancel`). |
| `/tome confirm` | Re-validates the active command preview and commits it in-memory in the same tick with a single `PlayerPersistence.save(player)` snapshot. |
| `/tome cancel` | Cancels any pending preview cleanly (idempotent; skips no-op saves). |

## Bedrock Lore Clarity & Text Accessibility

- **Plain-text `LORE` on virtual preview icons only:** virtual menu preview icons (`PREVIEW_SOURCE_SLOT`, `PREVIEW_BOOK_SLOT`, `CONFIRM_SLOT`) write plain-text enchantment names and levels into `DataComponents.LORE` alongside vanilla `STORED_ENCHANTMENTS` (without `CUSTOM_DATA`) so Bedrock/Geyser clients always see exact enchantments clearly. The **actual delivered `minecraft:enchanted_book`** carries pure vanilla `DataComponents.STORED_ENCHANTMENTS` with **no static `LORE`** and **no `CUSTOM_DATA`**, preventing stale lore when combining books in a vanilla Anvil.
- **Sanitization:** strips Minecraft `§.` formatting pairs, stray `§`, ISO control characters, Unicode `Character.FORMAT` code points, and Bedrock Private Use Area characters (`U+E000–U+F8FF`).
- **Accessible status & feedback:** uses explicit `ON`/`OFF` text with `·` separators (never color-only indicators) and caps action-bar overlays at `<= 120` Unicode code points.
- **Quiet & bounded refusals:** spectators receive a silent refusal (no messages), and refusal messages are rate-limited to at most `1/s`.

## Mechanics & Costs

- **Preserves gear metadata, enchantability & anvil work cost:** keeps durability (`DAMAGE`), custom name, armor trim, attributes, and anvil prior-work `REPAIR_COST` intact, and keeps `isEnchantable()` true for vanilla `AnvilMenu` reuse because GearTomeVault calls `set(DataComponents.ENCHANTMENTS, ...)` (never `remove`).
- **Curse protection:** enchantments in `EnchantmentTags.CURSE` (Curse of Binding and Curse of Vanishing) cannot be extracted and remain on the gear when non-curse enchantments are stripped.
- **Survival & Hardcore costs:**
  - Requires **1 completely unmodified plain vanilla blank `minecraft:book`** (empty component patch — no `CUSTOM_DATA`, `ITEM_NAME`, `CUSTOM_NAME`, `LORE`, `CUSTOM_MODEL_DATA`, `ENCHANTMENT_GLINT_OVERRIDE`, `REPAIR_COST`, `RARITY`, or enchantments) in your main inventory (`0..35`) **per operation** — both `/tome extract [enchant]` and `/tome strip` consume 1 blank book and place the extracted non-curse enchantment(s) onto **1 vanilla `minecraft:enchanted_book`** (with `/tome strip` combining all extracted non-curse enchantments onto that single enchanted book).
  - Costs **`2 + enchant_level` XP levels** per extracted enchantment (summed across all stripped enchantments for Strip All).
  - Applies a **10-tick (`0.5s`) anti-spam cooldown**, tracked using overworld `getGameTime()` and enforced upfront on `/tome preview`, `/tome extract`, and `/tome strip` as well as on confirmation.
- **Creative parity:** Creative mode bypasses the XP cost, blank book requirement, and cooldown. It **still requires a free main-inventory slot (`0..35`) before any mutation** and never calls `Inventory.add()`, preventing Creative item deletion or loss.

## Anti-Dupe & Safety Rules

- **Simulated-copy same-tick commit & double-click protection:** at confirm time, GearTomeVault re-validates the source gear (exact item/component snapshot and `count == 1`), blank book availability, XP levels, and free main-inventory slot (`0..35`), then simulates the gear update, blank book consumption, output book placement, and NBT build on copied state before applying a **same-tick in-memory atomic commit** to live inventory, XP, and state, followed by a single coherent `PlayerPersistence.save(player)` snapshot. (This does not claim crash-transactional disk rollback, since vanilla's `PlayerDataStorage` save is `void`.) Double-clicking Confirm is rejected with zero duplication or double-charging.
- **Strict item & enchantment validation:** accepts only single-count (`count == 1`) vanilla `minecraft:` gear. Refuses stacked gear, Convergence/custom items, `ServerMenu` navigators, `CreativeGearPicker` items, items with `CUSTOM_DATA`, books, and enchanted books. Requires every extracted enchantment to have registered `minecraft:` registry membership, vanilla `canEnchant` item support, mutual compatibility (`Enchantment.areCompatible`), vanilla max level (`<= getMaxLevel()`), and strict curse lock (refusing `EnchantmentTags.CURSE`).
- **Explicit dimension, mode & player checks:** requires an active, alive, non-spectator (silent refusal), **non-Adventure** player standing in a loaded chunk within the world border, with **no open container screen** (`InfinityJourney.emptyScreen`) when running non-menu commands — except `/tome on`, `/tome off`, and `/tome toggle`, which also work inside your own open `Gear Tome Vault` menu with an empty cursor (refreshing icons immediately). Enforces explicit dimension validation — Overworld/Nether/End for **Survival**, `convergence:hardcore` for **Hardcore**, and `convergence:creative` for **Creative**; unrecognized dimensions fail closed, and the player's exact `GameType` must agree with the active mode. When toggled `OFF`, extraction is paused in that **active mode** only (each mode stores its own independent `ON`/`OFF` toggle).

## Mode-Keyed Persistence

- Stored per player under `GameModes.state(player)` key `"gear_tome_vault_v1"` with strict `format = 1` (`IntTag`) validation.
- Holds a `"modes"` sub-compound keyed per mode (`SURVIVAL`, `HARDCORE`, `CREATIVE`), keeping settings, stats, and overworld `getGameTime()` cooldown timestamps isolated across modes.
- Unknown, future-format, or malformed NBT fails closed and is preserved untouched instead of being overwritten.
- State changes flush in a single `PlayerPersistence.save(player)` snapshot; idempotent `on`, `off`, and `cancel` calls skip no-op saves.

## Validation & Playtest Status

- **Automated server-side Fabric GameTests:** `GearTomeVaultGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) covers the two-step preview/confirm menu, preview origin isolation and invalidation, command equivalents, `isEnchantable()` and `REPAIR_COST` preservation, curse and over-max-level refusals, Survival/Hardcore costs and cooldowns, Creative parity and free-slot checks, anti-dupe/same-tick commit and double-click protection, Bedrock preview-icon lore/sanitizer rules, and `"gear_tome_vault_v1"` mode-keyed persistence.
- **Manual / live-client playtests (pending):** live **Java**, **Bedrock/Geyser**, and **iPad** client playtests have **not** been run yet. Treat menu click ergonomics, tab-completion UX, Bedrock lore rendering, and inventory sync feedback on real client devices as pending until tested live.
