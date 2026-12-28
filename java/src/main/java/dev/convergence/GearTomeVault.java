package dev.convergence;

import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

/**
 * Pure server-side enchantment extraction vault ({@code /tome}) for Java and Bedrock (Geyser)
 * players. Transfers non-curse vanilla enchantments from a held item onto a vanilla enchanted book
 * using a two-step preview + confirm flow via either a guarded 27-slot chest menu or commands.
 * Preserves {@code isEnchantable()}, leaves {@code REPAIR_COST} untouched, keeps curses locked on
 * gear, never calls {@code Inventory.add()}, and persists mode-scoped state atomically.
 */
final class GearTomeVault {
    static final String STATE_KEY = "gear_tome_vault_v1";
    static final int FORMAT_VERSION = 1;
    static final int MAIN_INVENTORY_SIZE = 36;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int BASE_LEVEL_COST = 2;
    static final int COOLDOWN_TICKS = 10;
    static final int REFUSAL_COOLDOWN_TICKS = 20;
    static final long PREVIEW_TTL_TICKS = 1200L;

    static final int MENU_SLOTS = 27;
    static final int STATUS_SLOT = 4;
    static final int TOGGLE_SLOT = 8;
    static final int PREVIEW_SOURCE_SLOT = 11;
    static final int MODE_SLOT = 13;
    static final int PREVIEW_BOOK_SLOT = 15;
    static final int CANCEL_SLOT = 20;
    static final int CONFIRM_SLOT = 22;
    static final int REFRESH_SLOT = 24;

    private static final String FIELD_FORMAT = "format";
    private static final String FIELD_MODES = "modes";
    private static final String FIELD_ENABLED = "enabled";
    private static final String FIELD_EXTRACTIONS = "extractions";
    private static final String FIELD_ENCHANTS_EXTRACTED = "enchants_extracted";
    private static final String FIELD_XP_LEVELS_SPENT = "xp_levels_spent";
    private static final String FIELD_LAST_EXTRACT_TIME = "last_extract_time";

    private static final String STRIP_TOKEN = "strip";

    record VaultState(
        boolean enabled,
        long extractions,
        long enchantsExtracted,
        long xpLevelsSpent,
        long lastExtractTick
    ) {}

    private static final VaultState DEFAULT_STATE = new VaultState(true, 0L, 0L, 0L, 0L);

    private record EnchantEntry(Holder<Enchantment> holder, String id, int level, boolean curse) {}

    private record GearScan(
        List<EnchantEntry> extractable,
        List<EnchantEntry> curses,
        boolean hasInvalidLevel,
        String invalidDetail
    ) {}

    private static final class PendingPreview {
        final ServerPlayer owner;
        final UUID ownerId;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel level;
        final GameModes.Mode mode;
        final int sourceSlot;
        final ItemStack expectedSourceSnapshot;
        final boolean stripAll;
        final List<String> targetEnchantIds;
        final long totalCost;
        final long createdAtOverworldTime;
        final boolean fromMenu;
        final TomeMenu sourceMenu;
        boolean consumed;

        PendingPreview(
            ServerPlayer owner,
            GameModes.Mode mode,
            int sourceSlot,
            ItemStack expectedSourceSnapshot,
            boolean stripAll,
            List<String> targetEnchantIds,
            long totalCost,
            long createdAtOverworldTime,
            boolean fromMenu,
            TomeMenu sourceMenu
        ) {
            this.owner = owner;
            this.ownerId = owner.getUUID();
            this.connection = owner.connection;
            this.level = owner.level();
            this.mode = mode;
            this.sourceSlot = sourceSlot;
            this.expectedSourceSnapshot = expectedSourceSnapshot;
            this.stripAll = stripAll;
            this.targetEnchantIds = List.copyOf(targetEnchantIds);
            this.totalCost = totalCost;
            this.createdAtOverworldTime = createdAtOverworldTime;
            this.fromMenu = fromMenu;
            this.sourceMenu = sourceMenu;
        }
    }

    private record ExtractionOutcome(boolean success, String message) {}

    private static final Map<UUID, PendingPreview> PENDING = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new ConcurrentHashMap<>();

    private GearTomeVault() {}

