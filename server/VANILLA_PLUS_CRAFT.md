# Vanilla+ Craft — Fletching Table, Sneak-Timber and Multiplayer Sleep

Three features that players often ask for. They run entirely on the server with vanilla blocks, items and chest screens. Java players need no client mod. Bedrock players joining through Geyser see the same chest screen and world changes. Source: [`VanillaPlusCraft.java`](../java/src/main/java/dev/convergence/VanillaPlusCraft.java). Tests: [`VanillaPlusCraftGameTests.java`](../java/src/gametest/java/dev/convergence/VanillaPlusCraftGameTests.java).

> **Testing status:** automated GameTests pass on the server. Nobody has tested these features yet on a live Java client, a Bedrock/Geyser client or an iPad. Treat the touch layout and chest-screen behavior on Bedrock as **unverified** until a real device has been checked.

## Functional Fletching Table

Use (right-click or tap) a vanilla **Fletching Table** to open a small chest screen named *Fletching Table*. It works only if all of these are true:

- You are in **Survival**, **Hardcore** or **Creative**, and you are standing in that mode's own world.
- You are alive and not a spectator, no other screen is open, and you are not switching modes.
- You are **not sneaking**. Sneak-use still places blocks against the table, as in vanilla.
- Neither hand holds a server item (`convergence:*`), the Infinity Menu compass or any item with custom data.
- You may use blocks at that spot (spawn protection and the world border apply).

Click a recipe once to craft once. Shift-click crafts up to 8 times and stops when an ingredient runs out. Ingredients come from your 36 main inventory slots.

| Recipe | Uses | Makes |
|---|---|---|
| **Bulk Arrows** | 1 Flint + 1 Stick + 1 Feather | 8 Arrows (twice the crafting-table yield) |
| **Spectral Arrows** | 4 Arrows + 2 Glowstone Dust | 4 Spectral Arrows |
| **Tipped Arrow Infusion** | 8 Arrows + 1 Potion that has an effect | 8 Tipped Arrows with the same potion contents, and your Glass Bottle back |
| **Bow / Crossbow Restring** | 1 damaged vanilla Bow or Crossbow + 2 String | Restores half of the weapon's maximum durability, capped at full. Enchantments, custom name and other data stay. |

**Restring choice.** The weapon in your selected hotbar slot is used first. Otherwise the table takes the first damaged Bow or Crossbow in your inventory.

**Each craft is all-or-nothing.** The table plans the craft on a copy of your inventory first. Your real inventory changes only after every ingredient is found and every result fits. Otherwise nothing is used and the hotbar message says why:

- **Missing ingredients:** water bottles and other potions without an effect are not accepted. Neither are ingredients with custom data, such as server items.
- **Oversized stack:** a stack of an ingredient type larger than its normal maximum (for example 65 flint, or two crossbows in one slot) blocks the recipe until you split it.
- **No room:** results never drop on the ground. Make space and try again.
- **Nothing to restring:** full-durability weapons, server (`convergence:*`) weapons and weapons with custom data are never restrung.

**Screen safety.** The screen accepts clicks only from the player who opened it, on the same connection, in the same mode and world. The table must still stand within 8 blocks. If you die, become a spectator, change mode or the table is broken, the next click closes the screen and crafts nothing. Menu icons can't be taken out.

## Sneak-Timber (natural trees, vanilla axes only)

Sneak while you break a log with an ordinary **vanilla axe** (wood, stone, copper, iron, gold, diamond or netherite) to fell the rest of the tree. Sneak-Timber is **ON by default**.

- `/timber` switches it on or off. `/timber on` and `/timber off` set it directly.
- Your choice is saved on your character and kept across modes and restarts.

**Safety rules that keep builds standing:**

