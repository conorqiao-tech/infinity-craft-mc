package dev.convergence;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Prediction;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Portable access to a player's genuine 27-slot vanilla Ender Chest via Sneak + Right-Click while
 * holding a plain Ender Chest, or via {@code /echest} (crossplay-friendly Bedrock/iPad fallback).
 * Runs entirely server-side with vanilla chest menus, sounds, particles, and player persistence.
 */
final class EnderPouch {
    static final String STATE_KEY = "ender_pouch_v1";
    static final int FORMAT_VERSION = 1;
    static final String FIELD_ENABLED = "enabled";

    static final int ENDER_SLOTS = 27;
    static final int MAIN_INVENTORY_SLOTS = 36;
    static final int COOLDOWN_TICKS = 60;
    static final int COMBAT_LOCK_TICKS = 100;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int MAX_CHAT_CODE_POINTS = 240;

    // Deliberately retained across disconnect/reconnect; cleared only on SERVER_STOPPED.
    private static final Map<UUID, Integer> COOLDOWN_UNTIL = new HashMap<>();
    private static final Map<UUID, Integer> COMBAT_UNTIL = new HashMap<>();

    enum OpenResult {
        OPENED,
        DISABLED,
        UNRECOGNIZED_STATE,
        INELIGIBLE,
        NO_ENDER_CHEST,
        COMBAT_LOCKED,
        COOLDOWN
    }

    private EnderPouch() {}

