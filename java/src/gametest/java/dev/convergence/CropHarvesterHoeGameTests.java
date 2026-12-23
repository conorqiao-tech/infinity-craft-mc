package dev.convergence;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Native connected-session GameTests for CropHarvesterHoe (Scythe Harvest). */
public class CropHarvesterHoeGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 4000L;

    private record TicketLease(ServerLevel level, TicketType type, ChunkPos chunk, int radius) {}
    private record SavedBlock(ServerLevel level, BlockPos pos, BlockState state) {}

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<String, SavedBlock> saved = new LinkedHashMap<>();
        private final List<TicketLease> leases = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final Set<UUID> existingItems = new HashSet<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            for (var e : c.getLevel().getEntitiesOfClass(ItemEntity.class, arenaBounds())) {
                existingItems.add(e.getUUID());
            }
        }

        @Override void start() { body.accept(this); }

        AABB arenaBounds() {
            return new AABB(
                Vec3.atCenterOf(c.absolutePos(new BlockPos(-4, -2, -4))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(18, 12, 18))));
        }

        void leaseChunk(ServerLevel level, BlockPos pos, int radius) {
            ChunkPos chunk = new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4);
            TicketType ticket = new TicketType(++ticketSequence,
                TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
            level.getChunkSource().addTicketWithRadius(ticket, chunk, radius);
            leases.add(new TicketLease(level, ticket, chunk, radius));
        }

        ServerPlayer survivor(String name, int x) {
            var p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.getInventory().clearContent();
            p.setShiftKeyDown(true);
            return p;
        }

        BlockPos set(ServerLevel level, BlockPos pos, BlockState state) {
            BlockPos immutable = pos.immutable();
            String key = level.dimension().identifier() + ":" + immutable.asLong();
            saved.computeIfAbsent(key, k -> new SavedBlock(level, immutable, level.getBlockState(immutable)));
            level.setBlock(immutable, state, Block.UPDATE_CLIENTS);
            return immutable;
        }

        void plantPlot(ServerLevel level, BlockPos center, int radius, Block crop, boolean mature) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    BlockPos pos = center.offset(dx, 0, dz);
                    BlockState soil = crop == Blocks.NETHER_WART
                        ? Blocks.SOUL_SAND.defaultBlockState()
                        : Blocks.FARMLAND.defaultBlockState().setValue(FarmlandBlock.MOISTURE, 7);
                    set(level, pos.below(), soil);
                    BlockState state;
                    if (crop == Blocks.NETHER_WART) {
                        state = Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, mature ? NetherWartBlock.MAX_AGE : 1);
                    } else {
                        CropBlock cb = (CropBlock) crop;
                        state = cb.getStateForAge(mature ? cb.getMaxAge() : cb.getMaxAge() - 1);
                    }
                    set(level, pos, state);
                    // Ensure light level passes canSurvive checks inside indoor test structures.
                    set(level, pos.above(3), Blocks.GLOWSTONE.defaultBlockState());
                }
            }
        }

        void clearDrops(ServerLevel level, AABB box) {
            for (var e : level.getEntitiesOfClass(ItemEntity.class, box, e -> !existingItems.contains(e.getUUID()))) {
                e.discard();
            }
        }

        int countDrops(ServerLevel level, AABB box, Item item) {
            int total = 0;
            for (var e : level.getEntitiesOfClass(ItemEntity.class, box, e -> !existingItems.contains(e.getUUID()) && e.getItem().is(item))) {
                total += e.getItem().getCount();
            }
            return total;
        }

        void onClose(Runnable action) { undo.add(action); }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) { next.run(); return; }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        @Override void cleanup() {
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
                var entries = new ArrayList<>(saved.values());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    var entry = entries.get(i);
                    try {
                        if (entry.level().getChunkSource().getChunkNow(entry.pos().getX() >> 4, entry.pos().getZ() >> 4) != null) {
                            entry.level().setBlock(entry.pos(), entry.state(), QUIET);
                        }
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                clearDrops(c.getLevel(), arenaBounds());
            } finally {
                for (int i = leases.size() - 1; i >= 0; i--) {
                    var lease = leases.get(i);
                    try {
                        lease.level().getChunkSource().removeTicketWithRadius(lease.type(), lease.chunk(), lease.radius());
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                leases.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    private static InteractionResult useMain(ServerPlayer p, BlockPos pos) {
        return UseBlockCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND, hitAt(pos));
    }

    private static InteractionResult useOffhand(ServerPlayer p, BlockPos pos) {
        return UseBlockCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.OFF_HAND, hitAt(pos));
    }

    private static int countCommands(ServerPlayer p, String cmd) {
        int[] result = new int[1];
        var src = p.createCommandSourceStack().withCallback((ok, val) -> result[0] = val);
        p.level().getServer().getCommands().performPrefixedCommand(src, cmd);
        return result[0];
    }

    private static int invCount(ServerPlayer p, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.is(item)) total += st.getCount();
        }
        return total;
    }

    private static int countAge(ServerLevel level, BlockPos center, int radius, Block crop, int targetAge) {
        int count = 0;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                BlockState st = level.getBlockState(center.offset(dx, 0, dz));
                if (!st.is(crop)) continue;
                int age = crop == Blocks.NETHER_WART ? st.getValue(NetherWartBlock.AGE) : ((CropBlock) crop).getAge(st);
                if (age == targetAge) count++;
            }
        }
        return count;
    }

    private static void positionNear(ServerPlayer p, BlockPos center) {
        double px = center.getX() + 0.5;
        double py = center.getY();
        double pz = center.getZ() + 0.5;
        p.setPos(px, py, pz);
    }

    private static List<String> overlays(NativeSessionFixture.Joined joined) {
        List<String> out = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectOverlays(packet, out);
        }
        return out;
    }

    private static void collectOverlays(Packet<?> packet, List<String> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectOverlays(sub, out));
        } else if (packet instanceof ClientboundSystemChatPacket chat && chat.overlay()) {
            out.add(chat.content().getString());
        }
    }

    // -----------------------------------------------------------------------
    // 1. Iron 3x3 & Diamond 5x5 + Fortune + zero-dupe conservation + stats + CommonsEvents
    // -----------------------------------------------------------------------
    @GameTest(maxTicks = 400)
    public void ironAndDiamondHoesHarvestAreaWithFortuneAndStats(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var joined = s.join("scythe-area", 5);
            var p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.getInventory().clearContent();
            p.setShiftKeyDown(true);

            BlockPos center = c.absolutePos(new BlockPos(5, 2, 5));
            s.leaseChunk(level, center, 1);
            s.plantPlot(level, center, 2, Blocks.WHEAT, true);
            positionNear(p, center);
            AABB plotBox = new AABB(center).inflate(4.0, 2.0, 4.0);

            // Start CommonsEvents wheat harvest tracker.
            c.assertValueEqual(CommonsEvents.startWheatHarvest(p), 1, "Wheat harvest tracking starts cleanly");
            int minedBefore = p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT));

            // Iron hoe -> 3x3 (9 harvested, 16 outer untouched).
            ItemStack ironHoe = new ItemStack(Items.IRON_HOE);
            p.setItemInHand(InteractionHand.MAIN_HAND, ironHoe);
            p.getInventory().setItem(10, new ItemStack(Items.WHEAT_SEEDS, 16));
            joined.drain();

            InteractionResult ironRes = useMain(p, center);
            c.assertValueEqual(ironRes, InteractionResult.SUCCESS_SERVER, "Iron hoe sneak+use returns SUCCESS_SERVER");
            c.assertValueEqual(countAge(level, center, 1, Blocks.WHEAT, 0), 9, "Iron hoe replanted 3x3 (9) wheat to age 0");
            c.assertValueEqual(countAge(level, center, 2, Blocks.WHEAT, 7), 16, "Outer 16 wheat remain mature after iron 3x3");
            c.assertValueEqual(p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT)) - minedBefore, 9, "Stats.BLOCK_MINED incremented by 9");
            c.assertValueEqual(ironHoe.getDamageValue(), 9, "Iron hoe took 9 durability damage");
            c.assertValueEqual(CommonsEvents.wheatHarvested(p), CommonsEvents.WHEAT_GOAL, "CommonsEvents wheat harvest progressed to cap (8)");
            c.assertValueEqual(s.countDrops(level, plotBox, Items.WHEAT), 9, "Exactly 9 wheat dropped from 9 harvests");
            c.assertTrue(invCount(p, Items.WHEAT_SEEDS) <= 16, "Inventory seeds were never duplicated");

            List<String> msgs = overlays(joined);
            c.assertTrue(!msgs.isEmpty(), "Action-bar summary overlay was sent");
            String lastOverlay = msgs.getLast();
            c.assertTrue(lastOverlay.contains("Harvested 9"), "Overlay reports 9 harvested crops: " + lastOverlay);
            c.assertTrue(lastOverlay.codePointCount(0, lastOverlay.length()) <= 120, "Overlay respects <= 120 code points");

            // Diamond hoe with Fortune III -> 5x5 (25 harvested) on Carrots (exact conservation check).
            s.clearDrops(level, plotBox);
            s.plantPlot(level, center, 2, Blocks.CARROTS, true);
            p.getInventory().clearContent();
            var fortune = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.FORTUNE);
            ItemStack diamondHoe = new ItemStack(Items.DIAMOND_HOE);
            diamondHoe.enchant(fortune, 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, diamondHoe);
            int carrotMinedBefore = p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.CARROTS));

            InteractionResult diamondRes = useMain(p, center);
            c.assertValueEqual(diamondRes, InteractionResult.SUCCESS_SERVER, "Diamond hoe sneak+use returns SUCCESS_SERVER");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 0), 25, "Diamond hoe replanted 5x5 (25) carrots to age 0");
            c.assertValueEqual(p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.CARROTS)) - carrotMinedBefore, 25, "Carrots mined stat incremented by 25");
            c.assertValueEqual(diamondHoe.getDamageValue(), 25, "Diamond hoe took 25 durability damage");
            int droppedCarrots = s.countDrops(level, plotBox, Items.CARROT);
            // Fortune III carrots average ~5.0/crop -> ~4.0 dropped/crop after replanting 1 -> ~100 dropped across 25 crops.
            c.assertTrue(droppedCarrots >= 50, "Fortune III dropped boosted carrots after replanting 1 each (got " + droppedCarrots + ")");
            c.assertValueEqual(invCount(p, Items.CARROT), 0, "Zero phantom carrots inserted into inventory");

            // Also confirm Potatoes, Beetroots, and Nether Wart work cleanly.
            for (Block crop : List.of(Blocks.POTATOES, Blocks.BEETROOTS, Blocks.NETHER_WART)) {
                s.clearDrops(level, plotBox);
                s.plantPlot(level, center, 1, crop, true);
                Item seed = crop == Blocks.POTATOES ? Items.POTATO : crop == Blocks.BEETROOTS ? Items.BEETROOT_SEEDS : Items.NETHER_WART;
                p.getInventory().setItem(10, new ItemStack(seed, 16));
                ItemStack hoe = new ItemStack(Items.IRON_HOE);
                p.setItemInHand(InteractionHand.MAIN_HAND, hoe);
                c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, crop + " harvests cleanly");
                c.assertValueEqual(countAge(level, center, 1, crop, 0), 9, crop + " 3x3 replanted to age 0");
            }
            s.succeed();
        });
    }

    // -----------------------------------------------------------------------
    // 2. Durability reservation (default + custom TOOL.damagePerBlock) & missing seeds
    // -----------------------------------------------------------------------
    @GameTest(maxTicks = 400)
    public void durabilityReservationAndMissingSeedsGuard(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var p = s.survivor("scythe-dura", 5);
            BlockPos center = c.absolutePos(new BlockPos(5, 2, 5));
            s.leaseChunk(level, center, 1);
            positionNear(p, center);
            AABB plotBox = new AABB(center).inflate(4.0, 2.0, 4.0);

            // Iron hoe at 1 durability remaining (damage = maxDamage - 1) refuses immediately and never breaks.
            s.plantPlot(level, center, 1, Blocks.CARROTS, true);
            ItemStack nearlyBroken = new ItemStack(Items.IRON_HOE);
            nearlyBroken.setDamageValue(nearlyBroken.getMaxDamage() - 1);
            p.setItemInHand(InteractionHand.MAIN_HAND, nearlyBroken);
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "1-durability hoe refuses without breaking");
            c.assertTrue(!nearlyBroken.isEmpty() && nearlyBroken.getDamageValue() == nearlyBroken.getMaxDamage() - 1, "Nearly broken hoe stayed intact");
            c.assertValueEqual(countAge(level, center, 1, Blocks.CARROTS, 7), 9, "No carrots broken when hoe at 1 durability");

            // Iron hoe at 3 durability remaining stops after exactly 2 harvests (1 left).
            ItemStack threeLeft = new ItemStack(Items.IRON_HOE);
            threeLeft.setDamageValue(threeLeft.getMaxDamage() - 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, threeLeft);
            c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, "3-durability hoe harvests until reserve");
            c.assertValueEqual(countAge(level, center, 1, Blocks.CARROTS, 0), 2, "Stopped after exactly 2 harvests leaving 1 durability");
            c.assertValueEqual(countAge(level, center, 1, Blocks.CARROTS, 7), 7, "Remaining 7 carrots untouched");
            c.assertValueEqual(threeLeft.getDamageValue(), threeLeft.getMaxDamage() - 1, "Hoe kept 1 durability left");

            // Custom Tool.damagePerBlock() = 5 on Diamond hoe: stops cleanly when remaining <= 5.
            s.clearDrops(level, plotBox);
            s.plantPlot(level, center, 2, Blocks.CARROTS, true);
            ItemStack heavyTool = new ItemStack(Items.DIAMOND_HOE);
            heavyTool.set(DataComponents.TOOL, new Tool(List.of(), 1.0F, 5, true));
            heavyTool.setDamageValue(heavyTool.getMaxDamage() - 7); // 7 left > 5 -> harvests 2 (6>5, then 5<=5 stop)
            p.setItemInHand(InteractionHand.MAIN_HAND, heavyTool);
            c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, "Custom damagePerBlock hoe harvests while remaining > 5");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 0), 2, "Custom damagePerBlock=5 stopped after 2 harvests");
            c.assertValueEqual(heavyTool.getDamageValue(), heavyTool.getMaxDamage() - 5, "Custom tool kept exact reserve of 5 durability");
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "Second click with remaining == damagePerBlock passes cleanly");

            // Missing seeds & oversized inventory seed stack guard (zero dupe/loss/durability on skipped crops).
            // Test deterministic 0-seed drops directly via harvestSingleCrop (vanilla wheat always drops >= 1 seed).
            s.clearDrops(level, plotBox);
            s.plantPlot(level, center, 1, Blocks.WHEAT, true);
            p.getInventory().clearContent();
            ItemStack oversizedSeeds = new ItemStack(Items.WHEAT_SEEDS, 65);
            p.getInventory().setItem(9, oversizedSeeds);
            ItemStack testHoe = new ItemStack(Items.DIAMOND_HOE);
            p.setItemInHand(InteractionHand.MAIN_HAND, testHoe);
            int minedBefore = p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT));
            BlockState matureWheat = level.getBlockState(center);

            var skippedRes = CropHarvesterHoe.harvestSingleCrop(
                p, level, center, matureWheat, testHoe, List.of(new ItemStack(Items.WHEAT, 1)), true, false);
            c.assertTrue(!skippedRes.harvested(), "0-seed crop skips cleanly when only oversized seed stack exists");
            c.assertValueEqual(((CropBlock) Blocks.WHEAT).getAge(level.getBlockState(center)), 7, "Skipped wheat stayed mature");
            c.assertValueEqual(s.countDrops(level, plotBox, Items.WHEAT), 0, "Zero wheat dropped for skipped crop");
            c.assertValueEqual(testHoe.getDamageValue(), 0, "Zero hoe durability consumed for skipped crop");
            c.assertValueEqual(p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT)) - minedBefore, 0, "Zero stats awarded for skipped crop");
            c.assertValueEqual(p.getInventory().getItem(9).getCount(), 65, "Oversized seed stack (65) untouched");

            // Now add 1 plain seed in slot 10 and confirm fallback consumes ONLY the plain seed.
            p.getInventory().setItem(10, new ItemStack(Items.WHEAT_SEEDS, 1));
            var fallbackRes = CropHarvesterHoe.harvestSingleCrop(
                p, level, center, matureWheat, testHoe, List.of(new ItemStack(Items.WHEAT, 1)), true, false);
            c.assertTrue(fallbackRes.harvested() && fallbackRes.inventoryChanged(), "Plain inventory seed fallback harvests cleanly");
            c.assertValueEqual(((CropBlock) Blocks.WHEAT).getAge(level.getBlockState(center)), 0, "Fallback replanted wheat to age 0");
            c.assertValueEqual(p.getInventory().getItem(9).getCount(), 65, "Oversized seed stack (65) still untouched");
            c.assertTrue(p.getInventory().getItem(10).isEmpty(), "Plain inventory seed consumed exactly once");
            c.assertValueEqual(s.countDrops(level, plotBox, Items.WHEAT), 1, "Exactly 1 wheat dropped");
            c.assertValueEqual(testHoe.getDamageValue(), 1, "Exactly 1 durability charged");
            c.assertValueEqual(p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT)) - minedBefore, 1, "Exactly 1 stat awarded");
            s.succeed();
        });
    }

    // -----------------------------------------------------------------------
    // 3. Excluded hoes, non-sneak, immature crop, Golden 3x3 & Netherite 5x5
    // -----------------------------------------------------------------------
    @GameTest(maxTicks = 400)
    public void excludedHoesAndTriggersPassThrough(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var p = s.survivor("scythe-excl", 5);
            BlockPos center = c.absolutePos(new BlockPos(5, 2, 5));
            s.leaseChunk(level, center, 1);
            s.plantPlot(level, center, 2, Blocks.CARROTS, true);
            positionNear(p, center);

            // Wood, Stone, and Copper hoes are explicitly excluded.
            for (Item excluded : List.of(Items.WOODEN_HOE, Items.STONE_HOE, Items.COPPER_HOE)) {
                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(excluded));
                c.assertValueEqual(useMain(p, center), InteractionResult.PASS, excluded + " must pass through");
                c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 7), 25, excluded + " left all 25 crops mature");
            }

            // convergence:hoe must pass through.
            Item customHoeItem = Convergence.ITEMS.get("convergence:hoe");
            if (customHoeItem != null) {
                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(customHoeItem));
                c.assertValueEqual(CropHarvesterHoe.onUseBlock(p, level, InteractionHand.MAIN_HAND, hitAt(center)),
                    InteractionResult.PASS, "convergence:hoe must pass through Scythe Harvest");
                c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 7), 25, "convergence:hoe left plot untouched");
            }

            // CUSTOM_DATA-tagged Diamond hoe must pass through.
            ItemStack taggedHoe = new ItemStack(Items.DIAMOND_HOE);
            CompoundTag data = new CompoundTag();
            data.putBoolean("custom_flag", true);
            taggedHoe.set(DataComponents.CUSTOM_DATA, CustomData.of(data));
            p.setItemInHand(InteractionHand.MAIN_HAND, taggedHoe);
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "CUSTOM_DATA hoe must pass through");

            // Stacked hoe (count == 2) must pass through.
            ItemStack stackedHoe = new ItemStack(Items.IRON_HOE, 2);
            p.setItemInHand(InteractionHand.MAIN_HAND, stackedHoe);
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "Stacked hoe (count=2) must pass through");

            // Non-sneaking click passes through Scythe Harvest (no area sweep).
            p.setShiftKeyDown(false);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_HOE));
            c.assertValueEqual(CropHarvesterHoe.onUseBlock(p, level, InteractionHand.MAIN_HAND, hitAt(center)),
                InteractionResult.PASS, "Non-sneaking click passes through Scythe Harvest");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 7), 25, "Non-sneak left all 25 crops mature");

            // Immature center crop surrounded by mature crops passes through cleanly.
            p.setShiftKeyDown(true);
            CropBlock carrots = (CropBlock) Blocks.CARROTS;
            s.set(level, center, carrots.getStateForAge(6));
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "Immature center crop passes through");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 7), 24, "All 24 mature neighbors untouched");
            s.set(level, center, carrots.getStateForAge(7));

            // Golden hoe -> 3x3 (9).
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.GOLDEN_HOE));
            c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, "Golden hoe harvests 3x3");
            c.assertValueEqual(countAge(level, center, 1, Blocks.CARROTS, 0), 9, "Golden hoe replanted 9 crops");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 7), 16, "Outer 16 untouched by Golden hoe");

            // Netherite hoe -> 5x5 (25) on Nether Wart.
            s.plantPlot(level, center, 2, Blocks.NETHER_WART, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_HOE));
            c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, "Netherite hoe harvests 5x5 Nether Wart");
            c.assertValueEqual(countAge(level, center, 2, Blocks.NETHER_WART, 0), 25, "Netherite hoe replanted all 25 Nether Wart");
            s.succeed();
        });
    }

    // -----------------------------------------------------------------------
    // 4. BLOCK_DROPS=false, same-tick offhand bone-meal suppression, Creative, border & unloaded guards
    // -----------------------------------------------------------------------
    @GameTest(maxTicks = 600)
    public void blockDropsOffhandSuppressionCreativeAndGuards(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var p = s.survivor("scythe-guard", 5);
            BlockPos center = c.absolutePos(new BlockPos(5, 2, 5));
            s.leaseChunk(level, center, 1);
            s.plantPlot(level, center, 2, Blocks.CARROTS, true);
            positionNear(p, center);
            AABB plotBox = new AABB(center).inflate(4.0, 2.0, 4.0);

            // BLOCK_DROPS=false refuses in Survival.
            var rules = level.getGameRules();
            boolean origDrops = Boolean.TRUE.equals(rules.get(GameRules.BLOCK_DROPS));
            s.onClose(() -> rules.set(GameRules.BLOCK_DROPS, origDrops, level.getServer()));
            rules.set(GameRules.BLOCK_DROPS, false, level.getServer());
            ItemStack hoe = new ItemStack(Items.DIAMOND_HOE);
            p.setItemInHand(InteractionHand.MAIN_HAND, hoe);
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "BLOCK_DROPS=false refuses in Survival");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 7), 25, "No crops broken when BLOCK_DROPS=false");
            c.assertValueEqual(hoe.getDamageValue(), 0, "Zero durability lost when BLOCK_DROPS=false");
            rules.set(GameRules.BLOCK_DROPS, origDrops, level.getServer());

            // Same-tick offhand bone-meal suppression.
            ItemStack boneMeal = new ItemStack(Items.BONE_MEAL, 5);
            p.setItemInHand(InteractionHand.OFF_HAND, boneMeal);
            c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, "Main-hand scythe harvests");
            c.assertValueEqual(countAge(level, center, 2, Blocks.CARROTS, 0), 25, "All 25 replanted to age 0");
            InteractionResult offRes = useOffhand(p, center);
            c.assertValueEqual(offRes, InteractionResult.SUCCESS_SERVER, "Same-tick offhand follow-up is suppressed");
            c.assertValueEqual(boneMeal.getCount(), 5, "Offhand bone meal was NOT consumed");
            c.assertValueEqual(((CropBlock) Blocks.CARROTS).getAge(level.getBlockState(center)), 0, "Center carrot stayed age 0");

            // World border guard: shrink border so east half is outside bounds.
            s.clearDrops(level, plotBox);
            s.plantPlot(level, center, 2, Blocks.CARROTS, true);
            var border = level.getWorldBorder();
            double oldCx = border.getCenterX(), oldCz = border.getCenterZ(), oldSize = border.getSize();
            try {
                // Center border on (center.x - 1, center.z) with size 5 so dx in [-2, 1] are inside and dx = +2 is outside.
                border.setCenter(center.getX() - 0.5, center.getZ() + 0.5);
                border.setSize(4.0);
                c.assertValueEqual(useMain(p, center), InteractionResult.SUCCESS_SERVER, "Scythe harvests crops inside border");
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos outside = center.offset(2, 0, dz);
                    c.assertValueEqual(((CropBlock) Blocks.CARROTS).getAge(level.getBlockState(outside)), 7,
                        "Out-of-border crop remained mature at " + outside);
                }
                c.assertValueEqual(((CropBlock) Blocks.CARROTS).getAge(level.getBlockState(center)), 0,
                    "In-border center crop was harvested");
            } finally {
                border.setCenter(oldCx, oldCz);
                border.setSize(oldSize);
            }

            // Unloaded chunk guard: never loads chunk and returns PASS.
            BlockPos farPos = new BlockPos(center.getX() + 16000, center.getY(), center.getZ() + 16000);
            c.assertTrue(level.getChunkSource().getChunkNow(farPos.getX() >> 4, farPos.getZ() >> 4) == null,
                "Far chunk starts unloaded");
            c.assertValueEqual(CropHarvesterHoe.onUseBlock(p, level, InteractionHand.MAIN_HAND, hitAt(farPos)),
                InteractionResult.PASS, "Unloaded chunk returns PASS");
            c.assertTrue(level.getChunkSource().getChunkNow(farPos.getX() >> 4, farPos.getZ() >> 4) == null,
                "Far chunk remained unloaded (no chunk loading triggered)");

            // Creative mode: zero wear, zero seed consume.
            GameModes.switchNow(p, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Creative realm entry", 240, () -> {
                boolean entered = GameModes.current(p) == GameModes.Mode.CREATIVE
                    && GameModes.of(p.level()) == GameModes.Mode.CREATIVE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(p.getUUID()),
                    "Creative entry request stays pending");
                return entered;
            }, () -> {
                ServerLevel creativeLevel = p.level();
                BlockPos cCenter = p.blockPosition().offset(2, 0, 0);
                s.leaseChunk(creativeLevel, cCenter, 1);
                s.onClose(() -> s.clearDrops(creativeLevel, new AABB(cCenter).inflate(4.0, 2.0, 4.0)));
                s.plantPlot(creativeLevel, cCenter, 1, Blocks.WHEAT, true);
                p.setGameMode(GameType.CREATIVE);
                p.setShiftKeyDown(true);
                ItemStack cHoe = new ItemStack(Items.IRON_HOE);
                p.setItemInHand(InteractionHand.MAIN_HAND, cHoe);
                p.getInventory().setItem(10, new ItemStack(Items.WHEAT_SEEDS, 12));
                int minedBefore = p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT));

                c.assertValueEqual(useMain(p, cCenter), InteractionResult.SUCCESS_SERVER, "Creative scythe harvests 3x3");
                c.assertValueEqual(countAge(creativeLevel, cCenter, 1, Blocks.WHEAT, 0), 9, "Creative replanted 9 wheat");
                c.assertValueEqual(cHoe.getDamageValue(), 0, "Creative hoe took ZERO wear");
                c.assertValueEqual(p.getInventory().getItem(10).getCount(), 12, "Creative consumed ZERO inventory seeds");
                c.assertValueEqual(p.getStats().getValue(Stats.BLOCK_MINED.get(Blocks.WHEAT)) - minedBefore, 0,
                    "Creative awarded zero mining stats");
                s.succeed();
            });
        });
    }

    // -----------------------------------------------------------------------
    // 5. /scythe off persistence, future-format NBT preservation, refusals & sanitizer
    // -----------------------------------------------------------------------
    @GameTest(maxTicks = 600)
    public void persistenceUnknownFormatRefusalsAndSanitizer(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            var joined = s.join("scythe-nbt", 5);
            var p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.getInventory().clearContent();
            p.setShiftKeyDown(true);

            BlockPos center = c.absolutePos(new BlockPos(5, 2, 5));
            s.leaseChunk(level, center, 1);
            s.plantPlot(level, center, 1, Blocks.CARROTS, true);
            positionNear(p, center);

            // Default ON, /scythe status works.
            c.assertTrue(CropHarvesterHoe.isEnabled(p), "Scythe Harvest defaults to ON");
            c.assertValueEqual(countCommands(p, "scythe status"), 1, "/scythe status succeeds");

            // /scythe off saves and disables harvesting.
            c.assertValueEqual(countCommands(p, "scythe off"), 1, "/scythe off succeeds");
            c.assertTrue(!CropHarvesterHoe.isEnabled(p), "Scythe Harvest is now OFF");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_HOE));
            c.assertValueEqual(useMain(p, center), InteractionResult.PASS, "Disabled scythe passes through");
            c.assertValueEqual(countAge(level, center, 1, Blocks.CARROTS, 7), 9, "Crops untouched while OFF");

            // Sanitizer unit assertions.
            String dirty = "§aHello§k \u0000\n\r\u007f\u200b\u202e\ufeffWorld§";
            String cleaned = CropHarvesterHoe.sanitizeOverlay(dirty);
            c.assertValueEqual(cleaned, "Hello World", "Sanitizer strips §. pairs, stray §, ISO controls, and FORMAT chars");

            String longRaw = "§c" + "\uD83C\uDF3E".repeat(150); // 150 wheat emoji code points
            String capped = CropHarvesterHoe.sanitizeOverlay(longRaw);
            c.assertValueEqual(capped.codePointCount(0, capped.length()), 120, "Sanitizer caps at exact 120 Unicode code points");
            c.assertTrue(capped.indexOf('§') < 0, "Sanitizer stripped leading §c");

            // Reconnect verifies persistence across disk reload.
            s.reconnect(joined, reconnected -> {
                var r = reconnected.player;
                r.setGameMode(GameType.SURVIVAL);
                GameModes.state(r).putString("active", GameModes.Mode.SURVIVAL.name());
                r.setShiftKeyDown(true);
                positionNear(r, center);
                c.assertTrue(!CropHarvesterHoe.isEnabled(r), "/scythe off persisted across reconnect");

                var saved = GameModes.state(r).getCompoundOrEmpty(CropHarvesterHoe.STATE_KEY);
                c.assertTrue(saved.get("format") instanceof IntTag && saved.getIntOr("format", -1) == 1, "Saved format is IntTag 1");
                c.assertTrue(saved.get(CropHarvesterHoe.FIELD_ENABLED) instanceof ByteTag, "Saved enabled is ByteTag");

                // /scythe toggles ON, then Adventure / wrong-mode / corrupt-mode refusals.
                c.assertValueEqual(countCommands(r, "scythe"), 1, "/scythe toggle succeeds");
                c.assertTrue(CropHarvesterHoe.isEnabled(r), "/scythe toggled back ON");
                r.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_HOE));

                r.setGameMode(GameType.ADVENTURE);
                c.assertValueEqual(useMain(r, center), InteractionResult.PASS, "Adventure game type refuses");
                r.setGameMode(GameType.SURVIVAL);

                GameModes.state(r).putString("active", GameModes.Mode.HARDCORE.name());
                try {
                    c.assertValueEqual(useMain(r, center), InteractionResult.PASS, "Wrong mode (HARDCORE in SURVIVAL world) refuses");

                    GameModes.state(r).putString("active", "UNKNOWN_FUTURE_MODE");
                    // Call CropHarvesterHoe.onUseBlock directly so unrelated listeners without safe catch don't throw first.
                    c.assertValueEqual(CropHarvesterHoe.onUseBlock(r, level, InteractionHand.MAIN_HAND, hitAt(center)),
                        InteractionResult.PASS, "Unknown mode string is safely caught and refused");
                } finally {
                    GameModes.state(r).putString("active", GameModes.Mode.SURVIVAL.name());
                }

                // Open screen / carried cursor refuses cleanly to match CommonsEvents eligibility.
                r.inventoryMenu.setCarried(new ItemStack(Items.DIRT));
                try {
                    c.assertValueEqual(useMain(r, center), InteractionResult.PASS, "Carried cursor refuses scythe harvest");
                    c.assertValueEqual(r.getMainHandItem().getDamageValue(), 0, "Carried cursor spends zero hoe durability");
                } finally {
                    r.inventoryMenu.setCarried(ItemStack.EMPTY);
                }
                r.openMenu(new net.minecraft.world.SimpleMenuProvider(
                    (sync, inv, who) -> net.minecraft.world.inventory.ChestMenu.threeRows(sync, inv,
                        new net.minecraft.world.SimpleContainer(27)),
                    Component.literal("Open Screen Test")));
                try {
                    c.assertValueEqual(useMain(r, center), InteractionResult.PASS, "Open screen refuses scythe harvest");
                    c.assertValueEqual(r.getMainHandItem().getDamageValue(), 0, "Open screen spends zero hoe durability");
                } finally {
                    r.closeContainer();
                }

                // Unknown future format NBT compound must be preserved untouched.
                CompoundTag future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("future_flag", "keep_me");
                GameModes.state(r).put(CropHarvesterHoe.STATE_KEY, future);
                c.assertTrue(!CropHarvesterHoe.writable(r), "Future format is not writable");
                c.assertTrue(!CropHarvesterHoe.isEnabled(r), "Future format fails closed");
                c.assertValueEqual(countCommands(r, "scythe on"), 0, "/scythe on refuses on future format");
                c.assertValueEqual(useMain(r, center), InteractionResult.PASS, "Harvest refuses on future format");
                CompoundTag preserved = GameModes.state(r).getCompoundOrEmpty(CropHarvesterHoe.STATE_KEY);
                c.assertValueEqual(preserved.getIntOr("format", -1), 99, "Future format int preserved untouched");
                c.assertValueEqual(preserved.getStringOr("future_flag", ""), "keep_me", "Future field preserved untouched");

                // Wrong field type in format=1 must be preserved untouched.
                CompoundTag badField = new CompoundTag();
                badField.putInt("format", 1);
                badField.putString(CropHarvesterHoe.FIELD_ENABLED, "yes");
                GameModes.state(r).put(CropHarvesterHoe.STATE_KEY, badField);
                c.assertTrue(!CropHarvesterHoe.writable(r), "Wrong field type is not writable");
                c.assertValueEqual(countCommands(r, "scythe off"), 0, "/scythe off refuses on bad field type");
                c.assertValueEqual(GameModes.state(r).getCompoundOrEmpty(CropHarvesterHoe.STATE_KEY)
                    .getStringOr(CropHarvesterHoe.FIELD_ENABLED, ""), "yes", "Corrupt field preserved untouched");

                // Stale original player instance refused.
                c.assertTrue(!CropHarvesterHoe.isCurrentPlayer(p), "Disconnected original player fails isCurrentPlayer");
                c.assertValueEqual(CropHarvesterHoe.setEnabled(p, false), 0, "Stale player cannot write settings");
                c.assertValueEqual(CropHarvesterHoe.onUseBlock(p, level, InteractionHand.MAIN_HAND, hitAt(center)),
                    InteractionResult.PASS, "Stale player cannot harvest");

                s.succeed();
            });
        });
    }
}
