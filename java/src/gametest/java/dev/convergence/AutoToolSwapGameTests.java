package dev.convergence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Native connected sessions verify AutoToolSwap selection, packet sync, durability protection, guards, and persistence. */
public class AutoToolSwapGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    private static final class Scenario extends NativeSessionFixture {
        private static long ticketSequence = 3100L;
        final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> leasedChunks = new ArrayList<>();
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final List<Runnable> undo = new ArrayList<>();
        private int actionSeq = 1;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            var center = c.absolutePos(new BlockPos(2, 2, 2));
            var chunk = new ChunkPos(center.getX() >> 4, center.getZ() >> 4);
            leasedChunks.add(chunk);
            c.getLevel().getChunkSource().addTicketWithRadius(ticket, chunk, 1);
            body.accept(this);
        }

        Joined survivor(String name, int x) {
            var joined = join(name, x);
            var p = joined.player;
            OperatorGameTests.deop(p);
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.getInventory().setSelectedSlot(0);
            p.setShiftKeyDown(false);
            return joined;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            var pos = c.absolutePos(new BlockPos(x, y, z));
            saved.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        void onClose(Runnable action) { undo.add(action); }

        int command(ServerPlayer p, String cmd) {
            try {
                return server.getCommands().getDispatcher().execute(cmd, p.createCommandSourceStack());
            } catch (Exception e) {
                throw new RuntimeException("Command failed: " + cmd, e);
            }
        }

        List<Packet<?>> punch(Joined joined, BlockPos pos) {
            joined.drain();
            joined.player.connection.handlePlayerAction(
                new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, pos, Direction.UP, actionSeq++));
            var packets = new ArrayList<Packet<?>>();
            for (var packet : joined.wire.drain()) {
                collectPackets(packet, packets);
            }
            return packets;
        }

        private static void collectPackets(Packet<?> packet, List<Packet<?>> out) {
            if (packet instanceof ClientboundBundlePacket bundle) {
                for (var sub : bundle.subPackets()) collectPackets(sub, out);
            } else {
                out.add(packet);
            }
        }

        static List<Integer> heldSlotPackets(List<Packet<?>> packets) {
            var slots = new ArrayList<Integer>();
            for (var packet : packets) {
                if (packet instanceof ClientboundSetHeldSlotPacket held) slots.add(held.slot());
            }
            return slots;
        }

        static List<String> actionBarTexts(List<Packet<?>> packets) {
            var texts = new ArrayList<String>();
            for (var packet : packets) {
                if (packet instanceof ClientboundSetActionBarTextPacket bar) texts.add(bar.text().getString());
                else if (packet instanceof ClientboundSystemChatPacket chat && chat.overlay()) texts.add(chat.content().getString());
            }
            return texts;
        }

        @Override void cleanup() {
            RuntimeException problem = null;
            try {
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try { undo.get(i).run(); } catch (RuntimeException failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
                }
                var entries = new ArrayList<>(saved.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    try {
                        c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure; else problem.addSuppressed(failure);
                    }
                }
            } finally {
                for (var chunk : leasedChunks) {
                    try {
                        c.getLevel().getChunkSource().removeTicketWithRadius(ticket, chunk, 1);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure; else problem.addSuppressed(failure);
                    }
                }
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static List<ItemStack> snapshot(ServerPlayer p) {
        var copy = new ArrayList<ItemStack>(36);
        for (int i = 0; i < 36; i++) copy.add(p.getInventory().getItem(i).copy());
        return copy;
    }

    private static ItemStack tagged(Item item) {
        var stack = new ItemStack(item);
        var tag = new CompoundTag();
        tag.putBoolean("quest_item", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return stack;
    }

    private static ItemStack damaged(Item item, int remaining) {
        var stack = new ItemStack(item);
        stack.setDamageValue(Math.max(0, stack.getMaxDamage() - remaining));
        return stack;
    }

    @GameTest(maxTicks = 1200)
    public void punchingBlocksSwapsToBestHotbarToolAndSyncsPacket(GameTestHelper c) {
        run(c, s -> {
            var joined = s.survivor("autotool-swap", 2);
            var p = joined.player;
            var inv = p.getInventory();

            c.assertTrue(s.command(p, "autotool on") > 0, "/autotool on succeeds");

            var stone = s.set(2, 2, 4, Blocks.STONE.defaultBlockState());
            var oakLog = s.set(3, 2, 4, Blocks.OAK_LOG.defaultBlockState());
            var dirt = s.set(1, 2, 4, Blocks.DIRT.defaultBlockState());

            inv.setItem(1, new ItemStack(Items.IRON_PICKAXE));
            inv.setItem(2, new ItemStack(Items.IRON_AXE));
            inv.setItem(3, new ItemStack(Items.IRON_SHOVEL));
            inv.setSelectedSlot(0);

            var stonePackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 1, "Punching stone swaps to the hotbar pickaxe");
            c.assertTrue(Scenario.heldSlotPackets(stonePackets).contains(1), "Punching stone emits ClientboundSetHeldSlotPacket(1)");
            var stoneBars = Scenario.actionBarTexts(stonePackets);
            c.assertTrue(!stoneBars.isEmpty(), "First swap emits an action-bar notice");
            c.assertTrue(stoneBars.get(0).startsWith("AutoTool • Switched to "), "Action-bar notice uses the expected prefix");
            c.assertTrue(stoneBars.get(0).codePointCount(0, stoneBars.get(0).length()) <= AutoToolSwap.MAX_OVERLAY_CODE_POINTS,
                "Action-bar notice fits within 120 Unicode code points");

            var logPackets = s.punch(joined, oakLog);
            c.assertValueEqual(inv.getSelectedSlot(), 2, "Punching oak log swaps to the hotbar axe");
            c.assertTrue(Scenario.heldSlotPackets(logPackets).contains(2), "Punching oak log emits ClientboundSetHeldSlotPacket(2)");

            var dirtPackets = s.punch(joined, dirt);
            c.assertValueEqual(inv.getSelectedSlot(), 3, "Punching dirt swaps to the hotbar shovel");
            c.assertTrue(Scenario.heldSlotPackets(dirtPackets).contains(3), "Punching dirt emits ClientboundSetHeldSlotPacket(3)");

            // Tie-breaking: higher remaining durability wins, then lower slot index.
            inv.clearContent();
            inv.setItem(2, damaged(Items.IRON_PICKAXE, 50));
            inv.setItem(5, damaged(Items.IRON_PICKAXE, 200));
            inv.setSelectedSlot(0);
            var tieDurPackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 5, "Equally fast tools prefer higher remaining durability");
            c.assertTrue(Scenario.heldSlotPackets(tieDurPackets).contains(5), "Tie-breaker swap emits ClientboundSetHeldSlotPacket(5)");

            inv.clearContent();
            inv.setItem(4, damaged(Items.IRON_PICKAXE, 120));
            inv.setItem(7, damaged(Items.IRON_PICKAXE, 120));
            inv.setSelectedSlot(0);
            var tieSlotPackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 4, "Equal speed and durability prefer lower hotbar slot index");
            c.assertTrue(Scenario.heldSlotPackets(tieSlotPackets).contains(4), "Lower-slot tie-breaker emits ClientboundSetHeldSlotPacket(4)");

            // Sanitization & 120-code-point cap on maliciously named tools.
            var noisy = new ItemStack(Items.DIAMOND_PICKAXE);
            noisy.set(DataComponents.CUSTOM_NAME, Component.literal("§c§lBad\nName\u202E " + "X".repeat(180)));
            String notice = AutoToolSwap.formatNotice(noisy);
            c.assertFalse(notice.contains("§") || notice.contains("\n") || notice.contains("\u202E"),
                "Tool notice strips formatting codes, control chars, and bidi overrides");
            c.assertTrue(notice.codePointCount(0, notice.length()) <= AutoToolSwap.MAX_OVERLAY_CODE_POINTS,
                "Long tool names are truncated to <= 120 Unicode code points");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void durabilityProtectionSkipsAlmostBrokenToolsAndSavesHeldTool(GameTestHelper c) {
        run(c, s -> {
            var joined = s.survivor("autotool-dur", 2);
            var p = joined.player;
            var inv = p.getInventory();

            s.command(p, "autotool on");
            c.assertTrue(AutoToolSwap.isProtectDurability(p), "Durability protection is ON by default");

            var stone = s.set(2, 2, 4, Blocks.STONE.defaultBlockState());
            var diamondOre = s.set(3, 2, 4, Blocks.DIAMOND_ORE.defaultBlockState());

            // Holding bare hand: almost-broken diamond pickaxe (<= 2 left) is skipped in favor of healthy iron pickaxe.
            inv.setItem(1, damaged(Items.DIAMOND_PICKAXE, 2));
            inv.setItem(2, new ItemStack(Items.IRON_PICKAXE));
            inv.setSelectedSlot(0);

            var packets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 2, "Durability protection skips almost-broken diamond pickaxe for healthy iron pickaxe");
            c.assertTrue(Scenario.heldSlotPackets(packets).contains(2), "Emits ClientboundSetHeldSlotPacket(2) for healthy iron pickaxe");

            // Holding the almost-broken diamond pickaxe directly: swaps away to healthy iron pickaxe to save it.
            inv.setSelectedSlot(1);
            var savePackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 2, "Durability protection saves a player holding an almost-broken diamond pickaxe");
            c.assertTrue(Scenario.heldSlotPackets(savePackets).contains(2), "Saving held tool emits ClientboundSetHeldSlotPacket(2)");

            // Does not downgrade a drop-capable endangered pickaxe to a non-drop pickaxe on diamond ore.
            inv.clearContent();
            inv.setItem(1, damaged(Items.DIAMOND_PICKAXE, 2));
            inv.setItem(2, new ItemStack(Items.STONE_PICKAXE));
            inv.setSelectedSlot(1);
            var orePackets = s.punch(joined, diamondOre);
            c.assertValueEqual(inv.getSelectedSlot(), 1, "Does not downgrade diamond pickaxe to stone pickaxe on diamond ore");
            c.assertTrue(Scenario.heldSlotPackets(orePackets).isEmpty(), "No slot packet emitted when no drop-capable replacement exists");

            // Turning durability protection off allows selecting the almost-broken diamond pickaxe.
            c.assertTrue(s.command(p, "autotool protect off") > 0, "/autotool protect off succeeds");
            c.assertFalse(AutoToolSwap.isProtectDurability(p), "Durability protection is now OFF");

            inv.clearContent();
            inv.setItem(1, damaged(Items.DIAMOND_PICKAXE, 2));
            inv.setItem(2, new ItemStack(Items.IRON_PICKAXE));
            inv.setSelectedSlot(0);
            var offPackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 1, "With protect off, faster almost-broken diamond pickaxe is selected");
            c.assertTrue(Scenario.heldSlotPackets(offPackets).contains(1), "Emits ClientboundSetHeldSlotPacket(1) when protect is off");

            c.assertTrue(s.command(p, "autotool protect on") > 0, "/autotool protect on succeeds");
            c.assertTrue(AutoToolSwap.isProtectDurability(p), "Durability protection is restored to ON");
            // Sword mining consumes 2 durability per block, so threshold scales to 2 * damagePerBlock() = 4 remaining.
            c.assertTrue(AutoToolSwap.isLowDurability(damaged(Items.DIAMOND_SWORD, 4)),
                "Sword with 4 durability (<= 2 mining uses) is protected");
            c.assertFalse(AutoToolSwap.isLowDurability(damaged(Items.DIAMOND_SWORD, 5)),
                "Sword with 5 durability (> 2 mining uses) remains eligible");
            ItemStack hugeCostTool = new ItemStack(Items.DIAMOND_PICKAXE);
            hugeCostTool.set(DataComponents.TOOL, new net.minecraft.world.item.component.Tool(
                List.of(), 1.0F, 1_073_741_824, true));
            c.assertTrue(AutoToolSwap.isLowDurability(hugeCostTool),
                "Extreme damagePerBlock (1 << 30) uses long arithmetic and stays protected");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void respectsHotbarOnlyProtectedItemsInstantBreakAndOptimalHeldTool(GameTestHelper c) {
        run(c, s -> {
            var joined = s.survivor("autotool-safe", 2);
            var p = joined.player;
            var inv = p.getInventory();
            s.command(p, "autotool on");

            var stone = s.set(2, 2, 4, Blocks.STONE.defaultBlockState());
            var grass = s.set(1, 2, 4, Blocks.SHORT_GRASS.defaultBlockState());
            var flower = s.set(3, 2, 4, Blocks.DANDELION.defaultBlockState());
            var torch = s.set(2, 2, 3, Blocks.TORCH.defaultBlockState());
            var bedrock = s.set(1, 2, 3, Blocks.BEDROCK.defaultBlockState());

            // 1. Main inventory 9..35 is never touched.
            inv.setItem(9, new ItemStack(Items.DIAMOND_PICKAXE));
            inv.setSelectedSlot(0);
            var mainSnap = snapshot(p);
            var mainPackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Main inventory tools (9..35) are never selected");
            c.assertTrue(Scenario.heldSlotPackets(mainPackets).isEmpty(), "No held-slot packet sent when tool is only in main inventory");
            c.assertTrue(ItemStack.listMatches(mainSnap, snapshot(p)), "Inventory slots 0..35 remain completely untouched");

            // 2. Oversized tool stack in hotbar is ignored safely.
            inv.clearContent();
            inv.setItem(1, new ItemStack(Items.IRON_PICKAXE, 2));
            inv.setSelectedSlot(0);
            var overSnap = snapshot(p);
            s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Oversized tool stack (count > 1) is skipped");
            c.assertTrue(ItemStack.listMatches(overSnap, snapshot(p)), "Oversized stack is not mutated or lost");

            // 3. Protected held items: convergence:*, ServerMenu navigator, and CUSTOM_DATA items are never swapped away from.
            inv.clearContent();
            inv.setItem(1, new ItemStack(Items.DIAMOND_PICKAXE));

            inv.setItem(0, new ItemStack(Convergence.ITEMS.get("convergence:sword")));
            inv.setSelectedSlot(0);
            s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Never swaps away from convergence:* custom items");

            inv.setItem(0, ServerMenu.navigator(p));
            inv.setSelectedSlot(0);
            s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Never swaps away from ServerMenu navigator");

            inv.setItem(0, tagged(Items.STICK));
            inv.setSelectedSlot(0);
            s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Never swaps away from items carrying CUSTOM_DATA");

            // 4. Candidate tool with CUSTOM_DATA is never selected either.
            inv.clearContent();
            inv.setItem(1, tagged(Items.DIAMOND_PICKAXE));
            inv.setSelectedSlot(0);
            s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Candidate tools with CUSTOM_DATA are never selected");

            // 5. Instant-break blocks (grass, flower, torch) and unbreakable bedrock do not trigger swaps.
            inv.clearContent();
            inv.setItem(1, new ItemStack(Items.SHEARS));
            inv.setItem(2, new ItemStack(Items.DIAMOND_PICKAXE));
            inv.setItem(3, new ItemStack(Items.DIAMOND_SHOVEL));
            inv.setSelectedSlot(0);
            s.punch(joined, grass);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Ignores instant-break short grass");
            s.punch(joined, flower);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Ignores instant-break flower");
            s.punch(joined, torch);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Ignores instant-break torch");
            s.punch(joined, bedrock);
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Ignores unbreakable bedrock");

            // 6. Does not swap when current held tool is already optimal.
            inv.clearContent();
            inv.setItem(1, new ItemStack(Items.IRON_PICKAXE));
            inv.setItem(2, new ItemStack(Items.STONE_PICKAXE));
            inv.setItem(3, new ItemStack(Items.IRON_PICKAXE));
            inv.setSelectedSlot(1);
            var optimalPackets = s.punch(joined, stone);
            c.assertValueEqual(inv.getSelectedSlot(), 1, "Keeps currently held optimal tool");
            c.assertTrue(Scenario.heldSlotPackets(optimalPackets).isEmpty(), "No packet emitted when held tool is already optimal");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void commandsPersistAcrossReloadAndPreserveFutureFormatNbt(GameTestHelper c) {
        run(c, s -> {
            var joined = s.survivor("autotool-nbt", 2);
            var p = joined.player;

            // Default state
            c.assertFalse(AutoToolSwap.isEnabled(p), "AutoTool defaults to OFF");
            c.assertTrue(AutoToolSwap.isProtectDurability(p), "Durability protection defaults to ON");

            // Toggle and explicit subcommands
            c.assertTrue(s.command(p, "autotool") > 0, "/autotool toggle ON succeeds");
            c.assertTrue(AutoToolSwap.isEnabled(p), "/autotool toggled enabled to true");
            c.assertTrue(s.command(p, "autotool") > 0, "/autotool toggle OFF succeeds");
            c.assertFalse(AutoToolSwap.isEnabled(p), "/autotool toggled enabled back to false");
            c.assertTrue(s.command(p, "autotool on") > 0, "/autotool on succeeds");
            c.assertTrue(s.command(p, "autotool protect off") > 0, "/autotool protect off succeeds");
            c.assertTrue(s.command(p, "autotool status") > 0, "/autotool status succeeds");

            // Verify persistence across a real native disconnect/save/reconnect cycle.
            s.reconnect(joined, reloaded -> {
                var rp = reloaded.player;
                c.assertTrue(AutoToolSwap.isEnabled(rp), "enabled=true persists across disconnect and reconnect");
                c.assertFalse(AutoToolSwap.isProtectDurability(rp), "protect_durability=false persists across disconnect and reconnect");

                var saved = GameModes.state(rp).getCompoundOrEmpty(AutoToolSwap.STATE_KEY);
                c.assertValueEqual(saved.getIntOr("format", -1), AutoToolSwap.FORMAT_VERSION, "Persisted compound records format=1");

                // Unknown future format must be preserved untouched and fail closed.
                var future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("future_flag", "keep_me");
                GameModes.state(rp).put(AutoToolSwap.STATE_KEY, future);

                c.assertFalse(AutoToolSwap.writable(rp), "Future format compound is not writable");
                c.assertFalse(AutoToolSwap.isEnabled(rp), "Future format fails closed (enabled=false)");
                c.assertTrue(AutoToolSwap.isProtectDurability(rp), "Future format defaults to safe durability protection");
                c.assertValueEqual(AutoToolSwap.setEnabled(rp, true), 0, "setEnabled refuses to overwrite future format");
                c.assertValueEqual(AutoToolSwap.setProtectDurability(rp, false), 0, "setProtectDurability refuses to overwrite future format");
                c.assertTrue(AutoToolSwap.showStatus(rp) > 0, "status still reports read-only state safely");

                var preserved = GameModes.state(rp).getCompoundOrEmpty(AutoToolSwap.STATE_KEY);
                c.assertValueEqual(preserved.getIntOr("format", -1), 99, "Future format number is preserved untouched");
                c.assertValueEqual(preserved.getStringOr("future_flag", ""), "keep_me", "Future format custom payload is preserved untouched");

                // Malformed v1 field type must also fail closed and remain untouched.
                var malformed = new CompoundTag();
                malformed.putInt("format", 1);
                malformed.putString("enabled", "yes");
                GameModes.state(rp).put(AutoToolSwap.STATE_KEY, malformed);

                c.assertFalse(AutoToolSwap.writable(rp), "Malformed field type is not writable");
                c.assertFalse(AutoToolSwap.isEnabled(rp), "Malformed compound fails closed");
                c.assertValueEqual(AutoToolSwap.setEnabled(rp, true), 0, "Refuses to overwrite malformed compound");
                c.assertValueEqual(GameModes.state(rp).getCompoundOrEmpty(AutoToolSwap.STATE_KEY).getStringOr("enabled", ""),
                    "yes", "Malformed compound stays untouched");

                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void defaultOffModeScreenPermissionStalePlayerAndAlwaysPass(GameTestHelper c) {
        run(c, s -> {
            var joined = s.survivor("autotool-gate", 2);
            var p = joined.player;
            var inv = p.getInventory();
            var stone = s.set(2, 2, 4, Blocks.STONE.defaultBlockState());

            inv.setItem(1, new ItemStack(Items.IRON_PICKAXE));
            inv.setSelectedSlot(0);

            // 1. Default OFF does not swap and callback returns PASS.
            InteractionResult offResult = AttackBlockCallback.EVENT.invoker().interact(p, c.getLevel(), InteractionHand.MAIN_HAND, stone, Direction.UP);
            c.assertValueEqual(offResult, InteractionResult.PASS, "AttackBlockCallback returns PASS when disabled");
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Default-OFF player does not auto-swap");

            // Enable and verify callback STILL returns PASS when it swaps.
            s.command(p, "autotool on");
            InteractionResult onResult = AttackBlockCallback.EVENT.invoker().interact(p, c.getLevel(), InteractionHand.MAIN_HAND, stone, Direction.UP);
            c.assertValueEqual(onResult, InteractionResult.PASS, "AttackBlockCallback always returns PASS even after swapping");
            c.assertValueEqual(inv.getSelectedSlot(), 1, "Enabled survival player swapped to pickaxe");

            // 2. Creative refusal
            p.setGameMode(GameType.CREATIVE);
            inv.setSelectedSlot(0);
            c.assertFalse(AutoToolSwap.trySwap(p, c.getLevel(), stone), "Creative game mode is refused");
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Creative player stays on slot 0");

            // 3. Adventure refusal
            p.setGameMode(GameType.ADVENTURE);
            inv.setSelectedSlot(0);
            c.assertFalse(AutoToolSwap.trySwap(p, c.getLevel(), stone), "Adventure game mode is refused");
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Adventure player stays on slot 0");
            p.setGameMode(GameType.SURVIVAL);

            // 4. Wrong Infinity mode refusal (active mode != world mode)
            var root = GameModes.state(p);
            String prevMode = root.getStringOr("active", "SURVIVAL");
            root.putString("active", "HUB");
            try {
                inv.setSelectedSlot(0);
                c.assertFalse(AutoToolSwap.trySwap(p, c.getLevel(), stone), "Wrong Infinity mode (HUB in Survival world) is refused");
                c.assertValueEqual(inv.getSelectedSlot(), 0, "Wrong-mode player stays on slot 0");
            } finally {
                root.putString("active", prevMode);
            }

            // 5. Open screen refusal
            inv.setSelectedSlot(0);
            p.openMenu(new SimpleMenuProvider((sync, inventory, who) -> ChestMenu.threeRows(sync, inventory, new SimpleContainer(27)),
                Component.literal("Test Chest")));
            c.assertFalse(InfinityJourney.emptyScreen(p), "Chest menu counts as an open screen");
            c.assertFalse(AutoToolSwap.trySwap(p, c.getLevel(), stone), "Open screen refuses auto-swap");
            c.assertValueEqual(inv.getSelectedSlot(), 0, "Open screen leaves slot unchanged");
            p.closeContainer();

            // 6. !mayInteract / outside world border refusal
            var border = c.getLevel().getWorldBorder();
            double oldSize = border.getSize(), oldCx = border.getCenterX(), oldCz = border.getCenterZ();
            try {
                border.setCenter(stone.getX() + 100, stone.getZ() + 100);
                border.setSize(4);
                inv.setSelectedSlot(0);
                c.assertFalse(AutoToolSwap.trySwap(p, c.getLevel(), stone), "Outside world border / !mayInteract is refused");
                c.assertValueEqual(inv.getSelectedSlot(), 0, "Permission-refused punch leaves slot unchanged");
            } finally {
                border.setCenter(oldCx, oldCz);
                border.setSize(oldSize);
            }

            // 7. Stale / disconnected player refusal
            var stalePlayer = p;
            joined.close();
            stalePlayer.getInventory().setSelectedSlot(0);
            c.assertFalse(AutoToolSwap.trySwap(stalePlayer, c.getLevel(), stone), "Stale disconnected player is refused by trySwap");
            c.assertValueEqual(AutoToolSwap.setEnabled(stalePlayer, false), 0, "Stale disconnected player is refused by commands");
            c.assertValueEqual(stalePlayer.getInventory().getSelectedSlot(), 0, "Stale player slot stays untouched");

            s.succeed();
        });
    }
}
