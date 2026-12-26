package dev.convergence;

import eu.pb4.polymer.core.api.block.PolymerBlockUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Companion to CommunityEssentials (non-sneak 1x1 harvest): sneak+use a mature crop with a vanilla
 * Iron/Gold hoe (3x3) or Diamond/Netherite hoe (5x5) to harvest and replant on the server thread.
 */
final class CropHarvesterHoe {
    static final String STATE_KEY = "scythe_harvest_v1";
    static final int FORMAT_VERSION = 1;
    static final String FIELD_ENABLED = "enabled";
    static final int MAIN_SLOTS = 36;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    private static final int MAX_PARTICLE_BURSTS = 9;

    private record CropPlan(BlockState replantState, Item seedItem, Holder<SoundEvent> plantSound) {}
    record CropResult(boolean harvested, boolean inventoryChanged, Holder<SoundEvent> plantSound) {}
    private record HarvestSuppress(ServerPlayer player, ResourceKey<Level> dimension, BlockPos pos, int tick) {}

    private static final Map<UUID, HarvestSuppress> PENDING_OFFHAND_SUPPRESS = new HashMap<>();

    private CropHarvesterHoe() {}

    static void register() {
        UseBlockCallback.EVENT.register(CropHarvesterHoe::onUseBlock);
        PolymerBlockUtils.POLYMER_BLOCK_INTERACTION_CHECK.register((state, player, hand, stack, world, hit, result) -> {
            if (hand != InteractionHand.MAIN_HAND || result != InteractionResult.SUCCESS_SERVER
                || !(player instanceof ServerPlayer sp) || !(world instanceof ServerLevel sl)
                || hit == null || hit.getType() != HitResult.Type.BLOCK) {
                return false;
            }
            HarvestSuppress suppress = PENDING_OFFHAND_SUPPRESS.get(sp.getUUID());
            int nowTick = sl.getServer().getTickCount();
            return suppress != null
                && suppress.player() == sp
                && suppress.dimension().equals(sl.dimension())
                && suppress.tick() == nowTick
                && suppress.pos().equals(hit.getBlockPos());
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            var joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                PENDING_OFFHAND_SUPPRESS.remove(id);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> PENDING_OFFHAND_SUPPRESS.clear());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("scythe")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    return setEnabled(p, !isEnabled(p));
                })
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))));
    }

    // ---- Shared security & sanitization helpers -----------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        if (p == null || p.isRemoved() || p.hasDisconnected() || p.connection == null) return false;
        var server = p.level().getServer();
        return server != null && server.getPlayerList().getPlayer(p.getUUID()) == p;
    }

    /** Strip §. pairs, stray §, ISO control chars, and Unicode FORMAT chars; cap at 120 code points. */
    static String sanitizeOverlay(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_OVERLAY_CODE_POINTS));
        int count = 0;
        int len = raw.length();
        for (int i = 0; i < len && count < MAX_OVERLAY_CODE_POINTS; ) {
            int cp = raw.codePointAt(i);
            int step = Character.charCount(cp);
            if (cp == '§') {
                i += step;
                if (i < len) {
                    i += Character.charCount(raw.codePointAt(i));
                }
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                i += step;
                continue;
            }
            out.appendCodePoint(cp);
            count++;
            i += step;
        }
        return out.toString();
    }

    private static int saySanitized(ServerPlayer p, String message) {
        return CommunityServer.say(p, sanitizeOverlay(message));
    }

    private static boolean chunkLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null;
    }

    private static boolean canInteractPos(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return chunkLoaded(level, pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    static boolean playerEligible(ServerPlayer p, ServerLevel level) {
        if (!isCurrentPlayer(p) || p.level() != level || !ServerMenu.allowed(p)) return false;
        if (p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        GameModes.Mode mode;
        try {
            mode = GameModes.current(p);
        } catch (IllegalStateException ex) {
            return false;
        }
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        return mode == GameModes.of(level);
    }

    // ---- Forward-compatible per-player persistence --------------------------------------------

    /** Preserve unknown or future-format saved data rather than overwriting it. */
    static boolean writable(ServerPlayer p) {
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null || !(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(FIELD_ENABLED)) {
            if (!(saved.get(FIELD_ENABLED) instanceof ByteTag)) return false;
            byte value = saved.getByteOr(FIELD_ENABLED, (byte) -1);
            if (value != 0 && value != 1) return false;
        }
        return true;
    }

    static boolean isEnabled(ServerPlayer p) {
        if (!GameModes.state(p).contains(STATE_KEY)) return true;
        if (!writable(p)) return false;
        return GameModes.state(p).getCompoundOrEmpty(STATE_KEY).getBooleanOr(FIELD_ENABLED, true);
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            saySanitized(p, "Saved Scythe Harvest settings need host review; existing data was preserved.");
            return 0;
        }
        var next = GameModes.state(p).getCompoundOrEmpty(STATE_KEY).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(FIELD_ENABLED, enabled);
        GameModes.state(p).put(STATE_KEY, next);
        PlayerPersistence.save(p);
        saySanitized(p, enabled
            ? "Scythe Harvest ON (Iron/Gold 3x3, Diamond/Netherite 5x5 on sneak+use)."
            : "Scythe Harvest OFF. Use /scythe on to enable again.");
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            saySanitized(p, "Scythe Harvest: LOCKED (unknown saved format preserved).");
            return 1;
        }
        saySanitized(p, "Scythe Harvest: " + (isEnabled(p) ? "ON" : "OFF")
            + " (Iron/Gold 3x3, Diamond/Netherite 5x5).");
        return 1;
    }

    // ---- Scythe eligibility & harvest mechanics -----------------------------------------------

    /** Radius 1 (3x3) for Iron/Gold, radius 2 (5x5) for Diamond/Netherite; 0 for everything else. */
    static int scytheRadius(ItemStack stack) {
        if (stack.isEmpty() || stack.getCount() != 1) return 0;
        if (Convergence.custom(stack) || ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return 0;
        if (!"minecraft".equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace())) return 0;
        if (stack.has(DataComponents.CUSTOM_DATA)) return 0;
        Item item = stack.getItem();
        if (item == Items.IRON_HOE || item == Items.GOLDEN_HOE) return 1;
        if (item == Items.DIAMOND_HOE || item == Items.NETHERITE_HOE) return 2;
        return 0;
    }

    /** Reserve at least Tool.damagePerBlock() (and >= 1 for hurtAndBreak(1)) so the hoe never breaks. */
    static boolean hoeHasDurability(ItemStack held) {
        if (!held.isDamageableItem()) return true;
        Tool tool = held.get(DataComponents.TOOL);
        int perBreak = tool != null ? Math.max(0, tool.damagePerBlock()) : 1;
        int reserve = Math.max(1, perBreak);
        return held.getDamageValue() + (long) reserve < held.getMaxDamage();
    }

    private static boolean isPlainSeed(ItemStack stack) {
        return !stack.isEmpty()
            && stack.getCount() >= 1
            && stack.getCount() <= stack.getMaxStackSize()
            && !Convergence.custom(stack)
            && !ServerMenu.isNavigator(stack)
            && !CreativeGearPicker.isPicker(stack)
            && !stack.has(DataComponents.CUSTOM_DATA)
            && stack.getComponentsPatch().isEmpty();
    }

    private static CropPlan cropPlan(BlockState state) {
        Block block = state.getBlock();
        if (state.is(Blocks.WHEAT) && block instanceof CropBlock crop && crop.isMaxAge(state)) {
            return new CropPlan(crop.getStateForAge(0), Items.WHEAT_SEEDS, SoundEvents.CROP_PLANTED);
        }
        if (state.is(Blocks.CARROTS) && block instanceof CropBlock crop && crop.isMaxAge(state)) {
            return new CropPlan(crop.getStateForAge(0), Items.CARROT, SoundEvents.CROP_PLANTED);
        }
        if (state.is(Blocks.POTATOES) && block instanceof CropBlock crop && crop.isMaxAge(state)) {
            return new CropPlan(crop.getStateForAge(0), Items.POTATO, SoundEvents.CROP_PLANTED);
        }
        if (state.is(Blocks.BEETROOTS) && block instanceof CropBlock crop && crop.isMaxAge(state)) {
            return new CropPlan(crop.getStateForAge(0), Items.BEETROOT_SEEDS, SoundEvents.CROP_PLANTED);
        }
        if (state.is(Blocks.NETHER_WART) && state.getValue(NetherWartBlock.AGE) == NetherWartBlock.MAX_AGE) {
            return new CropPlan(state.setValue(NetherWartBlock.AGE, 0), Items.NETHER_WART, SoundEvents.NETHER_WART_PLANTED);
        }
        return null;
    }

    static InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!(player instanceof ServerPlayer p) || !(level instanceof ServerLevel world)) {
            return InteractionResult.PASS;
        }
        int nowTick = world.getServer().getTickCount();
        PENDING_OFFHAND_SUPPRESS.values().removeIf(entry -> entry.tick() != nowTick);
        if (hand == InteractionHand.OFF_HAND) {
            HarvestSuppress suppress = PENDING_OFFHAND_SUPPRESS.get(p.getUUID());
            if (isCurrentPlayer(p)
                && suppress != null
                && suppress.player() == p
                && suppress.dimension().equals(world.dimension())
                && suppress.tick() == nowTick
                && hit != null && hit.getType() == HitResult.Type.BLOCK
                && suppress.pos().equals(hit.getBlockPos())) {
                PENDING_OFFHAND_SUPPRESS.remove(p.getUUID(), suppress);
                return InteractionResult.SUCCESS_SERVER;
            }
            return InteractionResult.PASS;
        }
        if (hand != InteractionHand.MAIN_HAND || !p.isShiftKeyDown() || hit == null || hit.getType() != HitResult.Type.BLOCK) {
            return InteractionResult.PASS;
        }
        if (!playerEligible(p, world) || !InfinityJourney.emptyScreen(p) || !isEnabled(p)) {
            return InteractionResult.PASS;
        }
        ItemStack held = p.getMainHandItem();
        int radius = scytheRadius(held);
        if (radius <= 0) {
            return InteractionResult.PASS;
        }
        BlockPos center = hit.getBlockPos().immutable();
        if (!canInteractPos(p, world, center)) {
            return InteractionResult.PASS;
        }
        CropPlan centerPlan = cropPlan(world.getBlockState(center));
        if (centerPlan == null) {
            return InteractionResult.PASS;
        }
        boolean creative = p.isCreative();
        boolean blockDrops = Boolean.TRUE.equals(world.getGameRules().get(GameRules.BLOCK_DROPS));
        if (!blockDrops && !creative) {
            return InteractionResult.PASS;
        }
        if (!creative && !hoeHasDurability(held)) {
            return InteractionResult.PASS;
        }

        List<BlockPos> targets = new ArrayList<>((2 * radius + 1) * (2 * radius + 1));
        targets.add(center);
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx == 0 && dz == 0) continue;
                targets.add(center.offset(dx, 0, dz));
            }
        }

        int harvested = 0;
        int particleBursts = 0;
        boolean inventoryChanged = false;
        Holder<SoundEvent> lastPlantSound = centerPlan.plantSound();

        for (BlockPos target : targets) {
            if (!creative) {
                if (p.getMainHandItem() != held || held.isEmpty() || held.getCount() != 1 || !hoeHasDurability(held)) {
                    break;
                }
            }
            if (!canInteractPos(p, world, target)) continue;
            BlockState state = world.getBlockState(target);
            CropPlan plan = cropPlan(state);
            if (plan == null || !plan.replantState().canSurvive(world, target)) continue;

            List<ItemStack> rawDrops = Block.getDrops(state, world, target, null, p, held.copy());
            CropResult result = harvestSingleCrop(p, world, target, state, held, rawDrops, blockDrops, creative);
            if (!result.harvested()) continue;
            if (result.inventoryChanged()) inventoryChanged = true;
            lastPlantSound = result.plantSound();
            harvested++;
            if (particleBursts < MAX_PARTICLE_BURSTS) {
                world.sendParticles(ParticleTypes.HAPPY_VILLAGER,
                    target.getX() + 0.5, target.getY() + 0.3, target.getZ() + 0.5,
                    3, 0.25, 0.15, 0.25, 0.01);
                particleBursts++;
            }
        }

        if (inventoryChanged) {
            p.getInventory().setChanged();
            p.inventoryMenu.sendAllDataToRemote();
        }
        if (harvested == 0) {
            return InteractionResult.PASS;
        }

        double cx = center.getX() + 0.5;
        double cy = center.getY() + 0.3;
        double cz = center.getZ() + 0.5;
        world.playSound(null, cx, cy, cz, SoundEvents.CROP_BREAK, SoundSource.BLOCKS, 0.75F, 1.0F);
        world.playSound(null, cx, cy, cz, lastPlantSound, SoundSource.BLOCKS, 0.75F, 1.0F);
        PENDING_OFFHAND_SUPPRESS.put(p.getUUID(), new HarvestSuppress(p, world.dimension(), center, nowTick));
        String summary = sanitizeOverlay("Scythe • Harvested " + harvested + " crop" + (harvested == 1 ? "" : "s"));
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(summary));
        return InteractionResult.SUCCESS_SERVER;
    }

    /** Replant one mature crop atomically before popping drops, awarding stats, or wearing the hoe. */
    static CropResult harvestSingleCrop(ServerPlayer p, ServerLevel world, BlockPos target, BlockState state,
                                        ItemStack held, List<ItemStack> rawDrops, boolean blockDrops, boolean creative) {
        CropPlan plan = cropPlan(state);
        if (plan == null || !plan.replantState().canSurvive(world, target)) {
            return new CropResult(false, false, null);
        }

        List<ItemStack> drops = new ArrayList<>(rawDrops.size());
        for (ItemStack drop : rawDrops) {
            if (!drop.isEmpty()) drops.add(drop.copy());
        }

        boolean consumeFromInventory = false;
        int inventorySeedSlot = -1;
        if (!creative) {
            boolean consumed = false;
            for (int i = 0; i < drops.size(); i++) {
                ItemStack drop = drops.get(i);
                if (drop.is(plan.seedItem()) && isPlainSeed(drop)) {
                    drop.shrink(1);
                    if (drop.isEmpty()) drops.remove(i);
                    consumed = true;
                    break;
                }
            }
            if (!consumed) {
                var inventory = p.getInventory();
                for (int slot = 0; slot < MAIN_SLOTS; slot++) {
                    ItemStack stack = inventory.getItem(slot);
                    if (stack.is(plan.seedItem()) && isPlainSeed(stack)) {
                        inventorySeedSlot = slot;
                        consumeFromInventory = true;
                        consumed = true;
                        break;
                    }
                }
            }
            if (!consumed) {
                return new CropResult(false, false, null);
            }
        }

        // Replant BEFORE popping drops, awarding stats, or damaging the hoe.
        if (!world.setBlock(target, plan.replantState(), Block.UPDATE_ALL)) {
            return new CropResult(false, false, null);
        }

        if (consumeFromInventory) {
            ItemStack stack = p.getInventory().getItem(inventorySeedSlot);
            stack.shrink(1);
            if (stack.isEmpty()) {
                p.getInventory().setItem(inventorySeedSlot, ItemStack.EMPTY);
            }
        }

        if (blockDrops) {
            for (ItemStack drop : drops) {
                if (!drop.isEmpty()) {
                    Block.popResource(world, target, drop);
                }
            }
        }

        if (!creative) {
            p.awardStat(Stats.BLOCK_MINED.get(state.getBlock()));
            p.causeFoodExhaustion(0.005F);
            held.hurtAndBreak(1, p, InteractionHand.MAIN_HAND);
            if (state.is(Blocks.WHEAT)) {
                try {
                    CommonsEvents.recordWheatHarvest(p);
                } catch (RuntimeException error) {
                    System.err.println("[Infinity] Wheat Harvest progress could not be confirmed: " + error);
                    saySanitized(p, "Wheat Harvest progress could not be confirmed. Check Harvest Together.");
                }
            }
        }

        world.gameEvent(p, GameEvent.BLOCK_CHANGE, target);
        return new CropResult(true, consumeFromInventory, plan.plantSound());
    }
}
