package dev.convergence;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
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
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

/**
 * Server-side Vanilla+ QoL status & crossplay preferences panel (/qolpanel).
 * Strictly read-only across all 9 shipped QoL features (zero mutations or saves when inspecting),
 * with a single mode-isolated {@code compact} view preference persisted under
 * {@code qol_polish_pack_v1}. Never touches /qol (owned by CommunityEssentials).
 */
final class QoLPolishPack {
    static final String STATE_KEY = "qol_polish_pack_v1";
    static final int STATE_FORMAT = 1;
    static final String KEY_FORMAT = "format";
    static final String KEY_COMPACT = "compact";

    static final int MENU_SIZE = 27;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    private static final int MAX_GUIDE_NOTICE_CODE_POINTS = 72;
    static final long COMPACT_CLICK_DEBOUNCE_TICKS = 10L;
    static final long REFUSAL_COOLDOWN_TICKS = 20L;
    private static final int MAX_REFUSAL_ENTRIES = 2048;

    static final String LOCKED_STATUS = "Locked (newer save)";

    static final int GUIDE_SLOT = 4;
    static final int WORLD_INSPECT_SLOT = 9;
    static final int AUTO_TOOL_SWAP_SLOT = 10;
    static final int CROP_HARVESTER_SLOT = 11;
    static final int ENDER_POUCH_SLOT = 12;
    static final int ITEM_MAGNET_SLOT = 13;
    static final int BOUNTY_BOARD_SLOT = 14;
    static final int COMMUNITY_ESSENTIALS_SLOT = 15;
    static final int TRADE_CYCLE_SLOT = 16;
    static final int DISPLAY_CRAFT_SLOT = 17;
    static final int COMPACT_SLOT = 21;
    static final int TEXT_SUMMARY_SLOT = 22;
    static final int CLOSE_SLOT = 26;

    private static final Set<String> KNOWN_MODE_KEYS = buildKnownModeKeys();
    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new HashMap<>();

    private QoLPolishPack() {}

    private static Set<String> buildKnownModeKeys() {
        Set<String> keys = new HashSet<>();
        for (GameModes.Mode m : GameModes.Mode.values()) {
            keys.add(modeKey(m));
        }
        return Set.copyOf(keys);
    }

    enum Feature {
        WORLD_INSPECT(WORLD_INSPECT_SLOT, "World Inspect", "Inspect", "/inspect", "/inspect [on|off|now]", Items.SPYGLASS),
        AUTO_TOOL_SWAP(AUTO_TOOL_SWAP_SLOT, "Auto Tool Swap", "AutoTool", "/autotool", "/autotool [on|off|protect on|off]", Items.IRON_PICKAXE),
        CROP_HARVESTER(CROP_HARVESTER_SLOT, "Crop Harvester", "Scythe", "/scythe", "/scythe [on|off|status]", Items.IRON_HOE),
        ENDER_POUCH(ENDER_POUCH_SLOT, "Ender Pouch", "EnderPouch", "/echest", "/echest [on|off|status]", Items.ENDER_CHEST),
        ITEM_MAGNET(ITEM_MAGNET_SLOT, "Item Magnet", "Magnet", "/magnet", "/magnet [on|off|range 3-8|mode all|xp_only]", Items.LODESTONE),
        BOUNTY_BOARD(BOUNTY_BOARD_SLOT, "Bounty Board", "Bounty", "/bounty", "/bounty [status|claim|reroll]", Items.EMERALD),
        COMMUNITY_ESSENTIALS(COMMUNITY_ESSENTIALS_SLOT, "Community QoL", "QoL", "/qol", "/qol [harvest|doors|death_coords on|off] · /sort · /quickstack · /coords", Items.CHEST),
        TRADE_CYCLE(TRADE_CYCLE_SLOT, "Trade Cycle", "Trade", "/rerolltrade", "/rerolltrade [on|off|status]", Items.LECTERN),
        DISPLAY_CRAFT(DISPLAY_CRAFT_SLOT, "Display Craft", "Display", "/display", "/display [help|arms|plate|invisible|wax|unwax|reveal|pose]", Items.ARMOR_STAND);

