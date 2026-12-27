# QoLPolishPack — PR #295 Polish Fixes & `/qolpanel` Crossplay Status Hub

Server-side quality-of-life polish package combining two targeted PR `#295` UX fixes ([`BountyBoard.java`](../java/src/main/java/dev/convergence/BountyBoard.java) and [`EnderPouch.java`](../java/src/main/java/dev/convergence/EnderPouch.java)) with **`QoLPolishPack`**, a read-only crossplay status and compact-view hub covering all **9** shipped QoL mods via a guarded 27-slot vanilla chest menu and Bedrock/iPad-friendly text commands. No client mod is required; zero mixins are used.

- Sources: [`QoLPolishPack.java`](../java/src/main/java/dev/convergence/QoLPolishPack.java), [`BountyBoard.java`](../java/src/main/java/dev/convergence/BountyBoard.java), [`EnderPouch.java`](../java/src/main/java/dev/convergence/EnderPouch.java)
- Tests: [`QoLPolishPackGameTests.java`](../java/src/gametest/java/dev/convergence/QoLPolishPackGameTests.java), [`BountyBoardGameTests.java`](../java/src/gametest/java/dev/convergence/BountyBoardGameTests.java), [`EnderPouchGameTests.java`](../java/src/gametest/java/dev/convergence/EnderPouchGameTests.java)

> **Testing status:** automated headless Fabric GameTests and packaging tests only so far. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending.** Treat real-client chest-screen touch ergonomics, Bedrock controller icon stripping, and latency feel as **unverified** until checked on live devices.

---

## Part 1 — PR #295 Polish Fixes

Two small polish issues documented after PR `#295` are fixed directly in their owning modules without altering persistence schemas or gameplay balance:

### 1. `BountyBoard` — Clock Tooltip `allComplete` Precedence

- In the 27-slot Bounty Board menu (`REROLL_SLOT` Clock icon), `allComplete` now takes precedence over the reroll cooldown in **both the item title and lore** (and suppresses the ready glint whenever `allComplete` is true or cooldown remains).
- Whenever all 3 contracts are complete, the Clock displays:
  - **Title:** `Reroll Contracts (Claim First)`
  - **Lore:** `Claim completed contracts before rerolling.`
- This holds even while the 5-minute (`6000`-tick) reroll cooldown is active, keeping the chest tooltip consistent with `/bounty status` and `/bounty reroll` (which refuses rerolling while all 3 contracts are complete without consuming cooldown).
- If the 5-minute reroll cooldown expires while the Bounty Board chest menu stays open, clicking the stale cooling-down Clock **refreshes it to Ready first** instead of firing an unexpected reroll.

### 2. `EnderPouch` — `returnCarriedToInventory` Merge Priority

- When closing the Ender Pouch with an item still on the cursor, `returnCarriedToInventory` now follows a vanilla-friendly fill order while staying Creative-overflow safe and dupe-free:
  1. **Merge pass (matching partial stacks only):** checks the **selected hotbar slot** first, then **offhand (slot `40`)**, then remaining main inventory slots **`0..35`**.
  2. **Empty-slot pass:** scans **only main inventory slots `0..35`** — never auto-filling an empty offhand slot.
