package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

/** Native connected-session GameTests for DisplayCraft mixins, protections, Creative realm parity, and commands. */
public class DisplayCraftGameTests {
    private static long ticketSequence = 1600L;
    private static final int RESTORE_FLAGS =
        Block.UPDATE_CLIENTS
            | Block.UPDATE_KNOWN_SHAPE
            | Block.UPDATE_SUPPRESS_DROPS
            | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    private static final List<TicketType> NATIVE_TICKETS = List.of(
        TicketType.PLAYER_SPAWN, TicketType.SPAWN_SEARCH, TicketType.DRAGON,
        TicketType.PLAYER_LOADING, TicketType.PLAYER_SIMULATION,
        TicketType.FORCED, TicketType.PORTAL, TicketType.ENDER_PEARL, TicketType.UNKNOWN);

    private static TicketType nextTicket() {
        TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        for (TicketType nativeType : NATIVE_TICKETS) {
            if (ticket.equals(nativeType)) {
                throw new AssertionError("DisplayCraft test ticket equals native ticket type: " + ticket);
            }
        }
        return ticket;
    }

    private record CommandResult(int code, String chat, String actionBar, int glowParticles) {}
    private record SavedBlock(ServerLevel level, BlockPos pos, BlockState state, CompoundTag beTag) {}
    private record LeasedChunk(ServerLevel level, TicketType ticket, ChunkPos pos) {}

