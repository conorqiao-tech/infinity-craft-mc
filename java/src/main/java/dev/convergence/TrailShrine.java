package dev.convergence;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.convergence.mixin.AgentConsoleSourceAccess;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission.HasCommandLevel;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;

/**
 * Compact 3x4x3 ordinary-vanilla waypoint shrine generator and mode-isolated discovery reward system.
 * Uses only vanilla blocks (zero block entities, zero display entities, zero custom heads).
 */
final class TrailShrine {
    static final String STATE_KEY = "trail_shrine_v1";
    static final int FORMAT_VERSION = 1;
    static final int WIDTH = 3;
    static final int HEIGHT = 4;
    static final int DEPTH = 3;
    static final int CENTER = 1;
    static final int FORWARD_GAP = 3;
    static final int CLAIM_RADIUS = 5;
    static final int CLAIM_VERTICAL_RADIUS = 3;
    static final int MAX_WORLD_SHRINES = 512;
    static final int MAX_CLAIMED_PER_MODE = 64;
    static final long CLAIM_COOLDOWN_TICKS = 40L;
    static final long REFUSAL_RATE_LIMIT_TICKS = 20L;
    static final int REWARD_BREAD = 2;
    static final int REWARD_EMERALD = 1;
    static final int REWARD_XP = 25;

    private static final int FOOTPRINT_VOLUME = WIDTH * HEIGHT * DEPTH;
    private static final int MAIN_INVENTORY_SIZE = 36;
    private static final int MAX_LABEL_CODE_POINTS = 32;
    private static final int MAX_OVERLAY_CODE_POINTS = 120;
    private static final int MAX_CHAT_CODE_POINTS = 240;
    private static final int MAX_RATE_LIMIT_ENTRIES = 1024;
    private static final String DEFAULT_LABEL = "Wayfarer Shrine";
    private static final String REGISTRY_ID = "convergence:trail_shrines";
    private static final String HARDCORE_DIMENSION_ID = "convergence:hardcore";
    private static final String CREATIVE_DIMENSION_ID = "convergence:creative";
    private static final Pattern SHRINE_ID_PATTERN = Pattern.compile("^shrine-[1-9][0-9]*$");

    private static final int WRITE_FLAGS =
        Block.UPDATE_CLIENTS
            | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    private static final Set<Block> GROUND_COVER = Set.of(
        Blocks.SHORT_GRASS,
        Blocks.TALL_GRASS,
        Blocks.FERN,
        Blocks.LARGE_FERN,
        Blocks.DEAD_BUSH,
        Blocks.BUSH,
        Blocks.SHORT_DRY_GRASS,
        Blocks.TALL_DRY_GRASS,
        Blocks.SNOW,
        Blocks.MOSS_CARPET,
        Blocks.VINE
    );

    private static final Set<Block> NATURAL_TERRAIN = Set.of(
        Blocks.AIR,
        Blocks.CAVE_AIR,
        Blocks.VOID_AIR,
        Blocks.GRASS_BLOCK,
        Blocks.DIRT,
        Blocks.COARSE_DIRT,
        Blocks.ROOTED_DIRT,
        Blocks.PODZOL,
        Blocks.MYCELIUM,
        Blocks.MUD,
        Blocks.SAND,
        Blocks.RED_SAND,
        Blocks.GRAVEL,
        Blocks.CLAY,
        Blocks.SANDSTONE,
        Blocks.RED_SANDSTONE,
        Blocks.STONE,
        Blocks.GRANITE,
        Blocks.DIORITE,
        Blocks.ANDESITE,
        Blocks.TUFF,
        Blocks.CALCITE,
        Blocks.DEEPSLATE,
        Blocks.MOSS_BLOCK,
        Blocks.BROWN_MUSHROOM,
        Blocks.RED_MUSHROOM
    );

    private static final Set<String> ALLOWED_MODE_KEYS = Set.of("SURVIVAL", "HARDCORE", "CREATIVE");

    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new HashMap<>();

    record ShrineRecord(String id, String mode, String dimension, BlockPos origin, String label) {}

    static final class ShrineRegistry extends SavedData {
        static final SavedDataType<ShrineRegistry> TYPE = new SavedDataType<>(
            Identifier.parse(REGISTRY_ID),
            ShrineRegistry::new,
            CompoundTag.CODEC.xmap(ShrineRegistry::new, s -> s.data),
            null
        );

        final CompoundTag data;

        ShrineRegistry() {
            this(new CompoundTag());
        }

        ShrineRegistry(CompoundTag data) {
            this.data = data == null ? new CompoundTag() : data;
        }

        boolean isWritable() {
            if (data.isEmpty()) {
                return true;
            }
            if (!(data.get("format") instanceof IntTag fmt) || fmt.value() != FORMAT_VERSION) {
                return false;
            }
            if (!(data.get("next_id") instanceof LongTag nextTag) || nextTag.value() < 1L) {
                return false;
            }
            if (!(data.get("shrines") instanceof ListTag list) || list.size() > MAX_WORLD_SHRINES) {
                return false;
            }
            long nextId = nextTag.value();
            Set<String> seenIds = new HashSet<>();
            for (Tag raw : list) {
                if (!(raw instanceof CompoundTag entry)) {
                    return false;
                }
                ShrineRecord rec = parseEntry(entry);
                if (rec == null || !seenIds.add(rec.id())) {
                    return false;
                }
                long seq = parseSequence(rec.id());
                if (seq < 1L || seq >= nextId) {
                    return false;
                }
            }
            return true;
        }

        List<ShrineRecord> records() {
            if (data.isEmpty() || !isWritable()) {
                return List.of();
            }
            ListTag list = data.getListOrEmpty("shrines");
            List<ShrineRecord> out = new ArrayList<>(list.size());
            for (Tag raw : list) {
                if (raw instanceof CompoundTag entry) {
                    ShrineRecord rec = parseEntry(entry);
                    if (rec != null) {
                        out.add(rec);
                    }
                }
            }
            return Collections.unmodifiableList(out);
        }

        Optional<ShrineRecord> add(String mode, String dimension, BlockPos origin, String label) {
            if (!isWritable()) {
                return Optional.empty();
            }
            long nextId = data.isEmpty() ? 1L : data.getLongOr("next_id", -1L);
            if (nextId < 1L || nextId == Long.MAX_VALUE) {
                return Optional.empty();
            }
            ListTag existing = data.isEmpty() ? new ListTag() : data.getListOrEmpty("shrines").copy();
            if (existing.size() >= MAX_WORLD_SHRINES) {
                return Optional.empty();
            }
            String id = "shrine-" + nextId;
            String cleanLabel = sanitizeLabel(label);

            CompoundTag entry = new CompoundTag();
            entry.putString("id", id);
            entry.putString("mode", mode);
            entry.putString("dimension", dimension);
            entry.putInt("x", origin.getX());
            entry.putInt("y", origin.getY());
            entry.putInt("z", origin.getZ());
            entry.putString("label", cleanLabel);
            existing.add(entry);

            data.putInt("format", FORMAT_VERSION);
            data.putLong("next_id", nextId + 1L);
            data.put("shrines", existing);
            setDirty();
            return Optional.of(new ShrineRecord(id, mode, dimension, origin.immutable(), cleanLabel));
        }

