package dev.convergence;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.convergence.mixin.ItemEntityAccess;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Opt-in server-side item and XP magnet using vanilla commands and bounded gentle velocity pulls.
 * Runs purely on the server thread with line-of-sight and chunk-load checks so Java and Bedrock
 * (Geyser) players get identical, wall-safe behavior with no client mod required.
 */
final class ItemMagnet {
    static final String STATE_KEY = "item_magnet_v1";
    static final int FORMAT_VERSION = 1;
    static final int DEFAULT_RANGE = 6;
    static final int MIN_RANGE = 3;
    static final int MAX_RANGE = 8;
    static final int TICK_INTERVAL = 4;
    static final double MAX_PULL_SPEED = 0.45;
    static final double SAFE_MAX_PULL_SPEED = 0.449;
    static final double TARGET_PULL_SPEED = 0.30;
    static final int INFINITE_PICKUP_DELAY = 32767;
    static final int MAIN_INVENTORY_SIZE = 36;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int MAX_PULL_PER_TICK = 24;
    static final String MODE_ALL = "all";
    static final String MODE_XP_ONLY = "xp_only";

    record Settings(boolean enabled, int range, String mode) {}

    private static final Settings DEFAULT_SETTINGS = new Settings(false, DEFAULT_RANGE, MODE_ALL);
    private static final Map<UUID, Set<UUID>> CREATIVE_PULLED = new HashMap<>();

    private ItemMagnet() {}

    static void clearRuntimeStateFor(UUID playerId) {
        if (playerId != null) {
            CREATIVE_PULLED.remove(playerId);
        }
    }

