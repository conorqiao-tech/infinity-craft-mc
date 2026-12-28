package dev.convergence;

import com.mojang.brigadier.arguments.StringArgumentType;
import eu.pb4.polymer.core.api.block.PolymerBlockUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Repairable;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * Server-side Vanilla+ Anvil restoration and Fair Material Repair & Rename Forge.
 * Works identically for Java and Bedrock (Geyser) players without client mods.
 */
final class SmartAnvil {
    static final String STATE_KEY = "smart_anvil_v1";
    static final int FORMAT_VERSION = 1;
    static final String KEY_FORMAT = "format";
    static final String KEY_REPAIRS = "repairs";
    static final String KEY_RENAMES = "renames";

    static final int MAIN_SLOTS = 36;
    static final int REPAIR_XP_COST = 5;
    static final int RENAME_XP_COST = 7;
    static final int MAX_RENAME_CODE_POINTS = 32;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    static final int MENU_SIZE = 27;
    static final int SLOT_GUIDE = 4;
    static final int SLOT_PREVIEW = 11;
    static final int SLOT_REPAIR = 13;
    static final int SLOT_COST = 15;
    static final int SLOT_CLOSE = 22;

    private SmartAnvil() {}

    enum Outcome {
        REPAIRED("Item repaired (+33% durability)."),
        RENAMED("Item renamed."),
        REFUSED("Smart Anvil repair requires Survival or Hardcore in its matching world."),
        SCREEN_OPEN("Close your current screen before using Smart Anvil."),
        INVALID_ITEM("Hold a single damaged vanilla repairable item in your main hand."),
        INVALID_RENAME_ITEM("Hold a single vanilla item in your main hand to rename."),
        OVERSIZED("An ingredient or held stack exceeds its normal stack size."),
        MISSING_MATERIAL("You need 1 matching plain repair material in your inventory."),
        NOT_ENOUGH_XP("Not enough XP points."),
        EMPTY_NAME("Name cannot be empty after removing formatting or hidden characters."),
        NAME_TOO_LONG("Name must be 32 characters or fewer.");

        final String message;

        Outcome(String message) {
            this.message = message;
        }
    }

    record ActionResult(Outcome outcome, String detail) {
        boolean ok() {
            return outcome == Outcome.REPAIRED || outcome == Outcome.RENAMED;
        }
    }

