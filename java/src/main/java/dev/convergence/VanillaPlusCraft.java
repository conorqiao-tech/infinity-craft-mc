package dev.convergence;

import eu.pb4.polymer.core.api.block.PolymerBlockUtils;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.clock.ClockTimeMarkers;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Vanilla+ wishlist features that need no client mod: a working Fletching Table, sneak-timber for
 * natural trees with ordinary axes, and a half-the-players sleep vote. Everything runs on the server
 * thread with vanilla menus, blocks and items, so Java and Bedrock (Geyser) players see the same thing.
 */
final class VanillaPlusCraft {
    static final String TIMBER_OFF = "vanilla_plus_timber_off";
    static final int MAX_LOGS = 64, TIMBER_RADIUS = 4, TIMBER_HEIGHT = 32, MIN_NATURAL_LEAVES = 2;
    static final int MENU_SIZE = 27, GUIDE = 4, CLOSE = 22, QUICK_REPEATS = 8;
    static final int SLEEP_STABLE_TICKS = 20, SLEEP_MESSAGE_GAP = 10;
    private static final long NIGHT_START = 12523L, NIGHT_END = 23477L;
    private static final int MAIN_SLOTS = 36;
    private static final Map<GameModes.Mode, SleepVote> VOTES = new EnumMap<>(GameModes.Mode.class);
    private static final Map<Block, Set<Block>> LOG_LEAVES = Map.of(
        Blocks.OAK_LOG, Set.of(Blocks.OAK_LEAVES, Blocks.AZALEA_LEAVES, Blocks.FLOWERING_AZALEA_LEAVES),
        Blocks.SPRUCE_LOG, Set.of(Blocks.SPRUCE_LEAVES),
        Blocks.BIRCH_LOG, Set.of(Blocks.BIRCH_LEAVES),
        Blocks.JUNGLE_LOG, Set.of(Blocks.JUNGLE_LEAVES),
        Blocks.ACACIA_LOG, Set.of(Blocks.ACACIA_LEAVES),
        Blocks.DARK_OAK_LOG, Set.of(Blocks.DARK_OAK_LEAVES),
        Blocks.PALE_OAK_LOG, Set.of(Blocks.PALE_OAK_LEAVES),
        Blocks.MANGROVE_LOG, Set.of(Blocks.MANGROVE_LEAVES),
        Blocks.CHERRY_LOG, Set.of(Blocks.CHERRY_LEAVES),
        Blocks.POPLAR_LOG, Set.of(Blocks.RED_POPLAR_LEAVES, Blocks.ORANGE_POPLAR_LEAVES, Blocks.YELLOW_POPLAR_LEAVES));
    private static boolean felling;

    private VanillaPlusCraft() {}

    enum Recipe {
        BULK_ARROWS(10, Items.ARROW, "Bulk Arrows", "1 Flint + 1 Stick + 1 Feather", "Makes 8 Arrows (twice the crafting-table yield)."),
        SPECTRAL_ARROWS(12, Items.SPECTRAL_ARROW, "Spectral Arrows", "4 Arrows + 2 Glowstone Dust", "Makes 4 Spectral Arrows."),
        TIPPED_ARROWS(14, Items.TIPPED_ARROW, "Tipped Arrow Infusion", "8 Arrows + 1 Potion with an effect",
            "Makes 8 matching Tipped Arrows and returns the Glass Bottle."),
        RESTRING(16, Items.STRING, "Bow / Crossbow Restring", "1 damaged Bow or Crossbow + 2 String",
            "Restores half of its maximum durability. Enchantments and its name stay.");

        final int slot;
        final Item icon;
        final String label, cost, result;

        Recipe(int slot, Item icon, String label, String cost, String result) {
            this.slot = slot;
            this.icon = icon;
            this.label = label;
            this.cost = cost;
            this.result = result;
        }

        static Recipe at(int slot) {
            for (var recipe : values()) if (recipe.slot == slot) return recipe;
            return null;
        }
    }

    enum Outcome {
        CRAFTED(""),
        REFUSED("Fletching works in Survival, Hardcore and Creative after closing other screens."),
        MISSING("You do not have the ingredients for that recipe."),
        OVERSIZED("An ingredient stack is larger than its normal size. Split it before fletching."),
        NO_ROOM("Make room in your inventory first. Nothing was used."),
        NOTHING_TO_RESTRING("Hold or carry a damaged vanilla Bow or Crossbow to restring.");

