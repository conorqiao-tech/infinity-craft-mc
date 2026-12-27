package dev.convergence;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import eu.pb4.polymer.core.api.block.PolymerBlockUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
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
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side XP Vault, Experience Bottle crafter and non-curse Enchanted Book extractor.
 * Uses vanilla Enchanting Tables (sneak + empty hands) or /xpvault and a 27-slot ChestMenu,
 * so Java and Bedrock (Geyser) players share the exact same mechanics without client mods.
 */
final class XpVault {
    static final String NBT_KEY = "xp_vault_v1";
    static final int FORMAT = 1;
    static final int MAX_XP = 50_000;
    static final int BOTTLE_XP_COST = 11;
    static final int EXTRACT_XP_COST = 30;
    static final int MENU_SIZE = 27;
    static final int GUIDE = 4, DEPOSIT_LEVEL = 10, DEPOSIT_ALL = 11, WITHDRAW_LEVEL = 12;
    static final int BALANCE = 13, WITHDRAW_ALL = 14, BOTTLE_XP = 15, EXTRACT_BOOK = 16, CLOSE = 22;
    private static final int MAIN_SLOTS = 36;
    private static final int MAX_OVERLAY_CODE_POINTS = 120;

    private XpVault() {}

    enum Outcome {
        OK(""),
        REFUSED("XP Vault works only in Survival or Hardcore outside Adventure mode."),
        UNSUPPORTED_FORMAT("Your XP Vault uses a newer save format. Nothing was changed."),
        NO_XP("You have no XP to deposit."),
        VAULT_FULL("Your XP Vault is full (50,000 XP max)."),
        VAULT_EMPTY("Your XP Vault is empty."),
        INSUFFICIENT_XP("Not enough XP for that action."),
        MISSING_BOTTLE("Carry a plain Glass Bottle to bottle 11 stored XP."),
        MISSING_BOOK("Carry a plain Book to extract enchantments."),
        NO_ELIGIBLE_ITEM("No eligible enchanted vanilla item found."),
        STACKED_GEAR("Unstack the enchanted item before extracting."),
        OVERSIZED("Split oversized stacks before using the XP Vault."),
        NO_ROOM("Make room in your inventory first. Nothing was used.");

        final String message;

        Outcome(String message) { this.message = message; }
    }

