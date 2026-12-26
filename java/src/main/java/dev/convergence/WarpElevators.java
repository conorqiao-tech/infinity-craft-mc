package dev.convergence;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side OpenBlocks-style vertical wool elevators compatible with both Java and Bedrock
 * (Geyser) clients. Any colored wool block directly atop an iron block forms a directional pad
 * linked vertically to the nearest matching wool+iron pad within 3..32 blocks with safe headroom.
 */
final class WarpElevators {
    static final String STATE_KEY = "warp_elevators_v1";
    static final int FORMAT_VERSION = 1;
    static final String TOGGLE_ENABLED = "enabled";
    static final int MIN_DISTANCE = 3;
    static final int MAX_DISTANCE = 32;
    static final int COOLDOWN_TICKS = 12;
    static final double COMMAND_STAND_TOLERANCE = 0.15;
    static final double JUMP_RISE_THRESHOLD = 0.15;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    private static final Set<Block> HAZARD_BLOCKS = Set.of(
        Blocks.LAVA,
        Blocks.FIRE,
        Blocks.SOUL_FIRE,
        Blocks.MAGMA_BLOCK,
        Blocks.SWEET_BERRY_BUSH,
        Blocks.CACTUS,
        Blocks.WITHER_ROSE,
        Blocks.POWDER_SNOW,
        Blocks.CAMPFIRE,
        Blocks.SOUL_CAMPFIRE
    );

    static final class RuntimeState {
        ServerPlayer player;
        ResourceKey<Level> dimension;
        GameModes.Mode mode;
        boolean prevJump;
        boolean prevSneak;
        boolean prevOnGround;
        double prevY;
        int cooldownUntilTick;
    }

    static final Map<UUID, RuntimeState> RUNTIME = new HashMap<>();

    private WarpElevators() {}

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null
            && player.level().getServer() != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static CompoundTag rawState(ServerPlayer player) {
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown or future-format saved data untouched rather than overwriting it. */
    static boolean writable(ServerPlayer player) {
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        CompoundTag saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null || !(saved.get("format") instanceof IntTag)
            || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(TOGGLE_ENABLED)) {
            if (!(saved.get(TOGGLE_ENABLED) instanceof ByteTag)) return false;
            byte value = saved.getByteOr(TOGGLE_ENABLED, (byte) -1);
            if (value != 0 && value != 1) return false;
        }
        return true;
    }