- Never calls `Inventory.add()` (which silently deletes overflow when `hasInfiniteMaterials()` is true in Creative). Any remainder that does not fit stays on the cursor for vanilla drop handling, and updated slot packets are sent to the active connection.
- **Fatal-death closure (`keepInventory` parity):** closing the pouch on fatal death settles any cursor-carried item cleanly respecting `keepInventory` — dropping it at the death location when `keepInventory=false` (so it is never stranded in the dead player's inventory), and returning/dropping overflow when `keepInventory=true`.
- **Vanilla Creative pickup boundary:** `EnderPouch` preserves Creative overflow at closure by dropping the remainder cleanly instead of calling `Inventory.add()`; any subsequent pickup of that dropped entity after vanilla's 40-tick pickup delay still follows vanilla Creative `Inventory.add()` rules.

---

## Part 2 — `QoLPolishPack` (`/qolpanel`)

### Why `/qolpanel` Instead of `/qol`

`CommunityEssentials` already registers and owns `/qol` (for toggling `harvest`, `doors`, and `death_coords`). To avoid any command collision while leaving `CommunityEssentials.java` completely untouched, `QoLPolishPack` registers **`/qolpanel`**.

### Commands

| Command | Effect |
|---|---|
| `/qolpanel` | Opens the guarded 27-slot **QoL Panel** chest menu (same as `/qolpanel open`). |
| `/qolpanel open` | Opens the guarded 27-slot **QoL Panel** chest menu (requires no other open screen and an empty cursor). |
| `/qolpanel text` | Bedrock/iPad-friendly text fallback printing concise grouped status lines for all 9 shipped QoL mods (read-only, zero saves). |
| `/qolpanel status` | Read-only grouped status summary (performs **zero** saves; shows current view preference and per-mod states). |
| `/qolpanel summary` | Crossplay alias of `/qolpanel text` and `/qolpanel status` (concise grouped lines for phone/tablet readability; read-only, zero saves). |
| `/qolpanel compact [on\|off]` | Toggles or explicitly sets the per-mode compact/detailed view preference (`compact = 0` detailed, `1` compact). |
| `/qolpanel help` | Displays concise command usage (listing `/qolpanel summary`) and explicitly notes that `/qol` belongs to `CommunityEssentials`. |

### Guarded 27-Slot Chest Menu

The chest menu provides a **read-only status overview** for all 9 shipped QoL mods, a **compact/detailed view preference toggle**, and clean text-fallback hints for Bedrock/iPad clients:

- **In-place icon updates:** toggling the compact/detailed view updates menu icons **in place** rather than closing and reopening the screen, improving reliability on Bedrock/Geyser clients.
- **Saved preference vs. live availability:** feature cards distinguish saved preferences from current operational availability (for example, `ON · Paused here`, `ON · Combat locked`, and `DisplayCraft` `Hide frames: Java only`).
- **Clickable Guide book & last-action display:** the Guide book icon is clickable and displays the last action directly inside the chest menu.
- **Subtle vanilla audio feedback:** plays subtle vanilla UI sounds on menu open, interactive clicks, and compact-view state changes (**strictly silent for Spectators**; **zero** saves on menu open or read-only clicks).
- **Strict click guards:** accepts only `PICKUP` and `QUICK_MOVE` clicks with an **empty cursor** from the exact opening player on the same connection, dimension, mode, and opening native `GameType` (the menu `Handler` captures the opening `GameType` and closes if it changes). Foreign clicks, `SWAP`, `CLONE`, `THROW`, `PICKUP_ALL`, `QUICK_CRAFT`, outside clicks, cursor clicks, and icon theft are blocked and resynced.
- **No mutation of other mods:** clicking a mod card only reports status or directs you to that mod's own command; `QoLPolishPack` never writes to any other mod's NBT compound.
- **Crossplay text equivalent:** the Text Summary button mirrors `/qolpanel text`, `/qolpanel status`, and `/qolpanel summary`, outputting concise grouped lines for phone/tablet readability (read-only, zero saves).

### Shipped QoL Mods Summarized by `/qolpanel`

| Mod | Command(s) | `GameModes.state(player)` NBT Key | Shipped Default | Summary |
|---|---|---|---|---|
| `WorldInspect` | `/inspect [on\|off\|now]` | `world_inspect_v1` (`format = 1`, `enabled`) | **OFF** | Read-only server-side block and entity inspector HUD plus one-shot `/inspect now`. |
| `AutoToolSwap` | `/autotool [on\|off\|status\|protect <on\|off>]` | `auto_tool_swap_v1` (`format = 1`, `enabled`, `protect_durability`) | Main **OFF**; `protect_durability` **ON** | Automatic hotbar tool switching on block punch in Survival/Hardcore with low-durability protection. |
| `CropHarvesterHoe` | `/scythe [on\|off\|status]` | `scythe_harvest_v1` (`format = 1`, `enabled`) | **ON** | Sneak + right-click with a hoe to harvest and replant mature crops in a 3×3 or 5×5 area. |
| `EnderPouch` | `/echest [on\|off\|status]` | `ender_pouch_v1` (`format = 1`, `enabled`) | **ON** | Portable 27-slot vanilla Ender Chest access via Sneak + right-click or `/echest` with cooldown and combat lock. |
| `ItemMagnet` | `/magnet [on\|off\|status\|range <3..8>\|mode <all\|xp_only>]` | `item_magnet_v1` (`format = 1`, `enabled`, `range`, `mode`) | **OFF** (`range = 6`, `mode = "all"`) | Opt-in item and XP orb puller with LOS checks, speed clamp, and auto-pause while sneaking. |
| `BountyBoard` | `/bounty [status\|claim\|reroll]` | `bounty_board_v1` (`format = 1`, `survival`, `hardcore`) | Always active in Survival/Hardcore (no toggle) | Personal Slayer, Miner, and Harvester contracts with 27-slot chest menu and Emerald + XP rewards. |
| `CommunityEssentials` | `/sort [chest]`, `/quickstack`, `/coords [death\|share]`, `/qol [<harvest\|doors\|death_coords> <on\|off>]` | `community_essentials_v1` (`format = 1`, `harvest`, `doors`, `death_coords`, `death_*`) | `harvest`, `doors`, `death_coords` all **ON** | Sorting, quick-stack, coordinates/death-coords, 1×1 harvest, paired double doors; **owns `/qol`**. |
| `TradeCycle` | `/rerolltrade [on\|off\|status]` | `villager_cycle_v1` (`format = 1`, `enabled`) | **ON** | Rerolls unlocked Novice Villager trades via Sneak + right-click with a plain Emerald or `/rerolltrade`. |
| `DisplayCraft` | `/display [help\|arms\|plate\|invisible\|wax\|unwax\|reveal\|pose [list\|next\|<name>]]` | *(none — entity tags: `display_craft_waxed`, `display_craft_hidden`, `display_craft_pose:<id>`)* | Always active in Survival/Hardcore/Creative (no toggle) | Item Frame waxing/invisibility/reveal and Armor Stand arms/plate/9-pose customization. |

*(For mods with player-state defaults that fail closed on unrecognized NBT formats — such as `CropHarvesterHoe`, `EnderPouch`, `CommunityEssentials`, and `TradeCycle` — `/qolpanel` reports the locked save state without altering the underlying data.)*

---

## Persistence & Forward Compatibility

- **Mode-keyed preferences:** saved under `GameModes.state(player)` key **`"qol_polish_pack_v1"`**, keeping preferences isolated per `GameModes.Mode` (**`Survival`**, **`Hardcore`**, **`Creative`**, **`Hub`**, **`Minigames`**, and **`Adventure`**).
- **Strict nested schema:**
  - `format`: `IntTag` (`1`)
  - `<mode>` (lowercase mode key, e.g., `survival`, `hardcore`, `creative`, `hub`, `minigames`, `adventure`): nested `CompoundTag` containing:
    - `compact`: strict `ByteTag` (`0` = detailed, `1` = compact)
- **Copy-on-write staging & atomic commit:** updates to `"qol_polish_pack_v1"` stage changes on **copy-on-write copies** of the compound and nested mode sub-compound rather than mutating live `GameModes.state(player)` tags in place, then commit the staged tag in a **single atomic write followed by one `PlayerPersistence.save(player)`** call.
- **Zero wasted writes:** no-op preference updates (setting `compact` to its current value) skip NBT mutation and saving entirely; read-only calls (`/qolpanel status`, `/qolpanel text`, `/qolpanel summary`, opening the menu) perform **zero** saves.
- **Fail-closed own NBT preservation:** if `"qol_polish_pack_v1"` contains an unknown/future `format`, wrong tag types, malformed fields, or empty mode sub-compounds (e.g., `{format:1, survival:{}}`), `QoLPolishPack` fails closed and preserves the compound **byte-for-byte untouched** rather than overwriting it.
- **Read-only foreign NBT preservation:** `QoLPolishPack` only inspects other mods' NBT compounds read-only. Any unreadable, unknown, or newer-version foreign NBT compound is displayed as **`"Locked (newer save)"`** and remains **byte-for-byte untouched**.

---

## Accessibility, Sanitization & Safety Guards

- **Text sanitization:** strips Minecraft formatting pairs (`§.`), stray `§`, ISO control characters (`Character.isISOControl`), Unicode `Character.FORMAT` code points (bidi/zero-width), **and** Private Use Area code points **`U+E000–U+F8FF`** (Bedrock controller icons).
- **Clear non-color-only formatting:** uses explicit **`ON`** / **`OFF`** labels (never color alone) and plain text separated with **`·`**.
- **Bounded overlays:** action-bar overlays are capped at **`<= 120` Unicode code points** without splitting UTF-16 surrogate pairs.
- **Eligibility & mode/screen guards:** wraps `GameModes.current(player)` safely (and `safeMode` rejects present non-string `"active"` tags), checks active current session (`isCurrentPlayer`), `ServerMenu.allowed(player)`, alive, non-spectator, exact `(GameModes.Mode, GameType)` pairing (**`SURVIVAL` / `HARDCORE`** require `GameType.SURVIVAL`, **`CREATIVE`** requires `GameType.CREATIVE`, and **`HUB` / `ADVENTURE` / `MINIGAMES`** require `GameType.ADVENTURE`), explicit dimension-key agreement (`Level.OVERWORLD`/`NETHER`/`END` for `SURVIVAL`; `convergence:<mode>` for custom modes, guarding against `GameModes.of(level)`'s default Survival fallback on unrecognized dimensions), and `emptyScreen` when opening the chest menu or mutating preferences via command (`/qolpanel compact`). Open chest menu `Handler` instances also capture the opening native `GameType` and close immediately if it changes.
- **Spectator silence:** Spectators are refused silently and receive **zero** feedback (no chat messages, no action-bar overlays, and no audio cues).
- **Refusal rate limiting:** refusal messages are rate-limited to at most **`1` per second (`20` ticks)** per player using overworld game time (`long`). Active cooldown entries **persist across immediate reconnects** — disconnect cleanup and map-capacity management prune only expired entries rather than wiping active entries on disconnect or cap.
- **Zero mixins:** implemented purely with Fabric events, Brigadier commands, vanilla chest menus, and server-side Polymer-safe item components.

---

## Verification

- Registered `QoLPolishPack.register();` additively in [`Convergence.java`](../java/src/main/java/dev/convergence/Convergence.java) immediately after `ItemMagnet.register();`.
- Registered `dev.convergence.QoLPolishPackGameTests` in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests` in [`fabric.mod.json`](../java/src/gametest/resources/fabric.mod.json).
- Added `QOL_POLISH_PACK.md` to [`tools/package_crossplay.py`](../tools/package_crossplay.py) alongside the existing QoL documentation.
- Packaging test suite: `python3 -m unittest tests/test_package_world_preservation.py`.

**Pending:** live Java, Bedrock/Geyser, and iPad client playtests.
