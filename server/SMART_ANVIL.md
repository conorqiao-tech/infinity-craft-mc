# Smart Anvil — Anvil Restoration & Fair Repair/Rename Forge

Server-side Vanilla+ anvil restoration and fair material repair/rename system for InfinityCraft MC. Runs on the Fabric server using vanilla blocks, chest screens, sounds, particles, overlays, and commands so **Java** and **Bedrock (Geyser)** players share the same experience without any client mod.

> **Testing status:** automated headless Java GameTests pass on the server. Live Java, Bedrock/Geyser, and iPad touch-screen verification has not yet been run; treat live client UI/touch parity as **unverified** until tested on a real device.

Source: [`SmartAnvil.java`](../java/src/main/java/dev/convergence/SmartAnvil.java). Tests: [`SmartAnvilGameTests.java`](../java/src/gametest/java/dev/convergence/SmartAnvilGameTests.java).

---

## 1. World Anvil Restoration (Iron Block)

Repair placed damaged anvils directly in the world without breaking them:

- **How to use:** **Sneak + Right-Click** (main hand) on a placed `CHIPPED_ANVIL` or `DAMAGED_ANVIL` while holding a plain `minecraft:iron_block`.
- **Progression:** `DAMAGED_ANVIL` → `CHIPPED_ANVIL` → `ANVIL`, preserving the exact `AnvilBlock.FACING` direction.
- **Cost & feedback:** Consumes `1` Iron Block outside Creative, plays `SoundEvents.ANVIL_USE`, spawns `HAPPY_VILLAGER` particles, and shows a hotbar overlay.
- **Refusals (passes through cleanly):**
  - Non-sneak clicks (opens the normal anvil screen).
  - Undamaged `Blocks.ANVIL`.
  - Named, custom-data, server (`convergence:*`), navigator, or oversized (`count > maxStackSize`) iron blocks.
  - Spectators, `GameType.ADVENTURE`, Hub/Minigames, mismatched mode/world, unloaded chunks, outside world border, or lacking `mayInteract` permission.

---

## 2. Fair Material Repair & Clean Rename Forge

No **"Too Expensive!"** cap. Repair and rename single vanilla items directly with flat XP point costs:

### Commands
- `/repair` — Opens the guarded 27-slot **Smart Anvil** Chest Menu.
- `/repair item` — Repairs your held main-hand item (`+33%` max durability) using `1` plain matching repair ingredient and `5` XP points.
- `/repair cost` — Displays flat repair/rename costs, your current XP points, and held-item inspection status.
- `/repair rename <text>` — Renames your held main-hand single vanilla item for `7` XP points after sanitizing text (`1–32` Unicode code points).

### Material Repair Rules
- **Eligibility:** **Survival** and **Hardcore** players in their matching world (alive, non-spectator, non-Adventure, non-Creative, passing `ServerMenu.allowed` and active player-list identity).
- **Target item:** Selected hotbar slot (`mainHand`) must hold a **single** (`count == 1`) damaged vanilla item (`minecraft:*`, `!Convergence.custom`, no `CUSTOM_DATA`, not `ServerMenu` navigator) that has `DataComponents.REPAIRABLE`.
- **Repair amount:** `max(1, ceil(maxDamage / 3.0))` durability restored (`+33%`), capped at full durability.
- **Preservation:** Keeps all enchantments (`ENCHANTMENTS`), armor trims (`TRIM`), custom name (`CUSTOM_NAME`), and other components intact; only lowers `DAMAGE`.
- **Atomic inventory & XP check:** Snapshots main inventory (`0–35`), rejects any oversized stack (`count > maxStackSize`) of the held item or any matching repair material before mutating anything, consumes `1` plain (`getComponentsPatch().isEmpty()`) matching `Repairable.isValidRepairItem` ingredient (smallest stack first), and deducts `5` XP points using exact integer arithmetic matching `Player.getXpNeededForNextLevel()` with zero floating-point drift.

### Clean Rename Rules
- **Target item:** Any single (`count == 1`) vanilla item (`minecraft:*`, `!Convergence.custom`, no `CUSTOM_DATA`, not `ServerMenu` navigator).
- **Cost:** `7` XP points (exact integer deduction).
- **Sanitization:** Strips `§.` formatting pairs, stray `§`, C0/C1 control characters, zero-width & bidi override characters, and line/paragraph separators, then trims whitespace without splitting surrogate pairs (emojis such as `🔥` or `⚔️` stay intact). Rejects names outside `1–32` Unicode code points (including empty-after-sanitization).

### Guarded 27-Slot Chest Menu (`/repair`)
- Shows:
  - Slot `4`: **Smart Anvil** guide
  - Slot `11`: **Held Item Preview** (sanitized display name, durability, and readiness status)
  - Slot `13`: **Material Repair (+33%)** action button
  - Slot `15`: **Cost & Forge Stats** (costs, current XP, saved repairs/renames counters)
  - Slot `22`: **Close**
- **Screen guards:** Accepts only `PICKUP` / `QUICK_MOVE` clicks with button `0` or `1` and an empty cursor from the exact owning player on the same connection, mode, and world. Foreign clicks, `SWAP`, `THROW`, `CLONE`, `QUICK_CRAFT` (drag), `PICKUP_ALL`, and icon theft are blocked. Automatically closes on mode change or death.

---

## 3. Persistence & Safety

- **Per-player NBT (`smart_anvil_v1`, `format = 1`):** Saved in `GameModes.state(player)` via `PlayerPersistence.save(player)`, tracking `repairs` and `renames` counts.
- **Forward compatibility:** Unknown or future-format `smart_anvil_v1` compounds (for example `format != 1`) are preserved untouched rather than overwritten.
- **Action-bar safety:** All action-bar overlays are sanitized and bounded to `<= 120` Unicode code points without splitting surrogate pairs.

---

## Verification

GameTests in `SmartAnvilGameTests` verify:
1. Sneak + plain `IRON_BLOCK` restores `DAMAGED_ANVIL -> CHIPPED_ANVIL -> ANVIL` while preserving `AnvilBlock.FACING` and consuming 1 Iron Block; refuses undamaged `ANVIL`, named/custom-data/oversized Iron Block, and non-sneak pass-through.
2. Material repair (`+33%`) with `DataComponents.REPAIRABLE` + `5` XP preserves enchantments, armor trims, and custom name; rejects `convergence:*`, `CUSTOM_DATA`, full durability, missing XP, wrong ingredient, and oversized (`65`) ingredient stacks with zero loss.
3. `/repair rename` strips `§`, control, zero-width, and bidi characters, preserves emojis without splitting surrogates, deducts exact `7` XP without rounding drift, and rejects empty-after-sanitize, `>32` code points, `convergence:*`, `CUSTOM_DATA`, and stacked items.
4. Chest Menu security guards (foreign click, cursor, drag, swap, throw, icon theft blocked, mode-change/death auto-close) and `/repair cost` & `/repair item` commands.
5. Disk reload persistence of `repairs`/`renames` counters, preservation of unknown future `format` NBT, and Creative/Adventure/wrong-mode/stale-player refusals.
