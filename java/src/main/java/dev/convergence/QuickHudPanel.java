package dev.convergence;

import net.minecraft.commands.arguments.StringArgument;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Opt-in, 100% server-side Vanilla+ action-bar HUD widget and guarded 27-slot Chest Menu settings
 * panel. Zero mixins and zero Polymer warnings so Java and Bedrock (Geyser) players share identical
 * behavior and controls.
 */
final class QuickHudPanel {
    static final String STATE_KEY = "quick_hud_panel_v1";
    static final int FORMAT_VERSION = 1;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int MAX_COMPACT_CODE_POINTS = 45;
    static final int REFRESH_INTERVAL_TICKS = 25;
    static final int MIN_SEND_INTERVAL_TICKS = 10;
    static final int YIELD_TICKS = 40;
    static final long OVERLAY_OWNERSHIP_WINDOW_TICKS = 60L;
    static final int REFUSAL_COOLDOWN_TICKS = 20;
    static final long MENU_SAVE_COOLDOWN_TICKS = 10L;
    static final int MENU_SIZE = 27;

    static final int TOGGLE_SLOT = 4;
    static final int COORDS_SLOT = 10;
    static final int BIOME_SLOT = 11;
    static final int CLOCK_SLOT = 12;
    static final int COMPASS_SLOT = 13;
    static final int ARMOR_SLOT = 14;
    static final int COMPACT_SLOT = 15;
    static final int PREVIEW_SLOT = 16;
    static final int ENABLE_ALL_SLOT = 20;
    static final int RESET_SLOT = 22;
    static final int CLOSE_SLOT = 26;

    static final Settings DEFAULT_SETTINGS = new Settings(false, false, true, true, true, true, true);

    private static final String SEPARATOR = " \u00B7 ";
    private static final String[] COMPASS_POINTS = {"S", "SW", "W", "NW", "N", "NE", "E", "SE"};
    private static final List<EquipmentSlot> ARMOR_SLOTS = List.of(
        EquipmentSlot.HEAD,
        EquipmentSlot.CHEST,
        EquipmentSlot.LEGS,
        EquipmentSlot.FEET
    );
    private static final BigInteger HUNDRED = BigInteger.valueOf(100L);
    private static final long MAX_SAFE_HUNDRED = Long.MAX_VALUE / 100L;

    private static final String KEY_FORMAT = "format";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_COMPACT = "compact";
    private static final Set<String> ALLOWED_MODE_KEYS = Set.of("survival", "hardcore", "creative");
    private static final List<String> BOOLEAN_KEYS = List.of(
        KEY_ENABLED,
        KEY_COMPACT,
        "coords",
        "biome",
        "clock",
        "compass",
        "armor"
    );

    private static final String REFUSED_INELIGIBLE =
        "Quick HUD Panel is only available while active in your current game mode.";
    private static final String REFUSED_UNWRITABLE =
        "Saved HUD settings use an unrecognized format and were preserved untouched.";
    private static final String REFUSED_SCREEN =
        "Close your current screen and empty your cursor before opening the Quick HUD Panel.";
    private static final String REFUSED_SLEEPING =
        "You cannot open the Quick HUD Panel while sleeping.";

    enum Module {
        COORDS("coords", "Coordinates", Items.COMPASS, COORDS_SLOT),
        BIOME("biome", "Biome", Items.OAK_SAPLING, BIOME_SLOT),
        CLOCK("clock", "Clock", Items.CLOCK, CLOCK_SLOT),
        COMPASS("compass", "Facing", Items.RECOVERY_COMPASS, COMPASS_SLOT),
        ARMOR("armor", "Armor", Items.IRON_CHESTPLATE, ARMOR_SLOT);

        final String key;
        final String label;
        final Item icon;
        final int slot;

        Module(String key, String label, Item icon, int slot) {
            this.key = key;
            this.label = label;
            this.icon = icon;
            this.slot = slot;
        }

        static Module byKey(String raw) {
            if (raw == null || raw.isEmpty()) return null;
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (Module module : values()) {
                if (module.key.equals(normalized)) return module;
            }
            return null;
        }

        static Module atSlot(int slot) {
            for (Module module : values()) {
                if (module.slot == slot) return module;
            }
            return null;
        }
    }

    record Settings(
        boolean enabled,
        boolean compact,
        boolean coords,
        boolean biome,
        boolean clock,
        boolean compass,
        boolean armor
    ) {
        boolean isEnabled(Module module) {
            if (module == null) return false;
            return switch (module) {
                case COORDS -> coords;
                case BIOME -> biome;
                case CLOCK -> clock;
                case COMPASS -> compass;
                case ARMOR -> armor;
            };
        }

        Settings withEnabled(boolean value) {
            return new Settings(value, compact, coords, biome, clock, compass, armor);
        }

        Settings withCompact(boolean value) {
            return new Settings(enabled, value, coords, biome, clock, compass, armor);
        }

        Settings withModule(Module module, boolean value) {
            if (module == null) return this;
            return switch (module) {
                case COORDS -> new Settings(enabled, compact, value, biome, clock, compass, armor);
                case BIOME -> new Settings(enabled, compact, coords, value, clock, compass, armor);
                case CLOCK -> new Settings(enabled, compact, coords, biome, value, compass, armor);
                case COMPASS -> new Settings(enabled, compact, coords, biome, clock, value, armor);
                case ARMOR -> new Settings(enabled, compact, coords, biome, clock, compass, value);
            };
        }
    }

    private enum SaveResult { SAVED, UNCHANGED, REFUSED }

    private record RuntimeState(
        boolean hasSent,
        long lastSentTick,
        GameModes.Mode lastMode,
        MinecraftServer lastServer,
        String lastSent,
        long yieldStartTick,
        long yieldDurationTicks
    ) {}

    private record RefusalStamp(MinecraftServer server, long tick) {}

    private record PendingSave(MinecraftServer server, long lastDiskFlushTick, boolean dirty) {}

    private static final Map<UUID, RuntimeState> RUNTIME = new HashMap<>();
    private static final Map<UUID, RefusalStamp> LAST_REFUSAL = new HashMap<>();
    private static final Map<UUID, PendingSave> PENDING_SAVES = new HashMap<>();

    static long saveCount;