        final String message;

        Outcome(String message) { this.message = message; }
    }

    static void register() {
        UseBlockCallback.EVENT.register(VanillaPlusCraft::use);
        // Tell Polymer this vanilla-block open handled the click so follow-up use packets do not fire a held item.
        PolymerBlockUtils.POLYMER_BLOCK_INTERACTION_CHECK.register(
            (state, player, hand, stack, world, hit, result) ->
                hand == InteractionHand.MAIN_HAND && state.is(Blocks.FLETCHING_TABLE)
                    && result == InteractionResult.SUCCESS_SERVER
                    && player.containerMenu instanceof Handler handler
                    && handler.owner == player && handler.table.equals(hit.getBlockPos()));
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (player instanceof ServerPlayer p && world instanceof ServerLevel level) timber(p, level, pos, state);
        });
        ServerTickEvents.END_SERVER_TICK.register(VanillaPlusCraft::tickSleep);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> VOTES.clear());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("timber")
                .executes(ctx -> setTimber(ctx.getSource().getPlayerOrException(), !timberEnabled(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("on").executes(ctx -> setTimber(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setTimber(ctx.getSource().getPlayerOrException(), false)))));
    }

    // ---- Shared gates -------------------------------------------------------------------------

    private static boolean activePlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    /** Active, alive, non-spectator, non-Adventure players in a Survival, Hardcore or Creative world matching their mode. */
    static boolean usable(ServerPlayer p) {
        if (!ServerMenu.allowed(p) || p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        var mode = GameModes.current(p);
        return (mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE || mode == GameModes.Mode.CREATIVE)
            && GameModes.of(p.level()) == mode;
    }

    /** Server items, menu items and anything carrying custom data are never treated as vanilla materials. */
    static boolean custom(ItemStack stack) {
        return !stack.isEmpty() && (Convergence.custom(stack) || ServerMenu.isNavigator(stack)
            || stack.has(DataComponents.CUSTOM_DATA) || !Convergence.id(stack).startsWith("minecraft:"));
    }

    private static boolean editable(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos) && level.mayInteract(p, pos) && p.mayInteract(level, pos);
    }

    // ---- Functional Fletching Table -------------------------------------------------------------

    static InteractionResult use(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!(player instanceof ServerPlayer p) || !(level instanceof ServerLevel world) || hand != InteractionHand.MAIN_HAND
            || p.isShiftKeyDown()
            || world.getChunkSource().getChunkNow(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) == null
            || !world.getBlockState(hit.getBlockPos()).is(Blocks.FLETCHING_TABLE)
            || custom(p.getMainHandItem()) || custom(p.getOffhandItem())) return InteractionResult.PASS;
        return open(p, hit.getBlockPos()) ? InteractionResult.SUCCESS_SERVER : InteractionResult.PASS;
    }

    static boolean open(ServerPlayer p, BlockPos table) {
        var level = p.level();
        if (!usable(p) || p.containerMenu != p.inventoryMenu || !p.inventoryMenu.getCarried().isEmpty()
            || !level.getBlockState(table).is(Blocks.FLETCHING_TABLE) || !editable(p, level, table)
            || !p.isWithinBlockInteractionRange(table, 1.0)) return false;
        var chest = new SimpleContainer(MENU_SIZE);
        CreativeStudio.icon(chest, GUIDE, Items.BOOK, "Fletching Table",
            "Click a recipe to craft once; Shift-click crafts up to " + QUICK_REPEATS + " times.",
            "Ingredients come from your inventory. Nothing is used unless the result fits.",
            "Custom server items and menu items are never used as ingredients.");
        for (var recipe : Recipe.values()) CreativeStudio.icon(chest, recipe.slot, recipe.icon, recipe.label, recipe.cost, recipe.result);
        CreativeStudio.icon(chest, CLOSE, Items.BARRIER, "Close");
        p.openMenu(new SimpleMenuProvider((sync, inventory, who) -> new Handler(sync, inventory, chest, p, table),
            Component.literal("Fletching Table")));
        return p.containerMenu instanceof Handler;
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final BlockPos table;
        String notice = "";

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner, BlockPos table) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            connection = owner.connection;
            world = owner.level();
            mode = GameModes.current(owner);
            this.table = table.immutable();
        }

        @Override public boolean stillValid(Player p) {
            return p == owner && owner.connection == connection && owner.containerMenu == this && usable(owner)
                && owner.level() == world && GameModes.current(owner) == mode
                && owner.distanceToSqr(Vec3.atCenterOf(table)) <= 64
                && editable(owner, world, table)
                && world.getBlockState(table).is(Blocks.FLETCHING_TABLE);
        }
        @Override public ItemStack quickMoveStack(Player p, int slot) { return ItemStack.EMPTY; }
        @Override public void setSelectedBundleItemIndex(int slot, int selected) {}
        @Override public void clicked(int slot, int button, ContainerInput action, Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this) return;
            if (!stillValid(p)) { owner.closeContainer(); return; }
            if ((action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE) || button < 0 || button > 1
                || !getCarried().isEmpty()) { sendAllDataToRemote(); return; }
            if (slot == CLOSE) { owner.closeContainer(); return; }
            var recipe = Recipe.at(slot);
            if (recipe == null) { sendAllDataToRemote(); return; }
            int crafted = 0;
            Outcome outcome;
            do {
                outcome = craft(owner, recipe);
                if (outcome == Outcome.CRAFTED) crafted++;
            } while (action == ContainerInput.QUICK_MOVE && outcome == Outcome.CRAFTED && crafted < QUICK_REPEATS);
            notice = crafted > 0 ? recipe.label + " ×" + crafted + " crafted." : outcome.message;
            Convergence.say(owner, notice);
            sendAllDataToRemote();
        }
    }

    private static boolean plain(ItemStack stack, Item item) {
        return stack.is(item) && !custom(stack) && stack.getComponentsPatch().isEmpty();
    }

    private static boolean vanillaPotion(ItemStack stack) {
        if (!stack.is(Items.POTION) || custom(stack)) return false;
        if (!stack.getComponentsPatch().forget(type -> type == DataComponents.POTION_CONTENTS).isEmpty()) return false;
        var contents = stack.get(DataComponents.POTION_CONTENTS);
        return contents != null && contents.isPotionWithoutCustomEffects() && contents.hasEffects()
            && contents.customColor().isEmpty() && contents.customName().isEmpty();
    }

    /** Any stack of an ingredient type above its normal limit blocks the whole recipe. */
    private static boolean oversized(List<ItemStack> slots, Item... items) {
        for (var stack : slots) for (var item : items)
            if (stack.is(item) && stack.getCount() > stack.getMaxStackSize()) return true;
        return false;
    }

    /** Takes from the smallest matching stacks first so exact-fit stacks empty slots for outputs. */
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

    private static boolean restringable(ItemStack stack) {
        return (stack.is(Items.BOW) || stack.is(Items.CROSSBOW)) && !custom(stack) && stack.isDamageableItem() && stack.isDamaged();
    }

    /**
     * One atomic craft from the main inventory. The plan runs on copies; the real inventory changes
     * only when every input was found and every output fits, so a refusal never loses an item.
     */
    static Outcome craft(ServerPlayer p, Recipe recipe) {
        if (!usable(p)) return Outcome.REFUSED;
        var inventory = p.getInventory();
        var slots = new ArrayList<ItemStack>(MAIN_SLOTS);
        for (int i = 0; i < MAIN_SLOTS; i++) slots.add(inventory.getItem(i).copy());
        var outcome = switch (recipe) {
            case BULK_ARROWS -> {
                if (oversized(slots, Items.FLINT, Items.STICK, Items.FEATHER, Items.ARROW)) yield Outcome.OVERSIZED;
                if (!take(slots, s -> plain(s, Items.FLINT), 1) || !take(slots, s -> plain(s, Items.STICK), 1)
                    || !take(slots, s -> plain(s, Items.FEATHER), 1)) yield Outcome.MISSING;
                yield give(slots, new ItemStack(Items.ARROW, 8)) ? Outcome.CRAFTED : Outcome.NO_ROOM;
            }
            case SPECTRAL_ARROWS -> {
                if (oversized(slots, Items.ARROW, Items.GLOWSTONE_DUST, Items.SPECTRAL_ARROW)) yield Outcome.OVERSIZED;
                if (!take(slots, s -> plain(s, Items.ARROW), 4) || !take(slots, s -> plain(s, Items.GLOWSTONE_DUST), 2))
                    yield Outcome.MISSING;
                yield give(slots, new ItemStack(Items.SPECTRAL_ARROW, 4)) ? Outcome.CRAFTED : Outcome.NO_ROOM;
            }
            case TIPPED_ARROWS -> {
                if (oversized(slots, Items.ARROW, Items.POTION, Items.TIPPED_ARROW, Items.GLASS_BOTTLE)) yield Outcome.OVERSIZED;
                int potion = -1;
                for (int i = 0; i < slots.size() && potion < 0; i++)
                    if (vanillaPotion(slots.get(i))) potion = i;
                if (potion < 0) yield Outcome.MISSING;
                PotionContents contents = slots.get(potion).get(DataComponents.POTION_CONTENTS);
                if (!take(slots, s -> plain(s, Items.ARROW), 8)) yield Outcome.MISSING;
                slots.set(potion, ItemStack.EMPTY);
                var arrows = new ItemStack(Items.TIPPED_ARROW, 8);
                arrows.set(DataComponents.POTION_CONTENTS, contents);
                yield give(slots, arrows) && give(slots, new ItemStack(Items.GLASS_BOTTLE)) ? Outcome.CRAFTED : Outcome.NO_ROOM;
            }
            case RESTRING -> {
                if (oversized(slots, Items.BOW, Items.CROSSBOW, Items.STRING)) yield Outcome.OVERSIZED;
                int selected = inventory.getSelectedSlot(), bow = -1;
                if (selected >= 0 && selected < MAIN_SLOTS && restringable(slots.get(selected))) bow = selected;
                for (int i = 0; i < slots.size() && bow < 0; i++) if (restringable(slots.get(i))) bow = i;
                if (bow < 0) yield Outcome.NOTHING_TO_RESTRING;
                var weapon = slots.get(bow);
                if (!take(slots, s -> plain(s, Items.STRING), 2)) yield Outcome.MISSING;
                int restored = (weapon.getMaxDamage() + 1) / 2;
                weapon.setDamageValue(Math.max(0, weapon.getDamageValue() - restored));
                yield Outcome.CRAFTED;
            }
        };
        if (outcome != Outcome.CRAFTED) return outcome;
        for (int i = 0; i < MAIN_SLOTS; i++)
            if (!ItemStack.matches(inventory.getItem(i), slots.get(i))) inventory.setItem(i, slots.get(i));
        inventory.setChanged();
        p.containerMenu.broadcastChanges();
        return Outcome.CRAFTED;
    }

    // ---- Natural-tree sneak-timber ---------------------------------------------------------------

    static boolean timberEnabled(ServerPlayer p) {
        return !GameModes.state(p).getBooleanOr(TIMBER_OFF, false);
    }

    static int setTimber(ServerPlayer p, boolean enabled) {
        if (!activePlayer(p)) return 0;
        if (enabled) GameModes.state(p).remove(TIMBER_OFF);
        else GameModes.state(p).putBoolean(TIMBER_OFF, true);
        PlayerPersistence.save(p);
        CommunityServer.say(p, enabled
            ? "Sneak-Timber ON: sneak while breaking a natural tree log with a vanilla axe to fell the tree. /timber off disables it."
            : "Sneak-Timber OFF: logs break one at a time. /timber on enables it again.");
        return 1;
    }

    /** Only ordinary minecraft: axes; the server's own powered tools keep their separate behavior. */
    static boolean vanillaAxe(ItemStack stack) {
        return stack.is(ItemTags.AXES) && !custom(stack);
    }

    /**
     * Fabric's break callback runs before vanilla wears the axe for the log the player broke, so one
     * break's wear is reserved for that pending break and one more is always left on the axe.
     */
    private static boolean axeReady(ServerPlayer p) {
        var axe = p.getMainHandItem();
        if (!vanillaAxe(axe)) return false;
        if (p.hasInfiniteMaterials() || !axe.isDamageableItem()) return true;
        Tool tool = axe.get(DataComponents.TOOL);
        int perBreak = tool != null ? Math.max(0, tool.damagePerBlock()) : 1;
        return perBreak == 0 || axe.getDamageValue() + 2L * perBreak < axe.getMaxDamage();
    }

    private static boolean trunk(BlockState state) {
        return state.is(BlockTags.LOGS) && LOG_LEAVES.containsKey(state.getBlock());
    }

    private static boolean matchingNaturalLeaf(ServerLevel level, BlockPos pos, Set<Block> leaves) {
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return false;
        var state = level.getBlockState(pos);
        return state.getBlock() instanceof LeavesBlock && leaves.contains(state.getBlock())
            && state.hasProperty(LeavesBlock.PERSISTENT) && !state.getValue(LeavesBlock.PERSISTENT);
    }

    private static int matchingNaturalLeafCount(ServerLevel level, BlockPos pos, Set<Block> leaves) {
        int count = 0;
        for (var face : Direction.values()) if (matchingNaturalLeaf(level, pos.relative(face), leaves)) count++;
        return count;
    }

    private static Set<BlockPos> squareAt(ServerPlayer p, ServerLevel level, BlockPos origin, Block species, int minX, int minZ) {
        var square = new HashSet<BlockPos>();
        for (int dx = 0; dx <= 1; dx++) for (int dz = 0; dz <= 1; dz++) {
            var corner = new BlockPos(minX + dx, origin.getY(), minZ + dz);
            var above = corner.above();
            boolean baseLog = corner.equals(origin) || (editable(p, level, corner) && level.getBlockState(corner).is(species));
            boolean upLog = editable(p, level, above) && level.getBlockState(above).is(species);
            if (!baseLog || !upLog) return Set.of();
            square.add(corner.immutable());
        }
        return square;
    }

    /**
     * Returns the broken log alone (1×1 trunk), all four corners if the broken log belongs to a
     * unique full 2×2 square of the same log species continuing straight up with an empty same-species
     * 8-position perimeter at origin Y and Y+1 (failing closed on unloaded perimeter chunks), or empty
     * if ambiguous (for example, a cabin wall flush against a 2×2 trunk or consecutive partial cuts).
     */
    private static Set<BlockPos> trunkBase(ServerPlayer p, ServerLevel level, BlockPos origin, Block species) {
        var candidates = new ArrayList<Set<BlockPos>>();
        int bx = 0, bz = 0;
        for (int ox = -1; ox <= 0; ox++) for (int oz = -1; oz <= 0; oz++) {
            var square = squareAt(p, level, origin, species, origin.getX() + ox, origin.getZ() + oz);
            if (!square.isEmpty()) {
                candidates.add(square);
                bx = origin.getX() + ox;
                bz = origin.getZ() + oz;
            }
        }
        if (candidates.size() > 1) return Set.of();
        if (candidates.isEmpty()) return Set.of(origin.immutable());
        int[][] perimeter = {
            {bx - 1, bz}, {bx - 1, bz + 1}, {bx + 2, bz}, {bx + 2, bz + 1},
            {bx, bz - 1}, {bx + 1, bz - 1}, {bx, bz + 2}, {bx + 1, bz + 2}
        };
        for (var xz : perimeter) for (int dy = 0; dy <= 1; dy++) {
            var side = new BlockPos(xz[0], origin.getY() + dy, xz[1]);
            if (level.getChunkSource().getChunkNow(side.getX() >> 4, side.getZ() >> 4) == null) return Set.of();
            if (level.getBlockState(side).is(species)) return Set.of();
        }
        return candidates.getFirst();
    }

    private static boolean inTrunk(BlockPos pos, Set<BlockPos> base) {
        for (var root : base) if (pos.getX() == root.getX() && pos.getZ() == root.getZ()) return true;
        return false;
    }

    /**
     * Orthogonal (6-neighbor) upward search restricted to the trunk column(s) plus crown logs
     * directly touching matching-species natural leaves, so adjacent cabin walls are never felled.
     */
    static List<BlockPos> cluster(ServerPlayer p, ServerLevel level, BlockPos origin, Block species) {
        var leaves = LOG_LEAVES.getOrDefault(species, Set.of());
        if (leaves.isEmpty()) return List.of();
        var base = trunkBase(p, level, origin, species);
        if (base.isEmpty()) return List.of();
        var found = new ArrayList<BlockPos>();
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<BlockPos>();
        seen.add(origin.immutable());
        queue.add(origin.immutable());
        for (var root : base) {
            if (found.size() >= MAX_LOGS || !seen.add(root)) continue;
            found.add(root);
            queue.add(root);
        }
        while (!queue.isEmpty() && found.size() < MAX_LOGS) {
            var at = queue.removeFirst();
            for (var dir : Direction.values()) {
                var next = at.relative(dir);
                if (found.size() >= MAX_LOGS || !seen.add(next) || next.getY() < origin.getY()
                    || next.getY() > origin.getY() + TIMBER_HEIGHT
                    || Math.abs(next.getX() - origin.getX()) > TIMBER_RADIUS
                    || Math.abs(next.getZ() - origin.getZ()) > TIMBER_RADIUS
                    || !editable(p, level, next) || !level.getBlockState(next).is(species)) continue;
                if (!inTrunk(next, base) && (next.getY() <= origin.getY() || matchingNaturalLeafCount(level, next, leaves) < MIN_NATURAL_LEAVES)) continue;
                found.add(next);
                queue.add(next);
            }
        }
        return found;
    }

    /** True only when at least two distinct matching-species natural leaves touch upper cluster logs. */
    static boolean naturalCanopy(ServerLevel level, BlockPos origin, Block species, List<BlockPos> logs) {
        var leaves = LOG_LEAVES.getOrDefault(species, Set.of());
        if (leaves.isEmpty()) return false;
        var matched = new HashSet<BlockPos>();
        for (var log : logs) {
            if (log.getY() <= origin.getY()) continue;
            for (var face : Direction.values()) {
                var near = log.relative(face);
                if (near.getY() <= origin.getY() || !matchingNaturalLeaf(level, near, leaves)) continue;
                matched.add(near);
                if (matched.size() >= MIN_NATURAL_LEAVES) return true;
            }
        }
        return false;
    }

    static boolean timberReady(ServerPlayer p, ServerLevel level) {
        return !felling && p.level() == level && p.isShiftKeyDown() && usable(p) && timberEnabled(p) && axeReady(p)
            && level.getGameRules().get(GameRules.BLOCK_DROPS);
    }

    /**
     * After vanilla breaks the first log, fell up to 64 additional logs of a natural tree through
     * the player's normal block-breaking path: protection hooks, drops, Fortune/Silk Touch, mined
     * stats, exhaustion and Unbreaking-aware axe wear all stay vanilla.
     */
    static int timber(ServerPlayer p, ServerLevel level, BlockPos origin, BlockState broken) {
        if (!trunk(broken) || !timberReady(p, level)) return 0;
        var logs = cluster(p, level, origin, broken.getBlock());
        if (logs.isEmpty() || !naturalCanopy(level, origin, broken.getBlock(), logs)) return 0;
        int felled = 0;
        felling = true;
        try {
            for (var log : logs) {
                if (!axeReady(p) || !p.isShiftKeyDown() || !usable(p)) break;
                if (!editable(p, level, log) || !level.getBlockState(log).is(broken.getBlock())) continue;
                if (p.gameMode.destroyBlock(log)) felled++;
            }
        } finally {
            felling = false;
        }
        return felled;
    }

    // ---- Multiplayer sleep ----------------------------------------------------------------------

    /** Per-mode vote state: the last announced count and how long the threshold has held. */
    static final class SleepVote {
        int sleeping = -1, total = -1, sentAt = Integer.MIN_VALUE / 2, readySince = -1;
        String message = "";

        void reset() {
            sleeping = -1;
            total = -1;
            readySince = -1;
        }
    }

    record Tally(int sleeping, int total, List<ServerPlayer> eligible) {
        boolean enough() { return sleeping > 0 && sleeping * 2 >= total; }
        String text() { return sleeping + "/" + total + " sleeping (50% needed to skip night/storm)"; }
    }

    enum SleepResult { IDLE, WAITING, SKIPPED }

    enum SkipOutcome {
        NONE(""),
        NIGHT("night skipped"),
        STORM("storm cleared"),
        RAIN("weather cleared"),
        BOTH("night skipped and weather cleared");

        final String text;

        SkipOutcome(String text) { this.text = text; }
    }

    /** Exact clear-weather night window (12523..23477), independent of thunderstorm skylight darkening. */
    static boolean isNight(ServerLevel level) {
        if (level.dimensionType().hasFixedTime() || level.dimensionType().defaultClock().isEmpty()) return false;
        long timeOfDay = Math.floorMod(level.getDefaultClockTime(), 24000L);
        return timeOfDay >= NIGHT_START && timeOfDay <= NIGHT_END;
    }

    private static boolean canSkipTime(ServerLevel level, boolean night) {
        return night && level.getGameRules().get(GameRules.ADVANCE_TIME) && level.dimensionType().defaultClock().isPresent();
    }

    private static boolean canClearWeather(ServerLevel level) {
        var weather = level.getWeatherData();
        return (weather.isThundering() || weather.isRaining()) && level.getGameRules().get(GameRules.ADVANCE_WEATHER);
    }

    /** Alive, non-spectator, active players in this mode's own world; other modes and dimensions never count. */
    static Tally tally(ServerLevel level, GameModes.Mode mode, Collection<? extends ServerPlayer> candidates) {
        var server = level.getServer();
        var eligible = new ArrayList<ServerPlayer>();
        int sleeping = 0;
        for (var p : candidates) {
            if (p.level() != level || !p.isAlive() || p.isRemoved() || p.isSpectator()
                || server.getPlayerList().getPlayer(p.getUUID()) != p || GameModes.current(p) != mode) continue;
            eligible.add(p);
            if (p.isSleeping()) sleeping++;
        }
        return new Tally(sleeping, eligible.size(), List.copyOf(eligible));
    }

    static void tickSleep(MinecraftServer server) {
        for (var mode : List.of(GameModes.Mode.SURVIVAL, GameModes.Mode.HARDCORE)) {
            var level = GameModes.world(server, mode);
            if (level != null) tickVote(VOTES.computeIfAbsent(mode, m -> new SleepVote()), level, mode, level.players(), server.getTickCount());
        }
    }

    static SleepResult tickVote(SleepVote vote, ServerLevel level, GameModes.Mode mode, Collection<? extends ServerPlayer> candidates, int now) {
        if ((mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) || !level.canSleepThroughNights()) {
            vote.reset();
            return SleepResult.IDLE;
        }
        var tally = tally(level, mode, candidates);
        if (tally.sleeping() == 0) { vote.reset(); return SleepResult.IDLE; }
        if ((tally.sleeping() != vote.sleeping || tally.total() != vote.total) && now - vote.sentAt >= SLEEP_MESSAGE_GAP) {
            vote.sleeping = tally.sleeping();
            vote.total = tally.total();
            vote.sentAt = now;
            announce(vote, tally, tally.text());
        }
        // Check night from the clock (not weather-darkened skylight) and skip retrying when nothing can change.
        boolean night = isNight(level), storm = level.getWeatherData().isThundering();
        boolean actionable = canSkipTime(level, night) || (canClearWeather(level) && (storm || night));
        if (!tally.enough() || !(night || storm) || !actionable) { vote.readySince = -1; return SleepResult.WAITING; }
        if (vote.readySince < 0) vote.readySince = now;
        if (now - vote.readySince < SLEEP_STABLE_TICKS) return SleepResult.WAITING;
        var outcome = skip(level, night);
        if (outcome == SkipOutcome.NONE) { vote.readySince = -1; return SleepResult.WAITING; }
        vote.reset();
        vote.sentAt = now;
        announce(vote, tally, tally.sleeping() + "/" + tally.total() + " slept • " + outcome.text);
        return SleepResult.SKIPPED;
    }

    private static void announce(SleepVote vote, Tally tally, String text) {
        vote.message = text;
        for (var p : tally.eligible()) {
            QuickHudPanel.yieldHud(p);
            p.sendOverlayMessage(Component.literal(text));
        }
    }

    /** Mirrors vanilla's own night skip, reporting accurately whether time, weather, or both changed. */
    static SkipOutcome skip(ServerLevel level, boolean night) {
        boolean movedTime = false, clearedWeather = false, wasThundering = level.getWeatherData().isThundering();
        var clock = level.dimensionType().defaultClock();
        if (canSkipTime(level, night) && clock.isPresent())
            movedTime = level.clockManager().moveToTimeMarker(clock.get(), ClockTimeMarkers.WAKE_UP_FROM_SLEEP)
                == net.minecraft.world.clock.ServerClockManager.MoveResult.MOVED;
        if (canClearWeather(level)) {
            level.resetWeatherCycle();
            clearedWeather = true;
        }
        if (!movedTime && !clearedWeather) return SkipOutcome.NONE;
        for (var p : List.copyOf(level.players())) if (p.isSleeping()) p.stopSleepInBed(false, false);
        level.updateSleepingPlayerList();
        level.updateSkyBrightness();
        if (movedTime && clearedWeather) return SkipOutcome.BOTH;
        if (movedTime) return SkipOutcome.NIGHT;
        return wasThundering ? SkipOutcome.STORM : SkipOutcome.RAIN;
    }
}
