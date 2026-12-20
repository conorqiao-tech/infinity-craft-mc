package dev.convergence;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Native connected sessions exercise the Fletching Table, Sneak-Timber and the sleep vote. */
public class VanillaPlusCraftGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final Set<UUID> before = new HashSet<>();
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            for (var e : c.getLevel().getEntitiesOfClass(ItemEntity.class, area())) before.add(e.getUUID());
        }

        @Override void start() { body.accept(this); }

        AABB area() { return new AABB(Vec3.atCenterOf(c.absolutePos(new BlockPos(-2, -1, -2))), Vec3.atCenterOf(c.absolutePos(new BlockPos(12, 12, 10)))); }

        ServerPlayer survivor(String name, int x) {
            var p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            return p;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            var pos = c.absolutePos(new BlockPos(x, y, z));
            saved.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        void onClose(Runnable action) { undo.add(action); }

        /** A real bed beside the player, because vanilla sleeping needs one. */
        void sleep(ServerPlayer p, int x) {
            var head = set(x, 2, 5, Blocks.BED.red().defaultBlockState().setValue(BedBlock.FACING, Direction.NORTH).setValue(BedBlock.PART, BedPart.HEAD));
            var foot = set(x, 2, 6, Blocks.BED.red().defaultBlockState().setValue(BedBlock.FACING, Direction.NORTH).setValue(BedBlock.PART, BedPart.FOOT));
            c.assertTrue(head != null && p.startSleeping(foot) && p.isSleeping(), "The player lies down in a real bed");
        }

        List<ItemEntity> drops(Item item) {
            return c.getLevel().getEntitiesOfClass(ItemEntity.class, area(), e -> !before.contains(e.getUUID()) && e.getItem().is(item));
        }

        void clearDrops() {
            for (var e : c.getLevel().getEntitiesOfClass(ItemEntity.class, area(), e -> !before.contains(e.getUUID()))) e.discard();
        }

        @Override void cleanup() {
            RuntimeException problem = null;
            for (int i = undo.size() - 1; i >= 0; i--) {
                try { undo.get(i).run(); } catch (RuntimeException failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
            }
            var entries = new ArrayList<>(saved.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
            clearDrops();
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static int count(ServerPlayer p, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getItem(i).is(item)) total += p.getInventory().getItem(i).getCount();
        return total;
    }

    private static List<ItemStack> snapshot(ServerPlayer p) {
        var copy = new ArrayList<ItemStack>();
        for (int i = 0; i < 36; i++) copy.add(p.getInventory().getItem(i).copy());
        return copy;
    }

    private static void unchanged(GameTestHelper c, ServerPlayer p, List<ItemStack> before, String message) {
        c.assertTrue(ItemStack.listMatches(before, snapshot(p)), message);
    }

    private static void use(ServerPlayer p, BlockPos table) {
        var hit = new BlockHitResult(Vec3.atCenterOf(table).add(0, .5, 0), Direction.UP, table, false);
        p.gameMode.useItemOn(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
    }

    private static VanillaPlusCraft.Handler menu(GameTestHelper c, ServerPlayer p) {
        c.assertTrue(p.containerMenu instanceof VanillaPlusCraft.Handler, "The Fletching Table opens its vanilla chest screen");
        return (VanillaPlusCraft.Handler) p.containerMenu;
    }

    private static ItemStack potion() {
        var stack = new ItemStack(Items.POTION);
        stack.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.SWIFTNESS));
        return stack;
    }

    private static ItemStack tagged(Item item, int count) {
        var stack = new ItemStack(item, count);
        var tag = new CompoundTag();
        tag.putBoolean("server_item", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return stack;
    }

    @GameTest(maxTicks = 1200)
    public void fletchingTableCraftsArrowsAndRestringsAtomically(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("fletch-crafter", 2);
            var table = s.set(2, 2, 4, Blocks.FLETCHING_TABLE.defaultBlockState());
            var inv = p.getInventory();
            use(p, table);
            var menu = menu(c, p);
            c.assertTrue(menu.getSlot(VanillaPlusCraft.Recipe.BULK_ARROWS.slot).getItem().is(Items.ARROW), "Bulk Arrows shows an arrow icon");

            inv.setItem(3, new ItemStack(Items.FLINT));
            inv.setItem(4, new ItemStack(Items.STICK));
            inv.setItem(5, new ItemStack(Items.FEATHER));
            menu.clicked(VanillaPlusCraft.Recipe.BULK_ARROWS.slot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(count(p, Items.ARROW), 8, "Flint, stick and feather make eight arrows");
            c.assertValueEqual(count(p, Items.FLINT) + count(p, Items.STICK) + count(p, Items.FEATHER), 0, "Each ingredient is used once");
            c.assertTrue(menu.getSlot(VanillaPlusCraft.Recipe.BULK_ARROWS.slot).getItem().is(Items.ARROW), "Menu icons are never handed out");

            inv.setItem(6, new ItemStack(Items.GLOWSTONE_DUST, 2));
            menu.clicked(VanillaPlusCraft.Recipe.SPECTRAL_ARROWS.slot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(count(p, Items.SPECTRAL_ARROW), 4, "Four arrows and two glowstone dust make four spectral arrows");
            c.assertValueEqual(count(p, Items.ARROW), 4, "Four arrows remain");
            c.assertValueEqual(count(p, Items.GLOWSTONE_DUST), 0, "Both glowstone dust are used");

            inv.add(new ItemStack(Items.ARROW, 4));
            var swiftness = potion();
            inv.setItem(7, swiftness.copy());
            menu.clicked(VanillaPlusCraft.Recipe.TIPPED_ARROWS.slot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(count(p, Items.TIPPED_ARROW), 8, "Eight arrows and a potion make eight tipped arrows");
            c.assertValueEqual(count(p, Items.ARROW) + count(p, Items.POTION), 0, "The arrows and potion are used");
            c.assertValueEqual(count(p, Items.GLASS_BOTTLE), 1, "The empty glass bottle comes back");
            for (int i = 0; i < 36; i++) if (inv.getItem(i).is(Items.TIPPED_ARROW))
                c.assertValueEqual(inv.getItem(i).get(DataComponents.POTION_CONTENTS), swiftness.get(DataComponents.POTION_CONTENTS), "Tipped arrows carry the potion's exact contents");

            var power = p.level().registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.POWER);
            var bow = new ItemStack(Items.BOW);
            bow.enchant(power, 3);
            bow.set(DataComponents.CUSTOM_NAME, Component.literal("Old Faithful"));
            bow.setDamageValue(300);
            var enchantments = bow.get(DataComponents.ENCHANTMENTS);
            inv.setItem(12, bow);
            inv.setItem(13, new ItemStack(Items.STRING, 2));
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            var restrung = inv.getItem(12);
            c.assertTrue(restrung.is(Items.BOW), "The same bow stays in its slot");
            c.assertValueEqual(restrung.getDamageValue(), 300 - (restrung.getMaxDamage() + 1) / 2, "Restring restores half of the bow's maximum durability");
            c.assertValueEqual(restrung.get(DataComponents.ENCHANTMENTS), enchantments, "Enchantments survive restringing");
            c.assertValueEqual(restrung.getHoverName().getString(), "Old Faithful", "The custom name survives restringing");
            c.assertValueEqual(count(p, Items.STRING), 0, "Two string are used");

            var kept = inv.removeItemNoUpdate(12);
            var crossbow = new ItemStack(Items.CROSSBOW);
            crossbow.setDamageValue(100);
            inv.setItem(14, crossbow);
            inv.setItem(15, new ItemStack(Items.STRING, 1));
            var short_ = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.MISSING, "One string is not enough");
            unchanged(c, p, short_, "A refused restring changes nothing");
            inv.setItem(15, new ItemStack(Items.STRING, 2));
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.CRAFTED, "A damaged crossbow can be restrung");
            c.assertValueEqual(kept.getDamageValue(), 300 - (kept.getMaxDamage() + 1) / 2, "The bow set aside is not touched again");
            c.assertValueEqual(inv.getItem(14).getDamageValue(), 0, "The crossbow's repair is capped at full durability");
            c.assertValueEqual(count(p, Items.STRING), 0, "The crossbow also uses two string");

            inv.setItem(20, new ItemStack(Items.FLINT, 3));
            inv.setItem(21, new ItemStack(Items.STICK, 3));
            inv.setItem(22, new ItemStack(Items.FEATHER, 3));
            menu.clicked(VanillaPlusCraft.Recipe.BULK_ARROWS.slot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(count(p, Items.ARROW), 24, "Shift-click crafts every complete set it can");
            c.assertValueEqual(count(p, Items.FLINT), 0, "Shift-click stops when an ingredient runs out");
            menu.clicked(VanillaPlusCraft.CLOSE, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Close returns to the inventory");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void fletchingTableRefusesUnsafeStacksItemsModesAndStaleScreens(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("fletch-guard", 2);
            var table = s.set(2, 2, 4, Blocks.FLETCHING_TABLE.defaultBlockState());
            var inv = p.getInventory();

            inv.setItem(0, new ItemStack(Items.FLINT, 65));
            inv.setItem(1, new ItemStack(Items.STICK));
            inv.setItem(2, new ItemStack(Items.FEATHER));
            var oversized = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.BULK_ARROWS), VanillaPlusCraft.Outcome.OVERSIZED, "An over-limit stack blocks the recipe");
            unchanged(c, p, oversized, "The oversized refusal changes nothing");

            inv.setItem(0, tagged(Items.FLINT, 1));
            var taggedFlint = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.BULK_ARROWS), VanillaPlusCraft.Outcome.MISSING, "Custom-data flint is never an ingredient");
            unchanged(c, p, taggedFlint, "The custom item stays");

            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.FLINT, 2));
            inv.setItem(1, new ItemStack(Items.STICK, 2));
            inv.setItem(2, new ItemStack(Items.FEATHER, 2));
            for (int i = 3; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            var full = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.BULK_ARROWS), VanillaPlusCraft.Outcome.NO_ROOM, "Output space is checked before any input is used");
            unchanged(c, p, full, "A full inventory loses nothing");

            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.BOW));
            var customBow = tagged(Items.BOW, 1);
            customBow.setDamageValue(50);
            inv.setItem(1, customBow);
            var oversizedBow = new ItemStack(Items.CROSSBOW, 2);
            oversizedBow.setDamageValue(10);
            inv.setItem(3, new ItemStack(Items.STRING, 4));
            var bows = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.NOTHING_TO_RESTRING, "Full-durability and custom bows are not restrung");
            unchanged(c, p, bows, "No string is used without an eligible bow");
            inv.setItem(2, oversizedBow);
            var stacked = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.OVERSIZED, "A stacked crossbow is refused");
            unchanged(c, p, stacked, "The stacked crossbow refusal changes nothing");
            inv.setItem(2, ItemStack.EMPTY);

            var powered = new ItemStack(Convergence.ITEMS.get("convergence:axe"));
            p.setItemInHand(InteractionHand.MAIN_HAND, powered);
            use(p, table);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "A custom server tool in hand does not open the table");
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setItemInHand(InteractionHand.OFF_HAND, tagged(Items.COMPASS, 1));
            use(p, table);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "A custom item in the off hand does not open the table");
            p.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            p.setShiftKeyDown(true);
            use(p, table);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Sneaking keeps vanilla placement behavior");
            p.setShiftKeyDown(false);

            var root = GameModes.state(p);
            var active = root.getStringOr("active", "SURVIVAL");
            root.putString("active", "ADVENTURE");
            try {
                c.assertFalse(VanillaPlusCraft.open(p, table), "A mode that does not match this world cannot open the table");
                c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.REFUSED, "Wrong-mode crafting is refused");
            } finally { root.putString("active", active); }
            GameModes.TRANSITIONS.add(p.getUUID());
            try {
                c.assertFalse(VanillaPlusCraft.open(p, table), "ServerMenu.allowed blocks a player in transition");
                c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.REFUSED, "Transition crafting is refused");
            } finally { GameModes.TRANSITIONS.remove(p.getUUID()); }
            p.setGameMode(GameType.SPECTATOR);
            c.assertFalse(VanillaPlusCraft.open(p, table), "Spectators cannot open the table");
            p.setGameMode(GameType.SURVIVAL);

            inv.clearContent();
            var damaged = new ItemStack(Items.BOW);
            damaged.setDamageValue(200);
            inv.setItem(5, damaged);
            inv.setItem(6, new ItemStack(Items.STRING, 2));
            use(p, table);
            var menu = menu(c, p);
            p.setGameMode(GameType.SPECTATOR);
            var stale = snapshot(p);
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            p.setGameMode(GameType.SURVIVAL);
            unchanged(c, p, stale, "A stale click from a spectator crafts nothing");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "The stale screen closes");

            use(p, table);
            menu = menu(c, p);
            c.getLevel().setBlock(table, Blocks.AIR.defaultBlockState(), QUIET);
            var removed = snapshot(p);
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            unchanged(c, p, removed, "A broken table crafts nothing");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Breaking the table closes the screen");

            var other = s.survivor("fletch-other", 6);
            s.set(2, 2, 4, Blocks.FLETCHING_TABLE.defaultBlockState());
            use(p, table);
            menu = menu(c, p);
            var foreign = snapshot(other);
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, other);
            unchanged(c, other, foreign, "Another player cannot click someone else's table screen");
            c.assertValueEqual(inv.getItem(5).getDamageValue(), 200, "The owner's bow is untouched by a foreign click");
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(inv.getItem(5).getDamageValue(), 200 - (damaged.getMaxDamage() + 1) / 2, "The owner's own valid click restrings the bow");
            c.assertValueEqual(count(p, Items.STRING), 0, "Only the owner's click used string");
            p.closeContainer();
            s.succeed();
        });
    }

    private static List<BlockPos> tree(Scenario s, int x, int z, int height, BlockState leaves) {
        var logs = new ArrayList<BlockPos>();
        for (int y = 2; y < 2 + height; y++) logs.add(s.set(x, y, z, Blocks.OAK_LOG.defaultBlockState()));
        if (leaves != null) {
            int top = 1 + height;
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dz != 0) s.set(x + dx, top, z + dz, leaves);
                if (dx != 0 || dz != 0) s.set(x + dx, top - 1, z + dz, leaves);
            }
            s.set(x, top + 1, z, leaves);
        }
        return logs;
    }

    private static BlockState natural() {
        return Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, false).setValue(LeavesBlock.DISTANCE, 1);
    }

    private static BlockState placed() {
        return Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true).setValue(LeavesBlock.DISTANCE, 1);
    }

    private static int standing(ServerLevel level, List<BlockPos> logs) {
        int total = 0;
        for (var log : logs) if (level.getBlockState(log).is(Blocks.OAK_LOG)) total++;
        return total;
    }

    private static void clear(Scenario s, int x, int z) {
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int y = 2; y <= 8; y++)
            s.set(x + dx, y, z + dz, Blocks.AIR.defaultBlockState());
        s.clearDrops();
    }

    @GameTest(maxTicks = 1200)
    public void sneakTimberFellsOnlyNaturalTreesWithVanillaAxes(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("timber-crafter", 2);
            var level = c.getLevel();
            boolean drops = level.getGameRules().get(GameRules.BLOCK_DROPS);
            s.onClose(() -> level.getGameRules().set(GameRules.BLOCK_DROPS, drops, level.getServer()));
            level.getGameRules().set(GameRules.BLOCK_DROPS, true, level.getServer());
            c.assertTrue(VanillaPlusCraft.timberEnabled(p), "Sneak-Timber starts ON");
            var stat = Stats.BLOCK_MINED.get(Blocks.OAK_LOG);
            int minedBefore = p.getStats().getValue(stat);

            var logs = tree(s, 5, 5, 5, natural());
            var axe = new ItemStack(Items.IRON_AXE);
            p.setItemInHand(InteractionHand.MAIN_HAND, axe);
            p.setShiftKeyDown(true);
            c.assertTrue(p.gameMode.destroyBlock(logs.getFirst()), "The first log breaks normally");
            c.assertValueEqual(standing(level, logs), 0, "A natural tree is felled in one break");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), 5, "Every log wears the axe like a normal break");
            c.assertValueEqual(s.drops(Items.OAK_LOG).stream().mapToInt(e -> e.getItem().getCount()).sum(), 5, "Every log drops itself");
            c.assertValueEqual(p.getStats().getValue(stat) - minedBefore, 5, "Mined-block statistics count every log");
            clear(s, 5, 5);

            logs = new ArrayList<>(List.of(s.set(5, 2, 5, Blocks.OAK_LOG.defaultBlockState()), s.set(5, 3, 5, Blocks.OAK_LOG.defaultBlockState()),
                s.set(6, 2, 5, Blocks.OAK_LOG.defaultBlockState()), s.set(6, 3, 5, Blocks.OAK_LOG.defaultBlockState())));
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 3, "A log wall without leaves loses only the broken log");
            s.set(5, 4, 5, placed());
            s.set(6, 4, 5, placed());
            p.gameMode.destroyBlock(logs.get(1));
            c.assertValueEqual(standing(level, logs), 2, "Player-placed persistent leaves do not mark a natural tree");
            clear(s, 5, 5);

            logs = tree(s, 5, 5, 5, natural());
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Convergence.ITEMS.get("convergence:axe")));
            c.assertFalse(VanillaPlusCraft.vanillaAxe(p.getMainHandItem()), "The powered axe is not a vanilla axe");
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertTrue(standing(level, logs) >= 4, "Custom convergence tools never trigger Sneak-Timber");
            clear(s, 5, 5);

            logs = tree(s, 5, 5, 5, natural());
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            p.setShiftKeyDown(false);
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 4, "Without sneaking only one log breaks");
            p.setShiftKeyDown(true);
            var dispatcher = level.getServer().getCommands();
            dispatcher.performPrefixedCommand(p.createCommandSourceStack(), "timber off");
            c.assertFalse(VanillaPlusCraft.timberEnabled(p), "/timber off disables it");
            c.assertTrue(GameModes.state(p).getBooleanOr(VanillaPlusCraft.TIMBER_OFF, false), "The choice is saved on the character");
            p.gameMode.destroyBlock(logs.get(1));
            c.assertValueEqual(standing(level, logs), 3, "With /timber off only one log breaks");
            dispatcher.performPrefixedCommand(p.createCommandSourceStack(), "timber");
            c.assertTrue(VanillaPlusCraft.timberEnabled(p), "/timber toggles it back on");
            level.getGameRules().set(GameRules.BLOCK_DROPS, false, level.getServer());
            try {
                p.gameMode.destroyBlock(logs.get(2));
            } finally { level.getGameRules().set(GameRules.BLOCK_DROPS, true, level.getServer()); }
            c.assertValueEqual(standing(level, logs), 2, "With block drops off the tree is not felled");
            clear(s, 5, 5);

            logs = tree(s, 5, 5, 5, natural());
            var worn = new ItemStack(Items.IRON_AXE);
            worn.setDamageValue(worn.getMaxDamage() - 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, worn);
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 3, "A nearly broken axe fells only while it has spare durability");
            c.assertTrue(p.getMainHandItem().is(Items.IRON_AXE), "Sneak-Timber never breaks the axe");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), p.getMainHandItem().getMaxDamage() - 1, "The axe keeps its last point");
            p.setShiftKeyDown(false);
            s.succeed();
        });
    }

    private record Weather(int clear, int rain, int thunder, boolean raining, boolean thundering) {
        static Weather of(ServerLevel level) {
            var w = level.getWeatherData();
            return new Weather(w.getClearWeatherTime(), w.getRainTime(), w.getThunderTime(), w.isRaining(), w.isThundering());
        }
        void restore(ServerLevel level) {
            var w = level.getWeatherData();
            w.setClearWeatherTime(clear); w.setRainTime(rain); w.setThunderTime(thunder); w.setRaining(raining); w.setThundering(thundering);
        }
    }

    @GameTest(maxTicks = 1200)
    public void sleepVoteCountsOnlyThisModeAndClearsStormsAtHalf(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var server = level.getServer();
            var a = s.survivor("sleep-a", 1);
            var b = s.survivor("sleep-b", 3);
            var d = s.survivor("sleep-c", 5);
            var spectator = s.survivor("sleep-spec", 7);
            var visitor = s.survivor("sleep-op", 9);
            var away = s.survivor("sleep-away", 11);
            spectator.setGameMode(GameType.SPECTATOR);
            var root = GameModes.state(visitor);
            var active = root.getStringOr("active", "SURVIVAL");
            root.putString("active", "CREATIVE");
            s.onClose(() -> root.putString("active", active));
            GameModes.switchNow(away, GameModes.Mode.HARDCORE, null);
            c.assertTrue(away.level() != level, "One player is in the Hardcore realm");
            var players = List.of(a, b, d, spectator, visitor, away);
            Runnable wake = () -> { for (var p : players) if (p.isSleeping()) p.stopSleeping(); };
            s.onClose(wake);

            var tally = VanillaPlusCraft.tally(level, GameModes.Mode.SURVIVAL, players);
            c.assertValueEqual(tally.total(), 3, "Spectators, other modes and other dimensions are not counted");
            var hardcore = VanillaPlusCraft.tally((ServerLevel) away.level(), GameModes.Mode.HARDCORE, players);
            c.assertValueEqual(hardcore.total(), 1, "The Hardcore realm counts its own player");

            var weather = Weather.of(level);
            boolean advance = level.getGameRules().get(GameRules.ADVANCE_WEATHER);
            var vote = new VanillaPlusCraft.SleepVote();
            try {
                level.getGameRules().set(GameRules.ADVANCE_WEATHER, true, server);
                var w = level.getWeatherData();
                w.setRaining(true); w.setThundering(true); w.setRainTime(6000); w.setThunderTime(6000);

                s.sleep(a, 1);
                c.assertValueEqual(VanillaPlusCraft.tickVote(vote, level, GameModes.Mode.SURVIVAL, players, 0), VanillaPlusCraft.SleepResult.WAITING, "One of three is not enough");
                c.assertValueEqual(vote.message, "1/3 sleeping (50% needed to skip night/storm)", "Progress names the mode-scoped count");
                s.sleep(b, 3);
                VanillaPlusCraft.tickVote(vote, level, GameModes.Mode.SURVIVAL, players, 5);
                c.assertValueEqual(vote.message, "1/3 sleeping (50% needed to skip night/storm)", "Rapid changes are not spammed");
                b.stopSleeping();
                c.assertValueEqual(VanillaPlusCraft.tickVote(vote, level, GameModes.Mode.SURVIVAL, players, 8), VanillaPlusCraft.SleepResult.WAITING, "Jumping out again cancels the vote");
                s.sleep(b, 3);
                c.assertValueEqual(VanillaPlusCraft.tickVote(vote, level, GameModes.Mode.SURVIVAL, players, 10), VanillaPlusCraft.SleepResult.WAITING, "The threshold must hold briefly");
                c.assertValueEqual(vote.message, "2/3 sleeping (50% needed to skip night/storm)", "The update arrives after the short gap");
                c.assertTrue(w.isThundering(), "The storm is still there while stabilizing");
                c.assertValueEqual(VanillaPlusCraft.tickVote(vote, level, GameModes.Mode.SURVIVAL, players, 10 + VanillaPlusCraft.SLEEP_STABLE_TICKS),
                    VanillaPlusCraft.SleepResult.SKIPPED, "Two of three sleeping clears the storm");
                c.assertFalse(w.isThundering() || w.isRaining(), "Thunder and rain are cleared");
                c.assertFalse(a.isSleeping() || b.isSleeping(), "Sleepers wake up");
                c.assertTrue(vote.message.contains("2/3 slept"), "The result is announced: " + vote.message);

                w.setRaining(true); w.setThundering(true);
                var other = new VanillaPlusCraft.SleepVote();
                s.sleep(visitor, 9);
                for (int t = 0; t <= 40; t += 10)
                    c.assertValueEqual(VanillaPlusCraft.tickVote(other, level, GameModes.Mode.SURVIVAL, players, t), VanillaPlusCraft.SleepResult.IDLE, "A sleeper from another mode does not start a vote");
                c.assertTrue(w.isThundering(), "Another mode's sleeper leaves the storm alone");
                visitor.stopSleeping();
                c.assertValueEqual(VanillaPlusCraft.tickVote(other, level, GameModes.Mode.ADVENTURE, players, 50), VanillaPlusCraft.SleepResult.IDLE, "Only Survival and Hardcore vote");
            } finally {
                wake.run();
                weather.restore(level);
                level.getGameRules().set(GameRules.ADVANCE_WEATHER, advance, server);
            }
            GameModes.switchNow(away, GameModes.Mode.SURVIVAL, null);
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void sleepVoteSkipsNightOnlyWhenItIsNight(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var server = level.getServer();
            var a = s.survivor("night-a", 2);
            var b = s.survivor("night-b", 5);
            var players = List.of(a, b);
            var clock = level.dimensionType().defaultClock().orElseThrow();
            long original = level.clockManager().getInstance(clock).totalTicks();
            var weather = Weather.of(level);
            s.onClose(() -> { for (var p : players) if (p.isSleeping()) p.stopSleeping(); });
            s.onClose(() -> { level.clockManager().setTotalTicks(clock, original); weather.restore(level); });
            long day = original - Math.floorMod(original, 24000L);
            level.clockManager().setTotalTicks(clock, day + 6000);
            weather.restore(level);
            level.getWeatherData().setRaining(false);
            level.getWeatherData().setThundering(false);
            s.later(3, () -> {
                c.assertFalse(level.isDarkOutside(), "Noon is bright");
                long noon = level.clockManager().getInstance(clock).totalTicks();
                var vote = new VanillaPlusCraft.SleepVote();
                boolean time = level.getGameRules().get(GameRules.ADVANCE_TIME);
                try {
                    level.getGameRules().set(GameRules.ADVANCE_TIME, true, server);
                    s.sleep(a, 2);
                    s.sleep(b, 5);
                    for (int t = 0; t <= 60; t += 10)
                        c.assertValueEqual(VanillaPlusCraft.tickVote(vote, level, GameModes.Mode.SURVIVAL, players, t), VanillaPlusCraft.SleepResult.WAITING, "Day and clear skies are left alone");
                    c.assertValueEqual(level.clockManager().getInstance(clock).totalTicks(), noon, "The clock is unchanged during the day");
                } finally {
                    a.stopSleeping(); b.stopSleeping();
                    level.getGameRules().set(GameRules.ADVANCE_TIME, time, server);
                }
                level.clockManager().setTotalTicks(clock, day + 18000);
                s.later(3, () -> {
                    c.assertTrue(level.isDarkOutside(), "Midnight is dark");
                    long midnight = level.clockManager().getInstance(clock).totalTicks();
                    var night = new VanillaPlusCraft.SleepVote();
                    boolean advance = level.getGameRules().get(GameRules.ADVANCE_TIME);
                    try {
                        level.getGameRules().set(GameRules.ADVANCE_TIME, false, server);
                        s.sleep(a, 2);
                        VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 0);
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 40), VanillaPlusCraft.SleepResult.WAITING,
                            "With the daylight cycle frozen nothing is skipped");
                        c.assertTrue(a.isSleeping(), "Nobody is woken when nothing changes");
                        level.getGameRules().set(GameRules.ADVANCE_TIME, true, server);
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 41), VanillaPlusCraft.SleepResult.WAITING, "Stabilization restarts");
                        c.assertValueEqual(night.message, "1/2 sleeping (50% needed to skip night/storm)", "Half of two players is enough");
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 41 + VanillaPlusCraft.SLEEP_STABLE_TICKS),
                            VanillaPlusCraft.SleepResult.SKIPPED, "One of two sleeping skips the night");
                        long morning = level.clockManager().getInstance(clock).totalTicks();
                        c.assertTrue(morning > midnight && Math.floorMod(morning, 24000L) < 12000, "The clock moves forward to morning: " + morning);
                        c.assertFalse(a.isSleeping(), "The sleeper wakes up");
                        c.assertTrue(night.message.contains("night skipped"), "The skip is announced: " + night.message);
                    } finally {
                        a.stopSleeping();
                        level.getGameRules().set(GameRules.ADVANCE_TIME, advance, server);
                    }
                    s.succeed();
                });
            });
        });
    }
}