    static void register() {
        UseBlockCallback.EVENT.register(SmartAnvil::useBlock);
        PolymerBlockUtils.POLYMER_BLOCK_INTERACTION_CHECK.register(
            (state, player, hand, stack, world, hit, result) ->
                hand == InteractionHand.MAIN_HAND
                    && (state.is(Blocks.CHIPPED_ANVIL) || state.is(Blocks.DAMAGED_ANVIL))
                    && result == InteractionResult.SUCCESS_SERVER
                    && player.isShiftKeyDown());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("repair")
                .executes(ctx -> openMenuCommand(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("item").executes(ctx -> repairItemCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("cost").executes(ctx -> costCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("rename")
                    .then(Commands.argument("text", StringArgumentType.greedyString())
                        .executes(ctx -> renameCommand(
                            ctx.getSource().getPlayerOrException(),
                            StringArgumentType.getString(ctx, "text")))))));
    }

    // ---- Player, world, and item guards ---------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null
            && !player.isRemoved()
            && !player.hasDisconnected()
            && player.connection != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private static boolean blockRepairAllowed(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (!isCurrentPlayer(player) || !ServerMenu.allowed(player)) return false;
        if (!player.isAlive() || player.isSpectator()) return false;
        if (player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        var mode = GameModes.current(player);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        if (GameModes.of(level) != mode || player.level() != level) return false;
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(player, pos)
            && player.mayInteract(level, pos);
    }

    static boolean repairAllowed(ServerPlayer player) {
        if (!isCurrentPlayer(player) || !ServerMenu.allowed(player)) return false;
        if (!player.isAlive() || player.isSpectator()) return false;
        if (player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        if (player.isCreative()) return false;
        var mode = GameModes.current(player);
        return (mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE)
            && GameModes.of(player.level()) == mode;
    }

    private static boolean isVanillaOnly(ItemStack stack) {
        return !stack.isEmpty()
            && !Convergence.custom(stack)
            && !ServerMenu.isNavigator(stack)
            && !CreativeGearPicker.isPicker(stack)
            && stack.get(DataComponents.CUSTOM_DATA) == null
            && Convergence.id(stack).startsWith("minecraft:");
    }

    private static boolean isPlainIronBlock(ItemStack stack) {
        return stack.is(Items.IRON_BLOCK)
            && isVanillaOnly(stack)
            && stack.getComponentsPatch().isEmpty()
            && stack.getCount() >= 1
            && stack.getCount() <= stack.getMaxStackSize();
    }

    private static boolean isPlainRepairIngredient(ItemStack candidate, Repairable repairable) {
        return !candidate.isEmpty()
            && repairable.isValidRepairItem(candidate)
            && candidate.getComponentsPatch().isEmpty()
            && isVanillaOnly(candidate)
            && candidate.getCount() >= 1
            && candidate.getCount() <= candidate.getMaxStackSize();
    }

    private static boolean isSingleVanillaItem(ItemStack stack) {
        return isVanillaOnly(stack)
            && stack.getCount() == 1
            && stack.getCount() <= stack.getMaxStackSize();
    }

    private static boolean isRepairableDamagedItem(ItemStack stack) {
        if (!isSingleVanillaItem(stack) || !stack.isDamageableItem() || !stack.isDamaged()) return false;
        Repairable repairable = stack.get(DataComponents.REPAIRABLE);
        return repairable != null && repairable.items().size() > 0;
    }

    // ---- NBT persistence (smart_anvil_v1, forward-compatible) -----------------------------------

    static CompoundTag rawState(ServerPlayer player) {
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserves unknown or future-format smart_anvil_v1 compounds rather than overwriting them. */
    static boolean writable(ServerPlayer player) {
        var root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null
            || !(saved.get(KEY_FORMAT) instanceof IntTag)
            || saved.getIntOr(KEY_FORMAT, -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(KEY_REPAIRS)
            && (!(saved.get(KEY_REPAIRS) instanceof IntTag) || saved.getIntOr(KEY_REPAIRS, -1) < 0)) {
            return false;
        }
        if (saved.contains(KEY_RENAMES)
            && (!(saved.get(KEY_RENAMES) instanceof IntTag) || saved.getIntOr(KEY_RENAMES, -1) < 0)) {
            return false;
        }
        return true;
    }

    static int repairsCount(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY) || !writable(player)) return 0;
        return rawState(player).getIntOr(KEY_REPAIRS, 0);
    }

    static int renamesCount(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY) || !writable(player)) return 0;
        return rawState(player).getIntOr(KEY_RENAMES, 0);
    }

    private static void recordCounter(ServerPlayer player, String key) {
        if (writable(player)) {
            var next = rawState(player).copy();
            next.putInt(KEY_FORMAT, FORMAT_VERSION);
            int current = next.getIntOr(key, 0);
            next.putInt(key, current < Integer.MAX_VALUE ? current + 1 : current);
            GameModes.state(player).put(STATE_KEY, next);
        }
        PlayerPersistence.save(player);
    }

    // ---- Lossless integer XP math matching Player.getXpNeededForNextLevel() ---------------------

    static int xpForLevel(int level) {
        if (level <= 0) return 7;
        if (level >= 30) return 112 + (level - 30) * 9;
        if (level >= 15) return 37 + (level - 15) * 5;
        return 7 + level * 2;
    }

    static long xpToReachLevel(int level) {
        if (level <= 0) return 0L;
        if (level <= 15) return (long) level * level + 6L * level;
        if (level <= 30) {
            long k = level - 15L;
            return 315L + 37L * k + 5L * k * (k - 1L) / 2L;
        }
        long k = level - 30L;
        return 1395L + 112L * k + 9L * k * (k - 1L) / 2L;
    }

