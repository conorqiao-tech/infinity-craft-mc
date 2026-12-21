# Vanilla+ Craft — Fletching Table, Sneak-Timber and Multiplayer Sleep

Three features that players often ask for. They run entirely on the server with vanilla blocks, items and chest screens. Java players need no client mod. Bedrock players joining through Geyser see the same chest screen and world changes. Source: [`VanillaPlusCraft.java`](../java/src/main/java/dev/convergence/VanillaPlusCraft.java). Tests: [`VanillaPlusCraftGameTests.java`](../java/src/gametest/java/dev/convergence/VanillaPlusCraftGameTests.java).

> **Testing status:** automated GameTests pass on the server. Nobody has tested these features yet on a live Java client, a Bedrock/Geyser client or an iPad. Treat the touch layout and chest-screen behavior on Bedrock as **unverified** until a real device has been checked.

## Functional Fletching Table

Use (right-click or tap) a vanilla **Fletching Table** to open a small chest screen named *Fletching Table*. It works only if all of these are true:

- You are in **Survival**, **Hardcore** or **Creative**, and you are standing in that mode's own world.
- You are alive and not a spectator, **not in Adventure game type**, no other screen is open, and you are not switching modes.
- You are **not sneaking**. Sneak-use still places blocks against the table, as in vanilla.
- Neither hand holds a server item (`convergence:*`), the Infinity Menu compass or any item with custom data.
- You may use blocks at that spot (spawn protection and the world border apply).
- Decorative Fletching Tables in Hub, Minigames or Adventure worlds silently pass clicks through without chat spam.

Click a recipe once to craft once. Shift-click crafts up to 8 times and stops when an ingredient runs out. Ingredients come from your 36 main inventory slots. Opening the table registers the click with Polymer (`POLYMER_BLOCK_INTERACTION_CHECK`), so follow-up use packets from a held item (such as a charged crossbow) are suppressed.

| Recipe | Uses | Makes |
|---|---|---|
| **Bulk Arrows** | 1 Flint + 1 Stick + 1 Feather | 8 Arrows (twice the crafting-table yield) |
| **Spectral Arrows** | 4 Arrows + 2 Glowstone Dust | 4 Spectral Arrows |
| **Tipped Arrow Infusion** | 8 Arrows + 1 vanilla Potion with an effect | 8 Tipped Arrows with the same potion contents, and your Glass Bottle back |
| **Bow / Crossbow Restring** | 1 damaged vanilla Bow or Crossbow + 2 String | Restores half of the weapon's maximum durability, capped at full. Enchantments, custom name and other data stay. |

**Restring choice.** The weapon in your selected hotbar slot is used first. Otherwise the table takes the first damaged Bow or Crossbow in your inventory.

**Each craft is all-or-nothing.** The table plans the craft on a copy of your inventory first and takes from the smallest matching ingredient stacks first (so emptying an exact-fit stack frees a slot for the output). Your real inventory changes only after every ingredient is found and every result fits. Otherwise nothing is used and the hotbar message says why:

- **Missing ingredients:** water bottles, potions without an effect, custom-effect-only potions, potions with custom colors/names, named or modified ingredients, and items with custom data (such as server items) are not accepted.
- **Oversized stack:** a stack of an ingredient type larger than its normal maximum (for example 65 flint, or two crossbows in one slot) blocks the recipe until you split it.
- **No room:** results never drop on the ground. Make space and try again.
- **Nothing to restring:** full-durability weapons, server (`convergence:*`) weapons and weapons with custom data are never restrung.

**Screen safety.** The screen accepts clicks only from the player who opened it, on the same connection, in the same mode and world. Each click checks that the player is within 8 blocks, the chunk is loaded, the player still has interact permission (`mayInteract`, world border), and the table is still there. Only normal pickup and Shift-click with an empty cursor are accepted. If you die, become a spectator, switch to Adventure, change mode, lose permission or break the table, the next click closes the screen and crafts nothing. Menu icons can't be taken out.

## Sneak-Timber (natural trees, vanilla axes only)

Sneak while you break a log with an ordinary **vanilla axe** (wood, stone, copper, iron, gold, diamond or netherite) to fell the rest of the tree. Sneak-Timber is **ON by default**.

- `/timber` switches it on or off. `/timber on` and `/timber off` set it directly.
- Your choice is saved on your character and kept across modes and restarts.

**Safety rules that keep builds standing:**

- **Natural leaves required.** At least **two distinct matching-species natural leaf blocks** (`persistent=false`, e.g., oak/azalea leaves for oak logs, spruce leaves for spruce logs, poplar leaves for poplar logs) must touch upper logs above the cut. Leaves you place are always persistent, so player-built log walls and leaf hedges never qualify. Without block-placement history, a log placed directly inside a natural tree's trunk column or wrapped in matching natural leaves cannot be distinguished from a tree log.
- **Same species, strict trunk shape.** Only logs of exactly the same overworld log block are felled; stripped logs, wood blocks and Nether stems never start a fell. The search uses **6-neighbor (orthogonal) steps only** (no diagonal jumps) and stays inside the `1×1` or unique verified `2×2` trunk column (a `2×2` candidate is refused if any of its 8 orthogonally adjacent perimeter positions at `y` or `y+1` holds a same-species log or is unloaded, blocking flush walls and consecutive partial cuts) plus canopy logs touching at least two matching natural leaves above the cut. Because the search is orthogonal-only, diagonal branches on fancy oak, acacia, cherry or mangrove trees may be left behind cleanly. Without block-placement history, a `1×1` same-species player log column directly touching a natural tree's two-leaf canopy cannot be distinguished from a tree log.
- **Tree-sized search.** The search looks only at or above the broken log, within 4 blocks sideways and 32 blocks up. It stops at **64 additional logs** (65 total including the log you broke).
- **Loaded, permitted blocks.** Unloaded chunks are never loaded. Each log must pass spawn protection, the world border and the server's block-break checks.
- **Vanilla axes only.** Server tools such as the powered `convergence:axe` keep their own behavior and never fell trees this way. Neither do items with custom data.
- **Drops and gamerules.** If the `block_drops` gamerule (`GameRules.BLOCK_DROPS`) is off, trees are not felled. Logs then break one at a time as usual.
- **Modes.** It works in Survival, Hardcore and Creative worlds that match your mode (not Adventure game type). `/timber` checks exact active-player identity before saving.

