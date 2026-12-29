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
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.Attributes;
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
import net.minecraft.world.inventory.Slot;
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

        BlockPos setQuiet(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            saved.computeIfAbsent(pos, level::getBlockState);
            level.setBlock(pos, state, QUIET);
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
                code = GameTestCommands.execute(server,
                    command, joined.player.createCommandSourceStack());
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

    private static ItemStack[] snapshotInventory(ServerPlayer p) {
        var inv = p.getInventory();
        ItemStack[] snap = new ItemStack[inv.getContainerSize()];
        for (int i = 0; i < snap.length; i++) {
            snap[i] = inv.getItem(i).copy();
        }
        return snap;
    }

    private static void assertInventoryConserved(
            GameTestHelper c, ServerPlayer p, ItemStack[] invSnap, ItemStack offhandSnap, String label) {
        var inv = p.getInventory();
        c.assertValueEqual(inv.getContainerSize(), invSnap.length, label + ": inventory size unchanged");
        for (int i = 0; i < invSnap.length; i++) {
            c.assertTrue(ItemStack.matches(inv.getItem(i), invSnap[i]),
                label + ": inventory slot " + i + " must remain byte-for-byte conserved");
        }
        c.assertTrue(ItemStack.matches(p.getItemBySlot(EquipmentSlot.OFFHAND), offhandSnap),
            label + ": offhand must remain byte-for-byte conserved");
    }

    private static ItemStack[] snapshotMenu(AbstractContainerMenu menu) {
        ItemStack[] snap = new ItemStack[PetRecallWhistle.MENU_SIZE];
        for (int i = 0; i < snap.length; i++) {
            snap[i] = menu.getSlot(i).getItem().copy();
        }
        return snap;
    }

    private static void assertMenuUnchanged(
            GameTestHelper c, AbstractContainerMenu menu, ItemStack[] menuSnap, String label) {
        for (int i = 0; i < menuSnap.length; i++) {
            c.assertTrue(ItemStack.matches(menu.getSlot(i).getItem(), menuSnap[i]),
                label + ": virtual menu slot " + i + " must stay unchanged");
        }
    }

    private static CmdResult collectMenuPackets(Scenario s, Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        boolean[] openedScreen = {false};
        for (Packet<?> packet : joined.wire.drain()) {
            s.collectPackets(packet, chat, overlay, openedScreen);
        }
        return new CmdResult(0, chat, overlay, openedScreen[0]);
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
            // Make standing wolf angry at a nearby zombie to verify anger + target clear on recall ([P3-2]).
            Zombie angerTarget = s.spawnZombie(12.5, 2.0, 0.5);
            standWolf.setTarget(angerTarget);
            standWolf.setPersistentAngerTarget(EntityReference.of(angerTarget));
            standWolf.setTimeToRemainAngry(400L);
            c.assertTrue(standWolf.getTarget() == angerTarget && standWolf.isAngry(),
                "Precondition: standing wolf is angry and targeting zombie before recall");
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

            // Bidirectional leash: owner wolf holding another mob's lead MUST be skipped, lead intact.
            Wolf holderWolf = s.spawnWolf(owner, 10.5, 2.0, 4.0);
            Wolf heldMob = s.spawnWolf(null, 10.5, 2.0, 4.8);
            heldMob.setLeashedTo(holderWolf, true);
            c.assertTrue(heldMob.isLeashed() && heldMob.getLeashHolder() == holderWolf
                && !Leashable.leashableLeashedTo(holderWolf).isEmpty(),
                "Setup wolf holding another mob's lead");
            Vec3 holderStart = holderWolf.position();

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
            c.assertTrue(standWolf.getTarget() == null, "Recalled wolf target cleared");
            c.assertTrue(!standWolf.isAngry() && standWolf.getPersistentAngerTarget() == null,
                "Recalled wolf persistent anger cleared");

            assertUnchanged(c, sittingWolf, sittingStart, "sitting wolf");
            c.assertTrue(sittingWolf.isOrderedToSit(), "Sitting wolf stays sitting");

            assertUnchanged(c, leashedWolf, leashedStart, "leashed wolf");
            c.assertTrue(leashedWolf.isLeashed() && leashedWolf.getLeashHolder() == knot, "Leash remains intact");

            assertUnchanged(c, holderWolf, holderStart, "lead-holding wolf");
            c.assertTrue(heldMob.isLeashed() && heldMob.getLeashHolder() == holderWolf,
                "Reverse lead remains attached to holder wolf");

            assertUnchanged(c, ridingWolf, ridingStart, "riding wolf");
            c.assertTrue(ridingWolf.isPassenger() && ridingWolf.getVehicle() == boat, "Boat mount remains intact");

            assertUnchanged(c, friendWolf, friendStart, "convergence_friend wolf");
            assertUnchanged(c, agentWolf, agentStart, "infinity_agent wolf");
            assertUnchanged(c, otherWolf, otherStart, "other player's wolf");
            assertUnchanged(c, untamedWolf, untamedStart, "untamed wolf");

            String msg = recall.allText();
            assertContainsLower(c, msg, "3 recalled", "Recall breakdown recalled count");
            assertContainsLower(c, msg, "1 sitting", "Recall breakdown sitting count");
            assertContainsLower(c, msg, "2 leashed", "Recall breakdown leashed count (fence + holder)");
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
    public void portalHazardStackingCapAndBorderSpawnBox(GameTestHelper c) {
        run(c, s -> {
            Joined joined = s.joinSurvivor("pet-r2", 4, 3);
            ServerPlayer p = joined.player;

            // [P1-1] Surround player with solid walls EXCEPT a single NETHER_PORTAL over obsidian.
            // Use setQuiet + set AIR above before placing NETHER_PORTAL so updateShape does not pop it.
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    s.setQuiet(4 + dx, 1, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.setQuiet(4 + dx, 2, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.setQuiet(4 + dx, 3, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.setQuiet(4 + dx, 4, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.setQuiet(4 + dx, 5, 3 + dz, Blocks.STONE.defaultBlockState());
                }
            }
            s.setQuiet(5, 1, 3, Blocks.OBSIDIAN.defaultBlockState());
            s.setQuiet(5, 3, 3, Blocks.AIR.defaultBlockState());
            s.setQuiet(5, 4, 3, Blocks.AIR.defaultBlockState());
            BlockPos portalPos = s.setQuiet(5, 2, 3, Blocks.NETHER_PORTAL.defaultBlockState());
            c.assertTrue(s.level.getBlockState(portalPos).is(Blocks.NETHER_PORTAL),
                "Precondition: NETHER_PORTAL block placed intact next to player");

            Wolf w0 = s.spawnWolf(p, 12.5, 2.0, 3.5);
            Vec3 start0 = w0.position();
            c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, w0, portalPos),
                "[P1-1] isSafeLandingSpot must reject NETHER_PORTAL with open headroom");
            CompoundTag nbtBeforePortal = GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).copy();
            long savesBeforePortal = PetRecallWhistle.saveCount;
            CmdResult portalRecall = s.runCmd(joined, "pet recall");
            c.assertTrue(portalRecall.code() == 0, "[P1-1] /pet recall refuses when only tile is NETHER_PORTAL");
            assertUnchanged(c, w0, start0, "wolf during NETHER_PORTAL refusal");
            c.assertValueEqual(PetRecallWhistle.saveCount, savesBeforePortal,
                "[P1-1] NETHER_PORTAL refusal performs zero saves");
            c.assertTrue(GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(nbtBeforePortal),
                "[P1-1] NETHER_PORTAL refusal must NOT consume cooldown");

            // Individual hazards with OPEN AIR headroom above (prove isHazardousBlock rejects each one).
            BlockState[] individualHazards = {
                Blocks.LAVA.defaultBlockState(),
                Blocks.MAGMA_BLOCK.defaultBlockState(),
                Blocks.FIRE.defaultBlockState(),
                Blocks.SWEET_BERRY_BUSH.defaultBlockState(),
                Blocks.POWDER_SNOW.defaultBlockState(),
                Blocks.NETHER_PORTAL.defaultBlockState()
            };
            for (BlockState haz : individualHazards) {
                s.setQuiet(5, 3, 3, Blocks.AIR.defaultBlockState());
                s.setQuiet(5, 4, 3, Blocks.AIR.defaultBlockState());
                if (haz.is(Blocks.MAGMA_BLOCK)) {
                    s.setQuiet(5, 1, 3, Blocks.MAGMA_BLOCK.defaultBlockState());
                    s.setQuiet(5, 2, 3, Blocks.AIR.defaultBlockState());
                } else {
                    s.setQuiet(5, 1, 3, Blocks.STONE.defaultBlockState());
                    s.setQuiet(5, 2, 3, haz);
                }
                c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, w0, portalPos),
                    "Hazard with open AIR headroom must be rejected: " + haz.getBlock());
            }

            // [P1-2] Convert that single portal tile into the ONLY safe landing tile, spawn 4 standing wolves.
            s.setQuiet(5, 1, 3, Blocks.STONE.defaultBlockState());
            BlockPos singleSafe = s.setQuiet(5, 2, 3, Blocks.AIR.defaultBlockState());
            s.setQuiet(5, 3, 3, Blocks.AIR.defaultBlockState());
            c.assertTrue(PetRecallWhistle.isSafeLandingSpot(p, s.level, w0, singleSafe),
                "Precondition: single safe landing tile is valid");

            Wolf w1 = s.spawnWolf(p, 12.5, 2.0, 1.5);
            Wolf w2 = s.spawnWolf(p, 13.5, 2.0, 2.5);
            Wolf w3 = s.spawnWolf(p, 13.5, 2.0, 4.5);
            List<Wolf> fourWolves = List.of(w0, w1, w2, w3);
            List<Vec3> fourStarts = List.of(start0, w1.position(), w2.position(), w3.position());
            List<UUID> fourIds = List.of(w0.getUUID(), w1.getUUID(), w2.getUUID(), w3.getUUID());
            long preWolves = countEntitiesOfType(s.level, Wolf.class);

            CmdResult capRecall = s.runCmd(joined, "pet recall");
            c.assertTrue(capRecall.code() > 0, "[P1-2] /pet recall succeeds for the 1 available safe tile");
            int moved = 0;
            int stayed = 0;
            for (int i = 0; i < fourWolves.size(); i++) {
                Wolf w = fourWolves.get(i);
                c.assertTrue(w.getUUID().equals(fourIds.get(i)) && s.level.getEntity(fourIds.get(i)) == w,
                    "[P1-2] Original wolf UUID & instance preserved for index " + i);
                double d = w.position().distanceTo(fourStarts.get(i));
                if (d > 1.5) moved++;
                else if (d < 0.05) stayed++;
            }
            c.assertValueEqual(moved, 1, "[P1-2] At most 1 wolf moved onto the single safe tile");
            c.assertValueEqual(stayed, 3, "[P1-2] Remaining 3 wolves stayed safely at their starting positions");
            c.assertValueEqual(countEntitiesOfType(s.level, Wolf.class), preWolves,
                "[P1-2] Zero duplicate wolves spawned");
            assertContainsLower(c, capRecall.allText(), "1 recalled", "[P1-2] Breakdown reports 1 recalled");
            assertContainsLower(c, capRecall.allText(), "3 unsafe", "[P1-2] Breakdown reports 3 unsafe");

            // [Codex P1-01] Scaled adult wolf (Attributes.SCALE = 3.0) live bounding box rejects 2-block-high alcove.
            s.setQuiet(5, 4, 3, Blocks.STONE.defaultBlockState()); // 2-block-high headroom (y=2,3 AIR; y=4 STONE).
            c.assertTrue(PetRecallWhistle.isSafeLandingSpot(p, s.level, w1, singleSafe),
                "Normal 1.0-scale wolf fits under 2-block-high alcove");
            Wolf scaledWolf = s.spawnWolf(p, 12.5, 2.0, 5.5);
            var scaleAttr = scaledWolf.getAttribute(Attributes.SCALE);
            c.assertTrue(scaleAttr != null, "Wolf has SCALE attribute");
            scaleAttr.setBaseValue(3.0);
            scaledWolf.refreshDimensions();
            c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, scaledWolf, singleSafe),
                "[Codex P1-01] 3x-scaled wolf live bounding box rejected under 2-block-high alcove");

            // [P1-3] World-border spawnBox AABB check: BlockPos & center inside border, 0.6-wide wolf box outside.
            s.clearArena();
            BlockPos edgePos = c.absolutePos(new BlockPos(5, 2, 3));
            WorldBorder border = s.level.getWorldBorder();
            double oldCenterX = border.getCenterX();
            double oldCenterZ = border.getCenterZ();
            double oldSize = border.getSize();
            s.onClose(() -> {
                border.setCenter(oldCenterX, oldCenterZ);
                border.setSize(oldSize);
            });
            try {
                border.setCenter(edgePos.getX() + 0.5 - 0.85, edgePos.getZ() + 0.5);
                border.setSize(2.0); // maxX = edgePos.getX() + 0.65; wolf maxX = edgePos.getX() + 0.80.
                var wolfBox = w1.getType().getSpawnAABB(edgePos.getX() + 0.5, edgePos.getY(), edgePos.getZ() + 0.5);
                c.assertTrue(border.isWithinBounds(edgePos),
                    "Precondition: edgePos BlockPos is inside world border");
                c.assertTrue(!border.isWithinBounds(wolfBox),
                    "Precondition: wolf 0.6-wide spawnBox protrudes outside world border");
                c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, w1, edgePos),
                    "[P1-3] isSafeLandingSpot must reject tile whose spawnBox protrudes outside world border");
            } finally {
                border.setCenter(oldCenterX, oldCenterZ);
                border.setSize(oldSize);
            }

            // Warm/cold chunk edge: verify rejection at both the warm-entity boundary and the unloaded-chunk boundary.
            int baseCx = p.chunkPosition().x();
            int baseCz = p.chunkPosition().z();
            BlockPos chunkBoundaryTile = null;
            int coldChunkCx = 0;
            BlockPos entityBoundaryTile = null;
            int coldEntityCx = 0;
            for (int dx = 0; dx <= 64 && (chunkBoundaryTile == null || entityBoundaryTile == null); dx++) {
                int cx = baseCx + dx;
                if (chunkBoundaryTile == null
                    && s.level.getChunkSource().getChunkNow(cx, baseCz) != null
                    && s.level.getChunkSource().getChunkNow(cx + 1, baseCz) == null) {
                    chunkBoundaryTile = new BlockPos((cx << 4) + 15, edgePos.getY(), (baseCz << 4) + 8);
                    coldChunkCx = cx + 1;
                }
                if (entityBoundaryTile == null
                    && PetRecallWhistle.isChunkAndEntitiesLoaded(s.level, cx, baseCz)
                    && !PetRecallWhistle.isChunkAndEntitiesLoaded(s.level, cx + 1, baseCz)) {
                    entityBoundaryTile = new BlockPos((cx << 4) + 15, edgePos.getY(), (baseCz << 4) + 8);
                    coldEntityCx = cx + 1;
                }
            }
            c.assertTrue(chunkBoundaryTile != null, "Located loaded/unloaded chunk edge adjacent to landing box");
            c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, w1, chunkBoundaryTile),
                "isSafeLandingSpot rejects loaded chunk edge touching unloaded neighbor");
            c.assertTrue(s.level.getChunkSource().getChunkNow(coldChunkCx, baseCz) == null,
                "Checking loaded/unloaded chunk edge did NOT load cold neighbor");
            c.assertTrue(entityBoundaryTile != null, "Located warm/cold entity-chunk edge adjacent to landing box");
            c.assertTrue(!PetRecallWhistle.isSafeLandingSpot(p, s.level, w1, entityBoundaryTile),
                "isSafeLandingSpot rejects entity-loaded chunk edge touching non-entity-loaded neighbor");
            c.assertTrue(!PetRecallWhistle.isChunkAndEntitiesLoaded(s.level, coldEntityCx, baseCz),
                "Checking entity-chunk edge did NOT load neighbor entities");

            // [Codex P1-02] Active NETHER_PORTAL adjacent + safe stone tile -> multi-tick same-level retention.
            s.clearArena();
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    s.setQuiet(4 + dx, 1, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.setQuiet(4 + dx, 2, 3 + dz, Blocks.STONE.defaultBlockState());
                    s.setQuiet(4 + dx, 3, 3 + dz, Blocks.STONE.defaultBlockState());
                }
            }
            s.setQuiet(5, 1, 3, Blocks.OBSIDIAN.defaultBlockState());
            s.setQuiet(5, 3, 3, Blocks.AIR.defaultBlockState());
            BlockPos adjPortal = s.setQuiet(5, 2, 3, Blocks.NETHER_PORTAL.defaultBlockState());
            s.setQuiet(3, 1, 3, Blocks.STONE.defaultBlockState());
            s.setQuiet(3, 2, 3, Blocks.AIR.defaultBlockState());
            s.setQuiet(3, 3, 3, Blocks.AIR.defaultBlockState());
            c.assertTrue(s.level.getBlockState(adjPortal).is(Blocks.NETHER_PORTAL), "Adjacent portal intact");
            // Keep only w1 eligible near distance, sit the others.
            for (Wolf otherW : List.of(w0, w2, w3, scaledWolf)) {
                otherW.setOrderedToSit(true);
                otherW.setInSittingPose(true);
            }
            w1.setPos(s.abs(12.5, 2.0, 1.5));
            w1.setOrderedToSit(false);
            w1.setInSittingPose(false);
            UUID w1Id = w1.getUUID();
            s.clearModeCooldown(p, GameModes.Mode.SURVIVAL);
            CmdResult retRecall = s.runCmd(joined, "pet recall");
            c.assertTrue(retRecall.code() > 0, "Recall with adjacent NETHER_PORTAL uses safe stone tile");
            c.assertTrue(!w1.blockPosition().equals(adjPortal)
                && !s.level.getBlockState(w1.blockPosition()).is(Blocks.NETHER_PORTAL),
                "Recalled wolf did NOT land in NETHER_PORTAL");
            s.later(5, () -> {
                c.assertTrue(s.level.getEntity(w1Id) == w1 && w1.isAlive() && !w1.isRemoved()
                    && w1.level() == s.level,
                    "[Codex P1-02] Recalled wolf remains registered in same ServerLevel 5 ticks later");
                c.assertTrue(!s.level.getBlockState(w1.blockPosition()).is(Blocks.NETHER_PORTAL),
                    "[Codex P1-02] Recalled wolf is still outside NETHER_PORTAL 5 ticks later");
                s.succeed();
            });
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

            // [P2-1] With protect ON, Adventure mode disables ALLOW_DAMAGE interception (matches canUse).
            Wolf advWolf = s.spawnWolf(owner, 3.5, 2.0, 5.5);
            owner.setGameMode(GameType.ADVENTURE);
            try {
                c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(advWolf, ownerMelee, 2.0f),
                    "[P2-1] ALLOW_DAMAGE must not intercept when owner is in Adventure mode");
            } finally {
                owner.setGameMode(GameType.SURVIVAL);
            }

            // [Codex P2-04] Narrow damage scope: owner-attributed explosion is NOT blocked.
            Wolf explWolf = s.spawnWolf(owner, 2.5, 2.0, 5.5);
            DamageSource ownerExplosion = s.level.damageSources().explosion(null, owner);
            c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(explWolf, ownerExplosion, 2.0f),
                "[Codex P2-04] Owner-attributed explosion must NOT be blocked by narrow friendly-fire scope");

            // [Codex P2-06] Sitting protected wolf hit by owner melee keeps 100% HP and stays non-invulnerable.
            Wolf sitProtWolf = s.spawnWolf(owner, 4.5, 2.0, 3.5);
            sitProtWolf.setOrderedToSit(true);
            sitProtWolf.setInSittingPose(true);
            float sitHp = sitProtWolf.getHealth();
            c.assertTrue(!ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(sitProtWolf, ownerMelee, 4.0f),
                "[Codex P2-06] Protected owner melee blocked on sitting wolf");
            sitProtWolf.hurtServer(s.level, ownerMelee, 4.0f);
            c.assertTrue(sitProtWolf.getHealth() == sitHp, "Sitting protected wolf HP unchanged");
            c.assertTrue(!sitProtWolf.isInvulnerable(), "Sitting protected wolf remains non-invulnerable");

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

            // [P1-6d] Real no-op save elision proof via PetRecallWhistle.saveCount, /pet protect toggle, and /pet status.
            long saves = PetRecallWhistle.saveCount;
            CmdResult offNoop = s.runCmd(joined, "pet protect off");
            c.assertTrue(offNoop.code() > 0 && !PetRecallWhistle.settings(p).protect(),
                "/pet protect off when already OFF succeeds");
            c.assertValueEqual(PetRecallWhistle.saveCount, saves,
                "[P1-6d] /pet protect off (already OFF) performs zero saves");

            CmdResult on1 = s.runCmd(joined, "pet protect on");
            c.assertTrue(on1.code() > 0 && PetRecallWhistle.settings(p).protect(),
                "/pet protect on enables protection");
            c.assertValueEqual(PetRecallWhistle.saveCount, saves + 1L,
                "[P1-6d] First /pet protect on performs exactly 1 save");

            CmdResult on2 = s.runCmd(joined, "pet protect on");
            c.assertTrue(on2.code() > 0 && PetRecallWhistle.settings(p).protect(),
                "Idempotent /pet protect on twice succeeds");
            c.assertValueEqual(PetRecallWhistle.saveCount, saves + 1L,
                "[P1-6d] Repeated /pet protect on performs zero extra saves");

            CmdResult togOff = s.runCmd(joined, "pet protect toggle");
            c.assertTrue(togOff.code() > 0 && !PetRecallWhistle.settings(p).protect(),
                "[P3-3b] /pet protect toggle flips ON -> OFF");
            c.assertValueEqual(PetRecallWhistle.saveCount, saves + 2L,
                "[P1-6d] /pet protect toggle (ON -> OFF) performs 1 save");

            CmdResult togOn = s.runCmd(joined, "pet protect toggle");
            c.assertTrue(togOn.code() > 0 && PetRecallWhistle.settings(p).protect(),
                "[P3-3b] /pet protect toggle flips OFF -> ON");
            c.assertValueEqual(PetRecallWhistle.saveCount, saves + 3L,
                "[P1-6d] /pet protect toggle (OFF -> ON) performs 1 save");

            CmdResult petStatus = s.runCmd(joined, "pet status");
            c.assertTrue(petStatus.code() > 0, "[P3-3b] /pet status succeeds");
            assertContainsLower(c, petStatus.allText(), "survival", "/pet status reports mode");
            assertContainsLower(c, petStatus.allText(), "protect=on", "/pet status reports protect=ON");
            assertContainsLower(c, petStatus.allText(), "loaded", "/pet status reports companion summary");
            c.assertValueEqual(PetRecallWhistle.saveCount, saves + 3L,
                "[P1-6d] /pet status performs zero saves");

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

                        // [Codex P3-01] Misplaced top-level "protect" key fails closed & preserved.
                        CompoundTag misplacedProtect = new CompoundTag();
                        misplacedProtect.putInt("format", 1);
                        misplacedProtect.put("protect", ByteTag.valueOf((byte) 1));
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, misplacedProtect.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, misplacedProtect, "misplaced top-level protect");

                        // [Codex P3-01] Unknown top-level key fails closed & preserved.
                        CompoundTag unknownKey = new CompoundTag();
                        unknownKey.putInt("format", 1);
                        unknownKey.put("extra", IntTag.valueOf(1));
                        GameModes.state(rp).put(PetRecallWhistle.STATE_KEY, unknownKey.copy());
                        assertFailClosedPreserved(c, s, reloaded, hcWolf, unknownKey, "unknown top-level extra key");

                        s.succeed();
                    });
            });
        });
    }

    private static void assertFailClosedPreserved(
            GameTestHelper c, Scenario s, NativeSessionFixture.Joined joined, Wolf ownWolf, CompoundTag expected, String label) {
        ServerPlayer p = joined.player;
        long savesBefore = PetRecallWhistle.saveCount;
        c.assertTrue(!PetRecallWhistle.writable(p), label + ": writable must be false");
        c.assertTrue(!PetRecallWhistle.settings(p).protect(), label + ": protect must fail closed (false)");
        DamageSource melee = p.level().damageSources().playerAttack(p);
        c.assertTrue(ServerLivingEntityEvents.ALLOW_DAMAGE.invoker().allowDamage(ownWolf, melee, 2.0f),
            label + ": ALLOW_DAMAGE must fail closed (not block damage)");
        CmdResult on = s.runCmd(joined, "pet protect on");
        c.assertTrue(on.code() == 0, label + ": /pet protect on must refuse");
        CmdResult tog = s.runCmd(joined, "pet protect toggle");
        c.assertTrue(tog.code() == 0, label + ": /pet protect toggle must refuse");
        CmdResult rec = s.runCmd(joined, "pet recall");
        c.assertTrue(rec.code() == 0, label + ": /pet recall must refuse");
        CmdResult sit = s.runCmd(joined, "pet sit");
        c.assertTrue(sit.code() == 0, label + ": /pet sit must refuse");
        CmdResult stand = s.runCmd(joined, "pet stand");
        c.assertTrue(stand.code() == 0, label + ": /pet stand must refuse");
        c.assertValueEqual(PetRecallWhistle.saveCount, savesBefore, label + ": zero saves performed");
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

            // [P1-6a] Equip real valuable items in hotbar (0), main inventory (9), and offhand before opening menu.
            // Also call ServerMenu.ensureNavigator so the server's tick-granted Infinity Menu compass in slot 8
            // is already part of the baseline snapshot across multi-tick menu close/reopen phases.
            owner.getInventory().setItem(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
            owner.getInventory().setItem(9, new ItemStack(Items.GOLDEN_APPLE, 7));
            owner.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING, 1));
            ServerMenu.ensureNavigator(owner);
            ItemStack[] invSnap = snapshotInventory(owner);
            ItemStack offhandSnap = owner.getItemBySlot(EquipmentSlot.OFFHAND).copy();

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

            // [P2-2] canDragTo must return false on both menu and player slots.
            for (int dragSlot : new int[]{0, PetRecallWhistle.MENU_SLOT_PROTECT, 27, 54}) {
                Slot slotObj = menu.getSlot(dragSlot);
                c.assertTrue(!menu.canDragTo(slotObj), "canDragTo must return false for slot " + dragSlot);
            }

            // Valid PICKUP click on MENU_SLOT_PROTECT toggles OFF -> ON; immediate double-tap is debounced ([Codex P2-07]).
            long toggleSaves = PetRecallWhistle.saveCount;
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(PetRecallWhistle.settings(owner).protect(), "Menu click toggled protect ON");
            c.assertValueEqual(PetRecallWhistle.saveCount, toggleSaves + 1L, "First menu toggle saved once");
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(PetRecallWhistle.settings(owner).protect(),
                "[Codex P2-07] Immediate double-tap on MENU_SLOT_PROTECT is debounced (stays ON)");
            c.assertValueEqual(PetRecallWhistle.saveCount, toggleSaves + 1L,
                "[Codex P2-07] Debounced double-tap performs zero extra saves");

            // [P1-6a] Adversarial attacks with real items equipped — zero saves, zero theft, zero deposits.
            ItemStack[] menuSnap = snapshotMenu(menu);
            long savesBeforeAttacks = PetRecallWhistle.saveCount;
            ItemStack stick = new ItemStack(Items.STICK, 1);
            menu.setCarried(stick.copy());
            for (int attackSlot : new int[]{
                0,
                PetRecallWhistle.MENU_SLOT_RECALL,
                PetRecallWhistle.MENU_SLOT_PROTECT,
                PetRecallWhistle.MENU_SLOT_SIT,
                PetRecallWhistle.MENU_SLOT_STAND,
                PetRecallWhistle.MENU_SLOT_LIST,
                PetRecallWhistle.MENU_SLOT_CLOSE
            }) {
                menu.clicked(attackSlot, 0, ContainerInput.PICKUP, owner);
            }
            c.assertTrue(PetRecallWhistle.settings(owner).protect(), "Non-empty cursor click refused");
            c.assertTrue(owner.containerMenu == menu, "Non-empty cursor click on close refused");
            c.assertTrue(ItemStack.matches(menu.getCarried(), stick), "Cursor stick preserved");
            menu.setCarried(ItemStack.EMPTY);

            // SWAP with hotbar button 0 and offhand button 40 across menu slots.
            for (int swapSlot : new int[]{
                PetRecallWhistle.MENU_SLOT_PROTECT,
                PetRecallWhistle.MENU_SLOT_RECALL,
                PetRecallWhistle.MENU_SLOT_LIST
            }) {
                menu.clicked(swapSlot, 0, ContainerInput.SWAP, owner);
                menu.clicked(swapSlot, 40, ContainerInput.SWAP, owner);
            }
            // QUICK_MOVE on player inventory slots (main 27, 36; hotbar 54, 62).
            for (int pSlot : new int[]{27, 36, 54, 62}) {
                menu.clicked(pSlot, 0, ContainerInput.QUICK_MOVE, owner);
                c.assertTrue(menu.quickMoveStack(owner, pSlot).isEmpty(),
                    "quickMoveStack on player slot " + pSlot + " returns EMPTY");
            }
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.THROW, owner);
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.CLONE, owner);
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.QUICK_CRAFT, owner);
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP_ALL, owner);
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 2, ContainerInput.PICKUP, owner);
            menu.clicked(-1, 0, ContainerInput.PICKUP, owner);
            menu.clicked(-999, 0, ContainerInput.PICKUP, owner);
            menu.clicked(999, 0, ContainerInput.PICKUP, owner);
            menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, other);
            c.assertTrue(PetRecallWhistle.settings(owner).protect(), "All adversarial & foreign clicks refused");
            c.assertTrue(menu.quickMoveStack(owner, PetRecallWhistle.MENU_SLOT_RECALL).isEmpty(),
                "quickMoveStack on menu slot returns EMPTY");
            c.assertValueEqual(PetRecallWhistle.saveCount, savesBeforeAttacks,
                "All refused adversarial menu clicks perform zero saves");
            assertInventoryConserved(c, owner, invSnap, offhandSnap, "After adversarial menu attacks");
            assertMenuUnchanged(c, menu, menuSnap, "After adversarial menu attacks");

            // [P1-6b] Valid ContainerInput.QUICK_MOVE on menu buttons (Bedrock touch parity) + [P3-3c] no overlay spam.
            ownerJoined.drain();
            menu.clicked(PetRecallWhistle.MENU_SLOT_RECALL, 0, ContainerInput.PICKUP, owner);
            CmdResult recPkts = collectMenuPackets(s, ownerJoined);
            assertRecalled(c, wolf, owner, farStart, "menu recall wolf");
            c.assertTrue(recPkts.overlay().isEmpty(), "[P3-3c] Menu recall emits zero action-bar overlay");

            menu.clicked(PetRecallWhistle.MENU_SLOT_SIT, 0, ContainerInput.QUICK_MOVE, owner);
            CmdResult sitPkts = collectMenuPackets(s, ownerJoined);
            c.assertTrue(wolf.isOrderedToSit(), "Menu QUICK_MOVE sit button sits wolf");
            c.assertTrue(sitPkts.overlay().isEmpty(), "[P3-3c] Menu QUICK_MOVE sit emits zero action-bar overlay");

            menu.clicked(PetRecallWhistle.MENU_SLOT_STAND, 0, ContainerInput.QUICK_MOVE, owner);
            CmdResult standPkts = collectMenuPackets(s, ownerJoined);
            c.assertTrue(!wolf.isOrderedToSit(), "Menu QUICK_MOVE stand button stands wolf");
            c.assertTrue(standPkts.overlay().isEmpty(), "[P3-3c] Menu QUICK_MOVE stand emits zero action-bar overlay");

            menu.clicked(PetRecallWhistle.MENU_SLOT_LIST, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(owner.containerMenu == menu, "Menu list button refreshes in place");

            // Wait past the 10-tick protect debounce window before testing valid QUICK_MOVE toggle OFF.
            s.later(12, () -> {
                ownerJoined.drain();
                menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.QUICK_MOVE, owner);
                CmdResult qmProtOff = collectMenuPackets(s, ownerJoined);
                c.assertTrue(!PetRecallWhistle.settings(owner).protect(), "QUICK_MOVE toggled protect OFF");
                c.assertTrue(menu.getCarried().isEmpty(), "QUICK_MOVE on protect left cursor empty");
                c.assertTrue(qmProtOff.overlay().isEmpty(), "[P3-3c] Menu QUICK_MOVE protect OFF emits zero action-bar overlay");
                assertInventoryConserved(c, owner, invSnap, offhandSnap, "After valid QUICK_MOVE & PICKUP menu actions");

                menu.clicked(PetRecallWhistle.MENU_SLOT_CLOSE, 0, ContainerInput.PICKUP, owner);
                c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Menu close button closes screen");

                // Wait past debounce again so stale-session refusals are NOT masked by debounce.
                s.later(12, () -> {
                    // [P1-6c] Stale menu sessions: closed menu, Adventure, Spectator, replaced connection, mode change.
                    long staleSaves = PetRecallWhistle.saveCount;
                    boolean protBeforeStale = PetRecallWhistle.settings(owner).protect();
                    menu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
                    c.assertTrue(PetRecallWhistle.settings(owner).protect() == protBeforeStale,
                        "Closed menu click does not mutate protect");
                    c.assertValueEqual(PetRecallWhistle.saveCount, staleSaves, "Closed menu click performs zero saves");

                    // Adventure mode invalidates open menu.
                    c.assertTrue(s.runCmd(ownerJoined, "pet menu").code() > 0, "Reopen menu for Adventure test");
                    AbstractContainerMenu advMenu = owner.containerMenu;
                    owner.setGameMode(GameType.ADVENTURE);
                    try {
                        c.assertTrue(!advMenu.stillValid(owner), "stillValid is false in Adventure mode");
                        advMenu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
                        c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Adventure click closes menu");
                        c.assertTrue(PetRecallWhistle.settings(owner).protect() == protBeforeStale,
                            "Adventure click does not mutate protect");
                        c.assertValueEqual(PetRecallWhistle.saveCount, staleSaves, "Adventure click performs zero saves");
                    } finally {
                        owner.setGameMode(GameType.SURVIVAL);
                    }

                    // Spectator mode invalidates & closes open menu silently.
                    c.assertTrue(s.runCmd(ownerJoined, "pet menu").code() > 0, "Reopen menu for Spectator test");
                    AbstractContainerMenu specMenu = owner.containerMenu;
                    owner.setGameMode(GameType.SPECTATOR);
                    try {
                        ownerJoined.drain();
                        c.assertTrue(!specMenu.stillValid(owner), "stillValid is false in Spectator mode");
                        specMenu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
                        CmdResult specPkts = collectMenuPackets(s, ownerJoined);
                        c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Spectator click closes menu");
                        c.assertTrue(specPkts.empty(), "Spectator menu click refuses silently");
                        c.assertTrue(PetRecallWhistle.settings(owner).protect() == protBeforeStale,
                            "Spectator click does not mutate protect");
                        c.assertValueEqual(PetRecallWhistle.saveCount, staleSaves, "Spectator click performs zero saves");
                    } finally {
                        owner.setGameMode(GameType.SURVIVAL);
                    }

                    // Replaced owner.connection invalidates open menu.
                    c.assertTrue(s.runCmd(ownerJoined, "pet menu").code() > 0, "Reopen menu for replaced connection test");
                    AbstractContainerMenu connMenu = owner.containerMenu;
                    ServerGamePacketListenerImpl oldConn = owner.connection;
                    NativePlayConnection dummyWire = new NativePlayConnection(s.level.registryAccess());
                    try {
                        owner.connection = new ServerGamePacketListenerImpl(
                            s.server, dummyWire.connection, owner,
                            CommonListenerCookie.createInitial(owner.getGameProfile(), false));
                        c.assertTrue(!connMenu.stillValid(owner), "stillValid is false after connection replaced");
                        connMenu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
                        c.assertTrue(PetRecallWhistle.settings(owner).protect() == protBeforeStale,
                            "Replaced connection click does not mutate protect");
                        c.assertValueEqual(PetRecallWhistle.saveCount, staleSaves,
                            "Replaced connection click performs zero saves");
                    } finally {
                        owner.connection = oldConn;
                        dummyWire.channel.finishAndReleaseAll();
                        owner.closeContainer();
                    }

                    // Mode switch invalidates open menu.
                    c.assertTrue(s.runCmd(ownerJoined, "pet menu").code() > 0, "Reopen menu for mode-change test");
                    AbstractContainerMenu modeMenu = owner.containerMenu;
                    String origMode = GameModes.state(owner).getStringOr("active", "SURVIVAL");
                    GameModes.state(owner).putString("active", GameModes.Mode.CREATIVE.name());
                    try {
                        c.assertTrue(!modeMenu.stillValid(owner), "stillValid is false after mode change");
                        modeMenu.clicked(PetRecallWhistle.MENU_SLOT_PROTECT, 0, ContainerInput.PICKUP, owner);
                        c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Mode change click closes menu");
                        c.assertTrue(PetRecallWhistle.settings(owner).protect() == protBeforeStale,
                            "Mode change click does not mutate protect");
                        c.assertValueEqual(PetRecallWhistle.saveCount, staleSaves, "Mode change click performs zero saves");
                    } finally {
                        GameModes.state(owner).putString("active", origMode);
                    }

                    // Unwritable NBT (format = 99) while menu is open & when opening menu.
                    s.clearModeCooldown(owner, GameModes.Mode.SURVIVAL);
                    wolf.setPos(farStart.x, farStart.y, farStart.z);
                    c.assertTrue(s.runCmd(ownerJoined, "pet menu").code() > 0, "Reopen menu for unwritable NBT test");
                    AbstractContainerMenu badNbtMenu = owner.containerMenu;
                    CompoundTag origState = GameModes.state(owner).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).copy();
                    CompoundTag future = new CompoundTag();
                    future.putInt("format", 99);
                    future.putString("future_field", "preserve-me");
                    GameModes.state(owner).put(PetRecallWhistle.STATE_KEY, future.copy());
                    try {
                        long badSaves = PetRecallWhistle.saveCount;
                        for (int mutSlot : new int[]{
                            PetRecallWhistle.MENU_SLOT_PROTECT,
                            PetRecallWhistle.MENU_SLOT_RECALL,
                            PetRecallWhistle.MENU_SLOT_SIT,
                            PetRecallWhistle.MENU_SLOT_STAND
                        }) {
                            badNbtMenu.clicked(mutSlot, 0, ContainerInput.PICKUP, owner);
                        }
                        c.assertValueEqual(PetRecallWhistle.saveCount, badSaves,
                            "Unwritable NBT clicks while menu open perform zero saves");
                        c.assertTrue(GameModes.state(owner).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(future),
                            "Unwritable NBT preserved byte-for-byte after menu clicks");
                        assertUnchanged(c, wolf, farStart, "wolf during unwritable NBT menu clicks");
                        c.assertTrue(!wolf.isOrderedToSit(), "Unwritable NBT menu sit click refused");
                        owner.closeContainer();

                        // Also test opening menu while !writable.
                        CmdResult reopenBad = s.runCmd(ownerJoined, "pet menu");
                        if (reopenBad.code() > 0 && owner.containerMenu != owner.inventoryMenu) {
                            AbstractContainerMenu openedBad = owner.containerMenu;
                            for (int mutSlot : new int[]{
                                PetRecallWhistle.MENU_SLOT_PROTECT,
                                PetRecallWhistle.MENU_SLOT_RECALL,
                                PetRecallWhistle.MENU_SLOT_SIT,
                                PetRecallWhistle.MENU_SLOT_STAND
                            }) {
                                openedBad.clicked(mutSlot, 0, ContainerInput.PICKUP, owner);
                            }
                            owner.closeContainer();
                        }
                        c.assertValueEqual(PetRecallWhistle.saveCount, badSaves,
                            "Unwritable NBT clicks on newly opened menu perform zero saves");
                        c.assertTrue(GameModes.state(owner).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(future),
                            "Unwritable NBT preserved byte-for-byte after reopen clicks");
                        assertUnchanged(c, wolf, farStart, "wolf after unwritable NBT reopen clicks");
                    } finally {
                        owner.closeContainer();
                        GameModes.state(owner).put(PetRecallWhistle.STATE_KEY, origState);
                    }

                    assertInventoryConserved(c, owner, invSnap, offhandSnap, "End of menuHardeningAndClickValidation");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void alreadyNearSkipAndListPagination(GameTestHelper c) {
        run(c, s -> {
            Joined joined = s.joinSurvivor("pet-page", 4, 3);
            ServerPlayer p = joined.player;

            // [Codex P2-03] Standing wolf already beside owner -> skipped, zero cooldown, zero saves.
            Wolf nearWolf = s.spawnWolf(p, 4.5, 2.0, 3.5);
            Vec3 nearStart = nearWolf.position();
            long savesBefore = PetRecallWhistle.saveCount;
            CompoundTag nbtBefore = GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).copy();
            CmdResult onlyNear = s.runCmd(joined, "pet recall");
            c.assertTrue(onlyNear.code() == 0, "[Codex P2-03] Only already-nearby wolf returns 0");
            assertContainsLower(c, onlyNear.allText(), "1 already here", "[Codex P2-03] Reports 1 already here");
            assertUnchanged(c, nearWolf, nearStart, "already-nearby wolf");
            c.assertValueEqual(PetRecallWhistle.saveCount, savesBefore,
                "[Codex P2-03] Already-nearby no-op performs zero saves");
            c.assertTrue(GameModes.state(p).getCompoundOrEmpty(PetRecallWhistle.STATE_KEY).equals(nbtBefore),
                "[Codex P2-03] Already-nearby no-op does not consume cooldown");

            // Add a distant wolf -> recalls distant wolf and skips already-nearby wolf.
            Wolf farWolf = s.spawnWolf(p, 12.5, 2.0, 3.5);
            Vec3 farStart = farWolf.position();
            CmdResult mixed = s.runCmd(joined, "pet recall");
            c.assertTrue(mixed.code() > 0, "[Codex P2-03] Recall succeeds for distant wolf");
            assertContainsLower(c, mixed.allText(), "1 recalled", "Mixed recall reports 1 recalled");
            assertContainsLower(c, mixed.allText(), "1 already here", "Mixed recall reports 1 already here");
            assertUnchanged(c, nearWolf, nearStart, "already-nearby wolf during mixed recall");
            assertRecalled(c, farWolf, p, farStart, "distant wolf during mixed recall");

            // [Codex P3-03] Spawn 12 more wolves (14 total) and verify /pet list and /pet list 2 pagination.
            for (int i = 0; i < 12; i++) {
                s.spawnWolf(p, 10.5 + (i % 4), 2.0, 1.5 + (i / 4) * 1.2);
            }
            CmdResult page1 = s.runCmd(joined, "pet list");
            c.assertTrue(page1.code() > 0, "/pet list page 1 succeeds");
            assertContainsLower(c, page1.allText(), "page 1/2", "/pet list reports Page 1/2");
            assertContainsLower(c, page1.allText(), "/pet list 2", "/pet list hints /pet list 2");

            CmdResult page2 = s.runCmd(joined, "pet list 2");
            c.assertTrue(page2.code() > 0, "/pet list 2 succeeds");
            assertContainsLower(c, page2.allText(), "page 2/2", "/pet list 2 reports Page 2/2");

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
            // Systemic Codex checks: wrong-type "active" tag fails closed & packed/spawnable bounds rejected.
            GameModes.state(p).putInt("active", 1);
            try {
                c.assertTrue(PetRecallWhistle.safeMode(p) == null,
                    "Wrong-type active IntTag makes safeMode fail closed (null)");
                c.assertTrue(!PetRecallWhistle.canUse(p, false),
                    "Wrong-type active IntTag makes canUse return false");
                c.assertTrue(s.runCmd(joined, "pet recall").code() == 0, "Wrong-type active tag refuses /pet recall");
                c.assertTrue(s.runCmd(joined, "pet protect on").code() == 0, "Wrong-type active tag refuses /pet protect on");
                c.assertTrue(s.runCmd(joined, "pet status").code() == 0, "Wrong-type active tag refuses /pet status");
            } finally {
                GameModes.state(p).putString("active", originalMode);
            }
            c.assertTrue(!PetRecallWhistle.isInSafeBounds(s.level, new BlockPos(0, 2048, 0)),
                "isInSafeBounds rejects Y=2048");
            c.assertTrue(!PetRecallWhistle.isInSafeBounds(s.level, new BlockPos(30_000_000, 64, 0)),
                "isInSafeBounds rejects X=30_000_000");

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