        final int slot;
        final String label;
        final String shortLabel;
        final String rootCommand;
        final String commandHint;
        final Item icon;

        Feature(int slot, String label, String shortLabel, String rootCommand, String commandHint, Item icon) {
            this.slot = slot;
            this.label = label;
            this.shortLabel = shortLabel;
            this.rootCommand = rootCommand;
            this.commandHint = commandHint;
            this.icon = icon;
        }

        static Feature atSlot(int slot) {
            for (Feature f : values()) {
                if (f.slot == slot) return f;
            }
            return null;
        }
    }

    record FeatureStatus(Feature feature, String status, boolean glint, boolean locked, String detail) {}

    static void register() {
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (handler == null || handler.player == null) return;
            ServerPlayer player = handler.player;
            ServerPlayer active = server.getPlayerList().getPlayer(player.getUUID());
            // Session-identity check: an old session's disconnect must never disturb a replacement session.
            if (active != null && active != player) return;
            // Retain active refusal rate-limits across disconnect/reconnect; prune only expired entries.
            ServerLevel overworld = server.overworld();
            if (overworld != null) {
                pruneExpiredRefusals(overworld.getGameTime());
            } else if (player.level() != null) {
                pruneExpiredRefusals(player.level().getLevelData().getGameTime());
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_REFUSAL_TICK.clear());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("qolpanel")
                .executes(ctx -> open(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("open").executes(ctx -> open(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("text").executes(ctx -> textCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("status").executes(ctx -> textCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("summary").executes(ctx -> textCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("compact")
                    .executes(ctx -> toggleCompactCommand(ctx.getSource().getPlayerOrException()))
                    .then(Commands.literal("on").executes(ctx -> setCompactCommand(ctx.getSource().getPlayerOrException(), true)))
                    .then(Commands.literal("off").executes(ctx -> setCompactCommand(ctx.getSource().getPlayerOrException(), false))))
                .then(Commands.literal("help").executes(ctx -> helpCommand(ctx.getSource().getPlayerOrException())))
        ));
    }

    // ---- Security & eligibility guards ---------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level() != null && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        try {
            CompoundTag state = GameModes.state(p);
            if (state.contains("active") && !(state.get("active") instanceof StringTag)) return null;
            return GameModes.current(p);
        } catch (IllegalStateException ignored) {
            return null;
        }
    }

    static boolean exactGameTypeMatches(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || p.isSpectator() || p.gameMode == null) return false;
        GameType type = p.gameMode.getGameModeForPlayer();
        return switch (mode) {
            case SURVIVAL, HARDCORE -> type == GameType.SURVIVAL;
            case CREATIVE -> type == GameType.CREATIVE;
            case HUB, ADVENTURE, MINIGAMES -> type == GameType.ADVENTURE;
        };
    }

    static boolean modeMatchesLevel(GameModes.Mode mode, ServerLevel level) {
        if (mode == null || level == null) return false;
        if (mode == GameModes.Mode.SURVIVAL) {
            var dim = level.dimension();
            return dim == Level.OVERWORLD || dim == Level.NETHER || dim == Level.END;
        }
        return ("convergence:" + modeKey(mode)).equals(level.dimension().identifier().toString());
    }

    static boolean usable(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()) {
            return false;
        }
        GameModes.Mode mode = safeMode(p);
        return mode != null && modeMatchesLevel(mode, p.level()) && exactGameTypeMatches(p, mode);
    }

    static String modeKey(GameModes.Mode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    static long currentTick(ServerPlayer p) {
        var server = p.level().getServer();
        ServerLevel overworld = server != null ? server.overworld() : null;
        return overworld != null ? overworld.getGameTime() : p.level().getLevelData().getGameTime();
    }

    // ---- Text sanitization & rate-limited notices ----------------------------------------------

    /**
     * Strips Minecraft formatting pairs (§.), stray §, ISO control chars, Unicode FORMAT code points,
     * and Bedrock PUA controller glyphs (U+E000..U+F8FF).
     */
    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\u00A7') {
                if (i < raw.length()) {
                    i += Character.charCount(raw.codePointAt(i));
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

    private static String truncateCodePoints(String clean, int max) {
        if (clean.codePointCount(0, clean.length()) <= max) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, max));
    }