- **Natural leaves required.** The log must belong to a trunk touching *natural* leaves, which the game marks `persistent=false`. Leaves you place are always persistent, so log walls, cabins and log-and-leaf hedges never count. A log wall with no leaves loses only the log you broke.
- **Same species only.** Only logs of exactly the same block are felled. Stripped logs never start a fell.
- **Tree-sized search.** The search looks only at or above the broken log, within 8 blocks sideways and 32 blocks up. It stops at **64 logs**.
- **Loaded, permitted blocks.** Unloaded chunks are never loaded. Each log must pass spawn protection, the world border and the server's block-break checks.
- **Vanilla axes only.** Server tools such as the powered `convergence:axe` keep their own behavior and never fell trees this way. Neither do items with custom data.
- **Drops and gamerules.** If the `block_drops` gamerule (`GameRules.BLOCK_DROPS`) is off, trees are not felled. Logs then break one at a time as usual.
- **Modes.** It works in Survival, Hardcore and Creative worlds that match your mode.

**Vanilla costs.** Each extra log goes through your normal block-breaking path. Logs drop normally and respect Silk Touch and Fortune. Each log counts toward your mined-blocks statistic and adds hunger exhaustion. Each log also wears your axe exactly like breaking it by hand; Unbreaking applies and Creative uses no durability. Felling stops while your axe still has **1 durability left**, so Sneak-Timber never breaks your axe. Leaves decay naturally afterwards.

## Multiplayer Sleep (50% vote)

In the Survival world (Overworld) and the Hardcore realm, the night or a thunderstorm is skipped once **at least half** of that mode's players are sleeping.

- **Who counts:** alive, non-spectator players who are in that mode and standing in that mode's own world. Players in other modes, dimensions or realms are ignored. So are spectators, including eliminated Hardcore players, and operators visiting from another mode.
- **Progress:** each counted player sees a hotbar message such as `1/3 sleeping (50% needed to skip night/storm)`. It updates when the count changes, at most once every half second, so quickly getting in and out of bed does not spam.
- **Brief stabilization:** the 50% threshold must hold for 1 second (20 ticks) before anything happens. Leaving the bed during that second cancels the skip.
- **Skipping:** at night the clock moves to the normal wake-up time, exactly as vanilla sleeping does. Rain or thunder is cleared. Sleepers wake up and see `2/3 slept • night skipped` (or `storm cleared`).
- **Gamerules:** time moves only if `advance_time` (`GameRules.ADVANCE_TIME`, the daylight cycle) is on. Weather clears only if `advance_weather` (`GameRules.ADVANCE_WEATHER`) is on. If neither would change anything, nobody is woken.
- **No double skip:** during clear daytime the vote does nothing, including right after vanilla's own skip. Vanilla's `players_sleeping_percentage` rule still works as before.

> [!NOTE]
> Survival, Hardcore and the other Infinity worlds share one overworld clock and one weather state, as vanilla does for every overworld-type dimension. A successful vote in Survival therefore also brings morning and clear skies to Hardcore, and the reverse.

## Verification

GameTests in `VanillaPlusCraftGameTests` (registered in `fabric-gametest` and the exclusive suite) use connected native sessions (`NativeSessionFixture`) and check:

- **Crafting:** all four recipes; matching potion contents and the returned bottle; restringing that keeps enchantments and the custom name; the half-durability cap; Shift-click repeats.
- **Refusals:** oversized stacks, custom-data ingredients, a full inventory (nothing lost), full-durability, custom and stacked weapons, server or custom items in either hand, sneaking, a wrong mode, `ServerMenu.allowed` (mode transition), spectators, stale screens, a broken table and foreign clicks.
- **Sneak-Timber:** felling a natural tree with exact durability, drops and statistics; log walls without leaves or with persistent leaves; the powered axe; not sneaking; `/timber off` and the toggle back on; `BLOCK_DROPS=false`; stopping before the axe breaks.
- **Sleep:** mode, spectator and dimension scoping; message debounce; cancelling by leaving the bed; storm clearing at 2/3; night skipping at 1/2; no action in clear daytime or while the daylight cycle is frozen.

Still pending: live Java, Bedrock/Geyser and iPad playtests.
