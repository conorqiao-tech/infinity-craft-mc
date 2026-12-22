package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    private record CommandResult(int code, String chat, String actionBar) {}
    private record SavedBlock(ServerLevel level, BlockPos pos, BlockState state, CompoundTag beTag) {}
    private record LeasedChunk(ServerLevel level, TicketType ticket, ChunkPos pos) {}

    private static void collectPackets(Packet<?> packet, List<String> chat, List<String> bar, int[] particles) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectPackets(p, chat, bar, particles));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            if (system.overlay()) {
                bar.add(system.content().getString());
            } else {
                chat.add(system.content().getString());
            }
        } else if (packet instanceof ClientboundLevelParticlesPacket) {
            particles[0]++;
        }
    }

    private static int countParticlePackets(NativeSessionFixture.Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> bar = new ArrayList<>();
        int[] particles = new int[1];
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, bar, particles);
        }
        return particles[0];
    }

    private static CommandResult run(NativeSessionFixture.Joined joined, String command) {
        joined.drain();
        List<String> chat = new ArrayList<>();
        List<String> bar = new ArrayList<>();
        int[] particles = new int[1];
        int code;
        try {
            code = joined.player.level().getServer().getCommands().getDispatcher()
                .execute(command, joined.player.createCommandSourceStack());
        } catch (CommandSyntaxException ex) {
            chat.add(ex.getMessage());
            code = 0;
        }
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, bar, particles);
        }
        return new CommandResult(code, String.join(" | ", chat), String.join(" | ", bar));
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
            await("DisplayCraft arena entities load", 120, () -> {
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
            await("Creative realm entry", 240, () -> {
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

            // Real ItemFrame.hurtServer pops the diamond AND mixin auto-restores visibility (even without AttackEntityCallback!).
            AABB dropBox = empty.getBoundingBox().inflate(2.0);
            int beforeDrops = c.getLevel().getEntitiesOfClass(ItemEntity.class, dropBox, e -> e.getItem().is(Items.DIAMOND)).size();
            c.assertTrue(empty.hurtServer(c.getLevel(), c.getLevel().damageSources().generic(), 1.0F),
                "Unwaxed invisible frame accepts damage");
            c.assertTrue(empty.getItem().isEmpty(), "Item popped from invisible frame");
            c.assertFalse(empty.isInvisible(), "Empty-frame mixin invariant automatically restored visibility");
            c.assertFalse(DisplayCraft.isManagedHidden(empty), "Hidden tag cleared when frame emptied");
            int afterDrops = c.getLevel().getEntitiesOfClass(ItemEntity.class, dropBox, e -> e.getItem().is(Items.DIAMOND)).size();
            c.assertValueEqual(afterDrops, beforeDrops + 1, "Exactly one diamond dropped cleanly");
            c.getLevel().getEntitiesOfClass(ItemEntity.class, dropBox, e -> e.getItem().is(Items.DIAMOND))
                .forEach(Entity::discard);

            // P2-01 entity-data / world-load reconciliation: stripping Item while leaving Invisible:1b on DisplayCraft-managed
            // regular & glow frames reconciles cleanly AFTER ItemFrame.readAdditionalSaveData completes.
            empty.setItem(new ItemStack(Items.DIAMOND), false);
            interactPacket(sp, empty, InteractionHand.MAIN_HAND, true);
            c.assertTrue(empty.isInvisible() && DisplayCraft.isManagedHidden(empty), "Regular frame re-hidden");
            reloadWithTag(empty, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
            });
            c.assertTrue(empty.getItem().isEmpty(), "Reloaded regular frame is empty");
            c.assertFalse(empty.isInvisible(), "Reloaded empty managed regular frame reconciled to visible");
            c.assertFalse(DisplayCraft.isManagedHidden(empty), "Reloaded empty managed regular frame cleared hidden tag");

            // GlowItemFrame shares visibility toggle + full NBT load reconciliation (both hidden and waxed tags).
            ItemFrame glow = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(3, 3, 4)), Direction.NORTH,
                new ItemStack(Items.EMERALD), true);
            interactPacket(sp, glow, InteractionHand.MAIN_HAND, true);
            c.assertTrue(glow.isInvisible() && DisplayCraft.isManagedHidden(glow), "Glow frame is invisible");
            glow.addTag(DisplayCraft.WAXED_TAG);
            reloadWithTag(glow, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
            });
            c.assertTrue(glow.getItem().isEmpty(), "Reloaded glow frame is empty");
            c.assertFalse(glow.isInvisible(), "Reloaded empty managed glow frame reconciled to visible");
            c.assertFalse(DisplayCraft.isWaxed(glow), "Reloaded empty managed glow frame cleared wax tag");
            c.assertFalse(DisplayCraft.isManagedHidden(glow), "Reloaded empty managed glow frame cleared hidden tag");

            // Empty Fixed:1b frame preserves Invisible:1b and WAXED_TAG across readAdditionalSaveData (fixed loads after setItem!).
            ItemFrame fixedReload = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(4, 3, 4)), Direction.NORTH,
                ItemStack.EMPTY, false);
            fixedReload.addTag(DisplayCraft.WAXED_TAG);
            reloadWithTag(fixedReload, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
                tag.putBoolean("Fixed", true);
            });
            c.assertTrue(fixedReload.isInvisible(), "Empty Fixed:1b frame preserves Invisible across load");
            c.assertTrue(DisplayCraft.isWaxed(fixedReload), "Empty Fixed:1b frame preserves tag across load");

            // Unmanaged map-authored empty invisible frame (no DisplayCraft tag) is preserved across load.
            ItemFrame mapAuthored = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(5, 3, 4)), Direction.NORTH,
                ItemStack.EMPTY, false);
            reloadWithTag(mapAuthored, tag -> {
                tag.remove("Item");
                tag.putBoolean("Invisible", true);
                tag.putBoolean("Fixed", false);
            });
            c.assertTrue(mapAuthored.isInvisible(), "Map-authored empty invisible frame preserved across load");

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
                creativeFrame.setInvisible(true);
                sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
                interactPacket(sp, creativeFrame, InteractionHand.MAIN_HAND, true);
                c.assertFalse(creativeFrame.isInvisible(), "Frame visible again via packet in Creative world");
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
            c.assertFalse(PlayerBlockBreakEvents.BEFORE.invoker().beforeBlockBreak(
                    c.getLevel(), sp, supportPos, c.getLevel().getBlockState(supportPos), null),
                "Support block break is blocked while waxed frame is attached");

            // DamageTypeTags.BYPASSES_INVULNERABILITY (e.g., /kill genericKill) still bypasses wax as documented.
            ItemFrame killableWax = s.spawnFrame(c.getLevel(), c.absolutePos(new BlockPos(4, 3, 4)), Direction.NORTH,
                new ItemStack(Items.IRON_INGOT), false);
            killableWax.addTag(DisplayCraft.WAXED_TAG);
            var killSrc = c.getLevel().damageSources().genericKill();
            c.assertFalse(DisplayCraft.shouldBlockFrameDamage(killableWax, killSrc),
                "BYPASSES_INVULNERABILITY is exempted from wax protection");
            c.assertTrue(killableWax.hurtServer(c.getLevel(), killSrc, 100.0F),
                "genericKill still applies through wax");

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

            sp.setShiftKeyDown(true);
            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK, 2));
            c.assertValueEqual(useEntity(sp, stand, InteractionHand.MAIN_HAND), InteractionResult.SUCCESS_SERVER,
                "Sneak-Stick adds arms");
            c.assertTrue(stand.showArms(), "Stand now has arms");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1, "1 stick consumed");
            c.assertValueEqual(useEntity(sp, stand, InteractionHand.MAIN_HAND), InteractionResult.FAIL,
                "Second stick refused when arms already enabled");
            c.assertValueEqual(sp.getMainHandItem().getCount(), 1, "No extra stick consumed");

            stand.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE_SWORD));
            stand.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));

            sp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.SHEARS));
            c.assertValueEqual(useEntity(sp, stand, InteractionHand.MAIN_HAND), InteractionResult.SUCCESS_SERVER,
                "Shears hide base plate");
            c.assertFalse(stand.showBasePlate(), "Base plate hidden");
            c.assertValueEqual(sp.getMainHandItem().getDamageValue(), 1, "Shears took 1 durability");
            c.assertValueEqual(useEntity(sp, stand, InteractionHand.MAIN_HAND), InteractionResult.SUCCESS_SERVER,
                "Shears restore base plate");
            c.assertTrue(stand.showBasePlate(), "Base plate restored");

            // Cycle through ALL 9 poses and assert actual ArmorStandPose rotations + wraparound.
            sp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            DisplayCraft.StandPose[] all = DisplayCraft.StandPose.values();
            for (int i = 1; i <= all.length; i++) {
                DisplayCraft.StandPose expected = all[i % all.length];
                c.assertValueEqual(useEntity(sp, stand, InteractionHand.MAIN_HAND), InteractionResult.SUCCESS_SERVER,
                    "Cycle step " + i);
                c.assertValueEqual(DisplayCraft.StandPose.current(stand), expected, "Tag matches " + expected.id);
                c.assertValueEqual(stand.getArmorStandPose(), expected.pose, "Actual pose rotations match " + expected.id);
            }

            aimAt(joined, stand.getBoundingBox().getCenter());
            c.assertValueEqual(run(joined, "display pose wave").code(), 1, "/display pose wave succeeds");
            c.assertValueEqual(stand.getArmorStandPose(), DisplayCraft.StandPose.WAVE.pose, "Wave pose applied");
            var rList = run(joined, "display pose list");
            c.assertTrue(rList.code() == 1 && rList.chat().contains("salute") && rList.chat().contains("sit"),
                "/display pose list enumerates poses: " + rList.chat());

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
            for (ItemFrame guarded : List.of(foreignFrame, customFrame, navFrame, customDataFrame, invulnFrame, fixedFrame)) {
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

            // Populated invisible frame stays hidden; empty unprotected frame restores; protected frame stays hidden; particles private!
            ItemFrame emptyHidden = s.spawnFrame(3, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            emptyHidden.setInvisible(true);
            ItemFrame protectedHidden = s.spawnFrame(4, 3, 4, Direction.NORTH, ItemStack.EMPTY);
            protectedHidden.addTag("convergence_friend");
            protectedHidden.setInvisible(true);

            // P2-02: open container AND occupied cursor allow read-only highlighting while suppressing empty-frame mutation!
            sp.openMenu(new SimpleMenuProvider(
                (syncId, inv, pl) -> ChestMenu.threeRows(syncId, inv, new SimpleContainer(27)),
                Component.literal("Reveal Guard")));
            try {
                var openMenuReveal = run(joined, "display reveal");
                c.assertTrue(openMenuReveal.code() == 1 && openMenuReveal.chat().contains("Highlighted 2")
                        && openMenuReveal.chat().contains("close menus"),
                    "Open menu /display reveal highlights read-only: " + openMenuReveal.chat());
                c.assertTrue(emptyHidden.isInvisible(), "Open menu prevented empty-frame restoration");
            } finally {
                sp.closeContainer();
            }

            sp.containerMenu.setCarried(new ItemStack(Items.STICK));
            try {
                var cursorReveal = run(joined, "display reveal");
                c.assertTrue(cursorReveal.code() == 1 && cursorReveal.chat().contains("Highlighted 2")
                        && cursorReveal.chat().contains("close menus"),
                    "Carried cursor /display reveal highlights read-only: " + cursorReveal.chat());
                c.assertTrue(emptyHidden.isInvisible(), "Carried cursor prevented empty-frame restoration");
            } finally {
                sp.containerMenu.setCarried(ItemStack.EMPTY);
            }

            joined.drain();
            bystander.drain();
            var rReveal = run(joined, "display reveal");
            c.assertTrue(rReveal.code() == 1 && rReveal.chat().contains("Highlighted 2")
                    && rReveal.chat().contains("restored 1") && !rReveal.actionBar().isEmpty(),
                "/display reveal highlights invisible frames, sends dual feedback, and restores only unprotected empty ones: " + rReveal.chat());
            c.assertTrue(frame.isInvisible(), "Populated invisible frame remains invisible");
            c.assertFalse(emptyHidden.isInvisible(), "Empty invisible frame restored to visible");
            c.assertTrue(protectedHidden.isInvisible(), "Protected empty frame untouched");

            // Re-run reveal while measuring particle packet counts directly (run() drains packets internally).
            emptyHidden.setInvisible(true);
            joined.drain();
            bystander.drain();
            try {
                c.getLevel().getServer().getCommands().getDispatcher()
                    .execute("display reveal", sp.createCommandSourceStack());
            } catch (CommandSyntaxException ex) {
                throw new AssertionError(ex);
            }
            int initParticles = countParticlePackets(joined);
            int otherParticles = countParticlePackets(bystander);
            c.assertTrue(initParticles >= 2 && otherParticles == 0,
                "Reveal particles are private to initiator (init=" + initParticles + ", other=" + otherParticles + ")");

            // P2-03: unified 5.0-block closest-point boundary consistency (direct targetAllowed, raycastTarget, and /display reveal).
            for (int lz = 2; lz <= 7; lz++) {
                s.set(6, 2, lz, Blocks.AIR.defaultBlockState());
                s.set(6, 3, lz, Blocks.AIR.defaultBlockState());
                s.set(6, 4, lz, Blocks.AIR.defaultBlockState());
            }
            ItemFrame boundaryFrame = s.spawnFrame(6, 3, 8, Direction.NORTH, ItemStack.EMPTY);
            boundaryFrame.setInvisible(true);
            Vec3 oldPlayerPos = sp.position();
            double frontZ = boundaryFrame.getBoundingBox().minZ;
            double eyeY = boundaryFrame.getBoundingBox().getCenter().y;
            double feetY = eyeY - sp.getEyeHeight();
            double centerX = boundaryFrame.getBoundingBox().getCenter().x;
            // Place eye at 4.98875 blocks from front surface (center is 5.02000 > 5.0!): ALL three paths must accept!
            sp.setPos(centerX, feetY, frontZ - 4.98875);
            aimAt(joined, boundaryFrame.getBoundingBox().getCenter());
            c.assertTrue(DisplayCraft.targetAllowed(sp, boundaryFrame),
                "Surface at 4.98875 (center 5.02) accepted by targetAllowed");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ItemFrame.class), boundaryFrame,
                "Surface at 4.98875 accepted by raycastTarget");
            c.assertValueEqual(run(joined, "display reveal").code(), 1, "Boundary reveal succeeds");
            c.assertFalse(boundaryFrame.isInvisible(),
                "Surface at 4.98875 (center 5.02) restored by /display reveal");

            // Exact 5.00000 surface boundary: raycastTarget epsilon + inclusive closestPoint both accept!
            boundaryFrame.setInvisible(true);
            sp.setPos(centerX, feetY, frontZ - 5.0);
            aimAt(joined, boundaryFrame.getBoundingBox().getCenter());
            c.assertTrue(DisplayCraft.targetAllowed(sp, boundaryFrame),
                "Exact 5.0 surface accepted by targetAllowed");
            c.assertValueEqual(DisplayCraft.raycastTarget(sp, ItemFrame.class), boundaryFrame,
                "Exact 5.0 surface accepted by raycastTarget");
            c.assertValueEqual(run(joined, "display reveal").code(), 1, "Exact 5.0 reveal succeeds");
            c.assertFalse(boundaryFrame.isInvisible(), "Exact 5.0 surface restored by /display reveal");

            // Just outside 5.0 (5.01 surface): targetAllowed & raycast refuse, /display reveal highlights without restoring!
            boundaryFrame.setInvisible(true);
            sp.setPos(centerX, feetY, frontZ - 5.01);
            aimAt(joined, boundaryFrame.getBoundingBox().getCenter());
            c.assertFalse(DisplayCraft.targetAllowed(sp, boundaryFrame), "5.01 surface refused by targetAllowed");
            c.assertTrue(DisplayCraft.raycastTarget(sp, ItemFrame.class) == null, "5.01 surface refused by raycastTarget");
            var outsideReveal = run(joined, "display reveal");
            c.assertTrue(outsideReveal.code() == 1 && outsideReveal.chat().contains("restored 0"),
                "5.01 surface highlighted without restoration: " + outsideReveal.chat());
            c.assertTrue(boundaryFrame.isInvisible(), "5.01 empty frame stays invisible");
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
