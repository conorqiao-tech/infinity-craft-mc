package dev.convergence;

import com.mojang.brigadier.context.CommandContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import dev.convergence.mixin.AgentConsoleSourceAccess;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission.HasCommandLevel;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.illager.AbstractIllager;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.AbstractBannerBlock;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBannerBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.AABB;

/**
 * OP2+ fortified 19×14×19 Deepslate Illager Keep placed on demand in clear natural terrain.
 * Uses only vanilla blocks, items, banners, and mobs. Placement is fixed-orientation
 * (south gatehouse at +Z) and performs best-effort snapshot rollback on any post-write failure.
 */
public final class DeepslateIllagerBase {
    static final int WIDTH = 19;
    static final int HEIGHT = 14;
    static final int DEPTH = 19;
    static final int CENTER = WIDTH / 2;
    static final int FORWARD_GAP = 3;

    // Local coordinates (relative to origin) for key containers and garrison spawns.
    static final BlockPos ARMORY_CHEST = new BlockPos(16, 1, 11);
    static final BlockPos VAULT_CHEST = new BlockPos(9, 9, 2);
    static final BlockPos SUBCELLAR_BARREL = new BlockPos(13, 1, 2);

    static final BlockPos SW_PILLAGER = new BlockPos(2, 10, 16);
    static final BlockPos SE_PILLAGER = new BlockPos(16, 10, 16);
    static final BlockPos WEST_VINDICATOR = new BlockPos(6, 1, 12);
    static final BlockPos EAST_VINDICATOR = new BlockPos(11, 1, 12);
    static final BlockPos KEEP_EVOKER = new BlockPos(9, 9, 4);

    static final int EXPECTED_GARRISON = 5;
    static final int EXPECTED_BANNERS = 9;
    static final int ARMORY_SLOTS = 9;
    static final int VAULT_SLOTS = 8;
    static final int BARREL_SLOTS = 11;

    // Keep updates strictly bounded inside pre-checked chunks and skip removal side effects.
    private static final int WRITE_FLAGS =
        Block.UPDATE_CLIENTS
            | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    // Explicit natural-terrain allowlist so builds, hubs, containers, ice roads, and infrastructure are never replaced.
    private static final Set<Block> NATURAL_TERRAIN = Set.of(
        Blocks.AIR, Blocks.CAVE_AIR, Blocks.VOID_AIR, Blocks.WATER,
        Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.ROOTED_DIRT,
        Blocks.PODZOL, Blocks.MYCELIUM, Blocks.MUD,
        Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL, Blocks.CLAY, Blocks.SANDSTONE, Blocks.RED_SANDSTONE,
        Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.TUFF, Blocks.CALCITE, Blocks.DEEPSLATE,
        Blocks.SNOW, Blocks.MOSS_BLOCK, Blocks.MOSS_CARPET,
        Blocks.SHORT_GRASS, Blocks.TALL_GRASS, Blocks.FERN, Blocks.LARGE_FERN,
        Blocks.DEAD_BUSH, Blocks.BUSH, Blocks.SHORT_DRY_GRASS, Blocks.TALL_DRY_GRASS,
        Blocks.VINE, Blocks.BROWN_MUSHROOM, Blocks.RED_MUSHROOM
    );

    private record ResolvedEnchantments(
        Holder<Enchantment> quickCharge,
        Holder<Enchantment> piercing,
        Holder<Enchantment> unbreaking,
        Holder<Enchantment> sharpness,
        Holder<Enchantment> protection,
        Holder<Enchantment> efficiency,
        Holder<Enchantment> mending
    ) {}

    private DeepslateIllagerBase() {}

