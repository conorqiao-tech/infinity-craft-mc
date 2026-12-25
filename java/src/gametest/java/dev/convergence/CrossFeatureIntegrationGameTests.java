package dev.convergence;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * End-to-end cross-feature integration verification across the 9 combined Vanilla+ PRs
 * plus upstream ItemMagnet, WorldInspect, and UseBlockCallback cold-chunk guards.
 */
public class CrossFeatureIntegrationGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSeq = 9100L;

    private record LeasedChunk(ServerLevel level, ChunkPos pos) {}

    private static List<String> drainMessages(NativeSessionFixture.Joined j, boolean overlayOnly) {
        List<String> out = new ArrayList<>();
        PositionMoveRotation pos = PositionMoveRotation.of(j.player);
        for (Packet<?> p : j.wire.drain()) {
            pos = collectAndAck(j, p, pos, out, overlayOnly);
        }
        return out;
    }

    private static List<String> drainOverlays(NativeSessionFixture.Joined j) {
        return drainMessages(j, true);
    }

    private static PositionMoveRotation collectAndAck(
        NativeSessionFixture.Joined j,
        Packet<?> packet,
        PositionMoveRotation pos,
        List<String> out,
        boolean overlayOnly
    ) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            for (Packet<?> sub : bundle.subPackets()) {
                pos = collectAndAck(j, sub, pos, out, overlayOnly);
            }
        } else if (packet instanceof ClientboundSystemChatPacket sys && sys.overlay() == overlayOnly) {
            out.add(sys.content().getString());
        } else if (packet instanceof ClientboundRespawnPacket) {
            j.player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
        } else if (packet instanceof ClientboundPlayerPositionPacket move) {
            pos = PositionMoveRotation.calculateAbsolute(pos, move.change(), move.relatives());
            Vec3 at = pos.position();
            j.player.connection.handleAcceptTeleportPacket(
                new ServerboundAcceptTeleportationPacket(move.id(), at.x(), at.y(), at.z(), pos.yRot(), pos.xRot()));
        } else if (packet instanceof ClientboundChunkBatchFinishedPacket) {
            j.player.connection.handleChunkBatchReceived(new ServerboundChunkBatchReceivedPacket(64f));
            j.player.level().getChunkSource().move(j.player);
        } else if (packet instanceof ClientboundKeepAlivePacket keepAlive) {
            j.player.connection.handleKeepAlive(new ServerboundKeepAlivePacket(keepAlive.getId()));
        }
        return pos;
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final TicketType ticket = new TicketType(
            ++ticketSeq,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
        );
        private final List<LeasedChunk> leased = new ArrayList<>();
        private final Map<BlockPos, BlockState> savedBlocks = new LinkedHashMap<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final Set<String> priorShrines = new HashSet<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            for (GameModes.Mode m : List.of(GameModes.Mode.SURVIVAL, GameModes.Mode.HARDCORE, GameModes.Mode.CREATIVE)) {
                for (TrailShrine.ShrineRecord r : TrailShrine.shrinesForMode(server, m)) {
                    priorShrines.add(r.id());
                }
            }
        }

        void lease(BlockPos center, int radiusChunks) {
            lease(level, center, radiusChunks);
        }

        void lease(ServerLevel target, BlockPos center, int radiusChunks) {
            ChunkPos cpos = new ChunkPos(center.getX() >> 4, center.getZ() >> 4);
            for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
                for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
                    ChunkPos cp = new ChunkPos(cpos.x() + dx, cpos.z() + dz);
                    target.getChunk(cp.x(), cp.z());
                    target.getChunkSource().addTicketWithRadius(ticket, cp, 2);
                    leased.add(new LeasedChunk(target, cp));
                }
            }
        }

        boolean entitiesLoaded(BlockPos origin) {
            int minCx = SectionPos.posToSectionCoord(origin.getX() - 2.0);
            int maxCx = SectionPos.posToSectionCoord(origin.getX() + TrailShrine.WIDTH + 2.0);
            int minCz = SectionPos.posToSectionCoord(origin.getZ() - 2.0);
            int maxCz = SectionPos.posToSectionCoord(origin.getZ() + TrailShrine.DEPTH + 2.0);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) {
                        return false;
                    }
                }
            }
            return true;
        }

        void await(String label, int maxTicks, BooleanSupplier ready, Runnable then) {
            if (ready.getAsBoolean()) {
                then.run();
                return;
            }
            c.assertTrue(maxTicks > 0, "Timed out waiting for: " + label);
            later(1, () -> await(label, maxTicks - 1, ready, then));
        }

        void saveArea(BlockPos origin, int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int x = minX; x <= maxX; x++) {
                        BlockPos pos = origin.offset(x, y, z).immutable();
                        savedBlocks.putIfAbsent(pos, level.getBlockState(pos));
                    }
                }
            }
        }

        void clearAndFloor(BlockPos origin, int radius) {
            saveArea(origin, -radius, radius, -2, 6, -radius, radius);
            for (int z = -radius; z <= radius; z++) {
                for (int x = -radius; x <= radius; x++) {
                    level.setBlock(origin.offset(x, -1, z), Blocks.GRASS_BLOCK.defaultBlockState(), QUIET);
                    level.setBlock(origin.offset(x, -2, z), Blocks.DIRT.defaultBlockState(), QUIET);
                    for (int y = 0; y <= 6; y++) {
                        level.setBlock(origin.offset(x, y, z), Blocks.AIR.defaultBlockState(), QUIET);
                    }
                }
            }
        }

        @Override void start() {
            join("CrossInt_" + Math.abs(ticketSeq), 2);
            body.accept(this);
        }

        @Override void cleanup() {
            Throwable first = null;
            for (Entity e : spawned) {
                try {
                    if (!e.isRemoved()) e.discard();
                } catch (Throwable t) {
                    if (first == null) first = t; else first.addSuppressed(t);
                }
            }
            for (GameModes.Mode m : List.of(GameModes.Mode.SURVIVAL, GameModes.Mode.HARDCORE, GameModes.Mode.CREATIVE)) {
                for (TrailShrine.ShrineRecord r : TrailShrine.shrinesForMode(server, m)) {
                    if (!priorShrines.contains(r.id())) {
                        try {
                            TrailShrine.removeShrineForTest(server, r.id());
                        } catch (Throwable t) {
                            if (first == null) first = t; else first.addSuppressed(t);
                        }
                    }
                }
            }
            for (int i = undo.size() - 1; i >= 0; i--) {
                try { undo.get(i).run(); } catch (Throwable t) {
                    if (first == null) first = t; else first.addSuppressed(t);
                }
            }
            List<Map.Entry<BlockPos, BlockState>> entries = new ArrayList<>(savedBlocks.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                try {
                    level.setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
                } catch (Throwable t) {
                    if (first == null) first = t; else first.addSuppressed(t);
                }
            }
            for (LeasedChunk lc : leased) {
                try {
                    lc.level().getChunkSource().removeTicketWithRadius(ticket, lc.pos(), 2);
                } catch (Throwable t) {
                    if (first == null) first = t; else first.addSuppressed(t);
                }
            }
            QuickHudPanel.resetRuntimeState();
            if (first instanceof RuntimeException re) throw re;
            if (first != null) throw new RuntimeException(first);
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    @GameTest(maxTicks = 1200)
    public void hudWaystoneAndTransientNoticeArbitration(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.players.getFirst();
            ServerPlayer p = j.player;
            BlockPos base = c.absolutePos(new BlockPos(2, 2, 2));
            s.lease(base, 1);
            s.clearAndFloor(base, 4);
            p.setGameMode(GameType.SURVIVAL);
            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);

            s.undo.add(() -> {
                QuickHudPanel.clearRuntimeState(p.getUUID());
                WaystoneCompass.clearRuntimeStateFor(p.getUUID());
                GameModes.state(p).remove(QuickHudPanel.STATE_KEY);
                GameModes.state(p).remove(WaystoneCompass.STATE_KEY);
            });

            c.assertValueEqual(QuickHudPanel.setEnabled(p, true), 1, "HUD enabled");
            c.assertValueEqual(WaystoneCompass.bindCommand(p, "camp"), 1, "Waypoint bound");
            j.drain();

            // Yield QuickHudPanel for 40 ticks, then verify across 26 real server ticks (> 25-tick refresh cadence).
            QuickHudPanel.yieldHud(p);
            List<String> duringYield = new ArrayList<>();
            int[] tickHolder = {0};
            Runnable[] step = new Runnable[1];
            step[0] = () -> {
                duringYield.addAll(drainOverlays(j));
                tickHolder[0]++;
                if (tickHolder[0] < 26) {
                    s.later(1, step[0]);
                    return;
                }
                c.assertTrue(duringYield.isEmpty(),
                    "QuickHudPanel stayed silent across 26 real ticks during 40-tick yield, saw: " + duringYield);

                // Activate Waystone guide — guide send emits immediately and extends QuickHudPanel yield.
                c.assertValueEqual(WaystoneCompass.guideCommand(p, "camp"), 1, "Waystone guide started");
                List<String> guideOverlays = drainOverlays(j);
                c.assertTrue(guideOverlays.stream().anyMatch(msg -> msg.contains("camp")),
                    "Waystone guide emitted overlay containing 'camp', saw: " + guideOverlays);

                // Advance 16 more real server ticks (total t=42, past the initial 40-tick yield).
                List<String> afterOriginalYield = new ArrayList<>();
                int[] follow = {0};
                Runnable[] followStep = new Runnable[1];
                followStep[0] = () -> {
                    afterOriginalYield.addAll(drainOverlays(j));
                    follow[0]++;
                    if (follow[0] < 16) {
                        s.later(1, followStep[0]);
                        return;
                    }
                    c.assertTrue(afterOriginalYield.stream().allMatch(msg -> msg.contains("camp")),
                        "QuickHudPanel yielded cleanly to active Waystone guide past initial yield, saw: " + afterOriginalYield);
                    c.assertValueEqual(QuickHudPanel.setEnabled(p, false), 1, "HUD disabled cleanly");
                    s.succeed();
                };
                s.later(1, followStep[0]);
            };
            s.later(1, step[0]);
        });
    }

    @GameTest(maxTicks = 1200)
    public void intactShrineOffhandTorchWithTorchAssistEnabledStaysIntact(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.players.getFirst();
            ServerPlayer p = j.player;
            BlockPos raw = c.absolutePos(new BlockPos(4, 0, 4));
            BlockPos base = new BlockPos(raw.getX(), Math.max(s.level.getMinY() + 12, raw.getY() + 12), raw.getZ());
            s.lease(base, 2);
            s.clearAndFloor(base, 8);

            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.of(s.level).name());
            TrailShrine.resetRateLimitForTest(p.getUUID());
            p.teleportTo(s.level, base.getX() - 1.5, base.getY(), base.getZ() + 1.5, Set.of(), 0F, 0F, false);
            OperatorGameTests.level(p, LevelBasedPermissionSet.GAMEMASTER);
            s.undo.add(() -> {
                OperatorGameTests.deop(p);
                BuilderTorchAssist.resetCooldown(p.getUUID());
                GameModes.state(p).remove(BuilderTorchAssist.STATE_KEY);
                GameModes.state(p).remove(TrailShrine.STATE_KEY);
            });

            s.await("shrine entity chunks load", 120, () -> s.entitiesLoaded(base), () -> {
                j.drain();
                boolean placed = TrailShrine.place(p.createCommandSourceStack(), p, base, "IntShrine", null);
                List<String> placeMsgs = drainMessages(j, false);
                c.assertTrue(placed, "TrailShrine placed cleanly; msgs=" + placeMsgs);
                c.assertTrue(TrailShrine.isIntact(s.level, base), "Shrine starts intact");
                c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 1, "TorchAssist enabled");
                c.assertValueEqual(BuilderTorchAssist.setAutoPlace(p, true), 1, "TorchAssist auto enabled");

                p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
                p.getInventory().setSelectedSlot(0);
                p.getInventory().setItem(40, new ItemStack(Items.TORCH, 8));
                p.setShiftKeyDown(true);

                // Aim at the solid corner of the shrine (dy = 0, dx = 0, dz = 0) with pickaxe + off-hand torch.
                BlockHitResult hit = new BlockHitResult(
                    new Vec3(base.getX() + 0.0, base.getY() + 0.5, base.getZ() + 0.5),
                    Direction.WEST, base, false
                );
                InteractionResult mainRes = UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, hit);
                InteractionResult offRes = UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.OFF_HAND, hit);

                c.assertValueEqual(mainRes, InteractionResult.SUCCESS, "Main-hand claimed intact shrine");
                c.assertValueEqual(offRes, InteractionResult.FAIL, "Off-hand refused cleanly on intact shrine");
                c.assertTrue(TrailShrine.isIntact(s.level, base), "Shrine remained intact after dual-hand claim");
                c.assertValueEqual(p.getInventory().getItem(40).getCount(), 8, "Zero off-hand torches consumed");
                c.assertTrue(!s.level.getBlockState(base.west()).is(Blocks.WALL_TORCH)
                    && !s.level.getBlockState(base.west()).is(Blocks.TORCH), "No stray torch placed on shrine corner");

                // Confirm repeated refused claim leaves shrine intact too.
                InteractionResult repeatMain = UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, hit);
                c.assertValueEqual(repeatMain, InteractionResult.FAIL, "Already-claimed intact shrine returns FAIL");
                c.assertTrue(TrailShrine.isIntact(s.level, base), "Shrine still intact after repeat click");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void protectedPetAttackNeverTriggersHearthCombatLock(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.players.getFirst();
            ServerPlayer p = j.player;
            BlockPos base = c.absolutePos(new BlockPos(2, 2, 2));
            s.lease(base, 1);
            s.clearAndFloor(base, 4);
            p.setGameMode(GameType.SURVIVAL);
            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);

            s.undo.add(() -> {
                CampfireHearth.clearTransientState(p.getUUID());
                GameModes.state(p).remove(CampfireHearth.STATE_KEY);
                GameModes.state(p).remove(PetRecallWhistle.STATE_KEY);
            });

            c.assertValueEqual(CampfireHearth.setEnabled(p, true), 1, "CampfireHearth enabled");
            c.assertValueEqual(PetRecallWhistle.setProtect(p, true), 1, "Pet protection enabled");
            c.assertTrue(!CampfireHearth.isCombatLocked(p), "Starts unlocked");

            Wolf wolf = EntityTypes.WOLF.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(wolf != null, "Wolf created");
            wolf.setPos(base.getX() + 1.5, base.getY(), base.getZ() + 0.5);
            wolf.tame(p);
            s.level.addFreshEntity(wolf);
            s.spawned.add(wolf);

            float hpBefore = wolf.getHealth();
            AttackEntityCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, wolf, new EntityHitResult(wolf));
            boolean allowed = PetRecallWhistle.allowDamage(wolf, s.level.damageSources().playerAttack(p), 4.0F);
            c.assertTrue(!allowed, "PetRecallWhistle blocked owner melee damage");
            c.assertValueEqual(wolf.getHealth(), hpBefore, "Wolf HP unchanged");
            c.assertTrue(!CampfireHearth.isCombatLocked(p), "Attacking own protected wolf never triggers Hearth combat lock");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void itemMagnetCreativePartialStackAndNegativeBoundaryRay(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.players.getFirst();
            ServerPlayer p = j.player;
            BlockPos base = c.absolutePos(new BlockPos(2, 2, 2));
            s.lease(base, 1);
            s.clearAndFloor(base, 4);

            // Switch to Creative world/mode safely.
            ServerLevel creative = GameModes.world(s.server, GameModes.Mode.CREATIVE);
            c.assertTrue(creative != null, "Creative dimension available");
            s.lease(creative, base, 1);
            s.undo.add(() -> {
                p.getInventory().clearContent();
                GameModes.state(p).remove(ItemMagnet.STATE_KEY);
                GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
                p.setGameMode(GameType.SURVIVAL);
                p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
            });

            // 1. Creative partial-stack overflow guard on ItemMagnet.
            p.setGameMode(GameType.CREATIVE);
            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            p.teleportTo(creative, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
            for (int i = 0; i < 34; i++) {
                p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            p.getInventory().setItem(34, new ItemStack(Items.BAMBOO_PLANKS, 63));
            p.getInventory().setItem(35, new ItemStack(Items.DIAMOND, 1));

            c.assertTrue(ItemMagnet.hasInventoryRoom(p, new ItemStack(Items.BAMBOO_PLANKS, 1)),
                "Creative accepts 1 plank when 1 space fits");
            c.assertTrue(!ItemMagnet.hasInventoryRoom(p, new ItemStack(Items.BAMBOO_PLANKS, 2)),
                "Creative refuses 2 planks when only 1 space fits (prevents partial-stack deletion)");

            c.assertValueEqual(ItemMagnet.setEnabled(p, true), 1, "Magnet enabled");
            c.assertValueEqual(ItemMagnet.setMode(p, ItemMagnet.MODE_ALL), 1, "Magnet set to all");
            ItemEntity drop = new ItemEntity(
                creative, p.getX() + 2.0, p.getY(), p.getZ(), new ItemStack(Items.BAMBOO_PLANKS, 2));
            drop.setDefaultPickUpDelay();
            creative.addFreshEntity(drop);
            s.spawned.add(drop);

            c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Magnet refuses pulling 2 planks with only 1 slot space in Creative");
            c.assertValueEqual(drop.getItem().getCount(), 2, "Dropped plank stack conserved completely");

            // Restore Survival for negative-X exact t=1.0 raycast cold-chunk check.
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.setGameMode(GameType.SURVIVAL);
            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);

            int coldCx = 4000;
            int warmCz = 4000;
            int boundaryX = (coldCx + 1) << 4;
            int z = (warmCz << 4) + 8;
            // Ensure warm start chunk is loaded and cold adjacent chunk is NOT loaded.
            s.level.getChunk(coldCx + 1, warmCz);
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, warmCz) == null, "Cold chunk starts unloaded");

            Vec3 from = new Vec3(boundaryX + 5.0000005, 64.5, z + 0.5);
            Vec3 to = new Vec3(boundaryX + 0.0000005, 64.5, z + 0.5);
            c.assertTrue(!ItemMagnet.allChunksLoaded(s.level, from, to),
                "ItemMagnet.allChunksLoaded catches exact negative t=1.0 boundary");
            c.assertTrue(!WorldInspect.rayChunksLoaded(s.level, from, to),
                "WorldInspect.rayChunksLoaded catches exact negative t=1.0 boundary");
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, warmCz) == null,
                "Cold chunk stayed unloaded after both preflights");

            // Also verify the 7 upstream UseBlockCallback listeners stay cold-chunk safe.
            BlockPos coldPos = new BlockPos((coldCx << 4) + 8, 64, z);
            BlockHitResult coldHit = new BlockHitResult(Vec3.atCenterOf(coldPos), Direction.UP, coldPos, false);
            UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, coldHit);
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, warmCz) == null,
                "Global UseBlockCallback chain leaves cold chunk unloaded");

            s.succeed();
        });
    }
}