    private static void collectPackets(Packet<?> packet, List<String> chat, List<String> bar, int[] particles, int[] glowParticles) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectPackets(p, chat, bar, particles, glowParticles));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            if (system.overlay()) {
                bar.add(system.content().getString());
            } else {
                chat.add(system.content().getString());
            }
        } else if (packet instanceof ClientboundLevelParticlesPacket lp) {
            particles[0]++;
            if (lp.particle().getType() == ParticleTypes.GLOW) {
                glowParticles[0]++;
            }
        }
    }

    private static int countGlowParticlePackets(NativeSessionFixture.Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> bar = new ArrayList<>();
        int[] particles = new int[1];
        int[] glow = new int[1];
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, bar, particles, glow);
        }
        return glow[0];
    }

    private static CommandResult run(NativeSessionFixture.Joined joined, String command) {
        joined.drain();
        List<String> chat = new ArrayList<>();
        List<String> bar = new ArrayList<>();
        int[] particles = new int[1];
        int[] glow = new int[1];
        int code;
        try {
            code = joined.player.level().getServer().getCommands().getDispatcher()
                .execute(command, joined.player.createCommandSourceStack());
        } catch (CommandSyntaxException ex) {
            chat.add(ex.getMessage());
            code = 0;
        }
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, bar, particles, glow);
        }
        return new CommandResult(code, String.join(" | ", chat), String.join(" | ", bar), glow[0]);
    }

    private static void aimAt(NativeSessionFixture.Joined joined, Vec3 target) {
        ServerPlayer p = joined.player;
        Vec3 eye = p.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
        p.setYRot(yaw);
        p.setXRot(pitch);
        p.yHeadRot = yaw;
        p.setYBodyRot(yaw);
    }

    private static InteractionResult useEntity(ServerPlayer sp, Entity entity, InteractionHand hand) {
        return UseEntityCallback.EVENT.invoker().interact(
            sp, sp.level(), hand, entity, new EntityHitResult(entity, entity.getBoundingBox().getCenter()));
    }

    private static void interactPacket(ServerPlayer sp, Entity entity, InteractionHand hand, boolean crouch) {
        sp.setShiftKeyDown(crouch);
        sp.connection.handleInteract(new ServerboundInteractPacket(entity.getId(), hand, Vec3.ZERO, crouch));
    }

    private static InteractionResult attackEntity(ServerPlayer sp, Entity entity, InteractionHand hand) {
        return AttackEntityCallback.EVENT.invoker().interact(
            sp, sp.level(), hand, entity, new EntityHitResult(entity, entity.getBoundingBox().getCenter()));
    }

    private static void reloadWithTag(Entity entity, Consumer<CompoundTag> mutator) {
        var out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        CompoundTag tag = out.buildResult();
        mutator.accept(tag);
        entity.load(TagValueInput.create(ProblemReporter.DISCARDING, entity.registryAccess(), tag));
    }

    private static final class BedrockViewer implements AutoCloseable {
        final org.geysermc.floodgate.core.api.SimpleFloodgateApi api;
        final org.geysermc.floodgate.api.player.FloodgatePlayer classification;
        final UUID id;

        BedrockViewer(ServerPlayer viewer) {
            var current = org.geysermc.floodgate.api.FloodgateApi.getInstance();
            if (!(current instanceof org.geysermc.floodgate.core.api.SimpleFloodgateApi pinned)) {
                throw new IllegalStateException("Pinned native Floodgate API is unavailable");
            }
            api = pinned;
            id = viewer.getUUID();
            if (api.getPlayer(id) != null) {
                throw new IllegalStateException("Synthetic Floodgate viewer must not replace a real session");
            }
            classification = (org.geysermc.floodgate.api.player.FloodgatePlayer) Proxy.newProxyInstance(
                org.geysermc.floodgate.api.player.FloodgatePlayer.class.getClassLoader(),
                new Class<?>[]{org.geysermc.floodgate.api.player.FloodgatePlayer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getJavaUniqueId", "getCorrectUniqueId" -> id;
                    case "getJavaUsername", "getCorrectUsername", "getUsername" -> viewer.getGameProfile().name();
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "DisplayCraft disposable Bedrock test viewer";
                    default -> method.getReturnType() == boolean.class ? false : null;
                });
            api.addPlayer(classification);
        }

        @Override public void close() {
            api.setPendingRemove(classification);
            api.playerRemoved(id);
            if (api.isFloodgatePlayer(id)) {
                throw new IllegalStateException("Synthetic Floodgate viewer was not retired");
            }
        }
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<String, SavedBlock> savedBlocks = new HashMap<>();
        private final List<Entity> trackedEntities = new ArrayList<>();
        private final List<LeasedChunk> ticketedChunks = new ArrayList<>();
        private final List<ServerPlayer> switchedPlayers = new ArrayList<>();
        private final TicketType ticket = nextTicket();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            body.accept(this);
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        void ticketAndAwaitArea(Runnable ready) {
            ticketAndAwaitArea(c.getLevel(), c.absolutePos(new BlockPos(2, 2, 2)), ready);
        }

        void ticketAndAwaitArea(ServerLevel level, BlockPos center, Runnable ready) {
            BlockPos min = center.offset(-8, -2, -8);
            BlockPos max = center.offset(10, 4, 10);
            int minCx = SectionPos.blockToSectionCoord(Math.min(min.getX(), max.getX()));
            int maxCx = SectionPos.blockToSectionCoord(Math.max(min.getX(), max.getX()));
            int minCz = SectionPos.blockToSectionCoord(Math.min(min.getZ(), max.getZ()));
            int maxCz = SectionPos.blockToSectionCoord(Math.max(min.getZ(), max.getZ()));
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    ChunkPos chunk = new ChunkPos(cx, cz);
                    ticketedChunks.add(new LeasedChunk(level, ticket, chunk));
                    level.getChunkSource().addTicketWithRadius(ticket, chunk, 2);
                }
            }
            await("DisplayCraft arena entities load", 100, () -> {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    for (int cz = minCz; cz <= maxCz; cz++) {
                        if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) return false;
                    }
                }
                return true;
            }, ready);
        }

        void enterCreativeRealm(ServerPlayer sp, Runnable ready) {
            switchedPlayers.add(sp);
            GameModes.switchNow(sp, GameModes.Mode.CREATIVE, null);
            await("Creative realm entry", 200, () -> {
                if (GameModes.PENDING.containsKey(sp.getUUID())) {
                    return false;
                }
                return GameModes.of(sp.level()) == GameModes.Mode.CREATIVE && sp.isCreative();
            }, () -> ticketAndAwaitArea(sp.level(), sp.blockPosition(), () -> later(4, () -> {
                sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                sp.closeContainer();
                ready.run();
            })));
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            return setInLevel(c.getLevel(), c.absolutePos(new BlockPos(x, y, z)), state);
        }

        BlockPos setInLevel(ServerLevel level, BlockPos pos, BlockState state) {
            BlockPos imm = pos.immutable();
            String key = level.dimension().identifier() + ":" + imm.asLong();
            if (!savedBlocks.containsKey(key)) {
                BlockEntity be = level.getBlockEntity(imm);
                CompoundTag tag = be != null ? be.saveWithFullMetadata(level.registryAccess()) : null;
                savedBlocks.put(key, new SavedBlock(level, imm, level.getBlockState(imm), tag));
            }
            level.setBlock(imm, state, RESTORE_FLAGS);
            return imm;
        }

        ItemFrame spawnFrame(int x, int y, int z, Direction facing, ItemStack item) {
            return spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(x, y, z)), facing, item, false);
        }

        ItemFrame spawnFrame(ServerLevel level, BlockPos framePos, Direction facing, ItemStack item, boolean glow) {
            setInLevel(level, framePos.relative(facing.getOpposite()), Blocks.STONE.defaultBlockState());
            setInLevel(level, framePos, Blocks.AIR.defaultBlockState());
            ItemFrame frame = glow
                ? new GlowItemFrame(level, framePos, facing)
                : new ItemFrame(level, framePos, facing);
            if (!item.isEmpty()) {
                frame.setItem(item, false);
            }
            c.assertTrue(level.addFreshEntity(frame), "Failed to spawn ItemFrame at " + framePos);
            trackedEntities.add(frame);
            return frame;
        }

        ItemFrame reloadIntoFreshFrame(ItemFrame source, Consumer<CompoundTag> mutator) {
            var out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, source.registryAccess());
            source.saveWithoutId(out);
            CompoundTag tag = out.buildResult();
            mutator.accept(tag);
            ServerLevel level = (ServerLevel) source.level();
            BlockPos pos = source.blockPosition();
            Direction facing = source.getDirection();
            boolean glow = source instanceof GlowItemFrame;
            source.discard();
            ItemFrame fresh = glow
                ? new GlowItemFrame(level, pos, facing)
                : new ItemFrame(level, pos, facing);
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, fresh.registryAccess(), tag));
            c.assertTrue(level.addFreshEntity(fresh), "Failed to spawn deserialized fresh ItemFrame at " + pos);
            trackedEntities.add(fresh);
            return fresh;
        }

        List<ItemEntity> collectNewDrops(AABB box, Set<UUID> before) {
            List<ItemEntity> found = c.getLevel().getEntitiesOfClass(ItemEntity.class, box,
                e -> !before.contains(e.getUUID()));
            trackedEntities.addAll(found);
            return found;
        }

        ArmorStand spawnStand(int x, int y, int z) {
            Vec3 pos = Vec3.atBottomCenterOf(c.absolutePos(new BlockPos(x, y, z)));
            ArmorStand stand = new ArmorStand(c.getLevel(), pos.x, pos.y, pos.z);
            c.assertTrue(c.getLevel().addFreshEntity(stand), "Failed to spawn ArmorStand");
            trackedEntities.add(stand);
            return stand;
        }

        @Override void cleanup() {
            for (ServerPlayer sp : switchedPlayers) {
                GameModes.cancelPending(sp);
            }
            switchedPlayers.clear();
            try {
                for (Entity entity : trackedEntities) {
                    if (!entity.isRemoved()) entity.discard();
                }
                trackedEntities.clear();
                savedBlocks.values().stream()
                    .sorted(Comparator.comparingInt((SavedBlock b) -> b.pos().getY()).reversed())
                    .forEach(saved -> {
                        if (!saved.level().getBlockState(saved.pos()).equals(saved.state())) {
                            saved.level().setBlock(saved.pos(), saved.state(), RESTORE_FLAGS);
                        }
                        if (saved.beTag() != null && saved.level().getBlockEntity(saved.pos()) != null) {
                            saved.level().getBlockEntity(saved.pos()).loadWithComponents(
                                TagValueInput.create(ProblemReporter.DISCARDING, saved.level().registryAccess(), saved.beTag()));
                        }
                    });
                savedBlocks.clear();
            } finally {
                for (LeasedChunk leased : ticketedChunks) {
                    leased.level().getChunkSource().removeTicketWithRadius(leased.ticket(), leased.pos(), 2);
                }
                ticketedChunks.clear();
            }
        }
    }

    @GameTest(maxTicks = 1200)
    public void itemFrameInvisibleAndAutoRevealRules(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("dc-invis", 2);
            ServerPlayer sp = joined.player;
            sp.setGameMode(GameType.SURVIVAL);
            GameModes.state(sp).putString("active", GameModes.Mode.SURVIVAL.name());

            ItemFrame empty = s.spawnFrame(2, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            sp.setShiftKeyDown(true);

            // Empty frame refuses invisibility without spending durability.
            c.assertValueEqual(useEntity(sp, empty, InteractionHand.MAIN_HAND), InteractionResult.FAIL,
                "Empty Item Frame refuses invisibility");
            c.assertFalse(empty.isInvisible(), "Empty frame remains visible");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 0, "Refused toggle spends zero durability");

            // Populated frame turns invisible via real connected ServerboundInteractPacket and damages shears by 1.
            empty.setItem(new ItemStack(Items.DIAMOND), false);
            interactPacket(sp, empty, InteractionHand.MAIN_HAND, true);
            c.assertTrue(empty.isInvisible(), "Frame is now invisible");
            c.assertTrue(DisplayCraft.isManagedHidden(empty), "DisplayCraft hidden tag recorded");
            c.assertValueEqual(empty.getRotation(), 0, "Sneak-Shears did not rotate framed item");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 1, "Shears took 1 durability");

            // Real ItemFrame.hurtServer pops the diamond AND mixin auto-restores visibility; snapshot existing UUIDs and count exact dropped quantity!
            AABB dropBox = empty.getBoundingBox().inflate(2.0);
            Set<UUID> existingDrops = new HashSet<>();
            c.getLevel().getEntitiesOfClass(ItemEntity.class, dropBox).forEach(e -> existingDrops.add(e.getUUID()));
            c.assertTrue(empty.hurtServer(c.getLevel(), c.getLevel().damageSources().generic(), 1.0F),
                "Unwaxed invisible frame accepts damage");
            List<ItemEntity> newDrops = s.collectNewDrops(dropBox, existingDrops);
            c.assertTrue(empty.getItem().isEmpty(), "Item popped from invisible frame");
            c.assertFalse(empty.isInvisible(), "Empty-frame mixin invariant automatically restored visibility");
            c.assertFalse(DisplayCraft.isManagedHidden(empty), "Hidden tag cleared when frame emptied");
            int droppedDiamonds = newDrops.stream()
                .filter(e -> e.getItem().is(Items.DIAMOND))
                .mapToInt(e -> e.getItem().getCount())
                .sum();
            c.assertValueEqual(droppedDiamonds, 1, "Exactly one diamond item dropped cleanly");
            newDrops.forEach(Entity::discard);

            // Managed empty invisible frame refuses Spectator and Shears interactions with zero state/tag/durability mutation.
            empty.addTag(DisplayCraft.HIDDEN_TAG);
            empty.setInvisible(true);
            sp.setGameMode(GameType.SPECTATOR);
            c.assertValueEqual(useEntity(sp, empty, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Spectator interaction passes through empty managed invisible frame");
            c.assertTrue(empty.isInvisible(), "Spectator interaction preserves Invisible on empty managed frame");
            c.assertTrue(DisplayCraft.isManagedHidden(empty), "Spectator interaction preserves HIDDEN_TAG on empty managed frame");
            sp.setGameMode(GameType.SURVIVAL);
            int shearsBeforeEmptyRefusal = sp.getMainHandItem().getDamageValue();
            c.assertValueEqual(useEntity(sp, empty, InteractionHand.MAIN_HAND), InteractionResult.FAIL,
                "Empty invisible frame refuses Shears toggle");
            c.assertTrue(empty.isInvisible(), "Refused Sneak-Shears preserves Invisible on empty managed frame");
            c.assertTrue(DisplayCraft.isManagedHidden(empty), "Refused Sneak-Shears preserves HIDDEN_TAG on empty managed frame");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), shearsBeforeEmptyRefusal,
                "Empty invisible frame refusal spends zero durability");
            empty.setInvisible(false);
            empty.removeTag(DisplayCraft.HIDDEN_TAG);

            // P2-01 fresh-instance entity-data / world-load round-trip:
            // 1) Populated managed frame (hidden + waxed) preserves visibility + tags across fresh deserialization.
            // 2) Stripping Item while leaving Invisible:1b reconciles cleanly AFTER readAdditionalSaveData completes.
            empty.setItem(new ItemStack(Items.DIAMOND), false);
            interactPacket(sp, empty, InteractionHand.MAIN_HAND, true);
            c.assertTrue(empty.isInvisible() && DisplayCraft.isManagedHidden(empty), "Regular frame re-hidden");
            empty.addTag(DisplayCraft.WAXED_TAG);
            ItemFrame freshPopulated = s.reloadIntoFreshFrame(empty, tag -> {});
            c.assertTrue(freshPopulated.getItem().is(Items.DIAMOND) && freshPopulated.isInvisible()
                    && DisplayCraft.isManagedHidden(freshPopulated) && DisplayCraft.isWaxed(freshPopulated),
                "Fresh deserialized populated managed frame preserves Item, Invisible, HIDDEN_TAG, and WAXED_TAG");
            empty.removeTag(DisplayCraft.WAXED_TAG);
            ItemFrame freshEmptyRegular = s.reloadIntoFreshFrame(freshPopulated, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
            });
            c.assertTrue(freshEmptyRegular.getItem().isEmpty(), "Reloaded fresh regular frame is empty");
            c.assertFalse(freshEmptyRegular.isInvisible(), "Reloaded fresh empty managed regular frame reconciled to visible");
            c.assertFalse(DisplayCraft.isManagedHidden(freshEmptyRegular), "Reloaded fresh empty managed regular frame cleared hidden tag");

            // GlowItemFrame shares visibility toggle + fresh-instance NBT load reconciliation (both hidden and waxed tags).
            ItemFrame glow = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(3, 3, 4)), Direction.NORTH,
                new ItemStack(Items.EMERALD), true);
            interactPacket(sp, glow, InteractionHand.MAIN_HAND, true);
            c.assertTrue(glow.isInvisible() && DisplayCraft.isManagedHidden(glow), "Glow frame is invisible");
            glow.addTag(DisplayCraft.WAXED_TAG);
            ItemFrame freshGlow = s.reloadIntoFreshFrame(glow, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
            });
            c.assertTrue(freshGlow.getItem().isEmpty(), "Reloaded fresh glow frame is empty");
            c.assertFalse(freshGlow.isInvisible(), "Reloaded fresh empty managed glow frame reconciled to visible");
            c.assertFalse(DisplayCraft.isWaxed(freshGlow), "Reloaded fresh empty managed glow frame cleared wax tag");
            c.assertFalse(DisplayCraft.isManagedHidden(freshGlow), "Reloaded fresh empty managed glow frame cleared hidden tag");

            // Empty Fixed:1b fresh frame preserves Invisible:1b and WAXED_TAG across readAdditionalSaveData (fixed loads after setItem!).
            ItemFrame fixedReload = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(4, 3, 4)), Direction.NORTH,
                ItemStack.EMPTY, false);
            fixedReload.addTag(DisplayCraft.WAXED_TAG);
            ItemFrame freshFixed = s.reloadIntoFreshFrame(fixedReload, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
                tag.putBoolean("Fixed", true);
            });
            c.assertTrue(freshFixed.isInvisible(), "Fresh empty Fixed:1b frame preserves Invisible across load");
            c.assertTrue(DisplayCraft.isWaxed(freshFixed), "Fresh empty Fixed:1b frame preserves tag across load");

            // Unmanaged map-authored invisible frames (no DisplayCraft tag) are preserved across ALL paths: load, live pop, Shears, Honeycomb, /display invisible, and /display wax!
            ItemFrame mapAuthored = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(5, 3, 4)), Direction.NORTH,
                new ItemStack(Items.APPLE), false);
            ItemFrame freshMapLoaded = s.reloadIntoFreshFrame(mapAuthored, tag -> {
                tag.putBoolean("Invisible", true);
                tag.putBoolean("Fixed", false);
            });
            c.assertTrue(freshMapLoaded.isInvisible(), "Map-authored invisible frame preserved across load");
            int shearsBeforeMap = sp.getMainHandItem().getDamageValue();
            c.assertValueEqual(useEntity(sp, freshMapLoaded, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Sneak-Shears yields on unmanaged map-authored invisible frame");
            c.assertTrue(freshMapLoaded.isInvisible(), "Map-authored invisible frame untouched by sneak-Shears");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), shearsBeforeMap,
                "Refusing map-authored frame spends zero durability");
            aimAt(joined, freshMapLoaded.getBoundingBox().getCenter());
            c.assertValueEqual(run(joined, "display invisible").code(), 0,
                "/display invisible refuses unmanaged map-authored invisible frame");
            c.assertTrue(freshMapLoaded.isInvisible(), "Map-authored invisible frame untouched by /display invisible");
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.HONEYCOMB, 2));
            c.assertValueEqual(useEntity(sp, freshMapLoaded, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Sneak-Honeycomb yields on unmanaged map-authored invisible frame");
            c.assertFalse(DisplayCraft.isWaxed(freshMapLoaded), "Map-authored invisible frame not waxed by useEntity");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 2, "Zero honeycomb consumed by useEntity");
            interactPacket(sp, freshMapLoaded, InteractionHand.MAIN_HAND, true);
            c.assertFalse(DisplayCraft.isWaxed(freshMapLoaded), "Map-authored invisible frame not waxed by packet");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 2, "Zero honeycomb consumed by packet");
            c.assertValueEqual(run(joined, "display wax").code(), 0,
                "/display wax refuses unmanaged map-authored invisible frame");
            c.assertFalse(DisplayCraft.isWaxed(freshMapLoaded), "Map-authored invisible frame not waxed by /display wax");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 2, "Zero honeycomb consumed by /display wax");
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            AABB mapDropBox = freshMapLoaded.getBoundingBox().inflate(2.0);
            Set<UUID> beforeMapDrops = new HashSet<>();
            c.getLevel().getEntitiesOfClass(ItemEntity.class, mapDropBox).forEach(e -> beforeMapDrops.add(e.getUUID()));
            c.assertTrue(freshMapLoaded.hurtServer(c.getLevel(), c.getLevel().damageSources().generic(), 1.0F),
                "Map-authored invisible frame accepts live damage");
            s.collectNewDrops(mapDropBox, beforeMapDrops).forEach(Entity::discard);
            c.assertTrue(freshMapLoaded.getItem().isEmpty(), "Map-authored frame item popped");
            c.assertTrue(freshMapLoaded.isInvisible(), "Map-authored invisible frame stays invisible after live item removal");
            // Also verify empty map-authored invisible frame stays invisible across fresh reload.
            ItemFrame freshMapEmpty = s.reloadIntoFreshFrame(freshMapLoaded, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
                tag.putBoolean("Fixed", false);
            });
            c.assertTrue(freshMapEmpty.isInvisible(), "Fresh empty map-authored invisible frame preserved across load");

            // Bedrock/Geyser player cannot hide visible Item Frame via sneak-Shears or /display invisible (zero durability loss).
            ItemFrame bedrockFrame = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(1, 3, 4)), Direction.NORTH,
                new ItemStack(Items.GOLD_INGOT), false);
            int shearsBeforeBedrock = sp.getMainHandItem().getDamageValue();
            try (var ignored = new BedrockViewer(sp)) {
                c.assertTrue(CrossplaySupport.bedrock(sp), "Synthetic Bedrock viewer active");
                c.assertValueEqual(useEntity(sp, bedrockFrame, InteractionHand.MAIN_HAND), InteractionResult.FAIL,
                    "Bedrock sneak-Shears refused cleanly");
                c.assertFalse(bedrockFrame.isInvisible(), "Bedrock frame remained visible");
                c.assertValueEqual(sp.getMainHandItem().getDamageValue(), shearsBeforeBedrock,
                    "Bedrock refusal spends zero durability");
                aimAt(joined, bedrockFrame.getBoundingBox().getCenter());
                sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                var bedrockCmd = run(joined, "display invisible");
                c.assertTrue(bedrockCmd.code() == 0 && bedrockCmd.chat().contains("Java-only"),
                    "Bedrock /display invisible reports Java-only immediately even without shears: " + bedrockCmd.chat());
            }

            // Real Creative realm check (switches into convergence:creative properly!).
            s.enterCreativeRealm(sp, () -> {
                c.assertValueEqual(GameModes.of(sp.level()), GameModes.Mode.CREATIVE, "Player entered Creative world");
                BlockPos creativeFramePos = sp.blockPosition().offset(0, 1, 2);
                ItemFrame creativeFrame = s.spawnFrame(sp.level(), creativeFramePos, Direction.NORTH,
                    new ItemStack(Items.GOLD_INGOT), false);
                creativeFrame.addTag(DisplayCraft.HIDDEN_TAG);
                creativeFrame.setInvisible(true);
                sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
                interactPacket(sp, creativeFrame, InteractionHand.MAIN_HAND, true);
                c.assertFalse(creativeFrame.isInvisible(), "Managed frame visible again via packet in Creative world");
                c.assertFalse(DisplayCraft.isManagedHidden(creativeFrame), "Hidden tag cleared in Creative world");
                c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 0, "Creative toggle spends zero durability");
                s.succeed();
            });
        })));
    }

    @GameTest(maxTicks = 1200)
    public void itemFrameWaxProtectionAndAxeUnwax(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("dc-wax", 2);
            ServerPlayer sp = joined.player;
            sp.setGameMode(GameType.SURVIVAL);
            GameModes.state(sp).putString("active", GameModes.Mode.SURVIVAL.name());

            ItemFrame frame = s.spawnFrame(2, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            BlockPos supportPos = frame.blockPosition().relative(frame.getDirection().getOpposite());
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.HONEYCOMB, 3));
            sp.setShiftKeyDown(true);

            // Empty frame refuses wax without consuming honeycomb.
            c.assertValueEqual(useEntity(sp, frame, InteractionHand.MAIN_HAND), InteractionResult.FAIL,
                "Empty frame refuses waxing");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 3, "No honeycomb consumed on refusal");

            frame.setItem(new ItemStack(Items.EMERALD), false);
            interactPacket(sp, frame, InteractionHand.MAIN_HAND, true);
            c.assertTrue(DisplayCraft.isWaxed(frame), "Frame has waxed tag via connected packet");
            c.assertValueEqual(frame.getRotation(), 0, "Sneak-Honeycomb did not rotate item");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 2, "Exactly 1 honeycomb consumed");

            // Waxed frame blocks packet clicks, off-hand, attack callback, hurtServer (arrow/trident/explosion), move, push, missing-support survives, and support break!
            interactPacket(sp, frame, InteractionHand.MAIN_HAND, false);
            c.assertValueEqual(frame.getRotation(), 0, "Waxed frame blocks main-hand packet rotation");
            interactPacket(sp, frame, InteractionHand.OFF_HAND, false);
            c.assertValueEqual(frame.getRotation(), 0, "Waxed frame blocks off-hand packet interaction");
            c.assertValueEqual(attackEntity(sp, frame, InteractionHand.MAIN_HAND), InteractionResult.FAIL,
                "Waxed frame blocks left-click attack");
            Arrow testArrow = new Arrow(c.getLevel(), sp, new ItemStack(Items.ARROW), null);
            c.assertFalse(frame.hurtServer(c.getLevel(), c.getLevel().damageSources().arrow(testArrow, sp), 10.0F),
                "Waxed frame blocks real arrow projectile damage");
            c.assertFalse(frame.hurtServer(c.getLevel(), c.getLevel().damageSources().trident(testArrow, sp), 10.0F),
                "Waxed frame blocks trident/thrown spear damage");
            c.assertFalse(frame.hurtServer(c.getLevel(), c.getLevel().damageSources().explosion(null, null), 20.0F),
                "Waxed frame blocks explosion damage");
            Vec3 beforePos = frame.position();
            frame.move(MoverType.PISTON, new Vec3(0, 1, 0));
            c.assertValueEqual(frame.position(), beforePos, "Waxed frame ignores piston move");
            frame.push(1.0, 0.5, -1.0);
            c.assertValueEqual(frame.getDeltaMovement(), Vec3.ZERO, "Waxed frame ignores push(DDD)");
            c.assertValueEqual(frame.position(), beforePos, "Waxed frame position unchanged after push");
            // Remove support block completely to prove survives() mixin (vanilla would return false!).
            s.setInLevel(c.getLevel(), supportPos, Blocks.AIR.defaultBlockState());
            c.assertTrue(frame.survives(), "Waxed frame survives() == true even with support block removed");
            s.setInLevel(c.getLevel(), supportPos, Blocks.STONE.defaultBlockState());
            c.assertTrue(frame.getItem().is(Items.EMERALD), "Waxed frame kept its Emerald");
            // Verify real ServerPlayerGameMode.destroyBlock is blocked while waxed frame is attached.
            c.assertFalse(sp.gameMode.destroyBlock(supportPos),
                "Real gameMode.destroyBlock on support block is blocked while waxed frame is attached");
            c.assertTrue(c.getLevel().getBlockState(supportPos).is(Blocks.STONE),
                "Support block remained intact after blocked destroyBlock");

            // External-tag precedence: adding a foreign tag yields DisplayCraft control cleanly; removing it restores enforcement.
            frame.addTag("convergence_friend");
            c.assertFalse(DisplayCraft.isWaxProtected(frame), "Foreign tag takes precedence over wax lock");
            c.assertValueEqual(useEntity(sp, frame, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Foreign-tagged frame passes through DisplayCraft");
            aimAt(joined, frame.getBoundingBox().getCenter());
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            c.assertValueEqual(run(joined, "display unwax").code(), 0,
                "/display unwax yields to foreign-tagged frame");
            frame.removeTag("convergence_friend");
            c.assertTrue(DisplayCraft.isWaxProtected(frame), "Removing foreign tag restores wax lock");

            // DamageTypeTags.BYPASSES_INVULNERABILITY (e.g., /kill genericKill) still bypasses wax as documented; clean up spawned drop.
            ItemFrame killableWax = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(4, 3, 4)), Direction.NORTH,
                new ItemStack(Items.IRON_INGOT), false);
            killableWax.addTag(DisplayCraft.WAXED_TAG);
            AABB killDropBox = killableWax.getBoundingBox().inflate(2.0);
            Set<UUID> beforeKillDrops = new HashSet<>();
            c.getLevel().getEntitiesOfClass(ItemEntity.class, killDropBox).forEach(e -> beforeKillDrops.add(e.getUUID()));
            var killSrc = c.getLevel().damageSources().genericKill();
            c.assertFalse(DisplayCraft.shouldBlockFrameDamage(killableWax, killSrc),
                "BYPASSES_INVULNERABILITY is exempted from wax protection");
            c.assertTrue(killableWax.hurtServer(c.getLevel(), killSrc, 100.0F),
                "genericKill still applies through wax");
            s.collectNewDrops(killDropBox, beforeKillDrops).forEach(Entity::discard);

            // Stale wax after external ownership ends: emptying a foreign-tagged waxed frame and removing the foreign tag
            // must not charge /display unwax durability or reactivate wax on direct setItem() refill without any interaction.
            ItemFrame staleWaxFrame = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(5, 3, 4)), Direction.NORTH,
                new ItemStack(Items.GOLD_INGOT), false);
            staleWaxFrame.addTag(DisplayCraft.WAXED_TAG);
            staleWaxFrame.addTag("convergence_friend");
            staleWaxFrame.setItem(ItemStack.EMPTY, false);
            staleWaxFrame.removeTag("convergence_friend");
            c.assertFalse(DisplayCraft.isWaxProtected(staleWaxFrame),
                "Empty frame after external ownership ends is not wax-locked");
            sp.setGameMode(GameType.SPECTATOR);
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            c.assertValueEqual(useEntity(sp, staleWaxFrame, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Spectator interaction passes through empty stale-waxed frame");
            c.assertTrue(DisplayCraft.isWaxed(staleWaxFrame),
                "Spectator interaction does not mutate stale WAXED_TAG");
            sp.setGameMode(GameType.SURVIVAL);
            aimAt(joined, staleWaxFrame.getBoundingBox().getCenter());
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            int axeBeforeStaleUnwax = sp.getMainHandItem().getDamageValue();
            c.assertValueEqual(run(joined, "display unwax").code(), 0,
                "/display unwax refuses empty stale-waxed frame");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), axeBeforeStaleUnwax,
                "Refused /display unwax on empty stale-waxed frame spends zero Axe durability");
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.HONEYCOMB, 1));
            c.assertValueEqual(run(joined, "display wax").code(), 0,
                "/display wax refuses empty stale-waxed frame");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1,
                "Refused /display wax on empty stale-waxed frame consumes zero Honeycomb");
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            staleWaxFrame.setItem(new ItemStack(Items.GOLD_INGOT), false);
            c.assertFalse(DisplayCraft.isWaxed(staleWaxFrame),
                "Direct setItem() refill clears stale WAXED_TAG without intervening interaction");
            c.assertFalse(DisplayCraft.isWaxProtected(staleWaxFrame),
                "Direct setItem() refill after external ownership ends does not silently re-wax");

            // Empty invariant also clears stale wax if an item is removed externally (e.g. /item).
            ItemFrame glowWax = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(3, 3, 4)), Direction.NORTH,
                new ItemStack(Items.DIAMOND), true);
            glowWax.addTag(DisplayCraft.WAXED_TAG);
            glowWax.setItem(ItemStack.EMPTY, false);
            c.assertFalse(DisplayCraft.isWaxed(glowWax), "External item clear removes wax tag automatically");

            // Sneak-use Axe via connected packet unwaxes cleanly and spends 1 durability.
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            interactPacket(sp, frame, InteractionHand.MAIN_HAND, true);
            c.assertFalse(DisplayCraft.isWaxed(frame), "Wax tag removed via connected packet");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 1, "Axe took 1 durability");
            // Prove vanilla survives() returns false once unwaxed and support is removed.
            s.setInLevel(c.getLevel(), supportPos, Blocks.AIR.defaultBlockState());
            c.assertFalse(frame.survives(), "Unwaxed frame returns survives() == false without support block");
            s.setInLevel(c.getLevel(), supportPos, Blocks.STONE.defaultBlockState());
            c.assertTrue(PlayerBlockBreakEvents.BEFORE.invoker().beforeBlockBreak(
                    c.getLevel(), sp, supportPos, c.getLevel().getBlockState(supportPos), null),
                "Support block break allowed again once unwaxed");

            // Real Creative realm: /display wax & /display unwax work free without honeycomb/axe.
            s.enterCreativeRealm(sp, () -> {
                c.assertValueEqual(GameModes.of(sp.level()), GameModes.Mode.CREATIVE, "Player entered Creative world");
                BlockPos creativeFramePos = sp.blockPosition().offset(0, 1, 2);
                ItemFrame creativeFrame = s.spawnFrame(sp.level(), creativeFramePos, Direction.NORTH,
                    new ItemStack(Items.EMERALD), false);
                sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                aimAt(joined, creativeFrame.getBoundingBox().getCenter());
                c.assertValueEqual(run(joined, "display wax").code(), 1, "Creative /display wax succeeds without honeycomb");
                c.assertTrue(DisplayCraft.isWaxed(creativeFrame), "Frame waxed via command");
                c.assertValueEqual(run(joined, "display unwax").code(), 1, "Creative /display unwax succeeds without axe");
                c.assertFalse(DisplayCraft.isWaxed(creativeFrame), "Frame unwaxed via command");
                s.succeed();
            });
        })));
    }

    @GameTest(maxTicks = 1200)
    public void armorStandArmsBasePlateAndAllPoses(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("dc-stand", 2);
            ServerPlayer sp = joined.player;
            sp.setGameMode(GameType.SURVIVAL);
            GameModes.state(sp).putString("active", GameModes.Mode.SURVIVAL.name());

            ArmorStand stand = s.spawnStand(2, 2, 4);
            stand.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
            stand.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
            stand.setItemSlot(EquipmentSlot.LEGS, new ItemStack(Items.IRON_LEGGINGS));
            stand.setItemSlot(EquipmentSlot.FEET, new ItemStack(Items.IRON_BOOTS));
            c.assertFalse(stand.showArms(), "New armor stand starts without arms");
            c.assertTrue(stand.showBasePlate(), "New armor stand starts with base plate");

            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK, 2));
            interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
            c.assertTrue(stand.showArms(), "Stand now has arms via connected packet");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1, "1 stick consumed");
            interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1, "No extra stick consumed when arms already enabled");

            stand.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE_SWORD));
            stand.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));

            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
            c.assertFalse(stand.showBasePlate(), "Base plate hidden via connected packet");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 1, "Shears took 1 durability");
            interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
            c.assertTrue(stand.showBasePlate(), "Base plate restored via connected packet");

            // Cycle through ALL 9 poses via connected packet against an independent 9-name contract + wraparound.
            List<String> expectedPoseOrder = List.of(
                "attention", "salute", "wave", "point", "hero", "guard", "celebrate", "sit", "default");
            c.assertValueEqual(expectedPoseOrder.size(), 9, "Independent 9-pose contract");
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            for (int i = 0; i < expectedPoseOrder.size(); i++) {
                String expectedName = expectedPoseOrder.get(i);
                DisplayCraft.StandPose expected = DisplayCraft.StandPose.byName(expectedName);
                c.assertTrue(expected != null, "Pose exists for " + expectedName);
                interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
                c.assertValueEqual(DisplayCraft.StandPose.current(stand), expected, "Tag matches " + expectedName);
                c.assertValueEqual(stand.getArmorStandPose(), expected.pose, "Actual pose rotations match " + expectedName);
            }

            aimAt(joined, stand.getBoundingBox().getCenter());
            c.assertValueEqual(run(joined, "display pose wave").code(), 1, "/display pose wave succeeds");
            c.assertValueEqual(stand.getArmorStandPose(), DisplayCraft.StandPose.WAVE.pose, "Wave pose applied");
            var rList = run(joined, "display pose list");
            for (String poseName : expectedPoseOrder) {
                c.assertTrue(rList.code() == 1 && rList.chat().contains(poseName),
                    "/display pose list includes " + poseName + ": " + rList.chat());
            }

            // 1.5-block counter (STONE at y=2 + bottom OAK_SLAB at y=3, collider y in [base+1.0, base+1.5])
            // tests both headTarget (standing) and crownTarget (crouching eyeH=1.27) fallbacks, plus a 2-block wall control.
            // (A single OAK_FENCE at y=2 protrudes into y=3 AIR, which Minecraft's BlockGetter.clip does not visit.)
            s.set(2, 2, 3, Blocks.STONE.defaultBlockState());
            s.set(2, 3, 3, Blocks.OAK_SLAB.defaultBlockState());
            Vec3 origStandPlayerPos = sp.position();
            AABB standBox = stand.getBoundingBox();
            Vec3 headAim = new Vec3(standBox.getCenter().x, standBox.minY + (standBox.maxY - standBox.minY) * 0.85, standBox.getCenter().z);
            Vec3 crownAim = new Vec3(standBox.getCenter().x, standBox.maxY - 0.05, standBox.getCenter().z);
            // Standing at dz=2.0: center blocked by slab (y~9.46 < 9.5), head clears slab (y~9.635 > 9.5).
            sp.setPose(Pose.STANDING);
            sp.refreshDimensions();
            c.assertFalse(DisplayCraft.hasLineOfSightPoint(sp, standBox.getCenter()),
                "1.5-block counter blocks standing player's LOS to ArmorStand center");
            c.assertTrue(DisplayCraft.targetAllowed(sp, stand),
                "Direct targetAllowed() succeeds standing over 1.5-block counter via head fallback");
            // Crouching (eyeH=1.27) 1.5 blocks back from counter (dz=3.0): center AND head blocked, crown clears!
            sp.setPos(origStandPlayerPos.x, origStandPlayerPos.y, origStandPlayerPos.z - 1.0);
            sp.setShiftKeyDown(true);
            sp.setPose(Pose.CROUCHING);
            sp.refreshDimensions();
            c.assertFalse(DisplayCraft.hasLineOfSightPoint(sp, standBox.getCenter()),
                "1.5-block counter blocks crouching player's LOS to ArmorStand center");
            c.assertFalse(DisplayCraft.hasLineOfSightPoint(sp, headAim),
                "1.5-block counter blocks crouching player's LOS to ArmorStand headTarget");
            c.assertTrue(DisplayCraft.targetAllowed(sp, stand),
                "Direct targetAllowed() succeeds crouching over 1.5-block counter via crown fallback");
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            DisplayCraft.StandPose poseBeforeCounterClick = DisplayCraft.StandPose.current(stand);
            aimAt(joined, crownAim);
            interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
            c.assertTrue(DisplayCraft.StandPose.current(stand) != poseBeforeCounterClick,
                "Connected sneak-use packet cycled ArmorStand pose over 1.5-block counter");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ArmorStand.class), stand,
                "Aiming at ArmorStand crown over 1.5-block counter acquires the stand");
            c.assertValueEqual(run(joined, "display pose hero").code(), 1,
                "/display pose hero succeeds over 1.5-block counter");
            c.assertValueEqual(stand.getArmorStandPose(), DisplayCraft.StandPose.HERO.pose,
                "Hero pose applied over 1.5-block counter");
            // Negative control: upgrading slab to a full 2-block STONE wall blocks head, crown, targetAllowed, and raycastTarget.
            s.set(2, 3, 3, Blocks.STONE.defaultBlockState());
            c.assertFalse(DisplayCraft.targetAllowed(sp, stand),
                "2-block solid wall blocks direct targetAllowed() on ArmorStand");
            c.assertTrue(DisplayCraft.raycastTarget(sp, ArmorStand.class) == null,
                "2-block solid wall blocks raycastTarget() on ArmorStand");
            // Independent raycastTarget fallback test: straddle stand across x = pillar+1 so pillar blocks all 3 center sightlines
            // (targetAllowed == false) while an aimed ray still reaches the exposed right edge (raycastTarget == stand).
            Vec3 origStandPos = stand.position();
            BlockPos pillarPos = c.absolutePos(new BlockPos(2, 2, 3));
            stand.setPos(pillarPos.getX() + 1.0, origStandPos.y, origStandPos.z);
            sp.setPos(pillarPos.getX() + 0.95, origStandPlayerPos.y, pillarPos.getZ() - 1.0);
            sp.setPose(Pose.STANDING);
            sp.refreshDimensions();
            sp.setShiftKeyDown(true);
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            AABB edgeBox = stand.getBoundingBox();
            c.assertFalse(DisplayCraft.targetAllowed(sp, stand),
                "Pillar blocks all three center sightlines (targetAllowed false)");
            Vec3 exposedEdgeAim = new Vec3(pillarPos.getX() + 1.20, edgeBox.getCenter().y, edgeBox.getCenter().z);
            aimAt(joined, exposedEdgeAim);
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ArmorStand.class), stand,
                "Exposed stand edge clears pillar in raycastTarget()");
            DisplayCraft.StandPose poseBeforeEdgeClick = DisplayCraft.StandPose.current(stand);
            interactPacket(sp, stand, InteractionHand.MAIN_HAND, true);
            c.assertTrue(DisplayCraft.StandPose.current(stand) != poseBeforeEdgeClick,
                "Connected sneak-use packet cycled pose via raycastTarget fallback when targetAllowed was false");
            Vec3 occludedEdgeAim = new Vec3(pillarPos.getX() + 0.80, edgeBox.getCenter().y, edgeBox.getCenter().z);
            aimAt(joined, occludedEdgeAim);
            c.assertTrue(DisplayCraft.raycastTarget(sp, ArmorStand.class) == null,
                "Occluded stand edge is rejected by raycastTarget()");
            DisplayCraft.StandPose poseBeforeOccludedClick = DisplayCraft.StandPose.current(stand);
            c.assertValueEqual(useEntity(sp, stand, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                "Occluded sneak-use yields PASS through DisplayCraft");
            c.assertValueEqual(DisplayCraft.StandPose.current(stand), poseBeforeOccludedClick,
                "Occluded sneak-use leaves ArmorStand pose unchanged");
            stand.setPos(origStandPos.x, origStandPos.y, origStandPos.z);
            sp.setPos(origStandPlayerPos.x, origStandPlayerPos.y, origStandPlayerPos.z);
            sp.setPose(Pose.STANDING);
            sp.refreshDimensions();
            sp.setShiftKeyDown(false);
            s.set(2, 2, 3, Blocks.AIR.defaultBlockState());
            s.set(2, 3, 3, Blocks.AIR.defaultBlockState());

            // Verify all 6 equipment slots preserved untouched.
            c.assertTrue(stand.getItemBySlot(EquipmentSlot.HEAD).is(Items.DIAMOND_HELMET)
                    && stand.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE)
                    && stand.getItemBySlot(EquipmentSlot.LEGS).is(Items.IRON_LEGGINGS)
                    && stand.getItemBySlot(EquipmentSlot.FEET).is(Items.IRON_BOOTS)
                    && stand.getItemBySlot(EquipmentSlot.MAINHAND).is(Items.STONE_SWORD)
                    && stand.getItemBySlot(EquipmentSlot.OFFHAND).is(Items.SHIELD),
                "All 6 armor stand equipment slots preserved untouched");
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void protectedEntitiesAndSpatialModeGuards(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("dc-guard", 2);
            ServerPlayer sp = joined.player;
            sp.setGameMode(GameType.SURVIVAL);
            GameModes.state(sp).putString("active", GameModes.Mode.SURVIVAL.name());

            ArmorStand foreignStand = s.spawnStand(0, 2, 4);
            foreignStand.addTag("convergence_friend");
            ArmorStand invulnStand = s.spawnStand(4, 2, 4);
            invulnStand.setPermanentlyInvulnerable(true);
            ArmorStand invisStand = s.spawnStand(5, 2, 4);
            invisStand.setInvisible(true);
            ArmorStand disabledStand = s.spawnStand(1, 2, 4);
            Vec3 disabledPos = disabledStand.position();
            reloadWithTag(disabledStand, tag -> tag.putInt("DisabledSlots", 2039583));
            c.assertTrue(disabledStand.position().distanceTo(disabledPos) < 1.0E-4,
                "DisabledSlots fixture retained its arena position");
            c.assertTrue(DisplayCraft.targetAllowed(sp, disabledStand),
                "DisabledSlots fixture remains reachable and unobstructed");
            ArmorStand markerStand = s.spawnStand(3, 2, 4);
            Vec3 markerPos = markerStand.position();
            reloadWithTag(markerStand, tag -> tag.putBoolean("Marker", true));
            c.assertTrue(markerStand.position().distanceTo(markerPos) < 1.0E-4,
                "Marker fixture retained its arena position");
            c.assertTrue(DisplayCraft.targetAllowed(sp, markerStand),
                "Marker fixture remains reachable and unobstructed");

            ItemFrame foreignFrame = s.spawnFrame(0, 3, 4, Direction.NORTH, new ItemStack(Items.GOLD_INGOT));
            foreignFrame.addTag("convergence_friend");
            ItemFrame customFrame = s.spawnFrame(4, 3, 4, Direction.NORTH,
                new ItemStack(Convergence.ITEMS.get("convergence:mace")));
            ItemFrame navFrame = s.spawnFrame(5, 3, 4, Direction.NORTH, ServerMenu.navigator(sp));
            ItemFrame pickerFrame = s.spawnFrame(5, 4, 4, Direction.NORTH, CreativeGearPicker.picker());
            ItemStack customDataPaper = new ItemStack(Items.PAPER);
            CompoundTag customPayload = new CompoundTag();
            customPayload.putString("star_print", "synthetic");
            customDataPaper.set(DataComponents.CUSTOM_DATA, CustomData.of(customPayload));
            ItemFrame customDataFrame = s.spawnFrame(1, 3, 4, Direction.NORTH, customDataPaper);
            ItemFrame invulnFrame = s.spawnFrame(3, 3, 4, Direction.NORTH, new ItemStack(Items.IRON_INGOT));
            invulnFrame.setPermanentlyInvulnerable(true);
            ItemFrame fixedFrame = s.spawnFrame(3, 4, 4, Direction.NORTH, new ItemStack(Items.COPPER_INGOT));
            Vec3 fixedPos = fixedFrame.position();
            reloadWithTag(fixedFrame, tag -> tag.putBoolean("Fixed", true));
            c.assertTrue(fixedFrame.position().distanceTo(fixedPos) < 1.0E-4,
                "Fixed frame fixture retained its arena position");
            c.assertTrue(fixedFrame.getItem().is(Items.COPPER_INGOT),
                "Fixed frame fixture retained its framed item");
            c.assertTrue(DisplayCraft.targetAllowed(sp, fixedFrame),
                "Fixed frame fixture remains reachable and unobstructed");

            sp.setShiftKeyDown(true);
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK, 2));
            for (ArmorStand guarded : List.of(foreignStand, invulnStand, invisStand, disabledStand, markerStand)) {
                c.assertValueEqual(useEntity(sp, guarded, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                    "Protected stand refused");
                c.assertFalse(guarded.showArms(), "Protected stand gained no arms");
            }

            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.HONEYCOMB, 2));
            for (ItemFrame guarded : List.of(foreignFrame, customFrame, navFrame, pickerFrame, customDataFrame, invulnFrame, fixedFrame)) {
                c.assertValueEqual(useEntity(sp, guarded, InteractionHand.MAIN_HAND), InteractionResult.PASS,
                    "Protected frame refused");
                c.assertFalse(DisplayCraft.isWaxed(guarded), "Protected frame not waxed");
            }

            // Dedicated unobstructed lane (x=2) with positive baseline BEFORE testing wall & world border!
            ItemFrame editable = s.spawnFrame(2, 3, 4, Direction.NORTH, new ItemStack(Items.APPLE));
            aimAt(joined, editable.getBoundingBox().getCenter());
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            c.assertValueEqual(run(joined, "display invisible").code(), 1, "Baseline /display invisible succeeds");
            c.assertTrue(editable.isInvisible(), "Baseline hid frame");
            c.assertValueEqual(run(joined, "display invisible").code(), 1, "Baseline restores visible");
            c.assertFalse(editable.isInvisible(), "Baseline restored frame");
            int dmgBeforeGuard = sp.getMainHandItem().getDamageValue();

            // Mode, transfer, Spectator silence, and open-screen guards.
            sp.setGameMode(GameType.ADVENTURE);
            var advRes = run(joined, "display help");
            c.assertTrue(advRes.code() == 0 && !advRes.chat().isEmpty() && !advRes.actionBar().isEmpty(),
                "Adventure mode refused with dual chat+overlay feedback");
            sp.setGameMode(GameType.SPECTATOR);
            var specRes = run(joined, "display invisible");
            c.assertTrue(specRes.code() == 0 && specRes.chat().isEmpty() && specRes.actionBar().isEmpty(),
                "Spectator command is completely silent");
            sp.setGameMode(GameType.SURVIVAL);

            GameModes.OPERATOR_TRANSFERS.put(sp.getUUID(),
                new GameModes.OperatorTransfer(GameModes.Mode.SURVIVAL, new CompoundTag()));
            try {
                c.assertValueEqual(run(joined, "display help").code(), 0, "OPERATOR_TRANSFERS refused");
            } finally {
                GameModes.OPERATOR_TRANSFERS.remove(sp.getUUID());
            }

            String prevMode = GameModes.state(sp).getStringOr("active", "SURVIVAL");
            GameModes.state(sp).putString("active", "CREATIVE");
            try {
                c.assertValueEqual(run(joined, "display help").code(), 0, "Mode/dimension mismatch refused");
            } finally {
                GameModes.state(sp).putString("active", prevMode);
            }

            sp.openMenu(new SimpleMenuProvider(
                (syncId, inv, pl) -> ChestMenu.threeRows(syncId, inv, new SimpleContainer(27)),
                Component.literal("Guard Menu")));
            try {
                c.assertValueEqual(run(joined, "display invisible").code(), 0, "Open menu blocks mutating command");
                c.assertFalse(editable.isInvisible(), "Frame unchanged while menu open");
            } finally {
                sp.closeContainer();
            }

            // Wall occlusion (clean lane) blocks, leaving state and durability unchanged; removing wall succeeds again.
            s.set(2, 3, 3, Blocks.STONE.defaultBlockState());
            c.assertValueEqual(run(joined, "display invisible").code(), 0, "Wall blocks raycast to Item Frame");
            c.assertFalse(editable.isInvisible(), "Wall-occluded frame untouched");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), dmgBeforeGuard, "No durability spent on wall refusal");
            s.set(2, 3, 3, Blocks.AIR.defaultBlockState());

            // World border (clean lane) blocks independently.
            var border = c.getLevel().getWorldBorder();
            double oldX = border.getCenterX();
            double oldZ = border.getCenterZ();
            double oldSize = border.getSize();
            try {
                BlockPos pp = sp.blockPosition();
                border.setCenter(pp.getX() + 0.5, pp.getZ() + 0.5);
                border.setSize(2.0);
                c.assertValueEqual(run(joined, "display invisible").code(), 0, "World border blocks out-of-bounds frame");
                c.assertFalse(editable.isInvisible(), "Out-of-border frame untouched");
                c.assertValueEqual(sp.getMainHandItem().getDamageValue(), dmgBeforeGuard, "No durability spent on border refusal");
            } finally {
                border.setCenter(oldX, oldZ);
                border.setSize(oldSize);
            }
            c.assertValueEqual(run(joined, "display invisible").code(), 1, "Unrestricted frame works again");
            c.assertTrue(editable.isInvisible(), "Frame turned invisible once guards removed");
            s.succeed();
        })));
    }

    @GameTest(maxTicks = 1200)
    public void commandsRevealPrivacyAndSurvivalToolChecks(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> s.ticketAndAwaitArea(() -> {
            var joined = s.join("dc-cmd", 2);
            var bystander = s.join("dc-watch", 1);
            ServerPlayer sp = joined.player;
            sp.setGameMode(GameType.SURVIVAL);
            bystander.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(sp).putString("active", GameModes.Mode.SURVIVAL.name());
            GameModes.state(bystander.player).putString("active", GameModes.Mode.SURVIVAL.name());

            var rHelp = run(joined, "display");
            c.assertTrue(rHelp.code() == 1 && rHelp.chat().contains("DisplayCraft"),
                "/display help succeeds: " + rHelp.chat());

            ItemFrame frame = s.spawnFrame(2, 3, 4, Direction.NORTH, new ItemStack(Items.EMERALD));
            aimAt(joined, frame.getBoundingBox().getCenter());
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            c.assertValueEqual(run(joined, "display invisible").code(), 0, "Survival /display invisible requires shears");
            c.assertValueEqual(run(joined, "display wax").code(), 0, "Survival /display wax requires honeycomb");

            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            c.assertValueEqual(run(joined, "display invisible").code(), 1, "Survival /display invisible works with shears");
            c.assertTrue(frame.isInvisible(), "Invisible frame targeted cleanly by /display raycast");

            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.HONEYCOMB, 2));
            c.assertValueEqual(run(joined, "display wax").code(), 1, "Survival /display wax works");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1, "Survival /display wax consumed 1 honeycomb");
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            c.assertValueEqual(run(joined, "display unwax").code(), 1, "Survival /display unwax works");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 1, "Survival /display unwax cost 1 durability");

            // Populated managed invisible frame stays hidden; empty managed frame restores; protected AND unmanaged map-authored frames stay untouched; particles private!
            ItemFrame emptyHidden = s.spawnFrame(3, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            emptyHidden.addTag(DisplayCraft.HIDDEN_TAG);
            emptyHidden.setInvisible(true);
            ItemFrame protectedHidden = s.spawnFrame(4, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            protectedHidden.addTag(DisplayCraft.HIDDEN_TAG);
            protectedHidden.addTag("convergence_friend");
            protectedHidden.setInvisible(true);
            ItemFrame unmanagedHidden = s.spawnFrame(1, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            unmanagedHidden.setInvisible(true);

            // P2-02: open container AND occupied cursor allow read-only highlighting while suppressing empty-frame mutation!
            sp.openMenu(new SimpleMenuProvider(
                (syncId, inv, pl) -> ChestMenu.threeRows(syncId, inv, new SimpleContainer(27)),
                Component.literal("Reveal Guard")));
            try {
                var openMenuReveal = run(joined, "display reveal");
                c.assertTrue(openMenuReveal.code() == 1 && openMenuReveal.chat().contains("Highlighted 2")
                        && openMenuReveal.chat().contains("close menus") && openMenuReveal.glowParticles() >= 2,
                    "Open menu /display reveal highlights managed frames read-only: " + openMenuReveal.chat());
                c.assertTrue(emptyHidden.isInvisible(), "Open menu prevented empty-frame restoration");
            } finally {
                sp.closeContainer();
            }

            sp.containerMenu.setCarried(new ItemStack(Items.STICK));
            try {
                var cursorReveal = run(joined, "display reveal");
                c.assertTrue(cursorReveal.code() == 1 && cursorReveal.chat().contains("Highlighted 2")
                        && cursorReveal.chat().contains("close menus") && cursorReveal.glowParticles() >= 2,
                    "Carried cursor /display reveal highlights managed frames read-only: " + cursorReveal.chat());
                c.assertTrue(emptyHidden.isInvisible(), "Carried cursor prevented empty-frame restoration");
            } finally {
                sp.containerMenu.setCarried(ItemStack.EMPTY);
            }

            joined.drain();
            bystander.drain();
            var rReveal = run(joined, "display reveal");
            int otherParticles = countGlowParticlePackets(bystander);
            c.assertTrue(rReveal.code() == 1 && rReveal.chat().contains("Highlighted 2")
                    && rReveal.chat().contains("restored 1") && !rReveal.actionBar().isEmpty(),
                "/display reveal highlights managed invisible frames, sends dual feedback, and restores only empty managed ones: " + rReveal.chat());
            c.assertTrue(rReveal.glowParticles() >= 2 && otherParticles == 0,
                "Reveal GLOW particles are private to initiator (init=" + rReveal.glowParticles() + ", other=" + otherParticles + ")");
            c.assertTrue(frame.isInvisible(), "Populated managed invisible frame remains invisible");
            c.assertFalse(emptyHidden.isInvisible(), "Empty managed invisible frame restored to visible");
            c.assertTrue(protectedHidden.isInvisible(), "Protected empty frame untouched");
            c.assertTrue(unmanagedHidden.isInvisible(), "Unmanaged map-authored empty invisible frame untouched by /display reveal");

            // Isolate boundaryFrame cleanly so Highlighted counts measure ONLY boundaryFrame!
            frame.setInvisible(false);
            frame.removeTag(DisplayCraft.HIDDEN_TAG);
            for (int bx = 5; bx <= 10; bx++) {
                for (int by = 2; by <= 7; by++) {
                    for (int bz = 0; bz <= 8; bz++) {
                        s.set(bx, by, bz, Blocks.AIR.defaultBlockState());
                    }
                }
            }
            ItemFrame boundaryFrame = s.spawnFrame(6, 6, 8, Direction.NORTH, ItemStack.EMPTY);
            boundaryFrame.addTag(DisplayCraft.HIDDEN_TAG);
            boundaryFrame.setInvisible(true);
            Vec3 oldPlayerPos = sp.position();
            double frontZ = boundaryFrame.getBoundingBox().minZ;
            Vec3 center = boundaryFrame.getBoundingBox().getCenter();
            double feetAtCenterY = center.y - sp.getEyeHeight();

            // Straight-on 4.98875 surface (center 5.02 > 5.0): ALL three paths accept!
            sp.setPos(center.x, feetAtCenterY, frontZ - 4.98875);
            aimAt(joined, center);
            c.assertTrue(DisplayCraft.targetAllowed(sp, boundaryFrame),
                "Surface at 4.98875 (center 5.02) accepted by targetAllowed");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ItemFrame.class), boundaryFrame,
                "Surface at 4.98875 accepted by raycastTarget");
            c.assertValueEqual(run(joined, "display reveal").code(), 1, "Boundary reveal succeeds");
            c.assertFalse(boundaryFrame.isInvisible(),
                "Surface at 4.98875 (center 5.02) restored by /display reveal");

            // Exact 5.00000 surface boundary: ALL three paths accept!
            boundaryFrame.addTag(DisplayCraft.HIDDEN_TAG);
            boundaryFrame.setInvisible(true);
            sp.setPos(center.x, feetAtCenterY, frontZ - 5.0);
            aimAt(joined, center);
            c.assertTrue(DisplayCraft.targetAllowed(sp, boundaryFrame),
                "Exact 5.0 surface accepted by targetAllowed");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ItemFrame.class), boundaryFrame,
                "Exact 5.0 surface accepted by raycastTarget");
            c.assertValueEqual(run(joined, "display reveal").code(), 1, "Exact 5.0 reveal succeeds");
            c.assertFalse(boundaryFrame.isInvisible(), "Exact 5.0 surface restored by /display reveal");

            // Horizontal oblique (dx=3.6, dz=3.6 -> closestPoint=4.81005 <= 5.0, aimed ray=5.04697 > 5.001): ALL three paths accept!
            boundaryFrame.addTag(DisplayCraft.HIDDEN_TAG);
            boundaryFrame.setInvisible(true);
            sp.setPos(center.x + 3.6, feetAtCenterY, center.z - 3.6);
            aimAt(joined, center);
            c.assertTrue(DisplayCraft.targetAllowed(sp, boundaryFrame),
                "Horizontal oblique (closestPoint 4.81, ray 5.05) accepted by targetAllowed");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ItemFrame.class), boundaryFrame,
                "Horizontal oblique (closestPoint 4.81, ray 5.05) accepted by raycastTarget");
            c.assertValueEqual(run(joined, "display reveal").code(), 1, "Horizontal oblique reveal succeeds");
            c.assertFalse(boundaryFrame.isInvisible(), "Horizontal oblique empty frame restored by /display reveal");

            // Vertical oblique (dy=-3.6, dz=3.6 -> closestPoint=4.81005 <= 5.0, aimed ray=5.04697 > 5.001): targetAllowed and raycastTarget accept!
            boundaryFrame.addTag(DisplayCraft.HIDDEN_TAG);
            boundaryFrame.setInvisible(true);
            sp.setPos(center.x, feetAtCenterY - 3.6, center.z - 3.6);
            aimAt(joined, center);
            c.assertTrue(DisplayCraft.targetAllowed(sp, boundaryFrame),
                "Vertical oblique (closestPoint 4.81, ray 5.05) accepted by targetAllowed");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ItemFrame.class), boundaryFrame,
                "Vertical oblique (closestPoint 4.81, ray 5.05) accepted by raycastTarget");

            // Just outside 5.0 (5.01 surface): targetAllowed & raycast refuse; /display reveal delivers GLOW highlight (1) without restoring!
            sp.setPos(center.x, feetAtCenterY, frontZ - 5.01);
            aimAt(joined, center);
            c.assertFalse(DisplayCraft.targetAllowed(sp, boundaryFrame), "5.01 surface refused by targetAllowed");
            c.assertTrue(DisplayCraft.raycastTarget(sp, ItemFrame.class) == null, "5.01 surface refused by raycastTarget");
            var outsideReveal = run(joined, "display reveal");
            c.assertTrue(outsideReveal.code() == 1 && outsideReveal.chat().contains("Highlighted 1")
                    && outsideReveal.chat().contains("restored 0") && outsideReveal.glowParticles() == 1,
                "5.01 surface emits GLOW highlight without restoration: " + outsideReveal);
            c.assertTrue(boundaryFrame.isInvisible(), "5.01 empty frame stays invisible");

            // Exact 8.0 surface boundary: highlighted with GLOW particle, not restored!
            sp.setPos(center.x, feetAtCenterY, frontZ - 8.0);
            var at8Reveal = run(joined, "display reveal");
            c.assertTrue(at8Reveal.code() == 1 && at8Reveal.chat().contains("Highlighted 1")
                    && at8Reveal.chat().contains("restored 0") && at8Reveal.glowParticles() == 1,
                "Exact 8.0 surface highlighted with GLOW particle: " + at8Reveal);

            // Just outside 8.0 (8.01 surface): NOT highlighted, 0 GLOW particles!
            sp.setPos(center.x, feetAtCenterY, frontZ - 8.01);
            var beyond8Reveal = run(joined, "display reveal");
            c.assertTrue(beyond8Reveal.code() == 1 && beyond8Reveal.chat().contains("Highlighted 0")
                    && beyond8Reveal.chat().contains("restored 0") && beyond8Reveal.glowParticles() == 0,
                "8.01 surface emits zero highlights/particles: " + beyond8Reveal);
            sp.setPos(oldPlayerPos.x, oldPlayerPos.y, oldPlayerPos.z);

            // Armor stand Survival tool checks & consumption assertions.
            ArmorStand stand = s.spawnStand(2, 2, 3);
            aimAt(joined, stand.getBoundingBox().getCenter());
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            c.assertValueEqual(run(joined, "display arms").code(), 0, "Survival /display arms requires stick");
            c.assertValueEqual(run(joined, "display plate").code(), 0, "Survival /display plate requires shears");
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK, 2));
            c.assertValueEqual(run(joined, "display arms").code(), 1, "Survival /display arms succeeds with stick");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1, "Survival /display arms consumed 1 stick");
            c.assertTrue(stand.showArms(), "Stand gained arms via command");
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            c.assertValueEqual(run(joined, "display plate").code(), 1, "Survival /display plate succeeds with shears");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 1, "Survival /display plate spent 1 durability");
            c.assertFalse(stand.showBasePlate(), "Stand plate hidden via command");
            s.succeed();
        })));
    }
}
