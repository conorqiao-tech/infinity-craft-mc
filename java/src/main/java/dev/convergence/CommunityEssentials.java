package dev.convergence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Server-side Vanilla+ quality-of-life utilities using vanilla blocks, sounds, particles, and commands. */
final class CommunityEssentials {
    static final String STATE_KEY = "community_essentials_v1";
    static final int FORMAT_VERSION = 1;
    static final String TOGGLE_HARVEST = "harvest";
    static final String TOGGLE_DOORS = "doors";
    static final String TOGGLE_DEATH_COORDS = "death_coords";
    static final List<String> TOGGLES = List.of(TOGGLE_HARVEST, TOGGLE_DOORS, TOGGLE_DEATH_COORDS);
    static final String DEATH_DIM = "death_dim";
    static final String DEATH_X = "death_x";
    static final String DEATH_Y = "death_y";
    static final String DEATH_Z = "death_z";

    static final int MAIN_START = 9;
    static final int MAIN_END = 36;
    static final double SORT_CHEST_REACH = 5.0;
    static final int QUICKSTACK_RADIUS = 6;
    static final int SHARE_COOLDOWN_TICKS = 100;

    // Deliberately retained across disconnects (pruned lazily) so reconnecting cannot bypass share cooldown.
    private static final Map<UUID, Integer> LAST_SHARE_TICK = new HashMap<>();
    // Single-use suppression keyed to the exact player session, dimension, harvested position, and tick.
    private record HarvestSuppress(ServerPlayer player, ResourceKey<Level> dimension, BlockPos pos, int tick) {}
    private static final Map<UUID, HarvestSuppress> PENDING_OFFHAND_SUPPRESS = new HashMap<>();

    record DeathLocation(String dimension, int x, int y, int z) {}
    private record CropPlan(BlockState replantState, Item seedItem, Holder<SoundEvent> plantSound) {}
    private record TargetContainer(BlockPos canonicalPos, BlockPos displayPos, Container container, List<BlockEntity> entities) {}

    private static final class StackKey {
        final ItemStack sample;
        final int hash;

        StackKey(ItemStack stack) {
            this.sample = stack.copyWithCount(1);
            this.hash = ItemStack.hashItemAndComponents(this.sample);
        }

        @Override public int hashCode() {
            return hash;
        }

        @Override public boolean equals(Object obj) {
            return obj instanceof StackKey other && ItemStack.isSameItemSameComponents(sample, other.sample);
        }
    }