        boolean removeById(String shrineId) {
            if (data.isEmpty() || !isWritable() || !isValidShrineId(shrineId)) {
                return false;
            }
            ListTag list = data.getListOrEmpty("shrines");
            ListTag updated = new ListTag();
            boolean removed = false;
            for (Tag raw : list) {
                if (raw instanceof CompoundTag entry && shrineId.equals(entry.getStringOr("id", ""))) {
                    removed = true;
                    continue;
                }
                updated.add(raw.copy());
            }
            if (!removed) {
                return false;
            }
            data.put("shrines", updated);
            setDirty();
            return true;
        }

        private static ShrineRecord parseEntry(CompoundTag entry) {
            if (!(entry.get("id") instanceof StringTag idTag)) {
                return null;
            }
            String id = idTag.value();
            if (!isValidShrineId(id)) {
                return null;
            }
            if (!(entry.get("mode") instanceof StringTag modeTag)) {
                return null;
            }
            String mode = modeTag.value();
            if (!ALLOWED_MODE_KEYS.contains(mode)) {
                return null;
            }
            if (!(entry.get("dimension") instanceof StringTag dimTag)) {
                return null;
            }
            String dim = dimTag.value();
            if (!expectedDimensionId(mode).equals(dim)) {
                return null;
            }
            if (!(entry.get("x") instanceof IntTag xTag)
                || !(entry.get("y") instanceof IntTag yTag)
                || !(entry.get("z") instanceof IntTag zTag)) {
                return null;
            }
            if (!(entry.get("label") instanceof StringTag labelTag)) {
                return null;
            }
            BlockPos origin = new BlockPos(xTag.value(), yTag.value(), zTag.value());
            return new ShrineRecord(id, mode, dim, origin, sanitizeLabel(labelTag.value()));
        }
    }

    private TrailShrine() {}

