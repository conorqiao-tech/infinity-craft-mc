package dev.convergence;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Opt-in server-side Vanilla+ smart torch placement helper and light-level checker.
 * Purely server-side (zero mixins) for Java and Bedrock/Geyser builders and redstone engineers.
 */
final class BuilderTorchAssist {
    static final String STATE_KEY = "builder_torch_assist_v1";
    static final int FORMAT_VERSION = 1;
    static final int DEFAULT_THRESHOLD = 0;
    static final int MIN_THRESHOLD = 0;
    static final int MAX_THRESHOLD = 13;
    static final int DEFAULT_SCAN_RADIUS = 6;
    static final int MIN_SCAN_RADIUS = 1;
    static final int MAX_SCAN_RADIUS = 8;
    static final int SCAN_VERTICAL_RADIUS = 2;
    static final long AUTO_COOLDOWN_TICKS = 10L;
    static final long PLACE_COOLDOWN_TICKS = 10L;
    static final long REFUSAL_COOLDOWN_TICKS = 20L;
    static final int TICK_INTERVAL = 4;
    static final double MAX_RAYCAST_DISTANCE = 6.0;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int MAIN_INVENTORY_SIZE = 36;

    record Settings(boolean enabled, boolean autoPlace, boolean skipOpenSky, int threshold) {}

    record LightSample(
        BlockPos pos,
        int blockLight,
        int skyLight,
        boolean spawnUnsafe,
        boolean belowThreshold,
        boolean skyLitOnly
    ) {}

    record ScanSummary(
        int darkCount,
        int spawnUnsafeCount,
        int skyLitOnlyCount,
        int skippedUnloadedChunks,
        LightSample nearestDark
    ) {}

    record PlayerModeKey(UUID playerId, GameModes.Mode mode) {}

    enum PlaceResult {
        PLACED,
        ALREADY_LIT,
        SKY_LIT_SKIPPED,
        NO_TORCH_STOCK,
        INVALID_TARGET,
        COOLDOWN,
        BLOCKED,
        GUARD_DENIED,
        CORRUPT_STATE,
        ROLLBACK_FAILED
    }

    @FunctionalInterface
    interface BlockPlacer {
        boolean place(ServerLevel level, BlockPos pos, BlockState state);
    }

    @FunctionalInterface
    interface TorchConsumer {
        boolean consume(ServerPlayer player, int slot);
    }

    private static final Settings DEFAULT_SETTINGS = new Settings(false, false, false, DEFAULT_THRESHOLD);
    private static final Set<String> ALLOWED_TOP_KEYS = Set.of("format", "modes");
    private static final Set<String> ALLOWED_MODE_ENTRY_KEYS = Set.of(
        "enabled", "auto_place", "skip_open_sky", "threshold"
    );
    private static final Set<String> VALID_MODE_KEYS = buildValidModeKeys();
    private static final Map<PlayerModeKey, Long> LAST_PLACE_TICK = new HashMap<>();
    private static final Map<PlayerModeKey, Long> LAST_REFUSAL_TICK = new HashMap<>();

    private static Set<String> buildValidModeKeys() {
        Set<String> keys = new HashSet<>();
        for (GameModes.Mode m : GameModes.Mode.values()) {
            keys.add(modeKey(m));
        }
        return Set.copyOf(keys);
    }

