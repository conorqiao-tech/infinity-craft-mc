package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * End-to-end adversarial GameTests for TrailShrine (/shrine):
 * placement blueprint, right-click and command claims, anti-refarm/cooldown,
 * OP2+ direct-source security, full-inventory refusal, bounds/protection/unloaded-chunk guards,
 * atomic rollback, mode/screen/spectator isolation, real reconnect persistence,
 * fail-closed future/malformed NBT preservation, rate limiting, and crossplay sanitization.
 */
public class TrailShrineGameTests {
    private static final int PLATFORM_OFFSET_Y = 20;
    private static final int MAIN_INV_SIZE = 36;
    private static long ticketSequence = 9100L;
    private static final int RESTORE_FLAGS =
        Block.UPDATE_CLIENTS
            | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    private static final class MessageCapture implements CommandSource {
        final List<String> messages = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
        String joined() { return String.join(" | ", messages); }
    }

    private record CommandResult(int code, List<String> chat, List<String> overlay) {
        int totalMessages() { return chat.size() + overlay.size(); }
        String allText() {
            List<String> all = new ArrayList<>(chat.size() + overlay.size());
            all.addAll(chat);
            all.addAll(overlay);
            return String.join(" | ", all);
        }
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final Map<BlockPos, BlockState> savedBlocks = new HashMap<>();
        private final Map<BlockPos, CompoundTag> savedBlockEntities = new HashMap<>();
        private final List<Entity> trackedEntities = new ArrayList<>();
        private final Set<String> preExistingShrineIds = new HashSet<>();
        private final Set<String> createdShrineIds = new HashSet<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final TicketType chunkTicket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> leasedChunks = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            for (GameModes.Mode mode : List.of(GameModes.Mode.SURVIVAL, GameModes.Mode.HARDCORE, GameModes.Mode.CREATIVE)) {
                for (TrailShrine.ShrineRecord record : TrailShrine.shrinesForMode(server, mode)) {
                    preExistingShrineIds.add(record.id());
                }
            }
        }

        @Override void start() {
            body.accept(this);
        }

        void onClose(Runnable action) {
            undo.add(action);
        }

        void trackEntity(Entity entity) {
            trackedEntities.add(entity);
        }

        void trackShrine(String id) {
            if (id != null && !id.isEmpty()) {
                createdShrineIds.add(id);
            }
        }

        Set<String> allCurrentShrineIds() {
            Set<String> ids = new HashSet<>();
            for (GameModes.Mode mode : List.of(GameModes.Mode.SURVIVAL, GameModes.Mode.HARDCORE, GameModes.Mode.CREATIVE)) {
                for (TrailShrine.ShrineRecord record : TrailShrine.shrinesForMode(server, mode)) {
                    ids.add(record.id());
                }
            }
            return ids;
        }

        Set<String> newShrineIds() {
            Set<String> fresh = allCurrentShrineIds();
            fresh.removeAll(preExistingShrineIds);
            return fresh;
        }

        void saveBlock(BlockPos pos) {
            BlockPos key = pos.immutable();
            if (savedBlocks.containsKey(key)) return;
            savedBlocks.put(key, level.getBlockState(key));
            BlockEntity be = level.getBlockEntity(key);
            if (be != null) {
                savedBlockEntities.put(key, be.saveWithFullMetadata(level.registryAccess()));
            }
        }

