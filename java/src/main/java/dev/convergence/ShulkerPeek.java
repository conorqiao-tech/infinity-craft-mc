package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;

/**
 * Portable held vanilla Shulker Box opener with anti-dupe session locking.
 * Works server-side for both Java and Bedrock (Geyser) players via Sneak+Use in air or /shulker.
 */
final class ShulkerPeek {
    static final String STATE_KEY = "shulker_peek_v1";
    static final int FORMAT_VERSION = 1;
    static final String ENABLED_KEY = "enabled";
    static final int BOX_SIZE = 27;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static final int MAX_TITLE_CODE_POINTS = 48;

    private ShulkerPeek() {}

    enum OpenOutcome {
        OPENED(""),
        DISABLED("Shulker Peek is OFF. Use /shulker on to re-enable."),
        REFUSED("Shulker Peek works in Survival, Hardcore, or Creative with no open screen."),
        NOT_SHULKER("Hold a single vanilla Shulker Box in your main hand."),
        STACKED("Split stacked Shulker Boxes before opening."),
        CUSTOM_DATA("Custom-data Shulker Boxes cannot be opened with Shulker Peek."),
        LOOT_TABLE("Unopened loot Shulker Boxes must be placed to open."),
        OVERSIZED_CONTENT("Cannot open: Shulker Box contains an oversized stack."),
        NESTED_SHULKER("Cannot open: Shulker Box contains a nested Shulker Box."),
        INVALID_SIZE("Cannot open: Shulker Box has an unsupported slot count.");

        final String message;

        OpenOutcome(String message) {
            this.message = message;
        }
    }

