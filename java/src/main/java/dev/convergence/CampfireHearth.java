package dev.convergence;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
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
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Campfire Hearth resting comfort: injured players standing near a lit, unobstructed vanilla
 * campfire or soul campfire in recognized Survival or Hardcore dimensions receive a bounded
 * Regeneration I buff with distinct subtle particles/sound and strict mode-isolated anti-exploit
 * cooldowns verified on disk before applying the effect.
 *
 * <p>Distinct from the musical HearthWindow / HearthPostcard features. Purely server-side vanilla+
 * with zero orphan entities and full Java and Bedrock (Geyser) command compatibility.
 */
final class CampfireHearth {
    static final String STATE_KEY = "campfire_hearth_v1";
    static final int FORMAT_VERSION = 1;
    static final String FIELD_FORMAT = "format";
    static final String FIELD_ENABLED = "enabled";
    static final String FIELD_ENABLED_MODES = "enabled_modes";
    static final String FIELD_COOLDOWNS = "cooldowns";

    static final Set<String> ALLOWED_TOP_KEYS = Set.of(
        FIELD_FORMAT, FIELD_ENABLED, FIELD_ENABLED_MODES, FIELD_COOLDOWNS);
    static final Set<String> VALID_MODE_NAMES = Collections.unmodifiableSet(
        Arrays.stream(GameModes.Mode.values()).map(Enum::name).collect(Collectors.toSet()));

    static final int TICK_INTERVAL = 10;
    static final int HEARTH_RADIUS = 4;
    static final int HEARTH_VERTICAL_RADIUS = 2;
    static final double MAX_DISTANCE_SQR = 4.5 * 4.5;
    static final int BUFF_DURATION_TICKS = 120;
    static final int BUFF_AMPLIFIER = 0;
    static final long COOLDOWN_TICKS = 1200L;
    static final long COMBAT_LOCK_TICKS = 200L;
    static final long REFUSAL_RATE_LIMIT_TICKS = 20L;
    static final long SAVE_RETRY_BACKOFF_TICKS = 60L;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    private static final String FRIEND_TAG = "convergence_friend";
    private static final String AGENT_TAG = "infinity_agent";
    private static final String PROTECTED_AREA_MSG = "Campfire Hearth: nearby campfire is in a protected area.";
    private static final String SAVE_FAILED_MSG = "Campfire Hearth · save failed; please try again.";

    private static final Set<String> SURVIVAL_DIMENSIONS = Set.of(
        "minecraft:overworld",
        "minecraft:the_nether",
        "minecraft:the_end",
        "convergence:survival");
    private static final String HARDCORE_DIMENSION = "convergence:hardcore";

    @FunctionalInterface
    interface EffectApplier {
        boolean apply(ServerPlayer player, MobEffectInstance effect);
    }

    @FunctionalInterface
    interface InteractionChecker {
        boolean mayInteract(ServerPlayer player, ServerLevel level, BlockPos pos);
    }

    interface PlayerStore {
        void save(ServerPlayer p) throws IOException;
        CompoundTag read(ServerPlayer p) throws IOException;
    }

    static final PlayerStore VANILLA_STORE = new PlayerStore() {
        @Override public void save(ServerPlayer p) { PlayerPersistence.save(p); }
        @Override public CompoundTag read(ServerPlayer p) throws IOException {
            Path file = GameModes.savedPlayerFile(p.level().getServer(), p.getUUID());
            return NbtIo.readCompressed(file, NbtAccounter.create(64L * 1024L * 1024L));
        }
    };

