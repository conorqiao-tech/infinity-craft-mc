package dev.convergence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.npc.villager.VillagerType;
import net.minecraft.world.entity.vehicle.boat.ChestBoat;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

/** Native connected sessions exercise TradeCycle villager rerolling, zero-exploit gates, cooldowns, and persistence. */
public class TradeCycleGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 4300L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> leasedChunks = new ArrayList<>();
        private final Map<BlockPos, BlockState> savedBlocks = new LinkedHashMap<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            BlockPos centerPos = c.absolutePos(new BlockPos(4, 2, 4));
            ChunkPos center = new ChunkPos(centerPos.getX() >> 4, centerPos.getZ() >> 4);
            c.getLevel().getChunkSource().addTicketWithRadius(ticket, center, 2);
            leasedChunks.add(center);
        }

        @Override void start() { body.accept(this); }

        Joined joinSurvivor(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            return joined;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            savedBlocks.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        void clearSpace(int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    set(x, minY - 1, z, Blocks.STONE.defaultBlockState());
                    for (int y = minY; y <= maxY; y++) {
                        set(x, y, z, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }

        Villager spawnVillager(int x, int y, int z, ResourceKey<VillagerProfession> profession, int level) {
            ServerLevel world = c.getLevel();
            Villager v = EntityTypes.VILLAGER.create(world, EntitySpawnReason.COMMAND);
            c.assertTrue(v != null, "Villager entity spawns cleanly");
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            v.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            v.setNoAi(true);
            v.setNoGravity(true);
            v.setVillagerData(new VillagerData(
                BuiltInRegistries.VILLAGER_TYPE.getOrThrow(VillagerType.PLAINS),
                BuiltInRegistries.VILLAGER_PROFESSION.getOrThrow(profession),
                level));
            v.setVillagerXp(0);
            world.addFreshEntity(v);
            spawned.add(v);
            return v;
        }

        <T extends Entity> T track(T entity) {
            spawned.add(entity);
            return entity;
        }

        void onClose(Runnable action) { undo.add(action); }

        @Override void cleanup() {
            RuntimeException problem = null;
            try {
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try { undo.get(i).run(); }
                    catch (RuntimeException failure) {
                        if (problem == null) problem = failure; else problem.addSuppressed(failure);
                    }
                }
                for (Entity entity : spawned) {
                    try {
                        if (entity instanceof Villager v) v.setTradingPlayer(null);
                        if (!entity.isRemoved()) entity.discard();
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure; else problem.addSuppressed(failure);
                    }
                }
                var entries = new ArrayList<>(savedBlocks.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
                }
            } finally {
                for (ChunkPos chunk : leasedChunks) {
                    try {
                        c.getLevel().getChunkSource().removeTicketWithRadius(ticket, chunk, 2);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure; else problem.addSuppressed(failure);
                    }
                }
                leasedChunks.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static void placePlayer(NativeSessionFixture.Joined joined, GameTestHelper c, int x, int y, int z) {
        BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
        joined.player.connection.teleport(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0, 0);
        joined.drain();
    }

    private static void lookAt(ServerPlayer p, Entity target) {
        Vec3 eye = p.getEyePosition();
        Vec3 center = target.getBoundingBox().getCenter();
        Vec3 diff = center.subtract(eye);
        double horiz = Math.sqrt(diff.x * diff.x + diff.z * diff.z);
        float yRot = (float) (Math.toDegrees(Math.atan2(diff.z, diff.x)) - 90.0);
        float xRot = (float) (-Math.toDegrees(Math.atan2(diff.y, horiz)));
        p.setYRot(yRot);
        p.setYHeadRot(yRot);
        p.setXRot(xRot);
    }

    private static InteractionResult sneakUse(ServerPlayer p, Entity entity) {
        return UseEntityCallback.EVENT.invoker().interact(
            p, p.level(), InteractionHand.MAIN_HAND, entity, new EntityHitResult(entity));
    }

    private static List<String> drainActionBars(NativeSessionFixture.Joined joined) {
        List<String> overlays = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectActionBars(packet, overlays);
        }
        return overlays;
    }

    private static void collectActionBars(Packet<?> packet, List<String> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectActionBars(sub, out));
        } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
            out.add(bar.text().getString());
        } else if (packet instanceof ClientboundSystemChatPacket sys && sys.overlay()) {
            out.add(sys.content().getString());
        }
    }

    private static void assertCleanOverlay(GameTestHelper c, String text, String label) {
        c.assertTrue(text != null && !text.isEmpty(), label + " overlay is non-empty");
        c.assertTrue(text.codePointCount(0, text.length()) <= TradeCycle.MAX_OVERLAY_CODE_POINTS,
            label + " overlay stays within 120 code points: " + text);
        c.assertFalse(text.contains("§"), label + " overlay contains no section sign: " + text);
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            c.assertFalse(Character.isISOControl(cp), label + " overlay contains no ISO control char");
            c.assertFalse(Character.getType(cp) == Character.FORMAT, label + " overlay contains no FORMAT char");
            i += Character.charCount(cp);
        }
    }

    private static void assertValidOffers(GameTestHelper c, MerchantOffers offers, String label) {
        c.assertTrue(offers != null && !offers.isEmpty(), label + " has non-empty MerchantOffers");
        for (MerchantOffer offer : offers) {
            c.assertFalse(offer.getCostA().isEmpty(), label + " offer has non-empty costA");
            c.assertFalse(offer.getResult().isEmpty(), label + " offer has non-empty result");
        }
    }

    // ---- Test 1: Real UseEntityCallback + /rerolltrade without consuming emerald --------------

    @GameTest(maxTicks = 400)
    public void rerollViaUseEntityAndCommandWithoutConsumingEmerald(GameTestHelper c) {
        run(c, s -> {
            s.clearSpace(1, 9, 2, 5, 1, 7);
            var joined = s.joinSurvivor("cycle_basic", 2);
            ServerPlayer p = joined.player;
            placePlayer(joined, c, 2, 2, 4);

            Villager librarian = s.spawnVillager(4, 2, 4, VillagerProfession.LIBRARIAN, 1);
            Villager armorer = s.spawnVillager(2, 2, 6, VillagerProfession.ARMORER, 1);

            MerchantOffers initialLibOffers = librarian.getOffers();
            assertValidOffers(c, initialLibOffers, "Initial Librarian");

            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 3));
            p.setShiftKeyDown(true);
            drainActionBars(joined);

            InteractionResult result = sneakUse(p, librarian);
            c.assertValueEqual(result, InteractionResult.SUCCESS, "Sneak+Emerald on Novice Librarian returns SUCCESS");
            c.assertValueEqual(p.getMainHandItem().getCount(), 3, "Emerald is NOT consumed by reroll");
            c.assertTrue(p.getMainHandItem().is(Items.EMERALD), "Main hand still holds Emerald");

            MerchantOffers rerolledLibOffers = librarian.getOffers();
            c.assertTrue(rerolledLibOffers != initialLibOffers, "Librarian MerchantOffers instance regenerated");
            assertValidOffers(c, rerolledLibOffers, "Rerolled Librarian");

            List<String> bars = drainActionBars(joined);
            c.assertTrue(bars.stream().anyMatch(msg -> msg.startsWith("Reroll • ")),
                "Sneak+Emerald reroll sends 'Reroll • ...' action-bar preview");
            for (String bar : bars) assertCleanOverlay(c, bar, "Librarian reroll");

            // Wait past the 20-tick cooldown and test /rerolltrade on the Novice Armorer.
            s.later(TradeCycle.COOLDOWN_TICKS + 1, () -> {
                MerchantOffers initialArmorerOffers = armorer.getOffers();
                assertValidOffers(c, initialArmorerOffers, "Initial Armorer");
                p.setShiftKeyDown(false);
                lookAt(p, armorer);
                drainActionBars(joined);

                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade");

                MerchantOffers rerolledArmorerOffers = armorer.getOffers();
                c.assertTrue(rerolledArmorerOffers != initialArmorerOffers,
                    "/rerolltrade regenerated Novice Armorer offers");
                assertValidOffers(c, rerolledArmorerOffers, "Rerolled Armorer");
                c.assertValueEqual(p.getMainHandItem().getCount(), 3,
                    "/rerolltrade does not consume held emeralds");

                List<String> cmdBars = drainActionBars(joined);
                c.assertTrue(cmdBars.stream().anyMatch(msg -> msg.startsWith("Reroll • ")),
                    "/rerolltrade sends 'Reroll • ...' action-bar preview");
                for (String bar : cmdBars) assertCleanOverlay(c, bar, "Armorer reroll");
                s.succeed();
            });
        });
    }

    // ---- Test 2: Zero-exploit refusals & PASS on ineligible villagers and non-villagers -------

    @GameTest(maxTicks = 400)
    public void refusesIneligibleVillagersAndNonVillagerEntitiesWithPass(GameTestHelper c) {
        run(c, s -> {
            s.clearSpace(1, 9, 2, 5, 1, 8);
            var joined = s.joinSurvivor("cycle_refuse", 4);
            var trader = s.joinSurvivor("cycle_trader", 8);
            ServerPlayer p = joined.player;
            placePlayer(joined, c, 4, 2, 4);
            placePlayer(trader, c, 8, 2, 4);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 1));
            p.setShiftKeyDown(true);

            // 1. Traded villager (xp > 0)
            Villager tradedXp = s.spawnVillager(5, 2, 4, VillagerProfession.LIBRARIAN, 1);
            MerchantOffers tradedXpBefore = tradedXp.getOffers();
            tradedXp.setVillagerXp(5);
            c.assertValueEqual(sneakUse(p, tradedXp), InteractionResult.PASS, "Traded (xp>0) villager returns PASS");
            lookAt(p, tradedXp);
            s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade");
            c.assertTrue(tradedXp.getOffers() == tradedXpBefore, "Traded (xp>0) offers stay untouched");

            // 2. Used offer villager (xp == 0 but uses > 0)
            Villager usedOffer = s.spawnVillager(5, 2, 3, VillagerProfession.ARMORER, 1);
            MerchantOffers usedBefore = usedOffer.getOffers();
            usedBefore.getFirst().increaseUses();
            c.assertValueEqual(sneakUse(p, usedOffer), InteractionResult.PASS, "Used-offer villager returns PASS");
            c.assertTrue(usedOffer.getOffers() == usedBefore, "Used-offer villager trades stay untouched");

            // 3. Level >= 2 villager
            Villager apprentice = s.spawnVillager(3, 2, 4, VillagerProfession.LIBRARIAN, 2);
            MerchantOffers apprenticeBefore = apprentice.getOffers();
            c.assertValueEqual(sneakUse(p, apprentice), InteractionResult.PASS, "Level 2 villager returns PASS");
            lookAt(p, apprentice);
            s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade");
            c.assertTrue(apprentice.getOffers() == apprenticeBefore, "Level 2 villager offers stay untouched");

            // 4. Nitwit
            Villager nitwit = s.spawnVillager(4, 2, 5, VillagerProfession.NITWIT, 1);
            c.assertValueEqual(sneakUse(p, nitwit), InteractionResult.PASS, "Nitwit villager returns PASS");

            // 5. Unemployed (NONE)
            Villager unemployed = s.spawnVillager(4, 2, 3, VillagerProfession.NONE, 1);
            c.assertValueEqual(sneakUse(p, unemployed), InteractionResult.PASS, "Unemployed villager returns PASS");

            // 6. Baby villager
            Villager baby = s.spawnVillager(5, 2, 5, VillagerProfession.LIBRARIAN, 1);
            baby.setBaby(true);
            c.assertTrue(baby.isBaby(), "Baby villager is indeed a baby");
            c.assertValueEqual(sneakUse(p, baby), InteractionResult.PASS, "Baby villager returns PASS");

            // 7. Sleeping villager on a real bed
            s.set(3, 2, 5, Blocks.BED.red().defaultBlockState()
                .setValue(BedBlock.FACING, Direction.NORTH).setValue(BedBlock.PART, BedPart.HEAD));
            BlockPos foot = s.set(3, 2, 6, Blocks.BED.red().defaultBlockState()
                .setValue(BedBlock.FACING, Direction.NORTH).setValue(BedBlock.PART, BedPart.FOOT));
            Villager sleeper = s.spawnVillager(3, 2, 6, VillagerProfession.ARMORER, 1);
            MerchantOffers sleeperBefore = sleeper.getOffers();
            sleeper.startSleeping(foot);
            c.assertTrue(sleeper.isSleeping(), "Villager is sleeping in bed");
            c.assertValueEqual(sneakUse(p, sleeper), InteractionResult.PASS, "Sleeping villager returns PASS");
            c.assertTrue(sleeper.getOffers() == sleeperBefore, "Sleeping villager offers stay untouched");

            // 8. Currently-trading villager
            Villager busy = s.spawnVillager(6, 2, 4, VillagerProfession.LIBRARIAN, 1);
            MerchantOffers busyBefore = busy.getOffers();
            busy.setTradingPlayer(trader.player);
            c.assertValueEqual(sneakUse(p, busy), InteractionResult.PASS, "Currently-trading villager returns PASS");
            c.assertTrue(busy.getOffers() == busyBefore, "Currently-trading villager offers stay untouched");
            busy.setTradingPlayer(null);

            // 9. convergence_friend and AgentCompanions.TAG (infinity_agent)
            Villager friend = s.spawnVillager(2, 2, 4, VillagerProfession.LIBRARIAN, 1);
            friend.addTag(TradeCycle.FRIEND_TAG);
            MerchantOffers friendBefore = friend.getOffers();
            c.assertValueEqual(sneakUse(p, friend), InteractionResult.PASS, "convergence_friend villager returns PASS");
            c.assertTrue(friend.getOffers() == friendBefore, "convergence_friend offers stay untouched");

            Villager agentTagged = s.spawnVillager(2, 2, 5, VillagerProfession.ARMORER, 1);
            agentTagged.addTag(AgentCompanions.TAG);
            MerchantOffers agentBefore = agentTagged.getOffers();
            c.assertValueEqual(sneakUse(p, agentTagged), InteractionResult.PASS, "infinity_agent villager returns PASS");
            c.assertTrue(agentTagged.getOffers() == agentBefore, "infinity_agent offers stay untouched");

            // 10. Non-villager vanilla interactive entities MUST return PASS (never swallowed!)
            ServerLevel world = c.getLevel();
            BlockPos standPos = c.absolutePos(new BlockPos(5, 2, 2));
            ArmorStand stand = s.track(new ArmorStand(world, standPos.getX() + 0.5, standPos.getY(), standPos.getZ() + 0.5));
            world.addFreshEntity(stand);
            c.assertValueEqual(sneakUse(p, stand), InteractionResult.PASS, "ArmorStand interaction returns PASS");

            ItemFrame frame = s.track(EntityTypes.ITEM_FRAME.create(world, EntitySpawnReason.COMMAND));
            c.assertTrue(frame != null, "ItemFrame created");
            frame.setPos(standPos.getX() + 1.5, standPos.getY(), standPos.getZ() + 0.5);
            world.addFreshEntity(frame);
            c.assertValueEqual(sneakUse(p, frame), InteractionResult.PASS, "ItemFrame interaction returns PASS");

            ChestBoat boat = s.track(EntityTypes.OAK_CHEST_BOAT.create(world, EntitySpawnReason.COMMAND));
            c.assertTrue(boat != null, "ChestBoat created");
            boat.setPos(standPos.getX() - 1.5, standPos.getY(), standPos.getZ() + 0.5);
            world.addFreshEntity(boat);
            c.assertValueEqual(sneakUse(p, boat), InteractionResult.PASS, "ChestBoat interaction returns PASS");

            s.succeed();
        });
    }

    // ---- Test 3: 20-tick cooldown (per-player & per-villager, retained across reconnect) + stone wall ----

    @GameTest(maxTicks = 400)
    public void enforcesTwentyTickCooldownAcrossDisconnectAndBlocksWallRaycast(GameTestHelper c) {
        run(c, s -> {
            s.clearSpace(1, 9, 2, 5, 1, 8);
            var joinedA = s.joinSurvivor("cycle_cd_a", 2);
            var joinedB = s.joinSurvivor("cycle_cd_b", 6);
            ServerPlayer pA = joinedA.player;
            ServerPlayer pB = joinedB.player;
            placePlayer(joinedA, c, 2, 2, 4);
            placePlayer(joinedB, c, 6, 2, 4);

            Villager lib = s.spawnVillager(4, 2, 4, VillagerProfession.LIBRARIAN, 1);
            Villager arm = s.spawnVillager(2, 2, 6, VillagerProfession.ARMORER, 1);

            pA.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 1));
            pA.setShiftKeyDown(true);
            pB.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 1));
            pB.setShiftKeyDown(true);

            // First reroll succeeds and starts 20-tick cooldown on both pA and lib.
            MerchantOffers libInitial = lib.getOffers();
            c.assertValueEqual(sneakUse(pA, lib), InteractionResult.SUCCESS, "Initial reroll succeeds");
            MerchantOffers libAfterFirst = lib.getOffers();
            c.assertTrue(libAfterFirst != libInitial, "Initial reroll regenerated offers");
            int firstTick = s.server.getTickCount();

            // Immediate retry by same player on same villager is blocked.
            sneakUse(pA, lib);
            c.assertTrue(lib.getOffers() == libAfterFirst, "Immediate retry blocked by cooldown");

            // Immediate attempt by same player on a DIFFERENT villager is blocked by per-player cooldown.
            MerchantOffers armInitial = arm.getOffers();
            lookAt(pA, arm);
            s.server.getCommands().performPrefixedCommand(pA.createCommandSourceStack(), "rerolltrade");
            c.assertTrue(arm.getOffers() == armInitial, "Per-player cooldown blocks second villager");

            // Immediate attempt by DIFFERENT player on the SAME villager is blocked by per-villager cooldown.
            sneakUse(pB, lib);
            c.assertTrue(lib.getOffers() == libAfterFirst, "Per-villager cooldown blocks second player");

            // Disconnect and reconnect pA: cooldown MUST remain active across reconnect!
            s.reconnect(joinedA, reconnectedA -> {
                ServerPlayer pA2 = reconnectedA.player;
                placePlayer(reconnectedA, c, 2, 2, 4);
                int elapsed = s.server.getTickCount() - firstTick;
                c.assertTrue(elapsed < TradeCycle.COOLDOWN_TICKS,
                    "Reconnect finished within 20-tick cooldown window (elapsed=" + elapsed + ")");

                lookAt(pA2, arm);
                s.server.getCommands().performPrefixedCommand(pA2.createCommandSourceStack(), "rerolltrade");
                c.assertTrue(arm.getOffers() == armInitial,
                    "Player cooldown persists across disconnect/reconnect");

                // Wait for cooldown to expire, then test solid stone wall blocking raycast.
                int waitTicks = Math.max(1, (TradeCycle.COOLDOWN_TICKS - elapsed) + 1);
                s.later(waitTicks, () -> {
                    // Place solid 2-high stone wall directly between pA2 (2,2,4) and arm (2,2,6) at (2,2..3,5).
                    s.set(2, 2, 5, Blocks.STONE.defaultBlockState());
                    s.set(2, 3, 5, Blocks.STONE.defaultBlockState());

                    lookAt(pA2, arm);
                    s.server.getCommands().performPrefixedCommand(pA2.createCommandSourceStack(), "rerolltrade");
                    c.assertTrue(arm.getOffers() == armInitial,
                        "Solid stone wall blocks /rerolltrade line-of-sight raycast");

                    // Clear wall -> /rerolltrade now succeeds past the expired cooldown!
                    s.set(2, 2, 5, Blocks.AIR.defaultBlockState());
                    s.set(2, 3, 5, Blocks.AIR.defaultBlockState());
                    lookAt(pA2, arm);
                    s.server.getCommands().performPrefixedCommand(pA2.createCommandSourceStack(), "rerolltrade");
                    c.assertTrue(arm.getOffers() != armInitial,
                        "After cooldown expires and wall is cleared, /rerolltrade succeeds");
                    assertValidOffers(c, arm.getOffers(), "Post-wall Armorer");
                    s.succeed();
                });
            });
        });
    }

    // ---- Test 4: Modified/oversized emeralds & non-sneak pass-through -------------------------

    @GameTest(maxTicks = 400)
    public void refusesModifiedOrOversizedEmeraldsAndNonSneakPassthrough(GameTestHelper c) {
        run(c, s -> {
            s.clearSpace(1, 8, 2, 5, 1, 7);
            var joined = s.joinSurvivor("cycle_item", 2);
            ServerPlayer p = joined.player;
            placePlayer(joined, c, 2, 2, 4);

            Villager lib = s.spawnVillager(4, 2, 4, VillagerProfession.LIBRARIAN, 1);
            MerchantOffers before = lib.getOffers();

            // 1. Plain emerald, NOT sneaking -> PASS
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 4));
            p.setShiftKeyDown(false);
            c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Non-sneak emerald returns PASS");
            c.assertTrue(lib.getOffers() == before, "Non-sneak does not reroll");
            c.assertValueEqual(p.getMainHandItem().getCount(), 4, "Non-sneak keeps emerald count");

            p.setShiftKeyDown(true);

            // 2. Custom-named emerald -> PASS
            ItemStack named = new ItemStack(Items.EMERALD, 2);
            named.set(DataComponents.CUSTOM_NAME, Component.literal("Lucky Emerald"));
            p.setItemInHand(InteractionHand.MAIN_HAND, named);
            c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Custom-named emerald returns PASS");
            c.assertTrue(lib.getOffers() == before, "Custom-named emerald does not reroll");
            c.assertValueEqual(p.getMainHandItem().getCount(), 2, "Custom-named emerald count untouched");

            // 3. CUSTOM_DATA emerald -> PASS
            ItemStack tagged = new ItemStack(Items.EMERALD, 2);
            CompoundTag custom = new CompoundTag();
            custom.putString("origin", "custom");
            tagged.set(DataComponents.CUSTOM_DATA, CustomData.of(custom));
            p.setItemInHand(InteractionHand.MAIN_HAND, tagged);
            c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "CUSTOM_DATA emerald returns PASS");
            c.assertTrue(lib.getOffers() == before, "CUSTOM_DATA emerald does not reroll");

            // 4. Oversized emerald stack (count > maxStackSize) -> PASS & untouched
            ItemStack oversized = new ItemStack(Items.EMERALD, 65);
            p.setItemInHand(InteractionHand.MAIN_HAND, oversized);
            c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Oversized emerald stack returns PASS");
            c.assertTrue(lib.getOffers() == before, "Oversized emerald stack does not reroll");
            c.assertValueEqual(p.getMainHandItem().getCount(), 65, "Oversized emerald count untouched");

            // 5. Navigator & convergence:* items -> PASS
            p.setItemInHand(InteractionHand.MAIN_HAND, ServerMenu.navigator(p));
            c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Navigator returns PASS");
            if (!Convergence.ITEMS.isEmpty()) {
                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Convergence.ITEMS.values().iterator().next()));
                c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "convergence:* item returns PASS");
            }

            // 6. Plain emerald stack -> SUCCESS & count stays intact
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 5));
            c.assertValueEqual(sneakUse(p, lib), InteractionResult.SUCCESS, "Plain emerald stack succeeds");
            c.assertTrue(lib.getOffers() != before, "Plain emerald rerolls offers");
            c.assertValueEqual(p.getMainHandItem().getCount(), 5, "Vanilla emerald stack count untouched");

            s.succeed();
        });
    }

    // ---- Test 5: Toggle persistence, unknown future NBT, mode/Adventure/stale gates & sanitizer ----

    @GameTest(maxTicks = 400)
    public void togglePersistenceFutureNbtModeGatesAndSanitization(GameTestHelper c) {
        run(c, s -> {
            s.clearSpace(1, 8, 2, 5, 1, 7);
            var joined = s.joinSurvivor("cycle_persist", 2);
            ServerPlayer oldPlayer = joined.player;
            placePlayer(joined, c, 2, 2, 4);

            Villager lib = s.spawnVillager(4, 2, 4, VillagerProfession.LIBRARIAN, 1);
            MerchantOffers before = lib.getOffers();

            // Default ON, then /rerolltrade off persists across full disconnect/reconnect.
            c.assertTrue(TradeCycle.isEnabled(oldPlayer), "TradeCycle defaults to ON");
            s.server.getCommands().performPrefixedCommand(oldPlayer.createCommandSourceStack(), "rerolltrade off");
            c.assertFalse(TradeCycle.isEnabled(oldPlayer), "/rerolltrade off disables TradeCycle");

            CompoundTag savedV1 = GameModes.state(oldPlayer).getCompoundOrEmpty(TradeCycle.NBT_KEY);
            c.assertTrue(savedV1.get(TradeCycle.NBT_FORMAT) instanceof IntTag fmt && fmt.value() == TradeCycle.FORMAT,
                "Saved villager_cycle_v1 uses strict IntTag format=1");

            s.reconnect(joined, reconnected -> {
                ServerPlayer p = reconnected.player;
                placePlayer(reconnected, c, 2, 2, 4);

                // Persisted OFF after reload
                c.assertFalse(TradeCycle.isEnabled(p), "/rerolltrade off persists across reload");

                // Stale disconnected player reference is strictly refused
                c.assertFalse(TradeCycle.isCurrentPlayer(oldPlayer), "Disconnected player fails isCurrentPlayer");
                c.assertValueEqual(TradeCycle.setEnabled(oldPlayer, true), 0, "Stale player cannot toggle setting");
                c.assertValueEqual(TradeCycle.commandReroll(oldPlayer), 0, "Stale player cannot run /rerolltrade");
                oldPlayer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 1));
                oldPlayer.setShiftKeyDown(true);
                c.assertValueEqual(TradeCycle.onUseEntity(oldPlayer, c.getLevel(), InteractionHand.MAIN_HAND, lib,
                    new EntityHitResult(lib)), InteractionResult.PASS, "Stale player UseEntity returns PASS");
                c.assertFalse(TradeCycle.isEnabled(p), "Stale player call did not alter active player's setting");

                // While OFF, both Sneak+Emerald and /rerolltrade refuse cleanly
                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.EMERALD, 1));
                p.setShiftKeyDown(true);
                c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Disabled player Sneak+Emerald returns PASS");
                lookAt(p, lib);
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade");
                c.assertTrue(lib.getOffers() == before, "Disabled player cannot reroll trades");

                // Unknown future format and malformed v1 compounds MUST fail closed (OFF) and stay untouched.
                CompoundTag future = new CompoundTag();
                future.putInt(TradeCycle.NBT_FORMAT, 2);
                future.putBoolean(TradeCycle.NBT_ENABLED, true);
                future.putString("future_field", "preserve_me");
                CompoundTag expectedFuture = future.copy();
                GameModes.state(p).put(TradeCycle.NBT_KEY, future);

                c.assertFalse(TradeCycle.isEnabled(p), "Unknown future format fails closed to OFF");
                c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Future format refuses Sneak+Emerald");
                c.assertValueEqual(TradeCycle.commandReroll(p), 0, "Future format refuses /rerolltrade");
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade off");
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade on");
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade status");
                c.assertValueEqual(GameModes.state(p).get(TradeCycle.NBT_KEY), expectedFuture,
                    "Unknown future format compound is preserved untouched");

                CompoundTag badType = new CompoundTag();
                badType.putInt(TradeCycle.NBT_FORMAT, 1);
                badType.putString(TradeCycle.NBT_ENABLED, "yes");
                CompoundTag expectedBad = badType.copy();
                GameModes.state(p).put(TradeCycle.NBT_KEY, badType);
                c.assertFalse(TradeCycle.isEnabled(p), "Malformed v1 enabled field fails closed to OFF");
                c.assertValueEqual(TradeCycle.setEnabled(p, true), 0, "Malformed v1 compound is not overwritten");
                c.assertValueEqual(GameModes.state(p).get(TradeCycle.NBT_KEY), expectedBad,
                    "Malformed v1 compound is preserved untouched");

                for (byte badByte : new byte[] { 2, -1 }) {
                    CompoundTag badBool = new CompoundTag();
                    badBool.putInt(TradeCycle.NBT_FORMAT, 1);
                    badBool.putByte(TradeCycle.NBT_ENABLED, badByte);
                    CompoundTag expectedBool = badBool.copy();
                    GameModes.state(p).put(TradeCycle.NBT_KEY, badBool);
                    c.assertFalse(TradeCycle.isEnabled(p), "Invalid boolean byte " + badByte + " fails closed to OFF");
                    c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS,
                        "Invalid boolean byte " + badByte + " refuses Sneak+Emerald");
                    c.assertValueEqual(TradeCycle.commandReroll(p), 0,
                        "Invalid boolean byte " + badByte + " refuses /rerolltrade");
                    c.assertValueEqual(TradeCycle.setEnabled(p, true), 0,
                        "Invalid boolean byte " + badByte + " blocks /rerolltrade on");
                    c.assertValueEqual(TradeCycle.setEnabled(p, false), 0,
                        "Invalid boolean byte " + badByte + " blocks /rerolltrade off");
                    c.assertValueEqual(GameModes.state(p).get(TradeCycle.NBT_KEY), expectedBool,
                        "Invalid boolean byte " + badByte + " compound preserved untouched");
                }

                // Restore clean v1 ON state for mode / Adventure refusal checks
                GameModes.state(p).remove(TradeCycle.NBT_KEY);
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade on");
                c.assertTrue(TradeCycle.isEnabled(p), "/rerolltrade on re-enables cleanly");

                // Adventure GameType refused
                p.setGameMode(GameType.ADVENTURE);
                c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Adventure GameType Sneak+Emerald returns PASS");
                lookAt(p, lib);
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade");
                c.assertTrue(lib.getOffers() == before, "Adventure GameType cannot reroll trades");
                p.setGameMode(GameType.SURVIVAL);

                // Wrong Infinity mode (HUB while in Survival world) AND invalid saved mode string caught safely
                String prevMode = GameModes.state(p).getStringOr("active", "SURVIVAL");
                s.onClose(() -> GameModes.state(p).putString("active", prevMode));
                GameModes.state(p).putString("active", "HUB");
                c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Wrong mode Sneak+Emerald returns PASS");
                s.server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "rerolltrade");
                c.assertTrue(lib.getOffers() == before, "Wrong mode cannot reroll trades");

                GameModes.state(p).putString("active", "NOT_A_REAL_MODE");
                c.assertValueEqual(sneakUse(p, lib), InteractionResult.PASS, "Unknown active mode caught safely");
                c.assertValueEqual(TradeCycle.commandReroll(p), 0, "Unknown active mode command caught safely");
                GameModes.state(p).putString("active", prevMode);

                // Sanitizer hardening: strips §. pairs, stray §, ISO controls, Unicode FORMAT chars, caps <= 120 code points
                String hostile = "§a§lReroll • \u202E\u200B\u2066Bad\n\r\t\u0000Name§ " + "😀".repeat(130) + "§";
                String cleaned = TradeCycle.sanitizeOverlay(hostile);
                assertCleanOverlay(c, cleaned, "Hostile string");
                c.assertFalse(cleaned.contains("aReroll"), "§a pair stripped both § and 'a'");
                c.assertFalse(cleaned.contains("lReroll"), "§l pair stripped both § and 'l'");
                c.assertTrue(cleaned.startsWith("Reroll • BadName"), "Sanitizer kept safe text intact: " + cleaned);

                ItemStack evilResult = new ItemStack(Items.BOOK, 1);
                evilResult.set(DataComponents.CUSTOM_NAME, Component.literal(
                    "§4§k\u202E\u200BEvil\nBook " + "X".repeat(150) + "§"));
                MerchantOffer synthetic = new MerchantOffer(
                    new ItemCost(Items.EMERALD, 12), Optional.empty(), evilResult, 12, 2, 0.05F);
                String preview = TradeCycle.formatOfferPreview(synthetic);
                assertCleanOverlay(c, preview, "Hostile offer preview");
                c.assertTrue(preview.startsWith("Reroll • 12 Emerald -> 1 EvilBook"),
                    "Offer preview strips formatting and preserves readable summary: " + preview);

                s.succeed();
            });
        });
    }
}
