package dev.convergence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Adversarial native-session GameTests for BuilderTorchAssist covering dual-layer light accuracy,
 * bounded scans, cold chunk boundaries, vanilla stock validation, two-way rollback, Creative parity,
 * mode/screen/border/fluid/redstone guards, UseBlockCallback cooperation, auto-place cooldowns,
 * mode-isolated persistence, fail-closed future/malformed NBT, sanitization, and rate limiting.
 */
public class BuilderTorchAssistGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final int RESTORE = QUIET | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;
    private static long ticketSequence = 3800L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final Map<String, List<ChunkPos>> leasedByDim = new LinkedHashMap<>();
        private final Map<String, ServerLevel> levelsByDim = new LinkedHashMap<>();
        private final Map<String, BlockPos> savedPosByKey = new LinkedHashMap<>();
        private final Map<String, BlockState> savedStateByKey = new LinkedHashMap<>();
        private final Map<String, ServerLevel> savedLevelByKey = new LinkedHashMap<>();
        private final List<Entity> spawned = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            leaseArea(level, c.absolutePos(new BlockPos(8, 2, 8)));
        }

        void leaseArea(ServerLevel targetLevel, BlockPos center) {
            String dim = targetLevel.dimension().identifier().toString();
            levelsByDim.put(dim, targetLevel);
            List<ChunkPos> leased = leasedByDim.computeIfAbsent(dim, k -> new ArrayList<>());
            Set<ChunkPos> unique = new HashSet<>(leased);
            for (int dx = -16; dx <= 16; dx += 16) {
                for (int dz = -16; dz <= 16; dz += 16) {
                    ChunkPos cp = new ChunkPos((center.getX() + dx) >> 4, (center.getZ() + dz) >> 4);
                    if (unique.add(cp)) {
                        targetLevel.getChunkSource().addTicketWithRadius(ticket, cp, 1);
                        leased.add(cp);
                    }
                }
            }
        }

        @Override void start() {
            BuilderTorchAssist.clearRuntimeState();
            body.accept(this);
        }

        private String blockKey(ServerLevel targetLevel, BlockPos pos) {
            return targetLevel.dimension().identifier() + ":" + pos.asLong();
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            return setIn(level, c.absolutePos(new BlockPos(x, y, z)), state);
        }

        BlockPos setAbs(BlockPos pos, BlockState state) {
            return setIn(level, pos, state);
        }

        BlockPos setIn(ServerLevel targetLevel, BlockPos pos, BlockState state) {
            BlockPos imm = pos.immutable();
            String key = blockKey(targetLevel, imm);
            if (!savedStateByKey.containsKey(key)) {
                savedPosByKey.put(key, imm);
                savedStateByKey.put(key, targetLevel.getBlockState(imm));
                savedLevelByKey.put(key, targetLevel);
            }
            targetLevel.setBlock(imm, state, Block.UPDATE_ALL);
            return imm;
        }

        /**
         * Builds a light-tight stone box from x1..x2, z1..z2, yFloor..yRoof (inclusive).
         * Interior air is (x1+1..x2-1, yFloor+1..yRoof-1, z1+1..z2-1).
         */
        void buildDarkRoom(int x1, int z1, int x2, int z2, int yFloor, int yRoof) {
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    for (int y = yFloor; y <= yRoof; y++) {
                        boolean shell = x == x1 || x == x2 || z == z1 || z == z2 || y == yFloor || y == yRoof;
                        set(x, y, z, (shell ? Blocks.STONE : Blocks.AIR).defaultBlockState());
                    }
                }
            }
        }

        /** Builds a light-tight stone room around an arbitrary position in any ServerLevel. */
        void buildDarkRoomAround(ServerLevel targetLevel, BlockPos floorCenter, int halfRadius, int height) {
            int yFloor = floorCenter.getY() - 1;
            int yRoof = floorCenter.getY() + height;
            for (int dx = -halfRadius; dx <= halfRadius; dx++) {
                for (int dz = -halfRadius; dz <= halfRadius; dz++) {
                    for (int y = yFloor; y <= yRoof; y++) {
                        boolean shell = Math.abs(dx) == halfRadius || Math.abs(dz) == halfRadius
                            || y == yFloor || y == yRoof;
                        setIn(targetLevel,
                            new BlockPos(floorCenter.getX() + dx, y, floorCenter.getZ() + dz),
                            (shell ? Blocks.STONE : Blocks.AIR).defaultBlockState());
                    }
                }
            }
        }

        void buildOpenSkyPad(int x1, int z1, int x2, int z2, int yFloor) {
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    set(x, yFloor, z, Blocks.STONE.defaultBlockState());
                    for (int y = yFloor + 1; y <= yFloor + 6; y++) {
                        set(x, y, z, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }

        Joined joinSurvivor(String name, int x, int z) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.setXRot(0.0f);
            p.setYRot(0.0f);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            GameModes.state(p).remove(BuilderTorchAssist.STATE_KEY);
            BuilderTorchAssist.resetCooldown(p.getUUID());
            placeAt(p, level, c.absolutePos(new BlockPos(x, 2, z)));
            return joined;
        }

        void placeAt(ServerPlayer p, ServerLevel targetLevel, BlockPos feet) {
            p.setPos(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5);
            p.setDeltaMovement(Vec3.ZERO);
            p.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, p.getYRot(), p.getXRot());
            for (Joined j : players) {
                if (j.player == p) j.drain();
            }
        }

        void moveRaw(ServerPlayer p, BlockPos feet) {
            p.setPos(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5);
            p.setDeltaMovement(Vec3.ZERO);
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

        void afterRaw(int ticks, Runnable action) {
            c.runAfterDelay(ticks, action);
        }

        List<Packet<?>> drainRaw(Joined joined) {
            List<Packet<?>> out = new ArrayList<>();
            for (Packet<?> pkt : joined.wire.drain()) {
                flattenPacket(pkt, out);
            }
            return out;
        }

        private void flattenPacket(Packet<?> pkt, List<Packet<?>> out) {
            if (pkt instanceof ClientboundBundlePacket bundle) {
                for (Packet<?> sub : bundle.subPackets()) flattenPacket(sub, out);
            } else {
                out.add(pkt);
            }
        }

        List<String> extractMessages(List<Packet<?>> packets) {
            List<String> texts = new ArrayList<>();
            for (Packet<?> pkt : packets) {
                if (pkt instanceof ClientboundSystemChatPacket chat) {
                    texts.add(chat.content().getString());
                } else if (pkt instanceof ClientboundSetActionBarTextPacket bar) {
                    texts.add(bar.text().getString());
                }
            }
            return texts;
        }

        int countNearbyTorchItems(ServerLevel targetLevel, BlockPos center, double radius) {
            AABB box = new AABB(center).inflate(radius);
            int total = 0;
            for (ItemEntity item : targetLevel.getEntitiesOfClass(ItemEntity.class, box)) {
                ItemStack stack = item.getItem();
                if (stack.is(Items.TORCH)) total += stack.getCount();
            }
            return total;
        }

        int totalConservedTorches(ServerPlayer p, ServerLevel targetLevel, BlockPos center, double radius) {
            Inventory inv = p.getInventory();
            int total = 0;
            for (int i = 0; i < BuilderTorchAssist.MAIN_INVENTORY_SIZE; i++) {
                ItemStack s = inv.getItem(i);
                if (s.is(Items.TORCH)) total += s.getCount();
            }
            ItemStack off = inv.getItem(Inventory.SLOT_OFFHAND);
            if (off.is(Items.TORCH)) total += off.getCount();
            return total + countNearbyTorchItems(targetLevel, center, radius);
        }

        @Override void cleanup() {
            RuntimeException problem = null;
            try {
                BuilderTorchAssist.clearRuntimeState();
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try {
                        undo.get(i).run();
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                for (Entity e : spawned) {
                    try {
                        if (!e.isRemoved()) e.discard();
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                spawned.clear();
                var keys = new ArrayList<>(savedStateByKey.keySet());
                for (int i = keys.size() - 1; i >= 0; i--) {
                    String key = keys.get(i);
                    try {
                        ServerLevel targetLevel = savedLevelByKey.get(key);
                        BlockPos pos = savedPosByKey.get(key);
                        BlockState original = savedStateByKey.get(key);
                        if (targetLevel.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null) {
                            BlockEntity be = targetLevel.getBlockEntity(pos);
                            if (be instanceof net.minecraft.world.Container container) {
                                container.clearContent();
                            }
                            if (!targetLevel.getBlockState(pos).equals(original)) {
                                boolean ok = targetLevel.setBlock(pos, original, RESTORE)
                                    && targetLevel.getBlockState(pos).equals(original);
                                if (!ok) {
                                    throw new IllegalStateException("Cleanup failed to restore " + pos
                                        + " to " + original + " (actual=" + targetLevel.getBlockState(pos) + ")");
                                }
                            }
                        }
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
            } finally {
                for (var entry : leasedByDim.entrySet()) {
                    ServerLevel targetLevel = levelsByDim.get(entry.getKey());
                    for (ChunkPos cp : entry.getValue()) {
                        try {
                            targetLevel.getChunkSource().removeTicketWithRadius(ticket, cp, 1);
                        } catch (RuntimeException failure) {
                            if (problem == null) problem = failure;
                            else problem.addSuppressed(failure);
                        }
                    }
                }
                leasedByDim.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    @GameTest(maxTicks = 1200)
    public void dualLayerLightAccuracyAndSkipOpenSky(GameTestHelper c) {
        run(c, s -> {
            // Join FIRST so NativeSessionFixture's spawn clearing doesn't breach the light-tight box.
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-light", 4, 4);
            // Build light-tight enclosed room at x=1..7, z=1..7, y=1..5 (interior air y=2..4).
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            // Open-sky stone pad outside at x=11..15, z=1..7, y=1.
            s.buildOpenSkyPad(11, 1, 15, 7, 1);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos outdoorSpot = c.absolutePos(new BlockPos(13, 2, 4));
            BlockPos outdoorSpot2 = c.absolutePos(new BlockPos(14, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 8));
            s.level.updateSkyBrightness();

            s.await("light engine settles dark room and open sky", 60, () ->
                s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, outdoorSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, outdoorSpot) > 0,
                () -> {
                    // 1. Enclosed dark room: block=0, sky=0 -> spawnUnsafe=true, skyLitOnly=false.
                    var dark = BuilderTorchAssist.sampleLight(s.level, darkSpot, 0);
                    c.assertTrue(dark != null, "sampleLight returns non-null for loaded dark spot");
                    c.assertValueEqual(dark.blockLight(), 0, "Enclosed room blockLight is 0");
                    c.assertValueEqual(dark.skyLight(), 0, "Enclosed room skyLight is 0");
                    c.assertTrue(dark.spawnUnsafe(), "Enclosed room is spawnUnsafe");
                    c.assertTrue(dark.belowThreshold(), "Enclosed room is below threshold 0");
                    c.assertFalse(dark.skyLitOnly(), "Enclosed room is NOT skyLitOnly");

                    // 2. Open-sky daytime spot: block=0, sky>0 -> spawnUnsafe=true AND skyLitOnly=true.
                    var openSky = BuilderTorchAssist.sampleLight(s.level, outdoorSpot, 0);
                    c.assertTrue(openSky != null, "sampleLight returns non-null for loaded outdoor spot");
                    c.assertValueEqual(openSky.blockLight(), 0, "Outdoor spot blockLight is 0");
                    c.assertTrue(openSky.skyLight() > 0, "Outdoor spot skyLight > 0");
                    c.assertTrue(openSky.spawnUnsafe(), "Outdoor spot with blockLight=0 is spawnUnsafe at night");
                    c.assertTrue(openSky.belowThreshold(), "Outdoor spot is below threshold 0");
                    c.assertTrue(openSky.skyLitOnly(), "Outdoor spot is flagged skyLitOnly");

                    // 3. /torchassist check outdoors reports both block= and sky= and sky-lit-only warning.
                    s.placeAt(p, s.level, outdoorSpot);
                    p.setXRot(90.0f); // look straight down so fallback hits feet area cleanly
                    s.drainRaw(joined);
                    s.runCmd(p, "torchassist check");
                    String outMsg = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
                    c.assertTrue(outMsg.contains("block=0") && outMsg.contains("sky="),
                        "Outdoor /torchassist check reports both block and sky light, got: " + outMsg);
                    c.assertTrue(outMsg.toLowerCase().contains("sky-lit only"),
                        "Outdoor /torchassist check warns on sky-lit-only trap, got: " + outMsg);

                    // 4. Default skip_open_sky == false allows outdoor placement.
                    c.assertFalse(BuilderTorchAssist.settings(p).skipOpenSky(), "Default skip_open_sky is false");
                    var placedOutdoor = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, outdoorSpot, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(placedOutdoor, BuilderTorchAssist.PlaceResult.PLACED,
                        "Default skip_open_sky=false allows outdoor placement");
                    c.assertTrue(s.level.getBlockState(outdoorSpot).is(Blocks.TORCH),
                        "Outdoor torch block placed");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, outdoorSpot, 6), 7,
                        "Exactly 1 torch consumed on outdoor placement");

                    // 5. After torch placed, blockLight > 0 -> NOT spawnUnsafe, and placement refuses ALREADY_LIT.
                    s.await("outdoor torch raises blockLight > 0", 40,
                        () -> s.level.getBrightness(LightLayer.BLOCK, outdoorSpot2) > 0,
                        () -> {
                            var lit = BuilderTorchAssist.sampleLight(s.level, outdoorSpot2, 0);
                            c.assertTrue(lit.blockLight() > 0, "Torch raises neighbor blockLight > 0");
                            c.assertFalse(lit.spawnUnsafe(), "Torch-lit spot is not spawnUnsafe");
                            c.assertFalse(lit.skyLitOnly(), "Torch-lit spot is not skyLitOnly");
                            BuilderTorchAssist.resetCooldown(p.getUUID());
                            var alreadyLit = BuilderTorchAssist.placeTorchInternal(
                                p, s.level, outdoorSpot2, Blocks.TORCH.defaultBlockState(), null, null);
                            c.assertValueEqual(alreadyLit, BuilderTorchAssist.PlaceResult.ALREADY_LIT,
                                "Lit spot refuses to waste a torch");
                            c.assertValueEqual(s.totalConservedTorches(p, s.level, outdoorSpot2, 6), 7,
                                "No torch consumed on ALREADY_LIT refusal");

                            // 6. Threshold check: raising threshold above neighbor blockLight treats it as dark again.
                            int bLight = lit.blockLight();
                            if (bLight < BuilderTorchAssist.MAX_THRESHOLD) {
                                var highThr = BuilderTorchAssist.sampleLight(s.level, outdoorSpot2, bLight);
                                c.assertTrue(highThr.belowThreshold(), "blockLight == threshold counts as belowThreshold");
                                var lowThr = BuilderTorchAssist.sampleLight(s.level, outdoorSpot2, Math.max(0, bLight - 1));
                                c.assertFalse(lowThr.belowThreshold(), "blockLight > threshold is NOT belowThreshold");
                            }

                            // 7. Enable /torchassist skipsky on -> skips open-sky dark spot, still places enclosed dark spot.
                            // Place farOpen 17 blocks from outdoorSpot (beyond torch radius 14) so blockLight == 0.
                            BlockPos farOpen = c.absolutePos(new BlockPos(30, 2, 4));
                            s.leaseArea(s.level, farOpen);
                            for (int dx = -1; dx <= 1; dx++) {
                                for (int dz = -1; dz <= 1; dz++) {
                                    s.setAbs(farOpen.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
                                    for (int dy = 0; dy <= 5; dy++) {
                                        s.setAbs(farOpen.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
                                    }
                                }
                            }
                            s.level.updateSkyBrightness();
                            s.runCmd(p, "torchassist skipsky on");
                            c.assertTrue(BuilderTorchAssist.settings(p).skipOpenSky(), "skipOpenSky enabled");

                            s.await("far open-sky spot settles to block=0 sky>0", 40,
                                () -> s.level.getBrightness(LightLayer.BLOCK, farOpen) == 0
                                    && s.level.getBrightness(LightLayer.SKY, farOpen) > 0,
                                () -> {
                                    s.moveRaw(p, farOpen);
                                    BuilderTorchAssist.resetCooldown(p.getUUID());
                                    var skipped = BuilderTorchAssist.placeTorchInternal(
                                        p, s.level, farOpen, Blocks.TORCH.defaultBlockState(), null, null);
                                    c.assertValueEqual(skipped, BuilderTorchAssist.PlaceResult.SKY_LIT_SKIPPED,
                                        "skip_open_sky=true skips open-sky dark spot");
                                    c.assertTrue(s.level.getBlockState(farOpen).isAir(),
                                        "Skipped open-sky spot stays AIR");
                                    c.assertValueEqual(s.totalConservedTorches(p, s.level, farOpen, 6), 7,
                                        "No torch consumed when open sky skipped");

                                    // Enclosed dark room still places even with skipSky ON.
                                    s.moveRaw(p, darkSpot);
                                    BuilderTorchAssist.clearRuntimeState();
                                    var placedDark = BuilderTorchAssist.placeTorchInternal(
                                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null);
                                    c.assertValueEqual(placedDark, BuilderTorchAssist.PlaceResult.PLACED,
                                        "skip_open_sky=true still places inside enclosed dark room");
                                    c.assertTrue(s.level.getBlockState(darkSpot).is(Blocks.TORCH),
                                        "Enclosed dark room received torch");
                                    c.assertValueEqual(s.totalConservedTorches(p, s.level, darkSpot, 6), 6,
                                        "Exactly 1 torch consumed inside enclosed dark room");
                                    s.succeed();
                                });
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void boundedScanAndColdChunkBoundary(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-scan", 7, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            s.buildOpenSkyPad(9, 1, 13, 7, 1);
            BlockPos scanCenter = c.absolutePos(new BlockPos(7, 2, 4));
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos openSpot = c.absolutePos(new BlockPos(11, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, scanCenter);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 4));
            s.level.updateSkyBrightness();

            s.await("scan arena light settles", 60, () ->
                s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, openSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, openSpot) > 0,
                () -> {
                    var summary = BuilderTorchAssist.scanLoadedArea(s.level, scanCenter, 99, 0);
                    c.assertTrue(summary.darkCount() > 0, "Bounded scan (clamped to 8) finds dark spots");
                    c.assertTrue(summary.spawnUnsafeCount() > 0, "Scan counts spawnUnsafe spots");
                    c.assertTrue(summary.skyLitOnlyCount() > 0, "Scan counts skyLitOnly spots");
                    c.assertTrue(summary.nearestDark() != null, "Scan reports nearestDark");
                    BlockPos near = summary.nearestDark().pos();
                    c.assertTrue(Math.abs(near.getX() - scanCenter.getX()) <= BuilderTorchAssist.MAX_SCAN_RADIUS
                        && Math.abs(near.getZ() - scanCenter.getZ()) <= BuilderTorchAssist.MAX_SCAN_RADIUS,
                        "Nearest dark spot stays within clamped max radius 8");

                    s.drainRaw(joined);
                    s.runCmd(p, "torchassist scan 6");
                    String scanMsg = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
                    c.assertTrue(scanMsg.contains("dark=") && scanMsg.contains("unsafe=") && scanMsg.contains("skyOnly="),
                        "Scan output reports dark/unsafe/skyOnly, got: " + scanMsg);

                    // Cold chunk boundary: far coordinates strictly unloaded before AND after.
                    BlockPos far = c.absolutePos(new BlockPos(16000, 2, 16000));
                    int farCx = far.getX() >> 4;
                    int farCz = far.getZ() >> 4;
                    c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                        "Far chunk starts unloaded");
                    c.assertFalse(BuilderTorchAssist.isLoadedPos(s.level, far),
                        "isLoadedPos returns false for unloaded chunk");
                    c.assertFalse(BuilderTorchAssist.allChunksLoaded(s.level, Vec3.atCenterOf(scanCenter), Vec3.atCenterOf(far)),
                        "allChunksLoaded returns false across cold chunk boundary");
                    c.assertTrue(BuilderTorchAssist.sampleLight(s.level, far, 0) == null,
                        "sampleLight returns null for unloaded chunk");

                    var coldScan = BuilderTorchAssist.scanLoadedArea(s.level, far, 4, 0);
                    c.assertValueEqual(coldScan.darkCount(), 0, "Cold scan finds 0 dark spots");
                    Set<Long> expectedUniqueChunks = new HashSet<>();
                    for (int dx = -4; dx <= 4; dx++) {
                        for (int dz = -4; dz <= 4; dz++) {
                            expectedUniqueChunks.add(ChunkPos.pack((far.getX() + dx) >> 4, (far.getZ() + dz) >> 4));
                        }
                    }
                    c.assertValueEqual(coldScan.skippedUnloadedChunks(), expectedUniqueChunks.size(),
                        "Cold radius-4 scan counts unique unloaded chunks exactly");
                    c.assertTrue(coldScan.nearestDark() == null, "Cold scan nearestDark is null");

                    var coldPlace = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, far, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(coldPlace, BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                        "Cold chunk placement is GUARD_DENIED");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, scanCenter, 6), 4,
                        "Cold chunk refusal consumes 0 torches");

                    // Verify ZERO chunks in the cold box (nor neighbor across boundary) were loaded.
                    for (int dx = -4; dx <= 4; dx += 4) {
                        for (int dz = -4; dz <= 4; dz += 4) {
                            BlockPos probe = far.offset(dx, 0, dz);
                            c.assertTrue(s.level.getChunkSource().getChunkNow(probe.getX() >> 4, probe.getZ() >> 4) == null,
                                "No chunk loaded during cold scan/place at " + probe);
                        }
                    }
                    c.assertTrue(s.level.getChunkSource().getChunkNow(farCx + 1, farCz) == null,
                        "Adjacent cold chunk stayed unloaded");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void survivalPlacementWallTorchStatsAndSlotRelookup(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-place", 3, 3);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos floorSpot = c.absolutePos(new BlockPos(3, 2, 3));
            BlockPos wallBlock = c.absolutePos(new BlockPos(1, 3, 7)); // west wall of interior
            BlockPos wallTorchPos = wallBlock.relative(Direction.EAST); // (2, 3, 7)
            BlockPos relookupSpot = c.absolutePos(new BlockPos(7, 2, 3));
            BlockPos offhandSpot = c.absolutePos(new BlockPos(7, 2, 7));

            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, floorSpot);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 5));

            s.await("dark room light settles for placement test", 60, () ->
                s.level.getBrightness(LightLayer.BLOCK, floorSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, floorSpot) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, wallTorchPos) == 0
                    && s.level.getBrightness(LightLayer.SKY, wallTorchPos) == 0,
                () -> {
                    int usedBefore = p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH));
                    int totalBefore = s.totalConservedTorches(p, s.level, floorSpot, 10);
                    c.assertValueEqual(totalBefore, 5, "Starts with 5 torches");

                    // 1. Floor torch via /torchassist place.
                    s.placeAt(p, s.level, floorSpot);
                    p.setXRot(90.0f);
                    s.runCmd(p, "torchassist place");
                    c.assertTrue(s.level.getBlockState(floorSpot).is(Blocks.TORCH), "Floor torch placed");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, floorSpot, 10), 4,
                        "Exact inventory conservation: 1 torch consumed (5 -> 4)");
                    c.assertTrue(p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH)) > usedBefore,
                        "Stats.ITEM_USED(Items.TORCH) incremented via normal ItemStack.useOn path");

                    // 2. Re-place at already-lit spot refuses.
                    BuilderTorchAssist.resetCooldown(p.getUUID());
                    s.await("floor torch lights up room spot", 40,
                        () -> s.level.getBrightness(LightLayer.BLOCK, floorSpot) > 0,
                        () -> {
                            c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0,
                                "Already-lit spot refuses second torch");
                            c.assertValueEqual(s.totalConservedTorches(p, s.level, floorSpot, 10), 4,
                                "No extra torch consumed on lit spot");

                            // 3. Rebuild room dark and test wall torch on horizontal solid face (EAST).
                            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
                            s.await("dark room resets to 0 for wall torch", 40,
                                () -> s.level.getBrightness(LightLayer.BLOCK, wallTorchPos) == 0,
                                () -> {
                                    BuilderTorchAssist.clearRuntimeState();
                                    int usedBeforeWall = p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH));
                                    Vec3 hitVec = Vec3.atCenterOf(wallBlock).add(0.5, 0.0, 0.0);
                                    BlockHitResult hit = new BlockHitResult(hitVec, Direction.EAST, wallBlock, false);
                                    BlockState wallTorchState = BuilderTorchAssist.torchStateForHit(hit);
                                    c.assertTrue(wallTorchState != null && wallTorchState.is(Blocks.WALL_TORCH)
                                        && wallTorchState.getValue(WallTorchBlock.FACING) == Direction.EAST,
                                        "torchStateForHit produces WALL_TORCH facing EAST");
                                    var wallRes = BuilderTorchAssist.placeTorchInternalWithHit(
                                        p, s.level, wallTorchPos, wallTorchState, hit, null, null, null);
                                    c.assertValueEqual(wallRes, BuilderTorchAssist.PlaceResult.PLACED,
                                        "Wall torch placement succeeded");
                                    BlockState placedWall = s.level.getBlockState(wallTorchPos);
                                    c.assertTrue(placedWall.is(Blocks.WALL_TORCH)
                                        && placedWall.getValue(WallTorchBlock.FACING) == Direction.EAST,
                                        "Placed block is WALL_TORCH facing EAST");
                                    c.assertValueEqual(s.totalConservedTorches(p, s.level, wallTorchPos, 10), 3,
                                        "Wall torch consumed exactly 1 torch (4 -> 3)");
                                    c.assertTrue(p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH)) > usedBeforeWall,
                                        "Wall torch increments Stats.ITEM_USED(Items.TORCH)");

                                    // 4. Torch slot re-lookup: selected slot holds pickaxe, torches in slot 7.
                                    s.buildDarkRoom(1, 1, 9, 9, 1, 5);
                                    p.getInventory().clearContent();
                                    p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
                                    p.getInventory().setSelectedSlot(0);
                                    p.getInventory().setItem(7, new ItemStack(Items.TORCH, 2));
                                    s.await("dark room resets for slot re-lookup", 40,
                                        () -> s.level.getBrightness(LightLayer.BLOCK, relookupSpot) == 0,
                                        () -> {
                                            c.assertValueEqual(BuilderTorchAssist.findVanillaTorchSlot(p), 7,
                                                "findVanillaTorchSlot locates torches in slot 7 while slot 0 holds pickaxe");
                                            BuilderTorchAssist.clearRuntimeState();
                                            var slotRes = BuilderTorchAssist.placeTorchInternal(
                                                p, s.level, relookupSpot, Blocks.TORCH.defaultBlockState(), null, null);
                                            c.assertValueEqual(slotRes, BuilderTorchAssist.PlaceResult.PLACED,
                                                "Placement succeeded via hotbar slot 7 re-lookup");
                                            c.assertValueEqual(p.getInventory().getItem(7).getCount(), 1,
                                                "Consumed exactly 1 torch from slot 7");

                                            // 5. Offhand torch re-lookup.
                                            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
                                            p.getInventory().clearContent();
                                            p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
                                            p.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.TORCH, 2));
                                            s.await("dark room resets for offhand re-lookup", 40,
                                                () -> s.level.getBrightness(LightLayer.BLOCK, offhandSpot) == 0,
                                                () -> {
                                                    c.assertValueEqual(BuilderTorchAssist.findVanillaTorchSlot(p),
                                                        Inventory.SLOT_OFFHAND,
                                                        "findVanillaTorchSlot locates torches in offhand");
                                                    BuilderTorchAssist.clearRuntimeState();
                                                    var offRes = BuilderTorchAssist.placeTorchInternal(
                                                        p, s.level, offhandSpot, Blocks.TORCH.defaultBlockState(), null, null);
                                                    c.assertValueEqual(offRes, BuilderTorchAssist.PlaceResult.PLACED,
                                                        "Placement succeeded using offhand torch");
                                                    c.assertValueEqual(p.getInventory().getItem(Inventory.SLOT_OFFHAND).getCount(), 1,
                                                        "Consumed exactly 1 torch from offhand");
                                                    s.succeed();
                                                });
                                        });
                                });
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void strictTorchStockValidationZeroMutation(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-stock", 4, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);

            s.await("dark room settles for stock validation", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    // 1. Zero torches.
                    p.getInventory().clearContent();
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "0 torches rejected");
                    c.assertTrue(s.level.getBlockState(darkSpot).isAir(), "World untouched on 0 torches");

                    // 2. Custom-named torch.
                    ItemStack named = new ItemStack(Items.TORCH, 3);
                    named.set(DataComponents.CUSTOM_NAME, Component.literal("Special Torch"));
                    c.assertFalse(BuilderTorchAssist.isVanillaTorch(named), "Custom-named torch rejected");
                    p.getInventory().setItem(0, named);
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Custom-named torch refused placement");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 3, "Custom-named torch untouched");

                    // 3. Lore torch.
                    ItemStack lore = new ItemStack(Items.TORCH, 2);
                    lore.set(DataComponents.LORE, new ItemLore(List.of(Component.literal("Keepsake"))));
                    c.assertFalse(BuilderTorchAssist.isVanillaTorch(lore), "Lore torch rejected");
                    p.getInventory().setItem(0, lore);
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Lore torch refused placement");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 2, "Lore torch untouched");

                    // 4. CUSTOM_DATA torch.
                    ItemStack customData = new ItemStack(Items.TORCH, 2);
                    CompoundTag cd = new CompoundTag();
                    cd.putString("tag", "quest");
                    customData.set(DataComponents.CUSTOM_DATA, CustomData.of(cd));
                    c.assertFalse(BuilderTorchAssist.isVanillaTorch(customData), "CUSTOM_DATA torch rejected");
                    p.getInventory().setItem(0, customData);
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "CUSTOM_DATA torch refused placement");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 2, "CUSTOM_DATA torch untouched");

                    // 5. Enchanted torch.
                    ItemStack enchanted = new ItemStack(Items.TORCH, 1);
                    var enchants = s.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
                    enchanted.enchant(enchants.getOrThrow(Enchantments.UNBREAKING), 1);
                    c.assertFalse(BuilderTorchAssist.isVanillaTorch(enchanted), "Enchanted torch rejected");
                    p.getInventory().setItem(0, enchanted);
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Enchanted torch refused placement");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 1, "Enchanted torch untouched");

                    // 6. Oversized stack (count > maxStackSize).
                    ItemStack oversized = new ItemStack(Items.TORCH, 1);
                    oversized.setCount(oversized.getMaxStackSize() + 1);
                    c.assertFalse(BuilderTorchAssist.isVanillaTorch(oversized), "Oversized torch stack rejected");
                    p.getInventory().setItem(0, oversized);
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Oversized torch stack refused placement");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 65, "Oversized torch stack untouched");

                    // 7. Protected navigator and convergence:* custom items rejected.
                    c.assertFalse(BuilderTorchAssist.isVanillaTorch(ServerMenu.navigator(p)),
                        "ServerMenu navigator rejected");
                    var sword = Convergence.ITEMS.get("convergence:sword");
                    if (sword != null) {
                        c.assertFalse(BuilderTorchAssist.isVanillaTorch(sword.getDefaultInstance()),
                            "convergence:* item rejected");
                    }
                    c.assertTrue(s.level.getBlockState(darkSpot).isAir(), "Dark spot remained AIR across all refusals");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void rollbackSafetyBothDirections(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-rollback", 4, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos grassSpot = c.absolutePos(new BlockPos(3, 2, 4));
            // Give SHORT_GRASS a valid dirt support block so it survives neighbor updates on rollback.
            s.setAbs(grassSpot.below(), Blocks.GRASS_BLOCK.defaultBlockState());
            s.setAbs(grassSpot, Blocks.SHORT_GRASS.defaultBlockState());
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 5));

            s.await("dark room settles for rollback test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    // Direction 1: placer fails -> consumer MUST NOT be called, torch stock untouched.
                    s.drainRaw(joined);
                    AtomicBoolean consumerCalled = new AtomicBoolean(false);
                    var blocked = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> false,
                        (pl, slot) -> {
                            consumerCalled.set(true);
                            return true;
                        });
                    c.assertValueEqual(blocked, BuilderTorchAssist.PlaceResult.BLOCKED,
                        "Failing placer returns BLOCKED");
                    c.assertFalse(consumerCalled.get(), "Consumer is NEVER called when placer fails");
                    c.assertTrue(s.level.getBlockState(darkSpot).isAir(), "Block remains AIR when placer fails");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5,
                        "Torch stock completely untouched when placer fails");
                    var blockedPkts = s.drainRaw(joined);
                    c.assertTrue(blockedPkts.stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                        "Ghost-torch resync sends ClientboundBlockUpdatePacket on BLOCKED");

                    // Direction 2: placer succeeds, consumer fails -> placed torch rolled back to previousState (AIR).
                    BuilderTorchAssist.resetCooldown(p.getUUID());
                    AtomicBoolean placerCalled = new AtomicBoolean(false);
                    var rolledBack = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> {
                            placerCalled.set(true);
                            return lvl.setBlock(pos, st, Block.UPDATE_ALL);
                        },
                        (pl, slot) -> false);
                    c.assertTrue(placerCalled.get(), "Placer ran before consumer failed");
                    c.assertValueEqual(rolledBack, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Failing consumer returns ROLLED_BACK");
                    c.assertTrue(s.level.getBlockState(darkSpot).isAir(),
                        "Placed torch rolled back cleanly to AIR");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5,
                        "Torch stock untouched after rollback");
                    var rollbackPkts = s.drainRaw(joined);
                    c.assertTrue(rollbackPkts.stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                        "Ghost-torch resync sends ClientboundBlockUpdatePacket on ROLLED_BACK");

                    // Direction 2b: rollback restores non-AIR replaceable previousState (SHORT_GRASS).
                    BuilderTorchAssist.clearRuntimeState();
                    var rolledBackGrass = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, grassSpot, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                        (pl, slot) -> false);
                    c.assertValueEqual(rolledBackGrass, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Failing consumer on grass returns ROLLED_BACK");
                    c.assertTrue(s.level.getBlockState(grassSpot).is(Blocks.SHORT_GRASS),
                        "Placed torch rolled back cleanly to previous SHORT_GRASS state");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5,
                        "Torch stock still 5 after grass rollback");

                    // Direction 3: verified rollback via placeTorchInternalWithRollback reports ROLLBACK_INCOMPLETE
                    // when restorer returns false or leaves the wrong block state behind.
                    BuilderTorchAssist.clearRuntimeState();
                    try {
                        s.drainRaw(joined);
                        var incompleteFalse = BuilderTorchAssist.placeTorchInternalWithRollback(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null,
                            (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                            (pl, slot) -> false,
                            (lvl, pos, prev) -> false);
                        c.assertValueEqual(incompleteFalse, BuilderTorchAssist.PlaceResult.ROLLBACK_INCOMPLETE,
                            "Failing restorer returns ROLLBACK_INCOMPLETE");
                        c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5,
                            "Torch stock untouched on ROLLBACK_INCOMPLETE");
                        c.assertTrue(s.drainRaw(joined).stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                            "Ghost-torch resync emitted on ROLLBACK_INCOMPLETE");
                    } finally {
                        s.level.setBlock(darkSpot, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    }

                    BuilderTorchAssist.clearRuntimeState();
                    try {
                        s.drainRaw(joined);
                        var incompleteWrong = BuilderTorchAssist.placeTorchInternalWithRollback(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null,
                            (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                            (pl, slot) -> false,
                            (lvl, pos, prev) -> lvl.setBlock(pos, Blocks.COBBLESTONE.defaultBlockState(), Block.UPDATE_ALL));
                        c.assertValueEqual(incompleteWrong, BuilderTorchAssist.PlaceResult.ROLLBACK_INCOMPLETE,
                            "Restorer leaving wrong block state returns ROLLBACK_INCOMPLETE");
                        c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5,
                            "Torch stock untouched on wrong-state ROLLBACK_INCOMPLETE");
                        c.assertTrue(s.drainRaw(joined).stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                            "Ghost-torch resync emitted on wrong-state ROLLBACK_INCOMPLETE");
                    } finally {
                        s.level.setBlock(darkSpot, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    }
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void creativeParityNoConsumption(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-creative", 3, 3);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos darkA = c.absolutePos(new BlockPos(3, 2, 3));
            BlockPos darkB = c.absolutePos(new BlockPos(7, 2, 7));
            BlockPos wirePos = c.absolutePos(new BlockPos(5, 2, 5));
            s.setAbs(wirePos, Blocks.REDSTONE_WIRE.defaultBlockState());
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkA);
            p.setGameMode(GameType.CREATIVE);
            s.onClose(() -> p.setGameMode(GameType.SURVIVAL));

            s.await("dark room settles for creative parity", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkA) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, darkB) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkA) == 0,
                () -> {
                    // Case A: 0 torches in Creative still places cleanly without creating player .dat.
                    c.assertValueEqual(BuilderTorchAssist.monotonicTick(p),
                        Math.max(0L, s.server.overworld().getGameTime()),
                        "monotonicTick matches canonical overworld gameTime");
                    Path playerDat = s.server.getWorldPath(LevelResource.PLAYER_DATA_DIR)
                        .resolve(p.getStringUUID() + ".dat");
                    boolean datExistedBefore = Files.exists(playerDat);
                    byte[] datBytesBefore = datExistedBefore ? readBytesUnchecked(playerDat) : null;
                    p.getInventory().clearContent();
                    var resA = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkA, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(resA, BuilderTorchAssist.PlaceResult.PLACED,
                        "Creative player places torch with 0 inventory torches");
                    c.assertTrue(s.level.getBlockState(darkA).is(Blocks.TORCH), "Creative torch placed at darkA");
                    c.assertValueEqual(BuilderTorchAssist.countVanillaTorches(p), 0, "No torches spawned in inventory");
                    c.assertValueEqual(Files.exists(playerDat), datExistedBefore,
                        "Creative placement does not needlessly create player .dat");
                    if (datExistedBefore) {
                        c.assertTrue(java.util.Arrays.equals(readBytesUnchecked(playerDat), datBytesBefore),
                            "Creative placement does not rewrite existing player .dat");
                    }

                    // Case B: 4 torches in Creative places without consuming stock.
                    BuilderTorchAssist.clearRuntimeState();
                    p.getInventory().setItem(0, new ItemStack(Items.TORCH, 4));
                    var resB = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkB, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(resB, BuilderTorchAssist.PlaceResult.PLACED,
                        "Creative player places torch while holding torches");
                    c.assertTrue(s.level.getBlockState(darkB).is(Blocks.TORCH), "Creative torch placed at darkB");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 4,
                        "Creative placement did NOT consume torch stack");

                    // Case C: Creative still obeys redstone protection.
                    BuilderTorchAssist.resetCooldown(p.getUUID());
                    var redstoneRes = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, wirePos, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(redstoneRes, BuilderTorchAssist.PlaceResult.INVALID_TARGET,
                        "Creative player still refused from overwriting redstone wire");
                    c.assertTrue(s.level.getBlockState(wirePos).is(Blocks.REDSTONE_WIRE),
                        "Redstone wire preserved in Creative");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeScreenBorderFluidRedstoneAndSupportGuards(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-guards", 3, 3);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(3, 2, 3));
            BlockPos waterSpot = c.absolutePos(new BlockPos(5, 2, 3));
            BlockPos lavaSpot = c.absolutePos(new BlockPos(6, 2, 3));
            BlockPos wireSpot = c.absolutePos(new BlockPos(7, 2, 3));
            BlockPos repeaterSpot = c.absolutePos(new BlockPos(5, 2, 5));
            BlockPos solidSpot = c.absolutePos(new BlockPos(6, 2, 5));
            BlockPos floatAirSpot = c.absolutePos(new BlockPos(7, 3, 5));

            // Keep Blocks.LAVA out until step 6 so its light level 15 does not illuminate darkSpot.
            s.setAbs(waterSpot, Blocks.WATER.defaultBlockState());
            s.setAbs(wireSpot, Blocks.REDSTONE_WIRE.defaultBlockState());
            s.setAbs(repeaterSpot, Blocks.REPEATER.defaultBlockState().setValue(RepeaterBlock.DELAY, 2));
            s.setAbs(solidSpot, Blocks.STONE.defaultBlockState());

            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 5));

            s.await("dark room settles for guard tests", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    // 1. Adventure mode rejected.
                    p.setGameMode(GameType.ADVENTURE);
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.GUARD_DENIED, "Adventure mode rejected");
                    c.assertTrue(s.level.getBlockState(darkSpot).isAir(), "Adventure left world untouched");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5, "Adventure consumed 0 torches");

                    // 2. Spectator mode rejected AND receives ZERO chat/overlay messages.
                    p.setGameMode(GameType.SPECTATOR);
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.showStatus(p), 0, "Spectator status returns 0");
                    c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 0, "Spectator on returns 0");
                    c.assertValueEqual(BuilderTorchAssist.checkLight(p), 0, "Spectator check returns 0");
                    c.assertValueEqual(BuilderTorchAssist.scanArea(p, 4), 0, "Spectator scan returns 0");
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "Spectator place returns 0");
                    s.runCmd(p, "torchassist status");
                    s.runCmd(p, "torchassist place");
                    c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.GUARD_DENIED, "Spectator placeTorchInternal rejected");
                    c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(),
                        "Spectator must receive ZERO chat or overlay messages");
                    p.setGameMode(GameType.SURVIVAL);

                    // 3. Invalid/mismatched active mode string safely handled (no throw, GUARD_DENIED).
                    String origMode = GameModes.state(p).getStringOr("active", GameModes.of(s.level).name());
                    s.onClose(() -> GameModes.state(p).putString("active", origMode));
                    try {
                        GameModes.state(p).putString("active", "INVALID_FUTURE_MODE");
                        c.assertTrue(BuilderTorchAssist.safeMode(p) == null, "safeMode catches invalid mode string");
                        c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED, "Invalid mode string rejected");
                        GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                        c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED, "Mode/world mismatch rejected");
                    } finally {
                        GameModes.state(p).putString("active", origMode);
                    }

                    // 4. Open non-empty screen rejects placement and settings mutation (with feedback for non-spectators).
                    p.openMenu(new SimpleMenuProvider(
                        (sync, inv, who) -> ChestMenu.threeRows(sync, inv, new SimpleContainer(27)),
                        Component.literal("Guard Chest")));
                    try {
                        c.assertFalse(InfinityJourney.emptyScreen(p), "Chest menu is non-empty screen");
                        c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED, "Open screen rejects placement");
                        s.drainRaw(joined);
                        c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 0,
                            "Open screen rejects settings mutation");
                        c.assertTrue(!s.extractMessages(s.drainRaw(joined)).isEmpty(),
                            "Open screen refusal notifies Survival player");
                        p.setGameMode(GameType.SPECTATOR);
                        s.drainRaw(joined);
                        c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 0,
                            "Open screen still rejects Spectator");
                        c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(),
                            "Open screen refusal stays silent for Spectator");
                    } finally {
                        p.setGameMode(GameType.SURVIVAL);
                        p.closeContainer();
                    }
                    c.assertTrue(InfinityJourney.emptyScreen(p), "Screen closed cleanly");

                    // 5. Outside WorldBorder rejected cleanly.
                    var border = s.level.getWorldBorder();
                    double oldCx = border.getCenterX();
                    double oldCz = border.getCenterZ();
                    double oldSize = border.getSize();
                    try {
                        border.setCenter(darkSpot.getX() + 100.5, darkSpot.getZ() + 100.5);
                        border.setSize(4.0);
                        c.assertFalse(border.isWithinBounds(darkSpot), "darkSpot is outside shrunken border");
                        c.assertTrue(BuilderTorchAssist.sampleLight(s.level, darkSpot, 0) == null,
                            "sampleLight returns null outside WorldBorder");
                        c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED, "Outside WorldBorder rejected");
                        c.assertTrue(s.level.getBlockState(darkSpot).isAir(), "World untouched outside border");
                        c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5, "0 torches consumed outside border");
                    } finally {
                        border.setCenter(oldCx, oldCz);
                        border.setSize(oldSize);
                    }

                    // 6. Protected fluids, redstone, solid blocks, and unsupported air rejected.
                    s.setAbs(lavaSpot, Blocks.LAVA.defaultBlockState());
                    BlockPos[] protectedSpots = {waterSpot, lavaSpot, wireSpot, repeaterSpot, solidSpot, floatAirSpot};
                    for (BlockPos spot : protectedSpots) {
                        BlockState before = s.level.getBlockState(spot);
                        BuilderTorchAssist.resetCooldown(p.getUUID());
                        var res = BuilderTorchAssist.placeTorchInternal(
                            p, s.level, spot, Blocks.TORCH.defaultBlockState(), null, null);
                        c.assertValueEqual(res, BuilderTorchAssist.PlaceResult.INVALID_TARGET,
                            "Refused invalid/protected target " + before.getBlock());
                        c.assertTrue(s.level.getBlockState(spot).equals(before),
                            "Protected block unchanged at " + spot);
                    }
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 5,
                        "All 6 protected refusals consumed 0 torches");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void useBlockCallbackCooperationAndDualHandSafety(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-use", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos floorStone = c.absolutePos(new BlockPos(4, 1, 4));
            BlockPos torchAbove = floorStone.above();
            // Place interactive/signal/BE blocks ON the solid y=1 floor so the floor stays light-tight.
            BlockPos redstoneBlock = c.absolutePos(new BlockPos(6, 2, 4));
            BlockPos chestBlock = c.absolutePos(new BlockPos(7, 2, 4));
            BlockPos craftBlock = c.absolutePos(new BlockPos(7, 2, 3));
            s.setAbs(redstoneBlock, Blocks.REDSTONE_BLOCK.defaultBlockState());
            s.setAbs(chestBlock, Blocks.CHEST.defaultBlockState());
            s.setAbs(craftBlock, Blocks.CRAFTING_TABLE.defaultBlockState());

            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, torchAbove);
            p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(7, new ItemStack(Items.TORCH, 4));
            p.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.TORCH, 2));

            BlockHitResult stoneHit = new BlockHitResult(
                Vec3.atCenterOf(floorStone).add(0, 0.5, 0), Direction.UP, floorStone, false);
            BlockHitResult redstoneHit = new BlockHitResult(
                Vec3.atCenterOf(redstoneBlock).add(0, 0.5, 0), Direction.UP, redstoneBlock, false);
            BlockHitResult chestHit = new BlockHitResult(
                Vec3.atCenterOf(chestBlock).add(0, 0.5, 0), Direction.UP, chestBlock, false);
            BlockHitResult craftHit = new BlockHitResult(
                Vec3.atCenterOf(craftBlock).add(0, 0.5, 0), Direction.UP, craftBlock, false);

            s.await("dark room settles for UseBlockCallback test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, torchAbove) == 0
                    && s.level.getBrightness(LightLayer.SKY, torchAbove) == 0,
                () -> {
                    var cb = UseBlockCallback.EVENT.invoker();

                    // 1. Disabled (default OFF) -> PASS even sneaking with pickaxe.
                    p.setShiftKeyDown(true);
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                        InteractionResult.PASS, "OFF returns PASS");

                    // Enable TorchAssist.
                    s.runCmd(p, "torchassist on");
                    c.assertTrue(BuilderTorchAssist.settings(p).enabled(), "TorchAssist enabled via /torchassist on");

                    // 2. Not sneaking -> PASS.
                    p.setShiftKeyDown(false);
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                        InteractionResult.PASS, "Non-sneaking returns PASS");

                    // 3. Geyser dual-hand OFF_HAND -> PASS with zero offhand consumption.
                    p.setShiftKeyDown(true);
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.OFF_HAND, stoneHit),
                        InteractionResult.PASS, "OFF_HAND returns PASS (Geyser dual-hand safety)");
                    c.assertValueEqual(p.getInventory().getItem(Inventory.SLOT_OFFHAND).getCount(), 2,
                        "Offhand stack untouched on OFF_HAND callback");

                    // 4. Holding hoe (CropHarvesterHoe cooperation) -> PASS.
                    p.getInventory().setItem(0, new ItemStack(Items.IRON_HOE));
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                        InteractionResult.PASS, "Hoe returns PASS (CropHarvesterHoe cooperation)");

                    // 5. Holding non-mining item -> PASS.
                    p.getInventory().setItem(0, new ItemStack(Items.STICK));
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                        InteractionResult.PASS, "Non-mining stick returns PASS");

                    // 6. Clicking signal source / block entity -> PASS.
                    p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, redstoneHit),
                        InteractionResult.PASS, "Signal source click returns PASS");
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, chestHit),
                        InteractionResult.PASS, "BlockEntity (chest) click returns PASS");
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, craftHit),
                        InteractionResult.PASS, "Interactive block (crafting table) click returns PASS");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, torchAbove, 8), 6,
                        "Zero torches consumed across all PASS cases");

                    // 7. Sneak + MAIN_HAND + pickaxe + dark stone face + enabled -> SUCCESS + consumes 1 torch!
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                        InteractionResult.SUCCESS, "Valid sneak-right-click returns SUCCESS");
                    c.assertTrue(s.level.getBlockState(torchAbove).is(Blocks.TORCH), "Torch placed by callback");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, torchAbove, 8), 5,
                        "Exactly 1 torch consumed (6 -> 5)");

                    // 8. Immediate repeat on dark adjacent spot is rate-limited by cooldown -> PASS.
                    BlockPos floorStone2 = c.absolutePos(new BlockPos(3, 1, 3));
                    BlockHitResult stoneHit2 = new BlockHitResult(
                        Vec3.atCenterOf(floorStone2).add(0, 0.5, 0), Direction.UP, floorStone2, false);
                    c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit2),
                        InteractionResult.PASS, "Immediate second click during cooldown returns PASS");
                    c.assertTrue(s.level.getBlockState(floorStone2.above()).isAir(), "Second spot stayed AIR on cooldown");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, torchAbove, 8), 5,
                        "Zero extra torch consumed during cooldown");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void autoPlaceTickFlowCooldownAndTimberBurstSafety(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-auto", 4, 4);
            s.buildDarkRoom(1, 1, 13, 7, 1, 5);
            // Solid partition wall at x=7 isolates darkA and darkB so darkA's torch cannot illuminate darkB.
            for (int z = 1; z <= 7; z++) {
                for (int y = 1; y <= 5; y++) {
                    s.set(7, y, z, Blocks.STONE.defaultBlockState());
                }
            }
            BlockPos darkA = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos darkB = c.absolutePos(new BlockPos(10, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkA);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 5));

            s.await("dark room settles for auto-place test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkA) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, darkB) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkA) == 0,
                () -> {
                    // 1. Default OFF: standing in darkness across 12 real ticks places ZERO torches.
                    c.assertFalse(BuilderTorchAssist.settings(p).enabled(), "Default enabled is false");
                    c.assertFalse(BuilderTorchAssist.settings(p).autoPlace(), "Default autoPlace is false");
                    s.later(12, () -> {
                        c.assertTrue(s.level.getBlockState(darkA).isAir(), "Default OFF places nothing during ticks");
                        c.assertValueEqual(s.totalConservedTorches(p, s.level, darkA, 10), 5,
                            "Default OFF consumes 0 torches");

                        // 2. Enable /torchassist auto on -> real END_SERVER_TICK places torch at darkA.
                        s.runCmd(p, "torchassist auto on");
                        c.assertTrue(BuilderTorchAssist.settings(p).enabled(), "auto on also enables TorchAssist");
                        c.assertTrue(BuilderTorchAssist.settings(p).autoPlace(), "autoPlace is true");

                        s.await("END_SERVER_TICK auto-places torch at darkA", 20,
                            () -> s.level.getBlockState(darkA).is(Blocks.TORCH),
                            () -> {
                                c.assertValueEqual(s.totalConservedTorches(p, s.level, darkA, 12), 4,
                                    "Auto-place consumed exactly 1 torch (5 -> 4)");

                                // 3. Simulate Timber/rapid multi-block burst immediately at darkB inside 10L-tick cooldown.
                                s.moveRaw(p, darkB);
                                int placedDuringBurst = 0;
                                for (int i = 0; i < 8; i++) {
                                    var r = BuilderTorchAssist.tickPlayer(p);
                                    if (r == BuilderTorchAssist.PlaceResult.PLACED) placedDuringBurst++;
                                    else c.assertValueEqual(r, BuilderTorchAssist.PlaceResult.COOLDOWN,
                                        "Burst attempt " + i + " blocked by COOLDOWN");
                                }
                                c.assertValueEqual(placedDuringBurst, 0, "Zero extra torches placed during cooldown burst");
                                c.assertTrue(s.level.getBlockState(darkB).isAir(), "darkB remains AIR during cooldown");
                                c.assertValueEqual(s.totalConservedTorches(p, s.level, darkB, 12), 4,
                                    "Burst consumed 0 extra torches");

                                // 4. Wait past AUTO_COOLDOWN_TICKS (10L) -> auto-place lights darkB cleanly.
                                s.later((int) BuilderTorchAssist.AUTO_COOLDOWN_TICKS + 4, () -> {
                                    s.await("auto-place lights darkB after cooldown", 20,
                                        () -> s.level.getBlockState(darkB).is(Blocks.TORCH),
                                        () -> {
                                            c.assertValueEqual(s.totalConservedTorches(p, s.level, darkB, 12), 3,
                                                "Second auto-place consumed exactly 1 more torch (4 -> 3)");
                                            s.succeed();
                                        });
                                });
                            });
                    });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void persistenceModeIsolationBareStatusAndIdempotence(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("ta-persist", 4, 4);
            ServerPlayer p = joined.player;

            // 1. Bare /torchassist is read-only status (does NOT toggle enabled or write NBT).
            c.assertFalse(GameModes.state(p).contains(BuilderTorchAssist.STATE_KEY), "Fresh player has no NBT");
            s.drainRaw(joined);
            s.runCmd(p, "torchassist");
            c.assertFalse(BuilderTorchAssist.settings(p).enabled(), "Bare /torchassist does NOT toggle enabled");
            c.assertFalse(GameModes.state(p).contains(BuilderTorchAssist.STATE_KEY),
                "Bare /torchassist does NOT create NBT");
            String statusMsg = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
            c.assertTrue(statusMsg.contains("TorchAssist OFF"), "Bare status reports TorchAssist OFF, got: " + statusMsg);

            // 2. Idempotent /torchassist off when already OFF skips writing NBT.
            s.runCmd(p, "torchassist off");
            c.assertFalse(GameModes.state(p).contains(BuilderTorchAssist.STATE_KEY),
                "Idempotent off when already OFF skips writing NBT");

            // 3. Configure all settings in Survival mode.
            s.runCmd(p, "torchassist on");
            s.runCmd(p, "torchassist auto on");
            s.runCmd(p, "torchassist skipsky on");
            s.runCmd(p, "torchassist threshold 4");

            // Verify out-of-range thresholds refused.
            c.assertValueEqual(BuilderTorchAssist.setThreshold(p, -1), 0, "Threshold -1 refused");
            c.assertValueEqual(BuilderTorchAssist.setThreshold(p, 14), 0, "Threshold 14 refused");
            c.assertValueEqual(BuilderTorchAssist.settings(p).threshold(), 4, "Threshold stayed 4");

            // 4. Mode-keyed settings isolation: other modes remain default OFF.
            GameModes.Mode current = BuilderTorchAssist.safeMode(p);
            c.assertValueEqual(BuilderTorchAssist.settings(p, current),
                new BuilderTorchAssist.Settings(true, true, true, 4), "Current mode has saved settings");
            for (GameModes.Mode other : GameModes.Mode.values()) {
                if (other == current) continue;
                c.assertValueEqual(BuilderTorchAssist.settings(p, other),
                    new BuilderTorchAssist.Settings(false, false, false, 0),
                    "Settings isolated from mode " + other);
            }

            // 5. Idempotent ON preserves NBT identical.
            Tag snapshotBefore = GameModes.state(p).get(BuilderTorchAssist.STATE_KEY).copy();
            c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 1, "Idempotent ON returns 1");
            c.assertTrue(GameModes.state(p).get(BuilderTorchAssist.STATE_KEY).equals(snapshotBefore),
                "Idempotent ON leaves NBT unchanged");

            // 6. Real disconnect + disk save + reconnect verifies persistence.
            s.reconnect(joined, reloaded -> {
                ServerPlayer rp = reloaded.player;
                var cfg = BuilderTorchAssist.settings(rp);
                c.assertValueEqual(cfg, new BuilderTorchAssist.Settings(true, true, true, 4),
                    "All 4 TorchAssist settings persisted across reconnect");

                // Verify strict NBT tag types (IntTag format/threshold, ByteTag booleans).
                CompoundTag saved = GameModes.state(rp).getCompoundOrEmpty(BuilderTorchAssist.STATE_KEY);
                c.assertTrue(saved.get("format") instanceof IntTag, "format stored as IntTag");
                c.assertValueEqual(saved.getIntOr("format", -1), BuilderTorchAssist.FORMAT_VERSION, "format == 1");
                CompoundTag entry = saved.getCompoundOrEmpty("modes").getCompoundOrEmpty(BuilderTorchAssist.modeKey(current));
                c.assertTrue(entry.get("enabled") instanceof ByteTag, "enabled stored as ByteTag");
                c.assertTrue(entry.get("auto_place") instanceof ByteTag, "auto_place stored as ByteTag");
                c.assertTrue(entry.get("skip_open_sky") instanceof ByteTag, "skip_open_sky stored as ByteTag");
                c.assertTrue(entry.get("threshold") instanceof IntTag, "threshold stored as IntTag");

                // Cooldown isolation check across real mode switch (Survival -> Creative realm).
                s.buildDarkRoom(1, 1, 7, 7, 1, 5);
                BlockPos darkSurv = c.absolutePos(new BlockPos(4, 2, 4));
                rp.getInventory().setItem(0, new ItemStack(Items.TORCH, 2));
                s.await("survival room settles for cooldown isolation", 60,
                    () -> s.level.getBrightness(LightLayer.BLOCK, darkSurv) == 0
                        && s.level.getBrightness(LightLayer.SKY, darkSurv) == 0,
                    () -> {
                        s.moveRaw(rp, darkSurv);
                        c.assertValueEqual(BuilderTorchAssist.setSkipOpenSky(rp, false), 1, "skipsky off for test");
                        var survRes = BuilderTorchAssist.placeTorchInternal(
                            rp, s.level, darkSurv, Blocks.TORCH.defaultBlockState(), null, null);
                        c.assertValueEqual(survRes, BuilderTorchAssist.PlaceResult.PLACED,
                            "Survival placement sets Survival cooldown");
                        // Confirm immediate second Survival placement is COOLDOWN.
                        c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                            rp, s.level, darkSurv.east(), Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.COOLDOWN, "Survival cooldown is active");

                        s.onClose(() -> GameModes.cancelPending(rp));
                        GameModes.switchNow(rp, GameModes.Mode.CREATIVE, null);
                        s.await("switch into Creative realm for cooldown isolation", 240,
                            () -> GameModes.current(rp) == GameModes.Mode.CREATIVE
                                && GameModes.of(rp.level()) == GameModes.Mode.CREATIVE,
                            () -> {
                                ServerLevel creativeLevel = rp.level();
                                BlockPos crFeet = rp.blockPosition();
                                s.leaseArea(creativeLevel, crFeet);
                                s.buildDarkRoomAround(creativeLevel, crFeet, 3, 3);
                                rp.setGameMode(GameType.CREATIVE);
                                s.await("creative room settles dark", 60,
                                    () -> creativeLevel.getBrightness(LightLayer.BLOCK, crFeet) == 0
                                        && creativeLevel.getBrightness(LightLayer.SKY, crFeet) == 0,
                                    () -> {
                                        // Creative cooldown is independent of Survival cooldown!
                                        var crRes = BuilderTorchAssist.placeTorchInternal(
                                            rp, creativeLevel, crFeet, Blocks.TORCH.defaultBlockState(), null, null);
                                        c.assertValueEqual(crRes, BuilderTorchAssist.PlaceResult.PLACED,
                                            "Creative placement succeeds immediately (cooldown isolated from Survival)");
                                        c.assertFalse(BuilderTorchAssist.settings(rp, GameModes.Mode.CREATIVE).enabled(),
                                            "Creative settings remained isolated OFF");
                                        s.succeed();
                                    });
                            });
                    });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void failClosedFutureAndMalformedNbtPreservedUntouched(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-nbt", 4, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 3));

            s.await("dark room settles for corrupt NBT test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    List<Tag> badTags = new ArrayList<>();

                    // 1. Future format=99 with extra custom field.
                    CompoundTag future = new CompoundTag();
                    future.putInt("format", 99);
                    CompoundTag fModes = new CompoundTag();
                    CompoundTag fSurv = new CompoundTag();
                    fSurv.putByte("enabled", (byte) 1);
                    fSurv.putString("future_field", "keep-me");
                    fModes.put("survival", fSurv);
                    future.put("modes", fModes);
                    badTags.add(future);

                    // 2. Non-compound root tag.
                    badTags.add(StringTag.valueOf("not-a-compound"));

                    // 3. enabled as StringTag.
                    CompoundTag badEnabledStr = new CompoundTag();
                    badEnabledStr.putInt("format", 1);
                    CompoundTag m3 = new CompoundTag();
                    CompoundTag e3 = new CompoundTag();
                    e3.put("enabled", StringTag.valueOf("true"));
                    m3.put("survival", e3);
                    badEnabledStr.put("modes", m3);
                    badTags.add(badEnabledStr);

                    // 4. enabled as IntTag instead of strict ByteTag.
                    CompoundTag badEnabledInt = new CompoundTag();
                    badEnabledInt.putInt("format", 1);
                    CompoundTag m4 = new CompoundTag();
                    CompoundTag e4 = new CompoundTag();
                    e4.put("enabled", IntTag.valueOf(1));
                    m4.put("survival", e4);
                    badEnabledInt.put("modes", m4);
                    badTags.add(badEnabledInt);

                    // 5. enabled as invalid ByteTag value 2.
                    CompoundTag badEnabledByte = new CompoundTag();
                    badEnabledByte.putInt("format", 1);
                    CompoundTag m5 = new CompoundTag();
                    CompoundTag e5 = new CompoundTag();
                    e5.put("enabled", ByteTag.valueOf((byte) 2));
                    m5.put("survival", e5);
                    badEnabledByte.put("modes", m5);
                    badTags.add(badEnabledByte);

                    // 6. threshold out of range (99).
                    CompoundTag badThr = new CompoundTag();
                    badThr.putInt("format", 1);
                    CompoundTag m6 = new CompoundTag();
                    CompoundTag e6 = new CompoundTag();
                    e6.putByte("enabled", (byte) 1);
                    e6.putInt("threshold", 99);
                    m6.put("survival", e6);
                    badThr.put("modes", m6);
                    badTags.add(badThr);

                    // 7. modes as ListTag instead of CompoundTag.
                    CompoundTag badModes = new CompoundTag();
                    badModes.putInt("format", 1);
                    badModes.put("modes", new ListTag());
                    badTags.add(badModes);

                    // 8. Unknown top-level key rejected by strict allowlist.
                    CompoundTag badTopKey = new CompoundTag();
                    badTopKey.putInt("format", 1);
                    badTopKey.put("modes", new CompoundTag());
                    badTopKey.putString("unexpected_top", "keep-me");
                    badTags.add(badTopKey);

                    // 9. Unknown mode key under modes rejected by strict allowlist.
                    CompoundTag badModeKey = new CompoundTag();
                    badModeKey.putInt("format", 1);
                    CompoundTag m9 = new CompoundTag();
                    m9.put("future_mode", new CompoundTag());
                    badModeKey.put("modes", m9);
                    badTags.add(badModeKey);

                    // 10. Unknown field key inside modes.survival rejected by strict allowlist.
                    CompoundTag badEntryKey = new CompoundTag();
                    badEntryKey.putInt("format", 1);
                    CompoundTag m10 = new CompoundTag();
                    CompoundTag e10 = new CompoundTag();
                    e10.putByte("enabled", (byte) 1);
                    e10.putString("future_option", "preserve-me");
                    m10.put("survival", e10);
                    badEntryKey.put("modes", m10);
                    badTags.add(badEntryKey);

                    for (int i = 0; i < badTags.size(); i++) {
                        Tag original = badTags.get(i).copy();
                        GameModes.state(p).put(BuilderTorchAssist.STATE_KEY, original.copy());
                        BuilderTorchAssist.resetCooldown(p.getUUID());

                        c.assertTrue(BuilderTorchAssist.hasCorruptState(p), "Case " + i + " detected corrupt");
                        c.assertFalse(BuilderTorchAssist.writable(p), "Case " + i + " not writable");
                        var cfg = BuilderTorchAssist.settings(p);
                        c.assertValueEqual(cfg, new BuilderTorchAssist.Settings(false, false, false, 0),
                            "Case " + i + " fails closed to defaults");
                        c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 0, "Case " + i + " setEnabled refused");
                        c.assertValueEqual(BuilderTorchAssist.setAutoPlace(p, true), 0, "Case " + i + " setAutoPlace refused");
                        c.assertValueEqual(BuilderTorchAssist.setSkipOpenSky(p, true), 0, "Case " + i + " setSkipOpenSky refused");
                        c.assertValueEqual(BuilderTorchAssist.setThreshold(p, 5), 0, "Case " + i + " setThreshold refused");
                        c.assertValueEqual(BuilderTorchAssist.toggleEnabled(p), 0, "Case " + i + " toggleEnabled refused");
                        c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "Case " + i + " placeCommand refused");
                        c.assertValueEqual(BuilderTorchAssist.placeTorchInternal(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.CORRUPT_STATE, "Case " + i + " place returns CORRUPT_STATE");
                        c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                            BuilderTorchAssist.PlaceResult.CORRUPT_STATE, "Case " + i + " tickPlayer fails closed");

                        Tag after = GameModes.state(p).get(BuilderTorchAssist.STATE_KEY);
                        c.assertTrue(after != null && after.equals(original),
                            "Case " + i + " NBT tag preserved byte-for-byte untouched");
                        c.assertTrue(s.level.getBlockState(darkSpot).isAir(), "Case " + i + " left world untouched");
                        c.assertValueEqual(p.getInventory().getItem(0).getCount(), 3,
                            "Case " + i + " left torch stock untouched");
                    }
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void sanitizerPuaOverlayCapAndRefusalRateLimit(GameTestHelper c) {
        run(c, s -> {
            // 1. Sanitize strips §. pairs, stray §, ISO controls, Unicode FORMAT, and Bedrock PUA U+E000..U+F8FF.
            String dirty = "§kSecret§lName\u202e\u200b\u2066\u0007\u0000\n\t\uE000\uE100\uF8FF§";
            c.assertValueEqual(BuilderTorchAssist.sanitize(dirty), "SecretName",
                "sanitize strips §., stray §, ISO controls, FORMAT, and PUA U+E000..U+F8FF");

            // 2. Overlay cap <= 120 code points without splitting surrogate pairs (emoji).
            String longInput = "§a" + "😀".repeat(140) + "\u202e\uE100";
            String capped = BuilderTorchAssist.capOverlay(longInput);
            int codePoints = capped.codePointCount(0, capped.length());
            c.assertValueEqual(codePoints, BuilderTorchAssist.MAX_OVERLAY_CODE_POINTS,
                "capOverlay caps at exactly 120 Unicode code points without splitting emoji");
            c.assertValueEqual(capped.length(), 240, "120 emoji = 240 UTF-16 chars (zero split surrogates)");
            c.assertTrue(capped.codePoints().noneMatch(cp ->
                cp == '§' || Character.isISOControl(cp)
                    || Character.getType(cp) == Character.FORMAT
                    || (cp >= 0xE000 && cp <= 0xF8FF)),
                "Capped overlay contains no forbidden code points");

            // 3. Refusal rate-limit (20L ticks) and ghost-torch resync packets.
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-ratelimit", 4, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().clearContent(); // 0 torches -> NO_TORCH_STOCK refusal

            s.await("dark room settles for refusal rate-limit test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    s.drainRaw(joined);
                    // First refusal emits message + ghost-torch resync packets.
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "First refusal returns 0");
                    var firstPkts = s.drainRaw(joined);
                    c.assertTrue(!s.extractMessages(firstPkts).isEmpty(), "First refusal emits notification");
                    c.assertTrue(firstPkts.stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                        "Ghost-torch resync emits ClientboundBlockUpdatePacket");
                    c.assertTrue(firstPkts.stream().anyMatch(ClientboundContainerSetSlotPacket.class::isInstance),
                        "Ghost-torch resync emits ClientboundContainerSetSlotPacket");

                    // Immediate second refusal on same/next tick is rate-limited (0 chat/overlay messages).
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "Second refusal returns 0");
                    c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(),
                        "Second refusal within 20L ticks is suppressed by rate limiter");

                    // After REFUSAL_COOLDOWN_TICKS (20L), refusal notifies again.
                    s.later((int) BuilderTorchAssist.REFUSAL_COOLDOWN_TICKS + 2, () -> {
                        s.drainRaw(joined);
                        c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "Third refusal returns 0");
                        c.assertTrue(!s.extractMessages(s.drainRaw(joined)).isEmpty(),
                            "Refusal emits notification again after 20L-tick cooldown");
                        s.succeed();
                    });
                });
        });
    }

    private static byte[] readBytesUnchecked(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    @GameTest(maxTicks = 1200)
    public void useBlockCallbackPreservesVanillaToolsAndWorkstations(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r2-p101", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos playerFeet = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos samplePos = c.absolutePos(new BlockPos(6, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, playerFeet);
            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(7, new ItemStack(Items.TORCH, 6));
            s.runCmd(p, "torchassist on");

            s.await("dark room settles for P1-01 tool preservation test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, playerFeet) == 0
                    && s.level.getBrightness(LightLayer.SKY, playerFeet) == 0,
                () -> {
                    var cb = UseBlockCallback.EVENT.invoker();
                    p.setShiftKeyDown(true);

                    // Helper to assert PASS on a target block with a specific main-hand tool.
                    Block[] axeTargets = {
                        Blocks.OAK_LOG,
                        Blocks.COPPER_BLOCK.weathering().weathered(),
                        Blocks.COPPER_BLOCK.waxed().unaffected()
                    };
                    p.getInventory().setItem(0, new ItemStack(Items.IRON_AXE));
                    for (Block b : axeTargets) {
                        s.setAbs(samplePos, b.defaultBlockState());
                        BlockHitResult hit = new BlockHitResult(
                            Vec3.atCenterOf(samplePos).add(-0.5, 0, 0), Direction.WEST, samplePos, false);
                        c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, hit),
                            InteractionResult.PASS, "IRON_AXE preserves vanilla action on " + b);
                        c.assertTrue(s.level.getBlockState(samplePos.west()).isAir(), "No torch placed next to " + b);
                    }

                    Block[] shovelTargets = {Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.CAMPFIRE};
                    p.getInventory().setItem(0, new ItemStack(Items.IRON_SHOVEL));
                    for (Block b : shovelTargets) {
                        s.setAbs(samplePos, b.defaultBlockState());
                        BlockHitResult hit = new BlockHitResult(
                            Vec3.atCenterOf(samplePos).add(0, 0.5, 0), Direction.UP, samplePos, false);
                        c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, hit),
                            InteractionResult.PASS, "IRON_SHOVEL preserves vanilla action on " + b);
                        c.assertTrue(s.level.getBlockState(samplePos.above()).isAir(), "No torch placed on " + b);
                    }

                    Block[] pickTargets = {
                        Blocks.ANVIL, Blocks.STONECUTTER, Blocks.GRINDSTONE, Blocks.PISTON,
                        Blocks.REDSTONE_LAMP, Blocks.COPPER_BULB.weathering().unaffected(), Blocks.TNT,
                        Blocks.CAULDRON, Blocks.COMPOSTER, Blocks.OBSERVER
                    };
                    p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
                    for (Block b : pickTargets) {
                        s.setAbs(samplePos, b.defaultBlockState());
                        BlockHitResult hit = new BlockHitResult(
                            Vec3.atCenterOf(samplePos).add(-0.5, 0, 0), Direction.WEST, samplePos, false);
                        c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, hit),
                            InteractionResult.PASS, "IRON_PICKAXE preserves interaction on " + b);
                        c.assertTrue(s.level.getBlockState(samplePos.west()).isAir(), "No torch placed next to " + b);
                    }

                    c.assertValueEqual(s.totalConservedTorches(p, s.level, playerFeet, 10), 6,
                        "Zero torches consumed across all P1-01 vanilla tool/workstation PASS cases");

                    // Control: plain stone face STILL accepts sneak-right-click with pickaxe after campfire light clears.
                    s.setAbs(samplePos, Blocks.STONE.defaultBlockState());
                    p.setYRot(-90.0f);
                    p.setXRot(0.0f);
                    s.await("room returns dark after removing campfire", 40,
                        () -> s.level.getBrightness(LightLayer.BLOCK, samplePos.west()) == 0,
                        () -> {
                            BlockHitResult stoneHit = new BlockHitResult(
                                Vec3.atCenterOf(samplePos).add(-0.5, 0, 0), Direction.WEST, samplePos, false);
                            c.assertValueEqual(cb.interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                                InteractionResult.SUCCESS, "Pickaxe on plain STONE face still places wall torch");
                            c.assertTrue(s.level.getBlockState(samplePos.west()).is(Blocks.WALL_TORCH),
                                "WALL_TORCH placed on plain STONE control");
                            c.assertValueEqual(s.totalConservedTorches(p, s.level, playerFeet, 10), 5,
                                "Exactly 1 torch consumed on plain STONE control");
                            s.succeed();
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void supportBorderReachAndOrientationDivergenceGuards(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r2-p1023", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos wallSupport = c.absolutePos(new BlockPos(1, 3, 7)); // west wall
            BlockPos wallTorchPos = wallSupport.relative(Direction.EAST); // (2, 3, 7)
            BlockPos farDark = c.absolutePos(new BlockPos(12, 2, 2));
            s.leaseArea(s.level, farDark);
            s.buildDarkRoomAround(s.level, farDark, 2, 3);
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, c.absolutePos(new BlockPos(2, 2, 7)));
            p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(7, new ItemStack(Items.TORCH, 5));
            s.runCmd(p, "torchassist on");

            s.await("dark rooms settle for P1-02/P1-03 guards", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, wallTorchPos) == 0
                    && s.level.getBrightness(LightLayer.SKY, wallTorchPos) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, farDark) == 0
                    && s.level.getBrightness(LightLayer.SKY, farDark) == 0,
                () -> {
                    int usedBefore = p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH));
                    var border = s.level.getWorldBorder();
                    double oldCx = border.getCenterX();
                    double oldCz = border.getCenterZ();
                    double oldSize = border.getSize();

                    // P1-02a: pos inside WorldBorder while supportPos is outside WorldBorder -> GUARD_DENIED.
                    try {
                        border.setCenter(wallTorchPos.getX() + 1.0, wallTorchPos.getZ() + 0.5);
                        border.setSize(2.0); // minX = wallTorchPos.getX() -> wallSupport (x-1) is outside!
                        c.assertTrue(border.isWithinBounds(wallTorchPos), "wallTorchPos is inside border");
                        c.assertFalse(border.isWithinBounds(wallSupport), "wallSupport is outside border");
                        Vec3 hitVec = Vec3.atCenterOf(wallSupport).add(0.5, 0, 0);
                        BlockHitResult hit = new BlockHitResult(hitVec, Direction.EAST, wallSupport, false);
                        BlockState wallState = BuilderTorchAssist.torchStateForHit(hit);
                        c.assertValueEqual(
                            BuilderTorchAssist.placeTorchInternalWithHit(
                                p, s.level, wallTorchPos, wallState, hit, null, null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                            "supportPos outside WorldBorder returns GUARD_DENIED");
                        c.assertTrue(s.level.getBlockState(wallTorchPos).isAir(), "No wall torch attached");
                    } finally {
                        border.setCenter(oldCx, oldCz);
                        border.setSize(oldSize);
                    }

                    // P1-02b: Out-of-reach loaded target (> MAX_PLACE_REACH 7.5 blocks) -> GUARD_DENIED & PASS.
                    s.placeAt(p, s.level, c.absolutePos(new BlockPos(2, 2, 2)));
                    c.assertTrue(p.getEyePosition().distanceTo(Vec3.atCenterOf(farDark)) > BuilderTorchAssist.MAX_PLACE_REACH,
                        "farDark is beyond MAX_PLACE_REACH");
                    c.assertValueEqual(
                        BuilderTorchAssist.placeTorchInternal(
                            p, s.level, farDark, Blocks.TORCH.defaultBlockState(), null, null),
                        BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                        "Out-of-reach loaded placement returns GUARD_DENIED");
                    p.setShiftKeyDown(true);
                    BlockHitResult farHit = new BlockHitResult(
                        Vec3.atCenterOf(farDark.below()).add(0, 0.5, 0), Direction.UP, farDark.below(), false);
                    c.assertValueEqual(
                        UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, farHit),
                        InteractionResult.PASS,
                        "Out-of-reach UseBlockCallback returns PASS");
                    p.setShiftKeyDown(false);
                    c.assertTrue(s.level.getBlockState(farDark).isAir(), "farDark stayed AIR");

                    // P1-03a: Real StandingAndWallBlockItem yaw/pitch divergence (replaceClicked=true via SHORT_GRASS hit).
                    // Clicking SHORT_GRASS directly makes BlockPlaceContext.replaceClicked=true, so
                    // getNearestLookingDirections() returns raw orderedByNearest=[EAST,...]. Vanilla would attach
                    // WALL_TORCH to REDSTONE_BLOCK. BuilderTorchAssist MUST predict and block it!
                    BlockPos feet = c.absolutePos(new BlockPos(4, 2, 4));
                    BlockPos eastBlock = c.absolutePos(new BlockPos(5, 2, 4));
                    s.setAbs(feet.below(), Blocks.GRASS_BLOCK.defaultBlockState());
                    s.setAbs(feet, Blocks.SHORT_GRASS.defaultBlockState());
                    s.setAbs(eastBlock, Blocks.REDSTONE_BLOCK.defaultBlockState());
                    s.placeAt(p, s.level, feet);
                    p.setYRot(-90.0f);
                    p.setXRot(0.0f);
                    BlockHitResult grassClickHit = new BlockHitResult(
                        Vec3.atCenterOf(feet), Direction.UP, feet, false);
                    BuilderTorchAssist.resetCooldown(p.getUUID());
                    var divergeRedstone = BuilderTorchAssist.placeTorchInternalWithHit(
                        p, s.level, feet, Blocks.TORCH.defaultBlockState(), grassClickHit,
                        InteractionHand.MAIN_HAND, null, null);
                    c.assertValueEqual(divergeRedstone, BuilderTorchAssist.PlaceResult.INVALID_TARGET,
                        "replaceClicked=true yaw/pitch divergence onto adjacent REDSTONE_BLOCK returns INVALID_TARGET");
                    c.assertTrue(s.level.getBlockState(feet).is(Blocks.SHORT_GRASS),
                        "No torch attached to REDSTONE_BLOCK (SHORT_GRASS preserved)");

                    // P1-03b: Same horizontal east look (replaceClicked=true) next to an out-of-border stone wall -> GUARD_DENIED.
                    s.setAbs(eastBlock, Blocks.STONE.defaultBlockState());
                    try {
                        border.setCenter(feet.getX() - 1.0, feet.getZ() + 0.5);
                        border.setSize(4.0); // maxX = feet.getX() + 1 -> eastBlock (x+1) is outside!
                        c.assertTrue(border.isWithinBounds(feet), "feet inside border");
                        c.assertFalse(border.isWithinBounds(eastBlock), "eastBlock outside border");
                        BuilderTorchAssist.resetCooldown(p.getUUID());
                        var borderDiverge = BuilderTorchAssist.placeTorchInternalWithHit(
                            p, s.level, feet, Blocks.TORCH.defaultBlockState(), grassClickHit,
                            InteractionHand.MAIN_HAND, null, null);
                        c.assertValueEqual(borderDiverge, BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                            "Horizontal look divergence onto out-of-border wall returns GUARD_DENIED");
                        c.assertTrue(s.level.getBlockState(feet).is(Blocks.SHORT_GRASS),
                            "No torch attached to out-of-border wall");
                    } finally {
                        border.setCenter(oldCx, oldCz);
                        border.setSize(oldSize);
                    }

                    // P1-03c: Steep downward pitch (xRot=90) while clicking valid stone wall directly above a CHEST
                    // must NEVER attach a floor TORCH onto the CHEST!
                    s.setAbs(feet, Blocks.AIR.defaultBlockState());
                    s.setAbs(feet.below(), Blocks.CHEST.defaultBlockState());
                    p.setYRot(-90.0f);
                    p.setXRot(90.0f); // steep downward!
                    Vec3 wallHitVec = Vec3.atCenterOf(eastBlock).add(-0.5, 0, 0);
                    BlockHitResult wallHit = new BlockHitResult(wallHitVec, Direction.WEST, eastBlock, false);
                    var predictedWall = BuilderTorchAssist.predictPlacedTorchState(
                        s.level, p, feet, wallHit, InteractionHand.MAIN_HAND, new ItemStack(Items.TORCH));
                    c.assertTrue(predictedWall == null || !predictedWall.is(Blocks.TORCH),
                        "Downward pitch wall click above CHEST never predicts floor TORCH on CHEST");

                    // Verify ZERO consumption and ZERO Stats.ITEM_USED increment across ALL rejections.
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, feet, 12), 5,
                        "Zero torches consumed across all P1-02/P1-03 refusals");
                    c.assertValueEqual(p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH)), usedBefore,
                        "Zero Stats.ITEM_USED increments across all P1-02/P1-03 refusals");

                    // Gemini Web P1-02: Denied supportPos outside WorldBorder must NOT trigger cooldown;
                    // immediately subsequent valid placement succeeds WITHOUT resetCooldown!
                    s.setAbs(feet.below(), Blocks.GRASS_BLOCK.defaultBlockState());
                    s.setAbs(feet, Blocks.SHORT_GRASS.defaultBlockState());
                    s.setAbs(eastBlock, Blocks.STONE.defaultBlockState());
                    BuilderTorchAssist.resetCooldown(p.getUUID());
                    p.setYRot(-90.0f);
                    p.setXRot(0.0f);
                    try {
                        border.setCenter(feet.getX() - 1.0, feet.getZ() + 0.5);
                        border.setSize(4.0);
                        c.assertValueEqual(
                            BuilderTorchAssist.placeTorchInternalWithHit(
                                p, s.level, feet, Blocks.TORCH.defaultBlockState(), grassClickHit,
                                InteractionHand.MAIN_HAND, null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                            "Denied supportPos returns GUARD_DENIED");
                    } finally {
                        border.setCenter(oldCx, oldCz);
                        border.setSize(oldSize);
                    }
                    // No resetCooldown here! Valid placement right after GUARD_DENIED must succeed immediately.
                    c.assertValueEqual(
                        BuilderTorchAssist.placeTorchInternalWithHit(
                            p, s.level, feet, Blocks.TORCH.defaultBlockState(), grassClickHit,
                            InteractionHand.MAIN_HAND, null, null),
                        BuilderTorchAssist.PlaceResult.PLACED,
                        "Valid placement succeeds immediately after supportPos GUARD_DENIED without resetCooldown");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, feet, 12), 4,
                        "Exactly 1 torch consumed on follow-up valid placement");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void autoPlaceAndPlaceCommandProtectSupportBlocksAndGrassClick(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r2-p2p3", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos feet = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos support = feet.below();
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, feet);
            p.setXRot(90.0f);
            p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(7, new ItemStack(Items.TORCH, 6));

            s.await("dark room settles for P2-01/P2-04/P3 tests", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, feet) == 0
                    && s.level.getBrightness(LightLayer.SKY, feet) == 0,
                () -> {
                    // Set pitch AFTER await/teleport ACK drain so pitch stays 90.0f looking down at support.
                    p.setXRot(90.0f);
                    // Enable auto AFTER room settles so END_SERVER_TICK doesn't light feet mid-await.
                    s.runCmd(p, "torchassist auto on");
                    // P2-01: autoPlace and /torchassist place refuse protected support blocks silently.
                    Block[] protectedSupports = {
                        Blocks.REDSTONE_BLOCK, Blocks.OBSERVER, Blocks.PISTON,
                        Blocks.CHEST, Blocks.HOPPER, Blocks.ANVIL
                    };
                    for (Block b : protectedSupports) {
                        s.setAbs(support, b.defaultBlockState());
                        BuilderTorchAssist.resetCooldown(p.getUUID());
                        s.drainRaw(joined);
                        c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                            BuilderTorchAssist.PlaceResult.INVALID_TARGET,
                            "autoPlace refuses support block " + b);
                        var pkts = s.drainRaw(joined);
                        c.assertFalse(pkts.stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                            "autoPlace skips protected support " + b + " silently (no ghost-torch packet spam)");
                        c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0,
                            "/torchassist place refuses support block " + b);
                        c.assertTrue(s.level.getBlockState(feet).isAir(), "No torch placed on " + b);
                    }
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, feet, 10), 6,
                        "Zero torches consumed on protected supports");

                    // P2-04: Real PlayerBlockBreakEvents.BEFORE cancelled/fired produces ZERO torch placements.
                    s.setAbs(support, Blocks.STONE.defaultBlockState());
                    s.runCmd(p, "torchassist auto off");
                    int usedBeforeBreak = p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH));
                    BlockPos wallStone = c.absolutePos(new BlockPos(2, 2, 4));
                    for (int i = 0; i < 6; i++) {
                        PlayerBlockBreakEvents.BEFORE.invoker().beforeBlockBreak(
                            s.level, p, wallStone, s.level.getBlockState(wallStone), null);
                    }
                    c.assertTrue(s.level.getBlockState(feet).isAir(),
                        "PlayerBlockBreakEvents.BEFORE produces zero torch placements");
                    c.assertValueEqual(p.getStats().getValue(Stats.ITEM_USED.get(Items.TORCH)), usedBeforeBreak,
                        "PlayerBlockBreakEvents.BEFORE increments no torch usage stat");

                    // P3a: /torchassist help works for Survival (plain text + ·) and is silent for Spectator.
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.showHelp(p), 1, "showHelp succeeds for Survival");
                    String helpMsg = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
                    c.assertTrue(helpMsg.contains("·") && helpMsg.toLowerCase().contains("place"),
                        "/torchassist help uses plain text · syntax, got: " + helpMsg);
                    p.setGameMode(GameType.SPECTATOR);
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.showHelp(p), 0, "showHelp returns 0 for Spectator");
                    c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(),
                        "Spectator receives zero messages from /torchassist help");
                    p.setGameMode(GameType.SURVIVAL);

                    // P3b: Direct click on SHORT_GRASS replaces grass directly (does NOT float above).
                    BlockPos grassPos = c.absolutePos(new BlockPos(4, 2, 6));
                    s.setAbs(grassPos.below(), Blocks.GRASS_BLOCK.defaultBlockState());
                    s.setAbs(grassPos, Blocks.SHORT_GRASS.defaultBlockState());
                    s.placeAt(p, s.level, grassPos);
                    p.setShiftKeyDown(true);
                    p.setXRot(90.0f);
                    BlockHitResult grassHit = new BlockHitResult(
                        Vec3.atCenterOf(grassPos), Direction.UP, grassPos, false);
                    BuilderTorchAssist.resetCooldown(p.getUUID());
                    c.assertValueEqual(
                        UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, grassHit),
                        InteractionResult.SUCCESS, "Direct sneak-click on SHORT_GRASS succeeds");
                    c.assertTrue(s.level.getBlockState(grassPos).is(Blocks.TORCH),
                        "Torch placed directly AT SHORT_GRASS position (not floating above)");
                    c.assertTrue(s.level.getBlockState(grassPos.above()).isAir(),
                        "Space above SHORT_GRASS remained AIR");
                    c.assertValueEqual(s.totalConservedTorches(p, s.level, grassPos, 10), 5,
                        "Exactly 1 torch consumed replacing SHORT_GRASS");

                    // P3c: /torchassist place aiming directly at SHORT_GRASS places directly at grass position.
                    BlockPos grassPos2 = c.absolutePos(new BlockPos(7, 2, 7));
                    s.buildDarkRoom(1, 1, 9, 9, 1, 5);
                    s.setAbs(grassPos2.below(), Blocks.GRASS_BLOCK.defaultBlockState());
                    s.setAbs(grassPos2, Blocks.SHORT_GRASS.defaultBlockState());
                    s.placeAt(p, s.level, grassPos2);
                    p.setXRot(90.0f);
                    s.await("dark room resets for /torchassist place grass test", 40,
                        () -> s.level.getBrightness(LightLayer.BLOCK, grassPos2) == 0,
                        () -> {
                            BuilderTorchAssist.clearRuntimeState();
                            c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 1,
                                "/torchassist place on SHORT_GRASS succeeds");
                            c.assertTrue(s.level.getBlockState(grassPos2).is(Blocks.TORCH),
                                "/torchassist place replaced SHORT_GRASS directly");
                            c.assertTrue(s.level.getBlockState(grassPos2.above()).isAir(),
                                "Space above second SHORT_GRASS remained AIR");
                            c.assertValueEqual(s.totalConservedTorches(p, s.level, grassPos2, 10), 4,
                                "Exactly 1 torch consumed on second SHORT_GRASS");
                            s.succeed();
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void cooldownAndRefusalRateLimitSurviveDisconnect(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r2-p202", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos darkA = c.absolutePos(new BlockPos(3, 2, 4));
            BlockPos darkB = c.absolutePos(new BlockPos(7, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkA);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 3));

            s.await("dark room settles for P2-02 disconnect cooldown test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkA) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, darkB) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkA) == 0,
                () -> {
                    long startTick = BuilderTorchAssist.monotonicTick(p);
                    var first = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkA, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(first, BuilderTorchAssist.PlaceResult.PLACED, "Initial torch placed");

                    // Trigger refusal rate-limit using a separate empty-handed session so both timers are active.
                    NativeSessionFixture.Joined emptyJoined = s.joinSurvivor("ta-r2-ref", 4, 4);
                    ServerPlayer ep = emptyJoined.player;
                    s.buildDarkRoom(1, 1, 9, 9, 1, 5);
                    s.placeAt(ep, s.level, darkB);
                    ep.getInventory().clearContent();
                    s.drainRaw(emptyJoined);
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(ep), 0, "Initial refusal returns 0");
                    c.assertTrue(!s.extractMessages(s.drainRaw(emptyJoined)).isEmpty(),
                        "Initial refusal emitted message before disconnect");
                    long refusalTick = BuilderTorchAssist.monotonicTick(ep);

                    // Reconnect first player: placement cooldown must survive disconnect + reconnect.
                    s.reconnect(joined, reloaded -> {
                        ServerPlayer rp = reloaded.player;
                        s.moveRaw(rp, darkB);
                        long elapsedPlace = BuilderTorchAssist.monotonicTick(rp) - startTick;
                        c.assertTrue(elapsedPlace >= 0L && elapsedPlace < BuilderTorchAssist.PLACE_COOLDOWN_TICKS,
                            "Reconnect completed inside placement cooldown window (elapsed=" + elapsedPlace + ")");
                        c.assertValueEqual(
                            BuilderTorchAssist.placeTorchInternal(
                                rp, s.level, darkB, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.COOLDOWN,
                            "Active placement cooldown survived disconnect + reconnect (elapsed=" + elapsedPlace + ")");

                        // Reconnect second player: refusal rate-limit must survive disconnect + reconnect.
                        s.reconnect(emptyJoined, reloadedRef -> {
                            ServerPlayer rep = reloadedRef.player;
                            s.moveRaw(rep, darkB);
                            long elapsedRefusal = BuilderTorchAssist.monotonicTick(rep) - refusalTick;
                            c.assertTrue(elapsedRefusal >= 0L && elapsedRefusal < BuilderTorchAssist.REFUSAL_COOLDOWN_TICKS,
                                "Second reconnect completed inside refusal cooldown window (elapsed=" + elapsedRefusal + ")");
                            s.drainRaw(reloadedRef);
                            c.assertValueEqual(BuilderTorchAssist.placeCommand(rep), 0,
                                "Second refusal still returns 0 after reconnect");
                            c.assertTrue(s.extractMessages(s.drainRaw(reloadedRef)).isEmpty(),
                                "Active refusal rate-limit survived disconnect + reconnect (elapsed="
                                    + elapsedRefusal + ")");
                            s.succeed();
                        });
                    });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void systemicGuardsWrongActiveTypePackableBoundsAndEndpointBoundary(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r2-sys", 4, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 2));

            s.await("dark room settles for systemic guards", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    // Systemic 1: Wrong-type "active" tag (IntTag and CompoundTag) fails closed & preserved untouched.
                    Tag origActive = GameModes.state(p).get("active") != null
                        ? GameModes.state(p).get("active").copy() : null;
                    try {
                        for (Tag badActive : List.of(IntTag.valueOf(1), new CompoundTag())) {
                            GameModes.state(p).put("active", badActive.copy());
                            c.assertTrue(BuilderTorchAssist.safeMode(p) == null,
                                "safeMode returns null for wrong-type active tag " + badActive);
                            c.assertValueEqual(
                                BuilderTorchAssist.placeTorchInternal(
                                    p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null),
                                BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                                "Wrong-type active tag returns GUARD_DENIED");
                            c.assertValueEqual(BuilderTorchAssist.setEnabled(p, true), 0,
                                "Wrong-type active tag refuses settings mutation");
                            c.assertTrue(GameModes.state(p).get("active").equals(badActive),
                                "Wrong-type active tag preserved untouched");
                        }
                    } finally {
                        if (origActive != null) GameModes.state(p).put("active", origActive);
                        else GameModes.state(p).remove("active");
                    }

                    // Systemic 2: Native packed BlockPos wire-bounds guard (isPackablePos / isLoadedPos).
                    BlockPos[] unpackedPositions = {
                        new BlockPos(0, 2048, 0),
                        new BlockPos(0, -2049, 0),
                        new BlockPos(30_000_000, 2, 0),
                        new BlockPos(-30_000_001, 2, 0)
                    };
                    for (BlockPos bad : unpackedPositions) {
                        c.assertFalse(BuilderTorchAssist.isPackablePos(bad),
                            "isPackablePos rejects out-of-range " + bad);
                        c.assertFalse(BuilderTorchAssist.isLoadedPos(s.level, bad),
                            "isLoadedPos rejects out-of-range " + bad);
                        c.assertValueEqual(
                            BuilderTorchAssist.placeTorchInternal(
                                p, s.level, bad, Blocks.TORCH.defaultBlockState(), null, null),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                            "placeTorchInternal rejects out-of-range " + bad);
                    }

                    // Systemic 3: BlockGetter.traverseBlocks t=1.0 cold chunk boundary raycast.
                    int cz = darkSpot.getZ() >> 4;
                    int startCx = darkSpot.getX() >> 4;
                    int unloadedCx = startCx;
                    boolean foundUnloaded = false;
                    for (int step = 1; step <= 64; step++) {
                        if (s.level.getChunkSource().getChunkNow(startCx + step, cz) == null) {
                            unloadedCx = startCx + step;
                            foundUnloaded = true;
                            break;
                        }
                    }
                    c.assertTrue(foundUnloaded, "Found unloaded chunk boundary along +X");
                    Vec3 from = new Vec3((unloadedCx - 1) * 16.0 + 8.5, 2.5, cz * 16.0 + 8.5);
                    Vec3 exactBoundary = new Vec3(unloadedCx * 16.0, 2.5, cz * 16.0 + 8.5);
                    c.assertTrue(s.level.getChunkSource().getChunkNow(unloadedCx, cz) == null,
                        "Unloaded boundary chunk starts null");
                    c.assertFalse(BuilderTorchAssist.allChunksLoaded(s.level, from, exactBoundary),
                        "allChunksLoaded returns false when t=1.0 endpoint touches unloaded chunk boundary");
                    c.assertTrue(s.level.getChunkSource().getChunkNow(unloadedCx, cz) == null,
                        "Unloaded boundary chunk stayed null after allChunksLoaded check");
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void outOfTorchesAutoPlaceNotifiesOnceUntilRestocked(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-notify-once", 4, 4);
            s.buildDarkRoom(1, 1, 13, 7, 1, 5);
            for (int z = 1; z <= 7; z++) {
                for (int y = 1; y <= 5; y++) {
                    s.set(7, y, z, Blocks.STONE.defaultBlockState());
                }
            }
            BlockPos darkA = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos darkB = c.absolutePos(new BlockPos(10, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkA);
            p.getInventory().clearContent(); // 0 torches

            s.await("dark rooms settle for notify-once test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkA) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, darkB) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkA) == 0,
                () -> {
                    // Enable auto AFTER dark room settles so END_SERVER_TICK does not fire the one-shot notice early.
                    s.runCmd(p, "torchassist auto on");
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                        BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "First empty tick returns NO_TORCH_STOCK");
                    c.assertTrue(!s.extractMessages(s.drainRaw(joined)).isEmpty(),
                        "First out-of-torches auto tick emits notice");

                    // Wait well past REFUSAL_COOLDOWN_TICKS (20L) — must NOT spam a second notice!
                    s.later((int) BuilderTorchAssist.REFUSAL_COOLDOWN_TICKS + 4, () -> {
                        s.drainRaw(joined);
                        c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                            BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Repeat empty tick returns NO_TORCH_STOCK");
                        c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(),
                            "Notify-once flag suppresses repeat out-of-torches notice even after >20L ticks");

                        // Restock 1 torch -> auto-place lights darkA AND resets OUT_OF_TORCHES_NOTIFIED flag!
                        p.getInventory().setItem(0, new ItemStack(Items.TORCH, 1));
                        BuilderTorchAssist.resetCooldown(p.getUUID());
                        c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                            BuilderTorchAssist.PlaceResult.PLACED, "Restocked torch auto-places cleanly");
                        c.assertValueEqual(BuilderTorchAssist.countVanillaTorches(p), 0, "Now back to 0 torches");

                        // Move to darkB after cooldown -> running out again notifies once again!
                        s.later((int) BuilderTorchAssist.AUTO_COOLDOWN_TICKS + 4, () -> {
                            s.moveRaw(p, darkB);
                            s.drainRaw(joined);
                            c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                                BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Empty at darkB returns NO_TORCH_STOCK");
                            c.assertTrue(!s.extractMessages(s.drainRaw(joined)).isEmpty(),
                                "Restocking cleared notify-once flag so running out again notifies once");
                            s.succeed();
                        });
                    });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void exceptionSafetyOwnershipVerificationAndTickIsolation(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined j1 = s.joinSurvivor("ta-r3-tx1", 3, 4);
            NativeSessionFixture.Joined j2 = s.joinSurvivor("ta-r3-tx2", 7, 4);
            s.buildDarkRoom(1, 1, 11, 7, 1, 5);
            BlockPos darkA = c.absolutePos(new BlockPos(3, 2, 4));
            BlockPos darkB = c.absolutePos(new BlockPos(7, 2, 4));
            ServerPlayer p1 = j1.player;
            ServerPlayer p2 = j2.player;
            s.placeAt(p1, s.level, darkA);
            s.placeAt(p2, s.level, darkB);
            p1.getInventory().setItem(0, new ItemStack(Items.TORCH, 5));
            p2.getInventory().setItem(0, new ItemStack(Items.TORCH, 5));

            s.await("dark room settles for Round 3 P1-01/P2-01/P2-03 tests", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkA) == 0
                    && s.level.getBrightness(LightLayer.BLOCK, darkB) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkA) == 0,
                () -> {
                    // 1. Real useOn (placer==null) followed by failing consumer -> ROLLED_BACK, world & inv restored.
                    BuilderTorchAssist.clearRuntimeState();
                    var realUseFail = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(), null, (pl, slot) -> false);
                    c.assertValueEqual(realUseFail, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Real useOn + failing consumer returns ROLLED_BACK");
                    c.assertTrue(s.level.getBlockState(darkA).isAir(), "Real useOn block rolled back to AIR");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5, "Stock intact after real useOn rollback");

                    // 2. Placer returns false AFTER mutating world to torch -> rolled back cleanly, stock untouched.
                    BuilderTorchAssist.clearRuntimeState();
                    var falseAfterMutate = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> {
                            lvl.setBlock(pos, st, Block.UPDATE_ALL);
                            return false;
                        }, null);
                    c.assertValueEqual(falseAfterMutate, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Placer returning false after torch mutation rolls back");
                    c.assertTrue(s.level.getBlockState(darkA).isAir(), "Torch mutation cleaned up");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5, "Stock untouched");

                    // 3. Placer throws RuntimeException after mutating world to torch -> ROLLED_BACK cleanly.
                    BuilderTorchAssist.clearRuntimeState();
                    var placerThrow = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> {
                            lvl.setBlock(pos, st, Block.UPDATE_ALL);
                            throw new RuntimeException("boom-placer");
                        }, null);
                    c.assertValueEqual(placerThrow, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Placer throwing after torch mutation returns ROLLED_BACK");
                    c.assertTrue(s.level.getBlockState(darkA).isAir(), "Thrown placer torch rolled back to AIR");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5, "Stock untouched after placer throw");

                    // 4. Consumer throws RuntimeException after shrinking stock -> ROLLED_BACK, world & stock restored.
                    BuilderTorchAssist.clearRuntimeState();
                    var consumerThrow = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                        (pl, slot) -> {
                            pl.getInventory().getItem(slot).shrink(1);
                            throw new RuntimeException("boom-consumer");
                        });
                    c.assertValueEqual(consumerThrow, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Consumer throwing after shrink returns ROLLED_BACK");
                    c.assertTrue(s.level.getBlockState(darkA).isAir(), "Torch rolled back after consumer throw");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5,
                        "Inventory stock restored after consumer throw");

                    // 5. Ownership: placer writes unrelated COBBLESTONE and returns false -> MUST NOT destroy it!
                    BuilderTorchAssist.clearRuntimeState();
                    try {
                        var unrelated = BuilderTorchAssist.placeTorchInternal(
                            p1, s.level, darkA, Blocks.TORCH.defaultBlockState(),
                            (lvl, pos, st) -> {
                                lvl.setBlock(pos, Blocks.COBBLESTONE.defaultBlockState(), Block.UPDATE_ALL);
                                return false;
                            }, null);
                        c.assertValueEqual(unrelated, BuilderTorchAssist.PlaceResult.BLOCKED,
                            "Unrelated block mutation returns BLOCKED");
                        c.assertTrue(s.level.getBlockState(darkA).is(Blocks.COBBLESTONE),
                            "TorchAssist did NOT destroy unrelated COBBLESTONE");
                        c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5, "Stock untouched");
                    } finally {
                        s.level.setBlock(darkA, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    }

                    // 6. P2-01a: Injected placer returning true WITHOUT placing expected torch -> BLOCKED, 0 consumed.
                    BuilderTorchAssist.clearRuntimeState();
                    var fakePlacer = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> true, null);
                    c.assertValueEqual(fakePlacer, BuilderTorchAssist.PlaceResult.BLOCKED,
                        "Placer returning true without placing torch rejected as BLOCKED");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5, "0 stock consumed on fake placer");

                    // 7. P2-01b: Injected consumer returning true WITHOUT shrinking stock -> ROLLED_BACK, block restored.
                    BuilderTorchAssist.clearRuntimeState();
                    var fakeConsumer = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                        (pl, slot) -> true);
                    c.assertValueEqual(fakeConsumer, BuilderTorchAssist.PlaceResult.ROLLED_BACK,
                        "Consumer returning true without shrinking stock rolls back torch");
                    c.assertTrue(s.level.getBlockState(darkA).isAir(), "Torch rolled back on fake consumer");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 5, "Stock stays 5");

                    // 8. P2-03: Two nearby players -> p1 places torch -> p2 immediately sees PENDING_LIGHT -> ALREADY_LIT.
                    BuilderTorchAssist.clearRuntimeState();
                    var p1Placed = BuilderTorchAssist.placeTorchInternal(
                        p1, s.level, darkA, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(p1Placed, BuilderTorchAssist.PlaceResult.PLACED, "p1 places torch");
                    c.assertValueEqual(p1.getInventory().getItem(0).getCount(), 4, "p1 consumed 1 torch");
                    var p2Pending = BuilderTorchAssist.placeTorchInternal(
                        p2, s.level, darkB, Blocks.TORCH.defaultBlockState(), null, null);
                    c.assertValueEqual(p2Pending, BuilderTorchAssist.PlaceResult.ALREADY_LIT,
                        "p2 sees ALREADY_LIT via PENDING_LIGHT within Manhattan <= 13");
                    c.assertValueEqual(p2.getInventory().getItem(0).getCount(), 5, "p2 consumed 0 torches");

                    // 9. Tick isolation: suspended p1 does not prevent healthy p2 from auto-placing.
                    BuilderTorchAssist.clearRuntimeState();
                    s.level.setBlock(darkA, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    s.runCmd(p1, "torchassist auto on");
                    s.runCmd(p2, "torchassist auto on");
                    try {
                        BuilderTorchAssist.placeTorchInternalWithRollback(
                            p1, s.level, darkA, Blocks.TORCH.defaultBlockState(), null, null,
                            (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                            (pl, slot) -> false,
                            (lvl, pos, prev) -> false);
                    } finally {
                        s.level.setBlock(darkA, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    }
                    c.assertTrue(BuilderTorchAssist.isAutoSuspended(p1, GameModes.current(p1)), "p1 suspended");
                    s.await("p2 still auto-places while p1 is suspended", 40,
                        () -> s.level.getBlockState(darkB).is(Blocks.TORCH),
                        () -> {
                            c.assertTrue(s.level.getBlockState(darkA).isAir(), "Suspended p1 did not place");
                            s.succeed();
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void rollbackIncompleteUnthrottledAlertAndAutoSuspend(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r3-p102", 4, 4);
            s.buildDarkRoom(1, 1, 7, 7, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);

            s.await("dark room settles for P1-02 ROLLBACK_INCOMPLETE test", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    // Enable auto AFTER dark room settles so END_SERVER_TICK cannot light it before await finishes.
                    p.getInventory().setItem(0, new ItemStack(Items.TORCH, 3));
                    s.runCmd(p, "torchassist auto on");
                    // Populate LAST_REFUSAL_TICK via an ordinary refusal first (within 20L window).
                    ItemStack savedTorches = p.getInventory().getItem(0).copy();
                    p.getInventory().clearContent();
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "Ordinary refusal sets throttle");
                    c.assertTrue(!s.extractMessages(s.drainRaw(joined)).isEmpty(), "Ordinary refusal sent");
                    p.getInventory().setItem(0, savedTorches);

                    // Immediately trigger ROLLBACK_INCOMPLETE -> MUST emit unthrottled warning & suspend auto!
                    try {
                        s.drainRaw(joined);
                        var inc = BuilderTorchAssist.placeTorchInternalWithRollback(
                            p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null,
                            (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                            (pl, slot) -> false,
                            (lvl, pos, prev) -> false);
                        c.assertValueEqual(inc, BuilderTorchAssist.PlaceResult.ROLLBACK_INCOMPLETE,
                            "Incomplete rollback returned ROLLBACK_INCOMPLETE");
                        String alert = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
                        c.assertTrue(alert.toLowerCase().contains("rollback incomplete"),
                            "Unthrottled ROLLBACK_INCOMPLETE warning delivered despite active refusal throttle, got: " + alert);
                    } finally {
                        s.level.setBlock(darkSpot, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    }

                    GameModes.Mode mode = BuilderTorchAssist.safeMode(p);
                    c.assertTrue(BuilderTorchAssist.isAutoSuspended(p, mode), "Auto suspended after ROLLBACK_INCOMPLETE");
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.tickPlayer(p), BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                        "Suspended tickPlayer returns GUARD_DENIED");
                    c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(), "Suspended tickPlayer stays silent");

                    // Re-enabling /torchassist auto on clears suspension.
                    s.runCmd(p, "torchassist auto on");
                    c.assertFalse(BuilderTorchAssist.isAutoSuspended(p, mode),
                        "/torchassist auto on clears auto suspension");

                    // Spectator receives ZERO messages even on ROLLBACK_INCOMPLETE.
                    p.setGameMode(GameType.SPECTATOR);
                    s.drainRaw(joined);
                    BuilderTorchAssist.placeTorchInternalWithRollback(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(), null, null,
                        (lvl, pos, st) -> lvl.setBlock(pos, st, Block.UPDATE_ALL),
                        (pl, slot) -> false,
                        (lvl, pos, prev) -> false);
                    c.assertTrue(s.extractMessages(s.drainRaw(joined)).isEmpty(),
                        "Spectator receives zero messages even on incomplete rollback path");
                    p.setGameMode(GameType.SURVIVAL);
                    s.succeed();
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void noUnintendedFeetFallbackExplicitFeetCheckParityAndDepletionLatch(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r3-p202", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos feet = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos craftPos = c.absolutePos(new BlockPos(6, 3, 4));
            BlockPos grassPos = c.absolutePos(new BlockPos(6, 2, 6));
            s.setAbs(craftPos, Blocks.CRAFTING_TABLE.defaultBlockState());
            s.setAbs(grassPos.below(), Blocks.GRASS_BLOCK.defaultBlockState());
            s.setAbs(grassPos, Blocks.SHORT_GRASS.defaultBlockState());
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, feet);
            p.getInventory().setItem(0, new ItemStack(Items.TORCH, 4));

            s.await("dark room settles for P2-02/P2-04/P3-01 tests", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, feet) == 0
                    && s.level.getBrightness(LightLayer.SKY, feet) == 0,
                () -> {
                    // 1. P2-02: Aiming at protected CRAFTING_TABLE refuses WITHOUT placing at feet!
                    // LivingEntity.getViewYRot(1.0F) reads yHeadRot, so set both yRot and yHeadRot.
                    p.setYRot(-90.0f);
                    p.setYHeadRot(-90.0f);
                    p.setXRot(0.0f);
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0,
                        "Aiming at protected CRAFTING_TABLE refuses");
                    c.assertTrue(s.level.getBlockState(feet).isAir(),
                        "Did NOT fall back to feet when aiming at CRAFTING_TABLE");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 4, "0 torches spent");

                    // 2. P2-02: Aiming at ceiling (Direction.DOWN) refuses WITHOUT placing at feet!
                    p.setXRot(-90.0f);
                    c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0,
                        "Aiming at ceiling (DOWN) refuses");
                    c.assertTrue(s.level.getBlockState(feet).isAir(),
                        "Did NOT fall back to feet when aiming at ceiling");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 4, "0 torches spent");

                    // 3. P3-01: checkLight reports honest wording and skipSky label.
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.showStatus(p), 1, "showStatus succeeds");
                    String statusMsg = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
                    c.assertTrue(statusMsg.contains("skipSky="), "Status uses clear skipSky= label, got: " + statusMsg);
                    s.placeAt(p, s.level, grassPos);
                    p.setXRot(90.0f);
                    s.drainRaw(joined);
                    c.assertValueEqual(BuilderTorchAssist.checkLight(p), 1, "checkLight succeeds on grass");
                    String checkMsg = String.join(" | ", s.extractMessages(s.drainRaw(joined)));
                    c.assertTrue(checkMsg.contains("potential night spawn risk"),
                        "checkLight uses honest night spawn risk wording, got: " + checkMsg);

                    // 4. P2-02: Explicit /torchassist place feet places directly at feet!
                    s.placeAt(p, s.level, feet);
                    p.setXRot(-90.0f); // even while looking at ceiling!
                    c.assertValueEqual(BuilderTorchAssist.placeFeetCommand(p), 1,
                        "Explicit /torchassist place feet succeeds even when looking at ceiling");
                    c.assertTrue(s.level.getBlockState(feet).is(Blocks.TORCH), "Floor torch placed at feet");
                    c.assertValueEqual(p.getInventory().getItem(0).getCount(), 3, "Consumed exactly 1 torch");

                    // 5. P2-04: Independent depletion latch survives prior unrelated refusal at T -> T+4!
                    s.level.setBlock(feet, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    BuilderTorchAssist.clearRuntimeState();
                    s.await("dark room resets for P2-04 latch test", 40,
                        () -> s.level.getBrightness(LightLayer.BLOCK, feet) == 0,
                        () -> {
                            s.runCmd(p, "torchassist auto on");
                            // Trigger unrelated refusal at T (ceiling click -> sets LAST_REFUSAL_TICK).
                            p.setXRot(-90.0f);
                            s.drainRaw(joined);
                            c.assertValueEqual(BuilderTorchAssist.placeCommand(p), 0, "Unrelated refusal at T");
                            c.assertTrue(!s.extractMessages(s.drainRaw(joined)).isEmpty(), "Unrelated refusal delivered");
                            // Now empty inventory -> capture EVERY chat/overlay packet across T..T+4 using afterRaw
                            // (so NativeSessionFixture.guard() does not swallow the live END_SERVER_TICK notice!).
                            p.getInventory().clearContent();
                            s.afterRaw(4, () -> {
                                List<String> duringFirst = s.extractMessages(s.drainRaw(joined));
                                s.guard(() -> {
                                    var r = BuilderTorchAssist.tickPlayer(p);
                                    c.assertValueEqual(r, BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK,
                                        "tickPlayer at T+4 returns NO_TORCH_STOCK");
                                    List<String> allFirst = new ArrayList<>(duringFirst);
                                    allFirst.addAll(s.extractMessages(s.drainRaw(joined)));
                                    long pausedCount = allFirst.stream().filter(m -> m.contains("Auto paused")).count();
                                    c.assertTrue(pausedCount >= 1,
                                        "Independent depletion latch delivered Auto paused despite active refusal throttle, got: "
                                            + allFirst);
                                    // Stays completely silent across > 44 ticks (no repeat Auto paused notices).
                                    List<String> duringQuiet = new ArrayList<>();
                                    for (int tickOffset = 4; tickOffset <= 44; tickOffset += 4) {
                                        s.afterRaw(tickOffset, () -> duringQuiet.addAll(s.extractMessages(s.drainRaw(joined))));
                                    }
                                    s.afterRaw(48, () -> {
                                        duringQuiet.addAll(s.extractMessages(s.drainRaw(joined)));
                                        s.guard(() -> {
                                            c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                                                BuilderTorchAssist.PlaceResult.NO_TORCH_STOCK, "Still NO_TORCH_STOCK");
                                            duringQuiet.addAll(s.extractMessages(s.drainRaw(joined)));
                                            c.assertTrue(duringQuiet.stream().noneMatch(m -> m.contains("Auto paused")),
                                                "Depletion latch stays silent across >44 ticks, got: " + duringQuiet);
                                            s.succeed();
                                        });
                                    });
                                });
                            });
                        });
                });
        });
    }

    @GameTest(maxTicks = 1200)
    public void autoToolSwapSlotDedupBedrockFormNegRayAndTimberAfter(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ta-r3-cross", 4, 4);
            s.buildDarkRoom(1, 1, 9, 9, 1, 5);
            BlockPos darkSpot = c.absolutePos(new BlockPos(4, 2, 4));
            BlockPos stoneBlock = c.absolutePos(new BlockPos(2, 2, 4));
            ServerPlayer p = joined.player;
            s.placeAt(p, s.level, darkSpot);
            p.getInventory().setItem(0, new ItemStack(Items.STICK));
            p.getInventory().setItem(2, new ItemStack(Items.IRON_PICKAXE));
            p.getInventory().setItem(7, new ItemStack(Items.TORCH, 3));
            p.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.TORCH, 2));
            p.getInventory().setSelectedSlot(0);
            s.runCmd(p, "torchassist on");

            s.await("dark room settles for P2-05/P2-06/negRay/Timber tests", 60,
                () -> s.level.getBrightness(LightLayer.BLOCK, darkSpot) == 0
                    && s.level.getBrightness(LightLayer.SKY, darkSpot) == 0,
                () -> {
                    // 1. P2-05: Real AutoToolSwap.trySwap + forced failure -> deduplicated slots {selected, 43, 45}.
                    AutoToolSwap.setEnabled(p, true);
                    AutoToolSwap.trySwap(p, s.level, stoneBlock);
                    int selMenu = 36 + p.getInventory().getSelectedSlot();
                    s.drainRaw(joined);
                    var failed = BuilderTorchAssist.placeTorchInternal(
                        p, s.level, darkSpot, Blocks.TORCH.defaultBlockState(),
                        (lvl, pos, st) -> false, null);
                    c.assertValueEqual(failed, BuilderTorchAssist.PlaceResult.BLOCKED, "Forced failure returns BLOCKED");
                    var pkts = s.drainRaw(joined);
                    c.assertTrue(pkts.stream().anyMatch(ClientboundBlockUpdatePacket.class::isInstance),
                        "Ghost-torch resync sent ClientboundBlockUpdatePacket");
                    List<Integer> slotIds = new ArrayList<>();
                    for (Packet<?> pkt : pkts) {
                        if (pkt instanceof ClientboundContainerSetSlotPacket sp) {
                            slotIds.add(sp.getSlot());
                        }
                    }
                    c.assertTrue(slotIds.contains(selMenu) && slotIds.contains(43) && slotIds.contains(45),
                        "Resync includes selected(" + selMenu + "), source(43), and offhand(45), got: " + slotIds);
                    c.assertValueEqual(slotIds.size(), new LinkedHashSet<>(slotIds).size(),
                        "Slot resync packets are deduplicated (no duplicates), got: " + slotIds);

                    // 2. P2-05: Offhand-only stock works cleanly via UseBlockCallback (uses OFF_HAND).
                    p.getInventory().setItem(7, ItemStack.EMPTY);
                    p.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE));
                    p.getInventory().setSelectedSlot(0);
                    p.setShiftKeyDown(true);
                    BlockHitResult stoneHit = new BlockHitResult(
                        Vec3.atCenterOf(darkSpot.below()).add(0, 0.5, 0), Direction.UP, darkSpot.below(), false);
                    BuilderTorchAssist.clearRuntimeState();
                    c.assertValueEqual(
                        UseBlockCallback.EVENT.invoker().interact(p, s.level, InteractionHand.MAIN_HAND, stoneHit),
                        InteractionResult.SUCCESS, "Offhand-only torch stock works via UseBlockCallback");
                    c.assertValueEqual(p.getInventory().getItem(Inventory.SLOT_OFFHAND).getCount(), 1,
                        "Consumed exactly 1 torch from offhand");

                    // 3. P2-06: Active native Bedrock form ticket suspends auto-place cleanly.
                    s.level.setBlock(darkSpot, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    p.setShiftKeyDown(false);
                    s.runCmd(p, "torchassist auto on");
                    BuilderTorchAssist.clearRuntimeState();
                    var ticket = new InfinityJourney.Ticket(
                        UUID.randomUUID(), p, p.connection, s.level,
                        GameModes.current(p), p.gameMode.getGameModeForPlayer(),
                        ((ScreenEpochAccess) p).infinity$screenEpoch(), s.server.getTickCount() + 200);
                    try {
                        InfinityJourney.ACTIVE.put(p.getUUID(), ticket);
                        c.assertTrue(BuilderTorchAssist.hasActiveBedrockForm(p),
                            "hasActiveBedrockForm detects live InfinityJourney.Ticket");
                        c.assertValueEqual(BuilderTorchAssist.tickPlayer(p),
                            BuilderTorchAssist.PlaceResult.GUARD_DENIED,
                            "tickPlayer suspended while native Bedrock form ticket is active");
                    } finally {
                        InfinityJourney.ACTIVE.remove(p.getUUID());
                    }
                    c.assertFalse(BuilderTorchAssist.hasActiveBedrockForm(p),
                        "hasActiveBedrockForm clears after removing ticket");

                    // 4. Negative-X exact t=1.0 raycast boundary (boundary + 6.0000006 -> boundary + 0.0000006).
                    int cz = darkSpot.getZ() >> 4;
                    int startCx = darkSpot.getX() >> 4;
                    int coldCx = startCx;
                    boolean found = false;
                    for (int step = 1; step <= 64; step++) {
                        if (s.level.getChunkSource().getChunkNow(startCx - step, cz) == null) {
                            coldCx = startCx - step;
                            found = true;
                            break;
                        }
                    }
                    c.assertTrue(found, "Found cold chunk boundary along -X");
                    double boundary = (coldCx + 1) * 16.0;
                    Vec3 fromNeg = new Vec3(boundary + 6.0000006, 2.5, cz * 16.0 + 8.5);
                    Vec3 toNeg = new Vec3(boundary + 0.0000006, 2.5, cz * 16.0 + 8.5);
                    c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, cz) == null,
                        "Negative-X cold chunk starts null");
                    c.assertFalse(BuilderTorchAssist.allChunksLoaded(s.level, fromNeg, toNeg),
                        "Negative-X t=1.0 raycast crossing cold boundary returns false");
                    c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx, cz) == null,
                        "Negative-X cold chunk stayed null after allChunksLoaded");

                    // 5. Real VanillaPlusCraft Timber AFTER recursion produces zero runaway torch placements.
                    BlockPos logBase = c.absolutePos(new BlockPos(7, 2, 4));
                    s.setAbs(logBase, Blocks.OAK_LOG.defaultBlockState());
                    s.setAbs(logBase.above(), Blocks.OAK_LOG.defaultBlockState());
                    s.setAbs(logBase.above(2), Blocks.OAK_LEAVES.defaultBlockState());
                    int torchesBefore = BuilderTorchAssist.countVanillaTorches(p);
                    PlayerBlockBreakEvents.AFTER.invoker().afterBlockBreak(
                        s.level, p, logBase, Blocks.OAK_LOG.defaultBlockState(), null);
                    c.assertValueEqual(BuilderTorchAssist.countVanillaTorches(p), torchesBefore,
                        "Timber AFTER recursion triggers zero extra torch placements");
                    s.succeed();
                });
        });
    }
}
