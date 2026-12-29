package dev.convergence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Native server-side Survival death graves using vanilla Soul Lantern markers and forward-compatible
 * per-player NBT persistence. Works identically for Java and Bedrock (Geyser) clients with no client mod.
 */
final class SoulGraves {
    static final String STATE_KEY = "soul_graves_v1";
    static final int FORMAT_VERSION = 1;
    static final String FIELD_FORMAT = "format";
    static final String FIELD_ENABLED = "enabled";
    static final String FIELD_NEXT_ID = "next_id";
    static final String FIELD_GRAVES = "graves";
    static final String FIELD_PENDING_MARKERS = "pending_markers";
    static final String FIELD_ID = "id";
    static final String FIELD_DIMENSION = "dimension";
    static final String FIELD_X = "x";
    static final String FIELD_Y = "y";
    static final String FIELD_Z = "z";
    static final String FIELD_MARKER_PLACED = "marker_placed";
    static final String FIELD_PAYLOAD = "payload";
    static final String FIELD_CREATED_MS = "created_ms";
    static final String FIELD_TICK = "tick";

    static final int MAX_GRAVES = 5;
    static final int MAX_PENDING_MARKERS = 32;
    static final double CLAIM_RADIUS = 5.0;
    static final int MARKER_SEARCH_RADIUS = 2;
    static final int MAIN_SLOTS = 36;
    static final int LAST_CAPTURED_SLOT = Inventory.SLOT_OFFHAND; // 0..35 main, 36..39 armor, 40 offhand
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    static final BlockState MARKER_STATE = Blocks.SOUL_LANTERN.defaultBlockState()
        .setValue(LanternBlock.HANGING, false)
        .setValue(LanternBlock.WATERLOGGED, false);

    private static final List<BlockPos> SEARCH_OFFSETS = buildSearchOffsets();

    record MarkerKey(ResourceKey<Level> dimension, BlockPos pos) {}
    record MarkerOwner(UUID ownerId, int graveId) {}
    record GraveMeta(int id, String dimension, BlockPos pos, boolean markerPlaced, long createdMs, long tick, CompoundTag payload) {}
    record PendingMarker(String dimension, BlockPos pos) {}

    private static final Map<MarkerKey, MarkerOwner> ACTIVE_MARKERS = new HashMap<>();
    private static final Map<UUID, Set<MarkerKey>> PLAYER_MARKERS = new HashMap<>();

    private SoulGraves() {}