    private CommunityEssentials() {}

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static CompoundTag rawState(ServerPlayer player) {
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown or future-format saved data rather than overwriting it. */
    static boolean writable(ServerPlayer player) {
        var root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null || !(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        for (String toggle : TOGGLES) {
            if (saved.contains(toggle)) {
                if (!(saved.get(toggle) instanceof ByteTag)) return false;
                byte value = saved.getByteOr(toggle, (byte) -1);
                if (value != 0 && value != 1) return false;
            }
        }
        if (saved.contains(DEATH_DIM) && !(saved.get(DEATH_DIM) instanceof StringTag)) return false;
        if (saved.contains(DEATH_X) && !(saved.get(DEATH_X) instanceof IntTag)) return false;
        if (saved.contains(DEATH_Y) && !(saved.get(DEATH_Y) instanceof IntTag)) return false;
        if (saved.contains(DEATH_Z) && !(saved.get(DEATH_Z) instanceof IntTag)) return false;
        return true;
    }

    static boolean toggleEnabled(ServerPlayer player, String toggle) {
        if (!GameModes.state(player).contains(STATE_KEY)) return true;
        if (!writable(player)) return false;
        return rawState(player).getBooleanOr(toggle, true);
    }

    static int setToggle(ServerPlayer player, String toggle, boolean enabled) {
        if (!isCurrentPlayer(player) || !TOGGLES.contains(toggle)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved QoL settings need host review; existing data was preserved.");
            return 0;
        }
        var next = rawState(player).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(toggle, enabled);
        GameModes.state(player).put(STATE_KEY, next);
        PlayerPersistence.save(player);
        CommunityServer.say(player, "QoL " + toggle + " is now " + (enabled ? "ON" : "OFF") + ".");
        return 1;
    }

    static int showToggles(ServerPlayer player) {
        String status = "QoL settings • "
            + "harvest=" + (toggleEnabled(player, TOGGLE_HARVEST) ? "ON" : "OFF")
            + ", doors=" + (toggleEnabled(player, TOGGLE_DOORS) ? "ON" : "OFF")
            + ", death_coords=" + (toggleEnabled(player, TOGGLE_DEATH_COORDS) ? "ON" : "OFF")
            + ". Use /qol <harvest|doors|death_coords> <on|off>.";
        return CommunityServer.say(player, status);
    }

    static DeathLocation lastDeath(ServerPlayer player) {
        if (!writable(player)) return null;
        var saved = rawState(player);
        if (!saved.contains(DEATH_DIM) || !saved.contains(DEATH_X) || !saved.contains(DEATH_Y) || !saved.contains(DEATH_Z)) {
            return null;
        }
        String dim = saved.getStringOr(DEATH_DIM, "");
        if (dim.isEmpty()) return null;
        return new DeathLocation(dim, saved.getIntOr(DEATH_X, 0), saved.getIntOr(DEATH_Y, 0), saved.getIntOr(DEATH_Z, 0));
    }

    static boolean isMenuNavigationItem(ItemStack stack) {
        return !stack.isEmpty() && (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack));
    }

    static boolean isCustomOrMenuItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        return isMenuNavigationItem(stack)
            || Convergence.custom(stack)
            || "convergence".equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace());
    }

    static boolean worldInteractionAllowed(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (player.level() != level || !ServerMenu.allowed(player)) return false;
        if (player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        var mode = GameModes.current(player);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        if (mode != GameModes.of(level)) return false;
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(player, pos);
    }

    static boolean inventoryCommandAllowed(ServerPlayer player) {
        return ServerMenu.allowed(player)
            && BackpackStorage.storageAllowed(player)
            && InfinityJourney.emptyScreen(player)
            && player.gameMode.getGameModeForPlayer() != GameType.ADVENTURE
            && GameModes.current(player) == GameModes.of(player.level());
    }

    static boolean hasOversizedStack(List<ItemStack> stacks) {
        for (ItemStack stack : stacks) {
            if (!stack.isEmpty() && (stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Feature 1: Right-click crop harvest & auto-replant
    // ------------------------------------------------------------------

    private static CropPlan cropPlan(ServerLevel level, BlockPos pos, BlockState state) {
        Block block = state.getBlock();
        if (block instanceof CropBlock crop && crop.isMaxAge(state)) {
            ItemStack seed = state.getCloneItemStack(level, pos, false);
            if (seed.isEmpty() || seed.is(Items.AIR)) return null;
            return new CropPlan(crop.getStateForAge(0), seed.getItem(), SoundEvents.CROP_PLANTED);
        }
        if (block instanceof NetherWartBlock && state.getValue(NetherWartBlock.AGE) == NetherWartBlock.MAX_AGE) {
            return new CropPlan(state.setValue(NetherWartBlock.AGE, 0), Items.NETHER_WART, SoundEvents.NETHER_WART_PLANTED);
        }
        if (block instanceof CocoaBlock && state.getValue(CocoaBlock.AGE) == CocoaBlock.MAX_AGE) {
            // setValue preserves CocoaBlock.FACING and any other properties.
            return new CropPlan(state.setValue(CocoaBlock.AGE, 0), Items.COCOA_BEANS, SoundEvents.CROP_PLANTED);
        }
        return null;
    }

    static InteractionResult handleCropHarvest(ServerPlayer player, ServerLevel level, InteractionHand hand, BlockPos pos) {
        if (hand != InteractionHand.MAIN_HAND || player.isShiftKeyDown()) return InteractionResult.PASS;
        BlockState state = level.getBlockState(pos);
        CropPlan plan = cropPlan(level, pos, state);
        if (plan == null) return InteractionResult.PASS;
        if (!worldInteractionAllowed(player, level, pos) || !toggleEnabled(player, TOGGLE_HARVEST)) {
            return InteractionResult.PASS;
        }
        if (!Boolean.TRUE.equals(level.getGameRules().get(GameRules.BLOCK_DROPS))) {
            return InteractionResult.PASS;
        }
        ItemStack held = player.getMainHandItem();
        if (isCustomOrMenuItem(held)) return InteractionResult.PASS;
        if (!held.isEmpty() && !held.is(ItemTags.HOES) && !held.is(plan.seedItem())) {
            return InteractionResult.PASS;
        }
        if (state.getBlock() instanceof net.minecraft.world.level.block.CocoaBlock) {
            BlockPos support = pos.relative(state.getValue(net.minecraft.world.level.block.CocoaBlock.FACING));
            if (level.getChunkSource().getChunkNow(support.getX() >> 4, support.getZ() >> 4) == null) {
                return InteractionResult.PASS;
            }
        }
        if (!plan.replantState().canSurvive(level, pos)) {
            return InteractionResult.PASS;
        }

        List<ItemStack> rawDrops = Block.getDrops(state, level, pos, level.getBlockEntity(pos), player, held.copy());
        return applyCropHarvest(player, level, pos, state, plan.replantState(), plan.seedItem(), plan.plantSound(), held, rawDrops);
    }

    static InteractionResult applyCropHarvest(ServerPlayer player, ServerLevel level, BlockPos pos, BlockState state,
                                              BlockState replantState, Item seedItem, Holder<SoundEvent> plantSound,
                                              ItemStack held, List<ItemStack> rawDrops) {
        if (replantState.getBlock() instanceof net.minecraft.world.level.block.CocoaBlock) {
            BlockPos support = pos.relative(replantState.getValue(net.minecraft.world.level.block.CocoaBlock.FACING));
            if (level.getChunkSource().getChunkNow(support.getX() >> 4, support.getZ() >> 4) == null) {
                return InteractionResult.PASS;
            }
        }
        if (!replantState.canSurvive(level, pos)) {
            return InteractionResult.PASS;
        }
        List<ItemStack> drops = new ArrayList<>(rawDrops.size());
        for (ItemStack drop : rawDrops) {
            if (!drop.isEmpty()) drops.add(drop.copy());
        }

        boolean consumeFromInventory = false;
        int inventorySeedSlot = -1;
        if (!player.isCreative()) {
            boolean consumed = false;
            for (int i = 0; i < drops.size(); i++) {
                ItemStack drop = drops.get(i);
                if (drop.is(seedItem) && !isCustomOrMenuItem(drop)) {
                    drop.shrink(1);
                    if (drop.isEmpty()) drops.remove(i);
                    consumed = true;
                    break;
                }
            }
            if (!consumed) {
                var inventory = player.getInventory();
                for (int slot = 0; slot < MAIN_END; slot++) {
                    ItemStack stack = inventory.getItem(slot);
                    if (stack.is(seedItem) && !isCustomOrMenuItem(stack) && stack.getComponentsPatch().isEmpty()) {
                        inventorySeedSlot = slot;
                        consumeFromInventory = true;
                        consumed = true;
                        break;
                    }
                }
            }
            if (!consumed) {
                return InteractionResult.PASS;
            }
        }

        if (!level.setBlock(pos, replantState, Block.UPDATE_ALL)) {
            return InteractionResult.PASS;
        }

        if (consumeFromInventory) {
            ItemStack stack = player.getInventory().getItem(inventorySeedSlot);
            stack.shrink(1);
            if (stack.isEmpty()) {
                player.getInventory().setItem(inventorySeedSlot, ItemStack.EMPTY);
            }
            player.getInventory().setChanged();
            player.inventoryMenu.sendAllDataToRemote();
        }

        for (ItemStack drop : drops) {
            if (!drop.isEmpty()) {
                Block.popResource(level, pos, drop);
            }
        }

        if (!player.isCreative()) {
            player.awardStat(Stats.BLOCK_MINED.get(state.getBlock()));
            player.causeFoodExhaustion(0.005F);
            if (held.is(ItemTags.HOES)) {
                held.hurtAndBreak(1, player, InteractionHand.MAIN_HAND);
            }
        }

        if (state.is(Blocks.WHEAT)) {
            try {
                CommonsEvents.recordWheatHarvest(player);
            } catch (RuntimeException error) {
                System.err.println("[Infinity] Wheat Harvest progress could not be confirmed: " + error);
                CommunityServer.say(player, "Wheat Harvest progress could not be confirmed. Check Harvest Together.");
            }
        }

        int nowTick = level.getServer().getTickCount();
        PENDING_OFFHAND_SUPPRESS.values().removeIf(entry -> entry.tick() != nowTick);
        PENDING_OFFHAND_SUPPRESS.put(player.getUUID(),
            new HarvestSuppress(player, level.dimension(), pos.immutable(), nowTick));
        level.gameEvent(player, GameEvent.BLOCK_CHANGE, pos);
        double cx = pos.getX() + 0.5;
        double cy = pos.getY() + 0.3;
        double cz = pos.getZ() + 0.5;
        level.playSound(null, cx, cy, cz, SoundEvents.CROP_BREAK, SoundSource.BLOCKS, 0.7F, 1.0F);
        level.playSound(null, cx, cy, cz, plantSound, SoundSource.BLOCKS, 0.7F, 1.0F);
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER, cx, cy, cz, 4, 0.25, 0.15, 0.25, 0.01);
        return InteractionResult.SUCCESS_SERVER;
    }

    // ------------------------------------------------------------------
    // Feature 2: Double-door synchronized opening
    // ------------------------------------------------------------------

    static InteractionResult handleDoubleDoor(ServerPlayer player, ServerLevel level, InteractionHand hand, BlockPos pos) {
        if (hand != InteractionHand.MAIN_HAND || player.isShiftKeyDown()) return InteractionResult.PASS;
        BlockState clicked = level.getBlockState(pos);
        if (!(clicked.getBlock() instanceof DoorBlock door)) return InteractionResult.PASS;
        if (!door.type().canOpenByHand()) return InteractionResult.PASS;
        if (isCustomOrMenuItem(player.getMainHandItem())) return InteractionResult.PASS;
        if (!worldInteractionAllowed(player, level, pos) || !toggleEnabled(player, TOGGLE_DOORS)) {
            return InteractionResult.PASS;
        }

        boolean clickedLower = clicked.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER;
        BlockPos lowerPos = clickedLower ? pos : pos.below();
        BlockState lowerState = clickedLower ? clicked : level.getBlockState(lowerPos);
        if (!lowerState.is(door) || lowerState.getValue(DoorBlock.HALF) != DoubleBlockHalf.LOWER) {
            return InteractionResult.PASS;
        }
        if (!worldInteractionAllowed(player, level, lowerPos)) {
            return InteractionResult.PASS;
        }

        Direction facing = lowerState.getValue(DoorBlock.FACING);
        DoorHingeSide hinge = lowerState.getValue(DoorBlock.HINGE);
        Direction twinDirection = hinge == DoorHingeSide.LEFT ? facing.getClockWise() : facing.getCounterClockWise();
        BlockPos twinPos = lowerPos.relative(twinDirection);
        if (!worldInteractionAllowed(player, level, twinPos)) {
            return InteractionResult.PASS;
        }

        BlockState twinLower = level.getBlockState(twinPos);
        if (!twinLower.is(door)
            || twinLower.getValue(DoorBlock.HALF) != DoubleBlockHalf.LOWER
            || twinLower.getValue(DoorBlock.FACING) != facing
            || twinLower.getValue(DoorBlock.HINGE) == hinge) {
            return InteractionResult.PASS;
        }

        boolean nextOpen = !lowerState.getValue(DoorBlock.OPEN);
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_IMMEDIATE;
        // Toggle clicked door using vanilla behavior (updates state, plays one sound, emits one gameEvent).
        door.setOpen(player, level, lowerState, lowerPos, nextOpen);
        BlockPos upperPos = lowerPos.above();
        BlockState upperState = level.getBlockState(upperPos);
        if (upperState.is(door)
            && upperState.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER
            && upperState.getValue(DoorBlock.OPEN) != nextOpen) {
            level.setBlock(upperPos, upperState.setValue(DoorBlock.OPEN, nextOpen), flags);
        }

        boolean twinChanged = false;
        if (twinLower.getValue(DoorBlock.OPEN) != nextOpen) {
            level.setBlock(twinPos, twinLower.setValue(DoorBlock.OPEN, nextOpen), flags);
            twinChanged = true;
        }
        BlockPos twinUpperPos = twinPos.above();
        BlockState twinUpper = level.getBlockState(twinUpperPos);
        if (twinUpper.is(door)
            && twinUpper.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER
            && twinUpper.getValue(DoorBlock.FACING) == facing
            && twinUpper.getValue(DoorBlock.HINGE) != hinge
            && twinUpper.getValue(DoorBlock.OPEN) != nextOpen) {
            level.setBlock(twinUpperPos, twinUpper.setValue(DoorBlock.OPEN, nextOpen), flags);
            twinChanged = true;
        }
        if (twinChanged) {
            level.gameEvent(player, nextOpen ? GameEvent.BLOCK_OPEN : GameEvent.BLOCK_CLOSE, twinPos);
        }
        return InteractionResult.SUCCESS_SERVER;
    }

    // ------------------------------------------------------------------
    // Feature 3: /sort, /sort chest, /quickstack
    // ------------------------------------------------------------------

    private static Map<StackKey, Integer> totals(List<ItemStack> stacks) {
        var map = new HashMap<StackKey, Integer>(Math.max(16, stacks.size() * 2));
        for (ItemStack stack : stacks) {
            if (stack.isEmpty()) continue;
            map.merge(new StackKey(stack), stack.getCount(), Integer::sum);
        }
        return map;
    }

    static boolean sameMultiset(List<ItemStack> before, List<ItemStack> after) {
        return totals(before).equals(totals(after));
    }

    static List<ItemStack> mergeAndSort(List<ItemStack> before) {
        if (hasOversizedStack(before)) {
            throw new IllegalStateException("Oversized stack detected; aborting sort without changes.");
        }
        var merged = new ArrayList<ItemStack>();
        for (ItemStack source : before) {
            if (source.isEmpty()) continue;
            ItemStack remaining = source.copy();
            for (ItemStack dest : merged) {
                if (!ItemStack.isSameItemSameComponents(dest, remaining)) continue;
                int room = Math.max(0, dest.getMaxStackSize() - dest.getCount());
                int moved = Math.min(remaining.getCount(), room);
                if (moved > 0) {
                    dest.grow(moved);
                    remaining.shrink(moved);
                }
                if (remaining.isEmpty()) break;
            }
            if (!remaining.isEmpty()) {
                merged.add(remaining);
            }
        }
        merged.sort(Comparator
            .comparing((ItemStack s) -> BuiltInRegistries.ITEM.getKey(s.getItem()).toString())
            .thenComparing(s -> s.getHoverName().getString())
            .thenComparingInt(ItemStack::getDamageValue)
            .thenComparing((ItemStack a, ItemStack b) -> Integer.compare(b.getCount(), a.getCount()))
            .thenComparing(s -> s.getComponentsPatch().toString()));
        while (merged.size() < before.size()) {
            merged.add(ItemStack.EMPTY);
        }
        var result = merged.stream().map(ItemStack::copy).toList();
        if (hasOversizedStack(result) || !sameMultiset(before, result)) {
            throw new IllegalStateException("Inventory sort conservation check failed; aborting without changes.");
        }
        return result;
    }

    private static boolean slotsEqual(List<ItemStack> a, List<ItemStack> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!ItemStack.matches(a.get(i), b.get(i))) return false;
        }
        return true;
    }

    private static int nonEmptyCount(List<ItemStack> stacks) {
        int count = 0;
        for (ItemStack stack : stacks) {
            if (!stack.isEmpty()) count++;
        }
        return count;
    }

    static int sortInventory(ServerPlayer player) {
        if (!inventoryCommandAllowed(player)) {
            CommunityServer.say(player, "Inventory sorting is only available in Survival, Hardcore, or Creative with no container open.");
            return 0;
        }
        var inventory = player.getInventory();
        var before = new ArrayList<ItemStack>(MAIN_END - MAIN_START);
        for (int slot = MAIN_START; slot < MAIN_END; slot++) {
            before.add(inventory.getItem(slot).copy());
        }
        if (hasOversizedStack(before)) {
            CommunityServer.say(player, "Cannot sort: your main inventory contains an oversized item stack.");
            return 0;
        }
        var after = mergeAndSort(before);
        if (slotsEqual(before, after)) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal("Main inventory already sorted."));
            return 1;
        }
        for (int i = 0; i < after.size(); i++) {
            inventory.setItem(MAIN_START + i, after.get(i).copy());
        }
        inventory.setChanged();
        player.inventoryMenu.sendAllDataToRemote();
        PlayerPersistence.save(player);
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
            SoundEvents.UI_BUTTON_CLICK, SoundSource.PLAYERS, 0.5F, 1.3F);
        int stacks = nonEmptyCount(after);
        int merged = nonEmptyCount(before) - stacks;
        String suffix = merged > 0 ? ", merged " + merged + " stack" + (merged == 1 ? "" : "s") : "";
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal("Sorted main inventory (" + stacks + " stacks" + suffix + ")."));
        return 1;
    }

    private static boolean hasLineOfSight(ServerPlayer player, ServerLevel level, BlockPos targetPos) {
        Vec3 eye = player.getEyePosition();
        Vec3 center = Vec3.atCenterOf(targetPos);
        BlockHitResult hit = level.clip(new ClipContext(eye, center, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(targetPos);
    }

    private static TargetContainer resolveContainer(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null
            || !level.getWorldBorder().isWithinBounds(pos) || !level.mayInteract(player, pos)) {
            return null;
        }
        BlockState state = level.getBlockState(pos);
        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof ChestBlockEntity chest && state.getBlock() instanceof ChestBlock chestBlock) {
            if (chest.getLootTable() != null || chest.isLocked() || !chest.canOpen(player)) return null;
            if (!chest.getEntitiesWithContainerOpen().isEmpty()) return null;
            BlockPos canonical = pos.immutable();
            var entities = new ArrayList<BlockEntity>();
            entities.add(chest);
            if (state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                BlockPos otherPos = ChestBlock.getConnectedBlockPos(pos, state);
                if (level.getChunkSource().getChunkNow(otherPos.getX() >> 4, otherPos.getZ() >> 4) == null
                    || !level.getWorldBorder().isWithinBounds(otherPos) || !level.mayInteract(player, otherPos)) {
                    return null;
                }
                if (!(level.getBlockEntity(otherPos) instanceof ChestBlockEntity other)) return null;
                if (other.getLootTable() != null || other.isLocked() || !other.canOpen(player)) return null;
                if (!other.getEntitiesWithContainerOpen().isEmpty()) return null;
                entities.add(other);
                if (otherPos.asLong() < canonical.asLong()) canonical = otherPos.immutable();
            }
            Container container = ChestBlock.getContainer(chestBlock, state, level, pos, false);
            if (container == null || !container.stillValid(player)) return null;
            return new TargetContainer(canonical, canonical, container, List.copyOf(entities));
        }
        if (be instanceof BarrelBlockEntity barrel) {
            if (barrel.getLootTable() != null || barrel.isLocked() || !barrel.canOpen(player) || !barrel.stillValid(player)) {
                return null;
            }
            if (!barrel.getEntitiesWithContainerOpen().isEmpty()) return null;
            return new TargetContainer(pos.immutable(), pos.immutable(), barrel, List.of(barrel));
        }
        return null;
    }

    static int sortChest(ServerPlayer player) {
        if (!inventoryCommandAllowed(player)) {
            CommunityServer.say(player, "Chest sorting is only available in Survival, Hardcore, or Creative with no container open.");
            return 0;
        }
        HitResult hit = player.pick(SORT_CHEST_REACH, 1.0F, false);
        if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK) {
            CommunityServer.say(player, "Look at an unlocked chest or barrel within 5 blocks.");
            return 0;
        }
        return sortContainerAt(player, blockHit.getBlockPos());
    }

    static int sortContainerAt(ServerPlayer player, BlockPos pos) {
        if (!inventoryCommandAllowed(player)) {
            CommunityServer.say(player, "Chest sorting is only available in Survival, Hardcore, or Creative with no container open.");
            return 0;
        }
        ServerLevel level = player.level();
        TargetContainer target = resolveContainer(player, level, pos);
        if (target == null) {
            CommunityServer.say(player, "That block is not an accessible, unlocked, closed chest or barrel.");
            return 0;
        }
        Container container = target.container();
        var before = new ArrayList<ItemStack>(container.getContainerSize());
        for (int i = 0; i < container.getContainerSize(); i++) {
            before.add(container.getItem(i).copy());
        }
        if (hasOversizedStack(before)) {
            CommunityServer.say(player, "Cannot sort: that container holds an oversized item stack.");
            return 0;
        }
        var after = mergeAndSort(before);
        if (slotsEqual(before, after)) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal("Container already sorted."));
            return 1;
        }
        for (int i = 0; i < after.size(); i++) {
            container.setItem(i, after.get(i).copy());
        }
        container.setChanged();
        for (BlockEntity entity : target.entities()) entity.setChanged();
        level.playSound(null, target.displayPos().getX() + 0.5, target.displayPos().getY() + 0.5, target.displayPos().getZ() + 0.5,
            SoundEvents.UI_BUTTON_CLICK, SoundSource.BLOCKS, 0.5F, 1.15F);
        int stacks = nonEmptyCount(after);
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal("Sorted container (" + stacks + " stacks)."));
        return 1;
    }

    private static List<TargetContainer> scanContainers(ServerPlayer player, ServerLevel level) {
        BlockPos origin = player.blockPosition();
        Vec3 playerPos = player.position();
        double maxDistSq = QUICKSTACK_RADIUS * QUICKSTACK_RADIUS;
        var seen = new HashSet<BlockPos>();
        var found = new ArrayList<TargetContainer>();
        for (BlockPos pos : BlockPos.betweenClosed(
            origin.offset(-QUICKSTACK_RADIUS, -QUICKSTACK_RADIUS, -QUICKSTACK_RADIUS),
            origin.offset(QUICKSTACK_RADIUS, QUICKSTACK_RADIUS, QUICKSTACK_RADIUS))) {
            if (pos.distToCenterSqr(playerPos) > maxDistSq) continue;
            // Filter to already-loaded chunks and chests/barrels BEFORE running collision raycasts.
            if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) continue;
            BlockEntity candidate = level.getBlockEntity(pos);
            if (!(candidate instanceof ChestBlockEntity) && !(candidate instanceof BarrelBlockEntity)) continue;
            if (!hasLineOfSight(player, level, pos)) continue;
            TargetContainer target = resolveContainer(player, level, pos);
            if (target == null || !seen.add(target.canonicalPos())) continue;
            found.add(target);
        }
        found.sort(Comparator
            .comparingDouble((TargetContainer t) -> t.canonicalPos().distToCenterSqr(playerPos))
            .thenComparingLong(t -> t.canonicalPos().asLong()));
        return found;
    }

    private static boolean containerHasMatch(Container container, ItemStack candidate) {
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack existing = container.getItem(i);
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, candidate)) {
                return true;
            }
        }
        return false;
    }

    static int quickStack(ServerPlayer player) {
        if (!inventoryCommandAllowed(player)) {
            CommunityServer.say(player, "Quick-stack is only available in Survival, Hardcore, or Creative with no container open.");
            return 0;
        }
        var inventory = player.getInventory();
        var playerBefore = new ArrayList<ItemStack>(MAIN_END - MAIN_START);
        for (int slot = MAIN_START; slot < MAIN_END; slot++) {
            playerBefore.add(inventory.getItem(slot).copy());
        }
        if (hasOversizedStack(playerBefore)) {
            CommunityServer.say(player, "Cannot quick-stack: your main inventory contains an oversized item stack.");
            return 0;
        }

        ServerLevel level = player.level();
        var scanned = scanContainers(player, level);
        if (scanned.isEmpty()) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal("No visible, unlocked chests or barrels within " + QUICKSTACK_RADIUS + " blocks."));
            return 0;
        }

        var targets = new ArrayList<TargetContainer>(scanned.size());
        var containerSnapshots = new ArrayList<List<ItemStack>>(scanned.size());
        var beforeAll = new ArrayList<ItemStack>(playerBefore);
        int skippedOversized = 0;
        for (TargetContainer target : scanned) {
            var c = target.container();
            var snap = new ArrayList<ItemStack>(c.getContainerSize());
            for (int i = 0; i < c.getContainerSize(); i++) {
                snap.add(c.getItem(i).copy());
            }
            if (hasOversizedStack(snap)) {
                skippedOversized++;
                continue;
            }
            targets.add(target);
            containerSnapshots.add(snap);
            beforeAll.addAll(snap);
        }
        if (targets.isEmpty()) {
            CommunityServer.say(player, "Cannot quick-stack: nearby containers hold oversized item stacks.");
            return 0;
        }

        int[] movedPerContainer = new int[targets.size()];
        // Pass 1: top up matching partial stacks across ALL eligible containers first.
        for (int t = 0; t < targets.size(); t++) {
            Container container = targets.get(t).container();
            for (int slot = MAIN_START; slot < MAIN_END; slot++) {
                ItemStack source = inventory.getItem(slot);
                if (source.isEmpty() || isMenuNavigationItem(source)) continue;
                for (int cSlot = 0; cSlot < container.getContainerSize() && !source.isEmpty(); cSlot++) {
                    ItemStack dest = container.getItem(cSlot);
                    if (dest.isEmpty() || !ItemStack.isSameItemSameComponents(dest, source)) continue;
                    int maxStack = Math.min(dest.getMaxStackSize(), container.getMaxStackSize());
                    int moved = Math.min(source.getCount(), Math.max(0, maxStack - dest.getCount()));
                    if (moved > 0) {
                        dest.grow(moved);
                        source.shrink(moved);
                        movedPerContainer[t] += moved;
                    }
                }
                if (source.isEmpty()) {
                    inventory.setItem(slot, ItemStack.EMPTY);
                }
            }
        }
        // Pass 2: place remaining items into empty slots of containers that already hold a match.
        for (int t = 0; t < targets.size(); t++) {
            Container container = targets.get(t).container();
            for (int slot = MAIN_START; slot < MAIN_END; slot++) {
                ItemStack source = inventory.getItem(slot);
                if (source.isEmpty() || isMenuNavigationItem(source)) continue;
                if (!containerHasMatch(container, source)) continue;
                for (int cSlot = 0; cSlot < container.getContainerSize() && !source.isEmpty(); cSlot++) {
                    ItemStack dest = container.getItem(cSlot);
                    if (!dest.isEmpty() || !container.canPlaceItem(cSlot, source)) continue;
                    int maxStack = Math.min(source.getMaxStackSize(), container.getMaxStackSize());
                    int moved = Math.min(source.getCount(), Math.max(0, maxStack));
                    if (moved > 0) {
                        container.setItem(cSlot, source.copyWithCount(moved));
                        source.shrink(moved);
                        movedPerContainer[t] += moved;
                    }
                }
                if (source.isEmpty()) {
                    inventory.setItem(slot, ItemStack.EMPTY);
                }
            }
        }

        int totalMoved = 0;
        int touchedContainers = 0;
        for (int moved : movedPerContainer) {
            if (moved > 0) {
                totalMoved += moved;
                touchedContainers++;
            }
        }

        if (totalMoved > 0) {
            var afterAll = new ArrayList<ItemStack>();
            for (int slot = MAIN_START; slot < MAIN_END; slot++) afterAll.add(inventory.getItem(slot).copy());
            for (TargetContainer target : targets) {
                var c = target.container();
                for (int i = 0; i < c.getContainerSize(); i++) afterAll.add(c.getItem(i).copy());
            }
            if (hasOversizedStack(afterAll) || !sameMultiset(beforeAll, afterAll)) {
                for (int slot = MAIN_START; slot < MAIN_END; slot++) {
                    inventory.setItem(slot, playerBefore.get(slot - MAIN_START).copy());
                }
                for (int t = 0; t < targets.size(); t++) {
                    var c = targets.get(t).container();
                    var snap = containerSnapshots.get(t);
                    for (int i = 0; i < c.getContainerSize(); i++) c.setItem(i, snap.get(i).copy());
                    c.setChanged();
                    for (BlockEntity entity : targets.get(t).entities()) entity.setChanged();
                }
                inventory.setChanged();
                player.inventoryMenu.sendAllDataToRemote();
                throw new IllegalStateException("Quick-stack conservation check failed; rolled back all changes.");
            }
            // Mark destination containers/chunks dirty BEFORE saving player inventory.
            for (int t = 0; t < targets.size(); t++) {
                if (movedPerContainer[t] <= 0) continue;
                TargetContainer target = targets.get(t);
                target.container().setChanged();
                for (BlockEntity entity : target.entities()) entity.setChanged();
                BlockPos pos = target.displayPos();
                level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
                    pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 3, 0.25, 0.15, 0.25, 0.01);
            }
            inventory.setChanged();
            player.inventoryMenu.sendAllDataToRemote();
            PlayerPersistence.save(player);
            level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.BUNDLE_INSERT, SoundSource.PLAYERS, 0.7F, 1.1F);
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal(
                "Quick-stacked " + totalMoved + " item" + (totalMoved == 1 ? "" : "s")
                    + " into " + touchedContainers + " container" + (touchedContainers == 1 ? "" : "s") + "."));
        } else if (skippedOversized > 0) {
            CommunityServer.say(player, "No matching items moved; skipped " + skippedOversized + " container(s) with oversized stacks.");
        } else {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal("No matching items to quick-stack."));
        }
        return totalMoved;
    }

    // ------------------------------------------------------------------
    // Feature 4: Private death coords, portal-aware /coords, /qol
    // ------------------------------------------------------------------

    static String formatDimension(String id) {
        return switch (id) {
            case "minecraft:overworld" -> "Overworld";
            case "minecraft:the_nether" -> "Nether";
            case "minecraft:the_end" -> "End";
            case "convergence:creative" -> "Creative";
            case "convergence:hardcore" -> "Hardcore";
            case "convergence:hub" -> "Hub";
            case "convergence:minigames" -> "Minigames";
            case "convergence:adventure" -> "Adventure";
            default -> id;
        };
    }

    private static boolean coordsCommandAllowed(ServerPlayer player) {
        var mode = GameModes.current(player);
        return mode != GameModes.Mode.MINIGAMES && mode != GameModes.Mode.ADVENTURE;
    }

    static void recordDeath(ServerPlayer player) {
        // Guard against late callbacks from superseded player instances without requiring isAlive().
        if (!isCurrentPlayer(player)) return;
        var mode = GameModes.current(player);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) return;
        if (!writable(player)) return;
        BlockPos pos = player.blockPosition();
        String dim = player.level().dimension().identifier().toString();
        var next = rawState(player).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putString(DEATH_DIM, dim);
        next.putInt(DEATH_X, pos.getX());
        next.putInt(DEATH_Y, pos.getY());
        next.putInt(DEATH_Z, pos.getZ());
        GameModes.state(player).put(STATE_KEY, next);
        PlayerPersistence.save(player);
        if (toggleEnabled(player, TOGGLE_DEATH_COORDS)) {
            CommunityServer.say(player, "Last death saved privately: "
                + formatDimension(dim) + " (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()
                + "). Use /coords death to review.");
        }
    }

    static int showCoords(ServerPlayer player) {
        if (!coordsCommandAllowed(player)) {
            CommunityServer.say(player, "Coordinates are disabled in Minigames and Adventure modes.");
            return 0;
        }
        BlockPos pos = player.blockPosition();
        var dimKey = player.level().dimension();
        String dimId = dimKey.identifier().toString();
        StringBuilder message = new StringBuilder("Coords: ")
            .append(formatDimension(dimId))
            .append(" (").append(pos.getX()).append(", ").append(pos.getY()).append(", ").append(pos.getZ()).append(")");
        if (dimKey.equals(Level.OVERWORLD)) {
            message.append(" • Scaled Nether target: (")
                .append(Math.floorDiv(pos.getX(), 8)).append(", ")
                .append(pos.getY()).append(", ")
                .append(Math.floorDiv(pos.getZ(), 8)).append(")");
        } else if (dimKey.equals(Level.NETHER)) {
            message.append(" • Scaled Overworld target: (")
                .append(pos.getX() * 8L).append(", ")
                .append(pos.getY()).append(", ")
                .append(pos.getZ() * 8L).append(")");
        }
        return CommunityServer.say(player, message.toString());
    }

    static int showDeathCoords(ServerPlayer player) {
        DeathLocation death = lastDeath(player);
        if (death == null) {
            CommunityServer.say(player, "No death location saved yet.");
            return 0;
        }
        String currentDim = player.level().dimension().identifier().toString();
        String message = "Last death (private): "
            + formatDimension(death.dimension())
            + " (" + death.x() + ", " + death.y() + ", " + death.z() + ")";
        if (currentDim.equals(death.dimension())) {
            BlockPos now = player.blockPosition();
            double dx = now.getX() - death.x();
            double dy = now.getY() - death.y();
            double dz = now.getZ() - death.z();
            long distance = Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz));
            message += " • " + distance + " block" + (distance == 1 ? "" : "s") + " away";
        }
        return CommunityServer.say(player, message);
    }

    static int shareCoords(ServerPlayer player) {
        if (!coordsCommandAllowed(player)) {
            CommunityServer.say(player, "Sharing coordinates is disabled in Minigames and Adventure modes.");
            return 0;
        }
        var server = player.level().getServer();
        int nowTick = server.getTickCount();
        // Check share cooldown BEFORE allowChat() so cooldown-rejected retries do not consume chat throttle budget.
        LAST_SHARE_TICK.entrySet().removeIf(entry -> nowTick < entry.getValue() || nowTick - entry.getValue() >= SHARE_COOLDOWN_TICKS);
        if (LAST_SHARE_TICK.containsKey(player.getUUID())) {
            CommunityServer.say(player, "Please wait a few seconds before sharing coordinates again.");
            return 0;
        }
        if (!CommunityServer.get(server).allowChat(player)) {
            return 0;
        }
        LAST_SHARE_TICK.put(player.getUUID(), nowTick);
        BlockPos pos = player.blockPosition();
        GameModes.Mode senderMode = GameModes.current(player);
        String dimName = formatDimension(player.level().dimension().identifier().toString());
        Component shared = Component.literal("[Coords] ").withStyle(ChatFormatting.AQUA)
            .append(Component.literal(player.getName().getString() + " is at " + dimName
                + " (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ")").withStyle(ChatFormatting.WHITE));
        for (ServerPlayer recipient : server.getPlayerList().getPlayers()) {
            if (GameModes.current(recipient) == senderMode) {
                recipient.sendSystemMessage(shared);
            }
        }
        return 1;
    }

    static void register() {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(player instanceof ServerPlayer serverPlayer) || !(world instanceof ServerLevel serverLevel)) {
                return InteractionResult.PASS;
            }
            if (hand == InteractionHand.OFF_HAND) {
                int nowTick = serverLevel.getServer().getTickCount();
                PENDING_OFFHAND_SUPPRESS.values().removeIf(entry -> entry.tick() != nowTick);
                HarvestSuppress suppress = PENDING_OFFHAND_SUPPRESS.get(serverPlayer.getUUID());
                if (suppress != null
                    && suppress.player() == serverPlayer
                    && suppress.dimension().equals(serverLevel.dimension())
                    && suppress.tick() == nowTick
                    && hit != null && hit.getType() == HitResult.Type.BLOCK
                    && suppress.pos().equals(hit.getBlockPos())) {
                    PENDING_OFFHAND_SUPPRESS.remove(serverPlayer.getUUID(), suppress);
                    return InteractionResult.SUCCESS_SERVER;
                }
                return InteractionResult.PASS;
            }
            if (hit == null || hit.getType() != HitResult.Type.BLOCK) return InteractionResult.PASS;
            BlockPos pos = hit.getBlockPos();
            if (serverLevel.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return InteractionResult.PASS;
            InteractionResult cropResult = handleCropHarvest(serverPlayer, serverLevel, hand, pos);
            if (cropResult != InteractionResult.PASS) return cropResult;
            return handleDoubleDoor(serverPlayer, serverLevel, hand, pos);
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer player) recordDeath(player);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            var joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                PENDING_OFFHAND_SUPPRESS.remove(id);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            LAST_SHARE_TICK.clear();
            PENDING_OFFHAND_SUPPRESS.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
            dispatcher.register(Commands.literal("sort")
                .executes(ctx -> sortInventory(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("chest")
                    .executes(ctx -> sortChest(ctx.getSource().getPlayerOrException()))));

            dispatcher.register(Commands.literal("quickstack")
                .executes(ctx -> quickStack(ctx.getSource().getPlayerOrException())));

            dispatcher.register(Commands.literal("coords")
                .executes(ctx -> showCoords(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("death")
                    .executes(ctx -> showDeathCoords(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("share")
                    .executes(ctx -> shareCoords(ctx.getSource().getPlayerOrException()))));

            var qol = Commands.literal("qol")
                .executes(ctx -> showToggles(ctx.getSource().getPlayerOrException()));
            for (String toggle : TOGGLES) {
                qol.then(Commands.literal(toggle)
                    .then(Commands.literal("on").executes(ctx -> setToggle(ctx.getSource().getPlayerOrException(), toggle, true)))
                    .then(Commands.literal("off").executes(ctx -> setToggle(ctx.getSource().getPlayerOrException(), toggle, false))));
            }
            dispatcher.register(qol);
        });
    }
}