    static void register() {
        UseBlockCallback.EVENT.register(XpVault::use);
        PolymerBlockUtils.POLYMER_BLOCK_INTERACTION_CHECK.register(
            (state, player, hand, stack, world, hit, result) ->
                hand == InteractionHand.MAIN_HAND && state.is(Blocks.ENCHANTING_TABLE)
                    && result == InteractionResult.SUCCESS_SERVER
                    && player.containerMenu instanceof Handler handler
                    && handler.owner == player && hit.getBlockPos().equals(handler.table));
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("xpvault")
                .executes(ctx -> {
                    var p = ctx.getSource().getPlayerOrException();
                    return openCommand(p);
                })
                .then(Commands.literal("balance")
                    .executes(ctx -> showBalance(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("deposit")
                    .then(Commands.literal("all")
                        .executes(ctx -> depositAllCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.argument("points", IntegerArgumentType.integer(1, MAX_XP))
                        .executes(ctx -> depositExactCommand(ctx.getSource().getPlayerOrException(),
                            IntegerArgumentType.getInteger(ctx, "points")))))
                .then(Commands.literal("withdraw")
                    .then(Commands.literal("all")
                        .executes(ctx -> withdrawAllCommand(ctx.getSource().getPlayerOrException())))
                    .then(Commands.argument("points", IntegerArgumentType.integer(1, MAX_XP))
                        .executes(ctx -> withdrawExactCommand(ctx.getSource().getPlayerOrException(),
                            IntegerArgumentType.getInteger(ctx, "points")))))));
    }

    // ---- Exact lossless vanilla XP math (MC 26.4-snapshot-5 Player.getXpNeededForNextLevel) -----

    static long xpNeededForNextLevelLong(long level) {
        if (level < 0L) return 7L;
        if (level >= 1_000_000_000L) return Long.MAX_VALUE;
        if (level >= 30L) return 112L + (level - 30L) * 9L;
        if (level >= 15L) return 37L + (level - 15L) * 5L;
        return 7L + level * 2L;
    }

    static int xpNeededForNextLevel(int level) {
        return (int) Math.clamp(xpNeededForNextLevelLong((long) level), 1L, Integer.MAX_VALUE);
    }

    static long xpForLevelLong(long level) {
        if (level <= 0L) return 0L;
        if (level >= 1_000_000_000L) return Long.MAX_VALUE;
        if (level <= 16L) return level * level + 6L * level;
        if (level <= 31L) return (5L * level * level - 81L * level + 720L) / 2L;
        return (9L * level * level - 325L * level + 4440L) / 2L;
    }

    static long xpForLevelLong(int level) {
        return xpForLevelLong((long) level);
    }

    static int xpForLevel(int level) {
        return (int) Math.clamp(xpForLevelLong(level), 0L, Integer.MAX_VALUE);
    }

    static int levelForXp(int total) {
        int clamped = Math.max(0, total);
        int level = 0;
        int remaining = clamped;
        while (remaining >= xpNeededForNextLevel(level)) {
            remaining -= xpNeededForNextLevel(level);
            level++;
        }
        return level;
    }

    static int totalXp(ServerPlayer p) {
        int level = Math.max(0, p.experienceLevel);
        long base = xpForLevelLong((long) level);
        long needed = xpNeededForNextLevelLong((long) level);
        float progress = Float.isFinite(p.experienceProgress) ? Math.clamp(p.experienceProgress, 0.0F, 1.0F) : 0.0F;
        long partial = Math.max(0L, Math.round((double) progress * (double) needed));
        long total = base >= Long.MAX_VALUE - partial ? Long.MAX_VALUE : base + partial;
        return (int) Math.clamp(total, 0L, Integer.MAX_VALUE);
    }

    static void setTotalXp(ServerPlayer p, int total) {
        int clamped = Math.max(0, total);
        int level = 0;
        int remaining = clamped;
        while (remaining >= xpNeededForNextLevel(level)) {
            remaining -= xpNeededForNextLevel(level);
            level++;
        }
        p.setExperienceLevels(level);
        p.setExperiencePoints(remaining);
        p.totalExperience = clamped;
    }

    // ---- Shared gates & sanitization -----------------------------------------------------------

    private static boolean activePlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static boolean usable(ServerPlayer p) {
        if (!activePlayer(p) || !ServerMenu.allowed(p)) return false;
        if (p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        var mode = GameModes.current(p);
        return (mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE)
            && GameModes.of(p.level()) == mode;
    }

    private static boolean editable(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    private static boolean custom(ItemStack stack) {
        return !stack.isEmpty() && (Convergence.custom(stack) || ServerMenu.isNavigator(stack)
            || stack.has(DataComponents.CUSTOM_DATA) || !Convergence.id(stack).startsWith("minecraft:"));
    }

    private static boolean plain(ItemStack stack, Item item) {
        return stack.is(item) && !custom(stack) && stack.getComponentsPatch().isEmpty();
    }

    private static boolean oversized(List<ItemStack> slots, Item... items) {
        for (var stack : slots) for (var item : items)
            if (stack.is(item) && stack.getCount() > stack.getMaxStackSize()) return true;
        return false;
    }

    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        var out = new StringBuilder(Math.min(raw.length(), MAX_OVERLAY_CODE_POINTS));
        int count = 0;
        boolean skipNext = false;
        for (int i = 0; i < raw.length() && count < MAX_OVERLAY_CODE_POINTS; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (skipNext) { skipNext = false; continue; }
            if (cp == '\u00A7') { skipNext = true; continue; }
            if (cp < 0x20 || cp == 0x7F || Character.getType(cp) == Character.FORMAT) continue;
            out.appendCodePoint(cp);
            count++;
        }
        return out.toString();
    }

    private static void say(ServerPlayer p, String text) {
        Convergence.say(p, sanitize(text));
    }

    private static String modeLabel(GameModes.Mode mode) {
        return mode == GameModes.Mode.HARDCORE ? "Hardcore" : "Survival";
    }

    private static String modeKey(GameModes.Mode mode) {
        if (mode == GameModes.Mode.SURVIVAL) return "survival";
        if (mode == GameModes.Mode.HARDCORE) return "hardcore";
        throw new IllegalArgumentException("Unsupported XP Vault mode: " + mode);
    }

    // ---- Forward-compatible per-player NBT persistence -----------------------------------------

    static boolean formatWritable(ServerPlayer p) {
        var root = GameModes.state(p);
        if (!root.contains(NBT_KEY)) return true;
        var tag = root.getCompound(NBT_KEY).orElse(null);
        if (tag == null) return false;
        if (tag.contains("format") && (!(tag.get("format") instanceof IntTag) || tag.getIntOr("format", 0) != FORMAT)) {
            return false;
        }
        if (tag.contains("survival")) {
            if (!(tag.get("survival") instanceof IntTag)) return false;
            int val = tag.getIntOr("survival", -1);
            if (val < 0 || val > MAX_XP) return false;
        }
        if (tag.contains("hardcore")) {
            if (!(tag.get("hardcore") instanceof IntTag)) return false;
            int val = tag.getIntOr("hardcore", -1);
            if (val < 0 || val > MAX_XP) return false;
        }
        return true;
    }

    static int balance(ServerPlayer p, GameModes.Mode mode) {
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) return 0;
        if (!formatWritable(p)) return 0;
        var tag = GameModes.state(p).getCompound(NBT_KEY).orElse(null);
        if (tag == null) return 0;
        return Math.clamp(tag.getIntOr(modeKey(mode), 0), 0, MAX_XP);
    }

    static int balance(ServerPlayer p) {
        return balance(p, GameModes.current(p));
    }

    private static boolean saveBalance(ServerPlayer p, GameModes.Mode mode, int amount) {
        if (!formatWritable(p)) return false;
        var root = GameModes.state(p);
        var existing = root.getCompound(NBT_KEY).orElse(null);
        var tag = existing != null ? existing.copy() : new CompoundTag();
        tag.putInt("format", FORMAT);
        tag.putInt(modeKey(mode), Math.clamp(amount, 0, MAX_XP));
        if (!tag.contains("survival")) tag.putInt("survival", 0);
        if (!tag.contains("hardcore")) tag.putInt("hardcore", 0);
        root.put(NBT_KEY, tag);
        PlayerPersistence.save(p);
        return true;
    }

    // ---- Opening the UI ------------------------------------------------------------------------

    static InteractionResult use(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!(player instanceof ServerPlayer p) || !(level instanceof ServerLevel world)
            || hand != InteractionHand.MAIN_HAND
            || !p.isShiftKeyDown()
            || !p.getMainHandItem().isEmpty()
            || !p.getOffhandItem().isEmpty()
            || hit == null) {
            return InteractionResult.PASS;
        }
        BlockPos pos = hit.getBlockPos();
        if (!world.isInWorldBounds(pos)
            || world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null
            || !world.getBlockState(pos).is(Blocks.ENCHANTING_TABLE)) {
            return InteractionResult.PASS;
        }
        return open(p, pos) ? InteractionResult.SUCCESS_SERVER : InteractionResult.PASS;
    }