    private BuilderTorchAssist() {}

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(BuilderTorchAssist::tick);
        UseBlockCallback.EVENT.register(BuilderTorchAssist::onUseBlock);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            var joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                removePlayerRuntimeState(id);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> clearRuntimeState());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("torchassist")
                .executes(ctx -> showStatus(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("status")
                    .executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("toggle")
                    .executes(ctx -> toggleEnabled(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("on")
                    .executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off")
                    .executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("auto")
                    .executes(ctx -> toggleAutoPlace(ctx.getSource().getPlayerOrException()))
                    .then(Commands.literal("on")
                        .executes(ctx -> setAutoPlace(ctx.getSource().getPlayerOrException(), true)))
                    .then(Commands.literal("off")
                        .executes(ctx -> setAutoPlace(ctx.getSource().getPlayerOrException(), false))))
                .then(Commands.literal("skipsky")
                    .executes(ctx -> toggleSkipOpenSky(ctx.getSource().getPlayerOrException()))
                    .then(Commands.literal("on")
                        .executes(ctx -> setSkipOpenSky(ctx.getSource().getPlayerOrException(), true)))
                    .then(Commands.literal("off")
                        .executes(ctx -> setSkipOpenSky(ctx.getSource().getPlayerOrException(), false))))
                .then(Commands.literal("threshold")
                    .then(Commands.argument("light", IntegerArgumentType.integer(MIN_THRESHOLD, MAX_THRESHOLD))
                        .executes(ctx -> setThreshold(
                            ctx.getSource().getPlayerOrException(),
                            IntegerArgumentType.getInteger(ctx, "light")))))
                .then(Commands.literal("check")
                    .executes(ctx -> checkLight(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("scan")
                    .executes(ctx -> scanArea(ctx.getSource().getPlayerOrException(), DEFAULT_SCAN_RADIUS))
                    .then(Commands.argument("radius", IntegerArgumentType.integer(MIN_SCAN_RADIUS, MAX_SCAN_RADIUS))
                        .executes(ctx -> scanArea(
                            ctx.getSource().getPlayerOrException(),
                            IntegerArgumentType.getInteger(ctx, "radius")))))
                .then(Commands.literal("place")
                    .executes(ctx -> placeCommand(ctx.getSource().getPlayerOrException())))));
    }

    // ---- Runtime state cleanup ---------------------------------------------------------------

    private static void removePlayerRuntimeState(UUID playerId) {
        if (playerId == null) return;
        LAST_PLACE_TICK.keySet().removeIf(k -> playerId.equals(k.playerId()));
        LAST_REFUSAL_TICK.keySet().removeIf(k -> playerId.equals(k.playerId()));
    }

    static void resetCooldown(UUID playerId) {
        removePlayerRuntimeState(playerId);
    }

    static void clearRuntimeState() {
        LAST_PLACE_TICK.clear();
        LAST_REFUSAL_TICK.clear();
    }

    // ---- Identity, mode, & text safety -------------------------------------------------------

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        try {
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    static String modeKey(GameModes.Mode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    private static boolean isSpectatorSilent(ServerPlayer p) {
        return p == null || p.isSpectator() || p.gameMode.getGameModeForPlayer() == GameType.SPECTATOR;
    }

    private static boolean isSupportedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    private static boolean isKnownDimension(ServerLevel level) {
        if (level == null) return false;
        String id = level.dimension().identifier().toString();
        return "minecraft:overworld".equals(id)
            || "minecraft:the_nether".equals(id)
            || "minecraft:the_end".equals(id)
            || "convergence:survival".equals(id)
            || "convergence:hardcore".equals(id)
            || "convergence:creative".equals(id);
    }

    private static boolean isKnownAnyModeDimension(ServerLevel level) {
        if (level == null) return false;
        String id = level.dimension().identifier().toString();
        if ("minecraft:overworld".equals(id)
            || "minecraft:the_nether".equals(id)
            || "minecraft:the_end".equals(id)) {
            return true;
        }
        for (GameModes.Mode m : GameModes.Mode.values()) {
            if (("convergence:" + modeKey(m)).equals(id)) return true;
        }
        return false;
    }

    private static boolean canMutateSettings(ServerPlayer p, GameModes.Mode mode) {
        return isCurrentPlayer(p)
            && !isSpectatorSilent(p)
            && ServerMenu.allowed(p)
            && InfinityJourney.emptyScreen(p)
            && mode != null
            && isKnownAnyModeDimension(p.level())
            && mode == GameModes.of(p.level());
    }

    private static boolean canPlaceContext(ServerPlayer p, ServerLevel level, GameModes.Mode mode) {
        if (!isCurrentPlayer(p) || level == null || p.level() != level) return false;
        if (isSpectatorSilent(p) || !p.isAlive() || !ServerMenu.allowed(p)) return false;
        if (!InfinityJourney.emptyScreen(p)) return false;
        if (mode == null || !isSupportedMode(mode) || !isKnownDimension(level) || mode != GameModes.of(level)) {
            return false;
        }
        GameType gt = p.gameMode.getGameModeForPlayer();
        return gt == GameType.SURVIVAL || gt == GameType.CREATIVE;
    }

    /**
     * Strips Minecraft formatting pairs (§.), stray §, ISO controls, Unicode FORMAT code points,
     * and Bedrock Private Use Area controller icons (U+E000..U+F8FF).
     */
    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        var out = new StringBuilder(input.length());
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

    private static void notifyPlayer(ServerPlayer p, String message) {
        if (isSpectatorSilent(p)) return;
        String clean = capOverlay(message);
        CommunityServer.say(p, clean);
        p.sendOverlayMessage(Component.literal(clean));
    }

    private static void notifyOverlay(ServerPlayer p, String message) {
        if (isSpectatorSilent(p)) return;
        p.sendOverlayMessage(Component.literal(capOverlay(message)));
    }

    private static void notifyRefusal(ServerPlayer p, GameModes.Mode mode, String message) {
        if (!isCurrentPlayer(p) || isSpectatorSilent(p)) return;
        GameModes.Mode keyMode = mode != null ? mode : GameModes.of(p.level());
        PlayerModeKey key = new PlayerModeKey(p.getUUID(), keyMode);
        long now = p.level().getGameTime();
        Long last = LAST_REFUSAL_TICK.get(key);
        if (last != null && now - last >= 0L && now - last < REFUSAL_COOLDOWN_TICKS) {
            return;
        }
        LAST_REFUSAL_TICK.put(key, now);
        notifyPlayer(p, message);
    }

    // ---- Fail-closed mode-keyed NBT persistence ----------------------------------------------

    private static boolean validStrictByteBool(CompoundTag tag, String key) {
        Tag raw = tag.get(key);
        if (!(raw instanceof ByteTag)) return false;
        byte b = tag.getByteOr(key, (byte) -1);
        return b == 0 || b == 1;
    }

    private static boolean validStrictIntRange(CompoundTag tag, String key, int min, int max) {
        Tag raw = tag.get(key);
        if (!(raw instanceof IntTag)) return false;
        int val = tag.getIntOr(key, min - 1);
        return val >= min && val <= max;
    }

    private static boolean validModeEntry(CompoundTag entry) {
        for (String key : entry.keySet()) {
            if (!ALLOWED_MODE_ENTRY_KEYS.contains(key)) return false;
        }
        if (entry.contains("enabled") && !validStrictByteBool(entry, "enabled")) return false;
        if (entry.contains("auto_place") && !validStrictByteBool(entry, "auto_place")) return false;
        if (entry.contains("skip_open_sky") && !validStrictByteBool(entry, "skip_open_sky")) return false;
        if (entry.contains("threshold") && !validStrictIntRange(entry, "threshold", MIN_THRESHOLD, MAX_THRESHOLD)) {
            return false;
        }
        return true;
    }

    private static boolean hasValidSchema(CompoundTag root) {
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        for (String key : saved.keySet()) {
            if (!ALLOWED_TOP_KEYS.contains(key)) return false;
        }
        if (!validStrictIntRange(saved, "format", FORMAT_VERSION, FORMAT_VERSION)) return false;
        if (!(saved.get("modes") instanceof CompoundTag modes)) return false;
        for (String key : modes.keySet()) {
            if (!VALID_MODE_KEYS.contains(key)) return false;
            if (!(modes.get(key) instanceof CompoundTag entry)) return false;
            if (!validModeEntry(entry)) return false;
        }
        return true;
    }

    static boolean hasCorruptState(ServerPlayer p) {
        if (p == null) return true;
        return !hasValidSchema(GameModes.state(p));
    }

    static boolean writable(ServerPlayer p) {
        return !hasCorruptState(p);
    }

    static Settings settings(ServerPlayer p) {
        return settings(p, safeMode(p));
    }

    static Settings settings(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null) return DEFAULT_SETTINGS;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY) || !hasValidSchema(root)) return DEFAULT_SETTINGS;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        CompoundTag modes = saved.getCompoundOrEmpty("modes");
        String mk = modeKey(mode);
        if (!modes.contains(mk)) return DEFAULT_SETTINGS;
        CompoundTag entry = modes.getCompoundOrEmpty(mk);
        boolean enabled = entry.contains("enabled") && entry.getByteOr("enabled", (byte) 0) == 1;
        boolean autoPlace = entry.contains("auto_place") && entry.getByteOr("auto_place", (byte) 0) == 1;
        boolean skipOpenSky = entry.contains("skip_open_sky") && entry.getByteOr("skip_open_sky", (byte) 0) == 1;
        int threshold = entry.contains("threshold") ? entry.getIntOr("threshold", DEFAULT_THRESHOLD) : DEFAULT_THRESHOLD;
        if (threshold < MIN_THRESHOLD || threshold > MAX_THRESHOLD) return DEFAULT_SETTINGS;
        return new Settings(enabled, autoPlace, skipOpenSky, threshold);
    }

    /**
     * Persists mode-keyed settings atomically. Returns false when refused (corrupt state / guard failure).
     * Skips PlayerPersistence.save(p) when the mode settings did not actually change (no-op).
     */
    private static boolean saveSettings(ServerPlayer p, GameModes.Mode mode, Settings nextSettings) {
        if (!canMutateSettings(p, mode)) return false;
        if (hasCorruptState(p)) {
            notifyRefusal(p, mode, "TorchAssist disabled: saved state invalid (data preserved).");
            return false;
        }
        Settings current = settings(p, mode);
        if (current.equals(nextSettings)) {
            return true;
        }
        CompoundTag root = GameModes.state(p);
        CompoundTag saved = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        CompoundTag modes = saved.contains("modes") ? saved.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        String mk = modeKey(mode);
        CompoundTag entry = modes.contains(mk) ? modes.getCompoundOrEmpty(mk).copy() : new CompoundTag();
        entry.putByte("enabled", (byte) (nextSettings.enabled() ? 1 : 0));
        entry.putByte("auto_place", (byte) (nextSettings.autoPlace() ? 1 : 0));
        entry.putByte("skip_open_sky", (byte) (nextSettings.skipOpenSky() ? 1 : 0));
        entry.putInt("threshold", nextSettings.threshold());
        modes.put(mk, entry);
        saved.putInt("format", FORMAT_VERSION);
        saved.put("modes", modes);
        root.put(STATE_KEY, saved);
        PlayerPersistence.save(p);
        return true;
    }

    // ---- Commands ----------------------------------------------------------------------------

    private static String onOff(boolean value) {
        return value ? "ON" : "OFF";
    }

    private static String formatSettings(GameModes.Mode mode, Settings cfg) {
        return "TorchAssist " + onOff(cfg.enabled())
            + " · auto=" + onOff(cfg.autoPlace())
            + " · skipsky=" + onOff(cfg.skipOpenSky())
            + " · thr=" + cfg.threshold()
            + " · " + modeKey(mode);
    }

    static int toggleEnabled(ServerPlayer p) {
        GameModes.Mode mode = safeMode(p);
        if (isSpectatorSilent(p)) return 0;
        if (!canMutateSettings(p, mode)) return 0;
        if (hasCorruptState(p)) {
            notifyRefusal(p, mode, "TorchAssist disabled: saved state invalid (data preserved).");
            return 0;
        }
        Settings cur = settings(p, mode);
        return setEnabled(p, !cur.enabled());
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!canMutateSettings(p, mode)) return 0;
        Settings cur = settings(p, mode);
        Settings next = new Settings(enabled, cur.autoPlace(), cur.skipOpenSky(), cur.threshold());
        if (!saveSettings(p, mode, next)) return 0;
        notifyPlayer(p, formatSettings(mode, next));
        return 1;
    }

    static int toggleAutoPlace(ServerPlayer p) {
        if (isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!canMutateSettings(p, mode)) return 0;
        if (hasCorruptState(p)) {
            notifyRefusal(p, mode, "TorchAssist disabled: saved state invalid (data preserved).");
            return 0;
        }
        Settings cur = settings(p, mode);
        return setAutoPlace(p, !cur.autoPlace());
    }

    static int setAutoPlace(ServerPlayer p, boolean autoPlace) {
        if (isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!canMutateSettings(p, mode)) return 0;
        Settings cur = settings(p, mode);
        boolean nextEnabled = autoPlace || cur.enabled();
        Settings next = new Settings(nextEnabled, autoPlace, cur.skipOpenSky(), cur.threshold());
        if (!saveSettings(p, mode, next)) return 0;
        notifyPlayer(p, formatSettings(mode, next));
        return 1;
    }

    static int toggleSkipOpenSky(ServerPlayer p) {
        if (isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!canMutateSettings(p, mode)) return 0;
        if (hasCorruptState(p)) {
            notifyRefusal(p, mode, "TorchAssist disabled: saved state invalid (data preserved).");
            return 0;
        }
        Settings cur = settings(p, mode);
        return setSkipOpenSky(p, !cur.skipOpenSky());
    }

    static int setSkipOpenSky(ServerPlayer p, boolean skipOpenSky) {
        if (isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!canMutateSettings(p, mode)) return 0;
        Settings cur = settings(p, mode);
        Settings next = new Settings(cur.enabled(), cur.autoPlace(), skipOpenSky, cur.threshold());
        if (!saveSettings(p, mode, next)) return 0;
        notifyPlayer(p, formatSettings(mode, next));
        return 1;
    }

    static int setThreshold(ServerPlayer p, int threshold) {
        if (isSpectatorSilent(p)) return 0;
        if (threshold < MIN_THRESHOLD || threshold > MAX_THRESHOLD) {
            notifyRefusal(p, safeMode(p), "Threshold must be " + MIN_THRESHOLD + ".." + MAX_THRESHOLD + ".");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (!canMutateSettings(p, mode)) return 0;
        Settings cur = settings(p, mode);
        Settings next = new Settings(cur.enabled(), cur.autoPlace(), cur.skipOpenSky(), threshold);
        if (!saveSettings(p, mode, next)) return 0;
        notifyPlayer(p, formatSettings(mode, next));
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p) || isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (hasCorruptState(p)) {
            notifyPlayer(p, "TorchAssist OFF · saved state invalid (data preserved).");
            return 1;
        }
        if (mode == null) {
            notifyPlayer(p, "TorchAssist OFF · mode unavailable.");
            return 1;
        }
        Settings cfg = settings(p, mode);
        String stock = isCreativePlayer(p) ? "Creative" : ("torches=" + countVanillaTorches(p));
        ServerLevel level = p.level();
        BlockPos feet = p.blockPosition();
        String lightPart = isLoadedPos(level, feet)
            ? (" · block=" + level.getBrightness(LightLayer.BLOCK, feet)
                + " sky=" + level.getBrightness(LightLayer.SKY, feet))
            : " · light=unloaded";
        notifyPlayer(p, "TorchAssist " + onOff(cfg.enabled())
            + " · auto=" + onOff(cfg.autoPlace())
            + " · skipsky=" + onOff(cfg.skipOpenSky())
            + " · thr=" + cfg.threshold()
            + " · " + stock
            + lightPart);
        return 1;
    }

    static int checkLight(ServerPlayer p) {
        if (!isCurrentPlayer(p) || isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        ServerLevel level = p.level();
        if (mode == null || !isKnownAnyModeDimension(level) || mode != GameModes.of(level) || !ServerMenu.allowed(p)) {
            return 0;
        }
        Settings cfg = settings(p, mode);
        BlockPos target = resolveCheckPos(p, level);
        LightSample sample = sampleLight(level, target, cfg.threshold());
        if (sample == null) {
            notifyRefusal(p, mode, "Target is outside the world border or unloaded.");
            return 0;
        }
        String safety = sample.spawnUnsafe() ? "UNSAFE at night" : "spawn-safe";
        String dark = sample.belowThreshold() ? "dark" : "lit";
        String warn = sample.skyLitOnly() ? " · Sky-lit only — unsafe at night!" : "";
        notifyPlayer(p, target.getX() + "," + target.getY() + "," + target.getZ()
            + " · block=" + sample.blockLight()
            + " sky=" + sample.skyLight()
            + " · " + safety + " · " + dark + warn);
        return 1;
    }

    static int scanArea(ServerPlayer p, int radius) {
        if (!isCurrentPlayer(p) || isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        ServerLevel level = p.level();
        if (mode == null || !isKnownAnyModeDimension(level) || mode != GameModes.of(level) || !ServerMenu.allowed(p)) {
            return 0;
        }
        int clamped = Math.clamp(radius, MIN_SCAN_RADIUS, MAX_SCAN_RADIUS);
        Settings cfg = settings(p, mode);
        ScanSummary summary = scanLoadedArea(level, p.blockPosition(), clamped, cfg.threshold());
        if (summary.darkCount() == 0) {
            notifyPlayer(p, "Scan r=" + clamped + " · 0 dark spots"
                + (summary.skippedUnloadedChunks() > 0 ? " · skipped=" + summary.skippedUnloadedChunks() : ""));
            return 1;
        }
        LightSample nearest = summary.nearestDark();
        String nearestPart = nearest == null ? "" : (
            " · near=" + nearest.pos().getX() + "," + nearest.pos().getY() + "," + nearest.pos().getZ()
                + "(b=" + nearest.blockLight() + " s=" + nearest.skyLight() + ")"
        );
        String skipped = summary.skippedUnloadedChunks() > 0 ? " · skip=" + summary.skippedUnloadedChunks() : "";
        notifyPlayer(p, "Scan r=" + clamped
            + " · dark=" + summary.darkCount()
            + " unsafe=" + summary.spawnUnsafeCount()
            + " skyOnly=" + summary.skyLitOnlyCount()
            + nearestPart + skipped);
        return 1;
    }

    static int placeCommand(ServerPlayer p) {
        if (!isCurrentPlayer(p) || isSpectatorSilent(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        ServerLevel level = p.level();
        if (hasCorruptState(p)) {
            notifyRefusal(p, mode, "TorchAssist disabled: saved state invalid (data preserved).");
            return 0;
        }
        if (!canPlaceContext(p, level, mode)) {
            notifyRefusal(p, mode, "TorchAssist cannot place here.");
            return 0;
        }

        // Try raycasted face first (floor or horizontal wall).
        BlockHitResult hit = raycastLoaded(p, level, MAX_RAYCAST_DISTANCE);
        PlaceResult firstResult = null;
        BlockPos attemptedPos = null;
        if (hit != null && hit.getType() == HitResult.Type.BLOCK) {
            BlockState torchState = torchStateForHit(hit);
            BlockPos targetPos = hit.getBlockPos().relative(hit.getDirection());
            if (torchState != null) {
                attemptedPos = targetPos;
                firstResult = placeTorchInternalWithHit(p, level, targetPos, torchState, hit, null, null, null);
                if (firstResult == PlaceResult.PLACED) {
                    notifyPlaced(p, level, targetPos);
                    return 1;
                }
                if (firstResult != PlaceResult.INVALID_TARGET) {
                    notifyRefusal(p, mode, describeResult(firstResult));
                    return 0;
                }
            }
        }

        // Fallback to player's feet with floor torch.
        BlockPos feet = p.blockPosition();
        BlockState floorTorch = Blocks.TORCH.defaultBlockState();
        BlockHitResult feetHit = buildSyntheticHit(feet, floorTorch);
        PlaceResult feetResult = placeTorchInternalWithHit(p, level, feet, floorTorch, feetHit, null, null, null);
        if (feetResult == PlaceResult.PLACED) {
            notifyPlaced(p, level, feet);
            return 1;
        }
        PlaceResult report = firstResult != null && firstResult != PlaceResult.INVALID_TARGET ? firstResult : feetResult;
        notifyRefusal(p, mode, describeResult(report));
        if (attemptedPos != null && isLoadedPos(level, attemptedPos)) {
            clearGhostTorch(p, level, attemptedPos, -1);
        }
        return 0;
    }

    private static void notifyPlaced(ServerPlayer p, ServerLevel level, BlockPos pos) {
        if (isSpectatorSilent(p)) return;
        String lightPart = isLoadedPos(level, pos)
            ? (" · block=" + level.getBrightness(LightLayer.BLOCK, pos)
                + " sky=" + level.getBrightness(LightLayer.SKY, pos))
            : "";
        notifyOverlay(p, "Torch placed " + pos.getX() + "," + pos.getY() + "," + pos.getZ() + lightPart);
    }

    private static String describeResult(PlaceResult result) {
        return switch (result) {
            case PLACED -> "Torch placed.";
            case ALREADY_LIT -> "Already lit (above threshold).";
            case SKY_LIT_SKIPPED -> "Open sky skipped (skipsky ON).";
            case NO_TORCH_STOCK -> "No vanilla torches available.";
            case INVALID_TARGET -> "Cannot place a torch there.";
            case COOLDOWN -> "TorchAssist cooling down.";
            case BLOCKED -> "Placement blocked.";
            case GUARD_DENIED -> "TorchAssist denied here.";
            case CORRUPT_STATE -> "Saved state invalid (data preserved).";
            case ROLLBACK_FAILED -> "Placement rolled back (stock error).";
        };
    }

    // ---- Light sampling, raycasting, & bounded area scan -------------------------------------

    static boolean isLoadedPos(ServerLevel level, BlockPos pos) {
        return level != null && pos != null
            && level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }

    static boolean hasHorizontalNeighborChunksLoaded(ServerLevel level, BlockPos pos) {
        return isLoadedPos(level, pos)
            && isLoadedPos(level, pos.north())
            && isLoadedPos(level, pos.south())
            && isLoadedPos(level, pos.east())
            && isLoadedPos(level, pos.west());
    }

    static boolean allChunksLoaded(ServerLevel level, Vec3 from, Vec3 to) {
        double sx = Mth.lerp(-1.0E-7, from.x, to.x);
        double sz = Mth.lerp(-1.0E-7, from.z, to.z);
        double ex = Mth.lerp(-1.0E-7, to.x, from.x);
        double ez = Mth.lerp(-1.0E-7, to.z, from.z);
        int minCx = Math.min(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int maxCx = Math.max(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int minCz = Math.min(Mth.floor(sz), Mth.floor(ez)) >> 4;
        int maxCz = Math.max(Mth.floor(sz), Mth.floor(ez)) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) return false;
            }
        }
        return true;
    }

    static BlockHitResult raycastLoaded(ServerPlayer p, ServerLevel level, double maxDist) {
        if (p == null || level == null) return null;
        Vec3 eye = p.getEyePosition();
        Vec3 look = p.getViewVector(1.0F);
        Vec3 end = eye.add(look.scale(maxDist));
        if (!allChunksLoaded(level, eye, end)) return null;
        return level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
    }

    private static BlockPos resolveCheckPos(ServerPlayer p, ServerLevel level) {
        BlockHitResult hit = raycastLoaded(p, level, MAX_RAYCAST_DISTANCE);
        if (hit != null && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos adj = hit.getBlockPos().relative(hit.getDirection());
            if (isLoadedPos(level, adj) && level.getWorldBorder().isWithinBounds(adj)) {
                return adj;
            }
        }
        return p.blockPosition();
    }

    static LightSample sampleLight(ServerLevel level, BlockPos pos, int threshold) {
        if (!isLoadedPos(level, pos) || !level.getWorldBorder().isWithinBounds(pos)) return null;
        int blockLight = level.getBrightness(LightLayer.BLOCK, pos);
        int skyLight = level.getBrightness(LightLayer.SKY, pos);
        boolean spawnUnsafe = blockLight == 0;
        boolean belowThreshold = blockLight <= threshold;
        boolean skyLitOnly = blockLight == 0 && skyLight > 0;
        return new LightSample(pos.immutable(), blockLight, skyLight, spawnUnsafe, belowThreshold, skyLitOnly);
    }

    static ScanSummary scanLoadedArea(ServerLevel level, BlockPos center, int radius, int threshold) {
        int r = Math.clamp(radius, MIN_SCAN_RADIUS, MAX_SCAN_RADIUS);
        int darkCount = 0;
        int spawnUnsafeCount = 0;
        int skyLitOnlyCount = 0;
        Set<Long> unloadedChunks = new HashSet<>();
        LightSample nearest = null;
        double nearestDistSqr = Double.MAX_VALUE;
        BlockState floorTorch = Blocks.TORCH.defaultBlockState();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos below = new BlockPos.MutableBlockPos();

        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int x = center.getX() + dx;
                int z = center.getZ() + dz;
                int cx = x >> 4;
                int cz = z >> 4;
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    unloadedChunks.add(ChunkPos.pack(cx, cz));
                    continue;
                }
                for (int dy = -SCAN_VERTICAL_RADIUS; dy <= SCAN_VERTICAL_RADIUS; dy++) {
                    int y = center.getY() + dy;
                    cursor.set(x, y, z);
                    if (!level.isInWorldBounds(cursor) || !level.getWorldBorder().isWithinBounds(cursor)) continue;
                    below.set(x, y - 1, z);
                    if (!level.isInWorldBounds(below)) continue;
                    BlockState current = level.getBlockState(cursor);
                    if (!isReplaceableForTorch(current)) continue;
                    if (!floorTorch.canSurvive(level, cursor)) continue;
                    LightSample sample = sampleLight(level, cursor, threshold);
                    if (sample == null || !sample.belowThreshold()) continue;
                    darkCount++;
                    if (sample.spawnUnsafe()) spawnUnsafeCount++;
                    if (sample.skyLitOnly()) skyLitOnlyCount++;
                    double distSqr = cursor.distSqr(center);
                    if (distSqr < nearestDistSqr) {
                        nearestDistSqr = distSqr;
                        nearest = sample;
                    }
                }
            }
        }
        return new ScanSummary(darkCount, spawnUnsafeCount, skyLitOnlyCount, unloadedChunks.size(), nearest);
    }

    // ---- Stock validation, target checks, & normal item-use placement ------------------------

    static boolean isVanillaTorch(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.TORCH)) return false;
        var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (key == null || !"minecraft".equals(key.getNamespace())) return false;
        if (stack.getCount() <= 0 || stack.getCount() > stack.getMaxStackSize()) return false;
        if (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack) || Convergence.custom(stack)) {
            return false;
        }
        return !stack.has(DataComponents.CUSTOM_DATA) && stack.getComponentsPatch().isEmpty();
    }

    static boolean isMiningTool(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack) || Convergence.custom(stack)) {
            return false;
        }
        var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (key == null || !"minecraft".equals(key.getNamespace())) return false;
        if (stack.has(DataComponents.CUSTOM_DATA)) return false;
        return stack.is(ItemTags.PICKAXES) || stack.is(ItemTags.SHOVELS) || stack.is(ItemTags.AXES);
    }

    private static boolean isCreativePlayer(ServerPlayer p) {
        return p != null && p.hasInfiniteMaterials() && p.gameMode.getGameModeForPlayer() == GameType.CREATIVE;
    }

    static int findVanillaTorchSlot(ServerPlayer p) {
        if (p == null) return -1;
        Inventory inv = p.getInventory();
        int selected = inv.getSelectedSlot();
        if (selected >= 0 && selected < 9 && isVanillaTorch(inv.getItem(selected))) {
            return selected;
        }
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (isVanillaTorch(inv.getItem(i))) return i;
        }
        if (isVanillaTorch(inv.getItem(Inventory.SLOT_OFFHAND))) {
            return Inventory.SLOT_OFFHAND;
        }
        return -1;
    }

    static int countVanillaTorches(ServerPlayer p) {
        if (p == null) return 0;
        Inventory inv = p.getInventory();
        int total = 0;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack s = inv.getItem(i);
            if (isVanillaTorch(s)) total += s.getCount();
        }
        ItemStack offhand = inv.getItem(Inventory.SLOT_OFFHAND);
        if (isVanillaTorch(offhand)) total += offhand.getCount();
        return total;
    }

    static boolean isReplaceableForTorch(BlockState state) {
        if (state == null) return false;
        if (!state.getFluidState().isEmpty()) return false;
        if (state.isSignalSource()) return false;
        return state.isAir()
            || state.is(Blocks.SHORT_GRASS)
            || state.is(Blocks.FERN)
            || state.is(Blocks.DEAD_BUSH);
    }

    static BlockState torchStateForHit(BlockHitResult hit) {
        if (hit == null || hit.getType() != HitResult.Type.BLOCK) return null;
        Direction face = hit.getDirection();
        if (face == Direction.UP) return Blocks.TORCH.defaultBlockState();
        if (face.getAxis().isHorizontal()) {
            return Blocks.WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, face);
        }
        return null;
    }

    static BlockPos torchSupportPos(BlockPos pos, BlockState torchState) {
        if (pos == null || torchState == null) return null;
        if (torchState.is(Blocks.TORCH)) return pos.below();
        if (torchState.is(Blocks.WALL_TORCH) && torchState.hasProperty(WallTorchBlock.FACING)) {
            Direction facing = torchState.getValue(WallTorchBlock.FACING);
            if (!facing.getAxis().isHorizontal()) return null;
            return pos.relative(facing.getOpposite());
        }
        return null;
    }

    private static BlockHitResult buildSyntheticHit(BlockPos pos, BlockState torchState) {
        BlockPos support = torchSupportPos(pos, torchState);
        if (support == null) return null;
        Direction face = torchState.is(Blocks.TORCH) ? Direction.UP : torchState.getValue(WallTorchBlock.FACING);
        Vec3 hitVec = Vec3.atCenterOf(support).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
        return new BlockHitResult(hitVec, face, support, false);
    }

    private static int toMenuSlot(int invSlot) {
        if (invSlot >= 0 && invSlot < 9) return 36 + invSlot;
        if (invSlot == Inventory.SLOT_OFFHAND) return 45;
        return invSlot;
    }

    private static void syncSlotPacket(ServerPlayer p, int invSlot) {
        if (p == null || p.connection == null || isSpectatorSilent(p)) return;
        if (invSlot < 0 || (invSlot >= MAIN_INVENTORY_SIZE && invSlot != Inventory.SLOT_OFFHAND)) return;
        int menuSlot = toMenuSlot(invSlot);
        p.connection.send(new ClientboundContainerSetSlotPacket(
            p.inventoryMenu.containerId,
            p.inventoryMenu.incrementStateId(),
            menuSlot,
            p.getInventory().getItem(invSlot)
        ));
    }

    /** Sends target block state and held/slot sync so Bedrock/Geyser never retains ghost torches. */
    private static void clearGhostTorch(ServerPlayer p, ServerLevel level, BlockPos pos, int slotHint) {
        if (p == null || p.connection == null || isSpectatorSilent(p)) return;
        if (level != null && pos != null && isLoadedPos(level, pos)) {
            p.connection.send(new ClientboundBlockUpdatePacket(level, pos));
        }
        if (slotHint >= 0) {
            syncSlotPacket(p, slotHint);
        } else {
            syncSlotPacket(p, p.getInventory().getSelectedSlot());
            syncSlotPacket(p, Inventory.SLOT_OFFHAND);
        }
        p.inventoryMenu.broadcastChanges();
    }

    private static boolean defaultConsumeTorch(ServerPlayer p, int slot) {
        if (p == null) return false;
        Inventory inv = p.getInventory();
        if (slot < 0 || (slot >= MAIN_INVENTORY_SIZE && slot != Inventory.SLOT_OFFHAND)) return false;
        ItemStack stack = inv.getItem(slot);
        if (!isVanillaTorch(stack)) return false;
        stack.shrink(1);
        if (stack.isEmpty()) {
            inv.setItem(slot, ItemStack.EMPTY);
        }
        return true;
    }

    private static boolean placeViaUseOn(
        ServerPlayer p,
        ServerLevel level,
        BlockHitResult hit,
        InteractionHand hand,
        ItemStack useStack
    ) {
        if (hit == null) return false;
        UseOnContext ctx = new UseOnContext(level, p, hand, useStack, hit) {};
        InteractionResult result = useStack.useOn(ctx);
        return result.consumesAction();
    }

    static PlaceResult placeTorchInternal(
        ServerPlayer p,
        ServerLevel level,
        BlockPos pos,
        BlockState torchState,
        BlockPlacer placer,
        TorchConsumer consumer
    ) {
        BlockHitResult hit = (pos != null && torchState != null) ? buildSyntheticHit(pos, torchState) : null;
        return placeTorchInternalWithHit(p, level, pos, torchState, hit, null, placer, consumer);
    }

    static PlaceResult placeTorchInternalWithHit(
        ServerPlayer p,
        ServerLevel level,
        BlockPos pos,
        BlockState torchState,
        BlockHitResult hit,
        InteractionHand hand,
        BlockPlacer placer,
        TorchConsumer consumer
    ) {
        if (p == null || level == null) return PlaceResult.GUARD_DENIED;
        if (hasCorruptState(p)) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.CORRUPT_STATE;
        }
        GameModes.Mode mode = safeMode(p);
        if (!canPlaceContext(p, level, mode)) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.GUARD_DENIED;
        }
        if (pos == null || torchState == null) {
            return PlaceResult.INVALID_TARGET;
        }
        BlockPos supportPos = torchSupportPos(pos, torchState);
        if (supportPos == null) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.INVALID_TARGET;
        }
        if (!level.isInWorldBounds(pos)
            || !level.getWorldBorder().isWithinBounds(pos)
            || !hasHorizontalNeighborChunksLoaded(level, pos)
            || !isLoadedPos(level, supportPos)
            || !level.areEntitiesLoaded(ChunkPos.pack(pos))
            || !level.mayInteract(p, pos)
            || !p.mayInteract(level, pos)) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.GUARD_DENIED;
        }

        PlayerModeKey cooldownKey = new PlayerModeKey(p.getUUID(), mode);
        long now = level.getGameTime();
        Long lastPlace = LAST_PLACE_TICK.get(cooldownKey);
        if (lastPlace != null && now - lastPlace >= 0L && now - lastPlace < PLACE_COOLDOWN_TICKS) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.COOLDOWN;
        }

        BlockState supportState = level.getBlockState(supportPos);
        if (supportState.isAir() || supportState.canBeReplaced()) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.INVALID_TARGET;
        }

        BlockState previousState = level.getBlockState(pos);
        if (!isReplaceableForTorch(previousState) || !torchState.canSurvive(level, pos)) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.INVALID_TARGET;
        }

        Settings cfg = settings(p, mode);
        int blockLight = level.getBrightness(LightLayer.BLOCK, pos);
        int skyLight = level.getBrightness(LightLayer.SKY, pos);
        if (blockLight > cfg.threshold()) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.ALREADY_LIT;
        }
        if (cfg.skipOpenSky() && skyLight > 0) {
            clearGhostTorch(p, level, pos, -1);
            return PlaceResult.SKY_LIT_SKIPPED;
        }

        boolean creative = isCreativePlayer(p);
        int slot = -1;
        ItemStack useStack;
        if (creative) {
            useStack = new ItemStack(Items.TORCH);
        } else {
            // Re-lookup vanilla torch slot at the exact moment of use (AutoToolSwap may have switched slots).
            slot = findVanillaTorchSlot(p);
            if (slot < 0) {
                clearGhostTorch(p, level, pos, -1);
                return PlaceResult.NO_TORCH_STOCK;
            }
            // Operate on a copy so stock is only deducted after placement succeeds via consumer.
            useStack = p.getInventory().getItem(slot).copy();
        }

        InteractionHand effectiveHand = hand != null
            ? hand
            : (slot == Inventory.SLOT_OFFHAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND);
        BlockHitResult effectiveHit = hit != null ? hit : buildSyntheticHit(pos, torchState);

        boolean placed = placer != null
            ? placer.place(level, pos, torchState)
            : placeViaUseOn(p, level, effectiveHit, effectiveHand, useStack);
        if (!placed) {
            clearGhostTorch(p, level, pos, slot);
            return PlaceResult.BLOCKED;
        }
        if (placer == null) {
            BlockState afterState = level.getBlockState(pos);
            if (!afterState.is(Blocks.TORCH) && !afterState.is(Blocks.WALL_TORCH)) {
                clearGhostTorch(p, level, pos, slot);
                return PlaceResult.BLOCKED;
            }
        }

        if (!creative) {
            TorchConsumer effectiveConsumer = consumer != null ? consumer : BuilderTorchAssist::defaultConsumeTorch;
            boolean consumed = effectiveConsumer.consume(p, slot);
            if (!consumed) {
                level.setBlock(pos, previousState, Block.UPDATE_ALL);
                clearGhostTorch(p, level, pos, slot);
                return PlaceResult.ROLLBACK_FAILED;
            }
        }

        LAST_PLACE_TICK.put(cooldownKey, now);
        p.getInventory().setChanged();
        p.inventoryMenu.broadcastChanges();
        PlayerPersistence.save(p);
        return PlaceResult.PLACED;
    }

    // ---- Optional sneak-right-click UseBlockCallback -----------------------------------------

    private static InteractionResult onUseBlock(
        net.minecraft.world.entity.player.Player player,
        net.minecraft.world.level.Level world,
        InteractionHand hand,
        BlockHitResult hitResult
    ) {
        if (player == null || player.isSpectator()) return InteractionResult.PASS;
        if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
        if (!(player instanceof ServerPlayer p) || !(world instanceof ServerLevel level)) return InteractionResult.PASS;
        if (!p.isShiftKeyDown() || isSpectatorSilent(p)) return InteractionResult.PASS;
        if (hitResult == null || hitResult.getType() != HitResult.Type.BLOCK) return InteractionResult.PASS;
        if (!isMiningTool(p.getMainHandItem())) return InteractionResult.PASS;

        GameModes.Mode mode = safeMode(p);
        if (mode == null || mode != GameModes.of(level)) return InteractionResult.PASS;
        if (hasCorruptState(p)) return InteractionResult.PASS;
        Settings cfg = settings(p, mode);
        if (!cfg.enabled()) return InteractionResult.PASS;
        if (!canPlaceContext(p, level, mode)) return InteractionResult.PASS;

        BlockPos hitPos = hitResult.getBlockPos();
        if (!isLoadedPos(level, hitPos)) return InteractionResult.PASS;
        BlockState hitState = level.getBlockState(hitPos);
        if (hitState.isSignalSource()
            || level.getBlockEntity(hitPos) != null
            || isInteractiveBlock(hitState)) {
            return InteractionResult.PASS;
        }

        BlockState torchState = torchStateForHit(hitResult);
        if (torchState == null) return InteractionResult.PASS;
        BlockPos targetPos = hitPos.relative(hitResult.getDirection());

        PlaceResult result = placeTorchInternalWithHit(p, level, targetPos, torchState, hitResult, hand, null, null);
        if (result == PlaceResult.PLACED) {
            notifyPlaced(p, level, targetPos);
            return InteractionResult.SUCCESS;
        }
        if (result == PlaceResult.NO_TORCH_STOCK || result == PlaceResult.BLOCKED || result == PlaceResult.ROLLBACK_FAILED) {
            notifyRefusal(p, mode, describeResult(result));
        }
        return InteractionResult.PASS;
    }

    private static boolean isInteractiveBlock(BlockState state) {
        return state.is(BlockTags.DOORS)
            || state.is(BlockTags.TRAPDOORS)
            || state.is(BlockTags.FENCE_GATES)
            || state.is(BlockTags.BUTTONS)
            || state.is(BlockTags.PRESSURE_PLATES)
            || state.is(Blocks.FLETCHING_TABLE)
            || state.is(Blocks.CRAFTING_TABLE)
            || state.is(Blocks.CAMPFIRE)
            || state.is(Blocks.SOUL_CAMPFIRE)
            || state.is(Blocks.NOTE_BLOCK);
    }

    // ---- Auto-place server tick --------------------------------------------------------------

    static void tick(MinecraftServer server) {
        if (server == null || server.getTickCount() % TICK_INTERVAL != 0) return;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            tickPlayer(p);
        }
    }

    static PlaceResult tickPlayer(ServerPlayer p) {
        if (!isCurrentPlayer(p) || isSpectatorSilent(p)) return PlaceResult.GUARD_DENIED;
        GameModes.Mode mode = safeMode(p);
        if (mode == null || hasCorruptState(p)) return PlaceResult.CORRUPT_STATE;
        Settings cfg = settings(p, mode);
        if (!cfg.enabled() || !cfg.autoPlace()) return PlaceResult.GUARD_DENIED;
        ServerLevel level = p.level();
        if (!canPlaceContext(p, level, mode)) return PlaceResult.GUARD_DENIED;
        if (p.isFallFlying() || p.isSwimming()) return PlaceResult.GUARD_DENIED;

        BlockPos feet = p.blockPosition();
        if (!level.isInWorldBounds(feet)
            || !level.getWorldBorder().isWithinBounds(feet)
            || !hasHorizontalNeighborChunksLoaded(level, feet)
            || !isLoadedPos(level, feet.below())
            || !level.areEntitiesLoaded(ChunkPos.pack(feet))
            || !level.mayInteract(p, feet)
            || !p.mayInteract(level, feet)) {
            return PlaceResult.GUARD_DENIED;
        }
        PlayerModeKey key = new PlayerModeKey(p.getUUID(), mode);
        long now = level.getGameTime();
        Long last = LAST_PLACE_TICK.get(key);
        if (last != null && now - last >= 0L && now - last < AUTO_COOLDOWN_TICKS) {
            return PlaceResult.COOLDOWN;
        }

        // Preflight silently so auto-place never spams ghost-torch sync packets while standing on lit ground.
        BlockState floorTorch = Blocks.TORCH.defaultBlockState();
        if (!isReplaceableForTorch(level.getBlockState(feet)) || !floorTorch.canSurvive(level, feet)) {
            return PlaceResult.INVALID_TARGET;
        }
        int blockLight = level.getBrightness(LightLayer.BLOCK, feet);
        if (blockLight > cfg.threshold()) {
            return PlaceResult.ALREADY_LIT;
        }
        int skyLight = level.getBrightness(LightLayer.SKY, feet);
        if (cfg.skipOpenSky() && skyLight > 0) {
            return PlaceResult.SKY_LIT_SKIPPED;
        }
        if (!isCreativePlayer(p) && findVanillaTorchSlot(p) < 0) {
            notifyRefusal(p, mode, describeResult(PlaceResult.NO_TORCH_STOCK));
            return PlaceResult.NO_TORCH_STOCK;
        }

        PlaceResult result = placeTorchInternalWithHit(p, level, feet, floorTorch, buildSyntheticHit(feet, floorTorch), null, null, null);
        if (result == PlaceResult.PLACED) {
            notifyPlaced(p, level, feet);
        } else if (result == PlaceResult.NO_TORCH_STOCK) {
            notifyRefusal(p, mode, describeResult(result));
        }
        return result;
    }
}
