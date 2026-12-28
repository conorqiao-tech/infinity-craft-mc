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
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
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
import net.minecraft.world.level.block.RedStoneOreBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Native connected sessions exercise Sneak-VeinMiner across ore families, durability, tiers, and guards. */
public class VeinMinerGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 2200L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final Set<UUID> before = new HashSet<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final Set<ChunkPos> tickets = new HashSet<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            for (var e : c.getLevel().getEntitiesOfClass(ItemEntity.class, area())) before.add(e.getUUID());
        }

        @Override void start() { body.accept(this); }

        AABB area() {
            return new AABB(Vec3.atCenterOf(c.absolutePos(new BlockPos(-8, -2, -8))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(20, 16, 20))));
        }

        void lease(BlockPos pos) {
            ChunkPos chunk = new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4);
            if (tickets.add(chunk)) {
                c.getLevel().getChunkSource().addTicketWithRadius(ticket, chunk, 0);
            }
        }

        ServerPlayer survivor(String name, int x) {
            var p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            GameModes.state(p).remove(VeinMiner.STATE_KEY);
            return p;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            var pos = c.absolutePos(new BlockPos(x, y, z));
            lease(pos);
            saved.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        void onClose(Runnable action) { undo.add(action); }

        List<ItemEntity> drops(Item item) {
            return c.getLevel().getEntitiesOfClass(ItemEntity.class, area(),
                e -> !before.contains(e.getUUID()) && e.getItem().is(item));
        }

        int dropCount(Item item) {
            return drops(item).stream().mapToInt(e -> e.getItem().getCount()).sum();
        }

        void clearDrops() {
            for (var e : c.getLevel().getEntitiesOfClass(ItemEntity.class, area(), e -> !before.contains(e.getUUID()))) {
                e.discard();
            }
        }

        int remainingOres(List<BlockPos> positions, VeinMiner.OreFamily family) {
            int count = 0;
            for (var pos : positions) {
                if (VeinMiner.OreFamily.of(c.getLevel().getBlockState(pos)) == family) count++;
            }
            return count;
        }

        void clearBlocks(List<BlockPos> positions) {
            for (var pos : positions) c.getLevel().setBlock(pos, Blocks.AIR.defaultBlockState(), QUIET);
            clearDrops();
        }

        @Override void cleanup() {
            RuntimeException problem = null;
            for (int i = undo.size() - 1; i >= 0; i--) {
                try { undo.get(i).run(); } catch (RuntimeException failure) {
                    if (problem == null) problem = failure; else problem.addSuppressed(failure);
                }
            }
            var entries = new ArrayList<>(saved.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
            }
            clearDrops();
            for (var chunk : tickets) {
                c.getLevel().getChunkSource().removeTicketWithRadius(ticket, chunk, 0);
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static ItemStack taggedPickaxe(Item item) {
        var stack = new ItemStack(item);
        var tag = new CompoundTag();
        tag.putBoolean("server_item", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return stack;
    }

    private static void withBlockDrops(Scenario s, ServerLevel level, boolean value) {
        boolean prev = level.getGameRules().get(GameRules.BLOCK_DROPS);
        s.onClose(() -> level.getGameRules().set(GameRules.BLOCK_DROPS, prev, level.getServer()));
        level.getGameRules().set(GameRules.BLOCK_DROPS, value, level.getServer());
    }

    @GameTest(maxTicks = 1200)
    public void diagonalMixedOreVeinRespectsSilkFortuneStatsAndCap(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            withBlockDrops(s, level, true);
            var p = s.survivor("vein-core", 2);
            c.assertTrue(VeinMiner.enabled(p), "Vein Miner defaults to ON");

            // Diagonal 26-neighbor chain mixing stone + deepslate iron ore (5 blocks).
            var mixed = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 4, 5, Blocks.DEEPSLATE_IRON_ORE.defaultBlockState()),
                s.set(6, 5, 6, Blocks.IRON_ORE.defaultBlockState()),
                s.set(7, 4, 7, Blocks.DEEPSLATE_IRON_ORE.defaultBlockState()),
                s.set(8, 3, 8, Blocks.IRON_ORE.defaultBlockState()));
            // Adjacent unrelated ore must stay untouched.
            var gold = s.set(5, 3, 4, Blocks.GOLD_ORE.defaultBlockState());

            var stoneStat = Stats.BLOCK_MINED.get(Blocks.IRON_ORE);
            var deepStat = Stats.BLOCK_MINED.get(Blocks.DEEPSLATE_IRON_ORE);
            int stoneBefore = p.getStats().getValue(stoneStat);
            int deepBefore = p.getStats().getValue(deepStat);

            var ironPick = new ItemStack(Items.IRON_PICKAXE);
            p.setItemInHand(InteractionHand.MAIN_HAND, ironPick);
            p.setShiftKeyDown(true);
            c.assertTrue(p.gameMode.destroyBlock(mixed.getFirst()), "Origin iron ore breaks normally");
            c.assertValueEqual(s.remainingOres(mixed, VeinMiner.OreFamily.IRON), 0, "All 5 diagonal stone + deepslate iron ores are mined");
            c.assertTrue(level.getBlockState(gold).is(Blocks.GOLD_ORE), "Different ore family remains untouched");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), 5, "Pickaxe takes 1 durability wear per mined ore");
            c.assertValueEqual(s.dropCount(Items.RAW_IRON), 5, "Normal iron pickaxe drops 5 raw iron");
            c.assertValueEqual(p.getStats().getValue(stoneStat) - stoneBefore, 3, "Stats count 3 stone iron ores");
            c.assertValueEqual(p.getStats().getValue(deepStat) - deepBefore, 2, "Stats count 2 deepslate iron ores");
            s.clearBlocks(mixed);
            level.setBlock(gold, Blocks.AIR.defaultBlockState(), QUIET);

            // Silk Touch drops ore blocks intact.
            var silkVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 4, 5, Blocks.DEEPSLATE_IRON_ORE.defaultBlockState()),
                s.set(6, 5, 6, Blocks.IRON_ORE.defaultBlockState()));
            var silkPick = new ItemStack(Items.IRON_PICKAXE);
            silkPick.enchant(level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SILK_TOUCH), 1);
            p.setItemInHand(InteractionHand.MAIN_HAND, silkPick);
            p.gameMode.destroyBlock(silkVein.getFirst());
            c.assertValueEqual(s.remainingOres(silkVein, VeinMiner.OreFamily.IRON), 0, "Silk Touch mines entire vein");
            c.assertValueEqual(s.dropCount(Items.IRON_ORE), 2, "Silk Touch drops stone iron ore blocks");
            c.assertValueEqual(s.dropCount(Items.DEEPSLATE_IRON_ORE), 1, "Silk Touch drops deepslate iron ore block");
            s.clearBlocks(silkVein);

            // Fortune III drops extra raw iron (> base count across 10 blocks).
            var fortuneVein = new ArrayList<BlockPos>();
            for (int i = 0; i < 10; i++) {
                fortuneVein.add(s.set(4 + (i % 5), 3 + (i / 5), 4, Blocks.IRON_ORE.defaultBlockState()));
            }
            var fortunePick = new ItemStack(Items.IRON_PICKAXE);
            fortunePick.enchant(level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.FORTUNE), 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, fortunePick);
            p.gameMode.destroyBlock(fortuneVein.getFirst());
            c.assertValueEqual(s.remainingOres(fortuneVein, VeinMiner.OreFamily.IRON), 0, "Fortune III mines entire 10-ore vein");
            c.assertTrue(s.dropCount(Items.RAW_IRON) > 10, "Fortune III produces bonus raw iron drops");
            s.clearBlocks(fortuneVein);

            // 30-block compact cluster caps at 25 total (24 extra + 1 origin), leaving 5 standing.
            var large = new ArrayList<BlockPos>();
            for (int x = 0; x < 5; x++) {
                for (int y = 0; y < 3; y++) {
                    for (int z = 0; z < 2; z++) {
                        large.add(s.set(4 + x, 3 + y, 4 + z, Blocks.COAL_ORE.defaultBlockState()));
                    }
                }
            }
            c.assertValueEqual(large.size(), 30, "Setup places 30 coal ores");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_PICKAXE));
            p.gameMode.destroyBlock(large.getFirst());
            c.assertValueEqual(s.remainingOres(large, VeinMiner.OreFamily.COAL), 5,
                "Vein Miner caps at 25 total (24 extra + origin), leaving 5 ores standing");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), 25, "Durability wear matches 25 mined ores");
            s.clearBlocks(large);

            p.setShiftKeyDown(false);
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void durabilityReservationNeverBreaksPickaxe(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            withBlockDrops(s, level, true);
            var p = s.survivor("vein-dura", 2);
            p.setShiftKeyDown(true);

            // Standard pickaxe with damage = max - 3: 1 extra + 1 origin = 2 wear, leaves 1 durability.
            var vein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(6, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(7, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            var worn = new ItemStack(Items.IRON_PICKAXE);
            worn.setDamageValue(worn.getMaxDamage() - 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, worn);
            p.gameMode.destroyBlock(vein.getFirst());
            c.assertValueEqual(s.remainingOres(vein, VeinMiner.OreFamily.IRON), 2, "Worn pickaxe mines origin + 1 extra then stops");
            c.assertTrue(p.getMainHandItem().is(Items.IRON_PICKAXE), "Pickaxe never breaks");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), p.getMainHandItem().getMaxDamage() - 1,
                "Pickaxe preserves its final durability point");
            s.clearBlocks(vein);

            // Custom TOOL.damagePerBlock() = 3 with damage = max - 7: reserves 2 * 3 = 6, mines 1 extra + origin.
            vein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(6, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(7, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            var heavy = new ItemStack(Items.IRON_PICKAXE);
            var baseTool = heavy.get(DataComponents.TOOL);
            heavy.set(DataComponents.TOOL, new Tool(baseTool.rules(), baseTool.defaultMiningSpeed(), 3, baseTool.canDestroyBlocksInCreative()));
            heavy.setDamageValue(heavy.getMaxDamage() - 7);
            p.setItemInHand(InteractionHand.MAIN_HAND, heavy);
            p.gameMode.destroyBlock(vein.getFirst());
            c.assertValueEqual(s.remainingOres(vein, VeinMiner.OreFamily.IRON), 2, "High damagePerBlock pickaxe mines only 1 extra");
            c.assertTrue(p.getMainHandItem().is(Items.IRON_PICKAXE), "High damagePerBlock pickaxe never breaks");
            c.assertValueEqual(p.getMainHandItem().getDamageValue(), p.getMainHandItem().getMaxDamage() - 1,
                "High damagePerBlock pickaxe keeps 1 durability");
            s.clearBlocks(vein);

            // Custom TOOL.damagePerBlock() = 3 with damage = max - 6: refuses any extra break, origin only.
            vein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            var tighter = new ItemStack(Items.IRON_PICKAXE);
            tighter.set(DataComponents.TOOL, new Tool(baseTool.rules(), baseTool.defaultMiningSpeed(), 3, baseTool.canDestroyBlocksInCreative()));
            tighter.setDamageValue(tighter.getMaxDamage() - 6);
            p.setItemInHand(InteractionHand.MAIN_HAND, tighter);
            p.gameMode.destroyBlock(vein.getFirst());
            c.assertValueEqual(s.remainingOres(vein, VeinMiner.OreFamily.IRON), 1, "Exact 2*damagePerBlock margin breaks origin only");
            c.assertTrue(p.getMainHandItem().is(Items.IRON_PICKAXE), "Pickaxe survives origin break");
            s.clearBlocks(vein);

            p.setShiftKeyDown(false);
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void wrongTierAndNotSneakingLeaveExtraOresIntact(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            withBlockDrops(s, level, true);
            var p = s.survivor("vein-tier", 2);
            p.setShiftKeyDown(true);

            // Wooden pickaxe cannot vein-mine iron ore.
            var ironVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 4, 4, Blocks.IRON_ORE.defaultBlockState()));
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WOODEN_PICKAXE));
            p.gameMode.destroyBlock(ironVein.getFirst());
            c.assertValueEqual(s.remainingOres(ironVein, VeinMiner.OreFamily.IRON), 1, "Wooden pickaxe does not vein-mine iron");
            s.clearBlocks(ironVein);

            // Wooden pickaxe cannot vein-mine diamond ore.
            var diamondVein = List.of(
                s.set(4, 3, 4, Blocks.DIAMOND_ORE.defaultBlockState()),
                s.set(5, 4, 4, Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState()));
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WOODEN_PICKAXE));
            p.gameMode.destroyBlock(diamondVein.getFirst());
            c.assertValueEqual(s.remainingOres(diamondVein, VeinMiner.OreFamily.DIAMOND), 1, "Wooden pickaxe does not vein-mine diamond");
            s.clearBlocks(diamondVein);

            // Stone pickaxe cannot vein-mine diamond ore.
            diamondVein = List.of(
                s.set(4, 3, 4, Blocks.DIAMOND_ORE.defaultBlockState()),
                s.set(5, 4, 4, Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState()));
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE_PICKAXE));
            p.gameMode.destroyBlock(diamondVein.getFirst());
            c.assertValueEqual(s.remainingOres(diamondVein, VeinMiner.OreFamily.DIAMOND), 1, "Stone pickaxe does not vein-mine diamond");
            s.clearBlocks(diamondVein);

            // Not sneaking leaves extra ores intact even with an iron pickaxe.
            var coalVein = List.of(
                s.set(4, 3, 4, Blocks.COAL_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.COAL_ORE.defaultBlockState()),
                s.set(6, 3, 4, Blocks.COAL_ORE.defaultBlockState()));
            p.setShiftKeyDown(false);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_PICKAXE));
            p.gameMode.destroyBlock(coalVein.getFirst());
            c.assertValueEqual(s.remainingOres(coalVein, VeinMiner.OreFamily.COAL), 2, "Without sneaking only the origin ore breaks");
            s.clearBlocks(coalVein);

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void customPickaxesNonOresAndAncientDebrisAreRefused(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            withBlockDrops(s, level, true);
            var p = s.survivor("vein-refuse", 2);
            p.setShiftKeyDown(true);

            // Custom convergence:pickaxe refused.
            var ironVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            var customPick = new ItemStack(Convergence.ITEMS.get("convergence:pickaxe"));
            c.assertFalse(VeinMiner.vanillaPickaxe(customPick), "convergence:pickaxe is not a vanilla pickaxe");
            p.setItemInHand(InteractionHand.MAIN_HAND, customPick);
            p.gameMode.destroyBlock(ironVein.getFirst());
            c.assertValueEqual(s.remainingOres(ironVein, VeinMiner.OreFamily.IRON), 1, "convergence:pickaxe leaves extra ores untouched");
            s.clearBlocks(ironVein);

            // Vanilla pickaxe carrying CUSTOM_DATA refused.
            ironVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            var tagged = taggedPickaxe(Items.IRON_PICKAXE);
            c.assertFalse(VeinMiner.vanillaPickaxe(tagged), "Pickaxe with CUSTOM_DATA is refused");
            p.setItemInHand(InteractionHand.MAIN_HAND, tagged);
            p.gameMode.destroyBlock(ironVein.getFirst());
            c.assertValueEqual(s.remainingOres(ironVein, VeinMiner.OreFamily.IRON), 1, "CUSTOM_DATA pickaxe leaves extra ores untouched");
            s.clearBlocks(ironVein);

            // Oversized pickaxe stack (count > maxStackSize) refused.
            ironVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            var oversized = new ItemStack(Items.IRON_PICKAXE, 2);
            c.assertFalse(VeinMiner.vanillaPickaxe(oversized), "Oversized pickaxe stack is refused");
            p.setItemInHand(InteractionHand.MAIN_HAND, oversized);
            p.gameMode.destroyBlock(ironVein.getFirst());
            c.assertValueEqual(s.remainingOres(ironVein, VeinMiner.OreFamily.IRON), 1, "Oversized pickaxe leaves extra ores untouched");
            s.clearBlocks(ironVein);

            // Ancient Debris explicitly excluded even with netherite pickaxe.
            var debris = List.of(
                s.set(4, 3, 4, Blocks.ANCIENT_DEBRIS.defaultBlockState()),
                s.set(5, 3, 4, Blocks.ANCIENT_DEBRIS.defaultBlockState()),
                s.set(6, 4, 4, Blocks.ANCIENT_DEBRIS.defaultBlockState()));
            c.assertTrue(VeinMiner.OreFamily.of(Blocks.ANCIENT_DEBRIS.defaultBlockState()) == null, "Ancient Debris has no vein family");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_PICKAXE));
            p.gameMode.destroyBlock(debris.getFirst());
            int debrisLeft = 0;
            for (var pos : debris) if (level.getBlockState(pos).is(Blocks.ANCIENT_DEBRIS)) debrisLeft++;
            c.assertValueEqual(debrisLeft, 2, "Ancient Debris never vein-mines");
            s.clearBlocks(debris);

            // Non-ore stone blocks excluded.
            var stone = List.of(
                s.set(4, 3, 4, Blocks.STONE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.STONE.defaultBlockState()));
            p.gameMode.destroyBlock(stone.getFirst());
            c.assertTrue(level.getBlockState(stone.get(1)).is(Blocks.STONE), "Non-ore blocks never vein-mine");
            s.clearBlocks(stone);

            // Nether Quartz and Nether Gold are eligible families.
            var quartz = List.of(
                s.set(4, 3, 4, Blocks.NETHER_QUARTZ_ORE.defaultBlockState()),
                s.set(5, 4, 5, Blocks.NETHER_QUARTZ_ORE.defaultBlockState()));
            p.gameMode.destroyBlock(quartz.getFirst());
            c.assertValueEqual(s.remainingOres(quartz, VeinMiner.OreFamily.NETHER_QUARTZ), 0, "Nether Quartz vein-mines diagonally");
            s.clearBlocks(quartz);

            var netherGold = List.of(
                s.set(4, 3, 4, Blocks.NETHER_GOLD_ORE.defaultBlockState()),
                s.set(5, 4, 5, Blocks.NETHER_GOLD_ORE.defaultBlockState()));
            p.gameMode.destroyBlock(netherGold.getFirst());
            c.assertValueEqual(s.remainingOres(netherGold, VeinMiner.OreFamily.NETHER_GOLD), 0, "Nether Gold vein-mines diagonally");
            s.clearBlocks(netherGold);

            p.setShiftKeyDown(false);
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void persistenceCommandsGuardsAndRedstoneLitFamily(GameTestHelper c) {
        run(c, s -> {
            var level = c.getLevel();
            withBlockDrops(s, level, true);
            var p = s.survivor("vein-state", 2);
            var dispatcher = level.getServer().getCommands();
            p.setShiftKeyDown(true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_PICKAXE));

            // /vein off persists to player data on disk and prevents vein mining.
            dispatcher.performPrefixedCommand(p.createCommandSourceStack(), "vein off");
            c.assertFalse(VeinMiner.enabled(p), "/vein off disables Vein Miner");
            c.assertFalse(VeinMiner.enabled(new CommonsGameTests().reloadDisk(p)), "/vein off persists to disk");
            var ironVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            p.gameMode.destroyBlock(ironVein.getFirst());
            c.assertValueEqual(s.remainingOres(ironVein, VeinMiner.OreFamily.IRON), 1, "With /vein off only one ore breaks");
            s.clearBlocks(ironVein);

            // Stale player instance cannot mutate /vein state.
            var stale = new ServerPlayer(s.server, level, p.getGameProfile(), p.clientInformation());
            c.assertValueEqual(VeinMiner.setEnabled(stale, true), 0, "Stale player cannot enable Vein Miner");
            c.assertValueEqual(VeinMiner.toggle(stale), 0, "Stale player cannot toggle Vein Miner");
            c.assertFalse(VeinMiner.enabled(p), "Active player's /vein setting stays off");

            // /vein toggle and /vein status work for the active player.
            dispatcher.performPrefixedCommand(p.createCommandSourceStack(), "vein");
            c.assertTrue(VeinMiner.enabled(p), "/vein toggles back ON");
            c.assertValueEqual(VeinMiner.status(p), 1, "/vein status succeeds for active player");

            // Unknown future format compound is preserved untouched and fails closed.
            var future = new CompoundTag();
            future.putInt("format", 99);
            future.putString("future_note", "keep-me");
            GameModes.state(p).put(VeinMiner.STATE_KEY, future);
            c.assertFalse(VeinMiner.writable(p), "Future format is read-only");
            c.assertFalse(VeinMiner.enabled(p), "Future format fails closed");
            c.assertValueEqual(VeinMiner.setEnabled(p, true), 0, "Mutating future format is refused");
            c.assertValueEqual(VeinMiner.toggle(p), 0, "Toggling future format is refused");
            var kept = GameModes.state(p).getCompound(VeinMiner.STATE_KEY).orElseThrow();
            c.assertValueEqual(kept.getIntOr("format", -1), 99, "Future format number preserved");
            c.assertValueEqual(kept.getStringOr("future_note", ""), "keep-me", "Future payload preserved");
            GameModes.state(p).remove(VeinMiner.STATE_KEY);
            dispatcher.performPrefixedCommand(p.createCommandSourceStack(), "vein on");
            c.assertTrue(VeinMiner.enabled(p), "Vein Miner re-enabled cleanly");

            // BLOCK_DROPS = false disables Vein Miner in Survival.
            ironVein = List.of(
                s.set(4, 3, 4, Blocks.IRON_ORE.defaultBlockState()),
                s.set(5, 3, 4, Blocks.IRON_ORE.defaultBlockState()));
            level.getGameRules().set(GameRules.BLOCK_DROPS, false, level.getServer());
            try {
                p.gameMode.destroyBlock(ironVein.getFirst());
            } finally {
                level.getGameRules().set(GameRules.BLOCK_DROPS, true, level.getServer());
            }
            c.assertValueEqual(s.remainingOres(ironVein, VeinMiner.OreFamily.IRON), 1, "BLOCK_DROPS=false disables Vein Miner in Survival");
            s.clearBlocks(ironVein);

            // Adventure mode and wrong-mode players are refused.
            p.setGameMode(GameType.ADVENTURE);
            c.assertFalse(VeinMiner.ready(p, level), "Adventure mode disables Vein Miner");
            p.setGameMode(GameType.SURVIVAL);

            var root = GameModes.state(p);
            String prevActive = root.getStringOr("active", "SURVIVAL");
            root.putString("active", "CREATIVE");
            try {
                c.assertFalse(VeinMiner.ready(p, level), "Mismatched mode/world disables Vein Miner");
            } finally {
                root.putString("active", prevActive);
            }

            // Redstone ore lit + unlit across stone & deepslate share the REDSTONE family.
            var redstoneVein = List.of(
                s.set(4, 3, 4, Blocks.REDSTONE_ORE.defaultBlockState().setValue(RedStoneOreBlock.LIT, true)),
                s.set(5, 4, 4, Blocks.REDSTONE_ORE.defaultBlockState().setValue(RedStoneOreBlock.LIT, false)),
                s.set(6, 5, 5, Blocks.DEEPSLATE_REDSTONE_ORE.defaultBlockState().setValue(RedStoneOreBlock.LIT, true)),
                s.set(7, 4, 6, Blocks.DEEPSLATE_REDSTONE_ORE.defaultBlockState().setValue(RedStoneOreBlock.LIT, false)));
            p.gameMode.destroyBlock(redstoneVein.getFirst());
            c.assertValueEqual(s.remainingOres(redstoneVein, VeinMiner.OreFamily.REDSTONE), 0,
                "Lit and unlit stone/deepslate redstone ores mine together as one family");
            s.clearBlocks(redstoneVein);

            // Sanity-check overlay sanitization caps at 120 Unicode code points and strips section signs/control chars.
            String dirty = "\u00A7aVein\u0007 " + "x".repeat(200);
            String clean = VeinMiner.sanitizeOverlay(dirty);
            c.assertTrue(!clean.contains("\u00A7") && !clean.contains("\u0007"), "Overlay strips formatting and control characters");
            c.assertValueEqual(clean.codePointCount(0, clean.length()), VeinMiner.MAX_OVERLAY_CODE_POINTS,
                "Overlay is strictly capped at 120 Unicode code points");

            p.setShiftKeyDown(false);
            s.succeed();
        });
    }
}
