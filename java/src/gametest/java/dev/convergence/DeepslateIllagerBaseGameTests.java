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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.illager.AbstractIllager;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;

/** End-to-end GameTests for /illagerbase place, empty/Peaceful, rollback, halo checks, and refusals. */
public class DeepslateIllagerBaseGameTests {
    private static final int PLATFORM_OFFSET_Y = 20;
    private static long ticketSequence = 600L;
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

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> savedBlocks = new HashMap<>();
        private final Map<BlockPos, CompoundTag> savedBlockEntities = new HashMap<>();
        private final List<Entity> trackedEntities = new ArrayList<>();
        private final Set<UUID> preExistingIds = new HashSet<>();
        private final TicketType entityTicket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> ticketedChunks = new ArrayList<>();
        private BlockPos stagedOrigin;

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

        void stagePlayerAndAwait(Joined joined, int xOffset, Consumer<BlockPos> ready) {
            BlockPos origin = stagePlayer(joined, xOffset);
            ServerLevel level = c.getLevel();
            await("Footprint entity chunks load", 120,
                () -> allEntitiesLoaded(level, origin),
                () -> {
                    stagedOrigin = origin;
                    snapshotExistingEntities(level, origin);
                    ready.accept(origin);
                    succeed();
                });
        }

        void saveBlock(ServerLevel level, BlockPos pos) {
            BlockPos key = pos.immutable();
            if (savedBlocks.containsKey(key)) return;
            savedBlocks.put(key, level.getBlockState(key));
            BlockEntity be = level.getBlockEntity(key);
            if (be != null) {
                savedBlockEntities.put(key, be.saveWithFullMetadata(level.registryAccess()));
            }
        }

        void trackEntity(Entity entity) {
            trackedEntities.add(entity);
        }

        void snapshotExistingEntities(ServerLevel level, BlockPos origin) {
            for (Entity existing : level.getEntities((Entity) null, footprintBox(origin), e -> true)) {
                preExistingIds.add(existing.getUUID());
            }
        }

        void trackSpawnedEntitiesIn(ServerLevel level, BlockPos origin) {
            for (Entity entity : level.getEntities((Entity) null, footprintBox(origin), e -> true)) {
                if (!preExistingIds.contains(entity.getUUID()) && !(entity instanceof ServerPlayer)) {
                    trackedEntities.add(entity);
                }
            }
        }

