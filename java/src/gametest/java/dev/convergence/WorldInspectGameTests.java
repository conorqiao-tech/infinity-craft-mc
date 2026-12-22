package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FurnaceBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.Vec3;

/** Native connected-session GameTests for WorldInspect HUD, container safety, entity stats, and persistence. */
public class WorldInspectGameTests {
    private static long ticketSequence = 1400L;
    private static final int RESTORE_FLAGS =
        Block.UPDATE_CLIENTS
            | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    static {
        TicketType probe = new TicketType(ticketSequence + 1L,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        for (TicketType nativeType : List.of(
            TicketType.PLAYER_SPAWN, TicketType.SPAWN_SEARCH, TicketType.DRAGON,
            TicketType.PLAYER_LOADING, TicketType.PLAYER_SIMULATION,
            TicketType.FORCED, TicketType.PORTAL, TicketType.ENDER_PEARL, TicketType.UNKNOWN)) {
            if (probe.equals(nativeType)) {
                throw new ExceptionInInitializerError("WorldInspect test ticket equals a native ticket type");
            }
        }
    }

    private record CommandResult(int code, String chat, String actionBar) {}

    private static void collectPackets(Packet<?> packet, List<String> chat, List<String> bar) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectPackets(p, chat, bar));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            chat.add(system.content().getString());
        } else if (packet instanceof ClientboundSetActionBarTextPacket action) {
            bar.add(action.text().getString());
        }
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
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);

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
    public void togglePersistsAcrossReconnectAndClearsRuntimeCache(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-toggle", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            c.assertFalse(WorldInspect.isEnabled(joined.player), "Inspector defaults OFF");
            var on = run(joined, "inspect on");
            c.assertValueEqual(on.code(), 1, "/inspect on succeeds");
            c.assertTrue(WorldInspect.isEnabled(joined.player), "Inspector turns ON");

            // Future-format saved compound must be preserved untouched.
            CompoundTag future = new CompoundTag();
            future.putInt("format", 99);
            future.putBoolean("custom_flag", true);
            GameModes.state(joined.player).put(WorldInspect.STATE_KEY, future);
            var blocked = run(joined, "inspect off");
            c.assertValueEqual(blocked.code(), 0, "Refuses overwriting future-format compound");
            c.assertTrue(GameModes.state(joined.player).getCompoundOrEmpty(WorldInspect.STATE_KEY).getIntOr("format", -1) == 99,
                "Future format value preserved");
            GameModes.state(joined.player).remove(WorldInspect.STATE_KEY);

            var toggled = run(joined, "inspect");
            c.assertValueEqual(toggled.code(), 1, "/inspect toggles ON");
            c.assertTrue(WorldInspect.isEnabled(joined.player), "Inspector is ON before reconnect");

            s.set(2, 3, 5, Blocks.COMPOSTER.defaultBlockState().setValue(ComposterBlock.LEVEL, 5));
            aimAt(joined, Vec3.atCenterOf(c.absolutePos(new BlockPos(2, 3, 5))));
            s.later(6, () -> {
                c.assertTrue(WorldInspect.hasCachedNotice(joined.player.getUUID()), "Live HUD populated cache");
                s.reconnect(joined, reconnected -> {
                    c.assertTrue(WorldInspect.isEnabled(reconnected.player), "Toggle persists across reconnect");
                    c.assertFalse(WorldInspect.hasCachedNotice(reconnected.player.getUUID()), "Disconnect clears runtime HUD cache");
                    var off = run(reconnected, "inspect off");
                    c.assertValueEqual(off.code(), 1, "/inspect off succeeds");
                    c.assertFalse(WorldInspect.isEnabled(reconnected.player), "Inspector turns OFF");
                    s.succeed();
                });
            });
        })));
    }

    @GameTest(maxTicks = 1200)
    public void inspectsCropsBeehiveNoteBlockRedstoneComposterAndFurnace(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-blocks", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            BlockPos wheatMature = s.set(2, 3, 4, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 7));
            aimAt(joined, Vec3.atCenterOf(wheatMature));
            var rWheat = run(joined, "inspect now");
            c.assertValueEqual(rWheat.code(), 1, "Mature wheat inspected");
            c.assertTrue(rWheat.chat().contains("Mature"), "Reports mature wheat: " + rWheat.chat());

            BlockPos wheatMid = s.set(2, 3, 4, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 3));
            aimAt(joined, Vec3.atCenterOf(wheatMid));
            var rWheatMid = run(joined, "inspect now");
            c.assertTrue(rWheatMid.chat().contains("3/7"), "Reports partial crop growth: " + rWheatMid.chat());

            BlockPos composter = s.set(2, 3, 4, Blocks.COMPOSTER.defaultBlockState().setValue(ComposterBlock.LEVEL, 8));
            aimAt(joined, Vec3.atCenterOf(composter));
            var rComp = run(joined, "inspect now");
            c.assertTrue(rComp.chat().contains("Ready"), "Reports ready composter: " + rComp.chat());

            BlockPos note = s.set(2, 3, 4, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 6).setValue(NoteBlock.POWERED, true));
            aimAt(joined, Vec3.atCenterOf(note));
            var rNote = run(joined, "inspect now");
            c.assertTrue(rNote.chat().contains("C4") && rNote.chat().contains("Powered"), "Reports note C4 + Powered: " + rNote.chat());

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
            c.assertTrue(rRep.chat().contains("Delay 3 ticks") && rRep.chat().contains("Locked"), "Reports repeater state: " + rRep.chat());

            BlockPos hivePos = s.set(2, 3, 4, Blocks.BEEHIVE.defaultBlockState());
            if (c.getLevel().getBlockEntity(hivePos) instanceof BeehiveBlockEntity hive) {
                hive.storeBee(BeehiveBlockEntity.Occupant.create(100));
            }
            aimAt(joined, Vec3.atCenterOf(hivePos));
            var rHive = run(joined, "inspect now");
            c.assertTrue(rHive.chat().contains("Bees 1/3") && rHive.chat().contains("Honey 0/5"), "Reports beehive occupants & honey: " + rHive.chat());

            BlockPos furnPos = s.set(2, 3, 4, Blocks.FURNACE.defaultBlockState().setValue(FurnaceBlock.LIT, true));
            if (c.getLevel().getBlockEntity(furnPos) instanceof FurnaceBlockEntity furnace) {
                furnace.setItem(0, new ItemStack(Items.RAW_IRON, 4));
                furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 2));
            }
            aimAt(joined, Vec3.atCenterOf(furnPos));
            var rFurn = run(joined, "inspect now");
            c.assertTrue(rFurn.chat().contains("Lit") && rFurn.chat().contains("4x") && rFurn.chat().contains("2x"),
                "Reports lit furnace slots: " + rFurn.chat());
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void containerInspectHonorsLocksLootTablesBlockedChestsDoubleChestsAndWalls(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-cont", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            // 1. Unopened loot-table chest MUST NOT generate loot or reveal contents.
            BlockPos lootPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(lootPos) instanceof ChestBlockEntity lootChest) {
                lootChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 12345L);
            }
            aimAt(joined, Vec3.atCenterOf(lootPos));
            var rLoot = run(joined, "inspect now");
            c.assertTrue(rLoot.chat().contains("Unopened loot container"), "Loot chest masked: " + rLoot.chat());
            c.assertTrue(c.getLevel().getBlockEntity(lootPos) instanceof ChestBlockEntity after
                && after.getLootTable() != null, "Inspecting loot chest never unpacks its loot table");

            // 2. Locked chest MUST NOT reveal contents.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos lockPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            if (c.getLevel().getBlockEntity(lockPos) instanceof ChestBlockEntity lockChest) {
                lockChest.setItem(0, new ItemStack(Items.DIAMOND, 12));
                // Use a real named item requirement via NBT load so vanilla lock checks require it.
                CompoundTag tag = lockChest.saveWithFullMetadata(c.getLevel().registryAccess());
                CompoundTag lockTag = new CompoundTag();
                CompoundTag compTag = new CompoundTag();
                compTag.putString("minecraft:custom_name", "SecretKey");
                lockTag.put("components", compTag);
                tag.put("lock", lockTag);
                lockChest.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, c.getLevel().registryAccess(), tag));
                c.assertTrue(lockChest.isLocked(), "Test chest is actually locked");
            }
            aimAt(joined, Vec3.atCenterOf(lockPos));
            var rLock = run(joined, "inspect now");
            c.assertTrue(rLock.chat().contains("Locked") && !rLock.chat().contains("Diamond"),
                "Locked chest hides contents: " + rLock.chat());

            // 3. Blocked chest (solid stone above) reports Blocked without reading slots.
            s.set(2, 3, 4, Blocks.AIR.defaultBlockState());
            BlockPos blockedPos = s.set(2, 3, 4, Blocks.CHEST.defaultBlockState());
            s.set(2, 4, 4, Blocks.STONE.defaultBlockState());
            if (c.getLevel().getBlockEntity(blockedPos) instanceof ChestBlockEntity blockedChest) {
                blockedChest.setItem(0, new ItemStack(Items.EMERALD, 5));
            }
            aimAt(joined, Vec3.atCenterOf(blockedPos));
            var rBlocked = run(joined, "inspect now");
            c.assertTrue(rBlocked.chat().contains("Blocked") && !rBlocked.chat().contains("Emerald"),
                "Blocked chest hides contents: " + rBlocked.chat());
            s.set(2, 4, 4, Blocks.AIR.defaultBlockState());

            // 4. Double chest with one unlocked and one unlocked half summarizes contents; locking paired half locks both.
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
                CompoundTag tag = rightChest.saveWithFullMetadata(c.getLevel().registryAccess());
                CompoundTag lockTag = new CompoundTag();
                CompoundTag compTag = new CompoundTag();
                compTag.putString("minecraft:custom_name", "RightKey");
                lockTag.put("components", compTag);
                tag.put("lock", lockTag);
                rightChest.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, c.getLevel().registryAccess(), tag));
                c.assertTrue(rightChest.isLocked(), "Paired half is locked");
            }
            var rDoubleLocked = run(joined, "inspect now");
            c.assertTrue(rDoubleLocked.chat().contains("Locked") && !rDoubleLocked.chat().contains("Gold"),
                "Locked paired chest half masks entire double chest: " + rDoubleLocked.chat());

            // 5. Wall occlusion prevents inspecting a chest behind solid stone.
            s.set(2, 3, 3, Blocks.STONE.defaultBlockState());
            var rWall = run(joined, "inspect now");
            c.assertTrue(!rWall.chat().contains("Chest") && rWall.chat().contains("Stone"),
                "Solid wall blocks inspection of chest behind it: " + rWall.chat());
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void inspectsHorseStatsSkipsInvisibleEntitiesAndEnforcesModes(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("wi-ent", 2);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());

            Horse horse = EntityTypes.HORSE.create(c.getLevel(), EntitySpawnReason.COMMAND);
            c.assertTrue(horse != null, "Horse spawns");
            Vec3 horsePos = Vec3.atBottomCenterOf(c.absolutePos(new BlockPos(2, 2, 5)));
            horse.snapTo(horsePos.x, horsePos.y, horsePos.z, 0f, 0f);
            horse.setNoAi(true);
            horse.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0.3);
            horse.getAttribute(Attributes.JUMP_STRENGTH).setBaseValue(0.8);
            horse.setTamed(true);
            c.getLevel().addFreshEntity(horse);
            s.track(horse);

            aimAt(joined, horsePos.add(0, 1.0, 0));
            var rHorse = run(joined, "inspect now");
            c.assertValueEqual(rHorse.code(), 1, "Horse inspected");
            c.assertTrue(rHorse.chat().contains("Speed") && rHorse.chat().contains("Jump") && rHorse.chat().contains("Tamed"),
                "Reports horse speed, jump height, and tamed status: " + rHorse.chat());

            // Invisible horse MUST be skipped.
            horse.addEffect(new MobEffectInstance(MobEffects.INVISIBILITY, 600, 0));
            horse.setInvisible(true);
            var rInvis = run(joined, "inspect now");
            c.assertTrue(!rInvis.chat().contains("Speed") && !rInvis.chat().contains("Jump"),
                "Skips invisible entities: " + rInvis.chat());
            horse.removeAllEffects();
            horse.setInvisible(false);

            // Solid wall in front of horse blocks entity inspection.
            s.set(2, 3, 3, Blocks.STONE.defaultBlockState());
            var rWall = run(joined, "inspect now");
            c.assertTrue(!rWall.chat().contains("Speed") && rWall.chat().contains("Stone"),
                "Wall blocks entity inspection: " + rWall.chat());
            s.set(2, 3, 3, Blocks.AIR.defaultBlockState());

            // Disallowed modes refused.
            joined.player.setGameMode(GameType.ADVENTURE);
            var rAdv = run(joined, "inspect now");
            c.assertValueEqual(rAdv.code(), 0, "Adventure mode refused");
            joined.player.setGameMode(GameType.SPECTATOR);
            var rSpec = run(joined, "inspect now");
            c.assertValueEqual(rSpec.code(), 0, "Spectator mode refused");
            joined.player.setGameMode(GameType.SURVIVAL);

            String prevMode = GameModes.state(joined.player).getStringOr("active", "SURVIVAL");
            GameModes.state(joined.player).putString("active", "CREATIVE");
            try {
                var rMismatch = run(joined, "inspect now");
                c.assertValueEqual(rMismatch.code(), 0, "Mode/dimension mismatch refused");
            } finally {
                GameModes.state(joined.player).putString("active", prevMode);
            }
            s.succeed();
        })));
    }
}
