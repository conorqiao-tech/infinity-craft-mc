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
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Native connected sessions exercise ItemMagnet's real END_SERVER_TICK pulls, commands, LOS and persistence. */
public class ItemMagnetGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 3300L;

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

        @Override void start() {
            clearArena();
            body.accept(this);
        }

        void clearArena() {
            for (int x = 1; x <= 13; x++) {
                for (int z = 0; z <= 5; z++) {
                    set(x, 1, z, Blocks.STONE.defaultBlockState());
                    for (int y = 2; y <= 5; y++) {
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
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            return joined;
        }

        Vec3 abs(double x, double y, double z) {
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            return new Vec3(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
        }

        ItemEntity spawnItem(double x, double y, double z, ItemStack stack) {
            Vec3 at = abs(x, y, z);
            ItemEntity entity = new ItemEntity(level, at.x, at.y, at.z, stack.copy());
            entity.setNoGravity(true);
            entity.setDeltaMovement(Vec3.ZERO);
            entity.setNoPickUpDelay();
            c.assertTrue(level.addFreshEntity(entity), "ItemEntity spawned into test level");
            spawned.add(entity);
            return entity;
        }

        ExperienceOrb spawnOrb(double x, double y, double z, int value) {
            Vec3 at = abs(x, y, z);
            ExperienceOrb orb = new ExperienceOrb(level, at.x, at.y, at.z, value);
            orb.setNoGravity(true);
            orb.setDeltaMovement(Vec3.ZERO);
            c.assertTrue(level.addFreshEntity(orb), "ExperienceOrb spawned into test level");
            spawned.add(orb);
            return orb;
        }

        void runCmd(ServerPlayer p, String command) {
            server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), command);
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
                clearSpawned();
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

    private static double dist(Entity a, Entity b) {
        return a.getBoundingBox().getCenter().distanceTo(b.getBoundingBox().getCenter());
    }

    private static double maxHorizontalMovement(Entity e, Vec3 start) {
        return e.position().distanceTo(start);
    }

    @GameTest(maxTicks = 1200)
    public void pullsUnobstructedItemAndXpTowardPlayerWithBoundedVelocity(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.joinSurvivor("mag-pull", 2).player;
            s.runCmd(p, "magnet on");
            c.assertTrue(ItemMagnet.settings(p).enabled(), "/magnet on enables pulling");

            ItemEntity item = s.spawnItem(6.5, 2.3, 2.5, new ItemStack(Items.DIAMOND, 2));
            ExperienceOrb orb = s.spawnOrb(6.5, 2.3, 3.5, 5);
            double itemStartDist = dist(item, p);
            double orbStartDist = dist(orb, p);
            Vec3 itemStartPos = item.position();
            Vec3 orbStartPos = orb.position();
            double[] maxObservedSpeed = {0.0, 0.0};
            boolean[] sawToward = {false, false};

            // Verify high initial speed is strictly clamped <= MAX_PULL_SPEED.
            Vec3 chest = ItemMagnet.playerChestCenter(p);
            ItemEntity speedProbe = s.spawnItem(6.5, 2.3, 1.5, new ItemStack(Items.EMERALD, 1));
            speedProbe.setDeltaMovement(new Vec3(5.0, 5.0, 5.0));
            ItemMagnet.pullToward(speedProbe, chest);
            double clampedSpeed = speedProbe.getDeltaMovement().length();
            c.assertTrue(clampedSpeed > 0.0 && clampedSpeed <= ItemMagnet.MAX_PULL_SPEED,
                "pullToward clamps extreme velocity to <= 0.45 b/t, got " + clampedSpeed);
            speedProbe.discard();

            // Verify ItemMagnet itself imparts bounded velocity toward player on a fresh ExperienceOrb before vanilla tick.
            ExperienceOrb orbProbe = s.spawnOrb(6.5, 2.3, 1.5, 3);
            c.assertTrue(ItemMagnet.tickPlayer(p) >= 1, "tickPlayer pulls unobstructed entities");
            double probeSpeed = orbProbe.getDeltaMovement().length();
            c.assertTrue(probeSpeed > 0.05 && probeSpeed <= ItemMagnet.MAX_PULL_SPEED,
                "ItemMagnet imparts bounded velocity to fresh ExperienceOrb, got " + probeSpeed);
            c.assertTrue(orbProbe.getDeltaMovement().dot(chest.subtract(orbProbe.getBoundingBox().getCenter())) > 0.0,
                "ExperienceOrb velocity points toward player chest center");
            orbProbe.discard();

            s.await("real END_SERVER_TICK item and XP pull", 20, () -> {
                double itemV = item.getDeltaMovement().length();
                double orbV = orb.getDeltaMovement().length();
                if (itemV > maxObservedSpeed[0]) maxObservedSpeed[0] = itemV;
                if (orbV > maxObservedSpeed[1]) maxObservedSpeed[1] = orbV;
                Vec3 toPlayerItem = chest.subtract(item.getBoundingBox().getCenter());
                Vec3 toPlayerOrb = chest.subtract(orb.getBoundingBox().getCenter());
                if (itemV > 0.01 && item.getDeltaMovement().dot(toPlayerItem) > 0.0) sawToward[0] = true;
                if (orbV > 0.01 && orb.getDeltaMovement().dot(toPlayerOrb) > 0.0) sawToward[1] = true;
                boolean itemMoved = dist(item, p) < itemStartDist - 0.15;
                boolean orbMoved = dist(orb, p) < orbStartDist - 0.15;
                return itemMoved && orbMoved && sawToward[0] && sawToward[1];
            }, () -> {
                c.assertTrue(maxObservedSpeed[0] > 0.0 && maxObservedSpeed[0] <= ItemMagnet.MAX_PULL_SPEED,
                    "ItemEntity velocity stayed bounded <= 0.45 b/t, got " + maxObservedSpeed[0]);
                c.assertTrue(maxObservedSpeed[1] > 0.0 && maxObservedSpeed[1] <= ItemMagnet.MAX_PULL_SPEED,
                    "ExperienceOrb velocity stayed bounded <= 0.45 b/t, got " + maxObservedSpeed[1]);
                c.assertTrue(item.position().distanceTo(itemStartPos) > 0.15, "ItemEntity physically moved");
                c.assertTrue(orb.position().distanceTo(orbStartPos) > 0.15, "ExperienceOrb physically moved");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void sneakingWallAndDifferentPlayerTargetBlockPull(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.joinSurvivor("mag-guard", 2).player;
            ServerPlayer other = s.joinSurvivor("mag-other", 12).player;
            s.runCmd(p, "magnet on");

            // Phase A: sneaking pauses pulling even with clear line of sight.
            p.setShiftKeyDown(true);
            ItemEntity sneakItem = s.spawnItem(6.5, 2.3, 2.5, new ItemStack(Items.IRON_INGOT));
            ExperienceOrb sneakOrb = s.spawnOrb(6.5, 2.3, 3.5, 3);
            Vec3 sneakItemStart = sneakItem.position();
            c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Sneaking causes tickPlayer to pull 0 entities");
            c.assertTrue(sneakOrb.getDeltaMovement().length() < 0.001, "Sneaking leaves ExperienceOrb velocity zero in ItemMagnet");

            s.later(10, () -> {
                c.assertTrue(maxHorizontalMovement(sneakItem, sneakItemStart) < 0.001
                    && sneakItem.getDeltaMovement().length() < 0.001, "Sneaking pauses ItemEntity pulling");
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Sneaking still pulls 0 entities after ticks");

                // Phase B: solid stone wall blocks LOS pulling for both items and XP orbs.
                p.setShiftKeyDown(false);
                s.buildWall(4);
                Vec3 wallItemStart = sneakItem.position();
                ExperienceOrb wallOrb = s.spawnOrb(6.5, 2.3, 3.5, 3);
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Solid stone wall causes tickPlayer to pull 0 entities");
                c.assertTrue(wallOrb.getDeltaMovement().length() < 0.001,
                    "Solid stone wall leaves ExperienceOrb velocity zero in ItemMagnet");

                s.later(10, () -> {
                    c.assertTrue(maxHorizontalMovement(sneakItem, wallItemStart) < 0.001
                        && sneakItem.getDeltaMovement().length() < 0.001, "Solid stone wall blocks ItemEntity pull");
                    c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Solid stone wall still blocks both item and XP pulls");

                    // Phase C: different-player targeted item is not stolen while untargeted control item pulls.
                    s.removeWall(4);
                    sneakItem.discard();
                    sneakOrb.discard();
                    wallOrb.discard();

                    ItemEntity targeted = s.spawnItem(6.5, 2.3, 2.0, new ItemStack(Items.GOLD_INGOT));
                    targeted.setTarget(other.getUUID());
                    Vec3 targetedStart = targeted.position();

                    ItemEntity control = s.spawnItem(6.5, 2.3, 3.5, new ItemStack(Items.APPLE));
                    double controlStartDist = dist(control, p);

                    s.await("untargeted control item pulls while targeted item stays put", 20,
                        () -> dist(control, p) < controlStartDist - 0.15,
                        () -> {
                            c.assertTrue(maxHorizontalMovement(targeted, targetedStart) < 0.001
                                && targeted.getDeltaMovement().length() < 0.001,
                                "Item targeted to a different player must not be pulled");
                            c.assertTrue(!ItemMagnet.eligibleItem(p, targeted),
                                "eligibleItem rejects items targeted to a different player");
                            s.succeed();
                        });
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void pickupDelayInfiniteDelayAndFullInventoryBehavior(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.joinSurvivor("mag-delay", 2).player;
            s.runCmd(p, "magnet on");

            ItemEntity delayed = s.spawnItem(6.5, 2.3, 1.5, new ItemStack(Items.STICK));
            delayed.setPickUpDelay(200);
            Vec3 delayedStart = delayed.position();

            ItemEntity infinite = s.spawnItem(6.5, 2.3, 2.5, new ItemStack(Items.STRING));
            infinite.setNeverPickUp();
            Vec3 infiniteStart = infinite.position();

            ItemEntity control = s.spawnItem(6.5, 2.3, 3.5, new ItemStack(Items.FEATHER));
            double controlStartDist = dist(control, p);

            s.await("control item pulls while delayed/infinite items stay put", 20,
                () -> dist(control, p) < controlStartDist - 0.15,
                () -> {
                    c.assertTrue(maxHorizontalMovement(delayed, delayedStart) < 0.001
                        && delayed.getDeltaMovement().length() < 0.001, "Pickup-delay item is ignored");
                    c.assertTrue(maxHorizontalMovement(infinite, infiniteStart) < 0.001
                        && infinite.getDeltaMovement().length() < 0.001, "Infinite-pickup-delay (32767) item is ignored");

                    delayed.discard();
                    infinite.discard();
                    control.discard();

                    // Fill all 36 main inventory slots completely.
                    for (int i = 0; i < ItemMagnet.MAIN_INVENTORY_SIZE; i++) {
                        p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                    }
                    c.assertTrue(!ItemMagnet.hasInventoryRoom(p, new ItemStack(Items.DIAMOND, 1)),
                        "Full inventory rejects new item type");
                    c.assertTrue(!ItemMagnet.hasInventoryRoom(p, new ItemStack(Items.COBBLESTONE, 1)),
                        "Full cobblestone stacks leave no room");

                    ItemEntity fullSkip = s.spawnItem(6.5, 2.3, 2.0, new ItemStack(Items.DIAMOND, 1));
                    Vec3 fullSkipStart = fullSkip.position();
                    ExperienceOrb xp = s.spawnOrb(6.5, 2.3, 3.5, 5);
                    double xpStartDist = dist(xp, p);
                    // Prove ItemMagnet itself (not just vanilla followNearbyPlayer) pulls XP while skipping full-inv item.
                    c.assertValueEqual(ItemMagnet.tickPlayer(p), 1,
                        "Full inventory tickPlayer pulls exactly the XP orb and skips the ItemEntity");
                    double immediateXpSpeed = xp.getDeltaMovement().length();
                    c.assertTrue(immediateXpSpeed > 0.05 && immediateXpSpeed <= ItemMagnet.MAX_PULL_SPEED,
                        "ItemMagnet pulled XP orb immediately with bounded speed, got " + immediateXpSpeed);
                    c.assertTrue(fullSkip.getDeltaMovement().length() < 0.001,
                        "ItemMagnet did not impart velocity to full-inventory ItemEntity");

                    s.await("XP pulls even when inventory is full while item stays put", 20,
                        () -> dist(xp, p) < xpStartDist - 0.15,
                        () -> {
                            c.assertTrue(maxHorizontalMovement(fullSkip, fullSkipStart) < 0.001
                                && fullSkip.getDeltaMovement().length() < 0.001,
                                "Full inventory skips ItemEntity while XP still pulls");

                            // Matching partial stack IS accepted; oversized stack (> maxStackSize) is rejected.
                            p.getInventory().setItem(35, new ItemStack(Items.DIAMOND, 1));
                            c.assertTrue(ItemMagnet.hasInventoryRoom(p, new ItemStack(Items.DIAMOND, 1)),
                                "Matching partial stack counts as room");
                            c.assertTrue(!ItemMagnet.hasInventoryRoom(p, new ItemStack(Items.DIAMOND, 65)),
                                "Oversized stack (> maxStackSize) is rejected");
                            s.succeed();
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void xpOnlyModeRangeBoundsPersistenceAndFutureFormatPreservation(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("mag-cfg", 2);
            ServerPlayer p = joined.player;

            s.runCmd(p, "magnet on");
            s.runCmd(p, "magnet mode xp_only");
            s.runCmd(p, "magnet range 3");
            c.assertValueEqual(ItemMagnet.settings(p).range(), 3, "Lower range bound 3 accepted");
            s.runCmd(p, "magnet range 8");
            c.assertValueEqual(ItemMagnet.settings(p).range(), 8, "Upper range bound 8 accepted");
            s.runCmd(p, "magnet range 2");
            c.assertValueEqual(ItemMagnet.settings(p).range(), 8, "Out-of-bounds range 2 rejected");
            s.runCmd(p, "magnet range 9");
            c.assertValueEqual(ItemMagnet.settings(p).range(), 8, "Out-of-bounds range 9 rejected");
            s.runCmd(p, "magnet mode bogus");
            c.assertValueEqual(ItemMagnet.settings(p).mode(), ItemMagnet.MODE_XP_ONLY, "Invalid mode rejected");
            c.assertValueEqual(ItemMagnet.setRange(p, 2), 0, "Direct setRange(2) refused");
            c.assertValueEqual(ItemMagnet.setRange(p, 9), 0, "Direct setRange(9) refused");

            ItemEntity item = s.spawnItem(6.5, 2.3, 2.0, new ItemStack(Items.COAL));
            Vec3 itemStart = item.position();
            ExperienceOrb orb = s.spawnOrb(6.5, 2.3, 3.5, 4);
            double orbStartDist = dist(orb, p);
            // Prove ItemMagnet itself (independent of vanilla followNearbyPlayer) pulls XP and skips item in xp_only.
            c.assertValueEqual(ItemMagnet.tickPlayer(p), 1, "xp_only tickPlayer pulls exactly the XP orb");
            c.assertTrue(orb.getDeltaMovement().length() > 0.05 && orb.getDeltaMovement().length() <= ItemMagnet.MAX_PULL_SPEED,
                "xp_only imparted bounded velocity to XP orb");
            c.assertTrue(item.getDeltaMovement().length() < 0.001, "xp_only imparted no velocity to ItemEntity");

            s.await("xp_only pulls XP orb while skipping item", 20,
                () -> dist(orb, p) < orbStartDist - 0.15,
                () -> {
                    c.assertTrue(maxHorizontalMovement(item, itemStart) < 0.001
                        && item.getDeltaMovement().length() < 0.001, "xp_only mode skips ItemEntity");
                    item.discard();
                    orb.discard();

                    // Real disconnect + disk save + reconnect verifies persistence.
                    s.reconnect(joined, reloaded -> {
                        ServerPlayer rp = reloaded.player;
                        var cfg = ItemMagnet.settings(rp);
                        c.assertTrue(cfg.enabled(), "enabled=true persisted across reconnect");
                        c.assertValueEqual(cfg.range(), 8, "range=8 persisted across reconnect");
                        c.assertValueEqual(cfg.mode(), ItemMagnet.MODE_XP_ONLY, "mode=xp_only persisted across reconnect");

                        // Toggle via /magnet with no args turns it OFF.
                        s.runCmd(rp, "magnet");
                        c.assertTrue(!ItemMagnet.settings(rp).enabled(), "/magnet toggles ON -> OFF");

                        // Future format=99 compound must be preserved untouched and fail closed.
                        CompoundTag future = new CompoundTag();
                        future.putInt("format", 99);
                        future.putBoolean("enabled", true);
                        future.putString("future_field", "keep-me");
                        GameModes.state(rp).put(ItemMagnet.STATE_KEY, future.copy());
                        c.assertTrue(!ItemMagnet.writable(rp), "Future format=99 is not writable");
                        c.assertTrue(!ItemMagnet.settings(rp).enabled(), "Future format=99 fails closed (disabled)");
                        c.assertValueEqual(ItemMagnet.setEnabled(rp, true), 0, "setEnabled refuses future format");
                        c.assertValueEqual(ItemMagnet.setRange(rp, 5), 0, "setRange refuses future format");
                        c.assertValueEqual(ItemMagnet.setMode(rp, ItemMagnet.MODE_ALL), 0, "setMode refuses future format");
                        c.assertTrue(GameModes.state(rp).getCompoundOrEmpty(ItemMagnet.STATE_KEY).equals(future),
                            "Future format=99 NBT compound preserved untouched");

                        // Wrong field type (range as StringTag) must also be preserved untouched.
                        CompoundTag badType = new CompoundTag();
                        badType.putInt("format", 1);
                        badType.putBoolean("enabled", true);
                        badType.put("range", StringTag.valueOf("wide"));
                        GameModes.state(rp).put(ItemMagnet.STATE_KEY, badType.copy());
                        c.assertTrue(!ItemMagnet.writable(rp), "Bad field type is not writable");
                        c.assertTrue(!ItemMagnet.settings(rp).enabled(), "Bad field type fails closed");
                        c.assertValueEqual(ItemMagnet.setEnabled(rp, false), 0, "setEnabled refuses bad field type");
                        c.assertTrue(GameModes.state(rp).getCompoundOrEmpty(ItemMagnet.STATE_KEY).equals(badType),
                            "Bad-type NBT compound preserved untouched");

                        s.succeed();
                    });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void defaultOffRefusalsAndSanitizer(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("mag-off", 2);
            ServerPlayer p = joined.player;

            // Default OFF: fresh player without NBT pulls nothing.
            c.assertTrue(!GameModes.state(p).contains(ItemMagnet.STATE_KEY), "Fresh player has no magnet NBT");
            var defaults = ItemMagnet.settings(p);
            c.assertTrue(!defaults.enabled(), "Default enabled is OFF");
            c.assertValueEqual(defaults.range(), ItemMagnet.DEFAULT_RANGE, "Default range is 6");
            c.assertValueEqual(defaults.mode(), ItemMagnet.MODE_ALL, "Default mode is all");

            ItemEntity item = s.spawnItem(6.5, 2.3, 2.5, new ItemStack(Items.BREAD));
            ExperienceOrb orb = s.spawnOrb(6.5, 2.3, 3.5, 3);
            Vec3 itemStart = item.position();
            // Note: vanilla ExperienceOrb.followNearbyPlayer() runs independently on entity tick within 8 blocks,
            // so verify ItemMagnet itself pulls 0 entities and leaves the fresh orb's velocity untouched.
            c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Default OFF tickPlayer pulls 0 entities");
            c.assertTrue(orb.getDeltaMovement().length() < 0.001, "Default OFF leaves ExperienceOrb velocity zero in ItemMagnet");

            s.later(10, () -> {
                c.assertTrue(maxHorizontalMovement(item, itemStart) < 0.001
                    && item.getDeltaMovement().length() < 0.001, "Default OFF does not pull items");
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Default OFF still pulls 0 entities after ticks");

                // Enable magnet, then verify refusals.
                s.runCmd(p, "magnet on");
                c.assertTrue(ItemMagnet.canPull(p), "Active survivor can pull");

                // Protected navigator & convergence:* items must not be eligible.
                ItemEntity navItem = s.spawnItem(6.5, 2.3, 1.5, ServerMenu.navigator(p));
                c.assertTrue(!ItemMagnet.eligibleItem(p, navItem), "Menu navigator compass is never pulled");
                navItem.discard();
                var sword = Convergence.ITEMS.get("convergence:sword");
                if (sword != null) {
                    ItemEntity customItem = s.spawnItem(6.5, 2.3, 1.5, sword.getDefaultInstance());
                    c.assertTrue(!ItemMagnet.eligibleItem(p, customItem), "convergence:* item is never pulled");
                    customItem.discard();
                }

                // Adventure mode refused via real tick.
                p.setGameMode(GameType.ADVENTURE);
                c.assertTrue(!ItemMagnet.canPull(p), "Adventure game type refused");
                c.assertValueEqual(ItemMagnet.tickPlayer(p), 0, "Adventure tickPlayer pulls 0 entities");
                s.later(10, () -> {
                    c.assertTrue(maxHorizontalMovement(item, itemStart) < 0.001
                        && item.getDeltaMovement().length() < 0.001, "Adventure real tick does not pull items");
                    p.setGameMode(GameType.SURVIVAL);

                    // Wrong mode and invalid saved mode string.
                    String originalMode = GameModes.state(p).getStringOr("active", "SURVIVAL");
                    s.onClose(() -> GameModes.state(p).putString("active", originalMode));
                    GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                    c.assertTrue(!ItemMagnet.canPull(p), "Mismatched mode refused");
                    GameModes.state(p).putString("active", "INVALID_MODE");
                    c.assertTrue(!ItemMagnet.canPull(p), "Invalid mode string caught safely");
                    GameModes.state(p).putString("active", originalMode);

                    // ServerMenu.allowed refusal via active transition marker.
                    UUID id = p.getUUID();
                    GameModes.TRANSITIONS.add(id);
                    s.onClose(() -> GameModes.TRANSITIONS.remove(id));
                    try {
                        c.assertTrue(!ServerMenu.allowed(p) && !ItemMagnet.canPull(p),
                            "Transitioning player refused by ServerMenu.allowed");
                    } finally {
                        GameModes.TRANSITIONS.remove(id);
                    }

                    // Sanitizer: strips §. pairs, stray §, ISO controls, and Unicode FORMAT (bidi/zero-width).
                    String dirty = "§kSecret§lName\u202e\u200b\u2066\u0007\u0000§";
                    c.assertValueEqual(ItemMagnet.sanitize(dirty), "SecretName",
                        "Sanitizer strips §. pairs, stray §, ISO controls, and FORMAT code points");
                    String longInput = "§a" + "😀".repeat(140) + "\u202e";
                    String capped = ItemMagnet.capOverlay(longInput);
                    int codePoints = capped.codePointCount(0, capped.length());
                    c.assertValueEqual(codePoints, ItemMagnet.MAX_OVERLAY_CODE_POINTS,
                        "Overlay capped at exactly 120 Unicode code points without breaking surrogate pairs");
                    c.assertTrue(capped.chars().noneMatch(ch -> ch == '§' || Character.getType(ch) == Character.FORMAT),
                        "Capped overlay contains no § or FORMAT chars");

                    // Stale player reference after real disconnect refused.
                    ServerPlayer stale = p;
                    s.reconnect(joined, reloaded -> {
                        c.assertTrue(!ItemMagnet.isCurrentPlayer(stale), "Disconnected player fails isCurrentPlayer");
                        c.assertTrue(!ItemMagnet.canPull(stale), "Disconnected player cannot pull");
                        c.assertValueEqual(ItemMagnet.setEnabled(stale, false), 0, "Stale setEnabled refused");
                        c.assertValueEqual(ItemMagnet.setRange(stale, 4), 0, "Stale setRange refused");
                        c.assertValueEqual(ItemMagnet.setMode(stale, ItemMagnet.MODE_XP_ONLY), 0, "Stale setMode refused");
                        c.assertTrue(ItemMagnet.isCurrentPlayer(reloaded.player), "New session is current player");
                        s.succeed();
                    });
                });
            });
        });
    }
}