    static String capOverlay(String raw) {
        return truncateCodePoints(sanitize(raw), MAX_OVERLAY_CODE_POINTS);
    }

    private static void pruneExpiredRefusals(long now) {
        LAST_REFUSAL_TICK.values().removeIf(prev -> prev == null || (now - prev) < 0L || (now - prev) >= REFUSAL_COOLDOWN_TICKS);
    }

    static boolean allowRefusalNotice(UUID id, long now) {
        if (id == null) return false;
        Long prev = LAST_REFUSAL_TICK.get(id);
        if (prev != null) {
            long elapsed = now - prev;
            if (elapsed >= 0L && elapsed < REFUSAL_COOLDOWN_TICKS) return false;
        }
        if (LAST_REFUSAL_TICK.size() >= MAX_REFUSAL_ENTRIES && !LAST_REFUSAL_TICK.containsKey(id)) {
            pruneExpiredRefusals(now);
            if (LAST_REFUSAL_TICK.size() >= MAX_REFUSAL_ENTRIES) {
                LAST_REFUSAL_TICK.clear();
            }
        }
        LAST_REFUSAL_TICK.put(id, now);
        return true;
    }

    private static void sayRefusal(ServerPlayer p, String message) {
        if (p == null || p.isSpectator() || !isCurrentPlayer(p)) return;
        if (!allowRefusalNotice(p.getUUID(), currentTick(p))) return;
        String clean = sanitize(message);
        CommunityServer.say(p, clean);
    }

