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
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * End-to-end cross-feature integration verification across the 9 combined Vanilla+ PRs
 * plus upstream ItemMagnet, WorldInspect, and UseBlockCallback cold-chunk guards.
 */
public class CrossFeatureIntegrationGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSeq = 9100L;

    private record LeasedChunk(ServerLevel level, ChunkPos pos) {}
    private record BlockKey(ServerLevel level, BlockPos pos) {}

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
        private final Map<BlockKey, BlockState> savedBlocks = new LinkedHashMap<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final Set<String> priorShrines = new HashSet<>();
        private boolean scenarioClosed;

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
            return entitiesLoaded(level, origin);
        }

        boolean entitiesLoaded(ServerLevel target, BlockPos origin) {
            int minCx = SectionPos.posToSectionCoord(origin.getX() - 2.0);
            int maxCx = SectionPos.posToSectionCoord(origin.getX() + TrailShrine.WIDTH + 2.0);
            int minCz = SectionPos.posToSectionCoord(origin.getZ() - 2.0);
            int maxCz = SectionPos.posToSectionCoord(origin.getZ() + TrailShrine.DEPTH + 2.0);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    if (!target.areEntitiesLoaded(ChunkPos.pack(cx, cz))) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** Delays without calling {@code player.drain()}, preserving outbound overlay packets for inspection. */
        void afterRaw(int ticks, Runnable action) {
            c.runAfterDelay(ticks, () -> {
                if (scenarioClosed) return;
                try {
                    action.run();
                } catch (RuntimeException | Error failure) {
                    try { close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
                    throw failure;
                }
            });
        }

        void awaitRaw(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, "Timed out waiting for: " + label);
            afterRaw(1, () -> awaitRaw(label, remaining - 1, ready, next));
        }

        void collectRaw(NativeSessionFixture.Joined j, int ticks, List<String> sink, Runnable next) {
            if (ticks <= 0) {
                next.run();
                return;
            }
            afterRaw(1, () -> {
                sink.addAll(drainOverlays(j));
                collectRaw(j, ticks - 1, sink, next);
            });
        }

        void saveBlock(ServerLevel target, BlockPos pos) {
            BlockPos imm = pos.immutable();
            savedBlocks.putIfAbsent(new BlockKey(target, imm), target.getBlockState(imm));
        }

        void saveArea(ServerLevel target, BlockPos origin, int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int x = minX; x <= maxX; x++) {
                        saveBlock(target, origin.offset(x, y, z));
                    }
                }
            }
        }

        void clearAndFloor(BlockPos origin, int radius) {
            clearAndFloor(level, origin, radius);
        }

        void clearAndFloor(ServerLevel target, BlockPos origin, int radius) {
            saveArea(target, origin, -radius, radius, -2, 6, -radius, radius);
            for (int z = -radius; z <= radius; z++) {
                for (int x = -radius; x <= radius; x++) {
                    target.setBlock(origin.offset(x, -1, z), Blocks.GRASS_BLOCK.defaultBlockState(), QUIET);
                    target.setBlock(origin.offset(x, -2, z), Blocks.DIRT.defaultBlockState(), QUIET);
                    for (int y = 0; y <= 6; y++) {
                        target.setBlock(origin.offset(x, y, z), Blocks.AIR.defaultBlockState(), QUIET);
                    }
                }
            }
        }

        @Override void start() {
            join("CrossInt_" + Math.abs(ticketSeq), 2);
            body.accept(this);
        }

        @Override void cleanup() {
            scenarioClosed = true;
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
            List<Map.Entry<BlockKey, BlockState>> entries = new ArrayList<>(savedBlocks.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                try {
                    BlockKey key = entries.get(i).getKey();
                    key.level().setBlock(key.pos(), entries.get(i).getValue(), QUIET);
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
            GameModes.state(p).putString("active", GameModes.of(s.level).name());
            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 90F, false);

            s.undo.add(() -> {
                QuickHudPanel.clearRuntimeState(p.getUUID());
                WaystoneCompass.clearRuntimeStateFor(p.getUUID());
                ItemMagnet.clearRuntimeStateFor(p.getUUID());
                WorldInspect.setEnabled(p, false);
                GameModes.state(p).remove(QuickHudPanel.STATE_KEY);
                GameModes.state(p).remove(WaystoneCompass.STATE_KEY);
                GameModes.state(p).remove(ItemMagnet.STATE_KEY);
                GameModes.state(p).remove(WorldInspect.STATE_KEY);
            });

            c.assertValueEqual(QuickHudPanel.setEnabled(p, true), 1, "HUD enabled");
            c.assertValueEqual(WorldInspect.setEnabled(p, false), 1, "Live WorldInspect disabled");
            c.assertValueEqual(WaystoneCompass.bindCommand(p, "camp"), 1, "Waypoint bound");
            j.drain();

            // 1. Positive baseline: wait past bindCommand's 40-tick yield and prove raw capture observes Quick HUD specifically.
            List<String> baseline = new ArrayList<>();
            s.collectRaw(j, 50, baseline, () -> {
                c.assertTrue(baseline.stream().anyMatch(m -> m.contains("Armor ") && !m.contains("camp")),
                    "QuickHudPanel baseline emitted real HUD overlay, saw: " + baseline);

                // 2. Real transient producer (ItemMagnet) yields Quick HUD for full 40 ticks with zero manual yieldHud call.
                c.assertValueEqual(ItemMagnet.setEnabled(p, true), 1, "ItemMagnet enabled");
                List<String> magnetImmediate = drainOverlays(j);
                c.assertTrue(magnetImmediate.stream().anyMatch(m -> m.contains("Magnet ON")),
                    "ItemMagnet emitted immediate overlay, saw: " + magnetImmediate);

                List<String> duringMagnetYield = new ArrayList<>();
                s.collectRaw(j, 40, duringMagnetYield, () -> {
                    c.assertTrue(duringMagnetYield.isEmpty(),
                        "QuickHudPanel stayed silent across full 40-tick ItemMagnet yield, saw: " + duringMagnetYield);

                    // 3. Off-phase Waystone guide activation (gameTime % 20 == 11: breaks if isGuideActive guard is removed!).
                    s.awaitRaw("off-phase tick % 20 == 11", 40,
                        () -> (s.server.overworld().getGameTime() % 20L) == 11L,
                        () -> {
                            drainOverlays(j);
                            c.assertValueEqual(WaystoneCompass.guideCommand(p, "camp"), 1, "Waystone guide started");
                            List<String> guideImmediate = drainOverlays(j);
                            c.assertTrue(guideImmediate.stream().anyMatch(m -> m.contains("camp")),
                                "Waystone guide emitted immediate overlay, saw: " + guideImmediate);

                            List<String> duringGuide = new ArrayList<>();
                            s.collectRaw(j, 65, duringGuide, () -> {
                                c.assertTrue(!duringGuide.isEmpty(),
                                    "Waystone guide actually refreshed during 65 ticks");
                                c.assertTrue(duringGuide.stream().allMatch(m -> m.contains("camp")),
                                    "QuickHudPanel never interrupted Waystone guide across phase-11 ticks, saw: " + duringGuide);

                                // 4. One-shot /inspect now while live inspect is OFF yields Waystone guide and Quick HUD for full 40 ticks.
                                p.setXRot(90F);
                                c.assertValueEqual(WorldInspect.inspectNow(p), 1, "/inspect now succeeded on floor block");
                                List<String> inspectImmediate = drainOverlays(j);
                                c.assertTrue(!inspectImmediate.isEmpty(),
                                    "WorldInspect.inspectNow emitted overlay");

                                List<String> duringInspectYield = new ArrayList<>();
                                s.collectRaw(j, 39, duringInspectYield, () -> {
                                    c.assertTrue(duringInspectYield.isEmpty(),
                                        "Waystone guide and QuickHudPanel both yielded through tick +39 of /inspect now window, saw: " + duringInspectYield);
                                    c.assertTrue(WaystoneCompass.isGuideYielding(p),
                                        "Waystone guide backoff remained active at exact offset +39");
                                    s.afterRaw(1, () -> {
                                        duringInspectYield.addAll(drainOverlays(j));
                                        c.assertTrue(duringInspectYield.isEmpty(),
                                            "Waystone guide and QuickHudPanel stayed silent across full 40-tick /inspect now window, saw: " + duringInspectYield);
                                        c.assertTrue(!WaystoneCompass.isGuideYielding(p),
                                            "Waystone guide backoff expired at exact offset +40");

                                        // 5. Disable guide and confirm Quick HUD (not a leaked guide!) genuinely recovers.
                                        c.assertValueEqual(WaystoneCompass.guideOffCommand(p), 1, "Waystone guide disabled");
                                        c.assertTrue(!WaystoneCompass.isGuideActive(p), "Waystone guide reports inactive after guideOff");
                                        List<String> offImmediate = drainOverlays(j);
                                        c.assertTrue(offImmediate.stream().anyMatch(m -> m.contains("Guide OFF")),
                                            "Waystone guide off emitted overlay, saw: " + offImmediate);

                                        List<String> recovery = new ArrayList<>();
                                        s.collectRaw(j, 55, recovery, () -> {
                                            c.assertTrue(recovery.stream().anyMatch(m -> m.contains("Armor ")),
                                                "QuickHudPanel itself recovered after guide OFF, saw: " + recovery);
                                            c.assertTrue(recovery.stream().noneMatch(m -> m.contains("camp")),
                                                "Disabled Waystone guide did not leak into recovery window, saw: " + recovery);
                                            // Verify P2-03 Convergence.say yields HUD/Waystone.
                                            Convergence.say(p, "arb-check");
                                            c.assertTrue(WaystoneCompass.isGuideYielding(p),
                                                "Convergence.say routed through shared QuickHudPanel.yieldHud arbitration");
                                            c.assertValueEqual(QuickHudPanel.setEnabled(p, false), 1, "HUD disabled cleanly");
                                            s.succeed();
                                        });
                                    });
                                });
                            });
                        });
                });
            });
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

            s.awaitRaw("shrine entity chunks load", 120, () -> s.entitiesLoaded(base), () -> {
                j.drain();
                boolean placed = TrailShrine.place(p.createCommandSourceStack(), p, base, "IntShrine", null);
                List<String> placeMsgs = drainMessages(j, false);
                c.assertTrue(placed, "TrailShrine placed cleanly; msgs=" + placeMsgs);
                c.assertTrue(TrailShrine.isIntact(s.level, base), "Shrine starts intact");
                c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 1, "TorchAssist enabled");
                c.assertValueEqual(BuilderTorchAssist.setAutoPlace(p, true), 1, "TorchAssist auto enabled");
                c.assertValueEqual(BuilderTorchAssist.setThreshold(p, 13), 1, "TorchAssist threshold set to max 13");
                c.assertValueEqual(BuilderTorchAssist.setSkipOpenSky(p, false), 1, "TorchAssist open-sky skip disabled");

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

                // P2-07: Standing directly on the solid shrine corner with auto-place ON & threshold 13 must NEVER place a torch.
                p.setShiftKeyDown(false);
                p.teleportTo(s.level, base.getX() + 0.5, base.getY() + 1.0, base.getZ() + 0.5, Set.of(), 0F, 0F, false);
                BuilderTorchAssist.resetCooldown(p.getUUID());
                c.assertValueEqual(BuilderTorchAssist.tickPlayer(p), BuilderTorchAssist.PlaceResult.INVALID_TARGET,
                    "Auto-place refuses shrine corner interior");
                s.afterRaw(8, () -> {
                    c.assertTrue(s.level.getBlockState(base.above()).isAir(), "No auto-placed torch above shrine corner");
                    c.assertValueEqual(p.getInventory().getItem(40).getCount(), 8, "Zero off-hand torches consumed by auto-place tick");
                    c.assertTrue(TrailShrine.isIntact(s.level, base), "Shrine remains intact after auto-place ticks");
                    s.succeed();
                });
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
            GameModes.state(p).putString("active", GameModes.of(s.level).name());
            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);

            s.undo.add(() -> {
                CampfireHearth.clearTransientState(p.getUUID());
                GameModes.state(p).remove(CampfireHearth.STATE_KEY);
                GameModes.state(p).remove(PetRecallWhistle.STATE_KEY);
            });

            c.assertValueEqual(CampfireHearth.setEnabled(p, true), 1, "CampfireHearth enabled");
            Wolf wolf = EntityTypes.WOLF.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(wolf != null, "Wolf created");
            wolf.setPos(base.getX() + 1.5, base.getY(), base.getZ() + 0.5);
            wolf.tame(p);
            c.assertTrue(s.level.addFreshEntity(wolf), "Wolf inserted into level");
            s.spawned.add(wolf);

            DamageSource ownerMelee = s.level.damageSources().playerAttack(p);
            float hpBefore = wolf.getHealth();

            // Control 1 (protection OFF): real hurtServer actually damages the wolf.
            c.assertValueEqual(PetRecallWhistle.setProtect(p, false), 1, "Pet protection OFF");
            wolf.hurtServer(s.level, ownerMelee, 2.0F);
            c.assertTrue(wolf.getHealth() < hpBefore, "Unprotected owner melee actually damaged wolf");

            // Control 2 (protection ON): fresh wolf — AttackEntityCallback + real hurtServer block damage and never lock Hearth.
            Wolf wolf2 = EntityTypes.WOLF.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(wolf2 != null, "Second wolf created");
            wolf2.setPos(base.getX() + 1.5, base.getY(), base.getZ() + 1.5);
            wolf2.tame(p);
            c.assertTrue(s.level.addFreshEntity(wolf2), "Second wolf inserted into level");
            s.spawned.add(wolf2);
            float wolf2HpBefore = wolf2.getHealth();
            CampfireHearth.clearTransientState(p.getUUID());
            c.assertValueEqual(PetRecallWhistle.setProtect(p, true), 1, "Pet protection ON");
            c.assertTrue(!CampfireHearth.isCombatLocked(p), "Starts unlocked before protected hit");
            AttackEntityCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, wolf2, new EntityHitResult(wolf2));
            wolf2.hurtServer(s.level, ownerMelee, 4.0F);
            c.assertValueEqual(wolf2.getHealth(), wolf2HpBefore, "Protected wolf HP unchanged after real hurtServer");
            c.assertTrue(!wolf2.isInvulnerable(), "Protected wolf remains non-invulnerable");
            c.assertTrue(!CampfireHearth.isCombatLocked(p), "Attacking own protected wolf never triggers Hearth combat lock");

            // Control 3 (positive combat-lock control): attacking a hostile zombie DOES trigger Hearth combat lock.
            Zombie zombie = EntityTypes.ZOMBIE.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(zombie != null, "Zombie created");
            zombie.setPos(base.getX() - 1.5, base.getY(), base.getZ() + 0.5);
            c.assertTrue(s.level.addFreshEntity(zombie), "Zombie inserted into level");
            s.spawned.add(zombie);
            AttackEntityCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, zombie, new EntityHitResult(zombie));
            zombie.hurtServer(s.level, ownerMelee, 2.0F);
            c.assertTrue(CampfireHearth.isCombatLocked(p), "Hostile zombie attack triggers Hearth combat lock");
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
            s.clearAndFloor(creative, base, 6);
            s.undo.add(() -> {
                p.stopRiding();
                p.getInventory().clearContent();
                ItemMagnet.clearRuntimeStateFor(p.getUUID());
                GameModes.state(p).remove(ItemMagnet.STATE_KEY);
                GameModes.state(p).remove("direct_gear27_creative");
                GameModes.state(p).remove("gear_crates27_creative");
                GameModes.state(p).remove("admin_blocks_CREATIVE");
                GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
                p.setGameMode(GameType.SURVIVAL);
                p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
            });

            // Wait for Creative chunk entities to finish loading before spawning drops.
            s.awaitRaw("creative entity chunks load", 120, () -> s.entitiesLoaded(creative, base), () -> {
                // 1. Creative single-stack capacity, competing multi-stack conservation, and mid-flight halt.
                // Mark GearCrates starter delivery done so its 20-tick sweep does not fill slot 35 mid-test.
                GameModes.state(p).putBoolean("direct_gear27_creative", true);
                GameModes.state(p).putBoolean("gear_crates27_creative", true);
                GameModes.state(p).putBoolean("admin_blocks_CREATIVE", true);
                p.setGameMode(GameType.CREATIVE);
                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                p.teleportTo(creative, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
                for (int i = 0; i < 34; i++) {
                    p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                }
                p.getInventory().setItem(34, new ItemStack(Items.BAMBOO_PLANKS, 63));
                p.getInventory().setItem(35, new ItemStack(Items.DIAMOND, 1));

                c.assertValueEqual(ItemMagnet.setEnabled(p, true), 1, "Magnet enabled");
                c.assertValueEqual(ItemMagnet.setMode(p, ItemMagnet.MODE_ALL), 1, "Magnet set to all");

                // 1a. Positive control: 1 plank fits and IS pulled (no pickup delay!).
                ItemEntity fitsOne = new ItemEntity(
                    creative, p.getX() + 2.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.BAMBOO_PLANKS, 1));
                fitsOne.setNoPickUpDelay();
                fitsOne.setDeltaMovement(Vec3.ZERO);
                c.assertTrue(creative.addFreshEntity(fitsOne), "Positive control drop inserted");
                s.spawned.add(fitsOne);
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 1,
                    "Creative magnet pulls 1 plank when 1 space fits (canPull=" + ItemMagnet.canPull(p)
                        + ", eligible=" + ItemMagnet.eligibleItem(p, fitsOne)
                        + ", los=" + ItemMagnet.hasClearLineOfSight(p, creative, p.getEyePosition(), fitsOne.getBoundingBox().getCenter()) + ")");
                c.assertTrue(fitsOne.getDeltaMovement().lengthSqr() > 1e-4, "Pulled 1 plank gained velocity");
                fitsOne.discard();

                // 1b. Overflow guard: 2 planks when only 1 space fits remain completely stationary & alive.
                ItemEntity overflowTwo = new ItemEntity(
                    creative, p.getX() + 2.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.BAMBOO_PLANKS, 2));
                overflowTwo.setNoPickUpDelay();
                overflowTwo.setDeltaMovement(Vec3.ZERO);
                c.assertTrue(creative.addFreshEntity(overflowTwo), "Overflow drop inserted");
                s.spawned.add(overflowTwo);
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Creative magnet refuses pulling 2 planks with 1 space");
                c.assertTrue(overflowTwo.getDeltaMovement().lengthSqr() < 1e-6, "Overflow drop stayed stationary");
                c.assertTrue(!overflowTwo.isRemoved() && overflowTwo.getItem().getCount() == 2,
                    "Overflow drop remained alive with count 2");
                overflowTwo.discard();

                // 1c. Competing multi-stack conservation: 1 empty slot, diamond + emerald both eligible.
                p.getInventory().setItem(34, new ItemStack(Items.COBBLESTONE, 64));
                p.getInventory().setItem(35, ItemStack.EMPTY);
                ItemEntity diamond = new ItemEntity(
                    creative, p.getX() + 2.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                ItemEntity emerald = new ItemEntity(
                    creative, p.getX() + 3.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.EMERALD, 1));
                diamond.setNoPickUpDelay();
                emerald.setNoPickUpDelay();
                diamond.setDeltaMovement(Vec3.ZERO);
                emerald.setDeltaMovement(Vec3.ZERO);
                c.assertTrue(creative.addFreshEntity(diamond), "Diamond drop inserted");
                c.assertTrue(creative.addFreshEntity(emerald), "Emerald drop inserted");
                s.spawned.add(diamond);
                s.spawned.add(emerald);

                c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "Only 1 of 2 competing drops reserved the single empty slot");
                c.assertTrue(diamond.getDeltaMovement().lengthSqr() > 1e-4, "Closer diamond was pulled");
                c.assertTrue(emerald.getDeltaMovement().lengthSqr() < 1e-6, "Competing emerald stayed stationary");
                diamond.playerTouch(p);
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "No further Creative pull after slot filled");
                c.assertTrue(diamond.isRemoved(), "Diamond was picked up cleanly");
                c.assertTrue(p.getInventory().getItem(35).is(Items.DIAMOND) && p.getInventory().getItem(35).getCount() == 1,
                    "Inventory holds picked-up diamond");
                c.assertTrue(!emerald.isRemoved() && emerald.getItem().getCount() == 1,
                    "Emerald conserved alive outside inventory");
                emerald.discard();

                // 1d. Mid-flight halt: fill the reserved slot on the next tick and verify ItemMagnet.tick stops velocity.
                p.getInventory().setItem(35, ItemStack.EMPTY);
                ItemEntity gold = new ItemEntity(
                    creative, p.getX() + 2.5, p.getY() + 0.2, p.getZ(), new ItemStack(Items.GOLD_INGOT, 1));
                gold.setNoPickUpDelay();
                gold.setDeltaMovement(Vec3.ZERO);
                c.assertTrue(creative.addFreshEntity(gold), "Gold drop inserted");
                s.spawned.add(gold);
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "Gold initially pulled into empty slot");
                c.assertTrue(gold.getDeltaMovement().lengthSqr() > 1e-4, "Gold gained velocity");
                p.getInventory().setItem(35, new ItemStack(Items.COBBLESTONE, 64));
                ItemMagnet.tick(s.server);
                c.assertTrue(gold.getDeltaMovement().lengthSqr() < 1e-6, "In-flight gold halted once slot filled");
                c.assertTrue(!gold.isRemoved() && gold.getItem().getCount() == 1, "Gold conserved alive");
                gold.discard();

                // 1e. R2-P1-01 / P2-01 aligned-tick expiring pickup-delay competitor race with positive pull control.
                p.getInventory().setSelectedSlot(1);
                p.getInventory().setItem(0, ItemStack.EMPTY);
                p.getInventory().setItem(8, CreativeGearPicker.picker());
                ServerMenu.ensureNavigator(p);
                for (int i = 0; i < 35; i++) {
                    ItemStack cur = p.getInventory().getItem(i);
                    if (!ServerMenu.isNavigator(cur) && !CreativeGearPicker.isPicker(cur)) {
                        p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                    }
                }
                p.getInventory().setItem(35, ItemStack.EMPTY);
                c.assertTrue(p.getInventory().getItem(35).isEmpty(), "Sole empty slot 35 ready with control items intact");

                s.awaitRaw("aligned ItemMagnet pull tick", 8,
                    () -> (s.server.getTickCount() % ItemMagnet.TICK_INTERVAL) == 0,
                    () -> {
                        // Positive pull control on aligned tick: without competitor, diamond IS pulled.
                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                        ItemEntity controlDiamond = new ItemEntity(
                            creative, p.getX() + 2.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                        controlDiamond.setNoPickUpDelay();
                        controlDiamond.setDeltaMovement(Vec3.ZERO);
                        c.assertTrue(creative.addFreshEntity(controlDiamond), "Positive control diamond inserted");
                        s.spawned.add(controlDiamond);
                        ItemMagnet.tick(s.server);
                        c.assertTrue(controlDiamond.getDeltaMovement().lengthSqr() > 1e-4,
                            "Positive control: diamond pulled on aligned tick when no competitor is present");
                        controlDiamond.discard();
                        ItemMagnet.clearRuntimeStateFor(p.getUUID());

                        ItemEntity delayedEmerald = new ItemEntity(
                            creative, p.getX() + 0.70, p.getY() + 0.2, p.getZ(), new ItemStack(Items.EMERALD, 1));
                        ItemEntity raceDiamond = new ItemEntity(
                            creative, p.getX() + 2.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                        delayedEmerald.setPickUpDelay(1);
                        raceDiamond.setNoPickUpDelay();
                        delayedEmerald.setDeltaMovement(Vec3.ZERO);
                        raceDiamond.setDeltaMovement(Vec3.ZERO);
                        c.assertTrue(creative.addFreshEntity(delayedEmerald), "Delayed emerald inserted");
                        c.assertTrue(creative.addFreshEntity(raceDiamond), "Race diamond inserted");
                        s.spawned.add(delayedEmerald);
                        s.spawned.add(raceDiamond);

                        ItemMagnet.tick(s.server);
                        c.assertTrue(raceDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                            "Race diamond stayed stationary while delay=1 emerald reserved the sole empty slot");

                        s.afterRaw(3, () -> {
                            int invDiamonds = p.getInventory().countItem(Items.DIAMOND);
                            int invEmeralds = p.getInventory().countItem(Items.EMERALD);
                            int groundDiamonds = raceDiamond.isRemoved() ? 0 : raceDiamond.getItem().getCount();
                            int groundEmeralds = delayedEmerald.isRemoved() ? 0 : delayedEmerald.getItem().getCount();
                            c.assertValueEqual(invEmeralds, 1,
                                "Delayed emerald actually entered Creative inventory (slot35=" + p.getInventory().getItem(35).getItem() + ")");
                            c.assertValueEqual(invDiamonds + groundDiamonds, 1,
                                "Exact 1 diamond conserved after natural ticks (inv=" + invDiamonds + ", ground=" + groundDiamonds + ")");
                            c.assertValueEqual(invEmeralds + groundEmeralds, 1,
                                "Exact 1 emerald conserved after natural ticks (inv=" + invEmeralds + ", ground=" + groundEmeralds + ")");
                            delayedEmerald.discard();
                            raceDiamond.discard();

                            // 1f. P1-01 moving-competitor counterexample & late-arriving competitor halt.
                            p.getInventory().setItem(35, ItemStack.EMPTY);
                            ItemMagnet.clearRuntimeStateFor(p.getUUID());
                            s.awaitRaw("aligned ItemMagnet pull tick for P1-01", 8,
                                () -> (s.server.getTickCount() % ItemMagnet.TICK_INTERVAL) == 0,
                                () -> {
                                    // 1f-a: diamond at +1.95 (delay=0, vel=0), emerald at +2.05 (delay=2, inward vel=0.34/tick).
                                    ItemEntity mvDiamond = new ItemEntity(
                                        creative, p.getX() + 1.95, p.getY() + 0.5, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                    ItemEntity mvEmerald = new ItemEntity(
                                        creative, p.getX() + 2.05, p.getY() + 0.5, p.getZ(), new ItemStack(Items.EMERALD, 1));
                                    mvDiamond.setNoPickUpDelay();
                                    mvEmerald.setPickUpDelay(2);
                                    mvDiamond.setDeltaMovement(Vec3.ZERO);
                                    mvEmerald.setDeltaMovement(new Vec3(-0.34, 0.0, 0.0));
                                    c.assertTrue(creative.addFreshEntity(mvDiamond), "P1-01 diamond inserted");
                                    c.assertTrue(creative.addFreshEntity(mvEmerald), "P1-01 moving emerald inserted");
                                    s.spawned.add(mvDiamond);
                                    s.spawned.add(mvEmerald);

                                    ItemMagnet.tick(s.server);
                                    c.assertTrue(mvDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                        "P1-01: diamond stayed stationary while moving delay=2 emerald reserved sole empty slot");

                                    s.afterRaw(6, () -> {
                                        int mInvD = p.getInventory().countItem(Items.DIAMOND);
                                        int mInvE = p.getInventory().countItem(Items.EMERALD);
                                        int mGroundD = mvDiamond.isRemoved() ? 0 : mvDiamond.getItem().getCount();
                                        c.assertValueEqual(mInvE, 1, "P1-01: moving emerald occupied the sole empty slot (dx="
                                            + (mvEmerald.getX() - p.getX()) + ", dy=" + (mvEmerald.getY() - p.getY())
                                            + ", vel=" + mvEmerald.getDeltaMovement()
                                            + ", removed=" + mvEmerald.isRemoved()
                                            + ", slot35=" + p.getInventory().getItem(35).getItem()
                                            + ", mInvD=" + mInvD + ")");
                                        c.assertValueEqual(mGroundD, 1, "P1-01: diamond stayed alive on the ground");
                                        c.assertTrue(!mvDiamond.isRemoved(), "P1-01: diamond was never lost");
                                        c.assertValueEqual(mInvD + mGroundD, 1, "P1-01: exact 1 diamond conserved");
                                        mvEmerald.discard();
                                        mvDiamond.discard();

                                        // 1f-b: late-arriving moving competitor halts an already-tracked diamond.
                                        p.getInventory().setItem(35, ItemStack.EMPTY);
                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        ItemEntity trackedDiamond = new ItemEntity(
                                            creative, p.getX() + 1.85, p.getY() + 0.5, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                        trackedDiamond.setNoPickUpDelay();
                                        trackedDiamond.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(trackedDiamond), "Late-competitor diamond inserted");
                                        s.spawned.add(trackedDiamond);
                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "Diamond initially tracked and pulled");
                                        c.assertTrue(trackedDiamond.getDeltaMovement().lengthSqr() > 1e-4, "Tracked diamond gained velocity");

                                        ItemEntity lateEmerald = new ItemEntity(
                                            creative, p.getX() + 2.30, p.getY() + 0.5, p.getZ(), new ItemStack(Items.EMERALD, 1));
                                        lateEmerald.setPickUpDelay(1);
                                        lateEmerald.setDeltaMovement(new Vec3(-0.34, 0.0, 0.0));
                                        c.assertTrue(creative.addFreshEntity(lateEmerald), "Late moving emerald inserted");
                                        s.spawned.add(lateEmerald);
                                        ItemMagnet.enforceCreativeInFlight(s.server);
                                        c.assertTrue(trackedDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                            "P1-01: late-arriving moving competitor halted tracked diamond immediately");

                                        s.afterRaw(6, () -> {
                                            int lateInvE = p.getInventory().countItem(Items.EMERALD);
                                            int lateInvD = p.getInventory().countItem(Items.DIAMOND);
                                            int lateGroundD = trackedDiamond.isRemoved() ? 0 : trackedDiamond.getItem().getCount();
                                            c.assertValueEqual(lateInvE, 1,
                                                "R4-P2: late-arriving emerald actually entered Creative inventory (slot35="
                                                    + p.getInventory().getItem(35).getItem() + ")");
                                            c.assertTrue(!trackedDiamond.isRemoved() && lateGroundD == 1,
                                                "R4-P2: halted tracked diamond survived natural collection ticks");
                                            c.assertValueEqual(lateInvD + lateGroundD, 1, "R4-P2: exact 1 diamond conserved");
                                            trackedDiamond.discard();
                                            lateEmerald.discard();

                                            // 1f-c (R4-P1 Gap A): protected/custom drop inside vanilla pickup box reserves the sole slot.
                                            p.getInventory().setItem(35, ItemStack.EMPTY);
                                            ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                            ItemStack customStack = new ItemStack(Convergence.ITEMS.values().iterator().next(), 1);
                                            c.assertTrue(ItemMagnet.isProtectedItem(customStack), "Test item is a protected custom item");
                                            ItemEntity protectedDrop = new ItemEntity(
                                                creative, p.getX() + 0.70, p.getY() + 0.2, p.getZ(), customStack.copy());
                                            ItemEntity guardedDiamond = new ItemEntity(
                                                creative, p.getX() + 2.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                            protectedDrop.setPickUpDelay(1);
                                            guardedDiamond.setNoPickUpDelay();
                                            protectedDrop.setDeltaMovement(Vec3.ZERO);
                                            guardedDiamond.setDeltaMovement(Vec3.ZERO);
                                            c.assertTrue(creative.addFreshEntity(protectedDrop), "Protected custom competitor inserted");
                                            c.assertTrue(creative.addFreshEntity(guardedDiamond), "Diamond next to protected drop inserted");
                                            s.spawned.add(protectedDrop);
                                            s.spawned.add(guardedDiamond);
                                            c.assertValueEqual(ItemMagnet.tickPlayer(p), 0,
                                                "R4-P1: protected/custom competitor reserved the sole empty slot");
                                            c.assertTrue(guardedDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                                "R4-P1: diamond stayed stationary while protected custom drop occupied pickup box");

                                            s.afterRaw(3, () -> {
                                                c.assertTrue(protectedDrop.isRemoved()
                                                    && p.getInventory().getItem(35).is(customStack.getItem()),
                                                    "R4-P1: protected custom competitor actually entered Creative inventory slot 35 (slot35="
                                                        + p.getInventory().getItem(35).getItem() + ")");
                                                c.assertTrue(!guardedDiamond.isRemoved() && guardedDiamond.getItem().getCount() == 1,
                                                    "R4-P1: diamond stayed conserved on ground after protected drop took last slot");
                                                protectedDrop.discard();
                                                guardedDiamond.discard();

                                                // 1f-d (R4-P1 Gap B): tracked diamond already overlapping vanillaPickupBox when capacity
                                                // disappears is braked across natural ticks without loss, and collects cleanly once a slot frees.
                                                p.getInventory().setItem(35, ItemStack.EMPTY);
                                                ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                                ItemEntity overlapDiamond = new ItemEntity(
                                                    creative, p.getX() + 1.55, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                                overlapDiamond.setNoPickUpDelay();
                                                overlapDiamond.setDeltaMovement(Vec3.ZERO);
                                                c.assertTrue(creative.addFreshEntity(overlapDiamond), "Overlap diamond inserted");
                                                s.spawned.add(overlapDiamond);
                                                c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "Overlap diamond tracked by magnet");
                                                overlapDiamond.setPos(p.getX() + 0.60, p.getY() + 0.2, p.getZ());
                                                overlapDiamond.setDeltaMovement(Vec3.ZERO);
                                                p.getInventory().setItem(35, new ItemStack(Items.COBBLESTONE, 64));

                                                s.afterRaw(4, () -> {
                                                    c.assertTrue(!overlapDiamond.isRemoved() && overlapDiamond.getItem().getCount() == 1,
                                                        "R4-P1: pickup brake conserved overlapping tracked diamond across 4 full-inventory ticks");
                                                    p.getInventory().setItem(35, ItemStack.EMPTY);
                                                    s.afterRaw(4, () -> {
                                                        c.assertTrue(overlapDiamond.isRemoved()
                                                            && p.getInventory().countItem(Items.DIAMOND) == 1,
                                                            "R4-P1: braked overlapping diamond collected cleanly once capacity returned");
                                                        overlapDiamond.discard();

                                                        // 1f-e (R5-P1 Gap A): mounted stationary competitor in vehicle-only pickup region reserves sole slot.
                                                        Boat boat = EntityTypes.OAK_BOAT.create(creative, EntitySpawnReason.COMMAND);
                                                        c.assertTrue(boat != null, "Boat created for mounted pickup test");
                                                        boat.setPos(p.getX(), p.getY(), p.getZ());
                                                        boat.setDeltaMovement(Vec3.ZERO);
                                                        c.assertTrue(creative.addFreshEntity(boat), "Boat inserted into Creative level");
                                                        s.spawned.add(boat);
                                                        c.assertTrue(p.startRiding(boat, true, false), "Player mounted boat");

                                                        p.getInventory().setItem(35, ItemStack.EMPTY);
                                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                                        AABB onFootBox = p.getBoundingBox().inflate(1.0, 0.5, 1.0);
                                                        AABB mountedBox = ItemMagnet.vanillaPickupBox(p);
                                                        ItemEntity mountedEmerald = new ItemEntity(
                                                            creative, boat.getX() + 1.55, boat.getY() + 0.2, boat.getZ(), new ItemStack(Items.EMERALD, 1));
                                                        mountedEmerald.setPickUpDelay(1);
                                                        mountedEmerald.setDeltaMovement(Vec3.ZERO);
                                                        c.assertTrue(!onFootBox.intersects(mountedEmerald.getBoundingBox())
                                                            && mountedBox.intersects(mountedEmerald.getBoundingBox()),
                                                            "R5-P1: mounted competitor is strictly in vehicle-only pickup region");
                                                        ItemEntity mountedDiamond = new ItemEntity(
                                                            creative, boat.getX() + 2.50, boat.getY() + 0.2, boat.getZ(), new ItemStack(Items.DIAMOND, 1));
                                                        mountedDiamond.setNoPickUpDelay();
                                                        mountedDiamond.setDeltaMovement(Vec3.ZERO);
                                                        c.assertTrue(creative.addFreshEntity(mountedEmerald), "Mounted emerald competitor inserted");
                                                        c.assertTrue(creative.addFreshEntity(mountedDiamond), "Mounted diamond candidate inserted");
                                                        s.spawned.add(mountedEmerald);
                                                        s.spawned.add(mountedDiamond);
                                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 0,
                                                            "R5-P1: mounted vehicle-only competitor reserved sole empty slot");
                                                        c.assertTrue(mountedDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                                            "R5-P1: diamond stayed stationary while mounted competitor occupied vehicle-only pickup box");

                                                        s.afterRaw(3, () -> {
                                                            c.assertValueEqual(p.getInventory().countItem(Items.EMERALD), 1,
                                                                "R5-P1: mounted competitor emerald actually entered Creative inventory");
                                                            c.assertTrue(mountedEmerald.isRemoved(),
                                                                "R5-P1: mounted competitor emerald entity was picked up");
                                                            c.assertTrue(!mountedDiamond.isRemoved() && mountedDiamond.getItem().getCount() == 1,
                                                                "R5-P1: diamond survived on ground after mounted competitor took sole slot");
                                                            mountedEmerald.discard();
                                                            mountedDiamond.discard();

                                                            // 1f-f (R5-P1 Gap B): tracked diamond moved into vehicle-only pickup region when capacity vanishes.
                                                            p.getInventory().setItem(35, ItemStack.EMPTY);
                                                            ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                                            ItemEntity mountedOverlapDiamond = new ItemEntity(
                                                                creative, boat.getX() + 2.20, boat.getY() + 0.2, boat.getZ(), new ItemStack(Items.DIAMOND, 1));
                                                            mountedOverlapDiamond.setNoPickUpDelay();
                                                            mountedOverlapDiamond.setDeltaMovement(Vec3.ZERO);
                                                            c.assertTrue(creative.addFreshEntity(mountedOverlapDiamond), "Mounted overlap diamond inserted");
                                                            s.spawned.add(mountedOverlapDiamond);
                                                            c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "Mounted overlap diamond tracked by magnet");
                                                            mountedOverlapDiamond.setPos(boat.getX() + 1.55, boat.getY() + 0.2, boat.getZ());
                                                            mountedOverlapDiamond.setDeltaMovement(Vec3.ZERO);
                                                            c.assertTrue(!p.getBoundingBox().inflate(1.0, 0.5, 1.0).intersects(mountedOverlapDiamond.getBoundingBox())
                                                                && ItemMagnet.vanillaPickupBox(p).intersects(mountedOverlapDiamond.getBoundingBox()),
                                                                "R5-P1: tracked diamond is strictly in vehicle-only pickup region");
                                                            p.getInventory().setItem(35, new ItemStack(Items.COBBLESTONE, 64));

                                                            s.afterRaw(4, () -> {
                                                                c.assertTrue(!mountedOverlapDiamond.isRemoved() && mountedOverlapDiamond.getItem().getCount() == 1,
                                                                    "R5-P1: pickup brake conserved mounted overlapping diamond across 4 full-inventory ticks");
                                                                p.getInventory().setItem(35, ItemStack.EMPTY);
                                                                s.afterRaw(4, () -> {
                                                                    c.assertTrue(mountedOverlapDiamond.isRemoved()
                                                                        && p.getInventory().countItem(Items.DIAMOND) == 1,
                                                                        "R5-P1: braked mounted diamond collected cleanly once capacity returned");
                                                                    mountedOverlapDiamond.discard();
                                                                    p.stopRiding();
                                                                    boat.discard();

                                        // 1f-g: strict segment clipping outside brakeBox, non-starvation of clear drops,
                                        // competing drops against 1-slot bystander, and in-flight tracked drop braking.
                                        NativeSessionFixture.Joined bj = s.join("Bystander_" + Math.abs(ticketSeq), 4);
                                        ServerPlayer bystander = bj.player;
                                        GameModes.state(bystander).putBoolean("direct_gear27_creative", true);
                                        GameModes.state(bystander).putBoolean("gear_crates27_creative", true);
                                        GameModes.state(bystander).putBoolean("admin_blocks_CREATIVE", true);
                                        bystander.setGameMode(GameType.CREATIVE);
                                        GameModes.state(bystander).putString("active", GameModes.Mode.CREATIVE.name());
                                        for (int bi = 0; bi < 36; bi++) {
                                            bystander.getInventory().setItem(bi, new ItemStack(Items.COBBLESTONE, 64));
                                        }
                                        bystander.teleportTo(creative, p.getX() + 2.5, p.getY(), p.getZ(), Set.of(), 0F, 0F, false);
                                        s.undo.add(() -> {
                                            bystander.getInventory().clearContent();
                                            GameModes.state(bystander).remove("direct_gear27_creative");
                                            GameModes.state(bystander).remove("gear_crates27_creative");
                                            GameModes.state(bystander).remove("admin_blocks_CREATIVE");
                                            GameModes.state(bystander).putString("active", GameModes.Mode.SURVIVAL.name());
                                            bystander.setGameMode(GameType.SURVIVAL);
                                            bystander.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
                                        });
                                        p.getInventory().setItem(35, ItemStack.EMPTY);
                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        ItemEntity bystanderDiamond = new ItemEntity(
                                            creative, p.getX() + 5.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                        bystanderDiamond.setNoPickUpDelay();
                                        bystanderDiamond.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(bystanderDiamond), "Bystander test diamond inserted");
                                        s.spawned.add(bystanderDiamond);
                                        c.assertFalse(ItemMagnet.brakeBox(ItemMagnet.vanillaPickupBox(bystander))
                                            .intersects(bystanderDiamond.getBoundingBox()),
                                            "R8: bystander test diamond starts strictly outside brakeBox");
                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 0,
                                            "Creative magnet refuses pulling drop through full-inventory Creative bystander");
                                        c.assertTrue(bystanderDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                            "Drop behind Creative bystander stayed stationary");
                                        c.assertTrue(!bystanderDiamond.isRemoved() && bystanderDiamond.getItem().getCount() == 1,
                                            "Drop behind Creative bystander remained conserved alive");

                                        // Clear-path drop strictly farther than MAX_LOS_CHECKS_PER_TICK (48) nearer blocked drops
                                        // is not starved by blocked candidates filling the bounded nearest-candidate heap.
                                        List<ItemEntity> extraBlocked = new ArrayList<>(ItemMagnet.MAX_LOS_CHECKS_PER_TICK);
                                        for (int bi = 0; bi < ItemMagnet.MAX_LOS_CHECKS_PER_TICK; bi++) {
                                            double bz = p.getZ() + ((bi % 5) - 2) * 0.12;
                                            ItemEntity blockedDrop = new ItemEntity(
                                                creative, p.getX() + 4.6, p.getY() + 0.2, bz, new ItemStack(Items.DIAMOND, 1));
                                            blockedDrop.setNoPickUpDelay();
                                            blockedDrop.setDeltaMovement(Vec3.ZERO);
                                            c.assertTrue(creative.addFreshEntity(blockedDrop), "Heap-fill blocked diamond inserted");
                                            s.spawned.add(blockedDrop);
                                            extraBlocked.add(blockedDrop);
                                        }
                                        ItemEntity sideEmerald = new ItemEntity(
                                            creative, p.getX() - 5.5, p.getY() + 0.2, p.getZ(), new ItemStack(Items.EMERALD, 1));
                                        sideEmerald.setNoPickUpDelay();
                                        sideEmerald.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(sideEmerald), "Clear-path emerald inserted");
                                        s.spawned.add(sideEmerald);
                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 1,
                                            "R9: 48 nearer blocked drops behind bystander do not starve farther clear-path drop");
                                        c.assertTrue(bystanderDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                            "R9: blocked diamond remained stationary while clear emerald pulled");
                                        for (ItemEntity blockedDrop : extraBlocked) {
                                            c.assertTrue(blockedDrop.getDeltaMovement().lengthSqr() < 1e-6,
                                                "R9: heap-fill blocked diamond stayed stationary");
                                            blockedDrop.discard();
                                        }
                                        c.assertTrue(sideEmerald.getDeltaMovement().lengthSqr() > 1e-4,
                                            "R9: farther clear-path emerald gained velocity");
                                        sideEmerald.discard();

                                        // Multi-owner simultaneous tickPlayers 1-slot invariant in BOTH owner iteration orders.
                                        p.getInventory().setItem(35, new ItemStack(Items.DIAMOND, 63));
                                        ItemMagnet.setRange(p, 8);
                                        bystander.getInventory().setItem(35, ItemStack.EMPTY);
                                        bystander.setShiftKeyDown(false);
                                        ItemMagnet.setEnabled(bystander, true);
                                        ItemMagnet.setMode(bystander, ItemMagnet.MODE_ALL);
                                        ItemMagnet.setRange(bystander, 3);
                                        bystander.teleportTo(creative, p.getX() + 4.5, p.getY(), p.getZ(), Set.of(), 0F, 0F, false);
                                        bystanderDiamond.discard();
                                        ItemEntity ownerDiamond = new ItemEntity(
                                            creative, p.getX() + 7.8, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                        ownerDiamond.setNoPickUpDelay();
                                        ownerDiamond.setDeltaMovement(Vec3.ZERO);
                                        ItemEntity bystanderEmerald = new ItemEntity(
                                            creative, p.getX() + 4.5, p.getY() + 0.2, p.getZ() + 2.2, new ItemStack(Items.EMERALD, 1));
                                        bystanderEmerald.setNoPickUpDelay();
                                        bystanderEmerald.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(ownerDiamond), "Multi-owner diamond inserted");
                                        c.assertTrue(creative.addFreshEntity(bystanderEmerald), "Multi-owner emerald inserted");
                                        s.spawned.add(ownerDiamond);
                                        s.spawned.add(bystanderEmerald);

                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        ItemMagnet.clearRuntimeStateFor(bystander.getUUID());
                                        ownerDiamond.setDeltaMovement(Vec3.ZERO);
                                        bystanderEmerald.setDeltaMovement(Vec3.ZERO);
                                        ItemMagnet.tickPlayers(List.of(p, bystander));
                                        boolean o1d = ownerDiamond.getDeltaMovement().lengthSqr() > 1e-4;
                                        boolean o1e = bystanderEmerald.getDeltaMovement().lengthSqr() > 1e-4;
                                        c.assertTrue(o1d ^ o1e,
                                            "R9: multi-owner [p, bystander] spends bystander's last slot at most once (d=" + o1d + ", e=" + o1e + ")");

                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        ItemMagnet.clearRuntimeStateFor(bystander.getUUID());
                                        ownerDiamond.setDeltaMovement(Vec3.ZERO);
                                        bystanderEmerald.setDeltaMovement(Vec3.ZERO);
                                        ItemMagnet.tickPlayers(List.of(bystander, p));
                                        boolean o2d = ownerDiamond.getDeltaMovement().lengthSqr() > 1e-4;
                                        boolean o2e = bystanderEmerald.getDeltaMovement().lengthSqr() > 1e-4;
                                        c.assertTrue(o2d ^ o2e,
                                            "R9: multi-owner [bystander, p] spends bystander's last slot at most once (d=" + o2d + ", e=" + o2e + ")");

                                        ownerDiamond.discard();
                                        bystanderEmerald.discard();

                                        // R10-P1: enforcement-to-pull shared-budget handoff for outer stopBox tracked drop.
                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        ItemMagnet.clearRuntimeStateFor(bystander.getUUID());
                                        ItemEntity outerDiamond = new ItemEntity(
                                            creative, p.getX() + 3.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                        outerDiamond.setNoPickUpDelay();
                                        outerDiamond.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(outerDiamond), "Outer stopBox diamond inserted");
                                        s.spawned.add(outerDiamond);
                                        c.assertFalse(ItemMagnet.vanillaPickupBox(bystander).intersects(outerDiamond.getBoundingBox()),
                                            "R10-P1: tracked diamond starts outside bystander vanilla pickup box");
                                        c.assertTrue(ItemMagnet.brakeBox(ItemMagnet.vanillaPickupBox(bystander)).intersects(outerDiamond.getBoundingBox()),
                                            "R10-P1: tracked diamond starts inside bystander stopBox");
                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "R10-P1: owner tracks outer stopBox diamond");
                                        ItemEntity handoffEmerald = new ItemEntity(
                                            creative, p.getX() + 4.5, p.getY() + 0.2, p.getZ() + 2.2, new ItemStack(Items.EMERALD, 1));
                                        handoffEmerald.setNoPickUpDelay();
                                        handoffEmerald.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(handoffEmerald), "Handoff emerald inserted");
                                        s.spawned.add(handoffEmerald);
                                        ItemMagnet.tickWithSharedBudgetsForTest(s.server, List.of(bystander, p));
                                        c.assertTrue(handoffEmerald.getDeltaMovement().lengthSqr() < 1e-6,
                                            "R10-P1: bystander ticking first cannot double-spend slot held by outer stopBox tracked diamond");
                                        handoffEmerald.discard();

                                        // R10-P2: tracked diamond halted in FULL bystander's stopBox does not starve owner's clear emerald.
                                        bystander.getInventory().setItem(35, new ItemStack(Items.COBBLESTONE, 64));
                                        p.getInventory().setItem(35, ItemStack.EMPTY);
                                        outerDiamond.setPos(p.getX() + 3.0, p.getY() + 0.2, p.getZ());
                                        outerDiamond.setDeltaMovement(Vec3.ZERO);
                                        ItemEntity unstarvedEmerald = new ItemEntity(
                                            creative, p.getX() - 4.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.EMERALD, 1));
                                        unstarvedEmerald.setNoPickUpDelay();
                                        unstarvedEmerald.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(unstarvedEmerald), "Unstarved emerald inserted");
                                        s.spawned.add(unstarvedEmerald);
                                        ItemMagnet.tickWithSharedBudgetsForTest(s.server, List.of(p, bystander));
                                        c.assertTrue(unstarvedEmerald.getDeltaMovement().lengthSqr() > 1e-4,
                                            "R10-P2: blocked tracked diamond in full bystander stopBox does not starve owner clear emerald");
                                        c.assertTrue(outerDiamond.getDeltaMovement().lengthSqr() < 1e-6,
                                            "R10-P2: blocked tracked diamond stays halted");
                                        outerDiamond.discard();
                                        unstarvedEmerald.discard();

                                        ItemMagnet.setEnabled(bystander, false);
                                        ItemMagnet.clearRuntimeStateFor(bystander.getUUID());
                                        ItemMagnet.setRange(p, ItemMagnet.DEFAULT_RANGE);
                                        p.getInventory().setItem(35, ItemStack.EMPTY);
                                        bystander.teleportTo(creative, p.getX() + 2.5, p.getY(), p.getZ(), Set.of(), 0F, 0F, false);

                                        // Competing incompatible drops against a 1-slot Creative bystander: only one may pull.
                                        bystanderDiamond = new ItemEntity(
                                            creative, p.getX() + 5.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                        bystanderDiamond.setNoPickUpDelay();
                                        bystanderDiamond.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(bystanderDiamond), "Single-owner competing diamond inserted");
                                        s.spawned.add(bystanderDiamond);
                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        bystander.getInventory().setItem(35, ItemStack.EMPTY);
                                        ItemEntity bystanderEmeraldSingle = new ItemEntity(
                                            creative, p.getX() + 5.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.EMERALD, 1));
                                        bystanderEmeraldSingle.setNoPickUpDelay();
                                        bystanderEmeraldSingle.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(bystanderEmeraldSingle), "Competing emerald inserted");
                                        s.spawned.add(bystanderEmeraldSingle);
                                        bystanderDiamond.setDeltaMovement(Vec3.ZERO);
                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 1,
                                            "R9: only one competing drop may pull past 1-slot Creative bystander");
                                        boolean dMoved = bystanderDiamond.getDeltaMovement().lengthSqr() > 1e-4;
                                        boolean eMoved = bystanderEmeraldSingle.getDeltaMovement().lengthSqr() > 1e-4;
                                        c.assertTrue(dMoved ^ eMoved,
                                            "R9: exactly one competing drop gained velocity while the other stayed halted");
                                        bystanderDiamond.discard();
                                        bystanderEmeraldSingle.discard();

                                        // In-flight tracked drop halted and braked across real vanilla ticks when full bystander enters.
                                        ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                        bystander.getInventory().setItem(35, new ItemStack(Items.COBBLESTONE, 64));
                                        bystander.teleportTo(creative, p.getX() + 2.5, p.getY(), p.getZ() + 4.0, Set.of(), 0F, 0F, false);
                                        ItemEntity bystanderTrackedDiamond = new ItemEntity(
                                            creative, p.getX() + 3.0, p.getY() + 0.2, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                        bystanderTrackedDiamond.setNoPickUpDelay();
                                        bystanderTrackedDiamond.setDeltaMovement(Vec3.ZERO);
                                        c.assertTrue(creative.addFreshEntity(bystanderTrackedDiamond), "In-flight tracked diamond inserted");
                                        s.spawned.add(bystanderTrackedDiamond);
                                        c.assertValueEqual(ItemMagnet.tickPlayer(p), 1,
                                            "R8: tracked diamond begins pulling while bystander is aside");
                                        c.assertTrue(bystanderTrackedDiamond.getDeltaMovement().lengthSqr() > 1e-4,
                                            "R8: tracked diamond gained pull velocity");
                                        bystander.teleportTo(creative, p.getX() + 2.5, p.getY(), p.getZ(), Set.of(), 0F, 0F, false);
                                        c.assertTrue(ItemMagnet.vanillaPickupBox(bystander).intersects(bystanderTrackedDiamond.getBoundingBox()),
                                            "R8: full bystander overlaps moving tracked diamond pickup box");

                                        s.afterRaw(4, () -> {
                                            c.assertTrue(!bystanderTrackedDiamond.isRemoved() && bystanderTrackedDiamond.getItem().getCount() == 1,
                                                "R8: full Creative bystander did not discard braked tracked diamond across 4 ticks");
                                            c.assertValueEqual(bystander.getInventory().countItem(Items.DIAMOND), 0,
                                                "R8: full Creative bystander did not absorb braked diamond");
                                            bystanderTrackedDiamond.discard();
                                            bystander.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
                                            bystander.setGameMode(GameType.SURVIVAL);
                                            GameModes.state(bystander).putString("active", GameModes.Mode.SURVIVAL.name());

                                            // 1g. P2-02: no dead zone at 1.50m and long-delayed drop (delay=200) does not reserve slots.
                                            p.getInventory().setItem(35, ItemStack.EMPTY);
                                            ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                            ItemEntity nearDrop = new ItemEntity(
                                                creative, p.getX() + 1.50, p.getY() + 0.5, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                            nearDrop.setNoPickUpDelay();
                                            nearDrop.setDeltaMovement(Vec3.ZERO);
                                            c.assertTrue(creative.addFreshEntity(nearDrop), "1.50m drop inserted");
                                            s.spawned.add(nearDrop);
                                            c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "P2-02: stationary 1.50m drop pulled (no dead zone)");
                                            c.assertTrue(nearDrop.getDeltaMovement().lengthSqr() > 1e-4, "P2-02: 1.50m drop gained velocity");
                                            nearDrop.discard();

                                            ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                            ItemEntity longDelayed = new ItemEntity(
                                                creative, p.getX() + 0.70, p.getY() + 0.5, p.getZ(), new ItemStack(Items.EMERALD, 1));
                                            ItemEntity eligibleDiamond = new ItemEntity(
                                                creative, p.getX() + 2.0, p.getY() + 0.5, p.getZ(), new ItemStack(Items.DIAMOND, 1));
                                            longDelayed.setPickUpDelay(200);
                                            eligibleDiamond.setNoPickUpDelay();
                                            longDelayed.setDeltaMovement(Vec3.ZERO);
                                            eligibleDiamond.setDeltaMovement(Vec3.ZERO);
                                            c.assertTrue(creative.addFreshEntity(longDelayed), "Long-delayed emerald inserted");
                                            c.assertTrue(creative.addFreshEntity(eligibleDiamond), "Eligible diamond inserted");
                                            s.spawned.add(longDelayed);
                                            s.spawned.add(eligibleDiamond);
                                            c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "P2-02: delay=200 drop did not block eligible pull");
                                            c.assertTrue(eligibleDiamond.getDeltaMovement().lengthSqr() > 1e-4, "P2-02: diamond pulled past delay=200 drop");
                                            longDelayed.discard();
                                            eligibleDiamond.discard();

                                            // Restore Survival for raycast and UseBlockCallback cold-chunk checks.
                                            ItemMagnet.clearRuntimeStateFor(p.getUUID());
                                            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
                                            p.setGameMode(GameType.SURVIVAL);
                                            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);

                                            // 2. Negative-X exact t=1.0 boundary ray.
                                            int coldCx = 4000;
                                            int warmCz = 4000;
                                            int boundaryX = (coldCx + 1) << 4;
                                            int z = (warmCz << 4) + 8;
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

                                        // 3. R2-P2-01 diagonal shortened-ray regression at z=65536*16:
                                        int diagBaseCx = 4020;
                                        int diagBaseCz = 65536;
                                        int dx0 = diagBaseCx << 4;
                                        int dz0 = diagBaseCz << 4;
                                        s.level.getChunk(diagBaseCx, diagBaseCz + 1);
                                        s.level.getChunk(diagBaseCx + 1, diagBaseCz + 1);
                                        s.level.getChunk(diagBaseCx + 1, diagBaseCz + 2);
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(diagBaseCx, diagBaseCz + 2) == null,
                                            "Diagonal corner chunk (4020,65538) starts unloaded");
                                        BlockPos stonePos = new BlockPos(dx0 + 17, 64, dz0 + 33);
                                        s.saveBlock(s.level, stonePos);
                                        s.level.setBlock(stonePos, Blocks.STONE.defaultBlockState(), QUIET);
                                        Vec3 diagEye = new Vec3(dx0 + 14.5, 64.5, dz0 + 30.5);
                                        p.teleportTo(s.level, diagEye.x, diagEye.y - p.getEyeHeight(), diagEye.z, Set.of(), -45F, 0F, false);
                                        Vec3 diagMaxEnd = diagEye.add(p.getViewVector(1.0F).scale(WorldInspect.INSPECT_REACH));
                                        c.assertTrue(WorldInspect.rayChunksLoaded(s.level, diagEye, diagMaxEnd),
                                            "Full-length diagonal ray misses cold corner chunk (4020,65538)");
                                        BlockHitResult diagBlockHit = s.level.clip(new ClipContext(
                                            diagEye, diagMaxEnd, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
                                        c.assertValueEqual(diagBlockHit.getType(), HitResult.Type.BLOCK,
                                            "Diagonal ray clips stone block at (dx0+17,64,dz0+33)");
                                        c.assertTrue(!WorldInspect.rayChunksLoaded(s.level, diagEye, diagBlockHit.getLocation()),
                                            "Shortened diagonal ray crosses cold corner chunk (4020,65538)");
                                        c.assertTrue(WorldInspect.inspectTarget(p) == null,
                                            "WorldInspect refuses diagonal shortened ray crossing unloaded corner chunk");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(diagBaseCx, diagBaseCz + 2) == null,
                                            "Diagonal corner chunk (4020,65538) stayed unloaded after WorldInspect.inspectTarget");

                                        // 4. P3-02/P3-03 held-item table & cold-click branches across unloaded chunk (4040,4040).
                                        int cbCx = 4040;
                                        int cbCz = 4040;
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null, "Callback test chunk starts unloaded");
                                        BlockPos coldPos = new BlockPos((cbCx << 4) + 8, 64, (cbCz << 4) + 8);
                                        BlockHitResult coldHit = new BlockHitResult(Vec3.atCenterOf(coldPos), Direction.UP, coldPos, false);
                                        List<ItemStack> items = List.of(
                                            ItemStack.EMPTY,
                                            new ItemStack(Items.AMETHYST_SHARD),
                                            new ItemStack(Items.PAPER),
                                            new ItemStack(Items.SPYGLASS),
                                            new ItemStack(Items.BRUSH),
                                            new ItemStack(Items.GLOWSTONE_DUST),
                                            new ItemStack(Items.STICK),
                                            new ItemStack(Items.COMPASS),
                                            new ItemStack(Items.IRON_PICKAXE),
                                            new ItemStack(Items.GOLD_NUGGET)
                                        );
                                        for (ItemStack held : items) {
                                            p.getInventory().setItem(0, held.copy());
                                            p.getInventory().setSelectedSlot(0);
                                            InteractionResult res = UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, coldHit);
                                            c.assertValueEqual(res, InteractionResult.PASS,
                                                "UseBlockCallback returned PASS on cold chunk with " + held.getItem());
                                            c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                                "UseBlockCallback left cold chunk unloaded with " + held.getItem());
                                        }
                                        c.assertTrue(!LobbyServer.isMenuSign(s.level, coldPos), "LobbyServer.isMenuSign returns false on cold chunk");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "LobbyServer.isMenuSign left cold chunk unloaded");

                                        // 4a. Real LobbyServer.MENU_SIGNS coordinate + CourseSelector in ADVENTURE and MINIGAMES.
                                        ServerLevel hubLevel = GameModes.world(s.server, GameModes.Mode.HUB);
                                        BlockPos unloadedMenuSign = null;
                                        if (hubLevel != null) {
                                            for (BlockPos candidate : LobbyServer.MENU_SIGNS) {
                                                if (hubLevel.getChunkSource().getChunkNow(candidate.getX() >> 4, candidate.getZ() >> 4) == null) {
                                                    unloadedMenuSign = candidate;
                                                    break;
                                                }
                                            }
                                        }
                                        if (unloadedMenuSign != null) {
                                            GameModes.state(p).putString("active", GameModes.Mode.HUB.name());
                                            p.teleportTo(hubLevel, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
                                            c.assertTrue(!LobbyServer.isMenuSign(hubLevel, unloadedMenuSign),
                                                "Real MENU_SIGNS coordinate returns false when chunk unloaded");
                                            c.assertValueEqual(LobbyServer.useSign(p, unloadedMenuSign), InteractionResult.PASS,
                                                "LobbyServer.useSign returned PASS on real unloaded MENU_SIGNS pos");
                                            c.assertTrue(hubLevel.getChunkSource().getChunkNow(unloadedMenuSign.getX() >> 4, unloadedMenuSign.getZ() >> 4) == null,
                                                "Real MENU_SIGNS cold chunk stayed unloaded");
                                            p.teleportTo(s.level, base.getX() + 0.5, base.getY(), base.getZ() + 0.5, Set.of(), 0F, 0F, false);
                                        } else {
                                            BlockPos fallbackSign = LobbyServer.MENU_SIGNS.iterator().next();
                                            c.assertTrue(s.level.getChunkSource().getChunkNow(fallbackSign.getX() >> 4, fallbackSign.getZ() >> 4) == null,
                                                "Fallback MENU_SIGNS chunk unloaded in test level");
                                            GameModes.state(p).putString("active", GameModes.Mode.HUB.name());
                                            c.assertValueEqual(LobbyServer.useSign(p, fallbackSign), InteractionResult.PASS,
                                                "LobbyServer.useSign returned PASS on unloaded MENU_SIGNS pos");
                                            c.assertTrue(s.level.getChunkSource().getChunkNow(fallbackSign.getX() >> 4, fallbackSign.getZ() >> 4) == null,
                                                "Fallback MENU_SIGNS cold chunk stayed unloaded");
                                        }
                                        for (GameModes.Mode courseMode : List.of(GameModes.Mode.ADVENTURE, GameModes.Mode.MINIGAMES)) {
                                            GameModes.state(p).putString("active", courseMode.name());
                                            p.getInventory().setItem(0, ItemStack.EMPTY);
                                            c.assertValueEqual(CourseSelector.useLantern(p, coldPos), InteractionResult.PASS,
                                                "CourseSelector.useLantern returned PASS on cold chunk in " + courseMode);
                                            c.assertValueEqual(UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, coldHit),
                                                InteractionResult.PASS, "UseBlockCallback returned PASS on cold chunk in " + courseMode);
                                            c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                                "Cold chunk stayed unloaded in " + courseMode);
                                        }
                                        GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());

                                        // 4b. Warm-click / cold-anchor checks across chunk boundary (4040,4040 cold vs 4041,4040 warm).
                                        s.level.getChunk(cbCx + 1, cbCz);
                                        BlockPos coldTable = new BlockPos((cbCx << 4) + 15, 64, (cbCz << 4) + 8);
                                        s.undo.add(() -> {
                                            RosetteWeave.clear(p);
                                            LanternWaypoint.clear(p);
                                            LanternCompass.clear(p);
                                            LanternWalk.clear(p);
                                        });

                                        PostmarkTrail coldTrail = new PostmarkTrail(
                                            s.level.dimension(), coldTable, new DriftPostmark(null, 0), PostmarkTrail.Phase.CROSSWIND);
                                        BlockPos warmStone = coldTrail.stoneAt(coldTrail.windBearing(true));
                                        s.saveBlock(s.level, warmStone);
                                        s.level.setBlock(warmStone, Blocks.STONE.defaultBlockState(), QUIET);
                                        RosetteWeave.open(p, coldTrail, true);
                                        p.getInventory().setItem(0, new ItemStack(Items.STICK));
                                        p.getInventory().setSelectedSlot(0);
                                        InteractionResult weaveRes = UseBlockCallback.EVENT.invoker().interact(
                                            p, s.level, InteractionHand.MAIN_HAND,
                                            new BlockHitResult(Vec3.atCenterOf(warmStone), Direction.UP, warmStone, false));
                                        c.assertValueEqual(weaveRes, InteractionResult.PASS,
                                            "RosetteWeave.tap returned PASS for warm click with cold anchor table");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "Cold anchor chunk stayed unloaded after RosetteWeave.tap warm click");

                                        // 4c. Completed RosetteWeave.press (stitch=4) warm stone + cold cartography table.
                                        RosetteWeave.openAtStitchForTest(p, coldTrail, true, 4);
                                        p.getInventory().setItem(0, new ItemStack(Items.PAPER));
                                        p.getInventory().setSelectedSlot(0);
                                        c.assertValueEqual(RosetteWeave.press(p, warmStone), InteractionResult.PASS,
                                            "RosetteWeave.press returned PASS for cold anchor table");
                                        c.assertValueEqual(UseBlockCallback.EVENT.invoker().interact(
                                            p, s.level, InteractionHand.MAIN_HAND,
                                            new BlockHitResult(Vec3.atCenterOf(warmStone), Direction.UP, warmStone, false)),
                                            InteractionResult.PASS, "UseBlockCallback reached RosetteWeave.press cold anchor guard");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "Cold anchor chunk stayed unloaded after RosetteWeave.press");
                                        RosetteWeave.clear(p);

                                        // 4d. Direct LanternWaypoint.tap cold marker + reverse warm-marker / cold-desk survey.
                                        BlockPos warmDesk = new BlockPos((cbCx + 1) << 4, 64, (cbCz << 4) + 8);
                                        s.saveBlock(s.level, warmDesk);
                                        s.level.setBlock(warmDesk, Blocks.NOTE_BLOCK.defaultBlockState(), QUIET);
                                        StripCountermelody warmStrip = new StripCountermelody(s.level.dimension(), warmDesk, null, 0);
                                        LanternCompass warmCompass = new LanternCompass(new CanonLanterns(warmStrip, 0), 0, Direction.NORTH);
                                        LanternWaypoint.setSurveyedForTest(p, warmCompass, 4);
                                        BlockPos coldMarker = warmDesk.west(2);
                                        p.getInventory().setItem(0, new ItemStack(Items.BRUSH));
                                        p.getInventory().setSelectedSlot(0);
                                        c.assertValueEqual(LanternWaypoint.tap(p, coldMarker), InteractionResult.PASS,
                                            "Direct LanternWaypoint.tap returned PASS for cold marker with completed 4-step survey");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "Cold marker chunk stayed unloaded after direct LanternWaypoint.tap");

                                        BlockPos coldDesk = new BlockPos((cbCx << 4) + 15, 64, (cbCz << 4) + 8);
                                        StripCountermelody coldStrip = new StripCountermelody(s.level.dimension(), coldDesk, null, 0);
                                        LanternCompass coldCompass = new LanternCompass(new CanonLanterns(coldStrip, 0), 0, Direction.NORTH);
                                        LanternWaypoint.setSurveyedForTest(p, coldCompass, 4);
                                        BlockPos warmMarker = coldDesk.east(2);
                                        s.saveBlock(s.level, warmMarker);
                                        s.level.setBlock(warmMarker, Blocks.STONE.defaultBlockState(), QUIET);
                                        c.assertValueEqual(UseBlockCallback.EVENT.invoker().interact(
                                            p, s.level, InteractionHand.MAIN_HAND,
                                            new BlockHitResult(Vec3.atCenterOf(warmMarker), Direction.UP, warmMarker, false)),
                                            InteractionResult.PASS, "UseBlockCallback reached LanternWaypoint.tap cold desk guard");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "Cold desk chunk stayed unloaded after LanternWaypoint.tap warm marker click");
                                        LanternWaypoint.clear(p);

                                        // 4e. Active LanternCompass.tapStone: warm stone + cold desk.
                                        LanternCompass.setActiveForTest(p, coldCompass);
                                        BlockPos warmAdjStone = coldDesk.east();
                                        s.saveBlock(s.level, warmAdjStone);
                                        s.level.setBlock(warmAdjStone, Blocks.STONE.defaultBlockState(), QUIET);
                                        p.getInventory().setItem(0, new ItemStack(Items.COMPASS));
                                        p.getInventory().setSelectedSlot(0);
                                        c.assertValueEqual(UseBlockCallback.EVENT.invoker().interact(
                                            p, s.level, InteractionHand.MAIN_HAND,
                                            new BlockHitResult(Vec3.atCenterOf(warmAdjStone), Direction.UP, warmAdjStone, false)),
                                            InteractionResult.PASS, "UseBlockCallback reached LanternCompass.tapStone cold desk guard");
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "Cold desk chunk stayed unloaded after LanternCompass.tapStone");
                                        LanternCompass.clear(p);

                                        // 4f. Projected LanternWalk traceColumn: warm lantern + cold clear glass.
                                        ChordSeal seal = new ChordSeal(List.of(StarLoom.Chart.KITE, StarLoom.Chart.HALF_MOON, StarLoom.Chart.EMBER_PEAKS), 0, 1);
                                        InlayPrism prism = new InlayPrism(seal);
                                        BlockPos warmLantern = new BlockPos((cbCx + 1) << 4, 64, (cbCz << 4) + 8);
                                        List<BlockPos> stops = List.of(warmLantern, warmLantern.east(2), warmLantern.east(4));
                                        BlockPos coldGlass = new BlockPos((cbCx << 4) + 8, 64, (cbCz << 4) + 8);
                                        LanternWalk.setProjectedForTest(p, prism, stops, 0, coldGlass);
                                        LanternWalk.visit(p, prism, warmLantern);
                                        c.assertTrue(s.level.getChunkSource().getChunkNow(cbCx, cbCz) == null,
                                            "Cold clear glass chunk stayed unloaded after projected LanternWalk traceColumn");
                                        LanternWalk.clear(p);

                                        s.succeed();
                                                                    });
                                                                });
                                                            });
                                                        });
                                                    });
                                                });
                                            });
                                        });
                                    });
                                });
                        });
                    });
            });
        });
    }
}
