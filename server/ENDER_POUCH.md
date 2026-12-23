# Ender Pouch — Portable Vanilla Ender Chest

Portable access to your genuine 27-slot vanilla **Ender Chest** without placing it down. Everything runs on the server using vanilla chest screens, sounds (`ENDER_CHEST_OPEN` / `ENDER_CHEST_CLOSE`), `PORTAL` particles, and vanilla player persistence. Java players need no client mod, and Bedrock/iPad players joining through Geyser can use `/echest` as a touch-friendly fallback. Source: [`EnderPouch.java`](../java/src/main/java/dev/convergence/EnderPouch.java). Tests: [`EnderPouchGameTests.java`](../java/src/gametest/java/dev/convergence/EnderPouchGameTests.java).

> **Testing status:** automated server GameTests pass in `EnderPouchGameTests`. **Live Java, Bedrock/Geyser, and iPad client playtests remain pending.** Treat touch input, sound/particle presentation, and chest-screen behavior on real devices as **unverified** until live client playtests have been completed.

## How to Open

You can open your Ender Pouch in two ways:

1. **Sneak + Right-Click in air** (`MAIN_HAND`) while holding a **plain** vanilla `minecraft:ender_chest`.
2. **`/echest`** (Bedrock/iPad fallback) while carrying at least one **plain** vanilla `minecraft:ender_chest` anywhere in your 36 main inventory slots (`0..35`).

**Plain Ender Chest requirement:**
- Only unmodified vanilla `minecraft:ender_chest` stacks qualify (`getComponentsPatch().isEmpty()`, no `CUSTOM_DATA`, not a `convergence:*` item or menu navigator, and `1 <= count <= maxStackSize`).
- Custom-named Ender Chests, items with custom data, oversized stacks (e.g. count `65`), and offhand-only Ender Chests do not qualify.
- **Creative mode exemption:** players in Creative mode (`GameModes.current(player) == CREATIVE && player.isCreative()`) may run `/echest` without carrying an Ender Chest.

## Commands

| Command | Effect |
|---|---|
| `/echest` | Open your 27-slot vanilla Ender Chest (requires a plain Ender Chest in `0..35` outside Creative). |
| `/echest on` | Enable Ender Pouch (default: **ON**). Saved per player. |
| `/echest off` | Disable Ender Pouch so Sneak + Right-Click passes through and `/echest` is paused. Saved per player. |
| `/echest status` | Show current ON/OFF state, carried plain Ender Chest count (or Creative exempt), and any active cooldown or combat lock. |

## Eligibility, Cooldown, and Combat Lock

Opening Ender Pouch requires all of the following:

- Ender Pouch is **ON** (`enabled = true`, default ON).
- You are the active connected player (`isCurrentPlayer`), alive, not a spectator, **not in `GameType.ADVENTURE`**, not switching modes (`ServerMenu.allowed`), and have no other screen open (`InfinityJourney.emptyScreen`).
- Your active Infinity mode is **Survival**, **Hardcore**, or **Creative**, and matches the dimension you are standing in.
- Your current chunk is loaded and inside the world border.
- **Cooldown:** `60` ticks (`3.0s`) between successful opens.
- **Combat lock (Survival and Hardcore):** blocked while `hurtTime > 0` or for `100` ticks (`5.0s`) after taking damage (`ServerLivingEntityEvents.AFTER_DAMAGE`) to prevent mid-combat loot stashing.
- **Disconnect persistence:** both the `60`-tick cooldown and `100`-tick combat lock are retained across disconnect/reconnect and cleared only on server shutdown (`SERVER_STOPPED`).

## Menu Safety & Persistence

- **Genuine vanilla storage:** wraps `player.getEnderChestInventory()` (exact 27 slots), so items match physical Ender Chest blocks and stay isolated per Infinity mode via `GameModes`.
- **Guarded slots & clicks:** blocks placing, swapping, quick-moving, or drag-placing `ServerMenu` navigators, `CreativeGearPicker` items, and oversized stacks (`count > maxStackSize`).
- **Last Ender Chest protection:** outside Creative, moving your last carried plain Ender Chest into the pouch via Shift-click or hotbar swap is blocked. Dropping or otherwise losing your last carried plain Ender Chest immediately closes the screen cleanly (on click or on the next server tick) without losing stored or cursor items.
- **Session binding:** only the opening player on the same connection, dimension, and mode may interact with the menu; foreign clicks are ignored without disturbing the owner's screen.
- **Immediate save on close:** closing the pouch returns any carried cursor item to inventory when space permits (otherwise vanilla drops any remainder on a full inventory or disconnect) and calls `PlayerPersistence.save(owner)` immediately.
- **Forward-compatible NBT:** player toggle state is saved under `ender_pouch_v1` (`format = 1`, `enabled` byte) inside `GameModes.state(player)`. Unknown future formats or unexpected field types are never overwritten and remain untouched.
- **Sanitized feedback:** all action-bar overlays strip `§.` formatting pairs, stray `§`, ISO control characters, and Unicode `Character.FORMAT` code points, and are capped at `<= 120` Unicode code points.

## Verification

`EnderPouchGameTests` (6 `@GameTest` methods using `NativeSessionFixture.startSerialized`) verifies:

1. Opening via real `UseItemCallback` (Sneak + plain `ENDER_CHEST`) and `/echest`, depositing and withdrawing via real `Handler.clicked(...)`, and disk persistence across `PlayerPersistence.save` and fresh `ServerPlayer` reload.
2. Plain `Items.ENDER_CHEST` enforcement in Survival and Hardcore (refusing missing, custom-named, `CUSTOM_DATA`, oversized `65`, and offhand-only stacks) alongside Creative mode exemption.
3. `60`-tick cooldown enforcement and retention across real disconnect/reconnect.
4. `100`-tick combat lock (`AFTER_DAMAGE` / `hurtTime`) enforcement and retention across real disconnect/reconnect.
5. Security guards: foreign click blocking, `ServerMenu` navigator / `CreativeGearPicker` / oversized-stack blocking, last plain Ender Chest self-storage blocking, and clean forced close without item loss when dropping or losing the last carried Ender Chest.
6. `/echest off` / `/echest on` / `/echest status` persistence, strict preservation of unknown future-format and corrupt-type `ender_pouch_v1` NBT compounds, sanitizer hardening, and refusals for non-sneak, `GameType.ADVENTURE`, wrong/corrupted mode, open screen, and stale/disconnected players.

**Pending:** live Java, Bedrock/Geyser, and iPad playtests.
