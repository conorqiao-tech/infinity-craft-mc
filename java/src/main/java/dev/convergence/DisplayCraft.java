package dev.convergence;

import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.convergence.mixin.DisplayCraftArmorStandAccess;
import dev.convergence.mixin.DisplayCraftItemFrameAccess;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Rotations;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side DisplayCraft: waxed Item Frames (Java & Bedrock), Java-only invisible
 * Item Frames, and Armor Stand arms, base-plate toggle, and Bedrock-friendly pose cycling.
 */
public final class DisplayCraft {
    static final String WAXED_TAG = "display_craft_waxed";
    static final String HIDDEN_TAG = "display_craft_hidden";
    static final String POSE_TAG_PREFIX = "display_craft_pose:";
    static final double MAX_REACH = 5.0;
    /** Candidate ray exceeds MAX_REACH past the largest ArmorStand/ItemFrame AABB diagonal (~2.15 blocks) so oblique rays reach entities whose closest surface is <= MAX_REACH. */
    private static final double RAYCAST_PROBE_REACH = MAX_REACH + 2.5;
    static final double REVEAL_RADIUS = 8.0;
    static final double REVEAL_EMPTY_RADIUS = 5.0;
    private static final List<String> POSE_NAMES = Arrays.stream(StandPose.values())
        .map(p -> p.id)
        .toList();

    enum StandPose {
        DEFAULT("default", "Default", ArmorStand.ArmorStandPose.DEFAULT),
        ATTENTION("attention", "Attention", new ArmorStand.ArmorStandPose(
            new Rotations(0F, 0F, 0F),
            new Rotations(0F, 0F, 0F),
            new Rotations(0F, 0F, -2F),
            new Rotations(0F, 0F, 2F),
            new Rotations(0F, 0F, 0F),
            new Rotations(0F, 0F, 0F))),
        SALUTE("salute", "Salute", new ArmorStand.ArmorStandPose(
            new Rotations(5F, 0F, 0F),
            new Rotations(0F, 0F, 0F),
            new Rotations(-10F, 0F, -5F),
            new Rotations(-110F, -20F, 15F),
            new Rotations(0F, 0F, -1F),
            new Rotations(0F, 0F, 1F))),
        WAVE("wave", "Wave", new ArmorStand.ArmorStandPose(
            new Rotations(-5F, 10F, 5F),
            new Rotations(0F, 0F, 2F),
            new Rotations(15F, 0F, -10F),
            new Rotations(-140F, -10F, 25F),
            new Rotations(-2F, 0F, -3F),
            new Rotations(2F, 0F, 3F))),
        POINT("point", "Point", new ArmorStand.ArmorStandPose(
            new Rotations(-3F, -12F, 0F),
            new Rotations(0F, -6F, 0F),
            new Rotations(20F, 0F, -10F),
            new Rotations(-90F, -10F, 0F),
            new Rotations(-8F, 0F, -2F),
            new Rotations(8F, 0F, 2F))),
        HERO("hero", "Hero", new ArmorStand.ArmorStandPose(
            new Rotations(-8F, 8F, 0F),
            new Rotations(-4F, 6F, 0F),
            new Rotations(-30F, 15F, -35F),
            new Rotations(-30F, -15F, 35F),
            new Rotations(-12F, 0F, -10F),
            new Rotations(12F, 0F, 10F))),
        GUARD("guard", "Guard", new ArmorStand.ArmorStandPose(
            new Rotations(0F, 0F, 0F),
            new Rotations(4F, 0F, 0F),
            new Rotations(-45F, 25F, -10F),
            new Rotations(-65F, -15F, 10F),
            new Rotations(-15F, 0F, -6F),
            new Rotations(15F, 0F, 6F))),
        CELEBRATE("celebrate", "Celebrate", new ArmorStand.ArmorStandPose(
            new Rotations(-15F, 0F, 0F),
            new Rotations(-5F, 0F, 0F),
            new Rotations(-155F, 0F, -20F),
            new Rotations(-155F, 0F, 20F),
            new Rotations(-5F, 0F, -8F),
            new Rotations(5F, 0F, 8F))),
        SIT("sit", "Sit", new ArmorStand.ArmorStandPose(
            new Rotations(10F, 0F, 0F),
            new Rotations(8F, 0F, 0F),
            new Rotations(-35F, 0F, -10F),
            new Rotations(-35F, 0F, 10F),
            new Rotations(-90F, -10F, 0F),
            new Rotations(-90F, 10F, 0F)));

        final String id;
        final String displayName;
        final ArmorStand.ArmorStandPose pose;

