package dev.convergence;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.LodestoneTracker;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side Vanilla+ waypoint bookmarking, live sanitized distance/cardinal text guidance, and
 * explicit opt-in compass attunement (no teleportation — /home remains the teleport command).
 * Runs purely on the server thread with zero synchronous chunk loads and strict per-mode fail-closed
 * NBT persistence so Java and Bedrock (Geyser) players share identical, safe wayfinding.
 */
final class WaystoneCompass {
    static final String STATE_KEY = "waystone_compass_v1";
    static final int FORMAT_VERSION = 1;
    static final int MAX_WAYPOINTS = 8;
    static final int MAX_NAME_LENGTH = 20;
    static final double BIND_REACH = 5.0;
    static final long REFUSAL_COOLDOWN_TICKS = 20L;
    static final int GUIDE_INTERVAL_TICKS = 10;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int MENU_SIZE = 27;
    static final int GUIDE_SLOT = 18;
    static final int ATTUNE_SLOT = 19;
    static final int BIND_HINT_SLOT = 20;
    static final int SUMMARY_SLOT = 22;
    static final int CLOSE_SLOT = 26;

    record Waypoint(String name, String dimension, int x, int y, int z) {
        BlockPos pos() {
            return new BlockPos(x, y, z);
        }
    }

    private record BindTarget(BlockPos pos, boolean isLodestone) {}
    private record LastGuide(String text, long sentTick) {}

    private static final int MIN_XZ = -30_000_000;
    private static final int MAX_XZ = 30_000_000;
    private static final int MIN_Y = -2048;
    private static final int MAX_Y = 2048;
    private static final int PRUNE_THRESHOLD = 128;
    private static final long GUIDE_REFRESH_TICKS = 30L;

    private static final Set<String> ALLOWED_MODE_KEYS = Set.of("SURVIVAL", "HARDCORE", "CREATIVE");
    private static final Set<String> RESERVED_NAMES = Set.of("on", "off", "status", "none");
    private static final String[] CARDINALS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new HashMap<>();
    private static final Map<UUID, LastGuide> LAST_GUIDE_TEXT = new HashMap<>();

