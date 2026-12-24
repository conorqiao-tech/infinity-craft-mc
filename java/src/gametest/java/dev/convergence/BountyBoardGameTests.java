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
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * End-to-end connected native-session GameTests for BountyBoard progression, anti-exploit guards,
 * atomic Emerald + XP claiming, reroll cooldowns, Chest Menu security, Survival/Hardcore mode
 * isolation, disk reload persistence, and unknown future-format NBT preservation.
 */
public class BountyBoardGameTests {
    private static long ticketSequence = 3200L;
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> savedBlocks = new LinkedHashMap<>();
        private final List<Entity> spawnedEntities = new ArrayList<>();
        private final Set<UUID> preExistingDrops = new HashSet<>();
        private final Set<UUID> preExistingOrbs = new HashSet<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final TicketType chunkTicket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> ticketedChunks = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            ServerLevel level = c.getLevel();
            BlockPos center = c.absolutePos(new BlockPos(4, 2, 4));
            ChunkPos chunk = new ChunkPos(center.getX() >> 4, center.getZ() >> 4);
            level.getChunkSource().addTicketWithRadius(chunkTicket, chunk, 2);
            ticketedChunks.add(chunk);
            for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class, area())) {
                preExistingDrops.add(drop.getUUID());
            }
            for (ExperienceOrb orb : level.getEntitiesOfClass(ExperienceOrb.class, area())) {
                preExistingOrbs.add(orb.getUUID());
            }
            body.accept(this);
        }

        AABB area() {
            return new AABB(
                Vec3.atCenterOf(c.absolutePos(new BlockPos(-4, -2, -4))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(16, 12, 16)))
            );
        }

        ServerPlayer survivor(String name, int x) {
            ServerPlayer p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            GameModes.state(p).remove(BountyBoard.STATE_KEY);
            p.getInventory().clearContent();
            p.setExperienceLevels(0);
            p.setExperiencePoints(0);
            p.totalExperience = 0;
            p.experienceProgress = 0.0F;
            return p;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            savedBlocks.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        void onClose(Runnable action) { undo.add(action); }

        void ensureNonPeacefulAndDrops() {
            ServerLevel level = c.getLevel();
            Difficulty prevDifficulty = level.getDifficulty();
            boolean prevDrops = level.getGameRules().get(GameRules.BLOCK_DROPS);
            onClose(() -> {
                level.getServer().setDifficulty(prevDifficulty, true);
                level.getGameRules().set(GameRules.BLOCK_DROPS, prevDrops, level.getServer());
            });
            if (prevDifficulty == Difficulty.PEACEFUL) {
                level.getServer().setDifficulty(Difficulty.NORMAL, true);
            }
            level.getGameRules().set(GameRules.BLOCK_DROPS, true, level.getServer());
        }

        LivingEntity spawnMob(BountyBoard.ContractDef def, int x, int z) {
            ServerLevel level = c.getLevel();
            BlockPos pos = c.absolutePos(new BlockPos(x, 2, z));
            Entity created = def.entityType.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(created instanceof LivingEntity, "Spawned mob for " + def.id + " must be LivingEntity");
            LivingEntity living = (LivingEntity) created;
            living.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            c.assertTrue(level.addFreshEntity(living), "Mob added cleanly to world");
            spawnedEntities.add(living);
            return living;
        }

        void killByPlayer(LivingEntity mob, ServerPlayer killer) {
            ServerLevel level = (ServerLevel) mob.level();
            mob.hurtServer(level, level.damageSources().playerAttack(killer), 1000.0F);
            c.assertFalse(mob.isAlive(), "Mob died from player attack");
        }

        List<ItemEntity> newDrops(Item item) {
            return c.getLevel().getEntitiesOfClass(ItemEntity.class, area(),
                e -> !preExistingDrops.contains(e.getUUID()) && e.getItem().is(item));
        }

        void clearDrops() {
            for (ItemEntity e : c.getLevel().getEntitiesOfClass(ItemEntity.class, area(),
                e -> !preExistingDrops.contains(e.getUUID()))) {
                e.discard();
            }
            for (ExperienceOrb orb : c.getLevel().getEntitiesOfClass(ExperienceOrb.class, area(),
                e -> !preExistingOrbs.contains(e.getUUID()))) {
                orb.discard();
            }
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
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
                for (Entity entity : spawnedEntities) {
                    if (!entity.isRemoved()) entity.discard();
                }
                List<Map.Entry<BlockPos, BlockState>> entries = new ArrayList<>(savedBlocks.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
                }
                clearDrops();
            } finally {
                for (ChunkPos chunk : ticketedChunks) {
                    try {
                        c.getLevel().getChunkSource().removeTicketWithRadius(chunkTicket, chunk, 2);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                ticketedChunks.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static int count(ServerPlayer p, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = p.getInventory().getItem(i);
            if (stack.is(item)) total += stack.getCount();
        }
        return total;
    }

    private static List<ItemStack> snapshot(ServerPlayer p) {
        List<ItemStack> copy = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) copy.add(p.getInventory().getItem(i).copy());
        return copy;
    }

    private static void unchanged(GameTestHelper c, ServerPlayer p, List<ItemStack> before, String message) {
        c.assertTrue(ItemStack.listMatches(before, snapshot(p)), message);
    }

    private static ServerPlayer reloadDisk(ServerPlayer p) {
        ServerPlayer fresh = new CommonsGameTests().reloadDisk(p);
        p.getAdvancements().setPlayer(p);
        return fresh;
    }

    private static int command(ServerPlayer p, String cmd) {
        try {
            return p.level().getServer().getCommands().getDispatcher().execute(cmd, p.createCommandSourceStack());
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new RuntimeException("Command failed: " + cmd, e);
        }
    }

    private static BlockState matureCrop(Block block) {
        CropBlock crop = (CropBlock) block;
        return crop.getStateForAge(crop.getMaxAge());
    }

    private static BlockState immatureCrop(Block block, int age) {
        CropBlock crop = (CropBlock) block;
        return crop.getStateForAge(age);
    }

    private static Block pickStoneOre(BountyBoard.ContractDef def) {
        for (Block b : def.blocks) {
            if (!b.getDescriptionId().contains("deepslate")) return b;
        }
        return def.blocks.iterator().next();
    }

    private static Block pickDeepslateOre(BountyBoard.ContractDef def) {
        for (Block b : def.blocks) {
            if (b.getDescriptionId().contains("deepslate")) return b;
        }
        return def.blocks.iterator().next();
    }

    @GameTest(maxTicks = 1200)
    public void slayerMinerHarvesterProgressAndAtomicClaimAwardExactRewards(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-prog", 2);

            c.assertValueEqual(command(p, "bounty status"), 1, "/bounty status initializes and succeeds in Survival");
            BountyBoard.Board initial = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertTrue(initial != null, "Initial Survival board exists");
            c.assertValueEqual(initial.completed, 0, "Completed count starts at zero");

            BountyBoard.Contract slayer = initial.get(BountyBoard.Category.SLAYER);
            BountyBoard.Contract miner = initial.get(BountyBoard.Category.MINER);
            BountyBoard.Contract harvester = initial.get(BountyBoard.Category.HARVESTER);

            // 1. Slayer: real AFTER_DEATH increments accurately up to target and caps at target.
            for (int i = 1; i <= slayer.target() + 1; i++) {
                LivingEntity mob = s.spawnMob(slayer.def(), 4, 4);
                s.killByPlayer(mob, p);
                BountyBoard.Contract updated = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER);
                c.assertValueEqual(updated.progress(), Math.min(i, slayer.target()),
                    "Slayer kill " + i + " increments accurately up to target");
            }

            // 2. Miner: real PlayerBlockBreakEvents.AFTER counts both stone and deepslate ore variants.
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_PICKAXE));
            Block stoneOre = pickStoneOre(miner.def());
            Block deepslateOre = pickDeepslateOre(miner.def());
            for (int i = 1; i <= miner.target() + 1; i++) {
                Block variant = (i % 2 == 1) ? stoneOre : deepslateOre;
                BlockPos orePos = s.set(5, 2, 4, variant.defaultBlockState());
                c.assertTrue(p.gameMode.destroyBlock(orePos), "Mining ore block succeeds");
                BountyBoard.Contract updated = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.MINER);
                c.assertValueEqual(updated.progress(), Math.min(i, miner.target()),
                    "Miner break " + i + " counts stone and deepslate ore up to target");
            }

            // 3. Harvester: real PlayerBlockBreakEvents.AFTER counts mature crops only.
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            s.set(6, 1, 4, Blocks.FARMLAND.defaultBlockState());
            Block cropBlock = harvester.def().blocks.iterator().next();
            for (int i = 1; i <= harvester.target() + 1; i++) {
                BlockPos cropPos = s.set(6, 2, 4, matureCrop(cropBlock));
                c.assertTrue(p.gameMode.destroyBlock(cropPos), "Harvesting mature crop succeeds");
                BountyBoard.Contract updated = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.HARVESTER);
                c.assertValueEqual(updated.progress(), Math.min(i, harvester.target()),
                    "Harvester break " + i + " counts mature crop up to target");
            }
            s.clearDrops();

            // 4. Claim Slayer via guarded Chest Menu (/bounty).
            int xpBefore = p.totalExperience;
            int emeraldsBefore = count(p, Items.EMERALD);
            c.assertValueEqual(command(p, "bounty"), 1, "/bounty opens the Chest Menu");
            c.assertTrue(p.containerMenu instanceof BountyBoard.Handler, "Opened screen is BountyBoard.Handler");
            BountyBoard.Handler menu = (BountyBoard.Handler) p.containerMenu;
            c.assertTrue(menu.getSlot(BountyBoard.SLAYER_SLOT).getItem().is(Items.IRON_SWORD), "Slayer card uses sword icon");
            c.assertTrue(Boolean.TRUE.equals(menu.getSlot(BountyBoard.SLAYER_SLOT).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                "Completed Slayer card glows");

            menu.clicked(BountyBoard.SLAYER_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(count(p, Items.EMERALD) - emeraldsBefore, slayer.emeralds(),
                "Claiming Slayer awards exact emerald count");
            c.assertValueEqual(p.totalExperience - xpBefore, slayer.xp(),
                "Claiming Slayer awards exact XP");
            BountyBoard.Board afterSlayer = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(afterSlayer.completed, 1, "Completed counter increments to 1");
            c.assertFalse(afterSlayer.get(BountyBoard.Category.SLAYER).def().id.equals(slayer.def().id),
                "Claimed Slayer contract immediately rolls a non-duplicate next contract");
            c.assertValueEqual(afterSlayer.get(BountyBoard.Category.SLAYER).progress(), 0,
                "Freshly rolled Slayer contract starts at 0 progress");
            p.closeContainer();

            // 5. Claim remaining Miner + Harvester via /bounty claim fallback.
            int xpMid = p.totalExperience;
            int emeraldsMid = count(p, Items.EMERALD);
            c.assertValueEqual(command(p, "bounty claim"), 2, "/bounty claim claims both remaining completed bounties");
            c.assertValueEqual(count(p, Items.EMERALD) - emeraldsMid, miner.emeralds() + harvester.emeralds(),
                "/bounty claim awards exact combined emeralds");
            c.assertValueEqual(p.totalExperience - xpMid, miner.xp() + harvester.xp(),
                "/bounty claim awards exact combined XP");
            BountyBoard.Board afterAll = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(afterAll.completed, 3, "Completed counter increments to 3");
            c.assertFalse(afterAll.get(BountyBoard.Category.MINER).def().id.equals(miner.def().id),
                "Miner rolled a fresh non-duplicate contract");
            c.assertFalse(afterAll.get(BountyBoard.Category.HARVESTER).def().id.equals(harvester.def().id),
                "Harvester rolled a fresh non-duplicate contract");
            c.assertValueEqual(command(p, "bounty claim"), 0, "Repeated /bounty claim finds nothing ready");

            // 6. Verify disk reload retains completed count, rolled contracts, and emeralds.
            ServerPlayer reloaded = reloadDisk(p);
            BountyBoard.Board diskBoard = BountyBoard.readBoard(reloaded, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(diskBoard.completed, 3, "Disk reload preserves completed counter");
            c.assertValueEqual(diskBoard.get(BountyBoard.Category.SLAYER).def().id,
                afterAll.get(BountyBoard.Category.SLAYER).def().id, "Disk reload preserves rolled Slayer contract");
            c.assertValueEqual(count(reloaded, Items.EMERALD), slayer.emeralds() + miner.emeralds() + harvester.emeralds(),
                "Disk reload preserves exact emerald reward");

            // 7. Verify overlay text sanitization and <= 120 code point bound.
            String nasty = "\u00A7cBad\n\tText " + "\uD83D\uDC8E".repeat(140);
            String sanitized = BountyBoard.formatOverlay(nasty);
            c.assertFalse(sanitized.contains("\u00A7") || sanitized.contains("\n") || sanitized.contains("\t"),
                "Overlay sanitization strips formatting codes and control characters");
            c.assertTrue(sanitized.codePointCount(0, sanitized.length()) <= BountyBoard.MAX_OVERLAY_CODE_POINTS,
                "Overlay length never exceeds 120 Unicode code points");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void antiExploitBlocksSilkTouchImmatureCropsFriendlyAgentsWrongTierAndModes(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-anti", 2);
            ServerLevel level = c.getLevel();

            // Pin deterministic board contracts so we explicitly exercise Gold Ore tier, Wheat/Carrots/Potatoes, and Zombie Slayer.
            BountyBoard.Board board = BountyBoard.ensureBoard(p, GameModes.Mode.SURVIVAL);
            board.set(BountyBoard.Category.SLAYER, new BountyBoard.Contract(BountyBoard.ContractDef.ZOMBIE, 0, 6, 4, 40));
            board.set(BountyBoard.Category.MINER, new BountyBoard.Contract(BountyBoard.ContractDef.GOLD_ORE, 0, 8, 5, 50));
            board.set(BountyBoard.Category.HARVESTER, new BountyBoard.Contract(BountyBoard.ContractDef.WHEAT, 0, 12, 3, 35));
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, board);

            // 1. Miner anti-exploit: Silk Touch pickaxe must NOT increment Miner (stone or deepslate).
            var silkHolder = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SILK_TOUCH);
            ItemStack silkPick = new ItemStack(Items.DIAMOND_PICKAXE);
            silkPick.enchant(silkHolder, 1);
            c.assertTrue(BountyBoard.hasSilkTouch(level, silkPick), "Silk Touch helper detects Silk Touch I");
            p.setItemInHand(InteractionHand.MAIN_HAND, silkPick);
            BlockPos orePos = s.set(5, 2, 4, Blocks.GOLD_ORE.defaultBlockState());
            c.assertTrue(p.gameMode.destroyBlock(orePos), "Silk Touch break succeeds in world");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.MINER).progress(), 0,
                "Silk Touch stone ore break does NOT increment Miner");
            orePos = s.set(5, 2, 4, Blocks.DEEPSLATE_GOLD_ORE.defaultBlockState());
            c.assertTrue(p.gameMode.destroyBlock(orePos), "Silk Touch deepslate break succeeds in world");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.MINER).progress(), 0,
                "Silk Touch deepslate ore break does NOT increment Miner");

            // 2. Miner anti-exploit: wrong pickaxe tier (stone pickaxe / wooden pickaxe / empty hand on Gold Ore) must NOT increment.
            for (ItemStack wrongTool : List.of(new ItemStack(Items.STONE_PICKAXE), new ItemStack(Items.WOODEN_PICKAXE), ItemStack.EMPTY)) {
                p.setItemInHand(InteractionHand.MAIN_HAND, wrongTool);
                orePos = s.set(5, 2, 4, Blocks.GOLD_ORE.defaultBlockState());
                c.assertTrue(p.gameMode.destroyBlock(orePos), "Wrong-tier break executes");
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.MINER).progress(), 0,
                    "Wrong pickaxe tier (" + wrongTool.getItem() + ") does NOT increment Miner");
            }

            // 3. Miner anti-exploit: BLOCK_DROPS=false must NOT increment even with Iron Pickaxe.
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_PICKAXE));
            level.getGameRules().set(GameRules.BLOCK_DROPS, false, level.getServer());
            try {
                orePos = s.set(5, 2, 4, Blocks.GOLD_ORE.defaultBlockState());
                c.assertTrue(p.gameMode.destroyBlock(orePos), "Break with BLOCK_DROPS=false executes");
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.MINER).progress(), 0,
                    "BLOCK_DROPS=false does NOT increment Miner");
            } finally {
                level.getGameRules().set(GameRules.BLOCK_DROPS, true, level.getServer());
            }

            // Positive control: plain Iron Pickaxe on Gold Ore with BLOCK_DROPS=true increments Miner to 1.
            orePos = s.set(5, 2, 4, Blocks.GOLD_ORE.defaultBlockState());
            c.assertTrue(p.gameMode.destroyBlock(orePos), "Valid Iron Pickaxe break succeeds");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.MINER).progress(), 1,
                "Plain Iron Pickaxe on Gold Ore increments Miner to 1");

            // 4. Harvester anti-exploit: immature Wheat, Carrots, and Potatoes must NOT increment Harvester.
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            s.set(6, 1, 4, Blocks.FARMLAND.defaultBlockState());
            for (BountyBoard.ContractDef cropDef : List.of(BountyBoard.ContractDef.WHEAT, BountyBoard.ContractDef.CARROTS, BountyBoard.ContractDef.POTATOES)) {
                BountyBoard.Board current = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
                current.set(BountyBoard.Category.HARVESTER, new BountyBoard.Contract(cropDef, 0, cropDef.target, cropDef.emeralds, cropDef.xp));
                BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, current);

                Block cropBlock = cropDef.blocks.iterator().next();
                CropBlock crop = (CropBlock) cropBlock;
                for (int age : List.of(0, crop.getMaxAge() - 1)) {
                    BlockPos pos = s.set(6, 2, 4, immatureCrop(cropBlock, age));
                    c.assertTrue(p.gameMode.destroyBlock(pos), "Immature crop break executes");
                    c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.HARVESTER).progress(), 0,
                        "Immature " + cropDef.id + " (age=" + age + ") does NOT increment Harvester");
                }
            }
            // BLOCK_DROPS=false blocks even mature crop harvest.
            level.getGameRules().set(GameRules.BLOCK_DROPS, false, level.getServer());
            try {
                BlockPos pos = s.set(6, 2, 4, matureCrop(Blocks.POTATOES));
                c.assertTrue(p.gameMode.destroyBlock(pos), "Mature break with BLOCK_DROPS=false executes");
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.HARVESTER).progress(), 0,
                    "BLOCK_DROPS=false does NOT increment Harvester");
            } finally {
                level.getGameRules().set(GameRules.BLOCK_DROPS, true, level.getServer());
            }
            // Positive control: mature Potatoes with BLOCK_DROPS=true increments to 1.
            BlockPos maturePos = s.set(6, 2, 4, matureCrop(Blocks.POTATOES));
            c.assertTrue(p.gameMode.destroyBlock(maturePos), "Mature potato harvest succeeds");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.HARVESTER).progress(), 1,
                "Mature potato harvest increments Harvester to 1");

            // 5. Slayer anti-exploit: convergence_friend, infinity_agent, Creative, Adventure, wrong-mode, non-player kill.
            LivingEntity friendZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
            friendZombie.addTag("convergence_friend");
            s.killByPlayer(friendZombie, p);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 0,
                "convergence_friend mob kill does NOT increment Slayer");

            LivingEntity agentZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
            agentZombie.addTag(AgentCompanions.TAG);
            s.killByPlayer(agentZombie, p);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 0,
                "infinity_agent mob kill does NOT increment Slayer");

            LivingEntity envZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
            envZombie.hurtServer(level, level.damageSources().genericKill(), 1000.0F);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 0,
                "Non-player kill does NOT increment Slayer");

            p.setGameMode(GameType.CREATIVE);
            LivingEntity creativeZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
            s.killByPlayer(creativeZombie, p);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 0,
                "Creative-mode kill does NOT increment Slayer");

            p.setGameMode(GameType.ADVENTURE);
            LivingEntity adventureZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
            s.killByPlayer(adventureZombie, p);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 0,
                "Adventure-mode kill does NOT increment Slayer");
            p.setGameMode(GameType.SURVIVAL);

            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            try {
                LivingEntity wrongModeZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
                s.killByPlayer(wrongModeZombie, p);
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 0,
                    "Wrong-mode kill does NOT increment Slayer");
            } finally {
                GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            }

            // Positive control: normal untagged Zombie in Survival increments Slayer to 1.
            LivingEntity normalZombie = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 5);
            s.killByPlayer(normalZombie, p);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 1,
                "Normal untagged Zombie in Survival increments Slayer to 1");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void fullInventoryAndOversizedEmeraldStackRefusalPreservesCompletedContract(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-full", 2);
            BountyBoard.Board board = BountyBoard.ensureBoard(p, GameModes.Mode.SURVIVAL);
            BountyBoard.Contract readySlayer = new BountyBoard.Contract(BountyBoard.ContractDef.ENDERMAN, 4, 4, 6, 60);
            board.set(BountyBoard.Category.SLAYER, readySlayer);
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, board);

            var inv = p.getInventory();
            // 1. Completely full inventory (36 stacks of dirt).
            for (int i = 0; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            List<ItemStack> fullSnap = snapshot(p);
            int xpBefore = p.totalExperience;
            c.assertValueEqual(BountyBoard.claimContract(p, BountyBoard.Category.SLAYER), BountyBoard.ClaimOutcome.NO_ROOM,
                "Full inventory refuses claim with NO_ROOM");
            c.assertValueEqual(command(p, "bounty claim"), 0, "/bounty claim returns 0 when inventory is full");
            unchanged(c, p, fullSnap, "Full-inventory refusal does not alter any slot");
            c.assertValueEqual(p.totalExperience, xpBefore, "Full-inventory refusal grants zero XP");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0, "Completed count unchanged");
            c.assertTrue(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).isComplete(),
                "Completed contract stays intact and claimable");
            c.assertTrue(s.newDrops(Items.EMERALD).isEmpty(), "No emeralds drop on the ground");

            // 2. Partial emerald stack with insufficient space (60 emeralds + 35 dirt stacks for 6-emerald reward).
            inv.setItem(0, new ItemStack(Items.EMERALD, 60));
            List<ItemStack> nearFullSnap = snapshot(p);
            c.assertValueEqual(BountyBoard.claimContract(p, BountyBoard.Category.SLAYER), BountyBoard.ClaimOutcome.NO_ROOM,
                "Insufficient stack room refuses claim cleanly without partial grant");
            unchanged(c, p, nearFullSnap, "Partial-space refusal keeps exact 60 emeralds untouched");
            c.assertValueEqual(p.totalExperience, xpBefore, "Partial-space refusal grants zero XP");
            c.assertTrue(s.newDrops(Items.EMERALD).isEmpty(), "Zero overflow emerald drops");

            // 3. Custom-named emerald stack must never be merged with plain reward emeralds.
            ItemStack keepsake = new ItemStack(Items.EMERALD, 1);
            keepsake.set(DataComponents.CUSTOM_NAME, Component.literal("Keepsake Emerald"));
            inv.setItem(0, keepsake);
            List<ItemStack> namedSnap = snapshot(p);
            c.assertValueEqual(BountyBoard.claimContract(p, BountyBoard.Category.SLAYER), BountyBoard.ClaimOutcome.NO_ROOM,
                "Custom-named emerald is not merged when inventory has no other room");
            unchanged(c, p, namedSnap, "Custom-named emerald stays untouched");

            // 4. Oversized emerald stack (count 65) refused even when 35 slots are completely empty!
            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.EMERALD, 65));
            List<ItemStack> oversizedSnap = snapshot(p);
            c.assertValueEqual(BountyBoard.claimContract(p, BountyBoard.Category.SLAYER), BountyBoard.ClaimOutcome.OVERSIZED,
                "Oversized emerald stack blocks claim with OVERSIZED");
            c.assertValueEqual(command(p, "bounty claim"), 0, "/bounty claim refuses oversized emerald stack");
            unchanged(c, p, oversizedSnap, "Oversized refusal preserves all slots untouched");
            c.assertValueEqual(p.totalExperience, xpBefore, "Oversized refusal grants zero XP");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0, "Completed count unchanged");
            c.assertTrue(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).isComplete(),
                "Completed contract stays intact after oversized refusal");

            // 5. Exact-fit merge with navigator & convergence:* item present succeeds without disturbing them.
            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.EMERALD, 58)); // 58 + 6 == 64 exact fit
            ItemStack nav = ServerMenu.navigator(p);
            ItemStack sword = new ItemStack(Convergence.ITEMS.get("convergence:sword"));
            inv.setItem(1, nav.copy());
            inv.setItem(2, sword.copy());
            for (int i = 3; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));

            c.assertValueEqual(BountyBoard.claimContract(p, BountyBoard.Category.SLAYER), BountyBoard.ClaimOutcome.CLAIMED,
                "Exact-fit stack succeeds cleanly");
            c.assertValueEqual(inv.getItem(0).getCount(), 64, "Exact-fit emeralds merge cleanly to 64");
            c.assertTrue(ItemStack.matches(inv.getItem(1), nav), "ServerMenu navigator is completely untouched");
            c.assertTrue(ItemStack.matches(inv.getItem(2), sword), "convergence:* item is completely untouched");
            c.assertValueEqual(p.totalExperience - xpBefore, 60, "Exact XP awarded on claim");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 1, "Completed counter incremented");

            // 6. Bedrock /bounty claim fallback skips NO_ROOM contract so a smaller completed reward still claims.
            BountyBoard.Board fallbackBoard = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            BountyBoard.Contract bigSlayer = new BountyBoard.Contract(
                BountyBoard.ContractDef.ENDERMAN, 4, 4, 6, 60);
            BountyBoard.Contract smallMiner = new BountyBoard.Contract(
                BountyBoard.ContractDef.COAL_ORE, 12, 12, 3, 35);
            fallbackBoard.set(BountyBoard.Category.SLAYER, bigSlayer);
            fallbackBoard.set(BountyBoard.Category.MINER, smallMiner);
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, fallbackBoard);
            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.EMERALD, 61)); // Only 3 space left: Enderman (6) NO_ROOM, Coal (3) fits!
            for (int i = 1; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            c.assertValueEqual(command(p, "bounty claim"), 1,
                "/bounty claim skips 6-emerald NO_ROOM contract and claims smaller 3-emerald contract");
            c.assertValueEqual(inv.getItem(0).getCount(), 64, "3-emerald Coal bounty merged cleanly to 64");
            c.assertTrue(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).isComplete(),
                "Skipped 6-emerald Enderman contract stays completed and claimable");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void rerollCooldownAndChestMenuSecurityGuards(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-guard", 2);
            ServerPlayer other = s.survivor("bounty-other", 6);

            // Seed initial board with partial Slayer progress.
            BountyBoard.Board beforeReroll = BountyBoard.ensureBoard(p, GameModes.Mode.SURVIVAL);
            String oldSlayer = beforeReroll.get(BountyBoard.Category.SLAYER).def().id;
            String oldMiner = beforeReroll.get(BountyBoard.Category.MINER).def().id;
            String oldHarvester = beforeReroll.get(BountyBoard.Category.HARVESTER).def().id;
            beforeReroll.set(BountyBoard.Category.SLAYER, beforeReroll.get(BountyBoard.Category.SLAYER).withProgress(2));
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, beforeReroll);

            // 1. First /bounty reroll succeeds, rolls 3 fresh non-duplicate contracts, resets partial progress.
            c.assertValueEqual(command(p, "bounty reroll"), 1, "First /bounty reroll succeeds");
            BountyBoard.Board afterReroll = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertFalse(afterReroll.get(BountyBoard.Category.SLAYER).def().id.equals(oldSlayer), "Reroll changes Slayer contract");
            c.assertFalse(afterReroll.get(BountyBoard.Category.MINER).def().id.equals(oldMiner), "Reroll changes Miner contract");
            c.assertFalse(afterReroll.get(BountyBoard.Category.HARVESTER).def().id.equals(oldHarvester), "Reroll changes Harvester contract");
            c.assertValueEqual(afterReroll.get(BountyBoard.Category.SLAYER).progress(), 0, "Reroll resets uncompleted progress");
            c.assertTrue(afterReroll.hasLastReroll, "Reroll records cooldown timestamp");

            // 2. Immediate second /bounty reroll is blocked by 6000-tick cooldown.
            String midSlayer = afterReroll.get(BountyBoard.Category.SLAYER).def().id;
            c.assertValueEqual(command(p, "bounty reroll"), 0, "Immediate second /bounty reroll is blocked");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).def().id,
                midSlayer, "Blocked reroll preserves active contracts");

            // 3. Exact 6000-tick boundary check: T + 5999 blocked, T + 6000 allowed.
            long lastTick = afterReroll.lastRerollTick;
            c.assertValueEqual(BountyBoard.reroll(p, lastTick + BountyBoard.REROLL_COOLDOWN_TICKS - 1L),
                BountyBoard.RerollOutcome.COOLDOWN, "5999 ticks elapsed is still on cooldown");
            c.assertValueEqual(BountyBoard.reroll(p, lastTick + BountyBoard.REROLL_COOLDOWN_TICKS),
                BountyBoard.RerollOutcome.REROLLED, "6000 ticks elapsed allows reroll again");
            c.assertFalse(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).def().id.equals(midSlayer),
                "Second allowed reroll rolls fresh contract");

            // 4. Reroll preserves completed unclaimed contracts and refuses when all 3 are complete (no cooldown spent).
            BountyBoard.Board partialReady = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            BountyBoard.Contract readySlayer = partialReady.get(BountyBoard.Category.SLAYER);
            String keptSlayerId = readySlayer.def().id;
            String oldMinerId2 = partialReady.get(BountyBoard.Category.MINER).def().id;
            String oldHarvId2 = partialReady.get(BountyBoard.Category.HARVESTER).def().id;
            partialReady.set(BountyBoard.Category.SLAYER, readySlayer.withProgress(readySlayer.target()));
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, partialReady);
            c.assertValueEqual(BountyBoard.reroll(p, lastTick + 2L * BountyBoard.REROLL_COOLDOWN_TICKS),
                BountyBoard.RerollOutcome.REROLLED, "Reroll with 1 completed + 2 incomplete succeeds");
            BountyBoard.Board afterKeepReady = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(afterKeepReady.get(BountyBoard.Category.SLAYER).def().id, keptSlayerId,
                "Reroll preserves completed unclaimed Slayer contract");
            c.assertTrue(afterKeepReady.get(BountyBoard.Category.SLAYER).isComplete(),
                "Preserved Slayer contract stays complete");
            c.assertFalse(afterKeepReady.get(BountyBoard.Category.MINER).def().id.equals(oldMinerId2),
                "Reroll still replaces incomplete Miner contract");
            c.assertFalse(afterKeepReady.get(BountyBoard.Category.HARVESTER).def().id.equals(oldHarvId2),
                "Reroll still replaces incomplete Harvester contract");

            for (BountyBoard.Category cat : BountyBoard.Category.values()) {
                BountyBoard.Contract cur = afterKeepReady.get(cat);
                afterKeepReady.set(cat, cur.withProgress(cur.target()));
            }
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, afterKeepReady);
            long beforeAllCompleteTick = afterKeepReady.lastRerollTick;
            c.assertValueEqual(BountyBoard.reroll(p, beforeAllCompleteTick + 1L),
                BountyBoard.RerollOutcome.ALL_COMPLETE, "ALL_COMPLETE takes precedence over active cooldown");
            c.assertValueEqual(BountyBoard.reroll(p, beforeAllCompleteTick + BountyBoard.REROLL_COOLDOWN_TICKS),
                BountyBoard.RerollOutcome.ALL_COMPLETE, "Reroll refuses when all 3 contracts are complete");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).lastRerollTick, beforeAllCompleteTick,
                "ALL_COMPLETE refusal does not consume cooldown");

            // Restore only Slayer complete for Chest Menu security guard assertions below.
            BountyBoard.Board readyBoard = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            BountyBoard.Contract m = readyBoard.get(BountyBoard.Category.MINER);
            BountyBoard.Contract h = readyBoard.get(BountyBoard.Category.HARVESTER);
            readyBoard.set(BountyBoard.Category.MINER, m.withProgress(0));
            readyBoard.set(BountyBoard.Category.HARVESTER, h.withProgress(0));
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, readyBoard);

            c.assertValueEqual(command(p, "bounty"), 1, "/bounty opens Chest Menu");
            c.assertTrue(p.containerMenu instanceof BountyBoard.Handler, "Player is viewing BountyBoard.Handler");
            BountyBoard.Handler menu = (BountyBoard.Handler) p.containerMenu;
            c.assertValueEqual(BountyBoard.open(p), 0, "Opening while already in a screen is refused");
            c.assertValueEqual(command(p, "bounty claim"), 0, "/bounty claim is refused while a container screen is open");
            c.assertValueEqual(command(p, "bounty reroll"), 0, "/bounty reroll is refused while a container screen is open");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0,
                "Blocked open-screen commands do not claim contracts");
            c.assertTrue(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).isComplete(),
                "Blocked open-screen commands do not reroll contracts");

            List<ItemStack> ownerSnap = snapshot(p);
            List<ItemStack> otherSnap = snapshot(other);

            // Foreign player click rejected.
            menu.clicked(BountyBoard.SLAYER_SLOT, 0, ContainerInput.PICKUP, other);
            menu.clicked(BountyBoard.REROLL_SLOT, 0, ContainerInput.PICKUP, other);
            unchanged(c, p, ownerSnap, "Foreign click does not mutate owner inventory");
            unchanged(c, other, otherSnap, "Foreign click gives nothing to intruder");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0, "Foreign click claims nothing");

            // Illegal click types, invalid buttons, outside click, carried cursor, icon theft attempts.
            for (ContainerInput badAction : List.of(ContainerInput.SWAP, ContainerInput.CLONE, ContainerInput.THROW,
                ContainerInput.PICKUP_ALL, ContainerInput.QUICK_CRAFT)) {
                menu.clicked(BountyBoard.SLAYER_SLOT, 0, badAction, p);
                menu.clicked(BountyBoard.GUIDE_SLOT, 0, badAction, p);
                menu.clicked(BountyBoard.SUMMARY_SLOT, 0, badAction, p);
            }
            menu.clicked(BountyBoard.SLAYER_SLOT, 2, ContainerInput.PICKUP, p);
            menu.clicked(-999, 0, ContainerInput.PICKUP, p);
            menu.setCarried(new ItemStack(Items.DIRT));
            menu.clicked(BountyBoard.SLAYER_SLOT, 0, ContainerInput.PICKUP, p);
            menu.setCarried(ItemStack.EMPTY);
            // Clicking decorative / non-claim icons (Guide, Summary) steals nothing.
            menu.clicked(BountyBoard.GUIDE_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(BountyBoard.SUMMARY_SLOT, 0, ContainerInput.PICKUP, p);
            unchanged(c, p, ownerSnap, "Illegal click actions and cursor clicks claim or steal nothing");
            c.assertTrue(menu.getCarried().isEmpty(), "No menu icon ever enters cursor");
            c.assertTrue(menu.getSlot(BountyBoard.GUIDE_SLOT).getItem().is(Items.BOOK), "Guide icon stays intact");
            c.assertTrue(menu.getSlot(BountyBoard.SLAYER_SLOT).getItem().is(Items.IRON_SWORD), "Slayer icon stays intact");
            c.assertTrue(menu.getSlot(BountyBoard.SUMMARY_SLOT).getItem().is(Items.EMERALD), "Summary icon stays intact");
            c.assertTrue(menu.getSlot(BountyBoard.CLOSE_SLOT).getItem().is(Items.BARRIER), "Close icon stays intact");
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0, "Contract remains unclaimed");

            // Replaced connection cannot click old menu.
            ServerGamePacketListenerImpl oldConn = p.connection;
            NativePlayConnection dummyWire = new NativePlayConnection(c.getLevel().registryAccess());
            try {
                p.connection = new ServerGamePacketListenerImpl(
                    s.server, dummyWire.connection, p, CommonListenerCookie.createInitial(p.getGameProfile(), false));
                menu.clicked(BountyBoard.SLAYER_SLOT, 0, ContainerInput.PICKUP, p);
                unchanged(c, p, ownerSnap, "Replaced connection cannot click old screen");
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0, "Replaced connection claims nothing");
            } finally {
                p.connection = oldConn;
                dummyWire.channel.finishAndReleaseAll();
            }

            // Mode change closes menu on click and blocks claiming.
            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            try {
                menu.clicked(BountyBoard.SLAYER_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Mode change closes the Bounty Board menu");
                unchanged(c, p, ownerSnap, "Mode-change click claims nothing");
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0, "Mode-change click leaves contract unclaimed");
            } finally {
                GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            }

            // Reopen and verify Close button closes cleanly.
            c.assertValueEqual(command(p, "bounty"), 1, "Reopening Bounty Board succeeds");
            BountyBoard.Handler reopened = (BountyBoard.Handler) p.containerMenu;
            reopened.clicked(BountyBoard.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Close button returns player to inventory screen");

            // Carried cursor item on inventory screen also blocks /bounty claim and /bounty reroll.
            p.inventoryMenu.setCarried(new ItemStack(Items.DIRT));
            try {
                c.assertValueEqual(command(p, "bounty claim"), 0, "/bounty claim is refused with a carried cursor item");
                c.assertValueEqual(command(p, "bounty reroll"), 0, "/bounty reroll is refused with a carried cursor item");
                unchanged(c, p, ownerSnap, "Carried-cursor command refusal does not mutate inventory");
                c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).completed, 0,
                    "Carried-cursor refusal leaves contract unclaimed");
                c.assertTrue(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).isComplete(),
                    "Carried-cursor refusal leaves contract un-rerolled");
            } finally {
                p.inventoryMenu.setCarried(ItemStack.EMPTY);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeIsolationDiskPersistenceUnknownFormatAndEligibilityRefusals(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-iso", 2);

            // 1. Partial progress in Survival persists across disk reload.
            BountyBoard.Board survBoard = BountyBoard.ensureBoard(p, GameModes.Mode.SURVIVAL);
            BountyBoard.Contract survSlayer = survBoard.get(BountyBoard.Category.SLAYER);
            LivingEntity mob = s.spawnMob(survSlayer.def(), 4, 4);
            s.killByPlayer(mob, p);
            c.assertValueEqual(BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 1,
                "Partial Slayer progress is 1 in Survival");
            ServerPlayer partialReload = reloadDisk(p);
            c.assertValueEqual(BountyBoard.readBoard(partialReload, GameModes.Mode.SURVIVAL).get(BountyBoard.Category.SLAYER).progress(), 1,
                "Partial Slayer progress persists across disk reload");

            // Also complete & claim one contract + trigger Survival reroll cooldown.
            BountyBoard.Board b2 = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            b2.set(BountyBoard.Category.MINER, b2.get(BountyBoard.Category.MINER).withProgress(b2.get(BountyBoard.Category.MINER).target()));
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, b2);
            c.assertValueEqual(command(p, "bounty claim"), 1, "Claimed Miner contract in Survival");
            c.assertValueEqual(command(p, "bounty reroll"), 1, "Triggered Survival reroll cooldown");
            c.assertValueEqual(command(p, "bounty reroll"), 0, "Survival reroll is now cooling down");
            CompoundTag survivalSnapshot = BountyBoard.rawState(p).getCompoundOrEmpty("survival").copy();

            // 2. Switch to real Hardcore realm and verify strict Survival/Hardcore board & cooldown isolation.
            GameModes.switchNow(p, GameModes.Mode.HARDCORE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Hardcore realm entry", 240, () -> {
                boolean entered = GameModes.current(p) == GameModes.Mode.HARDCORE
                    && GameModes.of(p.level()) == GameModes.Mode.HARDCORE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(p.getUUID()),
                    "Hardcore transition stays pending until entry");
                return entered;
            }, () -> {
                c.assertValueEqual(command(p, "bounty status"), 1, "/bounty status works in Hardcore");
                BountyBoard.Board hcBoard = BountyBoard.readBoard(p, GameModes.Mode.HARDCORE);
                c.assertValueEqual(hcBoard.completed, 0, "Hardcore completed counter starts isolated at 0");
                c.assertValueEqual(hcBoard.get(BountyBoard.Category.SLAYER).progress(), 0, "Hardcore progress starts isolated at 0");
                c.assertValueEqual(command(p, "bounty reroll"), 1,
                    "Hardcore reroll is independent of Survival cooldown");
                c.assertValueEqual(command(p, "bounty reroll"), 0, "Hardcore now enforces its own cooldown");

                // Survival NBT must remain completely untouched by Hardcore mutations.
                c.assertValueEqual(BountyBoard.rawState(p).getCompoundOrEmpty("survival"), survivalSnapshot,
                    "Hardcore actions do not modify Survival bounty board NBT");

                // Disk reload retains BOTH modes independently.
                ServerPlayer bothReload = reloadDisk(p);
                c.assertValueEqual(BountyBoard.readBoard(bothReload, GameModes.Mode.SURVIVAL).completed, 1,
                    "Disk reload preserves Survival completed count");
                c.assertValueEqual(BountyBoard.readBoard(bothReload, GameModes.Mode.HARDCORE).completed, 0,
                    "Disk reload preserves Hardcore completed count");
                c.assertTrue(BountyBoard.readBoard(bothReload, GameModes.Mode.HARDCORE).hasLastReroll,
                    "Disk reload preserves Hardcore reroll timestamp");

                // Return to Survival to test unknown future-format preservation and eligibility refusals.
                GameModes.switchNow(p, GameModes.Mode.SURVIVAL, null);
                s.await("Return to Survival realm", 240, () -> {
                    boolean back = GameModes.current(p) == GameModes.Mode.SURVIVAL
                        && GameModes.of(p.level()) == GameModes.Mode.SURVIVAL;
                    c.assertTrue(back || GameModes.PENDING.containsKey(p.getUUID()),
                        "Survival return transition stays pending until entry");
                    return back;
                }, () -> {
                    // 3. Unknown future format NBT must be preserved untouched (fail closed).
                    CompoundTag savedBackup = GameModes.state(p).getCompoundOrEmpty(BountyBoard.STATE_KEY).copy();
                    CompoundTag future = new CompoundTag();
                    future.putInt("format", 99);
                    future.putString("future_field", "keep_untouched_v99");
                    GameModes.state(p).put(BountyBoard.STATE_KEY, future);
                    PlayerPersistence.save(p);

                    c.assertFalse(BountyBoard.writable(p), "Future format=99 is rejected by writable()");
                    c.assertValueEqual(command(p, "bounty"), 0, "/bounty refuses future format");
                    c.assertValueEqual(command(p, "bounty status"), 0, "/bounty status refuses future format");
                    c.assertValueEqual(command(p, "bounty claim"), 0, "/bounty claim refuses future format");
                    c.assertValueEqual(command(p, "bounty reroll"), 0, "/bounty reroll refuses future format");
                    c.assertValueEqual(BountyBoard.claimContract(p, BountyBoard.Category.SLAYER),
                        BountyBoard.ClaimOutcome.UNSUPPORTED_FORMAT, "Direct claim returns UNSUPPORTED_FORMAT");
                    c.assertValueEqual(BountyBoard.reroll(p, BountyBoard.currentTick(p) + 99999L),
                        BountyBoard.RerollOutcome.UNSUPPORTED_FORMAT, "Direct reroll returns UNSUPPORTED_FORMAT");

                    LivingEntity ignoredMob = s.spawnMob(BountyBoard.ContractDef.ZOMBIE, 4, 4);
                    s.killByPlayer(ignoredMob, p);

                    CompoundTag afterFuture = GameModes.state(p).getCompoundOrEmpty(BountyBoard.STATE_KEY);
                    c.assertValueEqual(afterFuture, future, "Future-format compound is preserved byte-for-byte untouched");
                    ServerPlayer futureReload = reloadDisk(p);
                    c.assertValueEqual(GameModes.state(futureReload).getCompoundOrEmpty(BountyBoard.STATE_KEY), future,
                        "Future-format compound stays preserved on disk");

                    // Restore valid format=1 data, then verify malformed format=1 (unknown id / tampered reward) fails closed.
                    GameModes.state(p).put(BountyBoard.STATE_KEY, savedBackup);
                    PlayerPersistence.save(p);
                    c.assertTrue(BountyBoard.writable(p), "Restored format=1 data is writable again");

                    CompoundTag badId = savedBackup.copy();
                    badId.getCompoundOrEmpty("survival").getCompoundOrEmpty("slayer").putString("id", "dragon_boss");
                    GameModes.state(p).put(BountyBoard.STATE_KEY, badId.copy());
                    c.assertFalse(BountyBoard.writable(p), "Unknown contract id in format=1 fails closed");
                    c.assertValueEqual(command(p, "bounty claim"), 0, "Unknown contract id refuses /bounty claim");
                    c.assertValueEqual(GameModes.state(p).getCompoundOrEmpty(BountyBoard.STATE_KEY), badId,
                        "Unknown contract id compound preserved untouched");

                    CompoundTag tamperedReward = savedBackup.copy();
                    tamperedReward.getCompoundOrEmpty("survival").getCompoundOrEmpty("slayer").putInt("emeralds", 999);
                    GameModes.state(p).put(BountyBoard.STATE_KEY, tamperedReward.copy());
                    c.assertFalse(BountyBoard.writable(p), "Tampered emerald reward in format=1 fails closed");
                    c.assertValueEqual(command(p, "bounty claim"), 0, "Tampered reward refuses /bounty claim");
                    c.assertValueEqual(GameModes.state(p).getCompoundOrEmpty(BountyBoard.STATE_KEY), tamperedReward,
                        "Tampered reward compound preserved untouched");

                    GameModes.state(p).put(BountyBoard.STATE_KEY, savedBackup);
                    PlayerPersistence.save(p);

                    // Corrupt saved mode string fails closed safely without throwing.
                    GameModes.state(p).putString("active", "BOGUS_MODE");
                    try {
                        c.assertFalse(BountyBoard.usable(p), "Corrupt active mode fails usable() safely");
                        c.assertValueEqual(BountyBoard.open(p), 0, "Corrupt active mode refused /bounty");
                        c.assertValueEqual(BountyBoard.statusCommand(p), 0, "Corrupt active mode refused /bounty status");
                        c.assertValueEqual(BountyBoard.claimCommand(p), 0, "Corrupt active mode refused /bounty claim");
                        c.assertValueEqual(BountyBoard.rerollCommand(p), 0, "Corrupt active mode refused /bounty reroll");
                    } finally {
                        GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
                    }

                    // 4. Creative, Adventure, Spectator, wrong-mode, transition, and stale-player refusals.
                    for (GameType blockedType : List.of(GameType.CREATIVE, GameType.ADVENTURE, GameType.SPECTATOR)) {
                        p.setGameMode(blockedType);
                        c.assertFalse(BountyBoard.usable(p), blockedType + " is not usable");
                        c.assertValueEqual(command(p, "bounty"), 0, blockedType + " refused /bounty");
                        c.assertValueEqual(command(p, "bounty status"), 0, blockedType + " refused /bounty status");
                        c.assertValueEqual(command(p, "bounty claim"), 0, blockedType + " refused /bounty claim");
                        c.assertValueEqual(command(p, "bounty reroll"), 0, blockedType + " refused /bounty reroll");
                    }
                    p.setGameMode(GameType.SURVIVAL);

                    for (GameModes.Mode wrongMode : List.of(GameModes.Mode.CREATIVE, GameModes.Mode.HUB,
                        GameModes.Mode.MINIGAMES, GameModes.Mode.ADVENTURE, GameModes.Mode.HARDCORE)) {
                        GameModes.state(p).putString("active", wrongMode.name());
                        try {
                            c.assertFalse(BountyBoard.usable(p), "Mismatched/ineligible mode " + wrongMode + " is refused");
                            c.assertValueEqual(command(p, "bounty"), 0, wrongMode + " refused /bounty");
                            c.assertValueEqual(command(p, "bounty status"), 0, wrongMode + " refused /bounty status");
                            c.assertValueEqual(command(p, "bounty claim"), 0, wrongMode + " refused /bounty claim");
                            c.assertValueEqual(command(p, "bounty reroll"), 0, wrongMode + " refused /bounty reroll");
                        } finally {
                            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
                        }
                    }

                    GameModes.TRANSITIONS.add(p.getUUID());
                    try {
                        c.assertFalse(BountyBoard.usable(p), "Transition player is refused by ServerMenu.allowed");
                        c.assertValueEqual(BountyBoard.open(p), 0, "Transition player cannot open Bounty Board");
                    } finally {
                        GameModes.TRANSITIONS.remove(p.getUUID());
                    }

                    // Stale player (not registered as active player in PlayerList) is refused everywhere.
                    ServerPlayer stale = new ServerPlayer(s.server, c.getLevel(), p.getGameProfile(), p.clientInformation());
                    p.getAdvancements().setPlayer(p);
                    c.assertFalse(BountyBoard.activePlayer(stale), "Stale player fails activePlayer check");
                    c.assertValueEqual(BountyBoard.open(stale), 0, "Stale player cannot open menu");
                    c.assertValueEqual(BountyBoard.statusCommand(stale), 0, "Stale player cannot run status");
                    c.assertValueEqual(BountyBoard.claimCommand(stale), 0, "Stale player cannot claim");
                    c.assertValueEqual(BountyBoard.rerollCommand(stale), 0, "Stale player cannot reroll");
                    c.assertValueEqual(BountyBoard.claimContract(stale, BountyBoard.Category.SLAYER),
                        BountyBoard.ClaimOutcome.REFUSED, "Stale player direct claim refused");
                    c.assertValueEqual(BountyBoard.reroll(stale, BountyBoard.currentTick(p) + 99999L),
                        BountyBoard.RerollOutcome.REFUSED, "Stale player direct reroll refused");

                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void rerollClockShowsClaimFirstDuringCooldownWhenAllContractsComplete(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-clock", 2);

            BountyBoard.ensureBoard(p, GameModes.Mode.SURVIVAL);
            // Trigger a real reroll so lastRerollTick / active cooldown are set normally.
            c.assertValueEqual(command(p, "bounty reroll"), 1, "Initial /bounty reroll starts cooldown");

            BountyBoard.Board board = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertTrue(board != null && board.hasLastReroll, "Reroll cooldown timestamp recorded");
            for (BountyBoard.Category cat : BountyBoard.Category.values()) {
                BountyBoard.Contract cur = board.get(cat);
                board.set(cat, cur.withProgress(cur.target()));
            }
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, board);
            long remainAll = BountyBoard.remainingRerollTicks(board, BountyBoard.currentTick(p));
            c.assertTrue(remainAll > 0L, "Reroll cooldown is still active while all 3 contracts are complete");

            // Case 1: All 3 complete + active cooldown -> Claim First, no glint.
            c.assertValueEqual(command(p, "bounty"), 1, "/bounty opens Chest Menu while all complete on cooldown");
            c.assertTrue(p.containerMenu instanceof BountyBoard.Handler, "Opened screen is BountyBoard.Handler");
            try {
                BountyBoard.Handler menu = (BountyBoard.Handler) p.containerMenu;
                ItemStack clock = menu.getSlot(BountyBoard.REROLL_SLOT).getItem();
                c.assertTrue(clock.is(Items.CLOCK), "Reroll slot shows Clock icon");
                Component titleComp = clock.get(DataComponents.CUSTOM_NAME);
                c.assertTrue(titleComp != null, "Reroll Clock has custom name");
                c.assertValueEqual(titleComp.getString(), "Reroll Contracts (Claim First)",
                    "All-complete takes precedence over active cooldown in Reroll Clock title");
                ItemLore lore = clock.get(DataComponents.LORE);
                c.assertTrue(lore != null && !lore.lines().isEmpty(), "Reroll Clock has lore");
                c.assertTrue(lore.lines().stream().anyMatch(line ->
                    line.getString().contains("Claim completed contracts before rerolling.")),
                    "All-complete lore warns player to claim completed contracts first");
                c.assertFalse(Boolean.TRUE.equals(clock.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                    "Claim-first Clock has no enchantment glint");

                // Clicking during claim-first state must not reroll or consume/reset cooldown.
                long tickBeforeClick = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL).lastRerollTick;
                menu.clicked(BountyBoard.REROLL_SLOT, 0, ContainerInput.PICKUP, p);
                BountyBoard.Board afterClick = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
                c.assertValueEqual(afterClick.readyCount(), 3, "Clicking Claim-First Clock preserves all 3 completed contracts");
                c.assertValueEqual(afterClick.lastRerollTick, tickBeforeClick,
                    "Clicking Claim-First Clock does not reset cooldown");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            // Case 2: Fewer than 3 complete + active cooldown -> cooldown timer still displayed, no glint.
            BountyBoard.Board partial = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            BountyBoard.Contract harv = partial.get(BountyBoard.Category.HARVESTER);
            partial.set(BountyBoard.Category.HARVESTER, harv.withProgress(0));
            BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, partial);
            c.assertTrue(BountyBoard.remainingRerollTicks(partial, BountyBoard.currentTick(p)) > 0L,
                "Reroll cooldown is still active for partial-completion check");

            c.assertValueEqual(command(p, "bounty"), 1, "/bounty opens Chest Menu with 2/3 complete on cooldown");
            c.assertTrue(p.containerMenu instanceof BountyBoard.Handler, "Reopened screen is BountyBoard.Handler");
            try {
                BountyBoard.Handler menu = (BountyBoard.Handler) p.containerMenu;
                ItemStack clock = menu.getSlot(BountyBoard.REROLL_SLOT).getItem();
                c.assertTrue(clock.is(Items.CLOCK), "Reroll slot shows Clock icon during cooldown");
                Component titleComp = clock.get(DataComponents.CUSTOM_NAME);
                c.assertTrue(titleComp != null, "Cooldown Clock has custom name");
                String title = titleComp.getString();
                c.assertTrue(title.startsWith("Reroll Contracts (") && title.endsWith(")"),
                    "Cooldown Clock title uses timer format, got: " + title);
                c.assertFalse(title.equals("Reroll Contracts (Claim First)"),
                    "Partial-completion cooldown Clock does not show Claim First");
                c.assertFalse(title.equals("Reroll Contracts (Ready)"),
                    "Active cooldown Clock does not show Ready");
                ItemLore lore = clock.get(DataComponents.LORE);
                c.assertTrue(lore != null && lore.lines().stream().anyMatch(line ->
                    line.getString().startsWith("Cooldown: ") && line.getString().contains(" remaining.")),
                    "Cooldown Clock lore displays remaining cooldown time");
                c.assertFalse(Boolean.TRUE.equals(clock.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                    "Cooldown Clock has no enchantment glint");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void staleCooldownClockRefreshesOnFirstClickBeforeAllowingReroll(GameTestHelper c) {
        run(c, s -> {
            s.ensureNonPeacefulAndDrops();
            ServerPlayer p = s.survivor("bounty-stale", 2);

            BountyBoard.ensureBoard(p, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(command(p, "bounty reroll"), 1, "Initial /bounty reroll starts cooldown");

            BountyBoard.Board seeded = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
            c.assertTrue(seeded != null && seeded.hasLastReroll, "Reroll cooldown recorded");
            int seqBefore = seeded.rollSeq;
            String slayerBefore = seeded.get(BountyBoard.Category.SLAYER).def().id;
            String minerBefore = seeded.get(BountyBoard.Category.MINER).def().id;
            String harvBefore = seeded.get(BountyBoard.Category.HARVESTER).def().id;

            c.assertValueEqual(command(p, "bounty"), 1, "/bounty opens Chest Menu while cooldown is active");
            c.assertTrue(p.containerMenu instanceof BountyBoard.Handler, "Opened screen is BountyBoard.Handler");
            BountyBoard.Handler menu = (BountyBoard.Handler) p.containerMenu;
            try {
                ItemStack initialClock = menu.getSlot(BountyBoard.REROLL_SLOT).getItem();
                Component initialName = initialClock.get(DataComponents.CUSTOM_NAME);
                c.assertTrue(initialName != null && !initialName.getString().equals("Reroll Contracts (Ready)"),
                    "Clock initially displays active cooldown, not Ready");
                c.assertFalse(Boolean.TRUE.equals(initialClock.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                    "Cooldown Clock initially has no glint");

                // Expire the persisted cooldown behind the open menu without re-rendering it.
                BountyBoard.Board expired = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
                long expiredTick = BountyBoard.currentTick(p) - BountyBoard.REROLL_COOLDOWN_TICKS - 10L;
                expired.lastRerollTick = expiredTick;
                expired.hasLastReroll = true;
                BountyBoard.saveBoard(p, GameModes.Mode.SURVIVAL, expired);
                c.assertValueEqual(BountyBoard.remainingRerollTicks(
                    BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL), BountyBoard.currentTick(p)), 0L,
                    "Persisted cooldown has expired while menu remains open");

                // First click on stale cooldown Clock must ONLY refresh to Ready (no reroll executed!).
                menu.clicked(BountyBoard.REROLL_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == menu, "First click keeps menu open");
                BountyBoard.Board afterFirstClick = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
                c.assertValueEqual(afterFirstClick.rollSeq, seqBefore,
                    "First click on stale Clock does NOT reroll (rollSeq unchanged)");
                c.assertValueEqual(afterFirstClick.get(BountyBoard.Category.SLAYER).def().id, slayerBefore,
                    "First click preserves Slayer contract");
                c.assertValueEqual(afterFirstClick.get(BountyBoard.Category.MINER).def().id, minerBefore,
                    "First click preserves Miner contract");
                c.assertValueEqual(afterFirstClick.get(BountyBoard.Category.HARVESTER).def().id, harvBefore,
                    "First click preserves Harvester contract");
                c.assertValueEqual(afterFirstClick.lastRerollTick, expiredTick,
                    "First click does NOT consume cooldown timestamp");

                ItemStack refreshedClock = menu.getSlot(BountyBoard.REROLL_SLOT).getItem();
                Component refreshedName = refreshedClock.get(DataComponents.CUSTOM_NAME);
                c.assertTrue(refreshedName != null && refreshedName.getString().equals("Reroll Contracts (Ready)"),
                    "First click refreshes Clock title to Reroll Contracts (Ready)");
                c.assertTrue(Boolean.TRUE.equals(refreshedClock.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                    "Refreshed Ready Clock shows enchantment glint");

                // Second click now executes the reroll cleanly.
                menu.clicked(BountyBoard.REROLL_SLOT, 0, ContainerInput.PICKUP, p);
                BountyBoard.Board afterSecondClick = BountyBoard.readBoard(p, GameModes.Mode.SURVIVAL);
                c.assertTrue(afterSecondClick.rollSeq != seqBefore,
                    "Second click executes reroll cleanly and advances rollSeq");
                c.assertFalse(afterSecondClick.get(BountyBoard.Category.SLAYER).def().id.equals(slayerBefore),
                    "Second click rolls a new Slayer contract");
                ItemStack postRerollClock = menu.getSlot(BountyBoard.REROLL_SLOT).getItem();
                c.assertFalse(Boolean.TRUE.equals(postRerollClock.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                    "Post-reroll Clock returns to cooldown state without glint");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            s.succeed();
        });
    }
}
