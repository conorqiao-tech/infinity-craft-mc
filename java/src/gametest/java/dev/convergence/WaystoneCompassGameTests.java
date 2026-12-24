package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.LodestoneTracker;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Adversarial native-session GameTests for WaystoneCompass (pointing & wayfinding only):
 * bind/guide/list/status/remove lifecycle & idempotence, max-waypoint cap, zero synchronous chunk
 * loads on unloaded chunks, WorldBorder refusal, explicit opt-in non-tracked LodestoneTracker
 * compass attunement & item protections, mode-keyed Survival/Hardcore isolation, silent Spectator
 * refusal, guarded 27-slot Chest Menu crossplay, reconnect persistence, unknown-format/malformed-NBT
 * fail-closed preservation, and formatting/control/PUA/surrogate sanitization.
 */
public class WaystoneCompassGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final Pattern CARDINAL_PATTERN = Pattern.compile("\\b(N|NE|E|SE|S|SW|W|NW)\\b");
    private static final Pattern DISTANCE_PATTERN = Pattern.compile("\\d+");
    private static long ticketSequence = 3400L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkLease> leasedChunks = new ArrayList<>();
        private final Map<SavedBlock, BlockState> saved = new LinkedHashMap<>();
        private final List<UUID> trackedPlayers = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();

        private record ChunkLease(ServerLevel world, ChunkPos pos) {}
        private record SavedBlock(ServerLevel world, BlockPos pos) {}

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            Set<ChunkPos> unique = new HashSet<>();
            for (int x = 0; x <= 14; x += 4) {
                for (int z = -2; z <= 8; z += 4) {
                    BlockPos pos = c.absolutePos(new BlockPos(x, 2, z));
                    unique.add(new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4));
                }
            }
            for (ChunkPos chunk : unique) {
                leaseChunk(level, chunk);
            }
        }

        void leaseChunk(ServerLevel world, ChunkPos chunk) {
            world.getChunkSource().addTicketWithRadius(ticket, chunk, 1);
            leasedChunks.add(new ChunkLease(world, chunk));
        }

        @Override void start() {
            clearArena();
            body.accept(this);
        }

        void clearArena() {
            for (int x = 1; x <= 13; x++) {
                for (int z = 0; z <= 7; z++) {
                    set(x, 1, z, Blocks.STONE.defaultBlockState());
                    for (int y = 2; y <= 5; y++) {
                        set(x, y, z, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            return setAbs(level, c.absolutePos(new BlockPos(x, y, z)), state);
        }

        BlockPos setAbs(ServerLevel world, BlockPos pos, BlockState state) {
            SavedBlock key = new SavedBlock(world, pos.immutable());
            saved.computeIfAbsent(key, k -> k.world().getBlockState(k.pos()));
            world.setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        BlockPos placeLodestone(int x, int y, int z) {
            BlockPos stone = set(x, y, z, Blocks.LODESTONE.defaultBlockState());
            set(x, y + 1, z, Blocks.AIR.defaultBlockState());
            set(x, y + 2, z, Blocks.AIR.defaultBlockState());
            return stone;
        }

        Joined joinSurvivor(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            trackedPlayers.add(p.getUUID());
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            GameModes.state(p).remove(WaystoneCompass.STATE_KEY);
            return joined;
        }

        void moveOnTop(Joined joined, BlockPos blockPos) {
            ServerPlayer p = joined.player;
            p.connection.teleport(blockPos.getX() + 0.5, blockPos.getY() + 1.0, blockPos.getZ() + 0.5, 0.0F, 90.0F);
            joined.drain();
        }

        void moveToArena(Joined joined, double x, double y, double z, float yaw, float pitch) {
            BlockPos origin = c.absolutePos(BlockPos.ZERO);
            joined.player.connection.teleport(origin.getX() + x, origin.getY() + y, origin.getZ() + z, yaw, pitch);
            joined.drain();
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
                for (UUID id : trackedPlayers) {
                    try {
                        WaystoneCompass.clearRuntimeStateFor(id);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                for (Joined j : players) {
                    if (j.player != null) {
                        try {
                            j.player.containerMenu.setCarried(ItemStack.EMPTY);
                            j.player.inventoryMenu.setCarried(ItemStack.EMPTY);
                            j.player.closeContainer();
                            WaystoneCompass.clearRuntimeStateFor(j.player.getUUID());
                        } catch (RuntimeException failure) {
                            if (problem == null) problem = failure;
                            else problem.addSuppressed(failure);
                        }
                    }
                }
                var entries = new ArrayList<>(saved.entrySet());
                for (int i = entries.size() - 1; i >= 0; i--) {
                    SavedBlock key = entries.get(i).getKey();
                    key.world().setBlock(key.pos(), entries.get(i).getValue(), QUIET);
                }
            } finally {
                for (ChunkLease lease : leasedChunks) {
                    try {
                        lease.world().getChunkSource().removeTicketWithRadius(ticket, lease.pos(), 1);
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

    private static int cmd(ServerPlayer p, String command) {
        try {
            return p.level().getServer().getCommands().getDispatcher()
                .execute(command, p.createCommandSourceStack());
        } catch (CommandSyntaxException e) {
            return 0;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isEmpty();
    }

    private static void collectTextPackets(Packet<?> packet, List<String> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectTextPackets(sub, out));
        } else if (packet instanceof ClientboundSystemChatPacket chat) {
            out.add(chat.content().getString());
        } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
            out.add(bar.text().getString());
        }
    }

    private static List<String> drainMessages(NativeSessionFixture.Joined joined) {
        List<String> messages = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectTextPackets(packet, messages);
        }
        return messages;
    }

    private static void collectAllPackets(Packet<?> packet, List<Packet<?>> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectAllPackets(sub, out));
        } else {
            out.add(packet);
        }
    }

    private static List<Packet<?>> drainPackets(NativeSessionFixture.Joined joined) {
        List<Packet<?>> packets = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectAllPackets(packet, packets);
        }
        return packets;
    }

    private static List<String> collectOverlays(List<Packet<?>> packets) {
        List<String> overlays = new ArrayList<>();
        for (Packet<?> packet : packets) {
            if (packet instanceof ClientboundSystemChatPacket chat && chat.overlay()) {
                overlays.add(chat.content().getString());
            } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
                overlays.add(bar.text().getString());
            }
        }
        return overlays;
    }

    private static List<String> drainOverlays(NativeSessionFixture.Joined joined) {
        return collectOverlays(drainPackets(joined));
    }

    private static List<String> loreLines(ItemStack stack) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) return List.of();
        return lore.lines().stream().map(Component::getString).toList();
    }

    private static boolean hasGlint(ItemStack stack) {
        return Boolean.TRUE.equals(stack.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE));
    }

    private static void aimAt(ServerPlayer p, Vec3 target) {
        Vec3 eye = p.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
        p.setYRot(yaw);
        p.setXRot(pitch);
        p.yRotO = yaw;
        p.xRotO = pitch;
        p.yHeadRot = yaw;
        p.setYBodyRot(yaw);
    }

    private static byte[] readFileBytes(GameTestHelper c, Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            c.fail("Failed to read " + path + ": " + e.getMessage());
            return new byte[0];
        }
    }

    private static boolean isWellFormedSanitized(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '§') return false;
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                return false;
            }
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                return false;
            }
            if (cp >= 0xE000 && cp <= 0xF8FF) {
                return false;
            }
        }
        return true;
    }

    private static void assertValidGuideBar(GameTestHelper c, String bar, String context) {
        c.assertTrue(bar != null && !bar.isEmpty(), context + " must be non-empty");
        int cpCount = bar.codePointCount(0, bar.length());
        c.assertTrue(cpCount <= WaystoneCompass.MAX_OVERLAY_CODE_POINTS,
            context + " exceeds " + WaystoneCompass.MAX_OVERLAY_CODE_POINTS + " code points: " + cpCount);
        c.assertTrue(isWellFormedSanitized(bar),
            context + " must be sanitized (no §/controls/FORMAT/PUA/broken surrogates): " + bar);
        c.assertTrue(bar.contains("·"), context + " must include '·' separator: " + bar);
        c.assertTrue(CARDINAL_PATTERN.matcher(bar).find(),
            context + " must include cardinal direction (N/NE/E/SE/S/SW/W/NW): " + bar);
        c.assertTrue(DISTANCE_PATTERN.matcher(bar).find(),
            context + " must include distance value: " + bar);
    }

    /** Inserts a waypoint directly into the real root.modes.<MODE>.waypoints CompoundTag map. */
    private static void putWaypointNbt(ServerPlayer p, GameModes.Mode mode, String name, String dim, int x, int y, int z) {
        CompoundTag state = GameModes.state(p);
        CompoundTag root = state.contains(WaystoneCompass.STATE_KEY)
            ? state.getCompoundOrEmpty(WaystoneCompass.STATE_KEY).copy()
            : new CompoundTag();
        root.putInt("format", WaystoneCompass.FORMAT_VERSION);
        CompoundTag modes = root.contains("modes") ? root.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        CompoundTag modeTag = modes.contains(mode.name()) ? modes.getCompoundOrEmpty(mode.name()).copy() : new CompoundTag();
        CompoundTag wpMap = modeTag.contains("waypoints") ? modeTag.getCompoundOrEmpty("waypoints").copy() : new CompoundTag();
        CompoundTag entry = new CompoundTag();
        entry.putString("dim", dim);
        entry.putInt("x", x);
        entry.putInt("y", y);
        entry.putInt("z", z);
        wpMap.put(name, entry);
        modeTag.put("waypoints", wpMap);
        modes.put(mode.name(), modeTag);
        root.put("modes", modes);
        state.put(WaystoneCompass.STATE_KEY, root);
    }

    // ============================================================================================
    // 1. Bind (Lodestone & ordinary pos) -> Guide/List/Status/Help -> Idempotence -> Cap -> Remove
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void bindGuideListStatusRemoveAndIdempotence(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-life", 2);
            ServerPlayer p = joined.player;

            // Bind a physical Lodestone (underfoot / looked at).
            BlockPos stone = s.placeLodestone(8, 1, 2);
            s.moveOnTop(joined, stone);
            c.assertValueEqual(cmd(p, "waystone bind base"), 1, "/waystone bind base on Lodestone succeeds");

            var map = WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(map.size(), 1, "One waypoint stored after bind");
            WaystoneCompass.Waypoint base = map.get("base");
            c.assertTrue(base != null, "Waypoint 'base' present");
            c.assertValueEqual(base.name(), "base", "Waypoint name matches");
            c.assertValueEqual(base.dimension(), s.level.dimension().identifier().toString(), "Dimension matches");
            c.assertValueEqual(base.x(), stone.getX(), "Lodestone X matches");
            c.assertValueEqual(base.y(), stone.getY(), "Lodestone Y matches");
            c.assertValueEqual(base.z(), stone.getZ(), "Lodestone Z matches");
            c.assertValueEqual(base.pos(), stone, "Waypoint.pos() matches Lodestone BlockPos");

            CompoundTag raw = GameModes.state(p).getCompoundOrEmpty(WaystoneCompass.STATE_KEY);
            c.assertValueEqual(raw.getIntOr("format", -1), WaystoneCompass.FORMAT_VERSION,
                "Saved NBT format equals FORMAT_VERSION (1)");

            // Also bind an ordinary loaded position with NO physical Lodestone block.
            s.set(3, 1, 2, Blocks.STONE.defaultBlockState());
            s.moveToArena(joined, 3.5, 2.0, 2.5, 0.0F, 90.0F);
            c.assertValueEqual(cmd(p, "waystone bind field"), 1,
                "/waystone bind field on ordinary non-Lodestone position succeeds");
            c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).size(), 2,
                "Two waypoints stored (Lodestone + ordinary position)");

            // List, status, help commands succeed.
            c.assertValueEqual(cmd(p, "waystone list"), 1, "/waystone list succeeds");
            c.assertValueEqual(cmd(p, "waystone status"), 1, "/waystone status succeeds");
            c.assertValueEqual(cmd(p, "waystone help"), 1, "/waystone help succeeds");

            // Enable live guide toward 'base' (east of player at x=3.5 -> x=8).
            c.assertValueEqual(cmd(p, "waystone guide base"), 1, "/waystone guide base succeeds");
            c.assertTrue(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL), "Guide enabled");
            c.assertValueEqual(WaystoneCompass.activeGuide(p, GameModes.Mode.SURVIVAL), "base", "Active guide is base");
            c.assertValueEqual(cmd(p, "waystone guide status"), 1, "/waystone guide status succeeds");

            // Verify real END_SERVER_TICK guide readout with distance + cardinal direction + · + <= 120 cp.
            s.later(WaystoneCompass.GUIDE_INTERVAL_TICKS + 2, () -> {
                String bar = WaystoneCompass.formatGuideBar(p);
                assertValidGuideBar(c, bar, "Live guide bar after END_SERVER_TICK");

                // Idempotence: guide on / guide on, guide off / guide off, rebind exact same coords.
                c.assertValueEqual(cmd(p, "waystone guide on"), 1, "First /waystone guide on succeeds");
                c.assertValueEqual(cmd(p, "waystone guide on"), 1, "Repeated /waystone guide on is idempotent");
                c.assertTrue(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL), "Guide stays enabled");

                c.assertValueEqual(cmd(p, "waystone guide off"), 1, "First /waystone guide off succeeds");
                c.assertValueEqual(cmd(p, "waystone guide off"), 1, "Repeated /waystone guide off is idempotent");
                c.assertFalse(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL), "Guide stays disabled");

                s.moveOnTop(joined, stone);
                c.assertValueEqual(cmd(p, "waystone bind base"), 1, "Rebinding exact same coords succeeds");
                c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).size(), 2,
                    "Idempotent rebind does not duplicate waypoint");

                // Remove active waypoint clears both bookmark and active guide.
                c.assertValueEqual(cmd(p, "waystone guide base"), 1, "Re-enable guide on base");
                c.assertValueEqual(cmd(p, "waystone remove base"), 1, "/waystone remove base succeeds");
                c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("base"),
                    "Removed waypoint absent from map");
                c.assertFalse(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL),
                    "Removing active waypoint disables guide");
                c.assertTrue(isBlank(WaystoneCompass.activeGuide(p, GameModes.Mode.SURVIVAL)),
                    "Removing active waypoint clears active guide");

                // Max 8 waypoints cap: fill 8 distinct names, 9th refused, updating existing succeeds.
                c.assertValueEqual(cmd(p, "waystone remove field"), 1, "Clear field before cap test");
                BlockPos[] pads = new BlockPos[WaystoneCompass.MAX_WAYPOINTS + 1];
                for (int i = 0; i < pads.length; i++) {
                    int gx = 3 + (i % 5) * 2;
                    int gz = 1 + (i / 5) * 3;
                    pads[i] = s.placeLodestone(gx, 1, gz);
                }
                for (int i = 0; i < WaystoneCompass.MAX_WAYPOINTS; i++) {
                    s.moveOnTop(joined, pads[i]);
                    c.assertValueEqual(cmd(p, "waystone bind wp" + (i + 1)), 1,
                        "Bind waypoint " + (i + 1) + " of " + WaystoneCompass.MAX_WAYPOINTS + " succeeds");
                }
                c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).size(),
                    WaystoneCompass.MAX_WAYPOINTS, "Exactly 8 waypoints stored");

                s.moveOnTop(joined, pads[WaystoneCompass.MAX_WAYPOINTS]);
                c.assertValueEqual(cmd(p, "waystone bind wp9"), 0, "9th distinct waypoint refused");
                c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).size(),
                    WaystoneCompass.MAX_WAYPOINTS, "Count stays 8 after refusal");

                c.assertValueEqual(cmd(p, "waystone bind wp1"), 1, "Updating existing wp1 succeeds at cap");
                c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).size(),
                    WaystoneCompass.MAX_WAYPOINTS, "Count stays 8 after update");
                c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).get("wp1").pos(),
                    pads[WaystoneCompass.MAX_WAYPOINTS], "Updated wp1 moved to 9th Lodestone coords");

                s.succeed();
            });
        });
    }

    // ============================================================================================
    // 2. Unloaded Chunk Zero-Load Guarantee & WorldBorder Refusal
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void unloadedChunkStaysUnloadedAndSpatialBounds(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-cold", 2);
            ServerPlayer p = joined.player;

            final int farX = 120000;
            final int farY = 64;
            final int farZ = 120000;
            final int farCx = farX >> 4;
            final int farCz = farZ >> 4;
            String dim = s.level.dimension().identifier().toString();

            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Far chunk starts unloaded");
            putWaypointNbt(p, GameModes.Mode.SURVIVAL, "far_stone", dim, farX, farY, farZ);

            // /waystone list must not load chunk.
            c.assertValueEqual(cmd(p, "waystone list"), 1, "/waystone list succeeds with unloaded waypoint");
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Far chunk stayed unloaded after /waystone list");

            // /waystone guide far_stone + formatGuideBar must not load chunk.
            c.assertValueEqual(cmd(p, "waystone guide far_stone"), 1, "/waystone guide far_stone succeeds");
            assertValidGuideBar(c, WaystoneCompass.formatGuideBar(p), "Guide bar toward unloaded far_stone");
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Far chunk stayed unloaded after guide command and formatGuideBar");

            // Advance ticks for real END_SERVER_TICK guide readout; chunk must stay unloaded.
            s.later(WaystoneCompass.GUIDE_INTERVAL_TICKS + 2, () -> {
                c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "Far chunk stayed unloaded after END_SERVER_TICK guide tick");

                // /waystone attune far_stone holding a plain compass must write non-tracked tracker WITHOUT loading chunk.
                ItemStack compass = new ItemStack(Items.COMPASS);
                p.setItemInHand(InteractionHand.MAIN_HAND, compass);
                c.assertValueEqual(cmd(p, "waystone attune far_stone"), 1,
                    "/waystone attune far_stone succeeds with plain compass");
                LodestoneTracker tracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
                c.assertTrue(tracker != null && !tracker.tracked(),
                    "Attuned far_stone compass has non-tracked LodestoneTracker");
                c.assertTrue(tracker.target().isPresent()
                    && tracker.target().get().pos().equals(new BlockPos(farX, farY, farZ)),
                    "Attuned far_stone compass points to exact far coordinates");
                c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "Far chunk stayed unloaded after /waystone attune far_stone (ZERO synchronous chunk loads!)");

                // [Codex P1-01] Exact negative-direction t == 1.0 cold-chunk raycast boundary test.
                int coldCx = 7500;
                int coldCz = 7500;
                double coldStartX = (coldCx * 16) + 5.0000005;
                double coldEndX = (coldCx * 16) + 0.0000005;
                double coldZ = (coldCz * 16) + 0.5;
                c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx - 1, coldCz) == null,
                    "Cold adjacent chunk cx-1 starts unloaded");
                c.assertFalse(WaystoneCompass.rayChunksLoaded(
                    s.level,
                    new Vec3(coldStartX, 64.0, coldZ),
                    new Vec3(coldEndX, 64.0, coldZ)),
                    "Negative-direction ray with t==1.0 expanding across cold chunk boundary returns false");
                c.assertTrue(s.level.getChunkSource().getChunkNow(coldCx - 1, coldCz) == null,
                    "Cold adjacent chunk cx-1 stayed unloaded after rayChunksLoaded");

                // Also test a real loaded->unloaded chunk edge next to the arena if available within 64 chunks.
                int arenaCx = c.absolutePos(new BlockPos(2, 2, 2)).getX() >> 4;
                int arenaCz = c.absolutePos(new BlockPos(2, 2, 2)).getZ() >> 4;
                int edgeCx = arenaCx;
                while (edgeCx > arenaCx - 64 && s.level.getChunkSource().getChunkNow(edgeCx - 1, arenaCz) != null) {
                    edgeCx--;
                }
                if (s.level.getChunkSource().getChunkNow(edgeCx, arenaCz) != null
                    && s.level.getChunkSource().getChunkNow(edgeCx - 1, arenaCz) == null) {
                    double edgeStartX = (edgeCx * 16) + 5.0000005;
                    double edgeEndX = (edgeCx * 16) + 0.0000005;
                    double edgeZ = (arenaCz * 16) + 0.5;
                    c.assertFalse(WaystoneCompass.rayChunksLoaded(
                        s.level,
                        new Vec3(edgeStartX, 64.0, edgeZ),
                        new Vec3(edgeEndX, 64.0, edgeZ)),
                        "Loaded-to-unloaded negative t==1.0 ray must detect unloaded cx-1 neighbor");
                    c.assertTrue(s.level.getChunkSource().getChunkNow(edgeCx - 1, arenaCz) == null,
                        "Loaded-to-unloaded edge neighbor cx-1 stayed unloaded after rayChunksLoaded");
                }

                // WorldBorder guard: binding outside shrunken border is refused, and attuning a pre-bound
                // waypoint outside the shrunken border is also refused.
                BlockPos outStone = s.placeLodestone(8, 1, 2);
                var border = s.level.getWorldBorder();
                double oldCx = border.getCenterX();
                double oldCz = border.getCenterZ();
                double oldSize = border.getSize();
                s.onClose(() -> {
                    border.setCenter(oldCx, oldCz);
                    border.setSize(oldSize);
                });
                try {
                    border.setCenter(outStone.getX() - 3.5, outStone.getZ() + 0.5);
                    border.setSize(4.0);
                    c.assertFalse(border.isWithinBounds(outStone), "Target Lodestone is outside shrunken WorldBorder");
                    p.connection.teleport(outStone.getX() - 2.0, outStone.getY() + 1.0, outStone.getZ() + 0.5, -90.0F, 35.0F);
                    joined.drain();
                    c.assertValueEqual(cmd(p, "waystone bind out_border"), 0,
                        "Binding Lodestone outside WorldBorder refused");
                    c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("out_border"),
                        "Refused out-of-border waypoint not saved");

                    // Attunement-time WorldBorder revalidation for a pre-bound waypoint outside the border.
                    putWaypointNbt(p, GameModes.Mode.SURVIVAL, "pre_bound_out", dim,
                        outStone.getX(), outStone.getY(), outStone.getZ());
                    p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                    WaystoneCompass.clearRuntimeStateFor(p.getUUID());
                    c.assertValueEqual(cmd(p, "waystone attune pre_bound_out"), 0,
                        "Attuning pre-bound waypoint outside shrunken WorldBorder refused");
                    c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                        "Out-of-border attune refusal left plain compass untouched");
                } finally {
                    border.setCenter(oldCx, oldCz);
                    border.setSize(oldSize);
                }
                s.succeed();
            });
        });
    }

    // ============================================================================================
    // 3. Explicit Opt-In Compass Attunement (tracked == false) & Item Protections
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void explicitCompassAttuneAndProtection(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-attune", 2);
            ServerPlayer p = joined.player;

            // Place ordinary stone (NO physical Lodestone!) at (6, 1, 2).
            BlockPos mark = s.set(6, 1, 2, Blocks.STONE.defaultBlockState());
            s.set(6, 2, 2, Blocks.AIR.defaultBlockState());
            s.set(6, 3, 2, Blocks.AIR.defaultBlockState());
            s.moveOnTop(joined, mark);

            // Hold a plain compass throughout bind, guide, and END_SERVER_TICK -> must stay 100% untouched!
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            c.assertValueEqual(cmd(p, "waystone bind air_mark"), 1, "Bind ordinary position while holding plain compass");
            c.assertValueEqual(cmd(p, "waystone guide air_mark"), 1, "Enable guide while holding plain compass");
            c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                "Plain compass untouched after bind and guide");

            s.later(WaystoneCompass.GUIDE_INTERVAL_TICKS + 2, () -> {
                c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                    "Plain compass STILL untouched after END_SERVER_TICK guide readout");

                // Explicit opt-in /waystone attune air_mark sets LodestoneTracker(..., false).
                c.assertValueEqual(cmd(p, "waystone attune air_mark"), 1,
                    "Explicit /waystone attune air_mark succeeds without physical Lodestone");
                LodestoneTracker tracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
                c.assertTrue(tracker != null, "LODESTONE_TRACKER component written");
                c.assertFalse(tracker.tracked(), "LODESTONE_TRACKER has tracked() == false");
                GlobalPos target = tracker.target().orElseThrow();
                c.assertValueEqual(target.dimension(), s.level.dimension(), "Tracker dimension matches");
                c.assertValueEqual(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).get("air_mark").pos(),
                    mark.above(), "Ordinary non-Lodestone bind saved standing position mark.above()");
                c.assertValueEqual(target.pos(), mark.above(), "Tracker BlockPos matches bookmarked standing position");

                // After ticking in world with NO Lodestone block, vanilla must NOT clear the tracker.
                s.later(10, () -> {
                    LodestoneTracker afterTick = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
                    c.assertTrue(afterTick != null && !afterTick.tracked(),
                        "Non-tracked LodestoneTracker survived world ticks with no Lodestone block");
                    c.assertValueEqual(afterTick.target().orElseThrow(), target,
                        "Tracker GlobalPos unchanged after world ticks");

                    // Refusal 1: stacked compass (count = 2).
                    ItemStack stacked = new ItemStack(Items.COMPASS, 2);
                    p.setItemInHand(InteractionHand.MAIN_HAND, stacked);
                    c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0, "Stacked compass refused");
                    c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                        "Stacked compass left untouched");
                    c.assertValueEqual(p.getMainHandItem().getCount(), 2, "Stacked compass count unchanged");

                    // Refusal 2: ServerMenu navigator compass.
                    ItemStack nav = ServerMenu.navigator(p);
                    p.setItemInHand(InteractionHand.MAIN_HAND, nav.copy());
                    c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0, "ServerMenu navigator refused");
                    c.assertTrue(ItemStack.matches(p.getMainHandItem(), nav), "Navigator completely untouched");

                    // Refusal 3: CreativeGearPicker item.
                    ItemStack picker = CreativeGearPicker.picker();
                    p.setItemInHand(InteractionHand.MAIN_HAND, picker.copy());
                    c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0, "CreativeGearPicker refused");
                    c.assertTrue(ItemStack.matches(p.getMainHandItem(), picker), "CreativeGearPicker untouched");

                    // Refusal 4: compass with CUSTOM_DATA (e.g. Odyssey compass marker).
                    ItemStack customCompass = new ItemStack(Items.COMPASS);
                    CompoundTag marker = new CompoundTag();
                    marker.putBoolean("odyssey_compass", true);
                    customCompass.set(DataComponents.CUSTOM_DATA, CustomData.of(marker));
                    p.setItemInHand(InteractionHand.MAIN_HAND, customCompass.copy());
                    c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0, "CUSTOM_DATA compass refused");
                    c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                        "CUSTOM_DATA compass has no LODESTONE_TRACKER written");
                    c.assertTrue(ItemStack.matches(p.getMainHandItem(), customCompass),
                        "CUSTOM_DATA compass untouched");

                    // Refusal 5: non-compass item.
                    ItemStack stick = new ItemStack(Items.STICK);
                    p.setItemInHand(InteractionHand.MAIN_HAND, stick.copy());
                    c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0, "Non-compass item refused");
                    c.assertTrue(ItemStack.matches(p.getMainHandItem(), stick), "Stick untouched");

                    // Refusal 6: open container screen with plain compass.
                    p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                    p.openMenu(new SimpleMenuProvider(
                        (sync, inv, who) -> ChestMenu.threeRows(sync, inv, new SimpleContainer(27)),
                        Component.literal("Other Container")));
                    c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0,
                        "Attune refused while another container screen is open");
                    c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                        "Open-screen refusal left plain compass untouched");
                    p.closeContainer();

                    // Refusal 7: non-empty cursor item with plain compass.
                    ItemStack cursor = new ItemStack(Items.EMERALD, 1);
                    s.onClose(() -> p.inventoryMenu.setCarried(ItemStack.EMPTY));
                    p.inventoryMenu.setCarried(cursor.copy());
                    try {
                        c.assertValueEqual(cmd(p, "waystone attune air_mark"), 0,
                            "Attune refused with non-empty cursor");
                        c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                            "Cursor refusal left plain compass untouched");
                        c.assertTrue(ItemStack.matches(p.inventoryMenu.getCarried(), cursor),
                            "Cursor item preserved untouched");
                    } finally {
                        p.inventoryMenu.setCarried(ItemStack.EMPTY);
                    }

                    // Refusal 8: cross-dimension waypoint with plain compass.
                    putWaypointNbt(p, GameModes.Mode.SURVIVAL, "nether_gate", "minecraft:the_nether", 12, 64, -8);
                    c.assertValueEqual(cmd(p, "waystone attune nether_gate"), 0,
                        "Cross-dimension attune refused");
                    c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                        "Cross-dimension refusal left plain compass untouched");

                    // Missing / unrecognized dimension test: list/guide safe ("other dim"), attune refused, remove clean.
                    putWaypointNbt(p, GameModes.Mode.SURVIVAL, "void_mark", "missing:void_realm", 10, 64, 10);
                    c.assertValueEqual(cmd(p, "waystone list"), 1,
                        "/waystone list succeeds with unrecognized dimension");
                    c.assertValueEqual(cmd(p, "waystone guide void_mark"), 1,
                        "/waystone guide void_mark succeeds");
                    String voidBar = WaystoneCompass.formatGuideBar(p);
                    c.assertTrue(voidBar != null && voidBar.contains("other dim")
                        && voidBar.codePointCount(0, voidBar.length()) <= WaystoneCompass.MAX_OVERLAY_CODE_POINTS
                        && isWellFormedSanitized(voidBar),
                        "Guide bar for unrecognized dimension renders 'other dim' safely: " + voidBar);
                    c.assertValueEqual(cmd(p, "waystone attune void_mark"), 0,
                        "/waystone attune void_mark refused");
                    c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                        "Unrecognized-dimension refusal left plain compass untouched");
                    c.assertValueEqual(cmd(p, "waystone remove void_mark"), 1,
                        "/waystone remove void_mark cleans up cleanly");
                    c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("void_mark"),
                        "void_mark removed from waypoints");

                    // Broken physical Lodestone test: bookmark & non-tracked compass remain independent of block.
                    BlockPos lodestone = s.placeLodestone(8, 1, 2);
                    s.moveOnTop(joined, lodestone);
                    c.assertValueEqual(cmd(p, "waystone bind broken_stone"), 1, "Bound physical Lodestone");
                    p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                    c.assertValueEqual(cmd(p, "waystone attune broken_stone"), 1,
                        "Attuned plain compass to physical Lodestone");
                    GlobalPos brokenTarget = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER)
                        .target().orElseThrow();
                    s.set(8, 1, 2, Blocks.AIR.defaultBlockState());
                    s.moveToArena(joined, 2.5, 2.0, 2.5, 0.0F, 0.0F);
                    s.later(10, () -> {
                        c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("broken_stone"),
                            "broken_stone bookmark persists after physical Lodestone broken");
                        LodestoneTracker brokenTracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
                        c.assertTrue(brokenTracker != null && !brokenTracker.tracked(),
                            "Compass keeps non-tracked LodestoneTracker after Lodestone broken");
                        c.assertValueEqual(brokenTracker.target().orElseThrow(), brokenTarget,
                            "Compass retains exact GlobalPos after Lodestone broken");
                        c.assertValueEqual(cmd(p, "waystone status"), 1, "/waystone status succeeds after break");
                        c.assertValueEqual(cmd(p, "waystone list"), 1, "/waystone list succeeds after break");
                        c.assertValueEqual(cmd(p, "waystone guide broken_stone"), 1,
                            "/waystone guide broken_stone succeeds after break");
                        assertValidGuideBar(c, WaystoneCompass.formatGuideBar(p),
                            "Guide bar toward broken_stone after Lodestone removed");
                        s.succeed();
                    });
                });
            });
        });
    }

    // ============================================================================================
    // 4. Mode-Keyed Isolation, Silent Spectator Refusal, and Guarded 27-Slot Chest Menu
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void modeIsolationSpectatorSilenceAndMenuGuards(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-mode", 2);
            NativeSessionFixture.Joined intruder = s.joinSurvivor("ws-intr", 10);
            ServerPlayer p = joined.player;
            ServerPlayer other = intruder.player;

            BlockPos camp = s.placeLodestone(5, 1, 2);
            s.moveOnTop(joined, camp);
            c.assertValueEqual(cmd(p, "waystone bind camp"), 1, "Bound camp in SURVIVAL");
            c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("camp"),
                "SURVIVAL contains camp");
            c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.HARDCORE).isEmpty(),
                "HARDCORE cannot see SURVIVAL camp");

            // Wrong mode, invalid mode string, and Adventure refusals.
            p.setGameMode(GameType.ADVENTURE);
            c.assertFalse(WaystoneCompass.usable(p), "ADVENTURE is not usable");
            c.assertValueEqual(cmd(p, "waystone bind adv_wp"), 0, "ADVENTURE refused bind");
            c.assertValueEqual(cmd(p, "waystone menu"), 0, "ADVENTURE refused menu");
            p.setGameMode(GameType.SURVIVAL);

            String origMode = GameModes.state(p).getStringOr("active", GameModes.Mode.SURVIVAL.name());
            s.onClose(() -> GameModes.state(p).putString("active", origMode));
            try {
                GameModes.state(p).putString("active", "BOGUS_MODE");
                c.assertTrue(WaystoneCompass.safeMode(p) == null,
                    "Invalid active mode caught safely without throwing");
                c.assertFalse(WaystoneCompass.usable(p), "Invalid active mode not usable");
                c.assertValueEqual(cmd(p, "waystone status"), 0, "Invalid active mode refused status");

                GameModes.state(p).putInt("active", 1);
                c.assertTrue(WaystoneCompass.safeMode(p) == null,
                    "Wrong-type active mode (IntTag) caught safely without throwing");
                c.assertFalse(WaystoneCompass.usable(p), "Wrong-type active mode not usable");
                c.assertValueEqual(cmd(p, "waystone status"), 0, "Wrong-type active mode refused status");

                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                c.assertFalse(WaystoneCompass.usable(p), "mode != GameModes.of(level) refused");
                c.assertValueEqual(cmd(p, "waystone menu"), 0, "Mismatched mode refused menu");
            } finally {
                GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            }

            // MANDATORY Spectator silent refusal: all commands return 0, no menu opens, ZERO chat/overlay messages.
            p.setGameMode(GameType.SPECTATOR);
            drainMessages(joined);
            c.assertValueEqual(cmd(p, "waystone"), 0, "Spectator /waystone returns 0");
            c.assertValueEqual(cmd(p, "waystone status"), 0, "Spectator /waystone status returns 0");
            c.assertValueEqual(cmd(p, "waystone bind spec_wp"), 0, "Spectator /waystone bind returns 0");
            c.assertValueEqual(cmd(p, "waystone guide camp"), 0, "Spectator /waystone guide returns 0");
            c.assertValueEqual(cmd(p, "waystone attune camp"), 0, "Spectator /waystone attune returns 0");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Spectator menu did not open");
            c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("spec_wp"),
                "Spectator bind wrote nothing");
            List<String> spectatorMsgs = drainMessages(joined);
            c.assertTrue(spectatorMsgs.isEmpty(),
                "Spectator refusals must be completely silent, got messages: " + spectatorMsgs);
            p.setGameMode(GameType.SURVIVAL);

            // Guarded 27-slot Chest Menu checks.
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            c.assertValueEqual(cmd(p, "waystone menu"), 1, "/waystone menu opens guarded 27-slot Chest Menu");
            c.assertTrue(p.containerMenu instanceof WaystoneCompass.Handler,
                "Opened screen is WaystoneCompass.Handler");
            WaystoneCompass.Handler menu = (WaystoneCompass.Handler) p.containerMenu;
            c.assertValueEqual(menu.getContainer().getContainerSize(), WaystoneCompass.MENU_SIZE,
                "Menu has 27 slots");
            c.assertFalse(menu.getSlot(0).getItem().isEmpty(), "Slot 0 displays waypoint camp");
            ItemStack slot0Snap = menu.getSlot(0).getItem().copy();

            // quickMoveStack returns EMPTY and leaves slot intact.
            c.assertTrue(menu.quickMoveStack(p, 0).isEmpty(), "quickMoveStack returns ItemStack.EMPTY");
            c.assertTrue(ItemStack.matches(menu.getSlot(0).getItem(), slot0Snap), "Slot 0 intact after shift-click");

            // Invalid click types, foreign intruder, and non-empty cursor never steal icons.
            ItemStack dirt = new ItemStack(Items.DIRT, 1);
            menu.setCarried(dirt.copy());
            menu.clicked(0, 0, ContainerInput.PICKUP, p);
            c.assertTrue(ItemStack.matches(menu.getCarried(), dirt), "Cursor dirt kept intact");
            c.assertTrue(ItemStack.matches(menu.getSlot(0).getItem(), slot0Snap), "Slot 0 not stolen by cursor click");
            menu.setCarried(ItemStack.EMPTY);

            menu.clicked(0, 0, ContainerInput.PICKUP, other);
            menu.clicked(-999, 0, ContainerInput.PICKUP, p);
            menu.clicked(30, 0, ContainerInput.PICKUP, p);
            for (ContainerInput bad : List.of(ContainerInput.SWAP, ContainerInput.CLONE, ContainerInput.THROW,
                ContainerInput.PICKUP_ALL, ContainerInput.QUICK_CRAFT)) {
                menu.clicked(0, 0, bad, p);
            }
            c.assertTrue(menu.getCarried().isEmpty(), "No icon entered cursor after illegal or out-of-range clicks");
            c.assertTrue(ItemStack.matches(menu.getSlot(0).getItem(), slot0Snap), "Slot 0 intact after illegal or out-of-range clicks");

            // Clicking waypoint slot toggles guide IN-PLACE without closing the menu.
            boolean guideBefore = WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL);
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            menu.clicked(0, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == menu, "Waypoint slot click keeps menu open in-place");
            c.assertTrue(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL) != guideBefore,
                "Waypoint slot click toggled guide state");
            // Ensure guide is ON so we can verify GUIDE_SLOT turns it OFF.
            if (!WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL)) {
                WaystoneCompass.clearRuntimeStateFor(p.getUUID());
                menu.clicked(0, 0, ContainerInput.PICKUP, p);
            }
            c.assertTrue(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL), "Guide is ON before ATTUNE/OFF checks");

            // Clicking ATTUNE_SLOT performs explicit opt-in compass attunement.
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            menu.clicked(WaystoneCompass.ATTUNE_SLOT, 0, ContainerInput.PICKUP, p);
            LodestoneTracker menuTracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
            c.assertTrue(menuTracker != null && !menuTracker.tracked(),
                "ATTUNE_SLOT explicitly attuned plain compass with tracked() == false");
            c.assertValueEqual(menuTracker.target().orElseThrow().pos(), camp,
                "ATTUNE_SLOT attuned compass to active waypoint camp");

            // Clicking GUIDE_SLOT turns live guide OFF.
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            menu.clicked(WaystoneCompass.GUIDE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertFalse(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL),
                "GUIDE_SLOT turned guide OFF");

            // Clicking CLOSE_SLOT closes menu.
            menu.clicked(WaystoneCompass.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "CLOSE_SLOT closed menu");

            // Refusal rate-limiting (REFUSAL_COOLDOWN_TICKS = 20L): at most 1 refusal chat in the same tick.
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            drainMessages(joined);
            c.assertValueEqual(cmd(p, "waystone remove nonexistent1"), 0, "First missing remove refused");
            c.assertValueEqual(cmd(p, "waystone remove nonexistent2"), 0, "Second missing remove refused");
            List<String> refusalMsgs = drainMessages(joined);
            c.assertTrue(refusalMsgs.size() <= 1,
                "Refusal rate-limit allows at most 1 message per tick, got " + refusalMsgs.size() + ": " + refusalMsgs);

            // Real Hardcore realm isolation.
            GameModes.switchNow(p, GameModes.Mode.HARDCORE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Hardcore realm entry", 240, () -> {
                boolean entered = GameModes.current(p) == GameModes.Mode.HARDCORE
                    && GameModes.of(p.level()) == GameModes.Mode.HARDCORE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(p.getUUID()),
                    "Hardcore transition remains pending until entry");
                return entered;
            }, () -> {
                c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.HARDCORE).isEmpty(),
                    "SURVIVAL camp not visible in HARDCORE");
                ServerLevel hcLevel = p.level();
                BlockPos feet = p.blockPosition();
                s.leaseChunk(hcLevel, new ChunkPos(feet.getX() >> 4, feet.getZ() >> 4));
                BlockPos hcStone = s.setAbs(hcLevel, feet.below(), Blocks.LODESTONE.defaultBlockState());
                s.setAbs(hcLevel, feet, Blocks.AIR.defaultBlockState());
                s.setAbs(hcLevel, feet.above(), Blocks.AIR.defaultBlockState());
                p.connection.teleport(hcStone.getX() + 0.5, hcStone.getY() + 1.0, hcStone.getZ() + 0.5, 0.0F, 90.0F);
                joined.drain();

                c.assertValueEqual(cmd(p, "waystone bind hc_camp"), 1, "Bound hc_camp in HARDCORE");
                c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.HARDCORE).containsKey("hc_camp"),
                    "HARDCORE stores hc_camp");
                c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.HARDCORE).containsKey("camp"),
                    "HARDCORE does not contain SURVIVAL camp");
                c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("camp"),
                    "SURVIVAL still contains camp");
                c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("hc_camp"),
                    "HARDCORE hc_camp did not bleed into SURVIVAL");
                s.succeed();
            });
        });
    }

    // ============================================================================================
    // 5. Reconnect Persistence, Future Format, Malformed NBT (incl. "FOO"), and PUA Sanitization
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void persistenceReloadUnknownFormatAndSanitization(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-nbt", 2);
            ServerPlayer p = joined.player;
            BlockPos stone = s.placeLodestone(5, 1, 2);
            s.moveOnTop(joined, stone);

            c.assertValueEqual(cmd(p, "waystone bind keep"), 1, "Bound keep before disconnect");
            c.assertValueEqual(cmd(p, "waystone guide keep"), 1, "Enabled guide keep before disconnect");

            ServerPlayer stale = p;
            s.reconnect(joined, reloaded -> {
                ServerPlayer rp = reloaded.player;
                s.onClose(() -> WaystoneCompass.clearRuntimeStateFor(rp.getUUID()));

                // Disconnected stale reference fails closed everywhere.
                c.assertFalse(WaystoneCompass.isCurrentPlayer(stale), "Disconnected player fails isCurrentPlayer");
                c.assertValueEqual(WaystoneCompass.bindCommand(stale, "stale"), 0, "Stale bind refused");
                c.assertValueEqual(WaystoneCompass.guideCommand(stale, "keep"), 0, "Stale guide refused");
                c.assertValueEqual(WaystoneCompass.attuneCommand(stale, "keep"), 0, "Stale attune refused");
                c.assertValueEqual(WaystoneCompass.removeCommand(stale, "keep"), 0, "Stale remove refused");
                c.assertValueEqual(WaystoneCompass.openMenu(stale), 0, "Stale openMenu refused");

                // Persisted bookmarks & active guide survive real disconnect/reconnect.
                var restored = WaystoneCompass.waypoints(rp, GameModes.Mode.SURVIVAL);
                c.assertValueEqual(restored.size(), 1, "Waypoints survived reconnect");
                WaystoneCompass.Waypoint keep = restored.get("keep");
                c.assertTrue(keep != null && keep.pos().equals(stone), "Waypoint keep coords survived reconnect");
                c.assertTrue(WaystoneCompass.isGuideEnabled(rp, GameModes.Mode.SURVIVAL),
                    "Guide enabled survived reconnect");
                c.assertValueEqual(WaystoneCompass.activeGuide(rp, GameModes.Mode.SURVIVAL), "keep",
                    "Active guide survived reconnect");

                CompoundTag goodBackup = GameModes.state(rp).getCompoundOrEmpty(WaystoneCompass.STATE_KEY).copy();
                rp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));

                // Malformed Case A: Unknown future format=99 with nested payload.
                CompoundTag future = new CompoundTag();
                future.putInt("format", 99);
                CompoundTag nested = new CompoundTag();
                nested.putString("token", "keep-v99-payload");
                future.put("future_nested", nested);
                assertFailClosedUntouched(c, rp, future, "future format=99");

                // Malformed Case B: guide_enabled = ByteTag(2).
                CompoundTag badGuide = goodBackup.copy();
                badGuide.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .put("guide_enabled", ByteTag.valueOf((byte) 2));
                assertFailClosedUntouched(c, rp, badGuide, "guide_enabled=ByteTag(2)");

                // Malformed Case C: waypoints = StringTag("bad").
                CompoundTag badList = goodBackup.copy();
                badList.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .put("waypoints", StringTag.valueOf("bad"));
                assertFailClosedUntouched(c, rp, badList, "waypoints=StringTag(\"bad\")");

                // Malformed Case D: unknown mode key "FOO".
                CompoundTag badMode = goodBackup.copy();
                badMode.getCompoundOrEmpty("modes").put("FOO", new CompoundTag());
                assertFailClosedUntouched(c, rp, badMode, "unknown mode key \"FOO\"");

                // Malformed Case E/F/G: extreme out-of-bounds persisted coordinates.
                CompoundTag badX = goodBackup.copy();
                badX.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep").putInt("x", 30_000_001);
                assertFailClosedUntouched(c, rp, badX, "out-of-bounds x=30_000_001");

                CompoundTag badY = goodBackup.copy();
                badY.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep").putInt("y", 5000);
                assertFailClosedUntouched(c, rp, badY, "out-of-bounds y=5000");

                CompoundTag badZ = goodBackup.copy();
                badZ.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep").putInt("z", Integer.MIN_VALUE);
                assertFailClosedUntouched(c, rp, badZ, "out-of-bounds z=Integer.MIN_VALUE");

                // Malformed Cases H/I/J: strict unknown-key NBT allowlist at root, modeTag, and waypoint entry.
                CompoundTag extraRoot = goodBackup.copy();
                extraRoot.putInt("future_root", 1);
                assertFailClosedUntouched(c, rp, extraRoot, "extra root key 'future_root'");

                CompoundTag extraModeField = goodBackup.copy();
                extraModeField.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .putBoolean("future_mode_field", true);
                assertFailClosedUntouched(c, rp, extraModeField, "extra mode field 'future_mode_field'");

                CompoundTag extraWpField = goodBackup.copy();
                extraWpField.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep")
                    .putString("future_wp_field", "x");
                assertFailClosedUntouched(c, rp, extraWpField, "extra waypoint field 'future_wp_field'");

                // [Codex P2-01..04] Empty-path dimension, non-canonical dimension, exact wire limits,
                // guide_enabled with empty active_guide, and dangling active_guide.
                CompoundTag emptyPathDim = goodBackup.copy();
                emptyPathDim.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep")
                    .putString("dim", "minecraft:");
                assertFailClosedUntouched(c, rp, emptyPathDim, "empty-path dimension 'minecraft:'");

                CompoundTag nonCanonicalDim = goodBackup.copy();
                nonCanonicalDim.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep")
                    .putString("dim", "overworld");
                assertFailClosedUntouched(c, rp, nonCanonicalDim, "non-canonical dimension 'overworld'");

                CompoundTag wireLimitX = goodBackup.copy();
                wireLimitX.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep")
                    .putInt("x", 30_000_000);
                assertFailClosedUntouched(c, rp, wireLimitX, "exclusive wire limit x=30_000_000");

                CompoundTag wireLimitY = goodBackup.copy();
                wireLimitY.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL")
                    .getCompoundOrEmpty("waypoints").getCompoundOrEmpty("keep")
                    .putInt("y", 2048);
                assertFailClosedUntouched(c, rp, wireLimitY, "packed 12-bit overflow y=2048");

                CompoundTag enabledEmptyActive = goodBackup.copy();
                CompoundTag emptyActiveMode = enabledEmptyActive.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL");
                emptyActiveMode.putString("active_guide", "");
                emptyActiveMode.putBoolean("guide_enabled", true);
                assertFailClosedUntouched(c, rp, enabledEmptyActive, "guide_enabled=1b with empty active_guide");

                CompoundTag danglingGuide = goodBackup.copy();
                CompoundTag danglingMode = danglingGuide.getCompoundOrEmpty("modes").getCompoundOrEmpty("SURVIVAL");
                danglingMode.putString("active_guide", "ghost");
                danglingMode.putBoolean("guide_enabled", true);
                assertFailClosedUntouched(c, rp, danglingGuide, "dangling active_guide='ghost'");

                // Restore valid backup.
                GameModes.state(rp).put(WaystoneCompass.STATE_KEY, goodBackup.copy());
                c.assertTrue(WaystoneCompass.writable(rp), "Restored valid NBT is writable again");

                // Sanitize strips §c, stray §, ISO controls, FORMAT chars, and Bedrock PUA icons.
                String dirty = "§cA\n\0\u0007\u202E\u200B\uFEFF\uE000\uE100\uF8FF§";
                c.assertValueEqual(WaystoneCompass.sanitize(dirty), "A",
                    "sanitize strips §c, stray §, ISO controls, FORMAT chars, and Bedrock PUA icons");

                // Overlay cap enforces <= 120 code points without breaking supplementary surrogate pairs.
                String capped = WaystoneCompass.capOverlay("🧭".repeat(150));
                int codePoints = capped.codePointCount(0, capped.length());
                c.assertTrue(codePoints > 0 && codePoints <= WaystoneCompass.MAX_OVERLAY_CODE_POINTS,
                    "capOverlay capped to <= 120 code points, got " + codePoints);
                c.assertTrue(isWellFormedSanitized(capped),
                    "capOverlay produced zero broken surrogate pairs");

                // Dirty bind name sanitizes cleanly to "home".
                s.moveOnTop(reloaded, stone);
                c.assertValueEqual(WaystoneCompass.bindCommand(rp, "§4home\u202E\uE001"), 1,
                    "Dirty waypoint name sanitized and bound");
                c.assertTrue(WaystoneCompass.waypoints(rp, GameModes.Mode.SURVIVAL).containsKey("home"),
                    "Sanitized waypoint saved under key 'home'");

                // All reserved names rejected.
                for (String reserved : List.of("on", "off", "status", "none")) {
                    c.assertValueEqual(cmd(rp, "waystone bind " + reserved), 0,
                        "Reserved name '" + reserved + "' rejected");
                    c.assertFalse(WaystoneCompass.waypoints(rp, GameModes.Mode.SURVIVAL).containsKey(reserved),
                        "Reserved name '" + reserved + "' not stored");
                }

                s.succeed();
            });
        });
    }

    private static void assertFailClosedUntouched(GameTestHelper c, ServerPlayer p, CompoundTag tag, String label) {
        GameModes.state(p).put(WaystoneCompass.STATE_KEY, tag.copy());
        c.assertFalse(WaystoneCompass.writable(p), label + " must fail writable()");
        c.assertValueEqual(cmd(p, "waystone bind newwp"), 0, label + " refuses bind");
        c.assertValueEqual(cmd(p, "waystone remove keep"), 0, label + " refuses remove");
        c.assertValueEqual(cmd(p, "waystone guide off"), 0, label + " refuses guide");
        c.assertValueEqual(cmd(p, "waystone attune keep"), 0, label + " refuses attune");
        c.assertValueEqual(cmd(p, "waystone menu"), 0, label + " refuses menu");
        c.assertValueEqual(GameModes.state(p).getCompoundOrEmpty(WaystoneCompass.STATE_KEY), tag,
            label + " CompoundTag preserved byte-for-byte identical");
    }

    // ============================================================================================
    // 6. Protected Compasses & Re-Attunement of WaystoneCompass-Attuned Compasses ([P1-1])
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void protectedCompassesAndReattunement(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-prot", 2);
            ServerPlayer p = joined.player;

            BlockPos stone1 = s.placeLodestone(4, 1, 2);
            s.moveOnTop(joined, stone1);
            c.assertValueEqual(cmd(p, "waystone bind first"), 1, "Bind first Lodestone");

            BlockPos stone2 = s.placeLodestone(9, 1, 2);
            s.moveOnTop(joined, stone2);
            c.assertValueEqual(cmd(p, "waystone bind second"), 1, "Bind second Lodestone");

            // 1) Vanilla physical-Lodestone compass (tracked == true) must be refused and preserved untouched.
            ItemStack physical = new ItemStack(Items.COMPASS);
            physical.set(DataComponents.LODESTONE_TRACKER,
                new LodestoneTracker(Optional.of(GlobalPos.of(s.level.dimension(), stone1)), true));
            p.setItemInHand(InteractionHand.MAIN_HAND, physical.copy());
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            c.assertValueEqual(cmd(p, "waystone attune second"), 0,
                "Vanilla physical-Lodestone compass (tracked == true) refused");
            c.assertTrue(ItemStack.matches(p.getMainHandItem(), physical),
                "Vanilla physical-Lodestone compass preserved completely unchanged");
            LodestoneTracker physAfter = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
            c.assertTrue(physAfter != null && physAfter.tracked(),
                "Vanilla physical-Lodestone compass keeps tracked() == true");

            // 2) Enchanted compass (VANISHING_CURSE) must be refused and preserved untouched.
            var vanishing = s.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                .getOrThrow(Enchantments.VANISHING_CURSE);
            ItemStack enchanted = new ItemStack(Items.COMPASS);
            enchanted.enchant(vanishing, 1);
            p.setItemInHand(InteractionHand.MAIN_HAND, enchanted.copy());
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            c.assertValueEqual(cmd(p, "waystone attune second"), 0,
                "Enchanted compass refused");
            c.assertTrue(ItemStack.matches(p.getMainHandItem(), enchanted),
                "Enchanted compass preserved completely unchanged");

            // 3) Anvil-renamed compass (CUSTOM_NAME) must be refused and preserved untouched.
            ItemStack renamed = new ItemStack(Items.COMPASS);
            renamed.set(DataComponents.CUSTOM_NAME, Component.literal("Grandpa's Compass"));
            p.setItemInHand(InteractionHand.MAIN_HAND, renamed.copy());
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            c.assertValueEqual(cmd(p, "waystone attune second"), 0,
                "Anvil-renamed compass refused");
            c.assertTrue(ItemStack.matches(p.getMainHandItem(), renamed),
                "Anvil-renamed compass preserved completely unchanged");

            // 4) Foreign custom-lore compass must be refused and preserved untouched.
            ItemLore foreign = new ItemLore(List.of(Component.literal("My Special Lore")));
            c.assertFalse(WaystoneCompass.isWaystoneAttunedLore(foreign),
                "Foreign custom lore is not recognized as WaystoneCompass lore");
            ItemStack foreignLore = new ItemStack(Items.COMPASS);
            foreignLore.set(DataComponents.LORE, foreign);
            p.setItemInHand(InteractionHand.MAIN_HAND, foreignLore.copy());
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            c.assertValueEqual(cmd(p, "waystone attune second"), 0,
                "Foreign custom-lore compass refused");
            c.assertTrue(ItemStack.matches(p.getMainHandItem(), foreignLore),
                "Foreign custom-lore compass preserved completely unchanged");

            // 4b) [Codex P1-02] Real earned Wayfinder's Compass from CommonsEvents.reward(p, 3).
            ItemStack wayfinder = CommonsEvents.reward(p, 3).get(0);
            c.assertTrue(wayfinder.is(Items.COMPASS),
                "CommonsEvents.reward(p, 3).get(0) is Wayfinder's Compass");
            p.setItemInHand(InteractionHand.MAIN_HAND, wayfinder.copy());
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            c.assertValueEqual(cmd(p, "waystone attune second"), 0,
                "Real earned Wayfinder's Compass refused");
            c.assertTrue(ItemStack.matches(p.getMainHandItem(), wayfinder),
                "Real earned Wayfinder's Compass preserved completely unchanged");

            // 5) Re-attuning an already WaystoneCompass-attuned compass to a second waypoint succeeds!
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            c.assertValueEqual(cmd(p, "waystone attune first"), 1, "Initial attune to first succeeds");
            LodestoneTracker firstTracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
            c.assertTrue(firstTracker != null && !firstTracker.tracked(),
                "First attuned compass has tracked() == false");
            c.assertValueEqual(firstTracker.target().orElseThrow(),
                GlobalPos.of(s.level.dimension(), stone1), "First attuned target matches stone1");
            c.assertTrue(WaystoneCompass.isWaystoneAttunedLore(p.getMainHandItem().get(DataComponents.LORE)),
                "Attuned compass carries WaystoneCompass lore");

            c.assertValueEqual(cmd(p, "waystone attune second"), 1,
                "Re-attuning WaystoneCompass-attuned compass to second waypoint succeeds");
            LodestoneTracker secondTracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
            c.assertTrue(secondTracker != null && !secondTracker.tracked(),
                "Re-attuned compass keeps tracked() == false");
            c.assertValueEqual(secondTracker.target().orElseThrow(),
                GlobalPos.of(s.level.dimension(), stone2), "Re-attuned target updated to stone2");
            c.assertTrue(WaystoneCompass.isWaystoneAttunedLore(p.getMainHandItem().get(DataComponents.LORE)),
                "Re-attuned compass retains WaystoneCompass lore");

            // Idempotent re-attune to the same waypoint also succeeds.
            c.assertValueEqual(cmd(p, "waystone attune second"), 1,
                "Idempotent re-attune to second succeeds");
            s.succeed();
        });
    }

    // ============================================================================================
    // 7. Container Sync Safety, ATTUNE_SLOT Refusal Visibility & Dangling active_guide ([P1-2], [P2-2])
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void containerSyncAttuneFeedbackAndDanglingGuide(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-sync", 2);
            ServerPlayer p = joined.player;

            BlockPos stone = s.placeLodestone(6, 1, 2);
            s.moveOnTop(joined, stone);
            c.assertValueEqual(cmd(p, "waystone bind beacon"), 1, "Bind beacon");
            c.assertValueEqual(cmd(p, "waystone guide beacon"), 1, "Enable guide beacon");

            // Part A: Clicking ATTUNE_SLOT while holding invalid vanilla tracked==true compass.
            ItemStack vanilla = new ItemStack(Items.COMPASS);
            vanilla.set(DataComponents.LODESTONE_TRACKER,
                new LodestoneTracker(Optional.of(GlobalPos.of(s.level.dimension(), stone)), true));
            p.setItemInHand(InteractionHand.MAIN_HAND, vanilla.copy());

            c.assertValueEqual(cmd(p, "waystone menu"), 1, "Open menu with invalid vanilla compass");
            c.assertTrue(p.containerMenu instanceof WaystoneCompass.Handler, "Handler menu opened");
            WaystoneCompass.Handler menu = (WaystoneCompass.Handler) p.containerMenu;
            List<String> loreBefore = loreLines(menu.getSlot(WaystoneCompass.ATTUNE_SLOT).getItem());

            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            drainPackets(joined);
            menu.clicked(WaystoneCompass.ATTUNE_SLOT, 0, ContainerInput.PICKUP, p);
            List<Packet<?>> refusalPackets = drainPackets(joined);
            List<String> refusalOverlays = collectOverlays(refusalPackets);

            c.assertFalse(refusalOverlays.isEmpty(),
                "ATTUNE_SLOT refusal must emit an overlay packet");
            c.assertTrue(refusalOverlays.stream().allMatch(WaystoneCompassGameTests::isWellFormedSanitized),
                "ATTUNE_SLOT refusal overlays must be sanitized: " + refusalOverlays);
            c.assertFalse(refusalPackets.stream().anyMatch(pkt ->
                pkt instanceof ClientboundContainerSetContentPacket content && content.containerId() == 0),
                "Must NOT send ClientboundContainerSetContentPacket(containerId=0) on failed ATTUNE_SLOT click");
            c.assertTrue(ItemStack.matches(p.getMainHandItem(), vanilla),
                "Invalid vanilla compass untouched after ATTUNE_SLOT click");

            List<String> loreAfter = loreLines(menu.getSlot(WaystoneCompass.ATTUNE_SLOT).getItem());
            c.assertFalse(loreAfter.equals(loreBefore),
                "ATTUNE_SLOT lore must update in-place on refusal");
            List<String> newLines = new ArrayList<>(loreAfter);
            newLines.removeAll(loreBefore);
            String joinedNew = String.join(" | ", newLines).toLowerCase(Locale.ROOT);
            c.assertTrue(joinedNew.contains("error") || joinedNew.contains("fail")
                || joinedNew.contains("cannot") || joinedNew.contains("could not")
                || joinedNew.contains("refus") || joinedNew.contains("protect")
                || joinedNew.contains("vanilla") || joinedNew.contains("status")
                || joinedNew.contains("special") || joinedNew.contains("lodestone")
                || joinedNew.contains("plain"),
                "ATTUNE_SLOT updated lore must indicate failure status, got new lines: " + newLines);
            p.closeContainer();

            // Part B: Primary-click-only, reviewed-snapshot guard, valid attune (zero containerId==0),
            // and menu mutation debounce.
            p.getInventory().setSelectedSlot(0);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            p.getInventory().setItem(1, new ItemStack(Items.COMPASS));
            c.assertValueEqual(cmd(p, "waystone menu"), 1, "Open menu with valid plain compass");
            c.assertTrue(p.containerMenu instanceof WaystoneCompass.Handler, "Handler menu opened for valid attune");
            WaystoneCompass.Handler validMenu = (WaystoneCompass.Handler) p.containerMenu;

            // [Codex P2-05] Secondary click (button==1) and shift-click (QUICK_MOVE) on ATTUNE_SLOT are refused.
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            drainPackets(joined);
            validMenu.clicked(WaystoneCompass.ATTUNE_SLOT, 1, ContainerInput.PICKUP, p);
            c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                "Secondary click (button=1) on ATTUNE_SLOT refused — plain compass untouched");

            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            drainPackets(joined);
            validMenu.clicked(WaystoneCompass.ATTUNE_SLOT, 0, ContainerInput.QUICK_MOVE, p);
            c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                "Shift-click (QUICK_MOVE) on ATTUNE_SLOT refused — plain compass untouched");

            // [Codex P2-05] Changing selected slot/held item AFTER opening menu fails stale snapshot guard
            // and refreshes the reviewed snapshot in-place; next primary click succeeds.
            p.getInventory().setSelectedSlot(1);
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            drainPackets(joined);
            validMenu.clicked(WaystoneCompass.ATTUNE_SLOT, 0, ContainerInput.PICKUP, p);
            List<Packet<?>> stalePackets = drainPackets(joined);
            c.assertTrue(p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER) == null,
                "Stale snapshot ATTUNE_SLOT click refused when selected slot changed after menu open");
            c.assertFalse(stalePackets.stream().anyMatch(pkt ->
                pkt instanceof ClientboundContainerSetContentPacket content && content.containerId() == 0),
                "Must NOT send ClientboundContainerSetContentPacket(containerId=0) on stale snapshot click");

            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            drainPackets(joined);
            validMenu.clicked(WaystoneCompass.ATTUNE_SLOT, 0, ContainerInput.PICKUP, p);
            List<Packet<?>> successPackets = drainPackets(joined);

            c.assertFalse(successPackets.stream().anyMatch(pkt ->
                pkt instanceof ClientboundContainerSetContentPacket content && content.containerId() == 0),
                "Must NOT send ClientboundContainerSetContentPacket(containerId=0) on successful ATTUNE_SLOT click");
            c.assertFalse(collectOverlays(successPackets).isEmpty(),
                "ATTUNE_SLOT success must emit an overlay packet");
            LodestoneTracker attuned = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
            c.assertTrue(attuned != null && !attuned.tracked(),
                "Valid plain compass attuned with tracked() == false via ATTUNE_SLOT after review");
            c.assertValueEqual(attuned.target().orElseThrow().pos(), stone,
                "ATTUNE_SLOT attuned compass points to beacon");
            c.assertTrue(p.getInventory().getItem(0).get(DataComponents.LODESTONE_TRACKER) == null,
                "Original slot 0 compass untouched after attuning reviewed slot 1 compass");

            // [Codex P2-06] Rapid same-tick double-toggle of a waypoint slot is debounced with zero disk save.
            WaystoneCompass.clearRuntimeStateFor(p.getUUID());
            validMenu.clicked(0, 0, ContainerInput.PICKUP, p);
            boolean guideAfterFirst = WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL);
            Path datFile = GameModes.savedPlayerFile(s.server, p.getUUID());
            byte[] datBeforeDebounce = readFileBytes(c, datFile);
            validMenu.clicked(0, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(WaystoneCompass.isGuideEnabled(p, GameModes.Mode.SURVIVAL), guideAfterFirst,
                "Rapid same-tick second waypoint click debounced");
            c.assertTrue(Arrays.equals(datBeforeDebounce, readFileBytes(c, datFile)),
                "Debounced menu click caused ZERO disk write");

            p.closeContainer();
            p.getInventory().setSelectedSlot(0);

            // Part C: [Codex P2-02] Dangling active_guide="ghost" + guide_enabled=1b fails writable() closed.
            CompoundTag state = GameModes.state(p);
            CompoundTag root = state.getCompoundOrEmpty(WaystoneCompass.STATE_KEY).copy();
            CompoundTag modes = root.getCompoundOrEmpty("modes").copy();
            CompoundTag surv = modes.getCompoundOrEmpty(GameModes.Mode.SURVIVAL.name()).copy();
            surv.putString("active_guide", "ghost");
            surv.putBoolean("guide_enabled", true);
            modes.put(GameModes.Mode.SURVIVAL.name(), surv);
            root.put("modes", modes);
            state.put(WaystoneCompass.STATE_KEY, root);
            CompoundTag danglingSnap = root.copy();

            c.assertFalse(WaystoneCompass.writable(p),
                "Dangling active_guide='ghost' must fail writable() closed");
            c.assertTrue(WaystoneCompass.formatGuideBar(p) == null,
                "Dangling active_guide must return null formatGuideBar");
            c.assertValueEqual(cmd(p, "waystone menu"), 0,
                "Dangling active_guide refuses /waystone menu");
            c.assertValueEqual(GameModes.state(p).getCompoundOrEmpty(WaystoneCompass.STATE_KEY), danglingSnap,
                "Dangling active_guide NBT preserved byte-for-byte identical");
            s.succeed();
        });
    }

    // ============================================================================================
    // 8. WorldInspect Overlay Arbitration & Coexistence ([P1-3])
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void worldInspectArbitrationAndCoexistence(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-arb", 2);
            ServerPlayer p = joined.player;

            BlockPos tower = s.placeLodestone(8, 1, 5);
            s.moveOnTop(joined, tower);
            c.assertValueEqual(cmd(p, "waystone bind tower"), 1, "Bind tower waypoint");
            c.assertValueEqual(cmd(p, "waystone guide tower"), 1, "Enable guide toward tower");

            // Place a solid stone target within 5 blocks of (4.5, 2.0, 2.5) and aim right at it.
            BlockPos targetStone = s.set(6, 3, 2, Blocks.STONE.defaultBlockState());
            s.moveToArena(joined, 4.5, 2.0, 2.5, 0.0F, 0.0F);
            Vec3 aimPoint = new Vec3(targetStone.getX() + 0.5, targetStone.getY() + 0.5, targetStone.getZ() + 0.5);
            aimAt(p, aimPoint);

            s.onClose(() -> {
                if (WaystoneCompass.isCurrentPlayer(p)) {
                    WorldInspect.setEnabled(p, false);
                }
            });
            c.assertValueEqual(WorldInspect.setEnabled(p, true), 1, "Enable WorldInspect");

            s.await("WorldInspect cached notice", 40, () -> {
                aimAt(p, aimPoint);
                return WorldInspect.hasCachedNotice(p.getUUID());
            }, () -> {
                c.assertTrue(WorldInspect.hasCachedNotice(p.getUUID()),
                    "WorldInspect cached a notice while aiming at stone");
                c.assertTrue(WaystoneCompass.isGuideYielding(p),
                    "WaystoneCompass must yield while WorldInspect has a cached notice");

                s.later(WaystoneCompass.GUIDE_INTERVAL_TICKS + 5, () -> {
                    c.assertTrue(WorldInspect.hasCachedNotice(p.getUUID()),
                        "WorldInspect notice stays cached while still aiming at stone");
                    c.assertTrue(WaystoneCompass.isGuideYielding(p),
                        "WaystoneCompass continues yielding while WorldInspect is active");
                    c.assertTrue(WaystoneCompass.lastSentGuideText(p.getUUID()) == null,
                        "END_SERVER_TICK suppressed guide text while WorldInspect holds overlay, got: "
                            + WaystoneCompass.lastSentGuideText(p.getUUID()));

                    // Check real wire silence on the next GUIDE_INTERVAL_TICKS-aligned tick (since
                    // NativeSessionFixture.later() drains wire packets before running its callback).
                    s.await("aligned yield tick", 30, () -> {
                        aimAt(p, aimPoint);
                        return (WaystoneCompass.gameTime(p) % WaystoneCompass.GUIDE_INTERVAL_TICKS) == 0L;
                    }, () -> {
                        c.assertTrue(WorldInspect.hasCachedNotice(p.getUUID()),
                            "WorldInspect notice still cached on aligned yield tick");
                        c.assertTrue(WaystoneCompass.isGuideYielding(p),
                            "WaystoneCompass still yielding on aligned yield tick");
                        drainOverlays(joined);
                        WaystoneCompass.tickServer(s.server);
                        List<String> whileYielding = drainOverlays(joined);
                        c.assertFalse(whileYielding.stream().anyMatch(msg -> msg.startsWith("Guide:")),
                            "Guide bar must NOT clobber WorldInspect overlay while yielding: " + whileYielding);

                        // Disable WorldInspect and verify guide resumes cleanly once past yield window.
                        c.assertValueEqual(WorldInspect.setEnabled(p, false), 1, "Disable WorldInspect");
                        c.assertFalse(WorldInspect.hasCachedNotice(p.getUUID()),
                            "WorldInspect cleared cached notice on disable");

                        s.later((int) WaystoneCompass.OVERLAY_YIELD_TICKS + 2, () -> {
                            c.assertFalse(WaystoneCompass.isGuideYielding(p),
                                "WaystoneCompass stops yielding after WorldInspect OFF and yield window expires");
                            s.await("Guide bar resumed by END_SERVER_TICK", 40,
                                () -> WaystoneCompass.lastSentGuideText(p.getUUID()) != null,
                                () -> {
                                    String sent = WaystoneCompass.lastSentGuideText(p.getUUID());
                                    c.assertTrue(sent != null && sent.startsWith("Guide:") && sent.contains("tower"),
                                        "Guide bar resumed cleanly after WorldInspect turns OFF, got: " + sent);
                                    s.succeed();
                                });
                        });
                    });
                });
            });
        });
    }

    // ============================================================================================
    // 9. Purely Vertical Guidance ("above" / "below", No Cardinal) & ARRIVED ([P2-3], [P2-5])
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void verticalGuidanceAndArrived(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-vert", 2);
            ServerPlayer p = joined.player;

            s.set(5, 1, 2, Blocks.STONE.defaultBlockState());
            s.moveToArena(joined, 5.5, 2.0, 2.5, 0.0F, 0.0F);
            BlockPos feet = p.blockPosition();
            String dim = s.level.dimension().identifier().toString();

            // Directly above (horiz = 0.0 < 0.75, dy = +20 > 3.0).
            putWaypointNbt(p, GameModes.Mode.SURVIVAL, "above_wp", dim, feet.getX(), feet.getY() + 20, feet.getZ());
            c.assertValueEqual(cmd(p, "waystone guide above_wp"), 1, "Enable guide for above_wp");
            String aboveBar = WaystoneCompass.formatGuideBar(p);
            c.assertTrue(aboveBar != null && isWellFormedSanitized(aboveBar)
                && aboveBar.codePointCount(0, aboveBar.length()) <= WaystoneCompass.MAX_OVERLAY_CODE_POINTS,
                "above_wp guide bar well-formed: " + aboveBar);
            c.assertTrue(aboveBar.contains("above"), "Purely vertical up guide renders 'above': " + aboveBar);
            c.assertFalse(CARDINAL_PATTERN.matcher(aboveBar).find(),
                "Purely vertical up guide must NOT include arbitrary cardinal: " + aboveBar);

            // Directly below (horiz = 0.0 < 0.75, dy = -20, |dy| > 3.0).
            putWaypointNbt(p, GameModes.Mode.SURVIVAL, "below_wp", dim, feet.getX(), feet.getY() - 20, feet.getZ());
            c.assertValueEqual(cmd(p, "waystone guide below_wp"), 1, "Enable guide for below_wp");
            String belowBar = WaystoneCompass.formatGuideBar(p);
            c.assertTrue(belowBar != null && isWellFormedSanitized(belowBar)
                && belowBar.codePointCount(0, belowBar.length()) <= WaystoneCompass.MAX_OVERLAY_CODE_POINTS,
                "below_wp guide bar well-formed: " + belowBar);
            c.assertTrue(belowBar.contains("below"), "Purely vertical down guide renders 'below': " + belowBar);
            c.assertFalse(CARDINAL_PATTERN.matcher(belowBar).find(),
                "Purely vertical down guide must NOT include arbitrary cardinal: " + belowBar);

            // Exact position (dist <= 3.0 -> ARRIVED).
            putWaypointNbt(p, GameModes.Mode.SURVIVAL, "here_wp", dim, feet.getX(), feet.getY(), feet.getZ());
            c.assertValueEqual(cmd(p, "waystone guide here_wp"), 1, "Enable guide for here_wp");
            String hereBar = WaystoneCompass.formatGuideBar(p);
            c.assertTrue(hereBar != null && isWellFormedSanitized(hereBar)
                && hereBar.codePointCount(0, hereBar.length()) <= WaystoneCompass.MAX_OVERLAY_CODE_POINTS,
                "here_wp guide bar well-formed: " + hereBar);
            c.assertTrue(hereBar.contains("ARRIVED"), "Exact-position guide renders 'ARRIVED': " + hereBar);
            s.succeed();
        });
    }

    // ============================================================================================
    // 10. Disk-Save Elision, Bare /waystone guide, /home Coexistence & Creative Isolation ([P2-5], [P3-3])
    // ============================================================================================

    @GameTest(maxTicks = 1200)
    public void diskSaveElisionHomeCoexistenceAndCreativeIsolation(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.joinSurvivor("ws-elide", 2);
            ServerPlayer p = joined.player;

            BlockPos stone = s.placeLodestone(5, 1, 2);
            s.moveOnTop(joined, stone);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));

            c.assertValueEqual(cmd(p, "waystone bind base"), 1, "Initial bind base");
            c.assertValueEqual(cmd(p, "waystone guide base"), 1, "Initial guide base");
            c.assertValueEqual(cmd(p, "waystone attune base"), 1, "Initial attune base");

            Path datFile = GameModes.savedPlayerFile(s.server, p.getUUID());
            c.assertTrue(Files.exists(datFile), "Player .dat exists after initial mutations");
            byte[] diskBefore = readFileBytes(c, datFile);

            // Non-mutating and idempotent operations must NOT rewrite player .dat.
            c.assertValueEqual(cmd(p, "waystone status"), 1, "/waystone status succeeds");
            c.assertValueEqual(cmd(p, "waystone list"), 1, "/waystone list succeeds");
            c.assertValueEqual(cmd(p, "waystone guide"), 1, "Bare /waystone guide executes guideStatusCommand");
            c.assertValueEqual(cmd(p, "waystone menu"), 1, "/waystone menu opens");
            p.closeContainer();
            c.assertValueEqual(cmd(p, "waystone guide on"), 1, "Idempotent /waystone guide on succeeds");
            c.assertValueEqual(cmd(p, "waystone bind base"), 1, "Idempotent rebind exact same coords succeeds");
            c.assertValueEqual(cmd(p, "waystone attune base"), 1, "Idempotent re-attune exact same compass succeeds");
            c.assertTrue(Arrays.equals(diskBefore, readFileBytes(c, datFile)),
                "Read-only and idempotent waystone operations must cause ZERO disk rewrites");

            // Turn guide OFF, snapshot disk, verify second guide OFF causes zero disk write.
            c.assertValueEqual(cmd(p, "waystone guide off"), 1, "First /waystone guide off succeeds");
            byte[] diskAfterOff = readFileBytes(c, datFile);
            c.assertValueEqual(cmd(p, "waystone guide off"), 1, "Second /waystone guide off succeeds");
            c.assertTrue(Arrays.equals(diskAfterOff, readFileBytes(c, datFile)),
                "Idempotent second /waystone guide off must cause ZERO disk rewrites");

            // /home coexistence alongside /waystone bind.
            c.assertValueEqual(cmd(p, "sethome test_home"), 1, "/sethome test_home succeeds");
            s.onClose(() -> {
                if (WaystoneCompass.isCurrentPlayer(p)) {
                    cmd(p, "delhome test_home");
                }
            });
            c.assertValueEqual(cmd(p, "waystone bind ws_home"), 1, "/waystone bind ws_home succeeds");
            drainMessages(joined);
            c.assertValueEqual(cmd(p, "homes"), 1, "/homes succeeds");
            List<String> homesMsgs = drainMessages(joined);
            c.assertTrue(homesMsgs.stream().anyMatch(m -> m.contains("test_home")),
                "/homes reports test_home independently: " + homesMsgs);
            c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("ws_home"),
                "WaystoneCompass stores ws_home independently");
            c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("test_home"),
                "/sethome test_home did not collide with WaystoneCompass");

            // Real Creative mode entry, isolation, bind & plain-compass attunement.
            GameModes.switchNow(p, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Creative realm entry", 240, () -> {
                boolean entered = GameModes.current(p) == GameModes.Mode.CREATIVE
                    && GameModes.of(p.level()) == GameModes.Mode.CREATIVE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(p.getUUID()),
                    "Creative transition remains pending until entry");
                return entered;
            }, () -> {
                c.assertTrue(WaystoneCompass.usable(p), "WaystoneCompass is usable in Creative realm");
                c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.CREATIVE).isEmpty(),
                    "SURVIVAL waypoints must NOT bleed into CREATIVE");

                ServerLevel crLevel = p.level();
                BlockPos feet = p.blockPosition();
                s.leaseChunk(crLevel, new ChunkPos(feet.getX() >> 4, feet.getZ() >> 4));
                BlockPos crStone = s.setAbs(crLevel, feet.below(), Blocks.LODESTONE.defaultBlockState());
                s.setAbs(crLevel, feet, Blocks.AIR.defaultBlockState());
                s.setAbs(crLevel, feet.above(), Blocks.AIR.defaultBlockState());
                p.connection.teleport(crStone.getX() + 0.5, crStone.getY() + 1.0, crStone.getZ() + 0.5, 0.0F, 90.0F);
                joined.drain();

                c.assertValueEqual(cmd(p, "waystone bind cr_hub"), 1, "Bind cr_hub in CREATIVE");
                c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.CREATIVE).containsKey("cr_hub"),
                    "CREATIVE stores cr_hub");
                c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.CREATIVE).containsKey("base"),
                    "CREATIVE does not contain SURVIVAL base");

                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                c.assertValueEqual(cmd(p, "waystone attune cr_hub"), 1,
                    "Attune plain compass to cr_hub in CREATIVE");
                LodestoneTracker crTracker = p.getMainHandItem().get(DataComponents.LODESTONE_TRACKER);
                c.assertTrue(crTracker != null && !crTracker.tracked(),
                    "CREATIVE attuned compass has tracked() == false");
                c.assertValueEqual(crTracker.target().orElseThrow().pos(), crStone,
                    "CREATIVE attuned compass targets crStone");

                c.assertTrue(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("base"),
                    "SURVIVAL still contains base");
                c.assertFalse(WaystoneCompass.waypoints(p, GameModes.Mode.SURVIVAL).containsKey("cr_hub"),
                    "CREATIVE cr_hub must NOT bleed into SURVIVAL");
                s.succeed();
            });
        });
    }
}