    private static List<BlockPos> buildSearchOffsets() {
        var offsets = new ArrayList<BlockPos>();
        for (int dy = -MARKER_SEARCH_RADIUS; dy <= MARKER_SEARCH_RADIUS; dy++) {
            for (int dx = -MARKER_SEARCH_RADIUS; dx <= MARKER_SEARCH_RADIUS; dx++) {
                for (int dz = -MARKER_SEARCH_RADIUS; dz <= MARKER_SEARCH_RADIUS; dz++) {
                    offsets.add(new BlockPos(dx, dy, dz));
                }
            }
        }
        offsets.sort(Comparator
            .comparingInt((BlockPos p) -> p.getX() * p.getX() + p.getY() * p.getY() + p.getZ() * p.getZ())
            .thenComparingInt(p -> Math.abs(p.getY()))
            .thenComparingInt(p -> p.getY() < 0 ? 1 : 0)
            .thenComparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getZ));
        return List.copyOf(offsets);
    }

    static void register() {
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayer player) {
                tryCaptureDeath(player, source);
            }
            return true;
        });

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(player instanceof ServerPlayer serverPlayer) || !(world instanceof ServerLevel serverLevel)) {
                return InteractionResult.PASS;
            }
            return handleUseBlock(serverPlayer, serverLevel, hand, hit);
        });

        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (!(world instanceof ServerLevel serverLevel)) return true;
            return allowBlockBreak(player, serverLevel, pos, state);
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            rehydratePlayer(handler.player);
            cleanupPendingMarkers(handler.player);
        });
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk, generated) -> {
            if (generated) return;
            MinecraftServer server = world.getServer();
            if (server == null) return;
            for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
                cleanupPendingMarkersInChunk(player, world, chunk.getPos().x(), chunk.getPos().z());
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> clearInMemory());

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("grave")
                .executes(ctx -> showSummary(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("list").executes(ctx -> listGraves(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("claim").executes(ctx -> claimNearest(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))));
    }

    // ---- Validation & text helpers ------------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null
            && player.level().getServer() != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        var sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§' || cp < 0x20 || cp == 0x7F) continue;
            sb.appendCodePoint(cp);
        }
        return sb.toString();
    }

    static void overlay(ServerPlayer player, String raw) {
        String clean = sanitizeText(raw);
        if (clean.codePointCount(0, clean.length()) > MAX_OVERLAY_CODE_POINTS) {
            int end = clean.offsetByCodePoints(0, MAX_OVERLAY_CODE_POINTS);
            clean = clean.substring(0, end);
        }
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal(clean));
    }

    private static boolean validByteBoolean(CompoundTag tag, String key) {
        if (!(tag.get(key) instanceof ByteTag)) return false;
        byte value = tag.getByteOr(key, (byte) -1);
        return value == 0 || value == 1;
    }

    /** Preserve unknown, future-format, or malformed compounds untouched instead of overwriting them. */
    static boolean writable(ServerPlayer player) {
        var root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null
            || !(saved.get(FIELD_FORMAT) instanceof IntTag)
            || saved.getIntOr(FIELD_FORMAT, -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(FIELD_ENABLED) && !validByteBoolean(saved, FIELD_ENABLED)) return false;
        if (saved.contains(FIELD_NEXT_ID) && (!(saved.get(FIELD_NEXT_ID) instanceof IntTag) || saved.getIntOr(FIELD_NEXT_ID, 0) < 1)) {
            return false;
        }
        if (saved.contains(FIELD_GRAVES)) {
            if (!(saved.get(FIELD_GRAVES) instanceof ListTag list)) return false;
            for (Tag element : list) {
                if (!(element instanceof CompoundTag grave)) return false;
                if (!(grave.get(FIELD_ID) instanceof IntTag) || grave.getIntOr(FIELD_ID, 0) < 1) return false;
                if (!(grave.get(FIELD_DIMENSION) instanceof StringTag) || grave.getStringOr(FIELD_DIMENSION, "").isEmpty()) return false;
                if (!(grave.get(FIELD_X) instanceof IntTag)
                    || !(grave.get(FIELD_Y) instanceof IntTag)
                    || !(grave.get(FIELD_Z) instanceof IntTag)) return false;
                if (!validByteBoolean(grave, FIELD_MARKER_PLACED)) return false;
                if (!(grave.get(FIELD_PAYLOAD) instanceof CompoundTag)) return false;
                if (grave.contains(FIELD_CREATED_MS) && !(grave.get(FIELD_CREATED_MS) instanceof LongTag)) return false;
                if (grave.contains(FIELD_TICK) && !(grave.get(FIELD_TICK) instanceof LongTag)) return false;
            }
        }
        if (saved.contains(FIELD_PENDING_MARKERS)) {
            if (!(saved.get(FIELD_PENDING_MARKERS) instanceof ListTag pending) || pending.size() > MAX_PENDING_MARKERS) {
                return false;
            }
            for (Tag element : pending) {
                if (!(element instanceof CompoundTag entry)) return false;
                if (!(entry.get(FIELD_DIMENSION) instanceof StringTag)
                    || parseDimension(entry.getStringOr(FIELD_DIMENSION, "")) == null) return false;
                if (!(entry.get(FIELD_X) instanceof IntTag)
                    || !(entry.get(FIELD_Y) instanceof IntTag)
                    || !(entry.get(FIELD_Z) instanceof IntTag)) return false;
            }
        }
        return true;
    }

    private static CompoundTag rawState(ServerPlayer player) {
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY);
    }

    static boolean isEnabled(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY)) return true;
        if (!writable(player)) return false;
        return rawState(player).getBooleanOr(FIELD_ENABLED, true);
    }

    static List<GraveMeta> readGraves(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY) || !writable(player)) return List.of();
        var list = rawState(player).getListOrEmpty(FIELD_GRAVES);
        var result = new ArrayList<GraveMeta>(list.size());
        for (Tag element : list) {
            CompoundTag grave = (CompoundTag) element;
            int id = grave.getIntOr(FIELD_ID, 0);
            String dim = grave.getStringOr(FIELD_DIMENSION, "");
            BlockPos pos = new BlockPos(grave.getIntOr(FIELD_X, 0), grave.getIntOr(FIELD_Y, 0), grave.getIntOr(FIELD_Z, 0));
            boolean placed = grave.getBooleanOr(FIELD_MARKER_PLACED, false);
            long createdMs = grave.getLongOr(FIELD_CREATED_MS, 0L);
            long tick = grave.getLongOr(FIELD_TICK, 0L);
            CompoundTag payload = grave.getCompoundOrEmpty(FIELD_PAYLOAD).copy();
            result.add(new GraveMeta(id, dim, pos, placed, createdMs, tick, payload));
        }
        return result;
    }

    static List<PendingMarker> readPendingMarkers(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY) || !writable(player)) return List.of();
        var list = rawState(player).getListOrEmpty(FIELD_PENDING_MARKERS);
        var result = new ArrayList<PendingMarker>(list.size());
        for (Tag element : list) {
            CompoundTag entry = (CompoundTag) element;
            result.add(new PendingMarker(
                entry.getStringOr(FIELD_DIMENSION, ""),
                new BlockPos(entry.getIntOr(FIELD_X, 0), entry.getIntOr(FIELD_Y, 0), entry.getIntOr(FIELD_Z, 0))));
        }
        return result;
    }

    private static void putStateInMemory(
        ServerPlayer player,
        boolean enabled,
        int nextId,
        List<GraveMeta> graves,
        List<PendingMarker> pendingMarkers
    ) {
        var next = rawState(player).copy();
        next.putInt(FIELD_FORMAT, FORMAT_VERSION);
        next.putBoolean(FIELD_ENABLED, enabled);
        next.putInt(FIELD_NEXT_ID, Math.max(1, nextId));
        var list = new ListTag();
        for (GraveMeta g : graves) {
            var tag = new CompoundTag();
            tag.putInt(FIELD_ID, g.id());
            tag.putString(FIELD_DIMENSION, g.dimension());
            tag.putInt(FIELD_X, g.pos().getX());
            tag.putInt(FIELD_Y, g.pos().getY());
            tag.putInt(FIELD_Z, g.pos().getZ());
            tag.putBoolean(FIELD_MARKER_PLACED, g.markerPlaced());
            tag.putLong(FIELD_CREATED_MS, g.createdMs());
            tag.putLong(FIELD_TICK, g.tick());
            tag.put(FIELD_PAYLOAD, g.payload().copy());
            list.add(tag);
        }
        next.put(FIELD_GRAVES, list);
        if (pendingMarkers.isEmpty()) {
            next.remove(FIELD_PENDING_MARKERS);
        } else {
            var pendingList = new ListTag();
            for (PendingMarker pm : pendingMarkers) {
                var ptag = new CompoundTag();
                ptag.putString(FIELD_DIMENSION, pm.dimension());
                ptag.putInt(FIELD_X, pm.pos().getX());
                ptag.putInt(FIELD_Y, pm.pos().getY());
                ptag.putInt(FIELD_Z, pm.pos().getZ());
                pendingList.add(ptag);
            }
            next.put(FIELD_PENDING_MARKERS, pendingList);
        }
        GameModes.state(player).put(STATE_KEY, next);
    }

    private static void writeState(ServerPlayer player, boolean enabled, int nextId, List<GraveMeta> graves) {
        putStateInMemory(player, enabled, nextId, graves, readPendingMarkers(player));
        PlayerPersistence.save(player);
    }

    /** Clears loaded obsolete Soul Lantern markers recorded in player NBT without force-loading chunks. */
    static void cleanupPendingMarkers(ServerPlayer player) {
        if (!isCurrentPlayer(player) || !writable(player)) return;
        List<PendingMarker> pending = readPendingMarkers(player);
        if (pending.isEmpty()) return;
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        var kept = new ArrayList<PendingMarker>(pending.size());
        Set<ServerLevel> dirtyLevels = new HashSet<>();
        boolean changed = false;
        for (PendingMarker pm : pending) {
            ResourceKey<Level> dimKey = parseDimension(pm.dimension());
            if (dimKey == null) {
                changed = true;
                continue;
            }
            ServerLevel markerLevel = server.getLevel(dimKey);
            if (markerLevel == null) {
                changed = true;
                continue;
            }
            if (!isLoaded(markerLevel, pm.pos())) {
                kept.add(pm);
                continue;
            }
            if (isProtectedMarker(markerLevel, pm.pos())) {
                changed = true;
                continue;
            }
            if (markerLevel.noSave()) {
                kept.add(pm);
                continue;
            }
            if (markerLevel.getBlockState(pm.pos()).is(Blocks.SOUL_LANTERN)
                && !markerLevel.setBlock(pm.pos(), Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
                kept.add(pm);
                continue;
            }
            // Always flush the level before pruning pending_markers so even an already-air
            // in-memory removal cannot revert to a persisted lantern on crash.
            dirtyLevels.add(markerLevel);
            changed = true;
        }
        if (changed) {
            for (ServerLevel lvl : dirtyLevels) {
                lvl.save(null, true, false);
            }
            boolean enabled = isEnabled(player);
            int nextId = rawState(player).getIntOr(FIELD_NEXT_ID, 1);
            putStateInMemory(player, enabled, nextId, readGraves(player), kept);
            PlayerPersistence.save(player);
        }
    }

    private static void cleanupPendingMarkersInChunk(ServerPlayer player, ServerLevel world, int chunkX, int chunkZ) {
        if (!isCurrentPlayer(player) || !writable(player)) return;
        List<PendingMarker> pending = readPendingMarkers(player);
        if (pending.isEmpty()) return;
        String dimId = world.dimension().identifier().toString();
        boolean relevant = false;
        for (PendingMarker pm : pending) {
            if (dimId.equals(pm.dimension())
                && (pm.pos().getX() >> 4) == chunkX
                && (pm.pos().getZ() >> 4) == chunkZ) {
                relevant = true;
                break;
            }
        }
        if (relevant) cleanupPendingMarkers(player);
    }

    private static CompoundTag serializeItems(ServerPlayer player, List<ItemStack> stacks) {
        var problems = new ProblemReporter.Collector();
        var output = TagValueOutput.createWithContext(problems, player.registryAccess());
        output.store("items", ItemStack.OPTIONAL_CODEC.listOf(), stacks);
        if (problems.hasAnyProblems()) {
            System.err.println("[Infinity SoulGraves] Serialization failed for " + player.getUUID() + ": " + problems.getReport());
            return null;
        }
        return output.buildResult();
    }

    private static int nextGraveId(ServerPlayer player, List<GraveMeta> existing) {
        int candidate = rawState(player).getIntOr(FIELD_NEXT_ID, 1);
        int maxId = Math.max(0, candidate - 1);
        for (GraveMeta g : existing) {
            if (g.id() > maxId) maxId = g.id();
        }
        return Math.max(1, maxId + 1);
    }

    private static ResourceKey<Level> parseDimension(String dim) {
        Identifier id = Identifier.tryParse(dim);
        if (id == null) return null;
        return ResourceKey.create(Registries.DIMENSION, id);
    }

    private static boolean isLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }

    private static boolean isHardcoreContext(ServerPlayer player, ServerLevel level) {
        return level.getServer().isHardcore()
            || level.getLevelData().isHardcore()
            || GameModes.current(player) == GameModes.Mode.HARDCORE
            || GameModes.of(level) == GameModes.Mode.HARDCORE;
    }

    /** Death-time eligibility check (intentionally omits player.isAlive(), which is already false inside ALLOW_DEATH). */
    static boolean deathEligible(ServerPlayer player, ServerLevel level) {
        if (!isCurrentPlayer(player)) return false;
        if (player.isRemoved() || player.hasDisconnected() || player.isSpectator() || player.isCreative()) return false;
        if (player.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) return false;
        UUID id = player.getUUID();
        if (GameModes.TRANSITIONS.contains(id) || GameModes.PENDING.containsKey(id) || GameModes.OPERATOR_TRANSFERS.containsKey(id)) {
            return false;
        }
        if (isHardcoreContext(player, level)) return false;
        if (GameModes.current(player) != GameModes.Mode.SURVIVAL || GameModes.of(level) != GameModes.Mode.SURVIVAL) {
            return false;
        }
        return !level.getGameRules().get(GameRules.KEEP_INVENTORY);
    }

    /** Mirrors LivingEntity.checkTotemDeathProtection so totem saves never trigger grave capture. */
    static boolean willTotemSave(ServerPlayer player, DamageSource source) {
        if (source == null || source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return false;
        for (InteractionHand hand : InteractionHand.values()) {
            if (player.getItemInHand(hand).has(DataComponents.DEATH_PROTECTION)) return true;
        }
        return false;
    }

    static boolean claimEligible(ServerPlayer player, ServerLevel level) {
        if (!isCurrentPlayer(player) || player.level() != level) return false;
        if (!ServerMenu.allowed(player) || !InfinityJourney.emptyScreen(player)) return false;
        if (player.isCreative() || player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        if (isHardcoreContext(player, level)) return false;
        return GameModes.current(player) == GameModes.Mode.SURVIVAL && GameModes.of(level) == GameModes.Mode.SURVIVAL;
    }

    // ---- In-memory active marker index --------------------------------------------------------

    static void clearInMemory() {
        ACTIVE_MARKERS.clear();
        PLAYER_MARKERS.clear();
    }

    private static void registerMarker(UUID ownerId, int graveId, MarkerKey key) {
        ACTIVE_MARKERS.put(key, new MarkerOwner(ownerId, graveId));
        PLAYER_MARKERS.computeIfAbsent(ownerId, ignored -> new HashSet<>()).add(key);
    }

    private static void unregisterMarker(UUID ownerId, int graveId, MarkerKey key) {
        MarkerOwner existing = ACTIVE_MARKERS.get(key);
        if (existing != null && existing.ownerId().equals(ownerId) && existing.graveId() == graveId) {
            ACTIVE_MARKERS.remove(key);
        }
        Set<MarkerKey> keys = PLAYER_MARKERS.get(ownerId);
        if (keys != null) {
            keys.remove(key);
            if (keys.isEmpty()) PLAYER_MARKERS.remove(ownerId);
        }
    }

    static void rehydratePlayer(ServerPlayer player) {
        if (player == null) return;
        UUID ownerId = player.getUUID();
        Set<MarkerKey> previous = PLAYER_MARKERS.remove(ownerId);
        if (previous != null) {
            for (MarkerKey key : previous) {
                MarkerOwner owner = ACTIVE_MARKERS.get(key);
                if (owner != null && owner.ownerId().equals(ownerId)) ACTIVE_MARKERS.remove(key);
            }
        }
        for (GraveMeta grave : readGraves(player)) {
            if (!grave.markerPlaced()) continue;
            ResourceKey<Level> dimKey = parseDimension(grave.dimension());
            if (dimKey == null) continue;
            MarkerKey key = new MarkerKey(dimKey, grave.pos());
            if (!ACTIVE_MARKERS.containsKey(key)) {
                registerMarker(ownerId, grave.id(), key);
            }
        }
    }

    static boolean isProtectedMarker(ServerLevel level, BlockPos pos) {
        return ACTIVE_MARKERS.containsKey(new MarkerKey(level.dimension(), pos));
    }

    static int activeMarkerCount() {
        return ACTIVE_MARKERS.size();
    }

    // ---- Marker placement ---------------------------------------------------------------------

    private static boolean canPlaceMarkerAt(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (pos.getY() < level.getMinY() + 1 || pos.getY() > level.getMaxY() - 2) return false;
        if (!isLoaded(level, pos) || !level.getWorldBorder().isWithinBounds(pos)) return false;
        if (!level.mayInteract(player, pos)) return false;
        if (ACTIVE_MARKERS.containsKey(new MarkerKey(level.dimension(), pos))) return false;
        BlockState existing = level.getBlockState(pos);
        if (existing.hasBlockEntity() || existing.is(Blocks.SOUL_LANTERN)) return false;
        if (existing.is(Blocks.BEDROCK)
            || existing.is(Blocks.NETHER_PORTAL)
            || existing.is(Blocks.END_PORTAL)
            || existing.is(Blocks.END_GATEWAY)) {
            return false;
        }
        if (existing.getDestroySpeed(level, pos) < 0.0F) return false;
        if (!existing.getFluidState().isEmpty()) return false;
        if (!existing.isAir() && !existing.canBeReplaced()) return false;
        return MARKER_STATE.canSurvive(level, pos);
    }

    static BlockPos findSafeMarkerPos(ServerPlayer player, ServerLevel level) {
        BlockPos raw = player.blockPosition();
        int clampedY = Math.clamp(raw.getY(), level.getMinY() + 1, level.getMaxY() - 2);
        BlockPos origin = new BlockPos(raw.getX(), clampedY, raw.getZ());
        for (BlockPos offset : SEARCH_OFFSETS) {
            BlockPos candidate = origin.offset(offset);
            if (canPlaceMarkerAt(player, level, candidate)) return candidate.immutable();
        }
        return null;
    }

    // ---- Death capture ------------------------------------------------------------------------

    private static boolean isExcludedFromGrave(ItemStack stack) {
        return ServerMenu.isNavigator(stack)
            || EnchantmentHelper.has(stack, EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP);
    }

    static boolean tryCaptureDeath(ServerPlayer player, DamageSource source) {
        if (!(player.level() instanceof ServerLevel level)) return false;
        if (!deathEligible(player, level)) return false;
        if (willTotemSave(player, source)) return false;
        if (!writable(player) || !isEnabled(player)) return false;

        List<GraveMeta> existing = readGraves(player);
        if (existing.size() >= MAX_GRAVES) {
            CommunityServer.say(player,
                "Soul Grave skipped: you already have " + MAX_GRAVES + " active graves. Claim one with /grave claim; your items dropped normally.");
            return false;
        }

        Inventory inv = player.getInventory();
        int maxSlot = Math.min(LAST_CAPTURED_SLOT, inv.getContainerSize() - 1);
        var capturedSlots = new ArrayList<Integer>();
        var capturedStacks = new ArrayList<ItemStack>();
        int totalItems = 0;

        for (int slot = 0; slot <= maxSlot; slot++) {
            ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty() || isExcludedFromGrave(stack)) continue;
            if (stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize()) {
                CommunityServer.say(player,
                    "Soul Grave skipped: an oversized item stack was detected. Your items dropped normally to prevent loss.");
                return false;
            }
            capturedSlots.add(slot);
            capturedStacks.add(stack.copy());
            totalItems += stack.getCount();
        }

        if (capturedStacks.isEmpty()) return false;

        CompoundTag payload = serializeItems(player, capturedStacks);
        if (payload == null) {
            CommunityServer.say(player, "Soul Grave could not be saved safely; your items dropped normally.");
            return false;
        }

        int graveId = nextGraveId(player, existing);
        int clampedY = Math.clamp(player.blockPosition().getY(), level.getMinY() + 1, level.getMaxY() - 2);
        BlockPos fallbackPos = new BlockPos(player.blockPosition().getX(), clampedY, player.blockPosition().getZ());
        BlockPos safePos = findSafeMarkerPos(player, level);
        boolean markerPlaced = false;
        BlockPos gravePos = fallbackPos;

        if (safePos != null) {
            if (level.setBlock(safePos, MARKER_STATE, Block.UPDATE_ALL) && level.getBlockState(safePos).is(Blocks.SOUL_LANTERN)) {
                markerPlaced = true;
                gravePos = safePos;
            }
        }

        String dimName = level.dimension().identifier().toString();
        GraveMeta created = new GraveMeta(
            graveId, dimName, gravePos.immutable(), markerPlaced,
            System.currentTimeMillis(), level.getGameTime(), payload);
        var updated = new ArrayList<GraveMeta>(existing.size() + 1);
        updated.addAll(existing);
        updated.add(created);

        // Persist grave data and clear ONLY captured slots before saving player file.
        for (int slot : capturedSlots) {
            inv.setItem(slot, ItemStack.EMPTY);
        }
        inv.setChanged();
        writeState(player, true, graveId + 1, updated);

        if (markerPlaced) {
            registerMarker(player.getUUID(), graveId, new MarkerKey(level.dimension(), gravePos.immutable()));
            level.sendParticles(ParticleTypes.SOUL,
                gravePos.getX() + 0.5, gravePos.getY() + 0.5, gravePos.getZ() + 0.5,
                12, 0.25, 0.35, 0.25, 0.02);
        }

        String location = dimName + " (" + gravePos.getX() + ", " + gravePos.getY() + ", " + gravePos.getZ() + ")";
        String markerNote = markerPlaced
            ? "Right-click its Soul Lantern or run /grave claim within 5 blocks."
            : "No safe spot was found for a marker; run /grave claim within 5 blocks.";
        CommunityServer.say(player,
            "Soul Grave #" + graveId + " sealed " + totalItems + " items (" + capturedStacks.size()
                + " stacks) at " + location + ". " + markerNote);
        return true;
    }

    // ---- Break protection & interaction -------------------------------------------------------

    static boolean allowBlockBreak(net.minecraft.world.entity.player.Player player, ServerLevel level, BlockPos pos, BlockState state) {
        MarkerOwner marker = ACTIVE_MARKERS.get(new MarkerKey(level.dimension(), pos));
        if (marker == null) return true;
        if (!state.is(Blocks.SOUL_LANTERN)) return true;
        if (player instanceof ServerPlayer serverPlayer) {
            if (marker.ownerId().equals(serverPlayer.getUUID())) {
                overlay(serverPlayer, "Right-click or /grave claim to reclaim your Soul Grave.");
            } else {
                overlay(serverPlayer, "This Soul Grave belongs to another player.");
            }
        }
        return false;
    }

    static InteractionResult handleUseBlock(ServerPlayer player, ServerLevel level, InteractionHand hand, BlockHitResult hit) {
        if (hand != InteractionHand.MAIN_HAND || hit == null || hit.getType() != HitResult.Type.BLOCK) {
            return InteractionResult.PASS;
        }
        BlockPos pos = hit.getBlockPos();
        MarkerOwner marker = ACTIVE_MARKERS.get(new MarkerKey(level.dimension(), pos));
        if (marker == null) return InteractionResult.PASS;
        if (!isLoaded(level, pos)) return InteractionResult.PASS;
        if (!level.getBlockState(pos).is(Blocks.SOUL_LANTERN)) return InteractionResult.PASS;

        if (!marker.ownerId().equals(player.getUUID())) {
            overlay(player, "This Soul Grave belongs to another player.");
            return InteractionResult.FAIL;
        }
        if (!claimEligible(player, level)) {
            overlay(player, "Switch to Survival with no screen open to claim your grave.");
            return InteractionResult.FAIL;
        }
        if (!isLoaded(level, pos) || !level.getWorldBorder().isWithinBounds(pos)
            || !level.mayInteract(player, pos) || !player.isWithinBlockInteractionRange(pos, 1.0)) {
            overlay(player, "Move closer to claim your Soul Grave.");
            return InteractionResult.FAIL;
        }
        return claimGrave(player, marker.graveId()) ? InteractionResult.SUCCESS_SERVER : InteractionResult.FAIL;
    }

    // ---- Claiming -----------------------------------------------------------------------------

    private static List<ItemStack> deserializeItems(ServerPlayer player, CompoundTag payload) {
        var problems = new ProblemReporter.Collector();
        var read = TagValueInput.create(problems, player.registryAccess(), payload)
            .read("items", ItemStack.OPTIONAL_CODEC.listOf())
            .orElse(null);
        if (problems.hasAnyProblems() || read == null) return null;
        var out = new ArrayList<ItemStack>(read.size());
        for (ItemStack stack : read) {
            if (stack.isEmpty()) continue;
            if (stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize()) return null;
            out.add(stack.copy());
        }
        return out;
    }

    private static boolean hasEmptyMainSlot(Inventory inv) {
        for (int slot = 0; slot < MAIN_SLOTS; slot++) {
            if (inv.getItem(slot).isEmpty()) return true;
        }
        return false;
    }

    static boolean claimGrave(ServerPlayer player, int graveId) {
        ServerLevel level = player.level();
        if (!claimEligible(player, level)) {
            CommunityServer.say(player, "Soul Graves can only be claimed while alive in Survival with no open screen.");
            return false;
        }
        if (!writable(player)) {
            CommunityServer.say(player, "Saved Soul Grave data needs host review; existing data was preserved.");
            return false;
        }

        List<GraveMeta> graves = readGraves(player);
        GraveMeta target = null;
        int index = -1;
        for (int i = 0; i < graves.size(); i++) {
            if (graves.get(i).id() == graveId) {
                target = graves.get(i);
                index = i;
                break;
            }
        }
        if (target == null) {
            CommunityServer.say(player, "That Soul Grave is no longer active.");
            return false;
        }

        List<ItemStack> items = deserializeItems(player, target.payload());
        if (items == null) {
            System.err.println("[Infinity SoulGraves] Failed to decode grave #" + graveId + " for " + player.getUUID());
            CommunityServer.say(player, "Saved items in Soul Grave #" + graveId + " could not be read; data was preserved.");
            return false;
        }

        // Refuse full 36/36 inventories BEFORE touching pending markers or player state.
        Inventory inv = player.getInventory();
        if (!hasEmptyMainSlot(inv)) {
            CommunityServer.say(player,
                "Clear at least one inventory slot to reclaim Soul Grave #" + target.id() + ".");
            return false;
        }

        // Free any loaded pending marker slots BEFORE touching inventory so cleanupPendingMarkers'
        // player save never persists partially delivered items alongside the old grave record.
        if (target.markerPlaced() && readPendingMarkers(player).size() >= MAX_PENDING_MARKERS) {
            cleanupPendingMarkers(player);
        }

        // Single-file atomic claim: fill only empty main slots 0..35; leave any remainder in the grave.
        // Never spawn world ItemEntity overflow drops so inventory, grave state, and pending marker
        // removals commit together in exactly one PlayerPersistence.save(player).
        var filledSlots = new ArrayList<Integer>();
        var undelivered = new ArrayList<ItemStack>();
        int deliveredItems = 0;
        int deliveredStacks = 0;
        for (ItemStack stack : items) {
            int emptySlot = -1;
            for (int slot = 0; slot < MAIN_SLOTS; slot++) {
                if (inv.getItem(slot).isEmpty()) {
                    emptySlot = slot;
                    break;
                }
            }
            if (emptySlot >= 0) {
                inv.setItem(emptySlot, stack.copy());
                filledSlots.add(emptySlot);
                deliveredStacks++;
                deliveredItems += stack.getCount();
            } else {
                undelivered.add(stack.copy());
            }
        }

        if (deliveredStacks == 0) {
            CommunityServer.say(player,
                "Clear at least one inventory slot to reclaim Soul Grave #" + target.id() + ".");
            return false;
        }

        boolean enabled = isEnabled(player);
        int nextId = rawState(player).getIntOr(FIELD_NEXT_ID, target.id() + 1);
        var remaining = new ArrayList<GraveMeta>(graves);
        var pendingMarkers = new ArrayList<PendingMarker>(readPendingMarkers(player));
        if (undelivered.isEmpty()) {
            remaining.remove(index);
            if (target.markerPlaced()) {
                PendingMarker marker = new PendingMarker(target.dimension(), target.pos().immutable());
                if (!pendingMarkers.contains(marker)) {
                    if (pendingMarkers.size() < MAX_PENDING_MARKERS) {
                        pendingMarkers.add(marker);
                    } else {
                        ResourceKey<Level> dimKey = parseDimension(target.dimension());
                        ServerLevel markerLevel = dimKey == null ? null : level.getServer().getLevel(dimKey);
                        final GraveMeta claimed = target;
                        boolean ownedByRemaining = remaining.stream()
                            .anyMatch(g -> g.markerPlaced() && g.dimension().equals(claimed.dimension()) && g.pos().equals(claimed.pos()));
                        boolean clearedNow = false;
                        if (ownedByRemaining) {
                            clearedNow = true;
                        } else if (markerLevel != null && isLoaded(markerLevel, target.pos()) && !markerLevel.noSave()) {
                            if (!markerLevel.getBlockState(target.pos()).is(Blocks.SOUL_LANTERN)
                                || markerLevel.setBlock(target.pos(), Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
                                markerLevel.save(null, true, false);
                                clearedNow = true;
                            }
                        }
                        if (!clearedNow) {
                            for (int slot : filledSlots) {
                                inv.setItem(slot, ItemStack.EMPTY);
                            }
                            inv.setChanged();
                            player.inventoryMenu.broadcastChanges();
                            CommunityServer.say(player,
                                "Too many unloaded grave markers await cleanup (32/32); visit an older grave chunk first.");
                            return false;
                        }
                    }
                }
            }
        } else {
            CompoundTag remPayload = serializeItems(player, undelivered);
            if (remPayload == null) {
                for (int slot : filledSlots) {
                    inv.setItem(slot, ItemStack.EMPTY);
                }
                inv.setChanged();
                player.inventoryMenu.broadcastChanges();
                CommunityServer.say(player,
                    "Soul Grave #" + target.id() + " could not update remaining items safely; original grave was preserved.");
                return false;
            }
            remaining.set(index, new GraveMeta(
                target.id(), target.dimension(), target.pos(), target.markerPlaced(),
                target.createdMs(), target.tick(), remPayload));
        }

        putStateInMemory(player, enabled, nextId, remaining, pendingMarkers);
        inv.setChanged();
        player.inventoryMenu.broadcastChanges();
        PlayerPersistence.save(player);

        if (undelivered.isEmpty()) {
            ResourceKey<Level> dimKey = parseDimension(target.dimension());
            if (dimKey != null) {
                unregisterMarker(player.getUUID(), target.id(), new MarkerKey(dimKey, target.pos()));
            }
            cleanupPendingMarkers(player);
        }

        level.playSound(null, player.getX(), player.getY(), player.getZ(),
            SoundEvents.SOUL_ESCAPE, SoundSource.PLAYERS, 0.8F, 1.0F);
        level.sendParticles(ParticleTypes.SOUL,
            player.getX(), player.getY() + 1.0, player.getZ(),
            10, 0.3, 0.4, 0.3, 0.02);

        String keptNote = !undelivered.isEmpty()
            ? " (" + undelivered.size() + " stacks remain safely in Soul Grave #" + target.id()
                + "; clear inventory slots and claim again.)"
            : "";
        CommunityServer.say(player,
            "Reclaimed Soul Grave #" + target.id() + ": " + deliveredItems + " items (" + deliveredStacks + " stacks)." + keptNote);
        return true;
    }

    // ---- Commands -----------------------------------------------------------------------------

    static int showSummary(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved Soul Grave data needs host review; existing data was preserved.");
            return 0;
        }
        boolean enabled = isEnabled(player);
        int count = readGraves(player).size();
        CommunityServer.say(player,
            "Soul Graves: " + (enabled ? "ON" : "OFF") + " • Active graves: " + count + "/" + MAX_GRAVES
                + ". Commands: /grave list, /grave claim, /grave on, /grave off.");
        return 1;
    }

    static int listGraves(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved Soul Grave data needs host review; existing data was preserved.");
            return 0;
        }
        List<GraveMeta> graves = readGraves(player);
        if (graves.isEmpty()) {
            CommunityServer.say(player, "You have no active Soul Graves (" + (isEnabled(player) ? "ON" : "OFF") + ").");
            return 1;
        }
        String currentDim = player.level().dimension().identifier().toString();
        CommunityServer.say(player, "Active Soul Graves (" + graves.size() + "/" + MAX_GRAVES + "):");
        for (GraveMeta g : graves) {
            List<ItemStack> items = deserializeItems(player, g.payload());
            String countText = items == null
                ? "unreadable"
                : items.stream().mapToInt(ItemStack::getCount).sum() + " items (" + items.size() + " stacks)";
            String distText = g.dimension().equals(currentDim)
                ? String.format(Locale.ROOT, "%.1fm", Math.sqrt(g.pos().distToCenterSqr(player.position())))
                : "other dim";
            String markerText = g.markerPlaced() ? "lantern" : "no marker";
            CommunityServer.say(player,
                "#" + g.id() + " • " + sanitizeText(g.dimension())
                    + " (" + g.pos().getX() + ", " + g.pos().getY() + ", " + g.pos().getZ() + ")"
                    + " • " + countText + " • " + distText + " • " + markerText);
        }
        return 1;
    }

    static int claimNearest(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        ServerLevel level = player.level();
        if (!claimEligible(player, level)) {
            CommunityServer.say(player, "Soul Graves can only be claimed while alive in Survival with no open screen.");
            return 0;
        }
        if (!writable(player)) {
            CommunityServer.say(player, "Saved Soul Grave data needs host review; existing data was preserved.");
            return 0;
        }
        String currentDim = level.dimension().identifier().toString();
        double maxDistSq = CLAIM_RADIUS * CLAIM_RADIUS;
        GraveMeta nearest = null;
        double bestDistSq = Double.MAX_VALUE;
        for (GraveMeta g : readGraves(player)) {
            if (!g.dimension().equals(currentDim)) continue;
            double distSq = g.pos().distToCenterSqr(player.position());
            if (distSq <= maxDistSq && (distSq < bestDistSq || (distSq == bestDistSq && g.id() < nearest.id()))) {
                bestDistSq = distSq;
                nearest = g;
            }
        }
        if (nearest == null) {
            CommunityServer.say(player, "No active Soul Grave found within 5 blocks in this dimension.");
            return 0;
        }
        return claimGrave(player, nearest.id()) ? 1 : 0;
    }

    static int setEnabled(ServerPlayer player, boolean enabled) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved Soul Grave data needs host review; existing data was preserved.");
            return 0;
        }
        List<GraveMeta> graves = readGraves(player);
        int nextId = rawState(player).getIntOr(FIELD_NEXT_ID, nextGraveId(player, graves));
        writeState(player, enabled, nextId, graves);
        CommunityServer.say(player, "Soul Graves are now " + (enabled ? "ON" : "OFF") + ".");
        return 1;
    }
}