        StandPose(String id, String displayName, ArmorStand.ArmorStandPose pose) {
            this.id = id;
            this.displayName = displayName;
            this.pose = pose;
        }

        static StandPose byName(String raw) {
            if (raw == null) return null;
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (StandPose value : values()) {
                if (value.id.equals(normalized)) {
                    return value;
                }
            }
            return null;
        }

        static StandPose current(ArmorStand stand) {
            for (String tag : stand.entityTags()) {
                if (tag.startsWith(POSE_TAG_PREFIX)) {
                    StandPose parsed = byName(tag.substring(POSE_TAG_PREFIX.length()));
                    if (parsed != null) return parsed;
                }
            }
            return DEFAULT;
        }

        static StandPose next(ArmorStand stand) {
            StandPose[] all = values();
            return all[(current(stand).ordinal() + 1) % all.length];
        }
    }

    private DisplayCraft() {}

    static void register() {
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (entity instanceof ItemFrame frame && isWaxProtected(frame)) {
                if (player instanceof ServerPlayer sp
                    && hand == InteractionHand.MAIN_HAND
                    && sp.isShiftKeyDown()
                    && sp.getMainHandItem().is(ItemTags.AXES)) {
                    if (displayAllowed(sp) && hasEmptyScreen(sp) && targetAllowed(sp, frame)) {
                        return unwaxFrame(sp, frame, sp.getMainHandItem(), hand, isCreative(sp), false);
                    }
                    if (!sp.isSpectator()) {
                        overlay(sp, "Cannot unwax that Item Frame from here.");
                    }
                    return InteractionResult.FAIL;
                }
                if (player instanceof ServerPlayer sp && hand == InteractionHand.MAIN_HAND && !sp.isSpectator()) {
                    overlay(sp, "Item Frame is waxed — sneak-use an Axe to unwax.");
                }
                return InteractionResult.FAIL;
            }
            if (!(entity instanceof ItemFrame) && !(entity instanceof ArmorStand)) {
                return InteractionResult.PASS;
            }
            if (!(player instanceof ServerPlayer sp)
                || hand != InteractionHand.MAIN_HAND
                || !sp.isShiftKeyDown()
                || !displayAllowed(sp)
                || !hasEmptyScreen(sp)) {
                return InteractionResult.PASS;
            }
            ItemStack held = sp.getMainHandItem();
            if (entity instanceof ItemFrame frame) {
                if (isProtectedFrame(frame) || !targetAllowed(sp, frame)) {
                    return InteractionResult.PASS;
                }
                if (held.is(Items.HONEYCOMB) && held.getComponentsPatch().isEmpty()) {
                    return waxFrame(sp, frame, held, hand, isCreative(sp), false);
                }
                if (held.is(Items.SHEARS)) {
                    return toggleFrameInvisible(sp, frame, held, hand, isCreative(sp), false);
                }
                return InteractionResult.PASS;
            }
            if (entity instanceof ArmorStand stand) {
                if (isProtectedStand(stand)
                    || (!targetAllowed(sp, stand) && raycastTarget(sp, ArmorStand.class) != stand)) {
                    return InteractionResult.PASS;
                }
                if (held.is(Items.STICK) && held.getComponentsPatch().isEmpty()) {
                    return enableStandArms(sp, stand, held, hand, isCreative(sp), false);
                }
                if (held.is(Items.SHEARS)) {
                    return toggleStandBasePlate(sp, stand, held, hand, isCreative(sp), false);
                }
                if (held.isEmpty()) {
                    return cycleStandPose(sp, stand);
                }
            }
            return InteractionResult.PASS;
        });

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!(entity instanceof ItemFrame frame)) {
                return InteractionResult.PASS;
            }
            if (isWaxProtected(frame)) {
                if (player instanceof ServerPlayer sp && !sp.isSpectator()) {
                    overlay(sp, "Item Frame is waxed — sneak-use an Axe to unwax.");
                }
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (!(world instanceof ServerLevel level)) {
                return true;
            }
            List<ItemFrame> attached = level.getEntitiesOfClass(
                ItemFrame.class,
                new AABB(pos).inflate(1.0),
                frame -> isWaxProtected(frame) && frame.blockPosition().relative(frame.getDirection().getOpposite()).equals(pos));
            if (!attached.isEmpty()) {
                if (player instanceof ServerPlayer sp && !sp.isSpectator()) {
                    overlay(sp, "Break blocked — unwax the attached Item Frame with an Axe first.");
                }
                return false;
            }
            return true;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, env) ->
            dispatcher.register(Commands.literal("display")
                .executes(DisplayCraft::helpCommand)
                .then(Commands.literal("help").executes(DisplayCraft::helpCommand))
                .then(Commands.literal("arms").executes(DisplayCraft::armsCommand))
                .then(Commands.literal("plate").executes(DisplayCraft::plateCommand))
                .then(Commands.literal("invisible").executes(DisplayCraft::invisibleCommand))
                .then(Commands.literal("wax").executes(DisplayCraft::waxCommand))
                .then(Commands.literal("unwax").executes(DisplayCraft::unwaxCommand))
                .then(Commands.literal("reveal").executes(DisplayCraft::revealCommand))
                .then(Commands.literal("pose")
                    .executes(DisplayCraft::poseListCommand)
                    .then(Commands.literal("list").executes(DisplayCraft::poseListCommand))
                    .then(Commands.literal("next").executes(DisplayCraft::poseNextCommand))
                    .then(Commands.argument("name", StringArgument.word())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> SuggestionContext.suggest(POSE_NAMES, builder)))
                        .executes(ctx -> poseNamedCommand(ctx, StringArgument.getString(ctx, "name")))))));
    }

    static boolean isWaxed(ItemFrame frame) {
        return frame.entityTags().contains(WAXED_TAG);
    }

    static boolean isManagedHidden(ItemFrame frame) {
        return frame.entityTags().contains(HIDDEN_TAG);
    }

    static boolean isDisplayManaged(ItemFrame frame) {
        return isWaxed(frame) || isManagedHidden(frame);
    }

    public static boolean isWaxProtected(ItemFrame frame) {
        return frame != null && !isProtectedFrame(frame) && isWaxed(frame) && !frame.getItem().isEmpty();
    }

    public static boolean shouldBlockFrameDamage(ItemFrame frame, DamageSource source) {
        return isWaxProtected(frame)
            && (source == null || !source.is(DamageTypeTags.BYPASSES_INVULNERABILITY));
    }

    /** Clears stale wax before an empty, unprotected frame accepts a new item (e.g. after external ownership ends). */
    public static void onFrameItemReplacing(ItemFrame frame, ItemStack nextStack) {
        if (frame == null
            || nextStack == null
            || nextStack.isEmpty()
            || isProtectedFrame(frame)
            || !frame.getItem().isEmpty()
            || !isWaxed(frame)) {
            return;
        }
        frame.removeTag(WAXED_TAG);
    }

    /** Enforces the invariant on live item changes: empty DisplayCraft-managed Item Frames become visible and untagged, leaving protected and map-authored frames untouched. */
    public static void onFrameItemChanged(ItemFrame frame) {
        if (frame == null || isProtectedFrame(frame) || !frame.getItem().isEmpty() || !isDisplayManaged(frame)) {
            return;
        }
        if (frame.isInvisible() && isManagedHidden(frame)) {
            frame.setInvisible(false);
        }
        if (isManagedHidden(frame)) {
            frame.removeTag(HIDDEN_TAG);
        }
        if (isWaxed(frame)) {
            frame.removeTag(WAXED_TAG);
        }
    }

    /** Reconciles DisplayCraft-managed frames after full deserialization while preserving protected and map-authored frames. */
    public static void onFrameLoaded(ItemFrame frame) {
        if (frame == null || isProtectedFrame(frame) || !frame.getItem().isEmpty() || !isDisplayManaged(frame)) {
            return;
        }
        if (frame.isInvisible() && isManagedHidden(frame)) {
            frame.setInvisible(false);
        }
        if (isManagedHidden(frame)) {
            frame.removeTag(HIDDEN_TAG);
        }
        if (isWaxed(frame)) {
            frame.removeTag(WAXED_TAG);
        }
    }

    static boolean isCreative(ServerPlayer player) {
        return player.isCreative();
    }

    static boolean hasEmptyScreen(ServerPlayer player) {
        return player.containerMenu == player.inventoryMenu && player.containerMenu.getCarried().isEmpty();
    }

    static boolean displayAllowed(ServerPlayer player) {
        if (!ServerMenu.allowed(player)
            || player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) {
            return false;
        }
        GameModes.Mode mode;
        try {
            mode = GameModes.current(player);
        } catch (IllegalStateException ignored) {
            return false;
        }
        if (mode != GameModes.Mode.SURVIVAL
            && mode != GameModes.Mode.HARDCORE
            && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        return mode == GameModes.of(player.level());
    }

    private static boolean hasForeignFrameTag(ItemFrame frame) {
        for (String tag : frame.entityTags()) {
            if (!WAXED_TAG.equals(tag) && !HIDDEN_TAG.equals(tag)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasForeignStandTag(ArmorStand stand) {
        for (String tag : stand.entityTags()) {
            if (!tag.startsWith(POSE_TAG_PREFIX)
                || StandPose.byName(tag.substring(POSE_TAG_PREFIX.length())) == null) {
                return true;
            }
        }
        return false;
    }

    static boolean isProtectedFrameItem(ItemStack stack) {
        return !stack.isEmpty() && (VanillaPlusCraft.custom(stack) || CreativeGearPicker.isPicker(stack));
    }

    static boolean isProtectedFrame(ItemFrame frame) {
        return frame == null
            || !frame.isAlive()
            || frame.isRemoved()
            || frame.isInvulnerable()
            || ((DisplayCraftItemFrameAccess) frame).infinity$isFixed()
            || (frame.isInvisible() && !isManagedHidden(frame))
            || hasForeignFrameTag(frame)
            || isProtectedFrameItem(frame.getItem());
    }

    static boolean isProtectedStand(ArmorStand stand) {
        return stand == null
            || !stand.isAlive()
            || stand.isRemoved()
            || stand.isMarker()
            || stand.isInvisible()
            || stand.isInvulnerable()
            || ((DisplayCraftArmorStandAccess) stand).infinity$disabledSlots() != 0
            || hasForeignStandTag(stand);
    }

    static boolean blockAllowed(ServerPlayer player, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(player, pos);
    }

    private static Vec3 closestPoint(AABB box, Vec3 point) {
        return new Vec3(
            Math.clamp(point.x, box.minX, box.maxX),
            Math.clamp(point.y, box.minY, box.maxY),
            Math.clamp(point.z, box.minZ, box.maxZ));
    }

    static boolean hasLineOfSightPoint(ServerPlayer player, Vec3 target) {
        ServerLevel level = player.level();
        Vec3 eye = player.getEyePosition();
        if (!rayChunksLoaded(level, eye, target)) {
            return false;
        }
        BlockHitResult hit = level.clip(new ClipContext(
            eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        return hit.getType() == HitResult.Type.MISS
            || eye.distanceTo(hit.getLocation()) >= eye.distanceTo(target) - 0.05;
    }

    static boolean hasLineOfSight(ServerPlayer player, Entity entity) {
        AABB box = entity.getBoundingBox();
        if (hasLineOfSightPoint(player, box.getCenter())) {
            return true;
        }
        if (entity instanceof ArmorStand) {
            double cx = box.getCenter().x;
            double cz = box.getCenter().z;
            Vec3 headTarget = new Vec3(cx, box.minY + (box.maxY - box.minY) * 0.85, cz);
            if (hasLineOfSightPoint(player, headTarget)) {
                return true;
            }
            Vec3 crownTarget = new Vec3(cx, box.maxY - 0.05, cz);
            return hasLineOfSightPoint(player, crownTarget);
        }
        return false;
    }

    static boolean targetAllowed(ServerPlayer player, Entity entity) {
        return targetAllowed(player, entity, null);
    }

    static boolean targetAllowed(ServerPlayer player, Entity entity, Vec3 aimPoint) {
        if (entity == null || !entity.isAlive() || entity.isRemoved() || player.level() != entity.level()) {
            return false;
        }
        ServerLevel level = player.level();
        BlockPos pos = entity.blockPosition();
        if (!blockAllowed(player, level, pos)) {
            return false;
        }
        if (entity instanceof ItemFrame frame) {
            BlockPos support = pos.relative(frame.getDirection().getOpposite());
            if (!blockAllowed(player, level, support)) {
                return false;
            }
        }
        Vec3 eye = player.getEyePosition();
        if (closestPoint(entity.getBoundingBox(), eye).distanceTo(eye) > MAX_REACH) {
            return false;
        }
        return aimPoint != null
            ? hasLineOfSightPoint(player, aimPoint)
            : hasLineOfSight(player, entity);
    }

    private static boolean rayChunksLoaded(ServerLevel level, Vec3 start, Vec3 end) {
        double sx = Mth.lerp(-1.0E-7, start.x, end.x);
        double sz = Mth.lerp(-1.0E-7, start.z, end.z);
        double ex = Mth.lerp(-1.0E-7, end.x, start.x);
        double ez = Mth.lerp(-1.0E-7, end.z, start.z);
        int minCx = Math.min(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int maxCx = Math.max(Mth.floor(sx), Mth.floor(ex)) >> 4;
        int minCz = Math.min(Mth.floor(sz), Mth.floor(ez)) >> 4;
        int maxCz = Math.max(Mth.floor(sz), Mth.floor(ez)) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Vec3 clampRayToLoadedChunks(ServerLevel level, Vec3 start, Vec3 dir, double maxDist) {
        if (!rayChunksLoaded(level, start, start)) {
            return null;
        }
        Vec3 fullEnd = start.add(dir.scale(maxDist));
        if (rayChunksLoaded(level, start, fullEnd)) {
            return fullEnd;
        }
        double lo = 0.0;
        double hi = maxDist;
        for (int i = 0; i < 12; i++) {
            double mid = 0.5 * (lo + hi);
            if (rayChunksLoaded(level, start, start.add(dir.scale(mid)))) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return lo > 1.0E-4 ? start.add(dir.scale(lo)) : null;
    }

    static <T extends Entity> T raycastTarget(ServerPlayer player, Class<T> type) {
        ServerLevel level = player.level();
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F);
        Vec3 maxEnd = clampRayToLoadedChunks(level, eye, look, RAYCAST_PROBE_REACH);
        if (maxEnd == null) {
            return null;
        }
        double loadedReach = eye.distanceTo(maxEnd);
        BlockHitResult blockHit = level.clip(new ClipContext(
            eye, maxEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        double maxDist = blockHit.getType() == HitResult.Type.BLOCK
            ? Math.min(loadedReach, eye.distanceTo(blockHit.getLocation()))
            : loadedReach;
        Vec3 blockEnd = eye.add(look.scale(maxDist));
        AABB box = new AABB(eye, blockEnd).inflate(1.0);
        // Intentionally includes invisible entities so /display can manage invisible Item Frames.
        EntityHitResult hit = ProjectileUtil.getEntityHitResult(
            player, eye, blockEnd, box,
            entity -> type.isInstance(entity) && !entity.isRemoved() && entity.isAlive(),
            maxDist * maxDist);
        if (hit == null || !type.isInstance(hit.getEntity())) {
            return null;
        }
        T entity = type.cast(hit.getEntity());
        return targetAllowed(player, entity, hit.getLocation()) ? entity : null;
    }

    private static void playSound(ServerLevel level, Entity entity, SoundEvent sound) {
        level.playSound(null, entity.blockPosition(), sound, SoundSource.BLOCKS, 0.85F, 1.0F);
    }

    private static void overlay(ServerPlayer sp, String message) {
        QuickHudPanel.yieldHud(sp);
        sp.sendOverlayMessage(Component.literal(message));
    }

    private static void feedback(ServerPlayer sp, String message, boolean chatToo) {
        if (!sp.isSpectator()) {
            overlay(sp, message);
        }
        if (chatToo && !sp.isSpectator()) {
            CommunityServer.say(sp, message);
        }
    }

    private static InteractionResult waxFrame(
        ServerPlayer sp,
        ItemFrame frame,
        ItemStack held,
        InteractionHand hand,
        boolean free,
        boolean chatFeedback
    ) {
        if (frame.getItem().isEmpty()) {
            feedback(sp, "Place an item in the frame before waxing it.", chatFeedback);
            return InteractionResult.FAIL;
        }
        if (isWaxed(frame)) {
            feedback(sp, "Item Frame is already waxed.", chatFeedback);
            return InteractionResult.FAIL;
        }
        if (!frame.addTag(WAXED_TAG)) {
            feedback(sp, "Could not wax this Item Frame.", chatFeedback);
            return InteractionResult.FAIL;
        }
        if (!free) {
            held.consume(1, sp);
        }
        playSound(sp.level(), frame, SoundEvents.HONEYCOMB_WAX_ON.value());
        Vec3 c = frame.getBoundingBox().getCenter();
        sp.level().sendParticles(sp, ParticleTypes.WAX_ON, false, false, c.x, c.y, c.z, 6, 0.2, 0.2, 0.2, 0.01);
        feedback(sp, "Item Frame waxed (sneak-use an Axe to unwax).", chatFeedback);
        return InteractionResult.SUCCESS_SERVER;
    }

    private static InteractionResult unwaxFrame(
        ServerPlayer sp,
        ItemFrame frame,
        ItemStack held,
        InteractionHand hand,
        boolean free,
        boolean chatFeedback
    ) {
        if (!isWaxProtected(frame)) {
            feedback(sp, "Item Frame is not waxed.", chatFeedback);
            return InteractionResult.FAIL;
        }
        frame.removeTag(WAXED_TAG);
        if (!free) {
            held.hurtAndBreak(1, sp, hand);
        }
        playSound(sp.level(), frame, SoundEvents.AXE_WAX_OFF.value());
        Vec3 c = frame.getBoundingBox().getCenter();
        sp.level().sendParticles(sp, ParticleTypes.WAX_OFF, false, false, c.x, c.y, c.z, 6, 0.2, 0.2, 0.2, 0.01);
        feedback(sp, "Item Frame unwaxed.", chatFeedback);
        return InteractionResult.SUCCESS_SERVER;
    }

    private static InteractionResult toggleFrameInvisible(
        ServerPlayer sp,
        ItemFrame frame,
        ItemStack held,
        InteractionHand hand,
        boolean free,
        boolean chatFeedback
    ) {
        if (frame.isInvisible() && !isManagedHidden(frame)) {
            feedback(sp, "That invisible Item Frame is not managed by DisplayCraft.", chatFeedback);
            return InteractionResult.FAIL;
        }
        if (!frame.isInvisible() && CrossplaySupport.bedrock(sp)) {
            feedback(sp,
                "Invisible Item Frames are currently Java-only (Bedrock renders frames visibly). Waxing and Armor Stand tools work on Bedrock.",
                true);
            return InteractionResult.FAIL;
        }
        if (frame.getItem().isEmpty()) {
            feedback(sp,
                frame.isInvisible()
                    ? "Use /display reveal to restore empty invisible Item Frames."
                    : "Place an item in the frame before making it invisible.",
                chatFeedback);
            return InteractionResult.FAIL;
        }
        boolean nextInvisible = !frame.isInvisible();
        if (nextInvisible) {
            if (!isManagedHidden(frame) && !frame.addTag(HIDDEN_TAG)) {
                feedback(sp, "Could not hide this Item Frame.", chatFeedback);
                return InteractionResult.FAIL;
            }
            if (!free) {
                held.hurtAndBreak(1, sp, hand);
            }
            frame.setInvisible(true);
        } else {
            if (!free) {
                held.hurtAndBreak(1, sp, hand);
            }
            frame.setInvisible(false);
            frame.removeTag(HIDDEN_TAG);
        }
        playSound(sp.level(), frame, SoundEvents.SHEEP_SHEAR);
        feedback(sp, nextInvisible ? "Item Frame is now invisible." : "Item Frame is now visible.", chatFeedback);
        return InteractionResult.SUCCESS_SERVER;
    }

    private static InteractionResult enableStandArms(
        ServerPlayer sp,
        ArmorStand stand,
        ItemStack held,
        InteractionHand hand,
        boolean free,
        boolean chatFeedback
    ) {
        if (stand.showArms()) {
            feedback(sp, "Armor Stand already has arms.", chatFeedback);
            return InteractionResult.FAIL;
        }
        if (!free) {
            held.consume(1, sp);
        }
        stand.setShowArms(true);
        playSound(sp.level(), stand, SoundEvents.ARMOR_STAND_PLACE);
        feedback(sp, "Armor Stand arms added.", chatFeedback);
        return InteractionResult.SUCCESS_SERVER;
    }

    private static InteractionResult toggleStandBasePlate(
        ServerPlayer sp,
        ArmorStand stand,
        ItemStack held,
        InteractionHand hand,
        boolean free,
        boolean chatFeedback
    ) {
        boolean hidePlate = stand.showBasePlate();
        if (!free) {
            held.hurtAndBreak(1, sp, hand);
        }
        stand.setNoBasePlate(hidePlate);
        playSound(sp.level(), stand, SoundEvents.SHEEP_SHEAR);
        feedback(sp, hidePlate ? "Armor Stand base plate hidden." : "Armor Stand base plate shown.", chatFeedback);
        return InteractionResult.SUCCESS_SERVER;
    }

    private static InteractionResult applyStandPose(ServerPlayer sp, ArmorStand stand, StandPose pose, boolean chatFeedback) {
        String nextTag = POSE_TAG_PREFIX + pose.id;
        List<String> existing = stand.entityTags().stream()
            .filter(tag -> tag.startsWith(POSE_TAG_PREFIX) && !tag.equals(nextTag))
            .toList();
        if (!stand.entityTags().contains(nextTag)) {
            if (!stand.addTag(nextTag)) {
                if (existing.isEmpty()) {
                    feedback(sp, "Could not apply Armor Stand pose.", chatFeedback);
                    return InteractionResult.FAIL;
                }
                String reclaimed = existing.get(0);
                stand.removeTag(reclaimed);
                if (!stand.addTag(nextTag)) {
                    stand.addTag(reclaimed);
                    feedback(sp, "Could not apply Armor Stand pose.", chatFeedback);
                    return InteractionResult.FAIL;
                }
                for (int i = 1; i < existing.size(); i++) {
                    stand.removeTag(existing.get(i));
                }
            } else {
                for (String old : existing) {
                    stand.removeTag(old);
                }
            }
        } else {
            for (String old : existing) {
                stand.removeTag(old);
            }
        }
        stand.setArmorStandPose(pose.pose);
        playSound(sp.level(), stand, SoundEvents.ARMOR_STAND_HIT);
        feedback(sp, "Armor Stand pose: " + pose.displayName, chatFeedback);
        return InteractionResult.SUCCESS_SERVER;
    }

    private static InteractionResult cycleStandPose(ServerPlayer sp, ArmorStand stand) {
        return applyStandPose(sp, stand, StandPose.next(stand), false);
    }

    private static ServerPlayer requireAllowed(CommandContext<CommandSourceStack> ctx, boolean requireEmptyScreen)
        throws CommandSyntaxException {
        ServerPlayer sp = ctx.getSource().getPlayerOrException();
        if (sp.isSpectator()) {
            return null;
        }
        if (!displayAllowed(sp)) {
            feedback(sp, "DisplayCraft is only available in Survival, Hardcore, or Creative in that mode's world.", true);
            return null;
        }
        if (requireEmptyScreen && !hasEmptyScreen(sp)) {
            feedback(sp, "Close any open menu before running DisplayCraft actions.", true);
            return null;
        }
        return sp;
    }

    private static int helpCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, false);
        if (sp == null) return 0;
        CommunityServer.say(sp,
            "DisplayCraft: Sneak-use Honeycomb/Shears/Axe on Item Frames (invisibility is Java-only), "
                + "Stick/Shears/empty hand on Armor Stands. "
                + "Commands: /display invisible | wax | unwax | reveal | arms | plate | pose [list|next|<name>].");
        return 1;
    }

    private static int poseListCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, false);
        if (sp == null) return 0;
        String names = Arrays.stream(StandPose.values()).map(p -> p.id).collect(Collectors.joining(", "));
        CommunityServer.say(sp, "Armor Stand poses: " + names + ".");
        return 1;
    }

    private static int poseNextCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        ArmorStand stand = raycastTarget(sp, ArmorStand.class);
        if (stand == null || isProtectedStand(stand)) {
            feedback(sp, "Look at an editable Armor Stand within 5 blocks.", true);
            return 0;
        }
        return applyStandPose(sp, stand, StandPose.next(stand), true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int poseNamedCommand(CommandContext<CommandSourceStack> ctx, String rawName)
        throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        StandPose pose = StandPose.byName(rawName);
        if (pose == null) {
            String names = Arrays.stream(StandPose.values()).map(p -> p.id).collect(Collectors.joining(", "));
            feedback(sp, "Unknown pose. Try: " + names + ".", true);
            return 0;
        }
        ArmorStand stand = raycastTarget(sp, ArmorStand.class);
        if (stand == null || isProtectedStand(stand)) {
            feedback(sp, "Look at an editable Armor Stand within 5 blocks.", true);
            return 0;
        }
        return applyStandPose(sp, stand, pose, true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int armsCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        ArmorStand stand = raycastTarget(sp, ArmorStand.class);
        if (stand == null || isProtectedStand(stand)) {
            feedback(sp, "Look at an editable Armor Stand within 5 blocks.", true);
            return 0;
        }
        boolean free = isCreative(sp);
        ItemStack held = sp.getMainHandItem();
        if (!free && !(held.is(Items.STICK) && held.getComponentsPatch().isEmpty())) {
            feedback(sp, "Hold a plain Stick in your main hand to add Armor Stand arms.", true);
            return 0;
        }
        return enableStandArms(sp, stand, held, InteractionHand.MAIN_HAND, free, true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int plateCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        ArmorStand stand = raycastTarget(sp, ArmorStand.class);
        if (stand == null || isProtectedStand(stand)) {
            feedback(sp, "Look at an editable Armor Stand within 5 blocks.", true);
            return 0;
        }
        boolean free = isCreative(sp);
        ItemStack held = sp.getMainHandItem();
        if (!free && !held.is(Items.SHEARS)) {
            feedback(sp, "Hold Shears in your main hand to toggle the Armor Stand base plate.", true);
            return 0;
        }
        return toggleStandBasePlate(sp, stand, held, InteractionHand.MAIN_HAND, free, true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int invisibleCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        ItemFrame frame = raycastTarget(sp, ItemFrame.class);
        if (frame == null || isProtectedFrame(frame)) {
            feedback(sp, "Look at an editable Item Frame within 5 blocks.", true);
            return 0;
        }
        if (isWaxProtected(frame)) {
            feedback(sp, "Item Frame is waxed — sneak-use an Axe or /display unwax first.", true);
            return 0;
        }
        if (frame.isInvisible() && !isManagedHidden(frame)) {
            feedback(sp, "That invisible Item Frame is not managed by DisplayCraft.", true);
            return 0;
        }
        if (!frame.isInvisible() && CrossplaySupport.bedrock(sp)) {
            feedback(sp,
                "Invisible Item Frames are currently Java-only (Bedrock renders frames visibly). Waxing and Armor Stand tools work on Bedrock.",
                true);
            return 0;
        }
        boolean free = isCreative(sp);
        ItemStack held = sp.getMainHandItem();
        if (!free && !held.is(Items.SHEARS)) {
            feedback(sp, "Hold Shears in your main hand to toggle Item Frame visibility.", true);
            return 0;
        }
        return toggleFrameInvisible(sp, frame, held, InteractionHand.MAIN_HAND, free, true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int waxCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        ItemFrame frame = raycastTarget(sp, ItemFrame.class);
        if (frame == null || isProtectedFrame(frame)) {
            feedback(sp, "Look at an editable Item Frame within 5 blocks.", true);
            return 0;
        }
        boolean free = isCreative(sp);
        ItemStack held = sp.getMainHandItem();
        if (!free && !(held.is(Items.HONEYCOMB) && held.getComponentsPatch().isEmpty())) {
            feedback(sp, "Hold a plain Honeycomb in your main hand to wax an Item Frame.", true);
            return 0;
        }
        return waxFrame(sp, frame, held, InteractionHand.MAIN_HAND, free, true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int unwaxCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, true);
        if (sp == null) return 0;
        ItemFrame frame = raycastTarget(sp, ItemFrame.class);
        if (frame == null || isProtectedFrame(frame)) {
            feedback(sp, "Look at an editable Item Frame within 5 blocks.", true);
            return 0;
        }
        boolean free = isCreative(sp);
        ItemStack held = sp.getMainHandItem();
        if (!free && !held.is(ItemTags.AXES)) {
            feedback(sp, "Hold an Axe in your main hand to unwax an Item Frame.", true);
            return 0;
        }
        return unwaxFrame(sp, frame, held, InteractionHand.MAIN_HAND, free, true) == InteractionResult.SUCCESS_SERVER ? 1 : 0;
    }

    private static int revealCommand(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer sp = requireAllowed(ctx, false);
        if (sp == null) return 0;
        ServerLevel level = sp.level();
        Vec3 eye = sp.getEyePosition();
        boolean canRestore = hasEmptyScreen(sp);
        AABB box = new AABB(eye, eye).inflate(REVEAL_RADIUS + 1.0);
        int highlighted = 0;
        int restored = 0;
        for (ItemFrame frame : level.getEntitiesOfClass(ItemFrame.class, box,
            entity -> !isProtectedFrame(entity) && entity.isInvisible() && isManagedHidden(entity))) {
            double surfaceDist = closestPoint(frame.getBoundingBox(), eye).distanceTo(eye);
            if (surfaceDist > REVEAL_RADIUS) continue;
            BlockPos pos = frame.blockPosition();
            BlockPos support = pos.relative(frame.getDirection().getOpposite());
            if (!blockAllowed(sp, level, pos) || !blockAllowed(sp, level, support)) continue;
            if (!hasLineOfSight(sp, frame)) continue;
            Vec3 c = frame.getBoundingBox().getCenter();
            level.sendParticles(sp, ParticleTypes.GLOW, false, false, c.x, c.y, c.z, 4, 0.2, 0.2, 0.2, 0.01);
            highlighted++;
            if (canRestore && frame.getItem().isEmpty() && surfaceDist <= REVEAL_EMPTY_RADIUS) {
                onFrameItemChanged(frame);
                restored++;
            }
        }
        String summary = canRestore
            ? "Highlighted " + highlighted + " invisible Item Frame" + (highlighted == 1 ? "" : "s")
                + " (restored " + restored + " empty)."
            : "Highlighted " + highlighted + " invisible Item Frame" + (highlighted == 1 ? "" : "s")
                + " (close menus and empty cursor to restore empty frames).";
        feedback(sp, summary, true);
        return 1;
    }
}