    static void register() {
        UseBlockCallback.EVENT.register(TrailShrine::onUseBlock);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            ServerPlayer active = server.getPlayerList().getPlayer(player.getUUID());
            if (active != null && active != player) {
                return;
            }
            LAST_REFUSAL_TICK.remove(player.getUUID());
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_REFUSAL_TICK.clear());

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
            dispatcher.register(Commands.literal("shrine")
                .executes(TrailShrine::cmdStatus)
                .then(Commands.literal("status").executes(TrailShrine::cmdStatus))
                .then(Commands.literal("on").executes(ctx -> cmdToggle(ctx, true)))
                .then(Commands.literal("off").executes(ctx -> cmdToggle(ctx, false)))
                .then(Commands.literal("claim").executes(TrailShrine::cmdClaim))
                .then(Commands.literal("discover").executes(TrailShrine::cmdClaim))
                .then(Commands.literal("list").executes(TrailShrine::cmdList))
                .then(Commands.literal("blueprint").executes(TrailShrine::cmdBlueprint))
                .then(Commands.literal("help").executes(TrailShrine::cmdHelp))
                .then(Commands.literal("place")
                    .requires(TrailShrine::hasCommandPermission)
                    .executes(ctx -> cmdPlace(ctx, null))
                    .then(Commands.argument("label", StringArgumentType.greedyString())
                        .executes(ctx -> cmdPlace(ctx, StringArgumentType.getString(ctx, "label")))))
                .then(Commands.literal("remove")
                    .requires(TrailShrine::hasCommandPermission)
                    .then(Commands.argument("id", StringArgumentType.word())
                        .executes(ctx -> cmdRemove(ctx, StringArgumentType.getString(ctx, "id")))))));
    }

    // -------------------------------------------------------------------------
    // Text sanitization & rate-limited notifications
    // -------------------------------------------------------------------------

    static String sanitize(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length());
        int i = 0;
        int len = input.length();
        while (i < len) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < len) {
                    i += Character.charCount(input.codePointAt(i));
                }
                continue;
            }
            if (Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || (cp >= 0xE000 && cp <= 0xF8FF)) {
                continue;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    static String capOverlay(String input) {
        return truncateCodePoints(sanitize(input), MAX_OVERLAY_CODE_POINTS);
    }

    private static String capChat(String input) {
        return truncateCodePoints(sanitize(input), MAX_CHAT_CODE_POINTS);
    }

    private static String sanitizeLabel(String rawLabel) {
        String clean = sanitize(rawLabel).replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) {
            return DEFAULT_LABEL;
        }
        return truncateCodePoints(clean, MAX_LABEL_CODE_POINTS);
    }

    private static String truncateCodePoints(String clean, int maxCodePoints) {
        if (clean.codePointCount(0, clean.length()) <= maxCodePoints) {
            return clean;
        }
        int end = clean.offsetByCodePoints(0, maxCodePoints);
        return clean.substring(0, end);
    }

    static void resetRateLimitForTest(UUID uuid) {
        if (uuid == null) {
            LAST_REFUSAL_TICK.clear();
        } else {
            LAST_REFUSAL_TICK.remove(uuid);
        }
    }

    private static boolean shouldEmitRefusal(ServerPlayer player, MinecraftServer server) {
        if (player == null || server == null || player.isSpectator()) {
            return false;
        }
        long now = server.overworld().getGameTime();
        Long last = LAST_REFUSAL_TICK.get(player.getUUID());
        if (last != null && now >= last && (now - last) < REFUSAL_RATE_LIMIT_TICKS) {
            return false;
        }
        if (LAST_REFUSAL_TICK.size() >= MAX_RATE_LIMIT_ENTRIES) {
            LAST_REFUSAL_TICK.entrySet().removeIf(e -> now < e.getValue() || (now - e.getValue()) >= REFUSAL_RATE_LIMIT_TICKS);
            if (LAST_REFUSAL_TICK.size() >= MAX_RATE_LIMIT_ENTRIES) {
                LAST_REFUSAL_TICK.clear();
            }
        }
        LAST_REFUSAL_TICK.put(player.getUUID(), now);
        return true;
    }

    private static void sendChat(ServerPlayer player, String message) {
        if (player == null || player.isSpectator()) {
            return;
        }
        player.sendSystemMessage(Component.literal(capChat(message)));
    }

    private static void sendFeedback(ServerPlayer player, boolean overlay, String message) {
        if (player == null || player.isSpectator()) {
            return;
        }
        if (overlay) {
            player.sendOverlayMessage(Component.literal(capOverlay(message)));
        } else {
            player.sendSystemMessage(Component.literal(capChat(message)));
        }
    }

    private static void sendRefusal(ServerPlayer player, MinecraftServer server, boolean overlay, String message) {
        if (shouldEmitRefusal(player, server)) {
            sendFeedback(player, overlay, message);
        }
    }

    // -------------------------------------------------------------------------
    // Guards & permissions
    // -------------------------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null
            && !player.isRemoved()
            && !player.hasDisconnected()
            && player.connection != null
            && player.level() != null
            && player.level().getServer() != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static GameModes.Mode safeMode(ServerPlayer player) {
        if (player == null) {
            return null;
        }
        try {
            return GameModes.current(player);
        } catch (IllegalStateException ex) {
            return null;
        }
    }

    static boolean hasCommandPermission(CommandSourceStack source) {
        if (source == null
            || !source.permissions().hasPermission(new HasCommandLevel(PermissionLevel.GAMEMASTERS))) {
            return false;
        }
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            return false;
        }
        if (((AgentConsoleSourceAccess) source).infinity$getOutput() != player.commandSource()) {
            return false;
        }
        return player.permissions().hasPermission(new HasCommandLevel(PermissionLevel.GAMEMASTERS));
    }

    private static boolean isDirectPlayerSource(CommandSourceStack source, ServerPlayer player) {
        return source != null
            && player != null
            && source.getEntity() == player
            && ((AgentConsoleSourceAccess) source).infinity$getOutput() == player.commandSource();
    }

    private static boolean isAllowedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    private static String dimensionId(Level level) {
        return level.dimension().identifier().toString();
    }

    private static String expectedDimensionId(String mode) {
        return switch (mode) {
            case "SURVIVAL" -> "minecraft:overworld";
            case "HARDCORE" -> HARDCORE_DIMENSION_ID;
            case "CREATIVE" -> CREATIVE_DIMENSION_ID;
            default -> "";
        };
    }

    private static boolean isAllowedDimension(ServerLevel level, GameModes.Mode mode) {
        if (level == null || mode == null) {
            return false;
        }
        return switch (mode) {
            case SURVIVAL -> level.dimension().equals(Level.OVERWORLD);
            case HARDCORE -> HARDCORE_DIMENSION_ID.equals(dimensionId(level));
            case CREATIVE -> CREATIVE_DIMENSION_ID.equals(dimensionId(level));
            default -> false;
        };
    }

    private static boolean isValidClaimGameType(ServerPlayer player, GameModes.Mode mode) {
        GameType type = player.gameMode();
        if (type == GameType.ADVENTURE || type == GameType.SPECTATOR) {
            return false;
        }
        return switch (mode) {
            case SURVIVAL, HARDCORE -> type == GameType.SURVIVAL;
            case CREATIVE -> type == GameType.CREATIVE;
            default -> false;
        };
    }

    private static boolean isValidPlaceGameType(ServerPlayer player, GameModes.Mode mode) {
        GameType type = player.gameMode();
        if (type == GameType.ADVENTURE || type == GameType.SPECTATOR) {
            return false;
        }
        return switch (mode) {
            case SURVIVAL, HARDCORE -> type == GameType.SURVIVAL || type == GameType.CREATIVE;
            case CREATIVE -> type == GameType.CREATIVE;
            default -> false;
        };
    }

    private static boolean isValidShrineId(String id) {
        return id != null && SHRINE_ID_PATTERN.matcher(id).matches();
    }

    private static long parseSequence(String id) {
        if (!isValidShrineId(id)) {
            return -1L;
        }
        try {
            return Long.parseLong(id.substring("shrine-".length()));
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    // -------------------------------------------------------------------------
    // World registry (SavedData)
    // -------------------------------------------------------------------------

    private static ShrineRegistry registry(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(ShrineRegistry.TYPE);
    }

    static List<ShrineRecord> shrinesForMode(MinecraftServer server, GameModes.Mode mode) {
        if (server == null || mode == null || !isAllowedMode(mode)) {
            return List.of();
        }
        String modeName = mode.name();
        List<ShrineRecord> all = registry(server).records();
        List<ShrineRecord> filtered = new ArrayList<>();
        for (ShrineRecord rec : all) {
            if (modeName.equals(rec.mode())) {
                filtered.add(rec);
            }
        }
        return Collections.unmodifiableList(filtered);
    }

    static Optional<ShrineRecord> findShrineAt(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) {
            return Optional.empty();
        }
        GameModes.Mode worldMode = GameModes.of(level);
        if (!isAllowedMode(worldMode) || !isAllowedDimension(level, worldMode)) {
            return Optional.empty();
        }
        String modeName = worldMode.name();
        String dim = dimensionId(level);
        for (ShrineRecord rec : registry(level.getServer()).records()) {
            if (modeName.equals(rec.mode()) && dim.equals(rec.dimension()) && isInsideFootprint(rec.origin(), pos)) {
                return Optional.of(rec);
            }
        }
        return Optional.empty();
    }

    private static boolean isInsideFootprint(BlockPos origin, BlockPos pos) {
        int dx = pos.getX() - origin.getX();
        int dy = pos.getY() - origin.getY();
        int dz = pos.getZ() - origin.getZ();
        return dx >= 0 && dx < WIDTH && dy >= 0 && dy < HEIGHT && dz >= 0 && dz < DEPTH;
    }

    static boolean isStructureBlock(BlockPos origin, BlockPos pos) {
        int dx = pos.getX() - origin.getX();
        int dy = pos.getY() - origin.getY();
        int dz = pos.getZ() - origin.getZ();
        return dx >= 0 && dx < WIDTH && dy >= 0 && dy < HEIGHT && dz >= 0 && dz < DEPTH
            && (dy == 0 || (dx == CENTER && dz == CENTER));
    }

    private static boolean overlapsOrAdjacent(BlockPos a, BlockPos b) {
        long ax0 = (long) a.getX() - 1L;
        long ax1 = (long) a.getX() + WIDTH;
        long ay0 = (long) a.getY() - 1L;
        long ay1 = (long) a.getY() + HEIGHT;
        long az0 = (long) a.getZ() - 1L;
        long az1 = (long) a.getZ() + DEPTH;

        long bx0 = b.getX();
        long bx1 = (long) b.getX() + (WIDTH - 1L);
        long by0 = b.getY();
        long by1 = (long) b.getY() + (HEIGHT - 1L);
        long bz0 = b.getZ();
        long bz1 = (long) b.getZ() + (DEPTH - 1L);

        return ax0 <= bx1 && ax1 >= bx0
            && ay0 <= by1 && ay1 >= by0
            && az0 <= bz1 && az1 >= bz0;
    }

    static boolean removeShrineForTest(MinecraftServer server, String shrineId) {
        if (server == null || !isValidShrineId(shrineId)) {
            return false;
        }
        ShrineRegistry reg = registry(server);
        if (!reg.removeById(shrineId)) {
            return false;
        }
        server.overworld().getDataStorage().scheduleSave();
        return true;
    }

    // -------------------------------------------------------------------------
    // Blueprint & integrity verification
    // -------------------------------------------------------------------------

    private static BlockState expectedState(int dx, int dy, int dz) {
        if (dy == 0) {
            if (dx == CENTER && dz == CENTER) {
                return Blocks.MOSSY_STONE_BRICKS.defaultBlockState();
            }
            if ((dx == 0 || dx == WIDTH - 1) && (dz == 0 || dz == DEPTH - 1)) {
                return Blocks.CHISELED_STONE_BRICKS.defaultBlockState();
            }
            return Blocks.STONE_BRICK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
        }
        if (dx == CENTER && dz == CENTER) {
            if (dy == 1 || dy == 2) {
                return Blocks.STONE_BRICK_WALL.defaultBlockState();
            }
            if (dy == 3) {
                return Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, false);
            }
        }
        return Blocks.AIR.defaultBlockState();
    }

    private static boolean matchesExpected(BlockState actual, int dx, int dy, int dz) {
        if (dy == 0) {
            if (dx == CENTER && dz == CENTER) {
                return actual.is(Blocks.MOSSY_STONE_BRICKS);
            }
            if ((dx == 0 || dx == WIDTH - 1) && (dz == 0 || dz == DEPTH - 1)) {
                return actual.is(Blocks.CHISELED_STONE_BRICKS);
            }
            return actual.is(Blocks.STONE_BRICK_SLAB)
                && actual.getValue(SlabBlock.TYPE) == SlabType.BOTTOM
                && !actual.getValue(SlabBlock.WATERLOGGED);
        }
        if (dx == CENTER && dz == CENTER) {
            if (dy == 1 || dy == 2) {
                return actual.is(Blocks.STONE_BRICK_WALL) && !actual.getValue(WallBlock.WATERLOGGED);
            }
            if (dy == 3) {
                return actual.is(Blocks.LANTERN)
                    && !actual.getValue(LanternBlock.HANGING)
                    && !actual.getValue(LanternBlock.WATERLOGGED);
            }
        }
        return actual.getFluidState().isEmpty() && (actual.isAir() || isClearableGroundCover(actual));
    }

    static boolean isIntact(ServerLevel level, BlockPos origin) {
        if (level == null || origin == null) {
            return false;
        }
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (!level.isInWorldBounds(cursor) || !level.getWorldBorder().isWithinBounds(cursor)) {
                        return false;
                    }
                    if (level.getChunkSource().getChunkNow(cursor.getX() >> 4, cursor.getZ() >> 4) == null) {
                        return false;
                    }
                    if (level.getBlockEntity(cursor) != null) {
                        return false;
                    }
                    BlockState state = level.getBlockState(cursor);
                    if (!matchesExpected(state, dx, dy, dz)) {
                        return false;
                    }
                    if (dx == CENTER && dy == 3 && dz == CENTER && !state.canSurvive(level, cursor)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isClearableGroundCover(BlockState state) {
        if (state.getBlock() instanceof LeavesBlock) {
            return !state.getValue(LeavesBlock.PERSISTENT);
        }
        return GROUND_COVER.contains(state.getBlock()) || state.is(BlockTags.SMALL_FLOWERS);
    }

    private static boolean isReplaceableFoundation(BlockState state) {
        if (state.is(BlockTags.ORES)) {
            return false;
        }
        if (state.isAir() || isClearableGroundCover(state)) {
            return true;
        }
        return NATURAL_TERRAIN.contains(state.getBlock())
            || state.is(BlockTags.BASE_STONE_OVERWORLD)
            || state.is(BlockTags.DIRT)
            || state.is(BlockTags.SAND);
    }

    // -------------------------------------------------------------------------
    // Placement (OP2+, atomic snapshot & full rollback)
    // -------------------------------------------------------------------------

    static BlockPos placementOrigin(ServerPlayer player) {
        Direction facing = player.getDirection();
        BlockPos pos = player.blockPosition();
        int originY = pos.getY() - 1;
        return switch (facing) {
            case SOUTH -> new BlockPos(pos.getX() - CENTER, originY, pos.getZ() + FORWARD_GAP);
            case EAST -> new BlockPos(pos.getX() + FORWARD_GAP, originY, pos.getZ() - CENTER);
            case WEST -> new BlockPos(pos.getX() - FORWARD_GAP - (WIDTH - 1), originY, pos.getZ() - CENTER);
            default -> new BlockPos(pos.getX() - CENTER, originY, pos.getZ() - FORWARD_GAP - (DEPTH - 1));
        };
    }

    static boolean place(
        CommandSourceStack source,
        ServerPlayer player,
        BlockPos origin,
        String rawLabel,
        Runnable beforeVerifyHook
    ) {
        if (player == null || !isCurrentPlayer(player)) {
            return false;
        }
        if (player.isSpectator()) {
            return false;
        }
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        if (!hasCommandPermission(source) || !isDirectPlayerSource(source, player)) {
            sendRefusal(player, server, false, "TrailShrine place requires a direct OP2+ player source.");
            return false;
        }
        if (!ServerMenu.allowed(player) || !player.isAlive() || !InfinityJourney.emptyScreen(player)) {
            sendRefusal(player, server, false, "TrailShrine place refused · close screens and try again.");
            return false;
        }
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode) || mode != GameModes.of(level) || !isAllowedDimension(level, mode)) {
            sendRefusal(player, server, false, "TrailShrine place is only allowed in Survival, Hardcore, or Creative overworlds.");
            return false;
        }
        if (!isValidPlaceGameType(player, mode)) {
            sendRefusal(player, server, false, "TrailShrine place refused for current game mode (" + player.gameMode().getName() + ").");
            return false;
        }
        if (origin == null) {
            sendRefusal(player, server, false, "TrailShrine place refused · invalid origin.");
            return false;
        }

        ShrineRegistry reg = registry(server);
        if (!reg.isWritable()) {
            sendRefusal(player, server, false, "TrailShrine registry locked (newer save) · existing data preserved.");
            return false;
        }
        if (reg.records().size() >= MAX_WORLD_SHRINES) {
            sendRefusal(player, server, false, "TrailShrine registry full (max " + MAX_WORLD_SHRINES + ").");
            return false;
        }

        String modeName = mode.name();
        String dim = dimensionId(level);
        for (ShrineRecord existing : reg.records()) {
            if (modeName.equals(existing.mode())
                && dim.equals(existing.dimension())
                && overlapsOrAdjacent(existing.origin(), origin)) {
                sendRefusal(player, server, false, "TrailShrine place refused · too close to " + existing.id() + ".");
                return false;
            }
        }

        String refusal = validateFootprint(level, player, origin);
        if (refusal != null) {
            sendRefusal(player, server, false, refusal);
            return false;
        }

        BlockState[] snapshot = snapshotFootprint(level, origin);
        RuntimeException failure = null;
        try {
            writeBlueprint(level, origin);
            if (beforeVerifyHook != null) {
                beforeVerifyHook.run();
            }
            if (!isIntact(level, origin)) {
                throw new IllegalStateException("Post-write integrity verification failed.");
            }
        } catch (RuntimeException ex) {
            failure = ex;
        }

        if (failure != null) {
            rollbackFootprint(level, origin, snapshot, failure);
            sendRefusal(player, server, false, "TrailShrine place rolled back · verification failed.");
            return false;
        }

        Optional<ShrineRecord> saved = reg.add(modeName, dim, origin, rawLabel);
        if (saved.isEmpty()) {
            rollbackFootprint(level, origin, snapshot, null);
            sendRefusal(player, server, false, "TrailShrine place rolled back · registry write refused.");
            return false;
        }

        server.overworld().getDataStorage().scheduleSave();
        ShrineRecord rec = saved.get();
        sendChat(
            player,
            "TrailShrine placed · " + rec.id() + " (" + rec.label() + ") at "
                + rec.origin().getX() + ", " + rec.origin().getY() + ", " + rec.origin().getZ() + "."
        );
        return true;
    }

    private static String validateFootprint(ServerLevel level, ServerPlayer player, BlockPos origin) {
        long ox = origin.getX();
        long oy = origin.getY();
        long oz = origin.getZ();
        if (ox < -29_999_980L || ox > 29_999_980L || oz < -29_999_980L || oz > 29_999_980L) {
            return "TrailShrine place refused · outside world bounds.";
        }
        if (oy < level.getMinY() || (oy + HEIGHT - 1L) > level.getMaxY()) {
            return "TrailShrine place refused · footprint out of world height bounds.";
        }

        int minX = (int) ox;
        int minY = (int) oy;
        int minZ = (int) oz;
        int maxX = minX + WIDTH - 1;
        int maxY = minY + HEIGHT - 1;
        int maxZ = minZ + DEPTH - 1;

        AABB footprintBox = new AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0);
        if (!level.getWorldBorder().isWithinBounds(footprintBox)) {
            return "TrailShrine place refused · outside world border.";
        }

        // Pass 1: 4-block loaded chunk neighbor halo before reading/writing any blocks (zero sync chunk loads).
        int haloMinChunkX = (minX - 4) >> 4;
        int haloMaxChunkX = (maxX + 4) >> 4;
        int haloMinChunkZ = (minZ - 4) >> 4;
        int haloMaxChunkZ = (maxZ + 4) >> 4;
        for (int cz = haloMinChunkZ; cz <= haloMaxChunkZ; cz++) {
            for (int cx = haloMinChunkX; cx <= haloMaxChunkX; cx++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    return "TrailShrine place refused · chunk not loaded.";
                }
            }
        }

        // Pass 2: Separate entity-section loadedness halo before querying overlapping entities.
        int entityMinChunkX = SectionPos.posToSectionCoord(footprintBox.minX - 2.0);
        int entityMaxChunkX = SectionPos.posToSectionCoord(footprintBox.maxX + 2.0);
        int entityMinChunkZ = SectionPos.posToSectionCoord(footprintBox.minZ - 2.0);
        int entityMaxChunkZ = SectionPos.posToSectionCoord(footprintBox.maxZ + 2.0);
        for (int cz = entityMinChunkZ; cz <= entityMaxChunkZ; cz++) {
            for (int cx = entityMinChunkX; cx <= entityMaxChunkX; cx++) {
                if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) {
                    return "TrailShrine place refused · entities not loaded at footprint.";
                }
            }
        }

        List<Entity> overlapping = level.getEntities((Entity) null, footprintBox, e -> true);
        if (!overlapping.isEmpty()) {
            return "TrailShrine place refused · entity inside footprint.";
        }

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(minX + dx, minY + dy, minZ + dz);
                    if (!level.isInWorldBounds(cursor)) {
                        return "TrailShrine place refused · outside world bounds.";
                    }
                    if (!level.getWorldBorder().isWithinBounds(cursor)) {
                        return "TrailShrine place refused · outside world border.";
                    }
                    if (!level.mayInteract(player, cursor) || !player.mayInteract(level, cursor)) {
                        return "TrailShrine place refused · no build permission at footprint.";
                    }
                    if (level.getBlockEntity(cursor) != null) {
                        return "TrailShrine place refused · block entity inside footprint.";
                    }
                    BlockState state = level.getBlockState(cursor);
                    if (state.getDestroySpeed(level, cursor) < 0.0f) {
                        return "TrailShrine place refused · unbreakable block inside footprint.";
                    }
                    if (!state.getFluidState().isEmpty()) {
                        return "TrailShrine place refused · fluid inside footprint.";
                    }
                    if (state.getBlock() instanceof DoublePlantBlock) {
                        DoubleBlockHalf half = state.getValue(DoublePlantBlock.HALF);
                        if ((dy == 0 && half == DoubleBlockHalf.UPPER)
                            || (dy == HEIGHT - 1 && half == DoubleBlockHalf.LOWER)) {
                            return "TrailShrine place refused · tall plant spans footprint vertical boundary.";
                        }
                    }
                    if (dy == 0) {
                        if (!isReplaceableFoundation(state)) {
                            return "TrailShrine place refused · blocked terrain at foundation.";
                        }
                    } else if (!state.isAir() && !isClearableGroundCover(state)) {
                        return "TrailShrine place refused · clearance above foundation is blocked.";
                    }
                }
            }
        }

        return null;
    }

    private static BlockState[] snapshotFootprint(ServerLevel level, BlockPos origin) {
        BlockState[] snapshot = new BlockState[FOOTPRINT_VOLUME];
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    snapshot[footprintIndex(dx, dy, dz)] = level.getBlockState(cursor);
                }
            }
        }
        return snapshot;
    }

    private static void writeBlueprint(ServerLevel level, BlockPos origin) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState target = expectedState(dx, dy, dz);
                    if (!level.getBlockState(cursor).equals(target)
                        && (!level.setBlock(cursor, target, WRITE_FLAGS) || !level.getBlockState(cursor).equals(target))) {
                        throw new IllegalStateException("Failed to write shrine block at " + cursor.toShortString());
                    }
                }
            }
        }
    }

    private static void rollbackFootprint(
        ServerLevel level,
        BlockPos origin,
        BlockState[] snapshot,
        RuntimeException primary
    ) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = HEIGHT - 1; dy >= 0; dy--) {
            for (int dz = DEPTH - 1; dz >= 0; dz--) {
                for (int dx = WIDTH - 1; dx >= 0; dx--) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState original = snapshot[footprintIndex(dx, dy, dz)];
                    try {
                        if (!level.getBlockState(cursor).equals(original)) {
                            level.setBlock(cursor, original, WRITE_FLAGS);
                        }
                    } catch (RuntimeException secondary) {
                        if (primary != null) {
                            primary.addSuppressed(secondary);
                        }
                    }
                }
            }
        }
    }

    private static int footprintIndex(int dx, int dy, int dz) {
        return (dy * DEPTH + dz) * WIDTH + dx;
    }

    // -------------------------------------------------------------------------
    // Player-persisted state (trail_shrine_v1 under GameModes.state(player))
    // -------------------------------------------------------------------------

    static boolean writable(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        CompoundTag root = GameModes.state(player);
        if (root == null) {
            return false;
        }
        if (!root.contains(STATE_KEY)) {
            return true;
        }
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) {
            return false;
        }
        if (!(saved.get("format") instanceof IntTag fmt) || fmt.value() != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains("interact_claim")) {
            if (!(saved.get("interact_claim") instanceof ByteTag ic) || (ic.value() != 0 && ic.value() != 1)) {
                return false;
            }
        }
        if (saved.contains("modes")) {
            if (!(saved.get("modes") instanceof CompoundTag modes)) {
                return false;
            }
            for (String modeKey : modes.keySet()) {
                if (!ALLOWED_MODE_KEYS.contains(modeKey)) {
                    return false;
                }
                if (!(modes.get(modeKey) instanceof CompoundTag modeTag)) {
                    return false;
                }
                if (modeTag.contains("claimed")) {
                    if (!(modeTag.get("claimed") instanceof ListTag list) || list.size() > MAX_CLAIMED_PER_MODE) {
                        return false;
                    }
                    Set<String> seen = new HashSet<>();
                    for (Tag item : list) {
                        if (!(item instanceof StringTag str)) {
                            return false;
                        }
                        String id = str.value();
                        if (!isValidShrineId(id) || !seen.add(id)) {
                            return false;
                        }
                    }
                }
                if (modeTag.contains("last_claim_tick")) {
                    if (!(modeTag.get("last_claim_tick") instanceof LongTag tick) || tick.value() < 0L) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static boolean interactEnabled(ServerPlayer player) {
        if (!writable(player)) {
            return false;
        }
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) {
            return true;
        }
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        if (!saved.contains("interact_claim")) {
            return true;
        }
        return saved.getByteOr("interact_claim", (byte) 1) == 1;
    }

    static List<String> claimedIds(ServerPlayer player, GameModes.Mode mode) {
        if (player == null || mode == null || !isAllowedMode(mode) || !writable(player)) {
            return List.of();
        }
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) {
            return List.of();
        }
        CompoundTag modes = root.getCompoundOrEmpty(STATE_KEY).getCompoundOrEmpty("modes");
        if (!modes.contains(mode.name())) {
            return List.of();
        }
        ListTag list = modes.getCompoundOrEmpty(mode.name()).getListOrEmpty("claimed");
        List<String> out = new ArrayList<>(list.size());
        for (Tag item : list) {
            if (item instanceof StringTag str) {
                out.add(str.value());
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean hasLastClaimTick(ServerPlayer player, GameModes.Mode mode) {
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) {
            return false;
        }
        CompoundTag modes = root.getCompoundOrEmpty(STATE_KEY).getCompoundOrEmpty("modes");
        if (!modes.contains(mode.name())) {
            return false;
        }
        return modes.getCompoundOrEmpty(mode.name()).contains("last_claim_tick");
    }

    private static long lastClaimTick(ServerPlayer player, GameModes.Mode mode) {
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) {
            return 0L;
        }
        CompoundTag modes = root.getCompoundOrEmpty(STATE_KEY).getCompoundOrEmpty("modes");
        if (!modes.contains(mode.name())) {
            return 0L;
        }
        return modes.getCompoundOrEmpty(mode.name()).getLongOr("last_claim_tick", 0L);
    }

    private static void writeClaimState(ServerPlayer player, GameModes.Mode mode, String shrineId, long now) {
        CompoundTag root = GameModes.state(player);
        CompoundTag saved = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        saved.putInt("format", FORMAT_VERSION);
        if (!saved.contains("interact_claim")) {
            saved.putByte("interact_claim", (byte) 1);
        }
        CompoundTag modes = saved.contains("modes") ? saved.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        CompoundTag modeTag = modes.contains(mode.name()) ? modes.getCompoundOrEmpty(mode.name()).copy() : new CompoundTag();
        ListTag claimed = modeTag.contains("claimed") ? modeTag.getListOrEmpty("claimed").copy() : new ListTag();
        claimed.add(StringTag.valueOf(shrineId));
        modeTag.put("claimed", claimed);
        modeTag.putLong("last_claim_tick", Math.max(0L, now));
        modes.put(mode.name(), modeTag);
        saved.put("modes", modes);
        root.put(STATE_KEY, saved);
    }

    static int setInteractEnabled(CommandSourceStack source, ServerPlayer player, boolean enabled) {
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(source, player)) {
            return 0;
        }
        if (player.isSpectator()) {
            return 0;
        }
        if (!ServerMenu.allowed(player) || !player.isAlive()) {
            return 0;
        }
        MinecraftServer server = player.level().getServer();
        if (!writable(player)) {
            sendRefusal(player, server, false, "TrailShrine locked (newer save) · existing data preserved.");
            return 0;
        }
        boolean current = interactEnabled(player);
        if (current == enabled) {
            sendChat(player, "TrailShrine click-claim already " + (enabled ? "ON" : "OFF") + ".");
            return 1;
        }
        CompoundTag root = GameModes.state(player);
        CompoundTag saved = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        saved.putInt("format", FORMAT_VERSION);
        saved.putByte("interact_claim", (byte) (enabled ? 1 : 0));
        root.put(STATE_KEY, saved);
        PlayerPersistence.save(player);
        sendChat(player, "TrailShrine click-claim set to " + (enabled ? "ON" : "OFF") + ".");
        return 1;
    }

    // -------------------------------------------------------------------------
    // Claim UX & inventory safety (ZERO Inventory.add())
    // -------------------------------------------------------------------------

    static InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (player == null || player.isSpectator()) {
            return InteractionResult.PASS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)
            || !(level instanceof ServerLevel serverLevel)
            || hand != InteractionHand.MAIN_HAND) {
            return InteractionResult.PASS;
        }
        if (!isCurrentPlayer(serverPlayer) || !ServerMenu.allowed(serverPlayer)) {
            return InteractionResult.PASS;
        }
        if (hit == null) {
            return InteractionResult.PASS;
        }
        BlockPos pos = hit.getBlockPos();
        if (!serverLevel.isInWorldBounds(pos)
            || serverLevel.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
            return InteractionResult.PASS;
        }
        Optional<ShrineRecord> found = findShrineAt(serverLevel, pos);
        if (found.isEmpty() || !isStructureBlock(found.get().origin(), pos)) {
            return InteractionResult.PASS;
        }
        if (!interactEnabled(serverPlayer)) {
            return InteractionResult.PASS;
        }
        return tryClaimShrine(serverPlayer, found.get(), true) ? InteractionResult.SUCCESS : InteractionResult.PASS;
    }

    static int executeClaim(CommandSourceStack source, ServerPlayer player) {
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(source, player)) {
            return 0;
        }
        if (player.isSpectator()) {
            return 0;
        }
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        if (!ServerMenu.allowed(player) || !player.isAlive() || !InfinityJourney.emptyScreen(player)) {
            sendRefusal(player, server, false, "TrailShrine claim refused · close screens and try again.");
            return 0;
        }
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode) || mode != GameModes.of(level) || !isAllowedDimension(level, mode)) {
            sendRefusal(player, server, false, "TrailShrine claim is only allowed in Survival, Hardcore, or Creative overworlds.");
            return 0;
        }
        if (!isValidClaimGameType(player, mode)) {
            sendRefusal(player, server, false, "TrailShrine claim refused for game mode (" + player.gameMode().getName() + ").");
            return 0;
        }
        if (!writable(player)) {
            sendRefusal(player, server, false, "TrailShrine locked (newer save) · existing data preserved.");
            return 0;
        }
        String modeName = mode.name();
        String dim = dimensionId(level);
        BlockPos pPos = player.blockPosition();
        ShrineRecord nearest = null;
        long bestDistSq = Long.MAX_VALUE;
        for (ShrineRecord rec : registry(server).records()) {
            if (!modeName.equals(rec.mode()) || !dim.equals(rec.dimension())) {
                continue;
            }
            BlockPos anchor = rec.origin().offset(CENTER, 0, CENTER);
            long dx = (long) anchor.getX() - pPos.getX();
            long dy = (long) anchor.getY() - pPos.getY();
            long dz = (long) anchor.getZ() - pPos.getZ();
            if (Math.abs(dx) > CLAIM_RADIUS || Math.abs(dz) > CLAIM_RADIUS || Math.abs(dy) > CLAIM_VERTICAL_RADIUS) {
                continue;
            }
            long horizSq = dx * dx + dz * dz;
            if (horizSq > (long) CLAIM_RADIUS * CLAIM_RADIUS) {
                continue;
            }
            if (!isIntact(level, rec.origin())) {
                continue;
            }
            long distSq = horizSq + dy * dy;
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                nearest = rec;
            }
        }
        if (nearest == null) {
            sendRefusal(player, server, false, "No intact TrailShrine within " + CLAIM_RADIUS + " blocks.");
            return 0;
        }
        return tryClaimShrine(player, nearest, false) ? 1 : 0;
    }

    private static boolean tryClaimShrine(ServerPlayer player, ShrineRecord shrine, boolean fromInteract) {
        if (player == null || !isCurrentPlayer(player)) {
            return false;
        }
        if (player.isSpectator()) {
            return false;
        }
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        if (!ServerMenu.allowed(player) || !player.isAlive() || !InfinityJourney.emptyScreen(player)) {
            sendRefusal(player, server, fromInteract, "TrailShrine claim refused · close screens and try again.");
            return false;
        }
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode) || mode != GameModes.of(level) || !isAllowedDimension(level, mode)) {
            sendRefusal(player, server, fromInteract, "TrailShrine claim refused · wrong mode or dimension.");
            return false;
        }
        if (!shrine.mode().equals(mode.name()) || !shrine.dimension().equals(dimensionId(level))) {
            sendRefusal(player, server, fromInteract, "TrailShrine claim refused · shrine belongs to another mode.");
            return false;
        }
        if (!isValidClaimGameType(player, mode)) {
            sendRefusal(player, server, fromInteract, "TrailShrine claim refused for game mode (" + player.gameMode().getName() + ").");
            return false;
        }
        if (!writable(player)) {
            sendRefusal(player, server, fromInteract, "TrailShrine locked (newer save) · existing data preserved.");
            return false;
        }

        BlockPos origin = shrine.origin();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (!level.isInWorldBounds(cursor)
                        || !level.getWorldBorder().isWithinBounds(cursor)
                        || level.getChunkSource().getChunkNow(cursor.getX() >> 4, cursor.getZ() >> 4) == null) {
                        sendRefusal(player, server, fromInteract, "TrailShrine unavailable · chunk or border check failed.");
                        return false;
                    }
                    if (!level.mayInteract(player, cursor) || !player.mayInteract(level, cursor)) {
                        sendRefusal(player, server, fromInteract, "TrailShrine claim refused · no permission here.");
                        return false;
                    }
                }
            }
        }
        if (!isIntact(level, origin)) {
            sendRefusal(player, server, fromInteract, "TrailShrine damaged · cannot claim.");
            return false;
        }

        List<String> claimed = claimedIds(player, mode);
        if (claimed.contains(shrine.id())) {
            sendRefusal(player, server, fromInteract, "TrailShrine already claimed · " + shrine.id() + " (" + mode.name() + ").");
            return false;
        }
        if (claimed.size() >= MAX_CLAIMED_PER_MODE) {
            sendRefusal(player, server, fromInteract, "TrailShrine claim limit reached (" + MAX_CLAIMED_PER_MODE + " in " + mode.name() + ").");
            return false;
        }

        long now = server.overworld().getGameTime();
        if (hasLastClaimTick(player, mode)) {
            long lastTick = lastClaimTick(player, mode);
            if (now >= lastTick && (now - lastTick) < CLAIM_COOLDOWN_TICKS) {
                long wait = CLAIM_COOLDOWN_TICKS - (now - lastTick);
                sendRefusal(player, server, fromInteract, "TrailShrine cooldown · wait " + wait + " ticks.");
                return false;
            }
        }

        if (mode == GameModes.Mode.CREATIVE) {
            writeClaimState(player, mode, shrine.id(), now);
            PlayerPersistence.save(player);
            playClaimEffects(level, origin);
            sendFeedback(player, fromInteract, "TrailShrine discovered · " + shrine.id() + " (" + shrine.label() + ") · Creative log saved.");
            return true;
        }

        Inventory inv = player.getInventory();
        List<ItemStack> staged = new ArrayList<>(MAIN_INVENTORY_SIZE);
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            staged.add(inv.getItem(i).copy());
        }
        ItemStack bread = new ItemStack(Items.BREAD, REWARD_BREAD);
        ItemStack emerald = new ItemStack(Items.EMERALD, REWARD_EMERALD);
        if (hasOversizedMatchingReward(staged, bread) || hasOversizedMatchingReward(staged, emerald)) {
            sendRefusal(player, server, fromInteract, "TrailShrine reward held · oversized stack detected in inventory.");
            return false;
        }
        if (!stageInsert(staged, bread) || !stageInsert(staged, emerald)) {
            sendRefusal(player, server, fromInteract, "TrailShrine reward held · need space for 2 Bread and 1 Emerald.");
            return false;
        }

        writeClaimState(player, mode, shrine.id(), now);
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack next = staged.get(i);
            if (!ItemStack.matches(inv.getItem(i), next)) {
                inv.setItem(i, next);
            }
        }
        inv.setChanged();
        player.giveExperiencePoints(REWARD_XP);
        player.containerMenu.broadcastChanges();
        PlayerPersistence.save(player);

        playClaimEffects(level, origin);
        sendFeedback(
            player,
            fromInteract,
            "TrailShrine claimed · " + shrine.id() + " (" + shrine.label() + ") · +" + REWARD_BREAD
                + " Bread, +" + REWARD_EMERALD + " Emerald, +" + REWARD_XP + " XP."
        );
        return true;
    }

    private static boolean hasOversizedMatchingReward(List<ItemStack> slots, ItemStack reward) {
        for (ItemStack slot : slots) {
            if (!slot.isEmpty()
                && slot.getCount() > slot.getMaxStackSize()
                && ItemStack.isSameItemSameComponents(slot, reward)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isProtectedStack(ItemStack stack) {
        return ServerMenu.isNavigator(stack)
            || CreativeGearPicker.isPicker(stack)
            || Convergence.custom(stack)
            || stack.has(DataComponents.CUSTOM_DATA)
            || !Convergence.id(stack).startsWith("minecraft:");
    }

    private static boolean stageInsert(List<ItemStack> slots, ItemStack reward) {
        int remaining = reward.getCount();
        for (int i = 0; i < slots.size() && remaining > 0; i++) {
            ItemStack slot = slots.get(i);
            if (slot.isEmpty() || slot.getCount() < 1 || slot.getCount() > slot.getMaxStackSize()) {
                continue;
            }
            if (isProtectedStack(slot)) {
                continue;
            }
            if (slot.getCount() < slot.getMaxStackSize() && ItemStack.isSameItemSameComponents(slot, reward)) {
                int space = slot.getMaxStackSize() - slot.getCount();
                int moved = Math.min(remaining, space);
                int nextCount = Math.addExact(slot.getCount(), moved);
                slot.setCount(nextCount);
                remaining -= moved;
            }
        }
        for (int i = 0; i < slots.size() && remaining > 0; i++) {
            if (!slots.get(i).isEmpty()) {
                continue;
            }
            int moved = Math.min(remaining, reward.getMaxStackSize());
            ItemStack placed = reward.copy();
            placed.setCount(moved);
            slots.set(i, placed);
            remaining -= moved;
        }
        return remaining == 0;
    }

    private static void playClaimEffects(ServerLevel level, BlockPos origin) {
        double cx = origin.getX() + 1.5;
        double cy = origin.getY() + 3.6;
        double cz = origin.getZ() + 1.5;
        level.playSound(null, cx, cy, cz, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 0.9f, 1.1f);
        level.sendParticles(ParticleTypes.END_ROD, cx, cy, cz, 10, 0.25, 0.2, 0.25, 0.02);
    }

    // -------------------------------------------------------------------------
    // Status, info, & OP2 remove commands
    // -------------------------------------------------------------------------

    static int showStatus(CommandSourceStack source, ServerPlayer player) {
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(source, player)) {
            return 0;
        }
        if (player.isSpectator() || !ServerMenu.allowed(player)) {
            return 0;
        }
        boolean canWrite = writable(player);
        String state = canWrite ? (interactEnabled(player) ? "ON" : "OFF") : "Locked (newer save)";
        GameModes.Mode mode = safeMode(player);
        String modeLabel = mode == null ? "UNKNOWN" : mode.name();
        int count = (canWrite && mode != null && isAllowedMode(mode)) ? claimedIds(player, mode).size() : 0;
        sendChat(
            player,
            "TrailShrine · Click-claim: " + state + " · Mode: " + modeLabel
                + " · Claimed: " + count + "/" + MAX_CLAIMED_PER_MODE
        );
        return 1;
    }

    static int removeShrine(CommandSourceStack source, ServerPlayer player, String shrineId) {
        if (player == null || !isCurrentPlayer(player)) {
            return 0;
        }
        if (player.isSpectator() || !ServerMenu.allowed(player) || !player.isAlive()) {
            return 0;
        }
        MinecraftServer server = player.level().getServer();
        if (!hasCommandPermission(source) || !isDirectPlayerSource(source, player)) {
            sendRefusal(player, server, false, "TrailShrine remove requires a direct OP2+ player source.");
            return 0;
        }
        if (!isValidShrineId(shrineId)) {
            sendRefusal(player, server, false, "TrailShrine remove refused · invalid ID.");
            return 0;
        }
        ShrineRegistry reg = registry(server);
        if (!reg.isWritable()) {
            sendRefusal(player, server, false, "TrailShrine registry locked (newer save) · existing data preserved.");
            return 0;
        }
        if (!reg.removeById(shrineId)) {
            sendRefusal(player, server, false, "TrailShrine not found · " + shrineId + ".");
            return 0;
        }
        server.overworld().getDataStorage().scheduleSave();
        sendChat(player, "TrailShrine removed from registry · " + shrineId + ".");
        return 1;
    }

    private static int cmdStatus(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        return showStatus(ctx.getSource(), player);
    }

    private static int cmdToggle(CommandContext<CommandSourceStack> ctx, boolean enabled) {
        ServerPlayer player = ctx.getSource().getPlayer();
        return setInteractEnabled(ctx.getSource(), player, enabled);
    }

    private static int cmdClaim(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        return executeClaim(ctx.getSource(), player);
    }

    private static int cmdPlace(CommandContext<CommandSourceStack> ctx, String rawLabel) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null || !isCurrentPlayer(player) || player.isSpectator()) {
            return 0;
        }
        return place(ctx.getSource(), player, placementOrigin(player), rawLabel, null) ? 1 : 0;
    }

    private static int cmdRemove(CommandContext<CommandSourceStack> ctx, String id) {
        ServerPlayer player = ctx.getSource().getPlayer();
        return removeShrine(ctx.getSource(), player, id);
    }

    private static int cmdList(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(ctx.getSource(), player)
            || player.isSpectator() || !ServerMenu.allowed(player)) {
            return 0;
        }
        if (!writable(player)) {
            sendRefusal(player, player.level().getServer(), false, "TrailShrine locked (newer save) · existing data preserved.");
            return 0;
        }
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode)) {
            sendChat(player, "TrailShrine list · unavailable in this mode.");
            return 0;
        }
        List<String> claimed = claimedIds(player, mode);
        if (claimed.isEmpty()) {
            sendChat(player, "TrailShrine list (" + mode.name() + ") · none claimed yet.");
            return 1;
        }
        String joined = String.join(", ", claimed);
        sendChat(player, "TrailShrine list (" + mode.name() + ", " + claimed.size() + ") · " + joined);
        return 1;
    }

    private static int cmdBlueprint(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(ctx.getSource(), player)
            || player.isSpectator() || !ServerMenu.allowed(player)) {
            return 0;
        }
        sendChat(
            player,
            "TrailShrine 3x4x3 · y0: 4 chiseled corners, 4 bottom stone brick slabs, mossy center · y1-2: stone brick walls · y3: standing lantern."
        );
        return 1;
    }

    private static int cmdHelp(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(ctx.getSource(), player)
            || player.isSpectator() || !ServerMenu.allowed(player)) {
            return 0;
        }
        sendChat(
            player,
            "/shrine · status · on · off · claim · discover · list · blueprint · help (OP2: place [label], remove <id>)"
        );
        return 1;
    }
}