    static void register() {
        UseItemCallback.EVENT.register(ShulkerPeek::onUseItem);
        ServerTickEvents.END_SERVER_TICK.register(ShulkerPeek::tick);
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer player && player.containerMenu instanceof PeekMenu menu) {
                menu.invalidate();
                player.closeContainer();
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("shulker")
                .executes(ctx -> openFromCommand(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))));
    }

    // ---- Text sanitization & feedback ----------------------------------------------------------

    static String sanitizeText(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty() || maxCodePoints <= 0) return "";
        var out = new StringBuilder(Math.min(raw.length(), maxCodePoints));
        int count = 0;
        boolean lastSpace = true;
        for (int i = 0; i < raw.length() && count < maxCodePoints; ) {
            int cp = raw.codePointAt(i);
            int step = Character.charCount(cp);
            if (cp == '\u00A7') {
                // Strip legacy formatting prefix and its code character if present.
                i += step;
                if (i < raw.length()) i += Character.charCount(raw.codePointAt(i));
                continue;
            }
            i += step;
            if (Character.isISOControl(cp) || Character.isWhitespace(cp)) {
                if (!lastSpace && count < maxCodePoints) {
                    out.append(' ');
                    count++;
                    lastSpace = true;
                }
                continue;
            }
            out.appendCodePoint(cp);
            count++;
            lastSpace = false;
        }
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == ' ') end--;
        return out.substring(0, end);
    }

    private static void overlay(ServerPlayer player, String message) {
        String clean = sanitizeText(message, MAX_OVERLAY_CODE_POINTS);
        if (!clean.isEmpty()) {
            QuickHudPanel.yieldHud(player);
            player.sendOverlayMessage(Component.literal(clean));
        }
    }

    private static void chat(ServerPlayer player, String message) {
        String clean = sanitizeText(message, MAX_OVERLAY_CODE_POINTS);
        if (!clean.isEmpty()) player.sendSystemMessage(Component.literal(clean));
    }

    // ---- Forward-compatible NBT persistence ----------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null && !player.isRemoved() && !player.hasDisconnected() && player.connection != null
            && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    /** Preserve unknown or future-format saved data rather than overwriting it. */
    static boolean writable(ServerPlayer player) {
        var root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null || !(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(ENABLED_KEY)) {
            if (!(saved.get(ENABLED_KEY) instanceof ByteTag)) return false;
            byte value = saved.getByteOr(ENABLED_KEY, (byte) -1);
            if (value != 0 && value != 1) return false;
        }
        return true;
    }

    static boolean enabled(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY)) return true;
        if (!writable(player)) return false;
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY).getBooleanOr(ENABLED_KEY, true);
    }

    static int setEnabled(ServerPlayer player, boolean value) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            chat(player, "Saved Shulker Peek settings need host review; existing data was preserved.");
            return 0;
        }
        var next = GameModes.state(player).getCompoundOrEmpty(STATE_KEY).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(ENABLED_KEY, value);
        GameModes.state(player).put(STATE_KEY, next);
        PlayerPersistence.save(player);
        chat(player, value
            ? "Shulker Peek ON: sneak-use a held Shulker Box or run /shulker."
            : "Shulker Peek OFF: held Shulker Boxes stay closed. /shulker on enables it.");
        return 1;
    }

    static int showStatus(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            chat(player, "Shulker Peek: preserved unknown saved format (disabled pending host review).");
            return 1;
        }
        boolean on = enabled(player);
        chat(player, "Shulker Peek is " + (on ? "ON" : "OFF") + ". Sneak-use a held Shulker Box or run /shulker.");
        return 1;
    }

    // ---- Security & item eligibility gates -----------------------------------------------------

    static boolean modeAllowed(ServerPlayer player) {
        if (!isCurrentPlayer(player) || !ServerMenu.allowed(player)) return false;
        if (player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        var mode = GameModes.current(player);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        return GameModes.of(player.level()) == mode;
    }

    static boolean positionAllowed(ServerPlayer player) {
        ServerLevel level = player.level();
        BlockPos pos = player.blockPosition();
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(player, pos);
    }

    static boolean isShulkerBoxItem(ItemStack stack) {
        return !stack.isEmpty() && Block.byItem(stack.getItem()) instanceof ShulkerBoxBlock;
    }

    static boolean isAllowedInsideBox(ItemStack stack) {
        if (stack.isEmpty()) return true;
        if (stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize()) return false;
        if (isShulkerBoxItem(stack) || !stack.getItem().canFitInsideContainerItems()) return false;
        if (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return false;
        return true;
    }

    private static OpenOutcome validateHeldBox(ItemStack held, NonNullList<ItemStack> target) {
        if (held.isEmpty() || !isShulkerBoxItem(held)) return OpenOutcome.NOT_SHULKER;
        if (Convergence.custom(held) || ServerMenu.isNavigator(held) || CreativeGearPicker.isPicker(held)
            || !Convergence.id(held).startsWith("minecraft:")) {
            return OpenOutcome.NOT_SHULKER;
        }
        if (held.get(DataComponents.CUSTOM_DATA) != null || held.has(DataComponents.CUSTOM_DATA)) {
            return OpenOutcome.CUSTOM_DATA;
        }
        if (held.getCount() != 1 || held.getMaxStackSize() != 1) {
            return OpenOutcome.STACKED;
        }
        if (held.has(DataComponents.CONTAINER_LOOT)) {
            return OpenOutcome.LOOT_TABLE;
        }
        ItemContainerContents contents = held.get(DataComponents.CONTAINER);
        if (contents == null) return null;
        if (contents.size() > BOX_SIZE) return OpenOutcome.INVALID_SIZE;
        // Inspect raw ItemStackTemplates first because ItemStackTemplate.create() clamps oversized counts.
        for (ItemStackTemplate template : contents.nonEmptyItems()) {
            ItemStack sample = template.create();
            int maxStack = sample.getMaxStackSize();
            if (template.count() < 1 || template.count() > maxStack) {
                return OpenOutcome.OVERSIZED_CONTENT;
            }
            if (isShulkerBoxItem(sample) || !sample.getItem().canFitInsideContainerItems()) {
                return OpenOutcome.NESTED_SHULKER;
            }
        }
        List<ItemStack> copies = contents.itemCopies().toList();
        if (copies.size() > BOX_SIZE) return OpenOutcome.INVALID_SIZE;
        for (int i = 0; i < copies.size(); i++) {
            ItemStack item = copies.get(i);
            if (item.isEmpty()) continue;
            if (item.getCount() < 1 || item.getCount() > item.getMaxStackSize()) {
                return OpenOutcome.OVERSIZED_CONTENT;
            }
            if (isShulkerBoxItem(item) || !item.getItem().canFitInsideContainerItems()) {
                return OpenOutcome.NESTED_SHULKER;
            }
            target.set(i, item.copy());
        }
        return null;
    }

    // ---- Entry points --------------------------------------------------------------------------

    static InteractionResult onUseItem(Player player, Level level, InteractionHand hand) {
        if (!(player instanceof ServerPlayer sp) || !(level instanceof ServerLevel)
            || hand != InteractionHand.MAIN_HAND || !sp.isShiftKeyDown()) {
            return InteractionResult.PASS;
        }
        ItemStack held = sp.getMainHandItem();
        if (!isShulkerBoxItem(held) || Convergence.custom(held) || ServerMenu.isNavigator(held)
            || CreativeGearPicker.isPicker(held) || !Convergence.id(held).startsWith("minecraft:")
            || held.get(DataComponents.CUSTOM_DATA) != null || held.has(DataComponents.CUSTOM_DATA)) {
            return InteractionResult.PASS;
        }
        if (!enabled(sp)) return InteractionResult.PASS;
        if (!modeAllowed(sp) || !InfinityJourney.emptyScreen(sp) || !positionAllowed(sp)) {
            return InteractionResult.PASS;
        }
        OpenOutcome outcome = openHeld(sp);
        if (outcome == OpenOutcome.OPENED) {
            return InteractionResult.SUCCESS;
        }
        overlay(sp, outcome.message);
        return InteractionResult.PASS;
    }

    static int openFromCommand(ServerPlayer player) {
        if (!isCurrentPlayer(player)) return 0;
        OpenOutcome outcome = openHeld(player);
        if (outcome == OpenOutcome.OPENED) return 1;
        overlay(player, outcome.message);
        return 0;
    }

    static OpenOutcome openHeld(ServerPlayer player) {
        if (!modeAllowed(player) || !InfinityJourney.emptyScreen(player) || !positionAllowed(player)) {
            return OpenOutcome.REFUSED;
        }
        if (!enabled(player)) {
            return OpenOutcome.DISABLED;
        }
        int lockedHotbarSlot = player.getInventory().getSelectedSlot();
        if (lockedHotbarSlot < 0 || lockedHotbarSlot >= 9) {
            return OpenOutcome.NOT_SHULKER;
        }
        ItemStack held = player.getInventory().getItem(lockedHotbarSlot);
        NonNullList<ItemStack> initial = NonNullList.withSize(BOX_SIZE, ItemStack.EMPTY);
        OpenOutcome problem = validateHeldBox(held, initial);
        if (problem != null) return problem;

        SimpleContainer boxInv = new SimpleContainer(BOX_SIZE);
        for (int i = 0; i < BOX_SIZE; i++) {
            boxInv.setItem(i, initial.get(i));
        }
        String cleanTitle = sanitizeText(held.getHoverName().getString(), MAX_TITLE_CODE_POINTS);
        if (cleanTitle.isEmpty()) cleanTitle = "Shulker Box";

        player.openMenu(new SimpleMenuProvider(
            (syncId, inv, who) -> new PeekMenu(syncId, inv, boxInv, player, lockedHotbarSlot, held),
            Component.literal(cleanTitle)));
        if (player.containerMenu instanceof PeekMenu) {
            ServerLevel world = player.level();
            world.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.SHULKER_BOX_OPEN, SoundSource.BLOCKS, 0.5F,
                world.getRandom().nextFloat() * 0.1F + 0.9F);
            return OpenOutcome.OPENED;
        }
        return OpenOutcome.REFUSED;
    }

    static void tick(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.containerMenu instanceof PeekMenu menu && !menu.stillValid(player)) {
                player.closeContainer();
            }
        }
    }

    // ---- Anti-dupe ChestMenu & custom slots ----------------------------------------------------

    private static final class ShulkerPeekSlot extends Slot {
        ShulkerPeekSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y, Slot.Section.CONTAINER);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return isAllowedInsideBox(stack);
        }
    }

    private static final class LockedHotbarSlot extends Slot {
        LockedHotbarSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y, Slot.Section.HOTBAR);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }

        @Override
        public boolean allowModification(Player player) {
            return false;
        }
    }

    static final class PeekMenu extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final ResourceKey<Level> dimension;
        final int lockedHotbarSlot;
        final int lockedMenuSlotIndex;
        final Item boxItem;
        final ItemStack lockedStackRef;
        final DataComponentPatch expectedNonContainerPatch;
        final SimpleContainer boxInv;
        private ItemContainerContents lastWrittenContainer;
        private boolean invalidated;
        private boolean savedClosed;

        PeekMenu(int syncId, Inventory playerInv, SimpleContainer boxInv,
                 ServerPlayer owner, int lockedHotbarSlot, ItemStack held) {
            super(MenuType.GENERIC_9x3, syncId, playerInv, boxInv, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = GameModes.current(owner);
            this.dimension = world.dimension();
            this.lockedHotbarSlot = lockedHotbarSlot;
            this.boxItem = held.getItem();
            this.lockedStackRef = held;
            this.expectedNonContainerPatch = held.getComponentsPatch().forget(type -> type == DataComponents.CONTAINER);
            this.lastWrittenContainer = held.get(DataComponents.CONTAINER);
            this.boxInv = boxInv;

            int lockedIdx = -1;
            for (int i = 0; i < this.slots.size(); i++) {
                Slot old = this.slots.get(i);
                if (old.container == boxInv) {
                    Slot replacement = new ShulkerPeekSlot(boxInv, old.getContainerSlot(), old.x, old.y);
                    replacement.index = old.index;
                    this.slots.set(i, replacement);
                } else if (old.container == playerInv && old.getContainerSlot() == lockedHotbarSlot) {
                    Slot replacement = new LockedHotbarSlot(playerInv, old.getContainerSlot(), old.x, old.y);
                    replacement.index = old.index;
                    this.slots.set(i, replacement);
                    lockedIdx = i;
                }
            }
            this.lockedMenuSlotIndex = lockedIdx;
            if (lockedIdx < 0) {
                this.invalidated = true;
            }
        }

        void invalidate() {
            this.invalidated = true;
        }

        boolean matchesLockedBox(ItemStack current) {
            if (current != lockedStackRef) return false;
            if (current.isEmpty() || current.getItem() != boxItem || current.getCount() != 1) return false;
            if (Convergence.custom(current) || ServerMenu.isNavigator(current) || CreativeGearPicker.isPicker(current)
                || current.get(DataComponents.CUSTOM_DATA) != null || current.has(DataComponents.CUSTOM_DATA)
                || current.has(DataComponents.CONTAINER_LOOT)) {
                return false;
            }
            DataComponentPatch nonContainer = current.getComponentsPatch().forget(type -> type == DataComponents.CONTAINER);
            if (!Objects.equals(nonContainer, expectedNonContainerPatch)) return false;
            return Objects.equals(current.get(DataComponents.CONTAINER), lastWrittenContainer);
        }

        private boolean sessionValid(Player player) {
            if (invalidated || savedClosed || lockedMenuSlotIndex < 0) return false;
            if (player != owner || owner.connection != connection || !isCurrentPlayer(owner)) return false;
            if (!modeAllowed(owner) || owner.level() != world || owner.level().dimension() != dimension
                || GameModes.current(owner) != mode || !positionAllowed(owner)) {
                return false;
            }
            if (owner.getInventory().getSelectedSlot() != lockedHotbarSlot) return false;
            return matchesLockedBox(owner.getInventory().getItem(lockedHotbarSlot));
        }

        @Override
        public boolean stillValid(Player player) {
            if (owner.containerMenu != this) return false;
            if (!sessionValid(player)) {
                invalidated = true;
                return false;
            }
            return true;
        }

        @Override
        public boolean canDragTo(Slot slot) {
            if (slot.index == lockedMenuSlotIndex) return false;
            if (slot.index >= 0 && slot.index < BOX_SIZE && !isAllowedInsideBox(getCarried())) return false;
            return super.canDragTo(slot);
        }

        @Override
        public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
            if (slot.index == lockedMenuSlotIndex) return false;
            return super.canTakeItemForPickAll(stack, slot);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int slotIndex) {
            if (!stillValid(player)) return ItemStack.EMPTY;
            if (slotIndex == lockedMenuSlotIndex || slotIndex < 0 || slotIndex >= slots.size()) {
                return ItemStack.EMPTY;
            }
            if (slotIndex >= BOX_SIZE) {
                ItemStack source = getSlot(slotIndex).getItem();
                if (!isAllowedInsideBox(source)) return ItemStack.EMPTY;
            }
            return super.quickMoveStack(player, slotIndex);
        }

        @Override
        public void setSelectedBundleItemIndex(int slotId, int selected) {
            if (!stillValid(owner)) {
                owner.closeContainer();
                return;
            }
            if (slotId == lockedMenuSlotIndex) return;
            super.setSelectedBundleItemIndex(slotId, selected);
            if (slotId >= 0 && slotId < BOX_SIZE && stillValid(owner)) {
                syncToBox();
            }
        }

        private static ItemStack swapSource(Inventory inv, int button) {
            if (button >= 0 && button < 9) return inv.getItem(button);
            if (button == Inventory.SLOT_OFFHAND) return inv.getItem(Inventory.SLOT_OFFHAND);
            return null;
        }

        @Override
        public void clicked(int slotId, int button, ContainerInput input, Player player) {
            if (player != owner || owner.connection != connection || owner.containerMenu != this) {
                return;
            }
            if (!stillValid(player)) {
                owner.closeContainer();
                return;
            }
            if (slotId == lockedMenuSlotIndex) {
                if (input == ContainerInput.QUICK_CRAFT) resetQuickCraft();
                sendAllDataToRemote();
                return;
            }
            if (input == ContainerInput.SWAP) {
                if (button == lockedHotbarSlot) {
                    sendAllDataToRemote();
                    return;
                }
                if (slotId >= 0 && slotId < BOX_SIZE) {
                    ItemStack swapStack = swapSource(owner.getInventory(), button);
                    if (swapStack == null || !isAllowedInsideBox(swapStack)) {
                        sendAllDataToRemote();
                        return;
                    }
                }
            } else if (input == ContainerInput.QUICK_MOVE) {
                if (slotId >= BOX_SIZE && slotId < slots.size()) {
                    ItemStack src = getSlot(slotId).getItem();
                    if (!isAllowedInsideBox(src)) {
                        sendAllDataToRemote();
                        return;
                    }
                }
            } else if (input == ContainerInput.PICKUP || input == ContainerInput.PICKUP_ALL) {
                if (slotId >= 0 && slotId < BOX_SIZE && !getCarried().isEmpty() && !isAllowedInsideBox(getCarried())) {
                    sendAllDataToRemote();
                    return;
                }
            } else if (input == ContainerInput.QUICK_CRAFT) {
                if (slotId >= 0 && slotId < BOX_SIZE && !isAllowedInsideBox(getCarried())) {
                    resetQuickCraft();
                    sendAllDataToRemote();
                    return;
                }
            }

            super.clicked(slotId, button, input, player);

            if (!stillValid(player)) {
                owner.closeContainer();
                return;
            }
            syncToBox();
            broadcastChanges();
        }

        private boolean syncToBox() {
            if (invalidated || savedClosed) return false;
            ItemStack current = owner.getInventory().getItem(lockedHotbarSlot);
            if (!matchesLockedBox(current)) {
                invalidated = true;
                return false;
            }
            List<ItemStack> snapshot = new ArrayList<>(BOX_SIZE);
            for (int i = 0; i < BOX_SIZE; i++) {
                ItemStack stack = boxInv.getItem(i);
                if (!isAllowedInsideBox(stack)) {
                    invalidated = true;
                    return false;
                }
                snapshot.add(stack.copy());
            }
            ItemContainerContents next = ItemContainerContents.fromItems(snapshot);
            if (lastWrittenContainer == null && next.equals(ItemContainerContents.EMPTY)) {
                return true;
            }
            if (!Objects.equals(next, lastWrittenContainer)) {
                current.set(DataComponents.CONTAINER, next);
                lastWrittenContainer = current.get(DataComponents.CONTAINER);
                owner.getInventory().setChanged();
            }
            return true;
        }

        @Override
        public void removed(Player player) {
            if (player != owner) return;
            super.removed(player);
            if (savedClosed) return;
            boolean canSave = !invalidated && sessionValid(owner) && syncToBox();
            savedClosed = true;
            if (!canSave) {
                invalidated = true;
                return;
            }
            owner.getInventory().setChanged();
            PlayerPersistence.save(owner);
            world.playSound(null, owner.getX(), owner.getY(), owner.getZ(),
                SoundEvents.SHULKER_BOX_CLOSE, SoundSource.BLOCKS, 0.5F,
                world.getRandom().nextFloat() * 0.1F + 0.9F);
        }
    }
}
