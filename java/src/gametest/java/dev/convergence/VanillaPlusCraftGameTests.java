package dev.convergence;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.Tool;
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

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) { next.run(); return; }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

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

            inv.setItem(20, new ItemStack(Items.FLINT, 10));
            inv.setItem(21, new ItemStack(Items.STICK, 10));
            inv.setItem(22, new ItemStack(Items.FEATHER, 10));
            menu.clicked(VanillaPlusCraft.Recipe.BULK_ARROWS.slot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(count(p, Items.ARROW), 64, "Shift-click caps at eight crafts per click");
            c.assertValueEqual(count(p, Items.FLINT), 2, "Two flint remain after the eight-craft cap");

            inv.clearContent();
            var hotbarBow = new ItemStack(Items.BOW);
            hotbarBow.setDamageValue(200);
            var bagBow = new ItemStack(Items.BOW);
            bagBow.setDamageValue(200);
            inv.setItem(0, bagBow);
            inv.setItem(4, hotbarBow);
            inv.setSelectedSlot(4);
            inv.setItem(10, new ItemStack(Items.STRING, 2));
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.CRAFTED, "Restring prefers the selected hotbar bow");
            c.assertValueEqual(inv.getItem(4).getDamageValue(), 200 - (hotbarBow.getMaxDamage() + 1) / 2, "Selected hotbar bow was restrung");
            c.assertValueEqual(inv.getItem(0).getDamageValue(), 200, "Other bow in inventory was untouched");

            // Exact-fit full inventory: arrow stacks 9 then 8 + potion must empty the 8-stack to fit both outputs.
            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.ARROW, 9));
            inv.setItem(1, new ItemStack(Items.ARROW, 8));
            inv.setItem(2, potion());
            for (int i = 3; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.TIPPED_ARROWS), VanillaPlusCraft.Outcome.CRAFTED,
                "Tipped arrows empty the smallest exact-fit arrow stack so both outputs fit");
            c.assertValueEqual(count(p, Items.ARROW), 9, "Nine arrows remain from the larger stack");
            c.assertValueEqual(count(p, Items.TIPPED_ARROW), 8, "Eight tipped arrows fit");
            c.assertValueEqual(count(p, Items.GLASS_BOTTLE), 1, "The glass bottle fits");

            // Full inventory where two 9-arrow stacks cannot empty a second slot: refuse with NO_ROOM and lose nothing.
            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.ARROW, 9));
            inv.setItem(1, new ItemStack(Items.ARROW, 9));
            inv.setItem(2, potion());
            for (int i = 3; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            var noRoomTipped = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.TIPPED_ARROWS), VanillaPlusCraft.Outcome.NO_ROOM,
                "Tipped arrows refuse when only one slot frees up for two outputs");
            unchanged(c, p, noRoomTipped, "NO_ROOM tipped arrows refusal loses nothing");

            menu.clicked(VanillaPlusCraft.CLOSE, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Close returns to the inventory");

            // Real two-packet sequence: opening the table with a charged crossbow suppresses follow-up item use.
            p.connection.resetPosition();
            for (var j : s.players) j.drain();
            var charged = new ItemStack(Items.CROSSBOW);
            charged.set(DataComponents.CHARGED_PROJECTILES, ChargedProjectiles.ofNonEmpty(List.of(new ItemStack(Items.ARROW))));
            p.setItemInHand(InteractionHand.MAIN_HAND, charged);
            var existingArrows = new HashSet<UUID>();
            for (var arrow : c.getLevel().getEntitiesOfClass(AbstractArrow.class, s.area().inflate(16))) existingArrows.add(arrow.getUUID());
            var hit = new BlockHitResult(Vec3.atCenterOf(table).add(0, .5, 0), Direction.UP, table, false);
            p.connection.handleUseItemOn(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hit, 1));
            c.assertTrue(p.containerMenu instanceof VanillaPlusCraft.Handler, "Crossbow click still opens the Fletching Table");
            p.connection.handleUseItem(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 2, p.getYRot(), p.getXRot()));
            var stillCharged = p.getMainHandItem().get(DataComponents.CHARGED_PROJECTILES);
            c.assertTrue(stillCharged != null && !stillCharged.isEmpty(), "Follow-up use packet does not fire the charged crossbow");
            c.assertTrue(c.getLevel().getEntitiesOfClass(AbstractArrow.class, s.area().inflate(16),
                a -> !existingArrows.contains(a.getUUID())).isEmpty(), "No arrow projectile is spawned");
            p.closeContainer();
            // Sanity check: once the client tick ends, the same charged crossbow really does fire on handleUseItem.
            try {
                p.connection.handleClientTickEnd(net.minecraft.network.protocol.game.ServerboundClientTickEndPacket.INSTANCE);
                p.connection.handleUseItem(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 3, p.getYRot(), p.getXRot()));
                var afterTick = p.getMainHandItem().get(DataComponents.CHARGED_PROJECTILES);
                c.assertTrue(afterTick == null || afterTick.isEmpty(), "After tick end, the crossbow fires normally");
            } finally {
                for (var arrow : c.getLevel().getEntitiesOfClass(AbstractArrow.class, s.area().inflate(16),
                    a -> !existingArrows.contains(a.getUUID()))) arrow.discard();
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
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

            var namedFlint = new ItemStack(Items.FLINT);
            namedFlint.set(DataComponents.CUSTOM_NAME, Component.literal("Lucky Flint"));
            inv.setItem(0, namedFlint);
            var namedSnap = snapshot(p);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.BULK_ARROWS), VanillaPlusCraft.Outcome.MISSING, "Named ingredients are rejected");
            unchanged(c, p, namedSnap, "The named ingredient stays");

            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.ARROW, 8));
            var water = new ItemStack(Items.POTION);
            water.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.WATER));
            inv.setItem(1, water);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.TIPPED_ARROWS), VanillaPlusCraft.Outcome.MISSING, "Water bottles are refused");
            var customEffectPotion = new ItemStack(Items.POTION);
            customEffectPotion.set(DataComponents.POTION_CONTENTS,
                new PotionContents(Optional.empty(), Optional.empty(), List.of(new MobEffectInstance(MobEffects.SPEED, 200)), Optional.empty()));
            inv.setItem(1, customEffectPotion);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.TIPPED_ARROWS), VanillaPlusCraft.Outcome.MISSING, "Custom-effect-only potions are refused");
            var customColorPotion = new ItemStack(Items.POTION);
            customColorPotion.set(DataComponents.POTION_CONTENTS,
                new PotionContents(Optional.of(Potions.SWIFTNESS), Optional.of(0x123456), List.of(), Optional.empty()));
            inv.setItem(1, customColorPotion);
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.TIPPED_ARROWS), VanillaPlusCraft.Outcome.MISSING, "Custom-color potions are refused");
            c.assertValueEqual(count(p, Items.ARROW), 8, "Refused potions leave arrows intact");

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
            p.setGameMode(GameType.ADVENTURE);
            c.assertFalse(VanillaPlusCraft.open(p, table), "Adventure players cannot open the table");
            c.assertValueEqual(VanillaPlusCraft.craft(p, VanillaPlusCraft.Recipe.RESTRING), VanillaPlusCraft.Outcome.REFUSED, "Adventure crafting is refused");
            c.assertValueEqual(VanillaPlusCraft.use(p, c.getLevel(), InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(table).add(0, .5, 0), Direction.UP, table, false)), InteractionResult.PASS,
                "Decorative or blocked clicks silently return PASS");
            p.setGameMode(GameType.SURVIVAL);

            inv.clearContent();
            var damaged = new ItemStack(Items.BOW);
            damaged.setDamageValue(200);
            inv.setItem(5, damaged);
            inv.setItem(6, new ItemStack(Items.STRING, 2));
            use(p, table);
            var menu = menu(c, p);
            var blocked = snapshot(p);
            for (var input : List.of(ContainerInput.SWAP, ContainerInput.CLONE, ContainerInput.THROW, ContainerInput.PICKUP_ALL, ContainerInput.QUICK_CRAFT))
                menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, input, p);
            menu.clicked(-999, 0, ContainerInput.PICKUP, p);
            menu.setCarried(new ItemStack(Items.DIRT));
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            menu.setCarried(ItemStack.EMPTY);
            unchanged(c, p, blocked, "Unsupported click types, outside clicks and carried cursors craft nothing");

            var savedPos = p.position();
            p.setPos(savedPos.x + 12, savedPos.y, savedPos.z);
            menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Moving beyond eight blocks closes the screen");
            unchanged(c, p, blocked, "A distant click crafts nothing");
            p.setPos(savedPos.x, savedPos.y, savedPos.z);

            use(p, table);
            menu = menu(c, p);
            var oldConnection = p.connection;
            var border = c.getLevel().getWorldBorder();
            double oldSize = border.getSize(), oldCx = border.getCenterX(), oldCz = border.getCenterZ();
            try {
                border.setCenter(table.getX() + 100, table.getZ() + 100);
                border.setSize(4);
                menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
            } finally {
                border.setCenter(oldCx, oldCz);
                border.setSize(oldSize);
            }
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Losing editable permission closes the screen");
            unchanged(c, p, blocked, "Permission-loss click crafts nothing");

            use(p, table);
            menu = menu(c, p);
            var staleConn = new NativePlayConnection(c.getLevel().registryAccess());
            try {
                p.connection = new net.minecraft.server.network.ServerGamePacketListenerImpl(
                    s.server, staleConn.connection, p, net.minecraft.server.network.CommonListenerCookie.createInitial(p.getGameProfile(), false));
                menu.clicked(VanillaPlusCraft.Recipe.RESTRING.slot, 0, ContainerInput.PICKUP, p);
                unchanged(c, p, blocked, "A replaced connection cannot click an old screen");
            } finally {
                p.connection = oldConnection;
                staleConn.channel.finishAndReleaseAll();
                p.closeContainer();
            }

            use(p, table);
            menu = menu(c, p);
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
        for (int dx = -2; dx <= 4; dx++) for (int dz = -2; dz <= 2; dz++) for (int y = 2; y <= 9; y++)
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
            c.assertValueEqual(standing(level, logs), 4, "Custom convergence tools break only the targeted log");
            clear(s, 5, 5);

            // Cabin wall touching a natural oak tree orthogonally and diagonally must stay untouched.
            logs = tree(s, 5, 5, 5, natural());
            var cabin = new ArrayList<BlockPos>();
            for (int x = 6; x <= 8; x++) for (int y = 2; y <= 4; y++) cabin.add(s.set(x, y, 5, Blocks.OAK_LOG.defaultBlockState()));
            cabin.add(s.set(6, 3, 6, Blocks.OAK_LOG.defaultBlockState()));
            cabin.add(s.set(7, 3, 6, Blocks.OAK_LOG.defaultBlockState()));
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 0, "The natural tree itself is felled");
            c.assertValueEqual(standing(level, cabin), cabin.size(), "Adjacent orthogonal and diagonal cabin logs stay standing");
            clear(s, 5, 5);

            // Single natural leaf or mismatched leaf species must not trigger Sneak-Timber.
            logs = tree(s, 5, 5, 5, null);
            s.set(6, 6, 5, natural());
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 4, "One natural leaf is not enough");
            clear(s, 5, 5);
            logs = tree(s, 5, 5, 5, Blocks.SPRUCE_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, false).setValue(LeavesBlock.DISTANCE, 1));
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 4, "Mismatched leaf species does not qualify an oak trunk");
            clear(s, 5, 5);

            // Verified 2x2 oak trunk with matching natural canopy fells cleanly.
            var giant = new ArrayList<BlockPos>();
            for (int dx = 0; dx <= 1; dx++) for (int dz = 0; dz <= 1; dz++)
                for (int y = 2; y <= 5; y++) giant.add(s.set(5 + dx, y, 5 + dz, Blocks.OAK_LOG.defaultBlockState()));
            for (int dx = -1; dx <= 2; dx++) for (int dz = -1; dz <= 2; dz++)
                if (dx < 0 || dx > 1 || dz < 0 || dz > 1) s.set(5 + dx, 5, 5 + dz, natural());
            p.gameMode.destroyBlock(giant.getFirst());
            c.assertValueEqual(standing(level, giant), 0, "A verified 2x2 natural tree fells completely");
            clear(s, 5, 5);

            // Ambiguous 2x2: cabin wall flush against a real 2x2 trunk must not be absorbed.
            var realTrunk = new ArrayList<BlockPos>();
            for (int dx = 0; dx <= 1; dx++) for (int dz = 0; dz <= 1; dz++)
                for (int y = 2; y <= 5; y++) realTrunk.add(s.set(5 + dx, y, 5 + dz, Blocks.OAK_LOG.defaultBlockState()));
            for (int dx = -1; dx <= 2; dx++) for (int dz = -1; dz <= 2; dz++)
                if (dx < 0 || dx > 1 || dz < 0 || dz > 1) s.set(5 + dx, 5, 5 + dz, natural());
            var flushWall = new ArrayList<BlockPos>();
            for (int dz = 0; dz <= 1; dz++) for (int y = 2; y <= 3; y++)
                flushWall.add(s.set(4, y, 5 + dz, Blocks.OAK_LOG.defaultBlockState()));
            p.gameMode.destroyBlock(realTrunk.getFirst());
            c.assertValueEqual(standing(level, flushWall), flushWall.size(),
                "Cabin wall flush against a 2x2 trunk stays completely standing");
            c.assertValueEqual(standing(level, realTrunk), realTrunk.size() - 1,
                "Ambiguous 2x2 candidate refuses felling instead of absorbing the wall");
            level.setBlock(realTrunk.getFirst(), Blocks.OAK_LOG.defaultBlockState(), Block.UPDATE_CLIENTS);
            p.gameMode.destroyBlock(flushWall.getFirst());
            c.assertValueEqual(standing(level, flushWall), flushWall.size() - 1,
                "Cutting the flush cabin wall log removes only that wall log");
            c.assertValueEqual(standing(level, realTrunk), realTrunk.size(),
                "Cutting the flush cabin wall log leaves all 16 trunk logs standing");
            level.setBlock(flushWall.getFirst(), Blocks.OAK_LOG.defaultBlockState(), Block.UPDATE_CLIENTS);
            // Consecutive trunk cuts: break far trunk (6,2,5) leaving a hole, then near trunk (5,2,5).
            p.gameMode.destroyBlock(realTrunk.get(8));
            p.gameMode.destroyBlock(realTrunk.getFirst());
            c.assertValueEqual(standing(level, flushWall), flushWall.size(),
                "Consecutive trunk cuts beside a flush wall leave all 4 wall logs standing");
            c.assertValueEqual(standing(level, realTrunk), realTrunk.size() - 2,
                "Consecutive trunk cuts only break the two targeted trunk logs");
            clear(s, 5, 5);

            // Adventure mode refuses Sneak-Timber even with a vanilla axe.
            logs = tree(s, 5, 5, 5, natural());
            p.setGameMode(GameType.ADVENTURE);
            c.assertFalse(VanillaPlusCraft.timberReady(p, level), "Adventure mode disables Sneak-Timber");
            p.setGameMode(GameType.SURVIVAL);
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
            c.assertFalse(VanillaPlusCraft.timberEnabled(new CommonsGameTests().reloadDisk(p)), "/timber off persists to disk");
            p.gameMode.destroyBlock(logs.get(1));
            c.assertValueEqual(standing(level, logs), 3, "With /timber off only one log breaks");
            var stalePlayer = new ServerPlayer(s.server, level, p.getGameProfile(), p.clientInformation());
            c.assertValueEqual(VanillaPlusCraft.setTimber(stalePlayer, true), 0, "Stale player cannot mutate /timber");
            c.assertFalse(VanillaPlusCraft.timberEnabled(p), "Active player's /timber setting stays off");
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
            clear(s, 5, 5);

            // Custom TOOL.damagePerBlock() = 3 must reserve 2 * 3 = 6 durability points so the axe survives.
            logs = tree(s, 5, 5, 5, natural());
            var heavy = new ItemStack(Items.IRON_AXE);
            var baseTool = heavy.get(DataComponents.TOOL);
            heavy.set(DataComponents.TOOL, new Tool(baseTool.rules(), baseTool.defaultMiningSpeed(), 3, baseTool.canDestroyBlocksInCreative()));
            heavy.setDamageValue(heavy.getMaxDamage() - 7);
            p.setItemInHand(InteractionHand.MAIN_HAND, heavy);
            p.gameMode.destroyBlock(logs.getFirst());
            c.assertValueEqual(standing(level, logs), 3, "High damagePerBlock axe fells only one extra log before stopping");
            c.assertTrue(p.getMainHandItem().is(Items.IRON_AXE), "High damagePerBlock axe never breaks");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), p.getMainHandItem().getMaxDamage() - 1,
                "High damagePerBlock axe preserves its last point");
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
            s.onClose(() -> GameModes.cancelPending(away));
            s.await("Hardcore realm entry", 240, () -> {
                boolean entered = GameModes.current(away) == GameModes.Mode.HARDCORE
                    && GameModes.of(away.level()) == GameModes.Mode.HARDCORE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(away.getUUID()),
                    "The Hardcore entry request is still pending");
                return entered;
            }, () -> {
                    c.assertTrue(away.level() != level, "One player is in the Hardcore realm");
                    var players = List.of(a, b, d, spectator, visitor, away);
                    Runnable wake = () -> { for (var p : players) if (p.isSleeping()) p.stopSleeping(); };
                    s.onClose(wake);

                    var tally = VanillaPlusCraft.tally(level, GameModes.Mode.SURVIVAL, players);
                    c.assertValueEqual(tally.total(), 3, "Spectators, other modes and other dimensions are not counted");
                    var hardcore = VanillaPlusCraft.tally((ServerLevel) away.level(), GameModes.Mode.HARDCORE, players);
                    c.assertValueEqual(hardcore.total(), 1, "The Hardcore realm counts its own player");

                    var weather = Weather.of(level);
                    float origRainLevel = level.getRainLevel(1.0f);
                    float origRawThunder;
                    try {
                        var thunderField = net.minecraft.world.level.Level.class.getDeclaredField("thunderLevel");
                        thunderField.setAccessible(true);
                        origRawThunder = thunderField.getFloat(level);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Could not read raw thunderLevel", e);
                    }
                    var clock = level.dimensionType().defaultClock().orElseThrow();
                    long originalClock = level.clockManager().getInstance(clock).totalTicks();
                    long dayStart = originalClock - Math.floorMod(originalClock, 24000L);
                    boolean advance = level.getGameRules().get(GameRules.ADVANCE_WEATHER);
                    boolean advanceTime = level.getGameRules().get(GameRules.ADVANCE_TIME);
                    int sleepPct = level.getGameRules().get(GameRules.PLAYERS_SLEEPING_PERCENTAGE);
                    s.onClose(() -> {
                        weather.restore(level);
                        level.clockManager().setTotalTicks(clock, originalClock);
                        level.setRainLevel(origRainLevel);
                        level.setThunderLevel(origRawThunder);
                        level.updateSkyBrightness();
                        level.getGameRules().set(GameRules.ADVANCE_WEATHER, advance, server);
                        level.getGameRules().set(GameRules.ADVANCE_TIME, advanceTime, server);
                        level.getGameRules().set(GameRules.PLAYERS_SLEEPING_PERCENTAGE, sleepPct, server);
                    });
                    level.clockManager().setTotalTicks(clock, dayStart + 6000);
                    var w = level.getWeatherData();
                    w.setRaining(true); w.setThundering(true); w.setRainTime(6000); w.setThunderTime(6000);
                    level.setRainLevel(1.0f);
                    level.setThunderLevel(1.0f);
                    level.getGameRules().set(GameRules.ADVANCE_WEATHER, true, server);
                    level.getGameRules().set(GameRules.ADVANCE_TIME, true, server);
                    level.getGameRules().set(GameRules.PLAYERS_SLEEPING_PERCENTAGE, 100, server);
                    s.later(3, () -> {
                        var vote = new VanillaPlusCraft.SleepVote();
                        try {
                            c.assertTrue(level.isDarkOutside(), "Noon thunderstorm darkens the sky enough for isDarkOutside()");
                            c.assertFalse(VanillaPlusCraft.isNight(level), "Noon thunderstorm is still daytime by the clock");
                            long beforeNoonStorm = level.clockManager().getInstance(clock).totalTicks();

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
                            c.assertValueEqual(level.clockManager().getInstance(clock).totalTicks(), beforeNoonStorm,
                                "A daytime thunderstorm must NOT advance the clock to the next morning");
                            c.assertFalse(a.isSleeping() || b.isSleeping(), "Sleepers wake up");
                            c.assertValueEqual(vote.message, "2/3 slept • storm cleared", "Daytime storm skip announces storm cleared");

                            // ADVANCE_WEATHER = false during a daytime storm leaves the storm untouched.
                            w.setRaining(true); w.setThundering(true);
                            level.getGameRules().set(GameRules.ADVANCE_WEATHER, false, server);
                            var blockedWeather = new VanillaPlusCraft.SleepVote();
                            s.sleep(a, 1);
                            s.sleep(b, 3);
                            VanillaPlusCraft.tickVote(blockedWeather, level, GameModes.Mode.SURVIVAL, players, 0);
                            c.assertValueEqual(VanillaPlusCraft.tickVote(blockedWeather, level, GameModes.Mode.SURVIVAL, players, 40),
                                VanillaPlusCraft.SleepResult.WAITING, "With ADVANCE_WEATHER=false daytime storm is left alone");
                            c.assertTrue(w.isThundering(), "Storm remains when weather cycle is frozen");
                            a.stopSleeping(); b.stopSleeping();
                            level.getGameRules().set(GameRules.ADVANCE_WEATHER, true, server);

                            // players_sleeping_percentage > 100 disables the vote completely.
                            level.getGameRules().set(GameRules.PLAYERS_SLEEPING_PERCENTAGE, 101, server);
                            var disabledVote = new VanillaPlusCraft.SleepVote();
                            s.sleep(a, 1);
                            s.sleep(b, 3);
                            c.assertValueEqual(VanillaPlusCraft.tickVote(disabledVote, level, GameModes.Mode.SURVIVAL, players, 0),
                                VanillaPlusCraft.SleepResult.IDLE, "players_sleeping_percentage > 100 disables sleep skipping");
                            c.assertTrue(w.isThundering(), "Storm stays when sleep percentage exceeds 100");
                            a.stopSleeping(); b.stopSleeping();
                            level.getGameRules().set(GameRules.PLAYERS_SLEEPING_PERCENTAGE, 100, server);

                            var other = new VanillaPlusCraft.SleepVote();
                            s.sleep(visitor, 9);
                            for (int t = 0; t <= 40; t += 10)
                                c.assertValueEqual(VanillaPlusCraft.tickVote(other, level, GameModes.Mode.SURVIVAL, players, t), VanillaPlusCraft.SleepResult.IDLE, "A sleeper from another mode does not start a vote");
                            c.assertTrue(w.isThundering(), "Another mode's sleeper leaves the storm alone");
                            visitor.stopSleeping();
                            c.assertValueEqual(VanillaPlusCraft.tickVote(other, level, GameModes.Mode.ADVENTURE, players, 50), VanillaPlusCraft.SleepResult.IDLE, "Only Survival and Hardcore vote");
                        } finally {
                            wake.run();
                        }
                        GameModes.switchNow(away, GameModes.Mode.SURVIVAL, null);
                        s.succeed();
                    });
                });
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
                    boolean advanceWeather = level.getGameRules().get(GameRules.ADVANCE_WEATHER);
                    try {
                        level.getGameRules().set(GameRules.ADVANCE_TIME, false, server);
                        level.getGameRules().set(GameRules.ADVANCE_WEATHER, false, server);
                        s.sleep(a, 2);
                        VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 0);
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 40), VanillaPlusCraft.SleepResult.WAITING,
                            "With the daylight cycle frozen nothing is skipped");
                        c.assertTrue(a.isSleeping(), "Nobody is woken when nothing changes");

                        // Rainy night with ADVANCE_TIME=false and ADVANCE_WEATHER=true must announce "weather cleared" (not "night skipped").
                        level.getWeatherData().setRaining(true);
                        level.getWeatherData().setThundering(false);
                        level.getWeatherData().setRainTime(6000);
                        level.getGameRules().set(GameRules.ADVANCE_WEATHER, true, server);
                        VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 41);
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 41 + VanillaPlusCraft.SLEEP_STABLE_TICKS),
                            VanillaPlusCraft.SleepResult.SKIPPED, "Rainy night clears rain when ADVANCE_WEATHER=true");
                        c.assertFalse(level.getWeatherData().isRaining(), "Rain is cleared");
                        c.assertValueEqual(level.clockManager().getInstance(clock).totalTicks(), midnight, "Night clock stays unchanged when ADVANCE_TIME=false");
                        c.assertValueEqual(night.message, "1/2 slept • weather cleared", "Rain-only clear announces weather cleared, not night skipped");

                        // Night thunderstorm with both rules enabled announces "night skipped and weather cleared".
                        level.getWeatherData().setRaining(true);
                        level.getWeatherData().setThundering(true);
                        level.getWeatherData().setRainTime(6000);
                        level.getWeatherData().setThunderTime(6000);
                        level.getGameRules().set(GameRules.ADVANCE_TIME, true, server);
                        s.sleep(a, 2);
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 80), VanillaPlusCraft.SleepResult.WAITING, "Stabilization restarts");
                        c.assertValueEqual(night.message, "1/2 sleeping (50% needed to skip night/storm)", "Half of two players is enough");
                        c.assertValueEqual(VanillaPlusCraft.tickVote(night, level, GameModes.Mode.SURVIVAL, players, 80 + VanillaPlusCraft.SLEEP_STABLE_TICKS),
                            VanillaPlusCraft.SleepResult.SKIPPED, "One of two sleeping skips the night and storm");
                        long morning = level.clockManager().getInstance(clock).totalTicks();
                        c.assertTrue(morning > midnight && Math.floorMod(morning, 24000L) < 12000, "The clock moves forward to morning: " + morning);
                        c.assertFalse(level.getWeatherData().isRaining() || level.getWeatherData().isThundering(), "Storm is cleared alongside skipping night");
                        c.assertFalse(a.isSleeping(), "The sleeper wakes up");
                        c.assertValueEqual(night.message, "1/2 slept • night skipped and weather cleared", "Both actions are announced accurately");
                    } finally {
                        a.stopSleeping();
                        level.getGameRules().set(GameRules.ADVANCE_TIME, advance, server);
                        level.getGameRules().set(GameRules.ADVANCE_WEATHER, advanceWeather, server);
                    }
                    s.succeed();
                });
            });
        });
    }
}