    static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
            dispatcher.register(Commands.literal("illagerbase")
                .requires(CommunityServer.requireSource(DeepslateIllagerBase::hasCommandPermission))
                .then(Commands.literal("place")
                    .executes(ctx -> executePlace(ctx, false))
                    .then(Commands.literal("empty")
                        .executes(ctx -> executePlace(ctx, true))))));
    }

    static boolean hasCommandPermission(CommandSourceStack source) {
        if (!source.permissions().hasPermission(new HasCommandLevel(PermissionLevel.GAMEMASTERS))) {
            return false;
        }
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            return false;
        }
        // Reject delegated `execute as <OP2>` sources (console, command block, or another player).
        if (((AgentConsoleSourceAccess) source).infinity$getOutput() != player.commandSource()) {
            return false;
        }
        return player.permissions().hasPermission(new HasCommandLevel(PermissionLevel.GAMEMASTERS));
    }

    static boolean isAllowedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    static boolean isReplaceableNaturalTerrain(BlockState state) {
        if (state.getBlock() instanceof LeavesBlock) {
            return !state.getValue(LeavesBlock.PERSISTENT);
        }
        return state.isAir()
            || NATURAL_TERRAIN.contains(state.getBlock())
            || state.is(BlockTags.BASE_STONE_OVERWORLD)
            || state.is(BlockTags.DIRT)
            || state.is(BlockTags.SAND)
            || state.is(BlockTags.ORES)
            || state.is(BlockTags.FLOWERS)
            || state.is(BlockTags.SMALL_FLOWERS);
    }

    static BlockPos placementOrigin(ServerPlayer player) {
        Direction facing = player.getDirection();
        BlockPos pos = player.blockPosition();
        int originY = pos.getY() - 1;
        int originX;
        int originZ;
        switch (facing) {
            case SOUTH -> {
                originX = pos.getX() - CENTER;
                originZ = pos.getZ() + FORWARD_GAP;
            }
            case EAST -> {
                originX = pos.getX() + FORWARD_GAP;
                originZ = pos.getZ() - CENTER;
            }
            case WEST -> {
                originX = pos.getX() - FORWARD_GAP - (WIDTH - 1);
                originZ = pos.getZ() - CENTER;
            }
            default -> { // NORTH (default orientation: South gate faces player)
                originX = pos.getX() - CENTER;
                originZ = pos.getZ() - FORWARD_GAP - (DEPTH - 1);
            }
        }
        return new BlockPos(originX, originY, originZ);
    }

    private static int executePlace(CommandContext<CommandSourceStack> ctx, boolean empty) {
        CommandSourceStack source = ctx.getSource();
        if (!hasCommandPermission(source)) {
            source.sendFailure(Component.literal("Requires an OP2+ (GAMEMASTERS) player running the command directly."));
            return 0;
        }
        ServerPlayer player;
        try {
            player = source.getPlayerOrException();
        } catch (Exception e) {
            source.sendFailure(Component.literal("This command must be run directly by an OP2+ player."));
            return 0;
        }
        return place(source, player, placementOrigin(player), empty) ? 1 : 0;
    }

    static boolean place(CommandSourceStack source, ServerPlayer player, BlockPos origin, boolean empty) {
        return place(source, player, origin, empty, null);
    }

    static boolean place(CommandSourceStack source, ServerPlayer player, BlockPos origin, boolean empty, Runnable beforeVerifyHook) {
        if (!hasCommandPermission(source) || source.getEntity() != player) {
            source.sendFailure(Component.literal("Requires an OP2+ (GAMEMASTERS) player executing directly (delegated/mismatched sources are refused)."));
            return false;
        }
        if (player.level().getServer().getPlayerList().getPlayer(player.getUUID()) != player) {
            source.sendFailure(Component.literal("Player session is no longer active."));
            return false;
        }
        if (!player.isAlive() || player.isSpectator()) {
            source.sendFailure(Component.literal("Cannot place the Deepslate Illager Base while dead or in Spectator mode."));
            return false;
        }

        ServerLevel level = player.level();
        GameModes.Mode playerMode = GameModes.current(player);
        GameModes.Mode worldMode = GameModes.of(level);
        if (!isAllowedMode(playerMode) || !isAllowedMode(worldMode) || playerMode != worldMode) {
            source.sendFailure(Component.literal("Deepslate Illager Base placement is only allowed in Survival, Hardcore, or Creative matching the current world mode (current: "
                + playerMode + " / world: " + worldMode + ")."));
            return false;
        }
        if (player.gameMode() == GameType.ADVENTURE) {
            source.sendFailure(Component.literal("Deepslate Illager Base placement is disabled in Adventure game mode."));
            return false;
        }

        String refusal = validateFootprint(level, origin);
        if (refusal != null) {
            source.sendFailure(Component.literal(refusal));
            return false;
        }

        // Pre-flight all registry dependencies before touching a single block.
        ResolvedEnchantments resolved;
        ItemStack ominousBanner;
        try {
            resolved = resolveEnchantments(level);
            ominousBanner = Raid.getOminousBannerInstance(
                level.registryAccess().lookupOrThrow(Registries.BANNER_PATTERN));
        } catch (RuntimeException missing) {
            source.sendFailure(Component.literal("Refused: required registry data is unavailable (" + missing.getMessage() + ")."));
            return false;
        }

        BlockState[] snapshot = snapshotFootprint(level, origin);
        List<Mob> spawnedMobs = new ArrayList<>();
        boolean peaceful = level.getDifficulty() == Difficulty.PEACEFUL;
        int expectedSpawn = (empty || peaceful) ? 0 : EXPECTED_GARRISON;

        try {
            buildStructure(level, origin, ominousBanner);
            recomputeConnections(level, origin);
            populateContainers(level, origin, resolved);
            if (expectedSpawn > 0) {
                spawnGarrison(level, origin, spawnedMobs);
            }
            if (beforeVerifyHook != null) {
                beforeVerifyHook.run();
            }
            verifyPlacement(level, origin, expectedSpawn, spawnedMobs.size());
        } catch (RuntimeException failure) {
            int rollbackFailures = rollback(level, origin, snapshot, spawnedMobs, failure);
            String note = rollbackFailures > 0
                ? " (" + rollbackFailures + " rollback step(s) failed; inspect area)"
                : "";
            source.sendFailure(Component.literal("Placement failed and was rolled back" + note + ": " + failure.getMessage()));
            return false;
        }

        String garrisonNote;
        if (empty) {
            garrisonNote = "0 Illagers (empty mode)";
        } else if (peaceful) {
            garrisonNote = "0 Illagers (Peaceful difficulty)";
        } else {
            garrisonNote = spawnedMobs.size() + " persistent Illagers";
        }

        source.sendSuccess(() -> Component.literal(
            "Placed Deepslate Illager Base (" + WIDTH + "x" + HEIGHT + "x" + DEPTH + ") at "
                + origin.getX() + ", " + origin.getY() + ", " + origin.getZ()
                + " with 3 loot containers and " + garrisonNote + "."),
            true);
        return true;
    }

    private static ResolvedEnchantments resolveEnchantments(ServerLevel level) {
        HolderLookup.RegistryLookup<Enchantment> enchants = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        return new ResolvedEnchantments(
            enchants.getOrThrow(Enchantments.QUICK_CHARGE),
            enchants.getOrThrow(Enchantments.PIERCING),
            enchants.getOrThrow(Enchantments.UNBREAKING),
            enchants.getOrThrow(Enchantments.SHARPNESS),
            enchants.getOrThrow(Enchantments.PROTECTION),
            enchants.getOrThrow(Enchantments.EFFICIENCY),
            enchants.getOrThrow(Enchantments.MENDING)
        );
    }

    static String validateFootprint(ServerLevel level, BlockPos origin) {
        int minX = origin.getX();
        int minY = origin.getY();
        int minZ = origin.getZ();
        int maxX = minX + WIDTH - 1;
        int maxY = minY + HEIGHT - 1;
        int maxZ = minZ + DEPTH - 1;

        if (minY < level.getMinY() || maxY > level.getMaxY()) {
            return "Refused: footprint Y range [" + minY + ".." + maxY
                + "] is outside world build height [" + level.getMinY() + ".." + level.getMaxY() + "].";
        }

        AABB box = new AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0);
        if (!level.getWorldBorder().isWithinBounds(box)) {
            return "Refused: footprint extends outside the world border.";
        }

        // Pass 1: verify all chunks in footprint + 4-block neighbor halo are already materialized
        // (covers container setChanged() -> conductor -> comparator -> double-chest/wire reads; banners use blockEntityChanged()).
        int minChunkX = (minX - 4) >> 4;
        int maxChunkX = (maxX + 4) >> 4;
        int minChunkZ = (minZ - 4) >> 4;
        int maxChunkZ = (maxZ + 4) >> 4;
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    return "Refused: chunk (" + cx + ", " + cz + ") in or adjacent to footprint is not loaded.";
                }
            }
        }
        // Pass 2: verify entity storage is loaded across the exact EntitySectionStorage query bounds
        // (box.min - 2.0 .. box.max + 2.0, where box.max = maxBlock + 1.0).
        int entMinChunkX = SectionPos.posToSectionCoord(box.minX - 2.0);
        int entMaxChunkX = SectionPos.posToSectionCoord(box.maxX + 2.0);
        int entMinChunkZ = SectionPos.posToSectionCoord(box.minZ - 2.0);
        int entMaxChunkZ = SectionPos.posToSectionCoord(box.maxZ + 2.0);
        for (int cx = entMinChunkX; cx <= entMaxChunkX; cx++) {
            for (int cz = entMinChunkZ; cz <= entMaxChunkZ; cz++) {
                if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) {
                    return "Refused: entities in chunk (" + cx + ", " + cz + ") are not loaded yet.";
                }
            }
        }

        List<Entity> overlapping = level.getEntities((Entity) null, box, e -> true);
        if (!overlapping.isEmpty()) {
            Entity first = overlapping.getFirst();
            return "Refused: footprint overlaps " + overlapping.size() + " entity/entities (first: "
                + first.getName().getString() + ").";
        }

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(minX + dx, minY + dy, minZ + dz);
                    if (level.getBlockEntity(cursor) != null) {
                        return "Refused: footprint contains a block entity at "
                            + cursor.getX() + ", " + cursor.getY() + ", " + cursor.getZ() + ".";
                    }
                    BlockState state = level.getBlockState(cursor);
                    if (state.getDestroySpeed(level, cursor) < 0.0f) {
                        return "Refused: footprint contains unbreakable block " + state.getBlock()
                            + " at " + cursor.getX() + ", " + cursor.getY() + ", " + cursor.getZ() + ".";
                    }
                    if (!isReplaceableNaturalTerrain(state)) {
                        return "Refused: footprint contains non-natural block " + state.getBlock()
                            + " at " + cursor.getX() + ", " + cursor.getY() + ", " + cursor.getZ() + ".";
                    }
                }
            }
        }
        return null;
    }

    private static int flatIndex(int dx, int dy, int dz) {
        return (dy * DEPTH + dz) * WIDTH + dx;
    }

    private static BlockState[] snapshotFootprint(ServerLevel level, BlockPos origin) {
        BlockState[] snapshot = new BlockState[WIDTH * HEIGHT * DEPTH];
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    snapshot[flatIndex(dx, dy, dz)] = level.getBlockState(cursor);
                }
            }
        }
        return snapshot;
    }

    private static int rollback(ServerLevel level, BlockPos origin, BlockState[] snapshot, List<Mob> spawnedMobs, RuntimeException primary) {
        int failures = 0;
        for (Mob mob : spawnedMobs) {
            try {
                if (!mob.isRemoved()) {
                    mob.discard();
                }
            } catch (RuntimeException secondary) {
                failures++;
                if (primary != null && primary != secondary) primary.addSuppressed(secondary);
            }
        }
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = HEIGHT - 1; dy >= 0; dy--) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState original = snapshot[flatIndex(dx, dy, dz)];
                    try {
                        if (!level.getBlockState(cursor).equals(original)) {
                            boolean ok = level.setBlock(cursor, original, WRITE_FLAGS);
                            if (!ok || !level.getBlockState(cursor).equals(original)) {
                                failures++;
                            }
                        }
                    } catch (RuntimeException secondary) {
                        failures++;
                        if (primary != null && primary != secondary) primary.addSuppressed(secondary);
                    }
                }
            }
        }
        return failures;
    }

    private static void set(ServerLevel level, BlockPos origin, int dx, int dy, int dz, BlockState state) {
        BlockPos pos = origin.offset(dx, dy, dz);
        level.setBlock(pos, state, WRITE_FLAGS);
        if (!level.getBlockState(pos).equals(state)) {
            throw new IllegalStateException("Failed to write block " + state.getBlock() + " at " + pos);
        }
    }

    private static boolean needsShapeUpdate(BlockState state) {
        Block block = state.getBlock();
        return block instanceof IronBarsBlock
            || block instanceof FenceBlock
            || block instanceof WallBlock
            || block instanceof StairBlock;
    }

    private static void recomputeConnections(ServerLevel level, BlockPos origin) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState current = level.getBlockState(cursor);
                    if (!needsShapeUpdate(current)) continue;
                    BlockState updated = Block.updateFromNeighbourShapes(current, level, cursor);
                    if (!updated.equals(current)) {
                        boolean ok = level.setBlock(cursor, updated, WRITE_FLAGS);
                        if (!ok || !level.getBlockState(cursor).equals(updated)) {
                            throw new IllegalStateException("Failed to update connection shape at " + cursor);
                        }
                    }
                }
            }
        }
    }

    private static BlockState wallBrick(int dx, int dy, int dz) {
        // Deterministic weathering pattern for visual variety and reproducible builds.
        int hash = Math.floorMod(dx * 31 + dy * 17 + dz * 13, 11);
        return (hash == 0 || hash == 5)
            ? Blocks.CRACKED_DEEPSLATE_BRICKS.defaultBlockState()
            : Blocks.DEEPSLATE_BRICKS.defaultBlockState();
    }

    private static BlockState stair(Block block, Direction facing, Half half) {
        return block.defaultBlockState()
            .setValue(StairBlock.FACING, facing)
            .setValue(StairBlock.HALF, half);
    }

    private static BlockState slab(Block block, SlabType type) {
        return block.defaultBlockState().setValue(SlabBlock.TYPE, type);
    }

    private static BlockState pillar(Block block, Direction.Axis axis) {
        return block.defaultBlockState().setValue(RotatedPillarBlock.AXIS, axis);
    }

    private static BlockState lantern(Block block, boolean hanging) {
        return block.defaultBlockState().setValue(LanternBlock.HANGING, hanging);
    }

    private static BlockState wallBanner(Direction facing) {
        return Blocks.WALL_BANNER.white().defaultBlockState().setValue(WallBannerBlock.FACING, facing);
    }

    private static void placeOminousWallBanner(ServerLevel level, BlockPos origin, int dx, int dy, int dz, Direction facing, ItemStack template) {
        BlockPos pos = origin.offset(dx, dy, dz);
        BlockState state = wallBanner(facing);
        set(level, origin, dx, dy, dz, state);
        if (!(level.getBlockEntity(pos) instanceof BannerBlockEntity banner)) {
            throw new IllegalStateException("Missing BannerBlockEntity at " + pos);
        }
        banner.applyComponentsFromItemStack(template);
        // Mark chunk unsaved and sync clients without calling updateNeighbourForOutputSignal()
        // (avoids transitive comparator/double-chest/redstone chunk reads past the outer keep edge).
        level.blockEntityChanged(pos);
        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
    }

    private static void placeOminousFloorBanner(ServerLevel level, BlockPos origin, int dx, int dy, int dz, int rotation, ItemStack template) {
        BlockPos pos = origin.offset(dx, dy, dz);
        BlockState state = Blocks.BANNER.white().defaultBlockState().setValue(BannerBlock.ROTATION, rotation);
        set(level, origin, dx, dy, dz, state);
        if (!(level.getBlockEntity(pos) instanceof BannerBlockEntity banner)) {
            throw new IllegalStateException("Missing BannerBlockEntity at " + pos);
        }
        banner.applyComponentsFromItemStack(template);
        level.blockEntityChanged(pos);
        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
    }

    static void buildStructure(ServerLevel level, BlockPos origin, ItemStack ominousBanner) {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState polished = Blocks.POLISHED_DEEPSLATE.defaultBlockState();
        BlockState chiseled = Blocks.CHISELED_DEEPSLATE.defaultBlockState();
        BlockState cobbled = Blocks.COBBLED_DEEPSLATE.defaultBlockState();
        BlockState tiles = Blocks.DEEPSLATE_TILES.defaultBlockState();
        BlockState brickWall = Blocks.DEEPSLATE_BRICK_WALL.defaultBlockState();
        BlockState planks = Blocks.DARK_OAK_PLANKS.defaultBlockState();
        BlockState logY = pillar(Blocks.DARK_OAK_LOG, Direction.Axis.Y);
        BlockState logX = pillar(Blocks.DARK_OAK_LOG, Direction.Axis.X);
        BlockState fence = Blocks.DARK_OAK_FENCE.defaultBlockState();
        BlockState bars = Blocks.IRON_BARS.defaultBlockState();
        BlockState chain = Blocks.IRON_CHAIN.defaultBlockState();
        BlockState redCarpet = Blocks.CARPET.red().defaultBlockState();
        BlockState blackCarpet = Blocks.CARPET.black().defaultBlockState();
        BlockState grayCarpet = Blocks.CARPET.gray().defaultBlockState();

        // 1. Clear the verified natural-terrain footprint with bounded flags and removal side-effects skipped.
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    set(level, origin, dx, dy, dz, air);
                }
            }
        }

        // 2. Foundation slab (dy = 0): cobbled base, polished border, tiled paths & chiseled medallions.
        for (int dz = 0; dz < DEPTH; dz++) {
            for (int dx = 0; dx < WIDTH; dx++) {
                BlockState floor = cobbled;
                if (dx == 0 || dx == WIDTH - 1 || dz == 0 || dz == DEPTH - 1) {
                    floor = polished;
                } else if ((dx >= 8 && dx <= 10 && dz >= 9 && dz <= 17)
                    || (dx >= 5 && dx <= 13 && dz >= 2 && dz <= 8)) {
                    floor = tiles;
                }
                set(level, origin, dx, 0, dz, floor);
            }
        }
        // Rugged dungeon corner in sub-cellar brig & alchemy store.
        for (int dz = 2; dz <= 4; dz++) {
            for (int dx = 5; dx <= 7; dx++) {
                set(level, origin, dx, 0, dz, (dx + dz) % 2 == 0 ? cobbled : Blocks.CRACKED_DEEPSLATE_BRICKS.defaultBlockState());
            }
        }
        set(level, origin, 9, 0, 12, chiseled);
        set(level, origin, 9, 0, 5, chiseled);

        // 3. Outer curtain walls (dy = 1..4) with walkway at dy = 4 and battlements at dy = 5.
        buildCurtainWalls(level, origin, polished, tiles, brickWall);

        // 4. Four corner 5x5 watchtowers (NW, NE, SW, SE).
        buildWatchtower(level, origin, 0, 0, Direction.SOUTH, Direction.EAST);
        buildWatchtower(level, origin, 14, 0, Direction.SOUTH, Direction.WEST);
        buildWatchtower(level, origin, 0, 14, Direction.NORTH, Direction.EAST);
        buildWatchtower(level, origin, 14, 14, Direction.NORTH, Direction.WEST);

        // 5. South Gatehouse (dx = 6..12, dz = 16..18).
        for (int dy = 1; dy <= 5; dy++) {
            for (int dx = 6; dx <= 12; dx++) {
                if (dx >= 8 && dx <= 10 && dy <= 3) {
                    set(level, origin, dx, dy, 17, dy == 3 ? bars : air);
                    set(level, origin, dx, dy, 16, air);
                } else if (dy <= 4) {
                    set(level, origin, dx, dy, 17, (dx == 6 || dx == 12) ? polished : wallBrick(dx, dy, 17));
                }
            }
        }
        // Gatehouse ceiling/walkway & brow trim.
        for (int dx = 5; dx <= 13; dx++) {
            set(level, origin, dx, 4, 16, tiles);
            set(level, origin, dx, 4, 17, dx == 9 ? chiseled : polished);
        }
        set(level, origin, 7, 4, 18, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.TOP));
        set(level, origin, 11, 4, 18, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.TOP));
        set(level, origin, 8, 4, 18, slab(Blocks.DEEPSLATE_TILE_SLAB, SlabType.TOP));
        set(level, origin, 9, 4, 18, chiseled);
        set(level, origin, 10, 4, 18, slab(Blocks.DEEPSLATE_TILE_SLAB, SlabType.TOP));
        for (int dx = 6; dx <= 12; dx++) {
            set(level, origin, dx, 5, 17, dx % 2 == 0 ? Blocks.DEEPSLATE_BRICKS.defaultBlockState() : brickWall);
        }
        set(level, origin, 7, 5, 17, polished);
        set(level, origin, 11, 5, 17, polished);
        set(level, origin, 7, 6, 17, lantern(Blocks.LANTERN, false));
        set(level, origin, 11, 6, 17, lantern(Blocks.LANTERN, false));
        set(level, origin, 9, 3, 16, lantern(Blocks.SOUL_LANTERN, true));

        // Courtyard stairs on the West wall leading up to the curtain walkway, with full headroom cut through dy=4..5.
        for (int dz = 11; dz <= 13; dz++) {
            set(level, origin, 2, 4, dz, air);
        }
        for (int dz = 10; dz <= 13; dz++) {
            set(level, origin, 2, 5, dz, air);
        }
        set(level, origin, 2, 1, 13, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 2, 1, 12, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 2, 2, 12, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 2, 1, 11, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 2, 2, 11, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 2, 3, 11, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 2, 1, 10, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 2, 2, 10, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 2, 3, 10, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 2, 4, 10, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));

        // 6. East Courtyard Covered Armory (dx = 13..16, dz = 10..13).
        for (int dy = 1; dy <= 3; dy++) {
            set(level, origin, 13, dy, 10, logY);
            set(level, origin, 13, dy, 13, logY);
        }
        for (int dz = 10; dz <= 13; dz++) {
            set(level, origin, 13, 4, dz, slab(Blocks.DEEPSLATE_TILE_SLAB, SlabType.TOP));
            // Solid deepslate-tile ceiling over dx = 14..16 so the hanging lantern at (14,3,11) has full support.
            for (int dx = 14; dx <= 16; dx++) {
                set(level, origin, dx, 4, dz, tiles);
            }
        }
        // Armory workstations + chest (populated later).
        set(level, origin, 16, 1, 10, Blocks.SMITHING_TABLE.defaultBlockState());
        set(level, origin, 16, 1, 12, Blocks.FLETCHING_TABLE.defaultBlockState());
        set(level, origin, 16, 1, 13, Blocks.GRINDSTONE.defaultBlockState()
            .setValue(GrindstoneBlock.FACE, AttachFace.FLOOR)
            .setValue(GrindstoneBlock.FACING, Direction.WEST));
        set(level, origin, 14, 3, 11, lantern(Blocks.LANTERN, true));

        // 7. Central Keep shell (dx = 4..14, dz = 1..9, dy = 1..10).
        for (int dy = 1; dy <= 10; dy++) {
            for (int dx = 4; dx <= 14; dx++) {
                boolean corner = (dx == 4 || dx == 14);
                BlockState north = corner ? (dy == 1 ? chiseled : polished) : wallBrick(dx, dy, 1);
                BlockState south = corner ? (dy == 1 ? chiseled : polished) : wallBrick(dx, dy, 9);
                set(level, origin, dx, dy, 1, north);
                if (dx >= 8 && dx <= 10 && dy <= 3) {
                    if (dy <= 2 || dx == 9) {
                        set(level, origin, dx, dy, 9, air);
                    } else {
                        set(level, origin, dx, dy, 9, stair(Blocks.DEEPSLATE_TILE_STAIRS, dx == 8 ? Direction.WEST : Direction.EAST, Half.TOP));
                    }
                } else {
                    set(level, origin, dx, dy, 9, south);
                }
            }
            for (int dz = 2; dz <= 8; dz++) {
                set(level, origin, 4, dy, dz, wallBrick(4, dy, dz));
                set(level, origin, 14, dy, dz, wallBrick(14, dy, dz));
            }
        }
        // Chiseled trim framing the Keep doorway.
        set(level, origin, 7, 1, 9, chiseled);
        set(level, origin, 11, 1, 9, chiseled);
        set(level, origin, 9, 4, 9, chiseled);
        // Arrow-slit windows in War Room (dy = 6) and Upper Vault (dy = 10), clear of tower corners.
        set(level, origin, 4, 6, 5, bars);
        set(level, origin, 4, 6, 7, bars);
        set(level, origin, 14, 6, 5, bars);
        set(level, origin, 14, 6, 7, bars);
        set(level, origin, 6, 6, 9, bars);
        set(level, origin, 9, 6, 9, bars);
        set(level, origin, 12, 6, 9, bars);
        set(level, origin, 4, 10, 5, bars);
        set(level, origin, 14, 10, 5, bars);

        // 8. Ground Floor of Keep: Brig cell (NW) + Sub-Cellar Alchemy Store (NE) + Stair to War Room (E).
        for (int dy = 1; dy <= 3; dy++) {
            for (int dz = 2; dz <= 4; dz++) {
                set(level, origin, 8, dy, dz, bars);
            }
            set(level, origin, 5, dy, 5, bars);
            set(level, origin, 7, dy, 5, bars);
        }
        set(level, origin, 6, 3, 5, bars);
        set(level, origin, 6, 1, 5, Blocks.DARK_OAK_DOOR.defaultBlockState()
            .setValue(DoorBlock.FACING, Direction.SOUTH)
            .setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER)
            .setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
            .setValue(DoorBlock.OPEN, false));
        set(level, origin, 6, 2, 5, Blocks.DARK_OAK_DOOR.defaultBlockState()
            .setValue(DoorBlock.FACING, Direction.SOUTH)
            .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)
            .setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
            .setValue(DoorBlock.OPEN, false));
        set(level, origin, 5, 3, 2, chain);
        set(level, origin, 7, 3, 2, chain);
        set(level, origin, 6, 3, 3, lantern(Blocks.SOUL_LANTERN, true));

        // Sub-Cellar Alchemy alcove (barrel placed later at 13, 1, 2).
        set(level, origin, 12, 1, 2, Blocks.BREWING_STAND.defaultBlockState());
        set(level, origin, 11, 1, 2, Blocks.CAULDRON.defaultBlockState());
        set(level, origin, 12, 3, 3, lantern(Blocks.SOUL_LANTERN, true));

        // Entry runner carpet.
        for (int dz = 2; dz <= 8; dz++) {
            set(level, origin, 9, 1, dz, dz % 2 == 0 ? redCarpet : blackCarpet);
        }

        // 9. Keep Second Floor (War Room) floor at dy = 4, ceiling at dy = 8.
        for (int dz = 2; dz <= 8; dz++) {
            for (int dx = 5; dx <= 13; dx++) {
                BlockState floor = (dz == 5 && dx != 9) ? logX : planks;
                set(level, origin, dx, 4, dz, floor);
            }
        }
        set(level, origin, 9, 4, 5, chiseled);

        // Interior staircase Ground -> War Room along East wall (dx = 13, dz = 8 -> 5).
        for (int dz = 6; dz <= 8; dz++) {
            set(level, origin, 13, 4, dz, air);
        }
        set(level, origin, 13, 1, 8, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 13, 1, 7, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 13, 2, 7, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 13, 1, 6, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 13, 2, 6, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 13, 3, 6, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 13, 1, 5, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 13, 2, 5, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 13, 3, 5, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 13, 4, 5, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));

        // War Room corner timber columns (SW corner left open for upper stair) & stairwell railing.
        for (int dy = 5; dy <= 7; dy++) {
            set(level, origin, 5, dy, 2, logY);
            set(level, origin, 13, dy, 2, logY);
        }
        for (int dz = 6; dz <= 8; dz++) {
            set(level, origin, 12, 5, dz, fence);
        }
        // War Room tactical table, cartography table, lectern, chandelier.
        set(level, origin, 8, 5, 5, slab(Blocks.DARK_OAK_SLAB, SlabType.TOP));
        set(level, origin, 9, 5, 5, slab(Blocks.DARK_OAK_SLAB, SlabType.TOP));
        set(level, origin, 10, 5, 5, slab(Blocks.DARK_OAK_SLAB, SlabType.TOP));
        set(level, origin, 8, 6, 5, grayCarpet);
        set(level, origin, 9, 6, 5, lantern(Blocks.SOUL_LANTERN, true));
        set(level, origin, 10, 6, 5, redCarpet);
        set(level, origin, 7, 5, 5, Blocks.CARTOGRAPHY_TABLE.defaultBlockState());
        set(level, origin, 9, 5, 3, Blocks.LECTERN.defaultBlockState().setValue(LecternBlock.FACING, Direction.SOUTH));
        set(level, origin, 9, 7, 5, chain);

        // 10. Upper Commander's Vault floor at dy = 8, walls dy = 9..10, pitched roof dy = 11..13.
        for (int dz = 2; dz <= 8; dz++) {
            for (int dx = 5; dx <= 13; dx++) {
                boolean perimeter = (dx == 5 || dx == 13 || dz == 2 || dz == 8);
                set(level, origin, dx, 8, dz, perimeter ? tiles : planks);
            }
        }
        for (int dz = 2; dz <= 4; dz++) {
            for (int dx = 8; dx <= 10; dx++) {
                set(level, origin, dx, 8, dz, polished);
            }
        }
        // Interior staircase War Room -> Upper Vault along West wall (dx = 5, dz = 8 -> 5).
        for (int dz = 6; dz <= 8; dz++) {
            set(level, origin, 5, 8, dz, air);
        }
        for (int dy = 6; dy <= 7; dy++) {
            set(level, origin, 5, dy, 8, air);
        }
        set(level, origin, 5, 5, 8, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 5, 5, 7, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 5, 6, 7, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 5, 5, 6, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 5, 6, 6, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 5, 7, 6, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        set(level, origin, 5, 5, 5, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 5, 6, 5, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 5, 7, 5, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
        set(level, origin, 5, 8, 5, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        for (int dz = 6; dz <= 8; dz++) {
            set(level, origin, 6, 9, dz, fence);
        }

        // Commander's Vault dais & chiseled niche framing Vault Chest (at 9, 9, 2).
        // Leave (9, 9, 4) bare polished deepslate so the Evoker never spawns inside carpet collision.
        set(level, origin, 8, 9, 2, chiseled);
        set(level, origin, 8, 10, 2, chiseled);
        set(level, origin, 10, 9, 2, chiseled);
        set(level, origin, 10, 10, 2, chiseled);
        set(level, origin, 9, 9, 3, redCarpet);
        set(level, origin, 8, 9, 3, blackCarpet);
        set(level, origin, 10, 9, 3, blackCarpet);

        // Pitched Keep Roof (dy = 11..13, solid corner piers under the 4 roof corner soul lanterns).
        for (int dx = 4; dx <= 14; dx++) {
            boolean cornerPier = (dx == 4 || dx == 14);
            set(level, origin, dx, 11, 1, cornerPier ? polished : stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.SOUTH, Half.BOTTOM));
            set(level, origin, dx, 11, 2, wallBrick(dx, 11, 2));
            set(level, origin, dx, 12, 2, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.SOUTH, Half.BOTTOM));
            set(level, origin, dx, 12, 3, tiles);
            set(level, origin, dx, 13, 4, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.SOUTH, Half.BOTTOM));
            set(level, origin, dx, 13, 5, tiles);
            set(level, origin, dx, 13, 6, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
            set(level, origin, dx, 12, 7, tiles);
            set(level, origin, dx, 11, 8, wallBrick(dx, 11, 8));
            set(level, origin, dx, 12, 8, stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
            set(level, origin, dx, 11, 9, cornerPier ? polished : stair(Blocks.DEEPSLATE_TILE_STAIRS, Direction.NORTH, Half.BOTTOM));
        }
        // Seal gable ends (dx = 4, 14) with deepslate bricks and chiseled accents.
        for (int gx : new int[]{4, 14}) {
            for (int dz = 3; dz <= 7; dz++) {
                set(level, origin, gx, 11, dz, dz == 5 ? chiseled : Blocks.DEEPSLATE_BRICKS.defaultBlockState());
            }
            for (int dz = 4; dz <= 6; dz++) {
                set(level, origin, gx, 12, dz, Blocks.DEEPSLATE_BRICKS.defaultBlockState());
            }
        }
        // Vault hanging chandelier and roof corner soul lanterns on solid polished piers.
        set(level, origin, 9, 12, 5, chain);
        set(level, origin, 9, 11, 5, lantern(Blocks.SOUL_LANTERN, true));
        set(level, origin, 4, 12, 1, lantern(Blocks.SOUL_LANTERN, false));
        set(level, origin, 14, 12, 1, lantern(Blocks.SOUL_LANTERN, false));
        set(level, origin, 4, 12, 9, lantern(Blocks.SOUL_LANTERN, false));
        set(level, origin, 14, 12, 9, lantern(Blocks.SOUL_LANTERN, false));

        // 11. Nine ominous banners framing the gatehouse, keep entrance, war room, vault, and courtyard.
        placeOminousWallBanner(level, origin, 7, 3, 18, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 11, 3, 18, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 7, 3, 10, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 11, 3, 10, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 7, 6, 2, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 11, 6, 2, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 7, 10, 2, Direction.SOUTH, ominousBanner);
        placeOminousWallBanner(level, origin, 11, 10, 2, Direction.SOUTH, ominousBanner);
        placeOminousFloorBanner(level, origin, 5, 1, 14, 0, ominousBanner);

        // 12. Place the 3 loot container blocks (contents populated in populateContainers).
        set(level, origin, ARMORY_CHEST.getX(), ARMORY_CHEST.getY(), ARMORY_CHEST.getZ(),
            Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.WEST).setValue(ChestBlock.TYPE, ChestType.SINGLE));
        set(level, origin, VAULT_CHEST.getX(), VAULT_CHEST.getY(), VAULT_CHEST.getZ(),
            Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.SINGLE));
        set(level, origin, SUBCELLAR_BARREL.getX(), SUBCELLAR_BARREL.getY(), SUBCELLAR_BARREL.getZ(),
            Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.FACING, Direction.SOUTH));
    }

    private static void buildCurtainWalls(ServerLevel level, BlockPos origin, BlockState polished, BlockState tiles, BlockState brickWall) {
        // West and East curtain walls (dx = 1, 17, dz = 5..13).
        for (int dz = 5; dz <= 13; dz++) {
            for (int dy = 1; dy <= 4; dy++) {
                set(level, origin, 1, dy, dz, dy == 4 ? polished : wallBrick(1, dy, dz));
                set(level, origin, 17, dy, dz, dy == 4 ? polished : wallBrick(17, dy, dz));
            }
            set(level, origin, 2, 4, dz, tiles);
            set(level, origin, 16, 4, dz, tiles);
            set(level, origin, 1, 5, dz, dz % 2 == 0 ? Blocks.DEEPSLATE_BRICKS.defaultBlockState() : brickWall);
            set(level, origin, 17, 5, dz, dz % 2 == 0 ? Blocks.DEEPSLATE_BRICKS.defaultBlockState() : brickWall);
        }
        for (int dx : new int[]{5, 13}) {
            for (int dy = 1; dy <= 4; dy++) {
                set(level, origin, dx, dy, 17, dy == 4 ? polished : wallBrick(dx, dy, 17));
            }
            set(level, origin, dx, 5, 17, brickWall);
        }
    }

    private static void buildWatchtower(ServerLevel level, BlockPos origin, int baseX, int baseZ,
                                        Direction inwardZ, Direction inwardX) {
        BlockState polished = Blocks.POLISHED_DEEPSLATE.defaultBlockState();
        BlockState chiseled = Blocks.CHISELED_DEEPSLATE.defaultBlockState();
        BlockState tiles = Blocks.DEEPSLATE_TILES.defaultBlockState();
        BlockState brickWall = Blocks.DEEPSLATE_BRICK_WALL.defaultBlockState();
        BlockState planks = Blocks.DARK_OAK_PLANKS.defaultBlockState();
        BlockState bars = Blocks.IRON_BARS.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();

        for (int dy = 1; dy <= 9; dy++) {
            for (int lz = 0; lz < 5; lz++) {
                for (int lx = 0; lx < 5; lx++) {
                    int dx = baseX + lx;
                    int dz = baseZ + lz;
                    boolean edge = lx == 0 || lx == 4 || lz == 0 || lz == 4;
                    boolean corner = (lx == 0 || lx == 4) && (lz == 0 || lz == 4);
                    if (edge) {
                        BlockState state;
                        if (corner) {
                            state = dy == 1 ? chiseled : polished;
                        } else if (dy == 5 || dy == 9) {
                            state = polished;
                        } else if ((dy == 3 || dy == 7) && (lx == 2 || lz == 2)) {
                            state = bars;
                        } else {
                            state = wallBrick(dx, dy, dz);
                        }
                        set(level, origin, dx, dy, dz, state);
                    } else if (dy == 4) {
                        set(level, origin, dx, dy, dz, planks);
                    } else if (dy == 9) {
                        set(level, origin, dx, dy, dz, tiles);
                    } else {
                        set(level, origin, dx, dy, dz, air);
                    }
                }
            }
        }

        // Battlement parapet & corner finials (dy = 10..11).
        for (int lz = 0; lz < 5; lz++) {
            for (int lx = 0; lx < 5; lx++) {
                int dx = baseX + lx;
                int dz = baseZ + lz;
                boolean edge = lx == 0 || lx == 4 || lz == 0 || lz == 4;
                boolean corner = (lx == 0 || lx == 4) && (lz == 0 || lz == 4);
                if (corner) {
                    set(level, origin, dx, 10, dz, polished);
                    set(level, origin, dx, 11, dz, brickWall);
                } else if (edge) {
                    boolean merlon = (lx + lz) % 2 == 0;
                    set(level, origin, dx, 10, dz, merlon ? Blocks.DEEPSLATE_BRICKS.defaultBlockState() : brickWall);
                } else {
                    set(level, origin, dx, 10, dz, air);
                }
            }
        }
        int lanternX = baseX + (inwardX == Direction.EAST ? 0 : 4);
        int lanternZ = baseZ + (inwardZ == Direction.SOUTH ? 0 : 4);
        set(level, origin, lanternX, 12, lanternZ, lantern(Blocks.LANTERN, false));

        int doorAlongZ = baseZ + (inwardZ == Direction.SOUTH ? 4 : 0);
        set(level, origin, baseX + 2, 5, doorAlongZ, air);
        set(level, origin, baseX + 2, 6, doorAlongZ, air);

        int doorAlongX = baseX + (inwardX == Direction.EAST ? 4 : 0);
        set(level, origin, doorAlongX, 5, baseZ + 2, air);
        set(level, origin, doorAlongX, 6, baseZ + 2, air);

        // Interior ladder from walkway level (dy = 5) up through hatch to roof deck (dy = 9),
        // mounted against solid corner masonry (off the lx=2 / lz=2 arrow-slit axes).
        int ladderX = baseX + (inwardX == Direction.EAST ? 1 : 3);
        int ladderZ = baseZ + (inwardZ == Direction.SOUTH ? 1 : 3);
        for (int dy = 5; dy <= 9; dy++) {
            set(level, origin, ladderX, dy, ladderZ,
                Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, inwardX));
        }
    }

    private static void populateContainers(ServerLevel level, BlockPos origin, ResolvedEnchantments enchants) {
        // 1. Armory Chest
        BlockPos armoryPos = origin.offset(ARMORY_CHEST);
        if (!(level.getBlockEntity(armoryPos) instanceof ChestBlockEntity armory)) {
            throw new IllegalStateException("Missing Armory ChestBlockEntity at " + armoryPos);
        }
        applyName(armory, "Armory Chest");
        ItemStack crossbow = new ItemStack(Items.CROSSBOW);
        crossbow.enchant(enchants.quickCharge(), 2);
        crossbow.enchant(enchants.piercing(), 2);
        crossbow.enchant(enchants.unbreaking(), 2);

        armory.setItem(0, crossbow);
        armory.setItem(1, new ItemStack(Items.ARROW, 48));
        armory.setItem(2, new ItemStack(Items.IRON_HELMET));
        armory.setItem(3, new ItemStack(Items.IRON_CHESTPLATE));
        armory.setItem(4, new ItemStack(Items.IRON_LEGGINGS));
        armory.setItem(5, new ItemStack(Items.IRON_BOOTS));
        armory.setItem(6, new ItemStack(Items.IRON_SWORD));
        armory.setItem(7, new ItemStack(Items.IRON_AXE));
        armory.setItem(8, new ItemStack(Items.EMERALD, 12));
        armory.setChanged();

        // 2. Upper Commander's Vault Chest
        BlockPos vaultPos = origin.offset(VAULT_CHEST);
        if (!(level.getBlockEntity(vaultPos) instanceof ChestBlockEntity vault)) {
            throw new IllegalStateException("Missing Commander's Vault ChestBlockEntity at " + vaultPos);
        }
        applyName(vault, "Commander's Vault");
        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.enchant(enchants.sharpness(), 3);
        sword.enchant(enchants.unbreaking(), 3);

        ItemStack chestplate = new ItemStack(Items.DIAMOND_CHESTPLATE);
        chestplate.enchant(enchants.protection(), 3);
        chestplate.enchant(enchants.unbreaking(), 3);

        ItemStack pickaxe = new ItemStack(Items.DIAMOND_PICKAXE);
        pickaxe.enchant(enchants.efficiency(), 3);
        pickaxe.enchant(enchants.unbreaking(), 2);

        ItemStack helmet = new ItemStack(Items.IRON_HELMET);
        helmet.enchant(enchants.protection(), 2);

        ItemStack book = EnchantmentHelper.createBook(new EnchantmentInstance(enchants.mending(), 1));

        vault.setItem(0, sword);
        vault.setItem(1, chestplate);
        vault.setItem(2, pickaxe);
        vault.setItem(3, helmet);
        vault.setItem(4, new ItemStack(Items.GOLDEN_APPLE, 4));
        vault.setItem(5, new ItemStack(Items.EXPERIENCE_BOTTLE, 16));
        vault.setItem(6, new ItemStack(Items.EMERALD, 24));
        vault.setItem(7, book);
        vault.setChanged();

        // 3. Sub-Cellar Barrel
        BlockPos barrelPos = origin.offset(SUBCELLAR_BARREL);
        if (!(level.getBlockEntity(barrelPos) instanceof BarrelBlockEntity barrel)) {
            throw new IllegalStateException("Missing Sub-Cellar BarrelBlockEntity at " + barrelPos);
        }
        applyName(barrel, "Sub-Cellar Barrel");
        barrel.setItem(0, new ItemStack(Items.SOUL_SAND, 16));
        barrel.setItem(1, new ItemStack(Items.NETHER_WART, 12));
        barrel.setItem(2, new ItemStack(Items.BLAZE_POWDER, 8));
        barrel.setItem(3, new ItemStack(Items.GLOWSTONE_DUST, 12));
        barrel.setItem(4, new ItemStack(Items.REDSTONE, 12));
        barrel.setItem(5, new ItemStack(Items.GLASS_BOTTLE, 12));
        barrel.setItem(6, new ItemStack(Items.SPIDER_EYE, 6));
        barrel.setItem(7, new ItemStack(Items.FERMENTED_SPIDER_EYE, 4));
        barrel.setItem(8, new ItemStack(Items.GHAST_TEAR, 2));
        barrel.setItem(9, new ItemStack(Items.AMETHYST_SHARD, 10));
        barrel.setItem(10, new ItemStack(Items.ECHO_SHARD, 1));
        barrel.setChanged();
    }

    private static void applyName(BlockEntity be, String name) {
        ItemStack carrier = new ItemStack(Items.CHEST);
        carrier.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        be.applyComponentsFromItemStack(carrier);
    }

    private static void spawnGarrison(ServerLevel level, BlockPos origin, List<Mob> spawned) {
        requireSpawn(level, EntityTypes.PILLAGER, origin.offset(SW_PILLAGER), 180f, spawned);
        requireSpawn(level, EntityTypes.PILLAGER, origin.offset(SE_PILLAGER), 180f, spawned);
        requireSpawn(level, EntityTypes.VINDICATOR, origin.offset(WEST_VINDICATOR), 180f, spawned);
        requireSpawn(level, EntityTypes.VINDICATOR, origin.offset(EAST_VINDICATOR), 180f, spawned);
        requireSpawn(level, EntityTypes.EVOKER, origin.offset(KEEP_EVOKER), 180f, spawned);
    }

    private static <T extends AbstractIllager> void requireSpawn(ServerLevel level, EntityType<T> type, BlockPos pos, float yaw, List<Mob> spawned) {
        T mob = type.create(level, EntitySpawnReason.STRUCTURE);
        if (mob == null) {
            throw new IllegalStateException("Failed to instantiate garrison mob " + type);
        }
        // Track immediately so rollback discards the mob even if a later step throws.
        spawned.add(mob);
        mob.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, yaw, 0f);
        mob.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), EntitySpawnReason.STRUCTURE, null);
        mob.setPersistenceRequired();
        mob.setCanJoinRaid(false);
        mob.setYHeadRot(yaw);
        if (!level.addFreshEntity(mob)) {
            throw new IllegalStateException("Failed to spawn garrison mob " + type + " at " + pos);
        }
    }

    private static void verifyPlacement(ServerLevel level, BlockPos origin, int expectedSpawn, int actualSpawn) {
        if (actualSpawn != expectedSpawn) {
            throw new IllegalStateException("Expected " + expectedSpawn + " garrison Illagers, spawned " + actualSpawn);
        }
        BlockPos armoryPos = origin.offset(ARMORY_CHEST);
        BlockPos vaultPos = origin.offset(VAULT_CHEST);
        BlockPos barrelPos = origin.offset(SUBCELLAR_BARREL);
        if (!(level.getBlockEntity(armoryPos) instanceof ChestBlockEntity armory) || countNonEmpty(armory) != ARMORY_SLOTS) {
            throw new IllegalStateException("Armory chest verification failed at " + armoryPos);
        }
        if (!(level.getBlockEntity(vaultPos) instanceof ChestBlockEntity vault) || countNonEmpty(vault) != VAULT_SLOTS) {
            throw new IllegalStateException("Commander's Vault verification failed at " + vaultPos);
        }
        if (!(level.getBlockEntity(barrelPos) instanceof BarrelBlockEntity barrel) || countNonEmpty(barrel) != BARREL_SLOTS) {
            throw new IllegalStateException("Sub-Cellar Barrel verification failed at " + barrelPos);
        }

        int banners = 0;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState state = level.getBlockState(cursor);
                    if (state.getBlock() instanceof LanternBlock && !state.canSurvive(level, cursor)) {
                        throw new IllegalStateException("Unsupported lantern at " + cursor);
                    }
                    if (state.getBlock() instanceof AbstractBannerBlock && !state.canSurvive(level, cursor)) {
                        throw new IllegalStateException("Unsupported banner at " + cursor);
                    }
                    if (level.getBlockEntity(cursor) instanceof BannerBlockEntity banner
                        && !banner.getPatterns().layers().isEmpty()) {
                        banners++;
                    }
                }
            }
        }
        if (banners != EXPECTED_BANNERS) {
            throw new IllegalStateException("Expected " + EXPECTED_BANNERS + " ominous banners, found " + banners);
        }
    }

    private static int countNonEmpty(net.minecraft.world.Container container) {
        int count = 0;
        for (int i = 0; i < container.getContainerSize(); i++) {
            if (!container.getItem(i).isEmpty()) count++;
        }
        return count;
    }
}