    static long currentXpPoints(ServerPlayer player) {
        int level = Math.max(0, player.experienceLevel);
        int needed = Math.max(1, player.getXpNeededForNextLevel());
        int inLevel = Math.clamp(Math.round(player.experienceProgress * needed), 0, needed - 1);
        return xpToReachLevel(level) + inLevel;
    }

    static boolean deductXpPoints(ServerPlayer player, int cost) {
        if (cost < 0) return false;
        long before = currentXpPoints(player);
        if (before < cost) return false;
        if (cost == 0) return true;
        long after = before - cost;
        int lo = 0;
        int hi = Math.max(0, player.experienceLevel);
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (xpToReachLevel(mid) <= after) lo = mid;
            else hi = mid - 1;
        }
        int newLevel = lo;
        int remainder = (int) (after - xpToReachLevel(newLevel));
        player.setExperienceLevels(newLevel);
        player.setExperiencePoints(remainder);
        player.totalExperience = Math.max(0, player.totalExperience - cost);
        return true;
    }

    // ---- Text sanitization and bounded action-bar overlays --------------------------------------

    private static boolean isForbiddenControlOrFormat(int cp) {
        if (Character.isBmpCodePoint(cp) && Character.isSurrogate((char) cp)) return true;
        if (cp <= 0x001F || cp == 0x007F) return true;
        if (cp >= 0x0080 && cp <= 0x009F) return true;
        if (cp == 0x00A7 || cp == 0x00AD || cp == 0x034F || cp == 0x061C || cp == 0x180E) return true;
        if (cp >= 0x200B && cp <= 0x200F) return true;
        if (cp >= 0x2028 && cp <= 0x202E) return true;
        if (cp >= 0x2060 && cp <= 0x2064) return true;
        if (cp >= 0x2066 && cp <= 0x2069) return true;
        return cp == 0xFEFF || (cp >= 0xFFF9 && cp <= 0xFFFB);
    }

    /** Strips §. pairs, stray §, C0/C1 controls, zero-width & bidi chars, separators, and trims without splitting surrogates. */
    static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        var out = new StringBuilder(raw.length());
        int len = raw.length();
        for (int i = 0; i < len; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x00A7) {
                if (i < len) {
                    int next = raw.codePointAt(i);
                    i += Character.charCount(next);
                }
                continue;
            }
            if (isForbiddenControlOrFormat(cp)) continue;
            out.appendCodePoint(cp);
        }
        return out.toString().strip();
    }

    static String truncateCodePoints(String text, int maxCodePoints) {
        if (text == null || text.isEmpty() || maxCodePoints <= 0) return "";
        if (text.codePointCount(0, text.length()) <= maxCodePoints) return text;
        int end = text.offsetByCodePoints(0, maxCodePoints);
        return text.substring(0, end);
    }

    static void overlay(ServerPlayer player, String rawText) {
        String clean = truncateCodePoints(sanitizeText(rawText), MAX_OVERLAY_CODE_POINTS);
        if (!clean.isEmpty()) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal(clean));
        }
    }

    // ---- Part A: Sneak + Iron Block Anvil Block Restoration -------------------------------------

    static InteractionResult useBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!(player instanceof ServerPlayer p) || !(level instanceof ServerLevel world) || hand != InteractionHand.MAIN_HAND) {
            return InteractionResult.PASS;
        }
        if (!p.isShiftKeyDown() || hit == null) return InteractionResult.PASS;
        BlockPos pos = hit.getBlockPos();
        if (!blockRepairAllowed(p, world, pos)) return InteractionResult.PASS;
        BlockState state = world.getBlockState(pos);
        if (!state.is(Blocks.CHIPPED_ANVIL) && !state.is(Blocks.DAMAGED_ANVIL)) return InteractionResult.PASS;
        ItemStack held = p.getMainHandItem();
        if (!isPlainIronBlock(held)) return InteractionResult.PASS;

        Block nextBlock = state.is(Blocks.DAMAGED_ANVIL) ? Blocks.CHIPPED_ANVIL : Blocks.ANVIL;
        BlockState nextState = nextBlock.defaultBlockState().setValue(AnvilBlock.FACING, state.getValue(AnvilBlock.FACING));
        if (!world.setBlock(pos, nextState, Block.UPDATE_ALL)) return InteractionResult.PASS;

        if (!p.isCreative()) {
            held.shrink(1);
            p.getInventory().setChanged();
            p.containerMenu.broadcastChanges();
        }
        world.playSound(null, pos, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 1.0F, 1.0F);
        world.sendParticles(ParticleTypes.HAPPY_VILLAGER, pos.getX() + 0.5, pos.getY() + 0.9, pos.getZ() + 0.5, 8, 0.3, 0.2, 0.3, 0.02);
        overlay(p, nextBlock == Blocks.CHIPPED_ANVIL ? "Anvil restored to Chipped Anvil." : "Anvil fully restored.");
        return InteractionResult.SUCCESS_SERVER;
    }

    // ---- Part B: Material Repair & Sanitized Rename Forge ---------------------------------------

    static int repairRestoreAmount(ItemStack stack) {
        return Math.max(1, (int) Math.ceil(stack.getMaxDamage() / 3.0));
    }

    static ActionResult repairHeldItem(ServerPlayer player, boolean fromMenu) {
        if (!repairAllowed(player)) return new ActionResult(Outcome.REFUSED, Outcome.REFUSED.message);
        if (!fromMenu && (player.containerMenu != player.inventoryMenu || !player.containerMenu.getCarried().isEmpty())) {
            return new ActionResult(Outcome.SCREEN_OPEN, Outcome.SCREEN_OPEN.message);
        }
        Inventory inv = player.getInventory();
        int selected = inv.getSelectedSlot();
        if (selected < 0 || selected >= MAIN_SLOTS) {
            return new ActionResult(Outcome.INVALID_ITEM, Outcome.INVALID_ITEM.message);
        }
        ItemStack currentHeld = inv.getItem(selected);
        if (!currentHeld.isEmpty() && currentHeld.getCount() > currentHeld.getMaxStackSize()) {
            return new ActionResult(Outcome.OVERSIZED, Outcome.OVERSIZED.message);
        }
        if (!isRepairableDamagedItem(currentHeld)) {
            return new ActionResult(Outcome.INVALID_ITEM, Outcome.INVALID_ITEM.message);
        }
        Repairable repairable = currentHeld.get(DataComponents.REPAIRABLE);
        if (repairable == null) {
            return new ActionResult(Outcome.INVALID_ITEM, Outcome.INVALID_ITEM.message);
        }

        // Snapshot main inventory 0..35 atomically before mutating anything.
        var slots = new ArrayList<ItemStack>(MAIN_SLOTS);
        for (int i = 0; i < MAIN_SLOTS; i++) {
            slots.add(inv.getItem(i).copy());
        }
        for (ItemStack s : slots) {
            if (!s.isEmpty() && repairable.isValidRepairItem(s) && (s.getCount() < 1 || s.getCount() > s.getMaxStackSize())) {
                return new ActionResult(Outcome.OVERSIZED, Outcome.OVERSIZED.message);
            }
        }

        var matching = new ArrayList<Integer>();
        for (int i = 0; i < MAIN_SLOTS; i++) {
            if (i == selected) continue;
            if (isPlainRepairIngredient(slots.get(i), repairable)) {
                matching.add(i);
            }
        }
        if (matching.isEmpty()) {
            return new ActionResult(Outcome.MISSING_MATERIAL, Outcome.MISSING_MATERIAL.message);
        }
        matching.sort(Comparator.comparingInt(i -> slots.get(i).getCount()));
        int materialSlot = matching.getFirst();

        if (currentXpPoints(player) < REPAIR_XP_COST) {
            return new ActionResult(Outcome.NOT_ENOUGH_XP, "You need " + REPAIR_XP_COST + " XP points to repair.");
        }

        ItemStack repaired = slots.get(selected);
        int restore = repairRestoreAmount(repaired);
        int oldDamage = repaired.getDamageValue();
        int newDamage = Math.max(0, oldDamage - restore);
        repaired.setDamageValue(newDamage);
        slots.get(materialSlot).shrink(1);

        if (!deductXpPoints(player, REPAIR_XP_COST)) {
            return new ActionResult(Outcome.NOT_ENOUGH_XP, "You need " + REPAIR_XP_COST + " XP points to repair.");
        }

        for (int i = 0; i < MAIN_SLOTS; i++) {
            if (!ItemStack.matches(inv.getItem(i), slots.get(i))) {
                inv.setItem(i, slots.get(i));
            }
        }
        inv.setChanged();
        player.containerMenu.broadcastChanges();

        recordCounter(player, KEY_REPAIRS);
        ServerLevel world = player.level();
        world.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.8F, 1.0F);
        world.sendParticles(ParticleTypes.HAPPY_VILLAGER, player.getX(), player.getY() + 1.0, player.getZ(), 6, 0.35, 0.25, 0.35, 0.02);

        int gained = oldDamage - newDamage;
        String detail = "Repaired +" + gained + " durability (" + (repaired.getMaxDamage() - newDamage)
            + "/" + repaired.getMaxDamage() + ") for 1 material + " + REPAIR_XP_COST + " XP.";
        return new ActionResult(Outcome.REPAIRED, detail);
    }

    static ActionResult renameHeldItem(ServerPlayer player, String rawText) {
        if (!repairAllowed(player)) return new ActionResult(Outcome.REFUSED, Outcome.REFUSED.message);
        if (player.containerMenu != player.inventoryMenu || !player.containerMenu.getCarried().isEmpty()) {
            return new ActionResult(Outcome.SCREEN_OPEN, Outcome.SCREEN_OPEN.message);
        }
        Inventory inv = player.getInventory();
        int selected = inv.getSelectedSlot();
        if (selected < 0 || selected >= MAIN_SLOTS) {
            return new ActionResult(Outcome.INVALID_RENAME_ITEM, Outcome.INVALID_RENAME_ITEM.message);
        }
        ItemStack held = inv.getItem(selected);
        if (!held.isEmpty() && held.getCount() > held.getMaxStackSize()) {
            return new ActionResult(Outcome.OVERSIZED, Outcome.OVERSIZED.message);
        }
        if (!isSingleVanillaItem(held)) {
            return new ActionResult(Outcome.INVALID_RENAME_ITEM, Outcome.INVALID_RENAME_ITEM.message);
        }

        String cleaned = sanitizeText(rawText);
        int codePoints = cleaned.codePointCount(0, cleaned.length());
        if (codePoints == 0) {
            return new ActionResult(Outcome.EMPTY_NAME, Outcome.EMPTY_NAME.message);
        }
        if (codePoints > MAX_RENAME_CODE_POINTS) {
            return new ActionResult(Outcome.NAME_TOO_LONG, Outcome.NAME_TOO_LONG.message);
        }
        if (currentXpPoints(player) < RENAME_XP_COST) {
            return new ActionResult(Outcome.NOT_ENOUGH_XP, "You need " + RENAME_XP_COST + " XP points to rename.");
        }

        if (!deductXpPoints(player, RENAME_XP_COST)) {
            return new ActionResult(Outcome.NOT_ENOUGH_XP, "You need " + RENAME_XP_COST + " XP points to rename.");
        }
        held.set(DataComponents.CUSTOM_NAME, Component.literal(cleaned));
        inv.setChanged();
        player.containerMenu.broadcastChanges();

        recordCounter(player, KEY_RENAMES);
        ServerLevel world = player.level();
        world.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.8F, 1.0F);
        world.sendParticles(ParticleTypes.HAPPY_VILLAGER, player.getX(), player.getY() + 1.0, player.getZ(), 6, 0.35, 0.25, 0.35, 0.02);

        String detail = "Renamed item to \"" + cleaned + "\" for " + RENAME_XP_COST + " XP.";
        return new ActionResult(Outcome.RENAMED, detail);
    }

    // ---- Commands -------------------------------------------------------------------------------

    static int openMenuCommand(ServerPlayer player) {
        if (!repairAllowed(player)) {
            CommunityServer.say(player, Outcome.REFUSED.message);
            return 0;
        }
        if (player.containerMenu != player.inventoryMenu || !player.containerMenu.getCarried().isEmpty()) {
            CommunityServer.say(player, Outcome.SCREEN_OPEN.message);
            return 0;
        }
        var chest = new SimpleContainer(MENU_SIZE);
        populateIcons(chest, player);
        player.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new Handler(sync, inventory, chest, player),
            Component.literal("Smart Anvil")));
        return player.containerMenu instanceof Handler ? 1 : 0;
    }

    static int repairItemCommand(ServerPlayer player) {
        ActionResult result = repairHeldItem(player, false);
        CommunityServer.say(player, result.detail());
        overlay(player, result.detail());
        return result.ok() ? 1 : 0;
    }

    static int renameCommand(ServerPlayer player, String text) {
        ActionResult result = renameHeldItem(player, text);
        CommunityServer.say(player, result.detail());
        overlay(player, result.detail());
        return result.ok() ? 1 : 0;
    }

    static int costCommand(ServerPlayer player) {
        if (!repairAllowed(player)) {
            CommunityServer.say(player, Outcome.REFUSED.message);
            return 0;
        }
        ItemStack held = player.getMainHandItem();
        long xp = currentXpPoints(player);
        String repairStatus = inspectRepairStatus(player, held);
        String renameStatus = isSingleVanillaItem(held)
            ? "Rename ready (" + RENAME_XP_COST + " XP)"
            : "Rename requires 1 vanilla item";
        String summary = "Smart Anvil • Repair: " + REPAIR_XP_COST + " XP + 1 material (+33%), "
            + "Rename: " + RENAME_XP_COST + " XP (1-32 chars). "
            + "Your XP: " + xp + " pts. Held: " + repairStatus + "; " + renameStatus + ".";
        CommunityServer.say(player, summary);
        overlay(player, "Repair: " + REPAIR_XP_COST + " XP + 1 mat | Rename: " + RENAME_XP_COST + " XP | XP: " + xp);
        return 1;
    }

    private static String inspectRepairStatus(ServerPlayer player, ItemStack held) {
        if (held.isEmpty()) return "empty hand";
        if (held.getCount() > held.getMaxStackSize() || hasOversizedMaterial(player, held)) {
            return "oversized stack blocks repair";
        }
        if (!isRepairableDamagedItem(held)) {
            return held.isDamageableItem() && !held.isDamaged()
                ? "already full durability"
                : "not a single damaged vanilla repairable item";
        }
        int restore = repairRestoreAmount(held);
        boolean hasMat = findPlainMaterial(player, held.get(DataComponents.REPAIRABLE));
        boolean hasXp = currentXpPoints(player) >= REPAIR_XP_COST;
        if (!hasMat) return "missing plain repair material (+" + restore + " dur)";
        if (!hasXp) return "need " + REPAIR_XP_COST + " XP (+" + restore + " dur)";
        return "ready (+" + restore + " durability)";
    }

    private static boolean hasOversizedMaterial(ServerPlayer player, ItemStack held) {
        Repairable repairable = held.get(DataComponents.REPAIRABLE);
        if (repairable == null) return false;
        Inventory inv = player.getInventory();
        for (int i = 0; i < MAIN_SLOTS; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && repairable.isValidRepairItem(s) && (s.getCount() < 1 || s.getCount() > s.getMaxStackSize())) {
                return true;
            }
        }
        return false;
    }

    private static boolean findPlainMaterial(ServerPlayer player, Repairable repairable) {
        if (repairable == null) return false;
        Inventory inv = player.getInventory();
        int selected = inv.getSelectedSlot();
        for (int i = 0; i < MAIN_SLOTS; i++) {
            if (i == selected) continue;
            if (isPlainRepairIngredient(inv.getItem(i), repairable)) return true;
        }
        return false;
    }

    // ---- Guarded 27-slot Chest Menu -------------------------------------------------------------

    private static void populateIcons(SimpleContainer chest, ServerPlayer owner) {
        chest.clearContent();
        CreativeStudio.icon(chest, SLOT_GUIDE, Items.BOOK, "Smart Anvil",
            "Material Repair: +33% durability for 1 material + " + REPAIR_XP_COST + " XP.",
            "No 'Too Expensive!' cap. Keeps enchantments, trims, and name.",
            "Rename with /repair rename <text> (" + RENAME_XP_COST + " XP).",
            "World Anvil: Sneak + Right-Click damaged anvil with Iron Block.");

        ItemStack held = owner.getMainHandItem();
        Item previewIcon = held.isEmpty() || !isVanillaOnly(held) ? Items.ANVIL : held.getItem();
        String heldTitle = held.isEmpty()
            ? "No Held Item"
            : truncateCodePoints(sanitizeText(held.getHoverName().getString()), 40);
        if (heldTitle.isEmpty()) heldTitle = "Held Item";
        List<String> previewLore = new ArrayList<>();
        if (held.isEmpty()) {
            previewLore.add("Hold a damaged vanilla tool or armor piece.");
        } else if (held.isDamageableItem()) {
            int max = held.getMaxDamage();
            int cur = Math.max(0, max - held.getDamageValue());
            previewLore.add("Durability: " + cur + " / " + max);
        } else {
            previewLore.add("Count: " + held.getCount());
        }
        previewLore.add("Status: " + inspectRepairStatus(owner, held));
        CreativeStudio.icon(chest, SLOT_PREVIEW, previewIcon, "Held: " + heldTitle,
            previewLore.toArray(String[]::new));

        CreativeStudio.icon(chest, SLOT_REPAIR, Items.ANVIL, "Material Repair (+33%)",
            "Cost: 1 matching plain material + " + REPAIR_XP_COST + " XP",
            "Click to repair your held item.",
            "Status: " + inspectRepairStatus(owner, held));

        CreativeStudio.icon(chest, SLOT_COST, Items.PAPER, "Cost & Forge Stats",
            "Material Repair: 1 material + " + REPAIR_XP_COST + " XP (+33%)",
            "Clean Rename: " + RENAME_XP_COST + " XP (/repair rename <text>)",
            "Your XP: " + currentXpPoints(owner) + " pts",
            "Repairs: " + repairsCount(owner) + " | Renames: " + renamesCount(owner));

        CreativeStudio.icon(chest, SLOT_CLOSE, Items.BARRIER, "Close");
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final SimpleContainer chest;
        String notice = "";

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = GameModes.current(owner);
            this.chest = chest;
        }

        @Override public boolean stillValid(Player p) {
            return p == owner
                && owner.connection == connection
                && owner.containerMenu == this
                && repairAllowed(owner)
                && owner.level() == world
                && GameModes.current(owner) == mode;
        }

        @Override public ItemStack quickMoveStack(Player p, int slot) {
            return ItemStack.EMPTY;
        }

        @Override public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
            return false;
        }

        @Override public void clicked(int slot, int button, ContainerInput action, Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this) return;
            if (!stillValid(p)) {
                owner.closeContainer();
                return;
            }
            if ((action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button < 0 || button > 1
                || !getCarried().isEmpty()) {
                sendAllDataToRemote();
                return;
            }
            if (slot == SLOT_CLOSE) {
                owner.closeContainer();
                return;
            }
            if (slot == SLOT_REPAIR) {
                ActionResult result = repairHeldItem(owner, true);
                notice = result.detail();
                populateIcons(chest, owner);
                overlay(owner, notice);
                sendAllDataToRemote();
                return;
            }
            sendAllDataToRemote();
        }
    }
}
