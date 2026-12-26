package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueInput;

/** Connected native-session GameTests for ShulkerPeek mechanics, anti-dupe guards, and persistence. */
public class ShulkerPeekGameTests {
    private static final long TICKET_SEQUENCE_BASE = 3000L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override
        void start() {
            body.accept(this);
        }

        Joined survivorJoined(String name, int x) {
            var joined = join(name, x);
            var p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            joined.drain();
            return joined;
        }

        ServerPlayer survivor(String name, int x) {
            return survivorJoined(name, x).player;
        }

        void onClose(Runnable action) {
            undo.add(action);
        }

        @Override
        void cleanup() {
            RuntimeException problem = null;
            for (int i = undo.size() - 1; i >= 0; i--) {
                try {
                    undo.get(i).run();
                } catch (RuntimeException failure) {
                    if (problem == null) problem = failure;
                    else problem.addSuppressed(failure);
                }
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static ServerPlayer reloadDisk(ServerPlayer player) {
        try {
            var saved = NbtIo.readCompressed(
                GameModes.savedPlayerFile(player.level().getServer(), player.getUUID()),
                NbtAccounter.create(64L * 1024 * 1024));
            var fresh = new ServerPlayer(player.level().getServer(), player.level(),
                player.getGameProfile(), player.clientInformation());
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, player.registryAccess(), saved));
            player.getAdvancements().setPlayer(player);
            return fresh;
        } catch (Exception e) {
            throw new RuntimeException("Failed to reload saved player from disk", e);
        }
    }