    static void register() {
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> CREATIVE_PULLED.clear());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            var joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                CREATIVE_PULLED.remove(id);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(ItemMagnet::tick);
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("magnet")
                .executes(ctx -> {
                    var p = ctx.getSource().getPlayerOrException();
                    return setEnabled(p, !settings(p).enabled());
                })
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("range")
                    .then(Commands.argument("blocks", IntegerArgumentType.integer(MIN_RANGE, MAX_RANGE))
                        .executes(ctx -> setRange(
                            ctx.getSource().getPlayerOrException(),
                            IntegerArgumentType.getInteger(ctx, "blocks")))))
                .then(Commands.literal("mode")
                    .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            builder.suggest(MODE_ALL);
                            builder.suggest(MODE_XP_ONLY);
                            return builder.buildFuture();
                        })
                        .executes(ctx -> setMode(
                            ctx.getSource().getPlayerOrException(),
                            StringArgumentType.getString(ctx, "mode")))))));
    }

    // ---- Identity & text safety ---------------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    /** Strips Minecraft formatting pairs (§.), stray §, ISO controls, and Unicode FORMAT code points. */
    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        var out = new StringBuilder(input.length());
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
        String clean = capOverlay(message);
        CommunityServer.say(p, clean);
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(clean));
    }

    // ---- Forward-compatible NBT persistence ---------------------------------------------------

    private static boolean validMode(String mode) {
        return MODE_ALL.equals(mode) || MODE_XP_ONLY.equals(mode);
    }

    /** Strictly validates format = 1 and field types; preserves unknown or future-format data untouched. */
    static boolean writable(ServerPlayer p) {
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        if (!(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains("enabled")) {
            if (!(saved.get("enabled") instanceof ByteTag)) return false;
            byte raw = saved.getByteOr("enabled", (byte) -1);
            if (raw != 0 && raw != 1) return false;
        }
        if (saved.contains("range")) {
            if (!(saved.get("range") instanceof IntTag)) return false;
            int range = saved.getIntOr("range", -1);
            if (range < MIN_RANGE || range > MAX_RANGE) return false;
        }
        if (saved.contains("mode")) {
            if (!(saved.get("mode") instanceof StringTag)) return false;
            if (!validMode(saved.getStringOr("mode", ""))) return false;
        }
        return true;
    }

    static Settings settings(ServerPlayer p) {
        if (p == null) return DEFAULT_SETTINGS;
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY) || !writable(p)) return DEFAULT_SETTINGS;
        var saved = root.getCompoundOrEmpty(STATE_KEY);
        boolean enabled = saved.getBooleanOr("enabled", false);
        int range = saved.getIntOr("range", DEFAULT_RANGE);
        String mode = saved.getStringOr("mode", MODE_ALL);
        if (range < MIN_RANGE || range > MAX_RANGE) range = DEFAULT_RANGE;
        if (!validMode(mode)) mode = MODE_ALL;
        return new Settings(enabled, range, mode);
    }

    private static boolean saveSettings(ServerPlayer p, boolean enabled, int range, String mode) {
        if (!isCurrentPlayer(p)) return false;
        if (!writable(p)) {
            notifyPlayer(p, "Saved magnet settings need host review; existing data was preserved.");
            return false;
        }
        var root = GameModes.state(p);
        var next = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean("enabled", enabled);
        next.putInt("range", range);
        next.putString("mode", mode);
        root.put(STATE_KEY, next);
        PlayerPersistence.save(p);
        return true;
    }

    // ---- Commands -----------------------------------------------------------------------------

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!isCurrentPlayer(p)) return 0;
        var current = settings(p);
        if (!saveSettings(p, enabled, current.range(), current.mode())) return 0;
        notifyPlayer(p, enabled
            ? "Magnet ON (range " + current.range() + ", mode " + current.mode() + "; sneak pauses)"
            : "Magnet OFF");
        return 1;
    }

    static int setRange(ServerPlayer p, int range) {
        if (!isCurrentPlayer(p)) return 0;
        if (range < MIN_RANGE || range > MAX_RANGE) {
            notifyPlayer(p, "Magnet range must be between " + MIN_RANGE + " and " + MAX_RANGE + " blocks.");
            return 0;
        }
        var current = settings(p);
        if (!saveSettings(p, current.enabled(), range, current.mode())) return 0;
        notifyPlayer(p, "Magnet range set to " + range + " blocks (" + (current.enabled() ? "ON" : "OFF") + ")");
        return 1;
    }

    static int setMode(ServerPlayer p, String rawMode) {
        if (!isCurrentPlayer(p)) return 0;
        String mode = rawMode == null ? "" : rawMode.trim().toLowerCase(Locale.ROOT);
        if (!validMode(mode)) {
            notifyPlayer(p, "Magnet mode must be all or xp_only.");
            return 0;
        }
        var current = settings(p);
        if (!saveSettings(p, current.enabled(), current.range(), mode)) return 0;
        notifyPlayer(p, "Magnet mode set to " + mode + " (" + (current.enabled() ? "ON" : "OFF") + ")");
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            notifyPlayer(p, "Magnet disabled: saved settings need host review (data preserved).");
            return 1;
        }
        var current = settings(p);
        String paused = current.enabled() && p.isShiftKeyDown() ? " [paused: sneaking]" : "";
        notifyPlayer(p, "Magnet " + (current.enabled() ? "ON" : "OFF")
            + " • range=" + current.range() + " • mode=" + current.mode() + paused);
        return 1;
    }

    // ---- Tick & pull logic --------------------------------------------------------------------

    static void tick(MinecraftServer server) {
        if (server == null) return;
        enforceCreativeInFlight(server);
        if (server.getTickCount() % TICK_INTERVAL != 0) return;
        for (ServerPlayer p : List.copyOf(server.getPlayerList().getPlayers())) {
            tickPlayer(p);
        }
    }

    static boolean canPull(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()) return false;
        if (p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        if (p.isShiftKeyDown()) return false;
        GameModes.Mode mode;
        try {
            mode = GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return false;
        }
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        return GameModes.of(p.level()) == mode;
    }

    static boolean hasInventoryRoom(ServerPlayer p, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        int count = stack.getCount();
        if (count <= 0 || count > stack.getMaxStackSize()) return false;
        var inv = p.getInventory();
        boolean creative = p.hasInfiniteMaterials();
        int free = 0;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack slot = inv.getItem(i);
            if (slot.isEmpty()) {
                if (!creative) return true;
                free += stack.getMaxStackSize();
            } else if (slot.getCount() < slot.getMaxStackSize() && ItemStack.isSameItemSameComponents(slot, stack)) {
                if (!creative) return true;
                free += slot.getMaxStackSize() - slot.getCount();
            }
            if (creative && free >= count) return true;
        }
        return creative && free >= count;
    }

    static boolean allChunksLoaded(ServerLevel level, Vec3 from, Vec3 to) {
        if (!Double.isFinite(from.x) || !Double.isFinite(from.y) || !Double.isFinite(from.z)
            || !Double.isFinite(to.x) || !Double.isFinite(to.y) || !Double.isFinite(to.z)) {
            return false;
        }
        if (level.getChunkSource().getChunkNow(Mth.floor(from.x) >> 4, Mth.floor(from.z) >> 4) == null
            || level.getChunkSource().getChunkNow(Mth.floor(to.x) >> 4, Mth.floor(to.z) >> 4) == null) {
            return false;
        }
        boolean[] missing = {false};
        BlockGetter.traverseBlocks(from, to, level, (world, pos) -> {
            if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
                missing[0] = true;
                return Boolean.FALSE;
            }
            return null;
        }, world -> Boolean.TRUE);
        return !missing[0];
    }

    static boolean hasClearLineOfSight(ServerPlayer p, ServerLevel level, Vec3 from, Vec3 to) {
        if (!allChunksLoaded(level, from, to)) return false;
        return level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p)).getType()
            == HitResult.Type.MISS;
    }

    private static boolean entityAllowedAt(ServerPlayer p, ServerLevel level, Entity entity) {
        BlockPos pos = entity.blockPosition();
        return level.isInWorldBounds(pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.mayInteract(p, pos);
    }

    static boolean isProtectedItem(ItemStack stack) {
        return ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack) || Convergence.custom(stack);
    }

    static boolean eligibleItem(ServerPlayer p, ItemEntity item) {
        if (item == null || item.isRemoved() || !item.isAlive() || item.level() != p.level()) return false;
        if (item.hasPickUpDelay()) return false;
        var access = (ItemEntityAccess) item;
        if (access.infinity$getPickUpDelay() == INFINITE_PICKUP_DELAY) return false;
        UUID target = access.infinity$getTarget();
        if (target != null && !target.equals(p.getUUID())) return false;
        ItemStack stack = item.getItem();
        if (stack.isEmpty() || stack.getCount() <= 0 || stack.getCount() > stack.getMaxStackSize()) return false;
        if (isProtectedItem(stack)) return false;
        return hasInventoryRoom(p, stack);
    }

    static Vec3 playerChestCenter(ServerPlayer p) {
        return new Vec3(p.getX(), p.getY() + p.getBbHeight() * 0.55, p.getZ());
    }

    static void pullToward(Entity entity, Vec3 target) {
        Vec3 center = entity.getBoundingBox().getCenter();
        Vec3 delta = target.subtract(center);
        double dist = delta.length();
        if (dist < 0.15) return;
        Vec3 desired = delta.scale(TARGET_PULL_SPEED / dist);
        Vec3 blended = entity.getDeltaMovement().scale(0.35).add(desired.scale(0.65));
        double speed = blended.length();
        if (speed > SAFE_MAX_PULL_SPEED) {
            blended = blended.scale(SAFE_MAX_PULL_SPEED / speed);
        }
        entity.setDeltaMovement(blended);
        entity.syncVelocity = true;
        entity.needsSync = true;
    }

    private static ItemStack[] snapshotMainInventory(ServerPlayer p) {
        var inv = p.getInventory();
        ItemStack[] copy = new ItemStack[MAIN_INVENTORY_SIZE];
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack slot = inv.getItem(i);
            copy[i] = slot.isEmpty() ? ItemStack.EMPTY : slot.copy();
        }
        return copy;
    }

    /**
     * Simulates exact insertion of {@code incoming} into {@code virtualInv}. Commits mutations and
     * returns {@code true} only when the entire stack fits; otherwise leaves {@code virtualInv}
     * unchanged and returns {@code false}.
     */
    private static boolean reserveCreativeExact(ItemStack[] virtualInv, ItemStack incoming) {
        if (incoming == null || incoming.isEmpty()) return false;
        int remaining = incoming.getCount();
        int maxStack = incoming.getMaxStackSize();
        if (remaining <= 0 || remaining > maxStack) return false;
        int[] adds = new int[MAIN_INVENTORY_SIZE];
        for (int i = 0; i < MAIN_INVENTORY_SIZE && remaining > 0; i++) {
            ItemStack slot = virtualInv[i];
            if (!slot.isEmpty() && slot.getCount() < slot.getMaxStackSize()
                && ItemStack.isSameItemSameComponents(slot, incoming)) {
                int take = Math.min(remaining, slot.getMaxStackSize() - slot.getCount());
                adds[i] = take;
                remaining -= take;
            }
        }
        for (int i = 0; i < MAIN_INVENTORY_SIZE && remaining > 0; i++) {
            if (virtualInv[i].isEmpty()) {
                int take = Math.min(remaining, maxStack);
                adds[i] = take;
                remaining -= take;
            }
        }
        if (remaining > 0) return false;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (adds[i] <= 0) continue;
            if (virtualInv[i].isEmpty()) {
                virtualInv[i] = incoming.copyWithCount(adds[i]);
            } else {
                virtualInv[i].grow(adds[i]);
            }
        }
        return true;
    }

    /** Greedily reserves capacity that an item already inside vanilla pickup range could consume. */
    private static void reserveCreativeGreedy(ItemStack[] virtualInv, ItemStack incoming) {
        if (incoming == null || incoming.isEmpty()) return;
        int remaining = incoming.getCount();
        int maxStack = incoming.getMaxStackSize();
        for (int i = 0; i < MAIN_INVENTORY_SIZE && remaining > 0; i++) {
            ItemStack slot = virtualInv[i];
            if (!slot.isEmpty() && slot.getCount() < slot.getMaxStackSize()
                && ItemStack.isSameItemSameComponents(slot, incoming)) {
                int take = Math.min(remaining, slot.getMaxStackSize() - slot.getCount());
                slot.grow(take);
                remaining -= take;
            }
        }
        for (int i = 0; i < MAIN_INVENTORY_SIZE && remaining > 0; i++) {
            if (virtualInv[i].isEmpty()) {
                int take = Math.min(remaining, maxStack);
                virtualInv[i] = incoming.copyWithCount(take);
                remaining -= take;
            }
        }
    }

    private static void haltEntity(ItemEntity item) {
        item.setDeltaMovement(Vec3.ZERO);
        item.syncVelocity = true;
        item.needsSync = true;
    }

    private static boolean creativeImminentCompetitor(ServerPlayer p, ItemEntity item) {
        if (item == null || item.isRemoved() || !item.isAlive() || item.level() != p.level()) return false;
        var access = (ItemEntityAccess) item;
        int delay = access.infinity$getPickUpDelay();
        if (delay < 0 || delay == INFINITE_PICKUP_DELAY) return false;
        UUID target = access.infinity$getTarget();
        if (target != null && !target.equals(p.getUUID())) return false;
        ItemStack stack = item.getItem();
        if (stack.isEmpty() || stack.getCount() <= 0 || stack.getCount() > stack.getMaxStackSize()) return false;
        return !isProtectedItem(stack);
    }

    private static void enforceCreativeInFlight(MinecraftServer server) {
        if (CREATIVE_PULLED.isEmpty()) return;
        Iterator<Map.Entry<UUID, Set<UUID>>> it = CREATIVE_PULLED.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Set<UUID>> entry = it.next();
            UUID playerId = entry.getKey();
            Set<UUID> trackedIds = entry.getValue();
            ServerPlayer p = server.getPlayerList().getPlayer(playerId);
            if (p == null) {
                it.remove();
                continue;
            }
            var cfg = settings(p);
            if (!cfg.enabled() || !MODE_ALL.equals(cfg.mode()) || !canPull(p) || !p.hasInfiniteMaterials()) {
                ServerLevel level = p.level();
                for (UUID entityId : trackedIds) {
                    if (level.getEntity(entityId) instanceof ItemEntity item && item.isAlive() && !item.isRemoved()) {
                        haltEntity(item);
                    }
                }
                it.remove();
                continue;
            }
            ServerLevel level = p.level();
            Vec3 chest = playerChestCenter(p);
            ItemStack[] virtualInv = snapshotMainInventory(p);
            AABB imminentBox = p.getBoundingBox().inflate(1.5, 1.0, 1.5);
            for (ItemEntity imminent : level.getEntitiesOfClass(ItemEntity.class, imminentBox, e -> creativeImminentCompetitor(p, e))) {
                reserveCreativeGreedy(virtualInv, imminent.getItem());
            }
            List<ItemEntity> alive = new ArrayList<>();
            Iterator<UUID> idIt = trackedIds.iterator();
            while (idIt.hasNext()) {
                UUID entityId = idIt.next();
                if (!(level.getEntity(entityId) instanceof ItemEntity item) || !item.isAlive() || item.isRemoved()) {
                    idIt.remove();
                    continue;
                }
                if (imminentBox.intersects(item.getBoundingBox())) {
                    idIt.remove();
                    continue;
                }
                alive.add(item);
            }
            alive.sort(Comparator.comparingDouble(e -> e.getBoundingBox().getCenter().distanceToSqr(chest)));
            for (ItemEntity item : alive) {
                if (!eligibleItem(p, item) || !reserveCreativeExact(virtualInv, item.getItem())) {
                    haltEntity(item);
                    trackedIds.remove(item.getUUID());
                }
            }
            if (trackedIds.isEmpty()) {
                it.remove();
            }
        }
    }

    static int tickPlayer(ServerPlayer p) {
        if (p == null) return 0;
        var cfg = settings(p);
        if (!cfg.enabled() || !canPull(p)) return 0;
        ServerLevel level = p.level();
        double range = cfg.range();
        double rangeSqr = range * range;
        Vec3 eye = p.getEyePosition();
        Vec3 chest = playerChestCenter(p);
        AABB box = p.getBoundingBox().inflate(range);
        int pulled = 0;

        if (MODE_ALL.equals(cfg.mode())) {
            if (p.hasInfiniteMaterials()) {
                UUID playerId = p.getUUID();
                Set<UUID> tracked = CREATIVE_PULLED.get(playerId);
                ItemStack[] virtualInv = snapshotMainInventory(p);
                AABB imminentBox = p.getBoundingBox().inflate(1.5, 1.0, 1.5);
                for (ItemEntity imminent : level.getEntitiesOfClass(ItemEntity.class, imminentBox, e -> creativeImminentCompetitor(p, e))) {
                    reserveCreativeGreedy(virtualInv, imminent.getItem());
                }
                List<ItemEntity> candidates = new ArrayList<>();
                for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box, e -> eligibleItem(p, e))) {
                    if (imminentBox.intersects(item.getBoundingBox())) continue;
                    Vec3 center = item.getBoundingBox().getCenter();
                    if (center.distanceToSqr(chest) > rangeSqr) continue;
                    if (!entityAllowedAt(p, level, item)) continue;
                    candidates.add(item);
                }
                Set<UUID> priorTracked = tracked;
                candidates.sort(Comparator
                    .comparing((ItemEntity e) -> priorTracked == null || !priorTracked.contains(e.getUUID()))
                    .thenComparingDouble(e -> e.getBoundingBox().getCenter().distanceToSqr(chest)));
                Set<UUID> accepted = new HashSet<>();
                for (ItemEntity item : candidates) {
                    if (pulled >= MAX_PULL_PER_TICK) break;
                    Vec3 center = item.getBoundingBox().getCenter();
                    if (!hasClearLineOfSight(p, level, eye, center)) {
                        if (tracked != null && tracked.contains(item.getUUID())) {
                            haltEntity(item);
                        }
                        continue;
                    }
                    if (!reserveCreativeExact(virtualInv, item.getItem())) {
                        if (tracked != null && tracked.contains(item.getUUID())) {
                            haltEntity(item);
                        }
                        continue;
                    }
                    pullToward(item, chest);
                    accepted.add(item.getUUID());
                    pulled++;
                }
                if (tracked != null) {
                    for (UUID prevId : tracked) {
                        if (accepted.contains(prevId)) continue;
                        if (level.getEntity(prevId) instanceof ItemEntity stale && stale.isAlive() && !stale.isRemoved()) {
                            haltEntity(stale);
                        }
                    }
                }
                if (accepted.isEmpty()) {
                    CREATIVE_PULLED.remove(playerId);
                } else {
                    CREATIVE_PULLED.put(playerId, accepted);
                }
            } else {
                for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box, e -> eligibleItem(p, e))) {
                    if (pulled >= MAX_PULL_PER_TICK) break;
                    Vec3 center = item.getBoundingBox().getCenter();
                    if (center.distanceToSqr(chest) > rangeSqr) continue;
                    if (!entityAllowedAt(p, level, item)) continue;
                    if (!hasClearLineOfSight(p, level, eye, center)) continue;
                    pullToward(item, chest);
                    pulled++;
                }
            }
        }

        for (ExperienceOrb orb : level.getEntitiesOfClass(ExperienceOrb.class, box,
            e -> e != null && !e.isRemoved() && e.isAlive() && e.level() == level)) {
            if (pulled >= MAX_PULL_PER_TICK) break;
            Vec3 center = orb.getBoundingBox().getCenter();
            if (center.distanceToSqr(chest) > rangeSqr) continue;
            if (!entityAllowedAt(p, level, orb)) continue;
            if (!hasClearLineOfSight(p, level, eye, center)) continue;
            pullToward(orb, chest);
            pulled++;
        }

        return pulled;
    }
}
