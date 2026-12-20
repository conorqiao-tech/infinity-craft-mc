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
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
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
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.phys.AABB;

/** End-to-end GameTests for /illagerbase place, empty/Peaceful mode, attachments, loot, garrison, and refusals. */
public class DeepslateIllagerBaseGameTests {
    private static final int PLATFORM_OFFSET_Y = 20;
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
        private final List<Entity> trackedEntities = new ArrayList<>();
        private final Set<UUID> preExistingEntities = new HashSet<>();
        private BlockPos stagedOrigin;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            body.accept(this);
            succeed();
        }

        void saveBlock(ServerLevel level, BlockPos pos) {
            savedBlocks.computeIfAbsent(pos.immutable(), level::getBlockState);
        }

        void trackEntity(Entity entity) {
            trackedEntities.add(entity);
        }

        void trackNewEntitiesIn(ServerLevel level, BlockPos origin) {
            for (Entity entity : level.getEntities((Entity) null, footprintBox(origin).inflate(4.0), e -> true)) {
                if (!preExistingEntities.contains(entity.getUUID()) && !(entity instanceof ServerPlayer)) {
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
            int minChunkX = (feet.getX() - 18) >> 4;
            int maxChunkX = (feet.getX() + 18) >> 4;
            int minChunkZ = (feet.getZ() - 30) >> 4;
            int maxChunkZ = (feet.getZ() + 10) >> 4;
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
            stagedOrigin = origin;
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int dy = 0; dy < DeepslateIllagerBase.HEIGHT; dy++) {
                for (int dz = 0; dz < DeepslateIllagerBase.DEPTH; dz++) {
                    for (int dx = 0; dx < DeepslateIllagerBase.WIDTH; dx++) {
                        cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                        saveBlock(level, cursor);
                        if (!level.getBlockState(cursor).isAir()) {
                            level.setBlock(cursor, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                        }
                    }
                }
            }
            for (Entity existing : level.getEntities((Entity) null, footprintBox(origin).inflate(4.0), e -> true)) {
                preExistingEntities.add(existing.getUUID());
            }
            return origin;
        }

        @Override void cleanup() {
            ServerLevel level = c.getLevel();
            if (stagedOrigin != null) {
                trackNewEntitiesIn(level, stagedOrigin);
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
                });
            savedBlocks.clear();
        }
    }

    private static AABB footprintBox(BlockPos origin) {
        return new AABB(
            origin.getX(), origin.getY(), origin.getZ(),
            origin.getX() + DeepslateIllagerBase.WIDTH,
            origin.getY() + DeepslateIllagerBase.HEIGHT,
            origin.getZ() + DeepslateIllagerBase.DEPTH);
    }

    private record CommandResult(int code, String output) {}

    private static CommandResult runCommand(CommandSourceStack source, String command) {
        MessageCapture capture = new MessageCapture();
        try {
            int code = source.getServer().getCommands().getDispatcher()
                .execute(command, source.withSource(capture));
            return new CommandResult(code, capture.joined());
        } catch (CommandSyntaxException rejected) {
            return new CommandResult(0, rejected.getMessage());
        }
    }

    private static CommandResult callPlace(CommandSourceStack source, ServerPlayer player, BlockPos origin, boolean empty) {
        MessageCapture capture = new MessageCapture();
        boolean ok = DeepslateIllagerBase.place(source.withSource(capture), player, origin, empty);
        return new CommandResult(ok ? 1 : 0, capture.joined());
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
        c.assertValueEqual(banners, DeepslateIllagerBase.EXPECTED_BANNERS,
            "Keep must include exactly 9 ominous banners");
        c.assertTrue(lanterns >= 12, "Keep must include all placed lanterns, found " + lanterns);
        c.assertTrue(barConnected, "Iron bars must recompute neighbor connections");
        c.assertTrue(wallConnected, "Deepslate brick walls must recompute neighbor connections");
        c.assertTrue(fenceConnected, "Dark oak fences must recompute neighbor connections");

        // Verify west courtyard staircase headroom is open through dy=4..5 and stairs climb cleanly.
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

        // Verify Evoker spawn position has no carpet collision.
        c.assertTrue(level.getBlockState(origin.offset(DeepslateIllagerBase.KEEP_EVOKER)).isAir(),
            "Evoker spawn block must be clear air without carpet collision");

        HolderLookup.RegistryLookup<Enchantment> enchants = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);

        // 1. Armory Chest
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

        // 2. Upper Commander's Vault Chest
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

        // 3. Sub-Cellar Barrel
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
            var secondOp = s.join("illager-otherop", 6);
            BlockPos origin = s.stagePlayer(player, 2);
            ServerLevel level = c.getLevel();
            var dispatcher = level.getServer().getCommands().getDispatcher();
            var root = dispatcher.getRoot().getChild("illagerbase");
            c.assertTrue(root != null, "/illagerbase command is registered");
            c.assertFalse(root.canUse(player.player.createCommandSourceStack()),
                "Non-OP cannot see or use /illagerbase");
            c.assertFalse(root.canUse(level.getServer().createCommandSourceStack()),
                "Console-only source without player cannot use /illagerbase");

            var denied = runCommand(player.player.createCommandSourceStack(), "illagerbase place");
            c.assertValueEqual(denied.code(), 0, "Non-OP execution of /illagerbase place is denied");

            var forged = callPlace(
                player.player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS),
                player.player, origin, false);
            c.assertValueEqual(forged.code(), 0, "Forged elevated source cannot bypass actual OP2 check");
            c.assertTrue(forged.output().contains("OP2+"), "Forged-source refusal reports OP2 requirement: " + forged.output());

            // OP2 with stripped source permission is denied.
            OperatorGameTests.level(player.player, LevelBasedPermissionSet.GAMEMASTER);
            var stripped = callPlace(
                player.player.createCommandSourceStack().withPermission(PermissionSet.NO_PERMISSIONS),
                player.player, origin, false);
            c.assertValueEqual(stripped.code(), 0, "OP2 with downgraded source permission is denied");
            c.assertTrue(stripped.output().contains("OP2+"), "Stripped-source refusal reports OP2 requirement");

            // Mismatched / delegated OP2 source (source entity != target player) is denied.
            OperatorGameTests.level(secondOp.player, LevelBasedPermissionSet.GAMEMASTER);
            var delegated = callPlace(secondOp.player.createCommandSourceStack(), player.player, origin, false);
            c.assertValueEqual(delegated.code(), 0, "Mismatched delegated OP2 source is denied");
            c.assertTrue(delegated.output().contains("delegated"), "Delegated-source refusal reports reason: " + delegated.output());

            c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                "Denied placements leave blocks untouched");
            c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin).inflate(2.0)).isEmpty(),
                "Denied placements spawn zero Illagers");
        }));
    }

    @GameTest(maxTicks = 1200)
    public void op2PlacesFullKeepOnNaturalTerrainWithLootAndGarrison(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-op2", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            BlockPos origin = s.stagePlayer(op, 2);
            ServerLevel level = c.getLevel();
            c.assertTrue(level.getDifficulty() != Difficulty.PEACEFUL,
                "GameTest overworld must not be Peaceful when verifying garrison");

            // Natural terrain blocks inside the footprint must be accepted by the allowlist.
            level.setBlock(origin.offset(4, 0, 4), Blocks.GRASS_BLOCK.defaultBlockState(), RESTORE_FLAGS);
            level.setBlock(origin.offset(4, 1, 4), Blocks.SHORT_GRASS.defaultBlockState(), RESTORE_FLAGS);
            level.setBlock(origin.offset(5, 0, 5), Blocks.DIRT.defaultBlockState(), RESTORE_FLAGS);

            var placed = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
            c.assertValueEqual(placed.code(), 1, "OP2 executes /illagerbase place successfully: " + placed.output());
            assertStructurePaletteAndLoot(c, level, origin);

            List<AbstractIllager> illagers = level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin));
            long pillagers = illagers.stream().filter(e -> e instanceof Pillager && e.isAlive()).count();
            long vindicators = illagers.stream().filter(e -> e instanceof Vindicator && e.isAlive()).count();
            long evokers = illagers.stream().filter(e -> e instanceof Evoker && e.isAlive()).count();
            c.assertValueEqual(illagers.size(), DeepslateIllagerBase.EXPECTED_GARRISON,
                "Keep spawns exactly 5 garrison Illagers");
            c.assertValueEqual(pillagers, 2L, "Keep spawns 2 Pillagers on watchtowers");
            c.assertValueEqual(vindicators, 2L, "Keep spawns 2 Vindicators in courtyard");
            c.assertValueEqual(evokers, 1L, "Keep spawns 1 Evoker in upper keep");
            for (AbstractIllager illager : illagers) {
                c.assertTrue(illager.isPersistenceRequired(),
                    "Every garrison Illager must have persistence required: " + illager.getType());
                c.assertFalse(illager.canJoinRaid(),
                    "Every garrison Illager must stay independent of raids: " + illager.getType());
            }
        }));
    }

    @GameTest(maxTicks = 1200)
    public void emptyAndPeacefulModesPlaceKeepAndLootWithoutIllagers(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-empty", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            BlockPos origin = s.stagePlayer(op, 2);
            ServerLevel level = c.getLevel();

            var emptyResult = runCommand(op.player.createCommandSourceStack(), "illagerbase place empty");
            c.assertValueEqual(emptyResult.code(), 1, "OP2 executes /illagerbase place empty successfully");
            c.assertTrue(emptyResult.output().contains("empty mode"), "Empty output notes mode: " + emptyResult.output());
            assertStructurePaletteAndLoot(c, level, origin);
            c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                "Empty mode spawns zero Illagers");

            // Also verify Peaceful difficulty spawns 0 Illagers without passing `empty`.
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
                var peacefulResult = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                c.assertValueEqual(peacefulResult.code(), 1, "Peaceful placement succeeds");
                c.assertTrue(peacefulResult.output().contains("Peaceful difficulty"),
                    "Peaceful output notes difficulty: " + peacefulResult.output());
                c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                    "Peaceful placement spawns zero Illagers");
            } finally {
                level.getServer().setDifficulty(previous, true);
            }
        }));
    }

    @GameTest(maxTicks = 1200)
    public void refusesHazardsEntitiesBordersChunksAndDisallowedStates(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-safe", 2);
            var bystander = s.join("illager-guest", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            BlockPos origin = s.stagePlayer(op, 2);
            ServerLevel level = c.getLevel();

            // 1. Overlapping player inside footprint.
            BlockPos inside = origin.offset(9, 1, 9);
            bystander.player.connection.teleport(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
            bystander.drain();
            var playerOverlap = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
            c.assertValueEqual(playerOverlap.code(), 0, "Refuses overlapping player");
            c.assertTrue(playerOverlap.output().contains("entity"), "Player overlap reports entity reason: " + playerOverlap.output());
            c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(), "Player overlap leaves footprint unchanged");

            BlockPos safeSpot = origin.offset(-8, 1, 24);
            bystander.player.connection.teleport(safeSpot.getX() + 0.5, safeSpot.getY(), safeSpot.getZ() + 0.5, 0f, 0f);
            bystander.drain();

            // 2. Non-player entity overlap (armor stand).
            ArmorStand stand = EntityTypes.ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(stand != null, "ArmorStand instantiates");
            stand.snapTo(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
            level.addFreshEntity(stand);
            s.trackEntity(stand);
            var standOverlap = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
            c.assertValueEqual(standOverlap.code(), 0, "Refuses non-player entity overlap");
            c.assertTrue(standOverlap.output().contains("entity"), "Entity overlap reports reason: " + standOverlap.output());
            c.assertTrue(stand.isAlive(), "Refused placement preserves overlapping entity");
            stand.discard();

            // 3. Unbreakable blocks (Bedrock and Barrier).
            BlockPos hazardPos = origin.offset(5, 2, 5);
            for (Block unbreakable : List.of(Blocks.BEDROCK, Blocks.BARRIER)) {
                level.setBlock(hazardPos, unbreakable.defaultBlockState(), RESTORE_FLAGS);
                try {
                    var res = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                    c.assertValueEqual(res.code(), 0, "Refuses unbreakable block " + unbreakable);
                    c.assertTrue(res.output().contains("unbreakable"), "Unbreakable refusal reports reason: " + res.output());
                    c.assertTrue(level.getBlockState(hazardPos).is(unbreakable), "Preserves " + unbreakable);
                    c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(), "Leaves footprint unchanged");
                } finally {
                    level.setBlock(hazardPos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
                }
            }

            // 4. Container / block entity refusal (chest with item survives intact).
            level.setBlock(hazardPos, Blocks.CHEST.defaultBlockState(), RESTORE_FLAGS);
            if (level.getBlockEntity(hazardPos) instanceof ChestBlockEntity chest) {
                chest.setItem(0, new ItemStack(Items.DIAMOND, 3));
            }
            try {
                var chestRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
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

            // 5. Non-natural build block refusal (oak planks).
            level.setBlock(hazardPos, Blocks.OAK_PLANKS.defaultBlockState(), RESTORE_FLAGS);
            try {
                var buildRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                c.assertValueEqual(buildRes.code(), 0, "Refuses footprint containing non-natural build block");
                c.assertTrue(buildRes.output().contains("non-natural"), "Build-block refusal reports reason: " + buildRes.output());
                c.assertTrue(level.getBlockState(hazardPos).is(Blocks.OAK_PLANKS), "Preserves non-natural build block");
            } finally {
                level.setBlock(hazardPos, Blocks.AIR.defaultBlockState(), RESTORE_FLAGS);
            }

            // 6. Out-of-bounds Y ranges.
            var tooHigh = callPlace(op.player.createCommandSourceStack(), op.player,
                new BlockPos(origin.getX(), level.getMaxY() - 5, origin.getZ()), false);
            c.assertValueEqual(tooHigh.code(), 0, "Refuses top above max build height");
            c.assertTrue(tooHigh.output().contains("build height"), "Max-Y refusal reports reason: " + tooHigh.output());
            var tooLow = callPlace(op.player.createCommandSourceStack(), op.player,
                new BlockPos(origin.getX(), level.getMinY() - 1, origin.getZ()), false);
            c.assertValueEqual(tooLow.code(), 0, "Refuses bottom below min build height");
            c.assertTrue(tooLow.output().contains("build height"), "Min-Y refusal reports reason: " + tooLow.output());

            // 7. World border refusal (restore original center and size immediately).
            var border = level.getWorldBorder();
            double oldX = border.getCenterX();
            double oldZ = border.getCenterZ();
            double oldSize = border.getSize();
            try {
                border.setCenter(origin.getX() + 0.5, origin.getZ() + 0.5);
                border.setSize(10.0);
                var borderRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                c.assertValueEqual(borderRes.code(), 0, "Refuses footprint crossing world border");
                c.assertTrue(borderRes.output().contains("world border"), "Border refusal reports reason: " + borderRes.output());
            } finally {
                border.setCenter(oldX, oldZ);
                border.setSize(oldSize);
            }

            // 8. Unloaded chunk refusal without force-loading.
            BlockPos farOrigin = origin.offset(2048, 0, 2048);
            var unloadedRes = callPlace(op.player.createCommandSourceStack(), op.player, farOrigin, false);
            c.assertValueEqual(unloadedRes.code(), 0, "Refuses unloaded chunk footprint");
            c.assertTrue(unloadedRes.output().contains("not loaded"), "Unloaded refusal reports reason: " + unloadedRes.output());
            c.assertTrue(level.getChunkSource().getChunkNow(farOrigin.getX() >> 4, farOrigin.getZ() >> 4) == null,
                "Refusal must never force-load unloaded chunks");

            // 9. Disallowed modes, mode mismatch, Adventure, Spectator, and dead player.
            try {
                for (GameModes.Mode disallowed : List.of(
                    GameModes.Mode.HUB, GameModes.Mode.ADVENTURE, GameModes.Mode.MINIGAMES, GameModes.Mode.CREATIVE)) {
                    GameModes.state(op.player).putString("active", disallowed.name());
                    var modeRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                    c.assertValueEqual(modeRes.code(), 0, "Refuses mode/mismatch " + disallowed);
                    c.assertTrue(modeRes.output().contains("matching the current world mode"),
                        "Mode refusal reports reason: " + modeRes.output());
                }
                GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());

                op.player.setGameMode(GameType.ADVENTURE);
                var advRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                c.assertValueEqual(advRes.code(), 0, "Refuses GameType.ADVENTURE");
                c.assertTrue(advRes.output().contains("Adventure game mode"), "Adventure refusal reports reason: " + advRes.output());

                op.player.setGameMode(GameType.SPECTATOR);
                var specRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                c.assertValueEqual(specRes.code(), 0, "Refuses Spectator player");
                c.assertTrue(specRes.output().contains("Spectator"), "Spectator refusal reports reason: " + specRes.output());

                op.player.setGameMode(GameType.SURVIVAL);
                op.player.setHealth(0.0f);
                var deadRes = runCommand(op.player.createCommandSourceStack(), "illagerbase place");
                c.assertValueEqual(deadRes.code(), 0, "Refuses dead player");
                c.assertTrue(deadRes.output().contains("dead"), "Dead-player refusal reports reason: " + deadRes.output());
            } finally {
                op.player.setHealth(20.0f);
                GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());
                op.player.setGameMode(GameType.SURVIVAL);
            }

            c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                "All refusals leave footprint empty");
            c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin).inflate(2.0)).isEmpty(),
                "All refusals spawn zero Illagers");
        }));
    }
}