    private static ItemStack shulkerWith(Item boxItem, ItemStack... contents) {
        ItemStack box = new ItemStack(boxItem, 1);
        if (contents.length > 0) {
            box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(contents)));
        }
        return box;
    }

    private static int countInInventory(ServerPlayer player, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().getItem(i);
            if (s.is(item)) total += s.getCount();
        }
        return total;
    }

    private static int countInBox(ItemStack box, Item item) {
        ItemContainerContents contents = box.get(DataComponents.CONTAINER);
        if (contents == null) return 0;
        int total = 0;
        NonNullList<ItemStack> list = NonNullList.withSize(ShulkerPeek.BOX_SIZE, ItemStack.EMPTY);
        contents.copyInto(list);
        for (ItemStack s : list) {
            if (s.is(item)) total += s.getCount();
        }
        return total;
    }

    private static int menuSlotForPlayerInv(AbstractContainerMenu menu, Inventory playerInv, int invSlot) {
        for (int i = 0; i < menu.slots.size(); i++) {
            var slot = menu.slots.get(i);
            if (slot.container == playerInv && slot.getContainerSlot() == invSlot) return i;
        }
        return -1;
    }

    private static void collectSounds(Packet<?> packet, List<SoundEvent> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectSounds(sub, out));
        } else if (packet instanceof ClientboundSoundPacket sound) {
            out.add(sound.getSound().value());
        }
    }

    private static int countSound(List<Packet<?>> packets, SoundEvent expected) {
        List<SoundEvent> sounds = new ArrayList<>();
        for (Packet<?> p : packets) collectSounds(p, sounds);
        int count = 0;
        for (SoundEvent s : sounds) {
            if (s.location().equals(expected.location())) count++;
        }
        return count;
    }

    @GameTest(maxTicks = 1200)
    public void openViaSneakUseAndCommandUpdatesContainerAndPersistsToDisk(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("shulker-io", 2);
            var inv = p.getInventory();
            inv.setSelectedSlot(2);

            ItemStack box = shulkerWith(Items.DYED_SHULKER_BOX.cyan(), new ItemStack(Items.GOLD_INGOT, 4));
            box.set(DataComponents.CUSTOM_NAME, Component.literal("§cTools\nKit"));
            inv.setItem(2, box);
            inv.setItem(9, new ItemStack(Items.DIAMOND, 16));
            inv.setItem(10, new ItemStack(Items.EMERALD, 8));
            inv.setItem(11, new ItemStack(Items.IRON_INGOT, 5));

            // Open via Sneak + Use in air.
            p.setShiftKeyDown(true);
            InteractionResult useResult = p.gameMode.useItem(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND);
            c.assertValueEqual(useResult, InteractionResult.SUCCESS, "Sneak+Use opens held Shulker Box with SUCCESS");
            c.assertTrue(p.containerMenu instanceof ShulkerPeek.PeekMenu, "PeekMenu is open after Sneak+Use");
            var menu = (ShulkerPeek.PeekMenu) p.containerMenu;
            c.assertValueEqual(menu.getSlot(0).getItem().getCount(), 4, "Existing 4 gold ingots load into slot 0");
            c.assertTrue(menu.getSlot(0).getItem().is(Items.GOLD_INGOT), "Existing gold ingots preserve item type");

            // Deposit 16 diamonds via QUICK_MOVE.
            int diamondMenuSlot = menuSlotForPlayerInv(menu, inv, 9);
            c.assertTrue(diamondMenuSlot >= ShulkerPeek.BOX_SIZE, "Player diamond slot found in menu");
            menu.clicked(diamondMenuSlot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(countInInventory(p, Items.DIAMOND), 0, "Diamonds left player inventory");
            c.assertValueEqual(countInBox(inv.getItem(2), Items.DIAMOND), 16, "Live sync wrote 16 diamonds to held box");

            // Deposit 8 emeralds via PICKUP -> box slot 5.
            int emeraldMenuSlot = menuSlotForPlayerInv(menu, inv, 10);
            menu.clicked(emeraldMenuSlot, 0, ContainerInput.PICKUP, p);
            menu.clicked(5, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(countInInventory(p, Items.EMERALD), 0, "Emeralds left player inventory");
            c.assertValueEqual(countInBox(inv.getItem(2), Items.EMERALD), 8, "Emeralds stored in held box");

            // Withdraw 4 gold ingots via QUICK_MOVE.
            menu.clicked(0, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(countInInventory(p, Items.GOLD_INGOT), 4, "Gold ingots returned to player inventory");
            c.assertValueEqual(countInBox(inv.getItem(2), Items.GOLD_INGOT), 0, "Gold ingots removed from box");

            // Pick up iron onto cursor and close: cursor items must return safely without loss.
            int ironMenuSlot = menuSlotForPlayerInv(menu, inv, 11);
            menu.clicked(ironMenuSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getCarried().getCount(), 5, "Iron ingots are on cursor before close");
            p.closeContainer();
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Container closed back to inventory menu");
            c.assertValueEqual(countInInventory(p, Items.IRON_INGOT), 5, "Carried iron returned safely on close");
            c.assertTrue(inv.getItem(2).get(DataComponents.CUSTOM_DATA) == null, "No CUSTOM_DATA was added to the shulker box");
            c.assertValueEqual(inv.getItem(2).getHoverName().getString(), "§cTools\nKit", "Original shulker box custom name is untouched");

            // Re-open via /shulker command (Bedrock/iPad path) while NOT sneaking.
            p.setShiftKeyDown(false);
            var commands = p.level().getServer().getCommands();
            commands.performPrefixedCommand(p.createCommandSourceStack(), "shulker");
            c.assertTrue(p.containerMenu instanceof ShulkerPeek.PeekMenu, "/shulker opens the held shulker box");
            menu = (ShulkerPeek.PeekMenu) p.containerMenu;
            int ironSlotAfter = -1;
            for (int i = 0; i < 36; i++) if (inv.getItem(i).is(Items.IRON_INGOT)) ironSlotAfter = i;
            c.assertTrue(ironSlotAfter >= 0, "Iron ingots found in player inventory");
            menu.clicked(menuSlotForPlayerInv(menu, inv, ironSlotAfter), 0, ContainerInput.QUICK_MOVE, p);
            p.closeContainer();

            // Verify DataComponents.CONTAINER persists across simulated disk reload.
            ServerPlayer reloaded = reloadDisk(p);
            ItemStack reloadedBox = reloaded.getInventory().getItem(2);
            c.assertTrue(reloadedBox.is(Items.DYED_SHULKER_BOX.cyan()), "Reloaded player still holds Cyan Shulker Box in slot 2");
            c.assertValueEqual(countInBox(reloadedBox, Items.DIAMOND), 16, "Reloaded box retains 16 diamonds");
            c.assertValueEqual(countInBox(reloadedBox, Items.EMERALD), 8, "Reloaded box retains 8 emeralds");
            c.assertValueEqual(countInBox(reloadedBox, Items.IRON_INGOT), 5, "Reloaded box retains 5 iron ingots");
            c.assertValueEqual(countInBox(reloadedBox, Items.GOLD_INGOT), 0, "Reloaded box still excludes withdrawn gold");
            c.assertValueEqual(countInInventory(reloaded, Items.GOLD_INGOT), 4, "Reloaded player retains 4 withdrawn gold ingots");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void antiDupeBatteryBlocksLockedSlotAndForbiddenBoxInserts(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("shulker-dupe", 2);
            var inv = p.getInventory();
            inv.setSelectedSlot(3);

            ItemStack mainBox = shulkerWith(Items.SHULKER_BOX, new ItemStack(Items.DIAMOND, 4));
            ItemStack secondBox = new ItemStack(Items.DYED_SHULKER_BOX.red(), 1);
            ItemStack offhandBox = new ItemStack(Items.DYED_SHULKER_BOX.blue(), 1);
            ItemStack navigator = ServerMenu.navigator(p);
            ItemStack oversized = new ItemStack(Items.EMERALD, 65);

            inv.setItem(3, mainBox);
            inv.setItem(4, secondBox);
            inv.setItem(5, navigator);
            inv.setItem(9, oversized);
            inv.setItem(10, new ItemStack(Items.COBBLESTONE, 12));
            p.setItemInHand(InteractionHand.OFF_HAND, offhandBox);

            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OPENED, "Held box opens cleanly");
            var menu = (ShulkerPeek.PeekMenu) p.containerMenu;
            int lockedIdx = menu.lockedMenuSlotIndex;
            c.assertTrue(lockedIdx >= ShulkerPeek.BOX_SIZE, "Locked hotbar slot index is tracked");

            // 1. Direct interactions on locked hotbar slot must all be blocked.
            var dropsBefore = p.level().getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(8)).size();
            menu.clicked(lockedIdx, 0, ContainerInput.PICKUP, p);
            menu.clicked(lockedIdx, 1, ContainerInput.PICKUP, p);
            menu.clicked(lockedIdx, 0, ContainerInput.QUICK_MOVE, p);
            menu.clicked(lockedIdx, 0, ContainerInput.THROW, p);
            menu.clicked(lockedIdx, 1, ContainerInput.THROW, p);
            menu.clicked(lockedIdx, 0, ContainerInput.CLONE, p);
            menu.clicked(lockedIdx, 0, ContainerInput.PICKUP_ALL, p);
            menu.clicked(lockedIdx, 40, ContainerInput.SWAP, p);
            menu.clicked(lockedIdx, 4, ContainerInput.SWAP, p);
            menu.clicked(lockedIdx, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_CONTINUE, AbstractContainerMenu.QUICKCRAFT_TYPE_CHARITABLE), ContainerInput.QUICK_CRAFT, p);
            c.assertTrue(menu.getCarried().isEmpty(), "Cursor remains empty after locked-slot attacks");
            c.assertTrue(inv.getItem(3) == mainBox, "Locked shulker box instance stayed untouched in slot 3");
            c.assertValueEqual(p.level().getEntitiesOfClass(ItemEntity.class, p.getBoundingBox().inflate(8)).size(), dropsBefore, "THROW on locked slot dropped nothing");

            // 2. Hotbar SWAP targeting locked hotbar slot from a box slot AND another player slot must be blocked.
            int cobbleSlot = menuSlotForPlayerInv(menu, inv, 10);
            menu.clicked(0, 3, ContainerInput.SWAP, p);
            menu.clicked(1, 3, ContainerInput.SWAP, p);
            menu.clicked(cobbleSlot, 3, ContainerInput.SWAP, p);
            c.assertTrue(inv.getItem(3) == mainBox, "Hotbar SWAP targeting locked slot 3 was blocked");
            c.assertValueEqual(menu.getSlot(0).getItem().getCount(), 4, "Box slot 0 diamonds were not swapped out");
            c.assertValueEqual(inv.getItem(10).getCount(), 12, "Player cobble was not swapped with locked box");

            // 3. Nesting another Shulker Box must be blocked via mayPlace, PICKUP, QUICK_MOVE, SWAP (hotbar & offhand), QUICK_CRAFT.
            c.assertFalse(menu.getSlot(1).mayPlace(secondBox), "mayPlace rejects nested Shulker Box");
            int secondBoxMenuSlot = menuSlotForPlayerInv(menu, inv, 4);
            menu.clicked(secondBoxMenuSlot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertTrue(inv.getItem(4).is(Items.DYED_SHULKER_BOX.red()), "QUICK_MOVE blocked nested Shulker Box");
            c.assertTrue(menu.getSlot(1).getItem().isEmpty(), "Box slot 1 stayed empty");

            menu.clicked(1, 4, ContainerInput.SWAP, p);
            c.assertTrue(inv.getItem(4).is(Items.DYED_SHULKER_BOX.red()), "Hotbar SWAP blocked nested Shulker Box");
            menu.clicked(1, Inventory.SLOT_OFFHAND, ContainerInput.SWAP, p);
            c.assertTrue(p.getOffhandItem().is(Items.DYED_SHULKER_BOX.blue()), "Offhand SWAP blocked nested Shulker Box");

            menu.clicked(secondBoxMenuSlot, 0, ContainerInput.PICKUP, p);
            c.assertTrue(menu.getCarried().is(Items.DYED_SHULKER_BOX.red()), "Picked up second box onto cursor");
            menu.clicked(1, 0, ContainerInput.PICKUP, p);
            c.assertTrue(menu.getSlot(1).getItem().isEmpty(), "PICKUP blocked placing nested Shulker Box into box");
            // QUICK_CRAFT drag with nested Shulker Box over box slot 1 must also be blocked.
            menu.clicked(-999, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_START, AbstractContainerMenu.QUICKCRAFT_TYPE_CHARITABLE), ContainerInput.QUICK_CRAFT, p);
            menu.clicked(1, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_CONTINUE, AbstractContainerMenu.QUICKCRAFT_TYPE_CHARITABLE), ContainerInput.QUICK_CRAFT, p);
            menu.clicked(-999, AbstractContainerMenu.getQuickcraftMask(AbstractContainerMenu.QUICKCRAFT_HEADER_END, AbstractContainerMenu.QUICKCRAFT_TYPE_CHARITABLE), ContainerInput.QUICK_CRAFT, p);
            c.assertTrue(menu.getSlot(1).getItem().isEmpty(), "QUICK_CRAFT blocked dragging nested Shulker Box into box");
            menu.clicked(secondBoxMenuSlot, 0, ContainerInput.PICKUP, p);
            c.assertTrue(menu.getCarried().isEmpty(), "Returned second box to hotbar slot 4");

            // 4. ServerMenu navigator must be blocked via mayPlace, QUICK_MOVE, SWAP, and PICKUP.
            c.assertFalse(menu.getSlot(2).mayPlace(navigator), "mayPlace rejects ServerMenu navigator");
            int navMenuSlot = menuSlotForPlayerInv(menu, inv, 5);
            menu.clicked(navMenuSlot, 0, ContainerInput.QUICK_MOVE, p);
            menu.clicked(2, 5, ContainerInput.SWAP, p);
            menu.clicked(navMenuSlot, 0, ContainerInput.PICKUP, p);
            menu.clicked(2, 0, ContainerInput.PICKUP, p);
            menu.clicked(navMenuSlot, 0, ContainerInput.PICKUP, p);
            c.assertTrue(ServerMenu.isNavigator(inv.getItem(5)), "Navigator stayed in hotbar slot 5");
            c.assertTrue(menu.getSlot(2).getItem().isEmpty(), "Navigator was never placed in shulker box");

            // 5. Oversized stack (65 emeralds) must be blocked via mayPlace, QUICK_MOVE, and PICKUP.
            c.assertFalse(menu.getSlot(3).mayPlace(oversized), "mayPlace rejects oversized stack");
            int oversizedMenuSlot = menuSlotForPlayerInv(menu, inv, 9);
            menu.clicked(oversizedMenuSlot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(inv.getItem(9).getCount(), 65, "QUICK_MOVE blocked oversized stack");
            menu.clicked(oversizedMenuSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getCarried().getCount(), 65, "Picked up oversized stack onto cursor");
            menu.clicked(3, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getCarried().getCount(), 65, "PICKUP blocked placing oversized stack into box");
            c.assertTrue(menu.getSlot(3).getItem().isEmpty(), "Box slot 3 stayed empty");
            inv.setItem(9, menu.getCarried().copy());
            menu.setCarried(ItemStack.EMPTY);
            c.assertValueEqual(inv.getItem(9).getCount(), 65, "Oversized stack restored cleanly to player inventory");

            p.closeContainer();
            c.assertValueEqual(countInBox(inv.getItem(3), Items.DIAMOND), 4, "Original 4 diamonds remain conserved");
            c.assertValueEqual(countInInventory(p, Items.DIAMOND), 0, "Zero diamonds duped into inventory");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void externalTamperingInvalidatesAndClosesWithoutOverwritingOrDuping(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("shulker-tamper", 2);
            var inv = p.getInventory();
            inv.setSelectedSlot(1);

            // Case A: Deposit items while open, then externally replace locked slot with Diamond Sword.
            ItemStack boxA = shulkerWith(Items.DYED_SHULKER_BOX.lime(), new ItemStack(Items.DIAMOND, 10));
            inv.setItem(1, boxA);
            inv.setItem(9, new ItemStack(Items.EMERALD, 5));
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OPENED, "Box A opens");
            var menuA = (ShulkerPeek.PeekMenu) p.containerMenu;
            menuA.clicked(menuSlotForPlayerInv(menuA, inv, 9), 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(countInBox(boxA, Items.EMERALD), 5, "Live sync recorded deposited emeralds on box A");

            ItemStack replacementSword = new ItemStack(Items.DIAMOND_SWORD);
            inv.setItem(1, replacementSword);
            c.assertFalse(menuA.stillValid(p), "External replacement immediately invalidates menu");
            menuA.clicked(0, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Invalidated menu closed cleanly on next click");
            c.assertTrue(inv.getItem(1).is(Items.DIAMOND_SWORD), "Replacement Diamond Sword was not overwritten");
            c.assertValueEqual(countInInventory(p, Items.DIAMOND), 0, "No diamonds duped to player inventory");
            c.assertValueEqual(countInInventory(p, Items.EMERALD), 0, "No emeralds duped to player inventory");
            c.assertValueEqual(countInBox(boxA, Items.DIAMOND), 10, "Removed box A retained its 10 diamonds");
            c.assertValueEqual(countInBox(boxA, Items.EMERALD), 5, "Removed box A retained its 5 emeralds");

            // Case B: Externally clear locked slot while player carries 3 gold ingots on cursor, then tick.
            inv.clearContent();
            ItemStack boxB = shulkerWith(Items.SHULKER_BOX, new ItemStack(Items.GOLD_INGOT, 3));
            inv.setItem(1, boxB);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OPENED, "Box B opens");
            var menuB = (ShulkerPeek.PeekMenu) p.containerMenu;
            menuB.clicked(0, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menuB.getCarried().getCount(), 3, "3 gold ingots picked up onto cursor");
            c.assertValueEqual(countInBox(boxB, Items.GOLD_INGOT), 0, "Live sync cleared gold from box B");
            inv.setItem(1, ItemStack.EMPTY);
            ShulkerPeek.tick(s.server);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Tick closed menu after locked slot was emptied");
            c.assertValueEqual(countInInventory(p, Items.SHULKER_BOX), 0, "No ghost Shulker Box was conjured");
            c.assertValueEqual(countInInventory(p, Items.GOLD_INGOT), 3, "Carried gold ingots returned safely");
            c.assertValueEqual(countInBox(boxB, Items.GOLD_INGOT), 0, "Removed box B has 0 gold (zero duplication)");

            // Case C: Externally swap locked slot with an identical empty Shulker Box of the same color.
            inv.clearContent();
            ItemStack boxC = shulkerWith(Items.SHULKER_BOX);
            inv.setItem(1, boxC);
            inv.setItem(9, new ItemStack(Items.NETHERITE_INGOT, 2));
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OPENED, "Box C opens");
            var menuC = (ShulkerPeek.PeekMenu) p.containerMenu;
            ItemStack decoyBox = new ItemStack(Items.SHULKER_BOX, 1);
            inv.setItem(1, decoyBox);
            c.assertFalse(menuC.stillValid(p), "Identical-looking replacement Shulker Box invalidates session by identity");
            ShulkerPeek.tick(s.server);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Decoy replacement closes menu");
            c.assertTrue(inv.getItem(1) == decoyBox, "Decoy box stayed untouched");
            c.assertValueEqual(countInBox(decoyBox, Items.NETHERITE_INGOT), 0, "Decoy box received no items");

            // Case D: Changing selected hotbar slot invalidates and closes without touching new slot.
            inv.clearContent();
            inv.setItem(1, shulkerWith(Items.SHULKER_BOX, new ItemStack(Items.APPLE, 6)));
            inv.setItem(2, new ItemStack(Items.STICK, 4));
            inv.setSelectedSlot(1);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OPENED, "Box D opens");
            inv.setSelectedSlot(2);
            ShulkerPeek.tick(s.server);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Changing selected hotbar slot closes menu");
            c.assertTrue(inv.getItem(2).is(Items.STICK), "New selected slot item stays untouched");
            c.assertValueEqual(countInBox(inv.getItem(1), Items.APPLE), 6, "Original box keeps its apples");

            // Case E: In-place component tampering on lockedStackRef invalidates session.
            inv.setSelectedSlot(1);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OPENED, "Box E opens");
            var menuE = (ShulkerPeek.PeekMenu) p.containerMenu;
            inv.getItem(1).set(DataComponents.CUSTOM_NAME, Component.literal("Tampered"));
            c.assertFalse(menuE.stillValid(p), "In-place component mutation invalidates session");
            ShulkerPeek.tick(s.server);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Tick closes menu after in-place component tamper");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void refusalsRejectUnsafeBoxesOpenScreensAndNonSneakPassthrough(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("shulker-refuse", 2);
            var inv = p.getInventory();
            inv.setSelectedSlot(0);

            // 1. Oversized contained stack (65 diamonds).
            ItemStack oversizedBox = shulkerWith(Items.SHULKER_BOX, new ItemStack(Items.DIAMOND, 65));
            inv.setItem(0, oversizedBox);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.OVERSIZED_CONTENT, "Oversized contained stack (65) is refused");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu stays closed for oversized content");

            // 2. Nested Shulker Box inside CONTAINER.
            ItemStack nestedBox = shulkerWith(Items.SHULKER_BOX, new ItemStack(Items.DYED_SHULKER_BOX.pink(), 1));
            inv.setItem(0, nestedBox);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.NESTED_SHULKER, "Nested Shulker Box in CONTAINER is refused");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu stays closed for nested box");

            // 3. Stacked Shulker Box (count = 2).
            ItemStack stacked = new ItemStack(Items.SHULKER_BOX, 2);
            inv.setItem(0, stacked);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.STACKED, "Stacked Shulker Box (count=2) is refused");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu stays closed for stacked box");

            // 4. CUSTOM_DATA Shulker Box.
            ItemStack customBox = new ItemStack(Items.SHULKER_BOX, 1);
            CompoundTag customTag = new CompoundTag();
            customTag.putBoolean("special", true);
            customBox.set(DataComponents.CUSTOM_DATA, CustomData.of(customTag));
            inv.setItem(0, customBox);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.CUSTOM_DATA, "CUSTOM_DATA Shulker Box is refused by openHeld");
            p.setShiftKeyDown(true);
            c.assertValueEqual(ShulkerPeek.onUseItem(p, p.level(), InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "CUSTOM_DATA Shulker Box passes through UseItemCallback untouched");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu stays closed for CUSTOM_DATA box");

            // 5. Already-open screen refuses opening.
            inv.setItem(0, new ItemStack(Items.SHULKER_BOX, 1));
            p.openMenu(new SimpleMenuProvider(
                (id, pi, who) -> new ChestMenu(MenuType.GENERIC_9x3, id, pi, new SimpleContainer(27), 3),
                Component.literal("Other Screen")));
            var existingMenu = p.containerMenu;
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.REFUSED, "Already-open screen refuses ShulkerPeek");
            c.assertTrue(p.containerMenu == existingMenu, "Existing open screen stays untouched");
            p.closeContainer();

            // 6. Non-sneaking air click passes through cleanly.
            p.setShiftKeyDown(false);
            c.assertValueEqual(ShulkerPeek.onUseItem(p, p.level(), InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Non-sneaking air click passes through cleanly");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Non-sneaking click does not open menu");

            // 7. Off-hand Sneak+Use passes through cleanly.
            p.setShiftKeyDown(true);
            p.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.DYED_SHULKER_BOX.yellow(), 1));
            c.assertValueEqual(ShulkerPeek.onUseItem(p, p.level(), InteractionHand.OFF_HAND), InteractionResult.PASS,
                "Off-hand Sneak+Use passes through cleanly");
            p.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);

            // 8. Non-shulker item (including convergence:* gear) refused.
            inv.setItem(0, new ItemStack(Convergence.ITEMS.get("convergence:sword")));
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.NOT_SHULKER, "Convergence sword is not a vanilla Shulker Box");
            c.assertValueEqual(ShulkerPeek.onUseItem(p, p.level(), InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Convergence sword passes through UseItemCallback");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void togglePersistenceFutureNbtModesSecurityAndSounds(GameTestHelper c) {
        run(c, s -> {
            var joined = s.survivorJoined("shulker-sec", 2);
            var p = joined.player;
            var other = s.survivor("shulker-other", 6);
            var inv = p.getInventory();
            var commands = p.level().getServer().getCommands();
            inv.setSelectedSlot(0);
            inv.setItem(0, shulkerWith(Items.DYED_SHULKER_BOX.purple(), new ItemStack(Items.DIAMOND, 2)));

            // 1. Default ON, /shulker off persists across disk reload, /shulker on re-enables.
            c.assertTrue(ShulkerPeek.enabled(p), "ShulkerPeek defaults to ON");
            commands.performPrefixedCommand(p.createCommandSourceStack(), "shulker status");
            commands.performPrefixedCommand(p.createCommandSourceStack(), "shulker off");
            c.assertFalse(ShulkerPeek.enabled(p), "/shulker off disables ShulkerPeek");
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.DISABLED, "Opening is refused when OFF");
            p.setShiftKeyDown(true);
            c.assertValueEqual(ShulkerPeek.onUseItem(p, p.level(), InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Sneak+Use passes through when toggle is OFF");
            var savedCompound = GameModes.state(p).getCompoundOrEmpty(ShulkerPeek.STATE_KEY);
            c.assertValueEqual(savedCompound.getIntOr("format", -1), 1, "Saved compound uses format = 1");
            c.assertFalse(savedCompound.getBooleanOr(ShulkerPeek.ENABLED_KEY, true), "Saved compound stores enabled = false");
            c.assertFalse(ShulkerPeek.enabled(reloadDisk(p)), "/shulker off persists across disk reload");

            // Stale player cannot mutate active player's toggle or open menu.
            var stalePlayer = new ServerPlayer(s.server, p.level(), p.getGameProfile(), p.clientInformation());
            p.getAdvancements().setPlayer(p);
            c.assertValueEqual(ShulkerPeek.setEnabled(stalePlayer, true), 0, "Stale player cannot toggle ShulkerPeek");
            c.assertValueEqual(ShulkerPeek.openFromCommand(stalePlayer), 0, "Stale player cannot run /shulker");
            c.assertFalse(ShulkerPeek.enabled(p), "Active player's setting stays OFF after stale attempt");

            commands.performPrefixedCommand(p.createCommandSourceStack(), "shulker on");
            c.assertTrue(ShulkerPeek.enabled(p), "/shulker on re-enables ShulkerPeek");
            c.assertTrue(ShulkerPeek.enabled(reloadDisk(p)), "/shulker on persists across disk reload");

            // 2. Unknown future format compound is preserved untouched.
            var future = new CompoundTag();
            future.putInt("format", 99);
            future.putString("future_flag", "keep_me");
            GameModes.state(p).put(ShulkerPeek.STATE_KEY, future);
            c.assertFalse(ShulkerPeek.writable(p), "Future format = 99 is marked non-writable");
            c.assertFalse(ShulkerPeek.enabled(p), "Future format fails closed");
            c.assertValueEqual(ShulkerPeek.setEnabled(p, true), 0, "setEnabled refuses to overwrite future format");
            c.assertValueEqual(ShulkerPeek.setEnabled(p, false), 0, "setEnabled(false) refuses to overwrite future format");
            commands.performPrefixedCommand(p.createCommandSourceStack(), "shulker status");
            var preserved = GameModes.state(p).getCompoundOrEmpty(ShulkerPeek.STATE_KEY);
            c.assertValueEqual(preserved.getIntOr("format", -1), 99, "Future format number preserved untouched");
            c.assertValueEqual(preserved.getStringOr("future_flag", ""), "keep_me", "Future custom field preserved untouched");
            GameModes.state(p).remove(ShulkerPeek.STATE_KEY);
            c.assertTrue(ShulkerPeek.enabled(p), "Removing future tag restores default ON");

            // 3. Adventure, Spectator, wrong mode, mode transition, and world-border refusals.
            p.setGameMode(GameType.ADVENTURE);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.REFUSED, "Adventure game type is refused");
            p.setGameMode(GameType.SPECTATOR);
            c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.REFUSED, "Spectator game type is refused");
            p.setGameMode(GameType.SURVIVAL);

            var root = GameModes.state(p);
            String prevMode = root.getStringOr("active", GameModes.Mode.SURVIVAL.name());
            root.putString("active", GameModes.Mode.ADVENTURE.name());
            try {
                c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.REFUSED, "Wrong mode is refused");
            } finally {
                root.putString("active", prevMode);
            }

            GameModes.TRANSITIONS.add(p.getUUID());
            try {
                c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.REFUSED, "Mode transition blocks opening");
            } finally {
                GameModes.TRANSITIONS.remove(p.getUUID());
            }

            var border = p.level().getWorldBorder();
            double oldSize = border.getSize(), oldCx = border.getCenterX(), oldCz = border.getCenterZ();
            try {
                border.setCenter(p.getX() + 100, p.getZ() + 100);
                border.setSize(4);
                c.assertValueEqual(ShulkerPeek.openHeld(p), ShulkerPeek.OpenOutcome.REFUSED, "Outside world border refuses opening");
            } finally {
                border.setCenter(oldCx, oldCz);
                border.setSize(oldSize);
            }

            // 4. Sound events on open & clean close, plus foreign-click and stale-connection refusals.
            joined.drain();
            p.setShiftKeyDown(true);
            c.assertValueEqual(p.gameMode.useItem(p, p.level(), p.getMainHandItem(), InteractionHand.MAIN_HAND),
                InteractionResult.SUCCESS, "Valid Sneak+Use opens box");
            List<Packet<?>> openPackets = joined.wire.drain();
            c.assertTrue(countSound(openPackets, SoundEvents.SHULKER_BOX_OPEN) >= 1,
                "Opening plays SoundEvents.SHULKER_BOX_OPEN");
            var menu = (ShulkerPeek.PeekMenu) p.containerMenu;

            // Foreign player click must be ignored completely.
            menu.clicked(0, 0, ContainerInput.PICKUP, other);
            c.assertValueEqual(menu.getSlot(0).getItem().getCount(), 2, "Foreign click cannot take owner's diamonds");
            c.assertTrue(p.containerMenu == menu, "Foreign click leaves owner's menu open");

            // Stale/replaced connection click must be ignored completely.
            var oldConnection = p.connection;
            var staleWire = new NativePlayConnection(c.getLevel().registryAccess());
            try {
                p.connection = new ServerGamePacketListenerImpl(
                    s.server, staleWire.connection, p, CommonListenerCookie.createInitial(p.getGameProfile(), false));
                menu.clicked(0, 0, ContainerInput.PICKUP, p);
                c.assertValueEqual(menu.getSlot(0).getItem().getCount(), 2, "Replaced connection cannot click old menu");
            } finally {
                p.connection = oldConnection;
                staleWire.channel.finishAndReleaseAll();
            }

            joined.drain();
            p.closeContainer();
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Clean close returns to inventory menu");
            List<Packet<?>> closePackets = joined.wire.drain();
            c.assertTrue(countSound(closePackets, SoundEvents.SHULKER_BOX_CLOSE) >= 1,
                "Clean close plays SoundEvents.SHULKER_BOX_CLOSE");

            // 5. Sanitization strips formatting/control characters and enforces <= 120 code points.
            String dirty = "§4§lDanger\n\t\u0007 " + "😀".repeat(150);
            String clean = ShulkerPeek.sanitizeText(dirty, ShulkerPeek.MAX_OVERLAY_CODE_POINTS);
            c.assertFalse(clean.contains("§") || clean.contains("\n") || clean.contains("\u0007"),
                "Sanitizer strips formatting and control characters");
            c.assertTrue(clean.codePointCount(0, clean.length()) <= ShulkerPeek.MAX_OVERLAY_CODE_POINTS,
                "Sanitized overlay respects <= 120 Unicode code points");
            c.assertTrue(TICKET_SEQUENCE_BASE == 3000L, "Reserved ticket sequence base remains 3000L");
            s.succeed();
        });
    }
}