    static boolean open(ServerPlayer p, BlockPos table) {
        if (!usable(p) || p.containerMenu != p.inventoryMenu || !p.inventoryMenu.getCarried().isEmpty()) return false;
        if (!formatWritable(p)) {
            say(p, Outcome.UNSUPPORTED_FORMAT.message);
            return false;
        }
        BlockPos anchor = null;
        if (table != null) {
            var level = p.level();
            if (!editable(p, level, table)
                || !level.getBlockState(table).is(Blocks.ENCHANTING_TABLE)
                || !p.isWithinBlockInteractionRange(table, 1.0)) {
                return false;
            }
            anchor = table.immutable();
        }
        var chest = new SimpleContainer(MENU_SIZE);
        populateIcons(chest, p, GameModes.current(p));
        BlockPos finalAnchor = anchor;
        p.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new Handler(sync, inventory, chest, p, finalAnchor),
            Component.literal("XP Vault")));
        return p.containerMenu instanceof Handler;
    }

    private static void populateIcons(SimpleContainer chest, ServerPlayer p, GameModes.Mode mode) {
        int stored = balance(p, mode);
        int playerXp = totalXp(p);
        int storedLevel = levelForXp(stored);
        CreativeStudio.icon(chest, GUIDE, Items.BOOK, "XP Vault Guide",
            "Separate " + modeLabel(mode) + " vault (" + MAX_XP + " XP cap).",
            "Bottle XP: 1 plain Glass Bottle + " + BOTTLE_XP_COST + " stored XP.",
            "Extract Book: enchanted gear + 1 plain Book + " + EXTRACT_XP_COST + " XP.",
            "Curses stay on the item; custom items are untouched.");
        CreativeStudio.icon(chest, DEPOSIT_LEVEL, Items.DYE.lime(), "Deposit 1 Level",
            "Moves your top level/progress into the vault.",
            "Your XP: " + playerXp + " (Lv " + p.experienceLevel + ")");
        CreativeStudio.icon(chest, DEPOSIT_ALL, Items.ENDER_CHEST, "Deposit All XP",
            "Moves all XP up to the " + MAX_XP + " cap.",
            "Free vault space: " + Math.max(0L, (long) MAX_XP - stored) + " XP");
        CreativeStudio.icon(chest, WITHDRAW_LEVEL, Items.GOLD_INGOT, "Withdraw 1 Level",
            "Moves XP needed to reach the next level.",
            "Needed: " + Math.max(0L, xpForLevelLong((long) Math.max(0, p.experienceLevel) + 1L) - playerXp) + " XP");
        CreativeStudio.icon(chest, BALANCE, Items.EXPERIENCE_BOTTLE, modeLabel(mode) + " XP Vault",
            "Stored: " + stored + " / " + MAX_XP + " XP (~Lv " + storedLevel + ")",
            "On you: " + playerXp + " XP (Lv " + p.experienceLevel + ")",
            "Click to refresh.");
        CreativeStudio.icon(chest, WITHDRAW_ALL, Items.DIAMOND, "Withdraw All XP",
            "Moves all stored XP back to you.",
            "Available: " + stored + " XP");
        CreativeStudio.icon(chest, BOTTLE_XP, Items.GLASS_BOTTLE, "Bottle XP",
            "1 plain Glass Bottle + " + BOTTLE_XP_COST + " stored XP -> 1 Bottle o' Enchanting.",
            "Atomic: fails safely if inventory is full.");
        CreativeStudio.icon(chest, EXTRACT_BOOK, Items.ENCHANTED_BOOK, "Extract Enchantment to Book",
            "Gear (selected slot first) + 1 plain Book + " + EXTRACT_XP_COST + " XP.",
            "Uses vault XP first, else your bar. Keeps curses on gear.");
        CreativeStudio.icon(chest, CLOSE, Items.BARRIER, "Close");
    }

    // ---- Container Handler ---------------------------------------------------------------------

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final BlockPos table;
        final SimpleContainer chest;
        String notice = "";

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner, BlockPos table) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = GameModes.current(owner);
            this.table = table;
            this.chest = chest;
        }

        @Override public boolean stillValid(Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this
                || !usable(owner) || owner.level() != world || GameModes.current(owner) != mode
                || !formatWritable(owner)) {
                return false;
            }
            if (table != null) {
                return owner.distanceToSqr(Vec3.atCenterOf(table)) <= 64.0
                    && editable(owner, world, table)
                    && world.getBlockState(table).is(Blocks.ENCHANTING_TABLE);
            }
            return true;
        }

        @Override public ItemStack quickMoveStack(Player p, int slot) { return ItemStack.EMPTY; }
        @Override public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override public void clicked(int slot, int button, ContainerInput action, Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this) return;
            if (!stillValid(p)) { owner.closeContainer(); return; }
            if ((action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button < 0 || button > 1 || !getCarried().isEmpty()) {
                sendAllDataToRemote();
                return;
            }
            if (slot == CLOSE) { owner.closeContainer(); return; }
            switch (slot) {
                case DEPOSIT_LEVEL -> {
                    var res = depositOneLevel(owner);
                    notice = res.moved > 0
                        ? "Deposited " + res.moved + " XP. Vault: " + res.balance + " XP."
                        : res.outcome.message;
                }
                case DEPOSIT_ALL -> {
                    var res = depositAll(owner);
                    notice = res.moved > 0
                        ? "Deposited " + res.moved + " XP. Vault: " + res.balance + " XP."
                        : res.outcome.message;
                }
                case WITHDRAW_LEVEL -> {
                    var res = withdrawOneLevel(owner);
                    notice = res.moved > 0
                        ? "Withdrew " + res.moved + " XP. Vault: " + res.balance + " XP."
                        : res.outcome.message;
                }
                case WITHDRAW_ALL -> {
                    var res = withdrawAll(owner);
                    notice = res.moved > 0
                        ? "Withdrew " + res.moved + " XP. Vault: " + res.balance + " XP."
                        : res.outcome.message;
                }
                case BALANCE -> notice = modeLabel(mode) + " Vault: " + balance(owner, mode) + "/" + MAX_XP
                    + " XP | You: " + totalXp(owner) + " XP.";
                case BOTTLE_XP -> {
                    var outcome = bottleXp(owner);
                    notice = outcome == Outcome.OK
                        ? "Bottled " + BOTTLE_XP_COST + " XP. Vault: " + balance(owner, mode) + " XP."
                        : outcome.message;
                }
                case EXTRACT_BOOK -> {
                    var res = extractEnchantments(owner);
                    notice = res.outcome == Outcome.OK
                        ? "Extracted " + res.count + " enchantment" + (res.count == 1 ? "" : "s")
                            + " (" + EXTRACT_XP_COST + " XP from " + res.source + ")."
                        : res.outcome.message;
                }
                default -> { sendAllDataToRemote(); return; }
            }
            populateIcons(chest, owner, mode);
            say(owner, notice);
            sendAllDataToRemote();
        }
    }

    // ---- Vault deposit / withdraw operations ---------------------------------------------------

    record MoveResult(Outcome outcome, int moved, int balance) {}

    static MoveResult depositAll(ServerPlayer p) {
        if (!usable(p)) return new MoveResult(Outcome.REFUSED, 0, 0);
        if (!formatWritable(p)) return new MoveResult(Outcome.UNSUPPORTED_FORMAT, 0, 0);
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        int playerXp = totalXp(p);
        if (playerXp <= 0) return new MoveResult(Outcome.NO_XP, 0, stored);
        long room = Math.max(0L, (long) MAX_XP - stored);
        if (room <= 0L) return new MoveResult(Outcome.VAULT_FULL, 0, stored);
        int moved = (int) Math.min((long) playerXp, room);
        int nextBalance = (int) Math.clamp((long) stored + moved, 0L, MAX_XP);
        int nextPlayer = (int) Math.max(0L, (long) playerXp - moved);
        setTotalXp(p, nextPlayer);
        saveBalance(p, mode, nextBalance);
        return new MoveResult(Outcome.OK, moved, nextBalance);
    }

    static MoveResult depositOneLevel(ServerPlayer p) {
        if (!usable(p)) return new MoveResult(Outcome.REFUSED, 0, 0);
        if (!formatWritable(p)) return new MoveResult(Outcome.UNSUPPORTED_FORMAT, 0, 0);
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        int playerXp = totalXp(p);
        if (playerXp <= 0) return new MoveResult(Outcome.NO_XP, 0, stored);
        long room = Math.max(0L, (long) MAX_XP - stored);
        if (room <= 0L) return new MoveResult(Outcome.VAULT_FULL, 0, stored);
        int level = Math.max(0, p.experienceLevel);
        long base = xpForLevelLong(level);
        long targetTotal = playerXp > base ? base : (level > 0 ? xpForLevelLong(level - 1) : 0L);
        long rawMove = Math.max(1L, (long) playerXp - targetTotal);
        int moved = (int) Math.min(Math.min(rawMove, (long) playerXp), room);
        int nextBalance = (int) Math.clamp((long) stored + moved, 0L, MAX_XP);
        int nextPlayer = (int) Math.max(0L, (long) playerXp - moved);
        setTotalXp(p, nextPlayer);
        saveBalance(p, mode, nextBalance);
        return new MoveResult(Outcome.OK, moved, nextBalance);
    }

    static MoveResult depositExact(ServerPlayer p, int points) {
        if (!usable(p)) return new MoveResult(Outcome.REFUSED, 0, 0);
        if (!formatWritable(p)) return new MoveResult(Outcome.UNSUPPORTED_FORMAT, 0, 0);
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        if (points <= 0) return new MoveResult(Outcome.INSUFFICIENT_XP, 0, stored);
        int playerXp = totalXp(p);
        if (playerXp < points) return new MoveResult(Outcome.INSUFFICIENT_XP, 0, stored);
        long nextBalanceLong = (long) stored + points;
        if (nextBalanceLong > MAX_XP) return new MoveResult(Outcome.VAULT_FULL, 0, stored);
        int nextBalance = (int) nextBalanceLong;
        int nextPlayer = (int) Math.max(0L, (long) playerXp - points);
        setTotalXp(p, nextPlayer);
        saveBalance(p, mode, nextBalance);
        return new MoveResult(Outcome.OK, points, nextBalance);
    }

    static MoveResult withdrawAll(ServerPlayer p) {
        if (!usable(p)) return new MoveResult(Outcome.REFUSED, 0, 0);
        if (!formatWritable(p)) return new MoveResult(Outcome.UNSUPPORTED_FORMAT, 0, 0);
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        if (stored <= 0) return new MoveResult(Outcome.VAULT_EMPTY, 0, 0);
        int playerXp = totalXp(p);
        int moved = (int) Math.min((long) stored, (long) Integer.MAX_VALUE - playerXp);
        if (moved <= 0) return new MoveResult(Outcome.REFUSED, 0, stored);
        int nextBalance = (int) Math.clamp((long) stored - moved, 0L, MAX_XP);
        int nextPlayer = (int) Math.clamp((long) playerXp + moved, 0L, Integer.MAX_VALUE);
        setTotalXp(p, nextPlayer);
        saveBalance(p, mode, nextBalance);
        return new MoveResult(Outcome.OK, moved, nextBalance);
    }

    static MoveResult withdrawOneLevel(ServerPlayer p) {
        if (!usable(p)) return new MoveResult(Outcome.REFUSED, 0, 0);
        if (!formatWritable(p)) return new MoveResult(Outcome.UNSUPPORTED_FORMAT, 0, 0);
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        if (stored <= 0) return new MoveResult(Outcome.VAULT_EMPTY, 0, 0);
        int playerXp = totalXp(p);
        int level = Math.max(0, p.experienceLevel);
        long needed = Math.max(1L, xpForLevelLong((long) level + 1L) - playerXp);
        int moved = (int) Math.min(Math.min(needed, (long) stored), (long) Integer.MAX_VALUE - playerXp);
        if (moved <= 0) return new MoveResult(Outcome.REFUSED, 0, stored);
        int nextBalance = (int) Math.clamp((long) stored - moved, 0L, MAX_XP);
        int nextPlayer = (int) Math.clamp((long) playerXp + moved, 0L, Integer.MAX_VALUE);
        setTotalXp(p, nextPlayer);
        saveBalance(p, mode, nextBalance);
        return new MoveResult(Outcome.OK, moved, nextBalance);
    }

    static MoveResult withdrawExact(ServerPlayer p, int points) {
        if (!usable(p)) return new MoveResult(Outcome.REFUSED, 0, 0);
        if (!formatWritable(p)) return new MoveResult(Outcome.UNSUPPORTED_FORMAT, 0, 0);
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        if (points <= 0 || stored < points) return new MoveResult(Outcome.INSUFFICIENT_XP, 0, stored);
        int playerXp = totalXp(p);
        long nextPlayerLong = (long) playerXp + points;
        if (nextPlayerLong > Integer.MAX_VALUE) return new MoveResult(Outcome.REFUSED, 0, stored);
        int nextBalance = (int) Math.clamp((long) stored - points, 0L, MAX_XP);
        setTotalXp(p, (int) nextPlayerLong);
        saveBalance(p, mode, nextBalance);
        return new MoveResult(Outcome.OK, points, nextBalance);
    }

    // ---- Atomic inventory helpers --------------------------------------------------------------

    private static List<ItemStack> snapshot(Inventory inv) {
        var copy = new ArrayList<ItemStack>(MAIN_SLOTS);
        for (int i = 0; i < MAIN_SLOTS; i++) copy.add(inv.getItem(i).copy());
        return copy;
    }

    private static void commit(ServerPlayer p, Inventory inv, List<ItemStack> planned) {
        for (int i = 0; i < MAIN_SLOTS; i++) {
            if (!ItemStack.matches(inv.getItem(i), planned.get(i))) inv.setItem(i, planned.get(i));
        }
        inv.setChanged();
        p.containerMenu.broadcastChanges();
    }

    private static boolean take(List<ItemStack> slots, Predicate<ItemStack> wanted, int count) {
        var matching = new ArrayList<Integer>();
        int available = 0;
        for (int i = 0; i < slots.size(); i++) {
            var stack = slots.get(i);
            if (!wanted.test(stack)) continue;
            matching.add(i);
            available += stack.getCount();
        }
        if (available < count) return false;
        matching.sort(Comparator.comparingInt(i -> slots.get(i).getCount()));
        for (int idx : matching) {
            if (count == 0) break;
            var stack = slots.get(idx);
            int used = Math.min(count, stack.getCount());
            stack.shrink(used);
            count -= used;
        }
        return true;
    }

    private static boolean give(List<ItemStack> slots, ItemStack result) {
        var left = result.copy();
        for (var stack : slots) {
            if (left.isEmpty()) return true;
            if (stack.isEmpty() || !ItemStack.isSameItemSameComponents(stack, left)) continue;
            int moved = Math.min(left.getCount(), stack.getMaxStackSize() - stack.getCount());
            if (moved <= 0) continue;
            stack.grow(moved);
            left.shrink(moved);
        }
        for (int i = 0; i < slots.size() && !left.isEmpty(); i++) {
            if (!slots.get(i).isEmpty()) continue;
            int moved = Math.min(left.getCount(), left.getMaxStackSize());
            slots.set(i, left.copyWithCount(moved));
            left.shrink(moved);
        }
        return left.isEmpty();
    }

    // ---- Bottle XP (1 plain Glass Bottle + 11 stored XP -> 1 Experience Bottle) ----------------

    static Outcome bottleXp(ServerPlayer p) {
        if (!usable(p)) return Outcome.REFUSED;
        if (!formatWritable(p)) return Outcome.UNSUPPORTED_FORMAT;
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        if (stored < BOTTLE_XP_COST) return Outcome.INSUFFICIENT_XP;
        var inv = p.getInventory();
        var slots = snapshot(inv);
        if (oversized(slots, Items.GLASS_BOTTLE, Items.EXPERIENCE_BOTTLE)) return Outcome.OVERSIZED;
        if (!take(slots, s -> plain(s, Items.GLASS_BOTTLE), 1)) return Outcome.MISSING_BOTTLE;
        if (!give(slots, new ItemStack(Items.EXPERIENCE_BOTTLE))) return Outcome.NO_ROOM;
        commit(p, inv, slots);
        saveBalance(p, mode, stored - BOTTLE_XP_COST);
        return Outcome.OK;
    }

    // ---- Enchanted-Book Extractor --------------------------------------------------------------

    record ExtractResult(Outcome outcome, int count, String source) {}

    private static int nonCurseCount(ItemStack stack) {
        var enchants = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        int count = 0;
        for (var entry : enchants.entrySet()) {
            if (!entry.getKey().is(EnchantmentTags.CURSE)) count++;
        }
        return count;
    }

    private static boolean extractableVanillaItem(ItemStack stack) {
        return !stack.isEmpty() && !custom(stack) && !stack.is(Items.ENCHANTED_BOOK) && nonCurseCount(stack) > 0;
    }

    static ExtractResult extractEnchantments(ServerPlayer p) {
        if (!usable(p)) return new ExtractResult(Outcome.REFUSED, 0, "");
        if (!formatWritable(p)) return new ExtractResult(Outcome.UNSUPPORTED_FORMAT, 0, "");
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        int playerXp = totalXp(p);
        boolean useVault = stored >= EXTRACT_XP_COST;
        if (!useVault && playerXp < EXTRACT_XP_COST) return new ExtractResult(Outcome.INSUFFICIENT_XP, 0, "");

        var inv = p.getInventory();
        var slots = snapshot(inv);
        if (oversized(slots, Items.BOOK, Items.ENCHANTED_BOOK)) return new ExtractResult(Outcome.OVERSIZED, 0, "");

        int selected = inv.getSelectedSlot();
        int target = -1;
        boolean sawStackedEligible = false;
        if (selected >= 0 && selected < MAIN_SLOTS && extractableVanillaItem(slots.get(selected))) {
            if (slots.get(selected).getCount() == 1) target = selected;
            else sawStackedEligible = true;
        }
        for (int i = 0; i < slots.size() && target < 0; i++) {
            var candidate = slots.get(i);
            if (!extractableVanillaItem(candidate)) continue;
            if (candidate.getCount() == 1) target = i;
            else sawStackedEligible = true;
        }
        if (target < 0) {
            return new ExtractResult(sawStackedEligible ? Outcome.STACKED_GEAR : Outcome.NO_ELIGIBLE_ITEM, 0, "");
        }
        if (!take(slots, s -> plain(s, Items.BOOK), 1)) return new ExtractResult(Outcome.MISSING_BOOK, 0, "");

        var gear = slots.get(target);
        var existing = gear.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
        var extracted = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        var kept = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        int movedCount = 0;
        for (var entry : existing.entrySet()) {
            if (entry.getKey().is(EnchantmentTags.CURSE)) {
                kept.set(entry.getKey(), entry.getIntValue());
            } else {
                extracted.set(entry.getKey(), entry.getIntValue());
                movedCount++;
            }
        }
        var keptImmutable = kept.toImmutable();
        if (keptImmutable.isEmpty()) gear.remove(DataComponents.ENCHANTMENTS);
        else gear.set(DataComponents.ENCHANTMENTS, keptImmutable);

        var book = new ItemStack(Items.ENCHANTED_BOOK);
        book.set(DataComponents.STORED_ENCHANTMENTS, extracted.toImmutable());
        if (!give(slots, book)) return new ExtractResult(Outcome.NO_ROOM, 0, "");

        commit(p, inv, slots);
        if (useVault) {
            saveBalance(p, mode, stored - EXTRACT_XP_COST);
            return new ExtractResult(Outcome.OK, movedCount, "vault");
        } else {
            setTotalXp(p, playerXp - EXTRACT_XP_COST);
            PlayerPersistence.save(p);
            return new ExtractResult(Outcome.OK, movedCount, "bar");
        }
    }

    // ---- Command handlers ----------------------------------------------------------------------

    private static int openCommand(ServerPlayer p) {
        if (!usable(p)) {
            if (activePlayer(p)) say(p, Outcome.REFUSED.message);
            return 0;
        }
        if (!formatWritable(p)) {
            say(p, Outcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        if (!open(p, null)) {
            say(p, "Close any open screen and empty your cursor first.");
            return 0;
        }
        return 1;
    }

    private static int showBalance(ServerPlayer p) {
        if (!usable(p)) {
            if (activePlayer(p)) say(p, Outcome.REFUSED.message);
            return 0;
        }
        if (!formatWritable(p)) {
            say(p, Outcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        var mode = GameModes.current(p);
        int stored = balance(p, mode);
        String msg = modeLabel(mode) + " XP Vault: " + stored + " / " + MAX_XP + " XP (~Lv "
            + levelForXp(stored) + "). You carry " + totalXp(p) + " XP.";
        p.sendSystemMessage(Component.literal(sanitize(msg)));
        return 1;
    }

    private static int depositAllCommand(ServerPlayer p) {
        var res = depositAll(p);
        if (res.outcome != Outcome.OK) {
            if (activePlayer(p)) say(p, res.outcome.message);
            return 0;
        }
        String msg = "Deposited " + res.moved + " XP. Vault: " + res.balance + "/" + MAX_XP + " XP.";
        say(p, msg);
        p.sendSystemMessage(Component.literal(sanitize(msg)));
        return 1;
    }

    private static int depositExactCommand(ServerPlayer p, int points) {
        var res = depositExact(p, points);
        if (res.outcome != Outcome.OK) {
            if (activePlayer(p)) {
                String msg = res.outcome == Outcome.VAULT_FULL
                    ? "Vault cap reached (" + (MAX_XP - res.balance) + " XP free of " + MAX_XP + ")."
                    : res.outcome == Outcome.INSUFFICIENT_XP
                        ? "Need " + points + " XP (you carry " + totalXp(p) + " XP)."
                        : res.outcome.message;
                say(p, msg);
            }
            return 0;
        }
        String msg = "Deposited " + res.moved + " XP. Vault: " + res.balance + "/" + MAX_XP + " XP.";
        say(p, msg);
        p.sendSystemMessage(Component.literal(sanitize(msg)));
        return 1;
    }

    private static int withdrawAllCommand(ServerPlayer p) {
        var res = withdrawAll(p);
        if (res.outcome != Outcome.OK) {
            if (activePlayer(p)) say(p, res.outcome.message);
            return 0;
        }
        String msg = "Withdrew " + res.moved + " XP. Vault: " + res.balance + "/" + MAX_XP + " XP.";
        say(p, msg);
        p.sendSystemMessage(Component.literal(sanitize(msg)));
        return 1;
    }

    private static int withdrawExactCommand(ServerPlayer p, int points) {
        var res = withdrawExact(p, points);
        if (res.outcome != Outcome.OK) {
            if (activePlayer(p)) {
                String msg = res.outcome == Outcome.INSUFFICIENT_XP
                    ? "Vault has " + res.balance + " XP; need " + points + " XP."
                    : res.outcome.message;
                say(p, msg);
            }
            return 0;
        }
        String msg = "Withdrew " + res.moved + " XP. Vault: " + res.balance + "/" + MAX_XP + " XP.";
        say(p, msg);
        p.sendSystemMessage(Component.literal(sanitize(msg)));
        return 1;
    }
}
