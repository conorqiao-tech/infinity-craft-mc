# StonecutterCraft — Portable Workshop & Exact-Yield Quick-Craft

A server-side Vanilla+ crafting workshop that gives both Java and Bedrock/Geyser players one-tap access to exact vanilla Stonecutter conversions and single-ingredient Crafting Table quick-pack, unpack, and plank recipes. Everything runs server-side using Minecraft's own live `RecipeManager`, vanilla items, and a guarded 27-slot chest screen—no client mod is required.

Source: [`StonecutterCraft.java`](../java/src/main/java/dev/convergence/StonecutterCraft.java). Tests: [`StonecutterCraftGameTests.java`](../java/src/gametest/java/dev/convergence/StonecutterCraftGameTests.java).

> **Testing status:** **live Java, Bedrock/Geyser, and iPad client playtests remain pending.** Only automated server-side GameTests and Python packaging unit tests are run on this branch; treat touch controls, in-place menu refreshes, and Bedrock/Geyser presentation as unverified on real devices until live client playtests complete.

## Target Platform

- **Server-side Vanilla+ Fabric:** Minecraft Java `26.4-snapshot-5`, Fabric Loader `0.20.1`, Fabric API `0.164.1+26.4`, Polymer `0.18.5-infinity-snapshot5`, Java `25`
- **Crossplay:** Bedrock/Geyser `2.11.3-b1248` compatible (command-first fallback and in-place 27-slot chest menu updates)

## Two Recipe Sources (Dynamic, Zero Hardcoded Yields)

**Zero yield tables are hardcoded.** Every ratio is read dynamically from the server's live `RecipeManager` at runtime and checked to ensure zero round-trip duplication loops. The workshop strictly separates and labels its two vanilla recipe sources everywhere in the menu and chat listings:

1. **Stonecutter recipes (`sc_*`, labeled `[Stonecutter]`):**
   - Loaded dynamically from `RecipeType.STONECUTTING`.
   - Uses exact vanilla stonecutter yields (for example, `1 stone -> 2 stone_slab`, `1 copper_block -> 4 cut_copper`).
2. **Crafting Table recipes (`ct_*`, labeled `[Crafting Table]`):**
   - Loaded dynamically from single-ingredient `RecipeType.CRAFTING` recipes (quick-pack, unpack, and plank conversions).
   - **Exact vanilla yields only:** `BAMBOO_BLOCK` / `STRIPPED_BAMBOO_BLOCK -> 2 BAMBOO_PLANKS` is a **Crafting Table** recipe with the exact vanilla **2-plank** yield (never 4, and never mislabeled as a Stonecutter recipe).
   - **No invented unpack recipes:** blocks such as `QUARTZ_BLOCK`, `CLAY`, `SNOW_BLOCK`, `GLOWSTONE`, `MELON`, `AMETHYST_BLOCK`, and `BAMBOO_BLOCK` are **not** unpackable back into raw pieces because vanilla's crafting registry has no such recipe.

## Commands (`/cutter`)

Every menu click action has an identical command fallback for Bedrock/Geyser and touch players:

| Command | Effect |
|---|---|
| `/cutter` | Opens the guarded 27-slot Workshop Menu. |
| `/cutter menu [hand\|stonecutter\|crafting]` | Opens the Workshop Menu directly on the chosen tab. |
| `/cutter list [hand\|stonecutter\|crafting] [page]` | Lists available recipes in chat with explicit `[Stonecutter]` and `[Crafting Table]` labels (Bedrock/Geyser-friendly). |
| `/cutter craft <recipe> [count]` | Performs atomic crafting (`1..64`, default `1`) matching every menu action. |
| `/cutter status` | Shows mode-keyed preferences (`ON`/`OFF` plain text) and craft counter. Reports `Locked (newer save)` on unknown future NBT. |
| `/cutter shortcut <on\|off\|status>` | Idempotently toggles or displays the Sneak + Right-Click Stonecutter shortcut. |
| `/cutter feedback <on\|off\|status>` | Idempotently toggles or displays action-bar craft confirmations. |
| `/cutter toggle <shortcut\|feedback>` | Convenience toggle alias for `shortcut` or `feedback`. |