**Vanilla costs.** Each extra log goes through your normal block-breaking path. In Survival and Hardcore, logs drop normally (respecting Silk Touch and Fortune), count toward your mined-blocks statistic, add hunger exhaustion, and wear your axe (Unbreaking applies). In Creative, drops, mined-block stats, exhaustion and durability wear are skipped as in vanilla. Outside Creative, the axe check reads `DataComponents.TOOL` (`damagePerBlock()`) and reserves wear for both the pending break and the next extra log so Sneak-Timber never breaks your axe. Leaves decay naturally afterwards.

## Multiplayer Sleep (50% vote)

In the Survival world (Overworld) and the Hardcore realm, the night or a thunderstorm is skipped once **at least half** of that mode's players are sleeping.

- **Who counts:** alive, non-spectator players who are in that mode and standing in that mode's own world. Players in other modes, dimensions or realms are ignored. So are spectators, including eliminated Hardcore players, and operators visiting from another mode.
- **Progress:** each counted player sees a hotbar message such as `1/3 sleeping (50% needed to skip night/storm)`. It updates when the count changes, at most once every half second, so quickly getting in and out of bed does not spam.
- **Brief stabilization:** the 50% threshold must hold for 1 second (20 ticks) before anything happens. Leaving the bed during that second cancels the skip.
- **Skipping:** night is detected from the world clock (`12523..23477`), **not** weather-darkened skylight, so a **daytime thunderstorm** clears thunder and rain without advancing the clock to the next morning. At night the clock moves to the normal wake-up time (when `advance_time` is on) and rain/thunder clears (when `advance_weather` is on). Sleepers wake silently in one batch (`stopSleepInBed(false, false)` followed by one list/brightness refresh) and see an accurate message: `night skipped and weather cleared`, `night skipped`, `storm cleared`, or `weather cleared` (for rain without thunder).
- **Gamerules:** time moves only if `advance_time` (`GameRules.ADVANCE_TIME`, the daylight cycle) is on. Weather clears only if `advance_weather` (`GameRules.ADVANCE_WEATHER`) is on. If neither would change anything, nothing is retried and nobody is woken.
- **No double skip:** during clear daytime the vote does nothing, including right after vanilla's own skip. When `players_sleeping_percentage` is set above `100` (`!level.canSleepThroughNights()`), the vote is disabled too.

> [!NOTE]
> Survival, Hardcore and the other Infinity worlds share one overworld clock and one weather state, as vanilla does for every overworld-type dimension. A successful vote in Survival therefore also brings morning and clear skies to Hardcore, and the reverse.

## Verification

GameTests in `VanillaPlusCraftGameTests` (registered in `fabric-gametest` and the exclusive suite) use connected native sessions (`NativeSessionFixture`) and check:

- **Crafting:** all four recipes; matching potion contents and the returned bottle; exact-fit arrow stacks (`9`+`8` + potion in a full inventory); selected-hotbar bow preference; restringing that keeps enchantments and the custom name; the half-durability cap; Shift-click `8`-repeat cap; charged-crossbow `ServerboundUseItemOnPacket` + `ServerboundUseItemPacket` suppression.
- **Refusals:** oversized stacks, custom-data/named ingredients, water/custom-effect/custom-color potions, a full inventory (nothing lost, including `TIPPED_ARROWS` `NO_ROOM`), full-durability, custom and stacked weapons, server or custom items in either hand, sneaking, wrong mode, `GameType.ADVENTURE`, `ServerMenu.allowed` (mode transition), spectators, cursor/drag/swap/clone/throw/double-click/outside clicks, stale/replaced connections, permission loss, broken/distant tables, foreign clicks, and silent decorative clicks in Hub/Minigames.
- **Sneak-Timber:** felling a `1×1` natural tree (exact durability, drops, stats) and an isolated `2×2` trunk; orthogonal/diagonal cabin wall touching a `1×1` natural tree stays standing; `2×2` trunk with flush cabin wall is refused on single trunk cut (`4/4` wall standing), wall cut (`3/4` wall, `16/16` trunk), and consecutive far-then-near trunk cuts (`4/4` wall, `14/16` trunk); log walls without leaves or with persistent leaves; single natural leaf or mismatched leaf species refused; powered axe refused (`4` standing); not sneaking; `/timber off` persisted to disk and stale `/timber` player refused; `BLOCK_DROPS=false`; `GameType.ADVENTURE`; stopping before the axe breaks including custom `TOOL.damagePerBlock()`.
- **Sleep:** mode, spectator and dimension scoping; message debounce; cancelling by leaving the bed; noon thunderstorm (with `isDarkOutside()` true) clearing weather while preserving the daytime clock; rainy night with `ADVANCE_TIME=false` announcing `weather cleared` (not `night skipped`); night thunderstorm announcing `night skipped and weather cleared`; `ADVANCE_WEATHER=false`; `players_sleeping_percentage > 100`; night skipping at 1/2; no action in clear daytime or while the daylight cycle is frozen.

Still pending: live Java, Bedrock/Geyser and iPad playtests.