    private static void overlay(ServerPlayer p, String message) {
        if (p == null || p.isSpectator() || !isCurrentPlayer(p)) return;
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(capOverlay(message)));
    }

    private static void playClick(ServerPlayer p, float pitch) {
        if (p == null || p.isSpectator() || !isCurrentPlayer(p)) return;
        p.connection.send(new ClientboundSoundPacket(
            SoundEvents.UI_BUTTON_CLICK, SoundSource.PLAYERS,
            p.getX(), p.getY(), p.getZ(), 0.4F, pitch, p.getRandom().nextLong()));
    }

    // ---- Strict fail-closed persistence (own state: qol_polish_pack_v1) ------------------------

    /**
     * Strictly validates {@code qol_polish_pack_v1}:
     * format must be IntTag(1), only known lowercase mode keys allowed, and each mode sub-compound
     * may contain only {@code compact} as ByteTag(0 or 1). Unknown or future data fails closed.
     */
    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get(KEY_FORMAT) instanceof IntTag fmt) || fmt.value() != STATE_FORMAT) {
            return false;
        }
        for (String key : saved.keySet()) {
            if (KEY_FORMAT.equals(key)) continue;
            if (!KNOWN_MODE_KEYS.contains(key)) return false;
            if (!(saved.get(key) instanceof CompoundTag modeTag)) return false;
            if (modeTag.isEmpty() || !modeTag.contains(KEY_COMPACT)) return false;
            for (String mkey : modeTag.keySet()) {
                if (!KEY_COMPACT.equals(mkey)) return false;
                if (!(modeTag.get(mkey) instanceof ByteTag flag)) return false;
                byte raw = flag.value();
                if (raw != 0 && raw != 1) return false;
            }
        }
        return true;
    }

    /** Reads the player's own mode-scoped {@code compact} preference without mutating NBT. */
    static boolean isCompact(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !writable(p)) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return false;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        String mkey = modeKey(mode);
        if (!(saved.get(mkey) instanceof CompoundTag modeTag)) return false;
        if (!(modeTag.get(KEY_COMPACT) instanceof ByteTag flag)) return false;
        return flag.value() == 1;
    }

    /**
     * Updates the player's own mode-scoped {@code compact} flag.
     * Skips {@link PlayerPersistence#save(ServerPlayer)} on no-ops and refuses silently for Spectators.
     */
    static boolean setCompact(ServerPlayer p, boolean compact) {
        if (p == null || p.isSpectator()) return false;
        if (!usable(p)) {
            sayRefusal(p, "QoL panel settings cannot be changed right now.");
            return false;
        }
        if (!writable(p)) {
            sayRefusal(p, "Saved panel settings use a newer format and were preserved untouched.");
            return false;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !modeMatchesLevel(mode, p.level())) {
            sayRefusal(p, "QoL panel settings require a matching active mode.");
            return false;
        }
        String msg = "QoL Panel compact view [" + mode.name() + "]: " + (compact ? "ON" : "OFF");
        if (isCompact(p, mode) == compact) {
            // No-op: skip NBT mutation, PlayerPersistence.save(), and sound.
            overlay(p, msg + " (unchanged)");
            return true;
        }
        CompoundTag root = GameModes.state(p);
        CompoundTag next = root.get(STATE_KEY) instanceof CompoundTag existing ? existing.copy() : new CompoundTag();
        next.putInt(KEY_FORMAT, STATE_FORMAT);
        String mkey = modeKey(mode);
        CompoundTag modeTag = next.get(mkey) instanceof CompoundTag existingMode ? existingMode.copy() : new CompoundTag();
        modeTag.putByte(KEY_COMPACT, (byte) (compact ? 1 : 0));
        next.put(mkey, modeTag);
        root.put(STATE_KEY, next);
        PlayerPersistence.save(p);

        overlay(p, msg);
        playClick(p, compact ? 1.25F : 0.95F);
        return true;
    }

    // ---- Strictly read-only inspection of all 9 shipped QoL mods -------------------------------

    /** Validates TradeCycle's NBT directly because TradeCycle.storedFormat is private. */
    static boolean tradeCycleReadable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(TradeCycle.NBT_KEY)) return true;
        if (!(root.get(TradeCycle.NBT_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get(TradeCycle.NBT_FORMAT) instanceof IntTag fmt) || fmt.value() != TradeCycle.FORMAT) {
            return false;
        }
        if (saved.contains(TradeCycle.NBT_ENABLED)) {
            if (!(saved.get(TradeCycle.NBT_ENABLED) instanceof ByteTag flag)) return false;
            byte raw = flag.value();
            if (raw != 0 && raw != 1) return false;
        }
        return true;
    }

    static FeatureStatus readFeatureStatus(ServerPlayer p, GameModes.Mode mode, Feature feature, boolean compact) {
        boolean survivalLike = mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE;
        boolean playMode = survivalLike || mode == GameModes.Mode.CREATIVE;
        return switch (feature) {
            case WORLD_INSPECT -> {
                if (!WorldInspect.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                boolean on = WorldInspect.isEnabled(p);
                yield new FeatureStatus(feature, on ? "ON" : "OFF", on, false, "Default: OFF. Aim-block inspector.");
            }
            case AUTO_TOOL_SWAP -> {
                if (!AutoToolSwap.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                boolean on = AutoToolSwap.isEnabled(p);
                if (on && !survivalLike) {
                    yield new FeatureStatus(feature, compact ? "ON · Paused" : "ON · Paused here", false, false,
                        "Active in Survival/Hardcore only · Default: OFF · Protect ON.");
                }
                boolean protect = AutoToolSwap.isProtectDurability(p);
                String status = compact
                    ? (on ? "ON" : "OFF") + " · P:" + (protect ? "ON" : "OFF")
                    : (on ? "ON" : "OFF") + " · Protect " + (protect ? "ON" : "OFF");
                yield new FeatureStatus(feature, status, on, false, "Default: OFF · Protect ON.");
            }
            case CROP_HARVESTER -> {
                if (!CropHarvesterHoe.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                boolean on = CropHarvesterHoe.isEnabled(p);
                if (on && !playMode) {
                    yield new FeatureStatus(feature, compact ? "ON · Paused" : "ON · Paused here", false, false,
                        "Active in Survival/Hardcore/Creative.");
                }
                yield new FeatureStatus(feature, on ? "ON" : "OFF", on, false, "Default: ON. Harvests mature crops with hoe.");
            }
            case ENDER_POUCH -> {
                if (!EnderPouch.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                boolean on = EnderPouch.isEnabled(p);
                if (on && !playMode) {
                    yield new FeatureStatus(feature, compact ? "ON · Paused" : "ON · Paused here", false, false,
                        "Active in Survival/Hardcore/Creative.");
                }
                if (on && survivalLike && EnderPouch.isCombatLocked(p)) {
                    yield new FeatureStatus(feature, compact ? "ON · Combat" : "ON · Combat locked", false, false,
                        "Paused briefly after taking damage.");
                }
                yield new FeatureStatus(feature, on ? "ON" : "OFF", on, false, "Default: ON. Portable Ender Chest access.");
            }
            case ITEM_MAGNET -> {
                if (!ItemMagnet.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                ItemMagnet.Settings s = ItemMagnet.settings(p);
                String status = compact
                    ? (s.enabled() ? "ON" : "OFF") + " · " + s.range() + "b · " + s.mode()
                    : (s.enabled() ? "ON" : "OFF") + " · Range " + s.range() + " · " + s.mode();
                yield new FeatureStatus(feature, status, s.enabled(), false, "Default: OFF · Range 6 · all.");
            }
            case BOUNTY_BOARD -> {
                if (!BountyBoard.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                if (BountyBoard.eligibleMode(mode) && p.gameMode != null
                    && p.gameMode.getGameModeForPlayer() == GameType.SURVIVAL) {
                    // Strictly read-only: NEVER call BountyBoard.ensureBoard().
                    BountyBoard.Board board = BountyBoard.readBoard(p, mode);
                    if (board == null) {
                        yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                    }
                    String status = compact
                        ? board.readyCount() + "/3 · #" + board.completed
                        : "ON · " + board.readyCount() + "/3 ready · Done " + board.completed;
                    yield new FeatureStatus(feature, status, board.readyCount() > 0, false,
                        "Per-mode Survival/Hardcore contracts.");
                }
                yield new FeatureStatus(feature, "Survival/Hardcore only", false, false,
                    "Switch to Survival or Hardcore for bounties.");
            }
            case COMMUNITY_ESSENTIALS -> {
                if (!CommunityEssentials.writable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                boolean harvest = CommunityEssentials.toggleEnabled(p, CommunityEssentials.TOGGLE_HARVEST);
                boolean doors = CommunityEssentials.toggleEnabled(p, CommunityEssentials.TOGGLE_DOORS);
                boolean death = CommunityEssentials.toggleEnabled(p, CommunityEssentials.TOGGLE_DEATH_COORDS);
                String status = compact
                    ? "H:" + (harvest ? "ON" : "OFF") + " D:" + (doors ? "ON" : "OFF") + " DC:" + (death ? "ON" : "OFF")
                    : "Harvest " + (harvest ? "ON" : "OFF") + " · Doors " + (doors ? "ON" : "OFF")
                        + " · Death " + (death ? "ON" : "OFF");
                yield new FeatureStatus(feature, status, harvest && doors && death, false,
                    "Default: all ON. Includes /sort, /quickstack, /coords.");
            }
            case TRADE_CYCLE -> {
                if (!tradeCycleReadable(p)) {
                    yield new FeatureStatus(feature, LOCKED_STATUS, false, true, "Saved data preserved untouched.");
                }
                boolean on = TradeCycle.isEnabled(p);
                if (on && !playMode) {
                    yield new FeatureStatus(feature, compact ? "ON · Paused" : "ON · Paused here", false, false,
                        "Active in Survival/Hardcore/Creative.");
                }
                yield new FeatureStatus(feature, on ? "ON" : "OFF", on, false, "Default: ON. Reroll unlocked Novice Villagers.");
            }
            case DISPLAY_CRAFT -> playMode
                ? new FeatureStatus(feature, "Available", false, false, "Entity tags only · Hide frames: Java only.")
                : new FeatureStatus(feature, "Paused here", false, false, "Active in Survival/Hardcore/Creative.");
        };
    }

    static List<FeatureStatus> snapshot(ServerPlayer p, GameModes.Mode mode, boolean compact) {
        List<FeatureStatus> list = new ArrayList<>(Feature.values().length);
        for (Feature f : Feature.values()) {
            list.add(readFeatureStatus(p, mode, f, compact));
        }
        return list;
    }

    static String formatSummaryText(ServerPlayer p, GameModes.Mode mode) {
        boolean panelWritable = writable(p);
        boolean compact = panelWritable && isCompact(p, mode);
        StringBuilder sb = new StringBuilder();
        sb.append("QoL Panel [").append(mode.name()).append("] · Compact: ")
            .append(panelWritable ? (compact ? "ON" : "OFF") : LOCKED_STATUS);
        for (FeatureStatus fs : snapshot(p, mode, compact)) {
            sb.append(" · ").append(compact ? fs.feature().shortLabel : fs.feature().label)
                .append(": ").append(fs.status());
        }
        return sanitize(sb.toString());
    }

    private static void sendTextSummary(ServerPlayer p, GameModes.Mode mode) {
        boolean panelWritable = writable(p);
        boolean compact = panelWritable && isCompact(p, mode);
        List<FeatureStatus> items = snapshot(p, mode, compact);
        CommunityServer.say(p, sanitize("QoL Panel [" + mode.name() + "] · Compact: "
            + (panelWritable ? (compact ? "ON" : "OFF") : LOCKED_STATUS)));
        for (int i = 0; i < items.size(); i += 3) {
            StringBuilder line = new StringBuilder();
            int end = Math.min(items.size(), i + 3);
            for (int j = i; j < end; j++) {
                FeatureStatus fs = items.get(j);
                if (j > i) line.append(" · ");
                line.append(compact ? fs.feature().shortLabel : fs.feature().label)
                    .append(": ").append(fs.status());
            }
            CommunityServer.say(p, sanitize(line.toString()));
        }
        overlay(p, "QoL [" + mode.name() + "] · Compact: " + (panelWritable ? (compact ? "ON" : "OFF") : LOCKED_STATUS)
            + " · Use /qolpanel help");
    }

    // ---- Commands (/qolpanel) ------------------------------------------------------------------

    static int open(ServerPlayer p) {
        if (p == null || p.isSpectator()) return 0;
        if (!usable(p)) {
            sayRefusal(p, "QoL Panel is unavailable right now.");
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            sayRefusal(p, "Close your current screen and empty your cursor before opening /qolpanel.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !modeMatchesLevel(mode, p.level())) {
            sayRefusal(p, "QoL Panel requires a matching active mode.");
            return 0;
        }
        SimpleContainer chest = new SimpleContainer(MENU_SIZE);
        populateView(chest, p, mode);
        p.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new Handler(sync, inventory, chest, p, mode),
            Component.literal("QoL Panel")
        ));
        if (p.containerMenu instanceof Handler) {
            playClick(p, 1.0F);
            return 1;
        }
        return 0;
    }

    static int textCommand(ServerPlayer p) {
        if (p == null || p.isSpectator()) return 0;
        if (!usable(p)) {
            sayRefusal(p, "QoL Panel is unavailable right now.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !modeMatchesLevel(mode, p.level())) {
            sayRefusal(p, "QoL Panel requires a matching active mode.");
            return 0;
        }
        sendTextSummary(p, mode);
        return 1;
    }

    static int toggleCompactCommand(ServerPlayer p) {
        if (p == null || p.isSpectator()) return 0;
        if (!usable(p)) {
            sayRefusal(p, "QoL panel settings cannot be changed right now.");
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            sayRefusal(p, "Close your current screen and empty your cursor before changing /qolpanel settings.");
            return 0;
        }
        if (!writable(p)) {
            sayRefusal(p, "Saved panel settings use a newer format and were preserved untouched.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !modeMatchesLevel(mode, p.level())) {
            sayRefusal(p, "QoL panel settings require a matching active mode.");
            return 0;
        }
        boolean next = !isCompact(p, mode);
        if (!setCompact(p, next)) return 0;
        CommunityServer.say(p, sanitize("QoL Panel compact view [" + mode.name() + "]: " + (next ? "ON" : "OFF")));
        return 1;
    }

    static int setCompactCommand(ServerPlayer p, boolean compact) {
        if (p == null || p.isSpectator()) return 0;
        if (!usable(p)) {
            sayRefusal(p, "QoL panel settings cannot be changed right now.");
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            sayRefusal(p, "Close your current screen and empty your cursor before changing /qolpanel settings.");
            return 0;
        }
        if (!writable(p)) {
            sayRefusal(p, "Saved panel settings use a newer format and were preserved untouched.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !modeMatchesLevel(mode, p.level())) {
            sayRefusal(p, "QoL panel settings require a matching active mode.");
            return 0;
        }
        boolean changed = isCompact(p, mode) != compact;
        if (!setCompact(p, compact)) return 0;
        String suffix = changed ? "" : " (unchanged)";
        CommunityServer.say(p, sanitize("QoL Panel compact view [" + mode.name() + "]: "
            + (compact ? "ON" : "OFF") + suffix));
        return 1;
    }

    static int helpCommand(ServerPlayer p) {
        if (p == null || p.isSpectator()) return 0;
        if (!usable(p)) {
            sayRefusal(p, "QoL Panel is unavailable right now.");
            return 0;
        }
        CommunityServer.say(p, sanitize(
            "QoL Panel commands: /qolpanel [open|text|status|summary|compact [on|off]|help]"));
        StringBuilder refs = new StringBuilder("Feature commands:");
        for (Feature f : Feature.values()) {
            refs.append(" · ").append(f.rootCommand);
        }
        refs.append(" (/qol belongs to CommunityEssentials)");
        CommunityServer.say(p, sanitize(refs.toString()));
        return 1;
    }

    // ---- Guarded 27-slot Chest Menu ------------------------------------------------------------

    private static void setIcon(SimpleContainer view, int slot, Item item, boolean glint, String name, String... lore) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(sanitize(name)));
        stack.set(DataComponents.LORE, new ItemLore(
            Arrays.stream(lore).map(QoLPolishPack::sanitize).map(Component::literal).map(c -> (Component) c).toList()));
        if (glint) stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        view.setItem(slot, stack);
    }

    private static void populateView(SimpleContainer view, ServerPlayer p, GameModes.Mode mode) {
        populateView(view, p, mode, "");
    }

    private static void populateView(SimpleContainer view, ServerPlayer p, GameModes.Mode mode, String notice) {
        for (int i = 0; i < view.getContainerSize(); i++) {
            view.setItem(i, ItemStack.EMPTY);
        }
        boolean panelWritable = writable(p);
        boolean compact = panelWritable && isCompact(p, mode);
        String compactText = panelWritable ? (compact ? "ON" : "OFF") : LOCKED_STATUS;

        if (notice != null && !notice.isEmpty()) {
            String lastLine = "Last: " + truncateCodePoints(sanitize(notice), MAX_GUIDE_NOTICE_CODE_POINTS);
            setIcon(view, GUIDE_SLOT, Items.BOOK, false,
                "QoL Panel (" + mode.name() + ")",
                "Read-only status for all 9 shipped QoL features.",
                "Click any icon for its command hint (read-only).",
                "Compact: " + compactText + " · /qolpanel text | summary",
                lastLine);
        } else {
            setIcon(view, GUIDE_SLOT, Items.BOOK, false,
                "QoL Panel (" + mode.name() + ")",
                "Read-only status for all 9 shipped QoL features.",
                "Click any icon for its command hint (read-only).",
                "Compact: " + compactText + " · /qolpanel text | summary");
        }

        for (FeatureStatus fs : snapshot(p, mode, compact)) {
            Feature f = fs.feature();
            Item icon = fs.locked() ? Items.IRON_BARS : f.icon;
            String title = (compact ? f.shortLabel : f.label) + ": " + fs.status();
            setIcon(view, f.slot, icon, fs.glint() && !fs.locked(),
                title,
                "Command: " + f.commandHint,
                fs.detail(),
                "Click for command hint (read-only).");
        }

        if (!panelWritable) {
            setIcon(view, COMPACT_SLOT, Items.IRON_BARS, false,
                "Compact View: " + LOCKED_STATUS,
                "Saved panel settings use a newer format and were preserved untouched.",
                "Command: /qolpanel compact [on|off]");
        } else {
            setIcon(view, COMPACT_SLOT, compact ? Items.PAPER : Items.MAP, compact,
                "Compact View: " + (compact ? "ON" : "OFF"),
                "Click to toggle compact labels for " + mode.name() + ".",
                "Command: /qolpanel compact [on|off]");
        }

        setIcon(view, TEXT_SUMMARY_SLOT, Items.WRITABLE_BOOK, false,
            "Text Summary",
            "Send a Bedrock/iPad-friendly summary to chat.",
            "Command: /qolpanel text · status · summary");

        setIcon(view, CLOSE_SLOT, Items.BARRIER, false, "Close");
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final GameType openingGameType;
        final SimpleContainer chest;
        private long lastCompactClickTick = Long.MIN_VALUE;
        String notice = "";

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner, GameModes.Mode mode) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.openingGameType = owner.gameMode != null ? owner.gameMode.getGameModeForPlayer() : null;
            this.chest = chest;
        }

        private void refreshView() {
            populateView(chest, owner, mode, notice);
        }

        @Override public boolean stillValid(Player p) {
            return p == owner
                && owner.connection == connection
                && owner.containerMenu == this
                && usable(owner)
                && owner.level() == world
                && safeMode(owner) == mode
                && owner.gameMode != null
                && owner.gameMode.getGameModeForPlayer() == openingGameType;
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
                playClick(owner, 0.85F);
                owner.closeContainer();
                return;
            }
            if (slot == GUIDE_SLOT) {
                notice = sanitize("Commands: /qolpanel [open|text|status|summary|compact [on|off]|help]");
                CommunityServer.say(owner, notice);
                overlay(owner, notice);
                playClick(owner, 1.05F);
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == COMPACT_SLOT) {
                long now = currentTick(owner);
                if (lastCompactClickTick != Long.MIN_VALUE) {
                    long elapsed = now - lastCompactClickTick;
                    if (elapsed >= 0L && elapsed < COMPACT_CLICK_DEBOUNCE_TICKS) {
                        notice = "Compact toggle cooling down briefly.";
                        overlay(owner, notice);
                        refreshView();
                        sendAllDataToRemote();
                        return;
                    }
                }
                if (!writable(owner)) {
                    notice = "Saved panel settings use a newer format and were preserved untouched.";
                    sayRefusal(owner, notice);
                } else {
                    boolean next = !isCompact(owner, mode);
                    if (setCompact(owner, next)) {
                        lastCompactClickTick = now;
                        notice = "Compact View: " + (next ? "ON" : "OFF");
                    } else {
                        notice = "Could not update compact view.";
                    }
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            if (slot == TEXT_SUMMARY_SLOT) {
                sendTextSummary(owner, mode);
                playClick(owner, 1.1F);
                notice = "Sent text summary to chat.";
                refreshView();
                sendAllDataToRemote();
                return;
            }
            Feature feature = Feature.atSlot(slot);
            if (feature != null) {
                String hint = sanitize(feature.label + ": " + feature.commandHint);
                notice = hint;
                CommunityServer.say(owner, hint);
                overlay(owner, hint);
                playClick(owner, 1.1F);
                refreshView();
                sendAllDataToRemote();
                return;
            }
            resetQuickCraft();
            sendAllDataToRemote();
        }
    }
}