    static boolean isEnabled(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY)) return true;
        if (!writable(player)) return false;
        return rawState(player).getBooleanOr(TOGGLE_ENABLED, true);
    }

    static int setEnabled(ServerPlayer player, boolean enabled) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved elevator settings need host review; existing data was preserved.");
            return 0;
        }
        CompoundTag next = rawState(player).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(TOGGLE_ENABLED, enabled);
        GameModes.state(player).put(STATE_KEY, next);
        PlayerPersistence.save(player);
        CommunityServer.say(player, "Warp elevators are now " + (enabled ? "ON" : "OFF") + ".");
        return 1;
    }

    static String sanitizeText(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty() || maxCodePoints <= 0) return "";
        StringBuilder clean = new StringBuilder();
        int count = 0;
        for (int i = 0; i < raw.length() && count < maxCodePoints; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) continue;
            clean.appendCodePoint(cp);
            count++;
        }
        return clean.toString();
    }

    static void overlay(ServerPlayer player, String text) {
        String clean = sanitizeText(text, MAX_OVERLAY_CODE_POINTS);
        if (!clean.isEmpty()) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal(clean));
        }
    }

    static boolean eligible(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return false;
        if (!ServerMenu.allowed(player)) return false;
        if (!player.isAlive() || player.isSpectator()) return false;
        if (player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        GameModes.Mode mode = GameModes.current(player);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        if (mode != GameModes.of(player.level())) return false;
        if (player.isPassenger() || player.getAbilities().flying || player.isFallFlying() || player.isSleeping()) {
            return false;
        }
        return true;
    }

    /** Returns the block state only when inside build height and the chunk is already loaded. */
    static BlockState loadedState(ServerLevel level, BlockPos pos) {
        if (!level.isInsideBuildHeight(pos)) return null;
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return null;
        return level.getBlockState(pos);
    }

    static Block padBlockAt(ServerLevel level, BlockPos woolPos) {
        BlockState wool = loadedState(level, woolPos);
        if (wool == null || !wool.is(BlockTags.WOOL)) return null;
        BlockState base = loadedState(level, woolPos.below());
        if (base == null || !base.is(Blocks.IRON_BLOCK)) return null;
        return wool.getBlock();
    }

    static boolean isHazard(BlockState state) {
        return HAZARD_BLOCKS.contains(state.getBlock())
            || state.is(BlockTags.FIRE)
            || state.is(BlockTags.CAMPFIRES)
            || state.getFluidState().is(FluidTags.LAVA);
    }

    static boolean hasSafeHeadroom(ServerLevel level, BlockPos destWoolPos) {
        for (int offset = 1; offset <= 2; offset++) {
            BlockPos head = destWoolPos.above(offset);
            BlockState state = loadedState(level, head);
            if (state == null) return false;
            if (!level.getWorldBorder().isWithinBounds(head)) return false;
            if (isHazard(state)) return false;
            if (!state.getCollisionShape(level, head).isEmpty()) return false;
        }
        return true;
    }

    static BlockPos standingPad(ServerPlayer player, ServerLevel level, double feetY, boolean requireOnGround) {
        if (requireOnGround && !player.onGround()) return null;
        BlockPos primary = BlockPos.containing(player.getX(), feetY - 0.1, player.getZ());
        if (padBlockAt(level, primary) != null && Math.abs(feetY - (primary.getY() + 1.0)) <= COMMAND_STAND_TOLERANCE) {
            return primary;
        }
        if (!requireOnGround) {
            BlockPos lower = BlockPos.containing(player.getX(), feetY - (COMMAND_STAND_TOLERANCE + 0.01), player.getZ());
            if (!lower.equals(primary)
                && padBlockAt(level, lower) != null
                && Math.abs(feetY - (lower.getY() + 1.0)) <= COMMAND_STAND_TOLERANCE) {
                return lower;
            }
        }
        return null;
    }

    static BlockPos findDestination(ServerPlayer player, ServerLevel level, BlockPos sourcePos, Block sourceWool, int direction) {
        for (int dy = MIN_DISTANCE; dy <= MAX_DISTANCE; dy++) {
            BlockPos candidate = sourcePos.above(dy * direction);
            if (!level.isInsideBuildHeight(candidate)) break;
            Block candidateWool = padBlockAt(level, candidate);
            if (candidateWool == null || candidateWool != sourceWool) continue;
            if (!level.getWorldBorder().isWithinBounds(candidate)) continue;
            if (!level.mayInteract(player, candidate)) continue;
            if (!hasSafeHeadroom(level, candidate)) continue;
            return candidate;
        }
        return null;
    }

    private static RuntimeState runtimeFor(ServerPlayer player) {
        RuntimeState state = RUNTIME.computeIfAbsent(player.getUUID(), k -> new RuntimeState());
        ServerLevel level = player.level();
        GameModes.Mode mode = GameModes.current(player);
        if (state.player != player || !level.dimension().equals(state.dimension) || mode != state.mode) {
            state.player = player;
            state.dimension = level.dimension();
            state.mode = mode;
            var input = player.getLastClientInput();
            state.prevJump = input != null && input.jump();
            state.prevSneak = (input != null && input.shift()) || player.isShiftKeyDown();
            state.prevOnGround = player.onGround();
            state.prevY = player.getY();
        }
        return state;
    }

    static boolean attemptWarp(
        ServerPlayer player,
        ServerLevel level,
        BlockPos sourcePos,
        int direction,
        RuntimeState state,
        int nowTick,
        boolean notifyFailure
    ) {
        if (!level.getWorldBorder().isWithinBounds(sourcePos)) {
            if (notifyFailure) overlay(player, "Elevator pad is outside the world border.");
            return false;
        }
        Block sourceWool = padBlockAt(level, sourcePos);
        if (sourceWool == null) {
            if (notifyFailure) overlay(player, "Stand on a wool block atop an iron block.");
            return false;
        }
        BlockPos destPos = findDestination(player, level, sourcePos, sourceWool, direction);
        if (destPos == null) {
            if (notifyFailure) {
                String dir = direction > 0 ? "above" : "below";
                overlay(player, "No safe matching elevator pad " + dir + " (" + MIN_DISTANCE + "-" + MAX_DISTANCE + " blocks).");
            }
            return false;
        }

        double x = destPos.getX() + 0.5;
        double y = destPos.getY() + 1.0;
        double z = destPos.getZ() + 0.5;
        float yaw = player.getYRot();
        float pitch = player.getXRot();

        player.resetFallDistance();
        boolean moved = player.teleportTo(level, x, y, z, Set.of(), yaw, pitch, true);
        if (!moved) {
            if (notifyFailure) overlay(player, "Elevator teleport blocked.");
            return false;
        }

        player.resetFallDistance();
        Vec3 vel = player.getDeltaMovement();
        player.setDeltaMovement(vel.x, 0.0, vel.z);
        player.needsSync = true;
        player.connection.send(new ClientboundSetEntityMotionPacket(player));

        state.cooldownUntilTick = nowTick + COOLDOWN_TICKS;
        state.player = player;
        state.dimension = level.dimension();
        state.mode = GameModes.current(player);
        state.prevY = y;
        state.prevOnGround = player.onGround();
        var input = player.getLastClientInput();
        state.prevJump = input != null && input.jump();
        state.prevSneak = (input != null && input.shift()) || player.isShiftKeyDown();

        double srcX = sourcePos.getX() + 0.5;
        double srcY = sourcePos.getY() + 1.0;
        double srcZ = sourcePos.getZ() + 0.5;
        level.playSound(null, srcX, srcY, srcZ, SoundEvents.ENDERMAN_TELEPORT, SoundSource.PLAYERS, 0.45F, direction > 0 ? 1.15F : 0.85F);
        level.playSound(null, x, y, z, SoundEvents.ENDERMAN_TELEPORT, SoundSource.PLAYERS, 0.45F, direction > 0 ? 1.15F : 0.85F);
        level.playSound(null, x, y, z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 0.55F, direction > 0 ? 1.25F : 0.9F);
        level.sendParticles(ParticleTypes.PORTAL, srcX, srcY + 0.1, srcZ, 10, 0.25, 0.35, 0.25, 0.05);
        level.sendParticles(ParticleTypes.END_ROD, x, y + 0.6, z, 8, 0.25, 0.35, 0.25, 0.02);

        int dy = destPos.getY() - sourcePos.getY();
        String sign = dy > 0 ? "+" : "";
        String arrow = direction > 0 ? "↑" : "↓";
        overlay(player, "Elevator " + arrow + " Floor (" + sign + dy + "y)");
        return true;
    }

    static int commandWarp(ServerPlayer player, int direction) {
        if (!isCurrentPlayer(player)) return 0;
        if (!eligible(player)) {
            CommunityServer.say(player, "Elevators work in Survival, Hardcore, or Creative while standing free and alive.");
            return 0;
        }
        if (!isEnabled(player)) {
            CommunityServer.say(player, writable(player)
                ? "Warp elevators are OFF. Use /elevator on to enable them."
                : "Saved elevator settings need host review; existing data was preserved.");
            return 0;
        }
        int nowTick = player.level().getServer().getTickCount();
        RuntimeState state = runtimeFor(player);
        if (nowTick < state.cooldownUntilTick) {
            int remaining = state.cooldownUntilTick - nowTick;
            overlay(player, "Elevator cooling down (" + remaining + "t).");
            return 0;
        }
        ServerLevel level = player.level();
        BlockPos source = standingPad(player, level, player.getY(), false);
        if (source == null) {
            overlay(player, "Stand on a wool block atop an iron block.");
            return 0;
        }
        return attemptWarp(player, level, source, direction, state, nowTick, true) ? 1 : 0;
    }

    static int commandStatus(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            return CommunityServer.say(player, "Warp elevators: preserved (unknown saved format; host review required).");
        }
        boolean enabled = isEnabled(player);
        ServerLevel level = player.level();
        BlockPos source = standingPad(player, level, player.getY(), false);
        StringBuilder msg = new StringBuilder();
        msg.append("Warp elevators: ").append(enabled ? "ON" : "OFF");
        if (source != null) {
            Block wool = padBlockAt(level, source);
            String woolName = sanitizeText(wool != null ? wool.getName().getString() : "Wool", 32);
            msg.append(" • Pad: ").append(woolName);
            BlockPos up = wool != null ? findDestination(player, level, source, wool, 1) : null;
            BlockPos down = wool != null ? findDestination(player, level, source, wool, -1) : null;
            msg.append(" • Up: ").append(up != null ? "+" + (up.getY() - source.getY()) + "y" : "none");
            msg.append(" • Down: ").append(down != null ? (down.getY() - source.getY()) + "y" : "none");
        } else {
            msg.append(" • Not standing on a wool+iron pad");
        }
        msg.append(". Commands: /elevator up|down|on|off|status.");
        return CommunityServer.say(player, msg.toString());
    }

    static void tick(MinecraftServer server) {
        int nowTick = server.getTickCount();
        var playerList = server.getPlayerList();
        for (ServerPlayer player : playerList.getPlayers()) {
            tickPlayer(player, nowTick);
        }
        RUNTIME.entrySet().removeIf(entry -> {
            ServerPlayer current = playerList.getPlayer(entry.getKey());
            return current == null || current != entry.getValue().player;
        });
    }

    private static void tickPlayer(ServerPlayer player, int nowTick) {
        UUID id = player.getUUID();
        if (!isCurrentPlayer(player)) {
            RUNTIME.remove(id);
            return;
        }
        RuntimeState state = RUNTIME.computeIfAbsent(id, k -> new RuntimeState());
        ServerLevel level = player.level();
        GameModes.Mode mode = GameModes.current(player);

        var input = player.getLastClientInput();
        boolean curJump = input != null && input.jump();
        boolean curSneak = (input != null && input.shift()) || player.isShiftKeyDown();
        boolean curOnGround = player.onGround();
        double curY = player.getY();

        if (state.player != player || !level.dimension().equals(state.dimension) || mode != state.mode) {
            state.player = player;
            state.dimension = level.dimension();
            state.mode = mode;
            state.prevJump = curJump;
            state.prevSneak = curSneak;
            state.prevOnGround = curOnGround;
            state.prevY = curY;
            return;
        }

        boolean wasJump = state.prevJump;
        boolean wasSneak = state.prevSneak;
        boolean wasOnGround = state.prevOnGround;
        double prevY = state.prevY;

        state.prevJump = curJump;
        state.prevSneak = curSneak;
        state.prevOnGround = curOnGround;
        state.prevY = curY;

        if (!eligible(player) || !isEnabled(player)) return;
        if (nowTick < state.cooldownUntilTick) return;

        boolean jumpInputEdge = curJump && !wasJump;
        boolean jumpMotionEdge = wasOnGround && !curOnGround && (curY - prevY) > JUMP_RISE_THRESHOLD;
        boolean sneakEdge = curSneak && !wasSneak;

        if (jumpInputEdge || jumpMotionEdge) {
            BlockPos source = curOnGround ? standingPad(player, level, curY, true) : null;
            if (source == null && jumpMotionEdge) {
                source = standingPad(player, level, prevY, false);
            }
            if (source != null) {
                attemptWarp(player, level, source, 1, state, nowTick, false);
                return;
            }
        }

        if (sneakEdge) {
            BlockPos source = standingPad(player, level, curY, true);
            if (source != null) {
                attemptWarp(player, level, source, -1, state, nowTick, false);
            }
        }
    }

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(WarpElevators::tick);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            ServerPlayer joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                RUNTIME.remove(id);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> RUNTIME.clear());

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
            dispatcher.register(Commands.literal("elevator")
                .executes(ctx -> commandStatus(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("up").executes(ctx -> commandWarp(ctx.getSource().getPlayerOrException(), 1)))
                .then(Commands.literal("down").executes(ctx -> commandWarp(ctx.getSource().getPlayerOrException(), -1)))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> commandStatus(ctx.getSource().getPlayerOrException())))));
    }
}
