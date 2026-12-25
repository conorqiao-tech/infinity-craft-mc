package dev.convergence;

import com.mojang.authlib.GameProfile;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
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
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Adversarial GameTests for {@link StonecutterCraft} (/cutter).
 *
 * <p>Covers dynamic RecipeManager source separation, exhaustive Bellman-Ford + BigInteger
 * anti-dupe cycle verification, exact multi-slot expansion (including 64 bamboo blocks -> 128
 * planks and 64 oak logs -> 256 planks), zero/partial/exact capacity conservation across
 * Survival/Hardcore/Creative with ItemMagnet ON and OFF, strict plain-item guards, full virtual
 * menu refusal/close/disconnect matrix, cross-mod UseBlockCallback safety, spectator silence,
 * text sanitization / surrogate-safe overlay capping, mode isolation, disk reload persistence,
 * and fail-closed unknown future NBT preservation.</p>
 */
public final class StonecutterCraftGameTests {
    private static final int MAIN_SLOTS = 36;
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    private static class Scenario extends NativeSessionFixture {
        final ServerLevel level;
        final BlockPos center;
        final ChunkPos chunk;
        final TicketType ticket;
        final Map<BlockPos, BlockState> savedBlocks = new LinkedHashMap<>();
        final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, String name) {
            super(c);
            this.level = c.getLevel();
            this.center = c.absolutePos(new BlockPos(2, 2, 2));
            this.chunk = new ChunkPos(center.getX() >> 4, center.getZ() >> 4);
            this.ticket = new TicketType(
                1200L,
                TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
            );
            level.getChunkSource().addTicketWithRadius(ticket, chunk, 2);
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        void onClose(Runnable hook) {
            undo.add(hook);
        }

        BlockPos setBlock(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            savedBlocks.computeIfAbsent(pos, level::getBlockState);
            level.setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        Joined joinSurvival(String name, int x) {
            Joined j = join(name, x);
            prepareSurvival(j.player);
            return j;
        }

        void prepareSurvival(ServerPlayer p) {
            GameModes.state(p).putString("active", GameModes.of(p.level()).name());
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.inventoryMenu.setCarried(ItemStack.EMPTY);
            GameModes.state(p).remove(StonecutterCraft.STATE_KEY);
            ItemMagnet.setEnabled(p, false);
            StonecutterCraft.clearRuntimeStateForTest();
        }

        void clearDrops(ServerPlayer p) {
            for (ItemEntity e : nearbyDrops(p)) {
                e.discard();
            }
        }

        List<ItemEntity> nearbyDrops(ServerPlayer p) {
            return p.level().getEntitiesOfClass(ItemEntity.class, new AABB(p.blockPosition()).inflate(6.0));
        }

        @Override
        void start() {}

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
                for (Joined j : players) {
                    try {
                        GameModes.cancelPending(j.player);
                        GameModes.TRANSITIONS.remove(j.player.getUUID());
                        ItemMagnet.setEnabled(j.player, false);
                        GameModes.state(j.player).remove(StonecutterCraft.STATE_KEY);
                        for (ItemEntity e : nearbyDrops(j.player)) {
                            e.discard();
                        }
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                List<Map.Entry<BlockPos, BlockState>> entries = new ArrayList<>(savedBlocks.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    var e = entries.get(i);
                    try {
                        level.setBlock(e.getKey(), e.getValue(), QUIET);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                try {
                    StonecutterCraft.clearRuntimeStateForTest();
                } catch (RuntimeException failure) {
                    if (problem == null) problem = failure;
                    else problem.addSuppressed(failure);
                }
            } finally {
                try {
                    level.getChunkSource().removeTicketWithRadius(ticket, chunk, 2);
                } catch (RuntimeException failure) {
                    if (problem == null) problem = failure;
                    else problem.addSuppressed(failure);
                }
            }
            if (problem != null) throw problem;
        }
    }

    /** Captures every item container, NBT state, cursor, equipment, block, and nearby drop. */
    private record StateSnapshot(
        List<ItemStack> main,
        List<ItemStack> armor,
        ItemStack offhand,
        ItemStack cursor,
        Tag stateTag,
        String modeName,
        Map<String, Integer> dropTotals
    ) {
        static StateSnapshot capture(ServerPlayer p) {
            Inventory inv = p.getInventory();
            List<ItemStack> main = new ArrayList<>(MAIN_SLOTS);
            for (int i = 0; i < MAIN_SLOTS; i++) {
                main.add(inv.getItem(i).copy());
            }
            List<ItemStack> armor = new ArrayList<>(4);
            for (int i = 36; i < 40; i++) {
                armor.add(inv.getItem(i).copy());
            }
            ItemStack offhand = inv.getItem(40).copy();
            ItemStack cursor = p.containerMenu.getCarried().copy();
            Tag raw = GameModes.state(p).get(StonecutterCraft.STATE_KEY);
            Tag copy = raw == null ? null : raw.copy();
            String mode = GameModes.state(p).getStringOr("active", "");
            Map<String, Integer> drops = countDrops(p);
            return new StateSnapshot(main, armor, offhand, cursor, copy, mode, drops);
        }

        void assertUnchanged(GameTestHelper c, ServerPlayer p, String context) {
            StateSnapshot now = capture(p);
            for (int i = 0; i < MAIN_SLOTS; i++) {
                c.assertTrue(
                    ItemStack.matches(main.get(i), now.main.get(i)),
                    context + ": main slot " + i + " changed (" + main.get(i) + " -> " + now.main.get(i) + ")"
                );
            }
            for (int i = 0; i < 4; i++) {
                c.assertTrue(
                    ItemStack.matches(armor.get(i), now.armor.get(i)),
                    context + ": armor slot " + i + " changed"
                );
            }
            c.assertTrue(ItemStack.matches(offhand, now.offhand), context + ": offhand changed");
            c.assertTrue(ItemStack.matches(cursor, now.cursor), context + ": cursor changed");
            if (stateTag == null) {
                c.assertTrue(now.stateTag == null, context + ": expected absent NBT, got " + now.stateTag);
            } else {
                c.assertTrue(stateTag.equals(now.stateTag), context + ": stored NBT changed (" + stateTag + " -> " + now.stateTag + ")");
            }
            c.assertValueEqual(now.modeName, modeName, context + ": active mode tag changed");
            c.assertTrue(dropTotals.equals(now.dropTotals), context + ": nearby ItemEntity drops changed (" + dropTotals + " -> " + now.dropTotals + ")");
        }
    }

    private static Map<String, Integer> countDrops(ServerPlayer p) {
        Map<String, Integer> out = new TreeMapHolder();
        for (ItemEntity e : p.level().getEntitiesOfClass(ItemEntity.class, new AABB(p.blockPosition()).inflate(6.0))) {
            if (e.isRemoved()) continue;
            ItemStack s = e.getItem();
            if (s.isEmpty()) continue;
            String key = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
            out.merge(key, s.getCount(), Integer::sum);
        }
        return out;
    }

    private static final class TreeMapHolder extends java.util.TreeMap<String, Integer> {}

    private static int countAllPlain(ServerPlayer p, Item item) {
        int total = 0;
        Inventory inv = p.getInventory();
        for (int i = 0; i < 41; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(item) && s.getComponentsPatch().isEmpty()) {
                total += s.getCount();
            }
        }
        ItemStack carried = p.containerMenu.getCarried();
        if (carried.is(item) && carried.getComponentsPatch().isEmpty()) {
            total += carried.getCount();
        }
        for (ItemEntity e : p.level().getEntitiesOfClass(ItemEntity.class, new AABB(p.blockPosition()).inflate(6.0))) {
            if (!e.isRemoved() && e.getItem().is(item) && e.getItem().getComponentsPatch().isEmpty()) {
                total += e.getItem().getCount();
            }
        }
        return total;
    }

    private static int countMain(ServerPlayer p, Item item) {
        int total = 0;
        Inventory inv = p.getInventory();
        for (int i = 0; i < MAIN_SLOTS; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(item)) total += s.getCount();
        }
        return total;
    }

    private static void fillWithDirt(ServerPlayer p, int startSlot, int endSlotExclusive) {
        for (int i = startSlot; i < endSlotExclusive; i++) {
            p.getInventory().setItem(i, new ItemStack(Items.DIRT, 64));
        }
    }

    private static int runCmd(ServerPlayer p, String command) {
        int[] res = new int[1];
        var src = p.createCommandSourceStack().withCallback((ok, val) -> res[0] = val);
        p.level().getServer().getCommands().performPrefixedCommand(src, command);
        return res[0];
    }

    private static void flatten(Packet<?> packet, List<Packet<?>> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> flatten(sub, out));
        } else {
            out.add(packet);
        }
    }

    private static List<String> allMessages(NativeSessionFixture.Joined j) {
        List<Packet<?>> flat = new ArrayList<>();
        for (Packet<?> pkt : j.wire.drain()) {
            flatten(pkt, flat);
        }
        List<String> msgs = new ArrayList<>();
        for (Packet<?> pkt : flat) {
            if (pkt instanceof ClientboundSystemChatPacket chat) {
                msgs.add(chat.content().getString());
            } else if (pkt.getClass().getSimpleName().contains("ActionBar")) {
                msgs.add(pkt.toString());
            }
        }
        return msgs;
    }

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    private static InteractionResult useBlock(ServerPlayer p, InteractionHand hand, BlockPos pos) {
        return UseBlockCallback.EVENT.invoker().interact(p, p.level(), hand, hitAt(pos));
    }

    private static ServerPlayer reloadFromDisk(ServerPlayer source) {
        try {
            var file = GameModes.savedPlayerFile(source.level().getServer(), source.getUUID());
            CompoundTag disk = NbtIo.readCompressed(file, NbtAccounter.create(64L * 1024L * 1024L));
            ServerPlayer fresh = new ServerPlayer(
                source.level().getServer(),
                source.level(),
                new GameProfile(UUID.randomUUID(), NativeSessionFixture.nativeProfileName("sc-disk-read")),
                source.clientInformation()
            );
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, source.registryAccess(), disk));
            return fresh;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to reload player data from disk", e);
        }
    }

    @FunctionalInterface
    private interface ScenarioAction {
        void run(Scenario s);
    }

    private static void runIsolated(GameTestHelper c, String name, ScenarioAction action) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, name) {
            @Override
            void start() {
                action.run(this);
            }
        });
    }

    private static void assertNoGainCycle(GameTestHelper c, List<StonecutterCraft.RecipeEntry> recipes) {
        Map<Item, Integer> nodeIndex = new HashMap<>();
        for (StonecutterCraft.RecipeEntry r : recipes) {
            nodeIndex.computeIfAbsent(r.input(), k -> nodeIndex.size());
            nodeIndex.computeIfAbsent(r.output(), k -> nodeIndex.size());
        }
        int v = nodeIndex.size();
        int eCount = recipes.size();
        int[] src = new int[eCount];
        int[] dst = new int[eCount];
        double[] weight = new double[eCount];
        for (int i = 0; i < eCount; i++) {
            var r = recipes.get(i);
            src[i] = nodeIndex.get(r.input());
            dst[i] = nodeIndex.get(r.output());
            weight[i] = -Math.log((double) r.outputCount() / (double) r.inputCount());
        }

        double[] dist = new double[v];
        int[] prevNode = new int[v];
        int[] prevEdge = new int[v];
        Arrays.fill(prevNode, -1);
        Arrays.fill(prevEdge, -1);

        int lastRelaxed = -1;
        for (int pass = 0; pass < v; pass++) {
            boolean changed = false;
            lastRelaxed = -1;
            for (int i = 0; i < eCount; i++) {
                double nd = dist[src[i]] + weight[i];
                if (nd < dist[dst[i]] - 1.0e-12) {
                    dist[dst[i]] = nd;
                    prevNode[dst[i]] = src[i];
                    prevEdge[dst[i]] = i;
                    changed = true;
                    lastRelaxed = dst[i];
                }
            }
            if (!changed) return;
        }
        if (lastRelaxed < 0) return;

        int cur = lastRelaxed;
        for (int i = 0; i < v; i++) {
            cur = prevNode[cur];
        }
        List<StonecutterCraft.RecipeEntry> cycle = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        int walk = cur;
        BigInteger num = BigInteger.ONE;
        BigInteger den = BigInteger.ONE;
        while (seen.add(walk)) {
            var r = recipes.get(prevEdge[walk]);
            cycle.add(r);
            num = num.multiply(BigInteger.valueOf(r.outputCount()));
            den = den.multiply(BigInteger.valueOf(r.inputCount()));
            walk = prevNode[walk];
            if (walk == cur) break;
        }
        c.assertTrue(
            num.compareTo(den) <= 0,
            "Found profit cycle in StonecutterCraft recipes: num=" + num + " den=" + den + " edges=" + cycle
        );
    }

    private static int findSlotWithRecipe(AbstractContainerMenu menu, String recipeId) {
        for (int i = 0; i < 18; i++) {
            ItemStack s = menu.getSlot(i).getItem();
            if (s.isEmpty()) continue;
            var lore = s.get(DataComponents.LORE);
            if (lore == null) continue;
            for (Component line : lore.lines()) {
                if (line.getString().equals("ID: " + recipeId)) {
                    return i;
                }
            }
        }
        return -1;
    }

    // -------------------------------------------------------------------------
    // 1. Dynamic Recipe Registry, Source Separation & Exhaustive Cycle Audit
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void recipeRegistrySourceSeparationAndCycleAudit(GameTestHelper c) {
        runIsolated(c, "recipe-audit", s -> {
            List<StonecutterCraft.RecipeEntry> all = StonecutterCraft.recipes(s.level);
            c.assertFalse(all.isEmpty(), "Dynamic recipe catalog must not be empty");

            int scCount = 0;
            int ctCount = 0;
            Set<String> ids = new HashSet<>();
            for (var r : all) {
                c.assertTrue(ids.add(r.id()), "Duplicate recipe id: " + r.id());
                c.assertTrue(
                    r.id().startsWith(r.source() == StonecutterCraft.RecipeSource.STONECUTTER ? "sc_" : "ct_"),
                    "Recipe id prefix mismatch: " + r
                );
                c.assertTrue(
                    "minecraft".equals(BuiltInRegistries.ITEM.getKey(r.input()).getNamespace())
                        && "minecraft".equals(BuiltInRegistries.ITEM.getKey(r.output()).getNamespace()),
                    "Non-vanilla item in recipe catalog: " + r
                );
                c.assertTrue(r.inputCount() >= 1 && r.inputCount() <= 9, "Bad inputCount: " + r);
                c.assertTrue(r.outputCount() >= 1 && r.outputCount() <= r.output().getDefaultMaxStackSize(), "Bad outputCount: " + r);
                c.assertTrue(r.input() != r.output(), "Self-loop recipe: " + r);
                if (r.source() == StonecutterCraft.RecipeSource.STONECUTTER) scCount++;
                else ctCount++;
            }
            c.assertTrue(scCount > 0, "Expected Stonecutter recipes, got 0");
            c.assertTrue(ctCount > 0, "Expected Crafting Table recipes, got 0");

            // Exact bamboo yields under CRAFTING_TABLE (NEVER STONECUTTER, NEVER 4!)
            var bamboo = StonecutterCraft.findRecipe(s.level, "ct_bamboo_block_to_bamboo_planks");
            c.assertTrue(bamboo != null, "Missing ct_bamboo_block_to_bamboo_planks");
            c.assertValueEqual(bamboo.source(), StonecutterCraft.RecipeSource.CRAFTING_TABLE, "Bamboo block source");
            c.assertValueEqual(bamboo.inputCount(), 1, "Bamboo block inputCount");
            c.assertValueEqual(bamboo.outputCount(), 2, "Bamboo block MUST yield 2 planks, never 4");

            var strippedBamboo = StonecutterCraft.findRecipe(s.level, "ct_stripped_bamboo_block_to_bamboo_planks");
            c.assertTrue(strippedBamboo != null, "Missing ct_stripped_bamboo_block_to_bamboo_planks");
            c.assertValueEqual(strippedBamboo.source(), StonecutterCraft.RecipeSource.CRAFTING_TABLE, "Stripped bamboo source");
            c.assertValueEqual(strippedBamboo.outputCount(), 2, "Stripped bamboo block MUST yield 2 planks");

            for (var r : all) {
                if (r.input() == Items.BAMBOO_BLOCK && r.output() == Items.BAMBOO_PLANKS) {
                    c.assertValueEqual(r.source(), StonecutterCraft.RecipeSource.CRAFTING_TABLE, "BAMBOO_BLOCK->PLANKS must not be STONECUTTER");
                    c.assertValueEqual(r.outputCount(), 2, "BAMBOO_BLOCK->PLANKS must always yield 2");
                }
                c.assertFalse(r.input() == Items.BAMBOO_BLOCK && r.output() == Items.BAMBOO, "BAMBOO_BLOCK must not unpack to BAMBOO");
            }

            // Oak log -> 4 oak planks under CRAFTING_TABLE
            var oak = StonecutterCraft.findRecipe(s.level, "ct_oak_log_to_oak_planks");
            c.assertTrue(oak != null, "Missing ct_oak_log_to_oak_planks");
            c.assertValueEqual(oak.source(), StonecutterCraft.RecipeSource.CRAFTING_TABLE, "Oak log source");
            c.assertValueEqual(oak.inputCount(), 1, "Oak log inputCount");
            c.assertValueEqual(oak.outputCount(), 4, "Oak log outputCount");

            // Stonecutter recipes under STONECUTTER
            var stoneSlab = StonecutterCraft.findRecipe(s.level, "sc_stone_to_stone_slab");
            c.assertTrue(stoneSlab != null, "Missing sc_stone_to_stone_slab");
            c.assertValueEqual(stoneSlab.source(), StonecutterCraft.RecipeSource.STONECUTTER, "Stone slab source");
            c.assertValueEqual(stoneSlab.outputCount(), 2, "Stone slab outputCount");

            var cutCopper = StonecutterCraft.findRecipe(s.level, "sc_copper_block_to_cut_copper");
            c.assertTrue(cutCopper != null, "Missing sc_copper_block_to_cut_copper");
            c.assertValueEqual(cutCopper.source(), StonecutterCraft.RecipeSource.STONECUTTER, "Cut copper source");
            c.assertValueEqual(cutCopper.outputCount(), 4, "Cut copper outputCount");

            // Non-unpackable blocks must NOT unpack to raw pieces
            Map<Item, Item> forbiddenUnpacks = Map.of(
                Items.QUARTZ_BLOCK, Items.QUARTZ,
                Items.CLAY, Items.CLAY_BALL,
                Items.SNOW_BLOCK, Items.SNOWBALL,
                Items.GLOWSTONE, Items.GLOWSTONE_DUST,
                Items.MELON, Items.MELON_SLICE,
                Items.AMETHYST_BLOCK, Items.AMETHYST_SHARD
            );
            for (var r : all) {
                if (r.source() == StonecutterCraft.RecipeSource.CRAFTING_TABLE
                    && forbiddenUnpacks.get(r.input()) == r.output()) {
                    c.fail("Forbidden non-unpackable Crafting Table recipe present: " + r);
                }
            }

            // Exhaustive anti-dupe Bellman-Ford + exact BigInteger graph cycle audit
            assertNoGainCycle(c, all);
            c.assertFalse(StonecutterCraft.hasExactProfitCycleForTest(all),
                "Codex P2-06: live recipe catalog must have zero exact BigInteger profit cycles");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 2. Real /cutter Commands, Exact Yields, Round-Trip & Idempotent Toggles
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void commandsExactYieldAndIdempotentPreferences(GameTestHelper c) {
        runIsolated(c, "cmd-yield", s -> {
            var j = s.joinSurvival("sc-cmd", 2);
            ServerPlayer p = j.player;

            p.getInventory().setItem(0, new ItemStack(Items.BAMBOO_BLOCK, 2));
            p.getInventory().setItem(1, new ItemStack(Items.STONE, 3));
            p.getInventory().setItem(2, new ItemStack(Items.IRON_INGOT, 9));

            j.drain();
            c.assertValueEqual(runCmd(p, "cutter craft ct_bamboo_block_to_bamboo_planks 2"), 1, "Bamboo craft succeeds");
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 0, "Bamboo blocks consumed");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 4, "2 bamboo blocks -> 4 bamboo planks");

            c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 3"), 1, "Stone slab craft succeeds");
            c.assertValueEqual(countMain(p, Items.STONE), 0, "Stone consumed");
            c.assertValueEqual(countMain(p, Items.STONE_SLAB), 6, "3 stone -> 6 stone slabs");

            // Exact 1:1 round-trip pack/unpack (9 iron ingots <-> 1 iron block)
            var ironPack = StonecutterCraft.findRecipe(s.level, "ct_iron_ingot_to_iron_block");
            var ironUnpack = StonecutterCraft.findRecipe(s.level, "ct_iron_block_to_iron_ingot");
            c.assertTrue(ironPack != null && ironUnpack != null, "Expected iron ingot <-> iron block recipes");
            c.assertValueEqual(runCmd(p, "cutter craft ct_iron_ingot_to_iron_block 1"), 1, "Pack 9 iron ingots");
            c.assertValueEqual(countMain(p, Items.IRON_INGOT), 0, "All iron ingots packed");
            c.assertValueEqual(countMain(p, Items.IRON_BLOCK), 1, "1 iron block produced");
            c.assertValueEqual(runCmd(p, "cutter craft ct_iron_block_to_iron_ingot 1"), 1, "Unpack 1 iron block");
            c.assertValueEqual(countMain(p, Items.IRON_BLOCK), 0, "Iron block unpacked");
            c.assertValueEqual(countMain(p, Items.IRON_INGOT), 9, "Round-trip net zero gain");

            // List & status commands emit real sanitized output
            j.drain();
            c.assertValueEqual(runCmd(p, "cutter list"), 1, "/cutter list");
            c.assertValueEqual(runCmd(p, "cutter list stonecutter 1"), 1, "/cutter list stonecutter 1");
            c.assertValueEqual(runCmd(p, "cutter list crafting 1"), 1, "/cutter list crafting 1");
            c.assertValueEqual(runCmd(p, "cutter status"), 1, "/cutter status");
            List<String> infoMsgs = allMessages(j);
            c.assertTrue(infoMsgs.stream().anyMatch(m -> m.contains("Stonecutter") && m.contains("Crafting Table")),
                "Status/list output should separate Stonecutter and Crafting Table sources: " + infoMsgs);

            // Idempotent on|off preference commands
            runCmd(p, "cutter shortcut off");
            Tag afterOff = GameModes.state(p).get(StonecutterCraft.STATE_KEY).copy();
            CompoundTag surv = ((CompoundTag) afterOff).getCompoundOrEmpty("modes").getCompoundOrEmpty("survival");
            c.assertValueEqual(surv.get("shortcut"), ByteTag.valueOf((byte) 0), "shortcut saved as ByteTag(0)");
            j.drain();
            runCmd(p, "cutter shortcut off");
            c.assertTrue(allMessages(j).stream().anyMatch(m -> m.contains("already OFF")), "Repeat shortcut off is idempotent");
            c.assertTrue(afterOff.equals(GameModes.state(p).get(StonecutterCraft.STATE_KEY)), "Idempotent off does not alter NBT");

            runCmd(p, "cutter shortcut on");
            j.drain();
            runCmd(p, "cutter shortcut on");
            c.assertTrue(allMessages(j).stream().anyMatch(m -> m.contains("already ON")), "Repeat shortcut on is idempotent");

            runCmd(p, "cutter feedback off");
            j.drain();
            runCmd(p, "cutter feedback off");
            c.assertTrue(allMessages(j).stream().anyMatch(m -> m.contains("already OFF")), "Repeat feedback off is idempotent");
            runCmd(p, "cutter feedback on");
            runCmd(p, "cutter toggle shortcut");
            runCmd(p, "cutter toggle feedback");

            // Invalid counts & unknown recipe refuse cleanly with zero mutation
            StateSnapshot beforeBad = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 0, false), StonecutterCraft.Outcome.REFUSED, "count=0 refused");
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 65, false), StonecutterCraft.Outcome.REFUSED, "count=65 refused");
            c.assertValueEqual(StonecutterCraft.craft(p, "no_such_recipe_xyz", 1, false), StonecutterCraft.Outcome.UNKNOWN_RECIPE, "unknown recipe refused");
            beforeBad.assertUnchanged(c, p, "invalid command/craft refusals");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 3. 64 BAMBOO_BLOCK -> 128 BAMBOO_PLANKS Multi-Slot Expansion & Overflow
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void bambooBlock64To128ExpansionAndOverflow(GameTestHelper c) {
        runIsolated(c, "bamboo-64-128", s -> {
            var j = s.joinSurvival("sc-bam", 2);
            ServerPlayer p = j.player;

            // 35 dirt + 1 stack of 64 bamboo blocks -> only 1 slot free post-consumption (< 2 needed!)
            fillWithDirt(p, 0, 35);
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 64));
            StateSnapshot snapFull = StateSnapshot.capture(p);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 64, false),
                StonecutterCraft.Outcome.NO_ROOM,
                "64 bamboo blocks -> 128 planks must refuse when only 1 total slot available"
            );
            snapFull.assertUnchanged(c, p, "bamboo 64->128 insufficient space");

            // Free 1 more slot (now 2 slots total after consuming the 64 bamboo blocks -> exact 128 fit!)
            p.getInventory().setItem(34, ItemStack.EMPTY);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 64, false),
                StonecutterCraft.Outcome.CRAFTED,
                "64 bamboo blocks -> 128 planks succeeds with exactly 2 slots"
            );
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 0, "All 64 bamboo blocks consumed");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 128, "Exact 128 bamboo planks produced");
            c.assertValueEqual(p.getInventory().getItem(34).getCount(), 64, "First stack of 64 planks");
            c.assertValueEqual(p.getInventory().getItem(35).getCount(), 64, "Second stack of 64 planks");
            c.assertTrue(s.nearbyDrops(p).isEmpty(), "Zero overflow drops");

            // Partial stack merge: 35 dirt, 1 bamboo block (yields 2), existing stack of 63 planks -> NO_ROOM (room for only 1)
            p.getInventory().clearContent();
            fillWithDirt(p, 0, 34);
            p.getInventory().setItem(34, new ItemStack(Items.BAMBOO_PLANKS, 63));
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 2)); // 2 blocks stay -> slot 35 not freed
            StateSnapshot snapPartial = StateSnapshot.capture(p);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 1, false),
                StonecutterCraft.Outcome.NO_ROOM,
                "Partial stack with only 1 free space must refuse yield of 2"
            );
            snapPartial.assertUnchanged(c, p, "bamboo partial stack overflow");

            // Consume last block (1 -> 2) into 63 planks + freed slot 35 -> fits exact (64 + 1)!
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 1));
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 1, false),
                StonecutterCraft.Outcome.CRAFTED,
                "Final bamboo block frees slot 35 and merges into 63 planks"
            );
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 0, "Final bamboo block consumed");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 65, "63 + 2 = 65 bamboo planks");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 4. Full Inventory Overflow Refusal (64 OAK_LOG -> 256 OAK_PLANKS)
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void fullInventoryOverflowOakLogs64To256(GameTestHelper c) {
        runIsolated(c, "oak-64-256", s -> {
            var j = s.joinSurvival("sc-oak", 2);
            ServerPlayer p = j.player;

            // 33 dirt + 1 stack of 64 oak logs + 2 empty = 3 slots free post-consumption (< 4 needed for 256!)
            fillWithDirt(p, 0, 33);
            p.getInventory().setItem(33, new ItemStack(Items.OAK_LOG, 64));
            StateSnapshot beforeRefusal = StateSnapshot.capture(p);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 64, false),
                StonecutterCraft.Outcome.NO_ROOM,
                "64 oak logs -> 256 planks must refuse with only 3 slots available"
            );
            beforeRefusal.assertUnchanged(c, p, "oak 64->256 insufficient slots");

            // Free 1 more slot (32 dirt + 1 log stack + 3 empty = 4 slots post-consumption == 256 exact!)
            p.getInventory().setItem(32, ItemStack.EMPTY);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 64, false),
                StonecutterCraft.Outcome.CRAFTED,
                "64 oak logs -> 256 planks succeeds with exactly 4 slots"
            );
            c.assertValueEqual(countMain(p, Items.OAK_LOG), 0, "All 64 oak logs consumed");
            c.assertValueEqual(countMain(p, Items.OAK_PLANKS), 256, "Exact 256 oak planks produced");
            c.assertTrue(s.nearbyDrops(p).isEmpty(), "Zero overflow drops");

            // Ensure plain output NEVER merges into a renamed oak planks stack!
            p.getInventory().clearContent();
            fillWithDirt(p, 0, 34);
            ItemStack renamedPlanks = new ItemStack(Items.OAK_PLANKS, 60);
            renamedPlanks.set(DataComponents.CUSTOM_NAME, Component.literal("Special Planks"));
            p.getInventory().setItem(34, renamedPlanks);
            p.getInventory().setItem(35, new ItemStack(Items.OAK_LOG, 2)); // 1 stays -> only renamed slot has room
            StateSnapshot beforeRenamed = StateSnapshot.capture(p);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 1, false),
                StonecutterCraft.Outcome.NO_ROOM,
                "Must NOT merge plain output into renamed planks stack"
            );
            beforeRenamed.assertUnchanged(c, p, "no merge into renamed planks");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 5. Conservation Across Survival, Hardcore & Creative + ItemMagnet ON/OFF
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void conservationAcrossModesAndItemMagnet(GameTestHelper c) {
        runIsolated(c, "modes-magnet", s -> {
            var sv = s.joinSurvival("sc-sv", 2);
            var hc = s.joinSurvival("sc-hc", 5);
            var cr = s.joinSurvival("sc-cr", 8);

            GameModes.switchNow(hc.player, GameModes.Mode.HARDCORE, null);
            GameModes.switchNow(cr.player, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(hc.player));
            s.onClose(() -> GameModes.cancelPending(cr.player));

            s.await("Hardcore and Creative ready", 240, () ->
                GameModes.current(hc.player) == GameModes.Mode.HARDCORE
                    && GameModes.of(hc.player.level()) == GameModes.Mode.HARDCORE
                    && GameModes.current(cr.player) == GameModes.Mode.CREATIVE
                    && GameModes.of(cr.player.level()) == GameModes.Mode.CREATIVE
                    && cr.player.isCreative(),
                () -> s.later(5, () -> {
                    for (var j : List.of(sv, hc, cr)) {
                        if (j.player.containerMenu != j.player.inventoryMenu) j.player.closeContainer();
                        j.player.inventoryMenu.setCarried(ItemStack.EMPTY);
                        GameModes.state(j.player).remove(StonecutterCraft.STATE_KEY);
                        j.player.getInventory().clearContent();
                        s.clearDrops(j.player);
                    }
                    hc.player.setGameMode(GameType.SURVIVAL);
                    cr.player.setGameMode(GameType.CREATIVE);

                    for (var j : List.of(sv, hc, cr)) {
                        ServerPlayer p = j.player;
                        String label = GameModes.current(p).name();
                        for (boolean magnetOn : List.of(false, true)) {
                            ItemMagnet.setEnabled(p, magnetOn);
                            String tag = label + "/magnet=" + magnetOn;

                            // ZERO capacity (35 dirt + 2 bamboo blocks -> 1 leftover keeps slot occupied -> NO_ROOM)
                            p.getInventory().clearContent();
                            p.getInventory().setItem(40, new ItemStack(Items.SHIELD));
                            p.getInventory().setItem(39, new ItemStack(Items.IRON_HELMET));
                            fillWithDirt(p, 0, 35);
                            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 2));
                            StateSnapshot snapZero = StateSnapshot.capture(p);
                            c.assertValueEqual(
                                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 1, false),
                                StonecutterCraft.Outcome.NO_ROOM,
                                tag + ": zero capacity must refuse without Creative deletion"
                            );
                            snapZero.assertUnchanged(c, p, tag + " zero capacity");

                            // PARTIAL capacity (34 dirt + 63 planks + 2 bamboo blocks -> room for 1 < 2 -> NO_ROOM)
                            p.getInventory().setItem(34, new ItemStack(Items.BAMBOO_PLANKS, 63));
                            StateSnapshot snapPart = StateSnapshot.capture(p);
                            c.assertValueEqual(
                                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 1, false),
                                StonecutterCraft.Outcome.NO_ROOM,
                                tag + ": partial capacity must refuse without Creative deletion"
                            );
                            snapPart.assertUnchanged(c, p, tag + " partial capacity");

                            // EXACT capacity (32 dirt + 64 oak logs + 3 empty -> 4 slots = 256 planks exact!)
                            p.getInventory().clearContent();
                            p.getInventory().setItem(40, new ItemStack(Items.TOTEM_OF_UNDYING));
                            fillWithDirt(p, 0, 32);
                            p.getInventory().setItem(32, new ItemStack(Items.OAK_LOG, 64));
                            c.assertValueEqual(
                                StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 64, false),
                                StonecutterCraft.Outcome.CRAFTED,
                                tag + ": exact 256-plank capacity succeeds"
                            );
                            c.assertValueEqual(countAllPlain(p, Items.OAK_LOG), 0, tag + ": 0 oak logs remain across all containers");
                            c.assertValueEqual(countAllPlain(p, Items.OAK_PLANKS), 256, tag + ": exact 256 planks conserved (zero Creative deletion)");
                            c.assertTrue(s.nearbyDrops(p).isEmpty(), tag + ": zero reliance on dropped overflow");
                            c.assertTrue(p.getInventory().getItem(40).is(Items.TOTEM_OF_UNDYING), tag + ": offhand preserved");
                        }
                        ItemMagnet.setEnabled(p, false);
                    }
                    s.succeed();
                }));
        });
    }

    // -------------------------------------------------------------------------
    // 6. Strict Plain-Item, Protected Server Items & Oversized Stack Guards
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void plainItemAndAntiExploitGuards(GameTestHelper c) {
        runIsolated(c, "plain-guards", s -> {
            var j = s.joinSurvival("sc-safe", 2);
            ServerPlayer p = j.player;

            // CUSTOM_DATA oak log
            ItemStack customDataLog = new ItemStack(Items.OAK_LOG, 4);
            CompoundTag tag = new CompoundTag();
            tag.putBoolean("quest_item", true);
            customDataLog.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
            c.assertFalse(StonecutterCraft.isSafeIngredient(customDataLog, Items.OAK_LOG), "CUSTOM_DATA must be unsafe");
            p.getInventory().setItem(0, customDataLog);
            StateSnapshot snap1 = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 1, false), StonecutterCraft.Outcome.UNSAFE_ITEM, "Refuse CUSTOM_DATA");
            snap1.assertUnchanged(c, p, "CUSTOM_DATA refusal");

            // Custom-named oak log
            p.getInventory().clearContent();
            ItemStack namedLog = new ItemStack(Items.OAK_LOG, 4);
            namedLog.set(DataComponents.CUSTOM_NAME, Component.literal("Heirloom Log"));
            c.assertFalse(StonecutterCraft.isSafeIngredient(namedLog, Items.OAK_LOG), "CUSTOM_NAME must be unsafe");
            p.getInventory().setItem(0, namedLog);
            StateSnapshot snap2 = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 1, false), StonecutterCraft.Outcome.UNSAFE_ITEM, "Refuse CUSTOM_NAME");
            snap2.assertUnchanged(c, p, "CUSTOM_NAME refusal");

            // Enchanted oak log
            p.getInventory().clearContent();
            ItemStack enchLog = new ItemStack(Items.OAK_LOG, 4);
            var holder = s.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.UNBREAKING);
            enchLog.enchant(holder, 1);
            c.assertFalse(StonecutterCraft.isSafeIngredient(enchLog, Items.OAK_LOG), "Enchanted item must be unsafe");
            p.getInventory().setItem(0, enchLog);
            StateSnapshot snap3 = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 1, false), StonecutterCraft.Outcome.UNSAFE_ITEM, "Refuse enchanted");
            snap3.assertUnchanged(c, p, "enchanted refusal");

            // Protected server items: ServerMenu.navigator and CreativeGearPicker.picker
            ItemStack nav = ServerMenu.navigator(p);
            ItemStack picker = CreativeGearPicker.picker();
            c.assertFalse(StonecutterCraft.isSafeIngredient(nav, nav.getItem()), "ServerMenu.navigator must be unsafe");
            c.assertFalse(StonecutterCraft.isSafeIngredient(picker, picker.getItem()), "CreativeGearPicker must be unsafe");

            // Verify any non-minecraft item registered in BuiltInRegistries.ITEM is rejected
            for (Identifier key : BuiltInRegistries.ITEM.keySet()) {
                if (!"minecraft".equals(key.getNamespace())) {
                    Item modItem = BuiltInRegistries.ITEM.getValue(key);
                    c.assertFalse(
                        StonecutterCraft.isSafeIngredient(new ItemStack(modItem, 1), modItem),
                        "Non-minecraft item must be unsafe: " + key
                    );
                    break;
                }
            }

            // Oversized stack (count = 65 > maxStackSize 64) blocks even when plain log exists
            p.getInventory().clearContent();
            ItemStack oversized = new ItemStack(Items.OAK_LOG, 64);
            oversized.setCount(65);
            c.assertFalse(StonecutterCraft.isSafeIngredient(oversized, Items.OAK_LOG), "Oversized stack must be unsafe");
            p.getInventory().setItem(0, oversized);
            p.getInventory().setItem(1, new ItemStack(Items.OAK_LOG, 4));
            StateSnapshot snap4 = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 1, false), StonecutterCraft.Outcome.OVERSIZED_STACK, "Refuse oversized stack");
            snap4.assertUnchanged(c, p, "oversized stack refusal");

            // Mixed safe + unsafe: consumes ONLY the plain log, preserves CUSTOM_DATA log untouched
            p.getInventory().clearContent();
            p.getInventory().setItem(0, customDataLog.copy());
            p.getInventory().setItem(1, new ItemStack(Items.OAK_LOG, 1));
            c.assertValueEqual(StonecutterCraft.craft(p, "ct_oak_log_to_oak_planks", 1, false), StonecutterCraft.Outcome.CRAFTED, "Plain log crafts safely");
            c.assertTrue(ItemStack.matches(p.getInventory().getItem(0), customDataLog), "CUSTOM_DATA log untouched");
            c.assertValueEqual(countMain(p, Items.OAK_LOG), customDataLog.getCount(), "Only the CUSTOM_DATA log stack remains");
            c.assertValueEqual(countMain(p, Items.OAK_PLANKS), 4, "4 plain planks produced");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 7. Guarded 27-Slot CutterMenu: Preview, Clicks, Double-Click & Refusals
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void cutterMenuInteractionsDoubleClickAndRefusals(GameTestHelper c) {
        runIsolated(c, "menu-matrix", s -> {
            var j = s.joinSurvival("sc-menu", 2);
            ServerPlayer p = j.player;

            p.getInventory().setItem(0, new ItemStack(Items.BAMBOO_BLOCK, 10));
            p.getInventory().setSelectedSlot(0);

            // Preview / opening menu / switching tabs must NOT consume items or write NBT
            StateSnapshot beforeOpen = StateSnapshot.capture(p);
            c.assertValueEqual(runCmd(p, "cutter"), 1, "/cutter opens menu");
            c.assertTrue(StonecutterCraft.isCutterMenu(p.containerMenu), "Player has CutterMenu open");
            AbstractContainerMenu menu = p.containerMenu;
            menu.clicked(19, 0, ContainerInput.PICKUP, p); // Stonecutter tab
            menu.clicked(23, 0, ContainerInput.PICKUP, p); // Next page
            menu.clicked(21, 0, ContainerInput.PICKUP, p); // Prev page
            // Cycle slot 22 (Claude P2-2): 1x -> 8x -> 64x -> 1x in place without closing menu
            menu.clicked(22, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getSlot(22).getItem().getCount(), 8, "Slot 22 cycles 1x -> 8x");
            c.assertTrue(menu.getSlot(22).getItem().getHoverName().getString().contains("Batch: 8x"),
                "Slot 22 title shows Batch: 8x");
            menu.clicked(22, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getSlot(22).getItem().getCount(), 64, "Slot 22 cycles 8x -> 64x");
            c.assertTrue(menu.getSlot(22).getItem().getHoverName().getString().contains("Batch: 64x"),
                "Slot 22 title shows Batch: 64x");
            menu.clicked(22, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getSlot(22).getItem().getCount(), 1, "Slot 22 cycles 64x -> 1x");
            c.assertTrue(menu.getSlot(22).getItem().getHoverName().getString().contains("Batch: 1x"),
                "Slot 22 title shows Batch: 1x");
            c.assertTrue(p.containerMenu == menu, "Batch cycling updates in place without closing menu");
            menu.clicked(20, 0, ContainerInput.PICKUP, p); // Crafting Table tab
            menu.clicked(18, 0, ContainerInput.PICKUP, p); // Hand tab
            beforeOpen.assertUnchanged(c, p, "opening and browsing menu mutates nothing");

            int bambooSlot = findSlotWithRecipe(menu, "ct_bamboo_block_to_bamboo_planks");
            c.assertTrue(bambooSlot >= 0, "Expected bamboo block recipe on Hand tab");

            // Refusal matrix BEFORE crafting (zero icon stealing, zero item/NBT mutation)
            c.assertFalse(menu.canTakeItemForPickAll(new ItemStack(Items.BAMBOO_PLANKS), menu.getSlot(bambooSlot)), "canTakeItemForPickAll false");
            c.assertFalse(menu.canDragTo(menu.getSlot(bambooSlot)), "canDragTo false");
            c.assertTrue(menu.quickMoveStack(p, bambooSlot).isEmpty(), "quickMoveStack returns EMPTY");

            StateSnapshot beforeRefusals = StateSnapshot.capture(p);
            for (ContainerInput bad : List.of(
                ContainerInput.SWAP,
                ContainerInput.CLONE,
                ContainerInput.THROW,
                ContainerInput.PICKUP_ALL,
                ContainerInput.QUICK_CRAFT
            )) {
                menu.clicked(bambooSlot, 0, bad, p);
            }
            menu.clicked(bambooSlot, 1, ContainerInput.PICKUP, p);   // Codex P3-01: right-click rejected
            menu.clicked(bambooSlot, 2, ContainerInput.PICKUP, p);   // invalid button
            menu.clicked(-1, 0, ContainerInput.PICKUP, p);           // negative slot
            menu.clicked(-999, 0, ContainerInput.PICKUP, p);         // outside slot
            menu.clicked(27, 0, ContainerInput.PICKUP, p);           // player inv slot index in menu click
            menu.clicked(53, 0, ContainerInput.PICKUP, p);           // out of range slot
            beforeRefusals.assertUnchanged(c, p, "menu illegal action/slot refusals");

            // Non-empty cursor refusal (including P1-03: direct craft & command toggle while carrying item)
            menu.setCarried(new ItemStack(Items.EMERALD, 3));
            StateSnapshot beforeCursor = StateSnapshot.capture(p);
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(
                StonecutterCraft.craft(p, "ct_bamboo_block_to_bamboo_planks", 1, true),
                StonecutterCraft.Outcome.REFUSED,
                "P1-03: direct craft refused while carrying item on open CutterMenu cursor"
            );
            c.assertValueEqual(
                runCmd(p, "cutter shortcut off"),
                0,
                "P1-03: /cutter shortcut off refused while carrying item on open CutterMenu cursor"
            );
            beforeCursor.assertUnchanged(c, p, "P1-03 carried cursor while own CutterMenu open");
            menu.setCarried(ItemStack.EMPTY);

            // Codex P1-01: 2-tap armed confirmation (tap 1 arms with glint & 0 consumed, tap 2 crafts & disarms)
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 10, "Tap 1 arms only (0 bamboo blocks consumed)");
            c.assertTrue(
                Boolean.TRUE.equals(menu.getSlot(bambooSlot).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                "Armed slot shows enchantment glint"
            );
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == menu, "Menu stays open after PICKUP confirm craft");
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 9, "PICKUP confirm consumed 1 bamboo block");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 2, "PICKUP confirm produced 2 bamboo planks");
            c.assertFalse(
                Boolean.TRUE.equals(menu.getSlot(bambooSlot).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                "Slot disarms after confirmed craft"
            );

            // QUICK_MOVE batch (tap 1 arms 8x, tap 2 confirms 8x atomically)
            menu.clicked(bambooSlot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 9, "QUICK_MOVE tap 1 arms only (0 consumed)");
            menu.clicked(bambooSlot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertTrue(p.containerMenu == menu, "Menu stays open after QUICK_MOVE batch confirm");
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 1, "QUICK_MOVE consumed 8 bamboo blocks (9 -> 1)");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 18, "QUICK_MOVE produced 16 planks (2 -> 18)");

            // Rapid clicks when only 1 input remains -> crafts 1x cleanly, extra click refuses/stays pinned
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p); // arm final 1x
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p); // confirm final 1x
            c.assertValueEqual(
                findSlotWithRecipe(menu, "ct_bamboo_block_to_bamboo_planks"),
                bambooSlot,
                "P1-01: slot must stay pinned to bamboo block recipe after consuming last input"
            );
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p); // extra click after empty
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 0, "Only 1 block consumed across extra click");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 20, "Extra click yielded exactly 2 planks, zero dupe");
            c.assertValueEqual(
                findSlotWithRecipe(menu, "ct_bamboo_block_to_bamboo_planks"),
                bambooSlot,
                "P1-01: slot remains pinned after extra click"
            );

            // Toggle shortcut (slot 24) & feedback (slot 25) and close (slot 26)
            menu.clicked(24, 0, ContainerInput.PICKUP, p);
            menu.clicked(25, 0, ContainerInput.PICKUP, p);
            CompoundTag surv = GameModes.state(p).getCompoundOrEmpty(StonecutterCraft.STATE_KEY)
                .getCompoundOrEmpty("modes").getCompoundOrEmpty("survival");
            c.assertValueEqual(surv.get("shortcut"), ByteTag.valueOf((byte) 0), "Menu shortcut toggle saved 0");
            c.assertValueEqual(surv.get("feedback"), ByteTag.valueOf((byte) 0), "Menu feedback toggle saved 0");
            menu.clicked(26, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Slot 26 closes CutterMenu");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 8. Close Mid-Action, Foreign Player & Disconnect / Stale Session Safety
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void menuCloseDisconnectAndForeignPlayerSafety(GameTestHelper c) {
        runIsolated(c, "stale-session", s -> {
            var ownerJoin = s.joinSurvival("sc-own", 2);
            var otherJoin = s.joinSurvival("sc-oth", 5);
            ServerPlayer owner = ownerJoin.player;
            ServerPlayer other = otherJoin.player;

            owner.getInventory().setItem(0, new ItemStack(Items.STONE, 4));
            owner.getInventory().setSelectedSlot(0);
            c.assertTrue(StonecutterCraft.openMenu(owner, "hand"), "Owner opens CutterMenu");
            AbstractContainerMenu staleMenu = owner.containerMenu;
            int stoneSlot = findSlotWithRecipe(staleMenu, "sc_stone_to_stone_slab");
            c.assertTrue(stoneSlot >= 0, "Expected stone slab recipe in Hand tab");

            // Foreign player attempting to click or shift-click owner's menu
            StateSnapshot beforeForeign = StateSnapshot.capture(owner);
            StateSnapshot otherBefore = StateSnapshot.capture(other);
            staleMenu.clicked(stoneSlot, 0, ContainerInput.PICKUP, other);
            c.assertTrue(staleMenu.quickMoveStack(other, stoneSlot).isEmpty(), "Foreign quickMoveStack returns EMPTY");
            beforeForeign.assertUnchanged(c, owner, "foreign player click on owner menu");
            otherBefore.assertUnchanged(c, other, "foreign player state untouched");

            // Close menu mid-action -> subsequent click on stale menu does nothing
            owner.closeContainer();
            c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Menu closed");
            StateSnapshot beforeStale = StateSnapshot.capture(owner);
            staleMenu.clicked(stoneSlot, 0, ContainerInput.PICKUP, owner);
            staleMenu.clicked(stoneSlot, 0, ContainerInput.QUICK_MOVE, owner);
            beforeStale.assertUnchanged(c, owner, "stale closed menu clicks");

            // Disconnect safety: re-open, then close connection and invoke craft + stale menu click
            c.assertTrue(StonecutterCraft.openMenu(owner, "hand"), "Re-open menu before disconnect");
            AbstractContainerMenu discMenu = owner.containerMenu;
            ownerJoin.close();
            c.assertValueEqual(
                StonecutterCraft.craft(owner, "sc_stone_to_stone_slab", 1, true),
                StonecutterCraft.Outcome.REFUSED,
                "Disconnected player craft refused safely"
            );
            discMenu.clicked(stoneSlot, 0, ContainerInput.PICKUP, owner);

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 9. Stonecutter Block Shortcut & Cross-Mod UseBlockCallback Safety
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void stonecutterBlockShortcutAndCrossModSafety(GameTestHelper c) {
        runIsolated(c, "block-shortcut", s -> {
            var j = s.joinSurvival("sc-blk", 2);
            ServerPlayer p = j.player;
            BlockPos cutterPos = s.setBlock(2, 2, 4, Blocks.STONECUTTER.defaultBlockState());
            BlockPos fletchPos = s.setBlock(3, 2, 4, Blocks.FLETCHING_TABLE.defaultBlockState());

            // Non-sneak right-click returns PASS
            p.setShiftKeyDown(false);
            p.getInventory().setItem(0, ItemStack.EMPTY);
            p.getInventory().setSelectedSlot(0);
            c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.PASS,
                "Non-sneak right-click on stonecutter returns PASS");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Non-sneak click does not open CutterMenu");

            // Sneak right-click while holding an item returns PASS
            p.setShiftKeyDown(true);
            p.getInventory().setItem(0, new ItemStack(Items.STONE, 1));
            c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.PASS,
                "Sneak click while holding item returns PASS");

            // Sneak off-hand click returns PASS
            p.getInventory().setItem(0, ItemStack.EMPTY);
            c.assertValueEqual(useBlock(p, InteractionHand.OFF_HAND, cutterPos), InteractionResult.PASS,
                "Sneak off-hand click returns PASS");

            // Claude P2-1: Sneak + empty main hand while holding off-hand TORCH returns PASS
            p.getInventory().setItem(40, new ItemStack(Items.TORCH, 1));
            c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.PASS,
                "Claude P2-1: sneak + empty main hand with off-hand torch returns PASS");
            c.assertTrue(p.containerMenu == p.inventoryMenu,
                "Claude P2-1: off-hand torch must not open CutterMenu");
            p.getInventory().setItem(40, ItemStack.EMPTY);

            // Cross-mod check: StonecutterCraft never intercepts Fletching Table (owned by VanillaPlusCraft)
            p.getInventory().setItem(0, ItemStack.EMPTY);
            p.setShiftKeyDown(true);
            InteractionResult fletchRes = useBlock(p, InteractionHand.MAIN_HAND, fletchPos);
            c.assertFalse(StonecutterCraft.isCutterMenu(p.containerMenu), "Fletching Table must never open CutterMenu");
            c.assertValueEqual(fletchRes, InteractionResult.PASS, "Empty-hand sneak click on Fletching Table passes through");

            // Sneak + empty main hand with shortcut ON opens CutterMenu
            c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.SUCCESS,
                "Sneak + empty main hand on stonecutter opens workshop");
            c.assertTrue(StonecutterCraft.isCutterMenu(p.containerMenu), "CutterMenu opened via stonecutter");
            p.closeContainer();

            // Toggle shortcut OFF -> sneak + empty hand returns PASS
            runCmd(p, "cutter shortcut off");
            c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.PASS,
                "Shortcut OFF returns PASS on sneak-click");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu not opened when shortcut OFF");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 10. Spectator Silence, Screen/Adventure Guard & Mode Isolation
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void spectatorSilenceScreenGuardAndModeIsolation(GameTestHelper c) {
        runIsolated(c, "spectator-mode", s -> {
            var j = s.joinSurvival("sc-spec", 2);
            ServerPlayer p = j.player;
            BlockPos cutterPos = s.setBlock(2, 2, 4, Blocks.STONECUTTER.defaultBlockState());

            // Spectator gets return code 0 AND ZERO messages on every command, craft, and sneak-click
            p.setGameMode(GameType.SPECTATOR);
            p.setShiftKeyDown(true);
            j.wire.drain();
            c.assertValueEqual(runCmd(p, "cutter"), 0, "P1-02: spectator /cutter returns 0");
            c.assertValueEqual(runCmd(p, "cutter status"), 0, "P1-02: spectator /cutter status returns 0");
            c.assertValueEqual(runCmd(p, "cutter list"), 0, "P1-02: spectator /cutter list returns 0");
            c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 1"), 0, "P1-02: spectator /cutter craft returns 0");
            c.assertValueEqual(runCmd(p, "cutter shortcut off"), 0, "P1-02: spectator /cutter shortcut off returns 0");
            c.assertValueEqual(runCmd(p, "cutter feedback off"), 0, "P1-02: spectator /cutter feedback off returns 0");
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 1, false),
                StonecutterCraft.Outcome.SPECTATOR, "Direct craft returns SPECTATOR");
            c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.PASS,
                "Spectator sneak-click returns PASS");
            List<String> specMsgs = allMessages(j);
            c.assertTrue(specMsgs.isEmpty(), "Spectator MUST receive ZERO messages, got: " + specMsgs);

            // Adventure GameType in Survival world refused
            p.setGameMode(GameType.ADVENTURE);
            p.getInventory().setItem(0, new ItemStack(Items.STONE, 2));
            StateSnapshot advSnap = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 1, false),
                StonecutterCraft.Outcome.REFUSED, "Adventure GameType refused");
            advSnap.assertUnchanged(c, p, "adventure refusal");

            // Unrelated open ChestMenu screen guard
            p.setGameMode(GameType.SURVIVAL);
            SimpleContainer box = new SimpleContainer(27);
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, box),
                Component.literal("Other Chest")
            ));
            StateSnapshot screenSnap = StateSnapshot.capture(p);
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 1, false),
                StonecutterCraft.Outcome.REFUSED, "Unrelated open screen refuses craft");
            screenSnap.assertUnchanged(c, p, "open chest screen guard");
            p.closeContainer();

            // Survival mutations -> switch to Creative -> assert independent mode state
            runCmd(p, "cutter shortcut off");
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 1, false),
                StonecutterCraft.Outcome.CRAFTED, "Survival craft succeeds");

            GameModes.switchNow(p, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Creative switch for mode isolation", 240, () ->
                GameModes.current(p) == GameModes.Mode.CREATIVE
                    && GameModes.of(p.level()) == GameModes.Mode.CREATIVE
                    && p.isCreative(),
                () -> s.later(5, () -> {
                    if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                    p.setGameMode(GameType.CREATIVE);
                    j.drain();
                    runCmd(p, "cutter status");
                    List<String> crStatus = allMessages(j);
                    c.assertTrue(
                        crStatus.stream().anyMatch(m -> m.contains("Shortcut: ON") && m.contains("Crafts: 0")),
                        "Creative must have independent defaults (Shortcut ON, Crafts 0), got: " + crStatus
                    );
                    CompoundTag modes = GameModes.state(p).getCompoundOrEmpty(StonecutterCraft.STATE_KEY)
                        .getCompoundOrEmpty("modes");
                    CompoundTag sv = modes.getCompoundOrEmpty("survival");
                    c.assertValueEqual(sv.get("shortcut"), ByteTag.valueOf((byte) 0), "Survival retains shortcut OFF");
                    c.assertValueEqual(sv.get("crafts"), LongTag.valueOf(1L), "Survival retains crafts=1L");
                    s.succeed();
                }));
        });
    }

    // -------------------------------------------------------------------------
    // 11. Text Sanitization & Surrogate-Safe Overlay Code-Point Capping
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void textSanitizationAndCodePointCapping(GameTestHelper c) {
        String dirty = "§aHello§l\nWorld\u0007\u200B\u202E\uE000\uF8FF   test§";
        String clean = StonecutterCraft.sanitize(dirty);
        c.assertFalse(clean.contains("§"), "Must strip § pairs and stray §: " + clean);
        c.assertFalse(clean.contains("\n") || clean.contains("\u0007"), "Must strip ISO controls: " + clean);
        c.assertFalse(clean.contains("\u200B") || clean.contains("\u202E"), "Must strip Character.FORMAT: " + clean);
        c.assertFalse(clean.contains("\uE000") || clean.contains("\uF8FF"), "Must strip Bedrock PUA: " + clean);
        c.assertValueEqual(clean, "HelloWorld test", "Expected collapsed sanitized output");

        c.assertValueEqual(StonecutterCraft.sanitize(null), "", "Null sanitizes to empty");
        c.assertValueEqual(StonecutterCraft.sanitize(""), "", "Empty sanitizes to empty");

        // 150 surrogate-pair emojis (300 UTF-16 chars) -> <= 120 code points with ZERO split surrogates
        String emoji = "\uD83D\uDE00".repeat(150);
        String capped = StonecutterCraft.capOverlay("§b" + emoji);
        int codePoints = capped.codePointCount(0, capped.length());
        c.assertValueEqual(codePoints, StonecutterCraft.MAX_OVERLAY_CODE_POINTS, "Overlay capped to 120 code points");
        c.assertValueEqual(capped.length(), 240, "120 emojis == 240 UTF-16 chars (no split pair)");
        c.assertFalse(Character.isHighSurrogate(capped.charAt(capped.length() - 1)), "Must not end on high surrogate");
        c.succeed();
    }

    // -------------------------------------------------------------------------
    // 12. Disk Reload Persistence & Fail-Closed Unknown/Malformed NBT
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void diskReloadPersistenceAndFailClosedUnknownNbt(GameTestHelper c) {
        runIsolated(c, "persistence-nbt", s -> {
            var first = s.joinSurvival("sc-save", 2);
            ServerPlayer p = first.player;

            p.getInventory().setItem(0, new ItemStack(Items.STONE, 2));
            runCmd(p, "cutter shortcut off");
            runCmd(p, "cutter feedback off");
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 2, false),
                StonecutterCraft.Outcome.CRAFTED, "Craft 2x succeeds");

            CompoundTag saved = GameModes.state(p).getCompoundOrEmpty(StonecutterCraft.STATE_KEY).copy();
            c.assertValueEqual(saved.get("format"), IntTag.valueOf(1), "format=1 IntTag");
            CompoundTag surv = saved.getCompoundOrEmpty("modes").getCompoundOrEmpty("survival");
            c.assertValueEqual(surv.get("shortcut"), ByteTag.valueOf((byte) 0), "shortcut=0b");
            c.assertValueEqual(surv.get("feedback"), ByteTag.valueOf((byte) 0), "feedback=0b");
            c.assertValueEqual(surv.get("crafts"), LongTag.valueOf(2L), "crafts=2L (LongTag)");

            // Verify StonecutterCraft.craft(...) itself flushed the .dat snapshot to disk (no manual save!)
            ServerPlayer fromDisk = reloadFromDisk(p);
            c.assertTrue(
                saved.equals(GameModes.state(fromDisk).getCompoundOrEmpty(StonecutterCraft.STATE_KEY)),
                "Exact NBT persisted to .dat on disk"
            );

            // Real disconnect & reconnect
            s.reconnect(first, reconnected -> {
                ServerPlayer rp = reconnected.player;
                rp.setGameMode(GameType.SURVIVAL);
                c.assertTrue(
                    saved.equals(GameModes.state(rp).getCompoundOrEmpty(StonecutterCraft.STATE_KEY)),
                    "Exact NBT persisted across full reconnect"
                );

                // Unknown future format=99 -> fail-closed & byte-for-byte equal!
                CompoundTag future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("future_flag", "keep_me");
                GameModes.state(rp).put(StonecutterCraft.STATE_KEY, future.copy());
                rp.getInventory().setItem(0, new ItemStack(Items.STONE, 1));
                StateSnapshot snapFuture = StateSnapshot.capture(rp);
                reconnected.drain();
                runCmd(rp, "cutter status");
                runCmd(rp, "cutter shortcut on");
                runCmd(rp, "cutter feedback on");
                c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                    StonecutterCraft.Outcome.LOCKED_NBT, "Future NBT locks crafting");
                c.assertFalse(StonecutterCraft.openMenu(rp, null), "Future NBT refuses opening menu");
                c.assertTrue(allMessages(reconnected).stream().anyMatch(m -> m.contains("Locked (newer save)")),
                    "Status reports Locked (newer save)");
                snapFuture.assertUnchanged(c, rp, "unknown future NBT format=99 preserved verbatim");

                // Malformed non-compound tag
                Tag nonCompound = StringTag.valueOf("corrupt_root");
                GameModes.state(rp).put(StonecutterCraft.STATE_KEY, nonCompound.copy());
                StateSnapshot snapStr = StateSnapshot.capture(rp);
                c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                    StonecutterCraft.Outcome.LOCKED_NBT, "Non-compound tag fails closed");
                runCmd(rp, "cutter shortcut off");
                snapStr.assertUnchanged(c, rp, "non-compound tag preserved verbatim");

                // Malformed boolean ByteTag(2)
                CompoundTag badBool = new CompoundTag();
                badBool.putInt("format", 1);
                CompoundTag badModes = new CompoundTag();
                CompoundTag badSv = new CompoundTag();
                badSv.putByte("shortcut", (byte) 2);
                badModes.put("survival", badSv);
                badBool.put("modes", badModes);
                GameModes.state(rp).put(StonecutterCraft.STATE_KEY, badBool.copy());
                StateSnapshot snapBool = StateSnapshot.capture(rp);
                c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                    StonecutterCraft.Outcome.LOCKED_NBT, "ByteTag(2) fails closed");
                runCmd(rp, "cutter shortcut on");
                snapBool.assertUnchanged(c, rp, "malformed ByteTag(2) preserved verbatim");

                // Malformed negative crafts IntTag(-5) & LongTag(-5L)
                CompoundTag badCraftsInt = new CompoundTag();
                badCraftsInt.putInt("format", 1);
                CompoundTag badModes2 = new CompoundTag();
                CompoundTag badSv2 = new CompoundTag();
                badSv2.putInt("crafts", -5);
                badModes2.put("survival", badSv2);
                badCraftsInt.put("modes", badModes2);
                GameModes.state(rp).put(StonecutterCraft.STATE_KEY, badCraftsInt.copy());
                StateSnapshot snapCrafts = StateSnapshot.capture(rp);
                c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                    StonecutterCraft.Outcome.LOCKED_NBT, "Negative IntTag crafts fails closed");
                runCmd(rp, "cutter feedback off");
                snapCrafts.assertUnchanged(c, rp, "malformed negative IntTag crafts preserved verbatim");

                CompoundTag badCraftsLong = new CompoundTag();
                badCraftsLong.putInt("format", 1);
                CompoundTag badModes3 = new CompoundTag();
                CompoundTag badSv3 = new CompoundTag();
                badSv3.putLong("crafts", -5L);
                badModes3.put("survival", badSv3);
                badCraftsLong.put("modes", badModes3);
                GameModes.state(rp).put(StonecutterCraft.STATE_KEY, badCraftsLong.copy());
                StateSnapshot snapCraftsLong = StateSnapshot.capture(rp);
                c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                    StonecutterCraft.Outcome.LOCKED_NBT, "Negative LongTag crafts fails closed");
                snapCraftsLong.assertUnchanged(c, rp, "malformed negative LongTag crafts preserved verbatim");

                // P1-02 strict NBT key allowlist: unknown top-level key
                CompoundTag extraTop = new CompoundTag();
                extraTop.putInt("format", 1);
                extraTop.putInt("extra_top", 1);
                // Unknown mode key
                CompoundTag unknownMode = new CompoundTag();
                unknownMode.putInt("format", 1);
                CompoundTag umModes = new CompoundTag();
                CompoundTag umEntry = new CompoundTag();
                umEntry.putByte("shortcut", (byte) 1);
                umModes.put("future_mode", umEntry);
                unknownMode.put("modes", umModes);
                // Mismatched-case mode key (SURVIVAL vs survival)
                CompoundTag badCaseMode = new CompoundTag();
                badCaseMode.putInt("format", 1);
                CompoundTag bcModes = new CompoundTag();
                CompoundTag bcEntry = new CompoundTag();
                bcEntry.putByte("shortcut", (byte) 0);
                bcModes.put("SURVIVAL", bcEntry);
                badCaseMode.put("modes", bcModes);
                // Unknown field inside mode entry
                CompoundTag extraField = new CompoundTag();
                extraField.putInt("format", 1);
                CompoundTag efModes = new CompoundTag();
                CompoundTag efEntry = new CompoundTag();
                efEntry.putByte("shortcut", (byte) 1);
                efEntry.putInt("unknown_field", 1);
                efModes.put("survival", efEntry);
                extraField.put("modes", efModes);

                for (CompoundTag strictBad : List.of(extraTop, unknownMode, badCaseMode, extraField)) {
                    GameModes.state(rp).put(StonecutterCraft.STATE_KEY, strictBad.copy());
                    StateSnapshot strictSnap = StateSnapshot.capture(rp);
                    c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                        StonecutterCraft.Outcome.LOCKED_NBT, "P1-02 strict allowlist locks: " + strictBad);
                    c.assertFalse(StonecutterCraft.openMenu(rp, null),
                        "P1-02 strict allowlist refuses menu: " + strictBad);
                    strictSnap.assertUnchanged(c, rp, "P1-02 strict allowlist preserved verbatim: " + strictBad);
                }

                s.succeed();
            });
        });
    }

    // -------------------------------------------------------------------------
    // 13. Round 2: WorldBorder, Cold Chunk, Out-of-Bounds Pos, Corrupt/Wrong-Type Mode & /cutter help
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void round2SpatialBorderColdChunkCorruptModeAndHelp(GameTestHelper c) {
        runIsolated(c, "r2-spatial-mode", s -> {
            var j = s.joinSurvival("sc-r2s", 2);
            ServerPlayer p = j.player;
            BlockPos cutterPos = s.setBlock(2, 2, 4, Blocks.STONECUTTER.defaultBlockState());
            p.getInventory().setItem(0, new ItemStack(Items.STONE, 2));
            p.setShiftKeyDown(true);

            // /cutter help in Survival returns 1 with sanitized help text
            j.wire.drain();
            c.assertValueEqual(runCmd(p, "cutter help"), 1, "/cutter help returns 1 in Survival");
            List<String> helpMsgs = allMessages(j);
            c.assertFalse(helpMsgs.isEmpty(), "/cutter help emits help lines");
            for (String line : helpMsgs) {
                c.assertFalse(line.contains("§"), "Help line sanitized: " + line);
            }

            // /cutter help as Spectator returns 0 with ZERO messages
            p.setGameMode(GameType.SPECTATOR);
            j.wire.drain();
            c.assertValueEqual(runCmd(p, "cutter help"), 0, "Spectator /cutter help returns 0");
            c.assertTrue(allMessages(j).isEmpty(), "Spectator /cutter help sends ZERO messages");
            p.setGameMode(GameType.SURVIVAL);

            // Codex Section 4 rigor: clear BOTH main hand AND offhand, prove positive control first!
            p.getInventory().setItem(0, ItemStack.EMPTY);
            p.getInventory().setItem(40, ItemStack.EMPTY);
            p.getInventory().setSelectedSlot(0);
            c.assertValueEqual(
                StonecutterCraft.onUseBlock(p, p.level(), InteractionHand.MAIN_HAND, hitAt(cutterPos)),
                InteractionResult.SUCCESS,
                "Positive control: empty-hand sneak on nearby loaded stonecutter succeeds"
            );
            c.assertTrue(StonecutterCraft.isCutterMenu(p.containerMenu), "Positive control opened CutterMenu");
            p.closeContainer();

            // Cold chunk zero-load check (P2-04): invoke StonecutterCraft.onUseBlock directly so
            // pre-existing unguarded UseBlockCallback listeners don't load chunk (500, 500).
            c.assertTrue(s.level.getChunkSource().getChunkNow(500, 500) == null, "Chunk (500,500) starts unloaded");
            BlockPos farPos = new BlockPos(500 << 4, 64, 500 << 4);
            c.assertValueEqual(
                StonecutterCraft.onUseBlock(p, p.level(), InteractionHand.MAIN_HAND, hitAt(farPos)),
                InteractionResult.PASS,
                "Cold chunk sneak-click returns PASS"
            );
            c.assertTrue(s.level.getChunkSource().getChunkNow(500, 500) == null,
                "P2-04: StonecutterCraft.onUseBlock must NOT load unloaded chunk (500,500)");

            // Codex CLI out-of-packed-bounds BlockPos (Y = 2048) returns PASS safely
            c.assertValueEqual(
                StonecutterCraft.onUseBlock(p, p.level(), InteractionHand.MAIN_HAND, hitAt(new BlockPos(0, 2048, 0))),
                InteractionResult.PASS,
                "Out-of-packed-bounds Y=2048 returns PASS safely"
            );
            p.getInventory().setItem(0, new ItemStack(Items.STONE, 2));

            // P1-01 WorldBorder refusal (restored in try/finally + onClose safety net)
            WorldBorder border = s.level.getWorldBorder();
            double origX = border.getCenterX();
            double origZ = border.getCenterZ();
            double origSize = border.getSize();
            s.onClose(() -> {
                border.setCenter(origX, origZ);
                border.setSize(origSize);
            });
            try {
                border.setCenter(p.getX() + 5000.0, p.getZ() + 5000.0);
                border.setSize(10.0);
                c.assertFalse(border.isWithinBounds(p.blockPosition()), "Player is outside shrunken border");
                StateSnapshot bSnap = StateSnapshot.capture(p);
                c.assertValueEqual(runCmd(p, "cutter"), 0, "P1-01 border: /cutter returns 0");
                c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 1"), 0, "P1-01 border: craft returns 0");
                c.assertValueEqual(runCmd(p, "cutter status"), 0, "P1-01 border: status returns 0");
                c.assertValueEqual(runCmd(p, "cutter list"), 0, "P1-01 border: list returns 0");
                c.assertValueEqual(runCmd(p, "cutter help"), 0, "P1-01 border: help returns 0");
                c.assertValueEqual(useBlock(p, InteractionHand.MAIN_HAND, cutterPos), InteractionResult.PASS,
                    "P1-01 border: stonecutter sneak-click returns PASS");
                bSnap.assertUnchanged(c, p, "P1-01 outside world border");
            } finally {
                border.setCenter(origX, origZ);
                border.setSize(origSize);
            }

            // P1-04 / P2-04 / Codex CLI: corrupt active, wrong-type IntTag(1), mode-world mismatch & TRANSITIONS
            Tag origActive = GameModes.state(p).get("active") != null ? GameModes.state(p).get("active").copy() : null;
            try {
                // 1) CORRUPTED_FUTURE_MODE
                GameModes.state(p).putString("active", "CORRUPTED_FUTURE_MODE");
                StateSnapshot cSnap1 = StateSnapshot.capture(p);
                c.assertValueEqual(runCmd(p, "cutter"), 0, "Corrupt active: /cutter returns 0");
                c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 1"), 0, "Corrupt active: craft returns 0");
                c.assertValueEqual(runCmd(p, "cutter status"), 0, "Corrupt active: status returns 0");
                c.assertValueEqual(runCmd(p, "cutter list"), 0, "Corrupt active: list returns 0");
                c.assertValueEqual(runCmd(p, "cutter help"), 0, "Corrupt active: help returns 0");
                cSnap1.assertUnchanged(c, p, "corrupt active string");

                // 2) Wrong-type active = IntTag(1) (Codex CLI alert: must NOT fall back to SURVIVAL!)
                GameModes.state(p).putInt("active", 1);
                StateSnapshot cSnap2 = StateSnapshot.capture(p);
                c.assertValueEqual(runCmd(p, "cutter"), 0, "IntTag active: /cutter returns 0");
                c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 1"), 0, "IntTag active: craft returns 0");
                c.assertValueEqual(runCmd(p, "cutter status"), 0, "IntTag active: status returns 0");
                c.assertValueEqual(runCmd(p, "cutter list"), 0, "IntTag active: list returns 0");
                c.assertValueEqual(runCmd(p, "cutter help"), 0, "IntTag active: help returns 0");
                cSnap2.assertUnchanged(c, p, "wrong-type active IntTag(1)");

                // 3) Mode-world mismatch (CREATIVE in Survival overworld)
                GameModes.state(p).putString("active", "CREATIVE");
                StateSnapshot cSnap3 = StateSnapshot.capture(p);
                c.assertValueEqual(runCmd(p, "cutter"), 0, "Mode mismatch: /cutter returns 0");
                c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 1"), 0, "Mode mismatch: craft returns 0");
                c.assertValueEqual(runCmd(p, "cutter status"), 0, "Mode mismatch: status returns 0");
                c.assertValueEqual(runCmd(p, "cutter list"), 0, "Mode mismatch: list returns 0");
                c.assertValueEqual(runCmd(p, "cutter help"), 0, "Mode mismatch: help returns 0");
                cSnap3.assertUnchanged(c, p, "mode-world mismatch");
            } finally {
                if (origActive != null) GameModes.state(p).put("active", origActive);
                else GameModes.state(p).remove("active");
            }

            // 4) Active GameModes.TRANSITIONS
            UUID id = p.getUUID();
            GameModes.TRANSITIONS.add(id);
            try {
                StateSnapshot tSnap = StateSnapshot.capture(p);
                c.assertValueEqual(runCmd(p, "cutter"), 0, "TRANSITIONS: /cutter returns 0");
                c.assertValueEqual(runCmd(p, "cutter craft sc_stone_to_stone_slab 1"), 0, "TRANSITIONS: craft returns 0");
                c.assertValueEqual(runCmd(p, "cutter status"), 0, "TRANSITIONS: status returns 0");
                c.assertValueEqual(runCmd(p, "cutter list"), 0, "TRANSITIONS: list returns 0");
                c.assertValueEqual(runCmd(p, "cutter help"), 0, "TRANSITIONS: help returns 0");
                tSnap.assertUnchanged(c, p, "GameModes.TRANSITIONS active");
            } finally {
                GameModes.TRANSITIONS.remove(id);
            }

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 14. Round 2: Refusal Rate-Limit, Stale Recipe Invalidation & Legacy IntTag Migration
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void round2RateLimitStaleRecipeAndLegacyIntMigration(GameTestHelper c) {
        runIsolated(c, "r2-rl-stale-mig", s -> {
            var j = s.joinSurvival("sc-r2m", 2);
            ServerPlayer p = j.player;

            // P2-03: Legacy format=1 with IntTag(3) reads "Crafts: 3" and upgrades to LongTag(4L) on next craft
            CompoundTag legacy = new CompoundTag();
            legacy.putInt("format", 1);
            CompoundTag legModes = new CompoundTag();
            CompoundTag legSv = new CompoundTag();
            legSv.putByte("shortcut", (byte) 1);
            legSv.putByte("feedback", (byte) 1);
            legSv.putInt("crafts", 3);
            legModes.put("survival", legSv);
            legacy.put("modes", legModes);
            GameModes.state(p).put(StonecutterCraft.STATE_KEY, legacy.copy());

            j.wire.drain();
            c.assertValueEqual(runCmd(p, "cutter status"), 1, "Legacy IntTag(3) status succeeds");
            List<String> legMsgs = allMessages(j);
            c.assertTrue(legMsgs.stream().anyMatch(m -> m.contains("Crafts: 3")),
                "Legacy IntTag(3) reads as Crafts: 3, got: " + legMsgs);

            p.getInventory().setItem(0, new ItemStack(Items.STONE, 1));
            c.assertValueEqual(StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 1, false),
                StonecutterCraft.Outcome.CRAFTED, "Craft upgrades legacy IntTag(3)");
            CompoundTag migratedSv = GameModes.state(p).getCompoundOrEmpty(StonecutterCraft.STATE_KEY)
                .getCompoundOrEmpty("modes").getCompoundOrEmpty("survival");
            c.assertValueEqual(migratedSv.get("crafts"), LongTag.valueOf(4L),
                "P2-03: Legacy IntTag(3) migrated to LongTag(4L)");

            // P2-04 & Codex Sec 4: Stale recipe with SAME ID and CHANGED RATIO (1 -> 9 instead of 1 -> 2)
            p.getInventory().setItem(0, new ItemStack(Items.STONE, 4));
            c.assertTrue(StonecutterCraft.openMenu(p, "stonecutter"), "Open Stonecutter tab");
            AbstractContainerMenu menu = p.containerMenu;
            StonecutterCraft.RecipeEntry staleSameId = new StonecutterCraft.RecipeEntry(
                "sc_stone_to_stone_slab",
                StonecutterCraft.RecipeSource.STONECUTTER,
                Items.STONE, 1, Items.STONE_SLAB, 9
            );
            StonecutterCraft.replaceDisplayedRecipeForTest(menu, 0, staleSameId);
            StateSnapshot beforeStaleClick = StateSnapshot.capture(p);
            menu.clicked(0, 0, ContainerInput.PICKUP, p);
            beforeStaleClick.assertUnchanged(c, p, "P2-04 same-ID changed-ratio stale recipe mutates nothing");
            c.assertTrue(
                menu.getSlot(0).getItem().getHoverName().getString().contains("-> 2")
                    || findSlotWithRecipe(menu, "sc_stone_to_stone_slab") != 0
                    || !menu.getSlot(0).getItem().getHoverName().getString().contains("-> 9"),
                "P2-04 stale changed-ratio slot refreshed away from 1 -> 9"
            );
            p.closeContainer();

            // P2-01: Refusal rate-limiting (<= 1 refusal message per 20 ticks)
            StonecutterCraft.clearRuntimeStateForTest();
            j.wire.drain();
            c.assertValueEqual(StonecutterCraft.craft(p, "no_such_recipe_rl1", 1, false),
                StonecutterCraft.Outcome.UNKNOWN_RECIPE, "First refusal triggers");
            c.assertValueEqual(StonecutterCraft.craft(p, "no_such_recipe_rl2", 1, false),
                StonecutterCraft.Outcome.UNKNOWN_RECIPE, "Second same-tick refusal triggers");
            List<String> burstMsgs = allMessages(j);
            c.assertTrue(burstMsgs.size() == 1,
                "P2-01: Expected exactly 1 refusal message in same tick burst, got " + burstMsgs.size() + ": " + burstMsgs);

            s.later(21, () -> {
                j.wire.drain();
                c.assertValueEqual(StonecutterCraft.craft(p, "no_such_recipe_rl3", 1, false),
                    StonecutterCraft.Outcome.UNKNOWN_RECIPE, "Post-cooldown refusal triggers");
                List<String> afterCooldown = allMessages(j);
                c.assertTrue(afterCooldown.size() == 1,
                    "P2-01: Expected new refusal message after 21 ticks, got " + afterCooldown.size() + ": " + afterCooldown);
                s.succeed();
            });
        });
    }

    // -------------------------------------------------------------------------
    // 15. Round 3: Claude P2-2/P2-3 & ChatGPT P2-02 (Touch 64x, InventorySummary, Slot Order)
    // -------------------------------------------------------------------------

    private static int readReadyFromLore(AbstractContainerMenu menu, int slot) {
        var lore = menu.getSlot(slot).getItem().get(DataComponents.LORE);
        if (lore == null) return -1;
        for (Component line : lore.lines()) {
            String text = line.getString();
            if (text.startsWith("Ready: ")) {
                int xIdx = text.indexOf('x', 7);
                if (xIdx > 7) return Integer.parseInt(text.substring(7, xIdx));
            }
        }
        return -1;
    }

    @GameTest(maxTicks = 1200)
    public void round3TouchBatchCycleInventorySummaryAndSlotOrder(GameTestHelper c) {
        runIsolated(c, "r3-batch-summary", s -> {
            var j = s.joinSurvival("sc-r3", 2);
            ServerPlayer p = j.player;
            var bamboo = StonecutterCraft.findRecipe(s.level, "ct_bamboo_block_to_bamboo_planks");
            var oak = StonecutterCraft.findRecipe(s.level, "ct_oak_log_to_oak_planks");
            c.assertTrue(bamboo != null && oak != null, "Expected bamboo and oak recipes");

            // Claude P2-2: Single normal PICKUP tap in 64x batch mode crafts 64 BAMBOO_BLOCK -> 128 BAMBOO_PLANKS
            p.getInventory().setItem(0, new ItemStack(Items.BAMBOO_BLOCK, 64));
            p.getInventory().setSelectedSlot(0);
            c.assertTrue(StonecutterCraft.openMenu(p, "hand"), "Open Hand tab");
            AbstractContainerMenu menu = p.containerMenu;
            int bambooSlot = findSlotWithRecipe(menu, bamboo.id());
            c.assertTrue(bambooSlot >= 0, "Expected bamboo recipe on Hand tab");
            c.assertValueEqual(readReadyFromLore(menu, bambooSlot), 64, "Lore Ready matches 64x");
            // Cycle 1x -> 8x -> 64x
            menu.clicked(22, 0, ContainerInput.PICKUP, p);
            menu.clicked(22, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getSlot(22).getItem().getCount(), 64, "Batch mode set to 64x");
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p); // arm 64x
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 64, "64x tap 1 arms only (0 consumed)");
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p); // confirm 64x
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 0, "Confirmed 64x tap consumed all 64 bamboo blocks");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 128, "Confirmed 64x tap produced exact 128 bamboo planks");
            c.assertTrue(s.nearbyDrops(p).isEmpty(), "Zero overflow drops on 64x craft");

            // Full inventory where NO k>=1 can fit (35 dirt + 33 BAMBOO_BLOCK -> 66 planks > 64 in 1 slot!)
            p.getInventory().clearContent();
            fillWithDirt(p, 0, 35);
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 33));
            StateSnapshot beforeRefuse64 = StateSnapshot.capture(p);
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            beforeRefuse64.assertUnchanged(c, p, "Claude P2-2: 64x tap refuses when no batch size fits");
            p.closeContainer();

            // Claude P2-3: Non-monotone full-inventory parity (35 dirt + 2 OAK_LOG -> k=1 fails, k=2 frees slot -> 2!)
            p.getInventory().clearContent();
            fillWithDirt(p, 0, 35);
            p.getInventory().setItem(35, new ItemStack(Items.OAK_LOG, 2));
            c.assertValueEqual(
                StonecutterCraft.maxBatchCraftableForTest(p, oak, 64), 2,
                "Claude P2-3: 35 dirt + 2 OAK_LOG must return exact 2 (k=1 fails, k=2 frees slot)"
            );
            c.assertValueEqual(StonecutterCraft.craft(p, oak.id(), 1, false), StonecutterCraft.Outcome.NO_ROOM,
                "Claude P2-3: k=1 truly has NO_ROOM");
            c.assertValueEqual(StonecutterCraft.craft(p, oak.id(), 2, false), StonecutterCraft.Outcome.CRAFTED,
                "Claude P2-3: k=2 succeeds into freed slot");
            c.assertValueEqual(countMain(p, Items.OAK_PLANKS), 8, "Claude P2-3: exact 8 oak planks");

            // Claude P2-3: Partial merge checks (non-monotone 63+2 -> 2; overflowing 63+33 -> 0; exact 62+1 -> 1)
            p.getInventory().clearContent();
            fillWithDirt(p, 0, 34);
            p.getInventory().setItem(34, new ItemStack(Items.BAMBOO_PLANKS, 63));
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 2));
            c.assertValueEqual(StonecutterCraft.maxBatchCraftableForTest(p, bamboo, 64), 2,
                "Claude P2-3: partial stack 63 planks + 2 blocks frees slot 35 at k=2 (returns 2)");
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 33));
            c.assertValueEqual(StonecutterCraft.maxBatchCraftableForTest(p, bamboo, 64), 0,
                "Claude P2-3: partial stack 63 planks + 33 blocks exceeds 65 spaces (returns 0)");
            p.getInventory().setItem(34, new ItemStack(Items.BAMBOO_PLANKS, 62));
            p.getInventory().setItem(35, new ItemStack(Items.BAMBOO_BLOCK, 1));
            c.assertValueEqual(StonecutterCraft.maxBatchCraftableForTest(p, bamboo, 64), 1,
                "Claude P2-3: partial stack with 2 spaces and 1 block returns 1");

            // Claude P2-3: Oversized stack returns 0
            p.getInventory().clearContent();
            ItemStack oversized = new ItemStack(Items.OAK_LOG, 64);
            oversized.setCount(65);
            p.getInventory().setItem(0, oversized);
            c.assertValueEqual(StonecutterCraft.maxBatchCraftableForTest(p, oak, 64), 0,
                "Claude P2-3: oversized stack returns 0");

            // ChatGPT P2-02: Smallest-stack-first slot-order sensitivity
            // [slot 0 = 64 BAMBOO_BLOCK, slot 1 = 1 BAMBOO_BLOCK, slots 2..35 = 64 STONE]
            p.getInventory().clearContent();
            p.getInventory().setItem(0, new ItemStack(Items.BAMBOO_BLOCK, 64));
            p.getInventory().setItem(1, new ItemStack(Items.BAMBOO_BLOCK, 1));
            for (int i = 2; i < MAIN_SLOTS; i++) {
                p.getInventory().setItem(i, new ItemStack(Items.STONE, 64));
            }
            p.getInventory().setSelectedSlot(0);
            c.assertValueEqual(
                StonecutterCraft.maxBatchCraftableForTest(p, bamboo, 64), 32,
                "ChatGPT P2-02: smallest-stack-first frees slot 1 so exact max batch is 32 (64 planks in slot 1)"
            );
            c.assertTrue(StonecutterCraft.openMenu(p, "hand"), "Open Hand tab for lore Ready parity");
            int slotOrderIdx = findSlotWithRecipe(p.containerMenu, bamboo.id());
            c.assertTrue(slotOrderIdx >= 0, "Bamboo recipe visible on Hand tab");
            c.assertValueEqual(readReadyFromLore(p.containerMenu, slotOrderIdx), 32,
                "ChatGPT P2-02: CutterMenu lore Ready matches maxBatchCraftableForTest (32)");
            p.closeContainer();

            c.assertValueEqual(
                StonecutterCraft.craft(p, bamboo.id(), 1, false),
                StonecutterCraft.Outcome.CRAFTED,
                "ChatGPT P2-02: craft(1) succeeds via smallest-stack-first slot 1"
            );
            c.assertTrue(p.getInventory().getItem(0).is(Items.BAMBOO_BLOCK)
                && p.getInventory().getItem(0).getCount() == 64,
                "ChatGPT P2-02: slot 0 stays untouched at 64 BAMBOO_BLOCK");
            c.assertTrue(p.getInventory().getItem(1).is(Items.BAMBOO_PLANKS)
                && p.getInventory().getItem(1).getCount() == 2,
                "ChatGPT P2-02: slot 1 freed and holds 2 BAMBOO_PLANKS");
            c.assertTrue(s.nearbyDrops(p).isEmpty(), "ChatGPT P2-02: zero drops");

            s.succeed();
        });
    }

    // -------------------------------------------------------------------------
    // 16. Round 3 Codex CLI: Delayed-Tap Regression, Actor-Only Sound, Exact 53-Edge Cycle & LIMITED_CRAFTING
    // -------------------------------------------------------------------------

    @GameTest(maxTicks = 1200)
    public void round3CodexDelayedTapSoundCycleAndLimitedCrafting(GameTestHelper c) {
        runIsolated(c, "r3-codex", s -> {
            // 1) Codex P2-06: exact BigInteger SCC detector catches synthetic 53-edge sub-1e-12 profit cycle
            List<Item> pool = new ArrayList<>();
            for (Identifier key : BuiltInRegistries.ITEM.keySet()) {
                if (!"minecraft".equals(key.getNamespace())) continue;
                Item it = BuiltInRegistries.ITEM.getValue(key);
                if (it != null && it != Items.AIR) {
                    pool.add(it);
                    if (pool.size() == 53) break;
                }
            }
            c.assertValueEqual(pool.size(), 53, "Need 53 distinct vanilla items for synthetic ring");
            // Exact product: (2000001^2) / (2000000 * 2000002) = 1 + 1 / 4000004000000 (~2.5e-13 > 0, < 1e-12!)
            List<StonecutterCraft.RecipeEntry> tinyGainRing = new ArrayList<>(53);
            for (int i = 0; i < 53; i++) {
                Item from = pool.get(i);
                Item to = pool.get((i + 1) % 53);
                int inCnt = (i == 0) ? 2_000_000 : (i == 1) ? 2_000_002 : 1;
                int outCnt = (i == 0 || i == 1) ? 2_000_001 : 1;
                tinyGainRing.add(new StonecutterCraft.RecipeEntry(
                    "syn_" + i, StonecutterCraft.RecipeSource.STONECUTTER, from, inCnt, to, outCnt
                ));
            }
            c.assertTrue(
                StonecutterCraft.hasExactProfitCycleForTest(tinyGainRing),
                "Codex P2-06: exact BigInteger SCC must catch synthetic 53-edge sub-1e-12 profit cycle"
            );
            List<StonecutterCraft.RecipeEntry> neutralRing = List.of(
                new StonecutterCraft.RecipeEntry("n1", StonecutterCraft.RecipeSource.CRAFTING_TABLE, pool.get(0), 9, pool.get(1), 1),
                new StonecutterCraft.RecipeEntry("n2", StonecutterCraft.RecipeSource.CRAFTING_TABLE, pool.get(1), 1, pool.get(0), 9)
            );
            c.assertFalse(
                StonecutterCraft.hasExactProfitCycleForTest(neutralRing),
                "Codex P2-06: exact 9:1 + 1:9 neutral ring must NOT be flagged"
            );

            // 2) Codex P1-01: Delayed-tap regression + disabled Prev on page 1 is a genuine no-op
            var actorJoin = s.joinSurvival("sc-act", 2);
            var specJoin = s.joinSurvival("sc-sp2", 3);
            ServerPlayer p = actorJoin.player;
            ServerPlayer spec = specJoin.player;
            spec.setGameMode(GameType.SPECTATOR);

            p.getInventory().setItem(0, new ItemStack(Items.BAMBOO_BLOCK, 2));
            p.getInventory().setItem(1, new ItemStack(Items.ANDESITE, 2));
            p.getInventory().setSelectedSlot(0);
            c.assertTrue(StonecutterCraft.openMenu(p, "hand"), "Open Hand tab");
            AbstractContainerMenu menu = p.containerMenu;
            // Tap slot 0 (arms bamboo, zero consumed)
            menu.clicked(0, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 2, "Delayed-tap test: tap 1 arms bamboo only");
            c.assertTrue(
                Boolean.TRUE.equals(menu.getSlot(0).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                "Slot 0 armed with glint"
            );
            // Disabled Prev on page 1 is a genuine no-op (keeps slot 0 armed!)
            menu.clicked(21, 0, ContainerInput.PICKUP, p);
            c.assertTrue(
                Boolean.TRUE.equals(menu.getSlot(0).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                "Codex P1-01: disabled Prev on page 1 must NOT disarm slot 0"
            );
            // Switch to Stonecutter tab (bumps viewRevision, slot 0 is now a completely different recipe!)
            menu.clicked(19, 0, ContainerInput.PICKUP, p);
            StateSnapshot beforeDelayedTap = StateSnapshot.capture(p);
            menu.clicked(0, 0, ContainerInput.PICKUP, p); // delayed tap lands on new tab's slot 0!
            beforeDelayedTap.assertUnchanged(c, p, "Codex P1-01: delayed tap after tab switch MUST consume zero items");
            c.assertTrue(
                Boolean.TRUE.equals(menu.getSlot(0).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                "Codex P1-01: delayed tap only arms new tab's slot 0"
            );
            p.closeContainer();

            // 3) Codex P2-04: Actor-only sound packet (nearby Spectator receives ZERO chat/overlay/sound)
            p.getInventory().setItem(0, new ItemStack(Items.STONE, 2));
            actorJoin.wire.drain();
            specJoin.wire.drain();
            c.assertValueEqual(
                StonecutterCraft.craft(p, "sc_stone_to_stone_slab", 1, false),
                StonecutterCraft.Outcome.CRAFTED,
                "Craft with feedback=ON succeeds"
            );
            List<Packet<?>> actorFlat = new ArrayList<>();
            for (Packet<?> pkt : actorJoin.wire.drain()) flatten(pkt, actorFlat);
            boolean actorGotSound = actorFlat.stream().anyMatch(ClientboundSoundPacket.class::isInstance);
            c.assertTrue(actorGotSound, "Codex P2-04: actor receives ClientboundSoundPacket on craft");

            List<Packet<?>> specFlat = new ArrayList<>();
            for (Packet<?> pkt : specJoin.wire.drain()) flatten(pkt, specFlat);
            boolean specLeaked = specFlat.stream().anyMatch(pkt ->
                pkt instanceof ClientboundSoundPacket
                    || pkt instanceof ClientboundSystemChatPacket
                    || pkt.getClass().getSimpleName().contains("ActionBar")
            );
            c.assertFalse(specLeaked, "Codex P2-04: nearby Spectator must receive ZERO chat/overlay/sound packets");

            // 4) Codex P2-01: GameRules.LIMITED_CRAFTING refuses locked recipe cleanly (restored in try/finally)
            var limJoin = s.joinSurvival("sc-lim", 5);
            ServerPlayer lim = limJoin.player;
            var copperKey = net.minecraft.resources.ResourceKey.create(
                Registries.RECIPE,
                Identifier.withDefaultNamespace("cut_copper_from_copper_block_stonecutting")
            );
            var copperHolder = s.level.getServer().getRecipeManager().byKey(copperKey).orElse(null);
            if (copperHolder != null && lim.getRecipeBook().contains(copperKey)) {
                lim.resetRecipes(List.of(copperHolder));
            }
            var copperEntry = StonecutterCraft.findRecipe(s.level, "sc_copper_block_to_cut_copper");
            c.assertTrue(copperEntry != null, "Expected sc_copper_block_to_cut_copper recipe");
            lim.getInventory().setItem(0, new ItemStack(copperEntry.input(), 1));
            var rules = s.level.getGameRules();
            boolean origLimited = Boolean.TRUE.equals(rules.get(GameRules.LIMITED_CRAFTING));
            s.onClose(() -> rules.set(GameRules.LIMITED_CRAFTING, origLimited, s.level.getServer()));
            try {
                rules.set(GameRules.LIMITED_CRAFTING, true, s.level.getServer());
                StateSnapshot limSnap = StateSnapshot.capture(lim);
                c.assertFalse(lim.getRecipeBook().contains(copperKey),
                    "Fresh player should not have " + copperKey + " unlocked");
                c.assertValueEqual(
                    runCmd(lim, "cutter craft sc_copper_block_to_cut_copper 1"),
                    0,
                    "Codex P2-01: LIMITED_CRAFTING=true refuses unlocked recipe"
                );
                limSnap.assertUnchanged(c, lim, "Codex P2-01: LIMITED_CRAFTING refusal mutates nothing");
            } finally {
                rules.set(GameRules.LIMITED_CRAFTING, origLimited, s.level.getServer());
            }

            s.succeed();
        });
    }
}