    private WaystoneCompass() {}

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(WaystoneCompass::tickServer);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            UUID id = player.getUUID();
            ServerPlayer active = server.getPlayerList().getPlayer(id);
            if (active != null && active != player) return;
            LAST_GUIDE_TEXT.remove(id);
            long now = server.overworld().getGameTime();
            pruneExpiredAlways(LAST_REFUSAL_TICK, now, REFUSAL_COOLDOWN_TICKS);
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            LAST_REFUSAL_TICK.clear();
            LAST_GUIDE_TEXT.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("waystone")
                .executes(ctx -> openMenu(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("menu")
                    .executes(ctx -> openMenu(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("status")
                    .executes(ctx -> statusCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("help")
                    .executes(ctx -> showHelp(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("list")
                    .executes(ctx -> listCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("bind")
                    .then(Commands.argument("name", StringArgumentType.string())
                        .executes(ctx -> bindCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgumentType.getString(ctx, "name")))))
                .then(Commands.literal("guide")
                    .then(Commands.literal("on")
                        .executes(ctx -> guideOnCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.literal("off")
                        .executes(ctx -> guideOffCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.literal("status")
                        .executes(ctx -> guideStatusCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.argument("name", StringArgumentType.string())
                        .suggests(WaystoneCompass::suggestWaypoints)
                        .executes(ctx -> guideCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgumentType.getString(ctx, "name")))))
                .then(Commands.literal("attune")
                    .then(Commands.argument("name", StringArgumentType.string())
                        .suggests(WaystoneCompass::suggestWaypoints)
                        .executes(ctx -> attuneCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgumentType.getString(ctx, "name")))))
                .then(Commands.literal("remove")
                    .then(Commands.argument("name", StringArgumentType.string())
                        .suggests(WaystoneCompass::suggestWaypoints)
                        .executes(ctx -> removeCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgumentType.getString(ctx, "name")))))
        ));
    }

    private static CompletableFuture<Suggestions> suggestWaypoints(
        CommandContext<CommandSourceStack> ctx,
        SuggestionsBuilder builder
    ) {
        if (ctx.getSource().getEntity() instanceof ServerPlayer p && usable(p) && writable(p)) {
            GameModes.Mode mode = safeMode(p);
            if (eligibleMode(mode)) {
                for (String name : waypoints(p, mode).keySet()) {
                    builder.suggest(name);
                }
            }
        }
        return builder.buildFuture();
    }

    // ---- Identity, mode, and overworld gameTime rate-limiting ---------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        try {
            return GameModes.current(p);
        } catch (IllegalStateException e) {
            return null;
        }
    }

    static boolean eligibleMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    static boolean isRecognizedModeDimension(ServerLevel level, GameModes.Mode mode) {
        if (level == null || mode == null) return false;
        return switch (mode) {
            case SURVIVAL -> level.dimension().equals(Level.OVERWORLD)
                || level.dimension().equals(Level.NETHER)
                || level.dimension().equals(Level.END);
            case HARDCORE -> "convergence:hardcore".equals(level.dimension().identifier().toString());
            case CREATIVE -> "convergence:creative".equals(level.dimension().identifier().toString());
            default -> false;
        };
    }

    static boolean usable(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()) {
            return false;
        }
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)
            || mode != GameModes.of(p.level())
            || !isRecognizedModeDimension(p.level(), mode)) {
            return false;
        }
        GameType nativeMode = p.gameMode.getGameModeForPlayer();
        return switch (mode) {
            case SURVIVAL, HARDCORE -> nativeMode == GameType.SURVIVAL;
            case CREATIVE -> nativeMode == GameType.CREATIVE;
            default -> false;
        };
    }

    static long gameTime(ServerPlayer p) {
        if (p == null || p.level().getServer() == null) return 0L;
        return p.level().getServer().overworld().getGameTime();
    }

    static void clearRuntimeStateFor(UUID playerId) {
        if (playerId == null) return;
        LAST_REFUSAL_TICK.remove(playerId);
        LAST_GUIDE_TEXT.remove(playerId);
    }

    private static void pruneExpired(Map<UUID, Long> map, long now, long duration) {
        if (map.size() < PRUNE_THRESHOLD) return;
        pruneExpiredAlways(map, now, duration);
    }

    private static void pruneExpiredAlways(Map<UUID, Long> map, long now, long duration) {
        map.values().removeIf(last -> last == null || (now - last) >= duration);
    }

    private static boolean allowRefusal(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return false;
        long now = gameTime(p);
        Long last = LAST_REFUSAL_TICK.get(p.getUUID());
        if (last != null) {
            long elapsed = now - last;
            if (elapsed >= 0L && elapsed < REFUSAL_COOLDOWN_TICKS) {
                return false;
            }
        }
        pruneExpired(LAST_REFUSAL_TICK, now, REFUSAL_COOLDOWN_TICKS);
        LAST_REFUSAL_TICK.put(p.getUUID(), now);
        return true;
    }

    private static void refuse(ServerPlayer p, String message) {
        if (!allowRefusal(p)) return;
        CommunityServer.say(p, capOverlay(message));
    }

    private static void refuseOverlay(ServerPlayer p, String message) {
        if (!allowRefusal(p)) return;
        notifyPlayer(p, message);
    }

    // ---- Text sanitization & normalization ----------------------------------------------------

    /**
     * Strips Minecraft formatting pairs (§.), stray §, ISO controls, Unicode FORMAT code points,
     * and Private Use Area glyphs (U+E000–U+F8FF).
     */
    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < input.length()) {
                    int next = input.codePointAt(i);
                    i += Character.charCount(next);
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
        String clean = sanitize(input);
        int count = clean.codePointCount(0, clean.length());
        if (count <= MAX_OVERLAY_CODE_POINTS) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, MAX_OVERLAY_CODE_POINTS));
    }

    static String normalizeName(String raw) {
        if (raw == null) return null;
        String clean = sanitize(raw).trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || clean.length() > MAX_NAME_LENGTH) return null;
        if (RESERVED_NAMES.contains(clean)) return null;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!valid) return null;
        }
        return clean;
    }

    private static void notifyPlayer(ServerPlayer p, String message) {
        if (p == null || p.isSpectator()) return;
        String clean = capOverlay(message);
        CommunityServer.say(p, clean);
        p.sendOverlayMessage(Component.literal(clean));
    }

    private static String shortDim(String dim) {
        if (dim == null || dim.isEmpty()) return "unknown";
        int colon = dim.indexOf(':');
        return colon >= 0 && colon + 1 < dim.length() ? dim.substring(colon + 1) : dim;
    }

    // ---- Versioned fail-closed NBT persistence ------------------------------------------------

    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get("format") instanceof IntTag formatTag) || formatTag.value() != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains("modes")) {
            if (!(saved.get("modes") instanceof CompoundTag modesTag)) return false;
            for (String modeKey : modesTag.keySet()) {
                if (!ALLOWED_MODE_KEYS.contains(modeKey)) return false;
                if (!(modesTag.get(modeKey) instanceof CompoundTag modeTag)) return false;
                if (!validateModeTag(modeTag)) return false;
            }
        }
        return true;
    }

    private static boolean validateModeTag(CompoundTag modeTag) {
        if (modeTag.contains("guide_enabled")) {
            if (!(modeTag.get("guide_enabled") instanceof ByteTag enabledTag)) return false;
            byte val = enabledTag.value();
            if (val != 0 && val != 1) return false;
        }
        if (modeTag.contains("active_guide")) {
            if (!(modeTag.get("active_guide") instanceof StringTag activeTag)) return false;
            String active = activeTag.value();
            if (!active.isEmpty() && !active.equals(normalizeName(active))) return false;
        }
        if (modeTag.contains("waypoints")) {
            if (!(modeTag.get("waypoints") instanceof CompoundTag wpMap)) return false;
            if (wpMap.size() > MAX_WAYPOINTS) return false;
            for (String key : wpMap.keySet()) {
                String norm = normalizeName(key);
                if (norm == null || !norm.equals(key)) return false;
                if (!(wpMap.get(key) instanceof CompoundTag entry)) return false;
                if (!validateWaypointTag(entry)) return false;
            }
        }
        return true;
    }

    private static boolean validateWaypointTag(CompoundTag entry) {
        if (!(entry.get("dim") instanceof StringTag dimTag)) return false;
        String dim = dimTag.value();
        if (dim.isEmpty() || Identifier.tryParse(dim) == null) return false;
        if (!(entry.get("x") instanceof IntTag xTag)) return false;
        if (!(entry.get("y") instanceof IntTag yTag)) return false;
        if (!(entry.get("z") instanceof IntTag zTag)) return false;
        int x = xTag.value();
        int y = yTag.value();
        int z = zTag.value();
        return x >= MIN_XZ && x <= MAX_XZ
            && y >= MIN_Y && y <= MAX_Y
            && z >= MIN_XZ && z <= MAX_XZ;
    }

    private static CompoundTag modeTagOrNull(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || !eligibleMode(mode) || !writable(p)) return null;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return null;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return null;
        if (!(saved.get("modes") instanceof CompoundTag modesTag)) return null;
        return modesTag.get(mode.name()) instanceof CompoundTag modeTag ? modeTag : null;
    }

    static Map<String, Waypoint> waypoints(ServerPlayer p, GameModes.Mode mode) {
        CompoundTag modeTag = modeTagOrNull(p, mode);
        if (modeTag == null || !(modeTag.get("waypoints") instanceof CompoundTag wpMap)) {
            return Map.of();
        }
        TreeMap<String, Waypoint> sorted = new TreeMap<>();
        for (String key : wpMap.keySet()) {
            if (!(wpMap.get(key) instanceof CompoundTag entry)) continue;
            String dim = entry.getStringOr("dim", "");
            int x = entry.getIntOr("x", 0);
            int y = entry.getIntOr("y", 0);
            int z = entry.getIntOr("z", 0);
            sorted.put(key, new Waypoint(key, dim, x, y, z));
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
    }

    static String activeGuide(ServerPlayer p, GameModes.Mode mode) {
        CompoundTag modeTag = modeTagOrNull(p, mode);
        if (modeTag == null) return "";
        return modeTag.getStringOr("active_guide", "");
    }

    static boolean isGuideEnabled(ServerPlayer p, GameModes.Mode mode) {
        CompoundTag modeTag = modeTagOrNull(p, mode);
        if (modeTag == null) return false;
        return modeTag.getBooleanOr("guide_enabled", false);
    }

    private static boolean mutateModeState(ServerPlayer p, GameModes.Mode mode, Consumer<CompoundTag> mutator) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !eligibleMode(mode) || !writable(p)) return false;
        CompoundTag root = GameModes.state(p);
        CompoundTag next = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        next.putInt("format", FORMAT_VERSION);
        CompoundTag modes = next.contains("modes") ? next.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        CompoundTag modeTag = modes.contains(mode.name()) ? modes.getCompoundOrEmpty(mode.name()).copy() : new CompoundTag();
        mutator.accept(modeTag);
        modes.put(mode.name(), modeTag);
        next.put("modes", modes);
        root.put(STATE_KEY, next);
        PlayerPersistence.save(p);
        return true;
    }

    private static boolean setGuideState(ServerPlayer p, GameModes.Mode mode, String targetName, boolean enabled) {
        String desiredTarget = targetName == null ? "" : targetName;
        if (activeGuide(p, mode).equals(desiredTarget) && isGuideEnabled(p, mode) == enabled) {
            return true;
        }
        return mutateModeState(p, mode, modeTag -> {
            modeTag.putString("active_guide", desiredTarget);
            modeTag.putBoolean("guide_enabled", enabled);
        });
    }

    private static boolean setGuideEnabledOnly(ServerPlayer p, GameModes.Mode mode, boolean enabled) {
        if (isGuideEnabled(p, mode) == enabled) {
            return true;
        }
        return mutateModeState(p, mode, modeTag -> modeTag.putBoolean("guide_enabled", enabled));
    }

    // ---- Chunk-safe spatial checks ------------------------------------------------------------

    private static boolean isChunkLoaded(ServerLevel level, int cx, int cz) {
        return level.getChunkSource().getChunkNow(cx, cz) != null;
    }

    private static boolean isPosLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && isChunkLoaded(level, pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static boolean spatialInteractAllowed(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return isPosLoaded(level, pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    private static boolean rayChunksLoaded(ServerLevel level, Vec3 start, Vec3 end) {
        double sx = Mth.lerp(-1.0E-7, start.x, end.x);
        double sz = Mth.lerp(-1.0E-7, start.z, end.z);
        double ex = Mth.lerp(-1.0E-7, end.x, start.x);
        double ez = Mth.lerp(-1.0E-7, end.z, start.z);
        int minCx = Math.min(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int maxCx = Math.max(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int minCz = Math.min(Mth.floor(sz), Mth.floor(ez)) >> 4;
        int maxCz = Math.max(Mth.floor(sz), Mth.floor(ez)) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!isChunkLoaded(level, cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static BindTarget findBindTarget(ServerPlayer p) {
        ServerLevel level = p.level();
        Vec3 start = p.getEyePosition();
        Vec3 end = start.add(p.getViewVector(1.0F).scale(BIND_REACH));
        if (rayChunksLoaded(level, start, end)) {
            BlockHitResult hit = level.clip(new ClipContext(
                start, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
            if (hit.getType() == HitResult.Type.BLOCK) {
                BlockPos pos = hit.getBlockPos();
                if (isPosLoaded(level, pos) && level.getBlockState(pos).is(Blocks.LODESTONE)) {
                    return spatialInteractAllowed(p, level, pos) ? new BindTarget(pos, true) : null;
                }
            }
        }
        BlockPos underfoot = p.blockPosition().below();
        if (isPosLoaded(level, underfoot) && level.getBlockState(underfoot).is(Blocks.LODESTONE)) {
            return spatialInteractAllowed(p, level, underfoot) ? new BindTarget(underfoot, true) : null;
        }
        BlockPos feet = p.blockPosition();
        if (spatialInteractAllowed(p, level, feet)) {
            return new BindTarget(feet, false);
        }
        return null;
    }

    // ---- Pure-math distance & cardinal guidance -----------------------------------------------

    static String formatGuideBar(ServerPlayer p) {
        if (p == null || !usable(p) || !writable(p)) return null;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode) || !isGuideEnabled(p, mode)) return null;
        String active = activeGuide(p, mode);
        if (active.isEmpty()) return null;
        Waypoint wp = waypoints(p, mode).get(active);
        if (wp == null) return null;
        return formatGuideLine(p, wp);
    }

    private static String cardinalBetween(double dx, double dz) {
        double worldAngle = Math.toDegrees(Math.atan2(dx, -dz));
        double bearing = (worldAngle + 360.0) % 360.0;
        return CARDINALS[(int) Math.round(bearing / 45.0) % 8];
    }

    private static String formatGuideLine(ServerPlayer p, Waypoint wp) {
        String name = sanitize(wp.name());
        String currentDim = p.level().dimension().identifier().toString();
        if (!currentDim.equals(wp.dimension())) {
            return capOverlay("Guide: " + name + " · other dim (" + shortDim(wp.dimension()) + ")");
        }
        double dx = (wp.x() + 0.5) - p.getX();
        double dy = wp.y() - p.getY();
        double dz = (wp.z() + 0.5) - p.getZ();
        double dist = Math.hypot(Math.hypot(dx, dz), dy);
        if (dist <= 3.0) {
            return capOverlay("Guide: " + name + " · ARRIVED");
        }
        String cardinal = cardinalBetween(dx, dz);
        long distRounded = Math.round(dist);
        long dyRounded = Math.round(dy);
        String vertical = dyRounded == 0L ? "level" : (dyRounded > 0L ? "+" + dyRounded + "y" : dyRounded + "y");
        return capOverlay("Guide: " + name + " · " + distRounded + "m " + cardinal + " · " + vertical);
    }

    private static String formatShortOffset(ServerPlayer p, Waypoint wp) {
        String currentDim = p.level().dimension().identifier().toString();
        if (!currentDim.equals(wp.dimension())) {
            return "[other dim: " + shortDim(wp.dimension()) + "]";
        }
        double dx = (wp.x() + 0.5) - p.getX();
        double dy = wp.y() - p.getY();
        double dz = (wp.z() + 0.5) - p.getZ();
        double dist = Math.hypot(Math.hypot(dx, dz), dy);
        if (dist <= 3.0) return "ARRIVED";
        return Math.round(dist) + "m " + cardinalBetween(dx, dz);
    }

    static void tickServer(MinecraftServer server) {
        if (server == null) return;
        long tick = server.overworld().getGameTime();
        boolean sendGuides = (tick % GUIDE_INTERVAL_TICKS) == 0L;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            if (p.containerMenu instanceof Handler handler && !handler.stillValid(p)) {
                p.closeContainer();
            }
            if (!sendGuides) continue;
            UUID id = p.getUUID();
            if (!usable(p) || !writable(p) || !InfinityJourney.emptyScreen(p)) {
                LAST_GUIDE_TEXT.remove(id);
                continue;
            }
            GameModes.Mode mode = safeMode(p);
            if (!eligibleMode(mode) || !isGuideEnabled(p, mode)) {
                LAST_GUIDE_TEXT.remove(id);
                continue;
            }
            String bar = formatGuideBar(p);
            if (bar == null || bar.isEmpty()) {
                LAST_GUIDE_TEXT.remove(id);
                continue;
            }
            LastGuide last = LAST_GUIDE_TEXT.get(id);
            long elapsed = last == null ? GUIDE_REFRESH_TICKS : (tick - last.sentTick());
            if (last == null || !bar.equals(last.text()) || elapsed < 0L || elapsed >= GUIDE_REFRESH_TICKS) {
                p.sendOverlayMessage(Component.literal(bar));
                LAST_GUIDE_TEXT.put(id, new LastGuide(bar, tick));
            }
        }
    }

    // ---- Guarded precondition helpers ---------------------------------------------------------

    private static boolean checkBaseAccess(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return false;
        if (!usable(p)) {
            refuse(p, "Waystone Compass is only available in Survival, Hardcore, or Creative in that mode's world.");
            return false;
        }
        if (!writable(p)) {
            refuse(p, "Saved Waystone Compass data uses an unsupported format and was preserved untouched.");
            return false;
        }
        return true;
    }

    private static boolean checkMutableAccess(ServerPlayer p, String actionLabel) {
        if (!checkBaseAccess(p)) return false;
        if (!InfinityJourney.emptyScreen(p)) {
            refuse(p, "Close your current screen and empty your cursor before " + actionLabel + ".");
            return false;
        }
        return true;
    }

    // ---- Command handlers ---------------------------------------------------------------------

    static int showHelp(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        CommunityServer.say(p, sanitize(
            "Waystone Compass (wayfinding only, no teleport — use /home to teleport): "
                + "/waystone (menu), /waystone status, /waystone list, "
                + "/waystone bind <name> (Lodestone within 5 blocks or your position), "
                + "/waystone guide <name|on|off|status>, "
                + "/waystone attune <name> (holds plain compass in main hand), "
                + "/waystone remove <name>. Max " + MAX_WAYPOINTS + " waypoints per mode."));
        return 1;
    }

    static int statusCommand(ServerPlayer p) {
        if (!checkBaseAccess(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        Map<String, Waypoint> map = waypoints(p, mode);
        String active = activeGuide(p, mode);
        boolean enabled = isGuideEnabled(p, mode);
        Waypoint wp = active.isEmpty() ? null : map.get(active);
        String guidePart;
        if (enabled && wp != null) {
            guidePart = "Guide ON (" + formatGuideLine(p, wp) + ")";
        } else if (!active.isEmpty()) {
            guidePart = "Guide OFF (target: " + active + ")";
        } else {
            guidePart = "Guide OFF";
        }
        CommunityServer.say(p, sanitize(
            "Waystone Compass [" + mode.name() + "] · Bound: " + map.size() + "/" + MAX_WAYPOINTS + " · " + guidePart));
        return 1;
    }

    static int guideStatusCommand(ServerPlayer p) {
        if (!checkBaseAccess(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        String active = activeGuide(p, mode);
        boolean enabled = isGuideEnabled(p, mode);
        if (active.isEmpty()) {
            CommunityServer.say(p, "Waystone guide: OFF (no target set). Use /waystone guide <name>.");
            return 1;
        }
        Waypoint wp = waypoints(p, mode).get(active);
        if (wp == null) {
            CommunityServer.say(p, sanitize("Waystone guide: " + (enabled ? "ON" : "OFF")
                + " (saved target '" + active + "' not found in " + mode.name() + ")."));
            return 1;
        }
        CommunityServer.say(p, sanitize("Waystone guide: " + (enabled ? "ON" : "OFF") + " · " + formatGuideLine(p, wp)));
        return 1;
    }

    static int bindCommand(ServerPlayer p, String rawName) {
        if (!checkMutableAccess(p, "binding a waypoint")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        String name = normalizeName(rawName);
        if (name == null) {
            refuse(p, "Invalid waypoint name. Use 1-" + MAX_NAME_LENGTH + " chars from [a-z0-9_-]; on/off/status/none are reserved.");
            return 0;
        }
        Map<String, Waypoint> existing = waypoints(p, mode);
        if (!existing.containsKey(name) && existing.size() >= MAX_WAYPOINTS) {
            refuse(p, "Waypoint limit reached (" + MAX_WAYPOINTS + "/" + MAX_WAYPOINTS + ") in " + mode.name()
                + ". Remove one with /waystone remove <name> first.");
            return 0;
        }
        BindTarget target = findBindTarget(p);
        if (target == null) {
            refuse(p, "Stand in a loaded, permitted location or look at a Lodestone within " + (int) BIND_REACH + " blocks.");
            return 0;
        }
        String dim = p.level().dimension().identifier().toString();
        if (dim.isEmpty() || Identifier.tryParse(dim) == null) {
            refuse(p, "This dimension cannot be saved as a waypoint.");
            return 0;
        }
        BlockPos pos = target.pos();
        if (pos.getX() < MIN_XZ || pos.getX() > MAX_XZ
            || pos.getY() < MIN_Y || pos.getY() > MAX_Y
            || pos.getZ() < MIN_XZ || pos.getZ() > MAX_XZ) {
            refuse(p, "Those coordinates are outside the allowed waypoint range.");
            return 0;
        }
        Waypoint prev = existing.get(name);
        if (prev != null && prev.dimension().equals(dim)
            && prev.x() == pos.getX() && prev.y() == pos.getY() && prev.z() == pos.getZ()) {
            notifyPlayer(p, "Waypoint '" + name + "' is already bound to "
                + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + " (" + shortDim(dim) + ").");
            return 1;
        }
        boolean replaced = prev != null;
        boolean saved = mutateModeState(p, mode, modeTag -> {
            CompoundTag wpMap = modeTag.contains("waypoints") ? modeTag.getCompoundOrEmpty("waypoints").copy() : new CompoundTag();
            CompoundTag entry = new CompoundTag();
            entry.putString("dim", dim);
            entry.putInt("x", pos.getX());
            entry.putInt("y", pos.getY());
            entry.putInt("z", pos.getZ());
            wpMap.put(name, entry);
            modeTag.put("waypoints", wpMap);
        });
        if (!saved) {
            refuse(p, "Saved Waystone Compass data could not be updated; existing data was preserved.");
            return 0;
        }
        if (target.isLodestone()) {
            p.level().playSound(null, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
                SoundEvents.LODESTONE_COMPASS_LOCK, SoundSource.PLAYERS, 0.85F, 1.0F);
        }
        String kind = target.isLodestone() ? "Lodestone waypoint" : "waypoint";
        notifyPlayer(p, (replaced ? "Updated " : "Bound ") + kind + " '" + name + "' at "
            + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + " (" + shortDim(dim) + ").");
        return 1;
    }

    static int listCommand(ServerPlayer p) {
        if (!checkBaseAccess(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        Map<String, Waypoint> map = waypoints(p, mode);
        if (map.isEmpty()) {
            CommunityServer.say(p, "No waypoints bound in " + mode.name() + ". Use /waystone bind <name>.");
            return 1;
        }
        String active = activeGuide(p, mode);
        boolean enabled = isGuideEnabled(p, mode);
        StringBuilder sb = new StringBuilder();
        sb.append("Waypoints [").append(mode.name()).append(" ").append(map.size()).append("/").append(MAX_WAYPOINTS).append("]: ");
        boolean first = true;
        for (Waypoint wp : map.values()) {
            if (!first) sb.append(" | ");
            first = false;
            sb.append(wp.name());
            if (enabled && wp.name().equals(active)) sb.append(" [GUIDE ON]");
            sb.append(" (").append(wp.x()).append(", ").append(wp.y()).append(", ").append(wp.z())
                .append(" · ").append(formatShortOffset(p, wp)).append(")");
        }
        CommunityServer.say(p, sanitize(sb.toString()));
        return 1;
    }

    static int guideOnCommand(ServerPlayer p) {
        if (!checkMutableAccess(p, "enabling your compass guide")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        String active = activeGuide(p, mode);
        if (active.isEmpty()) {
            refuse(p, "No guide target selected yet. Use /waystone guide <name>.");
            return 0;
        }
        Waypoint wp = waypoints(p, mode).get(active);
        if (wp == null) {
            refuse(p, "Saved guide target '" + active + "' not found in " + mode.name() + ". Use /waystone guide <name>.");
            return 0;
        }
        boolean alreadyOn = isGuideEnabled(p, mode);
        if (!alreadyOn && !setGuideEnabledOnly(p, mode, true)) {
            refuse(p, "Saved Waystone Compass data could not be updated; existing data was preserved.");
            return 0;
        }
        String bar = formatGuideLine(p, wp);
        CommunityServer.say(p, capOverlay((alreadyOn ? "Guide already ON · " : "Guide ON · ") + bar));
        p.sendOverlayMessage(Component.literal(bar));
        LAST_GUIDE_TEXT.put(p.getUUID(), new LastGuide(bar, gameTime(p)));
        return 1;
    }

    static int guideOffCommand(ServerPlayer p) {
        if (!checkMutableAccess(p, "disabling your compass guide")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        boolean alreadyOff = !isGuideEnabled(p, mode);
        if (!alreadyOff && !setGuideEnabledOnly(p, mode, false)) {
            refuse(p, "Saved Waystone Compass data could not be updated; existing data was preserved.");
            return 0;
        }
        LAST_GUIDE_TEXT.remove(p.getUUID());
        notifyPlayer(p, alreadyOff ? "Guide already OFF." : "Guide OFF.");
        return 1;
    }

    static int guideCommand(ServerPlayer p, String rawTarget) {
        if (!checkMutableAccess(p, "changing your compass guide")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        String name = normalizeName(rawTarget);
        if (name == null) {
            refuse(p, "Specify a valid waypoint name, 'on', 'off', or 'status'.");
            return 0;
        }
        Waypoint wp = waypoints(p, mode).get(name);
        if (wp == null) {
            refuse(p, "Waypoint '" + name + "' not found in " + mode.name() + ".");
            return 0;
        }
        boolean alreadySet = isGuideEnabled(p, mode) && name.equals(activeGuide(p, mode));
        if (!alreadySet && !setGuideState(p, mode, name, true)) {
            refuse(p, "Saved Waystone Compass data could not be updated; existing data was preserved.");
            return 0;
        }
        String bar = formatGuideLine(p, wp);
        CommunityServer.say(p, capOverlay((alreadySet ? "Guide already ON · " : "Guide ON · ") + bar));
        p.sendOverlayMessage(Component.literal(bar));
        LAST_GUIDE_TEXT.put(p.getUUID(), new LastGuide(bar, gameTime(p)));
        return 1;
    }

    static int attuneCommand(ServerPlayer p, String rawName) {
        if (!checkMutableAccess(p, "attuning a compass")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        String name = normalizeName(rawName);
        if (name == null) {
            refuse(p, "Invalid waypoint name.");
            return 0;
        }
        String result = attuneInternal(p, mode, name);
        if (result == null) return 0;
        notifyPlayer(p, result);
        return 1;
    }

    /**
     * Explicit opt-in attunement of a single plain main-hand compass to a same-dimension waypoint.
     * Uses tracked=false so Minecraft never clears the pointer when chunks are unloaded or no
     * physical Lodestone exists. Never loads chunks. Returns success message or null on refusal.
     */
    private static String attuneInternal(ServerPlayer p, GameModes.Mode mode, String name) {
        Waypoint wp = waypoints(p, mode).get(name);
        if (wp == null) {
            refuse(p, "Waypoint '" + name + "' not found in " + mode.name() + ".");
            return null;
        }
        String currentDim = p.level().dimension().identifier().toString();
        if (!currentDim.equals(wp.dimension())) {
            refuse(p, "Waypoint '" + name + "' is in " + shortDim(wp.dimension())
                + " — cross-dimension compass attunement is disabled.");
            return null;
        }
        ItemStack held = p.getMainHandItem();
        if (!held.is(Items.COMPASS) || held.getCount() != 1) {
            refuse(p, "Hold a single plain compass in your main hand to attune it.");
            return null;
        }
        if (ServerMenu.isNavigator(held)
            || CreativeGearPicker.isPicker(held)
            || held.get(DataComponents.CUSTOM_DATA) != null
            || Convergence.custom(held)) {
            refuse(p, "Cannot attune a special or custom compass. Hold a plain vanilla compass.");
            return null;
        }
        LodestoneTracker tracker = new LodestoneTracker(
            Optional.of(GlobalPos.of(p.level().dimension(), wp.pos())), false);
        ItemLore lore = new ItemLore(List.of(
            Component.literal(sanitize("Waypoint: " + wp.name() + " (" + mode.name() + ")")),
            Component.literal(sanitize("Coords: " + wp.x() + ", " + wp.y() + ", " + wp.z())),
            Component.literal("Wayfinding pointer only (no teleport)")));
        if (tracker.equals(held.get(DataComponents.LODESTONE_TRACKER))
            && lore.equals(held.get(DataComponents.LORE))) {
            return "Compass already attuned to '" + wp.name() + "' (" + wp.x() + ", " + wp.y() + ", " + wp.z() + ").";
        }
        held.set(DataComponents.LODESTONE_TRACKER, tracker);
        held.set(DataComponents.LORE, lore);
        p.inventoryMenu.sendAllDataToRemote();
        PlayerPersistence.save(p);
        p.level().playSound(null, p.getX(), p.getY(), p.getZ(),
            SoundEvents.LODESTONE_COMPASS_LOCK, SoundSource.PLAYERS, 0.85F, 1.0F);
        return "Attuned compass to '" + wp.name() + "' (" + wp.x() + ", " + wp.y() + ", " + wp.z() + ").";
    }

    static int removeCommand(ServerPlayer p, String rawName) {
        if (!checkMutableAccess(p, "removing a waypoint")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        String name = normalizeName(rawName);
        if (name == null) {
            refuse(p, "Invalid waypoint name.");
            return 0;
        }
        Map<String, Waypoint> existing = waypoints(p, mode);
        if (!existing.containsKey(name)) {
            refuse(p, "Waypoint '" + name + "' not found in " + mode.name() + ".");
            return 0;
        }
        boolean clearingGuide = name.equals(activeGuide(p, mode));
        boolean saved = mutateModeState(p, mode, modeTag -> {
            CompoundTag wpMap = modeTag.contains("waypoints") ? modeTag.getCompoundOrEmpty("waypoints").copy() : new CompoundTag();
            wpMap.remove(name);
            modeTag.put("waypoints", wpMap);
            if (clearingGuide) {
                modeTag.putString("active_guide", "");
                modeTag.putBoolean("guide_enabled", false);
            }
        });
        if (!saved) {
            refuse(p, "Saved Waystone Compass data could not be updated; existing data was preserved.");
            return 0;
        }
        if (clearingGuide) {
            LAST_GUIDE_TEXT.remove(p.getUUID());
        }
        notifyPlayer(p, "Removed waypoint '" + name + "' from " + mode.name() + ".");
        return 1;
    }

    // ---- Guarded 27-slot Chest Menu -----------------------------------------------------------

    static int openMenu(ServerPlayer p) {
        if (!checkMutableAccess(p, "opening the Waystone Compass")) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        SimpleContainer chest = new SimpleContainer(MENU_SIZE);
        populateView(chest, p, mode);
        p.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new Handler(sync, inventory, chest, p, mode),
            Component.literal("Waystone Compass")
        ));
        return p.containerMenu instanceof Handler ? 1 : 0;
    }

    private static void setIcon(SimpleContainer view, int slot, Item item, boolean glint, String name, String... lore) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(sanitize(name)));
        stack.set(DataComponents.LORE, new ItemLore(
            Arrays.stream(lore).map(WaystoneCompass::sanitize).map(Component::literal).map(c -> (Component) c).toList()));
        if (glint) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        view.setItem(slot, stack);
    }

    private static void populateView(SimpleContainer view, ServerPlayer p, GameModes.Mode mode) {
        for (int i = 0; i < view.getContainerSize(); i++) {
            view.setItem(i, ItemStack.EMPTY);
        }
        Map<String, Waypoint> map = waypoints(p, mode);
        String active = activeGuide(p, mode);
        boolean guideOn = isGuideEnabled(p, mode);

        int slot = 0;
        for (Waypoint wp : map.values()) {
            if (slot >= MAX_WAYPOINTS) break;
            boolean isActive = guideOn && wp.name().equals(active);
            setIcon(view, slot, Items.LODESTONE, isActive,
                (isActive ? "[GUIDE ON] " : "") + wp.name(),
                "Dim: " + wp.dimension(),
                "Coords: " + wp.x() + ", " + wp.y() + ", " + wp.z(),
                "Offset: " + formatShortOffset(p, wp),
                isActive ? "Click: Turn guide OFF" : "Click: Track on guide bar",
                "Bedrock: /waystone guide " + wp.name());
            slot++;
        }

        if (!active.isEmpty() && guideOn) {
            setIcon(view, GUIDE_SLOT, Items.MAP, true,
                "Guide: ON (" + active + ")",
                "Click to turn the live guide OFF.",
                "Bedrock: /waystone guide off");
        } else if (!active.isEmpty()) {
            setIcon(view, GUIDE_SLOT, Items.MAP, false,
                "Guide: OFF (" + active + ")",
                "Click to turn the live guide ON.",
                "Bedrock: /waystone guide on");
        } else {
            setIcon(view, GUIDE_SLOT, Items.MAP, false,
                "Guide: OFF",
                "Click a waypoint to track it on your bar.",
                "Bedrock: /waystone guide <name>");
        }

        setIcon(view, ATTUNE_SLOT, Items.COMPASS, !active.isEmpty() && guideOn,
            "Attune Held Compass",
            active.isEmpty() ? "Select a waypoint first." : "Target: " + active,
            "Hold 1 plain compass in main hand.",
            "Wayfinding pointer only (no teleport).",
            "Bedrock: /waystone attune <name>");

        setIcon(view, BIND_HINT_SLOT, Items.LODESTONE, false,
            "Bind / Remove Waypoints",
            "Bind: /waystone bind <name>",
            "Remove: /waystone remove <name>",
            "Up to " + MAX_WAYPOINTS + " waypoints per mode.");

        setIcon(view, SUMMARY_SLOT, Items.BOOK, false,
            "Waystone Compass (" + mode.name() + ")",
            "Bound: " + map.size() + "/" + MAX_WAYPOINTS,
            "Guide: " + (guideOn && !active.isEmpty() ? "ON (" + active + ")" : "OFF"),
            "Wayfinding only (use /home to teleport).",
            "Commands: /waystone help");

        setIcon(view, CLOSE_SLOT, Items.BARRIER, false, "Close");
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final SimpleContainer chest;
        String notice = "";

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner, GameModes.Mode mode) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.chest = chest;
        }

        private void refreshView() {
            populateView(chest, owner, mode);
        }

        @Override public boolean stillValid(Player p) {
            return p == owner
                && owner.connection == connection
                && owner.containerMenu == this
                && usable(owner)
                && writable(owner)
                && owner.level() == world
                && safeMode(owner) == mode;
        }

        @Override public ItemStack quickMoveStack(Player p, int slot) {
            return ItemStack.EMPTY;
        }

        @Override public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override public void clicked(int slot, int button, ContainerInput action, Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this) return;
            if (!stillValid(p)) {
                owner.closeContainer();
                return;
            }
            if ((action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button < 0 || button > 1
                || !getCarried().isEmpty()
                || slot < 0 || slot >= MENU_SIZE) {
                sendAllDataToRemote();
                return;
            }
            if (slot == CLOSE_SLOT) {
                owner.closeContainer();
                return;
            }
            if (slot == GUIDE_SLOT) {
                String active = activeGuide(owner, mode);
                boolean guideOn = isGuideEnabled(owner, mode);
                if (guideOn) {
                    if (setGuideEnabledOnly(owner, mode, false)) {
                        LAST_GUIDE_TEXT.remove(owner.getUUID());
                        notice = "Guide OFF.";
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                } else if (!active.isEmpty() && waypoints(owner, mode).containsKey(active)) {
                    if (setGuideEnabledOnly(owner, mode, true)) {
                        Waypoint wp = waypoints(owner, mode).get(active);
                        String bar = formatGuideLine(owner, wp);
                        notice = bar;
                        LAST_GUIDE_TEXT.put(owner.getUUID(), new LastGuide(bar, gameTime(owner)));
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                } else {
                    notice = active.isEmpty()
                        ? "Guide OFF. Click a waypoint to track it."
                        : "Guide OFF (target '" + active + "' not found).";
                }
                owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == ATTUNE_SLOT) {
                String active = activeGuide(owner, mode);
                if (active.isEmpty()) {
                    notice = "Select a waypoint first before attuning your compass.";
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                String result = attuneInternal(owner, mode, active);
                if (result != null) {
                    notice = result;
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                } else {
                    notice = "Could not attune compass (hold 1 plain compass, same dim).";
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == BIND_HINT_SLOT) {
                notice = "Use /waystone bind <name> or /waystone remove <name>.";
                owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == SUMMARY_SLOT) {
                int count = waypoints(owner, mode).size();
                boolean guideOn = isGuideEnabled(owner, mode) && !activeGuide(owner, mode).isEmpty();
                notice = mode.name() + ": " + count + "/" + MAX_WAYPOINTS + " · Guide " + (guideOn ? "ON" : "OFF");
                owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot >= 0 && slot < MAX_WAYPOINTS) {
                List<Waypoint> list = new ArrayList<>(waypoints(owner, mode).values());
                if (slot >= list.size()) {
                    sendAllDataToRemote();
                    return;
                }
                Waypoint wp = list.get(slot);
                String active = activeGuide(owner, mode);
                boolean guideOn = isGuideEnabled(owner, mode);
                if (guideOn && wp.name().equals(active)) {
                    if (setGuideEnabledOnly(owner, mode, false)) {
                        LAST_GUIDE_TEXT.remove(owner.getUUID());
                        notice = "Guide OFF.";
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                } else {
                    if (setGuideState(owner, mode, wp.name(), true)) {
                        String bar = formatGuideLine(owner, wp);
                        notice = bar;
                        LAST_GUIDE_TEXT.put(owner.getUUID(), new LastGuide(bar, gameTime(owner)));
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            sendAllDataToRemote();
        }
    }
}