## 27-Slot Workshop Menu & Stonecutter Shortcut

- **In-place icon updates:** switching tabs or pages updates icons inside the existing 27-slot chest menu instead of closing and reopening the screen, avoiding Bedrock/Geyser close/reopen churn.
- **Pinned recipe slots after crafting:** recipe slots stay **pinned in place** after crafting, toggles, or refusals—updating only `Ready: <n>x` counts until the player explicitly switches tabs or pages—preventing rapid double-clicks or iPad double-taps from accidentally triggering a substituted recipe.
- **Strict click rules:**
  - **Left-click (`PICKUP`):** crafts `1x`.
  - **Shift-click (`QUICK_MOVE`):** crafts a batch up to `8x`.
  - **Empty cursor required.**
  - Refuses `SWAP`, `THROW`, `CLONE`, `PICKUP_ALL`, and drag/outside actions; resends the menu state after every refusal.
- **Stonecutter shortcut:** when `shortcut` is `ON`, **Sneak + Right-Click** a placed vanilla Stonecutter with an **empty main hand** opens the Workshop Menu. Normal (non-sneak) clicks and clicks while holding any item pass through untouched to vanilla.

## Anti-Dupe, Anti-Loss, Mode Isolation & Persistence

- **Atomic 1-tick pre-validated swap:** output capacity across main inventory slots `0..35` is pre-validated before any mutation occurs. If the output cannot fit completely (for example, `64` logs -> `256` planks requires `4` slots), the craft is refused with **zero** inventory mutation and nothing drops on the ground.
- **Plain vanilla items only:** only unmodified `minecraft:` items within normal stack bounds (`1 <= count <= maxStackSize`) are accepted. Refuses `CUSTOM_DATA`, enchanted/renamed/modified components, `ServerMenu.navigator`, `CreativeGearPicker` items, and oversized stacks.
- **Safe mode & spatial guards:** requires the active current player, `ServerMenu.allowed(player)`, alive, non-spectator, matching mode and world (`GameModes.current(player) == GameModes.of(level)`), exact `GameType` agreement, explicit dimension-key validation (`minecraft:overworld` / `minecraft:the_nether` / `minecraft:the_end` for Survival, `convergence:hardcore` for Hardcore, `convergence:creative` for Creative), empty screen for opening, loaded chunks (`getChunkNow`), world bounds, world border, and `mayInteract` checks.
- **Mode-keyed persistence (`stonecutter_craft_v1`):**
  - Stored under `GameModes.state(player)` key `"stonecutter_craft_v1"` with `format = 1` (`IntTag`), per-mode `ByteTag` flags (`0`/`1`), and a non-negative `IntTag` craft counter.
  - Unknown, future-format (`format != 1`), or malformed NBT compounds **fail closed** (reported as `Locked (newer save)` in `/cutter status`) and remain byte-for-byte untouched.
  - No-op command calls skip `PlayerPersistence.save(player)`.
- **Crossplay text & anti-spam:**
  - Spectators receive no messages.
  - Refusal messages are rate-limited to at most **1 per second**.
  - Plain text labels (`ON` / `OFF`, `·`)—never relying on color alone.
  - Sanitizes all output by stripping `§.` pairs, stray `§`, ISO control characters, Unicode `Character.FORMAT` code points, and Bedrock PUA `U+E000–U+F8FF`.

## Verification

- **Server-side GameTests:** `StonecutterCraftGameTests` (registered in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests`).
- **Python packaging tests:** `tests/test_package_world_preservation.py`.
- **Pending:** live Java, Bedrock/Geyser, and iPad client playtests remain pending.
