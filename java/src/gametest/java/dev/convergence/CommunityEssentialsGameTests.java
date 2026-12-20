package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.fabric.impl.networking.context.PacketContextImpl;
import net.minecraft.advancements.predicates.DataComponentMatchers;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.LockCode;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Real-session GameTests for Community Essentials QoL mechanics and safety invariants. */
public class CommunityEssentialsGameTests {
    private static NativeSessionFixture.Joined joinSeeded(GameTestHelper c, String name, int x) {
        var joined = new NativeSessionFixture.Joined(c, name, x);
        var context = joined.player.connection.getPacketContext();
        context.set(PacketContextImpl.SERVER_INSTANCE, c.getLevel().getServer());
        context.set(PacketContextImpl.REGISTRY_ACCESS, c.getLevel().registryAccess());
        context.set(PacketContextImpl.GAME_PROFILE, joined.player.getGameProfile());
        joined.player.closeContainer();
        joined.player.getInventory().clearContent();
        joined.player.setGameMode(GameType.SURVIVAL);
        GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());
        joined.drain();
        return joined;
    }

    private static List<Packet<?>> capturePackets(NativeSessionFixture.Joined joined) {
        var out = new ArrayList<Packet<?>>();
        for (Packet<?> packet : joined.wire.drain()) {
            flatten(packet, out);
        }
        return out;
    }

    private static void flatten(Packet<?> packet, List<Packet<?>> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> flatten(sub, out));
        } else {
            out.add(packet);
        }
    }

    private static List<String> chatMessages(List<Packet<?>> packets) {
        var out = new ArrayList<String>();
        for (Packet<?> packet : packets) {
            if (packet instanceof ClientboundSystemChatPacket chat && !chat.overlay()) {
                out.add(chat.content().getString());
            }
        }
        return out;
    }

    private static int doorSoundCount(List<Packet<?>> packets) {
        int count = 0;
        for (Packet<?> packet : packets) {
            if (packet instanceof ClientboundSoundPacket sound
                && sound.getSound().value().location().getPath().contains("door")) {
                count++;
            }
        }
        return count;
    }

    private static int runCommand(ServerPlayer player, String command) {
        var server = player.level().getServer();
        var results = new int[1];
        var source = player.createCommandSourceStack().withCallback((success, value) -> results[0] = value);
        server.getCommands().performPrefixedCommand(source, command);
        return results[0];
    }

    private static InteractionResult useBlock(ServerPlayer player, BlockPos pos) {
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
        return UseBlockCallback.EVENT.invoker().interact(player, player.level(), InteractionHand.MAIN_HAND, hit);
    }

    private static void clearEntities(ServerLevel level, BlockPos center, int radius) {
        for (var entity : level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(radius))) {
            entity.discard();
        }
    }

    private static int countDropped(ServerLevel level, BlockPos center, Item item) {
        return level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(2),
            entity -> entity.getItem().is(item)).stream().mapToInt(entity -> entity.getItem().getCount()).sum();
    }

    private static void lockChest(ChestBlockEntity chest, Item keyItem) {
        var lock = new LockCode(new ItemPredicate(
            Optional.of(HolderSet.direct(keyItem.builtInRegistryHolder())),
            MinMaxBounds.Ints.ANY, DataComponentMatchers.ANY));
        chest.applyComponents(DataComponentMap.builder().set(DataComponents.LOCK, lock).build(), DataComponentPatch.EMPTY);
    }

    private static ServerPlayer reloadDisk(ServerPlayer p) {
        try {
            var saved = NbtIo.readCompressed(GameModes.savedPlayerFile(p.level().getServer(), p.getUUID()),
                NbtAccounter.create(64L * 1024 * 1024));
            var fresh = new ServerPlayer(p.level().getServer(), p.level(), p.getGameProfile(), p.clientInformation());
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, p.registryAccess(), saved));
            return fresh;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void placeDoubleDoor(ServerLevel level, BlockPos leftLower, net.minecraft.world.level.block.Block doorBlock) {
        BlockPos rightLower = leftLower.east();
        var leftState = doorBlock.defaultBlockState()
            .setValue(DoorBlock.FACING, Direction.NORTH)
            .setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
            .setValue(DoorBlock.OPEN, false);
        var rightState = doorBlock.defaultBlockState()
            .setValue(DoorBlock.FACING, Direction.NORTH)
            .setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT)
            .setValue(DoorBlock.OPEN, false);
        level.setBlock(leftLower.below(), Blocks.STONE.defaultBlockState(), 3);
        level.setBlock(rightLower.below(), Blocks.STONE.defaultBlockState(), 3);
        level.setBlock(leftLower, leftState.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), 3);
        level.setBlock(leftLower.above(), leftState.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 3);
        level.setBlock(rightLower, rightState.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), 3);
        level.setBlock(rightLower.above(), rightState.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 3);
    }

    private static void placeDoubleChest(ServerLevel level, BlockPos leftPos) {
        BlockPos rightPos = leftPos.east();
        // Facing SOUTH: RIGHT connects counter-clockwise (EAST), LEFT connects clockwise (WEST).
        level.setBlock(leftPos, Blocks.CHEST.defaultBlockState()
            .setValue(ChestBlock.FACING, Direction.SOUTH)
            .setValue(ChestBlock.TYPE, ChestType.RIGHT), 3);
        level.setBlock(rightPos, Blocks.CHEST.defaultBlockState()
            .setValue(ChestBlock.FACING, Direction.SOUTH)
            .setValue(ChestBlock.TYPE, ChestType.LEFT), 3);
    }

    @GameTest public void cropHarvestReplantsConservesFortuneAndDamagesHoe(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-crop", 2)) {
            var p = session.player;
            var level = c.getLevel();
            var wheatPos = c.absolutePos(new BlockPos(4, 2, 4));
            var wheat = (CropBlock) Blocks.WHEAT;
            level.setBlock(wheatPos.below(), Blocks.FARMLAND.defaultBlockState(), 3);
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge() - 1), 3);
            clearEntities(level, wheatPos, 4);

            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Immature wheat passes");

            // Mature wheat with bone meal passes.
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.BONE_MEAL));
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Bone meal passes through");

            // Custom item and ServerMenu navigator pass through.
            p.setItemInHand(InteractionHand.MAIN_HAND, ServerMenu.navigator(p));
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Navigator item passes through");
            p.setItemInHand(InteractionHand.MAIN_HAND, Convergence.ITEMS.get("convergence:hoe").getDefaultInstance());
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Custom convergence item passes through");

            // Sneaking passes through.
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setShiftKeyDown(true);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Sneak-click passes through");
            p.setShiftKeyDown(false);

            // Empty hand harvests mature wheat and replants at age 0.
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.SUCCESS_SERVER, "Empty hand harvests mature wheat");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Wheat replanted at age 0");
            c.assertTrue(countDropped(level, wheatPos, Items.WHEAT) >= 1, "Mature wheat dropped harvest item");
            clearEntities(level, wheatPos, 4);

            // Fortune III hoe harvests, damages hoe by 1, and produces drops.
            var enchantments = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
            var fortuneHoe = new ItemStack(Items.IRON_HOE);
            fortuneHoe.enchant(enchantments.getOrThrow(Enchantments.FORTUNE), 3);
            int beforeDamage = fortuneHoe.getDamageValue();
            p.setItemInHand(InteractionHand.MAIN_HAND, fortuneHoe);
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.SUCCESS_SERVER, "Fortune hoe harvests mature wheat");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), beforeDamage + 1, "Non-creative hoe takes 1 durability damage");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Wheat replanted after hoe harvest");
            clearEntities(level, wheatPos, 4);

            // Carrots (seed == crop item) replant at age 0 and drop surplus carrots.
            var carrotPos = c.absolutePos(new BlockPos(5, 2, 4));
            var carrots = (CropBlock) Blocks.CARROTS;
            level.setBlock(carrotPos.below(), Blocks.FARMLAND.defaultBlockState(), 3);
            level.setBlock(carrotPos, carrots.getStateForAge(carrots.getMaxAge()), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            c.assertValueEqual(useBlock(p, carrotPos), InteractionResult.SUCCESS_SERVER, "Mature carrots harvest and replant");
            c.assertValueEqual(carrots.getAge(level.getBlockState(carrotPos)), 0, "Carrots reset to age 0");
            c.assertTrue(countDropped(level, carrotPos, Items.CARROT) >= 1, "Mature carrots dropped surplus carrots");
            clearEntities(level, carrotPos, 4);

            // Fully grown torchflower is a flower block (not CropBlock) and passes through untouched.
            level.setBlock(carrotPos, Blocks.TORCHFLOWER.defaultBlockState(), 3);
            c.assertValueEqual(useBlock(p, carrotPos), InteractionResult.PASS, "Grown torchflower block passes through");
            c.assertTrue(level.getBlockState(carrotPos).is(Blocks.TORCHFLOWER), "Torchflower untouched");

            // Nether wart replants at age 0.
            var wartPos = c.absolutePos(new BlockPos(6, 2, 4));
            level.setBlock(wartPos.below(), Blocks.SOUL_SAND.defaultBlockState(), 3);
            level.setBlock(wartPos, Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, NetherWartBlock.MAX_AGE), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHER_WART, 2));
            c.assertValueEqual(useBlock(p, wartPos), InteractionResult.SUCCESS_SERVER, "Holding matching wart harvests mature wart");
            c.assertValueEqual(level.getBlockState(wartPos).getValue(NetherWartBlock.AGE), 0, "Nether wart reset to age 0");
            c.assertTrue(countDropped(level, wartPos, Items.NETHER_WART) >= 1, "Nether wart dropped surplus wart");
            clearEntities(level, wartPos, 4);

            // Cocoa preserves facing direction.
            var cocoaPos = c.absolutePos(new BlockPos(7, 3, 4));
            level.setBlock(cocoaPos.east(), Blocks.JUNGLE_LOG.defaultBlockState(), 3);
            level.setBlock(cocoaPos, Blocks.COCOA.defaultBlockState()
                .setValue(CocoaBlock.FACING, Direction.EAST)
                .setValue(CocoaBlock.AGE, CocoaBlock.MAX_AGE), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            c.assertValueEqual(useBlock(p, cocoaPos), InteractionResult.SUCCESS_SERVER, "Mature cocoa harvests");
            c.assertValueEqual(level.getBlockState(cocoaPos).getValue(CocoaBlock.AGE), 0, "Cocoa reset to age 0");
            c.assertValueEqual(level.getBlockState(cocoaPos).getValue(CocoaBlock.FACING), Direction.EAST, "Cocoa facing preserved");
            c.assertValueEqual(countDropped(level, cocoaPos, Items.COCOA_BEANS), 2, "Mature cocoa drops 3 - 1 replant = 2 beans");
            clearEntities(level, cocoaPos, 4);

            // Toggle OFF disables harvesting.
            c.assertValueEqual(runCommand(p, "qol harvest off"), 1, "Disable harvest toggle");
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Disabled toggle passes through");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), wheat.getMaxAge(), "Crop remains mature when disabled");

            // Creative replants without damaging hoe or requiring seeds.
            c.assertValueEqual(runCommand(p, "qol harvest on"), 1, "Re-enable harvest toggle");
            p.setGameMode(GameType.CREATIVE);
            var freshHoe = new ItemStack(Items.WOODEN_HOE);
            p.setItemInHand(InteractionHand.MAIN_HAND, freshHoe);
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.SUCCESS_SERVER, "Creative harvests without needing seed");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Creative replanted at age 0");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), 0, "Creative hoe takes no durability damage");
            clearEntities(level, wheatPos, 4);

            // Mode mismatch intentionally blocked even in Creative game type.
            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Mode mismatch blocked even in Creative game type");
            clearEntities(level, wheatPos, 4);
        }
        c.succeed();
    }

    @GameTest public void doubleDoorSyncsBothHalvesWithOneSoundAndRespectsIronAndSneak(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-doors", 2); var observer = joinSeeded(c, "ce-door-obs", 5)) {
            var p = session.player;
            var level = c.getLevel();
            var leftLower = c.absolutePos(new BlockPos(4, 2, 5));
            var rightLower = leftLower.east();
            placeDoubleDoor(level, leftLower, Blocks.OAK_DOOR);
            capturePackets(session);
            capturePackets(observer);

            // Clicking lower left opens both halves of both doors with exactly one door sound.
            c.assertValueEqual(useBlock(p, leftLower), InteractionResult.SUCCESS_SERVER, "Double door sync succeeds");
            var openPackets = capturePackets(observer);
            c.assertTrue(level.getBlockState(leftLower).getValue(DoorBlock.OPEN), "Left lower opened");
            c.assertTrue(level.getBlockState(leftLower.above()).getValue(DoorBlock.OPEN), "Left upper opened");
            c.assertTrue(level.getBlockState(rightLower).getValue(DoorBlock.OPEN), "Right lower opened");
            c.assertTrue(level.getBlockState(rightLower.above()).getValue(DoorBlock.OPEN), "Right upper opened");
            c.assertValueEqual(doorSoundCount(openPackets), 1, "Exactly one door sound emitted on open");

            // Clicking upper right closes both halves of both doors with one sound.
            c.assertValueEqual(useBlock(p, rightLower.above()), InteractionResult.SUCCESS_SERVER, "Clicking upper twin closes pair");
            var closePackets = capturePackets(observer);
            c.assertFalse(level.getBlockState(leftLower).getValue(DoorBlock.OPEN), "Left lower closed");
            c.assertFalse(level.getBlockState(leftLower.above()).getValue(DoorBlock.OPEN), "Left upper closed");
            c.assertFalse(level.getBlockState(rightLower).getValue(DoorBlock.OPEN), "Right lower closed");
            c.assertFalse(level.getBlockState(rightLower.above()).getValue(DoorBlock.OPEN), "Right upper closed");
            c.assertValueEqual(doorSoundCount(closePackets), 1, "Exactly one door sound emitted on close");

            // Sneaking passes through for single-door vanilla behavior.
            p.setShiftKeyDown(true);
            c.assertValueEqual(useBlock(p, leftLower), InteractionResult.PASS, "Sneak-click bypasses double-door sync");
            p.setShiftKeyDown(false);

            // Holding navigator passes through.
            p.setItemInHand(InteractionHand.MAIN_HAND, ServerMenu.navigator(p));
            c.assertValueEqual(useBlock(p, leftLower), InteractionResult.PASS, "Navigator passes through door");
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

            // Iron doors remain redstone-only.
            var ironLeft = c.absolutePos(new BlockPos(8, 2, 5));
            placeDoubleDoor(level, ironLeft, Blocks.IRON_DOOR);
            c.assertValueEqual(useBlock(p, ironLeft), InteractionResult.PASS, "Iron double door stays redstone-only");
            c.assertFalse(level.getBlockState(ironLeft).getValue(DoorBlock.OPEN), "Iron door remains closed");

            // Disabled toggle passes through.
            c.assertValueEqual(runCommand(p, "qol doors off"), 1, "Disable doors toggle");
            c.assertValueEqual(useBlock(p, leftLower), InteractionResult.PASS, "Disabled door toggle passes through");
        }
        c.succeed();
    }

    @GameTest public void sortAndSortChestConserveComponentsAndPreserveHotbar(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-sort", 2)) {
            var p = session.player;
            var level = c.getLevel();
            var inv = p.getInventory();

            // Hotbar, armor, offhand must never move.
            var hotbar0 = new ItemStack(Items.DIRT, 7);
            var nav = ServerMenu.navigator(p);
            var helmet = new ItemStack(Items.IRON_HELMET);
            var offhand = new ItemStack(Items.SHIELD);
            inv.setItem(0, hotbar0.copy());
            inv.setItem(8, nav.copy());
            p.setItemSlot(EquipmentSlot.HEAD, helmet.copy());
            p.setItemSlot(EquipmentSlot.OFFHAND, offhand.copy());

            // Scrambled main inventory 9..35 with partial stacks, named item, and damaged tools.
            var namedPick = new ItemStack(Items.IRON_PICKAXE);
            namedPick.set(DataComponents.CUSTOM_NAME, Component.literal("Lucky Pick"));
            var damagedPick = new ItemStack(Items.IRON_PICKAXE);
            damagedPick.setDamageValue(50);
            var cleanPick = new ItemStack(Items.IRON_PICKAXE);
            inv.setItem(9, new ItemStack(Items.WHEAT, 20));
            inv.setItem(10, namedPick.copy());
            inv.setItem(11, new ItemStack(Items.APPLE, 30));
            inv.setItem(12, new ItemStack(Items.WHEAT, 50));
            inv.setItem(13, damagedPick.copy());
            inv.setItem(14, cleanPick.copy());
            inv.setItem(15, new ItemStack(Items.APPLE, 40));

            var beforeMain = new ArrayList<ItemStack>();
            for (int i = 9; i < 36; i++) beforeMain.add(inv.getItem(i).copy());

            c.assertValueEqual(runCommand(p, "sort"), 1, "/sort succeeds");
            var afterMain = new ArrayList<ItemStack>();
            for (int i = 9; i < 36; i++) afterMain.add(inv.getItem(i).copy());

            c.assertTrue(CommunityEssentials.sameMultiset(beforeMain, afterMain), "/sort conserves exact item multiset");
            c.assertTrue(ItemStack.matches(inv.getItem(0), hotbar0), "Hotbar slot 0 untouched");
            c.assertTrue(ItemStack.matches(inv.getItem(8), nav), "Hotbar slot 8 navigator untouched");
            c.assertTrue(ItemStack.matches(p.getItemBySlot(EquipmentSlot.HEAD), helmet), "Armor untouched");
            c.assertTrue(ItemStack.matches(p.getItemBySlot(EquipmentSlot.OFFHAND), offhand), "Offhand untouched");
            c.assertTrue(inv.getItem(9).is(Items.APPLE) && inv.getItem(9).getCount() == 64, "Merged full apple stack first");
            c.assertTrue(inv.getItem(10).is(Items.APPLE) && inv.getItem(10).getCount() == 6, "Remainder apple stack second");
            c.assertTrue(inv.getItem(11).is(Items.IRON_PICKAXE), "Pickaxes grouped alphabetically");
            c.assertTrue(inv.getItem(12).is(Items.IRON_PICKAXE), "Second pickaxe distinct");
            c.assertTrue(inv.getItem(13).is(Items.IRON_PICKAXE), "Third pickaxe distinct");
            c.assertTrue(inv.getItem(14).is(Items.WHEAT) && inv.getItem(14).getCount() == 64, "Merged wheat full stack");
            c.assertTrue(inv.getItem(15).is(Items.WHEAT) && inv.getItem(15).getCount() == 6, "Remainder wheat stack");

            // Double chest sort via real /sort chest raycast.
            var chestPos = c.absolutePos(new BlockPos(2, 3, 4));
            placeDoubleChest(level, chestPos);
            var chestContainer = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(chestPos), level, chestPos, false);
            c.assertTrue(chestContainer != null && chestContainer.getContainerSize() == 54, "Double chest resolved");
            chestContainer.setItem(0, new ItemStack(Items.COBBLESTONE, 20));
            chestContainer.setItem(30, new ItemStack(Items.APPLE, 10));
            chestContainer.setItem(50, new ItemStack(Items.COBBLESTONE, 50));
            chestContainer.setItem(52, new ItemStack(Items.APPLE, 15));
            var beforeChest = new ArrayList<ItemStack>();
            for (int i = 0; i < 54; i++) beforeChest.add(chestContainer.getItem(i).copy());

            p.setYRot(0.0F);
            p.setXRot(0.0F);
            c.assertValueEqual(runCommand(p, "sort chest"), 1, "/sort chest raycasts and sorts double chest");
            var afterChest = new ArrayList<ItemStack>();
            for (int i = 0; i < 54; i++) afterChest.add(chestContainer.getItem(i).copy());
            c.assertTrue(CommunityEssentials.sameMultiset(beforeChest, afterChest), "Double chest multiset conserved");
            c.assertTrue(chestContainer.getItem(0).is(Items.APPLE) && chestContainer.getItem(0).getCount() == 25, "Double chest merged apples first");
            c.assertTrue(chestContainer.getItem(1).is(Items.COBBLESTONE) && chestContainer.getItem(1).getCount() == 64, "Double chest merged cobble 64");
            c.assertTrue(chestContainer.getItem(2).is(Items.COBBLESTONE) && chestContainer.getItem(2).getCount() == 6, "Double chest remainder cobble 6");

            // Barrel sort.
            var barrelPos = c.absolutePos(new BlockPos(5, 2, 4));
            level.setBlock(barrelPos, Blocks.BARREL.defaultBlockState(), 3);
            var barrel = (BarrelBlockEntity) level.getBlockEntity(barrelPos);
            barrel.setItem(3, new ItemStack(Items.STICK, 10));
            barrel.setItem(9, new ItemStack(Items.BONE, 5));
            barrel.setItem(20, new ItemStack(Items.STICK, 12));
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, barrelPos), 1, "Barrel sort succeeds");
            c.assertTrue(barrel.getItem(0).is(Items.BONE) && barrel.getItem(0).getCount() == 5, "Barrel bone first");
            c.assertTrue(barrel.getItem(1).is(Items.STICK) && barrel.getItem(1).getCount() == 22, "Barrel sticks merged");

            // Locked chest refuses sorting and stays untouched.
            var lockedPos = c.absolutePos(new BlockPos(6, 2, 4));
            level.setBlock(lockedPos, Blocks.CHEST.defaultBlockState(), 3);
            var lockedChest = (ChestBlockEntity) level.getBlockEntity(lockedPos);
            lockChest(lockedChest, Items.TRIPWIRE_HOOK);
            lockedChest.setItem(5, new ItemStack(Items.DIAMOND, 2));
            lockedChest.setItem(1, new ItemStack(Items.COAL, 3));
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, lockedPos), 0, "Locked chest sort refused");
            c.assertTrue(lockedChest.getItem(5).is(Items.DIAMOND), "Locked chest contents untouched");
        }
        c.succeed();
    }

    @GameTest public void quickStackDepositsOnlyMatchingMainSlotsDeduplicatesAndSkipsLocked(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-qstack", 2)) {
            var p = session.player;
            var level = c.getLevel();
            var inv = p.getInventory();

            // Double chest within 6 blocks holding COBBLESTONE (60) + RECOVERY_COMPASS (to verify navigator never moves!).
            var doublePos = c.absolutePos(new BlockPos(4, 2, 2));
            placeDoubleChest(level, doublePos);
            var doubleChest = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(doublePos), level, doublePos, false);
            doubleChest.setItem(0, new ItemStack(Items.COBBLESTONE, 60));
            var nav = ServerMenu.navigator(p);
            doubleChest.setItem(1, nav.copy());

            // Barrel within 6 blocks holding OAK_LOG (4).
            var barrelPos = c.absolutePos(new BlockPos(2, 2, 5));
            level.setBlock(barrelPos, Blocks.BARREL.defaultBlockState(), 3);
            var barrel = (BarrelBlockEntity) level.getBlockEntity(barrelPos);
            barrel.setItem(0, new ItemStack(Items.OAK_LOG, 4));

            // Locked chest within 6 blocks holding DIAMOND (1).
            var lockedPos = c.absolutePos(new BlockPos(0, 2, 2));
            level.setBlock(lockedPos, Blocks.CHEST.defaultBlockState(), 3);
            var locked = (ChestBlockEntity) level.getBlockEntity(lockedPos);
            lockChest(locked, Items.TRIPWIRE_HOOK);
            locked.setItem(0, new ItemStack(Items.DIAMOND, 1));

            // Far chest (>6 blocks away) holding IRON_INGOT (1).
            var farPos = c.absolutePos(new BlockPos(11, 2, 2));
            level.setBlock(farPos, Blocks.CHEST.defaultBlockState(), 3);
            var farChest = (ChestBlockEntity) level.getBlockEntity(farPos);
            farChest.setItem(0, new ItemStack(Items.IRON_INGOT, 1));

            // Player items: hotbar, offhand, and navigator must NEVER move.
            inv.setItem(0, new ItemStack(Items.COBBLESTONE, 16));
            inv.setItem(8, nav.copy());
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.OAK_LOG, 5));
            inv.setItem(9, new ItemStack(Items.COBBLESTONE, 20));
            inv.setItem(10, new ItemStack(Items.OAK_LOG, 10));
            inv.setItem(11, new ItemStack(Items.DIAMOND, 3));
            inv.setItem(12, new ItemStack(Items.IRON_INGOT, 5));
            inv.setItem(13, new ItemStack(Items.DIRT, 12));
            inv.setItem(15, nav.copy());

            var before = new ArrayList<ItemStack>();
            for (int i = 0; i < 36; i++) before.add(inv.getItem(i).copy());
            before.add(p.getOffhandItem().copy());
            for (int i = 0; i < doubleChest.getContainerSize(); i++) before.add(doubleChest.getItem(i).copy());
            for (int i = 0; i < barrel.getContainerSize(); i++) before.add(barrel.getItem(i).copy());
            for (int i = 0; i < locked.getContainerSize(); i++) before.add(locked.getItem(i).copy());
            for (int i = 0; i < farChest.getContainerSize(); i++) before.add(farChest.getItem(i).copy());

            int moved = runCommand(p, "quickstack");
            c.assertValueEqual(moved, 30, "Moved exactly 20 cobble + 10 oak logs");

            var after = new ArrayList<ItemStack>();
            for (int i = 0; i < 36; i++) after.add(inv.getItem(i).copy());
            after.add(p.getOffhandItem().copy());
            for (int i = 0; i < doubleChest.getContainerSize(); i++) after.add(doubleChest.getItem(i).copy());
            for (int i = 0; i < barrel.getContainerSize(); i++) after.add(barrel.getItem(i).copy());
            for (int i = 0; i < locked.getContainerSize(); i++) after.add(locked.getItem(i).copy());
            for (int i = 0; i < farChest.getContainerSize(); i++) after.add(farChest.getItem(i).copy());

            c.assertTrue(CommunityEssentials.sameMultiset(before, after), "Total multiset strictly conserved");
            c.assertValueEqual(inv.getItem(0).getCount(), 16, "Hotbar cobble untouched");
            c.assertTrue(ServerMenu.isNavigator(inv.getItem(8)), "Hotbar navigator untouched");
            c.assertTrue(ServerMenu.isNavigator(inv.getItem(15)), "Main-inventory navigator untouched");
            c.assertValueEqual(p.getOffhandItem().getCount(), 5, "Offhand oak logs untouched");
            c.assertTrue(inv.getItem(9).isEmpty(), "Main cobble deposited");
            c.assertTrue(inv.getItem(10).isEmpty(), "Main oak logs deposited");
            c.assertValueEqual(inv.getItem(11).getCount(), 3, "Diamonds not sent to locked chest");
            c.assertValueEqual(inv.getItem(12).getCount(), 5, "Iron not sent to out-of-range chest");
            c.assertValueEqual(inv.getItem(13).getCount(), 12, "Unmatched dirt stayed in main inventory");
            c.assertValueEqual(doubleChest.getItem(0).getCount(), 64, "Double chest partial cobble topped up to 64");
            c.assertTrue(doubleChest.getItem(2).is(Items.COBBLESTONE) && doubleChest.getItem(2).getCount() == 16, "Remainder cobble placed in empty slot");
            c.assertValueEqual(barrel.getItem(0).getCount(), 14, "Barrel oak logs merged to 14");
            c.assertValueEqual(locked.getItem(0).getCount(), 1, "Locked chest untouched");
            c.assertValueEqual(farChest.getItem(0).getCount(), 1, "Far chest untouched");
        }
        c.succeed();
    }

    @GameTest public void deathCoordsArePrivatePortalCoordsAreExactAndQolTogglesPersist(GameTestHelper c) {
        try (var s1 = joinSeeded(c, "ce-death1", 2); var s2 = joinSeeded(c, "ce-death2", 5)) {
            var p1 = s1.player;
            var p2 = s2.player;
            capturePackets(s1);
            capturePackets(s2);

            // Trigger real AFTER_DEATH callback for p1 in SURVIVAL.
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(p1, p1.damageSources().generic());
            var p1DeathChat = chatMessages(capturePackets(s1));
            var p2DeathChat = chatMessages(capturePackets(s2));
            c.assertTrue(p1DeathChat.stream().anyMatch(m -> m.contains("Last death saved privately")), "Dying player notified privately");
            c.assertTrue(p2DeathChat.isEmpty(), "Other player received zero death-coord messages");

            var savedPos = p1.blockPosition();
            var reloaded = reloadDisk(p1);
            var death = CommunityEssentials.lastDeath(reloaded);
            c.assertTrue(death != null && death.x() == savedPos.getX() && death.y() == savedPos.getY() && death.z() == savedPos.getZ(),
                "Last death persisted to disk");

            // /coords death reports distance privately; p2 has none.
            c.assertValueEqual(runCommand(p1, "coords death"), 1, "p1 reads own death coords");
            var deathReply = chatMessages(capturePackets(s1));
            c.assertTrue(deathReply.stream().anyMatch(m -> m.contains("0 blocks away")), "Distance shown for same dimension");
            c.assertValueEqual(runCommand(p2, "coords death"), 0, "p2 cannot see p1 death coords");
            c.assertTrue(chatMessages(capturePackets(s2)).stream().anyMatch(m -> m.contains("No death location saved")), "p2 sees no death");

            // Exact floorDiv portal math for negative coordinates.
            p1.setPos(-1.5, 64.0, -9.5);
            c.assertValueEqual(runCommand(p1, "coords"), 1, "/coords succeeds");
            var coordMsg = chatMessages(capturePackets(s1));
            c.assertTrue(coordMsg.stream().anyMatch(m -> m.contains("(-2, 64, -10)") && m.contains("Linked Nether portal: (-1, 64, -2)")),
                "Negative portal coords use floorDiv exactly: " + coordMsg);

            // /coords share broadcasts to both players and is rate-limited.
            c.assertValueEqual(runCommand(p1, "coords share"), 1, "First share succeeds");
            c.assertTrue(chatMessages(capturePackets(s1)).stream().anyMatch(m -> m.contains("[Coords]")), "Sender sees broadcast");
            c.assertTrue(chatMessages(capturePackets(s2)).stream().anyMatch(m -> m.contains("[Coords]")), "Other player sees broadcast");
            c.assertValueEqual(runCommand(p1, "coords share"), 0, "Immediate repeat share rate-limited");

            // /qol toggles default ON and persist OFF.
            c.assertTrue(CommunityEssentials.toggleEnabled(p1, CommunityEssentials.TOGGLE_HARVEST), "harvest default ON");
            c.assertTrue(CommunityEssentials.toggleEnabled(p1, CommunityEssentials.TOGGLE_DOORS), "doors default ON");
            c.assertTrue(CommunityEssentials.toggleEnabled(p1, CommunityEssentials.TOGGLE_DEATH_COORDS), "death_coords default ON");
            c.assertValueEqual(runCommand(p1, "qol harvest off"), 1, "Set harvest off");
            c.assertValueEqual(runCommand(p1, "qol doors off"), 1, "Set doors off");
            c.assertValueEqual(runCommand(p1, "qol death_coords off"), 1, "Set death_coords off");
            var toggledDisk = reloadDisk(p1);
            c.assertFalse(CommunityEssentials.toggleEnabled(toggledDisk, CommunityEssentials.TOGGLE_HARVEST), "harvest OFF persisted");
            c.assertFalse(CommunityEssentials.toggleEnabled(toggledDisk, CommunityEssentials.TOGGLE_DOORS), "doors OFF persisted");
            c.assertFalse(CommunityEssentials.toggleEnabled(toggledDisk, CommunityEssentials.TOGGLE_DEATH_COORDS), "death_coords OFF persisted");

            // With death_coords OFF, death still saves silently without sending notice.
            capturePackets(s1);
            p1.setPos(10.5, 65.0, 12.5);
            CommunityEssentials.recordDeath(p1);
            c.assertTrue(chatMessages(capturePackets(s1)).isEmpty(), "No automatic death chat when toggle OFF");
            c.assertValueEqual(CommunityEssentials.lastDeath(p1).x(), 10, "Death coords still persisted silently");

            // Future-format state is preserved untouched.
            var future = new CompoundTag();
            future.putInt("format", 99);
            future.putString("extra", "keep-me");
            GameModes.state(p1).put(CommunityEssentials.STATE_KEY, future);
            var snapshot = GameModes.state(p1).copy();
            c.assertValueEqual(CommunityEssentials.setToggle(p1, CommunityEssentials.TOGGLE_HARVEST, true), 0, "Future format refused");
            c.assertValueEqual(GameModes.state(p1), snapshot, "Future format preserved intact");
        }
        c.succeed();
    }

    @GameTest public void safetyGuardsBlockHubMinigamesAdventureAndTransitions(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-guards", 2)) {
            var p = session.player;
            var level = c.getLevel();
            var wheatPos = c.absolutePos(new BlockPos(4, 2, 4));
            var wheat = (CropBlock) Blocks.WHEAT;
            level.setBlock(wheatPos.below(), Blocks.FARMLAND.defaultBlockState(), 3);
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);

            var doorPos = c.absolutePos(new BlockPos(6, 2, 4));
            placeDoubleDoor(level, doorPos, Blocks.OAK_DOOR);

            var chestPos = c.absolutePos(new BlockPos(3, 2, 2));
            level.setBlock(chestPos, Blocks.CHEST.defaultBlockState(), 3);
            var chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 1));
            p.getInventory().setItem(9, new ItemStack(Items.COBBLESTONE, 8));

            // 1. HUB mode
            GameModes.state(p).putString("active", GameModes.Mode.HUB.name());
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "HUB blocks crop harvest");
            c.assertValueEqual(useBlock(p, doorPos), InteractionResult.PASS, "HUB blocks double door");
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "HUB blocks /sort");
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, chestPos), 0, "HUB blocks /sort chest");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "HUB blocks /quickstack");

            // 2. MINIGAMES mode
            GameModes.state(p).putString("active", GameModes.Mode.MINIGAMES.name());
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "MINIGAMES blocks crop harvest");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "MINIGAMES blocks /quickstack");

            // 3. ADVENTURE game type in Survival world
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.setGameMode(GameType.ADVENTURE);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "ADVENTURE blocks crop harvest");
            c.assertValueEqual(useBlock(p, doorPos), InteractionResult.PASS, "ADVENTURE blocks double door");
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "ADVENTURE blocks /sort");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "ADVENTURE blocks /quickstack");

            // 4. Open container screen blocks inventory commands
            p.setGameMode(GameType.SURVIVAL);
            p.openMenu(new SimpleMenuProvider((sync, inv, who) ->
                new ChestMenu(MenuType.GENERIC_9x3, sync, inv, new SimpleContainer(27), 3), Component.literal("Test")));
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Open container blocks /sort");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Open container blocks /quickstack");
            p.closeContainer();

            // 5. Active transition blocks all interactions
            GameModes.TRANSITIONS.add(p.getUUID());
            try {
                c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Transition blocks crop harvest");
                c.assertValueEqual(useBlock(p, doorPos), InteractionResult.PASS, "Transition blocks double door");
                c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Transition blocks /sort");
                c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Transition blocks /quickstack");
            } finally {
                GameModes.TRANSITIONS.remove(p.getUUID());
            }

            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), wheat.getMaxAge(), "Wheat untouched by blocked attempts");
            c.assertFalse(level.getBlockState(doorPos).getValue(DoorBlock.OPEN), "Door untouched by blocked attempts");
            c.assertValueEqual(p.getInventory().getItem(9).getCount(), 8, "Inventory untouched by blocked attempts");
            c.assertValueEqual(chest.getItem(0).getCount(), 1, "Chest untouched by blocked attempts");
        }
        c.succeed();
    }
}
