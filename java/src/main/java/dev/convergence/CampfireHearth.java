package dev.convergence;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Campfire Hearth resting comfort: standing near a lit, unobstructed vanilla campfire or soul
 * campfire in Survival or Hardcore grants a bounded Regeneration I buff with subtle particles and
 * strict mode-isolated anti-exploit cooldowns persisted across relog.
 *
 * <p>Distinct from the musical HearthWindow / HearthPostcard features. Purely server-side vanilla+
 * with zero orphan entities and full Java and Bedrock (Geyser) command compatibility.
 */
final class CampfireHearth {
    static final String STATE_KEY = "campfire_hearth_v1";
    static final int FORMAT_VERSION = 1;
    static final String FIELD_FORMAT = "format";
    static final String FIELD_ENABLED = "enabled";
    static final String FIELD_COOLDOWNS = "cooldowns";

    static final int TICK_INTERVAL = 10;
    static final int HEARTH_RADIUS = 4;
    static final int HEARTH_VERTICAL_RADIUS = 2;
    static final double MAX_DISTANCE_SQR = 4.5 * 4.5;
    static final int BUFF_DURATION_TICKS = 120;
    static final int BUFF_AMPLIFIER = 0;
    static final long COOLDOWN_TICKS = 1200L;
    static final long COMBAT_LOCK_TICKS = 200L;
    static final long REFUSAL_RATE_LIMIT_TICKS = 20L;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    private static final String FRIEND_TAG = "convergence_friend";
    private static final String AGENT_TAG = "infinity_agent";

