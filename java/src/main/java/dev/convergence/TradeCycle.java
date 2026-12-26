package dev.convergence;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Server-side Novice Villager trade reroller for Java and Bedrock (Geyser) crossplay.
 * Sneak + Right-Click an unlocked Novice Villager with a plain Emerald (without consuming it),
 * or run /rerolltrade while looking at one within 5 blocks.
 */
final class TradeCycle {
    static final String NBT_KEY = "villager_cycle_v1";
    static final String NBT_FORMAT = "format";
    static final String NBT_ENABLED = "enabled";
    static final int FORMAT = 1;
    static final double USE_RANGE = 4.5;
    static final double COMMAND_RANGE = 5.0;
    static final int COOLDOWN_TICKS = 20;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final String FRIEND_TAG = "convergence_friend";
    private static final int MAX_COOLDOWN_ENTRIES = 2048;

    private static final Map<UUID, Long> PLAYER_COOLDOWNS = new HashMap<>();
    private static final Map<UUID, Long> VILLAGER_COOLDOWNS = new HashMap<>();

    private enum StoredFormat { ABSENT, V1, UNKNOWN }

    enum RerollOutcome { SUCCESS, COOLDOWN, FAILED }

    private TradeCycle() {}

    static void register() {
        UseEntityCallback.EVENT.register(TradeCycle::onUseEntity);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> clearCooldowns());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> onDisconnect(handler.getPlayer(), server));
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("rerolltrade")
                .executes(ctx -> commandReroll(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> commandStatus(ctx.getSource().getPlayerOrException())))));
    }

    private static void clearCooldowns() {
        PLAYER_COOLDOWNS.clear();
        VILLAGER_COOLDOWNS.clear();
    }

    private static void onDisconnect(ServerPlayer p, MinecraftServer server) {
        if (p == null || server == null || server.getPlayerList().getPlayer(p.getUUID()) != p) return;
        // Retain active cooldowns across disconnect/reconnect; prune only expired entries when maps grow.
        pruneExpiredCooldowns(server.getTickCount());
    }

    private static void pruneExpiredCooldowns(long now) {
        if (PLAYER_COOLDOWNS.size() > MAX_COOLDOWN_ENTRIES) {
            PLAYER_COOLDOWNS.values().removeIf(until -> until <= now);
        }
        if (VILLAGER_COOLDOWNS.size() > MAX_COOLDOWN_ENTRIES) {
            VILLAGER_COOLDOWNS.values().removeIf(until -> until <= now);
        }
    }

    // ---- Identity & Mode Gates ----------------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        if (p == null || p.isRemoved() || p.hasDisconnected() || p.connection == null) return false;
        ServerLevel level = p.level();
        if (level == null) return false;
        MinecraftServer server = level.getServer();
        return server != null && server.getPlayerList().getPlayer(p.getUUID()) == p;
    }

    private static GameModes.Mode currentModeSafe(ServerPlayer p) {
        try {
            return GameModes.current(p);
        } catch (IllegalStateException unknownMode) {
            return null;
        }
    }

    static boolean isPlayerEligible(ServerPlayer p, ServerLevel level) {
        if (!isCurrentPlayer(p) || level == null || p.level() != level) return false;
        if (!p.isAlive() || p.isSpectator() || !ServerMenu.allowed(p)) return false;
        if (p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        GameModes.Mode mode = currentModeSafe(p);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        return mode == GameModes.of(level);
    }

    static boolean isInteractablePos(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    // ---- Forward-Compatible Persistence -------------------------------------------------------

    private static StoredFormat storedFormat(CompoundTag state) {
        Tag raw = state.get(NBT_KEY);
        if (raw == null) return StoredFormat.ABSENT;
        if (raw instanceof CompoundTag compound
            && compound.get(NBT_FORMAT) instanceof IntTag fmt
            && fmt.value() == FORMAT) {
            Tag enabledTag = compound.get(NBT_ENABLED);
            if (enabledTag == null || (enabledTag instanceof ByteTag b && (b.value() == 0 || b.value() == 1))) {
                return StoredFormat.V1;
            }
        }
        return StoredFormat.UNKNOWN;
    }

    static boolean isEnabled(ServerPlayer p) {
        if (p == null) return true;
        CompoundTag state = GameModes.state(p);
        StoredFormat fmt = storedFormat(state);
        if (fmt == StoredFormat.ABSENT) return true;
        if (fmt != StoredFormat.V1) return false;
        CompoundTag compound = (CompoundTag) state.get(NBT_KEY);
        Tag enabledTag = compound.get(NBT_ENABLED);
        if (enabledTag instanceof ByteTag b) {
            return b.value() != 0;
        }
        return true;
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!isCurrentPlayer(p)) return 0;
        CompoundTag state = GameModes.state(p);
        StoredFormat fmt = storedFormat(state);
        if (fmt == StoredFormat.UNKNOWN) {
            p.sendSystemMessage(Component.literal(sanitizeText(
                "TradeCycle saved data uses a newer or unknown format and was preserved untouched.")));
            return 0;
        }
        CompoundTag compound = fmt == StoredFormat.V1 ? (CompoundTag) state.get(NBT_KEY) : new CompoundTag();
        compound.putInt(NBT_FORMAT, FORMAT);
        compound.putBoolean(NBT_ENABLED, enabled);
        state.put(NBT_KEY, compound);
        PlayerPersistence.save(p);
        p.sendSystemMessage(Component.literal(sanitizeText(enabled
            ? "TradeCycle ON: sneak-right-click a Novice Villager with a plain Emerald, or run /rerolltrade."
            : "TradeCycle OFF: sneak-right-clicking villagers and /rerolltrade are paused. Run /rerolltrade on to re-enable.")));
        return 1;
    }

    static int commandStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        CompoundTag state = GameModes.state(p);
        StoredFormat fmt = storedFormat(state);
        boolean enabled = isEnabled(p);
        long now = p.level().getServer().getTickCount();
        long until = PLAYER_COOLDOWNS.getOrDefault(p.getUUID(), 0L);
        long remaining = now < until ? until - now : 0L;
        String msg = fmt == StoredFormat.UNKNOWN
            ? "TradeCycle: OFF (unknown saved format preserved untouched)."
            : "TradeCycle: " + (enabled ? "ON" : "OFF")
                + (remaining > 0 ? " (cooldown " + remaining + " ticks)." : ".");
        p.sendSystemMessage(Component.literal(sanitizeText(msg)));
        return 1;
    }

    // ---- Item & Villager Eligibility ----------------------------------------------------------

    static boolean isPlainEmerald(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (!stack.is(Items.EMERALD)) return false;
        if (Convergence.custom(stack) || ServerMenu.isNavigator(stack)) return false;
        if (!Convergence.id(stack).equals("minecraft:emerald")) return false;
        if (stack.has(DataComponents.CUSTOM_DATA) || !stack.getComponentsPatch().isEmpty()) return false;
        int count = stack.getCount();
        return count > 0 && count <= stack.getMaxStackSize();
    }

    static boolean isVillagerEligible(Villager v, ServerLevel level) {
        return ineligibleReason(v, level) == null;
    }

    private static String ineligibleReason(Villager v, ServerLevel level) {
        if (v == null || v.level() != level || !v.isAlive() || v.isRemoved()) {
            return "That villager is no longer available.";
        }
        if (v.isBaby()) return "Baby villagers cannot reroll trades.";
        if (v.isSleeping()) return "Sleeping villagers cannot reroll trades.";
        if (v.getTradingPlayer() != null || v.isTrading()) {
            return "Cannot reroll while someone is trading with that villager.";
        }
        if (v.entityTags().contains(FRIEND_TAG) || v.entityTags().contains(AgentCompanions.TAG)) {
            return "Server companions cannot reroll trades.";
        }
        if (v.getVillagerXp() != 0) {
            return "That villager already has trade XP and is locked.";
        }
        VillagerData data = v.getVillagerData();
        if (data == null || data.level() > VillagerData.MIN_VILLAGER_LEVEL) {
            return "Only Novice (level 1) villagers can reroll trades.";
        }
        var profession = data.profession();
        if (profession == null || profession.is(VillagerProfession.NONE) || profession.is(VillagerProfession.NITWIT)) {
            return "That villager has no trade profession.";
        }
        if (profession.value().getTrades(data.level()) == null) {
            return "That villager has no Novice trade pool to reroll.";
        }
        MerchantOffers existing = v.getOffers();
        for (MerchantOffer offer : existing) {
            if (offer.getUses() > 0) {
                return "That villager has already been traded with and is locked.";
            }
        }
        return null;
    }

    // ---- Triggers -----------------------------------------------------------------------------

    static InteractionResult onUseEntity(Player player, Level world, InteractionHand hand, Entity entity, EntityHitResult hit) {
        if (world.isClientSide()) return InteractionResult.PASS;
        if (!(player instanceof ServerPlayer p) || !(world instanceof ServerLevel level)) return InteractionResult.PASS;
        if (hand != InteractionHand.MAIN_HAND || !p.isShiftKeyDown()) return InteractionResult.PASS;
        if (!(entity instanceof Villager villager)) return InteractionResult.PASS;
        if (!isPlainEmerald(p.getMainHandItem())) return InteractionResult.PASS;
        if (!isCurrentPlayer(p) || !isEnabled(p) || !isPlayerEligible(p, level)) return InteractionResult.PASS;
        if (villager.getBoundingBox().distanceToSqr(p.getEyePosition()) > USE_RANGE * USE_RANGE) return InteractionResult.PASS;
        if (!isInteractablePos(p, level, villager.blockPosition())) return InteractionResult.PASS;
        if (!isVillagerEligible(villager, level)) return InteractionResult.PASS;

        RerollOutcome outcome = tryReroll(p, level, villager);
        if (outcome == RerollOutcome.SUCCESS || outcome == RerollOutcome.COOLDOWN) {
            return InteractionResult.SUCCESS;
        }
        return InteractionResult.PASS;
    }

    static int commandReroll(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        if (!isEnabled(p)) {
            p.sendSystemMessage(Component.literal(sanitizeText("TradeCycle is OFF. Run /rerolltrade on to enable it.")));
            return 0;
        }
        ServerLevel level = p.level();
        if (!isPlayerEligible(p, level)) {
            p.sendSystemMessage(Component.literal(sanitizeText(
                "TradeCycle works only in your active Survival, Hardcore, or Creative world.")));
            return 0;
        }
        Villager target = raycastVillager(p, level, COMMAND_RANGE);
        if (target == null) {
            p.sendSystemMessage(Component.literal(sanitizeText(
                "Aim at a Novice Villager within 5 blocks with an unobstructed line of sight.")));
            return 0;
        }
        if (!isInteractablePos(p, level, target.blockPosition())) {
            p.sendSystemMessage(Component.literal(sanitizeText("You cannot interact with that villager here.")));
            return 0;
        }
        String reason = ineligibleReason(target, level);
        if (reason != null) {
            p.sendSystemMessage(Component.literal(sanitizeText(reason)));
            return 0;
        }
        return tryReroll(p, level, target) == RerollOutcome.SUCCESS ? 1 : 0;
    }

    // ---- Chunk-Safe Line-of-Sight Raycast -----------------------------------------------------

    static Villager raycastVillager(ServerPlayer p, ServerLevel level, double range) {
        BlockPos playerPos = p.blockPosition();
        if (!level.isInWorldBounds(playerPos)
            || level.getChunkSource().getChunkNow(playerPos.getX() >> 4, playerPos.getZ() >> 4) == null) {
            return null;
        }
        Vec3 eye = p.getEyePosition();
        Vec3 look = p.getViewVector(1.0F);
        if (look.lengthSqr() < 1.0E-6) return null;
        Vec3 rayEnd = eye.add(look.normalize().scale(range));

        ClipContext clipCtx = new ClipContext(eye, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p);
        Vec3 blockHit = BlockGetter.traverseBlocks(eye, rayEnd, clipCtx, (ctx, pos) -> {
            if (!level.isInWorldBounds(pos)
                || level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
                return new AABB(pos).clip(eye, rayEnd).orElse(eye);
            }
            BlockState state = level.getBlockState(pos);
            VoxelShape shape = ctx.getBlockShape(state, level, pos);
            if (shape.isEmpty()) return null;
            BlockHitResult hit = shape.clip(eye, rayEnd, pos);
            return hit != null ? hit.getLocation() : null;
        }, ctx -> null);

        Vec3 effectiveEnd = blockHit != null ? blockHit : rayEnd;
        double bestDistSqr = eye.distanceToSqr(effectiveEnd);

        AABB searchBox = new AABB(eye, effectiveEnd).inflate(1.0);
        Villager best = null;
        for (Villager candidate : level.getEntitiesOfClass(Villager.class, searchBox,
            v -> v.isAlive() && !v.isRemoved())) {
            BlockPos vPos = candidate.blockPosition();
            if (!level.isInWorldBounds(vPos)
                || level.getChunkSource().getChunkNow(vPos.getX() >> 4, vPos.getZ() >> 4) == null) {
                continue;
            }
            AABB box = candidate.getBoundingBox();
            Vec3 hitPoint;
            if (box.contains(eye)) {
                hitPoint = eye;
            } else {
                Optional<Vec3> hitOpt = box.clip(eye, effectiveEnd);
                if (hitOpt.isEmpty()) continue;
                hitPoint = hitOpt.get();
            }
            double distSqr = eye.distanceToSqr(hitPoint);
            if (distSqr <= range * range && distSqr < bestDistSqr) {
                bestDistSqr = distSqr;
                best = candidate;
            }
        }
        return best;
    }

    // ---- Reroll Execution & Feedback ----------------------------------------------------------

    static RerollOutcome tryReroll(ServerPlayer p, ServerLevel level, Villager villager) {
        MinecraftServer server = level.getServer();
        long now = server.getTickCount();
        long playerUntil = PLAYER_COOLDOWNS.getOrDefault(p.getUUID(), 0L);
        long villagerUntil = VILLAGER_COOLDOWNS.getOrDefault(villager.getUUID(), 0L);
        long until = Math.max(playerUntil, villagerUntil);
        if (now < until) {
            long remaining = until - now;
            QuickHudPanel.yieldHud(p);
            p.sendOverlayMessage(Component.literal(sanitizeOverlay(
                "TradeCycle • Cooldown (" + remaining + " ticks)")));
            return RerollOutcome.COOLDOWN;
        }

        MerchantOffers previous = villager.getOffers();
        villager.setOffers(null);
        MerchantOffers fresh = villager.getOffers();
        if (fresh == null || fresh.isEmpty()) {
            villager.setOffers(previous);
            return RerollOutcome.FAILED;
        }

        pruneExpiredCooldowns(now);
        long nextAllowed = now + COOLDOWN_TICKS;
        PLAYER_COOLDOWNS.put(p.getUUID(), nextAllowed);
        VILLAGER_COOLDOWNS.put(villager.getUUID(), nextAllowed);

        level.playSound(null, villager.getX(), villager.getY(), villager.getZ(),
            SoundEvents.VILLAGER_WORK_LIBRARIAN, SoundSource.NEUTRAL, 1.0F, 1.0F);
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
            villager.getX(), villager.getY() + villager.getBbHeight() * 0.65, villager.getZ(),
            8, 0.35, 0.35, 0.35, 0.02);

        String preview = formatOfferPreview(fresh.getFirst());
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(preview));
        return RerollOutcome.SUCCESS;
    }

    static String formatOfferPreview(MerchantOffer offer) {
        if (offer == null) return sanitizeOverlay("Reroll • Updated");
        StringBuilder sb = new StringBuilder("Reroll • ");
        sb.append(describeStack(offer.getCostA()));
        ItemStack costB = offer.getCostB();
        if (!costB.isEmpty()) {
            sb.append(" + ").append(describeStack(costB));
        }
        sb.append(" -> ").append(describeStack(offer.getResult()));
        return sanitizeOverlay(sb.toString());
    }

    private static String describeStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "";
        String name = sanitizeText(stack.getHoverName().getString());
        String enchants = describeEnchantments(stack);
        String base = stack.getCount() + " " + name;
        return enchants.isEmpty() ? base : base + " (" + enchants + ")";
    }

    private static String describeEnchantments(ItemStack stack) {
        ItemEnchantments enchantments = stack.get(DataComponents.STORED_ENCHANTMENTS);
        if (enchantments == null || enchantments.isEmpty()) {
            enchantments = stack.get(DataComponents.ENCHANTMENTS);
        }
        if (enchantments == null || enchantments.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (var entry : enchantments.entrySet()) {
            String text = sanitizeText(Enchantment.getFullname(entry.getKey(), entry.getIntValue()).getString());
            if (text.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(text);
        }
        return sb.toString();
    }

    // ---- Sanitizer ----------------------------------------------------------------------------

    static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder out = new StringBuilder(raw.length());
        int i = 0;
        int len = raw.length();
        while (i < len) {
            int cp = raw.codePointAt(i);
            int chars = Character.charCount(cp);
            if (cp == '§') {
                i += chars;
                if (i < len) {
                    int nextCp = raw.codePointAt(i);
                    i += Character.charCount(nextCp);
                }
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                i += chars;
                continue;
            }
            if (Character.isWhitespace(cp) && cp != ' ') {
                out.append(' ');
            } else {
                out.appendCodePoint(cp);
            }
            i += chars;
        }
        return out.toString().trim();
    }

    static String sanitizeOverlay(String raw) {
        String cleaned = sanitizeText(raw);
        int cpCount = cleaned.codePointCount(0, cleaned.length());
        if (cpCount <= MAX_OVERLAY_CODE_POINTS) return cleaned;
        int endIndex = cleaned.offsetByCodePoints(0, MAX_OVERLAY_CODE_POINTS - 1);
        return cleaned.substring(0, endIndex) + "…";
    }
}