        void saveFootprint(BlockPos origin) {
            for (int dy = -1; dy < TrailShrine.HEIGHT; dy++) {
                for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                    for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (level.isInWorldBounds(pos)) {
                            saveBlock(pos);
                        }
                    }
                }
            }
        }

        void clearFootprint(BlockPos origin) {
            saveFootprint(origin);
            for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                    BlockPos base = origin.offset(dx, -1, dz);
                    if (level.isInWorldBounds(base)) {
                        if (level.getBlockEntity(base) instanceof net.minecraft.world.Container container) {
                            container.clearContent();
                        }
                        level.setBlock(base, Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                    }
                }
            }
            for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
                for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                    for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (level.getBlockEntity(pos) instanceof net.minecraft.world.Container container) {
                            container.clearContent();
                        }
                        if (!level.getBlockState(pos).isAir()) {
                            level.setBlock(pos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                        }
                    }
                }
            }
        }

        void leaseArea(BlockPos center, int blockRadius) {
            int minCx = SectionPos.posToSectionCoord(center.getX() - blockRadius);
            int maxCx = SectionPos.posToSectionCoord(center.getX() + blockRadius);
            int minCz = SectionPos.posToSectionCoord(center.getZ() - blockRadius);
            int maxCz = SectionPos.posToSectionCoord(center.getZ() + blockRadius);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    ChunkPos chunk = new ChunkPos(cx, cz);
                    if (!leasedChunks.contains(chunk)) {
                        leasedChunks.add(chunk);
                        level.getChunkSource().addTicketWithRadius(chunkTicket, chunk, 2);
                    }
                    level.getChunk(cx, cz);
                }
            }
        }

        boolean entitiesLoaded(BlockPos origin) {
            AABB box = footprintBox(origin);
            int minCx = SectionPos.posToSectionCoord(box.minX - 2.0);
            int maxCx = SectionPos.posToSectionCoord(box.maxX + 2.0);
            int minCz = SectionPos.posToSectionCoord(box.minZ - 2.0);
            int maxCz = SectionPos.posToSectionCoord(box.maxZ + 2.0);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) {
                        return false;
                    }
                }
            }
            return true;
        }

        BlockPos stageSpot(Joined joined, int xOffset, int zOffset) {
            BlockPos base = c.absolutePos(new BlockPos(xOffset, 0, zOffset));
            int feetY = Math.max(level.getMinY() + 12, base.getY() + PLATFORM_OFFSET_Y);
            if (feetY + TrailShrine.HEIGHT + 4 >= level.getMaxY()) {
                feetY = level.getMaxY() - TrailShrine.HEIGHT - 8;
            }
            BlockPos feet = new BlockPos(base.getX(), feetY, base.getZ());
            leaseArea(feet, 16);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    saveBlock(feet.offset(dx, -1, dz));
                    saveBlock(feet.offset(dx, 0, dz));
                    saveBlock(feet.offset(dx, 1, dz));
                    level.setBlock(feet.offset(dx, -1, dz), Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                    level.setBlock(feet.offset(dx, 0, dz), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                    level.setBlock(feet.offset(dx, 1, dz), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                }
            }
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.of(level).name());
            joined.player.setHealth(20.0f);
            joined.player.setYRot(180f);
            joined.player.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 180f, 0f);
            joined.drain();
            c.assertValueEqual(joined.player.getDirection(), Direction.NORTH, "Staged player faces north");
            return feet;
        }

        BlockPos stageAndPrepareOrigin(Joined joined, int xOffset, int zOffset) {
            stageSpot(joined, xOffset, zOffset);
            BlockPos origin = TrailShrine.placementOrigin(joined.player);
            leaseArea(origin, 8);
            clearFootprint(origin);
            return origin;
        }

        void movePlayerTo(Joined joined, BlockPos feet) {
            leaseArea(feet, 4);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    saveBlock(feet.offset(dx, -1, dz));
                    saveBlock(feet.offset(dx, 0, dz));
                    saveBlock(feet.offset(dx, 1, dz));
                    level.setBlock(feet.offset(dx, -1, dz), Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                    level.setBlock(feet.offset(dx, 0, dz), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                    level.setBlock(feet.offset(dx, 1, dz), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                }
            }
            joined.player.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 180f, 0f);
            joined.drain();
        }

        void teleportOnly(Joined joined, BlockPos feet) {
            joined.player.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 180f, 0f);
            joined.drain();
        }

        Joined joinSurvivor(String name, int xOffset) {
            Joined joined = join(name, xOffset);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.totalExperience = 0;
            p.experienceProgress = 0.0f;
            p.experienceLevel = 0;
            p.setHealth(20.0f);
            p.setShiftKeyDown(false);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            TrailShrine.resetRateLimitForTest(p.getUUID());
            return joined;
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        @Override void cleanup() {
            RuntimeException problem = null;
            try {
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try {
                        undo.get(i).run();
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                Set<String> toRemove = new HashSet<>(createdShrineIds);
                toRemove.addAll(newShrineIds());
                for (String id : toRemove) {
                    try {
                        TrailShrine.removeShrineForTest(server, id);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                createdShrineIds.clear();
                for (Entity entity : trackedEntities) {
                    if (!entity.isRemoved()) {
                        entity.discard();
                    }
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
                for (ChunkPos chunk : leasedChunks) {
                    try {
                        level.getChunkSource().removeTicketWithRadius(chunkTicket, chunk, 2);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                leasedChunks.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static AABB footprintBox(BlockPos origin) {
        return new AABB(
            origin.getX(), origin.getY(), origin.getZ(),
            origin.getX() + TrailShrine.WIDTH,
            origin.getY() + TrailShrine.HEIGHT,
            origin.getZ() + TrailShrine.DEPTH);
    }

    private static void collectPackets(Packet<?> packet, List<String> chat, List<String> overlay) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectPackets(p, chat, overlay));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            if (system.overlay()) {
                overlay.add(system.content().getString());
            } else {
                chat.add(system.content().getString());
            }
        } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
            overlay.add(bar.text().getString());
        }
    }

    private static CommandResult drainMessages(NativeSessionFixture.Joined joined, int code) {
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, overlay);
        }
        return new CommandResult(code, chat, overlay);
    }

    private static CommandResult runAsPlayer(NativeSessionFixture.Joined joined, String command) {
        joined.drain();
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        int code;
        try {
            code = joined.player.level().getServer().getCommands().getDispatcher()
                .execute(command, joined.player.createCommandSourceStack());
        } catch (CommandSyntaxException rejected) {
            chat.add(rejected.getMessage());
            code = 0;
        }
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, overlay);
        }
        return new CommandResult(code, chat, overlay);
    }

    private static CommandResult callPlaceRaw(
            NativeSessionFixture.Joined joined,
            CommandSourceStack source,
            BlockPos origin,
            String label,
            Runnable hook) {
        joined.drain();
        boolean ok = TrailShrine.place(source, joined.player, origin, label, hook);
        return drainMessages(joined, ok ? 1 : 0);
    }

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    private static InteractionResult useBlockCallback(ServerPlayer p, BlockPos pos, InteractionHand hand) {
        return UseBlockCallback.EVENT.invoker().interact(p, p.level(), hand, hitAt(pos));
    }

    private static int countItem(ServerPlayer p, Item item) {
        int total = 0;
        for (int i = 0; i < MAIN_INV_SIZE; i++) {
            ItemStack stack = p.getInventory().getItem(i);
            if (stack.is(item)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static List<ItemStack> snapshotInventory(ServerPlayer p) {
        List<ItemStack> copy = new ArrayList<>(MAIN_INV_SIZE);
        for (int i = 0; i < MAIN_INV_SIZE; i++) {
            copy.add(p.getInventory().getItem(i).copy());
        }
        return copy;
    }

    private record PlayerSnapshot(
        List<ItemStack> main,
        ItemStack offhand,
        ItemStack cursor,
        List<ItemStack> armor,
        int totalXp,
        byte[] stateBytes,
        boolean hasStateKey
    ) {}

    private static final EquipmentSlot[] ARMOR_SLOTS = {
        EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static PlayerSnapshot capturePlayerSnapshot(ServerPlayer p) {
        List<ItemStack> main = snapshotInventory(p);
        ItemStack offhand = p.getOffhandItem().copy();
        ItemStack cursor = p.containerMenu.getCarried().copy();
        List<ItemStack> armor = new ArrayList<>(ARMOR_SLOTS.length);
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            armor.add(p.getItemBySlot(slot).copy());
        }
        CompoundTag root = GameModes.state(p);
        boolean hasKey = root.contains(TrailShrine.STATE_KEY);
        byte[] bytes = hasKey ? tagBytes(root.getCompoundOrEmpty(TrailShrine.STATE_KEY)) : new byte[0];
        return new PlayerSnapshot(main, offhand, cursor, armor, p.totalExperience, bytes, hasKey);
    }

    private static void assertPlayerSnapshotUnchanged(GameTestHelper c, ServerPlayer p, PlayerSnapshot before, String msg) {
        assertInventoryUnchanged(c, p, before.main(), msg);
        c.assertTrue(ItemStack.matches(p.getOffhandItem(), before.offhand()), msg + " (offhand)");
        c.assertTrue(ItemStack.matches(p.containerMenu.getCarried(), before.cursor()), msg + " (cursor)");
        for (int i = 0; i < ARMOR_SLOTS.length; i++) {
            c.assertTrue(ItemStack.matches(p.getItemBySlot(ARMOR_SLOTS[i]), before.armor().get(i)),
                msg + " (armor " + ARMOR_SLOTS[i].getName() + ")");
        }
        c.assertValueEqual(p.totalExperience, before.totalXp(), msg + " (totalExperience)");
        CompoundTag root = GameModes.state(p);
        c.assertValueEqual(root.contains(TrailShrine.STATE_KEY), before.hasStateKey(), msg + " (state key presence)");
        if (before.hasStateKey()) {
            c.assertTrue(Arrays.equals(before.stateBytes(), tagBytes(root.getCompoundOrEmpty(TrailShrine.STATE_KEY))),
                msg + " (trail_shrine_v1 bytes)");
        }
    }

    private static int countAllOwnedItems(
            ServerPlayer p, ServerLevel level, BlockPos center, double radius, Item item, Set<UUID> preDrops) {
        int total = countItem(p, item);
        if (p.getOffhandItem().is(item)) {
            total += p.getOffhandItem().getCount();
        }
        ItemStack cursor = p.containerMenu.getCarried();
        if (cursor.is(item)) {
            total += cursor.getCount();
        }
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack equipped = p.getItemBySlot(slot);
            if (equipped.is(item)) {
                total += equipped.getCount();
            }
        }
        for (ItemEntity drop : newItemEntitiesAround(level, center, radius, preDrops)) {
            if (drop.getItem().is(item)) {
                total += drop.getItem().getCount();
            }
        }
        return total;
    }

    private static void assertInventoryUnchanged(GameTestHelper c, ServerPlayer p, List<ItemStack> before, String msg) {
        for (int i = 0; i < MAIN_INV_SIZE; i++) {
            c.assertTrue(ItemStack.matches(p.getInventory().getItem(i), before.get(i)), msg + " (slot " + i + ")");
        }
    }

    private static byte[] tagBytes(CompoundTag tag) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            NbtIo.write(tag, new DataOutputStream(baos));
            return baos.toByteArray();
        } catch (IOException e) {
            throw new AssertionError("Failed to serialize CompoundTag for byte-level assertion", e);
        }
    }

    private static BlockState[] snapshotVolume(ServerLevel level, BlockPos origin) {
        BlockState[] states = new BlockState[TrailShrine.WIDTH * TrailShrine.HEIGHT * TrailShrine.DEPTH];
        int i = 0;
        for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
            for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                    states[i++] = level.getBlockState(origin.offset(dx, dy, dz));
                }
            }
        }
        return states;
    }

    private static void assertVolumeMatches(GameTestHelper c, ServerLevel level, BlockPos origin, BlockState[] expected, String label) {
        int i = 0;
        for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
            for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    BlockState actual = level.getBlockState(pos);
                    c.assertTrue(actual.equals(expected[i]),
                        label + " mismatch at offset (" + dx + "," + dy + "," + dz + "): expected "
                            + expected[i] + " got " + actual);
                    i++;
                }
            }
        }
    }

    private static void assertShrineBlueprint(GameTestHelper c, ServerLevel level, BlockPos origin) {
        c.assertValueEqual(TrailShrine.WIDTH, 3, "Shrine width is 3");
        c.assertValueEqual(TrailShrine.HEIGHT, 4, "Shrine height is 4");
        c.assertValueEqual(TrailShrine.DEPTH, 3, "Shrine depth is 3");

        int chiseled = 0;
        int bottomSlabs = 0;
        int mossy = 0;
        int walls = 0;
        int lanterns = 0;
        int air = 0;
        int other = 0;
        int totalCells = 0;

        for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
            for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                    totalCells++;
                    BlockPos pos = origin.offset(dx, dy, dz);
                    c.assertTrue(level.getBlockEntity(pos) == null, "Shrine must not create block entities at " + pos);
                    BlockState state = level.getBlockState(pos);
                    if (dy == 0 && dx == 1 && dz == 1) {
                        c.assertTrue(state.is(Blocks.MOSSY_STONE_BRICKS),
                            "Center anchor (1,0,1) must be Mossy Stone Bricks, got " + state);
                        mossy++;
                    } else if (dy == 0 && (dx == 0 || dx == 2) && (dz == 0 || dz == 2)) {
                        c.assertTrue(state.is(Blocks.CHISELED_STONE_BRICKS),
                            "Corner (" + dx + ",0," + dz + ") must be Chiseled Stone Bricks, got " + state);
                        chiseled++;
                    } else if (dy == 0) {
                        c.assertTrue(state.is(Blocks.STONE_BRICK_SLAB)
                                && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM
                                && !state.getValue(SlabBlock.WATERLOGGED),
                            "Edge (" + dx + ",0," + dz + ") must be dry bottom Stone Brick Slab, got " + state);
                        bottomSlabs++;
                    } else if (dx == 1 && dz == 1 && (dy == 1 || dy == 2)) {
                        c.assertTrue(state.is(Blocks.STONE_BRICK_WALL),
                            "Pillar (1," + dy + ",1) must be Stone Brick Wall, got " + state);
                        walls++;
                    } else if (dx == 1 && dy == 3 && dz == 1) {
                        c.assertTrue(state.is(Blocks.LANTERN)
                                && !state.getValue(LanternBlock.HANGING)
                                && !state.getValue(LanternBlock.WATERLOGGED)
                                && state.canSurvive(level, pos),
                            "Crown (1,3,1) must be standing dry Lantern satisfying canSurvive(), got " + state);
                        lanterns++;
                    } else if (state.isAir()) {
                        air++;
                    } else {
                        other++;
                    }
                }
            }
        }

        c.assertValueEqual(totalCells, 36, "Volume spans all 36 cells of 3x4x3 footprint");
        c.assertValueEqual(other, 0, "Zero unexpected non-blueprint blocks in 3x4x3 volume");
        c.assertValueEqual(chiseled, 4, "Blueprint has 4 Chiseled Stone Bricks");
        c.assertValueEqual(bottomSlabs, 4, "Blueprint has 4 bottom Stone Brick Slabs");
        c.assertValueEqual(mossy, 1, "Blueprint has 1 Mossy Stone Bricks anchor");
        c.assertValueEqual(walls, 2, "Blueprint has 2 Stone Brick Walls");
        c.assertValueEqual(lanterns, 1, "Blueprint has 1 standing Lantern");
        c.assertValueEqual(air, 24, "Blueprint leaves 24 Air cells inside 3x4x3 volume");
        c.assertTrue(level.getBlockState(origin.offset(1, 3, 1)).is(Blocks.LANTERN)
                && !level.getBlockState(origin.offset(1, 3, 1)).getValue(LanternBlock.HANGING),
            "Crown lantern sits at origin + (1,3,1)");
        c.assertTrue(level.getEntities((Entity) null, footprintBox(origin), e -> !(e instanceof ServerPlayer)).isEmpty(),
            "Shrine generation spawns zero entities");
        c.assertTrue(TrailShrine.isIntact(level, origin), "Placed shrine reports isIntact == true");
    }

    private static Set<UUID> itemEntityIdsAround(ServerLevel level, BlockPos center, double radius) {
        Set<UUID> ids = new HashSet<>();
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(radius))) {
            ids.add(item.getUUID());
        }
        return ids;
    }

    private static List<ItemEntity> newItemEntitiesAround(ServerLevel level, BlockPos center, double radius, Set<UUID> before) {
        List<ItemEntity> spawned = new ArrayList<>();
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(radius))) {
            if (!before.contains(item.getUUID())) {
                spawned.add(item);
            }
        }
        return spawned;
    }

    private static BlockPos findUnloadedOrigin(ServerLevel level, int y) {
        for (int cx = 200; cx < 400; cx += 4) {
            int cz = 200;
            if (level.getChunkSource().getChunkNow(cx, cz) == null
                    && level.getChunkSource().getChunkNow(cx + 1, cz) == null
                    && level.getChunkSource().getChunkNow(cx, cz + 1) == null
                    && level.getChunkSource().getChunkNow(cx + 1, cz + 1) == null) {
                return new BlockPos((cx << 4) + 14, y, (cz << 4) + 14);
            }
        }
        throw new AssertionError("Could not locate an unloaded chunk pair for TrailShrine test");
    }

    private static TrailShrine.ShrineRecord findOnlyNewShrine(
            GameTestHelper c, Scenario s, BlockPos origin, String label) {
        Optional<TrailShrine.ShrineRecord> found = TrailShrine.findShrineAt(c.getLevel(), origin.offset(1, 3, 1));
        c.assertTrue(found.isPresent(), label + " registered shrine is discoverable by findShrineAt");
        TrailShrine.ShrineRecord record = found.get();
        s.trackShrine(record.id());
        c.assertValueEqual(record.origin(), origin, label + " shrine record origin matches");
        c.assertValueEqual(record.mode(), GameModes.Mode.SURVIVAL.name(), label + " shrine mode is SURVIVAL");
        return record;
    }

    private static void assertNoUnpairedSurrogates(GameTestHelper c, String text, String label) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                c.assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)),
                    label + " must not contain unpaired high surrogate at index " + i);
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                c.assertTrue(false, label + " must not contain unpaired low surrogate at index " + i);
            }
        }
    }

    private static void assertCleanCrossplayText(GameTestHelper c, String text, String label) {
        assertNoUnpairedSurrogates(c, text, label);
        text.codePoints().forEach(cp -> {
            c.assertTrue(cp != '§', label + " must not contain section sign");
            c.assertTrue(!Character.isISOControl(cp), label + " must not contain ISO control U+" + Integer.toHexString(cp));
            c.assertTrue(Character.getType(cp) != Character.FORMAT, label + " must not contain FORMAT U+" + Integer.toHexString(cp));
            c.assertTrue(cp < 0xE000 || cp > 0xF8FF, label + " must not contain Bedrock PUA U+" + Integer.toHexString(cp));
        });
    }

    @GameTest(maxTicks = 1200)
    public void placeAndClaimViaCommandAndInteract(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-op1", 2);
            NativeSessionFixture.Joined p1 = s.joinSurvivor("shrine-p1", 6);
            NativeSessionFixture.Joined p2 = s.joinSurvivor("shrine-p2", 10);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin1 = s.stageAndPrepareOrigin(op, 2, 24);
            BlockPos origin2 = s.stageAndPrepareOrigin(op, 14, 24);
            s.stageSpot(op, 2, 24);

            s.await("shrine1 entity chunks load", 120,
                () -> s.entitiesLoaded(origin1) && s.entitiesLoaded(origin2),
                () -> {
                    // Place shrine #1 via real OP2 command.
                    CommandResult placed1 = runAsPlayer(op, "shrine place RidgeCamp");
                    c.assertValueEqual(placed1.code(), 1, "OP2 /shrine place RidgeCamp succeeds: " + placed1.allText());
                    assertShrineBlueprint(c, level, origin1);
                    TrailShrine.ShrineRecord shrine1 = findOnlyNewShrine(c, s, origin1, "RidgeCamp");
                    c.assertValueEqual(shrine1.label(), "RidgeCamp", "Label stored accurately");

                    // Unrelated block click returns InteractionResult.PASS.
                    BlockPos stonePos = origin1.offset(-2, -1, 0);
                    s.saveBlock(stonePos);
                    level.setBlock(stonePos, Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                    c.assertValueEqual(
                        TrailShrine.onUseBlock(p1.player, level, InteractionHand.MAIN_HAND, hitAt(stonePos)),
                        InteractionResult.PASS,
                        "Unrelated block click returns PASS");

                    // Ordinary Survival player p1 stands next to shrine #1 -> NO passive proximity claim.
                    s.movePlayerTo(p1, origin1.offset(1, 1, 4));
                    s.later(10, () -> {
                        c.assertTrue(TrailShrine.claimedIds(p1.player, GameModes.Mode.SURVIVAL).isEmpty(),
                            "Standing near shrine does not passively claim it");
                        c.assertValueEqual(countItem(p1.player, Items.BREAD), 0, "No passive Bread");
                        c.assertValueEqual(countItem(p1.player, Items.EMERALD), 0, "No passive Emerald");
                        c.assertValueEqual(p1.player.totalExperience, 0, "No passive XP");

                        // Right-click shrine #1 via real UseBlockCallback -> exact 2 Bread + 1 Emerald + 25 XP.
                        InteractionResult clickResult = useBlockCallback(p1.player, origin1.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                        c.assertTrue(clickResult != InteractionResult.PASS, "Shrine right-click is handled");
                        c.assertValueEqual(countItem(p1.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                            "Right-click grants exact 2 Bread");
                        c.assertValueEqual(countItem(p1.player, Items.EMERALD), TrailShrine.REWARD_EMERALD,
                            "Right-click grants exact 1 Emerald");
                        c.assertValueEqual(p1.player.totalExperience, TrailShrine.REWARD_XP,
                            "Right-click grants exact 25 XP");
                        c.assertTrue(TrailShrine.claimedIds(p1.player, GameModes.Mode.SURVIVAL).contains(shrine1.id()),
                            "Claimed IDs include shrine #1");

                        // Second player p2 claims shrine #1 via real /shrine claim command.
                        s.movePlayerTo(p2, origin1.offset(1, 1, 4));
                        CommandResult claimCmd = runAsPlayer(p2, "shrine claim");
                        c.assertValueEqual(claimCmd.code(), 1, "/shrine claim succeeds for p2: " + claimCmd.allText());
                        c.assertValueEqual(countItem(p2.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                            "/shrine claim grants 2 Bread");
                        c.assertValueEqual(countItem(p2.player, Items.EMERALD), TrailShrine.REWARD_EMERALD,
                            "/shrine claim grants 1 Emerald");
                        c.assertValueEqual(p2.player.totalExperience, TrailShrine.REWARD_XP,
                            "/shrine claim grants 25 XP");
                        c.assertTrue(TrailShrine.claimedIds(p2.player, GameModes.Mode.SURVIVAL).contains(shrine1.id()),
                            "p2 claimed IDs include shrine #1");

                        // Place shrine #2 and verify /shrine discover alias after cooldown elapses.
                        s.stageSpot(op, 14, 24);
                        CommandResult placed2 = runAsPlayer(op, "shrine place ValleyWatch");
                        c.assertValueEqual(placed2.code(), 1, "OP2 /shrine place ValleyWatch succeeds: " + placed2.allText());
                        TrailShrine.ShrineRecord shrine2 = findOnlyNewShrine(c, s, origin2, "ValleyWatch");

                        // Verify /shrine off disables click-claim and /shrine on re-enables it; idempotent repeats skip disk save.
                        try {
                            Path saveFile = GameModes.savedPlayerFile(server, p1.player.getUUID());
                            CommandResult off1 = runAsPlayer(p1, "shrine off");
                            c.assertValueEqual(off1.code(), 1, "/shrine off succeeds");
                            c.assertTrue(!TrailShrine.interactEnabled(p1.player), "interactEnabled is false after /shrine off");
                            c.assertTrue(Files.exists(saveFile), "State-changing /shrine off saves player .dat");

                            byte[] afterOff = Files.readAllBytes(saveFile);
                            GameModes.state(p1.player).putString("trail_shrine_canary", "unsaved-1");
                            s.onClose(() -> GameModes.state(p1.player).remove("trail_shrine_canary"));
                            CommandResult off2 = runAsPlayer(p1, "shrine off");
                            c.assertValueEqual(off2.code(), 1, "Idempotent /shrine off succeeds");
                            c.assertTrue(Arrays.equals(afterOff, Files.readAllBytes(saveFile)),
                                "Idempotent repeat /shrine off skips redundant disk save");

                            // Click on shrine #2 while /shrine off MUST return PASS and leave it unclaimed.
                            s.movePlayerTo(p1, origin2.offset(1, 1, 4));
                            long claimStart = level.getGameTime();
                            InteractionResult offClick = TrailShrine.onUseBlock(
                                p1.player, level, InteractionHand.MAIN_HAND, hitAt(origin2.offset(1, 3, 1)));
                            c.assertValueEqual(offClick, InteractionResult.PASS,
                                "Shrine click returns PASS while /shrine off");
                            c.assertTrue(!TrailShrine.claimedIds(p1.player, GameModes.Mode.SURVIVAL).contains(shrine2.id()),
                                "Shrine #2 remains unclaimed after click with /shrine off");

                            // Turn back ON -> saves once; idempotent repeat /shrine on skips disk save.
                            CommandResult on1 = runAsPlayer(p1, "shrine on");
                            c.assertValueEqual(on1.code(), 1, "/shrine on succeeds");
                            c.assertTrue(TrailShrine.interactEnabled(p1.player), "interactEnabled is true after /shrine on");
                            byte[] afterOn = Files.readAllBytes(saveFile);
                            c.assertTrue(!Arrays.equals(afterOff, afterOn),
                                "State-changing /shrine on flushes player .dat");

                            GameModes.state(p1.player).putString("trail_shrine_canary", "unsaved-2");
                            CommandResult on2 = runAsPlayer(p1, "shrine on");
                            c.assertValueEqual(on2.code(), 1, "Idempotent /shrine on succeeds");
                            c.assertTrue(Arrays.equals(afterOn, Files.readAllBytes(saveFile)),
                                "Idempotent repeat /shrine on skips redundant disk save");

                            // Wait for cooldown then claim shrine #2 via /shrine discover alias.
                            s.await("p1 cooldown elapses for shrine #2", 80,
                                () -> level.getGameTime() - claimStart >= TrailShrine.CLAIM_COOLDOWN_TICKS + 1L,
                                () -> {
                                    CommandResult discover = runAsPlayer(p1, "shrine discover");
                                    c.assertValueEqual(discover.code(), 1,
                                        "/shrine discover alias claims shrine #2: " + discover.allText());
                                    c.assertTrue(TrailShrine.claimedIds(p1.player, GameModes.Mode.SURVIVAL).contains(shrine2.id()),
                                        "p1 claimed IDs now include shrine #2");
                                    c.assertValueEqual(countItem(p1.player, Items.BREAD), TrailShrine.REWARD_BREAD * 2,
                                        "Total Bread after 2 shrines");
                                    c.assertValueEqual(countItem(p1.player, Items.EMERALD), TrailShrine.REWARD_EMERALD * 2,
                                        "Total Emerald after 2 shrines");
                                    c.assertValueEqual(p1.player.totalExperience, TrailShrine.REWARD_XP * 2,
                                        "Total XP after 2 shrines");
                                    s.succeed();
                                });
                        } catch (IOException e) {
                            throw new AssertionError("Failed reading player .dat for idempotency check", e);
                        }
                    });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void antiRefarmAndAntiExploitGuards(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined nonOp = s.joinSurvivor("shrine-no", 2);
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-op2", 6);
            NativeSessionFixture.Joined claimant = s.joinSurvivor("shrine-clm", 10);

            BlockPos origin1 = s.stageAndPrepareOrigin(nonOp, 2, 24);
            BlockPos origin2 = s.stageAndPrepareOrigin(op, 12, 24);
            BlockPos fakeOrigin = s.stageAndPrepareOrigin(op, 22, 24);
            s.stageSpot(nonOp, 2, 24);

            s.await("anti-exploit chunks load", 120,
                () -> s.entitiesLoaded(origin1) && s.entitiesLoaded(origin2) && s.entitiesLoaded(fakeOrigin),
                () -> {
                    // 1. Non-OP Survival player cannot place or conjure blocks.
                    CommandResult nonOpPlace = runAsPlayer(nonOp, "shrine place Conjured");
                    c.assertValueEqual(nonOpPlace.code(), 0, "Non-OP /shrine place is refused");
                    c.assertTrue(s.newShrineIds().isEmpty(), "Refused non-OP placement creates zero shrine entries");
                    c.assertTrue(level.getBlockState(origin1.offset(1, 3, 1)).isAir(),
                        "Refused non-OP placement conjures zero blocks");

                    // Forged elevated source on actual non-OP player still fails hasCommandPermission.
                    CommandSourceStack forgedStack = nonOp.player.createCommandSourceStack()
                        .withPermission(PermissionSet.ALL_PERMISSIONS);
                    c.assertFalse(TrailShrine.hasCommandPermission(forgedStack),
                        "Forged elevated source fails hasCommandPermission for non-OP");
                    CommandResult forgedRes = callPlaceRaw(nonOp, forgedStack, origin1, "Forged", null);
                    c.assertValueEqual(forgedRes.code(), 0, "Forged elevated source cannot place shrine");

                    // 2. OP2 delegated `execute as <OP2>` and stripped-permission sources are refused.
                    OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
                    CommandSourceStack strippedStack = op.player.createCommandSourceStack()
                        .withPermission(PermissionSet.NO_PERMISSIONS);
                    c.assertFalse(TrailShrine.hasCommandPermission(strippedStack),
                        "Stripped permission source fails hasCommandPermission even for OP2");
                    CommandResult strippedRes = callPlaceRaw(op, strippedStack, origin1, "Stripped", null);
                    c.assertValueEqual(strippedRes.code(), 0, "Stripped source cannot place shrine");

                    MessageCapture consoleCapture = new MessageCapture();
                    CommandSourceStack delegatedStack = server.createCommandSourceStack()
                        .withEntity(op.player).withSource(consoleCapture);
                    c.assertFalse(TrailShrine.hasCommandPermission(delegatedStack),
                        "Delegated execute-as source fails hasCommandPermission");
                    var root = server.getCommands().getDispatcher().getRoot().getChild("shrine");
                    c.assertTrue(root != null, "/shrine command is registered");
                    int execAsCode = 0;
                    try {
                        execAsCode = server.getCommands().getDispatcher().execute(
                            "execute as " + op.player.getScoreboardName() + " run shrine place Delegated",
                            server.createCommandSourceStack().withSource(consoleCapture));
                    } catch (CommandSyntaxException ignored) {
                        execAsCode = 0;
                    }
                    c.assertValueEqual(execAsCode, 0, "Delegated `execute as <OP2> run shrine place` is refused");
                    c.assertTrue(s.newShrineIds().isEmpty(), "Delegated refusal registers zero shrines");

                    // 3. Place shrine #1 and shrine #2 legitimately as OP2.
                    s.stageSpot(op, 2, 24);
                    c.assertValueEqual(runAsPlayer(op, "shrine place First").code(), 1, "OP2 places shrine #1");
                    TrailShrine.ShrineRecord shrine1 = findOnlyNewShrine(c, s, origin1, "First");

                    s.stageSpot(op, 12, 24);
                    c.assertValueEqual(runAsPlayer(op, "shrine place Second").code(), 1, "OP2 places shrine #2");
                    TrailShrine.ShrineRecord shrine2 = findOnlyNewShrine(c, s, origin2, "Second");

                    // 4. Claimant claims shrine #1 via interact; repeat interact & /shrine claim MUST fail.
                    s.movePlayerTo(claimant, origin1.offset(1, 1, 4));
                    long firstClaimTick = level.getGameTime();
                    InteractionResult firstClick = useBlockCallback(
                        claimant.player, origin1.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                    c.assertTrue(firstClick != InteractionResult.PASS, "First claim click handled");
                    c.assertValueEqual(countItem(claimant.player, Items.BREAD), TrailShrine.REWARD_BREAD, "First Bread grant");
                    c.assertValueEqual(claimant.player.totalExperience, TrailShrine.REWARD_XP, "First XP grant");

                    // Duplicate interact on already-claimed intact shrine returns FAIL with zero extra items/XP.
                    TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                    InteractionResult dupClick = useBlockCallback(
                        claimant.player, origin1.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                    c.assertValueEqual(dupClick, InteractionResult.FAIL,
                        "Repeat interact on already-claimed intact shrine returns FAIL");
                    c.assertValueEqual(countItem(claimant.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                        "Repeat interact grants zero extra Bread");
                    c.assertValueEqual(countItem(claimant.player, Items.EMERALD), TrailShrine.REWARD_EMERALD,
                        "Repeat interact grants zero extra Emerald");
                    c.assertValueEqual(claimant.player.totalExperience, TrailShrine.REWARD_XP,
                        "Repeat interact grants zero extra XP");

                    // Duplicate /shrine claim on same shrine.
                    TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                    CommandResult dupCmd = runAsPlayer(claimant, "shrine claim");
                    c.assertValueEqual(dupCmd.code(), 0, "Repeat /shrine claim on same shrine is refused");
                    c.assertValueEqual(countItem(claimant.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                        "Repeat command grants zero extra Bread");
                    c.assertValueEqual(claimant.player.totalExperience, TrailShrine.REWARD_XP,
                        "Repeat command grants zero extra XP");

                    // 5. Cooldown refuses rapid claim of a second registered shrine.
                    s.movePlayerTo(claimant, origin2.offset(1, 1, 4));
                    if (level.getGameTime() - firstClaimTick < TrailShrine.CLAIM_COOLDOWN_TICKS) {
                        TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                        CommandResult cdRefusal = runAsPlayer(claimant, "shrine claim");
                        c.assertValueEqual(cdRefusal.code(), 0, "Claim during cooldown is refused");
                        c.assertTrue(!TrailShrine.claimedIds(claimant.player, GameModes.Mode.SURVIVAL).contains(shrine2.id()),
                            "Cooldown refusal leaves shrine #2 unclaimed");
                    }

                    // 6. Breaking a shrine block invalidates isIntact and refuses claim.
                    s.await("cooldown expires before damaged/removed shrine checks", 80,
                        () -> level.getGameTime() - firstClaimTick >= TrailShrine.CLAIM_COOLDOWN_TICKS + 1L,
                        () -> {
                            BlockPos lanternPos = origin2.offset(1, 3, 1);
                            BlockState savedLantern = level.getBlockState(lanternPos);
                            level.setBlock(lanternPos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                            c.assertFalse(TrailShrine.isIntact(level, origin2),
                                "Breaking lantern invalidates isIntact()");
                            TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                            InteractionResult brokenClick = useBlockCallback(
                                claimant.player, origin2.offset(1, 0, 1), InteractionHand.MAIN_HAND);
                            c.assertValueEqual(brokenClick, InteractionResult.PASS,
                                "Right-clicking damaged shrine returns PASS");
                            c.assertTrue(!TrailShrine.claimedIds(claimant.player, GameModes.Mode.SURVIVAL).contains(shrine2.id()),
                                "Damaged shrine click leaves it unclaimed");
                            c.assertValueEqual(countItem(claimant.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                                "Damaged shrine click grants zero extra Bread");
                            c.assertValueEqual(claimant.player.totalExperience, TrailShrine.REWARD_XP,
                                "Damaged shrine click grants zero extra XP");
                            TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                            CommandResult brokenClaim = runAsPlayer(claimant, "shrine claim");
                            c.assertValueEqual(brokenClaim.code(), 0, "Damaged shrine cannot be claimed");
                            c.assertTrue(!TrailShrine.claimedIds(claimant.player, GameModes.Mode.SURVIVAL).contains(shrine2.id()),
                                "Damaged shrine stays unclaimed");
                            level.setBlock(lanternPos, savedLantern, RESTORE_FLAGS);

                            // 6b. Air-cell non-hijacking: right-clicking a block placed in one of the 24 air cells returns PASS.
                            BlockPos airCorner = origin2.offset(0, 1, 0);
                            s.saveBlock(airCorner);
                            BlockState savedAirCorner = level.getBlockState(airCorner);
                            level.setBlock(airCorner, Blocks.CRAFTING_TABLE.defaultBlockState(), RESTORE_FLAGS);
                            try {
                                TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                                InteractionResult airClick = TrailShrine.onUseBlock(
                                    claimant.player, level, InteractionHand.MAIN_HAND, hitAt(airCorner));
                                c.assertValueEqual(airClick, InteractionResult.PASS,
                                    "Right-clicking a block in shrine air corner returns PASS (non-hijacking)");
                                c.assertTrue(!TrailShrine.claimedIds(claimant.player, GameModes.Mode.SURVIVAL).contains(shrine2.id()),
                                    "Air-corner click does not claim shrine #2");
                                c.assertValueEqual(countItem(claimant.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                                    "Air-corner click grants zero extra Bread");
                                c.assertValueEqual(countItem(claimant.player, Items.EMERALD), TrailShrine.REWARD_EMERALD,
                                    "Air-corner click grants zero extra Emerald");
                                c.assertValueEqual(claimant.player.totalExperience, TrailShrine.REWARD_XP,
                                    "Air-corner click grants zero extra XP");
                            } finally {
                                level.setBlock(airCorner, savedAirCorner, RESTORE_FLAGS);
                            }

                            // 7. Hand-built fake shrine copy without a saved shrine ID cannot be claimed.
                            for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
                                for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                                    for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                                        s.saveBlock(fakeOrigin.offset(dx, dy, dz));
                                        level.setBlock(
                                            fakeOrigin.offset(dx, dy, dz),
                                            level.getBlockState(origin2.offset(dx, dy, dz)),
                                            RESTORE_FLAGS);
                                    }
                                }
                            }
                            c.assertTrue(TrailShrine.isIntact(level, fakeOrigin), "Fake copy has identical blocks");
                            c.assertTrue(TrailShrine.findShrineAt(level, fakeOrigin.offset(1, 3, 1)).isEmpty(),
                                "Fake copy has no registered shrine ID");
                            s.movePlayerTo(claimant, fakeOrigin.offset(1, 1, 4));
                            TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                            CommandResult fakeClaim = runAsPlayer(claimant, "shrine claim");
                            c.assertValueEqual(fakeClaim.code(), 0, "Unregistered hand-built shrine cannot be claimed");
                            c.assertValueEqual(
                                TrailShrine.onUseBlock(claimant.player, level, InteractionHand.MAIN_HAND, hitAt(fakeOrigin.offset(1, 3, 1))),
                                InteractionResult.PASS,
                                "Clicking unregistered fake shrine returns PASS");

                            // 8. Removing shrine #2 via /shrine remove refuses claim while preserving shrine #1 claim history.
                            s.movePlayerTo(claimant, origin2.offset(1, 1, 4));
                            CommandResult removed = runAsPlayer(op, "shrine remove " + shrine2.id());
                            c.assertValueEqual(removed.code(), 1, "OP2 /shrine remove succeeds: " + removed.allText());
                            TrailShrine.resetRateLimitForTest(claimant.player.getUUID());
                            CommandResult afterRemove = runAsPlayer(claimant, "shrine claim");
                            c.assertValueEqual(afterRemove.code(), 0, "Removed shrine cannot be claimed");
                            c.assertTrue(TrailShrine.claimedIds(claimant.player, GameModes.Mode.SURVIVAL).contains(shrine1.id()),
                                "Removing shrine #2 never erases shrine #1 claim history");
                            c.assertValueEqual(countItem(claimant.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                                "All exploit attempts yielded zero extra Bread");
                            c.assertValueEqual(claimant.player.totalExperience, TrailShrine.REWARD_XP,
                                "All exploit attempts yielded zero extra XP");
                            s.succeed();
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void fullInventoryLeavesRewardUnclaimed(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-fop", 2);
            NativeSessionFixture.Joined p = s.joinSurvivor("shrine-full", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("full-inv chunk loads", 120, () -> s.entitiesLoaded(origin), () -> {
                c.assertValueEqual(runAsPlayer(op, "shrine place FullCheck").code(), 1, "OP2 places shrine");
                TrailShrine.ShrineRecord shrine = findOnlyNewShrine(c, s, origin, "FullCheck");
                s.movePlayerTo(p, origin.offset(1, 1, 4));

                // Fill all 36 main inventory slots with non-stackable vanilla items (stone shovels).
                for (int i = 0; i < MAIN_INV_SIZE; i++) {
                    p.player.getInventory().setItem(i, new ItemStack(Items.STONE_SHOVEL));
                }
                PlayerPersistence.save(p.player);
                Path saveFile = GameModes.savedPlayerFile(server, p.player.getUUID());

                try {
                    byte[] beforeSave = Files.readAllBytes(saveFile);
                    List<ItemStack> fullSnap = snapshotInventory(p.player);
                    int xpBefore = p.player.totalExperience;
                    Set<UUID> dropsBefore = itemEntityIdsAround(level, p.player.blockPosition(), 6.0);

                    // Attempt /shrine claim with completely full inventory.
                    CommandResult cmdFull = runAsPlayer(p, "shrine claim");
                    c.assertValueEqual(cmdFull.code(), 0, "/shrine claim refuses full inventory");
                    assertInventoryUnchanged(c, p.player, fullSnap, "Full-inventory /shrine claim leaves all 36 slots intact");
                    c.assertValueEqual(p.player.totalExperience, xpBefore, "Full-inventory /shrine claim grants 0 XP");
                    c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).isEmpty(),
                        "Full-inventory /shrine claim leaves shrine unclaimed");
                    c.assertTrue(newItemEntitiesAround(level, p.player.blockPosition(), 6.0, dropsBefore).isEmpty(),
                        "Full-inventory /shrine claim drops 0 items");
                    c.assertTrue(Arrays.equals(beforeSave, Files.readAllBytes(saveFile)),
                        "Full-inventory /shrine claim leaves player .dat unmodified");

                    // Attempt right-click interact with completely full inventory (intact shrine returns FAIL).
                    TrailShrine.resetRateLimitForTest(p.player.getUUID());
                    InteractionResult fullClick = useBlockCallback(p.player, origin.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                    c.assertValueEqual(fullClick, InteractionResult.FAIL,
                        "Full-inventory interact on intact shrine returns FAIL");
                    assertInventoryUnchanged(c, p.player, fullSnap, "Full-inventory interact leaves all 36 slots intact");
                    c.assertValueEqual(p.player.totalExperience, xpBefore, "Full-inventory interact grants 0 XP");
                    c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).isEmpty(),
                        "Full-inventory interact leaves shrine unclaimed");
                    c.assertTrue(newItemEntitiesAround(level, p.player.blockPosition(), 6.0, dropsBefore).isEmpty(),
                        "Full-inventory interact drops 0 items");
                    c.assertTrue(Arrays.equals(beforeSave, Files.readAllBytes(saveFile)),
                        "Full-inventory interact leaves player .dat unmodified");

                    // Free exactly 2 slots (34 and 35) and retry /shrine claim -> clean success.
                    p.player.getInventory().setItem(34, ItemStack.EMPTY);
                    p.player.getInventory().setItem(35, ItemStack.EMPTY);
                    TrailShrine.resetRateLimitForTest(p.player.getUUID());
                    CommandResult retry = runAsPlayer(p, "shrine claim");
                    c.assertValueEqual(retry.code(), 1, "Retry /shrine claim with 2 free slots succeeds: " + retry.allText());
                    c.assertValueEqual(countItem(p.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                        "Retry grants exact 2 Bread");
                    c.assertValueEqual(countItem(p.player, Items.EMERALD), TrailShrine.REWARD_EMERALD,
                        "Retry grants exact 1 Emerald");
                    c.assertValueEqual(p.player.totalExperience - xpBefore, TrailShrine.REWARD_XP,
                        "Retry grants exact 25 XP");
                    c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).contains(shrine.id()),
                        "Retry marks shrine ID claimed");
                    c.assertTrue(newItemEntitiesAround(level, p.player.blockPosition(), 6.0, dropsBefore).isEmpty(),
                        "Retry drops 0 items");
                    for (int i = 0; i < 34; i++) {
                        c.assertTrue(p.player.getInventory().getItem(i).is(Items.STONE_SHOVEL),
                            "Existing shovel preserved in slot " + i);
                    }
                    s.succeed();
                } catch (IOException e) {
                    throw new AssertionError("Failed reading player .dat during full-inventory test", e);
                }
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void placementBoundsProtectionUnloadedChunkAndRollback(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-guard", 2);
            NativeSessionFixture.Joined bystander = s.joinSurvivor("shrine-by", 10);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("guard chunk loads", 120, () -> s.entitiesLoaded(origin), () -> {
                // 1. Protected blocks & containers inside 3x4x3 footprint.
                BlockPos target = origin.offset(1, 0, 1);
                s.saveBlock(target);

                // Chest with contents preserved untouched and zero spill.
                level.setBlock(target, Blocks.CHEST.defaultBlockState(), RESTORE_FLAGS);
                if (level.getBlockEntity(target) instanceof ChestBlockEntity chest) {
                    chest.setItem(0, new ItemStack(Items.DIAMOND, 3));
                }
                try {
                    CommandResult res = runAsPlayer(op, "shrine place ChestBlock");
                    c.assertValueEqual(res.code(), 0, "Refuses placement over chest");
                    c.assertTrue(level.getBlockEntity(target) instanceof ChestBlockEntity existing
                        && existing.getItem(0).is(Items.DIAMOND) && existing.getItem(0).getCount() == 3,
                        "Refused placement preserves chest and diamonds");
                    c.assertTrue(s.newShrineIds().isEmpty(), "Chest refusal adds zero registry entries");
                } finally {
                    if (level.getBlockEntity(target) instanceof ChestBlockEntity chest) {
                        chest.clearContent();
                    }
                    level.setBlock(target, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                }

                List<Block> protectedBlocks = List.of(
                    Blocks.BEDROCK,
                    Blocks.SPAWNER,
                    Blocks.NETHER_PORTAL,
                    Blocks.DIAMOND_ORE,
                    Blocks.OAK_PLANKS);
                for (Block blocked : protectedBlocks) {
                    level.setBlock(target, blocked.defaultBlockState(), RESTORE_FLAGS);
                    try {
                        CommandResult res = runAsPlayer(op, "shrine place ProtectedBlock");
                        c.assertValueEqual(res.code(), 0, "Refuses placement over " + blocked);
                        c.assertTrue(level.getBlockState(target).is(blocked), "Preserves " + blocked + " untouched");
                        c.assertTrue(s.newShrineIds().isEmpty(), "Refusal over " + blocked + " adds zero registry entries");
                    } finally {
                        level.setBlock(target, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                    }
                }

                // 1b. Vertical-boundary DoublePlantBlock straddling top edge (dy = HEIGHT - 1 LOWER, dy = HEIGHT UPPER).
                BlockPos plantLower = origin.offset(0, TrailShrine.HEIGHT - 1, 0);
                BlockPos plantUpper = origin.offset(0, TrailShrine.HEIGHT, 0);
                s.saveBlock(plantLower);
                s.saveBlock(plantUpper);
                BlockState savedPlantLower = level.getBlockState(plantLower);
                BlockState savedPlantUpper = level.getBlockState(plantUpper);
                BlockState tallLower = Blocks.TALL_GRASS.defaultBlockState().setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER);
                BlockState tallUpper = Blocks.TALL_GRASS.defaultBlockState().setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER);
                level.setBlock(plantLower, tallLower, RESTORE_FLAGS);
                level.setBlock(plantUpper, tallUpper, RESTORE_FLAGS);
                try {
                    boolean plantOk = TrailShrine.place(
                        op.player.createCommandSourceStack(), op.player, origin, "TallGrassStraddle", null);
                    c.assertFalse(plantOk, "Refuses DoublePlantBlock straddling vertical footprint top");
                    c.assertTrue(level.getBlockState(plantLower).equals(tallLower),
                        "Preserves DoublePlantBlock LOWER half untouched");
                    c.assertTrue(level.getBlockState(plantUpper).equals(tallUpper),
                        "Preserves DoublePlantBlock UPPER half untouched");
                    c.assertTrue(s.newShrineIds().isEmpty(),
                        "DoublePlantBlock straddle refusal adds zero registry entries");
                } finally {
                    level.setBlock(plantUpper, savedPlantUpper, RESTORE_FLAGS);
                    level.setBlock(plantLower, savedPlantLower, RESTORE_FLAGS);
                }

                // 2. World border and Y-bounds refusals.
                var border = level.getWorldBorder();
                double oldX = border.getCenterX();
                double oldZ = border.getCenterZ();
                double oldSize = border.getSize();
                try {
                    border.setCenter(origin.getX() - 10.0, origin.getZ() + 0.5);
                    border.setSize(6.0);
                    CommandResult borderRes = runAsPlayer(op, "shrine place OutsideBorder");
                    c.assertValueEqual(borderRes.code(), 0, "Refuses footprint outside world border");
                    c.assertTrue(s.newShrineIds().isEmpty(), "World-border refusal adds zero registry entries");
                } finally {
                    border.setCenter(oldX, oldZ);
                    border.setSize(oldSize);
                }

                CommandResult belowMin = callPlaceRaw(
                    op, op.player.createCommandSourceStack(),
                    new BlockPos(origin.getX(), level.getMinY() - 1, origin.getZ()), "BelowMin", null);
                c.assertValueEqual(belowMin.code(), 0, "Refuses origin below min world Y");

                CommandResult aboveMax = callPlaceRaw(
                    op, op.player.createCommandSourceStack(),
                    new BlockPos(origin.getX(), level.getMaxY() - 2, origin.getZ()), "AboveMax", null);
                c.assertValueEqual(aboveMax.code(), 0, "Refuses origin with top above max world Y");

                // 2b. Extreme overflow-prone coordinates must refuse cleanly with zero exceptions, chunk loads, or registry entries.
                for (BlockPos extreme : List.of(
                        new BlockPos(Integer.MAX_VALUE - 1, 64, 0),
                        new BlockPos(Integer.MIN_VALUE + 1, 64, 0),
                        new BlockPos(0, 64, Integer.MAX_VALUE - 1))) {
                    CommandResult overflowRes = callPlaceRaw(
                        op, op.player.createCommandSourceStack(), extreme, "ExtremeOverflow", null);
                    c.assertValueEqual(overflowRes.code(), 0,
                        "Refuses extreme coordinate without overflow: " + extreme.toShortString());
                    c.assertTrue(s.newShrineIds().isEmpty(),
                        "Extreme coordinate refusal adds zero registry entries: " + extreme.toShortString());
                }

                // 3. Unloaded chunk refusal MUST NOT synchronously load the chunk.
                BlockPos farOrigin = findUnloadedOrigin(level, origin.getY());
                int farCx = (farOrigin.getX() + TrailShrine.WIDTH - 1) >> 4;
                int farCz = (farOrigin.getZ() + TrailShrine.DEPTH - 1) >> 4;
                c.assertTrue(level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "Precondition: far footprint chunk starts unloaded");
                CommandResult unloadedRes = callPlaceRaw(
                    op, op.player.createCommandSourceStack(), farOrigin, "Unloaded", null);
                c.assertValueEqual(unloadedRes.code(), 0, "Refuses placement in unloaded chunk");
                c.assertTrue(level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "Unloaded chunk refusal never synchronously loads chunk (" + farCx + "," + farCz + ")");
                c.assertTrue(s.newShrineIds().isEmpty(), "Unloaded chunk refusal adds zero registry entries");

                // 4. Living entities occupying the pillar area block placement (player, ArmorStand, Villager, convergence_friend).
                BlockPos inside = origin.offset(1, 0, 1);
                s.teleportOnly(bystander, inside);
                CommandResult playerBlock = runAsPlayer(op, "shrine place PlayerInside");
                c.assertValueEqual(playerBlock.code(), 0, "Refuses placement overlapping another player");
                s.movePlayerTo(bystander, origin.offset(-6, 0, 0));

                ArmorStand stand = EntityTypes.ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
                c.assertTrue(stand != null, "ArmorStand instantiates");
                stand.snapTo(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
                level.addFreshEntity(stand);
                s.trackEntity(stand);
                try {
                    c.assertValueEqual(runAsPlayer(op, "shrine place StandInside").code(), 0,
                        "Refuses placement overlapping ArmorStand");
                    c.assertTrue(stand.isAlive(), "ArmorStand stays alive after refusal");
                } finally {
                    stand.discard();
                }

                Villager villager = EntityTypes.VILLAGER.create(level, EntitySpawnReason.COMMAND);
                c.assertTrue(villager != null, "Villager instantiates");
                villager.snapTo(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
                level.addFreshEntity(villager);
                s.trackEntity(villager);
                try {
                    c.assertValueEqual(runAsPlayer(op, "shrine place VillagerInside").code(), 0,
                        "Refuses placement overlapping Villager");
                    c.assertTrue(villager.isAlive(), "Villager stays alive after refusal");
                } finally {
                    villager.discard();
                }

                Zombie friend = EntityTypes.ZOMBIE.create(level, EntitySpawnReason.COMMAND);
                c.assertTrue(friend != null, "Zombie instantiates");
                friend.addTag("convergence_friend");
                friend.snapTo(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
                level.addFreshEntity(friend);
                s.trackEntity(friend);
                try {
                    c.assertValueEqual(runAsPlayer(op, "shrine place FriendInside").code(), 0,
                        "Refuses placement overlapping convergence_friend entity");
                    c.assertTrue(friend.isAlive(), "convergence_friend stays alive after refusal");
                } finally {
                    friend.discard();
                }

                // Codex P2-02: Vine inside footprint refuses placement and is preserved untouched.
                BlockPos vinePos = origin.offset(0, 1, 0);
                s.saveBlock(vinePos);
                BlockState savedVine = level.getBlockState(vinePos);
                level.setBlock(vinePos, Blocks.VINE.defaultBlockState(), RESTORE_FLAGS);
                try {
                    boolean vineOk = TrailShrine.place(
                        op.player.createCommandSourceStack(), op.player, origin, "VineBlocked", null);
                    c.assertFalse(vineOk, "Refuses placement with Blocks.VINE inside footprint");
                    c.assertTrue(level.getBlockState(vinePos).is(Blocks.VINE), "Preserves Blocks.VINE untouched");
                    c.assertTrue(s.newShrineIds().isEmpty(), "Vine refusal adds zero registry entries");
                } finally {
                    level.setBlock(vinePos, savedVine, RESTORE_FLAGS);
                }

                // Codex P1-02: Oversized Scale-16 bystander player outside inflate(2.0) whose bounding box intersects footprint.
                var scaleAttr = bystander.player.getAttribute(Attributes.SCALE);
                c.assertTrue(scaleAttr != null, "Bystander has SCALE attribute");
                double origScale = scaleAttr.getBaseValue();
                BlockPos origBystanderPos = bystander.player.blockPosition();
                try {
                    scaleAttr.setBaseValue(16.0);
                    bystander.player.refreshDimensions();
                    // West edge of footprint is origin.x; standing 3.5 blocks west puts center outside inflate(2.0),
                    // while scale-16 player width (9.6 blocks, half-width 4.8) intersects footprintBox.
                    bystander.player.connection.teleport(
                        origin.getX() - 3.5, origin.getY(), origin.getZ() + 1.5, 0f, 0f);
                    bystander.drain();
                    c.assertTrue(bystander.player.getBoundingBox().intersects(footprintBox(origin)),
                        "Precondition: expanded scale-16 AABB genuinely intersects footprintBox");
                    boolean scaledOk = TrailShrine.place(
                        op.player.createCommandSourceStack(), op.player, origin, "ScaledPlayer", null);
                    c.assertFalse(scaledOk, "Refuses placement intersecting scale-16 bystander bounding box");
                    c.assertTrue(s.newShrineIds().isEmpty(), "Scale-16 refusal adds zero registry entries");
                } finally {
                    scaleAttr.setBaseValue(origScale);
                    bystander.player.refreshDimensions();
                    bystander.player.connection.teleport(
                        origBystanderPos.getX() + 0.5, origBystanderPos.getY(), origBystanderPos.getZ() + 0.5, 0f, 0f);
                    bystander.drain();
                }

                // 5. Atomic rollback (including Codex P1-01 suspended SAND) when lantern is sabotaged in beforeVerifyHook.
                level.setBlock(origin.offset(0, 0, 0), Blocks.SAND.defaultBlockState(), RESTORE_FLAGS);
                level.setBlock(origin.offset(1, 0, 1), Blocks.DIRT.defaultBlockState(), RESTORE_FLAGS);
                level.setBlock(origin.offset(2, 0, 2), Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                BlockState[] beforeRollback = snapshotVolume(level, origin);

                boolean rollbackOk = TrailShrine.place(
                    op.player.createCommandSourceStack(),
                    op.player,
                    origin,
                    "RollbackTest",
                    () -> level.setBlock(origin.offset(1, 3, 1), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS));
                c.assertFalse(rollbackOk, "Sabotaged lantern verification causes place() to return false");
                assertVolumeMatches(c, level, origin, beforeRollback,
                    "Atomic rollback restores all 36 blocks to exact pre-placement states");
                c.assertTrue(level.getBlockState(origin.offset(0, 0, 0)).is(Blocks.SAND),
                    "Sand block restored immediately after rollback");
                c.assertTrue(level.getEntitiesOfClass(FallingBlockEntity.class, footprintBox(origin).inflate(2.0)).isEmpty(),
                    "Zero FallingBlockEntity spawned immediately after sand rollback");
                c.assertTrue(s.newShrineIds().isEmpty(),
                    "Atomic rollback creates zero entries in ShrineRegistry");

                s.later(2, () -> {
                    c.assertTrue(level.getBlockState(origin.offset(0, 0, 0)).is(Blocks.SAND),
                        "Sand block remains intact 2 ticks after rollback");
                    c.assertTrue(level.getEntitiesOfClass(FallingBlockEntity.class, footprintBox(origin).inflate(2.0)).isEmpty(),
                        "Zero FallingBlockEntity spawned 2 ticks after sand rollback");

                    // 5b. ChatGPT Web P1-03: Incomplete rollback reports exact failing coordinate and never claims clean rollback.
                    BlockPos brokenCorner = origin.offset(0, 0, 0);
                    BlockState savedCorner = level.getBlockState(brokenCorner);
                    try {
                        op.drain();
                        TrailShrine.resetRateLimitForTest(op.player.getUUID());
                        boolean incompleteOk = TrailShrine.place(
                            op.player.createCommandSourceStack(),
                            op.player,
                            origin,
                            "BrokenRollback",
                            () -> level.setBlock(origin.offset(1, 3, 1), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS),
                            () -> level.setBlock(brokenCorner, Blocks.COBBLESTONE.defaultBlockState(), RESTORE_FLAGS));
                        CommandResult incompleteMsgs = drainMessages(op, incompleteOk ? 1 : 0);
                        c.assertFalse(incompleteOk, "Incomplete rollback causes place() to return false");
                        c.assertTrue(s.newShrineIds().isEmpty(), "Incomplete rollback creates zero registry entries");
                        String msg = incompleteMsgs.allText();
                        String expectedCoord = origin.getX() + "," + origin.getY() + "," + origin.getZ();
                        c.assertTrue(msg.toLowerCase(java.util.Locale.ROOT).contains("rollback incomplete"),
                            "Incomplete rollback reports 'rollback incomplete', got: " + msg);
                        c.assertTrue(msg.contains(expectedCoord),
                            "Incomplete rollback reports failing coordinate " + expectedCoord + ", got: " + msg);
                    } finally {
                        level.setBlock(brokenCorner, savedCorner, RESTORE_FLAGS);
                    }

                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeIsolationScreenAndSpectatorGuards(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-mop", 2);
            NativeSessionFixture.Joined p = s.joinSurvivor("shrine-iso", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("isolation chunk loads", 120, () -> s.entitiesLoaded(origin), () -> {
                c.assertValueEqual(runAsPlayer(op, "shrine place IsoCamp").code(), 1, "OP2 places shrine");
                TrailShrine.ShrineRecord shrine = findOnlyNewShrine(c, s, origin, "IsoCamp");
                s.movePlayerTo(p, origin.offset(1, 1, 4));

                // 1. Mode isolation: claim in SURVIVAL leaves HARDCORE & CREATIVE empty.
                c.assertValueEqual(runAsPlayer(p, "shrine claim").code(), 1, "SURVIVAL claim succeeds");
                c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).contains(shrine.id()),
                    "SURVIVAL bucket contains claimed shrine ID");
                c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.HARDCORE).isEmpty(),
                    "HARDCORE bucket remains empty");
                c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.CREATIVE).isEmpty(),
                    "CREATIVE bucket remains empty");

                // 2. Mode/world mismatch, Adventure GameType, and corrupt active mode ("FUTURE_MODE").
                String origActive = GameModes.state(op.player).getStringOr("active", GameModes.Mode.SURVIVAL.name());
                try {
                    GameModes.state(op.player).putString("active", GameModes.Mode.CREATIVE.name());
                    c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                        "Mode/world mismatch refuses /shrine claim");
                    c.assertValueEqual(runAsPlayer(op, "shrine place Mismatch").code(), 0,
                        "Mode/world mismatch refuses /shrine place");

                    GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());
                    op.player.setGameMode(GameType.ADVENTURE);
                    c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                        "GameType.ADVENTURE refuses /shrine claim");
                    c.assertValueEqual(runAsPlayer(op, "shrine place Adventure").code(), 0,
                        "GameType.ADVENTURE refuses /shrine place");

                    op.player.setGameMode(GameType.SURVIVAL);
                    GameModes.state(op.player).putString("active", "FUTURE_MODE");
                    c.assertTrue(TrailShrine.safeMode(op.player) == null,
                        "Corrupt active mode returns null safely without throwing IllegalStateException");
                    c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                        "Corrupt active mode refuses /shrine claim safely");
                    c.assertValueEqual(runAsPlayer(op, "shrine place Corrupt").code(), 0,
                        "Corrupt active mode refuses /shrine place safely");
                    runAsPlayer(op, "shrine status");
                } finally {
                    op.player.setGameMode(GameType.SURVIVAL);
                    GameModes.state(op.player).putString("active", origActive);
                }

                // 3. Open container screen (emptyScreen == false) refuses /shrine claim and /shrine place.
                op.player.openMenu(new SimpleMenuProvider(
                    (sync, inv, who) -> ChestMenu.threeRows(sync, inv, new SimpleContainer(27)),
                    Component.literal("Open Screen Guard")));
                try {
                    c.assertFalse(InfinityJourney.emptyScreen(op.player),
                        "Precondition: open container makes emptyScreen false");
                    c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                        "Open container refuses /shrine claim");
                    c.assertValueEqual(runAsPlayer(op, "shrine place OpenScreen").code(), 0,
                        "Open container refuses /shrine place");
                } finally {
                    op.player.closeContainer();
                }

                // 4. Spectator receives ZERO chat or overlay messages across commands & right-click interact.
                p.player.setGameMode(GameType.SPECTATOR);
                try {
                    p.drain();
                    for (String cmd : List.of("shrine", "shrine status", "shrine claim", "shrine on")) {
                        TrailShrine.resetRateLimitForTest(p.player.getUUID());
                        CommandResult specCmd = runAsPlayer(p, cmd);
                        c.assertValueEqual(specCmd.totalMessages(), 0,
                            "Spectator must receive zero messages for /" + cmd + ", got: " + specCmd.allText());
                    }
                    TrailShrine.resetRateLimitForTest(p.player.getUUID());
                    p.drain();
                    InteractionResult specClick = useBlockCallback(
                        p.player, origin.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                    CommandResult specClickMsgs = drainMessages(p, 0);
                    c.assertValueEqual(specClick, InteractionResult.PASS,
                        "Spectator shrine click returns PASS");
                    c.assertValueEqual(specClickMsgs.totalMessages(), 0,
                        "Spectator must receive zero messages on shrine click, got: " + specClickMsgs.allText());
                } finally {
                    p.player.setGameMode(GameType.SURVIVAL);
                }

                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void diskPersistenceUnknownFutureFormatAndCrossplaySanitization(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-dop", 2);
            NativeSessionFixture.Joined p = s.joinSurvivor("shrine-disk", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            // 1. Crossplay sanitization & overlay cap checks (independent of world state).
            String dirty = "§aGreen§lBold\n\r\u0007\u202E\u200B\uE000\uE105\uF8FFTrailing§";
            String cleaned = TrailShrine.sanitize(dirty);
            c.assertValueEqual(cleaned, "GreenBoldTrailing",
                "sanitize strips §. pairs, stray §, ISO controls, FORMAT chars, and Bedrock PUA icons");
            assertCleanCrossplayText(c, cleaned, "sanitized output");

            String longDirty = "§a" + "😀".repeat(140) + "\u202E\u200B\uE000\n§";
            String capped = TrailShrine.capOverlay(longDirty);
            int codePoints = capped.codePointCount(0, capped.length());
            c.assertTrue(codePoints <= 120, "capOverlay caps at <= 120 code points, got " + codePoints);
            c.assertValueEqual(codePoints, 120, "capOverlay keeps 120 full emoji code points");
            assertCleanCrossplayText(c, capped, "capped overlay");

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("persistence chunk loads", 120, () -> s.entitiesLoaded(origin), () -> {
                // Dirty placement label is sanitized inside ShrineRegistry too.
                CommandResult placed = runAsPlayer(op, "shrine place §cCamp\u202E\uE000One");
                c.assertValueEqual(placed.code(), 1, "OP2 places shrine with dirty label");
                TrailShrine.ShrineRecord shrine = findOnlyNewShrine(c, s, origin, "SanitizedLabel");
                assertCleanCrossplayText(c, shrine.label(), "saved ShrineRecord label");
                c.assertValueEqual(shrine.label(), "CampOne", "Dirty label sanitized cleanly to CampOne");

                // Claim shrine and toggle /shrine off, then perform REAL disconnect -> disk save -> reconnect.
                s.movePlayerTo(p, origin.offset(1, 1, 4));
                c.assertValueEqual(runAsPlayer(p, "shrine claim").code(), 1, "Initial claim succeeds");
                c.assertValueEqual(runAsPlayer(p, "shrine off").code(), 1, "Initial /shrine off succeeds");

                ServerPlayer stale = p.player;
                s.reconnect(p, reloaded -> {
                    ServerPlayer rp = reloaded.player;
                    c.assertFalse(TrailShrine.isCurrentPlayer(stale), "Disconnected session fails isCurrentPlayer");
                    c.assertTrue(TrailShrine.isCurrentPlayer(rp), "Reconnected session passes isCurrentPlayer");

                    // Registry persisted.
                    boolean shrineStillListed = TrailShrine.shrinesForMode(server, GameModes.Mode.SURVIVAL)
                        .stream().anyMatch(r -> r.id().equals(shrine.id()) && r.origin().equals(origin));
                    c.assertTrue(shrineStillListed, "ShrineRegistry persists across disconnect/reconnect");

                    // Exact NBT schema persisted (Round 2 P1-02/P1-04: mode-keyed interact_claim, strict key allowlist).
                    CompoundTag saved = GameModes.state(rp).getCompoundOrEmpty(TrailShrine.STATE_KEY);
                    c.assertValueEqual(saved.keySet(), Set.of("format", "modes"),
                        "trail_shrine_v1 top-level keys are strictly format + modes");
                    Tag formatTag = saved.get("format");
                    c.assertTrue(formatTag instanceof IntTag && saved.getIntOr("format", -1) == TrailShrine.FORMAT_VERSION,
                        "format is IntTag 1");
                    CompoundTag survivalBucket = saved.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL");
                    Tag interactTag = survivalBucket.get("interact_claim");
                    c.assertTrue(interactTag instanceof ByteTag && survivalBucket.getByteOr("interact_claim", (byte) -1) == (byte) 0,
                        "modes.SURVIVAL.interact_claim is ByteTag 0");
                    Tag lastTickTag = survivalBucket.get("last_claim_tick");
                    c.assertTrue(lastTickTag instanceof LongTag, "last_claim_tick is LongTag");
                    ListTag claimedList = survivalBucket.getListOrEmpty("claimed");
                    boolean idInList = false;
                    for (int i = 0; i < claimedList.size(); i++) {
                        if (shrine.id().equals(claimedList.getStringOr(i, ""))) {
                            idInList = true;
                            break;
                        }
                    }
                    c.assertTrue(idInList, "modes.SURVIVAL.claimed persists exact saved shrine ID");
                    c.assertFalse(TrailShrine.interactEnabled(rp, GameModes.Mode.SURVIVAL),
                        "interactEnabled(SURVIVAL) == false persisted");
                    c.assertTrue(TrailShrine.interactEnabled(rp, GameModes.Mode.HARDCORE),
                        "interactEnabled(HARDCORE) remains default true");
                    c.assertTrue(TrailShrine.interactEnabled(rp, GameModes.Mode.CREATIVE),
                        "interactEnabled(CREATIVE) remains default true");
                    c.assertTrue(TrailShrine.claimedIds(rp, GameModes.Mode.SURVIVAL).contains(shrine.id()),
                        "claimedIds() reflects persisted shrine ID");

                    // 2. Unknown/future format (format = 99 with custom nested payload) fails closed & stays byte-for-byte identical.
                    CompoundTag future = new CompoundTag();
                    future.putInt("format", 99);
                    CompoundTag futureNested = new CompoundTag();
                    futureNested.putString("keep", "v99-payload");
                    futureNested.putInt("schema_rev", 99);
                    future.put("future_nested", futureNested);
                    byte[] futureBytes = tagBytes(future);

                    GameModes.state(rp).put(TrailShrine.STATE_KEY, future.copy());
                    c.assertFalse(TrailShrine.writable(rp), "Future format=99 is not writable");
                    TrailShrine.resetRateLimitForTest(rp.getUUID());
                    c.assertValueEqual(runAsPlayer(reloaded, "shrine claim").code(), 0, "Future format refuses /shrine claim");
                    c.assertValueEqual(runAsPlayer(reloaded, "shrine on").code(), 0, "Future format refuses /shrine on");
                    c.assertValueEqual(runAsPlayer(reloaded, "shrine off").code(), 0, "Future format refuses /shrine off");
                    c.assertTrue(Arrays.equals(futureBytes, tagBytes(GameModes.state(rp).getCompoundOrEmpty(TrailShrine.STATE_KEY))),
                        "Future format=99 CompoundTag remains byte-for-byte identical");

                    // 3. Malformed field types (mode-keyed interact_claim and bad claimed ID) fail closed & stay byte-for-byte identical.
                    List<CompoundTag> malformedCases = new ArrayList<>();

                    CompoundTag badByte = new CompoundTag();
                    badByte.putInt("format", TrailShrine.FORMAT_VERSION);
                    CompoundTag badByteSurvival = new CompoundTag();
                    badByteSurvival.put("interact_claim", ByteTag.valueOf((byte) 2));
                    CompoundTag badByteModes = new CompoundTag();
                    badByteModes.put("SURVIVAL", badByteSurvival);
                    badByte.put("modes", badByteModes);
                    malformedCases.add(badByte);

                    CompoundTag badString = new CompoundTag();
                    badString.putInt("format", TrailShrine.FORMAT_VERSION);
                    CompoundTag badStringSurvival = new CompoundTag();
                    badStringSurvival.put("interact_claim", StringTag.valueOf("yes"));
                    CompoundTag badStringModes = new CompoundTag();
                    badStringModes.put("SURVIVAL", badStringSurvival);
                    badString.put("modes", badStringModes);
                    malformedCases.add(badString);

                    CompoundTag badClaimId = new CompoundTag();
                    badClaimId.putInt("format", TrailShrine.FORMAT_VERSION);
                    ListTag badList = new ListTag();
                    badList.add(StringTag.valueOf("../bad id!"));
                    CompoundTag badSurvival = new CompoundTag();
                    badSurvival.put("interact_claim", ByteTag.valueOf((byte) 1));
                    badSurvival.put("claimed", badList);
                    CompoundTag badModes = new CompoundTag();
                    badModes.put("SURVIVAL", badSurvival);
                    badClaimId.put("modes", badModes);
                    malformedCases.add(badClaimId);

                    for (CompoundTag malformed : malformedCases) {
                        byte[] expectedBytes = tagBytes(malformed);
                        GameModes.state(rp).put(TrailShrine.STATE_KEY, malformed.copy());
                        c.assertFalse(TrailShrine.writable(rp), "Malformed compound is not writable: " + malformed);
                        TrailShrine.resetRateLimitForTest(rp.getUUID());
                        c.assertValueEqual(runAsPlayer(reloaded, "shrine claim").code(), 0,
                            "Malformed compound refuses /shrine claim");
                        c.assertValueEqual(runAsPlayer(reloaded, "shrine on").code(), 0,
                            "Malformed compound refuses /shrine on");
                        c.assertValueEqual(runAsPlayer(reloaded, "shrine off").code(), 0,
                            "Malformed compound refuses /shrine off");
                        c.assertTrue(Arrays.equals(expectedBytes, tagBytes(GameModes.state(rp).getCompoundOrEmpty(TrailShrine.STATE_KEY))),
                            "Malformed CompoundTag remains byte-for-byte identical: " + malformed);
                    }

                    // 4. Refusal rate limiting (1 message per REFUSAL_RATE_LIMIT_TICKS = 20 ticks).
                    GameModes.state(rp).remove(TrailShrine.STATE_KEY);
                    s.movePlayerTo(reloaded, origin.offset(24, 0, 24));
                    TrailShrine.resetRateLimitForTest(rp.getUUID());
                    CommandResult ref1 = runAsPlayer(reloaded, "shrine claim");
                    c.assertValueEqual(ref1.code(), 0, "Far refusal #1 fails");
                    c.assertTrue(ref1.totalMessages() >= 1, "First refusal sends a message");

                    long refTick = level.getGameTime();
                    CommandResult ref2 = runAsPlayer(reloaded, "shrine claim");
                    c.assertValueEqual(ref2.code(), 0, "Far refusal #2 fails");
                    c.assertValueEqual(ref2.totalMessages(), 0,
                        "Immediate repeat refusal within < 20 ticks is rate-limited to 0 messages");

                    s.await("refusal rate-limit window elapses", 60,
                        () -> level.getGameTime() - refTick >= TrailShrine.REFUSAL_RATE_LIMIT_TICKS + 1L,
                        () -> {
                            CommandResult ref3 = runAsPlayer(reloaded, "shrine claim");
                            c.assertValueEqual(ref3.code(), 0, "Far refusal #3 fails");
                            c.assertTrue(ref3.totalMessages() >= 1,
                                "Refusal sends message again after rate-limit window elapses");

                            CommandResult ref4 = runAsPlayer(reloaded, "shrine claim");
                            c.assertValueEqual(ref4.totalMessages(), 0,
                                "Repeat refusal immediately after ref3 is rate-limited again");

                            TrailShrine.resetRateLimitForTest(rp.getUUID());
                            CommandResult ref5 = runAsPlayer(reloaded, "shrine claim");
                            c.assertTrue(ref5.totalMessages() >= 1,
                                "resetRateLimitForTest allows next refusal message immediately");
                            s.succeed();
                        });
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void netherEndColdHaloAndUniversalRefusalInvariant(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-dim", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("overworld anchor loads", 120, () -> s.entitiesLoaded(origin), () -> {
                BlockPos savedOverworldPos = op.player.blockPosition();
                // 1. Explicit Level.OVERWORLD check: Nether and End both map to GameModes.Mode.SURVIVAL
                //    but MUST be refused with zero mutations and zero synchronous chunk loads.
                for (var key : List.of(Level.NETHER, Level.END)) {
                    ServerLevel foreign = server.getLevel(key);
                    c.assertTrue(foreign != null, "Foreign dimension exists: " + key.identifier());
                    c.assertValueEqual(GameModes.of(foreign), GameModes.Mode.SURVIVAL,
                        "Foreign dimension maps to SURVIVAL mode, requiring explicit OVERWORLD check: " + key.identifier());

                    BlockPos coldForeignPos = new BlockPos(3216, 80, 3216);
                    boolean wasLoaded = foreign.getChunkSource().getChunkNow(
                        coldForeignPos.getX() >> 4, coldForeignPos.getZ() >> 4) != null;
                    PlayerSnapshot before = capturePlayerSnapshot(op.player);
                    Set<UUID> dropsBefore = itemEntityIdsAround(foreign, coldForeignPos, 8.0);
                    try {
                        op.player.teleportTo(foreign, 0.5, 100.0, 0.5, Set.of(), 0f, 0f, true);
                        op.drain();
                        TrailShrine.resetRateLimitForTest(op.player.getUUID());
                        CommandResult placeRes = runAsPlayer(op, "shrine place ForeignBlocked");
                        c.assertValueEqual(placeRes.code(), 0,
                            "/shrine place refused in " + key.identifier());
                        TrailShrine.resetRateLimitForTest(op.player.getUUID());
                        CommandResult claimRes = runAsPlayer(op, "shrine claim");
                        c.assertValueEqual(claimRes.code(), 0,
                            "/shrine claim refused in " + key.identifier());
                        boolean directOk = TrailShrine.place(
                            op.player.createCommandSourceStack(), op.player, coldForeignPos, "ColdForeign", null);
                        c.assertFalse(directOk, "Direct place() refused in " + key.identifier());
                        if (!wasLoaded) {
                            c.assertTrue(foreign.getChunkSource().getChunkNow(
                                    coldForeignPos.getX() >> 4, coldForeignPos.getZ() >> 4) == null,
                                "Refused foreign placement must not load cold chunk in " + key.identifier());
                        }
                        assertPlayerSnapshotUnchanged(c, op.player, before,
                            "Refusal in " + key.identifier() + " leaves player state unchanged");
                        c.assertTrue(newItemEntitiesAround(foreign, coldForeignPos, 8.0, dropsBefore).isEmpty(),
                            "Refusal in " + key.identifier() + " drops zero items");
                        c.assertTrue(s.newShrineIds().isEmpty(),
                            "Refusal in " + key.identifier() + " creates zero registry entries");
                    } finally {
                        op.player.teleportTo(
                            level,
                            savedOverworldPos.getX() + 0.5,
                            savedOverworldPos.getY(),
                            savedOverworldPos.getZ() + 0.5,
                            Set.of(), 180f, 0f, true);
                        GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());
                        op.drain();
                    }
                }

                // 2. Cold 4-block neighbor halo chunk check:
                //    Footprint stays inside loaded chunk (cx, cz), while the 4-block halo reaches cold chunk (cx, cz + 1).
                int haloCx = -1;
                int haloCz = 240;
                for (int cx = 240; cx < 420; cx += 6) {
                    if (level.getChunkSource().getChunkNow(cx, haloCz) == null
                            && level.getChunkSource().getChunkNow(cx, haloCz + 1) == null
                            && level.getChunkSource().getChunkNow(cx - 1, haloCz + 1) == null
                            && level.getChunkSource().getChunkNow(cx + 1, haloCz + 1) == null) {
                        haloCx = cx;
                        break;
                    }
                }
                c.assertTrue(haloCx > 0, "Found isolated cold chunk pair for 4-block halo test");

                final int chosenCx = haloCx;
                final int chosenCz = haloCz;
                TicketType haloTicket = new TicketType(++ticketSequence,
                    TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
                ChunkPos hotChunk = new ChunkPos(chosenCx, chosenCz);
                level.getChunkSource().addTicketWithRadius(haloTicket, hotChunk, 0);
                level.getChunk(chosenCx, chosenCz);
                s.onClose(() -> level.getChunkSource().removeTicketWithRadius(haloTicket, hotChunk, 0));

                BlockPos haloOrigin = new BlockPos((chosenCx << 4) + 6, origin.getY(), (chosenCz << 4) + 12);
                s.await("hot chunk entities load while neighbor halo stays cold", 120,
                    () -> level.areEntitiesLoaded(ChunkPos.pack(chosenCx, chosenCz)),
                    () -> {
                        c.assertTrue(level.getChunkSource().getChunkNow(chosenCx, chosenCz) != null,
                            "Precondition: footprint chunk (" + chosenCx + "," + chosenCz + ") is loaded");
                        c.assertTrue(level.getChunkSource().getChunkNow(chosenCx, chosenCz + 1) == null,
                            "Precondition: 4-block halo neighbor chunk (" + chosenCx + "," + (chosenCz + 1) + ") is cold");
                        s.clearFootprint(haloOrigin);
                        BlockState[] haloBefore = snapshotVolume(level, haloOrigin);
                        PlayerSnapshot playerBefore = capturePlayerSnapshot(op.player);

                        TrailShrine.resetRateLimitForTest(op.player.getUUID());
                        boolean haloOk = TrailShrine.place(
                            op.player.createCommandSourceStack(), op.player, haloOrigin, "ColdHalo", null);
                        c.assertFalse(haloOk,
                            "Placement with unloaded 4-block halo chunk (" + chosenCx + "," + (chosenCz + 1) + ") must refuse");
                        c.assertTrue(level.getChunkSource().getChunkNow(chosenCx, chosenCz + 1) == null,
                            "Refused 4-block halo placement must keep neighbor chunk ("
                                + chosenCx + "," + (chosenCz + 1) + ") UNLOADED");
                        assertVolumeMatches(c, level, haloOrigin, haloBefore,
                            "Refused cold-halo placement leaves all 36 blocks untouched");
                        assertPlayerSnapshotUnchanged(c, op.player, playerBefore,
                            "Refused cold-halo placement leaves player state unchanged");
                        c.assertTrue(s.newShrineIds().isEmpty(),
                            "Refused cold-halo placement registers zero shrines");
                        s.succeed();
                    });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void partialExactCapacityMagnetConservationAndDualHand(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-capop", 2);
            NativeSessionFixture.Joined pDual = s.joinSurvivor("shrine-dual", 6);
            NativeSessionFixture.Joined pPartial = s.joinSurvivor("shrine-part", 10);
            NativeSessionFixture.Joined pMagOff = s.joinSurvivor("shrine-moff", 14);
            NativeSessionFixture.Joined pMagOn = s.joinSurvivor("shrine-mon", 18);
            NativeSessionFixture.Joined pHc = s.joinSurvivor("shrine-hc", 22);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin1 = s.stageAndPrepareOrigin(op, 2, 24);
            BlockPos origin2 = s.stageAndPrepareOrigin(op, 12, 24);
            s.stageSpot(op, 2, 24);

            s.await("capacity/dual-hand chunks load", 120,
                () -> s.entitiesLoaded(origin1) && s.entitiesLoaded(origin2),
                () -> {
                    c.assertValueEqual(runAsPlayer(op, "shrine place CapOne").code(), 1, "OP2 places shrine #1");
                    TrailShrine.ShrineRecord shrine1 = findOnlyNewShrine(c, s, origin1, "CapOne");

                    s.stageSpot(op, 12, 24);
                    c.assertValueEqual(runAsPlayer(op, "shrine place CapTwo").code(), 1, "OP2 places shrine #2");
                    TrailShrine.ShrineRecord shrine2 = findOnlyNewShrine(c, s, origin2, "CapTwo");

                    // 1. Geyser Dual-Hand UseBlockCallback safety: OFF_HAND first, then MAIN_HAND, then OFF_HAND again.
                    s.movePlayerTo(pDual, origin1.offset(1, 1, 4));
                    PlayerSnapshot dualBefore = capturePlayerSnapshot(pDual.player);
                    Set<UUID> dualDrops = itemEntityIdsAround(level, pDual.player.blockPosition(), 6.0);
                    pDual.drain();

                    InteractionResult offFirst = useBlockCallback(pDual.player, origin1.offset(1, 3, 1), InteractionHand.OFF_HAND);
                    CommandResult offFirstMsgs = drainMessages(pDual, 0);
                    c.assertValueEqual(offFirst, InteractionResult.FAIL, "OFF_HAND before claim on intact shrine returns FAIL");
                    c.assertValueEqual(offFirstMsgs.chat().size(), 0, "OFF_HAND before claim emits 0 chat messages");
                    c.assertValueEqual(offFirstMsgs.overlay().size(), 0, "OFF_HAND before claim emits 0 overlay messages");
                    assertPlayerSnapshotUnchanged(c, pDual.player, dualBefore, "OFF_HAND before claim mutates nothing");

                    InteractionResult mainClaim = useBlockCallback(pDual.player, origin1.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                    CommandResult mainClaimMsgs = drainMessages(pDual, 1);
                    c.assertValueEqual(mainClaim, InteractionResult.SUCCESS, "MAIN_HAND claims shrine #1 with SUCCESS");
                    c.assertValueEqual(mainClaimMsgs.chat().size(), 1, "MAIN_HAND emits exactly 1 full claim chat message");
                    c.assertValueEqual(mainClaimMsgs.overlay().size(), 1, "MAIN_HAND emits exactly 1 compact claim overlay");
                    int dualOverlayCp = mainClaimMsgs.overlay().get(0).codePointCount(0, mainClaimMsgs.overlay().get(0).length());
                    c.assertTrue(dualOverlayCp <= 60,
                        "MAIN_HAND claim overlay must be <= 60 code points, got " + dualOverlayCp);

                    InteractionResult offSecond = useBlockCallback(pDual.player, origin1.offset(1, 3, 1), InteractionHand.OFF_HAND);
                    CommandResult offSecondMsgs = drainMessages(pDual, 0);
                    c.assertValueEqual(offSecond, InteractionResult.FAIL, "OFF_HAND after claim on intact shrine returns FAIL");
                    c.assertValueEqual(offSecondMsgs.chat().size(), 0, "OFF_HAND after claim emits 0 chat messages");
                    c.assertValueEqual(offSecondMsgs.overlay().size(), 0, "OFF_HAND after claim emits 0 overlay messages");

                    c.assertValueEqual(
                        countAllOwnedItems(pDual.player, level, pDual.player.blockPosition(), 6.0, Items.BREAD, dualDrops),
                        TrailShrine.REWARD_BREAD,
                        "Dual-hand sequence conserves exact 2 Bread (no double reward)");
                    c.assertValueEqual(
                        countAllOwnedItems(pDual.player, level, pDual.player.blockPosition(), 6.0, Items.EMERALD, dualDrops),
                        TrailShrine.REWARD_EMERALD,
                        "Dual-hand sequence conserves exact 1 Emerald (no double reward)");
                    c.assertValueEqual(pDual.player.totalExperience, TrailShrine.REWARD_XP,
                        "Dual-hand sequence grants exact 25 XP");
                    c.assertTrue(newItemEntitiesAround(level, pDual.player.blockPosition(), 6.0, dualDrops).isEmpty(),
                        "Dual-hand sequence drops 0 items");

                    // 2. Partial capacity (35 full non-stackable slots + ONLY 1 free slot): MUST refuse both command & interact.
                    s.movePlayerTo(pPartial, origin1.offset(1, 1, 4));
                    for (int i = 0; i < MAIN_INV_SIZE - 1; i++) {
                        pPartial.player.getInventory().setItem(i, new ItemStack(Items.STONE_SHOVEL));
                    }
                    pPartial.player.getInventory().setItem(MAIN_INV_SIZE - 1, ItemStack.EMPTY);
                    PlayerPersistence.save(pPartial.player);
                    Path partialFile = GameModes.savedPlayerFile(server, pPartial.player.getUUID());
                    try {
                        byte[] partialBytes = Files.readAllBytes(partialFile);
                        PlayerSnapshot partialBefore = capturePlayerSnapshot(pPartial.player);
                        Set<UUID> partialDrops = itemEntityIdsAround(level, pPartial.player.blockPosition(), 6.0);

                        CommandResult partialCmd = runAsPlayer(pPartial, "shrine claim");
                        c.assertValueEqual(partialCmd.code(), 0, "Partial-capacity /shrine claim is refused");
                        assertPlayerSnapshotUnchanged(c, pPartial.player, partialBefore,
                            "Partial-capacity command leaves all slots/offhand/cursor/armor/XP/NBT untouched");
                        c.assertTrue(newItemEntitiesAround(level, pPartial.player.blockPosition(), 6.0, partialDrops).isEmpty(),
                            "Partial-capacity command drops 0 items");
                        c.assertTrue(Arrays.equals(partialBytes, Files.readAllBytes(partialFile)),
                            "Partial-capacity command leaves player .dat unmodified");

                        TrailShrine.resetRateLimitForTest(pPartial.player.getUUID());
                        InteractionResult partialClick = useBlockCallback(
                            pPartial.player, origin1.offset(1, 3, 1), InteractionHand.MAIN_HAND);
                        c.assertValueEqual(partialClick, InteractionResult.FAIL,
                            "Partial-capacity interact on intact shrine returns FAIL");
                        assertPlayerSnapshotUnchanged(c, pPartial.player, partialBefore,
                            "Partial-capacity interact leaves all slots/offhand/cursor/armor/XP/NBT untouched");
                        c.assertTrue(newItemEntitiesAround(level, pPartial.player.blockPosition(), 6.0, partialDrops).isEmpty(),
                            "Partial-capacity interact drops 0 items");
                        c.assertTrue(Arrays.equals(partialBytes, Files.readAllBytes(partialFile)),
                            "Partial-capacity interact leaves player .dat unmodified");
                    } catch (IOException e) {
                        throw new AssertionError("Failed reading partial-capacity player .dat", e);
                    }

                    // 3. Exact capacity + conservation with ItemMagnet OFF.
                    s.movePlayerTo(pMagOff, origin1.offset(1, 1, 4));
                    runAsPlayer(pMagOff, "magnet off");
                    c.assertFalse(ItemMagnet.settings(pMagOff.player).enabled(), "ItemMagnet confirmed OFF");
                    for (int i = 0; i < 34; i++) {
                        pMagOff.player.getInventory().setItem(i, new ItemStack(Items.STONE_SHOVEL));
                    }
                    pMagOff.player.getInventory().setItem(34, new ItemStack(Items.BREAD, 62));
                    pMagOff.player.getInventory().setItem(35, new ItemStack(Items.EMERALD, 63));
                    Set<UUID> offDrops = itemEntityIdsAround(level, pMagOff.player.blockPosition(), 8.0);
                    int offBreadBefore = countAllOwnedItems(pMagOff.player, level, pMagOff.player.blockPosition(), 8.0, Items.BREAD, offDrops);
                    int offEmBefore = countAllOwnedItems(pMagOff.player, level, pMagOff.player.blockPosition(), 8.0, Items.EMERALD, offDrops);
                    c.assertValueEqual(runAsPlayer(pMagOff, "shrine claim").code(), 1,
                        "Exact-capacity claim succeeds with ItemMagnet OFF");
                    c.assertValueEqual(pMagOff.player.getInventory().getItem(34).getCount(), 64, "Bread merged to exact 64 (magnet OFF)");
                    c.assertValueEqual(pMagOff.player.getInventory().getItem(35).getCount(), 64, "Emerald merged to exact 64 (magnet OFF)");
                    c.assertValueEqual(
                        countAllOwnedItems(pMagOff.player, level, pMagOff.player.blockPosition(), 8.0, Items.BREAD, offDrops) - offBreadBefore,
                        TrailShrine.REWARD_BREAD, "Bread conservation delta == +2 (magnet OFF)");
                    c.assertValueEqual(
                        countAllOwnedItems(pMagOff.player, level, pMagOff.player.blockPosition(), 8.0, Items.EMERALD, offDrops) - offEmBefore,
                        TrailShrine.REWARD_EMERALD, "Emerald conservation delta == +1 (magnet OFF)");
                    c.assertValueEqual(pMagOff.player.totalExperience, TrailShrine.REWARD_XP, "XP delta == +25 (magnet OFF)");
                    c.assertTrue(newItemEntitiesAround(level, pMagOff.player.blockPosition(), 8.0, offDrops).isEmpty(),
                        "Exact-capacity claim drops 0 items (magnet OFF)");

                    // 4. Partial refusal + exact capacity + conservation with ItemMagnet ON.
                    s.movePlayerTo(pMagOn, origin2.offset(1, 1, 4));
                    runAsPlayer(pMagOn, "magnet on");
                    c.assertTrue(ItemMagnet.settings(pMagOn.player).enabled(), "ItemMagnet confirmed ON");
                    for (int i = 0; i < MAIN_INV_SIZE - 1; i++) {
                        pMagOn.player.getInventory().setItem(i, new ItemStack(Items.STONE_SHOVEL));
                    }
                    pMagOn.player.getInventory().setItem(MAIN_INV_SIZE - 1, ItemStack.EMPTY);
                    Set<UUID> onDrops = itemEntityIdsAround(level, pMagOn.player.blockPosition(), 8.0);
                    PlayerSnapshot onPartialBefore = capturePlayerSnapshot(pMagOn.player);
                    c.assertValueEqual(runAsPlayer(pMagOn, "shrine claim").code(), 0,
                        "Partial-capacity claim refused with ItemMagnet ON");
                    assertPlayerSnapshotUnchanged(c, pMagOn.player, onPartialBefore,
                        "Partial-capacity refusal with ItemMagnet ON leaves state unchanged");
                    c.assertTrue(newItemEntitiesAround(level, pMagOn.player.blockPosition(), 8.0, onDrops).isEmpty(),
                        "Partial-capacity refusal drops 0 items (magnet ON)");

                    pMagOn.player.getInventory().setItem(34, new ItemStack(Items.BREAD, 62));
                    pMagOn.player.getInventory().setItem(35, new ItemStack(Items.EMERALD, 63));
                    int onBreadBefore = countAllOwnedItems(pMagOn.player, level, pMagOn.player.blockPosition(), 8.0, Items.BREAD, onDrops);
                    int onEmBefore = countAllOwnedItems(pMagOn.player, level, pMagOn.player.blockPosition(), 8.0, Items.EMERALD, onDrops);
                    TrailShrine.resetRateLimitForTest(pMagOn.player.getUUID());
                    c.assertValueEqual(runAsPlayer(pMagOn, "shrine claim").code(), 1,
                        "Exact-capacity claim succeeds with ItemMagnet ON");
                    c.assertValueEqual(pMagOn.player.getInventory().getItem(34).getCount(), 64, "Bread merged to exact 64 (magnet ON)");
                    c.assertValueEqual(pMagOn.player.getInventory().getItem(35).getCount(), 64, "Emerald merged to exact 64 (magnet ON)");
                    c.assertValueEqual(
                        countAllOwnedItems(pMagOn.player, level, pMagOn.player.blockPosition(), 8.0, Items.BREAD, onDrops) - onBreadBefore,
                        TrailShrine.REWARD_BREAD, "Bread conservation delta == +2 (magnet ON)");
                    c.assertValueEqual(
                        countAllOwnedItems(pMagOn.player, level, pMagOn.player.blockPosition(), 8.0, Items.EMERALD, onDrops) - onEmBefore,
                        TrailShrine.REWARD_EMERALD, "Emerald conservation delta == +1 (magnet ON)");
                    c.assertValueEqual(pMagOn.player.totalExperience, TrailShrine.REWARD_XP, "XP delta == +25 (magnet ON)");
                    c.assertTrue(newItemEntitiesAround(level, pMagOn.player.blockPosition(), 8.0, onDrops).isEmpty(),
                        "Exact-capacity claim drops 0 items (magnet ON)");

                    // 5. Hardcore mode isolation: SURVIVAL claim stays in SURVIVAL bucket and cannot cross over.
                    s.movePlayerTo(pHc, origin1.offset(1, 1, 4));
                    c.assertValueEqual(runAsPlayer(pHc, "shrine claim").code(), 1, "pHc claims shrine #1 in SURVIVAL");
                    GameModes.switchNow(pHc.player, GameModes.Mode.HARDCORE, null);
                    s.onClose(() -> GameModes.cancelPending(pHc.player));
                    s.await("pHc enters HARDCORE realm", 200,
                        () -> GameModes.current(pHc.player) == GameModes.Mode.HARDCORE
                            && GameModes.of(pHc.player.level()) == GameModes.Mode.HARDCORE,
                        () -> {
                            c.assertTrue(TrailShrine.claimedIds(pHc.player, GameModes.Mode.SURVIVAL).contains(shrine1.id()),
                                "SURVIVAL bucket retains shrine #1");
                            c.assertTrue(TrailShrine.claimedIds(pHc.player, GameModes.Mode.HARDCORE).isEmpty(),
                                "HARDCORE bucket stays isolated/empty");
                            c.assertTrue(TrailShrine.claimedIds(pHc.player, GameModes.Mode.CREATIVE).isEmpty(),
                                "CREATIVE bucket stays isolated/empty");

                            // 6. Creative mode claim: records discovery without touching inventory/offhand/cursor/armor/XP.
                            GameModes.switchNow(op.player, GameModes.Mode.CREATIVE, null);
                            s.onClose(() -> GameModes.cancelPending(op.player));
                            s.await("op enters CREATIVE realm", 200,
                                () -> GameModes.current(op.player) == GameModes.Mode.CREATIVE
                                    && GameModes.of(op.player.level()) == GameModes.Mode.CREATIVE,
                                () -> {
                                    ServerLevel creativeLevel = op.player.level();
                                    long creativeEnteredTick = creativeLevel.getGameTime();
                                    op.player.setGameMode(GameType.CREATIVE);
                                    op.player.setYRot(180f);
                                    BlockPos cOrigin = TrailShrine.placementOrigin(op.player);
                                    TicketType cTicket = new TicketType(++ticketSequence,
                                        TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
                                    ChunkPos cChunk = new ChunkPos(cOrigin.getX() >> 4, cOrigin.getZ() >> 4);
                                    creativeLevel.getChunkSource().addTicketWithRadius(cTicket, cChunk, 1);
                                    for (int dx = -1; dx <= 1; dx++) {
                                        for (int dz = -1; dz <= 1; dz++) {
                                            creativeLevel.getChunk(cChunk.x() + dx, cChunk.z() + dz);
                                        }
                                    }
                                    Map<BlockPos, BlockState> cSaved = new HashMap<>();
                                    s.onClose(() -> {
                                        cSaved.forEach((pos, st) -> creativeLevel.setBlock(pos, st, RESTORE_FLAGS));
                                        creativeLevel.getChunkSource().removeTicketWithRadius(cTicket, cChunk, 1);
                                    });
                                    for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                                        for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                                            BlockPos support = cOrigin.offset(dx, -1, dz).immutable();
                                            cSaved.putIfAbsent(support, creativeLevel.getBlockState(support));
                                            creativeLevel.setBlock(support, Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                                        }
                                    }
                                    for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
                                        for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                                            for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                                                BlockPos pos = cOrigin.offset(dx, dy, dz).immutable();
                                                cSaved.putIfAbsent(pos, creativeLevel.getBlockState(pos));
                                                creativeLevel.setBlock(pos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                                            }
                                        }
                                    }

                                    // Wait for both 3x3 chunk entity loads and CreativeGearPicker's 3-tick auto-open window.
                                    s.await("creative chunk entities load and picker settles", 120,
                                        () -> {
                                            if (creativeLevel.getGameTime() - creativeEnteredTick < 5L) {
                                                return false;
                                            }
                                            for (int dx = -1; dx <= 1; dx++) {
                                                for (int dz = -1; dz <= 1; dz++) {
                                                    if (!creativeLevel.areEntitiesLoaded(
                                                            ChunkPos.pack(cChunk.x() + dx, cChunk.z() + dz))) {
                                                        return false;
                                                    }
                                                }
                                            }
                                            return true;
                                        },
                                        () -> {
                                            op.player.closeContainer();
                                            c.assertTrue(InfinityJourney.emptyScreen(op.player),
                                                "Creative screen closed cleanly before /shrine place");
                                            CommandResult cPlace = runAsPlayer(op, "shrine place CreativeLog");
                                            c.assertValueEqual(cPlace.code(), 1,
                                                "OP2 places shrine in Creative realm: " + cPlace.allText());
                                            Optional<TrailShrine.ShrineRecord> cFound =
                                                TrailShrine.findShrineAt(creativeLevel, cOrigin.offset(1, 3, 1));
                                            c.assertTrue(cFound.isPresent(), "Creative shrine registered");
                                            TrailShrine.ShrineRecord cShrine = cFound.get();
                                            s.trackShrine(cShrine.id());
                                            c.assertValueEqual(cShrine.mode(), GameModes.Mode.CREATIVE.name(),
                                                "Creative shrine mode is CREATIVE");

                                            op.player.closeContainer();
                                            op.player.getInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 64));
                                            op.player.getInventory().setItem(1, new ItemStack(Items.BREAD, 64));
                                            List<ItemStack> cInvBefore = snapshotInventory(op.player);
                                            ItemStack cOffBefore = op.player.getOffhandItem().copy();
                                            ItemStack cCurBefore = op.player.containerMenu.getCarried().copy();
                                            int cXpBefore = op.player.totalExperience;

                                            CommandResult cClaim = runAsPlayer(op, "shrine claim");
                                            c.assertValueEqual(cClaim.code(), 1,
                                                "Creative claim succeeds: " + cClaim.allText());
                                            c.assertTrue(TrailShrine.claimedIds(op.player, GameModes.Mode.CREATIVE).contains(cShrine.id()),
                                                "CREATIVE bucket records Creative shrine ID");
                                            c.assertTrue(!TrailShrine.claimedIds(op.player, GameModes.Mode.SURVIVAL).contains(cShrine.id()),
                                                "SURVIVAL bucket stays isolated from Creative claim");
                                            c.assertTrue(!TrailShrine.claimedIds(op.player, GameModes.Mode.HARDCORE).contains(cShrine.id()),
                                                "HARDCORE bucket stays isolated from Creative claim");
                                            assertInventoryUnchanged(c, op.player, cInvBefore,
                                                "Creative claim mutates zero main inventory slots");
                                            c.assertTrue(ItemStack.matches(op.player.getOffhandItem(), cOffBefore),
                                                "Creative claim mutates zero offhand");
                                            c.assertTrue(ItemStack.matches(op.player.containerMenu.getCarried(), cCurBefore),
                                                "Creative claim mutates zero cursor");
                                            c.assertValueEqual(op.player.totalExperience, cXpBefore,
                                                "Creative claim grants zero XP");
                                            s.succeed();
                                        });
                                });
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void roundTwoFoundationBoundsReachHeldItemAndFailClosedGuards(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            MinecraftServer server = level.getServer();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-r2op", 2);
            NativeSessionFixture.Joined p = s.joinSurvivor("shrine-r2p", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("r2 guard chunk loads", 120, () -> s.entitiesLoaded(origin), () -> {
                // 1. P1-01: Floating / non-solid / liquid / container dy == -1 support MUST refuse placement.
                BlockPos support = origin.offset(1, -1, 1);
                s.saveBlock(support);
                BlockState savedSupport = level.getBlockState(support);
                try {
                    for (Block badSupport : List.of(Blocks.AIR, Blocks.LAVA)) {
                        level.setBlock(support, badSupport.defaultBlockState(), RESTORE_FLAGS);
                        boolean ok = TrailShrine.place(
                            op.player.createCommandSourceStack(), op.player, origin, "BadSupport", null);
                        c.assertFalse(ok, "Refuses placement with dy == -1 support " + badSupport);
                        c.assertTrue(level.getBlockState(support).is(badSupport), "Preserves dy == -1 " + badSupport);
                        c.assertTrue(s.newShrineIds().isEmpty(), "Bad support adds zero registry entries");
                    }

                    level.setBlock(support, Blocks.CHEST.defaultBlockState(), RESTORE_FLAGS);
                    if (level.getBlockEntity(support) instanceof ChestBlockEntity chest) {
                        chest.setItem(0, new ItemStack(Items.EMERALD, 2));
                    }
                    boolean chestSupportOk = TrailShrine.place(
                        op.player.createCommandSourceStack(), op.player, origin, "ChestSupport", null);
                    c.assertFalse(chestSupportOk, "Refuses placement over chest at dy == -1");
                    c.assertTrue(level.getBlockEntity(support) instanceof ChestBlockEntity existing
                        && existing.getItem(0).is(Items.EMERALD) && existing.getItem(0).getCount() == 2,
                        "Preserves chest and contents at dy == -1");
                    if (level.getBlockEntity(support) instanceof ChestBlockEntity chest) {
                        chest.clearContent();
                    }
                } finally {
                    level.setBlock(support, savedSupport, RESTORE_FLAGS);
                }

                // 2. P2-02: Clearable non-air at dy == HEIGHT - 1 with non-air at dy == HEIGHT above it MUST refuse.
                BlockPos topCell = origin.offset(0, TrailShrine.HEIGHT - 1, 0);
                BlockPos aboveRoof = origin.offset(0, TrailShrine.HEIGHT, 0);
                s.saveBlock(topCell);
                s.saveBlock(aboveRoof);
                BlockState savedTop = level.getBlockState(topCell);
                BlockState savedAbove = level.getBlockState(aboveRoof);
                level.setBlock(topCell, Blocks.SNOW.defaultBlockState(), RESTORE_FLAGS);
                level.setBlock(aboveRoof, Blocks.TORCH.defaultBlockState(), RESTORE_FLAGS);
                try {
                    boolean roofOk = TrailShrine.place(
                        op.player.createCommandSourceStack(), op.player, origin, "AboveRoof", null);
                    c.assertFalse(roofOk, "Refuses clearable top cell with non-air block above roof");
                    c.assertTrue(level.getBlockState(topCell).is(Blocks.SNOW), "Preserves dy == HEIGHT - 1 snow");
                    c.assertTrue(level.getBlockState(aboveRoof).is(Blocks.TORCH), "Preserves dy == HEIGHT torch");
                    c.assertTrue(s.newShrineIds().isEmpty(), "Above-roof refusal adds zero registry entries");
                } finally {
                    level.setBlock(aboveRoof, savedAbove, RESTORE_FLAGS);
                    level.setBlock(topCell, savedTop, RESTORE_FLAGS);
                }

                // 3. Codex-2: Packed 12-bit Y bounds refused in place() and marked unwritable in ShrineRegistry.
                for (int badY : List.of(2047, 2048, -2048, -2049)) {
                    boolean yOk = TrailShrine.place(
                        op.player.createCommandSourceStack(), op.player,
                        new BlockPos(origin.getX(), badY, origin.getZ()), "BadY", null);
                    c.assertFalse(yOk, "Refuses out-of-range packed Y=" + badY);
                    c.assertTrue(s.newShrineIds().isEmpty(), "Bad packed Y adds zero registry entries");
                }

                CompoundTag regData = TrailShrine.registryDataForTest(server);
                CompoundTag regBackup = regData.copy();
                try {
                    for (int badRegY : List.of(2045, -2048)) {
                        CompoundTag badEntry = new CompoundTag();
                        badEntry.putString("id", "shrine-1");
                        badEntry.putString("mode", "SURVIVAL");
                        badEntry.putString("dimension", "minecraft:overworld");
                        badEntry.putInt("x", 0);
                        badEntry.putInt("y", badRegY);
                        badEntry.putInt("z", 0);
                        badEntry.putString("label", "BadY");
                        ListTag list = new ListTag();
                        list.add(badEntry);
                        for (String k : new ArrayList<>(regData.keySet())) {
                            regData.remove(k);
                        }
                        regData.putInt("format", TrailShrine.FORMAT_VERSION);
                        regData.putLong("next_id", 2L);
                        regData.put("shrines", list);
                        TrailShrine.invalidateRegistryCacheForTest(server);
                        c.assertTrue(TrailShrine.shrinesForMode(server, GameModes.Mode.SURVIVAL).isEmpty(),
                            "Registry entry with packed-Y violation y=" + badRegY + " fails closed");
                    }

                    // Codex-2 / P1-05: Registry format=99 and unknown root key refuse claim & report Locked (newer save).
                    for (String modeCase : List.of("format99", "extraKey")) {
                        for (String k : new ArrayList<>(regData.keySet())) {
                            regData.remove(k);
                        }
                        if ("format99".equals(modeCase)) {
                            regData.putInt("format", 99);
                        } else {
                            regData.putInt("format", TrailShrine.FORMAT_VERSION);
                            regData.putLong("next_id", 1L);
                            regData.put("shrines", new ListTag());
                            regData.putInt("extra_key", 1);
                        }
                        TrailShrine.invalidateRegistryCacheForTest(server);
                        byte[] lockedRegBytes = tagBytes(regData);
                        TrailShrine.resetRateLimitForTest(op.player.getUUID());
                        c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                            "Locked registry (" + modeCase + ") refuses /shrine claim");
                        CommandResult lockedStatus = runAsPlayer(op, "shrine status");
                        c.assertTrue(lockedStatus.allText().contains("Locked (newer save)"),
                            "Locked registry (" + modeCase + ") surfaces 'Locked (newer save)', got: "
                                + lockedStatus.allText());
                        c.assertTrue(Arrays.equals(lockedRegBytes, tagBytes(regData)),
                            "Locked registry (" + modeCase + ") remains byte-for-byte untouched");
                    }
                } finally {
                    for (String k : new ArrayList<>(regData.keySet())) {
                        regData.remove(k);
                    }
                    regBackup.keySet().forEach(k -> regData.put(k, regBackup.get(k).copy()));
                    TrailShrine.invalidateRegistryCacheForTest(server);
                }

                // 4. Place shrine #1 cleanly for reach, held-item, open-screen, and NBT allowlist tests.
                c.assertValueEqual(runAsPlayer(op, "shrine place ReachCheck").code(), 1, "OP2 places shrine #1");
                TrailShrine.ShrineRecord shrine1 = findOnlyNewShrine(c, s, origin, "ReachCheck");

                // P1-03: Reach bound (> CLAIM_RADIUS = 5) refuses onUseBlock with PASS.
                s.movePlayerTo(p, origin.offset(1, 1, 10));
                p.player.getInventory().clearContent();
                InteractionResult farClick = TrailShrine.onUseBlock(
                    p.player, level, InteractionHand.MAIN_HAND, hitAt(origin.offset(1, 3, 1)));
                c.assertValueEqual(farClick, InteractionResult.PASS,
                    "onUseBlock beyond CLAIM_RADIUS returns PASS");
                c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).isEmpty(),
                    "Out-of-reach click leaves shrine unclaimed");
                c.assertValueEqual(p.player.totalExperience, 0, "Out-of-reach click grants 0 XP");

                // Claude Web P1: Off-hand Torch safety — pickaxe in MAIN_HAND + 16 torches in OFF_HAND.
                // MAIN_HAND claims once (SUCCESS), OFF_HAND returns FAIL silently (0 messages), zero torch placed,
                // shrine stays intact, and clicking an already-claimed intact shrine holding cobblestone returns FAIL.
                s.movePlayerTo(p, origin.offset(1, 1, 4));
                p.player.getInventory().setItem(p.player.getInventory().getSelectedSlot(), new ItemStack(Items.IRON_PICKAXE));
                p.player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TORCH, 16));
                BlockPos pillarPos = origin.offset(1, 1, 1);
                BlockHitResult sideHit = new BlockHitResult(Vec3.atCenterOf(pillarPos), Direction.SOUTH, pillarPos, false);
                TrailShrine.resetRateLimitForTest(p.player.getUUID());
                p.drain();
                InteractionResult torchMainRes = TrailShrine.onUseBlock(
                    p.player, level, InteractionHand.MAIN_HAND, sideHit);
                CommandResult torchMainMsgs = drainMessages(p, 1);
                c.assertValueEqual(torchMainRes, InteractionResult.SUCCESS,
                    "MAIN_HAND claim holding pickaxe with off-hand torches returns SUCCESS");
                long torchClaimChatCount = torchMainMsgs.chat().stream()
                    .filter(m -> m.contains("TrailShrine claimed"))
                    .count();
                c.assertValueEqual(torchClaimChatCount, 1L,
                    "MAIN_HAND torch-safety claim emits 1 'TrailShrine claimed' chat message, got: "
                        + torchMainMsgs.chat());
                c.assertValueEqual(torchMainMsgs.overlay().size(), 1, "MAIN_HAND torch-safety claim emits 1 overlay");
                c.assertValueEqual(countItem(p.player, Items.BREAD), TrailShrine.REWARD_BREAD, "Claim grants 2 Bread");
                c.assertValueEqual(countItem(p.player, Items.EMERALD), TrailShrine.REWARD_EMERALD, "Claim grants 1 Emerald");
                c.assertValueEqual(p.player.totalExperience, TrailShrine.REWARD_XP, "Claim grants 25 XP");
                c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).contains(shrine1.id()),
                    "Claimed ID recorded");

                p.drain();
                InteractionResult torchOffRes = TrailShrine.onUseBlock(
                    p.player, level, InteractionHand.OFF_HAND, sideHit);
                CommandResult torchOffMsgs = drainMessages(p, 0);
                c.assertValueEqual(torchOffRes, InteractionResult.FAIL,
                    "OFF_HAND holding 16 torches on intact shrine returns FAIL silently");
                c.assertValueEqual(torchOffMsgs.chat().size(), 0, "OFF_HAND torch click emits 0 chat messages");
                c.assertValueEqual(torchOffMsgs.overlay().size(), 0, "OFF_HAND torch click emits 0 overlay messages");
                c.assertTrue(p.player.getOffhandItem().is(Items.TORCH) && p.player.getOffhandItem().getCount() == 16,
                    "Off-hand torch count remains 16 (zero torch placed)");
                c.assertTrue(TrailShrine.isIntact(level, origin), "Shrine remains completely intact");

                p.player.getInventory().setItem(p.player.getInventory().getSelectedSlot(), new ItemStack(Items.COBBLESTONE));
                TrailShrine.resetRateLimitForTest(p.player.getUUID());
                InteractionResult cobbleClaimedRes = TrailShrine.onUseBlock(
                    p.player, level, InteractionHand.MAIN_HAND, sideHit);
                c.assertValueEqual(cobbleClaimedRes, InteractionResult.FAIL,
                    "Clicking already-claimed intact shrine holding cobblestone returns FAIL (blocks placement)");
                c.assertTrue(TrailShrine.isIntact(level, origin), "Shrine remains intact after cobblestone click");
                p.player.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
                p.player.getInventory().setItem(p.player.getInventory().getSelectedSlot(), ItemStack.EMPTY);

                // 5. P1-02: Open container screen refuses /shrine off, /shrine on, and OP2 /shrine remove.
                op.player.openMenu(new SimpleMenuProvider(
                    (sync, inv, who) -> ChestMenu.threeRows(sync, inv, new SimpleContainer(27)),
                    Component.literal("R2 Screen Guard")));
                try {
                    c.assertFalse(InfinityJourney.emptyScreen(op.player), "Precondition: screen open");
                    c.assertValueEqual(runAsPlayer(op, "shrine off").code(), 0, "Open screen refuses /shrine off");
                    c.assertValueEqual(runAsPlayer(op, "shrine on").code(), 0, "Open screen refuses /shrine on");
                    c.assertValueEqual(runAsPlayer(op, "shrine remove " + shrine1.id()).code(), 0,
                        "Open screen refuses /shrine remove");
                    c.assertTrue(TrailShrine.findShrineAt(level, origin.offset(1, 3, 1)).isPresent(),
                        "Refused /shrine remove leaves shrine registered");
                } finally {
                    op.player.closeContainer();
                }

                // P1-02: Mode-keyed interact_claim isolation.
                c.assertValueEqual(runAsPlayer(op, "shrine off").code(), 1, "/shrine off succeeds in SURVIVAL");
                c.assertFalse(TrailShrine.interactEnabled(op.player, GameModes.Mode.SURVIVAL),
                    "SURVIVAL interact_claim is OFF");
                c.assertTrue(TrailShrine.interactEnabled(op.player, GameModes.Mode.HARDCORE),
                    "HARDCORE interact_claim stays ON");
                c.assertTrue(TrailShrine.interactEnabled(op.player, GameModes.Mode.CREATIVE),
                    "CREATIVE interact_claim stays ON");

                // 6. Codex-1: Non-StringTag "active" fails closed without throwing.
                String prevActive = GameModes.state(op.player).getStringOr("active", GameModes.Mode.SURVIVAL.name());
                try {
                    GameModes.state(op.player).putInt("active", 7);
                    c.assertTrue(TrailShrine.safeMode(op.player) == null,
                        "IntTag active=7 returns null from safeMode");
                    TrailShrine.resetRateLimitForTest(op.player.getUUID());
                    c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                        "IntTag active=7 refuses /shrine claim");
                    TrailShrine.resetRateLimitForTest(op.player.getUUID());
                    c.assertValueEqual(runAsPlayer(op, "shrine place BadActive").code(), 0,
                        "IntTag active=7 refuses /shrine place");
                } finally {
                    GameModes.state(op.player).putString("active", prevActive);
                }

                // 7. P1-04: Strict key allowlists on trail_shrine_v1 (top-level & per-mode).
                CompoundTag badTopKey = new CompoundTag();
                badTopKey.putInt("format", TrailShrine.FORMAT_VERSION);
                badTopKey.putInt("future_flag", 1);
                byte[] badTopBytes = tagBytes(badTopKey);
                GameModes.state(op.player).put(TrailShrine.STATE_KEY, badTopKey.copy());
                c.assertFalse(TrailShrine.writable(op.player), "Unknown top-level key fails closed");
                TrailShrine.resetRateLimitForTest(op.player.getUUID());
                c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0, "Unknown top-level key refuses claim");
                c.assertTrue(Arrays.equals(badTopBytes,
                        tagBytes(GameModes.state(op.player).getCompoundOrEmpty(TrailShrine.STATE_KEY))),
                    "Unknown top-level key CompoundTag stays byte-for-byte untouched");

                CompoundTag badModeKey = new CompoundTag();
                badModeKey.putInt("format", TrailShrine.FORMAT_VERSION);
                CompoundTag badModeBucket = new CompoundTag();
                badModeBucket.putInt("future_mode_key", 1);
                CompoundTag badModesWrap = new CompoundTag();
                badModesWrap.put("SURVIVAL", badModeBucket);
                badModeKey.put("modes", badModesWrap);
                byte[] badModeBytes = tagBytes(badModeKey);
                GameModes.state(op.player).put(TrailShrine.STATE_KEY, badModeKey.copy());
                c.assertFalse(TrailShrine.writable(op.player), "Unknown mode key fails closed");
                TrailShrine.resetRateLimitForTest(op.player.getUUID());
                c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0, "Unknown mode key refuses claim");
                c.assertTrue(Arrays.equals(badModeBytes,
                        tagBytes(GameModes.state(op.player).getCompoundOrEmpty(TrailShrine.STATE_KEY))),
                    "Unknown mode key CompoundTag stays byte-for-byte untouched");

                // 7b. Codex P1-05: Incomplete claim buckets and overflowing shrine IDs fail closed & remain untouched.
                List<CompoundTag> incompleteBuckets = new ArrayList<>();

                CompoundTag tickOnly = new CompoundTag();
                tickOnly.putInt("format", TrailShrine.FORMAT_VERSION);
                CompoundTag tickOnlyBucket = new CompoundTag();
                tickOnlyBucket.putLong("last_claim_tick", 10L);
                CompoundTag tickOnlyModes = new CompoundTag();
                tickOnlyModes.put("SURVIVAL", tickOnlyBucket);
                tickOnly.put("modes", tickOnlyModes);
                incompleteBuckets.add(tickOnly);

                CompoundTag claimedOnly = new CompoundTag();
                claimedOnly.putInt("format", TrailShrine.FORMAT_VERSION);
                CompoundTag claimedOnlyBucket = new CompoundTag();
                ListTag oneClaim = new ListTag();
                oneClaim.add(StringTag.valueOf("shrine-1"));
                claimedOnlyBucket.put("claimed", oneClaim);
                CompoundTag claimedOnlyModes = new CompoundTag();
                claimedOnlyModes.put("SURVIVAL", claimedOnlyBucket);
                claimedOnly.put("modes", claimedOnlyModes);
                incompleteBuckets.add(claimedOnly);

                CompoundTag overflowId = new CompoundTag();
                overflowId.putInt("format", TrailShrine.FORMAT_VERSION);
                CompoundTag overflowBucket = new CompoundTag();
                ListTag hugeId = new ListTag();
                hugeId.add(StringTag.valueOf("shrine-99999999999999999999999999"));
                overflowBucket.put("claimed", hugeId);
                overflowBucket.putLong("last_claim_tick", 10L);
                CompoundTag overflowModes = new CompoundTag();
                overflowModes.put("SURVIVAL", overflowBucket);
                overflowId.put("modes", overflowModes);
                incompleteBuckets.add(overflowId);

                for (CompoundTag invalid : incompleteBuckets) {
                    byte[] expectedBytes = tagBytes(invalid);
                    GameModes.state(op.player).put(TrailShrine.STATE_KEY, invalid.copy());
                    c.assertFalse(TrailShrine.writable(op.player),
                        "Incomplete/overflowing bucket fails writable(): " + invalid);
                    TrailShrine.resetRateLimitForTest(op.player.getUUID());
                    c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                        "Incomplete/overflowing bucket refuses /shrine claim: " + invalid);
                    c.assertTrue(Arrays.equals(expectedBytes,
                            tagBytes(GameModes.state(op.player).getCompoundOrEmpty(TrailShrine.STATE_KEY))),
                        "Incomplete/overflowing bucket stays byte-for-byte untouched: " + invalid);
                }

                // 8. P1-05: Future last_claim_tick (now < lastTick) fails closed!
                CompoundTag futureClock = new CompoundTag();
                futureClock.putInt("format", TrailShrine.FORMAT_VERSION);
                CompoundTag fcSurvival = new CompoundTag();
                fcSurvival.putLong("last_claim_tick", server.overworld().getGameTime() + 5000L);
                CompoundTag fcModes = new CompoundTag();
                fcModes.put("SURVIVAL", fcSurvival);
                futureClock.put("modes", fcModes);
                GameModes.state(op.player).put(TrailShrine.STATE_KEY, futureClock);
                TrailShrine.resetRateLimitForTest(op.player.getUUID());
                c.assertValueEqual(runAsPlayer(op, "shrine claim").code(), 0,
                    "Future last_claim_tick (now < lastTick) fails closed");
                c.assertTrue(TrailShrine.claimedIds(op.player, GameModes.Mode.SURVIVAL).isEmpty(),
                    "Future clock skew leaves shrine unclaimed");
                c.assertValueEqual(op.player.totalExperience, 0, "Future clock skew grants 0 XP");

                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void roundTwoHardcoreRealmOffhandOversizedAndUxPolish(GameTestHelper c) {
        run(c, s -> {
            ServerLevel level = c.getLevel();
            NativeSessionFixture.Joined op = s.joinSurvivor("shrine-uxop", 2);
            NativeSessionFixture.Joined p = s.joinSurvivor("shrine-uxp", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);

            BlockPos origin = s.stageAndPrepareOrigin(op, 2, 24);
            s.await("ux chunk loads", 120, () -> s.entitiesLoaded(origin), () -> {
                c.assertValueEqual(runAsPlayer(op, "shrine place RidgeVista").code(), 1, "OP2 places Survival shrine");
                TrailShrine.ShrineRecord shrine = findOnlyNewShrine(c, s, origin, "RidgeVista");

                // 1. /shrine near and /shrine status report nearest unclaimed loaded shrine distance + direction.
                s.movePlayerTo(p, origin.offset(1, 1, 4));
                CommandResult nearRes = runAsPlayer(p, "shrine near");
                c.assertValueEqual(nearRes.code(), 1, "/shrine near succeeds: " + nearRes.allText());
                c.assertTrue(nearRes.allText().contains(shrine.id()) || nearRes.allText().contains("RidgeVista"),
                    "/shrine near references nearest shrine: " + nearRes.allText());
                CommandResult statusRes = runAsPlayer(p, "shrine status");
                c.assertValueEqual(statusRes.code(), 1, "/shrine status succeeds");
                c.assertTrue(statusRes.allText().toLowerCase(java.util.Locale.ROOT).contains("near"),
                    "/shrine status includes nearby shrine hint: " + statusRes.allText());

                // 2. P2-05: Offhand oversized Bread stack (count = 65) refuses claim with zero mutation.
                p.player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.BREAD, 65));
                PlayerSnapshot overBefore = capturePlayerSnapshot(p.player);
                TrailShrine.resetRateLimitForTest(p.player.getUUID());
                c.assertValueEqual(runAsPlayer(p, "shrine claim").code(), 0,
                    "Oversized offhand stack refuses /shrine claim");
                assertPlayerSnapshotUnchanged(c, p.player, overBefore,
                    "Oversized offhand refusal leaves player snapshot untouched");
                p.player.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);

                // 2b. Codex P2-03: XP Integer.MAX_VALUE wrap preflight refuses claim with zero wrap/reward.
                int savedXp = p.player.totalExperience;
                try {
                    p.player.totalExperience = Integer.MAX_VALUE - 5;
                    PlayerSnapshot xpBefore = capturePlayerSnapshot(p.player);
                    TrailShrine.resetRateLimitForTest(p.player.getUUID());
                    c.assertValueEqual(runAsPlayer(p, "shrine claim").code(), 0,
                        "Near-overflow totalExperience refuses /shrine claim");
                    c.assertValueEqual(p.player.totalExperience, Integer.MAX_VALUE - 5,
                        "totalExperience does not wrap or change");
                    assertPlayerSnapshotUnchanged(c, p.player, xpBefore,
                        "XP-overflow refusal leaves inventory/NBT untouched");
                    c.assertTrue(TrailShrine.claimedIds(p.player, GameModes.Mode.SURVIVAL).isEmpty(),
                        "XP-overflow refusal leaves shrine unclaimed");
                } finally {
                    p.player.totalExperience = savedXp;
                }

                // 3. Compact claim action-bar overlay (<= 60 code points) via right-click claim (empty main hand).
                p.player.getInventory().setItem(p.player.getInventory().getSelectedSlot(), ItemStack.EMPTY);
                p.drain();
                InteractionResult clickClaim = TrailShrine.onUseBlock(
                    p.player, level, InteractionHand.MAIN_HAND, hitAt(origin.offset(1, 3, 1)));
                CommandResult claimMsgs = drainMessages(p, clickClaim != InteractionResult.PASS ? 1 : 0);
                c.assertTrue(clickClaim != InteractionResult.PASS, "Right-click claim succeeds");
                c.assertTrue(!claimMsgs.overlay().isEmpty(), "Right-click claim emits compact overlay");
                String overlay = claimMsgs.overlay().get(0);
                int overlayCp = overlay.codePointCount(0, overlay.length());
                c.assertTrue(overlayCp <= 60,
                    "Compact claim overlay must be <= 60 code points, got " + overlayCp + ": " + overlay);

                // 4. /shrine list [page] pagination (LIST_PAGE_SIZE = 8) & MAX_CLAIMED_PER_MODE == MAX_WORLD_SHRINES (512).
                c.assertValueEqual(TrailShrine.MAX_CLAIMED_PER_MODE, TrailShrine.MAX_WORLD_SHRINES,
                    "MAX_CLAIMED_PER_MODE matches MAX_WORLD_SHRINES");
                c.assertValueEqual(TrailShrine.MAX_CLAIMED_PER_MODE, 512,
                    "MAX_CLAIMED_PER_MODE is 512");
                CompoundTag listState = new CompoundTag();
                listState.putInt("format", TrailShrine.FORMAT_VERSION);
                ListTag twelve = new ListTag();
                for (int i = 1; i <= 12; i++) {
                    twelve.add(StringTag.valueOf("shrine-" + i));
                }
                CompoundTag survBucket = new CompoundTag();
                survBucket.put("claimed", twelve);
                survBucket.putLong("last_claim_tick", 10L);
                CompoundTag listModes = new CompoundTag();
                listModes.put("SURVIVAL", survBucket);
                listState.put("modes", listModes);
                GameModes.state(p.player).put(TrailShrine.STATE_KEY, listState);

                CommandResult page1 = runAsPlayer(p, "shrine list");
                c.assertValueEqual(page1.code(), 1, "/shrine list page 1 succeeds: " + page1.allText());
                c.assertTrue(page1.allText().contains("shrine-1") && page1.allText().contains("shrine-8"),
                    "Page 1 lists shrine-1..shrine-8: " + page1.allText());
                c.assertTrue(page1.allText().contains("(+4 more)"),
                    "Page 1 indicates (+4 more): " + page1.allText());
                c.assertTrue(page1.allText().contains("Near:"),
                    "Page 1 includes Near: hint: " + page1.allText());
                CommandResult page2 = runAsPlayer(p, "shrine list 2");
                c.assertValueEqual(page2.code(), 1, "/shrine list 2 succeeds: " + page2.allText());
                c.assertTrue(page2.allText().contains("shrine-9") && page2.allText().contains("shrine-12"),
                    "Page 2 lists shrine-9..shrine-12: " + page2.allText());

                // 5. /shrine remove wording clarifies physical blocks remain.
                CommandResult remRes = runAsPlayer(op, "shrine remove " + shrine.id());
                c.assertValueEqual(remRes.code(), 1, "/shrine remove succeeds: " + remRes.allText());
                c.assertTrue(remRes.allText().toLowerCase(java.util.Locale.ROOT).contains("physical blocks"),
                    "/shrine remove mentions physical blocks remain: " + remRes.allText());

                // 6. P2-03: Real HARDCORE realm placement & claim with dy == -1 solid stone support.
                NativeSessionFixture.Joined hc = s.joinSurvivor("shrine-r2hc", 10);
                GameModes.switchNow(op.player, GameModes.Mode.HARDCORE, null);
                GameModes.switchNow(hc.player, GameModes.Mode.HARDCORE, null);
                s.onClose(() -> {
                    GameModes.cancelPending(op.player);
                    GameModes.cancelPending(hc.player);
                });
                s.await("op and hc enter HARDCORE realm", 200,
                    () -> GameModes.current(op.player) == GameModes.Mode.HARDCORE
                        && GameModes.of(op.player.level()) == GameModes.Mode.HARDCORE
                        && GameModes.current(hc.player) == GameModes.Mode.HARDCORE
                        && GameModes.of(hc.player.level()) == GameModes.Mode.HARDCORE,
                    () -> {
                        ServerLevel hcLevel = op.player.level();
                        op.player.setGameMode(GameType.SURVIVAL);
                        hc.player.setGameMode(GameType.SURVIVAL);
                        op.player.setYRot(180f);
                        BlockPos hcOrigin = TrailShrine.placementOrigin(op.player);
                        TicketType hcTicket = new TicketType(++ticketSequence,
                            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
                        ChunkPos hcChunk = new ChunkPos(hcOrigin.getX() >> 4, hcOrigin.getZ() >> 4);
                        hcLevel.getChunkSource().addTicketWithRadius(hcTicket, hcChunk, 1);
                        for (int dx = -1; dx <= 1; dx++) {
                            for (int dz = -1; dz <= 1; dz++) {
                                hcLevel.getChunk(hcChunk.x() + dx, hcChunk.z() + dz);
                            }
                        }
                        Map<BlockPos, BlockState> hcSaved = new HashMap<>();
                        s.onClose(() -> {
                            hcSaved.forEach((pos, st) -> hcLevel.setBlock(pos, st, RESTORE_FLAGS));
                            hcLevel.getChunkSource().removeTicketWithRadius(hcTicket, hcChunk, 1);
                        });
                        for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                            for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                                BlockPos support = hcOrigin.offset(dx, -1, dz).immutable();
                                hcSaved.putIfAbsent(support, hcLevel.getBlockState(support));
                                hcLevel.setBlock(support, Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                            }
                        }
                        for (int dy = 0; dy < TrailShrine.HEIGHT; dy++) {
                            for (int dz = 0; dz < TrailShrine.DEPTH; dz++) {
                                for (int dx = 0; dx < TrailShrine.WIDTH; dx++) {
                                    BlockPos pos = hcOrigin.offset(dx, dy, dz).immutable();
                                    hcSaved.putIfAbsent(pos, hcLevel.getBlockState(pos));
                                    hcLevel.setBlock(pos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                                }
                            }
                        }
                        // Build a 3x3 stone pad under op's standing spot at hcOrigin + (1, 1, 5) so op cannot drift/fall.
                        for (int dx = -1; dx <= 1; dx++) {
                            for (int dz = -1; dz <= 1; dz++) {
                                BlockPos pad = hcOrigin.offset(1 + dx, 0, 5 + dz).immutable();
                                BlockPos air1 = hcOrigin.offset(1 + dx, 1, 5 + dz).immutable();
                                BlockPos air2 = hcOrigin.offset(1 + dx, 2, 5 + dz).immutable();
                                hcSaved.putIfAbsent(pad, hcLevel.getBlockState(pad));
                                hcSaved.putIfAbsent(air1, hcLevel.getBlockState(air1));
                                hcSaved.putIfAbsent(air2, hcLevel.getBlockState(air2));
                                hcLevel.setBlock(pad, Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
                                hcLevel.setBlock(air1, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                                hcLevel.setBlock(air2, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                            }
                        }
                        s.await("hardcore 3x3 chunk entities load", 120,
                            () -> {
                                for (int dx = -1; dx <= 1; dx++) {
                                    for (int dz = -1; dz <= 1; dz++) {
                                        if (!hcLevel.areEntitiesLoaded(
                                                ChunkPos.pack(hcChunk.x() + dx, hcChunk.z() + dz))) {
                                            return false;
                                        }
                                    }
                                }
                                return true;
                            },
                            () -> {
                                op.player.closeContainer();
                                hc.player.closeContainer();
                                op.player.teleportTo(hcLevel,
                                    hcOrigin.getX() + 1.5, hcOrigin.getY() + 1.0, hcOrigin.getZ() + 5.5,
                                    Set.of(), 180f, 0f, true);
                                op.drain();
                                hc.player.teleportTo(hcLevel,
                                    hcOrigin.getX() + 1.5, hcOrigin.getY() + 1.0, hcOrigin.getZ() + 4.5,
                                    Set.of(), 180f, 0f, true);
                                hc.drain();
                                c.assertValueEqual(TrailShrine.placementOrigin(op.player), hcOrigin,
                                    "OP2 placementOrigin stays pinned to hcOrigin");
                                CommandResult hcPlace = runAsPlayer(op, "shrine place IronPass");
                                c.assertValueEqual(hcPlace.code(), 1,
                                    "OP2 places Hardcore shrine: " + hcPlace.allText());
                                Optional<TrailShrine.ShrineRecord> hcFound =
                                    TrailShrine.findShrineAt(hcLevel, hcOrigin.offset(1, 3, 1));
                                c.assertTrue(hcFound.isPresent(), "Hardcore shrine registered");
                                TrailShrine.ShrineRecord hcShrine = hcFound.get();
                                s.trackShrine(hcShrine.id());
                                c.assertValueEqual(hcShrine.mode(), GameModes.Mode.HARDCORE.name(),
                                    "Hardcore shrine mode is HARDCORE");

                                hc.player.teleportTo(hcLevel,
                                    hcOrigin.getX() + 1.5, hcOrigin.getY() + 1.0, hcOrigin.getZ() + 4.5,
                                    Set.of(), 180f, 0f, true);
                                hc.player.getInventory().clearContent();
                                hc.player.totalExperience = 0;
                                hc.drain();
                                CommandResult hcClaim = runAsPlayer(hc, "shrine claim");
                                c.assertValueEqual(hcClaim.code(), 1,
                                    "Hardcore claim succeeds: " + hcClaim.allText());
                                c.assertValueEqual(countItem(hc.player, Items.BREAD), TrailShrine.REWARD_BREAD,
                                    "Hardcore claim awards 2 Bread");
                                c.assertValueEqual(countItem(hc.player, Items.EMERALD), TrailShrine.REWARD_EMERALD,
                                    "Hardcore claim awards 1 Emerald");
                                c.assertValueEqual(hc.player.totalExperience, TrailShrine.REWARD_XP,
                                    "Hardcore claim awards 25 XP");
                                c.assertTrue(TrailShrine.claimedIds(hc.player, GameModes.Mode.HARDCORE).contains(hcShrine.id()),
                                    "HARDCORE bucket records shrine ID");
                                c.assertTrue(TrailShrine.claimedIds(hc.player, GameModes.Mode.SURVIVAL).isEmpty(),
                                    "SURVIVAL bucket remains empty after Hardcore claim");
                                c.assertTrue(TrailShrine.claimedIds(hc.player, GameModes.Mode.CREATIVE).isEmpty(),
                                    "CREATIVE bucket remains empty after Hardcore claim");
                                s.succeed();
                            });
                    });
            });
        });
    }
}
