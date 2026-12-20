package dev.convergence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
    static final int MAX_LOGS = 64, TIMBER_RADIUS = 8, TIMBER_HEIGHT = 32;
    static final int MENU_SIZE = 27, GUIDE = 4, CLOSE = 22, QUICK_REPEATS = 8;
    static final int SLEEP_STABLE_TICKS = 20, SLEEP_MESSAGE_GAP = 10;
    private static final int MAIN_SLOTS = 36;
    private static final Map<GameModes.Mode, SleepVote> VOTES = new EnumMap<>(GameModes.Mode.class);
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

    /** Active, alive, non-spectator players in a Survival, Hardcore or Creative world that matches their mode. */
    static boolean usable(ServerPlayer p) {
        if (!ServerMenu.allowed(p)) return false;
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
            || p.isShiftKeyDown() || !world.getBlockState(hit.getBlockPos()).is(Blocks.FLETCHING_TABLE)
            || custom(p.getMainHandItem()) || custom(p.getOffhandItem())) return InteractionResult.PASS;
        if (open(p, hit.getBlockPos())) return InteractionResult.SUCCESS_SERVER;
        if (!usable(p)) Convergence.say(p, Outcome.REFUSED.message);
        return InteractionResult.PASS;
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
                && world.getBlockState(table).is(Blocks.FLETCHING_TABLE)
                && owner.distanceToSqr(Vec3.atCenterOf(table)) <= 64;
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
        return stack.is(item) && !custom(stack);
    }

    /** Any stack of an ingredient type above its normal limit blocks the whole recipe. */
    private static boolean oversized(List<ItemStack> slots, Item... items) {
        for (var stack : slots) for (var item : items)
            if (stack.is(item) && stack.getCount() > stack.getMaxStackSize()) return true;
        return false;
    }

    private static boolean take(List<ItemStack> slots, Predicate<ItemStack> wanted, int count) {
        int available = 0;
        for (var stack : slots) if (wanted.test(stack)) available += stack.getCount();
        if (available < count) return false;
        for (var stack : slots) {
            if (count == 0) break;
            if (!wanted.test(stack)) continue;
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
                for (int i = 0; i < slots.size() && potion < 0; i++) {
                    var stack = slots.get(i);
                    var contents = stack.get(DataComponents.POTION_CONTENTS);
                    if (plain(stack, Items.POTION) && contents != null && contents.hasEffects()) potion = i;
                }
                if (potion < 0) yield Outcome.MISSING;
                PotionContents contents = slots.get(potion).get(DataComponents.POTION_CONTENTS);
                if (!take(slots, s -> plain(s, Items.ARROW), 8)) yield Outcome.MISSING;
                slots.get(potion).shrink(1);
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
     * point is reserved for that pending break and one more is always left on the axe.
     */
    private static boolean axeReady(ServerPlayer p) {
        var axe = p.getMainHandItem();
        return vanillaAxe(axe) && (p.hasInfiniteMaterials() || !axe.isDamageableItem() || axe.getDamageValue() < axe.getMaxDamage() - 2);
    }

    private static boolean trunk(BlockState state) {
        return state.is(BlockTags.LOGS) && !net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().startsWith("stripped_");
    }

    /** Matching logs above the broken one, joined face, edge or corner, within a tree-sized box. */
    static List<BlockPos> cluster(ServerPlayer p, ServerLevel level, BlockPos origin, Block species) {
        var found = new ArrayList<BlockPos>();
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<BlockPos>();
        seen.add(origin.immutable());
        queue.add(origin.immutable());
        while (!queue.isEmpty() && found.size() < MAX_LOGS) {
            var at = queue.removeFirst();
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                var next = at.offset(dx, dy, dz);
                if (found.size() >= MAX_LOGS || !seen.add(next) || next.getY() < origin.getY() || next.getY() > origin.getY() + TIMBER_HEIGHT
                    || Math.abs(next.getX() - origin.getX()) > TIMBER_RADIUS || Math.abs(next.getZ() - origin.getZ()) > TIMBER_RADIUS
                    || !editable(p, level, next) || !level.getBlockState(next).is(species)) continue;
                found.add(next);
                queue.add(next);
            }
        }
        return found;
    }

    /** True only when generated (non-persistent) leaves touch the trunk; player-placed leaves are persistent. */
    static boolean naturalCanopy(ServerLevel level, BlockPos origin, List<BlockPos> logs) {
        var trunk = new ArrayList<BlockPos>(logs);
        trunk.add(origin);
        for (var log : trunk) for (var face : Direction.values()) {
            var near = log.relative(face);
            if (level.getChunkSource().getChunkNow(near.getX() >> 4, near.getZ() >> 4) == null) continue;
            var state = level.getBlockState(near);
            if (state.getBlock() instanceof LeavesBlock && state.hasProperty(LeavesBlock.PERSISTENT)
                && !state.getValue(LeavesBlock.PERSISTENT)) return true;
        }
        return false;
    }

    static boolean timberReady(ServerPlayer p, ServerLevel level) {
        return !felling && p.level() == level && p.isShiftKeyDown() && usable(p) && timberEnabled(p) && axeReady(p)
            && level.getGameRules().get(GameRules.BLOCK_DROPS);
    }

    /**
     * After vanilla breaks the first log, fell the rest of a natural tree through the player's own
     * block-breaking path: protection hooks, drops, Fortune/Silk Touch, mined stats, exhaustion and
     * Unbreaking-aware axe wear all stay vanilla. Stops before the axe's last durability point.
     */
    static int timber(ServerPlayer p, ServerLevel level, BlockPos origin, BlockState broken) {
        if (!trunk(broken) || !timberReady(p, level)) return 0;
        var logs = cluster(p, level, origin, broken.getBlock());
        if (logs.isEmpty() || !naturalCanopy(level, origin, logs)) return 0;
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
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) return SleepResult.IDLE;
        var tally = tally(level, mode, candidates);
        if (tally.sleeping() == 0) { vote.reset(); return SleepResult.IDLE; }
        if ((tally.sleeping() != vote.sleeping || tally.total() != vote.total) && now - vote.sentAt >= SLEEP_MESSAGE_GAP) {
            vote.sleeping = tally.sleeping();
            vote.total = tally.total();
            vote.sentAt = now;
            announce(vote, tally, tally.text());
        }
        // Leave daytime and clear skies alone, including right after vanilla's own night skip.
        boolean night = level.isDarkOutside(), storm = level.getWeatherData().isThundering();
        if (!tally.enough() || !(night || storm)) { vote.readySince = -1; return SleepResult.WAITING; }
        if (vote.readySince < 0) vote.readySince = now;
        if (now - vote.readySince < SLEEP_STABLE_TICKS) return SleepResult.WAITING;
        if (!skip(level, night)) { vote.readySince = -1; return SleepResult.WAITING; }
        vote.reset();
        vote.sentAt = now;
        announce(vote, tally, tally.sleeping() + "/" + tally.total() + " slept • " + (night ? "night skipped" : "storm cleared"));
        return SleepResult.SKIPPED;
    }

    private static void announce(SleepVote vote, Tally tally, String text) {
        vote.message = text;
        for (var p : tally.eligible()) p.sendOverlayMessage(Component.literal(text));
    }

    /** Mirrors vanilla's own night skip, but only for the parts that apply now and respect the time/weather rules. */
    static boolean skip(ServerLevel level, boolean night) {
        var rules = level.getGameRules();
        var weather = level.getWeatherData();
        boolean changed = false;
        var clock = level.dimensionType().defaultClock();
        if (night && rules.get(GameRules.ADVANCE_TIME) && clock.isPresent())
            changed = level.clockManager().moveToTimeMarker(clock.get(), ClockTimeMarkers.WAKE_UP_FROM_SLEEP)
                == net.minecraft.world.clock.ServerClockManager.MoveResult.MOVED;
        if ((weather.isThundering() || weather.isRaining()) && rules.get(GameRules.ADVANCE_WEATHER)) {
            level.resetWeatherCycle();
            changed = true;
        }
        if (!changed) return false;
        for (var p : List.copyOf(level.players())) if (p.isSleeping()) p.stopSleepInBed(false, true);
        level.updateSleepingPlayerList();
        level.updateSkyBrightness();
        return true;
    }
}
