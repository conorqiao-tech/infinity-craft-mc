package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.convergence.NativeSessionFixture.Joined;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.Vec3;

/**
 * Adversarial GameTests for PetRecallWhistle (/pet):
 * multi-species recall & sit policy, shoulder parrot breakdown, exclusions/leash/mount safety,
 * hazard/border/unloaded-chunk guards, ALLOW_DAMAGE-only friendly-fire protection,
 * overflow-safe long cooldown math, mode-keyed persistence, fail-closed unknown/malformed NBT,
 * guarded 27-slot menu clicks, spectator silent refusals, PUA/bidi sanitizer, and rate limiting.
 */
public class PetRecallWhistleGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 6600L;

    private record CmdResult(int code, List<String> chat, List<String> overlay, boolean openedScreen) {
        String allText() {
            StringBuilder sb = new StringBuilder();
            for (String s : chat) sb.append(s).append('\n');
            for (String s : overlay) sb.append(s).append('\n');
            return sb.toString();
        }

        boolean empty() {
            return chat.isEmpty() && overlay.isEmpty() && !openedScreen;
        }
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> leasedChunks = new ArrayList<>();
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            Set<ChunkPos> unique = new HashSet<>();
            for (int x = -2; x <= 16; x += 4) {
                for (int z = -2; z <= 10; z += 4) {
                    BlockPos pos = c.absolutePos(new BlockPos(x, 2, z));
                    unique.add(new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4));
                }
            }
            for (ChunkPos chunk : unique) {
                level.getChunkSource().addTicketWithRadius(ticket, chunk, 1);
                leasedChunks.add(chunk);
            }
        }

        @Override void start() {
            clearArena();
            body.accept(this);
        }

        void clearArena() {
            for (int x = -1; x <= 15; x++) {
                for (int z = -1; z <= 8; z++) {
                    set(x, 0, z, Blocks.STONE.defaultBlockState());
                    set(x, 1, z, Blocks.STONE.defaultBlockState());
                    for (int y = 2; y <= 6; y++) {
                        set(x, y, z, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            saved.computeIfAbsent(pos, level::getBlockState);
            level.setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        Vec3 abs(double x, double y, double z) {
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            return new Vec3(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
        }

        Joined joinSurvivor(String name, int x, int z) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.setNoGravity(false);
            p.setOnGround(true);
            Vec3 at = abs(x + 0.5, 2.0, z + 0.5);
            p.connection.teleport(at.x, at.y, at.z, 0, 0);
            p.setPos(at.x, at.y, at.z);
            p.setOnGround(true);
            joined.drain();
            GameModes.state(p).putString("active", GameModes.of(level).name());
            return joined;
        }

        private void prepareMob(TamableAnimal pet, ServerPlayer owner, double x, double y, double z) {
            Vec3 at = abs(x, y, z);
            pet.setPos(at.x, at.y, at.z);
            pet.setNoAi(true);
            pet.setPersistenceRequired();
            if (owner != null) {
                pet.tame(owner);
                pet.setOrderedToSit(false);
                pet.setInSittingPose(false);
            }
            pet.setHealth(pet.getMaxHealth());
            c.assertTrue(level.addFreshEntity(pet), "Pet spawned into test level");
            spawned.add(pet);
        }

        Wolf spawnWolf(ServerPlayer owner, double x, double y, double z) {
            Wolf wolf = EntityTypes.WOLF.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(wolf != null, "Created Wolf");
            prepareMob(wolf, owner, x, y, z);
            return wolf;
        }

        Cat spawnCat(ServerPlayer owner, double x, double y, double z) {
            Cat cat = EntityTypes.CAT.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(cat != null, "Created Cat");
            prepareMob(cat, owner, x, y, z);
            return cat;
        }

        Parrot spawnParrot(ServerPlayer owner, double x, double y, double z) {
            Parrot parrot = EntityTypes.PARROT.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(parrot != null, "Created Parrot");
            prepareMob(parrot, owner, x, y, z);
            return parrot;
        }

        Boat spawnBoat(double x, double y, double z) {
            Boat boat = EntityTypes.OAK_BOAT.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(boat != null, "Created Boat");
            Vec3 at = abs(x, y, z);
            boat.setPos(at.x, at.y, at.z);
            c.assertTrue(level.addFreshEntity(boat), "Boat spawned into test level");
            spawned.add(boat);
            return boat;
        }

        Zombie spawnZombie(double x, double y, double z) {
            Zombie zombie = EntityTypes.ZOMBIE.create(level, EntitySpawnReason.COMMAND);
            c.assertTrue(zombie != null, "Created Zombie");
            Vec3 at = abs(x, y, z);
            zombie.setPos(at.x, at.y, at.z);
            zombie.setNoAi(true);
            zombie.setPersistenceRequired();
            c.assertTrue(level.addFreshEntity(zombie), "Zombie spawned into test level");
            spawned.add(zombie);
            return zombie;
        }

        void track(Entity e) {
            if (e != null) spawned.add(e);
        }

        void collectPackets(Packet<?> packet, List<String> chat, List<String> overlay, boolean[] openedScreen) {
            if (packet instanceof ClientboundBundlePacket bundle) {
                for (Packet<?> sub : bundle.subPackets()) collectPackets(sub, chat, overlay, openedScreen);
            } else if (packet instanceof ClientboundSystemChatPacket sys) {
                if (sys.overlay()) overlay.add(sys.content().getString());
                else chat.add(sys.content().getString());
            } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
                overlay.add(bar.text().getString());
            } else if (packet instanceof ClientboundOpenScreenPacket) {
                openedScreen[0] = true;
            }
        }

        CmdResult runCmd(Joined joined, String command) {
            joined.drain();
            List<String> chat = new ArrayList<>();
            List<String> overlay = new ArrayList<>();
            boolean[] openedScreen = {false};
            int code;
            try {
                code = server.getCommands().getDispatcher()
                    .execute(command, joined.player.createCommandSourceStack());
            } catch (CommandSyntaxException ex) {
                chat.add(ex.getMessage());
                code = 0;
            }
            for (Packet<?> packet : joined.wire.drain()) {
                collectPackets(packet, chat, overlay, openedScreen);
            }
            return new CmdResult(code, chat, overlay, openedScreen[0]);
        }

        void setModeCooldown(ServerPlayer p, GameModes.Mode mode, long lastRecallTick) {
            CompoundTag root = GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).copy();
            if (!root.contains("format")) {
                root.putInt("format", PetRecallWhistle.FORMAT_VERSION);
            }
            CompoundTag modes = root.getCompoundOrEmpty("modes").copy();
            CompoundTag entry = modes.getCompoundOrEmpty(mode.name()).copy();
            entry.putLong("last_recall_tick", lastRecallTick);
            modes.put(mode.name(), entry);
            root.put("modes", modes);
            GameModes.state(p).put(PetRecallWhistle.STATE_KEY, root);
        }

        void clearModeCooldown(ServerPlayer p, GameModes.Mode mode) {
            long now = server.overworld().getGameTime();
            long expired = now >= PetRecallWhistle.RECALL_COOLDOWN_TICKS ? now - PetRecallWhistle.RECALL_COOLDOWN_TICKS : -10L;
            setModeCooldown(p, mode, expired);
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
                for (Entity entity : spawned) {
                    if (!entity.isRemoved()) {
                        if (entity instanceof Wolf w && w.isLeashed()) w.removeLeash();
                        entity.stopRiding();
                        entity.discard();
                    }
                }
                spawned.clear();
                var entries = new ArrayList<>(saved.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    level.setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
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

    private static <T extends Entity> long countEntitiesOfType(ServerLevel level, Class<T> type) {
        long count = 0;
        for (Entity e : level.getAllEntities()) {
            if (type.isInstance(e) && !e.isRemoved()) count++;
        }
        return count;
    }

    private static void assertUnchanged(GameTestHelper c, Entity e, Vec3 start, String label) {
        c.assertTrue(e.position().distanceTo(start) < 0.05,
            label + " must not move (moved " + e.position().distanceTo(start) + ")");
    }

    private static void assertRecalled(GameTestHelper c, Entity e, ServerPlayer owner, Vec3 start, String label) {
        double moved = e.position().distanceTo(start);
        double toOwner = e.position().distanceTo(owner.position());
        c.assertTrue(moved > 1.5, label + " should have moved from start (moved " + moved + ")");
        c.assertTrue(toOwner < 5.0, label + " should land near owner (dist " + toOwner + ")");
        c.assertTrue(e.fallDistance == 0.0, label + " fallDistance must be reset to 0");
    }

    private static void assertContainsLower(GameTestHelper c, String text, String needle, String label) {
        c.assertTrue(text.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT)),
            label + " expected '" + needle + "' in: " + text);
    }

    @GameTest(maxTicks = 1200)
    public void recallSitPolicyExcludedEntitiesAndShoulderBreakdown(GameTestHelper c) {
        run(c, s -> {
            Joined ownerJoined = s.joinSurvivor("pet-owner", 2, 2);
            Joined otherJoined = s.joinSurvivor("pet-other", 2, 6);
            ServerPlayer owner = ownerJoined.player;
            ServerPlayer other = otherJoined.player;

            // Standing eligible pets (should recall).
            Wolf standWolf = s.spawnWolf(owner, 12.5, 2.0, 1.5);
            Cat standCat = s.spawnCat(owner, 12.5, 2.0, 3.0);
            Parrot standParrot = s.spawnParrot(owner, 12.5, 2.0, 4.5);
            standWolf.fallDistance = 6.0;
            standCat.fallDistance = 4.0;
            standParrot.fallDistance = 5.0;
            Vec3 standWolfStart = standWolf.position();
            Vec3 standCatStart = standCat.position();
            Vec3 standParrotStart = standParrot.position();

            // Sitting pet (MUST be skipped by /pet recall).
            Wolf sittingWolf = s.spawnWolf(owner, 11.5, 2.0, 0.5);
            sittingWolf.setOrderedToSit(true);
            sittingWolf.setInSittingPose(true);
            Vec3 sittingStart = sittingWolf.position();

            // Leashed pet (MUST be skipped, leash intact).
            BlockPos fencePos = s.set(10, 2, 6, Blocks.OAK_FENCE.defaultBlockState());
            LeashFenceKnotEntity knot = LeashFenceKnotEntity.getOrCreateKnot(s.level, fencePos);
            s.track(knot);
            Wolf leashedWolf = s.spawnWolf(owner, 10.5, 2.0, 5.5);
            leashedWolf.setLeashedTo(knot, true);
            c.assertTrue(leashedWolf.isLeashed() && leashedWolf.getLeashHolder() == knot, "Setup leashed wolf");
            Vec3 leashedStart = leashedWolf.position();

            // Riding pet in a boat (MUST be skipped, mount intact).
            Boat boat = s.spawnBoat(12.5, 2.0, 6.0);
            Wolf ridingWolf = s.spawnWolf(owner, 12.5, 2.0, 6.0);
            c.assertTrue(ridingWolf.startRiding(boat, true, true), "Setup riding wolf in boat");
            Vec3 ridingStart = ridingWolf.position();

            // Tagged companions (MUST be skipped).
            Wolf friendWolf = s.spawnWolf(owner, 11.5, 2.0, 2.0);
            friendWolf.addTag(PetRecallWhistle.FRIEND_TAG);
            Vec3 friendStart = friendWolf.position();

            Wolf agentWolf = s.spawnWolf(owner, 11.5, 2.0, 3.5);
            agentWolf.addTag(PetRecallWhistle.AGENT_TAG);
            Vec3 agentStart = agentWolf.position();

            // Another player's wolf and untamed wolf (MUST be skipped).
            Wolf otherWolf = s.spawnWolf(other, 13.5, 2.0, 1.5);
            Vec3 otherStart = otherWolf.position();

            Wolf untamedWolf = s.spawnWolf(null, 13.5, 2.0, 4.5);
            Vec3 untamedStart = untamedWolf.position();

            // Shoulder parrot on owner's shoulder (reported separately in breakdown).
            Parrot shoulderParrot = s.spawnParrot(owner, owner.getX(), owner.getY(), owner.getZ());
            owner.setOnGround(true);
            boolean perched = shoulderParrot.setEntityOnShoulder(owner);
            c.assertTrue(perched && !owner.getShoulderEntityLeft().isEmpty(), "Parrot perched on owner shoulder");

            // Record original UUIDs & exact counts before recall (zero clone/dupe/reconstruction).
            UUID standWolfId = standWolf.getUUID();
            UUID standCatId = standCat.getUUID();
            UUID standParrotId = standParrot.getUUID();
            long preWolfCount = countEntitiesOfType(s.level, Wolf.class);
            long preCatCount = countEntitiesOfType(s.level, Cat.class);
            long preParrotCount = countEntitiesOfType(s.level, Parrot.class);

            // Execute real /pet recall.
            CmdResult recall = s.runCmd(ownerJoined, "pet recall");
            c.assertTrue(recall.code() > 0, "/pet recall succeeds when standing eligible pets exist");

            assertRecalled(c, standWolf, owner, standWolfStart, "standing wolf");
            assertRecalled(c, standCat, owner, standCatStart, "standing cat");
            assertRecalled(c, standParrot, owner, standParrotStart, "standing parrot");
            c.assertTrue(standWolf.getUUID().equals(standWolfId) && s.level.getEntity(standWolfId) == standWolf,
                "Original standing wolf UUID & instance preserved after recall");
            c.assertTrue(standCat.getUUID().equals(standCatId) && s.level.getEntity(standCatId) == standCat,
                "Original standing cat UUID & instance preserved after recall");
            c.assertTrue(standParrot.getUUID().equals(standParrotId) && s.level.getEntity(standParrotId) == standParrot,
                "Original standing parrot UUID & instance preserved after recall");
            c.assertValueEqual(countEntitiesOfType(s.level, Wolf.class), preWolfCount, "Zero duplicate wolves spawned");
            c.assertValueEqual(countEntitiesOfType(s.level, Cat.class), preCatCount, "Zero duplicate cats spawned");
            c.assertValueEqual(countEntitiesOfType(s.level, Parrot.class), preParrotCount, "Zero duplicate parrots spawned");
            c.assertTrue(!standWolf.isOrderedToSit() && !standCat.isOrderedToSit() && !standParrot.isOrderedToSit(),
                "Recalled pets remain standing");

            assertUnchanged(c, sittingWolf, sittingStart, "sitting wolf");
            c.assertTrue(sittingWolf.isOrderedToSit(), "Sitting wolf stays sitting");

            assertUnchanged(c, leashedWolf, leashedStart, "leashed wolf");
            c.assertTrue(leashedWolf.isLeashed() && leashedWolf.getLeashHolder() == knot, "Leash remains intact");

            assertUnchanged(c, ridingWolf, ridingStart, "riding wolf");
            c.assertTrue(ridingWolf.isPassenger() && ridingWolf.getVehicle() == boat, "Boat mount remains intact");

            assertUnchanged(c, friendWolf, friendStart, "convergence_friend wolf");
            assertUnchanged(c, agentWolf, agentStart, "infinity_agent wolf");
            assertUnchanged(c, otherWolf, otherStart, "other player's wolf");
            assertUnchanged(c, untamedWolf, untamedStart, "untamed wolf");

            String msg = recall.allText();
            assertContainsLower(c, msg, "3 recalled", "Recall breakdown recalled count");
            assertContainsLower(c, msg, "1 sitting", "Recall breakdown sitting count");
            assertContainsLower(c, msg, "1 leashed", "Recall breakdown leashed count");
            assertContainsLower(c, msg, "1 riding", "Recall breakdown riding count");
            assertContainsLower(c, msg, "1 on shoulder", "Recall breakdown shoulder count");

            // /pet list and /pet help succeed cleanly.
            CmdResult list = s.runCmd(ownerJoined, "pet list");
            c.assertTrue(list.code() > 0 && !list.allText().isBlank(), "/pet list succeeds with output");
            assertContainsLower(c, list.allText(), "shoulder", "/pet list reports shoulder parrot");
            CmdResult help = s.runCmd(ownerJoined, "pet help");
            c.assertTrue(help.code() > 0 && !help.allText().isBlank(), "/pet help succeeds with output");

            // /pet sit orders eligible standing pets to sit, leaving excluded & other player's pets untouched.
            CmdResult sit = s.runCmd(ownerJoined, "pet sit");
            c.assertTrue(sit.code() > 0, "/pet sit succeeds");
            c.assertTrue(standWolf.isOrderedToSit() && standCat.isOrderedToSit() && standParrot.isOrderedToSit(),
                "/pet sit sits eligible standing pets");
            c.assertTrue(!otherWolf.isOrderedToSit(), "/pet sit ignores other player's wolf");
            c.assertTrue(!friendWolf.isOrderedToSit(), "/pet sit ignores convergence_friend wolf");
            c.assertTrue(!agentWolf.isOrderedToSit(), "/pet sit ignores infinity_agent wolf");

            // /pet stand un-sits owner's sitting wolf so subsequent /pet recall moves it.
            CmdResult stand = s.runCmd(ownerJoined, "pet stand");
            c.assertTrue(stand.code() > 0, "/pet stand succeeds");
            c.assertTrue(!sittingWolf.isOrderedToSit(), "/pet stand un-sits sitting wolf");

            s.clearModeCooldown(owner, GameModes.Mode.SURVIVAL);
            CmdResult recallAgain = s.runCmd(ownerJoined, "pet recall");
            c.assertTrue(recallAgain.code() > 0, "Second /pet recall succeeds after /pet stand and cooldown expiry");
            assertRecalled(c, sittingWolf, owner, sittingStart, "previously sitting wolf after /pet stand");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void safeFloorHazardsWorldBorderAndUnloadedChunkGuards(GameTestHelper c) {
        run(c, s -> {
            Joined joined = s.joinSurvivor("pet-safe", 4, 3);
            ServerPlayer p = joined.player;

            Wolf wolf = s.spawnWolf(p, 12.5, 2.0, 3.5);
            Vec3 wolfStart = wolf.position();

            // Phase A: surround player with hazards (lava, magma, fire, sweet berry bush, powder snow)
            // and solid suffocating walls so NO safe landing spot exists around the player.
            BlockState[] hazards = {
                Blocks.LAVA.defaultBlockState(),
                Blocks.MAGMA_BLOCK.defaultBlockState(),
                Blocks.FIRE.defaultBlockState(),
                Blocks.SWEET_BERRY_BUSH.defaultBlockState(),
                Blocks.POWDER_SNOW.defaultBlockState()
            };
            int idx = 0;
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    BlockState h = hazards[idx++ % hazards.length];
                    if (h.is(Blocks.MAGMA_BLOCK)) {
                        s.set(4 + dx, 1, 3 + dz, Blocks.MAGMA_BLOCK.defaultBlockState());
                        s.set(4 + dx, 2, 3 + dz, Blocks.STONE.defaultBlockState());
                    } else {
                        s.set(4 + dx, 2, 3 + dz, h);
                    }
                    // Block dy = 0, 1, and 2 landing candidates and their headroom.
                    s.set(4 + dx, 3, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.set(4 + dx, 4, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.set(4 + dx, 5, 3 + dz, Blocks.STONE.defaultBlockState());
                }
            }

            // Confirm no cooldown is consumed when recall finds no safe landing (universal refusal invariant).
            CompoundTag nbtBeforeHazard = GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).copy();
            long preHazardWolves = countEntitiesOfType(s.level, Wolf.class);
            int hazardFarCx = p.chunkPosition().x() + 48;
            int hazardFarCz = p.chunkPosition().z() + 48;
            c.assertTrue(s.level.getChunkSource().getChunkNow(hazardFarCx, hazardFarCz) == null,
                "Precondition: hazard cold chunk unloaded");
            boolean hadCooldownBefore = nbtBeforeHazard
                .getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL").contains("last_recall_tick");
            c.assertTrue(!hadCooldownBefore, "No recall cooldown recorded before hazard test");

            CmdResult hazardRecall = s.runCmd(joined, "pet recall");
            c.assertTrue(hazardRecall.code() == 0, "/pet recall refuses when no safe landing exists");
            assertUnchanged(c, wolf, wolfStart, "wolf during hazard refusal");
            c.assertValueEqual(countEntitiesOfType(s.level, Wolf.class), preHazardWolves, "Hazard refusal spawns zero wolves");
            c.assertTrue(GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(nbtBeforeHazard),
                "Hazard refusal makes zero NBT mutations");
            c.assertTrue(s.level.getChunkSource().getChunkNow(hazardFarCx, hazardFarCz) == null,
                "Hazard refusal loads zero cold chunks");
            boolean hasCooldownAfter = GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY)
                .getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL").contains("last_recall_tick");
            c.assertTrue(!hasCooldownAfter, "Failed hazard recall must NOT consume cooldown");

            // Restore safe stone floor.
            s.clearArena();

            // Phase B: World border refusal (save/restore original border in finally & onClose).
            WorldBorder border = s.level.getWorldBorder();
            double oldCenterX = border.getCenterX();
            double oldCenterZ = border.getCenterZ();
            double oldSize = border.getSize();
            s.onClose(() -> {
                border.setCenter(oldCenterX, oldCenterZ);
                border.setSize(oldSize);
            });
            try {
                BlockPos pPos = p.blockPosition();
                border.setCenter(pPos.getX() + 0.5, pPos.getZ() + 0.5);
                border.setSize(1.5); // Wolf at distance is outside border; no adjacent safe ring inside.
                CmdResult borderRecall = s.runCmd(joined, "pet recall");
                c.assertTrue(borderRecall.code() == 0, "/pet recall refuses when pet/destination is outside world border");
                assertUnchanged(c, wolf, wolfStart, "wolf during world border refusal");
            } finally {
                border.setCenter(oldCenterX, oldCenterZ);
                border.setSize(oldSize);
            }

            // Phase C: Cold chunk boundary + areEntitiesLoaded proof — distant unloaded chunks MUST remain unloaded.
            int farCx = p.chunkPosition().x() + 48;
            int farCz = p.chunkPosition().z() + 48;
            int negCx = p.chunkPosition().x() - 48;
            int negCz = p.chunkPosition().z() - 48;
            long farChunkKey = ChunkPos.pack(farCx, farCz);
            long negChunkKey = ChunkPos.pack(negCx, negCz);
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Precondition: far positive chunk is unloaded");
            c.assertTrue(s.level.getChunkSource().getChunkNow(negCx, negCz) == null,
                "Precondition: far negative chunk is unloaded");
            c.assertTrue(!s.level.areEntitiesLoaded(farChunkKey), "Precondition: far positive entities unloaded");
            c.assertTrue(!s.level.areEntitiesLoaded(negChunkKey), "Precondition: far negative entities unloaded");

            CmdResult listRes = s.runCmd(joined, "pet list");
            c.assertTrue(listRes.code() > 0, "/pet list runs cleanly near unloaded distant chunks");
            CmdResult sitRes = s.runCmd(joined, "pet sit");
            c.assertTrue(sitRes.code() > 0, "/pet sit runs cleanly near unloaded distant chunks");
            CmdResult standRes = s.runCmd(joined, "pet stand");
            c.assertTrue(standRes.code() > 0, "/pet stand runs cleanly near unloaded distant chunks");
            PetRecallWhistle.findSafeLanding(p, wolf, Set.of());
            c.assertTrue(!PetRecallWhistle.isChunkAndEntitiesLoaded(s.level, farCx, farCz),
                "isChunkAndEntitiesLoaded reports false for far unloaded chunk");
            c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, wolf, new BlockPos((farCx << 4) + 8, 2, (farCz << 4) + 8)),
                "isSafeLandingSpot refuses far unloaded chunk without loading it");
            CmdResult okRecall = s.runCmd(joined, "pet recall");
            c.assertTrue(okRecall.code() > 0, "/pet recall succeeds once safe floor and border are restored");
            assertRecalled(c, wolf, p, wolfStart, "wolf after safe floor & border restored");

            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Postcondition: /pet commands and findSafeLanding must NOT load far positive chunk");
            c.assertTrue(s.level.getChunkSource().getChunkNow(negCx, negCz) == null,
                "Postcondition: /pet commands and findSafeLanding must NOT load far negative chunk");
            c.assertTrue(!s.level.areEntitiesLoaded(farChunkKey),
                "Postcondition: far positive chunk entities remain unloaded");
            c.assertTrue(!s.level.areEntitiesLoaded(negChunkKey),
                "Postcondition: far negative chunk entities remain unloaded");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void friendlyFireProtectionNeverInvulnerableAndExemptions(GameTestHelper c) {
        run(c, s -> {
            Joined ownerJoined = s.joinSurvivor("pet-prot", 2, 2);
            Joined otherJoined = s.joinSurvivor("pet-foe", 6, 2);
            ServerPlayer owner = ownerJoined.player;
            ServerPlayer other = otherJoined.player;

            Wolf ownWolf = s.spawnWolf(owner, 3.5, 2.0, 2.5);
            Cat ownCat = s.spawnCat(owner, 3.5, 2.0, 3.5);
            Parrot ownParrot = s.spawnParrot(owner, 3.5, 2.0, 1.5);
            Wolf otherWolf = s.spawnWolf(other, 6.5, 2.0, 3.5);
            Wolf friendWolf = s.spawnWolf(owner, 4.5, 2.0, 4.5);
            friendWolf.addTag(PetRecallWhistle.FRIEND_TAG);
            Wolf agentWolf = s.spawnWolf(owner, 4.5, 2.0, 5.5);
            agentWolf.addTag(PetRecallWhistle.AGENT_TAG);
            Zombie zombie = s.spawnZombie(2.5, 2.0, 4.5);

            // Ensure none are invulnerable initially.
            c.assertTrue(!ownWolf.isInvulnerable() && !ownCat.isInvulnerable() && !ownParrot.isInvulnerable(),
                "Spawned pets start non-invulnerable");

            // Default OFF: owner melee attack damages own wolf.
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "Protection defaults to OFF");
            DamageSource ownerMelee = s.level.damageSources().playerAttack(owner);
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(ownWolf, ownerMelee, 2.0f),
                "Default OFF allows owner melee damage");
            float hpBefore = ownWolf.getHealth();
            ownWolf.hurtServer(s.level, ownerMelee, 2.0f);
            c.assertTrue(ownWolf.getHealth() < hpBefore, "Owner actually damaged own wolf when protection OFF");

            // Enable /pet protect on.
            CmdResult on = s.runCmd(ownerJoined, "pet protect on");
            c.assertTrue(on.code() > 0 && PetRecallWhistle.settings(owner).protect(), "/pet protect on enables protection");
            c.assertTrue(!ownWolf.isInvulnerable() && !ownCat.isInvulnerable() && !ownParrot.isInvulnerable(),
                "/pet protect on MUST NOT call setInvulnerable(true)");

            // Owner melee blocked for wolf, cat, parrot.
            for (TamableAnimal pet : List.of(ownWolf, ownCat, ownParrot)) {
                float before = pet.getHealth();
                c.assertTrue(!ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(pet, ownerMelee, 4.0f),
                    "Protected owner melee blocked on " + pet.getType());
                pet.hurtServer(s.level, ownerMelee, 4.0f);
                c.assertTrue(pet.getHealth() == before, "Protected pet HP unchanged after owner melee on " + pet.getType());
                c.assertTrue(!pet.isInvulnerable(), "Pet remains non-invulnerable after blocked melee");
            }

            // Owner-shot Arrow blocked.
            Arrow arrow = new Arrow(s.level, owner, new ItemStack(Items.ARROW), new ItemStack(Items.BOW));
            arrow.setOwner(owner);
            s.track(arrow);
            DamageSource ownerArrow = s.level.damageSources().arrow(arrow, owner);
            float wolfHp = ownWolf.getHealth();
            c.assertTrue(!ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(ownWolf, ownerArrow, 5.0f),
                "Protected owner arrow blocked on own wolf");
            ownWolf.hurtServer(s.level, ownerArrow, 5.0f);
            c.assertTrue(ownWolf.getHealth() == wolfHp, "Own wolf HP unchanged after blocked owner arrow");
            c.assertTrue(!ownWolf.isInvulnerable(), "Wolf remains non-invulnerable after blocked arrow");

            // Hostile Zombie STILL damages protected wolf (fresh wolf avoids vanilla hurt i-frames).
            Wolf zombieTargetWolf = s.spawnWolf(owner, 2.5, 2.0, 3.5);
            DamageSource zombieHit = s.level.damageSources().mobAttack(zombie);
            float zombieTargetHp = zombieTargetWolf.getHealth();
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(zombieTargetWolf, zombieHit, 2.0f),
                "Hostile Zombie damage NOT blocked by friendly-fire protection");
            zombieTargetWolf.hurtServer(s.level, zombieHit, 2.0f);
            c.assertTrue(zombieTargetWolf.getHealth() < zombieTargetHp, "Hostile Zombie actually damaged protected wolf");

            // Another player STILL damages owner's protected wolf.
            Wolf otherAttackerTarget = s.spawnWolf(owner, 5.5, 2.0, 2.5);
            DamageSource otherHit = s.level.damageSources().playerAttack(other);
            float otherAttackerHp = otherAttackerTarget.getHealth();
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(otherAttackerTarget, otherHit, 2.0f),
                "Other player damage NOT blocked by owner's protection");
            otherAttackerTarget.hurtServer(s.level, otherHit, 2.0f);
            c.assertTrue(otherAttackerTarget.getHealth() < otherAttackerHp, "Other player actually damaged protected wolf");

            // Owner hitting another player's wolf STILL deals damage.
            float otherHp = otherWolf.getHealth();
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(otherWolf, ownerMelee, 2.0f),
                "Owner hitting another player's wolf NOT blocked");
            otherWolf.hurtServer(s.level, ownerMelee, 2.0f);
            c.assertTrue(otherWolf.getHealth() < otherHp, "Owner actually damaged another player's wolf");

            // convergence_friend and infinity_agent tags are NOT intercepted by PetRecallWhistle.
            for (Wolf tagged : List.of(friendWolf, agentWolf)) {
                float before = tagged.getHealth();
                c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(tagged, ownerMelee, 2.0f),
                    "Tagged companion must not be intercepted by PetRecallWhistle");
                tagged.hurtServer(s.level, ownerMelee, 2.0f);
                c.assertTrue(tagged.getHealth() < before, "Tagged companion damage was not blocked by PetRecallWhistle");
            }

            // /pet protect status succeeds cleanly.
            CmdResult status = s.runCmd(ownerJoined, "pet protect status");
            c.assertTrue(status.code() > 0, "/pet protect status succeeds");
            assertContainsLower(c, status.allText(), "on", "Status reports ON");

            // Administrative / BYPASSES_INVULNERABILITY (/kill) removal STILL succeeds while protection is ON.
            Wolf adminWolf = s.spawnWolf(owner, 4.5, 2.0, 1.5);
            c.assertTrue(!adminWolf.isInvulnerable(), "Protected wolf for admin removal is not invulnerable");
            DamageSource adminKill = s.level.damageSources().genericKill();
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(adminWolf, adminKill, 1000.0f),
                "BYPASSES_INVULNERABILITY damage allowed while owner protection ON");
            adminWolf.hurtServer(s.level, adminKill, 1000.0f);
            c.assertTrue(!adminWolf.isAlive() || adminWolf.isRemoved(),
                "Administrative genericKill removes protected wolf cleanly");

            // /pet protect off restores owner damage.
            CmdResult off = s.runCmd(ownerJoined, "pet protect off");
            c.assertTrue(off.code() > 0 && !PetRecallWhistle.settings(owner).protect(), "/pet protect off disables protection");
            Wolf offWolf = s.spawnWolf(owner, 3.5, 2.0, 4.5);
            float beforeOff = offWolf.getHealth();
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(offWolf, ownerMelee, 2.0f),
                "After /pet protect off, owner melee damage is allowed again");
            offWolf.hurtServer(s.level, ownerMelee, 2.0f);
            c.assertTrue(offWolf.getHealth() < beforeOff, "After /pet protect off, owner damages own wolf again");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void cooldownOverflowModeIsolationPersistenceAndMalformedNbt(GameTestHelper c) {
        run(c, s -> {
            // Direct unit tests for overflow-safe long cooldown math.
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(120L, 100L) == 80L, "Active cooldown 120-100 => 80");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(200L, 100L) == 0L, "Exact boundary => 0");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(250L, 100L) == 0L, "Expired => 0");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(100L, Long.MAX_VALUE) == 0L, "Future MAX_VALUE => no lockout");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(50L, -10L) == 0L, "Negative lastRecallTick => 0");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(-5L, 10L) == 0L, "Negative now => 0");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(Long.MAX_VALUE, Long.MAX_VALUE - 20L) == 80L,
                "Near MAX_VALUE active cooldown does not overflow");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(Long.MAX_VALUE, Long.MAX_VALUE - 100L) == 0L,
                "Near MAX_VALUE exact expiry => 0");
            c.assertTrue(PetRecallWhistle.remainingCooldownTicks(Long.MIN_VALUE, Long.MIN_VALUE) == 0L,
                "MIN_VALUE does not overflow");

            Joined joined = s.joinSurvivor("pet-cfg", 2, 2);
            ServerPlayer p = joined.player;
            Wolf wolf = s.spawnWolf(p, 12.5, 2.0, 2.5);
            Vec3 farStart = wolf.position();

            // Real command cooldown enforcement.
            CmdResult first = s.runCmd(joined, "pet recall");
            c.assertTrue(first.code() > 0, "First /pet recall succeeds");
            assertRecalled(c, wolf, p, farStart, "first recall wolf");

            wolf.setPos(farStart.x, farStart.y, farStart.z);
            CmdResult second = s.runCmd(joined, "pet recall");
            c.assertTrue(second.code() == 0, "Immediate second /pet recall refused by cooldown");
            assertUnchanged(c, wolf, farStart, "wolf during active cooldown");

            // Future MAX_VALUE timestamp must NOT permanently lock out recall.
            s.setModeCooldown(p, GameModes.Mode.SURVIVAL, Long.MAX_VALUE);
            CmdResult afterFuture = s.runCmd(joined, "pet recall");
            c.assertTrue(afterFuture.code() > 0, "Future Long.MAX_VALUE last_recall_tick does not lock out recall");
            assertRecalled(c, wolf, p, farStart, "wolf after MAX_VALUE cooldown");

            // Negative timestamp must NOT lock out recall.
            wolf.setPos(farStart.x, farStart.y, farStart.z);
            s.setModeCooldown(p, GameModes.Mode.SURVIVAL, -10L);
            CmdResult afterNeg = s.runCmd(joined, "pet recall");
            c.assertTrue(afterNeg.code() > 0, "Negative last_recall_tick does not lock out recall");
            assertRecalled(c, wolf, p, farStart, "wolf after negative cooldown");

            // Expired timestamp via overworld gameTime works.
            wolf.setPos(farStart.x, farStart.y, farStart.z);
            s.clearModeCooldown(p, GameModes.Mode.SURVIVAL);
            CmdResult afterExpired = s.runCmd(joined, "pet recall");
            c.assertTrue(afterExpired.code() > 0, "Expired overworld gameTime cooldown allows recall");

            // Idempotent /pet protect on twice.
            CmdResult on1 = s.runCmd(joined, "pet protect on");
            CmdResult on2 = s.runCmd(joined, "pet protect on");
            c.assertTrue(on1.code() > 0 && on2.code() > 0 && PetRecallWhistle.settings(p).protect(),
                "Idempotent /pet protect on twice succeeds");

            // Real disconnect -> PlayerPersistence disk reload -> reconnect persists protect=true
            // AND preserves exact original pet UUID without cloning/reconstruction.
            UUID wolfUuidBeforeReload = wolf.getUUID();
            long wolfCountBeforeReload = countEntitiesOfType(s.level, Wolf.class);
            s.reconnect(joined, reloaded -> {
                ServerPlayer rp = reloaded.player;
                c.assertTrue(PetRecallWhistle.settings(rp).protect(),
                    "protect=true persisted across disconnect/disk reload/reconnect");
                c.assertTrue(s.level.getEntity(wolfUuidBeforeReload) == wolf && wolf.getUUID().equals(wolfUuidBeforeReload),
                    "Original wolf UUID & entity preserved across owner disconnect/reload/reconnect");
                c.assertValueEqual(countEntitiesOfType(s.level, Wolf.class), wolfCountBeforeReload,
                    "Zero duplicate wolves created across owner reload");

                // Mode-keyed isolation: switch to HARDCORE and confirm Survival protect & cooldown do NOT leak.
                s.onClose(() -> GameModes.cancelPending(rp));
                GameModes.switchNow(rp, GameModes.Mode.HARDCORE, null);
                s.await("switch to HARDCORE", 200,
                    () -> GameModes.current(rp) == GameModes.Mode.HARDCORE
                        && GameModes.of(rp.level()) == GameModes.Mode.HARDCORE,
                    () -> {
                        var hcSettings = PetRecallWhistle.settings(rp);
                        c.assertTrue(!hcSettings.protect(),
                            "Survival protect=true must NOT leak into HARDCORE");
                        long survTick = GameModes.state(rp).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY)
                            .getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                            .getLongOr("last_recall_tick", -1L);
                        c.assertTrue(survTick < 0 || hcSettings.lastRecallTick() != survTick,
                            "Survival last_recall_tick must NOT leak into HARDCORE");

                        // Unknown future NBT (format = 99) fails closed & stays byte-for-byte untouched.
                        Wolf hcWolf = EntityTypes.WOLF.create(rp.level(), EntitySpawnReason.COMMAND);
                        c.assertTrue(hcWolf != null, "Created Hardcore wolf");
                        hcWolf.setPos(rp.getX() + 2.0, rp.getY(), rp.getZ());
                        hcWolf.setNoAi(true);
                        hcWolf.tame(rp);
                        rp.level().addFreshEntity(hcWolf);
                        s.track(hcWolf);

                        CompoundTag future = new CompoundTag();
                        future.putInt("format", 99);
                        future.putString("future_field", "preserve-me");
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, future.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, future, "future format=99");

                        // Malformed nested protect as StringTag.
                        CompoundTag badProtectStr = new CompoundTag();
                        badProtectStr.putInt("format", 1);
                        CompoundTag m1 = new CompoundTag();
                        CompoundTag hc1 = new CompoundTag();
                        hc1.put("protect", StringTag.valueOf("yes"));
                        m1.put("HARDCORE", hc1);
                        badProtectStr.put("modes", m1);
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, badProtectStr.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, badProtectStr, "protect as StringTag");

                        // Malformed nested protect as ByteTag(2).
                        CompoundTag badProtectByte = new CompoundTag();
                        badProtectByte.putInt("format", 1);
                        CompoundTag m2 = new CompoundTag();
                        CompoundTag hc2 = new CompoundTag();
                        hc2.put("protect", ByteTag.valueOf((byte) 2));
                        m2.put("HARDCORE", hc2);
                        badProtectByte.put("modes", m2);
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, badProtectByte.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, badProtectByte, "protect as ByteTag(2)");

                        // Malformed nested last_recall_tick as IntTag.
                        CompoundTag badTickInt = new CompoundTag();
                        badTickInt.putInt("format", 1);
                        CompoundTag m3 = new CompoundTag();
                        CompoundTag hc3 = new CompoundTag();
                        hc3.put("last_recall_tick", IntTag.valueOf(42));
                        m3.put("HARDCORE", hc3);
                        badTickInt.put("modes", m3);
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, badTickInt.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, badTickInt, "last_recall_tick as IntTag");

                        // Malformed modes as StringTag.
                        CompoundTag badModes = new CompoundTag();
                        badModes.putInt("format", 1);
                        badModes.put("modes", StringTag.valueOf("broken"));
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, badModes.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, badModes, "modes as StringTag");

                        s.succeed();
                    });
            });
        });
    }

    private static void assertFailClosedPreserved(
            GameTestHelper c, Scenario s, NativeSessionFixture.Joined joined, Wolf ownWolf, CompoundTag expected, String label) {
        ServerPlayer p = joined.player;
        c.assertTrue(!PetRecallWhistle.writable(p), label + ": writable must be false");
        c.assertTrue(!PetRecallWhistle.settings(p).protect(), label + ": protect must fail closed (false)");
        DamageSource melee = p.level().damageSources().playerAttack(p);
        c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(ownWolf, melee, 2.0f),
            label + ": ALLOW_DAMAGE must fail closed (not block damage)");
        CmdResult on = s.runCmd(joined, "pet protect on");
        c.assertTrue(on.code() == 0, label + ": /pet protect on must refuse");
        CmdResult rec = s.runCmd(joined, "pet recall");
        c.assertTrue(rec.code() == 0, label + ": /pet recall must refuse");
        c.assertTrue(GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(expected),
            label + ": raw CompoundTag must stay byte-for-byte identical");
    }

    @GameTest(maxTicks = 1200)
    public void menuHardeningAndClickValidation(GameTestHelper c) {
        run(c, s -> {
            Joined ownerJoined = s.joinSurvivor("pet-menu", 2, 2);
            Joined otherJoined = s.joinSurvivor("pet-guest", 6, 2);
            ServerPlayer owner = ownerJoined.player;
            ServerPlayer other = otherJoined.player;

            Wolf wolf = s.spawnWolf(owner, 12.5, 2.0, 2.5);
            Vec3 farStart = wolf.position();

            // /pet opens the guarded 27-slot menu.
            CmdResult openBare = s.runCmd(ownerJoined, "pet");
            c.assertTrue(openBare.code() > 0 && openBare.openedScreen(), "/pet opens menu screen");
            c.assertTrue(owner.containerMenu != owner.inventoryMenu, "/pet switched containerMenu");
            owner.closeContainer();
            c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Closed /pet menu");

            // /pet menu opens the same 27-slot menu.
            CmdResult openMenu = s.runCmd(ownerJoined, "pet menu");
            c.assertTrue(openMenu.code() > 0 && openMenu.openedScreen(), "/pet menu opens menu screen");
            AbstractContainerMenu menu = owner.containerMenu;
            c.assertTrue(menu != owner.inventoryMenu, "/pet menu switched containerMenu");
            ItemStack protectIconBefore = menu.getSlot(PetRecallWhistle.MENU_SLOT_PROTECT).getItem().copy();
            c.assertTrue(!protectIconBefore.isEmpty(), "Protect slot has an icon item");

            // Valid PICKUP click on MENU_SLOT_PROTECT toggles OFF -> ON -> OFF.
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(PetRecallWhistle.settings(owner).protect(), "Menu click toggled protect ON");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "Menu click toggled protect OFF");

            // Invalid clicks MUST be refused without stealing menu items into inventory or mutating state.
            ItemStack stick = new ItemStack(Items.STICK, 1);
            menu.setCarried(stick.copy());
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "Non-empty cursor click refused");
            c.assertTrue(menu.getCarried().is(Items.STICK), "Cursor stick preserved");
            menu.setCarried(ItemStack.EMPTY);

            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.THROW, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "THROW click refused");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.SWAP, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "SWAP click refused");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.CLONE, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "CLONE click refused");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.QUICK_CRAFT, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "QUICK_CRAFT click refused");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP_ALL, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "PICKUP_ALL click refused");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 2, ContainerInput.PICKUP, owner);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "Invalid button 2 click refused");
            menu.clicked(-1, 0, ContainerInput.PICKUP, owner);
            menu.clicked(-999, 0, ContainerInput.PICKUP, owner);
            menu.clicked(999, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(!menu.getSlot(PetRecallWhistle.MENU_SLOT_PROTECT).getItem().isEmpty(), "Menu item not stolen");
            c.assertTrue(menu.quickMoveStack(owner, PetRecallWhistle.MENU_SLOT_RECALL).isEmpty(),
                "quickMoveStack returns EMPTY");
            for (int invSlot = 0; invSlot < owner.getInventory().getContainerSize(); invSlot++) {
                c.assertTrue(owner.getInventory().getItem(invSlot).isEmpty(),
                    "Zero menu icons leaked into player inventory slot " + invSlot);
            }
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, other);
            c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "Foreign player click refused");

            // Valid menu actions: recall, sit, stand, list, close.
            menu.clicked(PetRecallWhistle.MENU_SLOT_RECALL, 0, ContainerInput.PICKUP, owner);
            assertRecalled(c, wolf, owner, farStart, "menu recall wolf");

            menu.clicked(PetRecallWhistle.MENU_SLOT_SIT, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(wolf.isOrderedToSit(), "Menu sit button sits wolf");

            menu.clicked(PetRecallWhistle.MENU_SLOT_STAND, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(!wolf.isOrderedToSit(), "Menu stand button stands wolf");

            menu.clicked(PetRecallWhistle.MENU_SLOT_LIST, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(owner.containerMenu == menu, "Menu list button refreshes in place");

            menu.clicked(PetRecallWhistle.MENU_SLOT_CLOSE, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Menu close button closes screen");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeScreenSleepingSpectatorSilentAndSanitizerGuards(GameTestHelper c) {
        run(c, s -> {
            Joined joined = s.joinSurvivor("pet-guard", 2, 2);
            ServerPlayer p = joined.player;
            Wolf wolf = s.spawnWolf(p, 12.5, 2.0, 2.5);
            Vec3 farStart = wolf.position();

            // 1. Adventure mode refused cleanly (universal refusal invariant).
            CompoundTag guardNbtBefore = GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).copy();
            long guardWolvesBefore = countEntitiesOfType(s.level, Wolf.class);
            int guardFarCx = p.chunkPosition().x() + 48;
            int guardFarCz = p.chunkPosition().z() + 48;
            p.setGameMode(GameType.ADVENTURE);
            c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Adventure refuses /pet recall");
            c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Adventure refuses /pet protect on");
            c.assertTrue(s.runCmd(joined, "pet protect status").code() == 0, "Adventure refuses /pet protect status");
            c.assertTrue(s.runCmd(joined, "pet menu").code() == 0, "Adventure refuses /pet menu");
            assertUnchanged(c, wolf, farStart, "wolf during adventure refusal");
            c.assertTrue(GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(guardNbtBefore),
                "Adventure refusal makes zero NBT mutations");
            c.assertValueEqual(countEntitiesOfType(s.level, Wolf.class), guardWolvesBefore,
                "Adventure refusal spawns zero wolves");
            c.assertTrue(s.level.getChunkSource().getChunkNow(guardFarCx, guardFarCz) == null,
                "Adventure refusal loads zero cold chunks");
            p.setGameMode(GameType.SURVIVAL);

            // 2. Spectator mode gets SILENT refusals (zero messages, no screen opened).
            p.setGameMode(GameType.SPECTATOR);
            CmdResult specRecall = s.runCmd(joined, "pet recall");
            CmdResult specProt = s.runCmd(joined, "pet protect on");
            CmdResult specMenu = s.runCmd(joined, "pet menu");
            c.assertTrue(specRecall.code() == 0 && specRecall.empty(), "Spectator /pet recall is silently refused");
            c.assertTrue(specProt.code() == 0 && specProt.empty(), "Spectator /pet protect on is silently refused");
            c.assertTrue(specMenu.code() == 0 && specMenu.empty() && p.containerMenu == p.inventoryMenu,
                "Spectator /pet menu is silently refused");
            assertUnchanged(c, wolf, farStart, "wolf during spectator refusal");
            c.assertTrue(GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(guardNbtBefore),
                "Spectator refusal makes zero NBT mutations");
            p.setGameMode(GameType.SURVIVAL);

            // 3. Mismatched mode/world, unrecognized world/mode helper, and invalid saved mode string.
            c.assertTrue(PetRecallWhistle.isRecognizedWorldForMode(s.level, GameModes.Mode.SURVIVAL),
                "Survival world recognized for SURVIVAL mode");
            c.assertTrue(!PetRecallWhistle.isRecognizedWorldForMode(s.level, GameModes.Mode.HARDCORE),
                "Survival world rejected for HARDCORE mode");
            c.assertTrue(!PetRecallWhistle.isRecognizedWorldForMode(s.level, GameModes.Mode.CREATIVE),
                "Survival world rejected for CREATIVE mode");
            String originalMode = GameModes.state(p).getStringOr("active", "SURVIVAL");
            s.onClose(() -> GameModes.state(p).putString("active", originalMode));
            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Mismatched mode refuses /pet recall");
            c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Mismatched mode refuses /pet protect on");
            GameModes.state(p).putString("active", "INVALID_MODE");
            c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Invalid mode refuses /pet recall safely");
            c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Invalid mode refuses /pet protect on safely");
            GameModes.state(p).putString("active", originalMode);

            // 4. Open container screen & non-empty inventory cursor refused.
            p.openMenu(new SimpleMenuProvider(
                (syncId, inv, pl) -> ChestMenu.threeRows(syncId, inv, new SimpleContainer(27)),
                Component.literal("Test Chest")));
            var openChest = p.containerMenu;
            try {
                c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Open container refuses /pet recall");
                c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Open container refuses /pet protect on");
                c.assertTrue(p.containerMenu == openChest, "Existing container screen stays intact");
            } finally {
                p.closeContainer();
            }

            p.inventoryMenu.setCarried(new ItemStack(Items.APPLE, 1));
            try {
                c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Non-empty cursor refuses /pet recall");
                c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Non-empty cursor refuses /pet protect on");
            } finally {
                p.inventoryMenu.setCarried(ItemStack.EMPTY);
            }

            // 5. Sleeping player refused (real bed blocks).
            BlockPos foot = s.set(2, 2, 4, Blocks.BED.red().defaultBlockState()
                .setValue(BedBlock.FACING, Direction.SOUTH).setValue(BedBlock.PART, BedPart.FOOT));
            s.set(2, 2, 5, Blocks.BED.red().defaultBlockState()
                .setValue(BedBlock.FACING, Direction.SOUTH).setValue(BedBlock.PART, BedPart.HEAD));
            p.startSleeping(foot);
            s.onClose(() -> { if (p.isSleeping()) p.stopSleeping(); });
            c.assertTrue(p.isSleeping(), "Setup sleeping player");
            try {
                c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Sleeping player refuses /pet recall");
                c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Sleeping player refuses /pet protect on");
            } finally {
                if (p.isSleeping()) p.stopSleeping();
            }

            // 6. Sanitizer strips §. pairs, stray §, ISO controls, FORMAT (bidi/zwsp), and PUA (U+E000-U+F8FF).
            String dirty = "§kSecret§lName\u202E\u200B\u2066\n\r\t\u0007\u0000§\uE000\uE100\uF8FF";
            c.assertValueEqual(PetRecallWhistle.sanitize(dirty), "SecretName",
                "sanitize strips §., stray §, ISO control, FORMAT, and PUA U+E000-U+F8FF");

            String longEmoji = "§a" + "\uD83D\uDC3A".repeat(140) + "\u202E\uE001";
            String capped = PetRecallWhistle.capOverlay(longEmoji);
            c.assertTrue(capped.codePointCount(0, capped.length()) == PetRecallWhistle.MAX_OVERLAY_CODE_POINTS,
                "capOverlay caps at exactly 120 code points without splitting surrogate pairs");
            c.assertTrue(capped.codePoints().noneMatch(cp ->
                    cp == '§' || Character.isISOControl(cp)
                        || Character.getType(cp) == Character.FORMAT
                        || (cp >= 0xE000 && cp <= 0xF8FF)),
                "capOverlay output contains no §, control, FORMAT, or PUA code points");
            for (int i = 0; i < capped.length(); i++) {
                char ch = capped.charAt(i);
                if (Character.isHighSurrogate(ch)) {
                    c.assertTrue(i + 1 < capped.length() && Character.isLowSurrogate(capped.charAt(i + 1)),
                        "High surrogate must be paired");
                    i++;
                } else {
                    c.assertTrue(!Character.isLowSurrogate(ch), "No stray low surrogate");
                }
            }

            // Malicious pet custom name is sanitized in /pet list.
            wolf.setCustomName(Component.literal("§c\u202E\uE000BadWolf\u200B\n"));
            CmdResult listRes = s.runCmd(joined, "pet list");
            c.assertTrue(listRes.code() > 0, "/pet list succeeds with malicious custom name");
            String listText = listRes.allText();
            assertContainsLower(c, listText, "badwolf", "Sanitized pet name still legible in /pet list");
            c.assertTrue(listText.codePoints().noneMatch(cp ->
                    cp == '§' || cp == '\u202E' || cp == '\u200B' || (cp >= 0xE000 && cp <= 0xF8FF)),
                "/pet list stripped formatting, bidi, zwsp, and PUA from custom pet name");

            // 7. Refusal rate-limit: use a fresh player so first refusal emits (1 chat + 1 overlay)
            // and an immediate duplicate refusal on the same tick is suppressed (0 messages).
            Joined rateJoined = s.joinSurvivor("pet-rate", 6, 2);
            rateJoined.player.setGameMode(GameType.ADVENTURE);
            CmdResult r1 = s.runCmd(rateJoined, "pet recall");
            CmdResult r2 = s.runCmd(rateJoined, "pet recall");
            c.assertTrue(r1.code() == 0 && r2.code() == 0, "Both Adventure recalls refused");
            c.assertTrue(r1.chat().size() == 1 && r1.overlay().size() == 1,
                "First refusal emits 1 chat + 1 overlay (got chat=" + r1.chat().size() + ", overlay=" + r1.overlay().size() + ")");
            c.assertTrue(r2.chat().isEmpty() && r2.overlay().isEmpty(),
                "Refusal rate-limit suppresses duplicate refusal within 1s (got chat=" + r2.chat().size() + ", overlay=" + r2.overlay().size() + ")");

            // 8. Stale / disconnected player refused safely.
            ServerPlayer stale = p;
            UUID staleId = p.getUUID();
            s.reconnect(joined, reloaded -> {
                c.assertTrue(stale.hasDisconnected() || s.server.getPlayerList().getPlayer(staleId) != stale,
                    "Old player instance is stale after reconnect");
                c.assertTrue(!PetRecallWhistle.isCurrentPlayer(stale), "Stale player fails isCurrentPlayer");
                c.assertTrue(!PetRecallWhistle.canUse(stale, false), "Stale player fails canUse");
                c.assertValueEqual(PetRecallWhistle.recall(stale), 0, "Stale recall refused");
                c.assertValueEqual(PetRecallWhistle.setProtect(stale, true), 0, "Stale setProtect refused");
                c.assertValueEqual(PetRecallWhistle.openMenu(stale), 0, "Stale openMenu refused");
                c.assertTrue(PetRecallWhistle.isCurrentPlayer(reloaded.player), "Reconnected player is current");
                s.succeed();
            });
        });
    }
}