    private QuickHudPanel() {}

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(QuickHudPanel::tick);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            ServerPlayer current = server.getPlayerList().getPlayer(id);
            if (current == null || current == handler.player) {
                flushPendingSave(handler.player);
                clearRuntimeState(id);
            }
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> resetRuntimeState());
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            flushAllPendingSaves(server);
            resetRuntimeState();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> resetRuntimeState());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("hud")
                .executes(ctx -> openMenu(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("menu")
                    .executes(ctx -> openMenu(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("on")
                    .executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off")
                    .executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("toggle")
                    .executes(ctx -> toggleEnabled(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("all")
                    .executes(ctx -> enableAll(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("preset")
                    .then(Commands.argument("name", StringArgument.word())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> {
                            builder.suggest("compact");
                            builder.suggest("full");
                            builder.suggest("minimal");
                            return builder.buildFuture();
                        }))
                        .executes(ctx -> applyPreset(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "name")))))
                .then(Commands.literal("compact")
                    .executes(ctx -> toggleCompact(ctx.getSource().getPlayerOrException()))
                    .then(Commands.argument("state", StringArgument.word())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> {
                            builder.suggest("on");
                            builder.suggest("off");
                            return builder.buildFuture();
                        }))
                        .executes(ctx -> {
                            ServerPlayer p = ctx.getSource().getPlayerOrException();
                            Boolean parsed = parseOnOff(StringArgument.getString(ctx, "state"));
                            if (parsed == null) {
                                if (!guardCommand(p)) return 0;
                                sayRefusal(p, "State must be on or off.");
                                return 0;
                            }
                            return setCompact(p, parsed);
                        })))
                .then(Commands.literal("status")
                    .executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("reset")
                    .executes(ctx -> resetSettings(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("help")
                    .executes(ctx -> showHelp(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("set")
                    .then(Commands.argument("module", StringArgument.word())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> {
                            for (Module module : Module.values()) {
                                builder.suggest(module.key);
                            }
                            return builder.buildFuture();
                        }))
                        .then(Commands.argument("state", StringArgument.word())
                            .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> {
                                builder.suggest("on");
                                builder.suggest("off");
                                return builder.buildFuture();
                            }))
                            .executes(ctx -> setModule(
                                ctx.getSource().getPlayerOrException(),
                                StringArgument.getString(ctx, "module"),
                                StringArgument.getString(ctx, "state"))))))));
    }

    // ---- Identity & eligibility guards ----------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null
            && !p.isRemoved()
            && !p.hasDisconnected()
            && p.connection != null
            && p.connection.isAcceptingMessages()
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        CompoundTag st = GameModes.state(p);
        if (st == null || (st.contains("active") && !(st.get("active") instanceof StringTag))) {
            return null;
        }
        try {
            return GameModes.current(p);
        } catch (IllegalStateException ignored) {
            return null;
        }
    }

    static boolean isAllowedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    static boolean isRecognizedWorldForMode(ServerLevel level, GameModes.Mode mode) {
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

    static boolean hasExactGameType(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null) return false;
        GameType gt = p.gameMode.getGameModeForPlayer();
        return ((mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE) && gt == GameType.SURVIVAL)
            || (mode == GameModes.Mode.CREATIVE && gt == GameType.CREATIVE);
    }

    static boolean eligiblePlayer(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !p.isAlive() || p.isSpectator() || !ServerMenu.allowed(p)) {
            return false;
        }
        GameModes.Mode mode = safeMode(p);
        return mode != null
            && isAllowedMode(mode)
            && isRecognizedWorldForMode(p.level(), mode)
            && mode == GameModes.of(p.level())
            && hasExactGameType(p, mode);
    }

    static long currentClock(MinecraftServer server) {
        return server != null && server.overworld() != null ? server.overworld().getGameTime() : -1L;
    }

    static long currentClock(ServerPlayer p) {
        return p != null && p.level() != null ? currentClock(p.level().getServer()) : -1L;
    }

    static boolean isWithinWindow(long now, long start, long duration) {
        return duration > 0L && now >= 0L && start >= 0L && now >= start && (now - start) < duration;
    }

    static boolean shouldRefreshSteady(long now, long lastSentTick, long interval) {
        if (interval <= 0L || now < 0L || lastSentTick < 0L || now < lastSentTick) {
            return true;
        }
        return (now - lastSentTick) >= interval;
    }

    static boolean isReducedDebugInfo(ServerPlayer p) {
        if (p == null) return false;
        return Boolean.TRUE.equals(p.level().getGameRules().get(GameRules.REDUCED_DEBUG_INFO))
            || p.isReducedDebugInfo();
    }

    // ---- Text sanitization & overlay cap --------------------------------------------------------

    /**
     * Strips Minecraft formatting pairs (§.), stray §, ISO controls, Unicode FORMAT code points,
     * isolated UTF-16 surrogates, and Private Use Area glyphs (U+E000..U+F8FF, Bedrock controller
     * icons).
     */
    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\u00A7') {
                if (i < input.length()) {
                    i += Character.charCount(input.codePointAt(i));
                }
                continue;
            }
            if (Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)
                || (cp >= 0xE000 && cp <= 0xF8FF)) {
                continue;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    static String capOverlay(String input, int maxCodePoints) {
        if (maxCodePoints <= 0) return "";
        String clean = sanitize(input);
        if (clean.codePointCount(0, clean.length()) <= maxCodePoints) {
            return clean;
        }
        return clean.substring(0, clean.offsetByCodePoints(0, maxCodePoints));
    }

    static String capOverlay(String input) {
        return capOverlay(input, MAX_OVERLAY_CODE_POINTS);
    }

    /** Caps a compact line without splitting surrogate pairs or leaving trailing separators/spaces. */
    static String capCompactLine(String input, int maxCodePoints) {
        String capped = capOverlay(input, maxCodePoints);
        int end = capped.length();
        while (end > 0) {
            int cp = capped.codePointBefore(end);
            if (cp == '\u00B7' || Character.isWhitespace(cp)) {
                end -= Character.charCount(cp);
            } else {
                break;
            }
        }
        return end == capped.length() ? capped : capped.substring(0, end);
    }

    private static void playToggleSound(ServerPlayer p, boolean positive) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        p.connection.send(new ClientboundSoundPacket(
            SoundEvents.UI_BUTTON_CLICK,
            SoundSource.PLAYERS,
            p.getX(),
            p.getY(),
            p.getZ(),
            0.45F,
            positive ? 1.2F : 0.85F,
            0L
        ));
    }

    private static void say(ServerPlayer p, String message) {
        if (p == null || p.isSpectator()) return;
        CommunityServer.say(p, sanitize(message));
    }

    private static void sayRefusal(ServerPlayer p, String message) {
        if (p == null || p.isSpectator() || !isCurrentPlayer(p)) return;
        MinecraftServer server = p.level().getServer();
        long now = currentClock(server);
        UUID id = p.getUUID();
        RefusalStamp prev = LAST_REFUSAL.get(id);
        if (prev != null && prev.server() == server
            && isWithinWindow(now, prev.tick(), REFUSAL_COOLDOWN_TICKS)) {
            return;
        }
        LAST_REFUSAL.put(id, new RefusalStamp(server, now));
        CommunityServer.say(p, sanitize(message));
    }

    // ---- Forward-compatible mode-keyed NBT persistence ------------------------------------------

    static String modeKey(GameModes.Mode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    static CompoundTag rawState(ServerPlayer p) {
        return GameModes.state(p).getCompoundOrEmpty(STATE_KEY);
    }

    /**
     * Strictly validates the v1 schema: format = 1 IntTag, only allowed lowercase mode keys at the
     * top level, and each present mode sub-compound must be non-empty and contain only known
     * boolean keys with strict ByteTag (0/1) values. Preserves unknown/future/malformed data
     * untouched (fail closed).
     */
    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get(KEY_FORMAT) instanceof IntTag) || saved.getIntOr(KEY_FORMAT, -1) != FORMAT_VERSION) {
            return false;
        }
        for (String key : saved.keySet()) {
            if (KEY_FORMAT.equals(key)) {
                continue;
            }
            if (!ALLOWED_MODE_KEYS.contains(key)) {
                return false;
            }
            if (!(saved.get(key) instanceof CompoundTag modeTag) || modeTag.isEmpty()) {
                return false;
            }
            for (String modeField : modeTag.keySet()) {
                if (!BOOLEAN_KEYS.contains(modeField) || !isValidBooleanTag(modeTag, modeField)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isValidBooleanTag(CompoundTag saved, String key) {
        if (!saved.contains(key)) return true;
        if (!(saved.get(key) instanceof ByteTag)) return false;
        byte value = saved.getByteOr(key, (byte) -1);
        return value == 0 || value == 1;
    }

    static Settings settings(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null) return DEFAULT_SETTINGS;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY) || !writable(p)) return DEFAULT_SETTINGS;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        String mk = modeKey(mode);
        if (!saved.contains(mk)) return DEFAULT_SETTINGS;
        CompoundTag modeTag = saved.getCompoundOrEmpty(mk);
        return new Settings(
            modeTag.getBooleanOr(KEY_ENABLED, false),
            modeTag.getBooleanOr(KEY_COMPACT, false),
            modeTag.getBooleanOr(Module.COORDS.key, true),
            modeTag.getBooleanOr(Module.BIOME.key, true),
            modeTag.getBooleanOr(Module.CLOCK.key, true),
            modeTag.getBooleanOr(Module.COMPASS.key, true),
            modeTag.getBooleanOr(Module.ARMOR.key, true)
        );
    }

    static Settings settings(ServerPlayer p) {
        GameModes.Mode mode = safeMode(p);
        return mode == null ? DEFAULT_SETTINGS : settings(p, mode);
    }

    private static SaveResult saveSettings(ServerPlayer p, GameModes.Mode mode, Settings next) {
        return saveSettings(p, mode, next, false);
    }

    private static SaveResult saveSettings(
        ServerPlayer p, GameModes.Mode mode, Settings next, boolean coalesceMenuSave
    ) {
        if (!eligiblePlayer(p) || mode == null || safeMode(p) != mode || next == null || !writable(p)) {
            return SaveResult.REFUSED;
        }
        Settings current = settings(p, mode);
        if (current.equals(next)) {
            return SaveResult.UNCHANGED;
        }
        CompoundTag root = GameModes.state(p);
        CompoundTag saved = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        String mk = modeKey(mode);
        CompoundTag modeTag = saved.contains(mk) ? saved.getCompoundOrEmpty(mk).copy() : new CompoundTag();
        saved.putInt(KEY_FORMAT, FORMAT_VERSION);
        modeTag.putBoolean(KEY_ENABLED, next.enabled());
        modeTag.putBoolean(KEY_COMPACT, next.compact());
        modeTag.putBoolean(Module.COORDS.key, next.coords());
        modeTag.putBoolean(Module.BIOME.key, next.biome());
        modeTag.putBoolean(Module.CLOCK.key, next.clock());
        modeTag.putBoolean(Module.COMPASS.key, next.compass());
        modeTag.putBoolean(Module.ARMOR.key, next.armor());
        saved.put(mk, modeTag);
        root.put(STATE_KEY, saved);
        MinecraftServer server = p.level().getServer();
        long now = currentClock(server);
        UUID id = p.getUUID();
        if (coalesceMenuSave) {
            PendingSave prev = PENDING_SAVES.get(id);
            if (prev != null && prev.server() == server
                && isWithinWindow(now, prev.lastDiskFlushTick(), MENU_SAVE_COOLDOWN_TICKS)) {
                PENDING_SAVES.put(id, new PendingSave(server, prev.lastDiskFlushTick(), true));
                return SaveResult.SAVED;
            }
        }
        saveCount++;
        PlayerPersistence.save(p);
        PENDING_SAVES.put(id, new PendingSave(server, now, false));
        return SaveResult.SAVED;
    }

    static void flushPendingSave(ServerPlayer p) {
        if (p == null || p.level() == null || p.level().getServer() == null) return;
        MinecraftServer server = p.level().getServer();
        UUID id = p.getUUID();
        ServerPlayer current = server.getPlayerList().getPlayer(id);
        if (current != null && current != p) return;
        PendingSave pending = PENDING_SAVES.get(id);
        if (pending == null || !pending.dirty() || pending.server() != server) return;
        saveCount++;
        PlayerPersistence.save(p);
        PENDING_SAVES.put(id, new PendingSave(server, currentClock(server), false));
    }

    static void flushAllPendingSaves(MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            flushPendingSave(p);
        }
    }

    // ---- HUD module formatting ------------------------------------------------------------------

    static String formatBiomeName(String rawId) {
        String clean = sanitize(rawId);
        if (clean.isEmpty()) return "";
        int colon = clean.indexOf(':');
        if (colon >= 0) {
            clean = clean.substring(colon + 1);
        }
        String[] tokens = clean.split("[_\\s]+");
        StringBuilder out = new StringBuilder(clean.length());
        for (String token : tokens) {
            if (token.isEmpty()) continue;
            if (!out.isEmpty()) out.append(' ');
            int first = token.codePointAt(0);
            out.appendCodePoint(Character.toUpperCase(first));
            int next = Character.charCount(first);
            if (next < token.length()) {
                out.append(token.substring(next).toLowerCase(Locale.ROOT));
            }
        }
        return sanitize(out.toString());
    }

    /** Reads the player's biome only when in bounds and the chunk is already loaded (no sync chunk loads). */
    static String readBiomeSafe(ServerPlayer p) {
        if (p == null) return "";
        ServerLevel level = p.level();
        BlockPos pos = p.blockPosition();
        if (!level.isInWorldBounds(pos)) return "";
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return "";
        String path = level.getBiome(pos).unwrapKey()
            .map(key -> key.identifier().getPath())
            .orElse("");
        return formatBiomeName(path);
    }

    static String formatClock(long dayTime) {
        long ticks = Math.floorMod(dayTime, 24000L);
        long shifted = (ticks + 6000L) % 24000L;
        int hours = (int) (shifted / 1000L);
        int minutes = (int) (((shifted % 1000L) * 60L) / 1000L);
        return String.format(Locale.ROOT, "%02d:%02d", hours, minutes);
    }

    static String formatWorldClock(ServerLevel level) {
        if (level == null || level.dimensionType().hasFixedTime() || level.dimensionType().defaultClock().isEmpty()) {
            return "--:--";
        }
        return formatClock(level.getDefaultClockTime());
    }

    /** Maps MC yaw (0 = S/+Z, 90 = W/-X, 180/-180 = N/-Z, -90 = E/+X) to an 8-way compass label. */
    static String formatFacing(float yRot) {
        if (!Float.isFinite(yRot)) return "--";
        float wrapped = Mth.wrapDegrees(yRot);
        int index = Math.floorMod(Mth.floor((double) wrapped / 45.0 + 0.5), 8);
        return COMPASS_POINTS[index];
    }

    static String formatArmorPercent(long remaining, long max) {
        if (max <= 0L) return "--";
        long clamped = Math.clamp(remaining, 0L, max);
        if (clamped == 0L) return "0%";
        if (clamped == max) return "100%";
        long pct;
        if (clamped <= MAX_SAFE_HUNDRED) {
            pct = (clamped * 100L) / max;
        } else {
            pct = BigInteger.valueOf(clamped)
                .multiply(HUNDRED)
                .divide(BigInteger.valueOf(max))
                .longValue();
        }
        return pct + "%";
    }

    private static long saturatingAdd(long a, long b) {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE;
        return a + b;
    }

    private static String computeArmorPercent(ServerPlayer p) {
        if (p == null) return "--";
        long totalRemaining = 0L;
        long totalMax = 0L;
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack stack = p.getItemBySlot(slot);
            if (stack.isEmpty() || !stack.isDamageableItem()) continue;
            int max = stack.getMaxDamage();
            if (max <= 0) continue;
            long remaining = Math.clamp((long) max - (long) stack.getDamageValue(), 0L, (long) max);
            totalRemaining = saturatingAdd(totalRemaining, remaining);
            totalMax = saturatingAdd(totalMax, max);
        }
        return formatArmorPercent(totalRemaining, totalMax);
    }

    static String formatArmorDurability(ServerPlayer p) {
        return "Armor " + computeArmorPercent(p);
    }

    static String formatCompactLine(
        String coords, String biome, String clock, String compass, String armor, int maxCodePoints
    ) {
        if (maxCodePoints <= 0) return "";
        String cCoords = sanitize(coords);
        String cBiome = sanitize(biome);
        String cClock = sanitize(clock);
        String cCompass = sanitize(compass);
        String cArmor = sanitize(armor);

        List<String> all = new ArrayList<>(5);
        if (!cCoords.isEmpty()) all.add(cCoords);
        if (!cBiome.isEmpty()) all.add(cBiome);
        if (!cClock.isEmpty()) all.add(cClock);
        if (!cCompass.isEmpty()) all.add(cCompass);
        if (!cArmor.isEmpty()) all.add(cArmor);
        if (all.isEmpty()) return "";

        String full = String.join(SEPARATOR, all);
        if (full.codePointCount(0, full.length()) <= maxCodePoints) {
            return capCompactLine(full, maxCodePoints);
        }

        List<String> priority = new ArrayList<>(4);
        if (!cCoords.isEmpty()) priority.add(cCoords);
        if (!cClock.isEmpty()) priority.add(cClock);
        if (!cCompass.isEmpty()) priority.add(cCompass);
        if (!cArmor.isEmpty()) priority.add(cArmor);

        if (priority.isEmpty()) {
            return capCompactLine(cBiome, maxCodePoints);
        }

        String base = String.join(SEPARATOR, priority);
        int baseLen = base.codePointCount(0, base.length());
        if (baseLen <= maxCodePoints) {
            if (!cBiome.isEmpty()) {
                int avail = maxCodePoints - baseLen - SEPARATOR.codePointCount(0, SEPARATOR.length());
                if (avail >= 4) {
                    String shortBiome = capCompactLine(cBiome, avail);
                    if (!shortBiome.isEmpty()) {
                        return base + SEPARATOR + shortBiome;
                    }
                }
            }
            return base;
        }

        while (priority.size() > 1) {
            priority.remove(priority.size() - 1);
            String candidate = String.join(SEPARATOR, priority);
            if (candidate.codePointCount(0, candidate.length()) <= maxCodePoints) {
                return candidate;
            }
        }
        return capCompactLine(priority.get(0), maxCodePoints);
    }

    private static String renderModulesLine(ServerPlayer p, Settings s) {
        boolean reduced = isReducedDebugInfo(p);
        boolean compact = s.compact();
        int cap = compact ? MAX_COMPACT_CODE_POINTS : MAX_OVERLAY_CODE_POINTS;
        String coords = "";
        String biome = "";
        String clock = "";
        String compass = "";
        String armor = "";
        int requested = 0;

        if (s.coords()) {
            requested++;
            if (!reduced) {
                BlockPos pos = p.blockPosition();
                coords = compact
                    ? pos.getX() + "," + pos.getY() + "," + pos.getZ()
                    : "XYZ " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
            }
        }
        if (s.biome()) {
            requested++;
            if (!reduced) {
                biome = readBiomeSafe(p);
            }
        }
        if (s.clock()) {
            requested++;
            clock = formatWorldClock(p.level());
        }
        if (s.compass()) {
            requested++;
            compass = formatFacing(p.getYRot());
        }
        if (s.armor()) {
            requested++;
            String pct = computeArmorPercent(p);
            armor = compact ? "A" + pct : "Armor " + pct;
        }
        if (coords.isEmpty() && biome.isEmpty() && clock.isEmpty() && compass.isEmpty() && armor.isEmpty()) {
            if (requested > 0 && reduced) {
                return capOverlay(compact ? "HUD: restricted" : "HUD: hidden (reduced debug)", cap);
            }
            return capOverlay(compact ? "HUD: none (/hud)" : "HUD: no modules (/hud)", cap);
        }
        if (compact) {
            return formatCompactLine(coords, biome, clock, compass, armor, cap);
        }
        List<String> parts = new ArrayList<>(5);
        if (!coords.isEmpty()) parts.add(coords);
        if (!biome.isEmpty()) parts.add(biome);
        if (!clock.isEmpty()) parts.add(clock);
        if (!compass.isEmpty()) parts.add(compass);
        if (!armor.isEmpty()) parts.add(armor);
        return capOverlay(String.join(SEPARATOR, parts), cap);
    }

    static String renderHudLine(ServerPlayer p, Settings s) {
        if (s == null || !s.enabled() || !eligiblePlayer(p)) {
            return "";
        }
        return renderModulesLine(p, s);
    }

    // ---- Tick rate-limiting, action-bar yielding & runtime cleanup ------------------------------

    static void clearRuntimeState(UUID id) {
        if (id != null) {
            RUNTIME.remove(id);
            LAST_REFUSAL.remove(id);
            PENDING_SAVES.remove(id);
        }
    }

    static void resetRuntimeState() {
        RUNTIME.clear();
        LAST_REFUSAL.clear();
        PENDING_SAVES.clear();
        saveCount = 0L;
    }

    static int runtimeStateCount() {
        return RUNTIME.size();
    }

    private static void applyYield(
        UUID id, RuntimeState prev, GameModes.Mode mode, MinecraftServer server, long now, long ticks
    ) {
        if (now < 0L || ticks <= 0L) return;
        long prevRemaining = prev != null && isWithinWindow(now, prev.yieldStartTick(), prev.yieldDurationTicks())
            ? (prev.yieldDurationTicks() - (now - prev.yieldStartTick()))
            : 0L;
        long mergedDuration = Math.max(prevRemaining, ticks);
        RUNTIME.put(id, new RuntimeState(
            false,
            prev != null ? prev.lastSentTick() : now,
            mode,
            server,
            "",
            now,
            mergedDuration
        ));
    }

    /**
     * Yields the action bar to another overlay notice for the default {@link #YIELD_TICKS} window.
     * Intended for post-merge callers such as {@code WaystoneCompass} and transient notices.
     */
    static void yieldHud(ServerPlayer p) {
        yieldHud(p, YIELD_TICKS);
    }

    /** Yields both Quick HUD and Waystone guide to a transient overlay notice for the given ticks. */
    /**
     * Yields both Quick HUD and any active WaystoneCompass guide for transient notices.
     * Intentional exceptions that bypass {@code yieldHud}: QuickHudPanel itself,
     * WaystoneCompass persistent guide (uses {@link #yieldHudOnly}), WorldInspect live inspect
     * loop (handled on its poll cadence), and ModeMaps (runs only in MINIGAMES/ADVENTURE where
     * neither QuickHudPanel nor WaystoneCompass runs).
     */
    static void yieldHud(ServerPlayer p, int ticks) {
        if (p == null || ticks <= 0 || !isCurrentPlayer(p)) return;
        yieldHudOnly(p, ticks);
        WaystoneCompass.yieldGuide(p, ticks);
    }

    /** Yields only Quick HUD (used by WaystoneCompass so persistent guides do not self-suppress). */
    static void yieldHudOnly(ServerPlayer p, int ticks) {
        if (p == null || ticks <= 0 || !isCurrentPlayer(p)) return;
        MinecraftServer server = p.level().getServer();
        long now = currentClock(server);
        if (now < 0L) return;
        UUID id = p.getUUID();
        RuntimeState prev = RUNTIME.get(id);
        if (prev != null && prev.lastServer() != server) {
            prev = null;
        }
        applyYield(id, prev, prev != null ? prev.lastMode() : safeMode(p), server, now, ticks);
    }

    private static boolean isWorldInspectActive(ServerPlayer p) {
        return WorldInspect.isEnabled(p)
            && WorldInspect.inspectAllowed(p)
            && InfinityJourney.emptyScreen(p)
            && WorldInspect.inspectTarget(p) != null;
    }

    private static void clearHudAndStaleOverlay(ServerPlayer p) {
        if (p == null) return;
        RuntimeState prev = RUNTIME.remove(p.getUUID());
        if (prev != null && prev.hasSent() && isCurrentPlayer(p) && !p.isSpectator()) {
            MinecraftServer server = p.level().getServer();
            long now = currentClock(server);
            if (server == prev.lastServer()
                && !isWithinWindow(now, prev.yieldStartTick(), prev.yieldDurationTicks())
                && isWithinWindow(now, prev.lastSentTick(), OVERLAY_OWNERSHIP_WINDOW_TICKS)
                && ConcertStage.current(p) == null
                && !WaystoneCompass.isGuideActive(p)
                && !isWorldInspectActive(p)) {
                p.sendOverlayMessage(Component.empty());
            }
        }
    }

    private static void markDirtyForResend(UUID id) {
        RuntimeState prev = RUNTIME.get(id);
        if (prev != null) {
            RUNTIME.put(id, new RuntimeState(
                false,
                prev.lastSentTick(),
                prev.lastMode(),
                prev.lastServer(),
                "",
                prev.yieldStartTick(),
                prev.yieldDurationTicks()
            ));
        }
    }

    static void tick(MinecraftServer server) {
        if (server == null) return;
        long now = currentClock(server);
        RUNTIME.entrySet().removeIf(entry ->
            entry.getValue().lastServer() == server
                && server.getPlayerList().getPlayer(entry.getKey()) == null);
        LAST_REFUSAL.entrySet().removeIf(entry ->
            entry.getValue().server() == server
                && (server.getPlayerList().getPlayer(entry.getKey()) == null
                    || !isWithinWindow(now, entry.getValue().tick(), REFUSAL_COOLDOWN_TICKS)));
        PENDING_SAVES.entrySet().removeIf(entry ->
            entry.getValue().server() == server
                && !entry.getValue().dirty()
                && server.getPlayerList().getPlayer(entry.getKey()) == null);

        boolean inspectPollTick = now >= 0L && Math.floorMod(now, (long) WorldInspect.HUD_INTERVAL_TICKS) == 0L;

        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            UUID id = p.getUUID();
            PendingSave pending = PENDING_SAVES.get(id);
            if (pending != null && pending.dirty() && pending.server() == server
                && !isWithinWindow(now, pending.lastDiskFlushTick(), MENU_SAVE_COOLDOWN_TICKS)) {
                flushPendingSave(p);
            }
            if (!eligiblePlayer(p) || !writable(p)) {
                clearHudAndStaleOverlay(p);
                continue;
            }
            GameModes.Mode mode = safeMode(p);
            Settings s = settings(p, mode);
            if (!s.enabled()) {
                clearHudAndStaleOverlay(p);
                continue;
            }

            RuntimeState prev = RUNTIME.get(id);
            if (prev != null && (prev.lastServer() != server || prev.lastMode() != mode)) {
                if (prev.lastMode() != mode) {
                    LAST_REFUSAL.remove(id);
                }
                prev = null;
                RUNTIME.remove(id);
            }

            // Pause HUD sends while any menu screen is open or the inventory cursor holds an item;
            // resume cleanly once empty.
            if (!InfinityJourney.emptyScreen(p)) {
                if (prev != null && prev.hasSent()) {
                    RUNTIME.put(id, new RuntimeState(
                        false,
                        prev.lastSentTick(),
                        prev.lastMode(),
                        prev.lastServer(),
                        "",
                        prev.yieldStartTick(),
                        prev.yieldDurationTicks()
                    ));
                }
                continue;
            }

            // Yield cleanly to active ConcertStage cues without editing ConcertStage.java.
            if (ConcertStage.current(p) != null) {
                applyYield(id, prev, mode, server, now, YIELD_TICKS);
                continue;
            }

            // Yield cleanly to an active WaystoneCompass guide across all tick phases.
            if (WaystoneCompass.isGuideActive(p)) {
                applyYield(id, prev, mode, server, now, YIELD_TICKS);
                continue;
            }

            // Yield cleanly to WorldInspect on its 5-tick poll cadence without per-tick raycasts.
            if (inspectPollTick && isWorldInspectActive(p)) {
                applyYield(id, prev, mode, server, now, YIELD_TICKS);
                continue;
            }

            if (prev != null && isWithinWindow(now, prev.yieldStartTick(), prev.yieldDurationTicks())) {
                continue;
            }

            String line = renderHudLine(p, s);
            if (line.isEmpty()) {
                clearHudAndStaleOverlay(p);
                continue;
            }

            boolean shouldSend = prev == null
                || !prev.hasSent()
                || (!line.equals(prev.lastSent()) && shouldRefreshSteady(now, prev.lastSentTick(), MIN_SEND_INTERVAL_TICKS))
                || shouldRefreshSteady(now, prev.lastSentTick(), REFRESH_INTERVAL_TICKS);
            if (!shouldSend) {
                continue;
            }

            if (!inspectPollTick && isWorldInspectActive(p)) {
                applyYield(id, prev, mode, server, now, YIELD_TICKS);
                continue;
            }

            long yieldStart = prev != null ? prev.yieldStartTick() : -1L;
            long yieldDuration = prev != null ? prev.yieldDurationTicks() : 0L;
            if (!isWithinWindow(now, yieldStart, yieldDuration)) {
                yieldStart = -1L;
                yieldDuration = 0L;
            }
            RUNTIME.put(id, new RuntimeState(true, now, mode, server, line, yieldStart, yieldDuration));
            p.sendOverlayMessage(Component.literal(line));
        }
    }

    // ---- Commands (/hud) ------------------------------------------------------------------------

    private static Boolean parseOnOff(String raw) {
        if (raw == null) return null;
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("on".equals(normalized)) return Boolean.TRUE;
        if ("off".equals(normalized)) return Boolean.FALSE;
        return null;
    }

    private static boolean guardCommand(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return false;
        if (!eligiblePlayer(p)) {
            sayRefusal(p, REFUSED_INELIGIBLE);
            return false;
        }
        if (!writable(p)) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return false;
        }
        return true;
    }

    static int openMenu(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        if (p.isSleeping()) {
            sayRefusal(p, REFUSED_SLEEPING);
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            sayRefusal(p, REFUSED_SCREEN);
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null) {
            sayRefusal(p, REFUSED_INELIGIBLE);
            return 0;
        }
        GameType openGameType = p.gameMode.getGameModeForPlayer();
        SimpleContainer chest = new SimpleContainer(MENU_SIZE);
        populateView(chest, p, settings(p, mode), mode);
        p.openMenu(new SimpleMenuProvider(
            (sync, inv, who) -> new Handler(sync, inv, chest, p, mode, openGameType),
            Component.literal(sanitize("Quick HUD Panel"))
        ));
        return p.containerMenu instanceof Handler ? 1 : 0;
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!guardCommand(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        Settings next = current.withEnabled(enabled);
        SaveResult result = saveSettings(p, mode, next);
        if (result == SaveResult.REFUSED) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return 0;
        }
        if (result == SaveResult.UNCHANGED) {
            if (!enabled) clearHudAndStaleOverlay(p);
            say(p, "Quick HUD [" + mode.name() + "] is already " + (enabled ? "ON" : "OFF") + ".");
            return 1;
        }
        if (!enabled) {
            clearHudAndStaleOverlay(p);
        } else {
            markDirtyForResend(p.getUUID());
        }
        refreshOpenMenuIfPresent(p, mode);
        playToggleSound(p, enabled);
        say(p, enabled
            ? "Quick HUD [" + mode.name() + "] ON (" + enabledModuleCount(next) + "/5 modules, compact="
                + (next.compact() ? "ON" : "OFF") + "). Use /hud to customize."
            : "Quick HUD [" + mode.name() + "] OFF.");
        return 1;
    }

    static int toggleEnabled(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        return setEnabled(p, !settings(p).enabled());
    }

    static int enableAll(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        Settings next = new Settings(true, current.compact(), true, true, true, true, true);
        SaveResult result = saveSettings(p, mode, next);
        if (result == SaveResult.REFUSED) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return 0;
        }
        if (result == SaveResult.UNCHANGED) {
            say(p, "Quick HUD [" + mode.name() + "] already has all 5 modules ON (compact="
                + (next.compact() ? "ON" : "OFF") + ").");
            return 1;
        }
        markDirtyForResend(p.getUUID());
        refreshOpenMenuIfPresent(p, mode);
        playToggleSound(p, true);
        say(p, "Quick HUD [" + mode.name() + "] ON with all 5 modules enabled (compact="
            + (next.compact() ? "ON" : "OFF") + ").");
        return 1;
    }

    static int applyPreset(ServerPlayer p, String rawPreset) {
        if (!guardCommand(p)) return 0;
        String normalized = rawPreset == null ? "" : rawPreset.trim().toLowerCase(Locale.ROOT);
        Settings next = switch (normalized) {
            case "compact" -> new Settings(true, true, true, true, true, true, true);
            case "full" -> new Settings(true, false, true, true, true, true, true);
            case "minimal" -> new Settings(true, true, true, false, true, false, false);
            default -> null;
        };
        if (next == null) {
            sayRefusal(p, "Unknown HUD preset. Use compact, full, or minimal.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        SaveResult result = saveSettings(p, mode, next);
        if (result == SaveResult.REFUSED) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return 0;
        }
        if (result == SaveResult.UNCHANGED) {
            say(p, "Quick HUD [" + mode.name() + "] is already using the " + normalized + " preset.");
            return 1;
        }
        markDirtyForResend(p.getUUID());
        refreshOpenMenuIfPresent(p, mode);
        playToggleSound(p, true);
        say(p, "Quick HUD [" + mode.name() + "] preset set to " + normalized
            + " (" + enabledModuleCount(next) + "/5 modules, compact=" + (next.compact() ? "ON" : "OFF") + ").");
        return 1;
    }

    static int setCompact(ServerPlayer p, boolean compact) {
        if (!guardCommand(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        Settings next = current.withCompact(compact);
        SaveResult result = saveSettings(p, mode, next);
        if (result == SaveResult.REFUSED) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return 0;
        }
        if (result == SaveResult.UNCHANGED) {
            say(p, "Quick HUD compact mode is already " + (compact ? "ON" : "OFF") + ".");
            return 1;
        }
        markDirtyForResend(p.getUUID());
        refreshOpenMenuIfPresent(p, mode);
        playToggleSound(p, compact);
        say(p, "Quick HUD compact mode [" + mode.name() + "] set to " + (compact ? "ON (<=45 chars)" : "OFF (<=120 chars)")
            + " (master HUD is " + (next.enabled() ? "ON" : "OFF") + ").");
        return 1;
    }

    static int toggleCompact(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        return setCompact(p, !settings(p).compact());
    }

    static int setModule(ServerPlayer p, String rawModule, String rawState) {
        if (!guardCommand(p)) return 0;
        Module module = Module.byKey(rawModule);
        if (module == null) {
            sayRefusal(p, "Unknown HUD module. Use coords, biome, clock, compass, or armor.");
            return 0;
        }
        Boolean value = parseOnOff(rawState);
        if (value == null) {
            sayRefusal(p, "State must be on or off.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        Settings next = current.withModule(module, value);
        SaveResult result = saveSettings(p, mode, next);
        if (result == SaveResult.REFUSED) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return 0;
        }
        if (result == SaveResult.UNCHANGED) {
            say(p, "HUD module " + module.label + " is already " + (value ? "ON" : "OFF") + ".");
            return 1;
        }
        markDirtyForResend(p.getUUID());
        refreshOpenMenuIfPresent(p, mode);
        playToggleSound(p, value);
        say(p, "HUD module " + module.label + " set to " + (value ? "ON" : "OFF")
            + " (master HUD is " + (next.enabled() ? "ON" : "OFF") + ").");
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        Settings s = settings(p, mode);
        StringBuilder modules = new StringBuilder();
        for (Module module : Module.values()) {
            if (!modules.isEmpty()) modules.append(", ");
            modules.append(module.key).append('=').append(s.isEnabled(module) ? "ON" : "OFF");
        }
        String preview = s.enabled() ? renderHudLine(p, s) : renderModulesLine(p, s);
        String reducedNote = isReducedDebugInfo(p) ? " (reduced debug: coords & biome hidden)" : "";
        say(p, "Quick HUD [" + mode.name() + "]: " + (s.enabled() ? "ON" : "OFF")
            + SEPARATOR + "compact=" + (s.compact() ? "ON" : "OFF")
            + SEPARATOR + modules
            + reducedNote
            + SEPARATOR + "Preview: " + preview);
        return 1;
    }

    static int resetSettings(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        SaveResult result = saveSettings(p, mode, DEFAULT_SETTINGS);
        if (result == SaveResult.REFUSED) {
            sayRefusal(p, REFUSED_UNWRITABLE);
            return 0;
        }
        clearHudAndStaleOverlay(p);
        if (result == SaveResult.SAVED) {
            refreshOpenMenuIfPresent(p, mode);
            playToggleSound(p, false);
        }
        say(p, result == SaveResult.UNCHANGED
            ? "Quick HUD [" + mode.name() + "] is already at defaults (OFF, compact=OFF, all 5 modules ON)."
            : "Quick HUD [" + mode.name() + "] reset to defaults (OFF, compact=OFF, all 5 modules ON).");
        return 1;
    }

    static int showHelp(ServerPlayer p) {
        if (!guardCommand(p)) return 0;
        say(p, "Quick HUD commands: /hud, /hud menu, /hud on, /hud off, /hud toggle, /hud all, "
            + "/hud preset <compact|full|minimal>, /hud compact [on|off], "
            + "/hud set <coords|biome|clock|compass|armor> <on|off>, "
            + "/hud status, /hud reset, /hud help.");
        return 1;
    }

    private static int enabledModuleCount(Settings s) {
        int count = 0;
        for (Module module : Module.values()) {
            if (s.isEnabled(module)) count++;
        }
        return count;
    }

    private static void refreshOpenMenuIfPresent(ServerPlayer p, GameModes.Mode mode) {
        if (p != null && p.containerMenu instanceof Handler handler
            && handler.owner == p && handler.connection == p.connection && handler.mode == mode) {
            handler.lastReducedDebug = isReducedDebugInfo(p);
            handler.refreshView();
            handler.sendAllDataToRemote();
        }
    }

    // ---- Guarded 27-slot Chest Menu -------------------------------------------------------------

    private static void setIcon(SimpleContainer view, int slot, Item item, boolean glint, String name, String... lore) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(sanitize(name)));
        stack.set(DataComponents.LORE, new ItemLore(
            Arrays.stream(lore)
                .map(QuickHudPanel::sanitize)
                .map(Component::literal)
                .map(c -> (Component) c)
                .toList()));
        if (glint) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        view.setItem(slot, stack);
    }

    private static void populateView(SimpleContainer view, ServerPlayer owner, Settings s, GameModes.Mode mode) {
        for (int i = 0; i < view.getContainerSize(); i++) {
            view.setItem(i, ItemStack.EMPTY);
        }

        setIcon(view, TOGGLE_SLOT, s.enabled() ? Items.DYE.lime() : Items.DYE.gray(), s.enabled(),
            "HUD Master: " + (s.enabled() ? "ON" : "OFF"),
            "Mode: " + mode.name(),
            "Click to turn your action-bar HUD " + (s.enabled() ? "OFF." : "ON."),
            "Opt-in by default; refreshes on change (10t min) or every 25 ticks.");

        boolean reduced = isReducedDebugInfo(owner);
        for (Module module : Module.values()) {
            boolean on = s.isEnabled(module);
            String description = switch (module) {
                case COORDS -> reduced
                    ? "Hidden while reducedDebugInfo is active."
                    : "Shows your current block XYZ position.";
                case BIOME -> reduced
                    ? "Hidden while reducedDebugInfo is active."
                    : "Shows loaded biome name (never forces chunk loads).";
                case CLOCK -> "Shows 24-hour world clock time.";
                case COMPASS -> "Shows 8-way cardinal/intercardinal facing.";
                case ARMOR -> "Shows combined remaining armor durability %.";
            };
            setIcon(view, module.slot, module.icon, on,
                module.label + ": " + (on ? "ON" : "OFF"),
                description,
                "Click to toggle this module.");
        }

        setIcon(view, COMPACT_SLOT, Items.SPYGLASS, s.compact(),
            "Compact Mode: " + (s.compact() ? "ON" : "OFF"),
            "ON: short Bedrock-friendly line (<= 45 chars).",
            "OFF: full line (<= 120 chars).",
            "Click to toggle compact mode.");

        String preview = renderModulesLine(owner, s);
        setIcon(view, PREVIEW_SLOT, Items.PAPER, s.enabled(),
            "HUD Preview",
            preview,
            s.enabled() ? "Active on your action bar." : "HUD is currently OFF (preview only).");

        boolean allOn = enabledModuleCount(s) == Module.values().length;
        setIcon(view, ENABLE_ALL_SLOT, Items.EMERALD, s.enabled() && allOn,
            "Enable All",
            "Turns the HUD ON and enables all 5 modules.",
            "Current modules enabled: " + enabledModuleCount(s) + "/5.");

        setIcon(view, RESET_SLOT, Items.REDSTONE, false,
            "Reset Defaults",
            "Sets HUD to OFF, compact OFF, all 5 modules ON.");

        setIcon(view, CLOSE_SLOT, Items.BARRIER, false,
            "Close");
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final GameType openGameType;
        final SimpleContainer chest;
        private boolean lastReducedDebug;

        Handler(int sync, Inventory inv, SimpleContainer chest, ServerPlayer owner,
                GameModes.Mode mode, GameType openGameType) {
            super(MenuType.GENERIC_9x3, sync, inv, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.openGameType = openGameType;
            this.chest = chest;
            this.lastReducedDebug = isReducedDebugInfo(owner);
        }

        private void refreshView() {
            populateView(chest, owner, settings(owner, mode), mode);
        }

        private void syncPrivacyIfChanged() {
            boolean reducedNow = isReducedDebugInfo(owner);
            if (reducedNow != lastReducedDebug) {
                lastReducedDebug = reducedNow;
                refreshView();
                sendAllDataToRemote();
            }
        }

        private void finishClick(SaveResult result, boolean positive, boolean clearOverlay) {
            if (result == SaveResult.REFUSED) {
                sayRefusal(owner, REFUSED_UNWRITABLE);
            } else if (result == SaveResult.SAVED) {
                if (clearOverlay) clearHudAndStaleOverlay(owner);
                else markDirtyForResend(owner.getUUID());
                playToggleSound(owner, positive);
            }
            if (stillValid(owner)) {
                refreshView();
                sendAllDataToRemote();
            } else {
                owner.closeContainer();
            }
        }

        @Override public boolean stillValid(Player p) {
            boolean valid = p == owner
                && owner.connection == connection
                && connection.isAcceptingMessages()
                && owner.containerMenu == this
                && eligiblePlayer(owner)
                && writable(owner)
                && !owner.isSleeping()
                && owner.level() == world
                && safeMode(owner) == mode
                && owner.gameMode.getGameModeForPlayer() == openGameType;
            if (valid) {
                syncPrivacyIfChanged();
            }
            return valid;
        }

        @Override public void removed(Player p) {
            super.removed(p);
            flushPendingSave(owner);
        }

        @Override public ItemStack quickMoveStack(Player p, int slot) {
            return ItemStack.EMPTY;
        }

        @Override public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
            return false;
        }

        @Override public boolean canDragTo(Slot slot) {
            return false;
        }

        @Override public void clicked(int slot, int button, ContainerInput action, Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this) return;
            if (!stillValid(p)) {
                owner.closeContainer();
                return;
            }
            syncPrivacyIfChanged();
            if ((action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || (button != 0 && button != 1)
                || !getCarried().isEmpty()
                || slot < 0
                || slot >= MENU_SIZE) {
                sendAllDataToRemote();
                return;
            }
            if (slot == CLOSE_SLOT) {
                owner.closeContainer();
                return;
            }
            if (slot == TOGGLE_SLOT) {
                Settings current = settings(owner, mode);
                Settings next = current.withEnabled(!current.enabled());
                finishClick(saveSettings(owner, mode, next, true), next.enabled(), !next.enabled());
                return;
            }
            if (slot == COMPACT_SLOT) {
                Settings current = settings(owner, mode);
                Settings next = current.withCompact(!current.compact());
                finishClick(saveSettings(owner, mode, next, true), next.compact(), false);
                return;
            }
            Module module = Module.atSlot(slot);
            if (module != null) {
                Settings current = settings(owner, mode);
                Settings next = current.withModule(module, !current.isEnabled(module));
                finishClick(saveSettings(owner, mode, next, true), next.isEnabled(module), false);
                return;
            }
            if (slot == ENABLE_ALL_SLOT) {
                Settings current = settings(owner, mode);
                Settings next = new Settings(true, current.compact(), true, true, true, true, true);
                finishClick(saveSettings(owner, mode, next, true), true, false);
                return;
            }
            if (slot == RESET_SLOT) {
                finishClick(saveSettings(owner, mode, DEFAULT_SETTINGS, true), false, true);
                return;
            }
            if (slot == PREVIEW_SLOT) {
                if (stillValid(owner)) {
                    refreshView();
                    sendAllDataToRemote();
                } else {
                    owner.closeContainer();
                }
                return;
            }
            sendAllDataToRemote();
        }
    }
}