    record Settings(boolean enabled, Map<String, Long> cooldowns) {
        Settings {
            cooldowns = cooldowns == null || cooldowns.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new HashMap<>(cooldowns));
        }
    }

    record CombatKey(UUID playerId, GameModes.Mode mode) {}

    record NearbyCampfire(BlockPos pos, boolean protectedArea) {}

    record Eligibility(String statusLabel, String refusalMessage, boolean eligible) {}

    private static final InteractionChecker DEFAULT_INTERACTION_CHECKER =
        (p, level, pos) -> level.mayInteract(p, pos) && p.mayInteract(level, pos);

    private static final Settings DEFAULT_SETTINGS = new Settings(true, Map.of());
    private static final Settings FAIL_CLOSED_SETTINGS = new Settings(false, Map.of());

    // Retained across disconnect/reconnect to prevent combat-relog bypass; cleared on SERVER_STOPPED.
    private static final Map<CombatKey, Long> COMBAT_UNTIL = new HashMap<>();
    private static final Map<CombatKey, Long> LAST_REFUSAL_TICK = new HashMap<>();
    private static final Map<CombatKey, Long> SAVE_BACKOFF_UNTIL = new HashMap<>();

    private CampfireHearth() {}

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(CampfireHearth::tick);

        ServerLivingEntityEvents.AFTER_DAMAGE.register((living, source, baseDamageTaken, damageTaken, blocked) -> {
            // Keep real combat detection on blocked shield hits (baseDamageTaken > 0), ignore zero-base hits.
            boolean realDamage = damageTaken > 0.0F || baseDamageTaken > 0.0F;
            if (!realDamage) return;
            if (living instanceof ServerPlayer victim
                && (source.getEntity() != null || source.getDirectEntity() != null)) {
                recordCombat(victim);
            }
            recordOutgoingCombat(source.getEntity(), living);
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) ->
            recordOutgoingCombat(source.getEntity(), entity));

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (hand == InteractionHand.MAIN_HAND
                && entity instanceof LivingEntity target && target.isAlive() && !target.isInvulnerable()) {
                recordOutgoingCombat(player, target);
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
            GameModes.Mode mode = safeMode(sp);
            if ((mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE)
                || mode != GameModes.of(level)
                || !isAllowedDimension(level, mode)
                || sp.gameMode.getGameModeForPlayer() != GameType.SURVIVAL
                || level.getDifficulty() == Difficulty.PEACEFUL
                || !writable(sp)
                || !isEnabled(sp, mode)) {
                return InteractionResult.PASS;
            }
            BlockPos pos = hit.getBlockPos();
            if (!isWithinHearthRange(sp, pos)
                || !isWithinPackedBounds(pos)
                || !level.isInWorldBounds(pos)
                || !level.getWorldBorder().isWithinBounds(pos)
                || !isChunkLoaded(level, pos)
                || !isLitCampfire(level.getBlockState(pos))) {
                return InteractionResult.PASS;
            }
            if (!DEFAULT_INTERACTION_CHECKER.mayInteract(sp, level, pos)) {
                if (hasLineOfSight(sp, level, pos)) {
                    notifyRefusal(sp, mode, PROTECTED_AREA_MSG);
                }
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
            SAVE_BACKOFF_UNTIL.values().removeIf(until -> until <= now);
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            COMBAT_UNTIL.clear();
            LAST_REFUSAL_TICK.clear();
            SAVE_BACKOFF_UNTIL.clear();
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

    // ---- Identity, Dimensions, Sanitization & Output ------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected()
            && p.connection != null && p.connection.isAcceptingMessages()
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static boolean isAllowedDimensionId(String dimId, GameModes.Mode mode) {
        if (dimId == null || mode == null) return false;
        return switch (mode) {
            case SURVIVAL -> SURVIVAL_DIMENSIONS.contains(dimId);
            case HARDCORE -> HARDCORE_DIMENSION.equals(dimId);
            default -> false;
        };
    }

    static boolean isAllowedDimension(ServerLevel level, GameModes.Mode mode) {
        return level != null && isAllowedDimensionId(level.dimension().identifier().toString(), mode);
    }

    static boolean isKnownModeDimensionId(String dimId, GameModes.Mode mode) {
        if (dimId == null || mode == null) return false;
        if (mode == GameModes.Mode.SURVIVAL) {
            return SURVIVAL_DIMENSIONS.contains(dimId);
        }
        return ("convergence:" + mode.name().toLowerCase(Locale.ROOT)).equals(dimId);
    }

    static boolean isKnownModeDimension(ServerLevel level, GameModes.Mode mode) {
        return level != null && isKnownModeDimensionId(level.dimension().identifier().toString(), mode);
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

    private static void notifyOverlay(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(capOverlay(message)));
    }

    private static void notifyPlayer(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        String clean = capOverlay(message);
        CommunityServer.say(p, clean);
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(clean));
    }

    private static void notifyRefusal(ServerPlayer p, GameModes.Mode mode, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return;
        long now = monotonicTick(p);
        CombatKey key = new CombatKey(p.getUUID(), mode);
        Long last = LAST_REFUSAL_TICK.get(key);
        if (last != null && now >= last && now - last < REFUSAL_RATE_LIMIT_TICKS) {
            return;
        }
        LAST_REFUSAL_TICK.put(key, now);
        notifyPlayer(p, message);
    }

    /** Overflow-safe human-readable duration formatting with no clamped ceiling until {@code >99h}. */
    static String formatDuration(long ticks) {
        if (ticks <= 0L) return "0s";
        long secs = ticks / 20L + (ticks % 20L == 0L ? 0L : 1L);
        if (secs <= 60L) return secs + "s";
        if (secs < 3600L) {
            long mins = secs / 60L;
            long rem = secs % 60L;
            return rem > 0L ? mins + "m " + rem + "s" : mins + "m";
        }
        if (secs < 360000L) {
            long hours = secs / 3600L;
            long mins = (secs % 3600L) / 60L;
            return mins > 0L ? hours + "h " + mins + "m" : hours + "h";
        }
        return ">99h";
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

    // ---- Mode-Keyed Forward-Compatible Persistence & Verification -----------------------------

    /**
     * Strictly validates {@code format = 1} ({@link IntTag}), top-level key allowlist, optional
     * legacy {@code enabled} ({@link ByteTag} {@code 0}/{@code 1}), optional {@code enabled_modes}
     * ({@link CompoundTag} of valid mode names mapped to {@link ByteTag} {@code 0}/{@code 1}), and
     * optional {@code cooldowns} ({@link CompoundTag} of valid mode names mapped to non-negative
     * {@link LongTag}). Unknown or malformed tags fail closed untouched.
     */
    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        for (String topKey : saved.keySet()) {
            if (!ALLOWED_TOP_KEYS.contains(topKey)) return false;
        }
        if (!(saved.get(FIELD_FORMAT) instanceof IntTag fmt) || fmt.value() != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(FIELD_ENABLED)) {
            if (!(saved.get(FIELD_ENABLED) instanceof ByteTag raw)) return false;
            if (raw.value() != 0 && raw.value() != 1) return false;
        }
        if (saved.contains(FIELD_ENABLED_MODES)) {
            if (!(saved.get(FIELD_ENABLED_MODES) instanceof CompoundTag enabledModes)) return false;
            for (String key : enabledModes.keySet()) {
                if (key == null || !VALID_MODE_NAMES.contains(key)) return false;
                if (!(enabledModes.get(key) instanceof ByteTag raw)
                    || (raw.value() != 0 && raw.value() != 1)) {
                    return false;
                }
            }
        }
        if (saved.contains(FIELD_COOLDOWNS)) {
            if (!(saved.get(FIELD_COOLDOWNS) instanceof CompoundTag cooldowns)) return false;
            for (String key : cooldowns.keySet()) {
                if (key == null || !VALID_MODE_NAMES.contains(key)) return false;
                if (!(cooldowns.get(key) instanceof LongTag lt) || lt.value() < 0L) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean isEnabled(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !writable(p)) return false;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        if (saved.contains(FIELD_ENABLED_MODES)) {
            CompoundTag enabledModes = saved.getCompoundOrEmpty(FIELD_ENABLED_MODES);
            if (enabledModes.contains(mode.name())) {
                return enabledModes.getByteOr(mode.name(), (byte) 1) == 1;
            }
        }
        if (saved.contains(FIELD_ENABLED)) {
            return saved.getByteOr(FIELD_ENABLED, (byte) 1) == 1;
        }
        return true;
    }

    static Settings settings(ServerPlayer p) {
        return settings(p, safeMode(p));
    }

    static Settings settings(ServerPlayer p, GameModes.Mode mode) {
        if (p == null) return FAIL_CLOSED_SETTINGS;
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return DEFAULT_SETTINGS;
        if (!writable(p)) return FAIL_CLOSED_SETTINGS;
        CompoundTag saved = root.getCompoundOrEmpty(STATE_KEY);
        boolean enabled = mode != null && isEnabled(p, mode);
        Map<String, Long> cooldowns = new HashMap<>();
        if (saved.contains(FIELD_COOLDOWNS)) {
            CompoundTag cdTag = saved.getCompoundOrEmpty(FIELD_COOLDOWNS);
            for (String key : cdTag.keySet()) {
                if (VALID_MODE_NAMES.contains(key)
                    && cdTag.get(key) instanceof LongTag lt && lt.value() >= 0L) {
                    cooldowns.put(key, lt.value());
                }
            }
        }
        return new Settings(enabled, cooldowns);
    }

    static long cooldownUntil(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !writable(p)) return 0L;
        return settings(p, mode).cooldowns().getOrDefault(mode.name(), 0L);
    }

    static boolean isSaveBackedOff(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null) return false;
        Long until = SAVE_BACKOFF_UNTIL.get(new CombatKey(p.getUUID(), mode));
        return until != null && monotonicTick(p) < until;
    }

    private static void recordSaveBackoff(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null) return;
        SAVE_BACKOFF_UNTIL.put(
            new CombatKey(p.getUUID(), mode),
            saturatingAdd(monotonicTick(p), SAVE_RETRY_BACKOFF_TICKS));
    }

    private static void restoreTag(CompoundTag root, Tag prevTag) {
        if (prevTag == null) {
            root.remove(STATE_KEY);
        } else {
            root.put(STATE_KEY, prevTag);
        }
    }

    private static boolean writeStateVerified(ServerPlayer p, GameModes.Mode mode,
                                              Boolean modeEnabled, Map<String, Long> cooldowns,
                                              PlayerStore store) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !writable(p) || mode == null) {
            return false;
        }
        PlayerStore activeStore = store != null ? store : VANILLA_STORE;
        CompoundTag root = GameModes.state(p);
        Tag prevTag = root.contains(STATE_KEY) ? root.get(STATE_KEY).copy() : null;

        CompoundTag expected = root.contains(STATE_KEY)
            ? root.getCompoundOrEmpty(STATE_KEY).copy()
            : new CompoundTag();
        expected.putInt(FIELD_FORMAT, FORMAT_VERSION);
        if (modeEnabled != null) {
            CompoundTag emTag = expected.contains(FIELD_ENABLED_MODES)
                ? expected.getCompoundOrEmpty(FIELD_ENABLED_MODES).copy()
                : new CompoundTag();
            emTag.putByte(mode.name(), (byte) (modeEnabled ? 1 : 0));
            expected.put(FIELD_ENABLED_MODES, emTag);
        }
        if (cooldowns != null) {
            CompoundTag cdTag = expected.contains(FIELD_COOLDOWNS)
                ? expected.getCompoundOrEmpty(FIELD_COOLDOWNS).copy()
                : new CompoundTag();
            for (Map.Entry<String, Long> entry : cooldowns.entrySet()) {
                String key = entry.getKey();
                long value = entry.getValue() == null ? 0L : Math.max(0L, entry.getValue());
                if (key != null && VALID_MODE_NAMES.contains(key)) {
                    cdTag.putLong(key, value);
                }
            }
            expected.put(FIELD_COOLDOWNS, cdTag);
        }

        root.put(STATE_KEY, expected.copy());
        try {
            activeStore.save(p);
            CompoundTag disk = activeStore.read(p);
            Tag diskState = disk != null ? disk.getCompoundOrEmpty("InfinityModes").get(STATE_KEY) : null;
            if (!Objects.equals(expected, diskState)) {
                restoreTag(root, prevTag);
                recordSaveBackoff(p, mode);
                return false;
            }
            SAVE_BACKOFF_UNTIL.remove(new CombatKey(p.getUUID(), mode));
            return true;
        } catch (IOException | RuntimeException failure) {
            restoreTag(root, prevTag);
            recordSaveBackoff(p, mode);
            return false;
        }
    }

    static long remainingCooldownTicks(ServerPlayer p) {
        return remainingCooldownTicks(p, safeMode(p));
    }

    static long remainingCooldownTicks(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !writable(p)) return 0L;
        long now = monotonicTick(p);
        long until = cooldownUntil(p, mode);
        return until > now ? (until - now) : 0L;
    }

    // ---- Mode-Keyed Combat Lock ---------------------------------------------------------------

    static boolean isCombatTargetExcluded(ServerPlayer attacker, LivingEntity target) {
        return target == null
            || target == attacker
            || target.level() != attacker.level()
            || target instanceof ArmorStand
            || target.entityTags().contains(FRIEND_TAG)
            || target.entityTags().contains(AGENT_TAG)
            || (target instanceof TamableAnimal pet && pet.isTame())
            || (target instanceof ServerPlayer other
                && (other.isCreative() || other.isSpectator() || !attacker.canHarmPlayer(other)));
    }

    private static void recordOutgoingCombat(Entity rawAttacker, LivingEntity target) {
        if (!(rawAttacker instanceof ServerPlayer attacker)
            || !isCurrentPlayer(attacker)
            || !attacker.isAlive()
            || attacker.gameMode.getGameModeForPlayer() != GameType.SURVIVAL
            || isCombatTargetExcluded(attacker, target)) {
            return;
        }
        recordCombat(attacker);
    }

    static void recordCombat(ServerPlayer p) {
        // Deliberately excludes ServerMenu.allowed(p) so combat during a mode-switch countdown still locks.
        if (!isCurrentPlayer(p)
            || !p.isAlive()
            || p.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) {
            return;
        }
        GameModes.Mode mode = safeMode(p);
        if ((mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE)
            || mode != GameModes.of(p.level())
            || !isAllowedDimension(p.level(), mode)) {
            return;
        }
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
        return until > now ? Math.min(until - now, COMBAT_LOCK_TICKS) : 0L;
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
        LAST_REFUSAL_TICK.keySet().removeIf(key -> key.playerId().equals(id));
        SAVE_BACKOFF_UNTIL.keySet().removeIf(key -> key.playerId().equals(id));
    }

    // ---- Mode, Spatial & Eligibility Guards ---------------------------------------------------

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        CompoundTag st = GameModes.state(p);
        if (st == null || (st.contains("active") && !(st.get("active") instanceof StringTag))) {
            return null;
        }
        try {
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    static Eligibility assessEligibility(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p)) {
            return new Eligibility("unavailable", "Hearth unavailable right now.", false);
        }
        if (!p.isAlive() || p.isSpectator()) {
            return new Eligibility("unavailable", "Hearth requires being alive in Survival.", false);
        }
        if (p.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) {
            return new Eligibility("Survival only", "Hearth works in Survival only.", false);
        }
        GameModes.Mode mode = safeMode(p);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) {
            return new Eligibility("Survival/Hardcore only", "Hearth works in Survival/Hardcore only.", false);
        }
        if (mode != GameModes.of(p.level()) || !isAllowedDimension(p.level(), mode)) {
            return new Eligibility("unsupported dimension", "Hearth · unsupported dimension.", false);
        }
        if (p.level().getDifficulty() == Difficulty.PEACEFUL) {
            return new Eligibility("Peaceful", "Hearth disabled on Peaceful.", false);
        }
        if (!InfinityJourney.emptyScreen(p)) {
            return new Eligibility("open menu", "Hearth · close open menus first.", false);
        }
        if (p.isSleeping()) {
            return new Eligibility("sleeping", "Hearth · wake up before resting.", false);
        }
        if (p.isPassenger()) {
            return new Eligibility("riding", "Hearth · dismount before resting.", false);
        }
        if (p.isUnderWater()) {
            return new Eligibility("underwater", "Hearth · step out of water.", false);
        }
        if (p.isOnFire()) {
            return new Eligibility("burning", "Hearth · put out the fire first.", false);
        }
        if (p.isInLava()) {
            return new Eligibility("in lava", "Hearth · step out of lava.", false);
        }
        if (!writable(p)) {
            return new Eligibility("saved data invalid", "Campfire Hearth OFF · saved data invalid (preserved).", false);
        }
        if (!isEnabled(p, mode)) {
            return new Eligibility("paused", "Hearth OFF · use /hearth on.", false);
        }
        long combat = remainingCombatLockTicks(p, mode);
        if (combat > 0L) {
            String dur = formatDuration(combat);
            return new Eligibility("combat " + dur, "Hearth · combat lock " + dur + ".", false);
        }
        long cooldown = remainingCooldownTicks(p, mode);
        if (cooldown > 0L) {
            String dur = formatDuration(cooldown);
            return new Eligibility("cooldown " + dur, "Hearth · cooldown " + dur + ".", false);
        }
        if (p.getHealth() >= p.getMaxHealth()) {
            return new Eligibility("full health", "Hearth · health already full.", false);
        }
        if (hasStrongerOrLongerRegen(p)) {
            return new Eligibility("stronger Regen", "Hearth · stronger Regen already active.", false);
        }
        return new Eligibility("ready", null, true);
    }

    static boolean canReceiveComfort(ServerPlayer p) {
        return assessEligibility(p).eligible();
    }

    static boolean hasStrongerOrLongerRegen(ServerPlayer p) {
        if (p == null) return false;
        MobEffectInstance existing = p.getEffect(MobEffects.REGENERATION);
        return existing != null && (existing.getAmplifier() > BUFF_AMPLIFIER
            || existing.isInfiniteDuration()
            || (existing.getAmplifier() == BUFF_AMPLIFIER && existing.getDuration() >= BUFF_DURATION_TICKS));
    }

    private static boolean isComfortEffectInstalled(ServerPlayer p) {
        MobEffectInstance cur = p.getEffect(MobEffects.REGENERATION);
        return cur != null
            && cur.getAmplifier() == BUFF_AMPLIFIER
            && cur.getDuration() >= BUFF_DURATION_TICKS - 1;
    }

    static boolean isWithinPackedBounds(BlockPos pos) {
        return pos != null
            && pos.getX() >= -30_000_000 && pos.getX() <= 29_999_999
            && pos.getZ() >= -30_000_000 && pos.getZ() <= 29_999_999
            && pos.getY() >= -2048 && pos.getY() <= 2047;
    }

    private static boolean isChunkLoaded(ServerLevel level, BlockPos pos) {
        return isWithinPackedBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }

    static boolean isWithinHearthRange(ServerPlayer p, BlockPos pos) {
        if (p == null || pos == null) return false;
        BlockPos origin = p.blockPosition();
        if (Math.abs(pos.getY() - origin.getY()) > HEARTH_VERTICAL_RADIUS) {
            return false;
        }
        double dx = (pos.getX() + 0.5) - p.getX();
        double dy = (pos.getY() + 0.5) - p.getY();
        double dz = (pos.getZ() + 0.5) - p.getZ();
        double horizSqr = dx * dx + dz * dz;
        if (horizSqr > (double) HEARTH_RADIUS * HEARTH_RADIUS) {
            return false;
        }
        return horizSqr + dy * dy <= MAX_DISTANCE_SQR;
    }

    static boolean isCandidateAllowed(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return isWithinPackedBounds(pos)
            && level.isInWorldBounds(pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && isChunkLoaded(level, pos)
            && DEFAULT_INTERACTION_CHECKER.mayInteract(p, level, pos);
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
        if (level == null || from == null || to == null) return false;
        Boolean unloaded = BlockGetter.traverseBlocks(
            from,
            to,
            level,
            (lvl, pos) -> (!isWithinPackedBounds(pos)
                || lvl.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null)
                ? Boolean.TRUE
                : null,
            lvl -> Boolean.FALSE
        );
        return !Boolean.TRUE.equals(unloaded);
    }

    static boolean hasLineOfSight(ServerPlayer p, ServerLevel level, BlockPos pos) {
        Vec3 eyePos = p.getEyePosition();
        Vec3 targetPos = new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (!allChunksLoaded(level, eyePos, targetPos)) return false;
        HitResult hit = level.clip(new ClipContext(eyePos, targetPos, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        if (hit.getType() == HitResult.Type.MISS) return true;
        return hit instanceof BlockHitResult bhr && bhr.getBlockPos().equals(pos);
    }

    static NearbyCampfire scanNearbyLitCampfire(ServerPlayer p, InteractionChecker checker) {
        if (!isCurrentPlayer(p)) return null;
        InteractionChecker interaction = checker != null ? checker : DEFAULT_INTERACTION_CHECKER;
        ServerLevel level = p.level();
        BlockPos origin = p.blockPosition();
        Vec3 playerPos = p.position();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos bestInteractable = null;
        double bestInteractableDistSqr = MAX_DISTANCE_SQR + 1.0E-9;
        BlockPos bestProtected = null;
        double bestProtectedDistSqr = MAX_DISTANCE_SQR + 1.0E-9;

        for (int dy = -HEARTH_VERTICAL_RADIUS; dy <= HEARTH_VERTICAL_RADIUS; dy++) {
            for (int dx = -HEARTH_RADIUS; dx <= HEARTH_RADIUS; dx++) {
                for (int dz = -HEARTH_RADIUS; dz <= HEARTH_RADIUS; dz++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (!isWithinHearthRange(p, cursor)) continue;
                    double distSqr = playerPos.distanceToSqr(
                        cursor.getX() + 0.5, cursor.getY() + 0.5, cursor.getZ() + 0.5);
                    if (bestInteractable != null && distSqr >= bestInteractableDistSqr) continue;
                    if (!isWithinPackedBounds(cursor) || !level.isInWorldBounds(cursor)
                        || !level.getWorldBorder().isWithinBounds(cursor)) continue;
                    if (!isChunkLoaded(level, cursor)) continue;
                    if (!isLitCampfire(level.getBlockState(cursor))) continue;
                    if (!hasLineOfSight(p, level, cursor)) continue;
                    if (interaction.mayInteract(p, level, cursor)) {
                        if (distSqr < bestInteractableDistSqr) {
                            bestInteractableDistSqr = distSqr;
                            bestInteractable = cursor.immutable();
                        }
                    } else if (bestInteractable == null && distSqr < bestProtectedDistSqr) {
                        bestProtectedDistSqr = distSqr;
                        bestProtected = cursor.immutable();
                    }
                }
            }
        }
        if (bestInteractable != null) return new NearbyCampfire(bestInteractable, false);
        if (bestProtected != null) return new NearbyCampfire(bestProtected, true);
        return null;
    }

    static BlockPos findNearbyLitCampfire(ServerPlayer p) {
        NearbyCampfire found = scanNearbyLitCampfire(p, DEFAULT_INTERACTION_CHECKER);
        return found != null && !found.protectedArea() ? found.pos() : null;
    }

    // ---- Tick & Comfort Application -----------------------------------------------------------

    static void tick(MinecraftServer server) {
        if (server == null || server.getTickCount() % TICK_INTERVAL != 0) return;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            tickPlayer(p);
        }
    }

    static boolean tickPlayer(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !p.connection.hasClientLoaded() || isSaveBackedOff(p, safeMode(p))) {
            return false;
        }
        if (!canReceiveComfort(p)) return false;
        BlockPos campfirePos = findNearbyLitCampfire(p);
        if (campfirePos == null) return false;
        return applyComfort(p, campfirePos, true);
    }

    private static boolean attemptRestAt(ServerPlayer p, BlockPos pos) {
        GameModes.Mode mode = safeMode(p);
        Eligibility elig = assessEligibility(p);
        if (!elig.eligible()) {
            notifyRefusal(p, mode, elig.refusalMessage());
            return false;
        }
        ServerLevel level = p.level();
        if (!isCandidateAllowed(p, level, pos) || !isLitCampfire(level.getBlockState(pos))) {
            return false;
        }
        if (!hasLineOfSight(p, level, pos)) {
            notifyRefusal(p, mode, "Hearth · campfire view is blocked.");
            return false;
        }
        return applyComfort(p, pos, false);
    }

    private static void rollbackStagedCooldown(ServerPlayer p, GameModes.Mode mode,
                                               long stagedUntil, Long prevModeCooldown,
                                               boolean hadStateBefore, PlayerStore activeStore) {
        if (!isCurrentPlayer(p) || mode == null) return;
        CompoundTag root = GameModes.state(p);
        if (!(root.get(STATE_KEY) instanceof CompoundTag liveTag)) return;
        if (!(liveTag.get(FIELD_COOLDOWNS) instanceof CompoundTag liveCd)) return;
        if (!(liveCd.get(mode.name()) instanceof LongTag lt) || lt.value() != stagedUntil) return;

        CompoundTag reverted = liveTag.copy();
        CompoundTag revertedCd = liveCd.copy();
        if (prevModeCooldown != null) {
            revertedCd.putLong(mode.name(), Math.max(0L, prevModeCooldown));
        } else {
            revertedCd.remove(mode.name());
        }
        if (revertedCd.keySet().isEmpty()) {
            reverted.remove(FIELD_COOLDOWNS);
        } else {
            reverted.put(FIELD_COOLDOWNS, revertedCd);
        }

        if (!hadStateBefore && !reverted.contains(FIELD_ENABLED)
            && !reverted.contains(FIELD_ENABLED_MODES) && revertedCd.keySet().isEmpty()) {
            root.remove(STATE_KEY);
        } else {
            root.put(STATE_KEY, reverted);
        }

        try {
            activeStore.save(p);
            activeStore.read(p);
        } catch (IOException | RuntimeException ignored) {
            // Keep reverted live state without clobbering unrelated changes; backoff prevents save spam.
        }
        recordSaveBackoff(p, mode);
    }

    static boolean applyComfort(ServerPlayer p, BlockPos campfirePos, boolean passive) {
        return applyComfort(p, campfirePos, passive, ServerPlayer::addEffect, VANILLA_STORE);
    }

    static boolean applyComfort(ServerPlayer p, BlockPos campfirePos, boolean passive, EffectApplier applier) {
        return applyComfort(p, campfirePos, passive, applier, VANILLA_STORE);
    }

    static boolean applyComfort(ServerPlayer p, BlockPos campfirePos, boolean passive,
                                EffectApplier applier, PlayerStore store) {
        if (campfirePos == null || !canReceiveComfort(p)) return false;
        GameModes.Mode mode = safeMode(p);
        if (mode == null) return false;
        ServerLevel level = p.level();
        if (!isCandidateAllowed(p, level, campfirePos)
            || !isLitCampfire(level.getBlockState(campfirePos))
            || !isWithinHearthRange(p, campfirePos)
            || !hasLineOfSight(p, level, campfirePos)) {
            return false;
        }

        boolean isSoul = level.getBlockState(campfirePos).is(Blocks.SOUL_CAMPFIRE);
        MobEffectInstance effect = new MobEffectInstance(
            MobEffects.REGENERATION, BUFF_DURATION_TICKS, BUFF_AMPLIFIER, true, true, true);
        // Pre-check before touching NBT or saving cooldown.
        if (!p.canBeAffected(effect)) {
            return false;
        }

        PlayerStore activeStore = store != null ? store : VANILLA_STORE;
        CompoundTag root = GameModes.state(p);
        boolean hadStateBefore = root.contains(STATE_KEY);
        Settings current = settings(p, mode);
        Long prevModeCooldown = current.cooldowns().get(mode.name());
        long stagedUntil = saturatingAdd(monotonicTick(p), COOLDOWN_TICKS);

        // Save-before-buff: persist and verify mode-keyed cooldown BEFORE applying the effect.
        Map<String, Long> nextCooldowns = new HashMap<>(current.cooldowns());
        nextCooldowns.put(mode.name(), stagedUntil);
        if (!writeStateVerified(p, mode, null, nextCooldowns, activeStore)) {
            if (!passive) {
                notifyRefusal(p, mode, SAVE_FAILED_MSG);
            }
            return false;
        }

        boolean applied;
        try {
            applied = applier != null ? applier.apply(p, effect) : p.addEffect(effect);
        } catch (RuntimeException ex) {
            if (!isComfortEffectInstalled(p)) {
                rollbackStagedCooldown(p, mode, stagedUntil, prevModeCooldown, hadStateBefore, activeStore);
            }
            throw ex;
        }
        if (!applied) {
            if (!isComfortEffectInstalled(p)) {
                rollbackStagedCooldown(p, mode, stagedUntil, prevModeCooldown, hadStateBefore, activeStore);
            }
            if (!passive) {
                notifyRefusal(p, mode, "Hearth · Regeneration could not be applied.");
            }
            return false;
        }

        if (isChunkLoaded(level, campfirePos)) {
            double cx = campfirePos.getX() + 0.5;
            double cy = campfirePos.getY() + 0.75;
            double cz = campfirePos.getZ() + 0.5;
            if (isSoul) {
                level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME, cx, cy, cz, 4, 0.2, 0.2, 0.2, 0.01);
                level.sendParticles(ParticleTypes.SOUL, cx, cy, cz, 2, 0.2, 0.2, 0.2, 0.01);
                level.playSound(null, campfirePos, SoundEvents.SOUL_ESCAPE.value(), SoundSource.PLAYERS, 0.35F, 0.95F);
            } else {
                level.sendParticles(ParticleTypes.FLAME, cx, cy, cz, 4, 0.2, 0.2, 0.2, 0.01);
                level.playSound(null, campfirePos, SoundEvents.CAMPFIRE_CRACKLE, SoundSource.PLAYERS, 0.35F, 1.05F);
            }
        }
        if (isChunkLoaded(level, p.blockPosition())) {
            level.sendParticles(ParticleTypes.HEART, p.getX(), p.getY() + 1.2, p.getZ(),
                2, 0.25, 0.2, 0.25, 0.01);
        }

        String msg = isSoul ? "Soul Hearth · Regen I (6s)" : "Campfire Hearth · Regen I (6s)";
        if (passive) {
            notifyOverlay(p, msg);
        } else {
            notifyPlayer(p, msg);
        }
        return true;
    }

    // ---- Commands (Java & Bedrock/Geyser Friendly) --------------------------------------------

    static int restCommand(ServerPlayer p) {
        return restCommand(p, DEFAULT_INTERACTION_CHECKER);
    }

    static int restCommand(ServerPlayer p, InteractionChecker checker) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        Eligibility elig = assessEligibility(p);
        if (!elig.eligible()) {
            notifyRefusal(p, mode, elig.refusalMessage());
            return 0;
        }
        NearbyCampfire found = scanNearbyLitCampfire(p, checker);
        if (found == null) {
            notifyRefusal(p, mode, "Hearth · need lit campfire within 4m.");
            return 0;
        }
        if (found.protectedArea()) {
            notifyRefusal(p, mode, PROTECTED_AREA_MSG);
            return 0;
        }
        return applyComfort(p, found.pos(), false) ? 1 : 0;
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        return setEnabled(p, enabled, VANILLA_STORE);
    }

    static int setEnabled(ServerPlayer p, boolean enabled, PlayerStore store) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!p.isAlive()) {
            notifyRefusal(p, mode, "Campfire Hearth · unavailable while dead.");
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            notifyRefusal(p, mode, "Campfire Hearth · close open menus first.");
            return 0;
        }
        if (mode == null || mode != GameModes.of(p.level()) || !isKnownModeDimension(p.level(), mode)) {
            notifyRefusal(p, mode, "Campfire Hearth · mode/world mismatch.");
            return 0;
        }
        if (!writable(p)) {
            notifyRefusal(p, mode, "Campfire Hearth OFF · saved data invalid (preserved).");
            return 0;
        }
        if (isEnabled(p, mode) == enabled) {
            notifyPlayer(p, "Hearth already " + (enabled ? "ON" : "OFF") + " · " + mode.name());
            return 1;
        }
        if (!writeStateVerified(p, mode, enabled, null, store)) {
            notifyRefusal(p, mode, SAVE_FAILED_MSG);
            return 0;
        }
        notifyPlayer(p, "Hearth " + (enabled ? "ON" : "OFF") + " · " + mode.name());
        return 1;
    }

    static int toggle(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        GameModes.Mode mode = safeMode(p);
        if (!p.isAlive()) {
            notifyRefusal(p, mode, "Campfire Hearth · unavailable while dead.");
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            notifyRefusal(p, mode, "Campfire Hearth · close open menus first.");
            return 0;
        }
        if (mode == null || mode != GameModes.of(p.level()) || !isKnownModeDimension(p.level(), mode)) {
            notifyRefusal(p, mode, "Campfire Hearth · mode/world mismatch.");
            return 0;
        }
        if (!writable(p)) {
            notifyRefusal(p, mode, "Campfire Hearth OFF · saved data invalid (preserved).");
            return 0;
        }
        return setEnabled(p, !isEnabled(p, mode), VANILLA_STORE);
    }

    static int showStatus(ServerPlayer p) {
        return showStatus(p, DEFAULT_INTERACTION_CHECKER);
    }

    static int showStatus(ServerPlayer p, InteractionChecker checker) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        if (!writable(p)) {
            notifyPlayer(p, "Campfire Hearth OFF · saved data invalid (preserved).");
            return 1;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null) {
            notifyPlayer(p, "Hearth OFF · unknown mode");
            return 1;
        }
        boolean enabled = isEnabled(p, mode);
        if (!enabled) {
            notifyPlayer(p, "Hearth OFF · " + mode.name() + " · paused");
            return 1;
        }
        Eligibility elig = assessEligibility(p);
        if (!elig.eligible()) {
            notifyPlayer(p, "Hearth ON · " + mode.name() + " · " + elig.statusLabel());
            return 1;
        }
        ServerLevel level = p.level();
        NearbyCampfire found = scanNearbyLitCampfire(p, checker);
        String msg;
        if (found != null && !found.protectedArea() && isChunkLoaded(level, found.pos())) {
            BlockPos near = found.pos();
            boolean soul = level.getBlockState(near).is(Blocks.SOUL_CAMPFIRE);
            double dist = Math.sqrt(p.position().distanceToSqr(
                near.getX() + 0.5, near.getY() + 0.5, near.getZ() + 0.5));
            String nearText = (soul ? "soul " : "campfire ") + String.format(Locale.ROOT, "%.1f", dist) + "m";
            msg = "Hearth ON · " + mode.name() + " · ready · " + nearText;
        } else if (found != null && found.protectedArea()) {
            msg = "Hearth ON · " + mode.name() + " · protected area · protected campfire";
        } else {
            msg = "Hearth ON · " + mode.name() + " · ready · no campfire";
        }
        notifyPlayer(p, msg);
        return 1;
    }

    static int showHelp(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator() || !ServerMenu.allowed(p)) return 0;
        String clean = sanitize(
            "Campfire Hearth resting comfort (distinct from musical HearthWindow/HearthPostcard): "
                + "injured-only in Survival/Hardcore, outside 10s combat lock. "
                + "Stand within 4m of a lit campfire (or sneak + empty hands click) "
                + "for Regen I (6s, 60s cooldown/mode). "
                + "Commands: /hearth · status · rest · on · off · toggle · help.");
        CommunityServer.say(p, clean);
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(capOverlay(
            "Campfire Hearth: /hearth status · rest · on · off · toggle · help")));
        return 1;
    }
}
