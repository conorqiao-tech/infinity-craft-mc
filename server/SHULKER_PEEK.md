# Shulker Peek — Portable Held Shulker Box Opener

Open a vanilla Shulker Box directly from your main hand without placing it down. Everything runs on the server using a standard 27-slot vanilla chest screen, so Java players need no client mod and Bedrock players joining through Geyser see the same container screen. Source: [`ShulkerPeek.java`](../java/src/main/java/dev/convergence/ShulkerPeek.java). Tests: [`ShulkerPeekGameTests.java`](../java/src/gametest/java/dev/convergence/ShulkerPeekGameTests.java).

> **Testing status:** automated GameTests pass on the server. Live Java, Bedrock/Geyser, and iPad touch-client playtests have not been run yet; treat client touch UX and visual behavior on Bedrock as **unverified** until checked on real devices.

## How to Use

Hold a single vanilla Shulker Box (any color) in your main hand and either:

- **Sneak + Use (right-click) in the air**, or
- Run **`/shulker`** (especially handy for Bedrock/iPad touch controls).

Sneak-placing a Shulker Box against a block still places it normally as in vanilla. Non-sneaking air clicks pass through untouched.

## Commands

| Command | Action |
|---|---|
| `/shulker` | Open the vanilla Shulker Box held in your main hand |
| `/shulker on` | Enable Shulker Peek (saved on your character) |
| `/shulker off` | Disable Shulker Peek (saved on your character) |
| `/shulker status` | Show whether Shulker Peek is ON or OFF |

Shulker Peek is **ON by default**. Your toggle is stored in your player data under `shulker_peek_v1` (`format = 1`, `enabled`) and persists across restarts and mode transitions. Unknown or future saved formats are preserved untouched without overwriting.

## Safety & Anti-Dupe Guarantees

Opening requires all of the following:

- Active player session (`PlayerList` identity match), `ServerMenu.allowed(player)` (alive, not spectator, not in a mode transition), not in `GameType.ADVENTURE`, and standing in a loaded, permitted chunk within the world border in **Survival**, **Hardcore**, or **Creative** matching your active mode.
- No other container screen open and an empty cursor (`InfinityJourney.emptyScreen`).
- Main-hand item is a single (`count == 1`) vanilla `minecraft:*` Shulker Box with no `CUSTOM_DATA`, no `CONTAINER_LOOT` table, not a `convergence:*` item, and not the `ServerMenu` navigator.
- Pre-flight inspection of `DataComponents.CONTAINER` confirms `<= 27` slots, zero oversized stacks (`count > maxStackSize`), and zero nested Shulker Boxes.

While the 27-slot menu is open:

- **Locked hotbar slot:** The held Shulker Box slot cannot be clicked, picked up, shift-clicked, hotbar-swapped (`SWAP`), dropped (`THROW`), cloned (`CLONE`), dragged (`QUICK_CRAFT`), or double-click gathered (`PICKUP_ALL`).
- **No nesting or forbidden items:** Container slots (`0..26`) reject all Shulker Boxes, `ServerMenu` navigators, Creative Gear Pickers, and oversized stacks across `mayPlace`, `PICKUP`, `QUICK_MOVE`, `SWAP` (hotbar and offhand), `PICKUP_ALL`, and `QUICK_CRAFT`.
- **Live sync & identity binding:** The open session is bound to the exact player, connection, mode, dimension, selected hotbar slot, `ItemStack` instance, non-container components, and last written `ItemContainerContents` (without adding any `CUSTOM_DATA` to the box). Valid changes sync directly to the held box; any external swap, removal, death, slot change, or tampering immediately invalidates and closes the menu without overwriting any replacement item or duplicating contents.
- **Audio & sanitized text:** Plays vanilla `SHULKER_BOX_OPEN` on open and `SHULKER_BOX_CLOSE` on clean close. Custom Shulker Box titles and overlay/chat notices strip control/formatting characters and stay bounded (`<= 120` Unicode code points for overlays).

## Verification

GameTests in `ShulkerPeekGameTests` (registered in `fabric-gametest` and `infinity-exclusive-gametests`) run connected native sessions (`NativeSessionFixture`) covering:

1. Opening via Sneak+Use and `/shulker`, depositing/withdrawing items, cursor return on close, `DataComponents.CONTAINER` updates, and persistence across simulated disk reload.
2. Full anti-dupe battery on the locked hotbar slot (`PICKUP`, `SWAP`, `THROW`, `QUICK_MOVE`, `CLONE`, `PICKUP_ALL`, `QUICK_CRAFT`), plus blocking nested Shulker Boxes, `ServerMenu` navigators, and oversized stacks via every click type.
3. External tampering safety: replacing the held box with another item, removing it while carrying cursor items, replacing it with an identical empty box, changing selected hotbar slot, and in-place component mutation.
4. Refusals: oversized contained stack (`65`), nested Shulker Box in `CONTAINER`, stacked Shulker Box (`count = 2`), `CUSTOM_DATA` Shulker Box, already-open screen, non-sneaking air click passthrough, offhand passthrough, and non-shulker items.
5. `/shulker off` and `/shulker on` persistence across disk reload, unknown future `format` NBT preservation, Adventure / Spectator / wrong-mode / transition / world-border / stale-player / foreign-click / stale-connection refusals, `SHULKER_BOX_OPEN` / `SHULKER_BOX_CLOSE` sound packets, and text sanitization.
