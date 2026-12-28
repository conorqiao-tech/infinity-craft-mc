package dev.convergence;

import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.context.CommandContext;
import dev.convergence.mixin.AgentConsoleSourceAccess;
import eu.pb4.polymer.core.api.block.PolymerBlockUtils;
import java.nio.file.Files;
import java.nio.file.Path;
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
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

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
    static final int MAX_CLAIMED_PER_MODE = MAX_WORLD_SHRINES;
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
    private static final int LIST_PAGE_SIZE = 8;
    private static final int MIN_PACKED_COORD_XZ = -29_999_980;
    private static final int MAX_PACKED_COORD_XZ = 29_999_980;
    private static final int MIN_SHRINE_Y = -2047;
    private static final int MAX_SHRINE_Y = 2044;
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

    private static final int ROLLBACK_FLAGS = WRITE_FLAGS | Block.UPDATE_SKIP_ON_PLACE;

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
        Blocks.MOSS_CARPET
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

    private static final Set<Block> NATURAL_SOLID_SUPPORT = Set.of(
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
        Blocks.MOSS_BLOCK
    );

    private static final Set<String> ALLOWED_MODE_KEYS = Set.of("SURVIVAL", "HARDCORE", "CREATIVE");
    private static final Set<String> ALLOWED_PLAYER_ROOT_KEYS = Set.of("format", "modes");
    private static final Set<String> ALLOWED_PLAYER_MODE_KEYS = Set.of("interact_claim", "claimed", "last_claim_tick");
    private static final Set<String> ALLOWED_REGISTRY_ROOT_KEYS = Set.of("format", "next_id", "shrines");
    private static final Set<String> ALLOWED_REGISTRY_ENTRY_KEYS = Set.of("id", "mode", "dimension", "x", "y", "z", "label");

    private record PlayerModeKey(UUID uuid, String mode) {}

    private static final Map<PlayerModeKey, Long> LAST_REFUSAL_TICK = new HashMap<>();

    record ShrineRecord(String id, String mode, String dimension, BlockPos origin, String label) {}

    record RollbackReport(boolean complete, List<BlockPos> failedPositions, List<RuntimeException> errors) {}

    static final class ShrineRegistry extends SavedData {
        static final SavedDataType<ShrineRegistry> TYPE = new SavedDataType<>(
            Identifier.parse(REGISTRY_ID),
            ShrineRegistry::new,
            CompoundTag.CODEC.xmap(ShrineRegistry::new, s -> s.data),
            null
        );

        final CompoundTag data;
        private boolean cacheValid;
        private boolean cachedWritable;
        private List<ShrineRecord> cachedRecords = List.of();
        private Map<String, Map<BlockPos, ShrineRecord>> cachedByScopePos = Map.of();
        private boolean cachedEmpty;
        private int cachedRootKeys;
        private int cachedFormat;
        private long cachedNextId;
        private int cachedListSize;

        ShrineRegistry() {
            this(new CompoundTag());
        }

        ShrineRegistry(CompoundTag data) {
            this.data = data == null ? new CompoundTag() : data;
        }

        void invalidateCache() {
            this.cacheValid = false;
            this.cachedWritable = false;
            this.cachedRecords = List.of();
            this.cachedByScopePos = Map.of();
        }

        private void ensureCache() {
            boolean empty = data.isEmpty();
            int rootKeys = data.size();
            int format = data.get("format") instanceof IntTag f ? f.value() : Integer.MIN_VALUE;
            long nextId = data.get("next_id") instanceof LongTag n ? n.value() : Long.MIN_VALUE;
            int listSize = data.get("shrines") instanceof ListTag l ? l.size() : -1;
            if (cacheValid
                && cachedEmpty == empty
                && cachedRootKeys == rootKeys
                && cachedFormat == format
                && cachedNextId == nextId
                && cachedListSize == listSize) {
                return;
            }
            cachedEmpty = empty;
            cachedRootKeys = rootKeys;
            cachedFormat = format;
            cachedNextId = nextId;
            cachedListSize = listSize;
            cacheValid = true;
            if (empty) {
                cachedWritable = true;
                cachedRecords = List.of();
                cachedByScopePos = Map.of();
                return;
            }
            for (String key : data.keySet()) {
                if (!ALLOWED_REGISTRY_ROOT_KEYS.contains(key)) {
                    cachedWritable = false;
                    cachedRecords = List.of();
                    cachedByScopePos = Map.of();
                    return;
                }
            }
            if (format != FORMAT_VERSION || nextId < 1L || listSize < 0 || listSize > MAX_WORLD_SHRINES) {
                cachedWritable = false;
                cachedRecords = List.of();
                cachedByScopePos = Map.of();
                return;
            }
            ListTag list = (ListTag) data.get("shrines");
            Set<String> seenIds = new HashSet<>();
            List<ShrineRecord> parsed = new ArrayList<>(listSize);
            Map<String, Map<BlockPos, ShrineRecord>> byScopePos = new HashMap<>();
            for (Tag raw : list) {
                if (!(raw instanceof CompoundTag entry)) {
                    cachedWritable = false;
                    cachedRecords = List.of();
                    cachedByScopePos = Map.of();
                    return;
                }
                ShrineRecord rec = parseEntry(entry);
                if (rec == null || !seenIds.add(rec.id())) {
                    cachedWritable = false;
                    cachedRecords = List.of();
                    cachedByScopePos = Map.of();
                    return;
                }
                long seq = parseSequence(rec.id());
                if (seq < 1L || seq >= nextId) {
                    cachedWritable = false;
                    cachedRecords = List.of();
                    cachedByScopePos = Map.of();
                    return;
                }
                parsed.add(rec);
                Map<BlockPos, ShrineRecord> scopeMap =
                    byScopePos.computeIfAbsent(rec.mode() + "|" + rec.dimension(), ignored -> new HashMap<>());
                BlockPos recOrigin = rec.origin();
                for (int dy = 0; dy < HEIGHT; dy++) {
                    for (int dz = 0; dz < DEPTH; dz++) {
                        for (int dx = 0; dx < WIDTH; dx++) {
                            scopeMap.put(recOrigin.offset(dx, dy, dz), rec);
                        }
                    }
                }
            }
            cachedWritable = true;
            cachedRecords = Collections.unmodifiableList(parsed);
            cachedByScopePos = byScopePos;
        }

        boolean isWritable() {
            ensureCache();
            return cachedWritable;
        }

        List<ShrineRecord> records() {
            ensureCache();
            return cachedRecords;
        }

        Optional<ShrineRecord> findAt(String modeName, String dim, BlockPos pos) {
            if (modeName == null || dim == null || pos == null) {
                return Optional.empty();
            }
            ensureCache();
            Map<BlockPos, ShrineRecord> scopeMap = cachedByScopePos.get(modeName + "|" + dim);
            if (scopeMap == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(scopeMap.get(pos));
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
            invalidateCache();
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
            invalidateCache();
            setDirty();
            return true;
        }

        private static ShrineRecord parseEntry(CompoundTag entry) {
            for (String key : entry.keySet()) {
                if (!ALLOWED_REGISTRY_ENTRY_KEYS.contains(key)) {
                    return null;
                }
            }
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
            int x = xTag.value();
            int y = yTag.value();
            int z = zTag.value();
            if (x < MIN_PACKED_COORD_XZ || x > MAX_PACKED_COORD_XZ
                || z < MIN_PACKED_COORD_XZ || z > MAX_PACKED_COORD_XZ
                || y < MIN_SHRINE_Y || y > MAX_SHRINE_Y) {
                return null;
            }
            if (!(entry.get("label") instanceof StringTag labelTag)) {
                return null;
            }
            BlockPos origin = new BlockPos(x, y, z);
            return new ShrineRecord(id, mode, dim, origin, sanitizeLabel(labelTag.value()));
        }
    }

    private TrailShrine() {}

    static void register() {
        UseBlockCallback.EVENT.register(TrailShrine::onUseBlock);
        PolymerBlockUtils.POLYMER_BLOCK_INTERACTION_CHECK.register(
            (state, player, hand, stack, world, hit, result) ->
                (result == InteractionResult.SUCCESS || result == InteractionResult.FAIL)
                    && player instanceof ServerPlayer sp
                    && world instanceof ServerLevel sl
                    && hit != null
                    && hit.getType() == HitResult.Type.BLOCK
                    && isCurrentPlayer(sp)
                    && sp.level() == sl
                    && findShrineAt(sl, hit.getBlockPos())
                        .map(rec -> isStructureBlock(rec.origin(), hit.getBlockPos())
                            && isIntact(sl, rec.origin())
                            && isWithinClaimReach(sp, rec.origin())
                            && interactEnabled(sp, safeMode(sp)))
                        .orElse(false));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            ServerPlayer active = server.getPlayerList().getPlayer(player.getUUID());
            if (active != null && active != player) {
                return;
            }
            UUID uuid = player.getUUID();
            LAST_REFUSAL_TICK.keySet().removeIf(k -> k.uuid().equals(uuid));
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_REFUSAL_TICK.clear());

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
            dispatcher.register(Commands.literal("shrine")
                .executes(TrailShrine::cmdStatus)
                .then(Commands.literal("status").executes(TrailShrine::cmdStatus))
                .then(Commands.literal("near").executes(TrailShrine::cmdNear))
                .then(Commands.literal("on").executes(ctx -> cmdToggle(ctx, true)))
                .then(Commands.literal("off").executes(ctx -> cmdToggle(ctx, false)))
                .then(Commands.literal("claim").executes(TrailShrine::cmdClaim))
                .then(Commands.literal("discover").executes(TrailShrine::cmdClaim))
                .then(Commands.literal("list")
                    .executes(ctx -> cmdList(ctx, 1))
                    .then(Commands.argument("page", IntegerArgument.integer(1, 64))
                        .executes(ctx -> cmdList(ctx, IntegerArgument.getInteger(ctx, "page")))))
                .then(Commands.literal("blueprint").executes(TrailShrine::cmdBlueprint))
                .then(Commands.literal("help").executes(TrailShrine::cmdHelp))
                .then(Commands.literal("place")
                    .requires(CommunityServer.requireSource(TrailShrine::hasCommandPermission))
                    .executes(ctx -> cmdPlace(ctx, null))
                    .then(Commands.argument("label", StringArgument.greedyString())
                        .executes(ctx -> cmdPlace(ctx, StringArgument.getString(ctx, "label")))))
                .then(Commands.literal("remove")
                    .requires(CommunityServer.requireSource(TrailShrine::hasCommandPermission))
                    .then(Commands.argument("id", StringArgument.word())
                        .executes(ctx -> cmdRemove(ctx, StringArgument.getString(ctx, "id")))))));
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
            LAST_REFUSAL_TICK.keySet().removeIf(k -> k.uuid().equals(uuid));
        }
    }

    private static boolean shouldEmitRefusal(ServerPlayer player, MinecraftServer server) {
        if (player == null || server == null || player.isSpectator()) {
            return false;
        }
        GameModes.Mode mode = safeMode(player);
        PlayerModeKey key = new PlayerModeKey(player.getUUID(), mode != null ? mode.name() : "NONE");
        long now = server.overworld().getGameTime();
        Long last = LAST_REFUSAL_TICK.get(key);
        if (last != null && now >= last && (now - last) < REFUSAL_RATE_LIMIT_TICKS) {
            return false;
        }
        if (LAST_REFUSAL_TICK.size() >= MAX_RATE_LIMIT_ENTRIES) {
            LAST_REFUSAL_TICK.entrySet().removeIf(e -> now < e.getValue() || (now - e.getValue()) >= REFUSAL_RATE_LIMIT_TICKS);
            if (LAST_REFUSAL_TICK.size() >= MAX_RATE_LIMIT_ENTRIES) {
                LAST_REFUSAL_TICK.clear();
            }
        }
        LAST_REFUSAL_TICK.put(key, now);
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
            QuickHudPanel.yieldHud(player);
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
            && player.connection.isAcceptingMessages()
            && player.level() != null
            && player.level().getServer() != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static GameModes.Mode safeMode(ServerPlayer player) {
        if (player == null) {
            return null;
        }
        try {
            CompoundTag st = GameModes.state(player);
            if (st == null || (st.contains("active") && !(st.get("active") instanceof StringTag))) {
                return null;
            }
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

    private static ShrineRegistry registryIfPresent(MinecraftServer server) {
        return server.overworld().getDataStorage().get(ShrineRegistry.TYPE);
    }

    private static boolean hasUnreadableRegistryFile(MinecraftServer server) {
        if (server == null) {
            return false;
        }
        try {
            Path dataDir = server.getWorldPath(LevelResource.ROOT).resolve("data");
            Path namespaced = Identifier.parse(REGISTRY_ID).withSuffix(".dat").resolveAgainst(dataDir);
            Path flat = dataDir.resolve("convergence_trail_shrines.dat");
            return Files.exists(namespaced) || Files.exists(flat);
        } catch (RuntimeException ex) {
            return true;
        }
    }

    private static boolean isRegistryReadable(MinecraftServer server) {
        ShrineRegistry reg = registryIfPresent(server);
        if (reg == null) {
            return !hasUnreadableRegistryFile(server);
        }
        return reg.isWritable();
    }

    private static List<ShrineRecord> readRegistryRecords(MinecraftServer server) {
        ShrineRegistry reg = registryIfPresent(server);
        if (reg == null) {
            return List.of();
        }
        return reg.records();
    }

    static CompoundTag registryDataForTest(MinecraftServer server) {
        ShrineRegistry reg = registry(server);
        reg.invalidateCache();
        return reg.data;
    }

    static void invalidateRegistryCacheForTest(MinecraftServer server) {
        if (server != null) {
            ShrineRegistry reg = registryIfPresent(server);
            if (reg != null) {
                reg.invalidateCache();
            }
        }
    }

    static List<ShrineRecord> shrinesForMode(MinecraftServer server, GameModes.Mode mode) {
        if (server == null || mode == null || !isAllowedMode(mode)) {
            return List.of();
        }
        String modeName = mode.name();
        List<ShrineRecord> all = readRegistryRecords(server);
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
        ShrineRegistry reg = registryIfPresent(level.getServer());
        if (reg == null) {
            return Optional.empty();
        }
        return reg.findAt(worldMode.name(), dimensionId(level), pos);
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
        ShrineRegistry reg = registryIfPresent(server);
        if (reg == null || !reg.removeById(shrineId)) {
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
        return GROUND_COVER.contains(state.getBlock());
    }

    private static boolean isSolidNaturalSupport(BlockState state) {
        return NATURAL_SOLID_SUPPORT.contains(state.getBlock());
    }

    private static boolean isReplaceableFoundation(BlockState state) {
        if (state.isAir() || isClearableGroundCover(state)) {
            return true;
        }
        return NATURAL_TERRAIN.contains(state.getBlock());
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
        return place(source, player, origin, rawLabel, beforeVerifyHook, null);
    }

    static boolean place(
        CommandSourceStack source,
        ServerPlayer player,
        BlockPos origin,
        String rawLabel,
        Runnable beforeVerifyHook,
        Runnable afterRollbackHook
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

        if (registryIfPresent(server) == null && hasUnreadableRegistryFile(server)) {
            sendRefusal(player, server, false, "TrailShrine registry locked (unreadable save) · existing data preserved.");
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
            RollbackReport report = rollbackFootprint(level, origin, snapshot, failure, afterRollbackHook);
            if (report.complete()) {
                sendRefusal(player, server, false, "TrailShrine place rolled back · verification failed.");
            } else {
                sendRefusal(player, server, false, formatIncompleteRollback(report));
            }
            return false;
        }

        Optional<ShrineRecord> saved = reg.add(modeName, dim, origin, rawLabel);
        if (saved.isEmpty()) {
            RollbackReport report = rollbackFootprint(level, origin, snapshot, null, afterRollbackHook);
            if (report.complete()) {
                sendRefusal(player, server, false, "TrailShrine place rolled back · registry write refused.");
            } else {
                sendRefusal(player, server, false, formatIncompleteRollback(report));
            }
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
        if (ox < MIN_PACKED_COORD_XZ || ox > MAX_PACKED_COORD_XZ
            || oz < MIN_PACKED_COORD_XZ || oz > MAX_PACKED_COORD_XZ) {
            return "TrailShrine place refused · outside world bounds.";
        }
        if (oy < MIN_SHRINE_Y || oy > MAX_SHRINE_Y
            || (oy - 1L) < Math.max(level.getMinY(), -2048)
            || (oy + HEIGHT - 1L) > Math.min(level.getMaxY(), 2047)) {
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
        for (ServerPlayer online : level.players()) {
            if (!online.isRemoved() && online.getBoundingBox().intersects(footprintBox)) {
                return "TrailShrine place refused · entity inside footprint.";
            }
        }
        for (Entity loaded : level.getAllEntities()) {
            if (loaded != null && !loaded.isRemoved() && loaded.getBoundingBox().intersects(footprintBox)) {
                return "TrailShrine place refused · entity inside footprint.";
            }
        }

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        // Verify sturdy natural non-container foundation directly beneath footprint (dy == -1).
        for (int dz = 0; dz < DEPTH; dz++) {
            for (int dx = 0; dx < WIDTH; dx++) {
                cursor.set(minX + dx, minY - 1, minZ + dz);
                if (!level.isInWorldBounds(cursor) || !level.getWorldBorder().isWithinBounds(cursor)) {
                    return "TrailShrine place refused · support below footprint out of bounds.";
                }
                if (level.getBlockEntity(cursor) != null) {
                    return "TrailShrine place refused · container or block entity beneath footprint.";
                }
                BlockState support = level.getBlockState(cursor);
                if (support.isAir()
                    || !support.getFluidState().isEmpty()
                    || support.getDestroySpeed(level, cursor) < 0.0f
                    || !support.isFaceSturdy(level, cursor, Direction.UP)
                    || !isSolidNaturalSupport(support)) {
                    return "TrailShrine place refused · requires sturdy natural ground beneath footprint.";
                }
            }
        }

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
                    if (dy == HEIGHT - 1 && !state.isAir()) {
                        BlockPos abovePos = new BlockPos(minX + dx, minY + HEIGHT, minZ + dz);
                        if (abovePos.getY() <= level.getMaxY() && !level.getBlockState(abovePos).isAir()) {
                            return "TrailShrine place refused · block rests above top clearance.";
                        }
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

    private static RollbackReport rollbackFootprint(
        ServerLevel level,
        BlockPos origin,
        BlockState[] snapshot,
        RuntimeException primary,
        Runnable afterRollbackHook
    ) {
        List<RuntimeException> errors = new ArrayList<>();
        List<BlockPos> failedPositions = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = HEIGHT - 1; dy >= 0; dy--) {
            for (int dz = DEPTH - 1; dz >= 0; dz--) {
                for (int dx = WIDTH - 1; dx >= 0; dx--) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState original = snapshot[footprintIndex(dx, dy, dz)];
                    try {
                        if (!level.getBlockState(cursor).equals(original)) {
                            level.setBlock(cursor, original, ROLLBACK_FLAGS);
                        }
                    } catch (RuntimeException secondary) {
                        errors.add(secondary);
                        if (primary != null) {
                            primary.addSuppressed(secondary);
                        }
                    }
                }
            }
        }
        if (afterRollbackHook != null) {
            try {
                afterRollbackHook.run();
            } catch (RuntimeException hookEx) {
                errors.add(hookEx);
                if (primary != null) {
                    primary.addSuppressed(hookEx);
                }
            }
        }
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    BlockState original = snapshot[footprintIndex(dx, dy, dz)];
                    try {
                        if (!level.getBlockState(cursor).equals(original)) {
                            failedPositions.add(cursor.immutable());
                        }
                    } catch (RuntimeException verifyEx) {
                        errors.add(verifyEx);
                        failedPositions.add(cursor.immutable());
                        if (primary != null) {
                            primary.addSuppressed(verifyEx);
                        }
                    }
                }
            }
        }
        return new RollbackReport(
            failedPositions.isEmpty() && errors.isEmpty(),
            List.copyOf(failedPositions),
            List.copyOf(errors)
        );
    }

    private static String formatIncompleteRollback(RollbackReport report) {
        if (report.failedPositions().isEmpty()) {
            String detail = report.errors().isEmpty()
                ? "unknown error"
                : String.valueOf(report.errors().get(0).getMessage());
            return "TrailShrine rollback incomplete (" + detail + ") · inspect blocks manually.";
        }
        List<BlockPos> failed = report.failedPositions();
        int shown = Math.min(4, failed.size());
        StringBuilder coords = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) {
                coords.append(", ");
            }
            BlockPos p = failed.get(i);
            coords.append(p.getX()).append(',').append(p.getY()).append(',').append(p.getZ());
        }
        int remaining = failed.size() - shown;
        if (remaining > 0) {
            coords.append(" (+").append(remaining).append(" more)");
        }
        return "TrailShrine rollback incomplete at " + coords + " · inspect blocks manually.";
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
        for (String key : saved.keySet()) {
            if (!ALLOWED_PLAYER_ROOT_KEYS.contains(key)) {
                return false;
            }
        }
        if (!(saved.get("format") instanceof IntTag fmt) || fmt.value() != FORMAT_VERSION) {
            return false;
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
                for (String field : modeTag.keySet()) {
                    if (!ALLOWED_PLAYER_MODE_KEYS.contains(field)) {
                        return false;
                    }
                }
                if (modeTag.contains("interact_claim")) {
                    if (!(modeTag.get("interact_claim") instanceof ByteTag ic) || (ic.value() != 0 && ic.value() != 1)) {
                        return false;
                    }
                }
                boolean hasClaimed = modeTag.contains("claimed");
                boolean hasLastTick = modeTag.contains("last_claim_tick");
                if (hasClaimed != hasLastTick) {
                    return false;
                }
                if (hasClaimed) {
                    if (!(modeTag.get("claimed") instanceof ListTag list) || list.size() > MAX_CLAIMED_PER_MODE) {
                        return false;
                    }
                    Set<String> seen = new HashSet<>();
                    for (Tag item : list) {
                        if (!(item instanceof StringTag str)) {
                            return false;
                        }
                        String id = str.value();
                        if (!isValidShrineId(id) || parseSequence(id) < 1L || !seen.add(id)) {
                            return false;
                        }
                    }
                }
                if (hasLastTick) {
                    if (!(modeTag.get("last_claim_tick") instanceof LongTag tick) || tick.value() < 0L) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static boolean interactEnabled(ServerPlayer player) {
        return interactEnabled(player, safeMode(player));
    }

    static boolean interactEnabled(ServerPlayer player, GameModes.Mode mode) {
        if (!writable(player) || !isAllowedMode(mode)) {
            return false;
        }
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) {
            return true;
        }
        CompoundTag modes = root.getCompoundOrEmpty(STATE_KEY).getCompoundOrEmpty("modes");
        if (!modes.contains(mode.name())) {
            return true;
        }
        CompoundTag modeTag = modes.getCompoundOrEmpty(mode.name());
        if (!modeTag.contains("interact_claim")) {
            return true;
        }
        return modeTag.getByteOr("interact_claim", (byte) 1) == 1;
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
        CompoundTag modes = saved.contains("modes") ? saved.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        CompoundTag modeTag = modes.contains(mode.name()) ? modes.getCompoundOrEmpty(mode.name()).copy() : new CompoundTag();
        if (!modeTag.contains("interact_claim")) {
            modeTag.putByte("interact_claim", (byte) 1);
        }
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
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        if (!ServerMenu.allowed(player) || !player.isAlive() || !InfinityJourney.emptyScreen(player)) {
            sendRefusal(player, server, false, "TrailShrine toggle refused · close screens and try again.");
            return 0;
        }
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode) || mode != GameModes.of(level) || !isAllowedDimension(level, mode)) {
            sendRefusal(player, server, false, "TrailShrine toggle is only allowed in Survival, Hardcore, or Creative overworlds.");
            return 0;
        }
        if (!writable(player)) {
            sendRefusal(player, server, false, "TrailShrine locked (newer save) · existing data preserved.");
            return 0;
        }
        boolean current = interactEnabled(player, mode);
        if (current == enabled) {
            sendChat(player, "TrailShrine click-claim already " + (enabled ? "ON" : "OFF") + " (" + mode.name() + ").");
            return 1;
        }
        CompoundTag root = GameModes.state(player);
        CompoundTag saved = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        saved.putInt("format", FORMAT_VERSION);
        CompoundTag modes = saved.contains("modes") ? saved.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        CompoundTag modeTag = modes.contains(mode.name()) ? modes.getCompoundOrEmpty(mode.name()).copy() : new CompoundTag();
        modeTag.putByte("interact_claim", (byte) (enabled ? 1 : 0));
        modes.put(mode.name(), modeTag);
        saved.put("modes", modes);
        root.put(STATE_KEY, saved);
        PlayerPersistence.save(player);
        sendChat(player, "TrailShrine click-claim set to " + (enabled ? "ON" : "OFF") + " (" + mode.name() + ").");
        return 1;
    }

    // -------------------------------------------------------------------------
    // Claim UX & inventory safety (ZERO Inventory.add())
    // -------------------------------------------------------------------------

    private static boolean isWithinClaimReach(ServerPlayer player, BlockPos origin) {
        BlockPos pPos = player.blockPosition();
        BlockPos anchor = origin.offset(CENTER, 0, CENTER);
        long dx = (long) anchor.getX() - pPos.getX();
        long dy = (long) anchor.getY() - pPos.getY();
        long dz = (long) anchor.getZ() - pPos.getZ();
        return Math.abs(dx) <= CLAIM_RADIUS
            && Math.abs(dz) <= CLAIM_RADIUS
            && Math.abs(dy) <= CLAIM_VERTICAL_RADIUS
            && (dx * dx + dz * dz) <= (long) CLAIM_RADIUS * CLAIM_RADIUS;
    }

    static InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (player == null || player.isSpectator()) {
            return InteractionResult.PASS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)
            || !(level instanceof ServerLevel serverLevel)
            || hit == null
            || hit.getType() != HitResult.Type.BLOCK) {
            return InteractionResult.PASS;
        }
        if (!isCurrentPlayer(serverPlayer) || serverPlayer.level() != serverLevel || !ServerMenu.allowed(serverPlayer)) {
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
        GameModes.Mode mode = safeMode(serverPlayer);
        if (!interactEnabled(serverPlayer, mode)) {
            return InteractionResult.PASS;
        }
        BlockPos origin = found.get().origin();
        if (!isIntact(serverLevel, origin)) {
            return InteractionResult.PASS;
        }
        if (!isWithinClaimReach(serverPlayer, origin)) {
            return InteractionResult.PASS;
        }
        if (hand == InteractionHand.OFF_HAND) {
            return InteractionResult.FAIL;
        }
        if (hand == InteractionHand.MAIN_HAND) {
            return tryClaimShrine(serverPlayer, found.get(), true)
                ? InteractionResult.SUCCESS
                : InteractionResult.FAIL;
        }
        return InteractionResult.PASS;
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
        if (!isRegistryReadable(server)) {
            sendRefusal(player, server, false, "TrailShrine registry locked (newer save) · existing data preserved.");
            return 0;
        }
        String modeName = mode.name();
        String dim = dimensionId(level);
        Set<String> claimed = new HashSet<>(claimedIds(player, mode));
        BlockPos pPos = player.blockPosition();
        ShrineRecord nearestUnclaimed = null;
        long bestUnclaimedDistSq = Long.MAX_VALUE;
        ShrineRecord nearestAny = null;
        long bestAnyDistSq = Long.MAX_VALUE;
        for (ShrineRecord rec : readRegistryRecords(server)) {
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
            if (!canInteractFootprint(level, rec.origin()) || !isIntact(level, rec.origin())) {
                continue;
            }
            long distSq = horizSq + dy * dy;
            if (distSq < bestAnyDistSq) {
                bestAnyDistSq = distSq;
                nearestAny = rec;
            }
            if (!claimed.contains(rec.id()) && distSq < bestUnclaimedDistSq) {
                bestUnclaimedDistSq = distSq;
                nearestUnclaimed = rec;
            }
        }
        ShrineRecord nearest = nearestUnclaimed != null ? nearestUnclaimed : nearestAny;
        if (nearest == null) {
            sendRefusal(player, server, false, "No intact TrailShrine within " + CLAIM_RADIUS + " blocks.");
            return 0;
        }
        return tryClaimShrine(player, nearest, false) ? 1 : 0;
    }

    private static boolean canInteractFootprint(ServerLevel level, BlockPos origin) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < HEIGHT; dy++) {
            for (int dz = 0; dz < DEPTH; dz++) {
                for (int dx = 0; dx < WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (!level.isInWorldBounds(cursor)
                        || !level.getWorldBorder().isWithinBounds(cursor)
                        || level.getChunkSource().getChunkNow(cursor.getX() >> 4, cursor.getZ() >> 4) == null) {
                        return false;
                    }
                }
            }
        }
        return true;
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
        if (!isRegistryReadable(server)) {
            sendRefusal(player, server, fromInteract, "TrailShrine registry locked (newer save) · existing data preserved.");
            return false;
        }

        BlockPos origin = shrine.origin();
        if (!isWithinClaimReach(player, origin)) {
            sendRefusal(player, server, fromInteract, "TrailShrine too far · move within " + CLAIM_RADIUS + " blocks.");
            return false;
        }

        if (!canInteractFootprint(level, origin)) {
            sendRefusal(player, server, fromInteract, "TrailShrine unavailable · chunk or border check failed.");
            return false;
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
            if (now < lastTick) {
                sendRefusal(player, server, fromInteract, "TrailShrine cooldown locked · clock skew detected.");
                return false;
            }
            if ((now - lastTick) < CLAIM_COOLDOWN_TICKS) {
                long wait = CLAIM_COOLDOWN_TICKS - (now - lastTick);
                sendRefusal(player, server, fromInteract, "TrailShrine cooldown · wait " + wait + " ticks.");
                return false;
            }
        }

        if (mode == GameModes.Mode.CREATIVE) {
            writeClaimState(player, mode, shrine.id(), now);
            PlayerPersistence.save(player);
            playClaimEffects(level, origin);
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal(capOverlay("Shrine logged · " + shrine.id() + " (Creative)")));
            sendChat(player, "TrailShrine discovered · " + shrine.id() + " (" + shrine.label() + ") · Creative log saved.");
            return true;
        }

        if ((long) player.totalExperience + (long) REWARD_XP > Integer.MAX_VALUE) {
            sendRefusal(player, server, fromInteract, "TrailShrine reward held · experience cap reached.");
            return false;
        }

        Inventory inv = player.getInventory();
        List<ItemStack> staged = new ArrayList<>(MAIN_INVENTORY_SIZE);
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            staged.add(inv.getItem(i).copy());
        }
        ItemStack bread = new ItemStack(Items.BREAD, REWARD_BREAD);
        ItemStack emerald = new ItemStack(Items.EMERALD, REWARD_EMERALD);
        ItemStack offhand = inv.getItem(Inventory.SLOT_OFFHAND);
        ItemStack carried = player.containerMenu.getCarried();
        if (hasOversizedMatchingReward(staged, bread)
            || hasOversizedMatchingReward(staged, emerald)
            || isOversizedMatchingReward(offhand, bread)
            || isOversizedMatchingReward(offhand, emerald)
            || isOversizedMatchingReward(carried, bread)
            || isOversizedMatchingReward(carried, emerald)) {
            sendRefusal(player, server, fromInteract, "TrailShrine reward held · oversized stack detected in inventory.");
            return false;
        }
        if (!stageInsert(staged, bread) || !stageInsert(staged, emerald)) {
            sendRefusal(player, server, fromInteract, "TrailShrine reward held · need space for 2 Bread and 1 Emerald.");
            return false;
        }

        CompoundTag root = GameModes.state(player);
        CompoundTag prevRootState = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : null;
        ItemStack[] prevSlots = new ItemStack[MAIN_INVENTORY_SIZE];
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            prevSlots[i] = inv.getItem(i).copy();
        }
        int prevTotalXp = player.totalExperience;
        int prevXpLevel = player.experienceLevel;
        float prevXpProgress = player.experienceProgress;

        try {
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
        } catch (RuntimeException ex) {
            if (prevRootState == null) {
                root.remove(STATE_KEY);
            } else {
                root.put(STATE_KEY, prevRootState);
            }
            for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
                if (!ItemStack.matches(inv.getItem(i), prevSlots[i])) {
                    inv.setItem(i, prevSlots[i]);
                }
            }
            inv.setChanged();
            player.totalExperience = prevTotalXp;
            player.experienceLevel = prevXpLevel;
            player.experienceProgress = prevXpProgress;
            player.containerMenu.broadcastChanges();
            sendRefusal(player, server, fromInteract, "TrailShrine claim rolled back · save error.");
            return false;
        }

        playClaimEffects(level, origin);
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal(capOverlay(
            "Shrine claimed · +" + REWARD_BREAD + " Bread · +" + REWARD_EMERALD + " Emerald · +" + REWARD_XP + " XP"
        )));
        sendChat(
            player,
            "TrailShrine claimed · " + shrine.id() + " (" + shrine.label() + ") · +" + REWARD_BREAD
                + " Bread, +" + REWARD_EMERALD + " Emerald, +" + REWARD_XP + " XP."
        );
        return true;
    }

    private static boolean isOversizedMatchingReward(ItemStack slot, ItemStack reward) {
        return !slot.isEmpty()
            && slot.getCount() > slot.getMaxStackSize()
            && ItemStack.isSameItemSameComponents(slot, reward);
    }

    private static boolean hasOversizedMatchingReward(List<ItemStack> slots, ItemStack reward) {
        for (ItemStack slot : slots) {
            if (isOversizedMatchingReward(slot, reward)) {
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
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER, cx, cy, cz, 6, 0.3, 0.25, 0.3, 0.01);
    }

    static Optional<ShrineRecord> findNearestUnclaimedLoaded(ServerLevel level, ServerPlayer player, GameModes.Mode mode) {
        if (level == null || player == null || !isAllowedMode(mode) || !isAllowedDimension(level, mode)) {
            return Optional.empty();
        }
        if (!writable(player)) {
            return Optional.empty();
        }
        if (!isRegistryReadable(level.getServer())) {
            return Optional.empty();
        }
        String modeName = mode.name();
        String dim = dimensionId(level);
        Set<String> claimed = new HashSet<>(claimedIds(player, mode));
        BlockPos pPos = player.blockPosition();
        ShrineRecord nearest = null;
        long bestDistSq = Long.MAX_VALUE;
        for (ShrineRecord rec : readRegistryRecords(level.getServer())) {
            if (!modeName.equals(rec.mode()) || !dim.equals(rec.dimension()) || claimed.contains(rec.id())) {
                continue;
            }
            if (!isIntact(level, rec.origin())) {
                continue;
            }
            BlockPos anchor = rec.origin().offset(CENTER, 0, CENTER);
            long dx = (long) anchor.getX() - pPos.getX();
            long dy = (long) anchor.getY() - pPos.getY();
            long dz = (long) anchor.getZ() - pPos.getZ();
            long distSq = dx * dx + dy * dy + dz * dz;
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                nearest = rec;
            }
        }
        return Optional.ofNullable(nearest);
    }

    private static String cardinal8(long dx, long dz) {
        if (dx == 0L && dz == 0L) {
            return "HERE";
        }
        double angle = Math.atan2((double) dx, (double) -dz);
        int sector = (int) Math.floor((angle + Math.PI / 8.0) / (Math.PI / 4.0)) & 7;
        return switch (sector) {
            case 0 -> "N";
            case 1 -> "NE";
            case 2 -> "E";
            case 3 -> "SE";
            case 4 -> "S";
            case 5 -> "SW";
            case 6 -> "W";
            default -> "NW";
        };
    }

    private static String formatNearSummary(ServerPlayer player, ShrineRecord rec) {
        BlockPos anchor = rec.origin().offset(CENTER, 0, CENTER);
        BlockPos pPos = player.blockPosition();
        long dx = (long) anchor.getX() - pPos.getX();
        long dy = (long) anchor.getY() - pPos.getY();
        long dz = (long) anchor.getZ() - pPos.getZ();
        long dist = Math.round(Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz));
        return rec.label() + " " + dist + "m " + cardinal8(dx, dz);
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
        ServerLevel level = player.level();
        boolean canWrite = writable(player);
        boolean regWritable = isRegistryReadable(level.getServer());
        GameModes.Mode mode = safeMode(player);
        String state = (canWrite && isAllowedMode(mode))
            ? (interactEnabled(player, mode) ? "ON" : "OFF")
            : (canWrite ? "N/A" : "Locked (newer save)");
        String modeLabel = mode == null ? "UNKNOWN" : mode.name();
        int count = (canWrite && mode != null && isAllowedMode(mode)) ? claimedIds(player, mode).size() : 0;
        StringBuilder msg = new StringBuilder();
        msg.append("TrailShrine · Click-claim: ").append(state)
            .append(" · Mode: ").append(modeLabel)
            .append(" · Claimed: ").append(count).append("/").append(MAX_CLAIMED_PER_MODE);
        if (!regWritable) {
            msg.append(" · Registry: Locked (newer save)");
        } else if (canWrite && isAllowedMode(mode) && mode == GameModes.of(level) && isAllowedDimension(level, mode)) {
            Optional<ShrineRecord> near = findNearestUnclaimedLoaded(level, player, mode);
            msg.append(" · Near: ").append(near.map(rec -> formatNearSummary(player, rec)).orElse("none loaded"));
        }
        sendChat(player, msg.toString());
        return 1;
    }

    static int removeShrine(CommandSourceStack source, ServerPlayer player, String shrineId) {
        if (player == null || !isCurrentPlayer(player)) {
            return 0;
        }
        if (player.isSpectator()) {
            return 0;
        }
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        if (!ServerMenu.allowed(player) || !player.isAlive() || !InfinityJourney.emptyScreen(player)) {
            sendRefusal(player, server, false, "TrailShrine remove refused · close screens and try again.");
            return 0;
        }
        if (!hasCommandPermission(source) || !isDirectPlayerSource(source, player)) {
            sendRefusal(player, server, false, "TrailShrine remove requires a direct OP2+ player source.");
            return 0;
        }
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode) || mode != GameModes.of(level) || !isAllowedDimension(level, mode)) {
            sendRefusal(player, server, false, "TrailShrine remove is only allowed in Survival, Hardcore, or Creative overworlds.");
            return 0;
        }
        if (!isValidShrineId(shrineId)) {
            sendRefusal(player, server, false, "TrailShrine remove refused · invalid ID.");
            return 0;
        }
        ShrineRegistry reg = registryIfPresent(server);
        if (reg == null) {
            if (hasUnreadableRegistryFile(server)) {
                sendRefusal(player, server, false, "TrailShrine registry locked (unreadable save) · existing data preserved.");
            } else {
                sendRefusal(player, server, false, "TrailShrine not found · " + shrineId + ".");
            }
            return 0;
        }
        if (!reg.isWritable()) {
            sendRefusal(player, server, false, "TrailShrine registry locked (newer save) · existing data preserved.");
            return 0;
        }
        if (!reg.removeById(shrineId)) {
            sendRefusal(player, server, false, "TrailShrine not found · " + shrineId + ".");
            return 0;
        }
        server.overworld().getDataStorage().scheduleSave();
        sendChat(player, "TrailShrine unregistered · " + shrineId + " (physical blocks remain in world).");
        return 1;
    }

    private static int cmdStatus(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        return showStatus(ctx.getSource(), player);
    }

    private static int cmdNear(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null || !isCurrentPlayer(player) || !isDirectPlayerSource(ctx.getSource(), player)
            || player.isSpectator() || !ServerMenu.allowed(player)) {
            return 0;
        }
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        GameModes.Mode mode = safeMode(player);
        if (!isAllowedMode(mode) || mode != GameModes.of(level) || !isAllowedDimension(level, mode)) {
            sendRefusal(player, server, false, "TrailShrine near is only allowed in Survival, Hardcore, or Creative overworlds.");
            return 0;
        }
        if (!writable(player)) {
            sendRefusal(player, server, false, "TrailShrine locked (newer save) · existing data preserved.");
            return 0;
        }
        if (!isRegistryReadable(server)) {
            sendRefusal(player, server, false, "TrailShrine registry locked (newer save) · existing data preserved.");
            return 0;
        }
        Optional<ShrineRecord> near = findNearestUnclaimedLoaded(level, player, mode);
        if (near.isEmpty()) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal(capOverlay("Near shrine · none loaded")));
            sendChat(player, "TrailShrine near · no unclaimed intact shrine loaded.");
            return 1;
        }
        String summary = formatNearSummary(player, near.get());
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal(capOverlay("Near shrine · " + summary)));
        sendChat(player, "TrailShrine near · " + near.get().id() + " · " + summary + ".");
        return 1;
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

    private static int cmdList(CommandContext<CommandSourceStack> ctx, int page) {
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
        ServerLevel level = player.level();
        MinecraftServer server = level.getServer();
        String nearSuffix = "";
        if (isRegistryReadable(server) && mode == GameModes.of(level) && isAllowedDimension(level, mode)) {
            Optional<ShrineRecord> near = findNearestUnclaimedLoaded(level, player, mode);
            nearSuffix = " · Near: " + near.map(rec -> formatNearSummary(player, rec)).orElse("none loaded");
        }
        List<String> claimed = claimedIds(player, mode);
        if (claimed.isEmpty()) {
            sendChat(player, "TrailShrine list (" + mode.name() + ") · none claimed yet." + nearSuffix);
            return 1;
        }
        int total = claimed.size();
        int totalPages = (total + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE;
        int safePage = Math.max(1, Math.min(page, totalPages));
        int from = (safePage - 1) * LIST_PAGE_SIZE;
        int to = Math.min(from + LIST_PAGE_SIZE, total);
        String header = "TrailShrine list (" + mode.name() + " · p" + safePage + "/" + totalPages
            + " · " + (from + 1) + "-" + to + "/" + total + ") · ";
        int budget = MAX_CHAT_CODE_POINTS
            - header.codePointCount(0, header.length())
            - nearSuffix.codePointCount(0, nearSuffix.length());
        StringBuilder joined = new StringBuilder();
        int shown = 0;
        for (int i = from; i < to; i++) {
            String token = claimed.get(i);
            String candidate = shown == 0 ? token : ", " + token;
            int remAfter = total - (from + shown + 1);
            String remSuffix = remAfter > 0 ? " (+" + remAfter + " more)" : "";
            int projected = joined.codePointCount(0, joined.length())
                + candidate.codePointCount(0, candidate.length())
                + remSuffix.codePointCount(0, remSuffix.length());
            if (shown > 0 && projected > budget) {
                break;
            }
            joined.append(candidate);
            shown++;
        }
        int remaining = total - (from + shown);
        String remSuffix = remaining > 0 ? " (+" + remaining + " more)" : "";
        String finalHeader = "TrailShrine list (" + mode.name() + " · p" + safePage + "/" + totalPages
            + " · " + (from + 1) + "-" + (from + shown) + "/" + total + ") · ";
        sendChat(player, finalHeader + joined + remSuffix + nearSuffix);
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
            "/shrine · status · near · on · off · claim · discover · list [page] · blueprint · help (OP2: place [label], remove <id>)"
        );
        return 1;
    }
}