    record Settings(boolean enabled, Map<String, Long> cooldowns) {
        Settings {
            cooldowns = cooldowns == null || cooldowns.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new HashMap<>(cooldowns));
        }
    }

    record CombatKey(UUID playerId, GameModes.Mode mode) {}

    private static final Settings DEFAULT_SETTINGS = new Settings(true, Map.of());
    private static final Settings FAIL_CLOSED_SETTINGS = new Settings(false, Map.of());

    // Retained across disconnect/reconnect to prevent combat-relog bypass; cleared on SERVER_STOPPED.
    private static final Map<CombatKey, Long> COMBAT_UNTIL = new HashMap<>();
    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new HashMap<>();

    private CampfireHearth() {}

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(CampfireHearth::tick);

        ServerLivingEntityEvents.AFTER_DAMAGE.register((living, source, baseDamageTaken, damageTaken, blocked) -> {
            boolean realDamage = damageTaken > 0.0F || (!blocked && baseDamageTaken > 0.0F);
            if (!realDamage) return;
            if (living instanceof ServerPlayer victim && isCurrentPlayer(victim) && ServerMenu.allowed(victim)
                && (source.getEntity() != null || source.getDirectEntity() != null)) {
                recordCombat(victim);
            }
            if (source.getEntity() instanceof ServerPlayer attacker && isCurrentPlayer(attacker)
                && ServerMenu.allowed(attacker)
                && living != attacker && !(living instanceof ArmorStand)
                && !living.entityTags().contains(FRIEND_TAG)
                && !living.entityTags().contains(AGENT_TAG)
                && !attacker.isCreative() && !attacker.isSpectator()) {
                recordCombat(attacker);
            }
        });

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (hand == InteractionHand.MAIN_HAND
                && player instanceof ServerPlayer sp && isCurrentPlayer(sp) && ServerMenu.allowed(sp)
                && entity instanceof LivingEntity target && target != sp && target.isAlive()
                && !(target instanceof ArmorStand)
                && !target.entityTags().contains(FRIEND_TAG)
                && !target.entityTags().contains(AGENT_TAG)
                && !sp.isSpectator() && !sp.isCreative()) {
                recordCombat(sp);
            }
            return InteractionResult.PASS;
        });

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer sp)
                || !isCurrentPlayer(sp) || !ServerMenu.allowed(sp)) {
                return InteractionResult.PASS;
            }
            if (sp.isSpectator() || !sp.isShiftKeyDown()
                || !sp.getMainHandItem().isEmpty() || !sp.getOffhandItem().isEmpty()) {
                return InteractionResult.PASS;
            }
            if (!(world instanceof ServerLevel level) || sp.level() != level || hit == null) {
                return InteractionResult.PASS;
            }
            BlockPos pos = hit.getBlockPos();
            if (!isCandidateAllowed(sp, level, pos)) {
                return InteractionResult.PASS;
            }
            if (!isLitCampfire(level.getBlockState(pos))) {
                return InteractionResult.PASS;
            }
            double distSqr = sp.position().distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (distSqr > MAX_DISTANCE_SQR) {
                return InteractionResult.PASS;
            }
            return attemptRestAt(sp, pos) ? InteractionResult.SUCCESS : InteractionResult.PASS;
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            ServerPlayer active = server.getPlayerList().getPlayer(player.getUUID());
            if (active != null && active != player) return;
            long now = Math.max(0L, server.overworld().getGameTime());
            COMBAT_UNTIL.values().removeIf(until -> until <= now);
            LAST_REFUSAL_TICK.values().removeIf(tick -> tick > now || now - tick >= REFUSAL_RATE_LIMIT_TICKS);
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            COMBAT_UNTIL.clear();
            LAST_REFUSAL_TICK.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("hearth")
                .executes(ctx -> showStatus(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("rest").executes(ctx -> restCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("toggle").executes(ctx -> toggle(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("help").executes(ctx -> showHelp(ctx.getSource().getPlayerOrException())))));
    }

    // ---- Identity, Sanitization & Output ------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    /**
     * Strips Minecraft {@code §.} pairs, stray {@code §}, ISO control characters, Unicode
     * {@link Character#FORMAT} code points, and Bedrock Private Use Area icons ({@code U+E000..U+F8FF}).
     */
    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < input.length()) {
                    int next = input.codePointAt(i);
                    i += Character.charCount(next);
                }
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                continue;
            }
            if (cp >= 0xE000 && cp <= 0xF8FF) {
                continue;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    static String capOverlay(String input) {
        String clean = sanitize(input);
        int count = clean.codePointCount(0, clean.length());
        if (count <= MAX_OVERLAY_CODE_POINTS) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, MAX_OVERLAY_CODE_POINTS));
    }

    private static void notifyPlayer(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        String clean = capOverlay(message);
        CommunityServer.say(p, clean);
        p.sendOverlayMessage(Component.literal(clean));
    }

    private static void notifyRefusal(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        long now = monotonicTick(p);
        Long last = LAST_REFUSAL_TICK.get(p.getUUID());
        if (last != null && now >= last && now - last < REFUSAL_RATE_LIMIT_TICKS) {
            return;
        }
        LAST_REFUSAL_TICK.put(p.getUUID(), now);
        notifyPlayer(p, message);
    }

    private static String formatSeconds(long ticks) {
        if (ticks <= 0L) return "0";
        long clamped = Math.min(ticks, COOLDOWN_TICKS);
        return Long.toString((clamped + 19L) / 20L);
    }

    // ---- Monotonic Clock & Overflow-Safe Math -------------------------------------------------

    static long monotonicTick(ServerPlayer p) {
        if (p == null) return 0L;
        MinecraftServer server = p.level().getServer();
        long tick = server != null ? server.overworld().getGameTime() : p.level().getGameTime();
        return Math.max(0L, tick);
    }

    static long saturatingAdd(long a, long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0L) {
            return a < 0L ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return sum;
    }

    // ---- Mode-Keyed Forward-Compatible Persistence --------------------------------------------

    /**
     * Strictly validates {@code format = 1} ({@link IntTag}), optional {@code enabled} ({@link ByteTag}
     * {@code 0} or {@code 1}), and optional {@code cooldowns} ({@link CompoundTag} of non-empty mode
     * keys mapped to non-negative {@link LongTag}). Unknown or malformed tags fail closed untouched.
     */
    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get(FIELD_FORMAT) instanceof IntTag fmt) || fmt.value() != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(FIELD_ENABLED)) {
            if (!(saved.get(FIELD_ENABLED) instanceof ByteTag raw)) return false;
            if (raw.value() != 0 && raw.value() != 1) return false;
        }
        if (saved.contains(FIELD_COOLDOWNS)) {
            if (!(saved.get(FIELD_COOLDOWNS) instanceof CompoundTag cooldowns)) return false;
            for (String key : cooldowns.keySet()) {
                if (key == null || key.isEmpty()) return false;
                if (!(cooldowns.get(key) instanceof LongTag lt) || lt.value() < 0L) {
                    return false;
                }
            }
        }
        return true;
    }

    static Settings settings(ServerPlayer p) {
        if (p == null) return FAIL_CLOSED_SETTINGS;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return DEFAULT_SETTINGS;
        if (!writable(p)) return FAIL_CLOSED_SETTINGS;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        boolean enabled = !saved.contains(FIELD_ENABLED) || saved.getByteOr(FIELD_ENABLED, (byte) 1) == 1;
        Map<String, Long> cooldowns = new HashMap<>();
        if (saved.contains(FIELD_COOLDOWNS)) {
            CompoundTag cdTag = saved.getCompoundOrEmpty(FIELD_COOLDOWNS);
            for (String key : cdTag.keySet()) {
                if (cdTag.get(key) instanceof LongTag lt && lt.value() >= 0L) {
                    cooldowns.put(key, lt.value());
                }
            }
        }
        return new Settings(enabled, cooldowns);
    }

    static long cooldownUntil(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !writable(p)) return 0L;
        return settings(p).cooldowns().getOrDefault(mode.name(), 0L);
    }

    private static boolean writeState(ServerPlayer p, boolean enabled, Map<String, Long> cooldowns) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !writable(p)) return false;
        CompoundTag root = GameModes.state(p);
        CompoundTag next = root.contains(STATE_KEY)
            ? root.getCompoundOrEmpty(STATE_KEY).copy()
            : new CompoundTag();
        next.putInt(FIELD_FORMAT, FORMAT_VERSION);
        next.putByte(FIELD_ENABLED, (byte) (enabled ? 1 : 0));
        CompoundTag cdTag = next.contains(FIELD_COOLDOWNS)
            ? next.getCompoundOrEmpty(FIELD_COOLDOWNS).copy()
            : new CompoundTag();
        for (Map.Entry<String, Long> entry : cooldowns.entrySet()) {
            String key = entry.getKey();
            long value = entry.getValue() == null ? 0L : Math.max(0L, entry.getValue());
            if (key != null && !key.isEmpty()) {
                cdTag.putLong(key, value);
            }
        }
        next.put(FIELD_COOLDOWNS, cdTag);
        root.put(STATE_KEY, next);
        PlayerPersistence.save(p);
        return true;
    }

    static long remainingCooldownTicks(ServerPlayer p) {
        return remainingCooldownTicks(p, safeMode(p));
    }

    static long remainingCooldownTicks(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !writable(p)) return 0L;
        long now = monotonicTick(p);
        long until = cooldownUntil(p, mode);
        if (until <= now) return 0L;
        return Math.min(until - now, COOLDOWN_TICKS);
    }

    // ---- Mode-Keyed Combat Lock ---------------------------------------------------------------

    static void recordCombat(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p)) return;
        GameModes.Mode mode = safeMode(p);
        if ((mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE)
            || mode != GameModes.of(p.level())) return;
        long until = saturatingAdd(monotonicTick(p), COMBAT_LOCK_TICKS);
        COMBAT_UNTIL.put(new CombatKey(p.getUUID(), mode), until);
    }

    static long remainingCombatLockTicks(ServerPlayer p) {
        return remainingCombatLockTicks(p, safeMode(p));
    }

    static long remainingCombatLockTicks(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null) return 0L;
        Long until = COMBAT_UNTIL.get(new CombatKey(p.getUUID(), mode));
        if (until == null) return 0L;
        long now = monotonicTick(p);
        if (until <= now) return 0L;
        return Math.min(until - now, COMBAT_LOCK_TICKS);
    }

    static boolean isCombatLocked(ServerPlayer p) {
        return remainingCombatLockTicks(p) > 0L;
    }

    static boolean isCombatLocked(ServerPlayer p, GameModes.Mode mode) {
        return remainingCombatLockTicks(p, mode) > 0L;
    }

    static void clearTransientState(UUID id) {
        if (id == null) return;
        COMBAT_UNTIL.keySet().removeIf(key -> key.playerId().equals(id));
        LAST_REFUSAL_TICK.remove(id);
    }

    // ---- Mode, Spatial & Eligibility Guards ---------------------------------------------------

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        try {
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    private static String refusalReason(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p)) {
            return "Campfire Hearth is unavailable right now.";
        }
        if (!p.isAlive() || p.isSpectator()) {
            return "Campfire Hearth requires being alive in Survival.";
        }
        if (p.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) {
            return "Campfire Hearth works in Survival mode only.";
        }
        GameModes.Mode mode = safeMode(p);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) {
            return "Campfire Hearth works in Survival and Hardcore worlds only.";
        }
        if (mode != GameModes.of(p.level())) {
            return "Campfire Hearth paused: player mode does not match current world.";
        }
        if (p.level().getDifficulty() == Difficulty.PEACEFUL) {
            return "Campfire Hearth is disabled on Peaceful difficulty.";
        }
        if (!InfinityJourney.emptyScreen(p)) {
            return "Campfire Hearth: close open menus first.";
        }
        if (p.isSleeping() || p.isPassenger() || p.isUnderWater() || p.isOnFire() || p.isInLava()) {
            return "Campfire Hearth: stand safely out of water, fire, lava, beds, and vehicles.";
        }
        if (!writable(p)) {
            return "Campfire Hearth disabled: saved settings need host review (data preserved).";
        }
        if (!settings(p).enabled()) {
            return "Campfire Hearth is OFF. Use /hearth on to enable.";
        }
        long combat = remainingCombatLockTicks(p, mode);
        if (combat > 0L) {
            return "Campfire Hearth: combat lock " + formatSeconds(combat) + "s remaining.";
        }
        long cooldown = remainingCooldownTicks(p, mode);
        if (cooldown > 0L) {
            return "Campfire Hearth: cooldown " + formatSeconds(cooldown) + "s remaining.";
        }
        if (p.getHealth() >= p.getMaxHealth()) {
            return "Campfire Hearth: health is already full.";
        }
        return null;
    }

    static boolean canReceiveComfort(ServerPlayer p) {
        return refusalReason(p) == null;
    }

    static boolean hasStrongerOrLongerRegen(ServerPlayer p) {
        if (p == null) return false;
        MobEffectInstance existing = p.getEffect(MobEffects.REGENERATION);
        return existing != null && (existing.getAmplifier() > BUFF_AMPLIFIER
            || existing.isInfiniteDuration()
            || (existing.getAmplifier() == BUFF_AMPLIFIER && existing.getDuration() >= BUFF_DURATION_TICKS));
    }

    private static boolean isChunkLoaded(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }

    static boolean isCandidateAllowed(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && isChunkLoaded(level, pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    static boolean isLitCampfire(BlockState state) {
        return state != null
            && state.getBlock() instanceof CampfireBlock
            && (state.is(Blocks.CAMPFIRE) || state.is(Blocks.SOUL_CAMPFIRE))
            && state.hasProperty(CampfireBlock.LIT)
            && state.getValue(CampfireBlock.LIT)
            && state.hasProperty(CampfireBlock.WATERLOGGED)
            && !state.getValue(CampfireBlock.WATERLOGGED);
    }

    static boolean allChunksLoaded(ServerLevel level, Vec3 from, Vec3 to) {
        double sx = Mth.lerp(-1.0E-7, from.x, to.x);
        double sz = Mth.lerp(-1.0E-7, from.z, to.z);
        double ex = Mth.lerp(-1.0E-7, to.x, from.x);
        double ez = Mth.lerp(-1.0E-7, to.z, from.z);
        int minCx = Math.min(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int maxCx = Math.max(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int minCz = Math.min(Mth.floor(sz), Mth.floor(ez)) >> 4;
        int maxCz = Math.max(Mth.floor(sz), Mth.floor(ez)) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) return false;
            }
        }
        return true;
    }

    static boolean hasLineOfSight(ServerPlayer p, ServerLevel level, BlockPos pos) {
        Vec3 eyePos = p.getEyePosition();
        Vec3 targetPos = new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (!allChunksLoaded(level, eyePos, targetPos)) return false;
        HitResult hit = level.clip(new ClipContext(eyePos, targetPos, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        if (hit.getType() == HitResult.Type.MISS) return true;
        return hit instanceof BlockHitResult bhr && bhr.getBlockPos().equals(pos);
    }

    static BlockPos findNearbyLitCampfire(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return null;
        ServerLevel level = p.level();
        BlockPos origin = p.blockPosition();
        Vec3 playerPos = p.position();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos bestPos = null;
        double bestDistSqr = MAX_DISTANCE_SQR + 1.0E-9;

        for (int dy = -HEARTH_VERTICAL_RADIUS; dy <= HEARTH_VERTICAL_RADIUS; dy++) {
            for (int dx = -HEARTH_RADIUS; dx <= HEARTH_RADIUS; dx++) {
                for (int dz = -HEARTH_RADIUS; dz <= HEARTH_RADIUS; dz++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    double distSqr = playerPos.distanceToSqr(
                        cursor.getX() + 0.5, cursor.getY() + 0.5, cursor.getZ() + 0.5);
                    if (distSqr > MAX_DISTANCE_SQR || distSqr >= bestDistSqr) continue;
                    if (!level.isInWorldBounds(cursor) || !level.getWorldBorder().isWithinBounds(cursor)) continue;
                    if (!isChunkLoaded(level, cursor)) continue;
                    if (!isLitCampfire(level.getBlockState(cursor))) continue;
                    if (!level.mayInteract(p, cursor) || !p.mayInteract(level, cursor)) continue;
                    if (!hasLineOfSight(p, level, cursor)) continue;
                    bestDistSqr = distSqr;
                    bestPos = cursor.immutable();
                }
            }
        }
        return bestPos;
    }

    // ---- Tick & Comfort Application -----------------------------------------------------------

    static void tick(MinecraftServer server) {
        if (server == null || server.getTickCount() % TICK_INTERVAL != 0) return;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            tickPlayer(p);
        }
    }

    static boolean tickPlayer(ServerPlayer p) {
        if (!canReceiveComfort(p) || hasStrongerOrLongerRegen(p)) return false;
        BlockPos campfirePos = findNearbyLitCampfire(p);
        if (campfirePos == null) return false;
        return applyComfort(p, campfirePos);
    }

    private static boolean attemptRestAt(ServerPlayer p, BlockPos pos) {
        String reason = refusalReason(p);
        if (reason != null) {
            notifyRefusal(p, reason);
            return false;
        }
        if (hasStrongerOrLongerRegen(p)) {
            notifyRefusal(p, "Campfire Hearth: you already have a stronger or longer Regeneration effect.");
            return false;
        }
        ServerLevel level = p.level();
        if (!isCandidateAllowed(p, level, pos) || !isLitCampfire(level.getBlockState(pos))) {
            return false;
        }
        if (!hasLineOfSight(p, level, pos)) {
            notifyRefusal(p, "Campfire Hearth: a solid block is between you and the campfire.");
            return false;
        }
        return applyComfort(p, pos);
    }

    private static boolean applyComfort(ServerPlayer p, BlockPos campfirePos) {
        if (campfirePos == null || !canReceiveComfort(p) || hasStrongerOrLongerRegen(p)) return false;
        GameModes.Mode mode = safeMode(p);
        if (mode == null) return false;
        ServerLevel level = p.level();
        if (!isCandidateAllowed(p, level, campfirePos)
            || !isLitCampfire(level.getBlockState(campfirePos))
            || p.position().distanceToSqr(campfirePos.getX() + 0.5, campfirePos.getY() + 0.5, campfirePos.getZ() + 0.5)
                > MAX_DISTANCE_SQR
            || !hasLineOfSight(p, level, campfirePos)) {
            return false;
        }

        // Stage and persist mode-keyed cooldown BEFORE granting the buff.
        long until = saturatingAdd(monotonicTick(p), COOLDOWN_TICKS);
        Settings current = settings(p);
        Map<String, Long> nextCooldowns = new HashMap<>(current.cooldowns());
        nextCooldowns.put(mode.name(), until);
        if (!writeState(p, true, nextCooldowns)) return false;

        p.addEffect(new MobEffectInstance(MobEffects.REGENERATION, BUFF_DURATION_TICKS, BUFF_AMPLIFIER, true, true, true));

        if (isChunkLoaded(level, campfirePos)) {
            BlockState state = level.getBlockState(campfirePos);
            SimpleParticleType flame = state.is(Blocks.SOUL_CAMPFIRE)
                ? ParticleTypes.SOUL_FIRE_FLAME
                : ParticleTypes.FLAME;
            level.sendParticles(flame, campfirePos.getX() + 0.5, campfirePos.getY() + 0.75, campfirePos.getZ() + 0.5,
                4, 0.2, 0.2, 0.2, 0.01);
        }
        level.sendParticles(ParticleTypes.HEART, p.getX(), p.getY() + 1.2, p.getZ(),
            2, 0.25, 0.2, 0.25, 0.01);

        notifyPlayer(p, "Campfire Hearth warmth restores you (Regeneration I, 6s).");
        return true;
    }

    // ---- Commands (Java & Bedrock/Geyser Friendly) --------------------------------------------

    static int restCommand(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        String reason = refusalReason(p);
        if (reason != null) {
            notifyRefusal(p, reason);
            return 0;
        }
        if (hasStrongerOrLongerRegen(p)) {
            notifyRefusal(p, "Campfire Hearth: you already have a stronger or longer Regeneration effect.");
            return 0;
        }
        BlockPos campfirePos = findNearbyLitCampfire(p);
        if (campfirePos == null) {
            notifyRefusal(p, "Campfire Hearth: move within 4 blocks of a lit, unobstructed campfire.");
            return 0;
        }
        return applyComfort(p, campfirePos) ? 1 : 0;
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        if (!writable(p)) {
            notifyPlayer(p, "Campfire Hearth disabled: saved settings need host review (data preserved).");
            return 0;
        }
        Settings current = settings(p);
        if (current.enabled() == enabled) {
            notifyPlayer(p, enabled
                ? "Campfire Hearth is already ON."
                : "Campfire Hearth is already OFF.");
            return 1;
        }
        if (!writeState(p, enabled, current.cooldowns())) return 0;
        notifyPlayer(p, enabled
            ? "Campfire Hearth ON · resting near lit campfires grants Regeneration I."
            : "Campfire Hearth OFF · campfire comfort is paused.");
        return 1;
    }

    static int toggle(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        if (!writable(p)) {
            notifyPlayer(p, "Campfire Hearth disabled: saved settings need host review (data preserved).");
            return 0;
        }
        return setEnabled(p, !settings(p).enabled());
    }

    static int showStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        if (!writable(p)) {
            notifyPlayer(p, "Campfire Hearth OFF · saved settings need host review (data preserved).");
            return 1;
        }
        Settings current = settings(p);
        GameModes.Mode mode = safeMode(p);
        String stateLabel = current.enabled() ? "ON" : "OFF";
        String detail;
        if (!current.enabled()) {
            detail = "paused";
        } else if (p.level().getDifficulty() == Difficulty.PEACEFUL) {
            detail = "Peaceful (disabled)";
        } else if (p.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) {
            detail = "Survival only";
        } else if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) {
            detail = "Survival/Hardcore only";
        } else if (mode != GameModes.of(p.level())) {
            detail = "world mismatch";
        } else {
            long combat = remainingCombatLockTicks(p, mode);
            long cooldown = remainingCooldownTicks(p, mode);
            if (combat > 0L) {
                detail = "combat lock " + formatSeconds(combat) + "s";
            } else if (cooldown > 0L) {
                detail = "cooldown " + formatSeconds(cooldown) + "s";
            } else if (p.getHealth() >= p.getMaxHealth()) {
                detail = "full health";
            } else {
                detail = "ready";
            }
        }
        notifyPlayer(p, "Campfire Hearth " + stateLabel + " · " + detail + " · /hearth help");
        return 1;
    }

    static int showHelp(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        String clean = sanitize(
            "Campfire Hearth resting comfort (distinct from musical HearthWindow/HearthPostcard): "
                + "stand within 4 blocks of a lit campfire (or sneak + empty hands click it) in Survival/Hardcore "
                + "for Regeneration I (6s, 60s cooldown per mode). "
                + "Commands: /hearth · /hearth status · /hearth rest · /hearth on · /hearth off · /hearth toggle · /hearth help.");
        CommunityServer.say(p, clean);
        p.sendOverlayMessage(Component.literal(capOverlay(
            "Campfire Hearth: /hearth status · rest · on · off · toggle · help")));
        return 1;
    }
}
