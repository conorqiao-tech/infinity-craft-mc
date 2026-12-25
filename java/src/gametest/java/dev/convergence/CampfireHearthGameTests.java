package dev.convergence;

import com.mojang.authlib.GameProfile;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Native connected-session verification for CampfireHearth real tick comfort, mode-isolated
 * persistence, combat locks, cooking safety, spatial guards, commands, and sanitization.
 */
public class CampfireHearthGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final int RESTORE = QUIET | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;
    private static long ticketSequence = 4100L;

    private record CmdOutcome(int result, List<String> chat, List<String> overlay) {}

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final TicketType ticket = new TicketType(
            ++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
        );
        private final List<ChunkPos> leasedChunks = new ArrayList<>();
        private final Map<BlockPos, BlockState> savedBlocks = new LinkedHashMap<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            Set<ChunkPos> unique = new HashSet<>();
            for (int x = 0; x <= 14; x += 4) {
                for (int z = -2; z <= 6; z += 4) {
                    BlockPos pos = c.absolutePos(new BlockPos(x, 2, z));
                    unique.add(new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4));
                }
            }
            for (ChunkPos chunk : unique) {
                level.getChunkSource().addTicketWithRadius(ticket, chunk, 1);
                leasedChunks.add(chunk);
            }
        }

        @Override
        void start() {
            clearArena();
            body.accept(this);
        }

        void ensureNormalDifficulty() {
            Difficulty previous = level.getDifficulty();
            onClose(() -> server.setDifficulty(previous, true));
            if (previous != Difficulty.NORMAL) {
                server.setDifficulty(Difficulty.NORMAL, true);
            }
        }

        void saveWorldClock() {
            var optClock = level.dimensionTypeRegistration().value().defaultClock();
            if (optClock.isPresent()) {
                var clock = optClock.get();
                long previousTicks = server.clockManager().getInstance(clock).totalTicks();
                onClose(() -> server.clockManager().setTotalTicks(clock, previousTicks));
            }
        }

        void clearArena() {
            for (int x = 0; x <= 14; x++) {
                for (int z = -1; z <= 6; z++) {
                    set(x, 1, z, Blocks.STONE.defaultBlockState());
                    for (int y = 2; y <= 5; y++) {
                        set(x, y, z, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            savedBlocks.computeIfAbsent(pos, level::getBlockState);
            level.setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        BlockPos setCampfire(int x, int y, int z, Block block, boolean lit, boolean waterlogged) {
            BlockState state = block.defaultBlockState()
                .setValue(CampfireBlock.LIT, lit)
                .setValue(CampfireBlock.WATERLOGGED, waterlogged);
            return set(x, y, z, state);
        }

        void buildWall(int x) {
            for (int y = 1; y <= 4; y++) {
                for (int z = 0; z <= 5; z++) {
                    set(x, y, z, Blocks.STONE.defaultBlockState());
                }
            }
        }

        void removeWall(int x) {
            for (int y = 2; y <= 4; y++) {
                for (int z = 0; z <= 5; z++) {
                    set(x, y, z, Blocks.AIR.defaultBlockState());
                }
            }
        }

        Joined joinSurvivor(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            UUID id = p.getUUID();
            onClose(() -> CampfireHearth.clearTransientState(id));
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.removeEffect(MobEffects.REGENERATION);
            p.setHealth(12.0F);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);
            CampfireHearth.clearTransientState(id);
            return joined;
        }

        Zombie spawnZombie(double x, double y, double z) {
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            Zombie zombie = EntityTypes.ZOMBIE.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(zombie != null, "Zombie created for combat-lock test");
            zombie.setNoAi(true);
            zombie.setNoGravity(true);
            zombie.setPos(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
            c.assertTrue(level.addFreshEntity(zombie), "Zombie added to test level");
            spawned.add(zombie);
            return zombie;
        }

        ArmorStand spawnArmorStand(double x, double y, double z) {
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            ArmorStand stand = EntityTypes.ARMOR_STAND.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(stand != null, "ArmorStand created for combat-lock test");
            stand.setNoGravity(true);
            stand.setPos(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
            c.assertTrue(level.addFreshEntity(stand), "ArmorStand added to test level");
            spawned.add(stand);
            return stand;
        }

        Pig spawnPig(Vec3 at) {
            Pig pig = EntityTypes.PIG.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(pig != null, "Pig created for passenger guard test");
            pig.setNoAi(true);
            pig.setNoGravity(true);
            pig.setPos(at.x, at.y, at.z);
            c.assertTrue(level.addFreshEntity(pig), "Pig added to test level");
            spawned.add(pig);
            return pig;
        }

        Wolf spawnWolf(double x, double y, double z) {
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            Wolf wolf = EntityTypes.WOLF.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(wolf != null, "Wolf created for owned-pet combat-lock exclusion test");
            wolf.setNoAi(true);
            wolf.setNoGravity(true);
            wolf.setPos(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
            c.assertTrue(level.addFreshEntity(wolf), "Wolf added to test level");
            spawned.add(wolf);
            return wolf;
        }

        AABB arenaBox() {
            return new AABB(
                Vec3.atCenterOf(c.absolutePos(new BlockPos(-2, -1, -2))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(16, 8, 8)))
            );
        }

        Set<UUID> entityIdsInArena() {
            Set<UUID> ids = new LinkedHashSet<>();
            for (Entity entity : level.getEntities((Entity) null, arenaBox(), e -> true)) {
                ids.add(entity.getUUID());
            }
            return ids;
        }

        CmdOutcome runPlayerCmd(Joined joined, String command) {
            joined.drain();
            int[] code = {0};
            var src = joined.player.createCommandSourceStack().withCallback((ok, val) -> code[0] = val);
            server.getCommands().performPrefixedCommand(src, command);
            List<String> chat = new ArrayList<>();
            List<String> overlay = new ArrayList<>();
            for (Packet<?> packet : joined.wire.drain()) {
                collectSystemMessages(packet, chat, overlay);
            }
            return new CmdOutcome(code[0], chat, overlay);
        }

        void runServerCmd(String command) {
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
        }

        void onClose(Runnable action) {
            undo.add(action);
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        void clearSpawned() {
            for (Entity entity : spawned) {
                if (!entity.isRemoved()) entity.discard();
            }
            spawned.clear();
        }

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
                clearSpawned();
                var entries = new ArrayList<>(savedBlocks.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    level.setBlock(entries.get(i).getKey(), entries.get(i).getValue(), RESTORE);
                }
            } finally {
                for (ChunkPos chunk : leasedChunks) {
                    try {
                        level.getChunkSource().removeTicketWithRadius(ticket, chunk, 1);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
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

    private static void collectSystemMessages(Packet<?> packet, List<String> chat, List<String> overlay) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectSystemMessages(sub, chat, overlay));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            if (system.overlay()) {
                overlay.add(system.content().getString());
            } else {
                chat.add(system.content().getString());
            }
        }
    }

    private static int countEffectPackets(Packet<?> packet) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            int total = 0;
            for (Packet<?> sub : bundle.subPackets()) {
                total += countEffectPackets(sub);
            }
            return total;
        }
        return (packet instanceof ClientboundLevelParticlesPacket || packet instanceof ClientboundSoundPacket) ? 1 : 0;
    }

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    private static ServerPlayer reloadFromDisk(ServerPlayer source) {
        try {
            var file = GameModes.savedPlayerFile(source.level().getServer(), source.getUUID());
            CompoundTag disk = NbtIo.readCompressed(file, NbtAccounter.create(64L * 1024L * 1024L));
            ServerPlayer fresh = new ServerPlayer(
                source.level().getServer(),
                source.level(),
                new GameProfile(UUID.randomUUID(), NativeSessionFixture.nativeProfileName("hr-disk-read")),
                source.clientInformation()
            );
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, source.registryAccess(), disk));
            return fresh;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to reload player data from disk", e);
        }
    }

    private static void assertRegenComfort(GameTestHelper c, ServerPlayer p, String label) {
        MobEffectInstance regen = p.getEffect(MobEffects.REGENERATION);
        c.assertTrue(regen != null, label + " granted Regeneration");
        c.assertValueEqual(regen.getAmplifier(), CampfireHearth.BUFF_AMPLIFIER, label + " amplifier is I (0)");
        c.assertTrue(regen.getDuration() > 0 && regen.getDuration() <= CampfireHearth.BUFF_DURATION_TICKS,
            label + " duration bounded <= " + CampfireHearth.BUFF_DURATION_TICKS + ", got " + regen.getDuration());
    }

    private static void assertNoBrokenSurrogates(GameTestHelper c, String text, String label) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                c.assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)),
                    label + " must not contain unpaired high surrogate at index " + i);
                i++;
            } else {
                c.assertFalse(Character.isLowSurrogate(ch),
                    label + " must not contain unpaired low surrogate at index " + i);
            }
        }
    }

    @GameTest(maxTicks = 1200)
    public void litCampfireSoulCampfireRealTickZeroOrphansAndNonDowngrade(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            ServerPlayer p1 = s.joinSurvivor("hr-lit", 2).player;
            BlockPos campfire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            Set<UUID> entitiesBefore = s.entityIdsInArena();

            // Primary trigger MUST come from real END_SERVER_TICK, not calling tickPlayer directly.
            s.await("real END_SERVER_TICK comfort from lit campfire", CampfireHearth.TICK_INTERVAL + 20,
                () -> p1.hasEffect(MobEffects.REGENERATION),
                () -> {
                    assertRegenComfort(c, p1, "Lit campfire");
                    c.assertTrue(CampfireHearth.remainingCooldownTicks(p1) > 0L,
                        "Real tick comfort started cooldown");
                    c.assertValueEqual(s.entityIdsInArena(), entitiesBefore,
                        "Comfort spawned zero orphan entities in arena");

                    // Lit SOUL_CAMPFIRE also grants comfort via real END_SERVER_TICK.
                    s.level.setBlock(campfire, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    s.setCampfire(10, 2, 2, Blocks.SOUL_CAMPFIRE, true, false);
                    ServerPlayer p2 = s.joinSurvivor("hr-soul", 12).player;
                    Set<UUID> entitiesBeforeSoul = s.entityIdsInArena();

                    s.await("real END_SERVER_TICK comfort from lit soul campfire", CampfireHearth.TICK_INTERVAL + 20,
                        () -> p2.hasEffect(MobEffects.REGENERATION),
                        () -> {
                            assertRegenComfort(c, p2, "Lit soul campfire");
                            c.assertValueEqual(s.entityIdsInArena(), entitiesBeforeSoul,
                                "Soul campfire comfort spawned zero orphan entities");

                            // Unlit campfire must NOT grant comfort (zero NBT / zero cooldown / zero effect).
                            ServerPlayer p3 = s.joinSurvivor("hr-guard", 2).player;
                            BlockPos unlit = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, false, false);
                            c.assertTrue(CampfireHearth.findNearbyLitCampfire(p3) == null,
                                "Unlit campfire ignored");
                            c.assertFalse(CampfireHearth.tickPlayer(p3), "Unlit campfire grants no comfort");
                            c.assertFalse(GameModes.state(p3).contains(CampfireHearth.STATE_KEY),
                                "Unlit campfire refusal wrote zero NBT");

                            // Forced waterlogged + lit campfire must NOT grant comfort.
                            s.level.setBlock(unlit, Blocks.CAMPFIRE.defaultBlockState()
                                .setValue(CampfireBlock.LIT, true)
                                .setValue(CampfireBlock.WATERLOGGED, true), Block.UPDATE_CLIENTS);
                            c.assertFalse(CampfireHearth.isLitCampfire(s.level.getBlockState(unlit)),
                                "Waterlogged lit campfire rejected by isLitCampfire");
                            c.assertTrue(CampfireHearth.findNearbyLitCampfire(p3) == null,
                                "Waterlogged lit campfire ignored");
                            c.assertFalse(CampfireHearth.tickPlayer(p3),
                                "Waterlogged lit campfire grants no comfort");
                            c.assertFalse(GameModes.state(p3).contains(CampfireHearth.STATE_KEY),
                                "Waterlogged campfire refusal wrote zero NBT");

                            // Solid stone wall blocks LOS comfort on real tick.
                            s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
                            s.buildWall(3);
                            c.assertTrue(CampfireHearth.findNearbyLitCampfire(p3) == null,
                                "Stone wall blocks campfire LOS");
                            s.later(CampfireHearth.TICK_INTERVAL + 5, () -> {
                                c.assertFalse(p3.hasEffect(MobEffects.REGENERATION),
                                    "Stone wall blocked comfort on real END_SERVER_TICK");
                                c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p3), 0L,
                                    "Blocked LOS did not consume cooldown");
                                c.assertFalse(GameModes.state(p3).contains(CampfireHearth.STATE_KEY),
                                    "Blocked LOS refusal wrote zero NBT");

                                // Non-downgrade: stronger (Regen II), longer (400t), and equal (120t).
                                s.removeWall(3);
                                p3.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 100, 1));
                                c.assertTrue(CampfireHearth.hasStrongerOrLongerRegen(p3),
                                    "Regeneration II detected as stronger");
                                c.assertFalse(CampfireHearth.tickPlayer(p3),
                                    "Stronger Regeneration II not overwritten");
                                MobEffectInstance stillStrong = p3.getEffect(MobEffects.REGENERATION);
                                c.assertValueEqual(stillStrong.getAmplifier(), 1, "Regeneration II preserved");
                                c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p3), 0L,
                                    "Skipping stronger Regen II did not consume cooldown");
                                c.assertFalse(GameModes.state(p3).contains(CampfireHearth.STATE_KEY),
                                    "Skipping stronger Regen II wrote zero NBT");

                                p3.removeEffect(MobEffects.REGENERATION);
                                p3.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 400, 0));
                                c.assertTrue(CampfireHearth.hasStrongerOrLongerRegen(p3),
                                    "Longer Regeneration I (400t) detected");
                                c.assertFalse(CampfireHearth.tickPlayer(p3),
                                    "Longer Regeneration I not shortened");
                                c.assertTrue(p3.getEffect(MobEffects.REGENERATION).getDuration() > 300,
                                    "Longer Regeneration I duration preserved");
                                c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p3), 0L,
                                    "Skipping longer Regen I did not consume cooldown");
                                c.assertFalse(GameModes.state(p3).contains(CampfireHearth.STATE_KEY),
                                    "Skipping longer Regen I wrote zero NBT");

                                p3.removeEffect(MobEffects.REGENERATION);
                                p3.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 40, 0));
                                c.assertFalse(CampfireHearth.hasStrongerOrLongerRegen(p3),
                                    "Shorter Regeneration I (40t) may be refreshed");
                                c.assertTrue(CampfireHearth.tickPlayer(p3),
                                    "Shorter Regeneration I refreshed by campfire");
                                c.assertTrue(p3.getEffect(MobEffects.REGENERATION).getDuration() > 80,
                                    "Refreshed Regeneration I has full comfort duration");
                                c.assertTrue(CampfireHearth.remainingCooldownTicks(p3) > 0L,
                                    "Applied refresh consumed cooldown");
                                s.succeed();
                            });
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void cooldownRelogPersistenceModeIsolationTimeSetAndOverflow(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            s.saveWorldClock();
            var j1 = s.joinSurvivor("hr-cd", 2);
            ServerPlayer p1 = j1.player;
            s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);

            s.await("real END_SERVER_TICK triggers comfort and saves cooldown", CampfireHearth.TICK_INTERVAL + 20,
                () -> p1.hasEffect(MobEffects.REGENERATION),
                () -> {
                    long beforeTimeSet = CampfireHearth.remainingCooldownTicks(p1);
                    c.assertTrue(beforeTimeSet > 0L, "Cooldown active after comfort");

                    // Verify save-before-buff persisted directly to disk without extra test save().
                    ServerPlayer disk = reloadFromDisk(p1);
                    CompoundTag saved = GameModes.state(disk).getCompoundOrEmpty(CampfireHearth.STATE_KEY);
                    c.assertTrue(saved.get(CampfireHearth.FIELD_FORMAT) instanceof IntTag fmt
                        && fmt.value() == CampfireHearth.FORMAT_VERSION, "Persisted format is IntTag(1)");
                    c.assertTrue(CampfireHearth.isEnabled(disk, GameModes.Mode.SURVIVAL),
                        "Default-enabled SURVIVAL remains enabled on disk");
                    c.assertTrue(saved.get(CampfireHearth.FIELD_COOLDOWNS) instanceof CompoundTag,
                        "Persisted cooldowns is CompoundTag");
                    CompoundTag cdMap = (CompoundTag) saved.get(CampfireHearth.FIELD_COOLDOWNS);
                    c.assertTrue(cdMap.get(GameModes.Mode.SURVIVAL.name()) instanceof LongTag lt
                        && lt.value() > CampfireHearth.monotonicTick(p1),
                        "SURVIVAL cooldown persisted as future LongTag");

                    // /time set 0 and /time set 240000 mutate the world clock, NOT overworld gameTime/cooldown.
                    var optClock = s.level.dimensionTypeRegistration().value().defaultClock();
                    long gameTimeBefore = s.server.overworld().getGameTime();
                    s.runServerCmd("time set 0");
                    optClock.ifPresent(clock -> c.assertValueEqual(
                        s.server.clockManager().getInstance(clock).totalTicks(), 0L,
                        "/time set 0 actually mutated world clock to 0"));
                    c.assertTrue(s.server.overworld().getGameTime() >= gameTimeBefore,
                        "/time set 0 did not rewind overworld getGameTime()");
                    long afterTime0 = CampfireHearth.remainingCooldownTicks(p1);
                    c.assertTrue(afterTime0 > 0L && afterTime0 <= beforeTimeSet,
                        "/time set 0 did not reset or extend cooldown");
                    c.assertFalse(CampfireHearth.canReceiveComfort(p1),
                        "/time set 0 did not re-enable comfort");
                    s.runServerCmd("time set 240000");
                    optClock.ifPresent(clock -> c.assertValueEqual(
                        s.server.clockManager().getInstance(clock).totalTicks(), 240000L,
                        "/time set 240000 actually mutated world clock to 240000"));
                    c.assertTrue(s.server.overworld().getGameTime() >= gameTimeBefore,
                        "/time set 240000 did not rewind overworld getGameTime()");
                    long afterTime240k = CampfireHearth.remainingCooldownTicks(p1);
                    c.assertTrue(afterTime240k > 0L && afterTime240k <= afterTime0,
                        "/time set 240000 did not reset or extend cooldown");
                    c.assertFalse(CampfireHearth.tickPlayer(p1),
                        "/time set 240000 did not allow comfort re-trigger");

                    // Alternating between two lit campfires MUST NOT bypass cooldown.
                    BlockPos campfireB = s.setCampfire(10, 2, 2, Blocks.CAMPFIRE, true, false);
                    BlockPos posB = c.absolutePos(new BlockPos(12, 2, 2));
                    p1.removeEffect(MobEffects.REGENERATION);
                    p1.connection.teleport(posB.getX() + 0.5, posB.getY(), posB.getZ() + 0.5, 0.0F, 0.0F);
                    c.assertValueEqual(CampfireHearth.findNearbyLitCampfire(p1), campfireB,
                        "Moved player stands next to second lit campfire B");
                    c.assertTrue(CampfireHearth.remainingCooldownTicks(p1) > 0L,
                        "Cooldown persists after moving to second campfire B");
                    c.assertFalse(CampfireHearth.canReceiveComfort(p1),
                        "Switching campfires cannot bypass cooldown");
                    c.assertFalse(CampfireHearth.tickPlayer(p1),
                        "tickPlayer blocks comfort at second campfire B during cooldown");

                    // Real disconnect + simulated server-restart transient wipe + disk reload + reconnect.
                    UUID p1Id = p1.getUUID();
                    s.reconnect(j1, reloaded -> {
                        CampfireHearth.clearTransientState(p1Id);
                        ServerPlayer rp1 = reloaded.player;
                        rp1.setGameMode(GameType.SURVIVAL);
                        rp1.setHealth(12.0F);
                        c.assertValueEqual(CampfireHearth.findNearbyLitCampfire(rp1), campfireB,
                            "Reconnected player remains next to lit campfire B");
                        c.assertTrue(CampfireHearth.remainingCooldownTicks(rp1) > 0L,
                            "Cooldown persisted across disconnect/restart/reconnect from NBT");
                        c.assertFalse(CampfireHearth.canReceiveComfort(rp1),
                            "Comfort blocked after reconnect while cooldown active");
                        c.assertFalse(CampfireHearth.tickPlayer(rp1),
                            "tickPlayer blocked after reconnect while cooldown active");

                        s.later(CampfireHearth.TICK_INTERVAL + 5, () -> {
                            c.assertFalse(rp1.hasEffect(MobEffects.REGENERATION),
                                "Real tick did not bypass cooldown after reconnect at campfire B");

                            // Mode-keyed isolation: active HARDCORE cooldown does NOT block SURVIVAL.
                            ServerPlayer p2 = s.joinSurvivor("hr-iso", 2).player;
                            long hcUntil = CampfireHearth.monotonicTick(p2) + 900L;
                            CompoundTag isoState = new CompoundTag();
                            isoState.putInt(CampfireHearth.FIELD_FORMAT, CampfireHearth.FORMAT_VERSION);
                            isoState.putByte(CampfireHearth.FIELD_ENABLED, (byte) 1);
                            CompoundTag isoCds = new CompoundTag();
                            isoCds.putLong(GameModes.Mode.HARDCORE.name(), hcUntil);
                            isoState.put(CampfireHearth.FIELD_COOLDOWNS, isoCds);
                            GameModes.state(p2).put(CampfireHearth.STATE_KEY, isoState);

                            c.assertTrue(CampfireHearth.remainingCooldownTicks(p2, GameModes.Mode.HARDCORE) > 0L,
                                "HARDCORE cooldown is active");
                            c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p2, GameModes.Mode.SURVIVAL), 0L,
                                "SURVIVAL cooldown unaffected by HARDCORE cooldown");
                            c.assertTrue(CampfireHearth.canReceiveComfort(p2),
                                "SURVIVAL player with only HARDCORE cooldown can receive comfort");
                            c.assertTrue(CampfireHearth.tickPlayer(p2),
                                "SURVIVAL comfort triggers despite HARDCORE cooldown");
                            c.assertValueEqual(
                                CampfireHearth.cooldownUntil(p2, GameModes.Mode.HARDCORE),
                                hcUntil,
                                "HARDCORE cooldown preserved untouched after SURVIVAL comfort"
                            );

                            // Overflow-safe saturatingAdd, exact unclamped remainingCooldownTicks, and formatDuration.
                            c.assertValueEqual(
                                CampfireHearth.saturatingAdd(Long.MAX_VALUE - 5L, CampfireHearth.COOLDOWN_TICKS),
                                Long.MAX_VALUE,
                                "saturatingAdd clamps positive overflow to Long.MAX_VALUE"
                            );
                            c.assertValueEqual(
                                CampfireHearth.saturatingAdd(Long.MIN_VALUE + 5L, -100L),
                                Long.MIN_VALUE,
                                "saturatingAdd clamps negative overflow to Long.MIN_VALUE"
                            );
                            GameModes.state(p2).getCompoundOrEmpty(CampfireHearth.STATE_KEY)
                                .getCompoundOrEmpty(CampfireHearth.FIELD_COOLDOWNS)
                                .putLong(GameModes.Mode.SURVIVAL.name(), Long.MAX_VALUE);
                            long expectedUnclamped = Long.MAX_VALUE - CampfireHearth.monotonicTick(p2);
                            long observedUnclamped = CampfireHearth.remainingCooldownTicks(p2, GameModes.Mode.SURVIVAL);
                            c.assertValueEqual(observedUnclamped, expectedUnclamped,
                                "Far-future cooldown reports exact remaining ticks (not silently masked as 1200)");
                            c.assertTrue(observedUnclamped > CampfireHearth.COOLDOWN_TICKS,
                                "Far-future cooldown exceeds normal 1200-tick cooldown");
                            c.assertValueEqual(CampfireHearth.formatDuration(1200L), "60s", "1200t formats as 60s");
                            c.assertValueEqual(CampfireHearth.formatDuration(2400L), "2m", "2400t formats as 2m");
                            c.assertValueEqual(CampfireHearth.formatDuration(2500L), "2m 5s", "2500t formats as 2m 5s");
                            c.assertValueEqual(CampfireHearth.formatDuration(72600L), "1h", "72600t formats as 1h");
                            c.assertValueEqual(CampfireHearth.formatDuration(73200L), "1h 1m", "73200t formats as 1h 1m");
                            c.assertValueEqual(CampfireHearth.formatDuration(Long.MAX_VALUE), ">99h",
                                "Long.MAX_VALUE formats overflow-safely as >99h");
                            s.succeed();
                        });
                    });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void combatLockTakingDealingRelogAndEntityExclusions(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            Zombie zombie = s.spawnZombie(6.5, 2.0, 2.5);

            // Victim takes real mob damage -> combat-locked across relog.
            var jVictim = s.joinSurvivor("hr-vic", 2);
            ServerPlayer victim = jVictim.player;
            victim.setPermanentlyInvulnerable(false);
            boolean victimHit = victim.hurtServer(s.level, s.level.damageSources().mobAttack(zombie), 2.0F);
            c.assertTrue(victimHit, "Victim took real mob damage");
            c.assertTrue(CampfireHearth.isCombatLocked(victim), "Victim is combat-locked after taking damage");
            c.assertTrue(CampfireHearth.remainingCombatLockTicks(victim) > 0L,
                "Victim remaining combat lock is positive");
            c.assertFalse(CampfireHearth.canReceiveComfort(victim), "Combat lock blocks comfort");
            c.assertFalse(CampfireHearth.tickPlayer(victim), "tickPlayer blocked while combat-locked");

            s.later(CampfireHearth.TICK_INTERVAL + 5, () -> {
                c.assertFalse(victim.hasEffect(MobEffects.REGENERATION),
                    "Real tick blocked comfort while combat-locked");

                s.reconnect(jVictim, reloaded -> {
                    ServerPlayer rv = reloaded.player;
                    rv.setGameMode(GameType.SURVIVAL);
                    rv.setHealth(12.0F);
                    c.assertTrue(CampfireHearth.isCombatLocked(rv),
                        "Combat lock persists across disconnect/reconnect");
                    c.assertFalse(CampfireHearth.canReceiveComfort(rv),
                        "Cannot bypass combat lock by relogging");
                    c.assertFalse(CampfireHearth.tickPlayer(rv),
                        "tickPlayer still blocked after relog during combat lock");

                    // Clearing/expiring combat lock restores comfort eligibility.
                    CampfireHearth.clearTransientState(rv.getUUID());
                    c.assertFalse(CampfireHearth.isCombatLocked(rv), "Combat lock cleared");
                    c.assertTrue(CampfireHearth.tickPlayer(rv), "Comfort granted once combat lock expires");
                    assertRegenComfort(c, rv, "Post-combat-lock comfort");

                    // Attacker deals real damage to a mob -> attacker is combat-locked too.
                    ServerPlayer attacker = s.joinSurvivor("hr-atk", 2).player;
                    boolean dealt = zombie.hurtServer(s.level, s.level.damageSources().playerAttack(attacker), 2.0F);
                    c.assertTrue(dealt, "Attacker dealt real combat damage to zombie");
                    c.assertTrue(CampfireHearth.isCombatLocked(attacker),
                        "Attacker is combat-locked after dealing damage");
                    c.assertFalse(CampfireHearth.canReceiveComfort(attacker),
                        "Attacker combat lock blocks comfort");
                    c.assertFalse(CampfireHearth.tickPlayer(attacker),
                        "Attacker tickPlayer blocked during combat lock");

                    // AttackEntityCallback exclusions: ArmorStand, convergence_friend, infinity_agent do NOT lock.
                    CampfireHearth.clearTransientState(attacker.getUUID());
                    ArmorStand stand = s.spawnArmorStand(5.5, 2.0, 4.0);
                    AttackEntityCallback.EVENT.invoker().interact(
                        attacker, s.level, InteractionHand.MAIN_HAND, stand, null);
                    c.assertFalse(CampfireHearth.isCombatLocked(attacker),
                        "Attacking ArmorStand does not trigger combat lock");

                    Zombie friend = s.spawnZombie(6.5, 2.0, 4.0);
                    friend.addTag("convergence_friend");
                    AttackEntityCallback.EVENT.invoker().interact(
                        attacker, s.level, InteractionHand.MAIN_HAND, friend, null);
                    c.assertFalse(CampfireHearth.isCombatLocked(attacker),
                        "Attacking convergence_friend does not trigger combat lock");

                    Zombie agent = s.spawnZombie(7.5, 2.0, 4.0);
                    agent.addTag("infinity_agent");
                    AttackEntityCallback.EVENT.invoker().interact(
                        attacker, s.level, InteractionHand.MAIN_HAND, agent, null);
                    c.assertFalse(CampfireHearth.isCombatLocked(attacker),
                        "Attacking infinity_agent does not trigger combat lock");

                    // Attacking an ordinary hostile mob via AttackEntityCallback DOES lock.
                    AttackEntityCallback.EVENT.invoker().interact(
                        attacker, s.level, InteractionHand.MAIN_HAND, zombie, null);
                    c.assertTrue(CampfireHearth.isCombatLocked(attacker),
                        "Attacking ordinary Zombie triggers combat lock");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeDifficultyGameTypeAndPlayerStateGuards(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var joined = s.joinSurvivor("hr-state", 2);
            ServerPlayer p = joined.player;
            c.assertTrue(CampfireHearth.canReceiveComfort(p), "Baseline injured Survivor is eligible");

            // Peaceful difficulty guard (restore NORMAL immediately in finally).
            s.server.setDifficulty(Difficulty.PEACEFUL, true);
            try {
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "Peaceful blocks comfort");
                c.assertFalse(CampfireHearth.tickPlayer(p), "Peaceful tickPlayer returns false");
            } finally {
                s.server.setDifficulty(Difficulty.NORMAL, true);
            }

            // GameType guards: CREATIVE, SPECTATOR, ADVENTURE.
            for (GameType blocked : List.of(GameType.CREATIVE, GameType.SPECTATOR, GameType.ADVENTURE)) {
                p.setGameMode(blocked);
                c.assertFalse(CampfireHearth.canReceiveComfort(p), blocked + " blocks comfort");
                c.assertFalse(CampfireHearth.tickPlayer(p), blocked + " tickPlayer returns false");
            }
            p.setGameMode(GameType.SURVIVAL);

            // Mode/world mismatch and invalid mode string (safeMode IllegalStateException handling).
            String prevActive = GameModes.state(p).getStringOr("active", GameModes.Mode.SURVIVAL.name());
            try {
                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "Mode/world mismatch blocks comfort");
                GameModes.state(p).putString("active", "UNKNOWN_MODE");
                c.assertTrue(CampfireHearth.safeMode(p) == null, "safeMode catches invalid mode safely");
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "Invalid mode string fails closed");
                // Wrong-type "active" NBT tag (IntTag instead of StringTag) must fail closed with zero mutations.
                GameModes.state(p).putInt("active", 42);
                c.assertTrue(CampfireHearth.safeMode(p) == null, "safeMode rejects wrong-type active IntTag");
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "Wrong-type active IntTag blocks comfort");
                c.assertValueEqual(s.runPlayerCmd(joined, "hearth rest").result(), 0,
                    "/hearth rest refuses cleanly on wrong-type active IntTag");
                c.assertValueEqual(s.runPlayerCmd(joined, "hearth off").result(), 0,
                    "/hearth off refuses cleanly on wrong-type active IntTag");
                c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                    "Wrong-type active IntTag caused zero STATE_KEY mutations");
                c.assertTrue(GameModes.state(p).get("active") instanceof IntTag activeInt
                    && activeInt.value() == 42,
                    "Wrong-type active IntTag preserved untouched on refusal");
            } finally {
                GameModes.state(p).putString("active", prevActive);
            }

            // On-fire guard.
            p.igniteForTicks(40);
            c.assertTrue(p.isOnFire(), "Player is on fire for guard check");
            c.assertFalse(CampfireHearth.canReceiveComfort(p), "Burning player blocked");
            p.clearFire();

            // Passenger guard.
            Pig pig = s.spawnPig(p.position());
            c.assertTrue(p.startRiding(pig, true, false), "Player mounted on Pig");
            c.assertTrue(p.isPassenger(), "Player reports isPassenger");
            c.assertFalse(CampfireHearth.canReceiveComfort(p), "Passenger player blocked");
            p.stopRiding();
            pig.discard();

            // Full-health guard.
            p.setHealth(p.getMaxHealth());
            c.assertFalse(CampfireHearth.canReceiveComfort(p), "Full-health player blocked");
            p.setHealth(12.0F);

            // Open screen guard.
            SimpleContainer box = new SimpleContainer(27);
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, box),
                Component.literal("Guard Box")
            ));
            c.assertFalse(CampfireHearth.canReceiveComfort(p), "Open menu blocks comfort");
            p.closeContainer();

            // ServerMenu.allowed transition guard.
            UUID id = p.getUUID();
            GameModes.TRANSITIONS.add(id);
            try {
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "Transitioning player blocked");
            } finally {
                GameModes.TRANSITIONS.remove(id);
            }

            // Universal refusal check: none of the preceding refused guards wrote NBT or added Regen.
            c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                "State/mode/difficulty guards wrote zero NBT");
            c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                "State/mode/difficulty guards applied zero Regeneration");

            // Underwater guard: remove campfire while fluid state settles to prevent tick-0 race.
            BlockPos savedCampfire = c.absolutePos(new BlockPos(4, 2, 2));
            s.level.setBlock(savedCampfire, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int y = 2; y <= 4; y++) {
                        s.set(2 + dx, y, 2 + dz, Blocks.WATER.defaultBlockState());
                    }
                }
            }
            s.later(3, () -> {
                s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
                c.assertTrue(p.isUnderWater(), "Player is underwater for guard check");
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "Underwater player blocked");
                c.assertFalse(CampfireHearth.tickPlayer(p), "Underwater tickPlayer returns false");
                c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                    "Underwater refusal wrote zero NBT");
                c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                    "Underwater refusal granted zero Regeneration");

                // Stale / disconnected player guard.
                ServerPlayer stale = p;
                joined.close();
                c.assertFalse(CampfireHearth.isCurrentPlayer(stale), "Disconnected player fails isCurrentPlayer");
                c.assertFalse(CampfireHearth.canReceiveComfort(stale), "Disconnected player blocked");
                c.assertFalse(CampfireHearth.tickPlayer(stale), "Disconnected tickPlayer returns false");
                c.assertTrue(CampfireHearth.findNearbyLitCampfire(stale) == null,
                    "Disconnected findNearbyLitCampfire returns null");
                c.assertValueEqual(CampfireHearth.setEnabled(stale, false), 0,
                    "Disconnected setEnabled returns 0");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void spatialSafetyWorldBorderAndUnloadedChunks(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            BlockPos campfire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var jSpatial = s.joinSurvivor("hr-spatial", 2);
            ServerPlayer p = jSpatial.player;
            c.assertValueEqual(CampfireHearth.findNearbyLitCampfire(p), campfire,
                "In-border lit campfire discovered");

            // Shrink border so player is inside while campfire is outside.
            var border = s.level.getWorldBorder();
            double oldCx = border.getCenterX();
            double oldCz = border.getCenterZ();
            double oldSize = border.getSize();
            try {
                border.setCenter(p.getX() - 1.0, p.getZ());
                border.setSize(4.0);
                c.assertTrue(border.isWithinBounds(p.blockPosition()), "Player remains inside shrunk border");
                c.assertFalse(border.isWithinBounds(campfire), "Campfire lies outside shrunk border");
                c.assertTrue(CampfireHearth.findNearbyLitCampfire(p) == null,
                    "Out-of-border campfire rejected");
                c.assertFalse(CampfireHearth.tickPlayer(p),
                    "Out-of-border campfire grants no comfort");
                c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                    "Out-of-border refusal wrote zero NBT");
                c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                    "Out-of-border refusal granted zero Regeneration");
            } finally {
                border.setCenter(oldCx, oldCz);
                border.setSize(oldSize);
            }
            c.assertValueEqual(CampfireHearth.findNearbyLitCampfire(p), campfire,
                "Campfire discovered again after restoring border");

            // Unloaded chunk safety: zero synchronous chunk loads across scan & LOS checks.
            BlockPos farPos = new BlockPos(campfire.getX() + 16000, campfire.getY(), campfire.getZ() + 16000);
            int farCx = farPos.getX() >> 4;
            int farCz = farPos.getZ() >> 4;
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Far chunk starts unloaded");
            c.assertFalse(CampfireHearth.allChunksLoaded(s.level, p.getEyePosition(), Vec3.atCenterOf(farPos)),
                "allChunksLoaded returns false across unloaded chunk");
            c.assertFalse(CampfireHearth.hasLineOfSight(p, s.level, farPos),
                "hasLineOfSight fails closed for unloaded chunk");
            c.assertFalse(CampfireHearth.isCandidateAllowed(p, s.level, farPos),
                "isCandidateAllowed rejects unloaded chunk without loading");
            CampfireHearth.findNearbyLitCampfire(p);
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Far chunk remained unloaded (zero sync chunk load)");

            // Negative-direction integer-boundary cold-chunk ray (BlockGetter.traverseBlocks t=1.0 trap).
            double boundaryX = (farCx + 1) * 16.0;
            double boundaryZ = farCz * 16.0 + 8.0;
            Vec3 negFrom = new Vec3(boundaryX + 2.0, 64.0, boundaryZ);
            Vec3 negTo = new Vec3(boundaryX, 64.0, boundaryZ);
            c.assertFalse(CampfireHearth.allChunksLoaded(s.level, negFrom, negTo),
                "Negative-direction ray ending on unloaded chunk integer boundary returns false");
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Unloaded chunk stayed unloaded after negative-direction boundary ray");

            // Native packed BlockPos bounds checks.
            c.assertFalse(CampfireHearth.isWithinPackedBounds(new BlockPos(30_000_000, 0, 0)),
                "x = 30_000_000 rejected by isWithinPackedBounds");
            c.assertFalse(CampfireHearth.isWithinPackedBounds(new BlockPos(-30_000_001, 0, 0)),
                "x = -30_000_001 rejected by isWithinPackedBounds");
            c.assertFalse(CampfireHearth.isWithinPackedBounds(new BlockPos(0, 2048, 0)),
                "y = 2048 rejected by isWithinPackedBounds");
            c.assertFalse(CampfireHearth.isWithinPackedBounds(new BlockPos(0, -2049, 0)),
                "y = -2049 rejected by isWithinPackedBounds");
            c.assertFalse(CampfireHearth.isCandidateAllowed(p, s.level, new BlockPos(30_000_000, 64, 0)),
                "isCandidateAllowed rejects out-of-packed-bounds position");

            // Spawn-protection read-only Overworld spawn campfire check for non-OP Survivor.
            c.assertFalse(GameModes.operator(p), "Test player must be non-OP for spawn-protection check");
            LevelData.RespawnData prevRespawn = s.server.getRespawnData();
            BlockState beforeSpawnFire = s.level.getBlockState(campfire);
            try {
                s.server.setRespawnData(LevelData.RespawnData.of(s.level.dimension(), campfire, 0.0F, 0.0F));
                CmdOutcome spawnStatus = s.runPlayerCmd(jSpatial, "hearth status");
                String spawnStatusText = String.join(" ", spawnStatus.chat());
                c.assertTrue(spawnStatusText.contains("campfire") && spawnStatusText.contains("m")
                    && !spawnStatusText.contains("no campfire"),
                    "Non-OP /hearth status near Overworld spawn campfire reports distance, got: " + spawnStatusText);

                CmdOutcome spawnRest = s.runPlayerCmd(jSpatial, "hearth rest");
                c.assertValueEqual(spawnRest.result(), 1,
                    "Non-OP /hearth rest succeeds near Overworld spawn campfire");
                assertRegenComfort(c, p, "Overworld spawn campfire comfort");
                c.assertValueEqual(s.level.getBlockState(campfire), beforeSpawnFire,
                    "Spawn campfire block state remains completely unchanged (read-only)");
            } finally {
                s.server.setRespawnData(prevRespawn);
            }
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void useBlockCallbackCookingSafetyAndHearthRestCommand(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            BlockPos campfire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var j1 = s.joinSurvivor("hr-use", 2);
            ServerPlayer p1 = j1.player;

            // Normal right-click (not sneaking) must PASS so vanilla cooking works.
            p1.setShiftKeyDown(false);
            InteractionResult noSneak = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(noSneak, InteractionResult.PASS,
                "Non-sneak right-click passes through for campfire cooking");

            // Sneak + holding food in main hand must PASS.
            p1.setShiftKeyDown(true);
            p1.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.BEEF, 2));
            InteractionResult mainFood = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(mainFood, InteractionResult.PASS,
                "Sneak + beef in main hand passes through for cooking");

            // Sneak + empty main hand + holding food in offhand must PASS on both hands.
            p1.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p1.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.BEEF, 1));
            InteractionResult offFoodMain = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(offFoodMain, InteractionResult.PASS,
                "Sneak + beef in offhand (MAIN_HAND event) passes through for cooking");
            InteractionResult offFoodOff = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.OFF_HAND, hitAt(campfire));
            c.assertValueEqual(offFoodOff, InteractionResult.PASS,
                "Sneak + beef in offhand (OFF_HAND event) passes through for cooking");
            p1.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);

            // Geyser/dual-hand safety: OFF_HAND with both hands empty must PASS without triggering rest.
            InteractionResult emptyOffHand = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.OFF_HAND, hitAt(campfire));
            c.assertValueEqual(emptyOffHand, InteractionResult.PASS,
                "Sneak + empty hands (OFF_HAND event) returns PASS (no double-trigger)");
            c.assertFalse(GameModes.state(p1).contains(CampfireHearth.STATE_KEY),
                "Refused campfire click checks wrote zero NBT");
            c.assertFalse(p1.hasEffect(MobEffects.REGENERATION),
                "Refused campfire click checks granted zero Regeneration");

            // Unlit campfire returns PASS.
            BlockPos unlit = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, false, false);
            InteractionResult unlitClick = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.MAIN_HAND, hitAt(unlit));
            c.assertValueEqual(unlitClick, InteractionResult.PASS,
                "Sneak + empty hands on unlit campfire returns PASS");

            // Lit campfire behind solid wall returns PASS and sends refusal message.
            s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            s.buildWall(3);
            j1.drain();
            InteractionResult walledClick = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(walledClick, InteractionResult.PASS,
                "Sneak + empty hands behind stone wall returns PASS");
            c.assertFalse(p1.hasEffect(MobEffects.REGENERATION), "Walled click granted no comfort");
            c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p1), 0L,
                "Walled click consumed no cooldown");

            // Sneak + both hands empty on unobstructed lit campfire succeeds.
            s.removeWall(3);
            CampfireHearth.clearTransientState(p1.getUUID());
            InteractionResult restClick = UseBlockCallback.EVENT.invoker().interact(
                p1, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(restClick, InteractionResult.SUCCESS,
                "Sneak + empty hands on lit campfire triggers rest");
            assertRegenComfort(c, p1, "Sneak + empty-hand campfire rest");
            c.assertTrue(CampfireHearth.remainingCooldownTicks(p1) > 0L,
                "Sneak + empty-hand rest started cooldown");

            // /hearth rest provides the Bedrock/command equivalent.
            var j2 = s.joinSurvivor("hr-restcmd", 2);
            ServerPlayer p2 = j2.player;
            CmdOutcome restCmd = s.runPlayerCmd(j2, "hearth rest");
            c.assertValueEqual(restCmd.result(), 1, "/hearth rest succeeds near lit campfire");
            assertRegenComfort(c, p2, "/hearth rest command");
            c.assertTrue(CampfireHearth.remainingCooldownTicks(p2) > 0L,
                "/hearth rest started cooldown");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void commandsSpectatorSilenceRateLimitFutureNbtAndSanitizer(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            var j1 = s.joinSurvivor("hr-cmd", 2);
            ServerPlayer p = j1.player;

            // Command suite (no campfire nearby yet).
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth").result(), 1, "/hearth succeeds");
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth status").result(), 1, "/hearth status succeeds");

            // No-op /hearth on on a fresh player (default ON) skips writing NBT / saving.
            CmdOutcome noopOn = s.runPlayerCmd(j1, "hearth on");
            c.assertValueEqual(noopOn.result(), 1, "No-op /hearth on succeeds on default-ON player");
            c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                "No-op /hearth on skips writing NBT");

            // Idempotent /hearth off and mode-keyed enabled_modes isolation ([P1-02]).
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth off").result(), 1, "/hearth off succeeds");
            c.assertFalse(CampfireHearth.isEnabled(p, GameModes.Mode.SURVIVAL),
                "/hearth off disables SURVIVAL");
            c.assertTrue(CampfireHearth.isEnabled(p, GameModes.Mode.HARDCORE),
                "/hearth off in SURVIVAL leaves HARDCORE enabled");
            c.assertFalse(CampfireHearth.settings(p).enabled(), "/hearth off disables current mode comfort");
            CompoundTag savedOff = GameModes.state(p).getCompoundOrEmpty(CampfireHearth.STATE_KEY);
            c.assertTrue(savedOff.get(CampfireHearth.FIELD_ENABLED_MODES) instanceof CompoundTag emOff
                && emOff.getByteOr(GameModes.Mode.SURVIVAL.name(), (byte) 1) == 0,
                "enabled_modes.SURVIVAL persisted as ByteTag(0)");
            CmdOutcome secondOff = s.runPlayerCmd(j1, "hearth off");
            c.assertValueEqual(secondOff.result(), 1, "Repeated /hearth off is idempotent");
            c.assertFalse(CampfireHearth.settings(p).enabled(), "Still OFF after repeated /hearth off");

            // Legacy Round 1 backward compatibility: {format:1, enabled:0b, cooldowns:{}} -> override per mode.
            CompoundTag legacy = new CompoundTag();
            legacy.putInt(CampfireHearth.FIELD_FORMAT, 1);
            legacy.putByte(CampfireHearth.FIELD_ENABLED, (byte) 0);
            legacy.put(CampfireHearth.FIELD_COOLDOWNS, new CompoundTag());
            GameModes.state(p).put(CampfireHearth.STATE_KEY, legacy);
            c.assertTrue(CampfireHearth.writable(p), "Legacy Round 1 format remains writable");
            c.assertFalse(CampfireHearth.isEnabled(p, GameModes.Mode.SURVIVAL),
                "Legacy enabled=0b disables SURVIVAL");
            c.assertFalse(CampfireHearth.isEnabled(p, GameModes.Mode.HARDCORE),
                "Legacy enabled=0b disables HARDCORE before override");
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth on").result(), 1,
                "/hearth on overrides legacy save via enabled_modes.SURVIVAL");
            c.assertTrue(CampfireHearth.isEnabled(p, GameModes.Mode.SURVIVAL),
                "SURVIVAL enabled after override");
            c.assertFalse(CampfireHearth.isEnabled(p, GameModes.Mode.HARDCORE),
                "HARDCORE retains legacy OFF until toggled in HARDCORE");
            c.assertValueEqual(GameModes.state(p).getCompoundOrEmpty(CampfireHearth.STATE_KEY)
                .getIntOr(CampfireHearth.FIELD_FORMAT, -1), 1, "format stays 1 after legacy override");
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);

            // Open-screen mutation guard ([P1-03]): /hearth on, /hearth off, /hearth toggle refuse while menu open.
            SimpleContainer menuBox = new SimpleContainer(27);
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, menuBox),
                Component.literal("Mutation Guard Box")
            ));
            CampfireHearth.clearTransientState(p.getUUID());
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth off").result(), 0,
                "/hearth off refused while menu is open");
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth on").result(), 0,
                "/hearth on refused while menu is open");
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth toggle").result(), 0,
                "/hearth toggle refused while menu is open");
            c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                "Open-screen mutation refusals wrote zero NBT");
            p.closeContainer();

            // /hearth toggle flips ON -> OFF -> ON.
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth toggle").result(), 1, "/hearth toggle ON->OFF succeeds");
            c.assertFalse(CampfireHearth.settings(p).enabled(), "Toggle turned Campfire Hearth OFF");
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth toggle").result(), 1, "/hearth toggle OFF->ON succeeds");
            c.assertTrue(CampfireHearth.settings(p).enabled(), "Toggle turned Campfire Hearth ON");
            CmdOutcome secondOn = s.runPlayerCmd(j1, "hearth on");
            c.assertValueEqual(secondOn.result(), 1, "Repeated /hearth on is idempotent");
            c.assertTrue(CampfireHearth.settings(p).enabled(), "Still ON after repeated /hearth on");

            // /hearth help distinguishes Campfire Hearth and documents injured-only + 10s combat lock.
            CmdOutcome help = s.runPlayerCmd(j1, "hearth help");
            c.assertValueEqual(help.result(), 1, "/hearth help succeeds");
            String helpText = String.join(" ", help.chat());
            c.assertTrue(helpText.contains("Campfire Hearth")
                && helpText.contains("HearthWindow")
                && helpText.contains("HearthPostcard")
                && helpText.contains("injured")
                && helpText.contains("10s"),
                "/hearth help clarifies Campfire Hearth vs HearthWindow/HearthPostcard, injured-only, and 10s lock");

            // Refusal rate-limiting: 3 rapid /hearth rest calls in same tick emit at most 1 refusal.
            CampfireHearth.clearTransientState(p.getUUID());
            CmdOutcome r1 = s.runPlayerCmd(j1, "hearth rest");
            CmdOutcome r2 = s.runPlayerCmd(j1, "hearth rest");
            CmdOutcome r3 = s.runPlayerCmd(j1, "hearth rest");
            c.assertValueEqual(r1.result(), 0, "First /hearth rest refused far from campfire");
            c.assertValueEqual(r2.result(), 0, "Second /hearth rest refused");
            c.assertValueEqual(r3.result(), 0, "Third /hearth rest refused");
            c.assertValueEqual(r1.chat().size(), 1, "First refusal emits 1 chat message");
            c.assertValueEqual(r1.overlay().size(), 1, "First refusal emits 1 overlay message");
            c.assertValueEqual(r2.chat().size() + r2.overlay().size(), 0,
                "Second rapid refusal suppressed by 20-tick rate limit");
            c.assertValueEqual(r3.chat().size() + r3.overlay().size(), 0,
                "Third rapid refusal suppressed by 20-tick rate limit");

            // Spectator silence across all /hearth subcommands.
            p.setGameMode(GameType.SPECTATOR);
            for (String cmd : List.of("hearth", "hearth status", "hearth rest", "hearth on", "hearth off",
                "hearth toggle", "hearth help")) {
                CmdOutcome out = s.runPlayerCmd(j1, cmd);
                c.assertValueEqual(out.result(), 0, "Spectator /" + cmd + " returns 0");
                c.assertValueEqual(out.chat().size(), 0, "Spectator /" + cmd + " sends zero chat messages");
                c.assertValueEqual(out.overlay().size(), 0, "Spectator /" + cmd + " sends zero overlay messages");
            }
            p.setGameMode(GameType.SURVIVAL);

            // Unknown future format and malformed NBT types fail closed untouched.
            CompoundTag future = new CompoundTag();
            future.putInt(CampfireHearth.FIELD_FORMAT, 99);
            future.putByte("future_flag", (byte) 1);
            future.putString("note", "keep");

            CompoundTag badEnabledType = new CompoundTag();
            badEnabledType.putInt(CampfireHearth.FIELD_FORMAT, 1);
            badEnabledType.putString(CampfireHearth.FIELD_ENABLED, "yes");

            CompoundTag badEnabledByte = new CompoundTag();
            badEnabledByte.putInt(CampfireHearth.FIELD_FORMAT, 1);
            badEnabledByte.putByte(CampfireHearth.FIELD_ENABLED, (byte) 2);

            CompoundTag badCooldownsType = new CompoundTag();
            badCooldownsType.putInt(CampfireHearth.FIELD_FORMAT, 1);
            badCooldownsType.putString(CampfireHearth.FIELD_COOLDOWNS, "not-a-compound");

            CompoundTag badCooldownValue = new CompoundTag();
            badCooldownValue.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedStr = new CompoundTag();
            nestedStr.putString("SURVIVAL", "soon");
            badCooldownValue.put(CampfireHearth.FIELD_COOLDOWNS, nestedStr);

            CompoundTag negCooldown = new CompoundTag();
            negCooldown.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedNeg = new CompoundTag();
            nestedNeg.putLong("SURVIVAL", -5L);
            negCooldown.put(CampfireHearth.FIELD_COOLDOWNS, nestedNeg);

            CompoundTag emptyKeyCooldown = new CompoundTag();
            emptyKeyCooldown.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedEmpty = new CompoundTag();
            nestedEmpty.putLong("", 10L);
            emptyKeyCooldown.put(CampfireHearth.FIELD_COOLDOWNS, nestedEmpty);

            CompoundTag unknownTopKey = new CompoundTag();
            unknownTopKey.putInt(CampfireHearth.FIELD_FORMAT, 1);
            unknownTopKey.putString("unexpected_key", "keep");

            CompoundTag unknownCooldownMode = new CompoundTag();
            unknownCooldownMode.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedFutureCd = new CompoundTag();
            nestedFutureCd.putLong("FUTURE_MODE", 100L);
            unknownCooldownMode.put(CampfireHearth.FIELD_COOLDOWNS, nestedFutureCd);

            CompoundTag badEnabledModesType = new CompoundTag();
            badEnabledModesType.putInt(CampfireHearth.FIELD_FORMAT, 1);
            badEnabledModesType.putString(CampfireHearth.FIELD_ENABLED_MODES, "bad");

            CompoundTag unknownEnabledMode = new CompoundTag();
            unknownEnabledMode.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedFutureEm = new CompoundTag();
            nestedFutureEm.putByte("FUTURE_MODE", (byte) 1);
            unknownEnabledMode.put(CampfireHearth.FIELD_ENABLED_MODES, nestedFutureEm);

            CompoundTag badEnabledModeByte = new CompoundTag();
            badEnabledModeByte.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedBadEmByte = new CompoundTag();
            nestedBadEmByte.putByte("SURVIVAL", (byte) 2);
            badEnabledModeByte.put(CampfireHearth.FIELD_ENABLED_MODES, nestedBadEmByte);

            CompoundTag badEnabledModeStr = new CompoundTag();
            badEnabledModeStr.putInt(CampfireHearth.FIELD_FORMAT, 1);
            CompoundTag nestedBadEmStr = new CompoundTag();
            nestedBadEmStr.putString("SURVIVAL", "yes");
            badEnabledModeStr.put(CampfireHearth.FIELD_ENABLED_MODES, nestedBadEmStr);

            List<Map.Entry<String, Tag>> corruptCases = List.of(
                Map.entry("future format=99", future),
                Map.entry("non-compound StringTag", StringTag.valueOf("legacy")),
                Map.entry("enabled StringTag", badEnabledType),
                Map.entry("enabled ByteTag(2)", badEnabledByte),
                Map.entry("cooldowns StringTag", badCooldownsType),
                Map.entry("cooldowns value StringTag", badCooldownValue),
                Map.entry("cooldowns negative LongTag", negCooldown),
                Map.entry("cooldowns empty key", emptyKeyCooldown),
                Map.entry("unknown top-level key", unknownTopKey),
                Map.entry("cooldowns unknown mode key", unknownCooldownMode),
                Map.entry("enabled_modes StringTag", badEnabledModesType),
                Map.entry("enabled_modes unknown mode key", unknownEnabledMode),
                Map.entry("enabled_modes ByteTag(2)", badEnabledModeByte),
                Map.entry("enabled_modes value StringTag", badEnabledModeStr)
            );
            for (var entry : corruptCases) {
                Tag snapshot = entry.getValue().copy();
                GameModes.state(p).put(CampfireHearth.STATE_KEY, snapshot.copy());
                c.assertFalse(CampfireHearth.writable(p), entry.getKey() + " is not writable");
                c.assertFalse(CampfireHearth.canReceiveComfort(p), entry.getKey() + " fails closed");
                c.assertFalse(CampfireHearth.tickPlayer(p), entry.getKey() + " tickPlayer refuses");
                c.assertValueEqual(CampfireHearth.setEnabled(p, true), 0, entry.getKey() + " setEnabled(true) refuses");
                c.assertValueEqual(CampfireHearth.setEnabled(p, false), 0, entry.getKey() + " setEnabled(false) refuses");
                c.assertValueEqual(CampfireHearth.toggle(p), 0, entry.getKey() + " toggle refuses");
                c.assertValueEqual(CampfireHearth.restCommand(p), 0, entry.getKey() + " restCommand refuses");
                c.assertValueEqual(GameModes.state(p).get(CampfireHearth.STATE_KEY), snapshot,
                    entry.getKey() + " NBT preserved byte-for-byte");
            }

            // Corrupt-NBT refusal throttling ([P1-03]): rapid /hearth on calls emit max 1 refusal.
            CampfireHearth.clearTransientState(p.getUUID());
            GameModes.state(p).put(CampfireHearth.STATE_KEY, future.copy());
            CmdOutcome corrupt1 = s.runPlayerCmd(j1, "hearth on");
            CmdOutcome corrupt2 = s.runPlayerCmd(j1, "hearth on");
            c.assertValueEqual(corrupt1.result(), 0, "First corrupt-NBT /hearth on refused");
            c.assertValueEqual(corrupt2.result(), 0, "Second corrupt-NBT /hearth on refused");
            c.assertValueEqual(corrupt1.chat().size(), 1, "First corrupt refusal emits 1 chat message");
            c.assertValueEqual(corrupt1.overlay().size(), 1, "First corrupt refusal emits 1 overlay message");
            c.assertValueEqual(corrupt2.chat().size() + corrupt2.overlay().size(), 0,
                "Second rapid corrupt refusal suppressed by 20-tick rate limit");
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);

            // Sanitizer & overlay cap checks (including PUA U+E000..U+F8FF and emoji surrogate pairs).
            c.assertValueEqual(CampfireHearth.sanitize(null), "", "sanitize(null) returns empty");
            c.assertValueEqual(CampfireHearth.sanitize(""), "", "sanitize(empty) returns empty");
            c.assertValueEqual(
                CampfireHearth.sanitize("§aHello§lWorld\n\r\u0007\0\u202E\u200B\u2066§"),
                "HelloWorld",
                "sanitize strips §. pairs, stray §, ISO controls, and Character.FORMAT"
            );
            c.assertValueEqual(
                CampfireHearth.sanitize("A\uE000B\uE100C\uF8FFD"),
                "ABCD",
                "sanitize strips Bedrock Private Use Area U+E000..U+F8FF"
            );
            String capped = CampfireHearth.capOverlay("§a" + "\uD83D\uDD25".repeat(140) + "\u202E\uE010");
            c.assertValueEqual(
                capped.codePointCount(0, capped.length()),
                CampfireHearth.MAX_OVERLAY_CODE_POINTS,
                "capOverlay caps at exact 120 Unicode code points"
            );
            assertNoBrokenSurrogates(c, capped, "capOverlay output");
            c.assertTrue(capped.codePoints().noneMatch(cp -> cp == '§'
                || Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || (cp >= 0xE000 && cp <= 0xF8FF)),
                "capOverlay output contains zero §, ISO control, FORMAT, or PUA code points");

            // After rate-limit window (21 ticks), refusal fires again; /hearth off persists across relog.
            s.later((int) CampfireHearth.REFUSAL_RATE_LIMIT_TICKS + 1, () -> {
                CmdOutcome afterWindow = s.runPlayerCmd(j1, "hearth rest");
                c.assertValueEqual(afterWindow.result(), 0, "/hearth rest still refused far from campfire");
                c.assertValueEqual(afterWindow.chat().size(), 1, "Refusal fires again after 20-tick rate-limit window");

                s.runPlayerCmd(j1, "hearth off");
                s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
                s.reconnect(j1, reloaded -> {
                    ServerPlayer rp = reloaded.player;
                    rp.setGameMode(GameType.SURVIVAL);
                    rp.setHealth(12.0F);
                    c.assertFalse(CampfireHearth.settings(rp).enabled(),
                        "/hearth off persisted across disconnect/reconnect");
                    c.assertFalse(CampfireHearth.canReceiveComfort(rp),
                        "Disabled comfort suppressed after reconnect");
                    c.assertFalse(CampfireHearth.tickPlayer(rp),
                        "tickPlayer suppressed while OFF after reconnect");

                    c.assertValueEqual(s.runPlayerCmd(reloaded, "hearth on").result(), 1,
                        "/hearth on re-enables comfort after reconnect");
                    c.assertTrue(CampfireHearth.settings(rp).enabled(),
                        "Campfire Hearth ON after /hearth on");
                    c.assertTrue(CampfireHearth.canReceiveComfort(rp),
                        "Comfort eligible again after /hearth on");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void dimensionAllowlistRollbackAndAttackExclusions(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            // [P1-01] Dimension allowlist checks.
            c.assertTrue(CampfireHearth.isAllowedDimensionId("minecraft:overworld", GameModes.Mode.SURVIVAL),
                "Overworld allowed for SURVIVAL");
            c.assertTrue(CampfireHearth.isAllowedDimensionId("minecraft:the_nether", GameModes.Mode.SURVIVAL),
                "Nether allowed for SURVIVAL");
            c.assertTrue(CampfireHearth.isAllowedDimensionId("minecraft:the_end", GameModes.Mode.SURVIVAL),
                "End allowed for SURVIVAL");
            c.assertTrue(CampfireHearth.isAllowedDimensionId("convergence:survival", GameModes.Mode.SURVIVAL),
                "convergence:survival allowed for SURVIVAL");
            c.assertTrue(CampfireHearth.isAllowedDimensionId("convergence:hardcore", GameModes.Mode.HARDCORE),
                "convergence:hardcore allowed for HARDCORE");
            c.assertFalse(CampfireHearth.isAllowedDimensionId("custom:unknown_realm", GameModes.Mode.SURVIVAL),
                "Unknown custom dimension rejected for SURVIVAL");
            c.assertFalse(CampfireHearth.isAllowedDimensionId("custom:unknown_realm", GameModes.Mode.HARDCORE),
                "Unknown custom dimension rejected for HARDCORE");
            c.assertFalse(CampfireHearth.isAllowedDimensionId("minecraft:overworld", GameModes.Mode.HARDCORE),
                "Overworld rejected for HARDCORE");
            c.assertFalse(CampfireHearth.isAllowedDimensionId("convergence:creative", GameModes.Mode.SURVIVAL),
                "Creative dimension rejected for SURVIVAL");
            c.assertTrue(CampfireHearth.isKnownModeDimensionId("convergence:creative", GameModes.Mode.CREATIVE),
                "convergence:creative recognized as CREATIVE mode dimension");
            c.assertFalse(CampfireHearth.isKnownModeDimensionId("custom:unknown_realm", GameModes.Mode.CREATIVE),
                "Unknown custom dimension rejected by isKnownModeDimensionId");

            // [P1-04] applyComfort rollback when EffectApplier returns false (no prior STATE_KEY).
            BlockPos campfire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var j1 = s.joinSurvivor("hr-r2rb", 2);
            ServerPlayer p = j1.player;
            j1.drain();
            boolean failedNew = CampfireHearth.applyComfort(p, campfire, false, (player, eff) -> false);
            c.assertFalse(failedNew, "applyComfort returns false when EffectApplier refuses");
            c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p), 0L,
                "Refused EffectApplier rolled back cooldown to 0");
            c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                "Refused EffectApplier removed newly created STATE_KEY");
            c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                "Refused EffectApplier applied zero Regeneration");
            List<String> rbChat = new ArrayList<>();
            List<String> rbOverlay = new ArrayList<>();
            int rbEffects = 0;
            for (Packet<?> pkt : j1.wire.drain()) {
                collectSystemMessages(pkt, rbChat, rbOverlay);
                rbEffects += countEffectPackets(pkt);
            }
            c.assertValueEqual(rbEffects, 0,
                "Refused EffectApplier emitted zero particle/sound packets");
            String rbMsg = String.join(" ", rbChat) + " " + String.join(" ", rbOverlay);
            c.assertFalse(rbMsg.contains("Regen I") || rbMsg.contains("warmth"),
                "Refused EffectApplier emitted zero success messages, got: " + rbMsg);
            ServerPlayer diskNew = reloadFromDisk(p);
            c.assertFalse(GameModes.state(diskNew).contains(CampfireHearth.STATE_KEY),
                "Rollback persisted cleanly to disk (STATE_KEY absent)");

            // [P1-04] Rollback with pre-existing STATE_KEY restores exact prior compound.
            CompoundTag prior = new CompoundTag();
            prior.putInt(CampfireHearth.FIELD_FORMAT, CampfireHearth.FORMAT_VERSION);
            CompoundTag priorEm = new CompoundTag();
            priorEm.putByte(GameModes.Mode.HARDCORE.name(), (byte) 0);
            prior.put(CampfireHearth.FIELD_ENABLED_MODES, priorEm);
            GameModes.state(p).put(CampfireHearth.STATE_KEY, prior.copy());
            boolean failedPrior = CampfireHearth.applyComfort(p, campfire, false, (player, eff) -> false);
            c.assertFalse(failedPrior, "applyComfort returns false with prior STATE_KEY");
            c.assertValueEqual(GameModes.state(p).get(CampfireHearth.STATE_KEY), prior,
                "Prior STATE_KEY restored byte-for-byte after rollback");
            ServerPlayer diskPrior = reloadFromDisk(p);
            c.assertValueEqual(GameModes.state(diskPrior).get(CampfireHearth.STATE_KEY), prior,
                "Restored prior STATE_KEY persisted cleanly to disk");

            // [P2-01] AttackEntityCallback exclusions: invulnerable Zombie, Creative player, non-Survival attacker.
            CampfireHearth.clearTransientState(p.getUUID());
            Zombie invuln = s.spawnZombie(6.5, 2.0, 2.5);
            invuln.setPermanentlyInvulnerable(true);
            AttackEntityCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, invuln, null);
            c.assertFalse(CampfireHearth.isCombatLocked(p),
                "Attacking invulnerable Zombie does not trigger combat lock");

            ServerPlayer creativeTarget = s.joinSurvivor("hr-crtgt", 6).player;
            creativeTarget.setGameMode(GameType.CREATIVE);
            AttackEntityCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, creativeTarget, null);
            c.assertFalse(CampfireHearth.isCombatLocked(p),
                "Attacking Creative player does not trigger combat lock");

            // [P1-X02] Attacking owned tamed Wolf must not trigger a false combat lock.
            Wolf ownedWolf = s.spawnWolf(5.5, 2.0, 2.5);
            ownedWolf.tame(p);
            c.assertTrue(ownedWolf.isTame() && ownedWolf.isOwnedBy(p),
                "Wolf is tamed and owned by player");
            AttackEntityCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, ownedWolf, null);
            c.assertFalse(CampfireHearth.isCombatLocked(p),
                "Attacking owned tamed Wolf does not trigger combat lock");

            Zombie ordinary = s.spawnZombie(7.5, 2.0, 2.5);
            for (GameType nonSurvival : List.of(GameType.CREATIVE, GameType.SPECTATOR, GameType.ADVENTURE)) {
                p.setGameMode(nonSurvival);
                AttackEntityCallback.EVENT.invoker().interact(
                    p, s.level, InteractionHand.MAIN_HAND, ordinary, null);
                c.assertFalse(CampfireHearth.isCombatLocked(p),
                    nonSurvival + " attacker does not trigger combat lock");
            }
            p.setGameMode(GameType.SURVIVAL);
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void silentUseBlockPassiveOverlayStatusDistanceAndLava(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            BlockPos campfire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var j1 = s.joinSurvivor("hr-r2ux", 2);
            ServerPlayer p = j1.player;

            // [P2-03] Silent UseBlockCallback (InteractionResult.PASS, 0 chat & 0 overlay messages).
            p.setShiftKeyDown(true);
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);

            p.setGameMode(GameType.SPECTATOR);
            j1.drain();
            InteractionResult specClick = UseBlockCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(specClick, InteractionResult.PASS, "Spectator click returns PASS");
            List<String> sc = new ArrayList<>(), so = new ArrayList<>();
            j1.wire.drain().forEach(pkt -> collectSystemMessages(pkt, sc, so));
            c.assertValueEqual(sc.size() + so.size(), 0, "Spectator click is completely silent");

            p.setGameMode(GameType.CREATIVE);
            j1.drain();
            InteractionResult crClick = UseBlockCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(crClick, InteractionResult.PASS, "Creative click returns PASS");
            sc.clear(); so.clear();
            j1.wire.drain().forEach(pkt -> collectSystemMessages(pkt, sc, so));
            c.assertValueEqual(sc.size() + so.size(), 0, "Creative click is completely silent");

            p.setGameMode(GameType.SURVIVAL);
            s.server.setDifficulty(Difficulty.PEACEFUL, true);
            try {
                j1.drain();
                InteractionResult pfClick = UseBlockCallback.EVENT.invoker().interact(
                    p, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
                c.assertValueEqual(pfClick, InteractionResult.PASS, "Peaceful click returns PASS");
                sc.clear(); so.clear();
                j1.wire.drain().forEach(pkt -> collectSystemMessages(pkt, sc, so));
                c.assertValueEqual(sc.size() + so.size(), 0, "Peaceful click is completely silent");
            } finally {
                s.server.setDifficulty(Difficulty.NORMAL, true);
            }

            s.runPlayerCmd(j1, "hearth off");
            j1.drain();
            InteractionResult offClick = UseBlockCallback.EVENT.invoker().interact(
                p, s.level, InteractionHand.MAIN_HAND, hitAt(campfire));
            c.assertValueEqual(offClick, InteractionResult.PASS, "Hearth-OFF click returns PASS");
            sc.clear(); so.clear();
            j1.wire.drain().forEach(pkt -> collectSystemMessages(pkt, sc, so));
            c.assertValueEqual(sc.size() + so.size(), 0, "Hearth-OFF click is completely silent");
            s.runPlayerCmd(j1, "hearth on");
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);

            // UX Polish: /hearth status reports campfire type & distance, and passive tick is overlay-only.
            CmdOutcome stCamp = s.runPlayerCmd(j1, "hearth status");
            String stCampText = String.join(" ", stCamp.chat());
            c.assertTrue(stCampText.contains("SURVIVAL") && stCampText.contains("campfire") && stCampText.contains("m"),
                "Status near regular campfire includes mode and distance, got: " + stCampText);

            j1.drain();
            c.assertTrue(CampfireHearth.tickPlayer(p), "Passive tickPlayer triggers regular campfire comfort");
            sc.clear(); so.clear();
            j1.wire.drain().forEach(pkt -> collectSystemMessages(pkt, sc, so));
            c.assertValueEqual(sc.size(), 0, "Passive regular campfire comfort sends ZERO chat messages");
            c.assertValueEqual(so.size(), 1, "Passive regular campfire comfort sends 1 overlay message");
            c.assertTrue(so.get(0).contains("Campfire Hearth"),
                "Regular campfire overlay says Campfire Hearth, got: " + so.get(0));

            // Soul campfire status & passive overlay.
            p.removeEffect(MobEffects.REGENERATION);
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);
            s.setCampfire(4, 2, 2, Blocks.SOUL_CAMPFIRE, true, false);
            CmdOutcome stSoul = s.runPlayerCmd(j1, "hearth status");
            String stSoulText = String.join(" ", stSoul.chat());
            c.assertTrue(stSoulText.contains("SURVIVAL") && stSoulText.contains("soul") && stSoulText.contains("m"),
                "Status near soul campfire includes soul and distance, got: " + stSoulText);

            j1.drain();
            c.assertTrue(CampfireHearth.tickPlayer(p), "Passive tickPlayer triggers soul campfire comfort");
            sc.clear(); so.clear();
            j1.wire.drain().forEach(pkt -> collectSystemMessages(pkt, sc, so));
            c.assertValueEqual(sc.size(), 0, "Passive soul campfire comfort sends ZERO chat messages");
            c.assertValueEqual(so.size(), 1, "Passive soul campfire comfort sends 1 overlay message");
            c.assertTrue(so.get(0).contains("Soul Hearth"),
                "Soul campfire overlay says Soul Hearth, got: " + so.get(0));

            // Mid-session extinguish: clearing cooldown + extinguishing prevents subsequent tick & /hearth rest.
            p.removeEffect(MobEffects.REGENERATION);
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);
            s.setCampfire(4, 2, 2, Blocks.SOUL_CAMPFIRE, false, false);
            CmdOutcome stNone = s.runPlayerCmd(j1, "hearth status");
            c.assertTrue(String.join(" ", stNone.chat()).contains("no campfire"),
                "Status away from lit campfires reports no campfire");
            c.assertFalse(CampfireHearth.tickPlayer(p), "Extinguished campfire blocks tickPlayer");
            c.assertValueEqual(s.runPlayerCmd(j1, "hearth rest").result(), 0,
                "Extinguished campfire blocks /hearth rest");
            c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                "Extinguished refusals wrote zero NBT");
            c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                "Extinguished refusals granted zero Regeneration");

            // [P2-06] Lava guard (remove campfire while lava state settles to prevent tick-0 race).
            s.set(4, 2, 2, Blocks.AIR.defaultBlockState());
            s.set(2, 2, 2, Blocks.LAVA.defaultBlockState());
            s.set(2, 3, 2, Blocks.LAVA.defaultBlockState());
            s.later(3, () -> {
                s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
                c.assertTrue(p.isInLava(), "Player is in lava for guard check");
                c.assertFalse(CampfireHearth.canReceiveComfort(p), "In-lava player blocked");
                c.assertFalse(CampfireHearth.tickPlayer(p), "In-lava tickPlayer returns false");
                c.assertFalse(GameModes.state(p).contains(CampfireHearth.STATE_KEY),
                    "In-lava refusal wrote zero NBT");
                c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                    "In-lava refusal granted zero Regeneration");
                p.clearFire();
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void hardcoreModeComfortAndCombatLockIsolation(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            // [P2-06] Combat-lock mode isolation: locking SURVIVAL does NOT lock HARDCORE.
            ServerPlayer pSurv = s.joinSurvivor("hr-hc-iso", 2).player;
            CampfireHearth.recordCombat(pSurv);
            c.assertTrue(CampfireHearth.isCombatLocked(pSurv, GameModes.Mode.SURVIVAL),
                "SURVIVAL combat lock recorded");
            c.assertFalse(CampfireHearth.isCombatLocked(pSurv, GameModes.Mode.HARDCORE),
                "SURVIVAL combat lock does not leak to HARDCORE");

            // Real HARDCORE world comfort & cooldown isolation.
            var jHc = s.joinSurvivor("hr-hc", 6);
            ServerPlayer hc = jHc.player;
            GameModes.switchNow(hc, GameModes.Mode.HARDCORE, null);
            s.onClose(() -> GameModes.cancelPending(hc));

            s.await("Hardcore mode entry", 240, () ->
                GameModes.current(hc) == GameModes.Mode.HARDCORE
                    && GameModes.of(hc.level()) == GameModes.Mode.HARDCORE,
                () -> s.later(2, () -> {
                    ServerLevel hcLevel = hc.level();
                    c.assertTrue(CampfireHearth.isAllowedDimension(hcLevel, GameModes.Mode.HARDCORE),
                        "Hardcore dimension recognized by isAllowedDimension");
                    BlockPos base = hc.blockPosition();
                    BlockPos hcFire = base.offset(2, 0, 0);
                    BlockPos hcFloor = hcFire.below();
                    BlockPos hcMid = base.offset(1, 0, 0);
                    BlockPos hcMidTop = hcMid.above();
                    BlockPos hcFireTop = hcFire.above();
                    Map<BlockPos, BlockState> hcSaved = new LinkedHashMap<>();
                    for (BlockPos bp : List.of(hcFloor, hcMid, hcMidTop, hcFire, hcFireTop)) {
                        hcSaved.put(bp, hcLevel.getBlockState(bp));
                    }
                    s.onClose(() -> {
                        var entries = new ArrayList<>(hcSaved.entrySet());
                        for (int i = entries.size() - 1; i >= 0; i--) {
                            hcLevel.setBlock(entries.get(i).getKey(), entries.get(i).getValue(), RESTORE);
                        }
                    });
                    hcLevel.setBlock(hcFloor, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                    hcLevel.setBlock(hcMid, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    hcLevel.setBlock(hcMidTop, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    hcLevel.setBlock(hcFireTop, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    hcLevel.setBlock(hcFire, Blocks.CAMPFIRE.defaultBlockState()
                        .setValue(CampfireBlock.LIT, true)
                        .setValue(CampfireBlock.WATERLOGGED, false), Block.UPDATE_CLIENTS);

                    hc.setGameMode(GameType.SURVIVAL);
                    hc.removeEffect(MobEffects.REGENERATION);
                    hc.setHealth(12.0F);
                    GameModes.state(hc).remove(CampfireHearth.STATE_KEY);
                    CampfireHearth.clearTransientState(hc.getUUID());

                    c.assertValueEqual(CampfireHearth.findNearbyLitCampfire(hc), hcFire,
                        "Hardcore lit campfire discovered");
                    c.assertTrue(CampfireHearth.tickPlayer(hc),
                        "Hardcore player receives campfire comfort");
                    assertRegenComfort(c, hc, "Hardcore campfire comfort");
                    c.assertTrue(CampfireHearth.remainingCooldownTicks(hc, GameModes.Mode.HARDCORE) > 0L,
                        "HARDCORE cooldown recorded");
                    c.assertValueEqual(CampfireHearth.remainingCooldownTicks(hc, GameModes.Mode.SURVIVAL), 0L,
                        "HARDCORE comfort leaves SURVIVAL cooldown empty");
                    c.assertFalse(CampfireHearth.tickPlayer(hc),
                        "HARDCORE cooldown blocks immediate re-trigger");

                    // Combat lock in HARDCORE does not lock SURVIVAL.
                    CampfireHearth.recordCombat(hc);
                    c.assertTrue(CampfireHearth.isCombatLocked(hc, GameModes.Mode.HARDCORE),
                        "HARDCORE combat lock recorded");
                    c.assertFalse(CampfireHearth.isCombatLocked(hc, GameModes.Mode.SURVIVAL),
                        "HARDCORE combat lock does not leak to SURVIVAL");
                    s.succeed();
                }));
        });
    }

    @GameTest(maxTicks = 1200)
    public void verticalRadiusBoundsProtectedAreaMessagesAndRecordCombatSafety(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();

            // [ChatGPT R2 P2-09] Vertical radius rejection (dy = -3 <= 4.5m Euclidean) vs dy = -2 allowed.
            var jVert = s.joinSurvivor("hr-vert", 8);
            ServerPlayer vp = jVert.player;
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            vp.connection.teleport(origin.getX() + 8.5, origin.getY() + 5.0, origin.getZ() + 2.5, 0.0F, 0.0F);
            jVert.drain();
            BlockPos belowCampfire = s.setCampfire(8, 2, 2, Blocks.CAMPFIRE, true, false);
            c.assertFalse(CampfireHearth.isWithinHearthRange(vp, belowCampfire),
                "Campfire 3 blocks below (dy=-3) rejected by isWithinHearthRange");
            c.assertTrue(CampfireHearth.findNearbyLitCampfire(vp) == null,
                "Campfire 3 blocks below ignored by findNearbyLitCampfire");
            c.assertFalse(CampfireHearth.applyComfort(vp, belowCampfire, false),
                "Campfire 3 blocks below rejected by applyComfort");
            vp.setShiftKeyDown(true);
            vp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            vp.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            InteractionResult vertClick = UseBlockCallback.EVENT.invoker().interact(
                vp, s.level, InteractionHand.MAIN_HAND, hitAt(belowCampfire));
            c.assertValueEqual(vertClick, InteractionResult.PASS,
                "Sneak + empty-hand click on campfire 3 blocks below returns PASS");
            c.assertFalse(GameModes.state(vp).contains(CampfireHearth.STATE_KEY),
                "Vertical-radius refusals wrote zero NBT");
            c.assertFalse(vp.hasEffect(MobEffects.REGENERATION),
                "Vertical-radius refusals applied zero Regeneration");

            BlockPos within2 = s.setCampfire(8, 3, 2, Blocks.CAMPFIRE, true, false);
            c.assertTrue(CampfireHearth.isWithinHearthRange(vp, within2),
                "Campfire 2 blocks below (dy=-2) accepted by isWithinHearthRange");

            // [Claude R2 P2] Protected / no-mayInteract campfire message clarity.
            s.set(8, 2, 2, Blocks.AIR.defaultBlockState());
            s.set(8, 3, 2, Blocks.AIR.defaultBlockState());
            BlockPos protFire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var jProt = s.joinSurvivor("hr-prot", 2);
            ServerPlayer pp = jProt.player;
            CampfireHearth.InteractionChecker denyAll = (pl, lvl, pos) -> false;

            CampfireHearth.NearbyCampfire scan = CampfireHearth.scanNearbyLitCampfire(pp, denyAll);
            c.assertTrue(scan != null, "scanNearbyLitCampfire detects protected campfire");
            c.assertTrue(scan.protectedArea(), "Detected campfire flagged protectedArea=true");
            c.assertValueEqual(scan.pos(), protFire, "Detected protected campfire pos matches");

            jProt.drain();
            int restResult = CampfireHearth.restCommand(pp, denyAll);
            c.assertValueEqual(restResult, 0, "restCommand returns 0 for protected campfire");
            List<String> pc = new ArrayList<>(), po = new ArrayList<>();
            jProt.wire.drain().forEach(pkt -> collectSystemMessages(pkt, pc, po));
            String restChat = String.join(" ", pc);
            c.assertTrue(restChat.contains("Campfire Hearth: nearby campfire is in a protected area."),
                "Protected restCommand explains protected area, got: " + restChat);
            c.assertFalse(restChat.contains("within 4") || restChat.contains("move within"),
                "Protected restCommand does not tell player to move closer");
            c.assertFalse(GameModes.state(pp).contains(CampfireHearth.STATE_KEY),
                "Protected restCommand wrote zero NBT");
            c.assertFalse(pp.hasEffect(MobEffects.REGENERATION),
                "Protected restCommand granted zero Regeneration");

            jProt.drain();
            int statusResult = CampfireHearth.showStatus(pp, denyAll);
            c.assertValueEqual(statusResult, 1, "showStatus returns 1 for protected campfire");
            pc.clear();
            po.clear();
            jProt.wire.drain().forEach(pkt -> collectSystemMessages(pkt, pc, po));
            String statusChat = String.join(" ", pc);
            c.assertTrue(statusChat.contains("protected campfire")
                && statusChat.contains("protected area")
                && !statusChat.contains("no campfire")
                && !statusChat.contains("ready"),
                "Protected showStatus reports protected area & campfire without ready, got: " + statusChat);

            // [ChatGPT R2 P2-05] recordCombat safety under mode/world mismatch & wrong-type active NBT.
            String prevActive = GameModes.state(pp).getStringOr("active", GameModes.Mode.SURVIVAL.name());
            try {
                CampfireHearth.clearTransientState(pp.getUUID());
                GameModes.state(pp).putString("active", GameModes.Mode.CREATIVE.name());
                CampfireHearth.recordCombat(pp);
                c.assertFalse(CampfireHearth.isCombatLocked(pp, GameModes.Mode.SURVIVAL),
                    "recordCombat under CREATIVE/SURVIVAL mismatch does not lock SURVIVAL");
                c.assertFalse(CampfireHearth.isCombatLocked(pp, GameModes.Mode.CREATIVE),
                    "recordCombat under CREATIVE/SURVIVAL mismatch does not lock CREATIVE");

                GameModes.state(pp).putInt("active", 42);
                CampfireHearth.recordCombat(pp);
                c.assertFalse(CampfireHearth.isCombatLocked(pp, GameModes.Mode.SURVIVAL),
                    "recordCombat under wrong-type active IntTag does not lock SURVIVAL");
            } finally {
                GameModes.state(pp).putString("active", prevActive);
            }
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void saveFailureBackoffConditionalRollbackAndCombatEdges(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();
            BlockPos campfire = s.setCampfire(4, 2, 2, Blocks.CAMPFIRE, true, false);
            var j1 = s.joinSurvivor("hr-r4save", 2);
            ServerPlayer p = j1.player;

            // [P1-01] Case A: swallowed save failure returning stale/empty disk CompoundTag.
            CompoundTag prior = new CompoundTag();
            prior.putInt(CampfireHearth.FIELD_FORMAT, CampfireHearth.FORMAT_VERSION);
            CompoundTag priorEm = new CompoundTag();
            priorEm.putByte(GameModes.Mode.HARDCORE.name(), (byte) 0);
            prior.put(CampfireHearth.FIELD_ENABLED_MODES, priorEm);
            GameModes.state(p).put(CampfireHearth.STATE_KEY, prior.copy());

            CampfireHearth.PlayerStore staleStore = new CampfireHearth.PlayerStore() {
                @Override public void save(ServerPlayer sp) {
                    // Simulate swallowed native save error.
                }
                @Override public CompoundTag read(ServerPlayer sp) {
                    return new CompoundTag();
                }
            };
            j1.drain();
            boolean staleApplied = CampfireHearth.applyComfort(p, campfire, false, null, staleStore);
            c.assertFalse(staleApplied, "applyComfort fails closed on swallowed stale save");
            int effectPackets = 0;
            List<String> staleChat = new ArrayList<>(), staleOverlay = new ArrayList<>();
            for (Packet<?> pkt : j1.wire.drain()) {
                effectPackets += countEffectPackets(pkt);
                collectSystemMessages(pkt, staleChat, staleOverlay);
            }
            c.assertValueEqual(effectPackets, 0,
                "Swallowed save failure emitted zero particle/sound packets");
            String staleMsg = String.join(" ", staleChat) + " " + String.join(" ", staleOverlay);
            c.assertFalse(staleMsg.contains("Regen I") || staleMsg.contains("warmth"),
                "Swallowed save failure emitted zero success messages, got: " + staleMsg);
            c.assertFalse(p.hasEffect(MobEffects.REGENERATION),
                "Swallowed save failure applied zero Regeneration");
            c.assertValueEqual(GameModes.state(p).get(CampfireHearth.STATE_KEY), prior,
                "Swallowed save failure restored prior live STATE_KEY untouched");
            c.assertTrue(CampfireHearth.isSaveBackedOff(p, GameModes.Mode.SURVIVAL),
                "Swallowed save failure engages save retry backoff");
            c.assertFalse(CampfireHearth.tickPlayer(p),
                "Backed-off player skipped cleanly by tickPlayer");

            // [P1-01] Case B: IOException from save in setEnabled restores prior state.
            CampfireHearth.clearTransientState(p.getUUID());
            CampfireHearth.PlayerStore throwingStore = new CampfireHearth.PlayerStore() {
                @Override public void save(ServerPlayer sp) throws IOException {
                    throw new IOException("simulated disk failure");
                }
                @Override public CompoundTag read(ServerPlayer sp) {
                    return new CompoundTag();
                }
            };
            c.assertValueEqual(CampfireHearth.setEnabled(p, false, throwingStore), 0,
                "setEnabled returns 0 when store throws IOException");
            c.assertTrue(CampfireHearth.isEnabled(p, GameModes.Mode.SURVIVAL),
                "setEnabled IOException preserves prior enabled=true for SURVIVAL");

            // [P2-01] Exception-safe conditional rollback preserves intervening NBT edits.
            CampfireHearth.clearTransientState(p.getUUID());
            GameModes.state(p).remove(CampfireHearth.STATE_KEY);
            boolean falseMutated = CampfireHearth.applyComfort(p, campfire, false, (sp, eff) -> {
                CompoundTag tag = GameModes.state(sp).getCompoundOrEmpty(CampfireHearth.STATE_KEY);
                CompoundTag em = new CompoundTag();
                em.putByte(GameModes.Mode.HARDCORE.name(), (byte) 0);
                tag.put(CampfireHearth.FIELD_ENABLED_MODES, em);
                GameModes.state(sp).put(CampfireHearth.STATE_KEY, tag);
                return false;
            });
            c.assertFalse(falseMutated, "applyComfort returns false when applier returns false");
            c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p, GameModes.Mode.SURVIVAL), 0L,
                "Staged SURVIVAL cooldown rolled back after applier returned false");
            c.assertFalse(CampfireHearth.isEnabled(p, GameModes.Mode.HARDCORE),
                "Intervening enabled_modes.HARDCORE=0b preserved on false rollback");

            GameModes.state(p).remove(CampfireHearth.STATE_KEY);
            boolean threw = false;
            try {
                CampfireHearth.applyComfort(p, campfire, false, (sp, eff) -> {
                    CompoundTag tag = GameModes.state(sp).getCompoundOrEmpty(CampfireHearth.STATE_KEY);
                    CompoundTag em = new CompoundTag();
                    em.putByte(GameModes.Mode.HARDCORE.name(), (byte) 0);
                    tag.put(CampfireHearth.FIELD_ENABLED_MODES, em);
                    GameModes.state(sp).put(CampfireHearth.STATE_KEY, tag);
                    throw new IllegalStateException("simulated applier throw");
                });
            } catch (IllegalStateException expected) {
                threw = true;
            }
            c.assertTrue(threw, "RuntimeException from applier propagated after rollback");
            c.assertValueEqual(CampfireHearth.remainingCooldownTicks(p, GameModes.Mode.SURVIVAL), 0L,
                "Staged SURVIVAL cooldown rolled back after applier threw");
            c.assertFalse(CampfireHearth.isEnabled(p, GameModes.Mode.HARDCORE),
                "Intervening enabled_modes.HARDCORE=0b preserved on exception rollback");

            // [P2-02] Fatal kill (AFTER_DEATH) records combat lock.
            CampfireHearth.clearTransientState(p.getUUID());
            Zombie dyingZombie = s.spawnZombie(6.5, 2.0, 2.5);
            dyingZombie.setHealth(1.0F);
            dyingZombie.hurtServer(s.level, s.level.damageSources().playerAttack(p), 20.0F);
            c.assertTrue(dyingZombie.isDeadOrDying(), "Zombie killed by fatal player blow");
            c.assertTrue(CampfireHearth.isCombatLocked(p),
                "Fatal kill (AFTER_DEATH) records combat lock for attacker");

            // [P2-03] Pending mode-switch records outgoing combat lock while keeping comfort blocked.
            CampfireHearth.clearTransientState(p.getUUID());
            Zombie pendingTarget = s.spawnZombie(7.5, 2.0, 2.5);
            UUID pid = p.getUUID();
            GameModes.PENDING.put(pid, new GameModes.Switch(
                GameModes.Mode.CREATIVE, null, null, s.server.getTickCount() + 60));
            try {
                c.assertFalse(ServerMenu.allowed(p), "Pending switch marks ServerMenu.allowed false");
                pendingTarget.hurtServer(s.level, s.level.damageSources().playerAttack(p), 2.0F);
                c.assertTrue(CampfireHearth.isCombatLocked(p),
                    "Outgoing combat during pending switch still records combat lock");
                c.assertFalse(CampfireHearth.canReceiveComfort(p),
                    "Comfort remains blocked while mode switch is pending");
            } finally {
                GameModes.PENDING.remove(pid);
            }

            // [P2-04] + [P2-05] Uniform tamed-pet real damage & fatal damage + Creative attacker exclusions.
            CampfireHearth.clearTransientState(p.getUUID());
            Wolf pet = s.spawnWolf(5.5, 2.0, 2.5);
            pet.tame(p);
            c.assertTrue(pet.isTame() && pet.isOwnedBy(p), "Wolf is tamed and owned by attacker");
            c.assertTrue(CampfireHearth.isCombatTargetExcluded(p, pet),
                "isCombatTargetExcluded excludes tamed Wolf");
            pet.hurtServer(s.level, s.level.damageSources().playerAttack(p), 1.0F);
            c.assertFalse(CampfireHearth.isCombatLocked(p),
                "Real non-fatal damage to owned tamed Wolf does not trigger combat lock");
            Wolf pet2 = s.spawnWolf(5.5, 2.0, 3.5);
            pet2.tame(p);
            c.assertTrue(pet2.isTame() && pet2.isOwnedBy(p), "Second Wolf is tamed and owned by attacker");
            pet2.setHealth(1.0F);
            pet2.hurtServer(s.level, s.level.damageSources().playerAttack(p), 20.0F);
            c.assertTrue(pet2.isDeadOrDying(), "Owned tamed Wolf killed for AFTER_DEATH exclusion check");
            c.assertFalse(CampfireHearth.isCombatLocked(p),
                "Fatal damage (AFTER_DEATH) to owned tamed Wolf does not trigger combat lock");

            ServerPlayer creativeAtk = s.joinSurvivor("hr-cratk", 3).player;
            creativeAtk.setGameMode(GameType.CREATIVE);
            pendingTarget.hurtServer(s.level, s.level.damageSources().playerAttack(creativeAtk), 2.0F);
            c.assertFalse(CampfireHearth.isCombatLocked(creativeAtk, GameModes.Mode.SURVIVAL),
                "Creative attacker dealing real damage does not record SURVIVAL combat lock");
            c.assertFalse(CampfireHearth.isCombatLocked(creativeAtk, GameModes.Mode.CREATIVE),
                "Creative attacker dealing real damage does not record CREATIVE combat lock");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void circularRadiusWarmBoundaryAndStatusReadiness(GameTestHelper c) {
        run(c, s -> {
            s.ensureNormalDifficulty();

            // [P2-06] True circular horizontal radius: diagonal (dx=3, dz=3 -> 4.243m) rejected, axial (dx=4) allowed.
            var jCirc = s.joinSurvivor("hr-circ", 4);
            ServerPlayer cp = jCirc.player;
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            cp.connection.teleport(origin.getX() + 4.5, origin.getY() + 2.0, origin.getZ() + 4.5, 0.0F, 0.0F);
            jCirc.drain();
            BlockPos diagFire = s.setCampfire(7, 2, 7, Blocks.CAMPFIRE, true, false);
            c.assertFalse(CampfireHearth.isWithinHearthRange(cp, diagFire),
                "Diagonal (3,3) campfire (4.243m > 4.0m) rejected by isWithinHearthRange");
            c.assertTrue(CampfireHearth.findNearbyLitCampfire(cp) == null,
                "Diagonal (3,3) campfire ignored by findNearbyLitCampfire");
            c.assertFalse(CampfireHearth.applyComfort(cp, diagFire, false),
                "Diagonal (3,3) campfire rejected by applyComfort");
            cp.setShiftKeyDown(true);
            cp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            cp.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            InteractionResult diagClick = UseBlockCallback.EVENT.invoker().interact(
                cp, s.level, InteractionHand.MAIN_HAND, hitAt(diagFire));
            c.assertValueEqual(diagClick, InteractionResult.PASS,
                "Sneak + empty-hand click on diagonal (3,3) campfire returns PASS");

            BlockPos axialFire = s.setCampfire(8, 2, 4, Blocks.CAMPFIRE, true, false);
            c.assertTrue(CampfireHearth.isWithinHearthRange(cp, axialFire),
                "Axial (4,0) campfire (4.0m) accepted by isWithinHearthRange");

            // [P3-01] Shared /hearth status readiness accuracy: never prints "ready" when burning or Regen II active.
            cp.igniteForTicks(40);
            c.assertTrue(cp.isOnFire(), "Player is burning for status readiness check");
            CmdOutcome burningStatus = s.runPlayerCmd(jCirc, "hearth status");
            String burningText = String.join(" ", burningStatus.chat());
            c.assertFalse(burningText.contains("ready"),
                "Burning /hearth status must not report ready, got: " + burningText);
            cp.clearFire();

            cp.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 100, 1));
            CmdOutcome regen2Status = s.runPlayerCmd(jCirc, "hearth status");
            String regen2Text = String.join(" ", regen2Status.chat());
            c.assertFalse(regen2Text.contains("ready"),
                "Stronger Regen II /hearth status must not report ready, got: " + regen2Text);
            cp.removeEffect(MobEffects.REGENERATION);

            // Warm-start cold-boundary raycast: walk -X from player's loaded chunk to first unloaded chunk.
            int warmCx = cp.blockPosition().getX() >> 4;
            int warmCz = cp.blockPosition().getZ() >> 4;
            int coldCx = warmCx - 1;
            for (int step = 0; step < 64 && s.level.getChunkSource().getChunkNow(coldCx, warmCz) != null; step++) {
                coldCx--;
            }
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, warmCz) == null,
                "Found cold unloaded chunk adjacent to warm loaded chunk");
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx + 1, warmCz) != null,
                "Adjacent chunk (coldCx + 1) is genuinely loaded");
            double borderX = (coldCx + 1) * 16.0;
            double midZ = warmCz * 16.0 + 8.5;
            Vec3 warmFrom = new Vec3(borderX + 1.5, 64.0, midZ);
            Vec3 coldBoundaryTo = new Vec3(borderX, 64.0, midZ);
            c.assertFalse(CampfireHearth.allChunksLoaded(s.level, warmFrom, coldBoundaryTo),
                "Warm-start negative-direction ray ending on cold chunk boundary returns false");
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, warmCz) == null,
                "Cold boundary chunk stayed unloaded after warm-start raycast");
            s.succeed();
        });
    }
}
