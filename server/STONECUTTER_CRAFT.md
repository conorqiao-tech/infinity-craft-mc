# StonecutterCraft — Portable Workshop & Exact-Yield Quick-Craft

A server-side Vanilla+ crafting workshop that gives both Java and Bedrock/Geyser players one-tap access to exact vanilla Stonecutter conversions and single-ingredient Crafting Table quick-pack, unpack, and plank recipes. Everything runs server-side using Minecraft's own live `RecipeManager`, vanilla items, and a guarded 27-slot chest screen—no client mod is required.

Source: [`StonecutterCraft.java`](../java/src/main/java/dev/convergence/StonecutterCraft.java). Tests: [`StonecutterCraftGameTests.java`](../java/src/gametest/java/dev/convergence/StonecutterCraftGameTests.java).

> **Testing status:** **live Java, Bedrock/Geyser, and iPad client playtests remain pending.** Only automated server-side GameTests and Python packaging unit tests are run on this branch; treat touch controls, in-place menu refreshes, and Bedrock/Geyser presentation as unverified on real devices until live client playtests complete.

## Target Platform

- **Server-side Vanilla+ Fabric:** Minecraft Java `26.4-snapshot-5`, Fabric Loader `0.20.1`, Fabric API `0.164.1+26.4`, Polymer `0.18.5-infinity-snapshot5`, Java `25`
- **Crossplay:** Bedrock/Geyser `2.11.3-b1248` compatible (command-first fallback and in-place 27-slot chest menu updates)

## Two Recipe Sources (Dynamic, Zero Hardcoded Yields)

**Zero yield tables are hardcoded.** Every ratio is read dynamically from the server's live `RecipeManager` at runtime. Only `minecraft:`-namespace recipes with plain vanilla `minecraft:` items are exposed, and exact rational (`BigInteger`) strongly connected component (SCC) cycle pruning guarantees zero profitable cycles (`> 1`). At commit time, the original `ResourceKey<Recipe<?>>`, live recipe matching, empty crafting remainders, assembled output, and `GameRules.LIMITED_CRAFTING` authorization are all re-validated before anything mutates. The workshop strictly separates and labels its two vanilla recipe sources everywhere in the menu and chat listings:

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
| `/cutter help` | Shows a concise plain-text summary of `/cutter` commands and both recipe sources. |

## 27-Slot Workshop Menu & Stonecutter Shortcut

- **In-place icon updates & clear source badges:** switching tabs or pages updates icons inside the existing 27-slot chest menu instead of closing and reopening the screen, avoiding Bedrock/Geyser close/reopen churn. Each recipe item displays explicit `[Stonecutter]` or `[Crafting Table]` badge lines in its lore so the vanilla source is unmistakable.
- **Pinned recipe slots after crafting:** recipe slots stay **pinned in place** after crafting, toggles, or refusals—updating only `Ready: <n>x` counts until the player explicitly switches tabs or pages—preventing rapid double-clicks or iPad double-taps from accidentally triggering a substituted recipe.
- **Strict click, two-tap confirmation & cursor rules:**
  - **Two-tap armed confirmation (`CutterMenu`):** recipe slots accept left-click (`button == 0`) with an **armed-then-confirm** flow bound to `(slot, recipeId, quantity, viewRevision)`. The first tap arms and highlights the slot with exact cost, output, and shortage lore; the second tap executes the craft. Switching tabs, changing pages, or cycling batch mode increments `viewRevision` and disarms so delayed taps never consume the wrong ingredient.
  - **Left-click (`PICKUP`):** arms/confirms crafting the selected batch size (`1x` by default, or up to `8x` / `64x` after cycling slot `22`).
  - **Shift-click (`QUICK_MOVE`):** crafts a batch up to `8x`.
  - **Touch-friendly batch-mode button (slot `22`):** `Batch: 1x / 8x / 64x · Tap to Cycle` lets Bedrock/iPad touch players without shift-click craft up to `8x` or `64x` in a single confirmed tap (`PICKUP`). Use `/cutter craft <recipe> <count>` as the command equivalent.
  - **Disabled navigation buttons:** Prev/Next buttons at page boundaries are inert no-ops.
  - **Empty cursor required** across both menu clicks and command crafting paths.
  - Refuses `SWAP`, `THROW`, `CLONE`, `PICKUP_ALL`, and drag/outside actions, calling `resetQuickCraft()` and sending a full remote state resync after every refusal.
