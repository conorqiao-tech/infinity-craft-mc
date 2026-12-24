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
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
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
            try {
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try {
                        undo.get(i).run();
                    } catch (Throwable ignored) {}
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
                    } catch (Throwable ignored) {}
                }
                List<Map.Entry<BlockPos, BlockState>> entries = new ArrayList<>(savedBlocks.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    var e = entries.get(i);
                    level.setBlock(e.getKey(), e.getValue(), QUIET);
                }
                StonecutterCraft.clearRuntimeStateForTest();
            } finally {
                level.getChunkSource().removeTicketWithRadius(ticket, chunk, 2);
            }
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
            menu.clicked(22, 0, ContainerInput.PICKUP, p); // Status refresh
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
            menu.clicked(bambooSlot, 2, ContainerInput.PICKUP, p);   // invalid button
            menu.clicked(-1, 0, ContainerInput.PICKUP, p);           // negative slot
            menu.clicked(-999, 0, ContainerInput.PICKUP, p);         // outside slot
            menu.clicked(27, 0, ContainerInput.PICKUP, p);           // player inv slot index in menu click
            menu.clicked(53, 0, ContainerInput.PICKUP, p);           // out of range slot
            beforeRefusals.assertUnchanged(c, p, "menu illegal action/slot refusals");

            // Non-empty cursor refusal
            menu.setCarried(new ItemStack(Items.EMERALD, 3));
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getCarried().getCount(), 3, "Cursor preserved on non-empty cursor refusal");
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 10, "No craft with non-empty cursor");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 0, "No planks crafted with non-empty cursor");
            menu.setCarried(ItemStack.EMPTY);

            // PICKUP crafts 1x and updates in place without closing menu
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == menu, "Menu stays open after PICKUP craft");
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 9, "PICKUP consumed 1 bamboo block");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 2, "PICKUP produced 2 bamboo planks");

            // QUICK_MOVE batch crafts up to QUICK_MOVE_BATCH (8x) atomically
            menu.clicked(bambooSlot, 0, ContainerInput.QUICK_MOVE, p);
            c.assertTrue(p.containerMenu == menu, "Menu stays open after QUICK_MOVE batch");
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 1, "QUICK_MOVE consumed 8 bamboo blocks (9 -> 1)");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 18, "QUICK_MOVE produced 16 planks (2 -> 18)");

            // Rapid double-click when only 1 input remains -> second click refuses cleanly, zero dupe
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(
                findSlotWithRecipe(menu, "ct_bamboo_block_to_bamboo_planks"),
                bambooSlot,
                "P1-01: slot must stay pinned to bamboo block recipe after consuming last input"
            );
            menu.clicked(bambooSlot, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(countMain(p, Items.BAMBOO_BLOCK), 0, "Only 1 block consumed across double-click");
            c.assertValueEqual(countMain(p, Items.BAMBOO_PLANKS), 20, "Double-click yielded exactly 2 planks, zero dupe");
            c.assertValueEqual(
                findSlotWithRecipe(menu, "ct_bamboo_block_to_bamboo_planks"),
                bambooSlot,
                "P1-01: slot remains pinned after second refused click"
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
                    c.assertValueEqual(sv.get("crafts"), IntTag.valueOf(1), "Survival retains crafts=1");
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
            c.assertValueEqual(surv.get("crafts"), IntTag.valueOf(2), "crafts=2");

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

                // Malformed negative crafts IntTag(-5)
                CompoundTag badCrafts = new CompoundTag();
                badCrafts.putInt("format", 1);
                CompoundTag badModes2 = new CompoundTag();
                CompoundTag badSv2 = new CompoundTag();
                badSv2.putInt("crafts", -5);
                badModes2.put("survival", badSv2);
                badCrafts.put("modes", badModes2);
                GameModes.state(rp).put(StonecutterCraft.STATE_KEY, badCrafts.copy());
                StateSnapshot snapCrafts = StateSnapshot.capture(rp);
                c.assertValueEqual(StonecutterCraft.craft(rp, "sc_stone_to_stone_slab", 1, false),
                    StonecutterCraft.Outcome.LOCKED_NBT, "Negative crafts fails closed");
                runCmd(rp, "cutter feedback off");
                snapCrafts.assertUnchanged(c, rp, "malformed negative crafts preserved verbatim");

                s.succeed();
            });
        });
    }
}