        BlockPos stagePlayer(Joined joined, int xOffset) {
            ServerLevel level = c.getLevel();
            BlockPos base = c.absolutePos(new BlockPos(xOffset, 0, 26));
            int feetY = Math.max(level.getMinY() + 12, base.getY() + PLATFORM_OFFSET_Y);
            if (feetY + DeepslateIllagerBase.HEIGHT >= level.getMaxY()) {
                feetY = level.getMaxY() - DeepslateIllagerBase.HEIGHT - 4;
            }
            BlockPos feet = new BlockPos(base.getX(), feetY, base.getZ());
            int minChunkX = (feet.getX() - 22) >> 4;
            int maxChunkX = (feet.getX() + 22) >> 4;
            int minChunkZ = (feet.getZ() - 36) >> 4;
            int maxChunkZ = (feet.getZ() + 12) >> 4;
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                    level.getChunk(cx, cz);
                }
            }
            saveBlock(level, feet.below());
            saveBlock(level, feet);
            saveBlock(level, feet.above());
            level.setBlock(feet.below(), Blocks.STONE.defaultBlockState(), RESTORE_FLAGS);
            level.setBlock(feet, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
            level.setBlock(feet.above(), Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());
            joined.player.setYRot(180f);
            joined.player.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 180f, 0f);
            joined.drain();
            c.assertValueEqual(joined.player.getDirection(), Direction.NORTH, "Staged player faces north");

            BlockPos origin = DeepslateIllagerBase.placementOrigin(joined.player);
            AABB box = footprintBox(origin);
            int entMinCx = SectionPos.posToSectionCoord(box.minX - 2.0);
            int entMaxCx = SectionPos.posToSectionCoord(box.maxX + 2.0);
            int entMinCz = SectionPos.posToSectionCoord(box.minZ - 2.0);
            int entMaxCz = SectionPos.posToSectionCoord(box.maxZ + 2.0);
            for (int cx = entMinCx; cx <= entMaxCx; cx++) {
                for (int cz = entMinCz; cz <= entMaxCz; cz++) {
                    ChunkPos chunk = new ChunkPos(cx, cz);
                    ticketedChunks.add(chunk);
                    level.getChunkSource().addTicketWithRadius(entityTicket, chunk, 2);
                }
            }
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int dy = 0; dy < DeepslateIllagerBase.HEIGHT; dy++) {
                for (int dz = 0; dz < DeepslateIllagerBase.DEPTH; dz++) {
                    for (int dx = 0; dx < DeepslateIllagerBase.WIDTH; dx++) {
                        cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                        saveBlock(level, cursor);
                        if (level.getBlockEntity(cursor) instanceof net.minecraft.world.Container container) {
                            container.clearContent();
                        }
                        if (!level.getBlockState(cursor).isAir()) {
                            level.setBlock(cursor, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                        }
                    }
                }
            }
            return origin;
        }

        @Override void cleanup() {
            ServerLevel level = c.getLevel();
            try {
                if (stagedOrigin != null) {
                    trackSpawnedEntitiesIn(level, stagedOrigin);
                }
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
                for (ChunkPos chunk : ticketedChunks) {
                    level.getChunkSource().removeTicketWithRadius(entityTicket, chunk, 2);
                }
                ticketedChunks.clear();
            }
        }
    }

    private static boolean allEntitiesLoaded(ServerLevel level, BlockPos origin) {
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

    private static AABB footprintBox(BlockPos origin) {
        return new AABB(
            origin.getX(), origin.getY(), origin.getZ(),
            origin.getX() + DeepslateIllagerBase.WIDTH,
            origin.getY() + DeepslateIllagerBase.HEIGHT,
            origin.getZ() + DeepslateIllagerBase.DEPTH);
    }

    private record CommandResult(int code, String output) {}

    private static void collectChat(Packet<?> packet, List<String> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectChat(p, out));
        } else if (packet instanceof ClientboundSystemChatPacket chat) {
            out.add(chat.content().getString());
        }
    }

    private static CommandResult runAsPlayer(NativeSessionFixture.Joined joined, String command) {
        joined.drain();
        List<String> lines = new ArrayList<>();
        int code;
        try {
            code = joined.player.level().getServer().getCommands().getDispatcher()
                .execute(command, joined.player.createCommandSourceStack());
        } catch (CommandSyntaxException rejected) {
            lines.add(rejected.getMessage());
            code = 0;
        }
        for (Packet<?> packet : joined.wire.drain()) {
            collectChat(packet, lines);
        }
        return new CommandResult(code, String.join(" | ", lines));
    }

    private static CommandResult callPlaceAsPlayer(NativeSessionFixture.Joined joined, BlockPos origin, boolean empty, Runnable hook) {
        joined.drain();
        boolean ok = DeepslateIllagerBase.place(joined.player.createCommandSourceStack(), joined.player, origin, empty, hook);
        List<String> lines = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectChat(packet, lines);
        }
        return new CommandResult(ok ? 1 : 0, String.join(" | ", lines));
    }

    private static CommandResult callPlaceWithRawSource(NativeSessionFixture.Joined joined, CommandSourceStack source, BlockPos origin, boolean empty) {
        joined.drain();
        boolean ok = DeepslateIllagerBase.place(source, joined.player, origin, empty);
        List<String> lines = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectChat(packet, lines);
        }
        return new CommandResult(ok ? 1 : 0, String.join(" | ", lines));
    }

    private void assertStructurePaletteAndLoot(GameTestHelper c, ServerLevel level, BlockPos origin) {
        Set<Block> found = new HashSet<>();
        int banners = 0;
        int lanterns = 0;
        boolean barConnected = false;
        boolean wallConnected = false;
        boolean fenceConnected = false;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < DeepslateIllagerBase.HEIGHT; dy++) {
            for (int dz = 0; dz < DeepslateIllagerBase.DEPTH; dz++) {
                for (int dx = 0; dx < DeepslateIllagerBase.WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState state = level.getBlockState(cursor);
                    Block block = state.getBlock();
                    found.add(block);
                    if (block instanceof LanternBlock) {
                        lanterns++;
                        c.assertTrue(state.canSurvive(level, cursor),
                            "Every lantern must satisfy canSurvive() at " + cursor);
                    }
                    if (block instanceof IronBarsBlock
                        && (state.getValue(IronBarsBlock.NORTH) || state.getValue(IronBarsBlock.SOUTH)
                            || state.getValue(IronBarsBlock.EAST) || state.getValue(IronBarsBlock.WEST))) {
                        barConnected = true;
                    }
                    if (block instanceof WallBlock
                        && (state.getValue(WallBlock.NORTH) != WallSide.NONE
                            || state.getValue(WallBlock.SOUTH) != WallSide.NONE
                            || state.getValue(WallBlock.EAST) != WallSide.NONE
                            || state.getValue(WallBlock.WEST) != WallSide.NONE)) {
                        wallConnected = true;
                    }
                    if (block instanceof FenceBlock
                        && (state.getValue(FenceBlock.NORTH) || state.getValue(FenceBlock.SOUTH)
                            || state.getValue(FenceBlock.EAST) || state.getValue(FenceBlock.WEST))) {
                        fenceConnected = true;
                    }
                    if (level.getBlockEntity(cursor) instanceof BannerBlockEntity banner
                        && !banner.getPatterns().layers().isEmpty()) {
                        c.assertTrue(state.canSurvive(level, cursor), "Banner must satisfy canSurvive() at " + cursor);
                        banners++;
                    }
                }
            }
        }
        List<Block> required = List.of(
            Blocks.POLISHED_DEEPSLATE,
            Blocks.DEEPSLATE_BRICKS,
            Blocks.CRACKED_DEEPSLATE_BRICKS,
            Blocks.COBBLED_DEEPSLATE,
            Blocks.CHISELED_DEEPSLATE,
            Blocks.DEEPSLATE_TILES,
            Blocks.DEEPSLATE_TILE_STAIRS,
            Blocks.DEEPSLATE_TILE_SLAB,
            Blocks.DEEPSLATE_BRICK_WALL,
            Blocks.DARK_OAK_PLANKS,
            Blocks.DARK_OAK_LOG,
            Blocks.DARK_OAK_SLAB,
            Blocks.DARK_OAK_FENCE,
            Blocks.DARK_OAK_DOOR,
            Blocks.IRON_BARS,
            Blocks.IRON_CHAIN,
            Blocks.SOUL_LANTERN,
            Blocks.LANTERN,
            Blocks.LADDER,
            Blocks.FLETCHING_TABLE,
            Blocks.SMITHING_TABLE,
            Blocks.GRINDSTONE,
            Blocks.CARTOGRAPHY_TABLE,
            Blocks.LECTERN,
            Blocks.BREWING_STAND,
            Blocks.CAULDRON);
        for (Block block : required) {
            c.assertTrue(found.contains(block), "Keep must include vanilla block " + block);
        }
        // Independent literal expectation (8 wall banners + 1 courtyard standing banner).
        c.assertValueEqual(banners, 9, "Keep must include exactly 9 ominous banners");
        c.assertTrue(lanterns >= 12, "Keep must include all placed lanterns, found " + lanterns);
        c.assertTrue(barConnected, "Iron bars must recompute neighbor connections");
        c.assertTrue(wallConnected, "Deepslate brick walls must recompute neighbor connections");
        c.assertTrue(fenceConnected, "Dark oak fences must recompute neighbor connections");

        for (int dz = 11; dz <= 13; dz++) {
            c.assertTrue(level.getBlockState(origin.offset(2, 4, dz)).isAir(),
                "West courtyard staircase headroom must be clear at (2,4," + dz + ")");
        }
        for (int dz = 10; dz <= 13; dz++) {
            c.assertTrue(level.getBlockState(origin.offset(2, 5, dz)).isAir(),
                "West courtyard staircase headroom must be clear at (2,5," + dz + ")");
        }
        c.assertTrue(level.getBlockState(origin.offset(2, 1, 13)).is(Blocks.DEEPSLATE_TILE_STAIRS), "West stair step 1");
        c.assertTrue(level.getBlockState(origin.offset(2, 2, 12)).is(Blocks.DEEPSLATE_TILE_STAIRS), "West stair step 2");
        c.assertTrue(level.getBlockState(origin.offset(2, 3, 11)).is(Blocks.DEEPSLATE_TILE_STAIRS), "West stair step 3");
        c.assertTrue(level.getBlockState(origin.offset(2, 4, 10)).is(Blocks.DEEPSLATE_TILE_STAIRS), "West stair step 4");
        c.assertTrue(level.getBlockState(origin.offset(DeepslateIllagerBase.KEEP_EVOKER)).isAir(),
            "Evoker spawn block must be clear air without carpet collision");

        HolderLookup.RegistryLookup<Enchantment> enchants = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);

        c.assertTrue(level.getBlockEntity(origin.offset(DeepslateIllagerBase.ARMORY_CHEST)) instanceof ChestBlockEntity,
            "Armory Chest block entity exists");
        ChestBlockEntity armory = (ChestBlockEntity) level.getBlockEntity(origin.offset(DeepslateIllagerBase.ARMORY_CHEST));
        ItemStack crossbow = armory.getItem(0);
        c.assertTrue(crossbow.is(Items.CROSSBOW) && crossbow.isEnchanted(), "Armory holds an enchanted crossbow");
        c.assertValueEqual(crossbow.getEnchantments().getLevel(enchants.getOrThrow(Enchantments.QUICK_CHARGE)), 2,
            "Crossbow has Quick Charge II");
        c.assertValueEqual(crossbow.getEnchantments().getLevel(enchants.getOrThrow(Enchantments.PIERCING)), 2,
            "Crossbow has Piercing II");
        c.assertValueEqual(armory.getItem(1).getItem(), Items.ARROW, "Armory holds arrows");
        c.assertValueEqual(armory.getItem(1).getCount(), 48, "Armory arrow stack count");
        assertContainsItem(c, armory, Items.IRON_HELMET, "Armory holds iron helmet");
        assertContainsItem(c, armory, Items.IRON_CHESTPLATE, "Armory holds iron chestplate");
        assertContainsItem(c, armory, Items.IRON_LEGGINGS, "Armory holds iron leggings");
        assertContainsItem(c, armory, Items.IRON_BOOTS, "Armory holds iron boots");
        assertContainsItem(c, armory, Items.IRON_SWORD, "Armory holds iron sword");
        assertContainsItem(c, armory, Items.IRON_AXE, "Armory holds iron axe");
        assertContainsItem(c, armory, Items.EMERALD, "Armory holds emeralds");

        c.assertTrue(level.getBlockEntity(origin.offset(DeepslateIllagerBase.VAULT_CHEST)) instanceof ChestBlockEntity,
            "Commander's Vault block entity exists");
        ChestBlockEntity vault = (ChestBlockEntity) level.getBlockEntity(origin.offset(DeepslateIllagerBase.VAULT_CHEST));
        ItemStack sword = vault.getItem(0);
        c.assertTrue(sword.is(Items.DIAMOND_SWORD) && sword.isEnchanted(), "Vault holds enchanted diamond sword");
        c.assertValueEqual(sword.getEnchantments().getLevel(enchants.getOrThrow(Enchantments.SHARPNESS)), 3,
            "Diamond sword has Sharpness III");
        ItemStack chestplate = vault.getItem(1);
        c.assertTrue(chestplate.is(Items.DIAMOND_CHESTPLATE) && chestplate.isEnchanted(),
            "Vault holds enchanted diamond chestplate");
        ItemStack pickaxe = vault.getItem(2);
        c.assertTrue(pickaxe.is(Items.DIAMOND_PICKAXE) && pickaxe.isEnchanted(),
            "Vault holds enchanted diamond pickaxe");
        assertContainsItem(c, vault, Items.GOLDEN_APPLE, "Vault holds golden apples");
        assertContainsItem(c, vault, Items.EXPERIENCE_BOTTLE, "Vault holds XP bottles");
        assertContainsItem(c, vault, Items.EMERALD, "Vault holds emeralds");
        ItemStack book = vault.getItem(7);
        c.assertTrue(book.is(Items.ENCHANTED_BOOK), "Vault holds enchanted book");
        ItemEnchantments stored = book.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY);
        c.assertValueEqual(stored.getLevel(enchants.getOrThrow(Enchantments.MENDING)), 1,
            "Enchanted book grants Mending I");

        c.assertTrue(level.getBlockEntity(origin.offset(DeepslateIllagerBase.SUBCELLAR_BARREL)) instanceof BarrelBlockEntity,
            "Sub-Cellar Barrel block entity exists");
        BarrelBlockEntity barrel = (BarrelBlockEntity) level.getBlockEntity(origin.offset(DeepslateIllagerBase.SUBCELLAR_BARREL));
        assertContainsItem(c, barrel, Items.SOUL_SAND, "Barrel holds soul sand");
        assertContainsItem(c, barrel, Items.NETHER_WART, "Barrel holds nether wart");
        assertContainsItem(c, barrel, Items.BLAZE_POWDER, "Barrel holds blaze powder");
        assertContainsItem(c, barrel, Items.GLOWSTONE_DUST, "Barrel holds glowstone dust");
        assertContainsItem(c, barrel, Items.REDSTONE, "Barrel holds redstone");
        assertContainsItem(c, barrel, Items.GLASS_BOTTLE, "Barrel holds glass bottles");
        assertContainsItem(c, barrel, Items.AMETHYST_SHARD, "Barrel holds amethyst shards");
        assertContainsItem(c, barrel, Items.ECHO_SHARD, "Barrel holds echo shard");
    }

    private static void assertContainsItem(GameTestHelper c, net.minecraft.world.Container container, Item expected, String message) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            if (container.getItem(slot).is(expected)) {
                return;
            }
        }
        c.assertTrue(false, message);
    }

    @GameTest(maxTicks = 1200)
    public void nonOpAndDelegatedSourcesCannotPlaceIllagerBase(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var player = s.join("illager-nonop", 2);
            s.stagePlayerAndAwait(player, 2, origin -> {
                ServerLevel level = c.getLevel();
                var dispatcher = level.getServer().getCommands().getDispatcher();
                var root = dispatcher.getRoot().getChild("illagerbase");
                c.assertTrue(root != null, "/illagerbase command is registered");
                c.assertFalse(root.canUse(player.player.createCommandSourceStack()),
                    "Non-OP cannot see or use /illagerbase");
                c.assertFalse(root.canUse(level.getServer().createCommandSourceStack()),
                    "Console-only source without player cannot use /illagerbase");

                var denied = runAsPlayer(player, "illagerbase place");
                c.assertValueEqual(denied.code(), 0, "Non-OP execution of /illagerbase place is denied");

                // Do NOT wrap with .withSource(capture), so permission failure (not source mismatch) is tested directly.
                CommandSourceStack forgedStack = player.player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS);
                c.assertFalse(DeepslateIllagerBase.hasCommandPermission(forgedStack),
                    "Forged elevated source fails hasCommandPermission() on actual non-OP player");
                var forged = callPlaceWithRawSource(player, forgedStack, origin, false);
                c.assertValueEqual(forged.code(), 0, "Forged elevated source cannot bypass actual OP2 check");
                c.assertTrue(forged.output().contains("OP2+"), "Forged-source refusal reports OP2 requirement: " + forged.output());

                OperatorGameTests.level(player.player, LevelBasedPermissionSet.GAMEMASTER);
                CommandSourceStack strippedStack = player.player.createCommandSourceStack().withPermission(PermissionSet.NO_PERMISSIONS);
                c.assertFalse(DeepslateIllagerBase.hasCommandPermission(strippedStack),
                    "Stripped source fails hasCommandPermission() even for OP2 player");
                var stripped = callPlaceWithRawSource(player, strippedStack, origin, false);
                c.assertValueEqual(stripped.code(), 0, "OP2 with downgraded source permission is denied");
                c.assertTrue(stripped.output().contains("OP2+"), "Stripped-source refusal reports OP2 requirement");

                // Real delegated `execute as <OP2> run illagerbase place` from server console source.
                MessageCapture consoleCapture = new MessageCapture();
                CommandSourceStack delegatedStack = level.getServer().createCommandSourceStack()
                    .withEntity(player.player).withSource(consoleCapture);
                c.assertFalse(root.canUse(delegatedStack), "Real delegated execute-as source cannot use /illagerbase");
                boolean execAsOk = DeepslateIllagerBase.place(delegatedStack, player.player, origin, false);
                c.assertFalse(execAsOk, "Real delegated execute-as OP2 source is denied");
                c.assertTrue(consoleCapture.joined().contains("OP2+"), "Real delegated refusal reports reason: " + consoleCapture.joined());

                // Same command through Brigadier `execute as` string.
                int execCode = 0;
                try {
                    execCode = dispatcher.execute(
                        "execute as " + player.player.getScoreboardName() + " run illagerbase place",
                        level.getServer().createCommandSourceStack().withSource(consoleCapture));
                } catch (CommandSyntaxException ignored) {
                    execCode = 0;
                }
                c.assertValueEqual(execCode, 0, "Brigadier `execute as <OP2> run illagerbase place` is denied");

                c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                    "Denied placements leave blocks untouched");
                c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                    "Denied placements spawn zero Illagers");
            });
        }));
    }

    @GameTest(maxTicks = 1200)
    public void op2PlacesFullKeepOnNaturalTerrainAndRollsBackOnFailure(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-op2", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            s.stagePlayerAndAwait(op, 2, origin -> {
                ServerLevel level = c.getLevel();
                c.assertTrue(level.getDifficulty() != Difficulty.PEACEFUL,
                    "GameTest overworld must not be Peaceful when verifying garrison");

                level.setBlock(origin.offset(4, 0, 4), Blocks.GRASS_BLOCK.defaultBlockState(), RESTORE_FLAGS);
                level.setBlock(origin.offset(4, 1, 4), Blocks.SHORT_GRASS.defaultBlockState(), RESTORE_FLAGS);
                level.setBlock(origin.offset(5, 0, 5), Blocks.DIRT.defaultBlockState(), RESTORE_FLAGS);
                level.setBlock(origin.offset(6, 1, 6),
                    Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, false), RESTORE_FLAGS);

                // Forced mid-placement failure after building & spawning must roll back cleanly.
                AtomicBoolean hookRan = new AtomicBoolean(false);
                var failed = callPlaceAsPlayer(op, origin, false, () -> {
                    hookRan.set(true);
                    throw new RuntimeException("simulated mid-placement failure");
                });
                c.assertTrue(hookRan.get(), "Forced mid-placement hook actually executed");
                c.assertValueEqual(failed.code(), 0, "Forced mid-placement failure returns 0");
                c.assertTrue(failed.output().contains("rolled back"),
                    "Forced failure reports rollback: " + failed.output());
                c.assertTrue(level.getBlockState(origin.offset(4, 0, 4)).is(Blocks.GRASS_BLOCK),
                    "Rollback restores original GRASS_BLOCK");
                c.assertTrue(level.getBlockState(origin.offset(5, 0, 5)).is(Blocks.DIRT),
                    "Rollback restores original DIRT");
                c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                    "Rollback leaves interior air restored");
                c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                    "Rollback discards every spawned Illager");

                // Now run real OP2 command on the same natural terrain blocks.
                var placed = runAsPlayer(op, "illagerbase place");
                c.assertValueEqual(placed.code(), 1, "OP2 executes /illagerbase place successfully: " + placed.output());
                assertStructurePaletteAndLoot(c, level, origin);

                List<AbstractIllager> illagers = level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin));
                long pillagers = illagers.stream().filter(e -> e instanceof Pillager && e.isAlive()).count();
                long vindicators = illagers.stream().filter(e -> e instanceof Vindicator && e.isAlive()).count();
                long evokers = illagers.stream().filter(e -> e instanceof Evoker && e.isAlive()).count();
                c.assertValueEqual(illagers.size(), 5, "Keep spawns exactly 5 garrison Illagers");
                c.assertValueEqual(pillagers, 2L, "Keep spawns 2 Pillagers on watchtowers");
                c.assertValueEqual(vindicators, 2L, "Keep spawns 2 Vindicators in courtyard");
                c.assertValueEqual(evokers, 1L, "Keep spawns 1 Evoker in upper keep");
                for (AbstractIllager illager : illagers) {
                    c.assertTrue(illager.isPersistenceRequired(),
                        "Every garrison Illager must have persistence required: " + illager.getType());
                    c.assertFalse(illager.canJoinRaid(),
                        "Every garrison Illager must stay independent of raids: " + illager.getType());
                }
            });
        }));
    }

    @GameTest(maxTicks = 1200)
    public void emptyAndPeacefulModesPlaceKeepAndLootWithoutIllagers(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-empty", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            s.stagePlayerAndAwait(op, 2, origin -> {
                ServerLevel level = c.getLevel();

                var emptyResult = runAsPlayer(op, "illagerbase place empty");
                c.assertValueEqual(emptyResult.code(), 1, "OP2 executes /illagerbase place empty successfully");
                c.assertTrue(emptyResult.output().contains("empty mode"), "Empty output notes mode: " + emptyResult.output());
                assertStructurePaletteAndLoot(c, level, origin);
                c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                    "Empty mode spawns zero Illagers");

                Difficulty previous = level.getDifficulty();
                BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
                for (int dy = 0; dy < DeepslateIllagerBase.HEIGHT; dy++) {
                    for (int dz = 0; dz < DeepslateIllagerBase.DEPTH; dz++) {
                        for (int dx = 0; dx < DeepslateIllagerBase.WIDTH; dx++) {
                            cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                            if (level.getBlockEntity(cursor) instanceof net.minecraft.world.Container container) {
                                container.clearContent();
                            }
                            level.setBlock(cursor, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                        }
                    }
                }
                try {
                    level.getServer().setDifficulty(Difficulty.PEACEFUL, true);
                    var peacefulResult = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(peacefulResult.code(), 1, "Peaceful placement succeeds");
                    c.assertTrue(peacefulResult.output().contains("Peaceful difficulty"),
                        "Peaceful output notes difficulty: " + peacefulResult.output());
                    c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                        "Peaceful placement spawns zero Illagers");
                } finally {
                    level.getServer().setDifficulty(previous, true);
                }
            });
        }));
    }

    @GameTest(maxTicks = 1200)
    public void refusesHazardsEntitiesBordersHaloChunksAndDisallowedStates(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-safe", 2);
            var bystander = s.join("illager-guest", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            s.stagePlayerAndAwait(op, 2, origin -> {
                ServerLevel level = c.getLevel();

                BlockPos inside = origin.offset(9, 1, 9);
                bystander.player.connection.teleport(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
                bystander.drain();
                var playerOverlap = runAsPlayer(op, "illagerbase place");
                c.assertValueEqual(playerOverlap.code(), 0, "Refuses overlapping player");
                c.assertTrue(playerOverlap.output().contains("entity"), "Player overlap reports entity reason: " + playerOverlap.output());
                c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(), "Player overlap leaves footprint unchanged");

                BlockPos safeSpot = origin.offset(-8, 1, 24);
                bystander.player.connection.teleport(safeSpot.getX() + 0.5, safeSpot.getY(), safeSpot.getZ() + 0.5, 0f, 0f);
                bystander.drain();

                ArmorStand stand = EntityTypes.ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
                c.assertTrue(stand != null, "ArmorStand instantiates");
                stand.snapTo(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
                level.addFreshEntity(stand);
                s.trackEntity(stand);
                try {
                    var standOverlap = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(standOverlap.code(), 0, "Refuses non-player entity overlap");
                    c.assertTrue(standOverlap.output().contains("entity"), "Entity overlap reports reason: " + standOverlap.output());
                    c.assertTrue(stand.isAlive(), "Refused placement preserves overlapping entity");
                } finally {
                    stand.discard();
                }

                BlockPos hazardPos = origin.offset(5, 2, 5);
                for (Block unbreakable : List.of(Blocks.BEDROCK, Blocks.BARRIER)) {
                    level.setBlock(hazardPos, unbreakable.defaultBlockState(), RESTORE_FLAGS);
                    try {
                        var res = runAsPlayer(op, "illagerbase place");
                        c.assertValueEqual(res.code(), 0, "Refuses unbreakable block " + unbreakable);
                        c.assertTrue(res.output().contains("unbreakable"), "Unbreakable refusal reports reason: " + res.output());
                        c.assertTrue(level.getBlockState(hazardPos).is(unbreakable), "Preserves " + unbreakable);
                    } finally {
                        level.setBlock(hazardPos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                    }
                }

                level.setBlock(hazardPos, Blocks.CHEST.defaultBlockState(), RESTORE_FLAGS);
                if (level.getBlockEntity(hazardPos) instanceof ChestBlockEntity chest) {
                    chest.setItem(0, new ItemStack(Items.DIAMOND, 3));
                }
                try {
                    var chestRes = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(chestRes.code(), 0, "Refuses footprint with existing container");
                    c.assertTrue(chestRes.output().contains("block entity"), "Container refusal reports reason: " + chestRes.output());
                    c.assertTrue(level.getBlockEntity(hazardPos) instanceof ChestBlockEntity existing
                        && existing.getItem(0).is(Items.DIAMOND) && existing.getItem(0).getCount() == 3,
                        "Refused placement preserves container and contents without spilling");
                } finally {
                    if (level.getBlockEntity(hazardPos) instanceof ChestBlockEntity chest) {
                        chest.clearContent();
                    }
                    level.setBlock(hazardPos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                }

                List<BlockState> disallowedTerrain = List.of(
                    Blocks.OAK_PLANKS.defaultBlockState(),
                    Blocks.REINFORCED_DEEPSLATE.defaultBlockState(),
                    Blocks.BLUE_ICE.defaultBlockState(),
                    Blocks.PACKED_ICE.defaultBlockState(),
                    Blocks.ICE.defaultBlockState(),
                    Blocks.SNOW_BLOCK.defaultBlockState(),
                    Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true));
                for (BlockState disallowed : disallowedTerrain) {
                    level.setBlock(hazardPos, disallowed, RESTORE_FLAGS);
                    try {
                        var buildRes = runAsPlayer(op, "illagerbase place");
                        c.assertValueEqual(buildRes.code(), 0, "Refuses non-natural/protected block " + disallowed);
                        c.assertTrue(buildRes.output().contains("non-natural"),
                            "Non-natural refusal reports reason for " + disallowed + ": " + buildRes.output());
                        c.assertTrue(level.getBlockState(hazardPos).equals(disallowed), "Preserves " + disallowed);
                    } finally {
                        level.setBlock(hazardPos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                    }
                }

                var tooHigh = callPlaceAsPlayer(op, new BlockPos(origin.getX(), level.getMaxY() - 5, origin.getZ()), false, null);
                c.assertValueEqual(tooHigh.code(), 0, "Refuses top above max build height");
                c.assertTrue(tooHigh.output().contains("build height"), "Max-Y refusal reports reason: " + tooHigh.output());
                var tooLow = callPlaceAsPlayer(op, new BlockPos(origin.getX(), level.getMinY() - 1, origin.getZ()), false, null);
                c.assertValueEqual(tooLow.code(), 0, "Refuses bottom below min build height");
                c.assertTrue(tooLow.output().contains("build height"), "Min-Y refusal reports reason: " + tooLow.output());

                var border = level.getWorldBorder();
                double oldX = border.getCenterX();
                double oldZ = border.getCenterZ();
                double oldSize = border.getSize();
                try {
                    border.setCenter(origin.getX() + 0.5, origin.getZ() + 0.5);
                    border.setSize(10.0);
                    var borderRes = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(borderRes.code(), 0, "Refuses footprint crossing world border");
                    c.assertTrue(borderRes.output().contains("world border"), "Border refusal reports reason: " + borderRes.output());
                } finally {
                    border.setCenter(oldX, oldZ);
                    border.setSize(oldSize);
                }

                // 4-block halo chunk check at originZ == 2042:
                //   maxZ inclusive = 2060 -> 2-block halo (2062) stays inside chunk 128, while 4-block halo (2064) reaches chunk 129.
                // Pre-load (127..130, 127..128) so Pass 1 MUST hit unloaded halo chunk (127, 129) or (128, 129).
                for (int cx = 127; cx <= 130; cx++) {
                    for (int cz = 127; cz <= 128; cz++) {
                        level.getChunk(cx, cz);
                    }
                }
                BlockPos farHaloOrigin = new BlockPos(2048, origin.getY(), 2042);
                var unloadedRes = callPlaceAsPlayer(op, farHaloOrigin, false, null);
                c.assertValueEqual(unloadedRes.code(), 0, "Refuses unloaded 4-block halo chunk footprint");
                c.assertTrue(unloadedRes.output().contains("not loaded")
                    && (unloadedRes.output().contains("(127, 129)") || unloadedRes.output().contains("(128, 129)")),
                    "Unloaded refusal specifically hits 4-block halo row z=129 (beyond 2-block halo): " + unloadedRes.output());
                c.assertTrue(level.getChunkSource().getChunkNow(128, 129) == null,
                    "Refusal must never force-load 4-block halo chunk (128, 129)");

                // Verify exact EntitySectionStorage upper-bound formula box.maxX + 2.0 (where box.maxX = maxX_inclusive + 1.0):
                // at originX = 2043 (maxX_inclusive = 2061 -> old (maxX+2)>>4 = 128, fixed box.maxX+2 = 2064 -> chunk 129).
                for (int cx = 127; cx <= 130; cx++) {
                    level.getChunk(cx, 129);
                }
                var entitiesUnloadedRes = callPlaceAsPlayer(op, new BlockPos(2043, origin.getY(), 2042), false, null);
                c.assertValueEqual(entitiesUnloadedRes.code(), 0, "Refuses unloaded entity-margin chunk");
                c.assertTrue(entitiesUnloadedRes.output().contains("entities in chunk"),
                    "Entity-load refusal reports reason: " + entitiesUnloadedRes.output());
                c.assertTrue(level.getChunkSource().getChunkNow(129, 128) != null
                    && !level.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.pack(129, 128)),
                    "Neighbor entity-margin chunk (129, 128) is loaded with pending entities");

                try {
                    for (GameModes.Mode disallowed : List.of(
                        GameModes.Mode.HUB, GameModes.Mode.ADVENTURE, GameModes.Mode.MINIGAMES, GameModes.Mode.CREATIVE)) {
                        GameModes.state(op.player).putString("active", disallowed.name());
                        var modeRes = runAsPlayer(op, "illagerbase place");
                        c.assertValueEqual(modeRes.code(), 0, "Refuses mode/mismatch " + disallowed);
                        c.assertTrue(modeRes.output().contains("matching the current world mode"),
                            "Mode refusal reports reason: " + modeRes.output());
                    }
                    GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());

                    op.player.setGameMode(GameType.ADVENTURE);
                    var advRes = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(advRes.code(), 0, "Refuses GameType.ADVENTURE");
                    c.assertTrue(advRes.output().contains("Adventure game mode"), "Adventure refusal reports reason: " + advRes.output());

                    op.player.setGameMode(GameType.SPECTATOR);
                    var specRes = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(specRes.code(), 0, "Refuses Spectator player");
                    c.assertTrue(specRes.output().contains("Spectator"), "Spectator refusal reports reason: " + specRes.output());

                    op.player.setGameMode(GameType.SURVIVAL);
                    op.player.setHealth(0.0f);
                    var deadRes = runAsPlayer(op, "illagerbase place");
                    c.assertValueEqual(deadRes.code(), 0, "Refuses dead player");
                    c.assertTrue(deadRes.output().contains("dead"), "Dead-player refusal reports reason: " + deadRes.output());
                } finally {
                    op.player.setHealth(20.0f);
                    GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());
                    op.player.setGameMode(GameType.SURVIVAL);
                }

                c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                    "All refusals leave footprint empty");
                c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                    "All refusals spawn zero Illagers");
            });
        }));
    }
}
