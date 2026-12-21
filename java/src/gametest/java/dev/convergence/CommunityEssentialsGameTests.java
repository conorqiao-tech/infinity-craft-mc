package dev.convergence;

import com.mojang.authlib.GameProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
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
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.stats.Stats;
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
import net.minecraft.world.level.block.Block;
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
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Real-session GameTests for Community Essentials QoL mechanics and safety invariants. */
public class CommunityEssentialsGameTests {
    private static final String ARENA = "convergence_tests:combat_arena";

    private static NativeSessionFixture.Joined joinSeeded(GameTestHelper c, String name, int x, int z) {
        var joined = new NativeSessionFixture.Joined(c, name, x);
        seedPlayer(c, joined, x, z);
        return joined;
    }

    private static void seedPlayer(GameTestHelper c, NativeSessionFixture.Joined joined, int x, int z) {
        var context = joined.player.connection.getPacketContext();
        context.set(PacketContextImpl.SERVER_INSTANCE, c.getLevel().getServer());
        context.set(PacketContextImpl.REGISTRY_ACCESS, c.getLevel().registryAccess());
        context.set(PacketContextImpl.GAME_PROFILE, joined.player.getGameProfile());
        var feet = c.absolutePos(new BlockPos(x, 2, z));
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    c.getLevel().setBlockAndUpdate(feet.offset(dx, dy, dz),
                        (dy == -1 ? Blocks.STONE : Blocks.AIR).defaultBlockState());
                }
            }
        }
        joined.player.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 0, 0);
        joined.player.closeContainer();
        joined.player.getInventory().clearContent();
        joined.player.setGameMode(GameType.SURVIVAL);
        GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());
        joined.drain();
    }

    private static ServerPlayer reconnectSameProfile(GameTestHelper c, GameProfile profile, int x, int z,
                                                     List<AutoCloseable> cleanup) {
        var server = c.getLevel().getServer();
        var wire = new NativePlayConnection(c.getLevel().registryAccess());
        var player = new ServerPlayer(server, c.getLevel(), profile, CommonListenerCookie.createInitial(profile, false).clientInformation());
        cleanup.add(() -> {
            Throwable err = null;
            if (player.connection != null) {
                try { player.closeContainer(); } catch (Throwable t) { err = t; }
            }
            try { wire.connection.disconnect(Component.literal("Reconnect test finished")); } catch (Throwable t) {
                if (err == null) err = t; else err.addSuppressed(t);
            }
            try { wire.connection.handleDisconnection(); } catch (Throwable t) {
                if (err == null) err = t; else err.addSuppressed(t);
            }
            try { wire.channel.finishAndReleaseAll(); } catch (Throwable t) {
                if (err == null) err = t; else err.addSuppressed(t);
            }
            if (err instanceof RuntimeException re) throw re;
            if (err instanceof Error e) throw e;
            if (err != null) throw new RuntimeException(err);
        });
        try {
            var saved = NbtIo.readCompressed(GameModes.savedPlayerFile(server, profile.id()), NbtAccounter.create(64L * 1024 * 1024));
            player.load(TagValueInput.create(ProblemReporter.DISCARDING, c.getLevel().registryAccess(), saved));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        server.getPlayerList().placeNewPlayer(wire.connection, player, CommonListenerCookie.createInitial(profile, false));
        var context = player.connection.getPacketContext();
        context.set(PacketContextImpl.SERVER_INSTANCE, server);
        context.set(PacketContextImpl.REGISTRY_ACCESS, c.getLevel().registryAccess());
        context.set(PacketContextImpl.GAME_PROFILE, profile);
        var feet = c.absolutePos(new BlockPos(x, 2, z));
        player.setPos(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5);
        player.setNoGravity(true);
        player.setPermanentlyInvulnerable(true);
        player.setGameMode(GameType.SURVIVAL);
        GameModes.state(player).putString("active", GameModes.Mode.SURVIVAL.name());
        wire.drain();
        return player;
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

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    private static InteractionResult useBlock(ServerPlayer player, BlockPos pos) {
        return UseBlockCallback.EVENT.invoker().interact(player, player.level(), InteractionHand.MAIN_HAND, hitAt(pos));
    }

    private static InteractionResult useItemOn(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        return player.gameMode.useItemOn(player, player.level(), player.getItemInHand(hand), hand, hitAt(pos));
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

    private static void placeDoubleDoor(ServerLevel level, BlockPos leftLower, Block doorBlock, Direction facing, boolean powered) {
        BlockPos twinLower = leftLower.relative(facing.getClockWise());
        var leftState = doorBlock.defaultBlockState()
            .setValue(DoorBlock.FACING, facing)
            .setValue(DoorBlock.HINGE, DoorHingeSide.LEFT)
            .setValue(DoorBlock.OPEN, false)
            .setValue(DoorBlock.POWERED, powered);
        var rightState = doorBlock.defaultBlockState()
            .setValue(DoorBlock.FACING, facing)
            .setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT)
            .setValue(DoorBlock.OPEN, false)
            .setValue(DoorBlock.POWERED, powered);
        level.setBlock(leftLower.below(), Blocks.STONE.defaultBlockState(), 3);
        level.setBlock(twinLower.below(), Blocks.STONE.defaultBlockState(), 3);
        level.setBlock(leftLower, leftState.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), 3);
        level.setBlock(leftLower.above(), leftState.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 3);
        level.setBlock(twinLower, rightState.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), 3);
        level.setBlock(twinLower.above(), rightState.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 3);
    }

    private static void placeDoubleChest(ServerLevel level, BlockPos westPos) {
        BlockPos eastPos = westPos.east();
        // Facing SOUTH: RIGHT connects counter-clockwise (EAST), LEFT connects clockwise (WEST).
        level.setBlock(westPos, Blocks.CHEST.defaultBlockState()
            .setValue(ChestBlock.FACING, Direction.SOUTH)
            .setValue(ChestBlock.TYPE, ChestType.RIGHT), 3);
        level.setBlock(eastPos, Blocks.CHEST.defaultBlockState()
            .setValue(ChestBlock.FACING, Direction.SOUTH)
            .setValue(ChestBlock.TYPE, ChestType.LEFT), 3);
    }

    private static void placeFloor(ServerLevel level, BlockPos origin, int size) {
        for (int dx = 0; dx < size; dx++) {
            for (int dz = 0; dz < size; dz++) {
                level.setBlock(origin.offset(dx, 1, dz), Blocks.STONE.defaultBlockState(), 3);
            }
        }
    }

    @GameTest(structure = ARENA) public void cropHarvestReplantsConservesFortuneAndDamagesHoe(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-crop", 10, 10)) {
            var p = session.player;
            var level = c.getLevel();
            var server = level.getServer();
            boolean originalBlockDrops = Boolean.TRUE.equals(level.getGameRules().get(GameRules.BLOCK_DROPS));
            level.getGameRules().set(GameRules.BLOCK_DROPS, true, server);
            try {
            placeFloor(level, c.absolutePos(BlockPos.ZERO), 24);
            var wheatPos = c.absolutePos(new BlockPos(12, 2, 10));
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

            // BLOCK_DROPS = false returns PASS without resetting crop or damaging hoe.
            level.getGameRules().set(GameRules.BLOCK_DROPS, false, server);
            try {
                var guardHoe = new ItemStack(Items.IRON_HOE);
                p.setItemInHand(InteractionHand.MAIN_HAND, guardHoe);
                c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "BLOCK_DROPS=false passes");
                c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), wheat.getMaxAge(), "Crop untouched when BLOCK_DROPS=false");
                c.assertValueEqual(p.getMainHandItem().getDamageValue(), 0, "Hoe undamaged when BLOCK_DROPS=false");
            } finally {
                level.getGameRules().set(GameRules.BLOCK_DROPS, true, server);
            }

            // Commons Wheat Harvest + block-mined stat + same-tick offhand bone meal suppression.
            c.assertValueEqual(CommonsEvents.startWheatHarvest(p), 1, "Start Commons wheat harvest goal");
            int minedBefore = p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT));
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.BONE_MEAL, 4));
            c.assertTrue(useItemOn(p, wheatPos, InteractionHand.MAIN_HAND).consumesAction(), "Real useItemOn harvests mature wheat");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Wheat replanted at age 0");
            c.assertValueEqual(CommonsEvents.wheatHarvested(p), 1, "Commons Wheat Harvest incremented");
            c.assertValueEqual(p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT)), minedBefore + 1, "BLOCK_MINED stat incremented");
            c.assertTrue(countDropped(level, wheatPos, Items.WHEAT) >= 1, "Mature wheat dropped harvest item");
            useItemOn(p, wheatPos, InteractionHand.OFF_HAND);
            c.assertValueEqual(p.getOffhandItem().getCount(), 4, "Same-tick offhand bone meal suppressed");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Replanted wheat not bone-mealed in same tick");
            p.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
            clearEntities(level, wheatPos, 4);

            // A -> unrelated offhand click B -> same-tick bone-meal A still suppressed once -> second click on A allowed.
            var otherPos = c.absolutePos(new BlockPos(12, 2, 11));
            level.setBlock(otherPos, Blocks.OAK_PLANKS.defaultBlockState(), 3);
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.BONE_MEAL, 4));
            c.assertTrue(useItemOn(p, wheatPos, InteractionHand.MAIN_HAND).consumesAction(), "Main-hand wheat harvest for scoped offhand check");
            c.assertValueEqual(
                UseBlockCallback.EVENT.invoker().interact(p, level, InteractionHand.OFF_HAND, hitAt(otherPos)),
                InteractionResult.PASS, "Unrelated offhand click B not swallowed");
            useItemOn(p, wheatPos, InteractionHand.OFF_HAND);
            c.assertValueEqual(p.getOffhandItem().getCount(), 4, "Same-tick bone-meal on A still suppressed after B");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "A remained age 0 after suppressed bone meal");
            useItemOn(p, wheatPos, InteractionHand.OFF_HAND);
            c.assertValueEqual(p.getOffhandItem().getCount(), 3, "Suppression on A is single-use");
            clearEntities(level, wheatPos, 4);

            // Fortune III hoe: unenchanted mature wheat drops at most 4 seeds (max 3 surplus after replant).
            // Observing >= 4 surplus seeds proves a Fortune bonus is active (Fortune I+ can roll >= 4).
            var enchantments = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
            var fortuneHoe = new ItemStack(Items.IRON_HOE);
            fortuneHoe.enchant(enchantments.getOrThrow(Enchantments.FORTUNE), 3);
            p.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
            p.setItemInHand(InteractionHand.MAIN_HAND, fortuneHoe);
            int totalWheat = 0;
            boolean sawFortuneBonus = false;
            int harvests = 0;
            for (int i = 0; i < 25; i++) {
                level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
                c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.SUCCESS_SERVER, "Fortune hoe harvest " + i);
                c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Wheat replanted after Fortune harvest " + i);
                harvests++;
                totalWheat += countDropped(level, wheatPos, Items.WHEAT);
                int surplusSeeds = countDropped(level, wheatPos, Items.WHEAT_SEEDS);
                clearEntities(level, wheatPos, 4);
                if (surplusSeeds >= 4) {
                    sawFortuneBonus = true;
                    break;
                }
            }
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), harvests, "Non-creative hoe takes 1 durability per harvest");
            c.assertValueEqual(totalWheat, harvests, "All Fortune harvests dropped wheat");
            c.assertTrue(sawFortuneBonus, "Observed >= 4 surplus seeds (impossible without Fortune III)");

            // Zero-seed refusal and inventory-seed fallback (deterministic via applyCropHarvest with 0-seed drops).
            p.getInventory().clearContent();
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            var noSeedDrops = List.of(new ItemStack(Items.WHEAT, 1));
            var noSeedResult = CommunityEssentials.applyCropHarvest(p, level, wheatPos,
                wheat.getStateForAge(wheat.getMaxAge()), wheat.getStateForAge(0),
                Items.WHEAT_SEEDS, SoundEvents.CROP_PLANTED, ItemStack.EMPTY, noSeedDrops);
            c.assertValueEqual(noSeedResult, InteractionResult.PASS, "Zero-seed harvest returns PASS");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), wheat.getMaxAge(), "No-seed refusal keeps wheat mature");
            c.assertValueEqual(countDropped(level, wheatPos, Items.WHEAT), 0, "No-seed refusal drops no wheat");
            c.assertValueEqual(countDropped(level, wheatPos, Items.WHEAT_SEEDS), 0, "No-seed refusal conjures no seed");

            p.getInventory().setItem(5, new ItemStack(Items.WHEAT_SEEDS, 1));
            var fallbackResult = CommunityEssentials.applyCropHarvest(p, level, wheatPos,
                wheat.getStateForAge(wheat.getMaxAge()), wheat.getStateForAge(0),
                Items.WHEAT_SEEDS, SoundEvents.CROP_PLANTED, ItemStack.EMPTY, noSeedDrops);
            c.assertValueEqual(fallbackResult, InteractionResult.SUCCESS_SERVER, "Inventory-seed fallback succeeds");
            c.assertTrue(p.getInventory().getItem(5).isEmpty(), "Fallback consumed 1 plain seed from inventory");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Fallback replanted wheat at age 0");
            c.assertValueEqual(countDropped(level, wheatPos, Items.WHEAT), 1, "Fallback popped wheat drop");
            c.assertValueEqual(countDropped(level, wheatPos, Items.WHEAT_SEEDS), 0, "Fallback conjured no extra seed");
            p.getInventory().clearContent();
            clearEntities(level, wheatPos, 4);

            // Carrots, grown torchflower block pass-through, nether wart, cocoa facing.
            var carrotPos = c.absolutePos(new BlockPos(13, 2, 10));
            var carrots = (CropBlock) Blocks.CARROTS;
            level.setBlock(carrotPos.below(), Blocks.FARMLAND.defaultBlockState(), 3);
            level.setBlock(carrotPos, carrots.getStateForAge(carrots.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, carrotPos), InteractionResult.SUCCESS_SERVER, "Mature carrots harvest and replant");
            c.assertValueEqual(carrots.getAge(level.getBlockState(carrotPos)), 0, "Carrots reset to age 0");
            c.assertTrue(countDropped(level, carrotPos, Items.CARROT) >= 1, "Mature carrots dropped surplus carrots");
            clearEntities(level, carrotPos, 4);

            level.setBlock(carrotPos, Blocks.TORCHFLOWER.defaultBlockState(), 3);
            c.assertValueEqual(useBlock(p, carrotPos), InteractionResult.PASS, "Grown torchflower block passes through");
            c.assertTrue(level.getBlockState(carrotPos).is(Blocks.TORCHFLOWER), "Torchflower untouched");

            var wartPos = c.absolutePos(new BlockPos(14, 2, 10));
            level.setBlock(wartPos.below(), Blocks.SOUL_SAND.defaultBlockState(), 3);
            level.setBlock(wartPos, Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, NetherWartBlock.MAX_AGE), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHER_WART, 2));
            c.assertValueEqual(useBlock(p, wartPos), InteractionResult.SUCCESS_SERVER, "Holding matching wart harvests mature wart");
            c.assertValueEqual(level.getBlockState(wartPos).getValue(NetherWartBlock.AGE), 0, "Nether wart reset to age 0");
            c.assertTrue(countDropped(level, wartPos, Items.NETHER_WART) >= 1, "Nether wart dropped surplus wart");
            clearEntities(level, wartPos, 4);

            var cocoaPos = c.absolutePos(new BlockPos(15, 3, 10));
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

            // Creative replants without damaging hoe or requiring seeds; mode mismatch still blocked.
            c.assertValueEqual(runCommand(p, "qol harvest on"), 1, "Re-enable harvest toggle");
            p.setGameMode(GameType.CREATIVE);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WOODEN_HOE));
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.SUCCESS_SERVER, "Creative harvests without needing seed");
            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), 0, "Creative replanted at age 0");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), 0, "Creative hoe takes no durability damage");
            clearEntities(level, wheatPos, 4);

            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Mode mismatch blocked even in Creative game type");
            clearEntities(level, wheatPos, 4);
            } finally {
                level.getGameRules().set(GameRules.BLOCK_DROPS, originalBlockDrops, server);
            }
        }
        c.succeed();
    }

    @GameTest(structure = ARENA) public void doubleDoorSyncsAllFourFacingsAndRespectsPoweredIronAndSneak(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-doors", 12, 12); var observer = joinSeeded(c, "ce-door-obs", 14, 12)) {
            var p = session.player;
            var level = c.getLevel();
            placeFloor(level, c.absolutePos(BlockPos.ZERO), 32);

            // Verify all 4 facings using real gameMode.useItemOn() on both hands.
            BlockPos[] origins = {
                c.absolutePos(new BlockPos(12, 2, 15)),
                c.absolutePos(new BlockPos(18, 2, 15)),
                c.absolutePos(new BlockPos(12, 2, 21)),
                c.absolutePos(new BlockPos(18, 2, 21))
            };
            Direction[] facings = { Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST };
            for (int i = 0; i < facings.length; i++) {
                Direction facing = facings[i];
                BlockPos leftLower = origins[i];
                BlockPos twinLower = leftLower.relative(facing.getClockWise());
                placeFloor(level, leftLower.offset(-2, -2, -2), 5);
                placeDoubleDoor(level, leftLower, Blocks.OAK_DOOR, facing, false);
                var obsFeet = leftLower.relative(facing.getOpposite(), 2);
                observer.player.connection.teleport(obsFeet.getX() + 0.5, obsFeet.getY(), obsFeet.getZ() + 0.5, 0, 0);
                var actorFeet = leftLower.relative(facing.getOpposite(), 1);
                p.connection.teleport(actorFeet.getX() + 0.5, actorFeet.getY(), actorFeet.getZ() + 0.5, 0, 0);
                capturePackets(session);
                capturePackets(observer);

                // Offhand does not trigger double-door sync (twin stays closed).
                useItemOn(p, leftLower, InteractionHand.OFF_HAND);
                c.assertFalse(level.getBlockState(twinLower).getValue(DoorBlock.OPEN), "Offhand does not sync twin for " + facing);

                // Reset and test main-hand open (lower half) -> both halves of both doors + 1 sound.
                placeDoubleDoor(level, leftLower, Blocks.OAK_DOOR, facing, false);
                capturePackets(observer);
                c.assertTrue(useItemOn(p, leftLower, InteractionHand.MAIN_HAND).consumesAction(), "Open double door " + facing);
                var openPackets = capturePackets(observer);
                c.assertTrue(level.getBlockState(leftLower).getValue(DoorBlock.OPEN), facing + " left lower opened");
                c.assertTrue(level.getBlockState(leftLower.above()).getValue(DoorBlock.OPEN), facing + " left upper opened");
                c.assertTrue(level.getBlockState(twinLower).getValue(DoorBlock.OPEN), facing + " twin lower opened");
                c.assertTrue(level.getBlockState(twinLower.above()).getValue(DoorBlock.OPEN), facing + " twin upper opened");
                c.assertValueEqual(doorSoundCount(openPackets), 1, facing + " exactly one open sound");

                // Click upper half of twin -> closes both halves of both doors + 1 sound.
                c.assertTrue(useItemOn(p, twinLower.above(), InteractionHand.MAIN_HAND).consumesAction(), "Close double door " + facing);
                var closePackets = capturePackets(observer);
                c.assertFalse(level.getBlockState(leftLower).getValue(DoorBlock.OPEN), facing + " left lower closed");
                c.assertFalse(level.getBlockState(leftLower.above()).getValue(DoorBlock.OPEN), facing + " left upper closed");
                c.assertFalse(level.getBlockState(twinLower).getValue(DoorBlock.OPEN), facing + " twin lower closed");
                c.assertFalse(level.getBlockState(twinLower.above()).getValue(DoorBlock.OPEN), facing + " twin upper closed");
                c.assertValueEqual(doorSoundCount(closePackets), 1, facing + " exactly one close sound");
            }

            // Sneaking with empty hands toggles only single door.
            BlockPos testDoor = origins[0];
            BlockPos testTwin = testDoor.east();
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
            p.setShiftKeyDown(true);
            c.assertValueEqual(useBlock(p, testDoor), InteractionResult.PASS, "Sneak-click bypasses double-door sync");
            p.setShiftKeyDown(false);
            c.assertFalse(level.getBlockState(testTwin).getValue(DoorBlock.OPEN), "Sneak-click leaves twin closed");

            // Holding navigator passes through.
            p.setItemInHand(InteractionHand.MAIN_HAND, ServerMenu.navigator(p));
            c.assertValueEqual(useBlock(p, testDoor), InteractionResult.PASS, "Navigator passes through door");
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

            // Powered and unpowered iron double doors stay redstone-only (inside arena bounds).
            var ironLeft = c.absolutePos(new BlockPos(24, 2, 15));
            placeDoubleDoor(level, ironLeft, Blocks.IRON_DOOR, Direction.NORTH, false);
            c.assertValueEqual(useBlock(p, ironLeft), InteractionResult.PASS, "Unpowered iron double door stays redstone-only");
            placeDoubleDoor(level, ironLeft, Blocks.IRON_DOOR, Direction.NORTH, true);
            c.assertValueEqual(useBlock(p, ironLeft), InteractionResult.PASS, "Powered iron double door stays redstone-only");
            c.assertFalse(level.getBlockState(ironLeft).getValue(DoorBlock.OPEN), "Iron door remains closed");

            // Disabled toggle passes through.
            c.assertValueEqual(runCommand(p, "qol doors off"), 1, "Disable doors toggle");
            c.assertValueEqual(useBlock(p, testDoor), InteractionResult.PASS, "Disabled door toggle passes through");
        }
        c.succeed();
    }

    @GameTest(structure = ARENA) public void sortAndSortChestConserveComponentsAndProtectSpecialContainers(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-sort", 10, 10); var observer = joinSeeded(c, "ce-sort-obs", 12, 10)) {
            var p = session.player;
            var level = c.getLevel();
            var inv = p.getInventory();
            placeFloor(level, c.absolutePos(BlockPos.ZERO), 30);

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

            // Oversized stack in player main inventory refused without clamping.
            var oversized = new ItemStack(Items.DIAMOND, 1);
            oversized.setCount(65);
            inv.setItem(20, oversized);
            c.assertValueEqual(runCommand(p, "sort"), 0, "Oversized player stack refuses /sort");
            c.assertValueEqual(inv.getItem(20).getCount(), 65, "Oversized player stack not clamped");
            inv.setItem(20, ItemStack.EMPTY);

            // Double chest sort via real /sort chest raycast.
            var chestPos = c.absolutePos(new BlockPos(10, 3, 12));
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

            // Every special container below is placed within 3.2 blocks (< 4.5 reach) so refusals prove the guard itself.
            // Oversized stack in container refused without clamping.
            var oversizedChestPos = c.absolutePos(new BlockPos(11, 2, 8));
            level.setBlock(oversizedChestPos, Blocks.CHEST.defaultBlockState(), 3);
            var oversizedChest = (ChestBlockEntity) level.getBlockEntity(oversizedChestPos);
            oversizedChest.setItem(0, new ItemStack(Items.COAL, 1));
            oversizedChest.getItem(0).setCount(65);
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, oversizedChestPos), 0, "Oversized chest stack refused");
            c.assertValueEqual(oversizedChest.getItem(0).getCount(), 65, "Oversized chest stack not clamped");

            // Occupied-open chest refused while another player has it open.
            var openPos = c.absolutePos(new BlockPos(9, 2, 8));
            level.setBlock(openPos, Blocks.CHEST.defaultBlockState(), 3);
            var openChest = (ChestBlockEntity) level.getBlockEntity(openPos);
            openChest.setItem(2, new ItemStack(Items.STICK, 4));
            observer.player.openMenu(openChest);
            try {
                c.assertValueEqual(CommunityEssentials.sortContainerAt(p, openPos), 0, "Occupied open chest refused");
            } finally {
                observer.player.closeContainer();
            }

            // Unopened loot-table chest refused without generating loot.
            var lootPos = c.absolutePos(new BlockPos(8, 2, 10));
            level.setBlock(lootPos, Blocks.CHEST.defaultBlockState(), 3);
            var lootChest = (ChestBlockEntity) level.getBlockEntity(lootPos);
            lootChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, lootPos), 0, "Unopened loot chest refused");
            c.assertValueEqual(lootChest.getLootTable(), BuiltInLootTables.SIMPLE_DUNGEON, "Loot table preserved untouched");

            // Blocked double chest refused from both halves.
            var blockedDoubleWest = c.absolutePos(new BlockPos(12, 2, 10));
            placeDoubleChest(level, blockedDoubleWest);
            level.setBlock(blockedDoubleWest.above(), Blocks.STONE.defaultBlockState(), 3);
            var blockedHalf = (ChestBlockEntity) level.getBlockEntity(blockedDoubleWest);
            blockedHalf.setItem(1, new ItemStack(Items.BONE, 3));
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, blockedDoubleWest), 0, "Blocked double chest refused");
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, blockedDoubleWest.east()), 0, "Blocked double chest refused from clear half");

            // Half-locked double chest within reach refused even when targeting the unlocked half.
            var halfLockedWest = c.absolutePos(new BlockPos(10, 2, 13));
            placeDoubleChest(level, halfLockedWest);
            var eastHalf = (ChestBlockEntity) level.getBlockEntity(halfLockedWest.east());
            lockChest(eastHalf, Items.TRIPWIRE_HOOK);
            eastHalf.setItem(0, new ItemStack(Items.DIAMOND, 2));
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, halfLockedWest), 0, "Half-locked double chest refused from unlocked side");
            c.assertTrue(eastHalf.getItem(0).is(Items.DIAMOND), "Half-locked double chest untouched");

            // Barrel sort.
            var barrelPos = c.absolutePos(new BlockPos(12, 2, 12));
            level.setBlock(barrelPos, Blocks.BARREL.defaultBlockState(), 3);
            var barrel = (BarrelBlockEntity) level.getBlockEntity(barrelPos);
            barrel.setItem(3, new ItemStack(Items.STICK, 10));
            barrel.setItem(9, new ItemStack(Items.BONE, 5));
            barrel.setItem(20, new ItemStack(Items.STICK, 12));
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, barrelPos), 1, "Barrel sort succeeds");
            c.assertTrue(barrel.getItem(0).is(Items.BONE) && barrel.getItem(0).getCount() == 5, "Barrel bone first");
            c.assertTrue(barrel.getItem(1).is(Items.STICK) && barrel.getItem(1).getCount() == 22, "Barrel sticks merged");

            // Single locked chest within reach refuses sorting and stays untouched.
            var lockedPos = c.absolutePos(new BlockPos(8, 2, 12));
            level.setBlock(lockedPos, Blocks.CHEST.defaultBlockState(), 3);
            var lockedChest = (ChestBlockEntity) level.getBlockEntity(lockedPos);
            lockChest(lockedChest, Items.TRIPWIRE_HOOK);
            lockedChest.setItem(5, new ItemStack(Items.DIAMOND, 2));
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, lockedPos), 0, "Locked chest sort refused");
            c.assertTrue(lockedChest.getItem(5).is(Items.DIAMOND), "Locked chest contents untouched");
        }
        c.succeed();
    }

    @GameTest(structure = ARENA) public void quickStackPartialFirstLosDedupAndSafety(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-qstack", 10, 10); var observer = joinSeeded(c, "ce-qs-obs", 10, 8)) {
            var p = session.player;
            var level = c.getLevel();
            var inv = p.getInventory();
            placeFloor(level, c.absolutePos(BlockPos.ZERO), 32);

            // Partial-stack-first across 2 chests: A closer (60 cobble + empty), B farther visible (60 cobble + empty).
            var chestAPos = c.absolutePos(new BlockPos(12, 2, 9));
            level.setBlock(chestAPos, Blocks.CHEST.defaultBlockState(), 3);
            var chestA = (ChestBlockEntity) level.getBlockEntity(chestAPos);
            chestA.setItem(0, new ItemStack(Items.COBBLESTONE, 60));

            var chestBPos = c.absolutePos(new BlockPos(13, 2, 11));
            level.setBlock(chestBPos, Blocks.CHEST.defaultBlockState(), 3);
            var chestB = (ChestBlockEntity) level.getBlockEntity(chestBPos);
            chestB.setItem(0, new ItemStack(Items.COBBLESTONE, 60));

            // Double chest north holding navigator (must stay!) AND depositable COAL (10) to prove double-chest dedup.
            var doublePos = c.absolutePos(new BlockPos(10, 2, 7));
            placeDoubleChest(level, doublePos);
            var doubleChest = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(doublePos), level, doublePos, false);
            var nav = ServerMenu.navigator(p);
            doubleChest.setItem(0, nav.copy());
            doubleChest.setItem(1, new ItemStack(Items.COAL, 10));

            // Barrel holding OAK_LOG (4).
            var barrelPos = c.absolutePos(new BlockPos(7, 2, 10));
            level.setBlock(barrelPos, Blocks.BARREL.defaultBlockState(), 3);
            var barrel = (BarrelBlockEntity) level.getBlockEntity(barrelPos);
            barrel.setItem(0, new ItemStack(Items.OAK_LOG, 4));

            // Locked chest within 6 blocks holding DIAMOND (1).
            var lockedPos = c.absolutePos(new BlockPos(8, 2, 12));
            level.setBlock(lockedPos, Blocks.CHEST.defaultBlockState(), 3);
            var locked = (ChestBlockEntity) level.getBlockEntity(lockedPos);
            lockChest(locked, Items.TRIPWIRE_HOOK);
            locked.setItem(0, new ItemStack(Items.DIAMOND, 1));

            // Hidden chest within 4 blocks behind solid stone wall holding IRON_INGOT (1).
            var hiddenPos = c.absolutePos(new BlockPos(10, 2, 14));
            level.setBlock(hiddenPos, Blocks.CHEST.defaultBlockState(), 3);
            var hidden = (ChestBlockEntity) level.getBlockEntity(hiddenPos);
            hidden.setItem(0, new ItemStack(Items.IRON_INGOT, 1));
            for (int y = 2; y <= 4; y++) {
                for (int dx = -1; dx <= 1; dx++) {
                    level.setBlock(c.absolutePos(new BlockPos(10 + dx, y, 12)), Blocks.STONE.defaultBlockState(), 3);
                }
            }

            // Occupied-open chest holding SAND (1).
            var openPos = c.absolutePos(new BlockPos(9, 2, 8));
            level.setBlock(openPos, Blocks.CHEST.defaultBlockState(), 3);
            var openChest = (ChestBlockEntity) level.getBlockEntity(openPos);
            openChest.setItem(0, new ItemStack(Items.SAND, 1));
            observer.player.openMenu(openChest);

            // Far chest (>6 blocks away, still inside 48x64x48 arena) holding GOLD_INGOT (1).
            var farPos = c.absolutePos(new BlockPos(19, 2, 10));
            level.setBlock(farPos, Blocks.CHEST.defaultBlockState(), 3);
            var farChest = (ChestBlockEntity) level.getBlockEntity(farPos);
            farChest.setItem(0, new ItemStack(Items.GOLD_INGOT, 1));

            // Unopened loot chest (must retain loot table untouched).
            var lootPos = c.absolutePos(new BlockPos(8, 2, 9));
            level.setBlock(lootPos, Blocks.CHEST.defaultBlockState(), 3);
            var lootChest = (ChestBlockEntity) level.getBlockEntity(lootPos);
            lootChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);

            // Oversized chest holding REDSTONE (65) — must be skipped safely!
            var oversizedPos = c.absolutePos(new BlockPos(12, 2, 8));
            level.setBlock(oversizedPos, Blocks.CHEST.defaultBlockState(), 3);
            var oversizedChest = (ChestBlockEntity) level.getBlockEntity(oversizedPos);
            oversizedChest.setItem(0, new ItemStack(Items.REDSTONE, 1));
            oversizedChest.getItem(0).setCount(65);

            // Player items: hotbar, offhand, and navigator must NEVER move.
            inv.setItem(0, new ItemStack(Items.COBBLESTONE, 16));
            inv.setItem(8, nav.copy());
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.OAK_LOG, 5));
            inv.setItem(9, new ItemStack(Items.COBBLESTONE, 16));
            inv.setItem(10, new ItemStack(Items.OAK_LOG, 10));
            inv.setItem(11, new ItemStack(Items.DIAMOND, 3));
            inv.setItem(12, new ItemStack(Items.IRON_INGOT, 5));
            inv.setItem(13, new ItemStack(Items.DIRT, 12));
            inv.setItem(14, new ItemStack(Items.SAND, 4));
            inv.setItem(15, nav.copy());
            inv.setItem(16, new ItemStack(Items.GOLD_INGOT, 2));
            inv.setItem(17, new ItemStack(Items.REDSTONE, 3));
            inv.setItem(18, new ItemStack(Items.COAL, 12));

            var before = new ArrayList<ItemStack>();
            for (int i = 0; i < 36; i++) before.add(inv.getItem(i).copy());
            before.add(p.getOffhandItem().copy());
            for (var cont : List.of(chestA, chestB, doubleChest, barrel, locked, hidden, openChest, farChest, oversizedChest)) {
                for (int i = 0; i < cont.getContainerSize(); i++) before.add(cont.getItem(i).copy());
            }

            try {
                int moved = runCommand(p, "quickstack");
                c.assertValueEqual(moved, 38, "Moved exactly 16 cobble + 10 oak logs + 12 coal into deduplicated double chest");
            } finally {
                observer.player.closeContainer();
            }

            var after = new ArrayList<ItemStack>();
            for (int i = 0; i < 36; i++) after.add(inv.getItem(i).copy());
            after.add(p.getOffhandItem().copy());
            for (var cont : List.of(chestA, chestB, doubleChest, barrel, locked, hidden, openChest, farChest, oversizedChest)) {
                for (int i = 0; i < cont.getContainerSize(); i++) after.add(cont.getItem(i).copy());
            }

            c.assertTrue(CommunityEssentials.sameMultiset(before, after), "Total multiset strictly conserved");
            c.assertValueEqual(chestA.getItem(0).getCount(), 64, "Pass 1 topped up Chest A partial stack to 64");
            c.assertValueEqual(chestB.getItem(0).getCount(), 64, "Pass 1 topped up Chest B partial stack before filling A empty slot");
            c.assertTrue(chestA.getItem(1).is(Items.COBBLESTONE) && chestA.getItem(1).getCount() == 8, "Pass 2 placed remainder 8 into Chest A empty slot");
            c.assertValueEqual(barrel.getItem(0).getCount(), 14, "Barrel oak logs merged to 14");
            c.assertValueEqual(inv.getItem(0).getCount(), 16, "Hotbar cobble untouched");
            c.assertTrue(ServerMenu.isNavigator(inv.getItem(8)), "Hotbar navigator untouched");
            c.assertTrue(ServerMenu.isNavigator(inv.getItem(15)), "Main-inventory navigator untouched");
            c.assertValueEqual(p.getOffhandItem().getCount(), 5, "Offhand oak logs untouched");
            c.assertValueEqual(inv.getItem(11).getCount(), 3, "Locked chest skipped");
            c.assertValueEqual(inv.getItem(12).getCount(), 5, "Hidden chest behind wall skipped (LOS)");
            c.assertValueEqual(inv.getItem(13).getCount(), 12, "Unmatched dirt stayed");
            c.assertValueEqual(inv.getItem(14).getCount(), 4, "Occupied-open chest skipped");
            c.assertValueEqual(inv.getItem(16).getCount(), 2, "Far chest skipped");
            c.assertValueEqual(inv.getItem(17).getCount(), 3, "Oversized chest skipped");
            c.assertValueEqual(oversizedChest.getItem(0).getCount(), 65, "Oversized chest stack untouched");
            c.assertTrue(inv.getItem(18).isEmpty(), "Coal deposited into double chest");
            c.assertValueEqual(doubleChest.getItem(1).getCount(), 22, "Double chest deduplicated coal deposit (10 + 12)");
            c.assertValueEqual(lootChest.getLootTable(), BuiltInLootTables.SIMPLE_DUNGEON, "Loot table still assigned after /quickstack");
        }
        c.succeed();
    }

    @GameTest(structure = ARENA) public void deathCoordsPrivacyModeScopedShareAndReconnectCooldown(GameTestHelper c) {
        var extraCleanup = new ArrayList<AutoCloseable>();
        Throwable primaryError = null;
        try (var s1 = joinSeeded(c, "ce-death1", 10, 10);
             var s2 = joinSeeded(c, "ce-death2", 14, 10);
             var s3 = joinSeeded(c, "ce-hub3", 18, 10)) {
            var p1 = s1.player;
            var p2 = s2.player;
            var p3 = s3.player;
            GameModes.state(p3).putString("active", GameModes.Mode.HUB.name());
            capturePackets(s1);
            capturePackets(s2);
            capturePackets(s3);

            // Death notification is private to p1.
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(p1, p1.damageSources().generic());
            c.assertTrue(chatMessages(capturePackets(s1)).stream().anyMatch(m -> m.contains("Last death saved privately")), "Dying player notified");
            c.assertTrue(chatMessages(capturePackets(s2)).isEmpty(), "Same-mode peer got zero death messages");
            c.assertTrue(chatMessages(capturePackets(s3)).isEmpty(), "Other-mode peer got zero death messages");

            var savedPos = p1.blockPosition();
            var reloaded = reloadDisk(p1);
            var death = CommunityEssentials.lastDeath(reloaded);
            c.assertTrue(death != null && death.x() == savedPos.getX() && death.y() == savedPos.getY() && death.z() == savedPos.getZ(),
                "Last death persisted to disk");

            c.assertValueEqual(runCommand(p1, "coords death"), 1, "p1 reads own death coords");
            c.assertTrue(chatMessages(capturePackets(s1)).stream().anyMatch(m -> m.contains("0 blocks away")), "Distance shown");
            c.assertValueEqual(runCommand(p2, "coords death"), 0, "p2 sees no death");

            // Scaled portal target math for negative coordinates.
            p1.setPos(-1.5, 64.0, -9.5);
            c.assertValueEqual(runCommand(p1, "coords"), 1, "/coords succeeds");
            c.assertTrue(chatMessages(capturePackets(s1)).stream().anyMatch(m ->
                m.contains("(-2, 64, -10)") && m.contains("Scaled Nether target: (-1, 64, -2)")),
                "Negative portal target uses floorDiv");

            // /coords and /coords share refused in MINIGAMES and ADVENTURE.
            GameModes.state(p1).putString("active", GameModes.Mode.MINIGAMES.name());
            c.assertValueEqual(runCommand(p1, "coords"), 0, "MINIGAMES blocks /coords");
            c.assertValueEqual(runCommand(p1, "coords share"), 0, "MINIGAMES blocks /coords share");
            GameModes.state(p1).putString("active", GameModes.Mode.ADVENTURE.name());
            c.assertValueEqual(runCommand(p1, "coords"), 0, "ADVENTURE blocks /coords");
            c.assertValueEqual(runCommand(p1, "coords share"), 0, "ADVENTURE blocks /coords share");
            GameModes.state(p1).putString("active", GameModes.Mode.SURVIVAL.name());

            // /coords share respects public-chat mute.
            var community = CommunityServer.get(c.getLevel().getServer());
            community.data.mutedUntil.put(p1.getStringUUID(), System.currentTimeMillis() + 60_000L);
            try {
                c.assertValueEqual(runCommand(p1, "coords share"), 0, "Muted player cannot share coords");
            } finally {
                community.data.mutedUntil.remove(p1.getStringUUID());
            }

            // /coords share scopes strictly to same GameModes mode (p2 yes, p3 HUB no).
            capturePackets(s1);
            capturePackets(s2);
            capturePackets(s3);
            c.assertValueEqual(runCommand(p1, "coords share"), 1, "First share succeeds");
            c.assertTrue(chatMessages(capturePackets(s1)).stream().anyMatch(m -> m.contains("[Coords]")), "Sender sees share");
            c.assertTrue(chatMessages(capturePackets(s2)).stream().anyMatch(m -> m.contains("[Coords]")), "Same-mode peer sees share");
            c.assertTrue(chatMessages(capturePackets(s3)).isEmpty(), "HUB player does NOT see Survival coord share");
            c.assertValueEqual(runCommand(p1, "coords share"), 0, "Immediate repeat share rate-limited");

            // /qol toggles default ON and persist OFF.
            c.assertValueEqual(runCommand(p1, "qol harvest off"), 1, "Set harvest off");
            c.assertValueEqual(runCommand(p1, "qol doors off"), 1, "Set doors off");
            c.assertValueEqual(runCommand(p1, "qol death_coords off"), 1, "Set death_coords off");
            var toggledDisk = reloadDisk(p1);
            c.assertFalse(CommunityEssentials.toggleEnabled(toggledDisk, CommunityEssentials.TOGGLE_HARVEST), "harvest OFF persisted");
            c.assertFalse(CommunityEssentials.toggleEnabled(toggledDisk, CommunityEssentials.TOGGLE_DOORS), "doors OFF persisted");
            c.assertFalse(CommunityEssentials.toggleEnabled(toggledDisk, CommunityEssentials.TOGGLE_DEATH_COORDS), "death_coords OFF persisted");

            // With death_coords OFF, death still saves silently.
            capturePackets(s1);
            p1.setPos(10.5, 65.0, 12.5);
            CommunityEssentials.recordDeath(p1);
            c.assertTrue(chatMessages(capturePackets(s1)).isEmpty(), "Silent death when toggle OFF");
            c.assertValueEqual(CommunityEssentials.lastDeath(p1).x(), 10, "Death coords still saved silently");

            // Disconnect + immediate reconnect: stale death callback ignored AND share cooldown persists.
            var p1Profile = p1.getGameProfile();
            var beforeReconnectDeath = CommunityEssentials.lastDeath(reloadDisk(p1));
            c.assertTrue(beforeReconnectDeath != null && beforeReconnectDeath.x() == 10, "Non-null death saved before reconnect test");
            s1.close();
            p1.setPos(99.5, 70.0, 99.5);
            CommunityEssentials.recordDeath(p1);
            c.assertValueEqual(CommunityEssentials.setToggle(p1, CommunityEssentials.TOGGLE_HARVEST, true), 0, "Stale setToggle ignored");
            var reconnected = reconnectSameProfile(c, p1Profile, 10, 10, extraCleanup);
            // Also verify stale callback fired AFTER replacement joined cannot overwrite replacement.
            CommunityEssentials.recordDeath(p1);
            c.assertValueEqual(CommunityEssentials.setToggle(p1, CommunityEssentials.TOGGLE_HARVEST, true), 0, "Stale setToggle after reconnect ignored");
            var afterStale = CommunityEssentials.lastDeath(reconnected);
            c.assertTrue(beforeReconnectDeath.equals(afterStale), "Stale death callback never overwrote replacement: " + afterStale);
            c.assertTrue(beforeReconnectDeath.equals(CommunityEssentials.lastDeath(reloadDisk(reconnected))), "Disk save also uncorrupted by stale callback");
            c.assertValueEqual(runCommand(reconnected, "coords share"), 0, "Reconnect within cooldown cannot bypass /coords share limit");

            // Future-format state is preserved untouched.
            var future = new CompoundTag();
            future.putInt("format", 99);
            future.putString("extra", "keep-me");
            GameModes.state(reconnected).put(CommunityEssentials.STATE_KEY, future);
            var snapshot = GameModes.state(reconnected).copy();
            c.assertValueEqual(CommunityEssentials.setToggle(reconnected, CommunityEssentials.TOGGLE_HARVEST, true), 0, "Future format refused");
            c.assertValueEqual(GameModes.state(reconnected), snapshot, "Future format preserved intact");
        } catch (Throwable error) {
            primaryError = error;
            throw error;
        } finally {
            Throwable cleanupError = null;
            for (var closer : extraCleanup) {
                try {
                    closer.close();
                } catch (Throwable error) {
                    if (cleanupError == null) cleanupError = error;
                    else cleanupError.addSuppressed(error);
                }
            }
            if (cleanupError != null) {
                if (primaryError != null) {
                    primaryError.addSuppressed(cleanupError);
                } else {
                    if (cleanupError instanceof RuntimeException re) throw re;
                    if (cleanupError instanceof Error err) throw err;
                    throw new RuntimeException(cleanupError);
                }
            }
        }
        c.succeed();
    }

    @GameTest(structure = ARENA) public void safetyGuardsBlockHubMinigamesAdventureSpectatorCursorAndTransitions(GameTestHelper c) {
        try (var session = joinSeeded(c, "ce-guards", 10, 10)) {
            var p = session.player;
            var level = c.getLevel();
            placeFloor(level, c.absolutePos(BlockPos.ZERO), 20);
            var wheatPos = c.absolutePos(new BlockPos(12, 2, 12));
            var wheat = (CropBlock) Blocks.WHEAT;
            level.setBlock(wheatPos.below(), Blocks.FARMLAND.defaultBlockState(), 3);
            level.setBlock(wheatPos, wheat.getStateForAge(wheat.getMaxAge()), 3);

            var doorPos = c.absolutePos(new BlockPos(14, 2, 12));
            placeDoubleDoor(level, doorPos, Blocks.OAK_DOOR, Direction.NORTH, false);

            var chestPos = c.absolutePos(new BlockPos(11, 2, 10));
            level.setBlock(chestPos, Blocks.CHEST.defaultBlockState(), 3);
            var chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 1));
            p.getInventory().setItem(9, new ItemStack(Items.COBBLESTONE, 8));

            // 1. HUB and MINIGAMES modes
            GameModes.state(p).putString("active", GameModes.Mode.HUB.name());
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "HUB blocks crop harvest");
            c.assertValueEqual(useBlock(p, doorPos), InteractionResult.PASS, "HUB blocks double door");
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "HUB blocks /sort");
            c.assertValueEqual(CommunityEssentials.sortContainerAt(p, chestPos), 0, "HUB blocks /sort chest");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "HUB blocks /quickstack");

            GameModes.state(p).putString("active", GameModes.Mode.MINIGAMES.name());
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "MINIGAMES blocks crop harvest");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "MINIGAMES blocks /quickstack");

            // 2. ADVENTURE and SPECTATOR game types
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.setGameMode(GameType.ADVENTURE);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "ADVENTURE blocks crop harvest");
            c.assertValueEqual(useBlock(p, doorPos), InteractionResult.PASS, "ADVENTURE blocks double door");
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "ADVENTURE blocks /sort");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "ADVENTURE blocks /quickstack");

            p.setGameMode(GameType.SPECTATOR);
            c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "SPECTATOR blocks crop harvest");
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "SPECTATOR blocks /sort");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "SPECTATOR blocks /quickstack");

            // 3. Open container screen and held cursor item
            p.setGameMode(GameType.SURVIVAL);
            p.openMenu(new SimpleMenuProvider((sync, inv, who) ->
                new ChestMenu(MenuType.GENERIC_9x3, sync, inv, new SimpleContainer(27), 3), Component.literal("Test")));
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Open container blocks /sort");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Open container blocks /quickstack");
            p.closeContainer();

            p.containerMenu.setCarried(new ItemStack(Items.STONE, 1));
            c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Held cursor blocks /sort");
            c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Held cursor blocks /quickstack");
            p.containerMenu.setCarried(ItemStack.EMPTY);

            // 4. TRANSITIONS, PENDING mode switch, and OPERATOR_TRANSFERS
            GameModes.TRANSITIONS.add(p.getUUID());
            try {
                c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Transition blocks crop harvest");
                c.assertValueEqual(useBlock(p, doorPos), InteractionResult.PASS, "Transition blocks double door");
                c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Transition blocks /sort");
                c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Transition blocks /quickstack");
            } finally {
                GameModes.TRANSITIONS.remove(p.getUUID());
            }

            GameModes.PENDING.put(p.getUUID(),
                new GameModes.Switch(GameModes.Mode.CREATIVE, null, CommunityServer.Place.of(p), level.getServer().getTickCount() + 60));
            try {
                c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Pending switch blocks crop harvest");
                c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Pending switch blocks /sort");
                c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Pending switch blocks /quickstack");
            } finally {
                GameModes.PENDING.remove(p.getUUID());
            }

            GameModes.OPERATOR_TRANSFERS.put(p.getUUID(), new GameModes.OperatorTransfer(GameModes.Mode.SURVIVAL, new CompoundTag()));
            try {
                c.assertValueEqual(useBlock(p, wheatPos), InteractionResult.PASS, "Operator transfer blocks crop harvest");
                c.assertValueEqual(CommunityEssentials.sortInventory(p), 0, "Operator transfer blocks /sort");
                c.assertValueEqual(CommunityEssentials.quickStack(p), 0, "Operator transfer blocks /quickstack");
            } finally {
                GameModes.OPERATOR_TRANSFERS.remove(p.getUUID());
            }

            c.assertValueEqual(wheat.getAge(level.getBlockState(wheatPos)), wheat.getMaxAge(), "Wheat untouched by blocked attempts");
            c.assertFalse(level.getBlockState(doorPos).getValue(DoorBlock.OPEN), "Door untouched by blocked attempts");
            c.assertValueEqual(p.getInventory().getItem(9).getCount(), 8, "Inventory untouched by blocked attempts");
            c.assertValueEqual(chest.getItem(0).getCount(), 1, "Chest untouched by blocked attempts");
        }
        c.succeed();
    }
}