    static void register() {
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            ServerPlayer active = server.getPlayerList().getPlayer(player.getUUID());
            if (active != null && active != player) return;
            clearPending(player.getUUID());
            LAST_REFUSAL_TICK.remove(player.getUUID());
        });

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> clearPending(oldPlayer.getUUID()));

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            PENDING.clear();
            LAST_REFUSAL_TICK.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("tome")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    if (canMutate(p)) return openMenu(p);
                    if (canUseCommand(p)) return showStatus(p);
                    return refuse(p, "Gear Tome Vault works in Survival, Hardcore, or Creative.");
                })
                .then(Commands.literal("menu").executes(ctx -> openMenu(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("help").executes(ctx -> showHelp(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("stats").executes(ctx -> showStats(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("toggle")
                    .executes(ctx -> toggleEnabled(ctx.getSource().getPlayerOrException()))
                    .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                    .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false))))
                .then(Commands.literal("inspect").executes(ctx -> inspectHeld(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("preview")
                    .executes(ctx -> previewSingle(ctx.getSource().getPlayerOrException(), null))
                    .then(Commands.literal("strip").executes(ctx -> previewStrip(ctx.getSource().getPlayerOrException())))
                    .then(Commands.argument("enchant", StringArgument.greedyString())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> suggestExtractable(ctx.getSource().entity() instanceof ServerPlayer p ? p : null, builder, true)))
                        .executes(ctx -> previewSingle(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "enchant")))))
                .then(Commands.literal("extract")
                    .executes(ctx -> extractSingle(ctx.getSource().getPlayerOrException(), null))
                    .then(Commands.argument("enchant", StringArgument.greedyString())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> suggestExtractable(ctx.getSource().entity() instanceof ServerPlayer p ? p : null, builder, false)))
                        .executes(ctx -> extractSingle(
                            ctx.getSource().getPlayerOrException(),
                            StringArgument.getString(ctx, "enchant")))))
                .then(Commands.literal("strip").executes(ctx -> stripAll(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("confirm").executes(ctx -> confirmPending(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("cancel").executes(ctx -> cancelPending(ctx.getSource().getPlayerOrException())))
        ));
    }

    // ---- Time, Identity, Guards & Text Safety ---------------------------------------------------

    static long overworldTime(ServerPlayer p) {
        if (p == null || p.level() == null) return 0L;
        MinecraftServer server = p.level().getServer();
        if (server == null || server.overworld() == null) return 0L;
        return Math.max(0L, server.overworld().getGameTime());
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        CompoundTag st = GameModes.state(p);
        if (st.contains("active") && !(st.get("active") instanceof StringTag)) return null;
        try {
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    private static boolean isSupportedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    /** Explicit dimension allowlist; unrecognized dimensions fail closed as {@code null}. */
    static GameModes.Mode recognizedMode(ServerLevel level) {
        if (level == null) return null;
        var dim = level.dimension();
        if (Level.OVERWORLD.equals(dim) || Level.NETHER.equals(dim) || Level.END.equals(dim)) {
            return GameModes.Mode.SURVIVAL;
        }
        return switch (dim.identifier().toString()) {
            case "convergence:hardcore" -> GameModes.Mode.HARDCORE;
            case "convergence:creative" -> GameModes.Mode.CREATIVE;
            case "convergence:minigames" -> GameModes.Mode.MINIGAMES;
            case "convergence:adventure" -> GameModes.Mode.ADVENTURE;
            case "convergence:hub" -> GameModes.Mode.HUB;
            default -> null;
        };
    }

    static boolean isCurrentPlayer(ServerPlayer p) {
        if (p == null || p.isRemoved() || p.hasDisconnected() || p.connection == null
            || p.connection.player != p || !p.connection.isAcceptingMessages()) return false;
        ServerLevel level = p.level();
        if (level == null || level.getServer() == null) return false;
        return level.getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static boolean isCreativeExempt(ServerPlayer p) {
        if (p == null || p.gameMode == null) return false;
        return p.gameMode.getGameModeForPlayer() == GameType.CREATIVE
            && p.hasInfiniteMaterials()
            && safeMode(p) == GameModes.Mode.CREATIVE;
    }

    static boolean canUseCommand(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()) return false;
        GameType gt = p.gameMode.getGameModeForPlayer();
        ServerLevel level = p.level();
        GameModes.Mode mode = safeMode(p);
        GameModes.Mode levelMode = recognizedMode(level);
        if (levelMode == null || !isSupportedMode(mode) || mode != levelMode || mode != GameModes.of(level)) {
            return false;
        }
        if (mode == GameModes.Mode.CREATIVE) {
            if (gt != GameType.CREATIVE || !p.hasInfiniteMaterials()) return false;
        } else {
            if (gt != GameType.SURVIVAL) return false;
        }
        BlockPos pos = p.blockPosition();
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos);
    }

    static boolean canMutate(ServerPlayer p) {
        return canUseCommand(p) && InfinityJourney.emptyScreen(p);
    }

    /**
     * Strips Minecraft {@code §.} pairs, stray {@code §}, ISO controls, Unicode {@code FORMAT}
     * code points, and Bedrock Private Use Area glyphs ({@code U+E000..U+F8FF}).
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

    private static void sayInfo(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        String clean = sanitize(message);
        CommunityServer.say(p, clean);
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(capOverlay(clean)));
    }

    private static int refuse(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        long now = overworldTime(p);
        Long prev = LAST_REFUSAL_TICK.get(p.getUUID());
        if (prev != null && now >= prev && now - prev < REFUSAL_COOLDOWN_TICKS) {
            return 0;
        }
        LAST_REFUSAL_TICK.put(p.getUUID(), now);
        String clean = sanitize(message);
        CommunityServer.say(p, clean);
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(capOverlay(clean)));
        return 0;
    }

    // ---- Mode-Keyed Forward-Compatible NBT Persistence -----------------------------------------

    private static boolean validModeTag(CompoundTag tag) {
        for (String field : tag.keySet()) {
            if (!FIELD_ENABLED.equals(field)
                && !FIELD_EXTRACTIONS.equals(field)
                && !FIELD_ENCHANTS_EXTRACTED.equals(field)
                && !FIELD_XP_LEVELS_SPENT.equals(field)
                && !FIELD_LAST_EXTRACT_TIME.equals(field)) {
                return false;
            }
        }
        if (tag.contains(FIELD_ENABLED)) {
            if (!(tag.get(FIELD_ENABLED) instanceof ByteTag)) return false;
            byte raw = tag.getByteOr(FIELD_ENABLED, (byte) -1);
            if (raw != 0 && raw != 1) return false;
        }
        if (tag.contains(FIELD_EXTRACTIONS)
            && (!(tag.get(FIELD_EXTRACTIONS) instanceof LongTag) || tag.getLongOr(FIELD_EXTRACTIONS, -1L) < 0L)) {
            return false;
        }
        if (tag.contains(FIELD_ENCHANTS_EXTRACTED)
            && (!(tag.get(FIELD_ENCHANTS_EXTRACTED) instanceof LongTag) || tag.getLongOr(FIELD_ENCHANTS_EXTRACTED, -1L) < 0L)) {
            return false;
        }
        if (tag.contains(FIELD_XP_LEVELS_SPENT)
            && (!(tag.get(FIELD_XP_LEVELS_SPENT) instanceof LongTag) || tag.getLongOr(FIELD_XP_LEVELS_SPENT, -1L) < 0L)) {
            return false;
        }
        if (tag.contains(FIELD_LAST_EXTRACT_TIME)
            && (!(tag.get(FIELD_LAST_EXTRACT_TIME) instanceof LongTag) || tag.getLongOr(FIELD_LAST_EXTRACT_TIME, -1L) < 0L)) {
            return false;
        }
        return true;
    }

    private static boolean isSupportedModeKey(String key) {
        return GameModes.Mode.SURVIVAL.name().equals(key)
            || GameModes.Mode.HARDCORE.name().equals(key)
            || GameModes.Mode.CREATIVE.name().equals(key);
    }

    /** Strictly validates {@code format = 1} and all mode keys/sub-compounds; fails closed. */
    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get(FIELD_FORMAT) instanceof IntTag) || saved.getIntOr(FIELD_FORMAT, -1) != FORMAT_VERSION) {
            return false;
        }
        for (String rootKey : saved.keySet()) {
            if (!FIELD_FORMAT.equals(rootKey) && !FIELD_MODES.equals(rootKey)) {
                return false;
            }
        }
        if (saved.contains(FIELD_MODES)) {
            if (!(saved.get(FIELD_MODES) instanceof CompoundTag modes)) return false;
            for (String key : modes.keySet()) {
                if (!isSupportedModeKey(key)) return false;
                if (!(modes.get(key) instanceof CompoundTag modeTag) || !validModeTag(modeTag)) {
                    return false;
                }
            }
        }
        return true;
    }

    static VaultState state(ServerPlayer p) {
        return state(p, safeMode(p));
    }

    static VaultState state(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || !isSupportedMode(mode) || !writable(p)) return DEFAULT_STATE;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return DEFAULT_STATE;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        if (!saved.contains(FIELD_MODES)) return DEFAULT_STATE;
        CompoundTag modes = saved.getCompoundOrEmpty(FIELD_MODES);
        String key = mode.name();
        if (!modes.contains(key)) return DEFAULT_STATE;
        CompoundTag tag = modes.getCompoundOrEmpty(key);
        boolean enabled = tag.getBooleanOr(FIELD_ENABLED, true);
        long extractions = Math.max(0L, tag.getLongOr(FIELD_EXTRACTIONS, 0L));
        long enchantsExtracted = Math.max(0L, tag.getLongOr(FIELD_ENCHANTS_EXTRACTED, 0L));
        long xpLevelsSpent = Math.max(0L, tag.getLongOr(FIELD_XP_LEVELS_SPENT, 0L));
        long lastExtractTick = Math.max(0L, tag.getLongOr(FIELD_LAST_EXTRACT_TIME, 0L));
        return new VaultState(enabled, extractions, enchantsExtracted, xpLevelsSpent, lastExtractTick);
    }

    private static boolean sameStoredModeTag(ServerPlayer p, GameModes.Mode mode, VaultState next) {
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return false;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        if (!saved.contains(FIELD_MODES)) return false;
        CompoundTag modes = saved.getCompoundOrEmpty(FIELD_MODES);
        if (!modes.contains(mode.name())) return false;
        CompoundTag cur = modes.getCompoundOrEmpty(mode.name());
        return cur.contains(FIELD_ENABLED) && cur.getBooleanOr(FIELD_ENABLED, !next.enabled()) == next.enabled()
            && cur.contains(FIELD_EXTRACTIONS) && cur.getLongOr(FIELD_EXTRACTIONS, -1L) == next.extractions()
            && cur.contains(FIELD_ENCHANTS_EXTRACTED) && cur.getLongOr(FIELD_ENCHANTS_EXTRACTED, -1L) == next.enchantsExtracted()
            && cur.contains(FIELD_XP_LEVELS_SPENT) && cur.getLongOr(FIELD_XP_LEVELS_SPENT, -1L) == next.xpLevelsSpent()
            && cur.contains(FIELD_LAST_EXTRACT_TIME) && cur.getLongOr(FIELD_LAST_EXTRACT_TIME, -1L) == next.lastExtractTick();
    }

    private static CompoundTag buildNextRootTag(ServerPlayer p, GameModes.Mode mode, VaultState next) {
        if (!isCurrentPlayer(p) || !isSupportedMode(mode) || !writable(p)) return null;
        CompoundTag root = GameModes.state(p);
        CompoundTag savedCopy = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        savedCopy.putInt(FIELD_FORMAT, FORMAT_VERSION);
        CompoundTag modesCopy = savedCopy.contains(FIELD_MODES)
            ? savedCopy.getCompoundOrEmpty(FIELD_MODES).copy()
            : new CompoundTag();
        String key = mode.name();
        CompoundTag modeCopy = modesCopy.contains(key)
            ? modesCopy.getCompoundOrEmpty(key).copy()
            : new CompoundTag();
        modeCopy.putBoolean(FIELD_ENABLED, next.enabled());
        modeCopy.putLong(FIELD_EXTRACTIONS, Math.max(0L, next.extractions()));
        modeCopy.putLong(FIELD_ENCHANTS_EXTRACTED, Math.max(0L, next.enchantsExtracted()));
        modeCopy.putLong(FIELD_XP_LEVELS_SPENT, Math.max(0L, next.xpLevelsSpent()));
        modeCopy.putLong(FIELD_LAST_EXTRACT_TIME, Math.max(0L, next.lastExtractTick()));
        modesCopy.put(key, modeCopy);
        savedCopy.put(FIELD_MODES, modesCopy);
        return savedCopy;
    }

    private static boolean writeState(ServerPlayer p, GameModes.Mode mode, VaultState next) {
        if (!isCurrentPlayer(p) || !isSupportedMode(mode)) return false;
        if (!writable(p)) return false;
        if (sameStoredModeTag(p, mode, next)) return true;
        CompoundTag savedCopy = buildNextRootTag(p, mode, next);
        if (savedCopy == null) return false;
        GameModes.state(p).put(STATE_KEY, savedCopy);
        PlayerPersistence.save(p);
        return true;
    }

    // ---- Item Validation, Enchantments & Math ---------------------------------------------------

    static boolean isCurse(Holder<Enchantment> holder) {
        return holder != null && holder.is(EnchantmentTags.CURSE);
    }

    static int extractionLevelCost(int level) {
        return BASE_LEVEL_COST + Math.max(1, level);
    }

    private static long saturatingAdd(long a, long b) {
        long safeA = Math.max(0L, a);
        long safeB = Math.max(0L, b);
        if (Long.MAX_VALUE - safeA < safeB) return Long.MAX_VALUE;
        return safeA + safeB;
    }

    static String enchantId(Holder<Enchantment> holder) {
        if (holder == null) return "";
        return sanitize(holder.unwrapKey().map(k -> k.identifier().toString()).orElse(""));
    }

    private static String enchantDisplay(Holder<Enchantment> holder, int level) {
        if (holder == null) return "";
        String clean = sanitize(Enchantment.getFullname(holder, level).getString()).trim();
        if (!clean.isEmpty()) return clean;
        String id = enchantId(holder);
        return (id.isEmpty() ? "enchantment" : id) + " " + level;
    }

    private static String normalizeEnchantQuery(String raw) {
        if (raw == null) return "";
        String cleaned = sanitize(raw).trim().toLowerCase(Locale.ROOT);
        if (cleaned.isEmpty()) return "";
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-' || c == ':' || c == '/';
            if (!ok) return "";
        }
        return cleaned.indexOf(':') >= 0 ? cleaned : "minecraft:" + cleaned;
    }

    private static boolean hasBasicGearShape(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (stack.getCount() != 1 || stack.getCount() > stack.getMaxStackSize()) return false;
        if (!"minecraft".equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace())) return false;
        if (Convergence.custom(stack) || ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return false;
        if (stack.has(DataComponents.CUSTOM_DATA)) return false;
        return !stack.is(Items.BOOK) && !stack.is(Items.ENCHANTED_BOOK);
    }

    static boolean isValidSourceGear(ItemStack stack) {
        return hasBasicGearShape(stack) && !scanGear(stack).hasInvalidLevel();
    }

    static boolean isValidBlankBook(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.BOOK)) return false;
        if (stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize()) return false;
        if (!"minecraft".equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace())) return false;
        if (Convergence.custom(stack) || ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return false;
        if (stack.has(DataComponents.CUSTOM_DATA) || stack.has(DataComponents.CUSTOM_NAME)) {
            return false;
        }
        if (!stack.getComponentsPatch().isEmpty()) {
            return false;
        }
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null && !lore.lines().isEmpty()) {
            return false;
        }
        if (stack.isEnchanted()) {
            return false;
        }
        ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
        return stored == null || stored.isEmpty();
    }

    static int findEmptyMainSlot(Inventory inv) {
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (inv.getItem(i).isEmpty()) return i;
        }
        return -1;
    }

    static int findBlankBookSlot(Inventory inv, int excludedSlot) {
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (i == excludedSlot) continue;
            if (isValidBlankBook(inv.getItem(i))) return i;
        }
        return -1;
    }

    static int countBlankBooks(Inventory inv, int excludedSlot) {
        long total = 0L;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (i == excludedSlot) continue;
            ItemStack s = inv.getItem(i);
            if (isValidBlankBook(s)) total = saturatingAdd(total, s.getCount());
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static GearScan scanGear(ItemStack gear) {
        return scanGear(null, gear);
    }

    private static GearScan scanGear(ServerLevel level, ItemStack gear) {
        ItemEnchantments enchants = gear.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        List<EnchantEntry> allEntries = new ArrayList<>();
        List<EnchantEntry> extractable = new ArrayList<>();
        List<EnchantEntry> curses = new ArrayList<>();
        boolean hasInvalid = false;
        String invalidDetail = "";
        var enchantRegistry = level != null ? level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT) : null;
        for (var entry : enchants.entrySet()) {
            Holder<Enchantment> holder = entry.getKey();
            int levelVal = entry.getIntValue();
            if (holder == null || holder.kind() != Holder.Kind.REFERENCE || !holder.isBound()) {
                hasInvalid = true;
                invalidDetail = "Unregistered enchantment on item.";
                continue;
            }
            var keyOpt = holder.unwrapKey();
            if (keyOpt.isEmpty()) {
                hasInvalid = true;
                invalidDetail = "Enchantment is missing a registry key.";
                continue;
            }
            var key = keyOpt.get();
            if (!"minecraft".equals(key.identifier().getNamespace())) {
                hasInvalid = true;
                invalidDetail = "Non-vanilla enchantment " + sanitize(key.identifier().toString()) + " is not supported.";
                continue;
            }
            Holder<Enchantment> canonical = holder;
            if (enchantRegistry != null) {
                var canonicalOpt = enchantRegistry.get(key);
                if (canonicalOpt.isEmpty() || !canonicalOpt.get().equals(holder)) {
                    hasInvalid = true;
                    invalidDetail = "Enchantment " + sanitize(key.identifier().toString()) + " is not in the server registry.";
                    continue;
                }
                canonical = canonicalOpt.get();
            }
            int max = canonical.value().getMaxLevel();
            String id = enchantId(canonical);
            if (levelVal <= 0) {
                hasInvalid = true;
                invalidDetail = "Enchantment level must be at least 1.";
            } else if (levelVal > max) {
                hasInvalid = true;
                invalidDetail = enchantDisplay(canonical, levelVal) + " exceeds vanilla max (" + max + ").";
            } else if (!canonical.value().canEnchant(gear)) {
                hasInvalid = true;
                invalidDetail = enchantDisplay(canonical, levelVal) + " is not valid on this item.";
            }
            EnchantEntry rec = new EnchantEntry(canonical, id, levelVal, isCurse(canonical));
            allEntries.add(rec);
            if (rec.curse()) {
                curses.add(rec);
            } else {
                extractable.add(rec);
            }
        }
        if (!hasInvalid) {
            for (int i = 0; i < allEntries.size() && !hasInvalid; i++) {
                for (int j = i + 1; j < allEntries.size(); j++) {
                    EnchantEntry a = allEntries.get(i);
                    EnchantEntry b = allEntries.get(j);
                    if (!Enchantment.areCompatible(a.holder(), b.holder())) {
                        hasInvalid = true;
                        invalidDetail = "Incompatible enchantments: " + enchantDisplay(a.holder(), a.level())
                            + " + " + enchantDisplay(b.holder(), b.level()) + ".";
                        break;
                    }
                }
            }
        }
        extractable.sort(Comparator.comparing(EnchantEntry::id));
        curses.sort(Comparator.comparing(EnchantEntry::id));
        return new GearScan(extractable, curses, hasInvalid, invalidDetail);
    }

    private static long sumCost(List<EnchantEntry> entries) {
        long total = 0L;
        for (EnchantEntry e : entries) {
            total = saturatingAdd(total, extractionLevelCost(e.level()));
        }
        return total;
    }

    private static long cooldownRemainingTicks(VaultState st, long now) {
        if (st.extractions() <= 0L) return 0L;
        if (now < st.lastExtractTick()) return 0L;
        long elapsed = now - st.lastExtractTick();
        return elapsed < COOLDOWN_TICKS ? (COOLDOWN_TICKS - elapsed) : 0L;
    }

    private static ItemStack buildEnchantedBook(List<EnchantEntry> entries) {
        ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
        ItemEnchantments.Mutable stored = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        for (EnchantEntry e : entries) {
            stored.set(e.holder(), e.level());
        }
        book.set(DataComponents.STORED_ENCHANTMENTS, stored.toImmutable());
        return book;
    }

    private static ItemStack buildPreviewBook(List<EnchantEntry> entries, String costText) {
        ItemStack previewBook = buildEnchantedBook(entries);
        List<Component> loreLines = new ArrayList<>(entries.size() + 1);
        for (EnchantEntry e : entries) {
            loreLines.add(Component.literal(enchantDisplay(e.holder(), e.level())));
        }
        loreLines.add(Component.literal("Cost: " + sanitize(costText)));
        previewBook.set(DataComponents.LORE, new ItemLore(loreLines));
        return previewBook;
    }

    private static String itemName(ItemStack stack) {
        String clean = sanitize(stack.getHoverName().getString()).trim();
        return clean.isEmpty() ? BuiltInRegistries.ITEM.getKey(stack.getItem()).toString() : clean;
    }

    private static String joinEnchantNames(List<EnchantEntry> entries) {
        StringBuilder sb = new StringBuilder();
        for (EnchantEntry e : entries) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(enchantDisplay(e.holder(), e.level()));
        }
        return sb.toString();
    }

    private static java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestExtractable(
        ServerPlayer p,
        SuggestionsBuilder builder,
        boolean includeStrip
    ) {
        if (includeStrip) builder.suggest(STRIP_TOKEN);
        if (p != null && canUseCommand(p)) {
            ItemStack held = p.getMainHandItem();
            if (isValidSourceGear(held)) {
                GearScan scan = scanGear(p.level(), held);
                if (!scan.hasInvalidLevel()) {
                    for (EnchantEntry e : scan.extractable()) {
                        builder.suggest(e.id());
                    }
                }
            }
        }
        return builder.buildFuture();
    }

    // ---- Preview Lifecycle ----------------------------------------------------------------------

    static boolean hasPendingPreview(ServerPlayer p) {
        if (p == null) return false;
        PendingPreview preview = PENDING.get(p.getUUID());
        return preview != null && !preview.consumed;
    }

    private static void clearPending(UUID uuid) {
        PendingPreview removed = PENDING.remove(uuid);
        if (removed != null) removed.consumed = true;
    }

    private static void clearPendingIfMatch(UUID uuid, PendingPreview expected) {
        if (expected == null) return;
        expected.consumed = true;
        PENDING.remove(uuid, expected);
    }

    private record SlotPlan(int bookSlot, int targetSlot, String error) {}

    private static SlotPlan planSlots(Inventory inv, int sourceSlot, boolean creative) {
        int empty = findEmptyMainSlot(inv);
        if (creative) {
            return empty >= 0
                ? new SlotPlan(-1, empty, null)
                : new SlotPlan(-1, -1, "Make 1 empty slot in your main inventory first.");
        }
        if (empty >= 0) {
            int bookSlot = findBlankBookSlot(inv, sourceSlot);
            return bookSlot >= 0
                ? new SlotPlan(bookSlot, empty, null)
                : new SlotPlan(-1, -1, "Carry at least 1 plain blank Book in your main inventory.");
        }
        // All 36 main slots full: prefer a single blank book slot whose consumption frees space for the output book.
        boolean hasAnyBook = false;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (i == sourceSlot) continue;
            ItemStack candidate = inv.getItem(i);
            if (!isValidBlankBook(candidate)) continue;
            hasAnyBook = true;
            if (candidate.getCount() == 1) {
                return new SlotPlan(i, i, null);
            }
        }
        return new SlotPlan(
            -1,
            -1,
            hasAnyBook
                ? "Make 1 empty slot in your main inventory (or hold a single blank Book)."
                : "Carry at least 1 plain blank Book in your main inventory."
        );
    }

    // ---- Commands & Core Flows ------------------------------------------------------------------

    static int showHelp(ServerPlayer p) {
        if (!canUseCommand(p)) return refuse(p, "Gear Tome Vault works in Survival, Hardcore, or Creative.");
        sayInfo(p, "Gear Tome Vault (/tome): menu · status · stats · inspect · on · off · toggle · preview [enchant|strip] · extract [enchant] · strip · confirm · cancel. Curses stay locked on gear; every extraction uses Preview then Confirm.");
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!canUseCommand(p)) return refuse(p, "Gear Tome Vault works in Survival, Hardcore, or Creative.");
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        GameModes.Mode mode = safeMode(p);
        VaultState st = state(p, mode);
        boolean creative = isCreativeExempt(p);
        int books = countBlankBooks(p.getInventory(), p.getInventory().getSelectedSlot());
        long cd = creative ? 0L : cooldownRemainingTicks(st, overworldTime(p));
        String stateSuffix = !st.enabled() ? " · paused" : (cd > 0L ? " · cooldown " + cd + "t" : " · ready");
        String status = "Gear Tome Vault · " + (st.enabled() ? "ON" : "OFF")
            + " · " + mode.name()
            + " · XP lv " + p.experienceLevel
            + " · books " + (creative ? "Creative" : books)
            + stateSuffix
            + (hasPendingPreview(p) ? " · preview pending" : "");
        sayInfo(p, status);
        return 1;
    }

    static int showStats(ServerPlayer p) {
        if (!canUseCommand(p)) return refuse(p, "Gear Tome Vault works in Survival, Hardcore, or Creative.");
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        GameModes.Mode mode = safeMode(p);
        VaultState st = state(p, mode);
        sayInfo(p, "Gear Tome Vault stats · " + mode.name()
            + " · " + (st.enabled() ? "ON" : "OFF")
            + " · extractions " + st.extractions()
            + " · enchants " + st.enchantsExtracted()
            + " · XP spent " + st.xpLevelsSpent());
        return 1;
    }

    static boolean isOwnTomeMenu(ServerPlayer p) {
        return p != null && p.containerMenu instanceof TomeMenu tm
            && tm.owner == p && tm.connection == p.connection && tm.stillValid(p);
    }

    static int toggleEnabled(ServerPlayer p) {
        if (!canUseCommand(p)
            || (!InfinityJourney.emptyScreen(p)
                && !(isOwnTomeMenu(p) && p.containerMenu.getCarried().isEmpty()))) {
            return refuse(p, "Close other screens before changing Gear Tome Vault settings.");
        }
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        return setEnabled(p, !state(p).enabled());
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!canUseCommand(p)
            || (!InfinityJourney.emptyScreen(p)
                && !(isOwnTomeMenu(p) && p.containerMenu.getCarried().isEmpty()))) {
            return refuse(p, "Close other screens before changing Gear Tome Vault settings.");
        }
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        GameModes.Mode mode = safeMode(p);
        VaultState cur = state(p, mode);
        if (cur.enabled() == enabled) {
            sayInfo(p, "Gear Tome Vault is already " + (enabled ? "ON" : "OFF") + " (" + mode.name() + ").");
            return 1;
        }
        VaultState next = new VaultState(enabled, cur.extractions(), cur.enchantsExtracted(), cur.xpLevelsSpent(), cur.lastExtractTick());
        if (!writeState(p, mode, next)) {
            return refuse(p, "Saved Gear Tome Vault data could not be updated.");
        }
        if (!enabled) clearPending(p.getUUID());
        if (isOwnTomeMenu(p) && p.containerMenu instanceof TomeMenu tm) {
            tm.refreshFromExternalToggle(enabled);
        }
        sayInfo(p, "Gear Tome Vault " + (enabled ? "ON" : "OFF") + " (" + mode.name() + ").");
        return 1;
    }

    static int inspectHeld(ServerPlayer p) {
        if (!canUseCommand(p)) return refuse(p, "Gear Tome Vault works in Survival, Hardcore, or Creative.");
        ItemStack gear = p.getMainHandItem();
        if (!hasBasicGearShape(gear)) {
            return refuse(p, "Hold a single plain vanilla gear item (not a book or custom item) to inspect.");
        }
        GearScan scan = scanGear(p.level(), gear);
        if (scan.hasInvalidLevel()) {
            return refuse(p, "Refused: " + scan.invalidDetail());
        }
        if (scan.extractable().isEmpty() && scan.curses().isEmpty()) {
            sayInfo(p, itemName(gear) + " · no enchantments.");
            return 1;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(itemName(gear));
        if (!scan.extractable().isEmpty()) {
            sb.append(" · extractable: ");
            for (int i = 0; i < scan.extractable().size(); i++) {
                EnchantEntry e = scan.extractable().get(i);
                if (i > 0) sb.append(", ");
                sb.append(enchantDisplay(e.holder(), e.level()))
                    .append(" (").append(extractionLevelCost(e.level())).append(" lv)");
            }
            sb.append(" · strip total ").append(sumCost(scan.extractable())).append(" lv");
        }
        if (!scan.curses().isEmpty()) {
            sb.append(" · curses [curse - locked]: ").append(joinEnchantNames(scan.curses()));
        }
        sayInfo(p, sb.toString());
        return 1;
    }

    static int extractSingle(ServerPlayer p, String enchantQuery) {
        return previewSingle(p, enchantQuery);
    }

    static int stripAll(ServerPlayer p) {
        return previewStrip(p);
    }

    static int previewSingle(ServerPlayer p, String enchantQuery) {
        if (!canMutate(p)) {
            return refuse(p, "Close other screens and stand in a loaded Survival, Hardcore, or Creative chunk.");
        }
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        clearPriorCommandPreview(p.getUUID());
        if (enchantQuery != null && STRIP_TOKEN.equalsIgnoreCase(sanitize(enchantQuery).trim())) {
            return previewStrip(p);
        }
        GameModes.Mode mode = safeMode(p);
        VaultState st = state(p, mode);
        if (!st.enabled()) {
            return refuse(p, "Gear Tome Vault is OFF for " + mode.name() + ". Use /tome on first.");
        }
        ItemStack gear = p.getMainHandItem();
        if (!hasBasicGearShape(gear)) {
            return refuse(p, "Hold a single plain vanilla gear item (not a book or custom item).");
        }
        GearScan scan = scanGear(p.level(), gear);
        if (scan.hasInvalidLevel()) {
            return refuse(p, "Refused: " + scan.invalidDetail());
        }
        List<EnchantEntry> chosen;
        if (enchantQuery == null || enchantQuery.isBlank()) {
            if (scan.extractable().isEmpty()) {
                if (!scan.curses().isEmpty()) {
                    return refuse(p, "Only curses remain on " + itemName(gear) + " [curse - locked].");
                }
                return refuse(p, itemName(gear) + " has no extractable enchantments.");
            }
            chosen = List.of(scan.extractable().getFirst());
        } else {
            String target = normalizeEnchantQuery(enchantQuery);
            if (target.isEmpty()) {
                return refuse(p, "Invalid enchantment name. Example: /tome preview sharpness");
            }
            for (EnchantEntry c : scan.curses()) {
                if (c.id().equals(target)) {
                    return refuse(p, enchantDisplay(c.holder(), c.level()) + " is a curse and stays locked on gear.");
                }
            }
            EnchantEntry match = null;
            for (EnchantEntry e : scan.extractable()) {
                if (e.id().equals(target)) {
                    match = e;
                    break;
                }
            }
            if (match == null) {
                return refuse(p, "Enchantment " + target + " is not extractable on " + itemName(gear) + ".");
            }
            chosen = List.of(match);
        }
        return stageCommandPreview(p, mode, gear, scan, chosen, false);
    }

    static int previewStrip(ServerPlayer p) {
        if (!canMutate(p)) {
            return refuse(p, "Close other screens and stand in a loaded Survival, Hardcore, or Creative chunk.");
        }
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        clearPriorCommandPreview(p.getUUID());
        GameModes.Mode mode = safeMode(p);
        VaultState st = state(p, mode);
        if (!st.enabled()) {
            return refuse(p, "Gear Tome Vault is OFF for " + mode.name() + ". Use /tome on first.");
        }
        ItemStack gear = p.getMainHandItem();
        if (!hasBasicGearShape(gear)) {
            return refuse(p, "Hold a single plain vanilla gear item (not a book or custom item).");
        }
        GearScan scan = scanGear(p.level(), gear);
        if (scan.hasInvalidLevel()) {
            return refuse(p, "Refused: " + scan.invalidDetail());
        }
        if (scan.extractable().isEmpty()) {
            if (!scan.curses().isEmpty()) {
                return refuse(p, "Only curses remain on " + itemName(gear) + " [curse - locked].");
            }
            return refuse(p, itemName(gear) + " has no extractable enchantments.");
        }
        return stageCommandPreview(p, mode, gear, scan, scan.extractable(), true);
    }

    private static int stageCommandPreview(
        ServerPlayer p,
        GameModes.Mode mode,
        ItemStack gear,
        GearScan scan,
        List<EnchantEntry> chosen,
        boolean stripAll
    ) {
        long totalCost = sumCost(chosen);
        if (totalCost <= 0L || totalCost > Integer.MAX_VALUE) {
            return refuse(p, "Extraction cost overflowed; operation refused.");
        }
        boolean creative = isCreativeExempt(p);
        Inventory inv = p.getInventory();
        int slot = inv.getSelectedSlot();
        if (!creative) {
            long cd = cooldownRemainingTicks(state(p, mode), overworldTime(p));
            if (cd > 0L) {
                return refuse(p, "Vault recharging (" + cd + " ticks remaining).");
            }
            if (p.experienceLevel < totalCost) {
                return refuse(p, "Need " + totalCost + " XP levels (you have " + p.experienceLevel + ").");
            }
        }
        SlotPlan slotPlan = planSlots(inv, slot, creative);
        if (slotPlan.error() != null) {
            return refuse(p, slotPlan.error());
        }

        List<String> ids = chosen.stream().map(EnchantEntry::id).toList();
        PendingPreview preview = new PendingPreview(p, mode, slot, gear.copy(), stripAll, ids, totalCost, overworldTime(p), false, null);
        PENDING.put(p.getUUID(), preview);
        String costText = creative ? "Creative (0 lv, no book)" : (totalCost + " XP lv + 1 Book");
        String curseNote = scan.curses().isEmpty() ? "" : " · curses stay locked: " + joinEnchantNames(scan.curses());
        String chatMsg = sanitize("Preview · " + itemName(gear) + " -> " + joinEnchantNames(chosen)
            + " · cost " + costText + curseNote + ". Run /tome confirm or /tome cancel.");
        String overlayMsg = "Preview · " + chosen.size() + " enchant(s) · " + costText + " · /tome confirm";
        CommunityServer.say(p, chatMsg);
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(capOverlay(overlayMsg)));
        return 1;
    }

    private static void clearPriorCommandPreview(UUID uuid) {
        PendingPreview old = PENDING.get(uuid);
        if (old != null && !old.fromMenu) {
            clearPendingIfMatch(uuid, old);
        }
    }

    static int cancelPending(ServerPlayer p) {
        if (!canUseCommand(p)) return refuse(p, "Gear Tome Vault works in Survival, Hardcore, or Creative.");
        PendingPreview removed = PENDING.remove(p.getUUID());
        if (removed != null) {
            removed.consumed = true;
            sayInfo(p, "Gear Tome Vault preview cancelled.");
        } else {
            sayInfo(p, "No pending Gear Tome Vault preview.");
        }
        return 1;
    }

    static int confirmPending(ServerPlayer p) {
        if (!canMutate(p)) {
            return refuse(p, "Close other screens and stand in a loaded Survival, Hardcore, or Creative chunk.");
        }
        PendingPreview preview = PENDING.get(p.getUUID());
        if (preview == null || preview.consumed) {
            return refuse(p, "No pending extraction preview. Run /tome preview or /tome extract first.");
        }
        ExtractionOutcome outcome = executePreview(p, preview, null);
        if (!outcome.success()) {
            return refuse(p, outcome.message());
        }
        sayInfo(p, outcome.message());
        return 1;
    }

    private static ExtractionOutcome failPreview(ServerPlayer p, PendingPreview preview, TomeMenu activeMenu, boolean alwaysClear, String message) {
        if (p != null && preview != null && (alwaysClear || activeMenu != null)) {
            clearPendingIfMatch(p.getUUID(), preview);
        }
        return new ExtractionOutcome(false, message);
    }

    private static ExtractionOutcome executePreview(ServerPlayer p, PendingPreview preview, TomeMenu activeMenu) {
        if (preview == null || preview.consumed) {
            return new ExtractionOutcome(false, "No pending preview. Refresh or select a target first.");
        }
        if (activeMenu == null) {
            if (preview.fromMenu || preview.sourceMenu != null) {
                return new ExtractionOutcome(false, "Menu preview cannot be confirmed via command.");
            }
            if (!canMutate(p)) {
                return new ExtractionOutcome(false, "Close other screens before confirming.");
            }
        } else {
            if (!preview.fromMenu || preview.sourceMenu != activeMenu) {
                clearPendingIfMatch(p.getUUID(), preview);
                return new ExtractionOutcome(false, "Preview does not belong to this menu.");
            }
            if (!canUseCommand(p) || p.containerMenu != activeMenu || !activeMenu.stillValid(p) || !activeMenu.getCarried().isEmpty()) {
                return failPreview(p, preview, activeMenu, false, "Menu state changed; reopen /tome menu and try again.");
            }
        }
        if (!writable(p)) {
            return failPreview(p, preview, activeMenu, false, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        long now = overworldTime(p);
        if (now < preview.createdAtOverworldTime || now - preview.createdAtOverworldTime > PREVIEW_TTL_TICKS) {
            return failPreview(p, preview, activeMenu, true, "Preview expired. Run /tome preview again.");
        }
        GameModes.Mode mode = safeMode(p);
        GameModes.Mode levelMode = recognizedMode(p.level());
        if (preview.owner != p
            || !preview.ownerId.equals(p.getUUID())
            || preview.connection != p.connection
            || p.connection.player != p
            || preview.level != p.level()
            || levelMode == null
            || !isSupportedMode(mode)
            || mode != levelMode
            || mode != preview.mode
            || mode != GameModes.of(p.level())) {
            return failPreview(p, preview, activeMenu, true, "Session or mode changed; preview cleared.");
        }

        Inventory inv = p.getInventory();
        if (inv.getSelectedSlot() != preview.sourceSlot) {
            return failPreview(p, preview, activeMenu, true, "Held slot changed; preview cleared.");
        }
        ItemStack gear = inv.getItem(preview.sourceSlot);
        if (!hasBasicGearShape(gear)
            || gear.getCount() != 1
            || !ItemStack.isSameItemSameComponents(gear, preview.expectedSourceSnapshot)) {
            return failPreview(p, preview, activeMenu, true, "Held gear changed; preview cleared.");
        }

        GearScan scan = scanGear(p.level(), gear);
        if (scan.hasInvalidLevel()) {
            return failPreview(p, preview, activeMenu, true, "Refused: " + scan.invalidDetail());
        }

        List<EnchantEntry> toExtract = new ArrayList<>();
        for (String targetId : preview.targetEnchantIds) {
            EnchantEntry found = null;
            for (EnchantEntry e : scan.extractable()) {
                if (e.id().equals(targetId)) {
                    found = e;
                    break;
                }
            }
            if (found == null) {
                return failPreview(p, preview, activeMenu, true, "Target enchantment is no longer extractable; preview cleared.");
            }
            toExtract.add(found);
        }
        if (toExtract.isEmpty()) {
            return failPreview(p, preview, activeMenu, true, "Nothing extractable remains on that item.");
        }

        long totalCost = sumCost(toExtract);
        if (totalCost <= 0L || totalCost > Integer.MAX_VALUE || totalCost != preview.totalCost) {
            return failPreview(p, preview, activeMenu, true, "Extraction cost changed; preview cleared.");
        }

        boolean creative = isCreativeExempt(p);
        VaultState st = state(p, mode);
        if (!st.enabled()) {
            return failPreview(p, preview, activeMenu, false, "Gear Tome Vault is OFF for " + mode.name() + ".");
        }
        if (!creative) {
            long cd = cooldownRemainingTicks(st, now);
            if (cd > 0L) {
                return failPreview(p, preview, activeMenu, false, "Vault recharging (" + cd + " ticks remaining).");
            }
            if (p.experienceLevel < totalCost) {
                return failPreview(p, preview, activeMenu, false, "Need " + totalCost + " XP levels (you have " + p.experienceLevel + ").");
            }
        }
        SlotPlan slotPlan = planSlots(inv, preview.sourceSlot, creative);
        if (slotPlan.error() != null) {
            return failPreview(p, preview, activeMenu, false, slotPlan.error());
        }
        int bookSlot = slotPlan.bookSlot();
        int targetSlot = slotPlan.targetSlot();

        // Simulated-copy transaction: never mutate live gear, inventory, XP, or NBT until ALL checks pass.
        ItemStack[] sim = new ItemStack[MAIN_INVENTORY_SIZE];
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            sim[i] = inv.getItem(i).copy();
        }
        ItemEnchantments original = sim[preview.sourceSlot].getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        ItemEnchantments.Mutable remainingMut = new ItemEnchantments.Mutable(original);
        for (EnchantEntry e : toExtract) {
            remainingMut.removeIf(holder -> enchantId(holder).equals(e.id()));
        }
        ItemEnchantments remaining = remainingMut.toImmutable();
        // NEVER call remove(DataComponents.ENCHANTMENTS); preserve all unrelated components (REPAIR_COST, DAMAGE, etc.).
        sim[preview.sourceSlot].set(DataComponents.ENCHANTMENTS, remaining);
        if (sim[preview.sourceSlot].getCount() != 1 || !sim[preview.sourceSlot].has(DataComponents.ENCHANTMENTS)) {
            return failPreview(p, preview, activeMenu, false, "Source gear simulation failed; nothing changed.");
        }
        if (remaining.isEmpty() && sim[preview.sourceSlot].has(DataComponents.ENCHANTABLE)
            && !sim[preview.sourceSlot].isEnchantable()) {
            return failPreview(p, preview, activeMenu, false, "Source gear enchantability check failed; nothing changed.");
        }

        if (!creative) {
            if (!isValidBlankBook(sim[bookSlot])) {
                return failPreview(p, preview, activeMenu, false, "Blank book validation failed; nothing changed.");
            }
            sim[bookSlot].shrink(1);
            if (sim[bookSlot].isEmpty()) {
                sim[bookSlot] = ItemStack.EMPTY;
            }
        }

        ItemStack outputBook = buildEnchantedBook(toExtract);
        if (!sim[targetSlot].isEmpty()
            || outputBook.getCount() != 1
            || outputBook.getCount() > outputBook.getMaxStackSize()) {
            return failPreview(p, preview, activeMenu, false, "Target slot simulation failed; nothing changed.");
        }
        sim[targetSlot] = outputBook;

        VaultState nextState = new VaultState(
            st.enabled(),
            saturatingAdd(st.extractions(), 1L),
            saturatingAdd(st.enchantsExtracted(), toExtract.size()),
            creative ? st.xpLevelsSpent() : saturatingAdd(st.xpLevelsSpent(), totalCost),
            creative ? st.lastExtractTick() : now
        );
        CompoundTag nextRootTag = buildNextRootTag(p, mode, nextState);
        if (nextRootTag == null) {
            return failPreview(p, preview, activeMenu, false, "Failed to prepare Gear Tome Vault state; nothing changed.");
        }

        // Atomic single-claim guard before mutating any live state
        if (!PENDING.remove(p.getUUID(), preview)) {
            return new ExtractionOutcome(false, "Preview was already consumed or cleared.");
        }
        preview.consumed = true;

        inv.setItem(preview.sourceSlot, sim[preview.sourceSlot]);
        if (!creative && bookSlot != targetSlot) {
            inv.setItem(bookSlot, sim[bookSlot]);
        }
        inv.setItem(targetSlot, sim[targetSlot]);
        inv.setChanged();
        if (!creative) {
            p.giveExperienceLevels(-(int) totalCost);
        }
        GameModes.state(p).put(STATE_KEY, nextRootTag);
        p.containerMenu.broadcastChanges();
        if (activeMenu == null) {
            p.inventoryMenu.sendAllDataToRemote();
        }
        PlayerPersistence.save(p);
        p.level().playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENCHANTMENT_TABLE_USE, SoundSource.PLAYERS, 0.6F, 1.0F);
        p.level().sendParticles(ParticleTypes.ENCHANT, p.getX(), p.getY() + 1.0, p.getZ(), 16, 0.45, 0.45, 0.45, 0.25);
        String costLabel = creative ? "Creative (0 lv)" : (totalCost + " XP lv");
        return new ExtractionOutcome(true, "Extracted " + joinEnchantNames(toExtract) + " -> Enchanted Book (" + costLabel + ").");
    }

    // ---- Guarded 27-Slot Chest Menu -------------------------------------------------------------

    static int openMenu(ServerPlayer p) {
        if (!canMutate(p)) {
            return refuse(p, "Close other screens and stand in a loaded Survival, Hardcore, or Creative chunk.");
        }
        if (!writable(p)) {
            return refuse(p, "Saved Gear Tome Vault data uses an unrecognized format (preserved untouched).");
        }
        clearPending(p.getUUID());
        GameModes.Mode mode = safeMode(p);
        SimpleContainer container = new SimpleContainer(MENU_SLOTS);
        p.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new TomeMenu(sync, inventory, container, p, mode),
            Component.literal("Gear Tome Vault")
        ));
        return p.containerMenu instanceof TomeMenu ? 1 : 0;
    }

    static final class TomeMenu extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        private final SimpleContainer view;
        private int optionIndex;
        private PendingPreview preview;
        private boolean requireRefreshAfterConfirm;
        private String lastNote = "Select a target and click Confirm.";
        private boolean closed;

        TomeMenu(int sync, Inventory inventory, SimpleContainer view, ServerPlayer owner, GameModes.Mode mode) {
            super(MenuType.GENERIC_9x3, sync, inventory, view, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.view = view;
            rebuildView();
        }

        private static ItemStack namedItem(net.minecraft.world.item.Item item, String name, List<String> lines) {
            ItemStack stack = new ItemStack(item);
            stack.set(DataComponents.CUSTOM_NAME, Component.literal(sanitize(name)));
            if (lines != null && !lines.isEmpty()) {
                List<Component> lore = new ArrayList<>(lines.size());
                for (String line : lines) {
                    lore.add(Component.literal(sanitize(line)));
                }
                stack.set(DataComponents.LORE, new ItemLore(lore));
            }
            return stack;
        }

        private void clearMenuPreview() {
            if (preview != null) {
                clearPendingIfMatch(owner.getUUID(), preview);
                preview = null;
            }
        }

        private void rebuildView() {
            for (int i = 0; i < MENU_SLOTS; i++) {
                view.setItem(i, ItemStack.EMPTY);
            }
            VaultState st = state(owner, mode);
            boolean creative = isCreativeExempt(owner);
            int heldSlot = owner.getInventory().getSelectedSlot();
            ItemStack held = owner.getInventory().getItem(heldSlot);
            int books = countBlankBooks(owner.getInventory(), heldSlot);
            long cd = creative ? 0L : cooldownRemainingTicks(st, overworldTime(owner));

            List<String> statusLore = new ArrayList<>();
            statusLore.add("Mode: " + mode.name());
            statusLore.add("Status: " + (st.enabled() ? "ON" : "OFF"));
            statusLore.add("XP Level: " + owner.experienceLevel);
            statusLore.add("Blank Books: " + (creative ? "Creative exempt" : books));
            statusLore.add("Extractions: " + st.extractions() + " · Enchants: " + st.enchantsExtracted());
            if (cd > 0L) statusLore.add("Cooldown: " + cd + " ticks");
            statusLore.add(lastNote);
            view.setItem(STATUS_SLOT, namedItem(Items.KNOWLEDGE_BOOK, "Gear Tome Vault · " + (st.enabled() ? "ON" : "OFF"), statusLore));

            view.setItem(TOGGLE_SLOT, namedItem(
                Items.LEVER,
                "Toggle Vault · " + (st.enabled() ? "ON" : "OFF"),
                List.of("Click to switch " + (st.enabled() ? "OFF" : "ON") + " for " + mode.name() + ".")
            ));

            clearMenuPreview();
            String confirmProblem = null;
            if (!writable(owner)) {
                confirmProblem = "Saved data uses an unrecognized format.";
            } else if (!st.enabled()) {
                confirmProblem = "Vault is OFF for " + mode.name() + ".";
            } else if (!hasBasicGearShape(held)) {
                confirmProblem = "Hold a single plain vanilla gear item.";
            }

            if (confirmProblem != null) {
                view.setItem(PREVIEW_SOURCE_SLOT, namedItem(Items.BARRIER, "Source Preview", List.of(confirmProblem)));
                view.setItem(MODE_SLOT, namedItem(Items.COMPARATOR, "Target · Unavailable", List.of(confirmProblem)));
                view.setItem(PREVIEW_BOOK_SLOT, namedItem(Items.BOOK, "Output Book Preview", List.of("Nothing staged.")));
                view.setItem(CONFIRM_SLOT, namedItem(Items.REDSTONE, "Cannot Extract", List.of(confirmProblem)));
            } else {
                GearScan scan = scanGear(world, held);
                if (scan.hasInvalidLevel()) {
                    String msg = scan.invalidDetail();
                    view.setItem(PREVIEW_SOURCE_SLOT, namedItem(Items.BARRIER, "Source Preview", List.of(msg)));
                    view.setItem(MODE_SLOT, namedItem(Items.COMPARATOR, "Target · Refused", List.of(msg)));
                    view.setItem(PREVIEW_BOOK_SLOT, namedItem(Items.BOOK, "Output Book Preview", List.of("Nothing staged.")));
                    view.setItem(CONFIRM_SLOT, namedItem(Items.REDSTONE, "Cannot Extract", List.of(msg)));
                } else if (scan.extractable().isEmpty()) {
                    String msg = scan.curses().isEmpty()
                        ? "No extractable enchantments."
                        : "Only curses remain [curse - locked].";
                    ItemStack srcCopy = held.copy();
                    List<Component> srcLore = new ArrayList<>();
                    srcLore.add(Component.literal(msg));
                    for (EnchantEntry c : scan.curses()) {
                        srcLore.add(Component.literal(enchantDisplay(c.holder(), c.level()) + " [curse - locked]"));
                    }
                    srcCopy.set(DataComponents.LORE, new ItemLore(srcLore));
                    view.setItem(PREVIEW_SOURCE_SLOT, srcCopy);
                    view.setItem(MODE_SLOT, namedItem(Items.COMPARATOR, "Target · None", List.of(msg)));
                    view.setItem(PREVIEW_BOOK_SLOT, namedItem(Items.BOOK, "Output Book Preview", List.of(msg)));
                    view.setItem(CONFIRM_SLOT, namedItem(Items.REDSTONE, "Cannot Extract", List.of(msg)));
                } else {
                    int totalOptions = scan.extractable().size() + (scan.extractable().size() > 1 ? 1 : 0);
                    optionIndex = Math.floorMod(optionIndex, totalOptions);
                    boolean stripAll = scan.extractable().size() > 1 && optionIndex == scan.extractable().size();
                    List<EnchantEntry> chosen = stripAll
                        ? scan.extractable()
                        : List.of(scan.extractable().get(optionIndex));
                    long totalCost = sumCost(chosen);

                    // Source preview showing remaining enchantments (no CUSTOM_DATA)
                    ItemStack srcPreview = held.copy();
                    ItemEnchantments origEnchants = held.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
                    ItemEnchantments.Mutable remMut = new ItemEnchantments.Mutable(origEnchants);
                    for (EnchantEntry e : chosen) {
                        remMut.removeIf(h -> enchantId(h).equals(e.id()));
                    }
                    ItemEnchantments rem = remMut.toImmutable();
                    srcPreview.set(DataComponents.ENCHANTMENTS, rem);
                    srcPreview.set(DataComponents.CUSTOM_NAME, Component.literal("Source After Transfer"));
                    List<Component> srcLore = new ArrayList<>();
                    srcLore.add(Component.literal("Remaining on " + itemName(held) + ":"));
                    if (rem.isEmpty()) {
                        boolean enchantable = srcPreview.has(DataComponents.ENCHANTABLE) && srcPreview.isEnchantable();
                        srcLore.add(Component.literal(enchantable ? "None (still enchantable)" : "None"));
                    } else {
                        for (EnchantEntry c : scan.curses()) {
                            srcLore.add(Component.literal(enchantDisplay(c.holder(), c.level()) + " [curse - locked]"));
                        }
                        for (EnchantEntry e : scan.extractable()) {
                            boolean extracted = chosen.stream().anyMatch(x -> x.id().equals(e.id()));
                            if (!extracted) srcLore.add(Component.literal(enchantDisplay(e.holder(), e.level())));
                        }
                    }
                    String costText = creative ? "Creative (0 lv, no book)" : (totalCost + " XP lv + 1 Book");
                    srcLore.add(Component.literal("Cost: " + costText));
                    srcPreview.set(DataComponents.LORE, new ItemLore(srcLore));
                    view.setItem(PREVIEW_SOURCE_SLOT, srcPreview);

                    String modeTitle = stripAll
                        ? "Target · Strip All (" + chosen.size() + ")"
                        : "Target · " + enchantDisplay(chosen.getFirst().holder(), chosen.getFirst().level());
                    List<String> modeLore = new ArrayList<>();
                    modeLore.add("Click to cycle target.");
                    modeLore.add("Cost: " + costText);
                    if (!scan.curses().isEmpty()) {
                        modeLore.add("Curses stay locked: " + joinEnchantNames(scan.curses()));
                    }
                    view.setItem(MODE_SLOT, namedItem(Items.COMPARATOR, modeTitle, modeLore));

                    // Output Enchanted Book preview icon (virtual menu only; delivered book carries pure STORED_ENCHANTMENTS)
                    view.setItem(PREVIEW_BOOK_SLOT, buildPreviewBook(chosen, costText));

                    String readinessError = null;
                    if (totalCost <= 0L || totalCost > Integer.MAX_VALUE) {
                        readinessError = "Extraction cost overflowed.";
                    } else if (!creative && cd > 0L) {
                        readinessError = "Cooldown: " + cd + " ticks remaining.";
                    } else if (!creative && owner.experienceLevel < totalCost) {
                        readinessError = "Need " + totalCost + " XP lv (have " + owner.experienceLevel + ").";
                    } else {
                        SlotPlan slotPlan = planSlots(owner.getInventory(), heldSlot, creative);
                        if (slotPlan.error() != null) {
                            readinessError = slotPlan.error();
                        }
                    }

                    if (requireRefreshAfterConfirm) {
                        view.setItem(CONFIRM_SLOT, namedItem(
                            Items.PAPER,
                            "Done · Refresh to Stage Next",
                            List.of(lastNote, "Click Refresh or Mode before another extract.")
                        ));
                    } else if (readinessError != null) {
                        view.setItem(CONFIRM_SLOT, namedItem(Items.REDSTONE, "Cannot Extract", List.of(readinessError)));
                    } else {
                        List<String> ids = chosen.stream().map(EnchantEntry::id).toList();
                        preview = new PendingPreview(owner, mode, heldSlot, held.copy(), stripAll, ids, totalCost, overworldTime(owner), true, this);
                        PENDING.put(owner.getUUID(), preview);
                        view.setItem(CONFIRM_SLOT, namedItem(
                            Items.EMERALD,
                            "Confirm Extract",
                            List.of(
                                "Extract: " + joinEnchantNames(chosen),
                                "Cost: " + (creative ? "Creative (0 lv)" : (totalCost + " XP lv + 1 Book")),
                                "Click once to commit atomically."
                            )
                        ));
                    }
                }
            }

            view.setItem(CANCEL_SLOT, namedItem(Items.BARRIER, "Cancel / Close", List.of("Clears preview and closes menu.")));
            view.setItem(REFRESH_SLOT, namedItem(Items.CLOCK, "Refresh Preview", List.of("Re-reads held gear, books, and XP.")));
        }

        void refreshFromExternalToggle(boolean enabled) {
            lastNote = "Vault turned " + (enabled ? "ON" : "OFF") + ".";
            requireRefreshAfterConfirm = false;
            rebuildView();
            sendAllDataToRemote();
        }

        private void syncRefusal(int slot, String reason) {
            lastNote = sanitize(reason);
            ItemStack icon = view.getItem(slot).copy();
            if (!icon.isEmpty()) {
                icon.set(DataComponents.LORE, new ItemLore(List.of(Component.literal(lastNote))));
                view.setItem(slot, icon);
            }
            sendAllDataToRemote();
            refuse(owner, reason);
        }

        @Override
        public boolean stillValid(Player player) {
            return player == owner && owner.connection == connection && owner.containerMenu == this
                && canUseCommand(owner) && owner.level() == world && safeMode(owner) == mode;
        }

        @Override
        public ItemStack quickMoveStack(Player player, int slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public boolean canDragTo(Slot slot) {
            return false;
        }

        @Override
        public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
            return false;
        }

        @Override
        public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override
        public void clicked(int slot, int button, ContainerInput action, Player player) {
            if (player != owner || owner.containerMenu != this || owner.connection != connection) return;
            if (!stillValid(player)) {
                owner.closeContainer();
                return;
            }
            if (!getCarried().isEmpty()
                || (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button < 0 || button > 1
                || slot < 0 || slot >= MENU_SLOTS) {
                sendAllDataToRemote();
                return;
            }
            if (slot == CANCEL_SLOT) {
                clearMenuPreview();
                owner.closeContainer();
                return;
            }
            if (slot == TOGGLE_SLOT) {
                if (!writable(owner)) {
                    syncRefusal(TOGGLE_SLOT, "Saved data uses an unrecognized format (preserved).");
                    return;
                }
                VaultState cur = state(owner, mode);
                VaultState next = new VaultState(!cur.enabled(), cur.extractions(), cur.enchantsExtracted(), cur.xpLevelsSpent(), cur.lastExtractTick());
                if (!writeState(owner, mode, next)) {
                    syncRefusal(TOGGLE_SLOT, "Could not save vault setting.");
                    return;
                }
                lastNote = "Vault turned " + (next.enabled() ? "ON" : "OFF") + ".";
                requireRefreshAfterConfirm = false;
                rebuildView();
                sendAllDataToRemote();
                return;
            }
            if (slot == MODE_SLOT) {
                optionIndex++;
                requireRefreshAfterConfirm = false;
                lastNote = "Preview target updated.";
                rebuildView();
                sendAllDataToRemote();
                owner.level().playSound(null, owner.getX(), owner.getY(), owner.getZ(), SoundEvents.BOOK_PAGE_TURN, SoundSource.PLAYERS, 0.5F, 1.0F);
                return;
            }
            if (slot == REFRESH_SLOT) {
                requireRefreshAfterConfirm = false;
                lastNote = "Preview refreshed.";
                rebuildView();
                sendAllDataToRemote();
                return;
            }
            if (slot == CONFIRM_SLOT) {
                if (preview == null || preview.consumed) {
                    syncRefusal(CONFIRM_SLOT, "Nothing pending to confirm. Click Refresh or Mode.");
                    return;
                }
                PendingPreview toCommit = preview;
                preview = null;
                ExtractionOutcome outcome = executePreview(owner, toCommit, this);
                lastNote = sanitize(outcome.message());
                if (!outcome.success()) {
                    requireRefreshAfterConfirm = true;
                    rebuildView();
                    syncRefusal(CONFIRM_SLOT, outcome.message());
                    return;
                }
                requireRefreshAfterConfirm = true;
                rebuildView();
                sendAllDataToRemote();
                QuickHudPanel.yieldHud(owner);
                owner.sendOverlayMessage(Component.literal(capOverlay(outcome.message())));
                return;
            }
            sendAllDataToRemote();
        }

        @Override
        public void removed(Player player) {
            if (!closed && player == owner) {
                closed = true;
                clearMenuPreview();
                PendingPreview active = PENDING.get(owner.getUUID());
                if (active != null && active.sourceMenu == this) {
                    clearPendingIfMatch(owner.getUUID(), active);
                }
            }
            super.removed(player);
        }
    }
}