- **Actor-only sound feedback:** plays a subtle vanilla stonecutter sound (`UI_STONECUTTER_TAKE_RESULT`) via an actor-only sound packet on successful crafts when `feedback` is `ON`, so nearby Spectators and other players stay silent. Refusals stay silent as well.
- **Stonecutter shortcut:** when `shortcut` is `ON`, **Sneak + Right-Click** a placed vanilla Stonecutter with **both main hand and off-hand empty** opens the Workshop Menu, so off-hand torches or blocks never trigger accidental placement as the menu opens. Normal (non-sneak) clicks and clicks while holding any item in either hand pass through untouched to vanilla.

## Anti-Dupe, Anti-Loss, Mode Isolation & Persistence

- **Atomic 1-tick pre-validated swap:** output capacity across main inventory slots `0..35` is pre-validated before any mutation occurs. If the output cannot fit completely (for example, `64` logs -> `256` planks requires `4` slots), the craft is refused with **zero** inventory mutation and nothing drops on the ground.
- **Plain vanilla items only:** only unmodified `minecraft:` items within normal stack bounds (`1 <= count <= maxStackSize`) are accepted. Refuses `CUSTOM_DATA`, enchanted/renamed/modified components, `ServerMenu.navigator`, `CreativeGearPicker` items, and oversized stacks.
- **Safe mode & spatial guards:** spatial checks (`isInWorldBounds`, `getChunkNow`, `WorldBorder`), `ServerMenu.allowed(player)`, active current-player identity, alive, non-spectator, matching mode and world (`GameModes.current(player) == GameModes.of(level)`), exact `GameType` agreement, and explicit dimension-key validation (`minecraft:overworld` / `minecraft:the_nether` / `minecraft:the_end` for Survival, `convergence:hardcore` for Hardcore, `convergence:creative` for Creative) apply across **all** `/cutter` commands (including `/cutter status`, `/cutter list`, and `/cutter help`) and menu clicks, not just placed Stonecutter shortcuts. Opening the menu additionally requires an empty screen, and block shortcuts also check `mayInteract`.
- **Mode-keyed persistence (`stonecutter_craft_v1`):**
  - Stored under `GameModes.state(player)` key `"stonecutter_craft_v1"` with a strict key allowlist: top-level `{format, modes}` (`format = 1` as `IntTag`), supported mode keys `{survival, hardcore, creative}`, and per-mode `{shortcut, feedback, crafts}` (`ByteTag` `0`/`1` flags plus a non-negative 64-bit `LongTag` craft counter; legacy non-negative `IntTag` counters are accepted on read).
  - Any unknown key, mode, type, or future/malformed format (`format != 1`) **fails closed** (reported as `Locked (newer save)` in `/cutter status`) and remains byte-for-byte untouched.
  - No-op command calls skip `PlayerPersistence.save(player)`.
- **Crossplay text & anti-spam:**
  - Spectators receive no messages or sound cues.
  - Refusal messages use a wrap-safe `1/s` cooldown that is preserved across rapid reconnects.
  - Plain text labels (`ON` / `OFF`, `·`)—never relying on color alone.
  - Sanitizes all output by stripping `§.` pairs, stray `§`, ISO control characters, Unicode `Character.FORMAT` code points, and Bedrock PUA `U+E000–U+F8FF`.

## Verification

- **Server-side GameTests:** `StonecutterCraftGameTests` (registered in both `entrypoints.fabric-gametest` and `custom.infinity-exclusive-gametests`).
- **Python packaging tests:** `tests/test_package_world_preservation.py`.
- **Pending:** live Java, Bedrock/Geyser, and iPad client playtests remain pending.
