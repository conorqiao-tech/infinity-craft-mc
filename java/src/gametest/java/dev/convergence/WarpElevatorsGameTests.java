package dev.convergence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Connected native-session GameTests for WarpElevators vertical wool+iron elevators. */
public class WarpElevatorsGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_SKIP_ON_PLACE;
    private static final Input JUMP_INPUT = new Input(false, false, false, false, true, false, false);
    private static final Input SNEAK_INPUT = new Input(false, false, false, false, false, true, false);
    private static long ticketSequence = 2400L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final Set<ChunkPos> leasedChunks = new LinkedHashSet<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final TicketType ticket = new TicketType(
            ++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
        );

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            lease(c.absolutePos(new BlockPos(0, 1, 0)));
            lease(c.absolutePos(new BlockPos(12, 1, 12)));
        }

        @Override void start() {
            body.accept(this);
        }

        void lease(BlockPos pos) {
            ChunkPos chunkPos = new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4);
            if (leasedChunks.add(chunkPos)) {
                level.getChunkSource().addTicketWithRadius(ticket, chunkPos, 1);
            }
        }

        BlockPos abs(int x, int y, int z) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            lease(pos);
            return pos;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos pos = abs(x, y, z);
            saved.computeIfAbsent(pos, level::getBlockState);
            level.setBlock(pos, state, QUIET);
            return pos;
        }

        void clearColumn(int x, int z, int minY, int maxY) {
            for (int y = minY; y <= maxY; y++) {
                set(x, y, z, Blocks.AIR.defaultBlockState());
            }
        }

        BlockPos pad(int x, int y, int z, Block wool) {
            set(x, y - 1, z, Blocks.IRON_BLOCK.defaultBlockState());
            BlockPos woolPos = set(x, y, z, wool.defaultBlockState());
            set(x, y + 1, z, Blocks.AIR.defaultBlockState());
            set(x, y + 2, z, Blocks.AIR.defaultBlockState());
            return woolPos;
        }

        ServerPlayer survivor(String name, int x) {
            ServerPlayer p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.connection.handlePlayerInput(new ServerboundPlayerInputPacket(Input.EMPTY));
            GameModes.state(p).remove(WarpElevators.STATE_KEY);
            GameModes.state(p).putString("active", "SURVIVAL");
            p.getAbilities().flying = false;
            p.onUpdateAbilities();
            WarpElevators.RUNTIME.remove(p.getUUID());
            return p;
        }

        void placeOnPad(Joined joined, BlockPos woolPos, float yaw, float pitch) {
            ServerPlayer p = joined.player;
            p.teleportTo(level, woolPos.getX() + 0.5, woolPos.getY() + 1.0, woolPos.getZ() + 0.5, Set.of(), yaw, pitch, true);
            joined.drain();
            p.setOnGround(true);
            p.setShiftKeyDown(false);
            p.connection.handlePlayerInput(new ServerboundPlayerInputPacket(Input.EMPTY));
        }

        void sendInput(ServerPlayer p, Input input) {
            p.connection.handlePlayerInput(new ServerboundPlayerInputPacket(input));
        }

        void assertNear(ServerPlayer p, BlockPos woolPos, String label) {
            double ex = woolPos.getX() + 0.5;
            double ey = woolPos.getY() + 1.0;
            double ez = woolPos.getZ() + 0.5;
            c.assertTrue(
                Math.abs(p.getX() - ex) < 0.05 && Math.abs(p.getY() - ey) < 0.05 && Math.abs(p.getZ() - ez) < 0.05,
                label + " (expected " + ex + "," + ey + "," + ez + " got " + p.getX() + "," + p.getY() + "," + p.getZ() + ")"
            );
        }

        void assertAngle(float actual, float expected, String label) {
            float diff = Math.abs(actual - expected);
            if (diff > 180.0F) diff = 360.0F - diff;
            c.assertTrue(diff < 0.05F, label + " (expected " + expected + " got " + actual + ")");
        }

        <T extends Entity> T track(T entity) {
            spawned.add(entity);
            return entity;
        }

        @Override void cleanup() {
            for (Entity entity : spawned) {
                if (entity.isAlive()) entity.discard();
            }
            spawned.clear();
            var entries = new ArrayList<>(saved.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                level.setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
            }
            saved.clear();
            for (Joined joined : players) {
                if (joined.player != null) {
                    WarpElevators.RUNTIME.remove(joined.player.getUUID());
                }
            }
            for (ChunkPos chunkPos : leasedChunks) {
                level.getChunkSource().removeTicketWithRadius(ticket, chunkPos, 1);
            }
            leasedChunks.clear();
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        Scenario scenario = new Scenario(c, body);
        scenario.guard(scenario::start);
    }

    @GameTest(maxTicks = 400)
    public void multiFloorJumpUpAndSneakDown(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.join("we-multi", 2);
            ServerPlayer p = j.player;
            s.clearColumn(2, 2, 0, 18);
            BlockPos floor1 = s.pad(2, 1, 2, Blocks.WOOL.white());
            BlockPos floor2 = s.pad(2, 7, 2, Blocks.WOOL.white());
            BlockPos floor3 = s.pad(2, 13, 2, Blocks.WOOL.white());

            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            GameModes.state(p).remove(WarpElevators.STATE_KEY);
            GameModes.state(p).putString("active", "SURVIVAL");
            p.getAbilities().flying = false;
            p.onUpdateAbilities();
            WarpElevators.RUNTIME.remove(p.getUUID());

            float yaw = 123.5F;
            float pitch = -21.25F;
            s.placeOnPad(j, floor1, yaw, pitch);
            p.fallDistance = 9.0F;

            // Tick 1: seed baseline state cleanly with EMPTY input on floor 1.
            s.later(1, () -> {
                s.sendInput(p, JUMP_INPUT);
                // Tick 2: END_SERVER_TICK observes rising jump edge -> warp to floor 2.
                s.later(1, () -> {
                    j.drain();
                    s.assertNear(p, floor2, "Jump input warps player from floor 1 to floor 2");
                    s.assertAngle(p.getYRot(), yaw, "Yaw preserved going UP");
                    s.assertAngle(p.getXRot(), pitch, "Pitch preserved going UP");
                    c.assertTrue(p.fallDistance == 0.0F, "Fall distance reset going UP");

                    // Release jump and wait past cooldown (12t) before testing motion fallback UP.
                    s.sendInput(p, Input.EMPTY);
                    p.setOnGround(true);
                    s.later(WarpElevators.COOLDOWN_TICKS + 2, () -> {
                        // Simulate jump rise without jump input flag (movement packet before input packet).
                        p.setOnGround(false);
                        p.setPos(floor2.getX() + 0.5, floor2.getY() + 1.42, floor2.getZ() + 0.5);
                        s.later(1, () -> {
                            j.drain();
                            s.assertNear(p, floor3, "Jump rise fallback warps player from floor 2 to floor 3");
                            c.assertTrue(p.fallDistance == 0.0F, "Fall distance reset on motion fallback UP");

                            p.setOnGround(true);
                            s.sendInput(p, Input.EMPTY);
                            s.later(WarpElevators.COOLDOWN_TICKS + 2, () -> {
                                p.fallDistance = 7.0F;
                                s.sendInput(p, SNEAK_INPUT);
                                s.later(1, () -> {
                                    j.drain();
                                    s.assertNear(p, floor2, "Sneak input warps player down from floor 3 to floor 2");
                                    s.assertAngle(p.getYRot(), yaw, "Yaw preserved going DOWN");
                                    s.assertAngle(p.getXRot(), pitch, "Pitch preserved going DOWN");
                                    c.assertTrue(p.fallDistance == 0.0F, "Fall distance reset going DOWN");

                                    s.sendInput(p, Input.EMPTY);
                                    p.setOnGround(true);
                                    s.later(WarpElevators.COOLDOWN_TICKS + 2, () -> {
                                        s.sendInput(p, SNEAK_INPUT);
                                        s.later(1, () -> {
                                            j.drain();
                                            s.assertNear(p, floor1, "Sneak input warps player down from floor 2 to floor 1");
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
    }

    @GameTest(maxTicks = 400)
    public void colorMismatchSkippedAndPlainWoolIgnored(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.join("we-color", 2);
            ServerPlayer p = j.player;

            // Column A: white -> red (skip) -> blue (skip) -> white (dest).
            s.clearColumn(2, 2, 0, 18);
            BlockPos colAStart = s.pad(2, 1, 2, Blocks.WOOL.white());
            s.pad(2, 5, 2, Blocks.WOOL.red());
            s.pad(2, 9, 2, Blocks.WOOL.blue());
            BlockPos colAEnd = s.pad(2, 13, 2, Blocks.WOOL.white());

            // Column B: plain white wool over STONE (no iron block) must NOT trigger.
            s.clearColumn(5, 2, 0, 12);
            s.set(5, 0, 2, Blocks.STONE.defaultBlockState());
            BlockPos colBStart = s.set(5, 1, 2, Blocks.WOOL.white().defaultBlockState());
            s.pad(5, 7, 2, Blocks.WOOL.white());

            // Column C: valid source pad, plain white wool without iron above must NOT link.
            s.clearColumn(8, 2, 0, 12);
            BlockPos colCStart = s.pad(8, 1, 2, Blocks.WOOL.white());
            s.set(8, 6, 2, Blocks.STONE.defaultBlockState());
            s.set(8, 7, 2, Blocks.WOOL.white().defaultBlockState());

            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).remove(WarpElevators.STATE_KEY);
            GameModes.state(p).putString("active", "SURVIVAL");
            p.getAbilities().flying = false;
            p.onUpdateAbilities();
            WarpElevators.RUNTIME.remove(p.getUUID());

            s.placeOnPad(j, colAStart, 0.0F, 0.0F);
            s.later(1, () -> {
                s.sendInput(p, JUMP_INPUT);
                s.later(1, () -> {
                    j.drain();
                    s.assertNear(p, colAEnd, "Color mismatch pads are skipped to matching white wool");

                    // Move to Column B (no iron under source) and attempt jump & command.
                    s.placeOnPad(j, colBStart, 0.0F, 0.0F);
                    s.later(WarpElevators.COOLDOWN_TICKS + 2, () -> {
                        c.assertTrue(WarpElevators.commandWarp(p, 1) == 0, "Plain wool without iron rejects /elevator up");
                        s.sendInput(p, JUMP_INPUT);
                        s.later(1, () -> {
                            j.drain();
                            s.assertNear(p, colBStart, "Plain wool without iron does not auto-trigger");

                            // Move to Column C (no iron under destination) and verify command fails.
                            s.placeOnPad(j, colCStart, 0.0F, 0.0F);
                            s.later(1, () -> {
                                c.assertTrue(WarpElevators.commandWarp(p, 1) == 0, "Destination wool without iron is ignored");
                                s.assertNear(p, colCStart, "Player remains on Column C source pad");
                                s.succeed();
                            });
                        });
                    });
                });
            });
        });
    }

    @GameTest(maxTicks = 400)
    public void obstructedAndHazardousHeadroomSkippedSafely(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.join("we-hazard", 2);
            ServerPlayer p = j.player;
            s.clearColumn(2, 2, 0, 34);
            BlockPos start = s.pad(2, 1, 2, Blocks.WOOL.cyan());

            BlockPos blocked1 = s.pad(2, 5, 2, Blocks.WOOL.cyan());
            s.set(2, 6, 2, Blocks.STONE.defaultBlockState());

            BlockPos blocked2 = s.pad(2, 9, 2, Blocks.WOOL.cyan());
            s.set(2, 11, 2, Blocks.STONE.defaultBlockState());

            BlockPos lavaPad = s.pad(2, 13, 2, Blocks.WOOL.cyan());
            s.set(2, 14, 2, Blocks.LAVA.defaultBlockState());

            BlockPos firePad = s.pad(2, 17, 2, Blocks.WOOL.cyan());
            s.set(2, 18, 2, Blocks.FIRE.defaultBlockState());

            BlockPos cactusPad = s.pad(2, 21, 2, Blocks.WOOL.cyan());
            s.set(2, 22, 2, Blocks.CACTUS.defaultBlockState());

            BlockPos campfirePad = s.pad(2, 25, 2, Blocks.WOOL.cyan());
            s.set(2, 26, 2, Blocks.CAMPFIRE.defaultBlockState());

            BlockPos safeTop = s.pad(2, 29, 2, Blocks.WOOL.cyan());

            // Verify every explicitly banned hazard fails hasSafeHeadroom.
            List<BlockState> hazards = List.of(
                Blocks.LAVA.defaultBlockState(),
                Blocks.FIRE.defaultBlockState(),
                Blocks.SOUL_FIRE.defaultBlockState(),
                Blocks.MAGMA_BLOCK.defaultBlockState(),
                Blocks.SWEET_BERRY_BUSH.defaultBlockState(),
                Blocks.CACTUS.defaultBlockState(),
                Blocks.WITHER_ROSE.defaultBlockState(),
                Blocks.POWDER_SNOW.defaultBlockState(),
                Blocks.CAMPFIRE.defaultBlockState(),
                Blocks.SOUL_CAMPFIRE.defaultBlockState()
            );
            BlockPos scratchPad = s.pad(6, 1, 2, Blocks.WOOL.cyan());
            for (BlockState hazard : hazards) {
                s.set(6, 2, 2, hazard);
                c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, scratchPad),
                    "Hazard must be rejected in headroom: " + hazard.getBlock());
            }
            s.set(6, 2, 2, Blocks.AIR.defaultBlockState());
            c.assertTrue(WarpElevators.hasSafeHeadroom(s.level, scratchPad), "Clear headroom must be accepted");

            c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, blocked1), "Solid head+1 must be rejected");
            c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, blocked2), "Solid head+2 must be rejected");
            c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, lavaPad), "Lava headroom rejected");
            c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, firePad), "Fire headroom rejected");
            c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, cactusPad), "Cactus headroom rejected");
            c.assertTrue(!WarpElevators.hasSafeHeadroom(s.level, campfirePad), "Campfire headroom rejected");

            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).remove(WarpElevators.STATE_KEY);
            GameModes.state(p).putString("active", "SURVIVAL");
            p.getAbilities().flying = false;
            p.onUpdateAbilities();
            WarpElevators.RUNTIME.remove(p.getUUID());

            s.placeOnPad(j, start, 45.0F, 10.0F);
            s.later(1, () -> {
                s.sendInput(p, JUMP_INPUT);
                s.later(1, () -> {
                    j.drain();
                    s.assertNear(p, safeTop, "Elevator skips all obstructed and hazardous pads to safeTop");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 400)
    public void cooldownPreventsDoubleBounceAndDistanceBoundsEnforced(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.join("we-cool", 2);
            ServerPlayer p = j.player;

            // 3-floor lime chain for cooldown test.
            s.clearColumn(2, 2, 0, 18);
            BlockPos f1 = s.pad(2, 1, 2, Blocks.WOOL.lime());
            BlockPos f2 = s.pad(2, 7, 2, Blocks.WOOL.lime());
            BlockPos f3 = s.pad(2, 13, 2, Blocks.WOOL.lime());

            // Distance bounds: dy=2 (too close), dy=3 (exact min), dy=33 (too far), dy=32 (exact max).
            s.clearColumn(5, 2, 0, 8);
            BlockPos tooCloseStart = s.pad(5, 1, 2, Blocks.WOOL.orange());
            s.pad(5, 3, 2, Blocks.WOOL.orange());

            s.clearColumn(7, 2, 0, 10);
            BlockPos minStart = s.pad(7, 1, 2, Blocks.WOOL.magenta());
            BlockPos minDest = s.pad(7, 4, 2, Blocks.WOOL.magenta());

            s.clearColumn(9, 2, 0, 38);
            BlockPos tooFarStart = s.pad(9, 1, 2, Blocks.WOOL.yellow());
            s.pad(9, 34, 2, Blocks.WOOL.yellow());

            s.clearColumn(11, 2, 0, 38);
            BlockPos maxStart = s.pad(11, 1, 2, Blocks.WOOL.purple());
            BlockPos maxDest = s.pad(11, 33, 2, Blocks.WOOL.purple());

            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).remove(WarpElevators.STATE_KEY);
            GameModes.state(p).putString("active", "SURVIVAL");
            p.getAbilities().flying = false;
            p.onUpdateAbilities();
            WarpElevators.RUNTIME.remove(p.getUUID());

            s.placeOnPad(j, f1, 0.0F, 0.0F);
            s.later(1, () -> {
                s.sendInput(p, JUMP_INPUT);
                s.later(1, () -> {
                    j.drain();
                    s.assertNear(p, f2, "First jump reaches f2");

                    // Rapidly toggle jump inside cooldown window — must NOT double-bounce.
                    p.setOnGround(true);
                    s.sendInput(p, Input.EMPTY);
                    c.assertTrue(WarpElevators.commandWarp(p, 1) == 0, "/elevator up blocked during cooldown");
                    s.later(1, () -> {
                        s.sendInput(p, JUMP_INPUT);
                        s.later(1, () -> {
                            j.drain();
                            s.assertNear(p, f2, "Cooldown prevents double-bounce to f3");

                            s.sendInput(p, Input.EMPTY);
                            p.setOnGround(true);
                            s.later(WarpElevators.COOLDOWN_TICKS, () -> {
                                s.sendInput(p, JUMP_INPUT);
                                s.later(1, () -> {
                                    j.drain();
                                    s.assertNear(p, f3, "After cooldown expires, jump reaches f3");

                                    // Distance bounds checks via /elevator up after cooldown.
                                    s.later(WarpElevators.COOLDOWN_TICKS + 1, () -> {
                                        s.placeOnPad(j, tooCloseStart, 0.0F, 0.0F);
                                        c.assertTrue(WarpElevators.commandWarp(p, 1) == 0, "dy=2 (<3) rejected");
                                        s.assertNear(p, tooCloseStart, "Remains on orange pad");

                                        s.placeOnPad(j, tooFarStart, 0.0F, 0.0F);
                                        c.assertTrue(WarpElevators.commandWarp(p, 1) == 0, "dy=33 (>32) rejected");
                                        s.assertNear(p, tooFarStart, "Remains on yellow pad");

                                        s.placeOnPad(j, minStart, 0.0F, 0.0F);
                                        c.assertTrue(WarpElevators.commandWarp(p, 1) == 1, "dy=3 exact minimum accepted");
                                        s.assertNear(p, minDest, "Arrived at exact dy=3 pad");

                                        s.later(WarpElevators.COOLDOWN_TICKS + 1, () -> {
                                            s.placeOnPad(j, maxStart, 0.0F, 0.0F);
                                            c.assertTrue(WarpElevators.commandWarp(p, 1) == 1, "dy=32 exact maximum accepted");
                                            s.assertNear(p, maxDest, "Arrived at exact dy=32 pad");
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
    }

    @GameTest(maxTicks = 400)
    public void commandsPersistenceFormatAndEligibilityGuards(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j = s.join("we-cmd", 2);
            ServerPlayer p = j.player;
            s.clearColumn(2, 2, 0, 14);
            BlockPos lower = s.pad(2, 1, 2, Blocks.WOOL.green());
            BlockPos upper = s.pad(2, 9, 2, Blocks.WOOL.green());

            UUID playerId = p.getUUID();
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).remove(WarpElevators.STATE_KEY);
            GameModes.state(p).putString("active", "SURVIVAL");
            p.getAbilities().flying = false;
            p.onUpdateAbilities();
            WarpElevators.RUNTIME.remove(playerId);

            s.placeOnPad(j, lower, 15.0F, -5.0F);
            var commands = s.server.getCommands();

            // Verify command fallback UP, status, and DOWN.
            commands.performPrefixedCommand(p.createCommandSourceStack(), "elevator up");
            j.drain();
            s.assertNear(p, upper, "/elevator up moves player to upper pad");

            commands.performPrefixedCommand(p.createCommandSourceStack(), "elevator status");

            s.later(WarpElevators.COOLDOWN_TICKS + 1, () -> {
                commands.performPrefixedCommand(p.createCommandSourceStack(), "elevator down");
                j.drain();
                s.assertNear(p, lower, "/elevator down moves player back to lower pad");

                // Verify /elevator off disables both command and auto-trigger, and persists across reconnect.
                commands.performPrefixedCommand(p.createCommandSourceStack(), "elevator off");
                CompoundTag saved = GameModes.state(p).getCompoundOrEmpty(WarpElevators.STATE_KEY);
                c.assertTrue(saved.getIntOr("format", -1) == 1, "warp_elevators_v1 format is 1");
                c.assertTrue(!saved.getBooleanOr(WarpElevators.TOGGLE_ENABLED, true), "warp_elevators_v1 enabled is false");

                s.later(WarpElevators.COOLDOWN_TICKS + 1, () -> {
                    c.assertTrue(WarpElevators.commandWarp(p, 1) == 0, "/elevator up refused when OFF");
                    s.sendInput(p, JUMP_INPUT);
                    s.later(1, () -> {
                        j.drain();
                        s.assertNear(p, lower, "Jump trigger refused when OFF");

                        // Reconnect and verify disconnect cleanup + persisted OFF setting.
                        s.reconnect(j, next -> {
                            c.assertTrue(!WarpElevators.isEnabled(next.player), "OFF state persisted across native reconnect");
                            ServerPlayer np = next.player;
                            np.setGameMode(GameType.SURVIVAL);
                            GameModes.state(np).putString("active", "SURVIVAL");
                            np.getAbilities().flying = false;
                            np.onUpdateAbilities();
                            s.placeOnPad(next, lower, 0.0F, 0.0F);

                            // Re-enable and verify format preservation on unknown future format.
                            commands.performPrefixedCommand(np.createCommandSourceStack(), "elevator on");
                            c.assertTrue(WarpElevators.isEnabled(np), "/elevator on re-enables elevators");

                            CompoundTag future = new CompoundTag();
                            future.putInt("format", 99);
                            future.putString("future_flag", "keep_me");
                            GameModes.state(np).put(WarpElevators.STATE_KEY, future);
                            c.assertTrue(!WarpElevators.writable(np), "Future format is read-only");
                            c.assertTrue(!WarpElevators.isEnabled(np), "Future format fails closed");
                            c.assertTrue(WarpElevators.setEnabled(np, false) == 0, "setEnabled refuses to overwrite future format");
                            CompoundTag preserved = GameModes.state(np).getCompoundOrEmpty(WarpElevators.STATE_KEY);
                            c.assertTrue(preserved.getIntOr("format", -1) == 99, "Future format integer preserved");
                            c.assertTrue("keep_me".equals(preserved.getStringOr("future_flag", "")), "Future format payload preserved");

                            // Restore valid v1 enabled state for eligibility guards.
                            CompoundTag valid = new CompoundTag();
                            valid.putInt("format", 1);
                            valid.putBoolean(WarpElevators.TOGGLE_ENABLED, true);
                            GameModes.state(np).put(WarpElevators.STATE_KEY, valid);

                            // Adventure mode guard.
                            np.setGameMode(GameType.ADVENTURE);
                            c.assertTrue(!WarpElevators.eligible(np) && WarpElevators.commandWarp(np, 1) == 0, "Adventure mode refused");
                            np.setGameMode(GameType.SURVIVAL);

                            // Wrong Infinity mode guard.
                            GameModes.state(np).putString("active", "CREATIVE");
                            c.assertTrue(!WarpElevators.eligible(np) && WarpElevators.commandWarp(np, 1) == 0, "Wrong mode refused");
                            GameModes.state(np).putString("active", "SURVIVAL");

                            // Flying guard.
                            np.getAbilities().flying = true;
                            c.assertTrue(!WarpElevators.eligible(np) && WarpElevators.commandWarp(np, 1) == 0, "Flying refused");
                            np.getAbilities().flying = false;

                            // Vehicle guard.
                            Minecart cart = s.track(new Minecart(EntityTypes.MINECART, s.level));
                            cart.setPos(lower.getX() + 0.5, lower.getY() + 1.0, lower.getZ() + 0.5);
                            s.level.addFreshEntity(cart);
                            c.assertTrue(np.startRiding(cart, true, false), "Mounted player in minecart");
                            c.assertTrue(!WarpElevators.eligible(np) && WarpElevators.commandWarp(np, 1) == 0, "Riding vehicle refused");
                            np.stopRiding();
                            cart.discard();

                            // Stale/detached player guard.
                            ServerPlayer stale = new ServerPlayer(s.server, s.level, np.getGameProfile(), np.clientInformation());
                            c.assertTrue(!WarpElevators.isCurrentPlayer(stale) && WarpElevators.commandWarp(stale, 1) == 0, "Stale player refused");

                            // Disconnect removes player from RUNTIME.
                            next.close();
                            c.assertTrue(!WarpElevators.RUNTIME.containsKey(playerId), "Disconnect cleans up RUNTIME entry");
                            s.succeed();
                        });
                    });
                });
            });
        });
    }
}
