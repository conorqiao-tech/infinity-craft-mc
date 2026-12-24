package dev.convergence;

import com.mojang.authlib.GameProfile;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Native connected-session GameTests for EnderPouch mechanics, persistence, locks, and security guards. */
public class EnderPouchGameTests {
    private static long ticketSequence = 3700L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final List<Runnable> undo = new ArrayList<>();
        private final Set<ChunkPos> leasedChunks = new LinkedHashSet<>();
        private final TicketType ticket = new TicketType(
            ++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
        );

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            BlockPos originPos = c.absolutePos(new BlockPos(2, 2, 2));
            ChunkPos origin = new ChunkPos(originPos.getX() >> 4, originPos.getZ() >> 4);
            leasedChunks.add(origin);
            c.getLevel().getChunkSource().addTicketWithRadius(ticket, origin, 2);
        }

        @Override
        void start() {
            body.accept(this);
        }

        Joined survivorSession(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.getEnderChestInventory().clearContent();
            p.setShiftKeyDown(false);
            return joined;
        }

        void onClose(Runnable action) {
            undo.add(action);
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        AABB area() {
            return new AABB(
                Vec3.atCenterOf(c.absolutePos(new BlockPos(-4, -2, -4))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(14, 12, 14)))
            );
        }

        @Override
        void cleanup() {
            RuntimeException problem = null;
            try {
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try {
                        undo.get(i).run();
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                for (ItemEntity drop : c.getLevel().getEntitiesOfClass(ItemEntity.class, area())) {
                    drop.discard();
                }
            } finally {
                for (ChunkPos chunk : leasedChunks) {
                    c.getLevel().getChunkSource().removeTicketWithRadius(ticket, chunk, 2);
                }
                leasedChunks.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static ServerPlayer reloadFromDisk(ServerPlayer source) {
        try {
            var file = GameModes.savedPlayerFile(source.level().getServer(), source.getUUID());
            CompoundTag disk = NbtIo.readCompressed(file, NbtAccounter.create(64L * 1024L * 1024L));
            ServerPlayer fresh = new ServerPlayer(
                source.level().getServer(),
                source.level(),
                new GameProfile(UUID.randomUUID(), NativeSessionFixture.nativeProfileName("ep-disk-read")),
                source.clientInformation()
            );
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, source.registryAccess(), disk));
            return fresh;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to reload player data from disk", e);
        }
    }

    @GameTest(maxTicks = 1200)
    public void sneakUseAndCommandOpenGenuineEnderChestAndPersistToDisk(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("ep-open", 2).player;
            p.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            p.getInventory().setItem(1, new ItemStack(Items.DIAMOND, 12));
            p.getInventory().setSelectedSlot(0);
            p.setShiftKeyDown(true);

            InteractionResult result = UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND);
            c.assertValueEqual(result, InteractionResult.SUCCESS, "Sneak + right-click plain Ender Chest opens Ender Pouch");
            c.assertTrue(p.containerMenu instanceof EnderPouch.Handler, "Genuine EnderPouch handler is active");
            EnderPouch.Handler menu = (EnderPouch.Handler) p.containerMenu;
            c.assertTrue(menu.getContainer() == p.getEnderChestInventory(), "Menu wraps genuine vanilla PlayerEnderChestContainer");
            c.assertValueEqual(menu.getContainer().getContainerSize(), 27, "Wrapped Ender Chest has exact 27 slots");

            // Hotbar slot 1 maps to menu slot 55 (27 chest + 27 main + 1).
            menu.clicked(55, 0, ContainerInput.QUICK_MOVE, p);
            c.assertTrue(p.getInventory().getItem(1).isEmpty(), "Shift-click removes diamonds from hotbar");
            c.assertTrue(p.getEnderChestInventory().getItem(0).is(Items.DIAMOND), "Diamonds land in genuine Ender Chest");
            c.assertValueEqual(p.getEnderChestInventory().getItem(0).getCount(), 12, "Exact diamond count deposited");

            p.closeContainer();
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Closing returns player to inventory screen");

            ServerPlayer diskCopy = reloadFromDisk(p);
            c.assertTrue(diskCopy.getEnderChestInventory().getItem(0).is(Items.DIAMOND), "Deposited diamonds persisted to disk on close");
            c.assertValueEqual(diskCopy.getEnderChestInventory().getItem(0).getCount(), 12, "Persisted diamond count matches");

            // Wait for 60-tick cooldown, then open via /echest command and withdraw via real clicked(...).
            s.later(EnderPouch.COOLDOWN_TICKS, () -> {
                p.setShiftKeyDown(false);
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "echest");
                c.assertTrue(p.containerMenu instanceof EnderPouch.Handler, "/echest opens Ender Pouch while carrying a plain Ender Chest");
                EnderPouch.Handler cmdMenu = (EnderPouch.Handler) p.containerMenu;
                cmdMenu.clicked(0, 0, ContainerInput.QUICK_MOVE, p);
                c.assertTrue(p.getEnderChestInventory().getItem(0).isEmpty(), "Shift-click withdraws diamonds from Ender Chest");
                int diamonds = 0;
                for (int i = 0; i < 36; i++) {
                    if (p.getInventory().getItem(i).is(Items.DIAMOND)) diamonds += p.getInventory().getItem(i).getCount();
                }
                c.assertValueEqual(diamonds, 12, "All 12 diamonds returned to player inventory");
                // Carried cursor item returns to inventory when space permits and persists immediately on close.
                cmdMenu.setCarried(new ItemStack(Items.EMERALD, 3));
                p.closeContainer();
                c.assertTrue(p.containerMenu.getCarried().isEmpty(), "Cursor item cleared on pouch close");
                int emeralds = 0;
                for (int i = 0; i < 36; i++) {
                    if (p.getInventory().getItem(i).is(Items.EMERALD)) emeralds += p.getInventory().getItem(i).getCount();
                }
                c.assertValueEqual(emeralds, 3, "Carried cursor item returned to player inventory on close");
                ServerPlayer diskAfterCursor = reloadFromDisk(p);
                int diskEmeralds = 0;
                for (int i = 0; i < 36; i++) {
                    if (diskAfterCursor.getInventory().getItem(i).is(Items.EMERALD)) {
                        diskEmeralds += diskAfterCursor.getInventory().getItem(i).getCount();
                    }
                }
                c.assertValueEqual(diskEmeralds, 3, "Returned cursor item persisted to disk on close");

                ServerPlayer diskAfterWithdraw = reloadFromDisk(p);
                c.assertTrue(diskAfterWithdraw.getEnderChestInventory().getItem(0).isEmpty(), "Withdrawn empty Ender Chest persisted to disk");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void requiresPlainEnderChestInSurvivalAndHardcoreWhileCreativeIsExempt(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("ep-plain", 2).player;
            // Missing Ender Chest.
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.NO_ENDER_CHEST, "Survival without Ender Chest is refused");

            // Custom-named Ender Chest.
            ItemStack named = new ItemStack(Items.ENDER_CHEST, 1);
            named.set(DataComponents.CUSTOM_NAME, Component.literal("Not Plain"));
            p.getInventory().setItem(0, named);
            p.getInventory().setSelectedSlot(0);
            p.setShiftKeyDown(true);
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "Custom-named Ender Chest passes through UseItemCallback"
            );
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.NO_ENDER_CHEST, "Custom-named Ender Chest refused by /echest");

            // CUSTOM_DATA Ender Chest.
            ItemStack tagged = new ItemStack(Items.ENDER_CHEST, 1);
            CompoundTag customTag = new CompoundTag();
            customTag.putBoolean("special", true);
            tagged.set(DataComponents.CUSTOM_DATA, CustomData.of(customTag));
            p.getInventory().setItem(0, tagged);
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "CUSTOM_DATA Ender Chest passes through UseItemCallback"
            );
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.NO_ENDER_CHEST, "CUSTOM_DATA Ender Chest refused by /echest");

            // Oversized 65 stack of Ender Chests.
            ItemStack oversized = new ItemStack(Items.ENDER_CHEST, 65);
            p.getInventory().setItem(0, oversized);
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "Oversized 65 Ender Chest stack passes through UseItemCallback"
            );
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.NO_ENDER_CHEST, "Oversized 65 Ender Chest stack refused by /echest");
            c.assertValueEqual(p.getInventory().getItem(0).getCount(), 65, "Oversized stack untouched on refusal");

            // Offhand-only plain Ender Chest is not in 0..35.
            p.getInventory().setItem(0, ItemStack.EMPTY);
            p.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.ENDER_CHEST, 1));
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.OFF_HAND),
                InteractionResult.PASS,
                "Offhand UseItemCallback passes through"
            );
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.NO_ENDER_CHEST, "Offhand-only Ender Chest refused by /echest");

            // Hardcore requires a plain Ender Chest; Creative is exempt from carrying one.
            ServerPlayer hc = s.survivorSession("ep-hc", 5).player;
            ServerPlayer cr = s.survivorSession("ep-cr", 8).player;
            GameModes.switchNow(hc, GameModes.Mode.HARDCORE, null);
            GameModes.switchNow(cr, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(hc));
            s.onClose(() -> GameModes.cancelPending(cr));

            s.await("Hardcore and Creative mode entry", 240, () ->
                GameModes.current(hc) == GameModes.Mode.HARDCORE
                    && GameModes.of(hc.level()) == GameModes.Mode.HARDCORE
                    && GameModes.current(cr) == GameModes.Mode.CREATIVE
                    && GameModes.of(cr.level()) == GameModes.Mode.CREATIVE
                    && cr.isCreative(),
                () -> s.later(5, () -> {
                    // Close any CreativeGearPicker auto-opened on entry.
                    if (cr.containerMenu != cr.inventoryMenu) cr.closeContainer();
                    hc.getInventory().clearContent();
                    cr.getInventory().clearContent();

                    c.assertValueEqual(EnderPouch.open(hc, false), EnderPouch.OpenResult.NO_ENDER_CHEST, "Hardcore refuses without plain Ender Chest");
                    hc.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
                    c.assertValueEqual(EnderPouch.open(hc, false), EnderPouch.OpenResult.OPENED, "Hardcore opens with plain Ender Chest");
                    c.assertTrue(hc.containerMenu instanceof EnderPouch.Handler, "Hardcore opens EnderPouch handler");
                    hc.closeContainer();

                    c.assertValueEqual(EnderPouch.open(cr, false), EnderPouch.OpenResult.OPENED, "Creative opens without carrying an Ender Chest");
                    c.assertTrue(cr.containerMenu instanceof EnderPouch.Handler, "Creative opens EnderPouch handler");
                    c.assertTrue(cr.containerMenu.stillValid(cr), "Creative EnderPouch stays valid with 0 carried Ender Chests");
                    // Creative full-inventory overflow must drop instead of being silently deleted by Inventory.add().
                    for (int i = 0; i < 36; i++) cr.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                    AABB crBox = cr.getBoundingBox().inflate(4.0);
                    Set<UUID> beforeFull = new LinkedHashSet<>();
                    cr.level().getEntitiesOfClass(ItemEntity.class, crBox).forEach(e -> beforeFull.add(e.getUUID()));
                    cr.containerMenu.setCarried(new ItemStack(Items.DIAMOND, 5));
                    cr.closeContainer();
                    c.assertTrue(cr.containerMenu.getCarried().isEmpty(), "Creative full-inventory cursor cleared on close");
                    List<ItemEntity> fullDrops = cr.level().getEntitiesOfClass(ItemEntity.class, crBox,
                        e -> !beforeFull.contains(e.getUUID()));
                    int droppedFull = fullDrops.stream().filter(e -> e.getItem().is(Items.DIAMOND))
                        .mapToInt(e -> e.getItem().getCount()).sum();
                    fullDrops.forEach(ItemEntity::discard);
                    c.assertValueEqual(droppedFull, 5, "Creative full-inventory close drops all 5 carried diamonds");
                    for (int i = 0; i < 36; i++) {
                        c.assertTrue(cr.getInventory().getItem(i).is(Items.COBBLESTONE)
                            && cr.getInventory().getItem(i).getCount() == 64, "All 36 cobblestone stacks untouched");
                    }

                    // Wait for cooldown, then verify Creative partial-stack overflow merges 2 and drops exact 3.
                    s.later(EnderPouch.COOLDOWN_TICKS, () -> {
                        cr.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 62));
                        c.assertValueEqual(EnderPouch.open(cr, false), EnderPouch.OpenResult.OPENED, "Creative reopen succeeds");
                        AABB pBox = cr.getBoundingBox().inflate(4.0);
                        Set<UUID> beforePartial = new LinkedHashSet<>();
                        cr.level().getEntitiesOfClass(ItemEntity.class, pBox).forEach(e -> beforePartial.add(e.getUUID()));
                        cr.containerMenu.setCarried(new ItemStack(Items.DIAMOND, 5));
                        cr.closeContainer();
                        c.assertTrue(cr.containerMenu.getCarried().isEmpty(), "Creative partial-stack cursor cleared on close");
                        c.assertValueEqual(cr.getInventory().getItem(0).getCount(), 64, "Creative partial stack merged to 64");
                        List<ItemEntity> partialDrops = cr.level().getEntitiesOfClass(ItemEntity.class, pBox,
                            e -> !beforePartial.contains(e.getUUID()));
                        int droppedPartial = partialDrops.stream().filter(e -> e.getItem().is(Items.DIAMOND))
                            .mapToInt(e -> e.getItem().getCount()).sum();
                        partialDrops.forEach(ItemEntity::discard);
                        c.assertValueEqual(droppedPartial, 3, "Creative partial-stack close drops exact 3 overflow diamonds");
                        s.succeed();
                    });
                })
            );
        });
    }

    @GameTest(maxTicks = 1200)
    public void cooldownIsEnforcedAndRetainedAcrossReconnect(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined first = s.survivorSession("ep-cd", 2);
            ServerPlayer p1 = first.player;
            p1.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            c.assertValueEqual(EnderPouch.open(p1, false), EnderPouch.OpenResult.OPENED, "Initial open succeeds");
            p1.closeContainer();
            c.assertValueEqual(EnderPouch.open(p1, false), EnderPouch.OpenResult.COOLDOWN, "Immediate reopen blocked by 60-tick cooldown");
            PlayerPersistence.save(p1);

            s.reconnect(first, reconnected -> {
                ServerPlayer p2 = reconnected.player;
                p2.setGameMode(GameType.SURVIVAL);
                c.assertTrue(EnderPouch.countPlainEnderChests(p2) >= 1, "Reconnected player retains plain Ender Chest");
                int remaining = EnderPouch.cooldownRemaining(p2, s.server.getTickCount());
                c.assertTrue(remaining > 0, "Cooldown is retained across disconnect/reconnect");
                c.assertValueEqual(EnderPouch.open(p2, false), EnderPouch.OpenResult.COOLDOWN, "Reopen still blocked after reconnect");

                s.later(remaining, () -> {
                    c.assertValueEqual(EnderPouch.open(p2, false), EnderPouch.OpenResult.OPENED, "Open succeeds once 60-tick cooldown expires");
                    p2.closeContainer();
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void combatLockIsEnforcedAndRetainedAcrossReconnect(GameTestHelper c) {
        run(c, s -> {
            // Taking damage while an Ender Pouch is already open in Survival immediately closes it with zero item loss.
            ServerPlayer pOpen = s.survivorSession("ep-open-dmg", 5).player;
            pOpen.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            pOpen.getInventory().setItem(1, new ItemStack(Items.DIAMOND, 5));
            pOpen.getInventory().setItem(2, new ItemStack(Items.EMERALD, 3));
            c.assertValueEqual(EnderPouch.open(pOpen, false), EnderPouch.OpenResult.OPENED, "Open succeeds before taking damage");
            EnderPouch.Handler openMenu = (EnderPouch.Handler) pOpen.containerMenu;
            openMenu.clicked(55, 0, ContainerInput.QUICK_MOVE, pOpen); // Deposit 5 diamonds.
            openMenu.clicked(56, 0, ContainerInput.PICKUP, pOpen); // Hold 3 emeralds on cursor.
            c.assertValueEqual(pOpen.getEnderChestInventory().getItem(0).getCount(), 5, "Diamonds deposited prior to damage");
            c.assertValueEqual(openMenu.getCarried().getCount(), 3, "Emeralds held on cursor prior to damage");

            pOpen.setPermanentlyInvulnerable(false);
            boolean hitOpen = pOpen.hurtServer(pOpen.level(), pOpen.level().damageSources().generic(), 2.0F);
            c.assertTrue(hitOpen, "Player with open Ender Pouch takes real server damage");
            c.assertTrue(pOpen.containerMenu == pOpen.inventoryMenu, "Taking damage immediately closes an already-open Ender Pouch");
            c.assertFalse(openMenu.stillValid(pOpen), "Handler.stillValid rejects owner while combat-locked");
            c.assertValueEqual(pOpen.getEnderChestInventory().getItem(0).getCount(), 5, "Stored diamonds preserved on combat-forced close");
            int returnedEmeralds = 0;
            for (int i = 0; i < 36; i++) {
                if (pOpen.getInventory().getItem(i).is(Items.EMERALD)) returnedEmeralds += pOpen.getInventory().getItem(i).getCount();
            }
            c.assertValueEqual(returnedEmeralds, 3, "Cursor emeralds returned safely to inventory on combat-forced close");
            ServerPlayer reloadedOpen = reloadFromDisk(pOpen);
            c.assertValueEqual(reloadedOpen.getEnderChestInventory().getItem(0).getCount(), 5, "Stored diamonds persisted to disk on combat-forced close");
            int diskEmeralds = 0;
            for (int i = 0; i < 36; i++) {
                if (reloadedOpen.getInventory().getItem(i).is(Items.EMERALD)) diskEmeralds += reloadedOpen.getInventory().getItem(i).getCount();
            }
            c.assertValueEqual(diskEmeralds, 3, "Returned cursor emeralds persisted to disk on combat-forced close");

            NativeSessionFixture.Joined first = s.survivorSession("ep-combat", 2);
            ServerPlayer p1 = first.player;
            p1.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            p1.setPermanentlyInvulnerable(false);
            boolean damaged = p1.hurtServer(p1.level(), p1.level().damageSources().generic(), 2.0F);
            c.assertTrue(damaged, "Player takes real server damage firing AFTER_DAMAGE");
            c.assertTrue(p1.hurtTime > 0, "hurtTime is positive immediately after damage");
            c.assertValueEqual(EnderPouch.open(p1, false), EnderPouch.OpenResult.COMBAT_LOCKED, "Combat lock blocks opening after damage");
            PlayerPersistence.save(p1);

            s.reconnect(first, reconnected -> {
                ServerPlayer p2 = reconnected.player;
                p2.setGameMode(GameType.SURVIVAL);
                int remaining = EnderPouch.combatLockRemaining(p2, s.server.getTickCount());
                c.assertTrue(remaining > 0, "100-tick combat lock is retained across disconnect/reconnect");
                c.assertValueEqual(EnderPouch.open(p2, false), EnderPouch.OpenResult.COMBAT_LOCKED, "Combat lock still blocks after reconnect");

                s.later(remaining, () -> {
                    c.assertValueEqual(EnderPouch.open(p2, false), EnderPouch.OpenResult.OPENED, "Open succeeds once 100-tick combat lock expires");
                    p2.closeContainer();
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void securityGuardsBlockForeignNavigatorOversizedAndLastEnderChestLoss(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer owner = s.survivorSession("ep-owner", 2).player;
            ServerPlayer foreign = s.survivorSession("ep-foreign", 5).player;
            ServerPlayer owner2 = s.survivorSession("ep-owner2", 8).player;

            owner.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            owner.getInventory().setItem(1, ServerMenu.navigator(owner));
            owner.getInventory().setItem(2, CreativeGearPicker.picker());
            owner.getInventory().setItem(3, new ItemStack(Items.DIAMOND, 65));
            owner.getInventory().setItem(4, new ItemStack(Items.EMERALD, 4));

            c.assertValueEqual(EnderPouch.open(owner, false), EnderPouch.OpenResult.OPENED, "Owner opens Ender Pouch");
            EnderPouch.Handler menu = (EnderPouch.Handler) owner.containerMenu;

            // Foreign player click and quick-move are completely ignored without closing owner's screen.
            c.assertFalse(menu.stillValid(foreign), "Foreign player fails stillValid");
            menu.clicked(58, 0, ContainerInput.QUICK_MOVE, foreign);
            menu.quickMoveStack(foreign, 58);
            c.assertTrue(owner.containerMenu == menu, "Foreign click never closes owner's menu");
            c.assertTrue(owner.getEnderChestInventory().isEmpty(), "Foreign click never moves items");

            // ServerMenu navigator placement blocked via QUICK_MOVE, SWAP, PICKUP, and slot mayPlace.
            c.assertFalse(menu.getSlot(0).mayPlace(ServerMenu.navigator(owner)), "Guarded slot rejects ServerMenu navigator");
            menu.clicked(55, 0, ContainerInput.QUICK_MOVE, owner);
            menu.clicked(0, 1, ContainerInput.SWAP, owner);
            c.assertTrue(ServerMenu.isNavigator(owner.getInventory().getItem(1)), "Navigator stays in hotbar slot 1");
            c.assertTrue(owner.getEnderChestInventory().isEmpty(), "Navigator never enters Ender Chest");

            // CreativeGearPicker navigator placement blocked.
            c.assertFalse(menu.getSlot(0).mayPlace(CreativeGearPicker.picker()), "Guarded slot rejects CreativeGearPicker");
            menu.clicked(56, 0, ContainerInput.QUICK_MOVE, owner);
            menu.clicked(0, 2, ContainerInput.SWAP, owner);
            c.assertTrue(CreativeGearPicker.isPicker(owner.getInventory().getItem(2)), "CreativeGearPicker stays in hotbar slot 2");
            c.assertTrue(owner.getEnderChestInventory().isEmpty(), "CreativeGearPicker never enters Ender Chest");

            // Oversized stack placement blocked without losing items.
            c.assertFalse(menu.getSlot(0).mayPlace(new ItemStack(Items.DIAMOND, 65)), "Guarded slot rejects oversized stack");
            menu.clicked(57, 0, ContainerInput.QUICK_MOVE, owner);
            menu.clicked(0, 3, ContainerInput.SWAP, owner);
            c.assertValueEqual(owner.getInventory().getItem(3).getCount(), 65, "Oversized diamond stack stays intact in hotbar slot 3");
            c.assertTrue(owner.getEnderChestInventory().isEmpty(), "Oversized stack never enters Ender Chest");

            // Moving the last plain Ender Chest into the pouch is blocked via QUICK_MOVE and SWAP.
            menu.clicked(54, 0, ContainerInput.QUICK_MOVE, owner);
            menu.clicked(0, 0, ContainerInput.SWAP, owner);
            c.assertTrue(EnderPouch.isPlainEnderChest(owner.getInventory().getItem(0)), "Last plain Ender Chest stays in hotbar slot 0");
            c.assertTrue(owner.getEnderChestInventory().isEmpty(), "Last plain Ender Chest never enters pouch");
            c.assertTrue(owner.containerMenu == menu, "Blocked self-storage keeps screen open");

            // Legitimate emerald deposit still works.
            menu.clicked(58, 0, ContainerInput.QUICK_MOVE, owner);
            c.assertValueEqual(owner.getEnderChestInventory().getItem(0).getCount(), 4, "Legitimate emeralds deposit into pouch");

            // Dropping the last carried Ender Chest immediately closes the menu without losing items.
            menu.clicked(54, 0, ContainerInput.THROW, owner);
            c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Dropping last Ender Chest immediately closes pouch");
            c.assertTrue(owner.getInventory().getItem(0).isEmpty(), "Dropped Ender Chest left hotbar");
            c.assertValueEqual(owner.getEnderChestInventory().getItem(0).getCount(), 4, "Pouch emeralds preserved on forced close");
            List<ItemEntity> droppedChests = c.getLevel().getEntitiesOfClass(
                ItemEntity.class,
                s.area(),
                e -> e.getItem().is(Items.ENDER_CHEST)
            );
            c.assertTrue(!droppedChests.isEmpty(), "Dropped Ender Chest exists in world (no item loss)");

            // External removal of the last carried Ender Chest closes on next server tick without losing carried item.
            owner2.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            owner2.getInventory().setItem(1, new ItemStack(Items.GOLD_INGOT, 3));
            c.assertValueEqual(EnderPouch.open(owner2, false), EnderPouch.OpenResult.OPENED, "Second owner opens pouch");
            EnderPouch.Handler menu2 = (EnderPouch.Handler) owner2.containerMenu;
            menu2.clicked(55, 0, ContainerInput.PICKUP, owner2); // 3 gold ingots now on cursor.
            c.assertValueEqual(menu2.getCarried().getCount(), 3, "Gold ingots held on cursor");
            owner2.getInventory().setItem(0, ItemStack.EMPTY); // Lose last Ender Chest externally.
            c.assertFalse(menu2.stillValid(owner2), "stillValid immediately detects missing Ender Chest");

            s.later(1, () -> {
                c.assertTrue(owner2.containerMenu == owner2.inventoryMenu, "Server tick closes pouch cleanly when last Ender Chest disappears");
                int gold = 0;
                for (int i = 0; i < 36; i++) {
                    if (owner2.getInventory().getItem(i).is(Items.GOLD_INGOT)) gold += owner2.getInventory().getItem(i).getCount();
                }
                c.assertValueEqual(gold, 3, "Cursor gold ingots returned safely to inventory on close");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void togglePersistenceUnknownNbtAndEligibilityRefusals(GameTestHelper c) {
        run(c, s -> {
            // Sanitizer hardening checks.
            String dirty = "§aHello§l §kWorld\u202E\u200B\n\r\t\0!" + "§";
            String cleaned = EnderPouch.sanitize(dirty, EnderPouch.MAX_OVERLAY_CODE_POINTS);
            c.assertValueEqual(cleaned, "Hello World!", "Sanitizer strips §. pairs, stray §, ISO controls, and Character.FORMAT");
            String longText = "é".repeat(150) + "\uD83D\uDD25".repeat(20);
            String capped = EnderPouch.sanitize(longText, EnderPouch.MAX_OVERLAY_CODE_POINTS);
            c.assertValueEqual(capped.codePointCount(0, capped.length()), 120, "Sanitizer caps overlays at exact 120 Unicode code points");

            NativeSessionFixture.Joined session = s.survivorSession("ep-prefs", 2);
            ServerPlayer p = session.player;
            p.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            p.getInventory().setSelectedSlot(0);

            // Non-sneak pass-through.
            p.setShiftKeyDown(false);
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "Non-sneak right-click passes through"
            );

            // /echest off persists format=1, enabled=false and blocks opens.
            s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "echest off");
            c.assertFalse(EnderPouch.isEnabled(p), "/echest off disables Ender Pouch");
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.DISABLED, "/echest refused while OFF");
            p.setShiftKeyDown(true);
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "Sneak + right-click passes through while OFF"
            );
            ServerPlayer reloadedOff = reloadFromDisk(p);
            c.assertFalse(EnderPouch.isEnabled(reloadedOff), "/echest off persisted to disk");
            CompoundTag persistedTag = GameModes.state(reloadedOff).getCompoundOrEmpty(EnderPouch.STATE_KEY);
            c.assertValueEqual(persistedTag.getIntOr("format", -1), 1, "Saved NBT uses format = 1");

            // /echest status and /echest on.
            c.assertValueEqual(EnderPouch.showStatus(p), 1, "/echest status succeeds");
            s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "echest on");
            c.assertTrue(EnderPouch.isEnabled(p), "/echest on re-enables Ender Pouch");

            // Unknown future format NBT is strictly preserved untouched.
            CompoundTag future = new CompoundTag();
            future.putInt("format", 2);
            future.putBoolean("enabled", true);
            future.putString("future_field", "keep_me");
            GameModes.state(p).put(EnderPouch.STATE_KEY, future.copy());
            c.assertFalse(EnderPouch.writable(p), "Future format = 2 is rejected as non-writable");
            c.assertValueEqual(EnderPouch.setEnabled(p, false), 0, "/echest off refuses to overwrite future format");
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.UNRECOGNIZED_STATE, "/echest refuses future format");
            c.assertValueEqual(
                GameModes.state(p).getCompoundOrEmpty(EnderPouch.STATE_KEY),
                future,
                "Unknown future-format compound preserved untouched"
            );

            // Corrupt field type in format = 1 also preserved untouched.
            CompoundTag corrupt = new CompoundTag();
            corrupt.putInt("format", 1);
            corrupt.putString("enabled", "not_a_boolean");
            GameModes.state(p).put(EnderPouch.STATE_KEY, corrupt.copy());
            c.assertFalse(EnderPouch.writable(p), "Wrong enabled field type rejected");
            c.assertValueEqual(EnderPouch.setEnabled(p, true), 0, "Corrupt format = 1 compound not overwritten");
            c.assertValueEqual(
                GameModes.state(p).getCompoundOrEmpty(EnderPouch.STATE_KEY),
                corrupt,
                "Corrupt field-type compound preserved untouched"
            );
            GameModes.state(p).remove(EnderPouch.STATE_KEY);

            // Adventure GameType refusal.
            p.setGameMode(GameType.ADVENTURE);
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.INELIGIBLE, "Adventure game type refused");
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "Adventure game type passes through UseItemCallback"
            );
            p.setGameMode(GameType.SURVIVAL);

            // Wrong mode and corrupted mode string refusals (caught safely, restored even on failure).
            String prevActive = GameModes.state(p).getStringOr("active", "SURVIVAL");
            try {
                GameModes.state(p).putString("active", "HUB");
                c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.INELIGIBLE, "HUB mode in Survival world refused");
                GameModes.state(p).putString("active", "BOGUS_FUTURE_MODE");
                c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.INELIGIBLE, "Corrupted mode string caught safely");
            } finally {
                GameModes.state(p).putString("active", prevActive);
            }

            // Open screen refusal without clobbering existing screen.
            SimpleContainer otherBox = new SimpleContainer(27);
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, otherBox),
                Component.literal("Other Chest")
            ));
            var existingMenu = p.containerMenu;
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.INELIGIBLE, "Open screen blocks /echest");
            c.assertValueEqual(
                UseItemCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND),
                InteractionResult.PASS,
                "Open screen passes through UseItemCallback"
            );
            c.assertTrue(p.containerMenu == existingMenu, "Existing open screen remains undisturbed");
            p.closeContainer();

            // Stale / disconnected player refusal.
            session.close();
            c.assertFalse(EnderPouch.isCurrentPlayer(p), "Disconnected player fails isCurrentPlayer");
            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.INELIGIBLE, "Stale player cannot open Ender Pouch");
            c.assertValueEqual(EnderPouch.setEnabled(p, false), 0, "Stale player cannot toggle Ender Pouch");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void returnCarriedPrioritizesSelectedHotbarAndOffhandWithoutDeletingCreativeOverflow(GameTestHelper c) {
        run(c, s -> {
            // Case A: Matching partial stacks in slot 0, selected slot 4, and offhand.
            // Expected merge priority on close: selected slot (4) -> offhand -> slot 0.
            ServerPlayer p = s.survivorSession("ep-prio", 2).player;
            p.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 60)); // room 4
            p.getInventory().setItem(1, new ItemStack(Items.ENDER_CHEST, 1));
            p.getInventory().setItem(4, new ItemStack(Items.DIAMOND, 60)); // room 4 (selected)
            p.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.DIAMOND, 60)); // room 4
            p.getInventory().setSelectedSlot(4);

            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.OPENED, "Open pouch for Case A");
            p.containerMenu.setCarried(new ItemStack(Items.DIAMOND, 6));
            p.closeContainer();
            c.assertTrue(p.containerMenu.getCarried().isEmpty(), "Case A cursor cleared on close");
            c.assertValueEqual(p.getInventory().getItem(4).getCount(), 64,
                "Case A merges into selected hotbar slot 4 first (+4 -> 64)");
            c.assertValueEqual(p.getItemInHand(InteractionHand.OFF_HAND).getCount(), 62,
                "Case A merges remainder into offhand second (+2 -> 62)");
            c.assertValueEqual(p.getInventory().getItem(0).getCount(), 60,
                "Case A leaves slot 0 untouched when selected + offhand absorb all 6");
            int totalA = p.getInventory().getItem(0).getCount()
                + p.getInventory().getItem(4).getCount()
                + p.getItemInHand(InteractionHand.OFF_HAND).getCount();
            c.assertValueEqual(totalA, 186, "Case A conserves exact total diamond count (no dupes, no loss)");

            // Case B: Empty slot 0, empty selected slot 5, empty offhand.
            // Pass 1 scans ONLY 0..35 starting at 0 (matching vanilla Inventory.getFreeSlot()):
            // carried non-matching stack lands in slot 0 and NEVER auto-fills empty offhand.
            s.later(EnderPouch.COOLDOWN_TICKS, () -> {
                p.getInventory().clearContent();
                p.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
                p.getInventory().setItem(1, new ItemStack(Items.ENDER_CHEST, 1));
                p.getInventory().setSelectedSlot(5);

                c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.OPENED, "Open pouch for Case B");
                p.containerMenu.setCarried(new ItemStack(Items.EMERALD, 7));
                p.closeContainer();
                c.assertTrue(p.containerMenu.getCarried().isEmpty(), "Case B cursor cleared on close");
                c.assertTrue(p.getInventory().getItem(0).is(Items.EMERALD)
                    && p.getInventory().getItem(0).getCount() == 7,
                    "Case B places carried non-matching stack into first free slot 0 (0..35 order)");
                c.assertTrue(p.getInventory().getItem(5).isEmpty(),
                    "Case B does not skip empty slot 0 to place non-matching stack into selected slot 5");
                c.assertTrue(p.getItemInHand(InteractionHand.OFF_HAND).isEmpty(),
                    "Case B never places a new stack into an empty offhand slot");

                // Case B2: When all 0..35 slots are full and offhand is empty, pass 1 MUST NOT place a new stack in offhand.
                // Test conservation across inventory + cursor + offhand + drops with BOTH ItemMagnet OFF and ItemMagnet ON.
                ServerPlayer fullP = s.survivorSession("ep-prio-full", 4).player;
                for (int i = 0; i < 36; i++) {
                    fullP.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                }
                fullP.getInventory().setItem(1, new ItemStack(Items.ENDER_CHEST, 1));
                fullP.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
                c.assertFalse(ItemMagnet.settings(fullP).enabled(), "Case B2 starts with ItemMagnet OFF");
                c.assertValueEqual(EnderPouch.open(fullP, false), EnderPouch.OpenResult.OPENED, "Open pouch for Case B2");
                AABB fullBox = fullP.getBoundingBox().inflate(4.0);
                Set<UUID> beforeFullDrops = new LinkedHashSet<>();
                fullP.level().getEntitiesOfClass(ItemEntity.class, fullBox).forEach(e -> beforeFullDrops.add(e.getUUID()));
                fullP.containerMenu.setCarried(new ItemStack(Items.EMERALD, 3));
                fullP.closeContainer();
                c.assertTrue(fullP.containerMenu.getCarried().isEmpty(), "Case B2 cursor cleared on close");
                c.assertTrue(fullP.getItemInHand(InteractionHand.OFF_HAND).isEmpty(),
                    "Case B2 never auto-fills empty offhand when 0..35 are completely full");
                List<ItemEntity> fullDrops = fullP.level().getEntitiesOfClass(ItemEntity.class, fullBox,
                    e -> !beforeFullDrops.contains(e.getUUID()));
                int droppedEmeralds = fullDrops.stream().filter(e -> e.getItem().is(Items.EMERALD))
                    .mapToInt(e -> e.getItem().getCount()).sum();
                fullDrops.forEach(ItemEntity::discard);
                int invEmeraldsOff = 0;
                for (int i = 0; i < 36; i++) {
                    if (fullP.getInventory().getItem(i).is(Items.EMERALD)) {
                        invEmeraldsOff += fullP.getInventory().getItem(i).getCount();
                    }
                }
                int totalB2Off = invEmeraldsOff + fullP.containerMenu.getCarried().getCount()
                    + (fullP.getItemInHand(InteractionHand.OFF_HAND).is(Items.EMERALD)
                        ? fullP.getItemInHand(InteractionHand.OFF_HAND).getCount() : 0)
                    + droppedEmeralds;
                c.assertValueEqual(droppedEmeralds, 3, "Case B2 (magnet OFF) drops exact 3 overflow emeralds cleanly");
                c.assertValueEqual(totalB2Off, 3, "Case B2 (magnet OFF) conserves exact 3 emeralds across all containers");

                // Case B3: Same full 0..35 + empty offhand overflow with ItemMagnet ON.
                // Advance real server ticks past ItemMagnet.TICK_INTERVAL so actual magnet cycles run before asserting conservation.
                ServerPlayer magP = s.survivorSession("ep-prio-mag", 8).player;
                for (int i = 0; i < 36; i++) {
                    magP.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                }
                magP.getInventory().setItem(1, new ItemStack(Items.ENDER_CHEST, 1));
                magP.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
                c.assertValueEqual(ItemMagnet.setEnabled(magP, true), 1, "Enable ItemMagnet for Case B3");
                c.assertValueEqual(EnderPouch.open(magP, false), EnderPouch.OpenResult.OPENED, "Open pouch for Case B3");
                AABB magBox = magP.getBoundingBox().inflate(6.0);
                Set<UUID> beforeMagDrops = new LinkedHashSet<>();
                magP.level().getEntitiesOfClass(ItemEntity.class, magBox).forEach(e -> beforeMagDrops.add(e.getUUID()));
                magP.containerMenu.setCarried(new ItemStack(Items.EMERALD, 3));
                magP.closeContainer();
                c.assertTrue(magP.containerMenu.getCarried().isEmpty(), "Case B3 cursor cleared on close");

                s.later(ItemMagnet.TICK_INTERVAL + 2, () -> {
                    c.assertTrue(magP.getItemInHand(InteractionHand.OFF_HAND).isEmpty(),
                        "Case B3 (magnet ON, post-tick) never auto-fills empty offhand");
                    List<ItemEntity> magDrops = magP.level().getEntitiesOfClass(ItemEntity.class, magBox,
                        e -> !beforeMagDrops.contains(e.getUUID()));
                    int magDroppedEmeralds = magDrops.stream().filter(e -> e.getItem().is(Items.EMERALD))
                        .mapToInt(e -> e.getItem().getCount()).sum();
                    magDrops.forEach(ItemEntity::discard);
                    int invEmeraldsOn = 0;
                    for (int i = 0; i < 36; i++) {
                        if (magP.getInventory().getItem(i).is(Items.EMERALD)) {
                            invEmeraldsOn += magP.getInventory().getItem(i).getCount();
                        }
                    }
                    int offEmeraldsOn = magP.getItemInHand(InteractionHand.OFF_HAND).is(Items.EMERALD)
                        ? magP.getItemInHand(InteractionHand.OFF_HAND).getCount() : 0;
                    int curEmeraldsOn = magP.containerMenu.getCarried().is(Items.EMERALD)
                        ? magP.containerMenu.getCarried().getCount() : 0;
                    int totalB3On = invEmeraldsOn + curEmeraldsOn + offEmeraldsOn + magDroppedEmeralds;
                    c.assertValueEqual(totalB3On, 3,
                        "Case B3 (magnet ON, after real ItemMagnet ticks) conserves exact 3 emeralds across all containers");

                    // Case C: Creative mode overflow safety with selected/offhand merge priority + exact conservation.
                    ServerPlayer cr = s.survivorSession("ep-prio-cr", 6).player;
                    GameModes.switchNow(cr, GameModes.Mode.CREATIVE, null);
                    s.onClose(() -> GameModes.cancelPending(cr));

                    s.await("Creative mode entry for Case C", 240, () ->
                        GameModes.current(cr) == GameModes.Mode.CREATIVE
                            && GameModes.of(cr.level()) == GameModes.Mode.CREATIVE
                            && cr.isCreative(),
                        () -> s.later(5, () -> {
                            if (cr.containerMenu != cr.inventoryMenu) cr.closeContainer();
                            cr.getInventory().clearContent();
                            for (int i = 0; i < 36; i++) {
                                cr.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                            }
                            cr.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 63)); // room 1
                            cr.getInventory().setItem(4, new ItemStack(Items.DIAMOND, 62)); // room 2 (selected)
                            cr.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.DIAMOND, 61)); // room 3
                            cr.getInventory().setSelectedSlot(4);
                            // Total diamond room = 2 + 3 + 1 = 6; carried = 10 -> 4 must drop safely!

                            c.assertValueEqual(EnderPouch.open(cr, false), EnderPouch.OpenResult.OPENED, "Open Creative pouch for Case C");
                            AABB box = cr.getBoundingBox().inflate(4.0);
                            Set<UUID> beforeDrops = new LinkedHashSet<>();
                            cr.level().getEntitiesOfClass(ItemEntity.class, box).forEach(e -> beforeDrops.add(e.getUUID()));

                            cr.containerMenu.setCarried(new ItemStack(Items.DIAMOND, 10));
                            cr.closeContainer();
                            c.assertTrue(cr.containerMenu.getCarried().isEmpty(), "Case C cursor cleared on close");
                            c.assertValueEqual(cr.getInventory().getItem(4).getCount(), 64, "Case C merges selected slot 4 to 64");
                            c.assertValueEqual(cr.getItemInHand(InteractionHand.OFF_HAND).getCount(), 64, "Case C merges offhand to 64");
                            c.assertValueEqual(cr.getInventory().getItem(0).getCount(), 64, "Case C merges slot 0 to 64");

                            List<ItemEntity> drops = cr.level().getEntitiesOfClass(ItemEntity.class, box,
                                e -> !beforeDrops.contains(e.getUUID()));
                            int droppedDiamonds = drops.stream().filter(e -> e.getItem().is(Items.DIAMOND))
                                .mapToInt(e -> e.getItem().getCount()).sum();
                            drops.forEach(ItemEntity::discard);
                            c.assertValueEqual(droppedDiamonds, 4,
                                "Case C drops exact 4 overflow diamonds instead of deleting via Inventory.add()");
                            int totalC = cr.getInventory().getItem(0).getCount()
                                + cr.getInventory().getItem(4).getCount()
                                + cr.getItemInHand(InteractionHand.OFF_HAND).getCount()
                                + droppedDiamonds;
                            c.assertValueEqual(totalC, 196, "Case C conserves exact total diamond count (62+61+63+10=196)");

                            s.succeed();
                        }));
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void returnCarriedSkipsComponentMismatchedSelectedAndOffhandStacks(GameTestHelper c) {
        run(c, s -> {
            // Sub-case 1: Selected hotbar slot 4 and offhand hold custom-named partial diamond stacks.
            // Plain carried diamonds must skip both mismatched stacks, merge into plain slot 0,
            // and place the remainder into the first empty slot in 0..35 (slot 2).
            ServerPlayer p = s.survivorSession("ep-comp-skip", 2).player;
            Component selectedName = Component.literal("Named Selected");
            Component offhandName = Component.literal("Named Offhand");
            ItemStack namedSelected = new ItemStack(Items.DIAMOND, 60);
            namedSelected.set(DataComponents.CUSTOM_NAME, selectedName);
            ItemStack namedOffhand = new ItemStack(Items.DIAMOND, 60);
            namedOffhand.set(DataComponents.CUSTOM_NAME, offhandName);

            p.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 60)); // room 4 (plain)
            p.getInventory().setItem(1, new ItemStack(Items.ENDER_CHEST, 1));
            p.getInventory().setItem(4, namedSelected);
            p.setItemInHand(InteractionHand.OFF_HAND, namedOffhand);
            p.getInventory().setSelectedSlot(4);

            c.assertValueEqual(EnderPouch.open(p, false), EnderPouch.OpenResult.OPENED,
                "Open pouch for component-mismatch skip test");
            p.containerMenu.setCarried(new ItemStack(Items.DIAMOND, 9));
            p.closeContainer();

            c.assertTrue(p.containerMenu.getCarried().isEmpty(), "Cursor cleared after closing pouch");
            ItemStack afterSelected = p.getInventory().getItem(4);
            c.assertTrue(afterSelected.is(Items.DIAMOND) && afterSelected.getCount() == 60
                && selectedName.equals(afterSelected.get(DataComponents.CUSTOM_NAME)),
                "Component-mismatched selected hotbar stack untouched (count and custom name)");
            ItemStack afterOffhand = p.getItemInHand(InteractionHand.OFF_HAND);
            c.assertTrue(afterOffhand.is(Items.DIAMOND) && afterOffhand.getCount() == 60
                && offhandName.equals(afterOffhand.get(DataComponents.CUSTOM_NAME)),
                "Component-mismatched offhand stack untouched (count and custom name)");
            ItemStack afterSlot0 = p.getInventory().getItem(0);
            c.assertTrue(afterSlot0.is(Items.DIAMOND) && afterSlot0.getCount() == 64
                && afterSlot0.get(DataComponents.CUSTOM_NAME) == null,
                "Plain carried diamonds merge into matching plain partial stack in slot 0 (+4 -> 64)");
            ItemStack afterSlot2 = p.getInventory().getItem(2);
            c.assertTrue(afterSlot2.is(Items.DIAMOND) && afterSlot2.getCount() == 5
                && afterSlot2.get(DataComponents.CUSTOM_NAME) == null,
                "Remainder placed into first empty slot in 0..35 (slot 2 -> 5 plain diamonds)");
            int total1 = afterSlot0.getCount() + afterSlot2.getCount()
                + afterSelected.getCount() + afterOffhand.getCount()
                + p.containerMenu.getCarried().getCount();
            c.assertValueEqual(total1, 189, "Exact diamond conservation with component mismatch (60+60+60+9=189)");

            // Sub-case 2: Full 0..35 with component-mismatched selected stack and EMPTY offhand.
            // Plain carried diamonds skip the named selected stack, fill plain slot 0,
            // never auto-fill empty offhand, and drop exact overflow safely.
            ServerPlayer fullP = s.survivorSession("ep-comp-full", 6).player;
            Component heirloomName = Component.literal("Heirloom");
            ItemStack heirloom = new ItemStack(Items.DIAMOND, 50);
            heirloom.set(DataComponents.CUSTOM_NAME, heirloomName);
            for (int i = 0; i < 36; i++) {
                fullP.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            fullP.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 62)); // room 2 (plain)
            fullP.getInventory().setItem(1, new ItemStack(Items.ENDER_CHEST, 1));
            fullP.getInventory().setItem(4, heirloom);
            fullP.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            fullP.getInventory().setSelectedSlot(4);

            c.assertValueEqual(EnderPouch.open(fullP, false), EnderPouch.OpenResult.OPENED,
                "Open pouch for component-mismatch full overflow test");
            AABB box = fullP.getBoundingBox().inflate(4.0);
            Set<UUID> beforeDrops = new LinkedHashSet<>();
            fullP.level().getEntitiesOfClass(ItemEntity.class, box).forEach(e -> beforeDrops.add(e.getUUID()));
            fullP.containerMenu.setCarried(new ItemStack(Items.DIAMOND, 5));
            fullP.closeContainer();

            c.assertTrue(fullP.containerMenu.getCarried().isEmpty(), "Full overflow cursor cleared on close");
            ItemStack afterHeirloom = fullP.getInventory().getItem(4);
            c.assertTrue(afterHeirloom.is(Items.DIAMOND) && afterHeirloom.getCount() == 50
                && heirloomName.equals(afterHeirloom.get(DataComponents.CUSTOM_NAME)),
                "Named selected stack untouched during full overflow");
            c.assertTrue(fullP.getItemInHand(InteractionHand.OFF_HAND).isEmpty(),
                "Empty offhand never auto-filled during component-mismatch overflow");
            ItemStack afterFullSlot0 = fullP.getInventory().getItem(0);
            c.assertTrue(afterFullSlot0.is(Items.DIAMOND) && afterFullSlot0.getCount() == 64
                && afterFullSlot0.get(DataComponents.CUSTOM_NAME) == null,
                "Plain slot 0 filled to 64 before dropping overflow");
            List<ItemEntity> newDrops = fullP.level().getEntitiesOfClass(ItemEntity.class, box,
                e -> !beforeDrops.contains(e.getUUID()));
            int droppedPlainDiamonds = newDrops.stream()
                .filter(e -> e.getItem().is(Items.DIAMOND)
                    && e.getItem().get(DataComponents.CUSTOM_NAME) == null)
                .mapToInt(e -> e.getItem().getCount()).sum();
            int totalDroppedDiamonds = newDrops.stream()
                .filter(e -> e.getItem().is(Items.DIAMOND))
                .mapToInt(e -> e.getItem().getCount()).sum();
            newDrops.forEach(ItemEntity::discard);
            c.assertValueEqual(droppedPlainDiamonds, 3,
                "Exact 3 plain overflow diamonds dropped safely");
            c.assertValueEqual(totalDroppedDiamonds, 3,
                "No unexpected renamed diamond drops created");
            int total2 = afterFullSlot0.getCount() + afterHeirloom.getCount()
                + fullP.containerMenu.getCarried().getCount() + totalDroppedDiamonds;
            c.assertValueEqual(total2, 117, "Exact overflow diamond conservation (62+50+5=117)");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void fatalDamageSettlesCarriedCursorCleanlyForBothKeepInventorySettings(GameTestHelper c) {
        run(c, s -> {
            var rules = c.getLevel().getGameRules();
            boolean prevKeepInventory = Boolean.TRUE.equals(rules.get(GameRules.KEEP_INVENTORY));
            s.onClose(() -> rules.set(GameRules.KEEP_INVENTORY, prevKeepInventory, s.server));

            // Case 1: keepInventory = false -> cursor-carried diamonds drop cleanly in world, never stranded in dead inventory.
            rules.set(GameRules.KEEP_INVENTORY, false, s.server);
            NativeSessionFixture.Joined first = s.survivorSession("ep-fatal-drop", 2);
            ServerPlayer p1 = first.player;
            p1.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
            p1.getInventory().setItem(1, new ItemStack(Items.DIAMOND, 7));
            c.assertValueEqual(EnderPouch.open(p1, false), EnderPouch.OpenResult.OPENED, "Open pouch for fatal keepInv=false");
            EnderPouch.Handler m1 = (EnderPouch.Handler) p1.containerMenu;
            m1.clicked(55, 0, ContainerInput.PICKUP, p1); // Withdraw real 7 diamonds from slot 1 onto cursor.
            c.assertTrue(m1.getCarried().is(Items.DIAMOND) && m1.getCarried().getCount() == 7,
                "Case 1 cursor holds real 7 diamonds before lethal hit");

            Set<UUID> beforeDrops1 = new LinkedHashSet<>();
            c.getLevel().getEntitiesOfClass(ItemEntity.class, s.area()).forEach(e -> beforeDrops1.add(e.getUUID()));
            p1.setPermanentlyInvulnerable(false);
            boolean killed1 = p1.hurtServer(p1.level(), p1.level().damageSources().generic(), 100.0F);
            c.assertTrue(killed1 && !p1.isAlive(), "Case 1 player killed by actual lethal damage");

            s.later(2, () -> {
                c.assertTrue(p1.containerMenu.getCarried().isEmpty(), "Case 1 cursor empty after fatal closure");
                int deadInvDiamonds = 0;
                for (int i = 0; i < p1.getInventory().getContainerSize(); i++) {
                    ItemStack st = p1.getInventory().getItem(i);
                    if (st.is(Items.DIAMOND)) deadInvDiamonds += st.getCount();
                }
                c.assertValueEqual(deadInvDiamonds, 0, "Case 1 dead player inventory holds zero stranded diamonds");

                List<ItemEntity> drops1 = c.getLevel().getEntitiesOfClass(ItemEntity.class, s.area(),
                    e -> !beforeDrops1.contains(e.getUUID()));
                int droppedDiamonds = drops1.stream().filter(e -> e.getItem().is(Items.DIAMOND))
                    .mapToInt(e -> e.getItem().getCount()).sum();
                c.assertValueEqual(droppedDiamonds, 7, "Case 1 exact 7 cursor diamonds dropped cleanly in world");
                drops1.forEach(ItemEntity::discard);

                ServerPlayer r1 = s.server.getPlayerList().respawn(p1, false, Entity.RemovalReason.KILLED);
                first.player = r1;
                c.assertTrue(r1.containerMenu.getCarried().isEmpty(), "Case 1 respawned cursor empty");
                int respawnDiamonds = 0;
                for (int i = 0; i < r1.getInventory().getContainerSize(); i++) {
                    ItemStack st = r1.getInventory().getItem(i);
                    if (st.is(Items.DIAMOND)) respawnDiamonds += st.getCount();
                }
                c.assertValueEqual(respawnDiamonds, 0, "Case 1 respawned player has zero duped diamonds");

                // Case 2: keepInventory = true -> cursor-carried emeralds return cleanly to inventory across death & respawn.
                rules.set(GameRules.KEEP_INVENTORY, true, s.server);
                NativeSessionFixture.Joined second = s.survivorSession("ep-fatal-keep", 6);
                ServerPlayer p2 = second.player;
                p2.getInventory().setItem(0, new ItemStack(Items.ENDER_CHEST, 1));
                p2.getInventory().setItem(1, new ItemStack(Items.EMERALD, 5));
                c.assertValueEqual(EnderPouch.open(p2, false), EnderPouch.OpenResult.OPENED, "Open pouch for fatal keepInv=true");
                EnderPouch.Handler m2 = (EnderPouch.Handler) p2.containerMenu;
                m2.clicked(55, 0, ContainerInput.PICKUP, p2); // Withdraw real 5 emeralds onto cursor.
                c.assertTrue(m2.getCarried().is(Items.EMERALD) && m2.getCarried().getCount() == 5,
                    "Case 2 cursor holds real 5 emeralds before lethal hit");

                Set<UUID> beforeDrops2 = new LinkedHashSet<>();
                c.getLevel().getEntitiesOfClass(ItemEntity.class, s.area()).forEach(e -> beforeDrops2.add(e.getUUID()));
                p2.setPermanentlyInvulnerable(false);
                boolean killed2 = p2.hurtServer(p2.level(), p2.level().damageSources().generic(), 100.0F);
                c.assertTrue(killed2 && !p2.isAlive(), "Case 2 player killed by actual lethal damage");

                s.later(2, () -> {
                    c.assertTrue(p2.containerMenu.getCarried().isEmpty(), "Case 2 cursor empty after fatal closure");
                    List<ItemEntity> drops2 = c.getLevel().getEntitiesOfClass(ItemEntity.class, s.area(),
                        e -> !beforeDrops2.contains(e.getUUID()));
                    int droppedEmeralds = drops2.stream().filter(e -> e.getItem().is(Items.EMERALD))
                        .mapToInt(e -> e.getItem().getCount()).sum();
                    drops2.forEach(ItemEntity::discard);
                    c.assertValueEqual(droppedEmeralds, 0, "Case 2 keepInventory=true drops zero cursor emeralds");

                    int deadInvEmeralds = 0;
                    for (int i = 0; i < p2.getInventory().getContainerSize(); i++) {
                        ItemStack st = p2.getInventory().getItem(i);
                        if (st.is(Items.EMERALD)) deadInvEmeralds += st.getCount();
                    }
                    c.assertValueEqual(deadInvEmeralds, 5, "Case 2 exact 5 emeralds returned to inventory");

                    ServerPlayer r2 = s.server.getPlayerList().respawn(p2, false, Entity.RemovalReason.KILLED);
                    second.player = r2;
                    c.assertTrue(r2.containerMenu.getCarried().isEmpty(), "Case 2 respawned cursor empty");
                    int respawnEmeralds = 0;
                    for (int i = 0; i < r2.getInventory().getContainerSize(); i++) {
                        ItemStack st = r2.getInventory().getItem(i);
                        if (st.is(Items.EMERALD)) respawnEmeralds += st.getCount();
                    }
                    c.assertValueEqual(respawnEmeralds, 5, "Case 2 respawned player retains exact 5 emeralds with zero dupes");

                    s.succeed();
                });
            });
        });
    }
}