    static void register() {
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer p)) {
                return InteractionResult.PASS;
            }
            if (!p.isShiftKeyDown() || !isPlainEnderChest(p.getMainHandItem())) {
                return InteractionResult.PASS;
            }
            return open(p, true) == OpenResult.OPENED ? InteractionResult.SUCCESS : InteractionResult.PASS;
        });

        ServerLivingEntityEvents.AFTER_DAMAGE.register((living, source, baseDamageTaken, damageTaken, blocked) -> {
            if (!(living instanceof ServerPlayer p) || !isCurrentPlayer(p)) return;
            if (damageTaken <= 0.0F && (blocked || baseDamageTaken <= 0.0F)) return;
            int now = p.level().getServer().getTickCount();
            COMBAT_UNTIL.put(p.getUUID(), now + COMBAT_LOCK_TICKS);
            GameModes.Mode mode = safeMode(p);
            if ((mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE)
                && p.containerMenu instanceof Handler handler && handler.owner == p) {
                p.closeContainer();
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (p.containerMenu instanceof Handler handler && !handler.stillValid(p)) {
                    p.closeContainer();
                }
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.player;
            ServerPlayer active = server.getPlayerList().getPlayer(player.getUUID());
            // Session-identity check: an old session's disconnect must never disturb a replacement session.
            if (active != null && active != player) return;
            // Retain active cooldowns and combat locks across reconnect; prune only already-expired entries.
            int now = server.getTickCount();
            COOLDOWN_UNTIL.values().removeIf(until -> until <= now);
            COMBAT_UNTIL.values().removeIf(until -> until <= now);
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            COOLDOWN_UNTIL.clear();
            COMBAT_UNTIL.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("echest")
                .executes(ctx -> openCommand(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
        ));
    }

    // ---- Identity, Sanitization & Persistence ---------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    /**
     * Strips Minecraft {@code §.} formatting pairs (both {@code §} and its following character),
     * stray {@code §}, ISO control characters, and Unicode {@link Character#FORMAT} code points,
     * capping the output at {@code maxCodePoints} Unicode code points.
     */
    static String sanitize(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty() || maxCodePoints <= 0) return "";
        StringBuilder out = new StringBuilder(Math.min(raw.length(), maxCodePoints));
        int count = 0;
        for (int i = 0; i < raw.length() && count < maxCodePoints; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < raw.length()) {
                    int next = raw.codePointAt(i);
                    i += Character.charCount(next);
                }
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) continue;
            out.appendCodePoint(cp);
            count++;
        }
        return out.toString();
    }

    static void sayOverlay(ServerPlayer p, String raw) {
        if (!isCurrentPlayer(p)) return;
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(sanitize(raw, MAX_OVERLAY_CODE_POINTS)));
    }

    static int sayChat(ServerPlayer p, String raw) {
        if (!isCurrentPlayer(p)) return 0;
        return CommunityServer.say(p, sanitize(raw, MAX_CHAT_CODE_POINTS));
    }

    static CompoundTag rawState(ServerPlayer p) {
        return GameModes.state(p).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown or future-format saved compounds untouched rather than overwriting them. */
    static boolean writable(ServerPlayer p) {
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null
            || !(saved.get("format") instanceof IntTag)
            || saved.getIntOr("format", -1) != FORMAT_VERSION) {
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
        return rawState(p).getBooleanOr(FIELD_ENABLED, true);
    }

    static int setEnabled(ServerPlayer p, boolean enabled) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            sayChat(p, "Saved Ender Pouch settings use an unrecognized format; existing data was preserved.");
            return 0;
        }
        var next = rawState(p).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(FIELD_ENABLED, enabled);
        GameModes.state(p).put(STATE_KEY, next);
        PlayerPersistence.save(p);
        if (!enabled && p.containerMenu instanceof Handler handler && handler.owner == p) {
            p.closeContainer();
        }
        sayChat(p, enabled
            ? "Ender Pouch ON: sneak + right-click a plain Ender Chest or use /echest."
            : "Ender Pouch OFF: sneak + right-click and /echest are paused. Use /echest on to re-enable.");
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            sayChat(p, "Ender Pouch status: unrecognized saved format (preserved untouched).");
            return 1;
        }
        boolean enabled = isEnabled(p);
        int now = p.level().getServer().getTickCount();
        int cooldown = cooldownRemaining(p, now);
        int combat = combatLockRemaining(p, now);
        boolean creative = isCreativeExempt(p);
        int carried = countPlainEnderChests(p);
        String carryText = creative ? "Creative exempt" : (carried + " plain Ender Chest" + (carried == 1 ? "" : "s"));
        String lockText = combat > 0
            ? ", combat lock " + secondsText(combat)
            : (cooldown > 0 ? ", cooldown " + secondsText(cooldown) : ", ready");
        sayChat(p, "Ender Pouch: " + (enabled ? "ON" : "OFF") + " | " + carryText + lockText
            + ". Commands: /echest, /echest on, /echest off, /echest status.");
        return 1;
    }

    // ---- Eligibility, Item & Lock Checks --------------------------------------------------------

    static GameModes.Mode safeMode(ServerPlayer p) {
        try {
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    static boolean isCreativeExempt(ServerPlayer p) {
        return safeMode(p) == GameModes.Mode.CREATIVE && p.isCreative();
    }

    static boolean isPlainEnderChest(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.ENDER_CHEST)) return false;
        if (Convergence.custom(stack) || ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return false;
        if (!Convergence.id(stack).equals("minecraft:ender_chest")) return false;
        if (stack.get(DataComponents.CUSTOM_DATA) != null) return false;
        if (!stack.getComponentsPatch().isEmpty()) return false;
        return stack.getCount() >= 1 && stack.getCount() <= stack.getMaxStackSize();
    }

    static int countPlainEnderChests(ServerPlayer p) {
        Inventory inv = p.getInventory();
        int total = 0;
        for (int i = 0; i < MAIN_INVENTORY_SLOTS; i++) {
            ItemStack stack = inv.getItem(i);
            if (isPlainEnderChest(stack)) total += stack.getCount();
        }
        return total;
    }

    static boolean isDisallowedInPouch(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return true;
        return stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize();
    }

    static boolean baseEligible(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p)) return false;
        if (!p.isAlive() || p.isSpectator() || p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        if (!InfinityJourney.emptyScreen(p)) return false;
        ServerLevel level = p.level();
        GameModes.Mode mode = safeMode(p);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        if (!QoLPolishPack.modeMatchesLevel(mode, level)) return false;
        BlockPos pos = p.blockPosition();
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return false;
        return level.getWorldBorder().isWithinBounds(pos);
    }

    static int cooldownRemaining(ServerPlayer p, int now) {
        Integer until = COOLDOWN_UNTIL.get(p.getUUID());
        return until != null && now < until ? until - now : 0;
    }

    static int combatLockRemaining(ServerPlayer p, int now) {
        GameModes.Mode mode = safeMode(p);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE) return 0;
        Integer until = COMBAT_UNTIL.get(p.getUUID());
        int fromDamage = until != null && now < until ? until - now : 0;
        int hurt = Math.max(0, p.hurtTime);
        return Math.max(fromDamage, hurt);
    }

    /** Pure read-only check whether the player is currently combat-locked (never mutates state). */
    static boolean isCombatLocked(ServerPlayer p) {
        if (p == null || p.level() == null || p.level().getServer() == null) return false;
        return combatLockRemaining(p, p.level().getServer().getTickCount()) > 0;
    }

    private static String secondsText(int ticks) {
        return String.format(Locale.ROOT, "%.1fs", Math.max(1, ticks) / 20.0);
    }

    // ---- Open Flow ------------------------------------------------------------------------------

    static int openCommand(ServerPlayer p) {
        return open(p, false) == OpenResult.OPENED ? 1 : 0;
    }

    static OpenResult open(ServerPlayer p, boolean fromUseItem) {
        if (!isCurrentPlayer(p)) return OpenResult.INELIGIBLE;
        if (!writable(p)) {
            if (!fromUseItem) {
                sayChat(p, "Saved Ender Pouch settings use an unrecognized format; existing data was preserved.");
            }
            return OpenResult.UNRECOGNIZED_STATE;
        }
        if (!isEnabled(p)) {
            if (!fromUseItem) {
                sayChat(p, "Ender Pouch is OFF. Use /echest on to enable it.");
            }
            return OpenResult.DISABLED;
        }
        if (!baseEligible(p)) {
            if (!fromUseItem) {
                sayChat(p, "Ender Pouch works in Survival, Hardcore and Creative after closing other screens.");
            }
            return OpenResult.INELIGIBLE;
        }
        boolean creativeExempt = isCreativeExempt(p);
        if (fromUseItem) {
            if (!isPlainEnderChest(p.getMainHandItem())) return OpenResult.NO_ENDER_CHEST;
        } else if (!creativeExempt && countPlainEnderChests(p) < 1) {
            sayChat(p, "Carry at least one plain Ender Chest in your inventory to open Ender Pouch.");
            return OpenResult.NO_ENDER_CHEST;
        }

        int now = p.level().getServer().getTickCount();
        int combat = combatLockRemaining(p, now);
        if (combat > 0) {
            String msg = "Ender Pouch locked in combat (" + secondsText(combat) + ").";
            sayOverlay(p, msg);
            if (!fromUseItem) sayChat(p, msg);
            return OpenResult.COMBAT_LOCKED;
        }
        int cooldown = cooldownRemaining(p, now);
        if (cooldown > 0) {
            String msg = "Ender Pouch recharging (" + secondsText(cooldown) + ").";
            sayOverlay(p, msg);
            if (!fromUseItem) sayChat(p, msg);
            return OpenResult.COOLDOWN;
        }

        PlayerEnderChestContainer enderChest = p.getEnderChestInventory();
        enderChest.setActiveChest(null);
        p.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new Handler(sync, inventory, enderChest, p, creativeExempt),
            Component.literal("Ender Pouch")
        ));
        if (!(p.containerMenu instanceof Handler)) return OpenResult.INELIGIBLE;

        COOLDOWN_UNTIL.put(p.getUUID(), now + COOLDOWN_TICKS);
        playOpenEffects(p);
        return OpenResult.OPENED;
    }

    private static void playOpenEffects(ServerPlayer p) {
        ServerLevel level = p.level();
        level.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_CHEST_OPEN, SoundSource.BLOCKS, 0.5F, 1.0F);
        level.sendParticles(ParticleTypes.PORTAL, p.getX(), p.getY() + 1.0, p.getZ(), 10, 0.35, 0.45, 0.35, 0.05);
        sayOverlay(p, "Ender Pouch opened.");
    }

    private static void playCloseEffects(ServerPlayer p) {
        ServerLevel level = p.level();
        level.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_CHEST_CLOSE, SoundSource.BLOCKS, 0.5F, 1.0F);
        level.sendParticles(ParticleTypes.PORTAL, p.getX(), p.getY() + 1.0, p.getZ(), 6, 0.3, 0.35, 0.3, 0.04);
        sayOverlay(p, "Ender Pouch closed.");
    }

    // ---- Guarded Vanilla Ender Chest Menu -------------------------------------------------------

    static final class GuardedEnderSlot extends Slot {
        GuardedEnderSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y, Slot.Section.CONTAINER);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return !isDisallowedInPouch(stack);
        }
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final boolean creativeExempt;
        private boolean closed;

        Handler(int sync, Inventory inventory, PlayerEnderChestContainer enderChest, ServerPlayer owner, boolean creativeExempt) {
            super(MenuType.GENERIC_9x3, sync, inventory, enderChest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = safeMode(owner);
            this.creativeExempt = creativeExempt;
            for (int i = 0; i < ENDER_SLOTS; i++) {
                Slot old = this.slots.get(i);
                Slot guarded = new GuardedEnderSlot(enderChest, old.getContainerSlot(), old.x, old.y);
                guarded.index = old.index;
                this.slots.set(i, guarded);
            }
        }

        private boolean sameSession(Player player) {
            return player == owner && owner.connection == connection && owner.containerMenu == this;
        }

        private boolean wouldRemoveLastEnderChest(ItemStack leavingInventory, ItemStack enteringInventory) {
            if (creativeExempt) return false;
            int current = countPlainEnderChests(owner);
            int removed = isPlainEnderChest(leavingInventory) ? leavingInventory.getCount() : 0;
            int added = isPlainEnderChest(enteringInventory) ? enteringInventory.getCount() : 0;
            return current - removed + added < 1;
        }

        private static ItemStack swapSource(ServerPlayer owner, int button) {
            if (button >= 0 && button < 9) return owner.getInventory().getItem(button);
            if (button == 40) return owner.getOffhandItem();
            return null;
        }

        @Override
        public boolean stillValid(Player player) {
            if (player != owner || !isCurrentPlayer(owner) || owner.connection != connection) return false;
            if (!ServerMenu.allowed(owner) || !owner.isAlive() || owner.isSpectator()) return false;
            if (owner.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
            if (owner.level() != world) return false;
            GameModes.Mode currentMode = safeMode(owner);
            if (currentMode == null || currentMode != mode || !QoLPolishPack.modeMatchesLevel(currentMode, world)) return false;
            if (!isEnabled(owner)) return false;
            if ((currentMode == GameModes.Mode.SURVIVAL || currentMode == GameModes.Mode.HARDCORE)
                && combatLockRemaining(owner, world.getServer().getTickCount()) > 0) {
                return false;
            }
            if (creativeExempt) {
                if (!owner.isCreative()) return false;
            } else {
                if (countPlainEnderChests(owner) < 1) return false;
            }
            return true;
        }

        @Override
        public boolean canDragTo(Slot slot) {
            if (slot != null && slot.index < ENDER_SLOTS) {
                ItemStack carried = getCarried();
                if (isDisallowedInPouch(carried)) return false;
                if (!creativeExempt && isPlainEnderChest(carried) && countPlainEnderChests(owner) < 1) return false;
            }
            return super.canDragTo(slot);
        }

        @Override
        public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
            if (!creativeExempt && slot != null && slot.index >= ENDER_SLOTS
                && wouldRemoveLastEnderChest(slot.getItem(), ItemStack.EMPTY)) {
                return false;
            }
            return super.canTakeItemForPickAll(stack, slot);
        }

        @Override
        public boolean clickMenuButton(Player player, int buttonId) {
            if (!sameSession(player) || !stillValid(player)) return false;
            return super.clickMenuButton(player, buttonId);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            if (!sameSession(player)) return ItemStack.EMPTY;
            if (!stillValid(player)) {
                owner.closeContainer();
                return ItemStack.EMPTY;
            }
            if (index < 0 || index >= this.slots.size()) return ItemStack.EMPTY;
            if (index >= ENDER_SLOTS) {
                ItemStack stack = this.slots.get(index).getItem();
                if (isDisallowedInPouch(stack)) {
                    sayOverlay(owner, "That item cannot be stored in Ender Pouch.");
                    sendAllDataToRemote();
                    return ItemStack.EMPTY;
                }
                if (wouldRemoveLastEnderChest(stack, ItemStack.EMPTY)) {
                    sayOverlay(owner, "Keep at least one Ender Chest in your inventory.");
                    sendAllDataToRemote();
                    return ItemStack.EMPTY;
                }
            }
            return super.quickMoveStack(player, index);
        }

        @Override
        public void clicked(int slot, int button, ContainerInput action, Player player) {
            if (!sameSession(player)) return;
            if (!stillValid(player)) {
                owner.closeContainer();
                return;
            }
            if (action == null) {
                sendAllDataToRemote();
                return;
            }

            if (action == ContainerInput.PICKUP) {
                if (slot >= 0 && slot < ENDER_SLOTS) {
                    ItemStack carried = getCarried();
                    if (isDisallowedInPouch(carried)) {
                        sayOverlay(owner, "That item cannot be stored in Ender Pouch.");
                        sendAllDataToRemote();
                        return;
                    }
                    if (!creativeExempt && isPlainEnderChest(carried) && countPlainEnderChests(owner) < 1) {
                        sayOverlay(owner, "Keep at least one Ender Chest in your inventory.");
                        sendAllDataToRemote();
                        return;
                    }
                }
            } else if (action == ContainerInput.QUICK_MOVE) {
                if (slot >= ENDER_SLOTS && slot < this.slots.size()) {
                    ItemStack moving = this.slots.get(slot).getItem();
                    if (isDisallowedInPouch(moving)) {
                        sayOverlay(owner, "That item cannot be stored in Ender Pouch.");
                        sendAllDataToRemote();
                        return;
                    }
                    if (wouldRemoveLastEnderChest(moving, ItemStack.EMPTY)) {
                        sayOverlay(owner, "Keep at least one Ender Chest in your inventory.");
                        sendAllDataToRemote();
                        return;
                    }
                }
            } else if (action == ContainerInput.SWAP) {
                if (slot >= 0 && slot < ENDER_SLOTS) {
                    ItemStack incoming = swapSource(owner, button);
                    if (incoming == null) {
                        sendAllDataToRemote();
                        return;
                    }
                    if (isDisallowedInPouch(incoming)) {
                        sayOverlay(owner, "That item cannot be stored in Ender Pouch.");
                        sendAllDataToRemote();
                        return;
                    }
                    ItemStack outgoing = this.slots.get(slot).getItem();
                    if (button >= 0 && button < 9 && wouldRemoveLastEnderChest(incoming, outgoing)) {
                        sayOverlay(owner, "Keep at least one Ender Chest in your inventory.");
                        sendAllDataToRemote();
                        return;
                    }
                }
            } else if (action == ContainerInput.QUICK_CRAFT) {
                ItemStack carried = getCarried();
                if (slot >= 0 && slot < ENDER_SLOTS) {
                    if (isDisallowedInPouch(carried)) {
                        sayOverlay(owner, "That item cannot be stored in Ender Pouch.");
                        resetQuickCraft();
                        sendAllDataToRemote();
                        return;
                    }
                    if (!creativeExempt && isPlainEnderChest(carried) && countPlainEnderChests(owner) < 1) {
                        sayOverlay(owner, "Keep at least one Ender Chest in your inventory.");
                        resetQuickCraft();
                        sendAllDataToRemote();
                        return;
                    }
                }
            }

            super.clicked(slot, button, action, player);

            if (owner.containerMenu == this && !stillValid(owner)) {
                owner.closeContainer();
            }
        }

        private static boolean mergeIntoSlot(ServerPlayer owner, Inventory inv, int index, ItemStack remaining) {
            ItemStack slot = inv.getItem(index);
            if (slot.isEmpty() || !slot.isStackable() || slot.getCount() >= slot.getMaxStackSize()
                || !ItemStack.isSameItemSameComponents(slot, remaining)) {
                return false;
            }
            int move = Math.min(remaining.getCount(), slot.getMaxStackSize() - slot.getCount());
            if (move <= 0) return false;
            slot.grow(move);
            remaining.shrink(move);
            if (!owner.hasDisconnected() && owner.connection != null) {
                owner.connection.send(inv.createInventoryUpdatePacket(index));
            }
            return true;
        }

        private static ItemStack returnCarriedToInventory(ServerPlayer owner, ItemStack carried) {
            if (carried.isEmpty()) return ItemStack.EMPTY;
            ItemStack remaining = carried.copy();
            Inventory inv = owner.getInventory();
            boolean changed = false;
            int selected = inv.getSelectedSlot();
            boolean validSelected = selected >= 0 && selected < Inventory.SELECTION_SIZE;

            // Pass 0: merge into existing compatible partial stacks in vanilla priority order
            // (selected hotbar slot -> offhand slot 40 -> remaining main inventory 0..35).
            if (remaining.isStackable()) {
                if (validSelected && !remaining.isEmpty() && mergeIntoSlot(owner, inv, selected, remaining)) {
                    changed = true;
                }
                if (!remaining.isEmpty() && mergeIntoSlot(owner, inv, Inventory.SLOT_OFFHAND, remaining)) {
                    changed = true;
                }
                for (int i = 0; i < Inventory.INVENTORY_SIZE && !remaining.isEmpty(); i++) {
                    if (validSelected && i == selected) continue;
                    if (mergeIntoSlot(owner, inv, i, remaining)) {
                        changed = true;
                    }
                }
            }

            // Pass 1: place into empty main inventory slots only (0..35), never auto-filling empty offhand.
            for (int i = 0; i < Inventory.INVENTORY_SIZE && !remaining.isEmpty(); i++) {
                if (!inv.getItem(i).isEmpty()) continue;
                int move = Math.min(remaining.getCount(), remaining.getMaxStackSize());
                inv.setItem(i, remaining.split(move));
                changed = true;
                if (!owner.hasDisconnected() && owner.connection != null) {
                    owner.connection.send(inv.createInventoryUpdatePacket(i));
                }
            }
            if (changed) inv.setChanged();
            return remaining;
        }

        @Override
        public void removed(Player player) {
            if (!closed && player == owner && !getCarried().isEmpty()) {
                if (owner.isAlive()) {
                    setCarried(returnCarriedToInventory(owner, getCarried()));
                } else {
                    boolean keepInventory = owner.level() != null
                        && Boolean.TRUE.equals(owner.level().getGameRules().get(GameRules.KEEP_INVENTORY));
                    if (keepInventory) {
                        ItemStack rem = returnCarriedToInventory(owner, getCarried());
                        setCarried(ItemStack.EMPTY);
                        if (!rem.isEmpty()) owner.drop(rem, false, Prediction.SERVER_ONLY);
                    } else {
                        ItemStack drop = getCarried().copy();
                        setCarried(ItemStack.EMPTY);
                        owner.drop(drop, false, Prediction.SERVER_ONLY);
                    }
                }
            }
            super.removed(player);
            if (closed) return;
            closed = true;
            if (player == owner && owner.level() != null && owner.level().getServer() != null) {
                ServerPlayer active = owner.level().getServer().getPlayerList().getPlayer(owner.getUUID());
                if (active == owner && owner.connection == connection) {
                    PlayerPersistence.save(owner);
                    if (isCurrentPlayer(owner) && owner.isAlive() && !owner.isSpectator()) {
                        playCloseEffects(owner);
                    }
                }
            }
        }
    }
}
