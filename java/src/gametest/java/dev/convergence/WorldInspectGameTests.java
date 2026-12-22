package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.Filterable;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FurnaceBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.NoteBlockInstrument;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.Vec3;

/** Native connected-session GameTests for WorldInspect HUD, security guards, sanitization, and persistence. */
public class WorldInspectGameTests {
    private static long ticketSequence = 1400L;
    private static final int RESTORE_FLAGS =
        Block.UPDATE_CLIENTS
            | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    private static final List<TicketType> NATIVE_TICKETS = List.of(
        TicketType.PLAYER_SPAWN, TicketType.SPAWN_SEARCH, TicketType.DRAGON,
        TicketType.PLAYER_LOADING, TicketType.PLAYER_SIMULATION,
        TicketType.FORCED, TicketType.PORTAL, TicketType.ENDER_PEARL, TicketType.UNKNOWN);

    private static TicketType nextTicket() {
        TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        for (TicketType nativeType : NATIVE_TICKETS) {
            if (ticket.equals(nativeType)) {
                throw new AssertionError("WorldInspect test ticket equals native ticket type: " + ticket);
            }
        }
        return ticket;
    }

    private record CommandResult(int code, String chat, String actionBar) {}

    private static void collectPackets(Packet<?> packet, List<String> chat, List<String> bar) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectPackets(p, chat, bar));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            if (system.overlay()) {
                bar.add(system.content().getString());
            } else {
                chat.add(system.content().getString());
            }
        }
    }

    private static List<String> drainOverlay(NativeSessionFixture.Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> bar = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, bar);
        }
        return bar;
    }

    private static CommandResult run(NativeSessionFixture.Joined joined, String command) {
        joined.drain();
        List<String> chat = new ArrayList<>();
        List<String> bar = new ArrayList<>();
        int code;
        try {
            code = joined.player.level().getServer().getCommands().getDispatcher()
                .execute(command, joined.player.createCommandSourceStack());
        } catch (CommandSyntaxException ex) {
            chat.add(ex.getMessage());
            code = 0;
        }
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, bar);
        }
        return new CommandResult(code, String.join(" | ", chat), String.join(" | ", bar));
    }

    private static void lockBlockEntity(ServerLevel level, BlockEntity be, String keyName) {
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        CompoundTag lockTag = new CompoundTag();
        CompoundTag compTag = new CompoundTag();
        compTag.putString("minecraft:custom_name", keyName);
        lockTag.put("components", compTag);
        tag.put("lock", lockTag);
        be.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag));
    }

    private static void aimAt(NativeSessionFixture.Joined joined, Vec3 target) {
        ServerPlayer p = joined.player;
        Vec3 eye = p.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = (float) (Math.toDegrees(-Math.atan2(dy, horiz)));
        p.setYRot(yaw);
        p.setXRot(pitch);
        p.yHeadRot = yaw;
        p.setYBodyRot(yaw);
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> savedBlocks = new HashMap<>();
        private final Map<BlockPos, CompoundTag> savedBlockEntities = new HashMap<>();
        private final List<Entity> trackedEntities = new ArrayList<>();
        private final List<ChunkPos> ticketedChunks = new ArrayList<>();
        private final TicketType ticket = nextTicket();
        private boolean scenarioClosed;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            body.accept(this);
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        /** Run after delay without NativeSessionFixture.guard() pre-draining overlay packets. */
        void afterRaw(int ticks, Runnable action) {
            c.runAfterDelay(ticks, () -> {
                if (scenarioClosed) return;
                try {
                    action.run();
                } catch (RuntimeException | Error failure) {
                    try { close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
                    throw failure;
                }
            });
        }

        void ticketAndAwaitArea(Runnable ready) {
            ServerLevel level = c.getLevel();
            BlockPos min = c.absolutePos(new BlockPos(-4, 0, -4));
            BlockPos max = c.absolutePos(new BlockPos(12, 6, 12));
            int minCx = SectionPos.blockToSectionCoord(Math.min(min.getX(), max.getX()));
            int maxCx = SectionPos.blockToSectionCoord(Math.max(min.getX(), max.getX()));
            int minCz = SectionPos.blockToSectionCoord(Math.min(min.getZ(), max.getZ()));
            int maxCz = SectionPos.blockToSectionCoord(Math.max(min.getZ(), max.getZ()));
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    ChunkPos chunk = new ChunkPos(cx, cz);
                    ticketedChunks.add(chunk);
                    level.getChunkSource().addTicketWithRadius(ticket, chunk, 2);
                }
            }
            await("WorldInspect arena entities load", 120, () -> {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    for (int cz = minCz; cz <= maxCz; cz++) {
                        if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) return false;
                    }
                }
                return true;
            }, ready);
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            ServerLevel level = c.getLevel();
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z)).immutable();
            if (!savedBlocks.containsKey(pos)) {
                savedBlocks.put(pos, level.getBlockState(pos));
                BlockEntity be = level.getBlockEntity(pos);
                if (be != null) {
                    savedBlockEntities.put(pos, be.saveWithFullMetadata(level.registryAccess()));
                }
            }
            if (level.getBlockEntity(pos) instanceof net.minecraft.world.Container container) {
                container.clearContent();
            }
            level.setBlock(pos, state, RESTORE_FLAGS);
            return pos;
        }

        void track(Entity entity) {
            trackedEntities.add(entity);
        }

        @Override void cleanup() {
            scenarioClosed = true;
            ServerLevel level = c.getLevel();
            try {
                for (Entity entity : trackedEntities) {
                    if (!entity.isRemoved()) entity.discard();
                }
                trackedEntities.clear();
                savedBlocks.entrySet().stream()
                    .sorted(Comparator.comparingInt((Map.Entry<BlockPos, BlockState> e) -> e.getKey().getY()).reversed())
                    .forEach(entry -> {
                        BlockPos pos = entry.getKey();
                        if (level.getBlockEntity(pos) instanceof net.minecraft.world.Container container) {
                            container.clearContent();
                        }
                        if (!level.getBlockState(pos).equals(entry.getValue())) {
                            level.setBlock(pos, entry.getValue(), RESTORE_FLAGS);
                        }
                        CompoundTag savedTag = savedBlockEntities.get(pos);
                        if (savedTag != null && level.getBlockEntity(pos) != null) {
                            level.getBlockEntity(pos).loadWithComponents(
                                TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), savedTag));
                        }
                    });
                savedBlocks.clear();
                savedBlockEntities.clear();
            } finally {
                for (ChunkPos chunk : ticketedChunks) {
                    level.getChunkSource().removeTicketWithRadius(ticket, chunk, 2);
                }
                ticketedChunks.clear();
            }
        }
    }

    @GameTest(maxTicks = 1200)
    public void togglePersistsAcrossReconnectAndVerifiesOverlayPackets(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-toggle", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            c.assertFalse(WorldInspect.isEnabled(joined.player), "Inspector defaults OFF");
            var offInitial = run(joined, "inspect off");
            c.assertValueEqual(offInitial.code(), 1, "Initial /inspect off is idempotent");
            c.assertTrue(offInitial.chat().contains("already OFF")
                    && !GameModes.state(joined.player).contains(WorldInspect.STATE_KEY),
                "Initial /inspect off skips redundant save: " + offInitial.chat());
            var on = run(joined, "inspect on");
            c.assertValueEqual(on.code(), 1, "/inspect on succeeds");
            c.assertTrue(WorldInspect.isEnabled(joined.player), "Inspector turns ON");
            var onAgain = run(joined, "inspect on");
            c.assertValueEqual(onAgain.code(), 1, "Repeated /inspect on is idempotent");
            c.assertTrue(onAgain.chat().contains("already ON"), "Reports already ON without redundant save: " + onAgain.chat());

            // Future-format and malformed saved compounds must be preserved untouched.
            CompoundTag future = new CompoundTag();
            future.putInt("format", 99);
            future.putBoolean("custom_flag", true);
            GameModes.state(joined.player).put(WorldInspect.STATE_KEY, future);
            var blocked = run(joined, "inspect off");
            c.assertValueEqual(blocked.code(), 0, "Refuses overwriting future-format compound");
            c.assertTrue(GameModes.state(joined.player).getCompoundOrEmpty(WorldInspect.STATE_KEY).getIntOr("format", -1) == 99,
                "Future format value preserved");

            CompoundTag malformed = new CompoundTag();
            malformed.putInt("format", WorldInspect.FORMAT_VERSION);
            malformed.putByte(WorldInspect.ENABLED_KEY, (byte) 2);
            GameModes.state(joined.player).put(WorldInspect.STATE_KEY, malformed);
            var blockedBadByte = run(joined, "inspect on");
            c.assertValueEqual(blockedBadByte.code(), 0, "Refuses overwriting malformed enabled byte");
            c.assertValueEqual(GameModes.state(joined.player).getCompoundOrEmpty(WorldInspect.STATE_KEY).getByteOr(WorldInspect.ENABLED_KEY, (byte) -1),
                (byte) 2, "Malformed byte value preserved");
            GameModes.state(joined.player).remove(WorldInspect.STATE_KEY);

            var toggled = run(joined, "inspect");
            c.assertValueEqual(toggled.code(), 1, "/inspect toggles ON");
            c.assertTrue(WorldInspect.isEnabled(joined.player), "Inspector is ON before reconnect");

            s.set(2, 3, 5, Blocks.COMPOSTER.defaultBlockState().setValue(ComposterBlock.LEVEL, 5));
            aimAt(joined, Vec3.atCenterOf(c.absolutePos(new BlockPos(2, 3, 5))));
            joined.drain();
            // Advance server ticks cleanly via tickServer checks for emission, dedup, and 30-tick refresh.
            var server = c.getLevel().getServer();
            int startTick = server.getTickCount();
            // Trigger one live tick window aligned to HUD_INTERVAL_TICKS (without guard() pre-draining overlays).
            int waitFirst = Math.floorMod(-startTick, WorldInspect.HUD_INTERVAL_TICKS);
            s.afterRaw(waitFirst + 1, () -> {
                List<String> firstBar = drainOverlay(joined);
                c.assertTrue(!firstBar.isEmpty() && firstBar.stream().anyMatch(m -> m.contains("5/8")),
                    "Live HUD emits real overlay packet for composter: " + firstBar);
                c.assertTrue(WorldInspect.hasCachedNotice(joined.player.getUUID()), "Live HUD populated cache");

                // Next 5-tick step with unchanged target must NOT resend duplicate overlay.
                s.afterRaw(WorldInspect.HUD_INTERVAL_TICKS, () -> {
                    List<String> dedupBar = drainOverlay(joined);
                    c.assertTrue(dedupBar.isEmpty(), "Unchanged HUD target is deduplicated: " + dedupBar);

                    // Silence must persist through tick 25; unchanged target MUST re-send once at tick 30.
                    s.afterRaw(WorldInspect.HUD_REFRESH_TICKS - 2 * WorldInspect.HUD_INTERVAL_TICKS, () -> {
                        List<String> silentBar = drainOverlay(joined);
                        c.assertTrue(silentBar.isEmpty(), "HUD stays silent through tick 25 before refresh: " + silentBar);

                        s.afterRaw(WorldInspect.HUD_INTERVAL_TICKS, () -> {
                            List<String> refreshBar = drainOverlay(joined);
                            c.assertTrue(refreshBar.size() == 1 && refreshBar.get(0).contains("5/8"),
                                "Live HUD refreshes overlay exactly once at tick 30: " + refreshBar);

                            // Open a container menu; live HUD must suppress updates & clear cache.
                            joined.player.openMenu(new SimpleMenuProvider(
                                (syncId, inv, pl) -> ChestMenu.threeRows(syncId, inv, new SimpleContainer(27)),
                                Component.literal("Test Menu")));
                            s.afterRaw(WorldInspect.HUD_INTERVAL_TICKS, () -> {
                                List<String> menuBar = drainOverlay(joined);
                                c.assertTrue(menuBar.isEmpty(), "HUD stays silent while a container menu is open: " + menuBar);
                                c.assertFalse(WorldInspect.hasCachedNotice(joined.player.getUUID()), "Menu clears cached notice");
                                joined.player.closeContainer();

                                // Close menu and tick once so cache is RE-POPULATED before testing disconnect cleanup.
                                s.afterRaw(WorldInspect.HUD_INTERVAL_TICKS, () -> {
                                    drainOverlay(joined);
                                    c.assertTrue(WorldInspect.hasCachedNotice(joined.player.getUUID()),
                                        "Cache is populated right before disconnect");
                                    s.reconnect(joined, reconnected -> {
                                        c.assertTrue(WorldInspect.isEnabled(reconnected.player), "Toggle persists across reconnect");
                                        c.assertFalse(WorldInspect.hasCachedNotice(reconnected.player.getUUID()),
                                            "Disconnect clears populated runtime HUD cache");
                                        var off = run(reconnected, "inspect off");
                                        c.assertValueEqual(off.code(), 1, "/inspect off succeeds");
                                        c.assertFalse(WorldInspect.isEnabled(reconnected.player), "Inspector turns OFF");
                                        s.succeed();
                                    });
                                });
                            });
                        });
                    });
                });
            });
        })));
    }

    @GameTest(maxTicks = 1200)
    public void inspectsCropsBeehiveNoteBlockRedstoneInfestedAndFurnace(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-blocks", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            BlockPos wheatMature = s.set(2, 3, 4, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 7));
            aimAt(joined, Vec3.atCenterOf(wheatMature));
            var rWheat = run(joined, "inspect now");
            c.assertValueEqual(rWheat.code(), 1, "Mature wheat inspected");
            c.assertTrue(rWheat.chat().contains("Mature"), "Chat reports mature wheat: " + rWheat.chat());
            c.assertTrue(rWheat.actionBar().contains("Mature"), "Overlay reports mature wheat: " + rWheat.actionBar());

            BlockPos wheatMid = s.set(2, 3, 4, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 3));
            aimAt(joined, Vec3.atCenterOf(wheatMid));
            var rWheatMid = run(joined, "inspect now");
            c.assertTrue(rWheatMid.chat().contains("3/7") && rWheatMid.actionBar().contains("3/7"),
                "Reports partial crop growth in both chat and overlay: " + rWheatMid);

            // Infested stone MUST mask as plain Stone.
            BlockPos infested = s.set(2, 3, 4, Blocks.INFESTED_STONE.defaultBlockState());
            aimAt(joined, Vec3.atCenterOf(infested));
            var rInf = run(joined, "inspect now");
            c.assertTrue(rInf.chat().contains("Stone") && !rInf.chat().contains("Infested"),
                "Infested stone is masked as Stone: " + rInf.chat());

            BlockPos composter = s.set(2, 3, 4, Blocks.COMPOSTER.defaultBlockState().setValue(ComposterBlock.LEVEL, 8));
            aimAt(joined, Vec3.atCenterOf(composter));
            var rComp = run(joined, "inspect now");
            c.assertTrue(rComp.chat().contains("Ready"), "Reports ready composter: " + rComp.chat());

            BlockPos note = s.set(2, 3, 4, Blocks.NOTE_BLOCK.defaultBlockState()
                .setValue(NoteBlock.INSTRUMENT, NoteBlockInstrument.HARP)
                .setValue(NoteBlock.NOTE, 6).setValue(NoteBlock.POWERED, true));
            aimAt(joined, Vec3.atCenterOf(note));
            var rNote = run(joined, "inspect now");
            c.assertTrue(rNote.chat().contains("C4") && rNote.chat().contains("Powered"),
                "Reports tunable note C4 + Powered: " + rNote.chat());

            // Non-tunable mob-head instrument omits pitch note label.
            BlockPos headNote = s.set(2, 3, 4, Blocks.NOTE_BLOCK.defaultBlockState()
                .setValue(NoteBlock.INSTRUMENT, NoteBlockInstrument.CREEPER)
                .setValue(NoteBlock.NOTE, 6));
            aimAt(joined, Vec3.atCenterOf(headNote));
            var rHeadNote = run(joined, "inspect now");
            c.assertTrue(rHeadNote.chat().contains("Creeper") && !rHeadNote.chat().contains("C4"),
                "Non-tunable note block omits pitch: " + rHeadNote.chat());

            s.set(2, 2, 4, Blocks.STONE.defaultBlockState());
            s.set(3, 2, 4, Blocks.STONE.defaultBlockState());
            BlockPos powerSrc = s.set(3, 3, 4, Blocks.REDSTONE_BLOCK.defaultBlockState());
            BlockPos wire = s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            c.getLevel().setBlockAndUpdate(wire, Blocks.REDSTONE_WIRE.defaultBlockState());
            c.getLevel().updateNeighborsAt(powerSrc, Blocks.REDSTONE_BLOCK);
            aimAt(joined, new Vec3(wire.getX() + 0.5, wire.getY() + 0.04, wire.getZ() + 0.5));
            var rWire = run(joined, "inspect now");
            c.assertTrue(rWire.chat().contains("Power 15/15"), "Reports redstone wire power: " + rWire.chat());
            s.set(3, 3, 4, Blocks.AIR.defaultBlockState());

            BlockPos rep = s.set(2, 3, 4, Blocks.REPEATER.defaultBlockState().setValue(RepeaterBlock.DELAY, 3).setValue(RepeaterBlock.LOCKED, true));
            aimAt(joined, new Vec3(rep.getX() + 0.5, rep.getY() + 0.06, rep.getZ() + 0.5));
            var rRep = run(joined, "inspect now");
            c.assertTrue(rRep.chat().contains("Delay 3 redstone ticks") && rRep.chat().contains("Locked"),
                "Reports repeater state: " + rRep.chat());

            BlockPos hivePos = s.set(2, 3, 4, Blocks.BEEHIVE.defaultBlockState());
            if (c.getLevel().getBlockEntity(hivePos) instanceof BeehiveBlockEntity hive) {
                hive.storeBee(BeehiveBlockEntity.Occupant.create(100));
            }
            aimAt(joined, Vec3.atCenterOf(hivePos));
            var rHive = run(joined, "inspect now");
            c.assertTrue(rHive.chat().contains("Bees 1/3") && rHive.chat().contains("Honey 0/5"),
                "Reports beehive occupants & honey: " + rHive.chat());

            BlockPos furnPos = s.set(2, 3, 4, Blocks.FURNACE.defaultBlockState().setValue(FurnaceBlock.LIT, true));
            if (c.getLevel().getBlockEntity(furnPos) instanceof FurnaceBlockEntity furnace) {
                furnace.setItem(0, new ItemStack(Items.RAW_IRON, 4));
                furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 2));
            }
            aimAt(joined, Vec3.atCenterOf(furnPos));
            var rFurn = run(joined, "inspect now");
            c.assertTrue(rFurn.chat().contains("Lit") && rFurn.chat().contains("4x") && rFurn.chat().contains("2x"),
                "Reports lit furnace slots: " + rFurn.chat());

            // Long renamed furnace slots preserve (Base) labels and drop trailing entries cleanly.
            if (c.getLevel().getBlockEntity(furnPos) instanceof FurnaceBlockEntity furnace) {
                ItemStack longIn = new ItemStack(Items.IRON_ORE, 1);
                longIn.set(DataComponents.CUSTOM_NAME, Component.literal("AAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
                ItemStack longFuel = new ItemStack(Items.COAL, 1);
                longFuel.set(DataComponents.CUSTOM_NAME, Component.literal("BBBBBBBBBBBBBBBBBBBBBBBBBBBB"));
                ItemStack longOut = new ItemStack(Items.IRON_INGOT, 1);
                longOut.set(DataComponents.CUSTOM_NAME, Component.literal("CCCCCCCCCCCCCCCCCCCCCCCCCCCC"));
                furnace.setItem(0, longIn);
                furnace.setItem(1, longFuel);
                furnace.setItem(2, longOut);
            }
            var rFurnLong = run(joined, "inspect now");
            String furnBar = rFurnLong.actionBar();
            c.assertTrue(furnBar.codePointCount(0, furnBar.length()) <= WorldInspect.MAX_HUD_LEN
                    && furnBar.contains("(Iron Ore)") && furnBar.contains("(Coal)")
                    && furnBar.contains("+1 more"),
                "Long furnace summary preserves base labels under 120 code points: " + furnBar);

            // Locked furnace & locked brewing stand hide contents.
            if (c.getLevel().getBlockEntity(furnPos) instanceof FurnaceBlockEntity furnace) {
                lockBlockEntity(c.getLevel(), furnace, "FurnaceKey");
                c.assertTrue(furnace.isLocked(), "Furnace is locked");
            }
            var rFurnLock = run(joined, "inspect now");
            c.assertTrue(rFurnLock.chat().contains("Locked") && !rFurnLock.chat().contains("Iron"),
                "Locked furnace hides contents: " + rFurnLock.chat());

            BlockPos brewPos = s.set(2, 3, 4, Blocks.BREWING_STAND.defaultBlockState());
            if (c.getLevel().getBlockEntity(brewPos) instanceof BrewingStandBlockEntity stand) {
                stand.setItem(0, new ItemStack(Items.POTION));
                stand.setItem(3, new ItemStack(Items.NETHER_WART));
            }
            aimAt(joined, Vec3.atCenterOf(brewPos));
            var rBrew = run(joined, "inspect now");
            c.assertTrue(rBrew.chat().contains("1/3 bottles") && rBrew.chat().contains("Nether Wart"),
                "Brewing stand reports actual slot bottle count: " + rBrew.chat());
            if (c.getLevel().getBlockEntity(brewPos) instanceof BrewingStandBlockEntity stand) {
                ItemStack longReagent = new ItemStack(Items.FERMENTED_SPIDER_EYE);
                longReagent.set(DataComponents.CUSTOM_NAME, Component.literal("AAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
                ItemStack spoofFuel = new ItemStack(Items.BLAZE_POWDER, 4);
                spoofFuel.set(DataComponents.CUSTOM_NAME, Component.literal("Diamond"));
                stand.setItem(3, longReagent);
                stand.setItem(4, spoofFuel);
            }
            var rBrewLong = run(joined, "inspect now");
            String brewBar = rBrewLong.actionBar();
            c.assertTrue(brewBar.codePointCount(0, brewBar.length()) <= WorldInspect.MAX_HUD_LEN
                    && brewBar.contains("(Fermented Spider Eye)") && brewBar.contains("(Blaze Powder)"),
                "Long brewing stand summary preserves both base labels under 120 code points: " + brewBar);
            if (c.getLevel().getBlockEntity(brewPos) instanceof BrewingStandBlockEntity stand) {
                lockBlockEntity(c.getLevel(), stand, "BrewKey");
            }
            var rBrewLock = run(joined, "inspect now");
            c.assertTrue(rBrewLock.chat().contains("Locked") && !rBrewLock.chat().contains("Nether Wart")
                    && !rBrewLock.chat().contains("Fermented Spider Eye"),
                "Locked brewing stand hides contents: " + rBrewLock.chat());
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void containerInspectHonorsLocksLootTablesShulkersTrapsAndSpoofing(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-cont", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            // 1. Unopened loot-table chest & barrel MUST NOT generate loot or reveal contents.
            BlockPos lootPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(lootPos) instanceof ChestBlockEntity lootChest) {
                lootChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 12345L);
            }
            aimAt(joined, Vec3.atCenterOf(lootPos));
            var rLoot = run(joined, "inspect now");
            c.assertTrue(rLoot.chat().contains("Unopened loot container"), "Loot chest masked: " + rLoot.chat());
            c.assertTrue(c.getLevel().getBlockEntity(lootPos) instanceof ChestBlockEntity after
                && after.getLootTable() != null, "Inspecting loot chest never unpacks its loot table");

            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos lootBarrelPos = s.set(2, 3, 4, Blocks.BARREL.defaultBlockState());
            if (c.getLevel().getBlockEntity(lootBarrelPos) instanceof BarrelBlockEntity barrel) {
                barrel.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 999L);
            }
            var rBarrelLoot = run(joined, "inspect now");
            c.assertTrue(rBarrelLoot.chat().contains("Unopened loot container"), "Loot barrel masked: " + rBarrelLoot.chat());
            c.assertTrue(c.getLevel().getBlockEntity(lootBarrelPos) instanceof BarrelBlockEntity afterBarrel
                && afterBarrel.getLootTable() != null, "Loot barrel remains unpacked");

            // 2. Locked chest MUST NOT reveal contents.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos lockPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(lockPos) instanceof ChestBlockEntity lockChest) {
                lockChest.setItem(0, new ItemStack(Items.DIAMOND, 12));
                lockBlockEntity(c.getLevel(), lockChest, "SecretKey");
                c.assertTrue(lockChest.isLocked(), "Test chest is actually locked");
            }
            aimAt(joined, Vec3.atCenterOf(lockPos));
            var rLock = run(joined, "inspect now");
            c.assertTrue(rLock.chat().contains("Locked") && !rLock.chat().contains("Diamond"),
                "Locked chest hides contents: " + rLock.chat());

            // 3. Blocked chest AND blocked shulker box hide contents.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos blockedPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            s.set(2, 4, 4, Blocks.STONE.defaultBlockState());
            if (c.getLevel().getBlockEntity(blockedPos) instanceof ChestBlockEntity blockedChest) {
                blockedChest.setItem(0, new ItemStack(Items.EMERALD, 5));
            }
            var rBlocked = run(joined, "inspect now");
            c.assertTrue(rBlocked.chat().contains("Blocked") && !rBlocked.chat().contains("Emerald"),
                "Blocked chest hides contents: " + rBlocked.chat());

            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos shulkerPos = s.set(2, 3, 4, Blocks.SHULKER_BOX.defaultBlockState().setValue(ShulkerBoxBlock.FACING, Direction.UP));
            if (c.getLevel().getBlockEntity(shulkerPos) instanceof ShulkerBoxBlockEntity shulker) {
                shulker.setItem(0, new ItemStack(Items.DIAMOND, 16));
            }
            var rShulkerBlocked = run(joined, "inspect now");
            c.assertTrue(rShulkerBlocked.chat().contains("Blocked") && !rShulkerBlocked.chat().contains("Diamond"),
                "Blocked shulker box hides contents: " + rShulkerBlocked.chat());
            s.set(2, 4, 4, Blocks.AIR.defaultBlockState());
            var rShulkerOpen = run(joined, "inspect now");
            c.assertTrue(rShulkerOpen.chat().contains("16x") && rShulkerOpen.chat().contains("Diamond"),
                "Unblocked shulker box summarizes contents: " + rShulkerOpen.chat());

            // 4. Trapped chest MUST mask as plain Chest without contents.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos trappedPos = s.set(2, 3, 4, Blocks.TRAPPED_CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(trappedPos) instanceof ChestBlockEntity trapped) {
                trapped.setItem(0, new ItemStack(Items.TNT, 8));
            }
            var rTrapped = run(joined, "inspect now");
            c.assertTrue(rTrapped.chat().contains("Chest") && !rTrapped.chat().contains("Trapped") && !rTrapped.chat().contains("TNT"),
                "Trapped chest hides trap and contents: " + rTrapped.chat());

            // 5. Anti-spoof grouping, written books, empty-sanitized fallback, Unicode bidi/C1/emoji safety, and intact (Dirt) under 120-char cap.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos spoofPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(spoofPos) instanceof ChestBlockEntity spoofChest) {
                ItemStack fakeDiamond = new ItemStack(Items.DIRT, 64);
                fakeDiamond.set(DataComponents.CUSTOM_NAME, Component.literal("§c\u202E\u0085😀Diamond\nFake\rNameVeryLongIdentifier123456"));
                spoofChest.setItem(0, fakeDiamond);
                spoofChest.setItem(1, new ItemStack(Items.DIAMOND, 1));
                ItemStack fakeBook = new ItemStack(Items.WRITTEN_BOOK, 1);
                fakeBook.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(
                    Filterable.passThrough("Netherite Ingot"), "Author", 0, List.of(), true));
                spoofChest.setItem(2, fakeBook);
            }
            var rSpoof = run(joined, "inspect now");
            c.assertTrue(!rSpoof.chat().contains("65x Diamond") && !rSpoof.chat().contains("§")
                    && !rSpoof.chat().contains("\n") && !rSpoof.chat().contains("\u202E") && !rSpoof.chat().contains("\u0085"),
                "Renamed Dirt never merges with Diamond and strips §/newline/bidi/C1: " + rSpoof.chat());
            c.assertTrue(rSpoof.chat().contains("(Dirt)") && rSpoof.chat().contains("(Written Book)"),
                "Shows base names for both renamed Dirt and signed Written Book: " + rSpoof.chat());
            c.assertTrue(rSpoof.actionBar().codePointCount(0, rSpoof.actionBar().length()) <= WorldInspect.MAX_HUD_LEN,
                "Overlay stays within 120 code points: " + rSpoof.actionBar());

            // 5b. 3-stack long-name chest MUST fit under 120 code points without chopping (Dirt)/(Cobblestone) or splitting surrogates.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos longPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(longPos) instanceof ChestBlockEntity longChest) {
                ItemStack a = new ItemStack(Items.DIRT, 64);
                a.set(DataComponents.CUSTOM_NAME, Component.literal("AlphaLongItemNameForHudCap😀12345"));
                ItemStack b = new ItemStack(Items.COBBLESTONE, 32);
                b.set(DataComponents.CUSTOM_NAME, Component.literal("BetaLongItemNameForHudCap123456"));
                ItemStack d = new ItemStack(Items.OAK_PLANKS, 16);
                d.set(DataComponents.CUSTOM_NAME, Component.literal("GammaLongItemNameForHudCap12345"));
                longChest.setItem(0, a);
                longChest.setItem(1, b);
                longChest.setItem(2, d);
            }
            var rLong = run(joined, "inspect now");
            String barText = rLong.actionBar();
            boolean validSurrogates = true;
            for (int i = 0; i < barText.length(); i++) {
                char ch = barText.charAt(i);
                if (Character.isHighSurrogate(ch)) {
                    if (i + 1 >= barText.length() || !Character.isLowSurrogate(barText.charAt(i + 1))) validSurrogates = false;
                    else i++;
                } else if (Character.isLowSurrogate(ch)) {
                    validSurrogates = false;
                }
            }
            c.assertTrue(validSurrogates && barText.codePointCount(0, barText.length()) <= WorldInspect.MAX_HUD_LEN,
                "Long summary keeps valid Unicode surrogates within 120 code points: " + barText);
            c.assertTrue(WorldInspect.truncateCodePoints("AlphaLongItemNameForHudCap😀12345", 28)
                    .equals("AlphaLongItemNameForHudCap😀…"),
                "Code-point truncation preserves emoji at UTF-16 cut boundary");
            c.assertTrue(barText.contains("😀") && barText.contains("(Dirt)")
                    && barText.contains("(Cobblestone)") && barText.contains("+1 more"),
                "Truncation preserves emoji and drops trailing entry cleanly instead of slicing base label: " + barText);

            // 5c. Empty-after-sanitization custom names (§c and invisible format chars) fall back cleanly.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos emptyNamePos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(emptyNamePos) instanceof ChestBlockEntity emptyChest) {
                ItemStack blank = new ItemStack(Items.OAK_PLANKS, 16);
                blank.set(DataComponents.CUSTOM_NAME, Component.literal("§c"));
                emptyChest.setItem(0, blank);
                ItemStack invisName = new ItemStack(Items.COBBLESTONE, 8);
                invisName.set(DataComponents.CUSTOM_NAME, Component.literal("\u061C\u00AD\u034F\u180E"));
                emptyChest.setItem(1, invisName);
            }
            var rBlank = run(joined, "inspect now");
            c.assertTrue(rBlank.chat().contains("16x Oak Planks") && !rBlank.chat().contains(" (Oak Planks)")
                    && rBlank.chat().contains("8x Cobblestone") && !rBlank.chat().contains(" (Cobblestone)")
                    && !rBlank.chat().contains("\u061C") && !rBlank.chat().contains("\u00AD")
                    && !rBlank.chat().contains("\u034F") && !rBlank.chat().contains("\u180E"),
                "Empty-after-sanitization custom names fall back cleanly: " + rBlank.chat());

            // 6. Double chest summarizes combined slots; loot OR lock on paired half masks both.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            s.set(3, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos left = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.RIGHT));
            BlockPos right = s.set(3, 3, 4, Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.LEFT));
            if (c.getLevel().getBlockEntity(left) instanceof ChestBlockEntity leftChest) {
                leftChest.setItem(0, new ItemStack(Items.GOLD_INGOT, 10));
            }
            aimAt(joined, Vec3.atCenterOf(left));
            var rDouble = run(joined, "inspect now");
            c.assertTrue(rDouble.chat().contains("1/54 slots") && rDouble.chat().contains("10x"),
                "Double chest summarizes combined 54 slots: " + rDouble.chat());
            if (c.getLevel().getBlockEntity(right) instanceof ChestBlockEntity rightChest) {
                rightChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 777L);
            }
            var rDoubleLoot = run(joined, "inspect now");
            c.assertTrue(rDoubleLoot.chat().contains("Unopened loot container") && !rDoubleLoot.chat().contains("Gold"),
                "Paired half loot table masks entire double chest: " + rDoubleLoot.chat());
            s.set(3, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos right2 = s.set(3, 3, 4, Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.LEFT));
            if (c.getLevel().getBlockEntity(right2) instanceof ChestBlockEntity rightChest2) {
                lockBlockEntity(c.getLevel(), rightChest2, "RightKey");
            }
            var rDoubleLocked = run(joined, "inspect now");
            c.assertTrue(rDoubleLocked.chat().contains("Locked") && !rDoubleLocked.chat().contains("Gold"),
                "Locked paired chest half masks entire double chest: " + rDoubleLocked.chat());

            // 7. Wall occlusion prevents inspecting a chest behind solid stone.
            s.set(2, 3, 3, Blocks.STONE.defaultBlockState());
            var rWall = run(joined, "inspect now");
            c.assertTrue(!rWall.chat().contains("Chest") && rWall.chat().contains("Stone"),
                "Solid wall blocks inspection of chest behind it: " + rWall.chat());
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void inspectsEntitiesPrivacyStealthAndModeTransferGuards(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-ent", 2);
            var other = s.join("wi-peer", 6);
            joined.player.setGameMode(GameType.SURVIVAL);
            other.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());
            GameModes.state(other.player).putString("active", GameModes.Mode.SURVIVAL.name());

            // Horse shows ~Speed and ~Jump estimates.
            Horse horse = EntityTypes.HORSE.create(c.getLevel(), EntitySpawnReason.COMMAND);
            c.assertTrue(horse != null, "Horse spawns");
            Vec3 entityPos = Vec3.atBottomCenterOf(c.absolutePos(new BlockPos(2, 2, 5)));
            horse.snapTo(entityPos.x, entityPos.y, entityPos.z, 0f, 0f);
            horse.setNoAi(true);
            horse.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0.3);
            horse.getAttribute(Attributes.JUMP_STRENGTH).setBaseValue(0.8);
            horse.setTamed(true);
            c.getLevel().addFreshEntity(horse);
            s.track(horse);

            aimAt(joined, entityPos.add(0, 1.0, 0));
            var rHorse = run(joined, "inspect now");
            c.assertValueEqual(rHorse.code(), 1, "Horse inspected");
            c.assertTrue(rHorse.chat().contains("~Speed") && rHorse.chat().contains("~Jump") && rHorse.chat().contains("Tamed"),
                "Reports horse ~Speed, ~Jump, and Tamed: " + rHorse.chat());

            // Nearly-dead mob renders 0.1 monotonically instead of 0.
            horse.setHealth(0.04F);
            var rLowHp = run(joined, "inspect now");
            c.assertTrue(rLowHp.chat().contains("HP 0.1/"), "Tiny positive HP never displays as 0: " + rLowHp.chat());
            horse.setHealth(0.05F);
            var rLowHpFive = run(joined, "inspect now");
            c.assertTrue(rLowHpFive.chat().contains("HP 0.1/"), "0.05 HP stays monotonic at 0.1: " + rLowHpFive.chat());
            horse.setHealth(horse.getMaxHealth());

            // Same-tick MobEffects.INVISIBILITY MUST hide entity without manually calling setInvisible(true).
            horse.addEffect(new MobEffectInstance(MobEffects.INVISIBILITY, 600, 0));
            var rInvis = run(joined, "inspect now");
            c.assertTrue(!rInvis.chat().contains("~Speed") && !rInvis.chat().contains("~Jump"),
                "Skips entity with same-tick INVISIBILITY effect: " + rInvis.chat());
            horse.removeAllEffects();

            // Solid wall in front of horse blocks entity inspection.
            s.set(2, 3, 3, Blocks.STONE.defaultBlockState());
            var rHorseWall = run(joined, "inspect now");
            c.assertTrue(!rHorseWall.chat().contains("~Speed") && rHorseWall.chat().contains("Stone"),
                "Solid wall blocks horse inspection: " + rHorseWall.chat());
            s.set(2, 3, 3, Blocks.AIR.defaultBlockState());
            horse.discard();

            // Llama MUST NOT show horse ~Speed/~Jump estimates.
            Llama llama = EntityTypes.LLAMA.create(c.getLevel(), EntitySpawnReason.COMMAND);
            c.assertTrue(llama != null, "Llama spawns");
            llama.snapTo(entityPos.x, entityPos.y, entityPos.z, 0f, 0f);
            llama.setNoAi(true);
            c.getLevel().addFreshEntity(llama);
            s.track(llama);
            var rLlama = run(joined, "inspect now");
            c.assertTrue(rLlama.chat().contains("Llama") && !rLlama.chat().contains("~Jump"),
                "Llama omits horse jump/speed stats: " + rLlama.chat());
            llama.discard();

            // Unemployed villager renders "Villager" (not "None").
            Villager villager = EntityTypes.VILLAGER.create(c.getLevel(), EntitySpawnReason.COMMAND);
            c.assertTrue(villager != null, "Villager spawns");
            villager.snapTo(entityPos.x, entityPos.y, entityPos.z, 0f, 0f);
            villager.setNoAi(true);
            c.getLevel().addFreshEntity(villager);
            s.track(villager);
            var rVillager = run(joined, "inspect now");
            c.assertTrue(rVillager.chat().contains("Villager") && !rVillager.chat().contains("None"),
                "Unemployed villager renders cleanly: " + rVillager.chat());
            villager.setCustomName(Component.literal("§c\u061C"));
            var rVillagerBlank = run(joined, "inspect now");
            c.assertTrue(rVillagerBlank.chat().contains("Villager (Lv")
                    && !rVillagerBlank.chat().contains("Villager (Villager)")
                    && !rVillagerBlank.chat().contains("\u061C"),
                "Empty-sanitized villager name avoids duplicate label: " + rVillagerBlank.chat());
            villager.discard();

            // Tamed wolf never leaks owner UUID.
            Wolf wolf = EntityTypes.WOLF.create(c.getLevel(), EntitySpawnReason.COMMAND);
            c.assertTrue(wolf != null, "Wolf spawns");
            wolf.snapTo(entityPos.x, entityPos.y, entityPos.z, 0f, 0f);
            wolf.setNoAi(true);
            wolf.tame(joined.player);
            c.getLevel().addFreshEntity(wolf);
            s.track(wolf);
            aimAt(joined, entityPos.add(0, 0.45, 0));
            var rWolf = run(joined, "inspect now");
            c.assertTrue(rWolf.chat().contains("Tamed (yours)") && !rWolf.chat().contains(joined.player.getStringUUID()),
                "Wolf shows ownership without leaking raw UUID: " + rWolf.chat());
            wolf.discard();

            // Other player shows name only (no HP/armor); sneaking player passes straight through to block behind!
            BlockPos backStone = s.set(2, 3, 6, Blocks.STONE.defaultBlockState());
            other.player.connection.teleport(entityPos.x, entityPos.y, entityPos.z, 0f, 0f);
            other.drain();
            other.player.setShiftKeyDown(false);
            aimAt(joined, entityPos.add(0, 1.0, 0));
            var rPeer = run(joined, "inspect now");
            c.assertTrue(rPeer.chat().contains(other.player.getName().getString())
                && !rPeer.chat().contains("HP") && !rPeer.chat().contains("Armor"),
                "Other player shows name only without HP/armor: " + rPeer.chat());
            other.player.setShiftKeyDown(true);
            aimAt(joined, Vec3.atCenterOf(backStone));
            var rSneak = run(joined, "inspect now");
            c.assertTrue(!rSneak.chat().contains(other.player.getName().getString()) && rSneak.chat().contains("Stone"),
                "Sneaking player is transparent and does not swallow block behind: " + rSneak.chat());
            other.player.setShiftKeyDown(false);

            // Disallowed game modes & transfer states refused.
            joined.player.setGameMode(GameType.ADVENTURE);
            c.assertValueEqual(run(joined, "inspect now").code(), 0, "Adventure mode refused");
            joined.player.setGameMode(GameType.SPECTATOR);
            c.assertValueEqual(run(joined, "inspect now").code(), 0, "Spectator mode refused");
            joined.player.setGameMode(GameType.SURVIVAL);

            GameModes.OPERATOR_TRANSFERS.put(joined.player.getUUID(),
                new GameModes.OperatorTransfer(GameModes.Mode.SURVIVAL, new CompoundTag()));
            try {
                c.assertValueEqual(run(joined, "inspect now").code(), 0, "OPERATOR_TRANSFERS refused");
            } finally {
                GameModes.OPERATOR_TRANSFERS.remove(joined.player.getUUID());
            }

            String prevMode = GameModes.state(joined.player).getStringOr("active", "SURVIVAL");
            GameModes.state(joined.player).putString("active", "CREATIVE");
            try {
                c.assertValueEqual(run(joined, "inspect now").code(), 0, "Mode/dimension mismatch refused");
            } finally {
                GameModes.state(joined.player).putString("active", prevMode);
            }
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void masksLavaBarrierAndEnforcesWorldBorder(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-env", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            // Mixed-fluid occlusion: water -> air -> lava -> chest MUST still stop at lava and hide chest behind it
            // (1-block air gap prevents water and lava from turning into obsidian on placement).
            BlockPos chestPos = s.set(2, 3, 6, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(chestPos) instanceof ChestBlockEntity chest) {
                chest.setItem(0, new ItemStack(Items.DIAMOND, 4));
            }
            s.set(2, 3, 3, Blocks.WATER.defaultBlockState());
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            s.set(2, 3, 5, Blocks.LAVA.defaultBlockState());
            aimAt(joined, Vec3.atCenterOf(chestPos));
            var rMixed = run(joined, "inspect now");
            c.assertTrue(rMixed.chat().contains("Lava") && !rMixed.chat().contains("Chest") && !rMixed.chat().contains("Diamond"),
                "Mixed water+lava still occludes chest behind lava: " + rMixed.chat());
            s.set(2, 3, 3, Blocks.AIR.defaultBlockState());
            s.set(2, 3, 5, Blocks.AIR.defaultBlockState());

            // Barrier is hidden outside Creative.
            BlockPos barrierPos = s.set(2, 3, 4, Blocks.BARRIER.defaultBlockState());
            aimAt(joined, Vec3.atCenterOf(barrierPos));
            var rBarrier = run(joined, "inspect now");
            c.assertValueEqual(rBarrier.code(), 0, "Barrier hidden in Survival");
            c.assertTrue(!rBarrier.chat().contains("Barrier"), "Survival does not reveal Barrier: " + rBarrier.chat());

            // World border hides blocks beyond it (baseline proves stone inspects BEFORE shrinking border).
            BlockPos stonePos = s.set(2, 3, 4, Blocks.STONE.defaultBlockState());
            aimAt(joined, Vec3.atCenterOf(stonePos));
            var rBeforeBorder = run(joined, "inspect now");
            c.assertValueEqual(rBeforeBorder.code(), 1, "Stone inspects cleanly inside world border");
            c.assertTrue(rBeforeBorder.chat().contains("Stone"),
                "Pre-border baseline actually targets Stone: " + rBeforeBorder.chat());
            var border = c.getLevel().getWorldBorder();
            double oldX = border.getCenterX();
            double oldZ = border.getCenterZ();
            double oldSize = border.getSize();
            try {
                BlockPos playerPos = joined.player.blockPosition();
                border.setCenter(playerPos.getX() + 0.5, playerPos.getZ() + 0.5);
                border.setSize(2.0);
                var rBorder = run(joined, "inspect now");
                c.assertValueEqual(rBorder.code(), 0, "Target outside world border refused");
            } finally {
                border.setCenter(oldX, oldZ);
                border.setSize(oldSize);
            }
            s.succeed();
        })));
    }
}
