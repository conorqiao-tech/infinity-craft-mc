package dev.convergence;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Opt-in, server-side automatic hotbar tool switcher synchronized to Java and Bedrock/Geyser clients
 * via {@link ClientboundSetHeldSlotPacket}. Operates strictly on hotbar slots 0..8 and never mutates
 * item stacks, main inventory slots 9..35, armor, offhand, or custom server/menu items.
 */
final class AutoToolSwap {
    static final String STATE_KEY = "auto_tool_swap_v1";
    static final int FORMAT_VERSION = 1;
    static final String KEY_ENABLED = "enabled";
    static final String KEY_PROTECT = "protect_durability";
    static final int HOTBAR_SIZE = 9;
    static final int DURABILITY_PROTECT_THRESHOLD = 2;
    static final int NOTICE_COOLDOWN_TICKS = 10;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    private static final double CORRECT_TOOL_BONUS = 1_000_000.0;

    private static final Map<UUID, Integer> LAST_NOTICE_TICK = new HashMap<>();

    private AutoToolSwap() {}

    static void register() {
        AttackBlockCallback.EVENT.register(AutoToolSwap::onAttackBlock);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            var joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                LAST_NOTICE_TICK.remove(id);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_NOTICE_TICK.clear());
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("autotool")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    return setEnabled(player, !isEnabled(player));
                })
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("protect")
                    .then(Commands.literal("on").executes(ctx -> setProtectDurability(ctx.getSource().getPlayerOrException(), true)))
                    .then(Commands.literal("off").executes(ctx -> setProtectDurability(ctx.getSource().getPlayerOrException(), false))))));
    }

    // ---- Identity & forward-compatible persistence ----------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null && !player.isRemoved() && !player.hasDisconnected() && player.connection != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static CompoundTag rawState(ServerPlayer player) {
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown, future-format, or malformed saved compounds untouched instead of overwriting them. */
    static boolean writable(ServerPlayer player) {
        var root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null || !(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(KEY_ENABLED)) {
            if (!(saved.get(KEY_ENABLED) instanceof ByteTag)) return false;
            byte val = saved.getByteOr(KEY_ENABLED, (byte) -1);
            if (val != 0 && val != 1) return false;
        }
        if (saved.contains(KEY_PROTECT)) {
            if (!(saved.get(KEY_PROTECT) instanceof ByteTag)) return false;
            byte val = saved.getByteOr(KEY_PROTECT, (byte) -1);
            if (val != 0 && val != 1) return false;
        }
        return true;
    }

    /** Default OFF (opt-in); fails closed when saved data is unreadable or from a future format. */
    static boolean isEnabled(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY)) return false;
        if (!writable(player)) return false;
        return rawState(player).getBooleanOr(KEY_ENABLED, false);
    }

    /** Default ON; fails safe (protected) when saved data is unreadable or from a future format. */
    static boolean isProtectDurability(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY)) return true;
        if (!writable(player)) return true;
        return rawState(player).getBooleanOr(KEY_PROTECT, true);
    }

    static int setEnabled(ServerPlayer player, boolean enabled) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved AutoTool settings use an unsupported format; existing data was preserved.");
            return 0;
        }
        var next = rawState(player).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(KEY_ENABLED, enabled);
        if (!next.contains(KEY_PROTECT)) {
            next.putBoolean(KEY_PROTECT, true);
        }
        GameModes.state(player).put(STATE_KEY, next);
        PlayerPersistence.save(player);
        CommunityServer.say(player, enabled
            ? "AutoTool ON: punching blocks in Survival/Hardcore switches to the best hotbar tool. Durability protection is "
                + (isProtectDurability(player) ? "ON" : "OFF") + "."
            : "AutoTool OFF: your hotbar slot will not switch automatically.");
        return 1;
    }

    static int setProtectDurability(ServerPlayer player, boolean protect) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved AutoTool settings use an unsupported format; existing data was preserved.");
            return 0;
        }
        var next = rawState(player).copy();
        next.putInt("format", FORMAT_VERSION);
        if (!next.contains(KEY_ENABLED)) {
            next.putBoolean(KEY_ENABLED, false);
        }
        next.putBoolean(KEY_PROTECT, protect);
        GameModes.state(player).put(STATE_KEY, next);
        PlayerPersistence.save(player);
        CommunityServer.say(player, protect
            ? "AutoTool durability protection ON: tools with " + DURABILITY_PROTECT_THRESHOLD + " or fewer uses left are skipped."
            : "AutoTool durability protection OFF: low-durability tools may still be selected.");
        return 1;
    }

    static int showStatus(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            return CommunityServer.say(player, "AutoTool • OFF (saved data uses an unsupported format and was preserved).");
        }
        String status = "AutoTool • " + (isEnabled(player) ? "ON" : "OFF")
            + " | Durability protection: " + (isProtectDurability(player) ? "ON (<=" + DURABILITY_PROTECT_THRESHOLD + " left)" : "OFF")
            + ". Use /autotool <on|off|status> or /autotool protect <on|off>.";
        return CommunityServer.say(player, status);
    }

    // ---- Tool & item guards ---------------------------------------------------------------------

    /** Server items, menu items, and items carrying custom data are never swapped away from or selected. */
    static boolean isProtectedItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        return Convergence.custom(stack)
            || ServerMenu.isNavigator(stack)
            || CreativeGearPicker.isPicker(stack)
            || stack.get(DataComponents.CUSTOM_DATA) != null
            || !"minecraft".equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace());
    }

    static boolean isLowDurability(ItemStack stack) {
        if (stack.isEmpty() || !stack.isDamageableItem() || stack.has(DataComponents.UNBREAKABLE)) return false;
        Tool tool = stack.get(DataComponents.TOOL);
        long cost = tool != null ? Math.max(1L, (long) tool.damagePerBlock()) : 1L;
        long remaining = (long) stack.getMaxDamage() - (long) stack.getDamageValue();
        return remaining <= (long) DURABILITY_PROTECT_THRESHOLD * cost;
    }

    static int remainingDurability(ItemStack stack) {
        if (stack.isEmpty() || !stack.isDamageableItem() || stack.has(DataComponents.UNBREAKABLE)) {
            return Integer.MAX_VALUE;
        }
        return Math.max(0, stack.getMaxDamage() - stack.getDamageValue());
    }

    static boolean isEligibleCandidate(ItemStack stack, boolean protectDurability) {
        if (stack.isEmpty() || stack.getCount() != 1 || stack.getCount() > stack.getMaxStackSize()) return false;
        if (isProtectedItem(stack)) return false;
        if (stack.get(DataComponents.TOOL) == null) return false;
        return !protectDurability || !isLowDurability(stack);
    }

    static float effectiveSpeed(ItemStack stack, BlockState state, Holder<Enchantment> efficiency) {
        if (stack.isEmpty()) return 1.0F;
        float speed = stack.getDestroySpeed(state);
        if (speed > 1.0F && efficiency != null) {
            int level = EnchantmentHelper.getItemEnchantmentLevel(efficiency, stack);
            if (level > 0) speed += (float) (level * level + 1);
        }
        return speed;
    }

    static double score(ItemStack stack, BlockState state, Holder<Enchantment> efficiency) {
        float speed = effectiveSpeed(stack, state, efficiency);
        boolean correct = !stack.isEmpty() && stack.isCorrectToolForDrops(state);
        return (correct ? CORRECT_TOOL_BONUS : 0.0) + speed;
    }

    // ---- AttackBlock hook & selection -----------------------------------------------------------

    static InteractionResult onAttackBlock(Player player, Level level, InteractionHand hand, BlockPos pos, Direction direction) {
        if (hand == InteractionHand.MAIN_HAND && player instanceof ServerPlayer sp && level instanceof ServerLevel world && pos != null) {
            trySwap(sp, world, pos);
        }
        return InteractionResult.PASS;
    }

    static boolean trySwap(ServerPlayer player, ServerLevel world, BlockPos pos) {
        if (!isCurrentPlayer(player) || player.level() != world || pos == null) return false;
        if (!isEnabled(player)) return false;
        if (!ServerMenu.allowed(player) || !player.isAlive() || player.isSpectator()) return false;
        if (player.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) return false;

        GameModes.Mode mode;
        try {
            mode = GameModes.current(player);
        } catch (IllegalStateException ignored) {
            return false;
        }
        if ((mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) || GameModes.of(world) != mode) {
            return false;
        }
        if (!InfinityJourney.emptyScreen(player)) return false;
        if (!world.isInWorldBounds(pos) || world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
            return false;
        }
        if (!world.getWorldBorder().isWithinBounds(pos) || !world.mayInteract(player, pos) || !player.mayInteract(world, pos)) {
            return false;
        }
        if (!player.isWithinBlockInteractionRange(pos, 1.0)) return false;

        BlockState state = world.getBlockState(pos);
        if (state.isAir() || state.getDestroySpeed(world, pos) <= 0.0F) return false;

        Inventory inv = player.getInventory();
        int currentSlot = inv.getSelectedSlot();
        if (currentSlot < 0 || currentSlot >= HOTBAR_SIZE) return false;

        ItemStack held = inv.getItem(currentSlot);
        if (isProtectedItem(held)) return false;

        boolean protectDurability = isProtectDurability(player);
        boolean heldProtectedOut = protectDurability && held.get(DataComponents.TOOL) != null && isLowDurability(held);
        boolean heldCorrect = !held.isEmpty() && held.isCorrectToolForDrops(state);

        Holder<Enchantment> efficiency = world.registryAccess().lookup(Registries.ENCHANTMENT)
            .flatMap(lookup -> lookup.get(Enchantments.EFFICIENCY))
            .orElse(null);
        double heldScore = score(held, state, efficiency);

        int bestSlot = -1;
        double bestScore = Double.NEGATIVE_INFINITY;
        int bestRemaining = -1;
        ItemStack bestStack = ItemStack.EMPTY;

        for (int slot = 0; slot < HOTBAR_SIZE; slot++) {
            if (slot == currentSlot) continue;
            ItemStack candidate = inv.getItem(slot);
            if (!isEligibleCandidate(candidate, protectDurability)) continue;

            float candSpeed = effectiveSpeed(candidate, state, efficiency);
            boolean candCorrect = candidate.isCorrectToolForDrops(state);
            if (!candCorrect && candSpeed <= 1.0F) continue;

            double candScore = (candCorrect ? CORRECT_TOOL_BONUS : 0.0) + candSpeed;
            if (heldProtectedOut) {
                // Saving an almost-broken tool should never downgrade a drop-capable tool to a non-drop tool.
                if (heldCorrect && !candCorrect) continue;
            } else if (candScore <= heldScore) {
                continue;
            }

            int remaining = remainingDurability(candidate);
            if (bestSlot < 0 || candScore > bestScore || (candScore == bestScore && remaining > bestRemaining)) {
                bestSlot = slot;
                bestScore = candScore;
                bestRemaining = remaining;
                bestStack = candidate;
            }
        }

        if (bestSlot < 0) return false;

        inv.setSelectedSlot(bestSlot);
        player.connection.send(new ClientboundSetHeldSlotPacket(bestSlot));
        sendSwapNotice(player, bestStack);
        return true;
    }

    // ---- Sanitized action-bar notice ------------------------------------------------------------

    static String sanitizeDisplayName(String raw) {
        if (raw == null || raw.isEmpty()) return "Tool";
        StringBuilder out = new StringBuilder(raw.length());
        boolean lastSpace = true;
        int i = 0;
        while (i < raw.length()) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < raw.length()) {
                    i += Character.charCount(raw.codePointAt(i));
                }
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) continue;
            if (Character.isWhitespace(cp)) {
                if (!lastSpace) {
                    out.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            out.appendCodePoint(cp);
            lastSpace = false;
        }
        String cleaned = out.toString().trim();
        return cleaned.isEmpty() ? "Tool" : cleaned;
    }

    static String formatNotice(ItemStack tool) {
        String rawName = tool.isEmpty() ? "Tool" : tool.getHoverName().getString();
        String full = "AutoTool • Switched to " + sanitizeDisplayName(rawName);
        if (full.codePointCount(0, full.length()) <= MAX_OVERLAY_CODE_POINTS) return full;
        int cut = full.offsetByCodePoints(0, MAX_OVERLAY_CODE_POINTS - 1);
        return full.substring(0, cut) + "…";
    }

    private static void sendSwapNotice(ServerPlayer player, ItemStack tool) {
        int now = player.level().getServer().getTickCount();
        Integer last = LAST_NOTICE_TICK.get(player.getUUID());
        if (last != null && now - last < NOTICE_COOLDOWN_TICKS) return;
        LAST_NOTICE_TICK.put(player.getUUID(), now);
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal(formatNotice(tool)));
    }
}
