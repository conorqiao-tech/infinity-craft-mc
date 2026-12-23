# AutoToolSwap — Server-Side Automatic Hotbar Tool Switcher

Opt-in, server-side automatic hotbar tool switching that works for both Java and Bedrock (Geyser) players with no client mod required. When enabled, punching a block in Survival or Hardcore switches your selected hotbar slot (`0..8`) to the best eligible tool and synchronizes the slot immediately with `ClientboundSetHeldSlotPacket`. Source: [`AutoToolSwap.java`](../java/src/main/java/dev/convergence/AutoToolSwap.java). Tests: [`AutoToolSwapGameTests.java`](../java/src/gametest/java/dev/convergence/AutoToolSwapGameTests.java).

> **Testing status:** automated native GameTests pass on the server (including outbound `ClientboundSetHeldSlotPacket` wire verification). Live Java, Bedrock/Geyser, and iPad touch-client playtests have not been run yet; treat live client feel and touch hotbar latency as **unverified** until checked on real devices.

## Commands

AutoToolSwap is **OFF by default** (opt-in) and **durability protection is ON by default** (`<= 2` uses remaining). Settings persist per player in `GameModes.state(player)` under `auto_tool_swap_v1` (`format = 1`).

| Command | Action |
|---|---|
| `/autotool` | Toggle AutoTool ON or OFF |
| `/autotool on` | Enable automatic hotbar tool switching |
| `/autotool off` | Disable automatic hotbar tool switching |
| `/autotool status` | Show current AutoTool and durability protection settings |
| `/autotool protect on` | Skip damageable tools with `<= 2` uses left (and swap away if holding one) |
| `/autotool protect off` | Allow selecting tools regardless of low remaining durability |

## Selection & Safety Rules

- **Attack-block hook (never blocks mining):** runs on Fabric's `AttackBlockCallback.EVENT` for main-hand attacks and always returns `InteractionResult.PASS` so vanilla block breaking proceeds immediately with the chosen tool.
- **Eligibility gates:** active only when enabled, for the current connected player (`ServerMenu.allowed`), alive, non-spectator, native `GameType.SURVIVAL`, in `SURVIVAL` or `HARDCORE` matching the current world (`GameModes.current == GameModes.of(level)`), with no open screen or cursor item (`InfinityJourney.emptyScreen`), inside loaded chunks, world border, interaction reach, and `level.mayInteract`. Creative, Adventure, Hub, and Minigames are skipped.
- **Hotbar-only (`0..8`):** never reads, moves, or mutates main inventory slots `9..35`, armor slots, or the offhand.
- **Item protection:** never swaps away from — and never selects — `convergence:*` items, the `ServerMenu` navigator compass, `CreativeGearPicker`, or any item carrying `DataComponents.CUSTOM_DATA`. Oversized stacks (`count != 1` or `count > maxStackSize`) are ignored.
- **Genuine tools only:** candidate stacks must carry `DataComponents.TOOL` (`pickaxe`, `axe`, `shovel`, `hoe`, `shears`, `sword` for cobwebs, etc.). Non-tool items (blocks, food, etc.) are never selected.
- **Instant-break and unbreakable blocks ignored:** air, `0`-hardness blocks (grass, flowers, torches, etc.), and negative-hardness blocks (bedrock) never trigger a swap.
- **Scoring & determinism:** scores each tool by `(isCorrectToolForDrops ? 1_000_000.0 : 0.0) + effectiveSpeed` (accounting for Efficiency). Only swaps if a candidate strictly beats the currently held item, or if the currently held tool is excluded by durability protection and a healthy replacement exists that preserves drops. Ties break by higher remaining durability, then lower hotbar slot index (`0..8`).
- **Durability protection:** when `protect_durability` is ON, damageable tools with `<= 2` uses remaining are skipped; if you are holding an endangered tool, AutoTool switches to the best healthy drop-preserving tool in your hotbar.
- **Sanitized notices:** displays a throttled (0.5s cooldown) action-bar notice (`AutoTool • Switched to <Tool>`) stripped of formatting/control/bidi characters and capped at `<= 120` Unicode code points.
- **Forward-compatible persistence:** unknown future `format` versions or malformed NBT fields under `auto_tool_swap_v1` fail closed (`enabled = false`, `protect_durability = true`) and are preserved untouched rather than overwritten.

## Verification

`AutoToolSwapGameTests` (registered in both `fabric-gametest` and `infinity-exclusive-gametests`) runs five native connected-session GameTests covering:

1. Stone -> Pickaxe, Oak Log -> Axe, Dirt -> Shovel slot selection, outbound `ClientboundSetHeldSlotPacket` wire sync, tie-breaking (durability then slot index), and sanitized `<= 120`-code-point action-bar notices.
2. Durability protection (`<= 2` remaining) skipping almost-broken tools, rescuing a held endangered tool, refusing drop-destroying downgrades on diamond ore, and `/autotool protect off|on`.
3. Hotbar-only scope (`9..35` untouched), oversized tool stack refusal, `convergence:*` / `ServerMenu` navigator / `CUSTOM_DATA` protection, instant-break & bedrock exclusion, and no-op when already holding the optimal tool.
4. Command toggles (`/autotool`, `on`, `off`, `status`, `protect on|off`), persistence across a real disconnect/save/reconnect cycle, and untouched preservation + fail-closed handling for future `format = 99` and malformed NBT compounds.
5. Default-OFF behavior, Creative / Adventure / wrong-mode / open-screen / outside-border (`!mayInteract`) / stale-player refusals, and `AttackBlockCallback` always returning `InteractionResult.PASS`.
