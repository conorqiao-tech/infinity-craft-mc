package dev.convergence;

import net.minecraft.commands.arguments.StringArgument;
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
import java.util.Objects;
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
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponentPatch;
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
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.BlockGetter;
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
    static final long MENU_MUTATION_DEBOUNCE_TICKS = 10L;
    static final int GUIDE_INTERVAL_TICKS = 20;
    static final long OVERLAY_YIELD_TICKS = 40L;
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

    private enum BindFailure { NONE, UNLOADED_RAY, BORDER_OR_BOUNDS, PROTECTED_AREA }
    private record BindTarget(BlockPos pos, boolean isLodestone, BindFailure failure) {}
    private record LastGuide(String text, long sentTick) {}
    private record AttuneResult(boolean ok, String message, boolean changed) {}

    private static final int MIN_XZ = -30_000_000;
    private static final int MAX_XZ = 29_999_999;
    private static final int MIN_Y = -2048;
    private static final int MAX_Y = 2047;
    private static final int PRUNE_THRESHOLD = 128;
    static final long GUIDE_REFRESH_TICKS = 30L;

    private static final Set<String> ALLOWED_SAVED_KEYS = Set.of("format", "modes");
    private static final Set<String> ALLOWED_MODE_KEYS = Set.of("SURVIVAL", "HARDCORE", "CREATIVE");
    private static final Set<String> ALLOWED_MODE_TAG_KEYS = Set.of("guide_enabled", "active_guide", "waypoints");
    private static final Set<String> ALLOWED_WAYPOINT_KEYS = Set.of("dim", "x", "y", "z");
    private static final Set<String> RESERVED_NAMES = Set.of("on", "off", "status", "none");
    private static final String[] CARDINALS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new HashMap<>();
    private static final Map<UUID, Long> LAST_MENU_MUTATION_TICK = new HashMap<>();
    private static final Map<UUID, LastGuide> LAST_GUIDE_TEXT = new HashMap<>();
    private static final Map<UUID, Long> OVERLAY_YIELD_UNTIL = new HashMap<>();

    private WaystoneCompass() {}

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(WaystoneCompass::tickServer);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            UUID id = player.getUUID();
            ServerPlayer active = server.getPlayerList().getPlayer(id);
            if (active != null && active != player) return;
            LAST_GUIDE_TEXT.remove(id);
            OVERLAY_YIELD_UNTIL.remove(id);
            LAST_MENU_MUTATION_TICK.remove(id);
            long now = server.overworld().getGameTime();
            pruneExpiredAlways(LAST_REFUSAL_TICK, now, REFUSAL_COOLDOWN_TICKS);
            pruneExpiredAlways(LAST_MENU_MUTATION_TICK, now, MENU_MUTATION_DEBOUNCE_TICKS);
            pruneExpiredYields(now);
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            LAST_REFUSAL_TICK.clear();
            LAST_MENU_MUTATION_TICK.clear();
            LAST_GUIDE_TEXT.clear();
            OVERLAY_YIELD_UNTIL.clear();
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
                    .then(Commands.argument("name", StringArgument.string())
                        .executes(ctx -> bindCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "name")))))
                .then(Commands.literal("guide")
                    .executes(ctx -> guideStatusCommand(ctx.getSource().getPlayerOrException()))
                    .then(Commands.literal("on")
                        .executes(ctx -> guideOnCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.literal("off")
                        .executes(ctx -> guideOffCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.literal("status")
                        .executes(ctx -> guideStatusCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.argument("name", StringArgument.string())
                        .suggests(SuggestionProviders.serverOnly(WaystoneCompass::suggestWaypoints))
                        .executes(ctx -> guideCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "name")))))
                .then(Commands.literal("attune")
                    .then(Commands.argument("name", StringArgument.string())
                        .suggests(SuggestionProviders.serverOnly(WaystoneCompass::suggestWaypoints))
                        .executes(ctx -> attuneCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "name")))))
                .then(Commands.literal("remove")
                    .then(Commands.argument("name", StringArgument.string())
                        .suggests(SuggestionProviders.serverOnly(WaystoneCompass::suggestWaypoints))
                        .executes(ctx -> removeCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "name")))))
        ));
    }

    private static CompletableFuture<Suggestions> suggestWaypoints(
        MinecraftServer server,
        CommandContext<? extends SuggestionContext> ctx,
        SuggestionsBuilder builder
    ) {
        if (ctx.getSource().entity() instanceof ServerPlayer p && usable(p) && writable(p)) {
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
            && p.connection.isAcceptingMessages()
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        CompoundTag state = GameModes.state(p);
        if (state.contains("active") && !(state.get("active") instanceof StringTag)) {
            return null;
        }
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
            case HARDCORE -> {
                Identifier id = level.dimension().identifier();
                yield "convergence".equals(id.getNamespace()) && "hardcore".equals(id.getPath());
            }
            case CREATIVE -> {
                Identifier id = level.dimension().identifier();
                yield "convergence".equals(id.getNamespace()) && "creative".equals(id.getPath());
            }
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
        LAST_MENU_MUTATION_TICK.remove(playerId);
        LAST_GUIDE_TEXT.remove(playerId);
        OVERLAY_YIELD_UNTIL.remove(playerId);
    }

    static String lastSentGuideText(UUID playerId) {
        if (playerId == null) return null;
        LastGuide last = LAST_GUIDE_TEXT.get(playerId);
        return last == null ? null : last.text();
    }

    private static void pruneExpired(Map<UUID, Long> map, long now, long duration) {
        if (map.size() < PRUNE_THRESHOLD) return;
        pruneExpiredAlways(map, now, duration);
    }

    private static void pruneExpiredAlways(Map<UUID, Long> map, long now, long duration) {
        map.values().removeIf(last -> last == null || (now - last) < 0L || (now - last) >= duration);
    }

    private static void pruneExpiredYields(long now) {
        OVERLAY_YIELD_UNTIL.values().removeIf(until -> until == null || (now - until) >= 0L);
    }

    static void yieldGuide(ServerPlayer p, int ticks) {
        if (p == null || ticks <= 0 || !isCurrentPlayer(p)) return;
        long now = gameTime(p);
        if (OVERLAY_YIELD_UNTIL.size() >= PRUNE_THRESHOLD) {
            pruneExpiredYields(now);
        }
        OVERLAY_YIELD_UNTIL.merge(p.getUUID(), now + ticks, Math::max);
    }

    static boolean isGuideActive(ServerPlayer p) {
        if (p == null || !usable(p) || !InfinityJourney.emptyScreen(p)) return false;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return false;
        CompoundTag root = GameModes.state(p);
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get("format") instanceof IntTag fmt) || fmt.value() != FORMAT_VERSION) return false;
        if (!(saved.get("modes") instanceof CompoundTag modes)) return false;
        if (!(modes.get(mode.name()) instanceof CompoundTag modeTag)) return false;
        if (!(modeTag.get("guide_enabled") instanceof ByteTag enabledTag) || enabledTag.value() != 1) return false;
        if (!(modeTag.get("active_guide") instanceof StringTag activeTag)) return false;
        String active = activeTag.value();
        if (active.isEmpty()) return false;
        if (!(modeTag.get("waypoints") instanceof CompoundTag wpMap) || !wpMap.contains(active)) return false;
        return VALIDATOR.get().validateSaved(saved);
    }

    private static void markTransientOverlay(ServerPlayer p) {
        if (p == null) return;
        yieldGuide(p, (int) OVERLAY_YIELD_TICKS);
        QuickHudPanel.yieldHudOnly(p, QuickHudPanel.YIELD_TICKS);
    }

    static boolean isGuideYielding(ServerPlayer p) {
        if (p == null) return false;
        if (ConcertStage.current(p) != null) return true;
        UUID id = p.getUUID();
        if (WorldInspect.isEnabled(p) && (WorldInspect.hasCachedNotice(id) || WorldInspect.inspectTarget(p) != null)) {
            return true;
        }
        Long yieldUntil = OVERLAY_YIELD_UNTIL.get(id);
        if (yieldUntil != null) {
            if ((yieldUntil - gameTime(p)) > 0L) {
                return true;
            }
            OVERLAY_YIELD_UNTIL.remove(id);
        }
        return false;
    }

    private static boolean allowMenuMutation(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return false;
        long now = gameTime(p);
        Long last = LAST_MENU_MUTATION_TICK.get(p.getUUID());
        if (last != null) {
            long elapsed = now - last;
            if (elapsed >= 0L && elapsed < MENU_MUTATION_DEBOUNCE_TICKS) {
                return false;
            }
        }
        return true;
    }

    private static void recordMenuMutation(ServerPlayer p) {
        if (p == null) return;
        long now = gameTime(p);
        pruneExpired(LAST_MENU_MUTATION_TICK, now, MENU_MUTATION_DEBOUNCE_TICKS);
        LAST_MENU_MUTATION_TICK.put(p.getUUID(), now);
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
        CommunityServer.say(p, sanitize(message));
        markTransientOverlay(p);
        p.sendOverlayMessage(Component.literal(capOverlay(message)));
    }

    private static String shortDim(String dim) {
        if (dim == null || dim.isEmpty()) return "unknown";
        int colon = dim.indexOf(':');
        return colon >= 0 && colon + 1 < dim.length() ? dim.substring(colon + 1) : dim;
    }

    // ---- Versioned fail-closed NBT persistence ------------------------------------------------

    static boolean isNormalizedName(String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_NAME_LENGTH) return false;
        if (RESERVED_NAMES.contains(s)) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!valid) return false;
        }
        return true;
    }

    static boolean isCanonicalIdentifier(String dim) {
        if (dim == null || dim.length() < 3) return false;
        int colon = dim.indexOf(':');
        if (colon <= 0 || colon >= dim.length() - 1) return false;
        for (int i = 0; i < colon; i++) {
            char c = dim.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
            if (!valid) return false;
        }
        for (int i = colon + 1; i < dim.length(); i++) {
            char c = dim.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '/' || c == '-';
            if (!valid) return false;
        }
        return true;
    }

    /** Zero-allocation validator reusing pre-allocated BiConsumers with CompoundTag.forEach. */
    private static final class FastValidator {
        boolean rootOk;
        boolean hasFormat;
        CompoundTag modesTag;
        boolean modesOk;
        boolean modeOk;
        boolean modeEnabled;
        String modeActive;
        CompoundTag modeWpMap;
        boolean wpOk;
        boolean entryOk;

        final java.util.function.BiConsumer<String, net.minecraft.nbt.Tag> checkRoot = (key, tag) -> {
            if (!rootOk) return;
            if ("format".equals(key)) {
                if (tag instanceof IntTag formatTag && formatTag.value() == FORMAT_VERSION) {
                    hasFormat = true;
                } else {
                    rootOk = false;
                }
            } else if ("modes".equals(key)) {
                if (tag instanceof CompoundTag mt) {
                    modesTag = mt;
                } else {
                    rootOk = false;
                }
            } else {
                rootOk = false;
            }
        };

        final java.util.function.BiConsumer<String, net.minecraft.nbt.Tag> checkModes = (modeKey, tag) -> {
            if (!modesOk) return;
            if (!ALLOWED_MODE_KEYS.contains(modeKey) || !(tag instanceof CompoundTag modeTag) || !validateMode(modeTag)) {
                modesOk = false;
            }
        };

        final java.util.function.BiConsumer<String, net.minecraft.nbt.Tag> checkModeTag = (key, tag) -> {
            if (!modeOk) return;
            if ("guide_enabled".equals(key)) {
                if (tag instanceof ByteTag b && (b.value() == 0 || b.value() == 1)) {
                    modeEnabled = b.value() == 1;
                } else {
                    modeOk = false;
                }
            } else if ("active_guide".equals(key)) {
                if (tag instanceof StringTag s) {
                    String active = s.value();
                    if (active.isEmpty() || isNormalizedName(active)) {
                        modeActive = active;
                    } else {
                        modeOk = false;
                    }
                } else {
                    modeOk = false;
                }
            } else if ("waypoints".equals(key)) {
                if (tag instanceof CompoundTag wp && wp.size() <= MAX_WAYPOINTS) {
                    modeWpMap = wp;
                } else {
                    modeOk = false;
                }
            } else {
                modeOk = false;
            }
        };

        final java.util.function.BiConsumer<String, net.minecraft.nbt.Tag> checkWaypoints = (key, tag) -> {
            if (!wpOk) return;
            if (!isNormalizedName(key) || !(tag instanceof CompoundTag entry) || !validateEntry(entry)) {
                wpOk = false;
            }
        };

        final java.util.function.BiConsumer<String, net.minecraft.nbt.Tag> checkEntry = (key, tag) -> {
            if (!entryOk) return;
            if ("dim".equals(key)) {
                if (!(tag instanceof StringTag s) || !isCanonicalIdentifier(s.value())) {
                    entryOk = false;
                }
            } else if ("x".equals(key) || "z".equals(key)) {
                if (!(tag instanceof IntTag i) || i.value() < MIN_XZ || i.value() > MAX_XZ) {
                    entryOk = false;
                }
            } else if ("y".equals(key)) {
                if (!(tag instanceof IntTag i) || i.value() < MIN_Y || i.value() > MAX_Y) {
                    entryOk = false;
                }
            } else {
                entryOk = false;
            }
        };

        boolean validateSaved(CompoundTag saved) {
            rootOk = true;
            hasFormat = false;
            modesTag = null;
            saved.forEach(checkRoot);
            if (!rootOk || !hasFormat) return false;
            if (modesTag == null) return true;
            modesOk = true;
            modesTag.forEach(checkModes);
            return modesOk;
        }

        private boolean validateMode(CompoundTag modeTag) {
            modeOk = true;
            modeEnabled = false;
            modeActive = "";
            modeWpMap = null;
            modeTag.forEach(checkModeTag);
            if (!modeOk) return false;
            if (modeWpMap != null) {
                wpOk = true;
                modeWpMap.forEach(checkWaypoints);
                if (!wpOk) return false;
            }
            if (!modeActive.isEmpty() && (modeWpMap == null || !modeWpMap.contains(modeActive))) return false;
            return !modeEnabled || !modeActive.isEmpty();
        }

        private boolean validateEntry(CompoundTag entry) {
            if (entry.size() != 4) return false;
            entryOk = true;
            entry.forEach(checkEntry);
            return entryOk;
        }
    }

    private static final ThreadLocal<FastValidator> VALIDATOR = ThreadLocal.withInitial(FastValidator::new);

    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        return VALIDATOR.get().validateSaved(saved);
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

    private static BindTarget validateBindCandidate(ServerPlayer p, ServerLevel level, BlockPos pos, boolean isLodestone) {
        if (!isPosLoaded(level, pos) || !level.getWorldBorder().isWithinBounds(pos)) {
            return new BindTarget(null, isLodestone, BindFailure.BORDER_OR_BOUNDS);
        }
        if (!level.mayInteract(p, pos) || !p.mayInteract(level, pos)) {
            return new BindTarget(null, isLodestone, BindFailure.PROTECTED_AREA);
        }
        return new BindTarget(pos, isLodestone, BindFailure.NONE);
    }

    static boolean rayChunksLoaded(ServerLevel level, Vec3 start, Vec3 end) {
        Boolean loaded = BlockGetter.traverseBlocks(start, end, level, (world, pos) -> {
            if (!isChunkLoaded(world, pos.getX() >> 4, pos.getZ() >> 4)) {
                return Boolean.FALSE;
            }
            return null;
        }, world -> Boolean.TRUE);
        return Boolean.TRUE.equals(loaded);
    }

    private static BindTarget findBindTarget(ServerPlayer p) {
        ServerLevel level = p.level();
        Vec3 start = p.getEyePosition();
        Vec3 end = start.add(p.getViewVector(1.0F).scale(BIND_REACH));
        if (!rayChunksLoaded(level, start, end)) {
            return new BindTarget(null, false, BindFailure.UNLOADED_RAY);
        }
        BlockHitResult hit = level.clip(new ClipContext(
            start, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        if (hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = hit.getBlockPos();
            if (isPosLoaded(level, pos) && level.getBlockState(pos).is(Blocks.LODESTONE)) {
                return validateBindCandidate(p, level, pos, true);
            }
        }
        BlockPos underfoot = p.blockPosition().below();
        if (isPosLoaded(level, underfoot) && level.getBlockState(underfoot).is(Blocks.LODESTONE)) {
            return validateBindCandidate(p, level, underfoot, true);
        }
        BlockPos feet = p.blockPosition();
        return validateBindCandidate(p, level, feet, false);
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
        String prefix = name.length() > 14 ? "WS: " : "Guide: ";
        String currentDim = p.level().dimension().identifier().toString();
        if (!currentDim.equals(wp.dimension())) {
            return capOverlay(prefix + name + " · other dim (" + shortDim(wp.dimension()) + ")");
        }
        double dx = (wp.x() + 0.5) - p.getX();
        double dy = wp.y() - p.getY();
        double dz = (wp.z() + 0.5) - p.getZ();
        double horiz = Math.hypot(dx, dz);
        double dist = Math.hypot(horiz, dy);
        if (dist <= 3.0) {
            return capOverlay(prefix + name + " · ARRIVED");
        }
        long distRounded = Math.round(dist);
        long dyRounded = Math.round(dy);
        String vertical = dyRounded == 0L ? "level" : (dyRounded > 0L ? "+" + dyRounded + "y" : dyRounded + "y");
        if (horiz < 0.75) {
            String vertDir = dy >= 0.0 ? "above" : "below";
            return capOverlay(prefix + name + " · " + distRounded + "m " + vertDir + " · " + vertical);
        }
        String cardinal = cardinalBetween(dx, dz);
        return capOverlay(prefix + name + " · " + distRounded + "m " + cardinal + " · " + vertical);
    }

    private static String formatShortOffset(ServerPlayer p, Waypoint wp) {
        String currentDim = p.level().dimension().identifier().toString();
        if (!currentDim.equals(wp.dimension())) {
            return "[other dim: " + shortDim(wp.dimension()) + "]";
        }
        double dx = (wp.x() + 0.5) - p.getX();
        double dy = wp.y() - p.getY();
        double dz = (wp.z() + 0.5) - p.getZ();
        double horiz = Math.hypot(dx, dz);
        double dist = Math.hypot(horiz, dy);
        if (dist <= 3.0) return "ARRIVED";
        if (horiz < 0.75) {
            String vertDir = dy >= 0.0 ? "above" : "below";
            return Math.round(dist) + "m " + vertDir;
        }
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
            if (!usable(p) || !writable(p) || !InfinityJourney.emptyScreen(p) || isGuideYielding(p)) {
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
                QuickHudPanel.yieldHudOnly(p, QuickHudPanel.YIELD_TICKS);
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
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()) return 0;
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
        boolean hasValidTarget = wp != null;
        String guidePart;
        if (enabled && hasValidTarget) {
            guidePart = "Guide ON (" + formatGuideLine(p, wp) + ")";
        } else if (!active.isEmpty() && !hasValidTarget) {
            guidePart = "Guide: OFF (missing target)";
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
        if (target == null || target.pos() == null || target.failure() != BindFailure.NONE) {
            BindFailure failure = target == null ? null : target.failure();
            String msg = failure == null ? "Stand in a loaded, permitted location or look at a Lodestone within " + (int) BIND_REACH + " blocks." : switch (failure) {
                case UNLOADED_RAY -> "Cannot inspect aimed blocks across an unloaded chunk boundary — look toward loaded terrain or step back.";
                case PROTECTED_AREA -> "Cannot bind here: this area is spawn protected (move outside spawn protection or ask an operator).";
                case BORDER_OR_BOUNDS -> "Cannot bind outside the world border or world bounds.";
                default -> "Stand in a loaded, permitted location or look at a Lodestone within " + (int) BIND_REACH + " blocks.";
            };
            refuse(p, msg);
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
        String currentDim = p.level().dimension().identifier().toString();
        StringBuilder sb = new StringBuilder();
        sb.append("Waypoints [").append(mode.name()).append(" ").append(map.size()).append("/").append(MAX_WAYPOINTS).append("]: ");
        boolean first = true;
        for (Waypoint wp : map.values()) {
            if (!first) sb.append(" | ");
            first = false;
            sb.append(wp.name());
            if (enabled && wp.name().equals(active)) sb.append(" [GUIDE ON]");
            String offset = formatShortOffset(p, wp);
            sb.append(" (").append(wp.x()).append(", ").append(wp.y()).append(", ").append(wp.z()).append(" · ");
            if (currentDim.equals(wp.dimension())) {
                sb.append(shortDim(wp.dimension())).append(" · ").append(offset);
            } else {
                sb.append(offset);
            }
            sb.append(")");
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
        CommunityServer.say(p, sanitize((alreadyOn ? "Guide already ON · " : "Guide ON · ") + wp.name() + " (" + formatShortOffset(p, wp) + ")"));
        p.sendOverlayMessage(Component.literal(bar));
        LAST_GUIDE_TEXT.put(p.getUUID(), new LastGuide(bar, gameTime(p)));
        OVERLAY_YIELD_UNTIL.remove(p.getUUID());
        QuickHudPanel.yieldHudOnly(p, QuickHudPanel.YIELD_TICKS);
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
        CommunityServer.say(p, sanitize((alreadySet ? "Guide already ON · " : "Guide ON · ") + wp.name() + " (" + formatShortOffset(p, wp) + ")"));
        p.sendOverlayMessage(Component.literal(bar));
        LAST_GUIDE_TEXT.put(p.getUUID(), new LastGuide(bar, gameTime(p)));
        OVERLAY_YIELD_UNTIL.remove(p.getUUID());
        QuickHudPanel.yieldHudOnly(p, QuickHudPanel.YIELD_TICKS);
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
        AttuneResult res = attuneInternal(p, mode, name);
        if (!res.ok()) {
            refuse(p, res.message());
            return 0;
        }
        notifyPlayer(p, res.message());
        return 1;
    }

    static boolean isWaystoneAttunedLore(ItemLore lore) {
        return lore != null
            && lore.lines().size() == 3
            && lore.lines().get(0).getString().startsWith("Waypoint: ")
            && lore.lines().get(1).getString().startsWith("Coords: ")
            && lore.lines().get(2).getString().equals("Wayfinding pointer only (no teleport)");
    }

    static boolean isAttunableCompass(ItemStack held) {
        if (held == null || !held.is(Items.COMPASS) || held.getCount() != 1) return false;
        if (ServerMenu.isNavigator(held)
            || CreativeGearPicker.isPicker(held)
            || Convergence.custom(held)) {
            return false;
        }
        DataComponentPatch patch = held.getComponentsPatch();
        if (patch.isEmpty()) {
            return true;
        }
        LodestoneTracker tracker = held.get(DataComponents.LODESTONE_TRACKER);
        ItemLore lore = held.get(DataComponents.LORE);
        if (tracker == null || tracker.tracked() || !isWaystoneAttunedLore(lore)) {
            return false;
        }
        return patch.forget(type -> type == DataComponents.LODESTONE_TRACKER || type == DataComponents.LORE).isEmpty();
    }

    /**
     * Explicit opt-in attunement of a single plain main-hand compass (or re-attuning an already
     * WaystoneCompass-attuned compass) to a same-dimension waypoint. Uses tracked=false so
     * Minecraft never clears the pointer when chunks are unloaded or no physical Lodestone exists.
     * Never loads chunks and never calls refuse() directly so callers control chat/overlay UX.
     */
    private static AttuneResult attuneInternal(ServerPlayer p, GameModes.Mode mode, String name) {
        Waypoint wp = waypoints(p, mode).get(name);
        if (wp == null) {
            return new AttuneResult(false, "Waypoint '" + name + "' not found in " + mode.name() + ".", false);
        }
        String currentDim = p.level().dimension().identifier().toString();
        if (!currentDim.equals(wp.dimension())) {
            return new AttuneResult(false, "Waypoint '" + name + "' is in " + shortDim(wp.dimension())
                + " — cross-dimension compass attunement is disabled.", false);
        }
        if (!p.level().isInWorldBounds(wp.pos()) || !p.level().getWorldBorder().isWithinBounds(wp.pos())) {
            return new AttuneResult(false,
                "Waypoint '" + wp.name() + "' is outside the current world bounds or world border.",
                false);
        }
        ItemStack held = p.getMainHandItem();
        if (!held.is(Items.COMPASS) || held.getCount() != 1) {
            return new AttuneResult(false, "Hold a single plain compass in your main hand to attune it.", false);
        }
        if (ServerMenu.isNavigator(held)
            || CreativeGearPicker.isPicker(held)
            || held.get(DataComponents.CUSTOM_DATA) != null
            || Convergence.custom(held)) {
            return new AttuneResult(false, "Cannot attune a special or custom compass. Hold a plain vanilla compass.", false);
        }
        if (held.get(DataComponents.CUSTOM_NAME) != null) {
            return new AttuneResult(false, "Cannot attune a renamed compass. Hold a plain vanilla compass.", false);
        }
        ItemEnchantments ench = held.get(DataComponents.ENCHANTMENTS);
        if (ench != null && !ench.isEmpty()) {
            return new AttuneResult(false, "Cannot attune an enchanted compass. Hold a plain vanilla compass.", false);
        }
        LodestoneTracker existingTracker = held.get(DataComponents.LODESTONE_TRACKER);
        ItemLore existingLore = held.get(DataComponents.LORE);
        if (existingTracker != null) {
            if (existingTracker.tracked() || !isWaystoneAttunedLore(existingLore)) {
                return new AttuneResult(false,
                    "Cannot overwrite a vanilla Lodestone or foreign-tracked compass. Hold a plain vanilla compass.",
                    false);
            }
        } else if (existingLore != null && !existingLore.lines().isEmpty()) {
            return new AttuneResult(false, "Cannot attune a compass with custom lore. Hold a plain vanilla compass.", false);
        }
        if (!isAttunableCompass(held)) {
            return new AttuneResult(false, "Cannot attune a compass with custom components. Hold a plain vanilla compass.", false);
        }
        LodestoneTracker tracker = new LodestoneTracker(
            Optional.of(GlobalPos.of(p.level().dimension(), wp.pos())), false);
        ItemLore lore = new ItemLore(List.of(
            Component.literal(sanitize("Waypoint: " + wp.name() + " (" + mode.name() + ")")),
            Component.literal(sanitize("Coords: " + wp.x() + ", " + wp.y() + ", " + wp.z())),
            Component.literal("Wayfinding pointer only (no teleport)")));
        if (tracker.equals(existingTracker) && lore.equals(existingLore)) {
            return new AttuneResult(true,
                "Compass already attuned to '" + wp.name() + "' (" + wp.x() + ", " + wp.y() + ", " + wp.z() + ").",
                false);
        }
        held.set(DataComponents.LODESTONE_TRACKER, tracker);
        held.set(DataComponents.LORE, lore);
        p.getInventory().setChanged();
        int selected = p.getInventory().getSelectedSlot();
        if (p.connection != null && selected >= 0 && selected < Inventory.SELECTION_SIZE) {
            p.connection.send(p.getInventory().createInventoryUpdatePacket(selected));
        }
        p.containerMenu.broadcastChanges();
        PlayerPersistence.save(p);
        p.level().playSound(null, p.getX(), p.getY(), p.getZ(),
            SoundEvents.LODESTONE_COMPASS_LOCK, SoundSource.PLAYERS, 0.85F, 1.0F);
        return new AttuneResult(true,
            "Attuned compass to '" + wp.name() + "' (" + wp.x() + ", " + wp.y() + ", " + wp.z() + ").",
            true);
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
        populateView(chest, p, mode, "");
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

    private static void populateView(SimpleContainer view, ServerPlayer p, GameModes.Mode mode, String attuneError) {
        for (int i = 0; i < view.getContainerSize(); i++) {
            view.setItem(i, ItemStack.EMPTY);
        }
        Map<String, Waypoint> map = waypoints(p, mode);
        String active = activeGuide(p, mode);
        boolean guideOn = isGuideEnabled(p, mode);
        boolean hasValidTarget = !active.isEmpty() && map.containsKey(active);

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

        if (!active.isEmpty() && !hasValidTarget) {
            setIcon(view, GUIDE_SLOT, Items.MAP, false,
                "Guide: OFF (missing target)",
                "Saved target '" + active + "' not found.",
                "Click a waypoint to track it on your bar.",
                "Bedrock: /waystone guide <name>");
        } else if (hasValidTarget && guideOn) {
            setIcon(view, GUIDE_SLOT, Items.MAP, true,
                "Guide: ON (" + active + ")",
                "Click to turn the live guide OFF.",
                "Bedrock: /waystone guide off");
        } else if (hasValidTarget) {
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

        List<String> attuneLore = new ArrayList<>();
        attuneLore.add(hasValidTarget ? "Target: " + active : "Select a valid waypoint first.");
        attuneLore.add("Hold 1 plain compass in main hand.");
        attuneLore.add("Wayfinding pointer only (no teleport).");
        attuneLore.add("Bedrock: /waystone attune <name>");
        if (attuneError != null && !attuneError.isEmpty()) {
            attuneLore.add("Status: " + attuneError);
        }
        setIcon(view, ATTUNE_SLOT, Items.COMPASS, guideOn && hasValidTarget,
            "Attune Held Compass",
            attuneLore.toArray(String[]::new));

        setIcon(view, BIND_HINT_SLOT, Items.LODESTONE, false,
            "Bind / Remove Waypoints",
            "Bind: /waystone bind <name>",
            "Remove: /waystone remove <name>",
            "Up to " + MAX_WAYPOINTS + " waypoints per mode.");

        String summaryGuide = !active.isEmpty() && !hasValidTarget
            ? "OFF (missing target)"
            : (guideOn && hasValidTarget ? "ON (" + active + ")" : "OFF");
        setIcon(view, SUMMARY_SLOT, Items.BOOK, false,
            "Waystone Compass (" + mode.name() + ")",
            "Bound: " + map.size() + "/" + MAX_WAYPOINTS,
            "Guide: " + summaryGuide,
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
        String attuneError = "";
        int reviewedSlot = -1;
        ItemStack reviewedHeld = ItemStack.EMPTY;
        String reviewedTargetName = "";
        Waypoint reviewedTargetWaypoint = null;

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner, GameModes.Mode mode) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.chest = chest;
            captureReviewedSnapshot();
        }

        private void captureReviewedSnapshot() {
            reviewedSlot = owner.getInventory().getSelectedSlot();
            reviewedHeld = owner.getMainHandItem().copy();
            reviewedTargetName = activeGuide(owner, mode);
            reviewedTargetWaypoint = reviewedTargetName.isEmpty() ? null : waypoints(owner, mode).get(reviewedTargetName);
        }

        private void refreshView() {
            populateView(chest, owner, mode, attuneError);
            captureReviewedSnapshot();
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
                resetQuickCraft();
                sendAllDataToRemote();
                return;
            }
            if (slot == CLOSE_SLOT) {
                owner.closeContainer();
                return;
            }
            if (slot == GUIDE_SLOT) {
                if (!allowMenuMutation(owner)) {
                    notice = "Please wait a moment before changing waystone settings again.";
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                String active = activeGuide(owner, mode);
                boolean guideOn = isGuideEnabled(owner, mode);
                boolean activatedGuide = false;
                if (guideOn) {
                    if (setGuideEnabledOnly(owner, mode, false)) {
                        LAST_GUIDE_TEXT.remove(owner.getUUID());
                        recordMenuMutation(owner);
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
                        recordMenuMutation(owner);
                        activatedGuide = true;
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                } else {
                    notice = active.isEmpty()
                        ? "Guide OFF. Click a waypoint to track it."
                        : "Guide: OFF (missing target).";
                }
                owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                if (activatedGuide) {
                    OVERLAY_YIELD_UNTIL.remove(owner.getUUID());
                    QuickHudPanel.yieldHudOnly(owner, QuickHudPanel.YIELD_TICKS);
                } else {
                    markTransientOverlay(owner);
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == ATTUNE_SLOT) {
                if (action != ContainerInput.PICKUP || button != 0) {
                    notice = "Left-click Attune Held Compass to confirm.";
                    attuneError = notice;
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                String currentTargetName = activeGuide(owner, mode);
                Waypoint currentTargetWp = currentTargetName.isEmpty() ? null : waypoints(owner, mode).get(currentTargetName);
                if (owner.getInventory().getSelectedSlot() != reviewedSlot
                    || !ItemStack.matches(owner.getMainHandItem(), reviewedHeld)
                    || !Objects.equals(currentTargetName, reviewedTargetName)
                    || !Objects.equals(currentTargetWp, reviewedTargetWaypoint)) {
                    notice = "Selection or held item changed — review Attune slot and click again.";
                    attuneError = notice;
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                if (currentTargetName.isEmpty() || currentTargetWp == null) {
                    String msg = currentTargetName.isEmpty()
                        ? "Select a valid waypoint first before attuning your compass."
                        : "Saved target '" + currentTargetName + "' not found. Select a valid waypoint first.";
                    notice = msg;
                    attuneError = msg;
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                if (!allowMenuMutation(owner)) {
                    notice = "Please wait a moment before changing waystone settings again.";
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                AttuneResult res = attuneInternal(owner, mode, currentTargetName);
                if (res.ok()) {
                    attuneError = "";
                    notice = res.message();
                    if (res.changed()) {
                        recordMenuMutation(owner);
                    }
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                    markTransientOverlay(owner);
                } else {
                    notice = res.message();
                    attuneError = res.message();
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == BIND_HINT_SLOT) {
                notice = "Use /waystone bind <name> or /waystone remove <name>.";
                markTransientOverlay(owner);
                owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == SUMMARY_SLOT) {
                Map<String, Waypoint> map = waypoints(owner, mode);
                String active = activeGuide(owner, mode);
                boolean hasValidTarget = !active.isEmpty() && map.containsKey(active);
                boolean guideOn = isGuideEnabled(owner, mode) && hasValidTarget;
                String guideText = !active.isEmpty() && !hasValidTarget
                    ? "OFF (missing target)"
                    : (guideOn ? "ON" : "OFF");
                notice = mode.name() + ": " + map.size() + "/" + MAX_WAYPOINTS + " · Guide " + guideText;
                owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                markTransientOverlay(owner);
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot >= 0 && slot < MAX_WAYPOINTS) {
                List<Waypoint> list = new ArrayList<>(waypoints(owner, mode).values());
                if (slot >= list.size()) {
                    resetQuickCraft();
                    sendAllDataToRemote();
                    return;
                }
                if (!allowMenuMutation(owner)) {
                    notice = "Please wait a moment before changing waystone settings again.";
                    refuseOverlay(owner, notice);
                    resetQuickCraft();
                    refreshView();
                    sendAllDataToRemote();
                    return;
                }
                attuneError = "";
                Waypoint wp = list.get(slot);
                String active = activeGuide(owner, mode);
                boolean guideOn = isGuideEnabled(owner, mode);
                if (guideOn && wp.name().equals(active)) {
                    if (setGuideEnabledOnly(owner, mode, false)) {
                        LAST_GUIDE_TEXT.remove(owner.getUUID());
                        recordMenuMutation(owner);
                        notice = "Guide OFF.";
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                    markTransientOverlay(owner);
                } else {
                    boolean activatedGuide = false;
                    if (setGuideState(owner, mode, wp.name(), true)) {
                        String bar = formatGuideLine(owner, wp);
                        notice = bar;
                        LAST_GUIDE_TEXT.put(owner.getUUID(), new LastGuide(bar, gameTime(owner)));
                        recordMenuMutation(owner);
                        activatedGuide = true;
                    } else {
                        notice = "Saved data preserved; guide unchanged.";
                    }
                    owner.sendOverlayMessage(Component.literal(capOverlay(notice)));
                    if (activatedGuide) {
                        OVERLAY_YIELD_UNTIL.remove(owner.getUUID());
                        QuickHudPanel.yieldHudOnly(owner, QuickHudPanel.YIELD_TICKS);
                    } else {
                        markTransientOverlay(owner);
                    }
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            resetQuickCraft();
            sendAllDataToRemote();
        }
    }
}
