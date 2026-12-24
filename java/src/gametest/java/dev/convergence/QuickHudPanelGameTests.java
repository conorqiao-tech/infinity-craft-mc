package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Native connected-session GameTests for QuickHudPanel HUD rendering, chest menu security, and persistence. */
public class QuickHudPanelGameTests {
    private static long ticketSequence = 4200L;

    private static final int[] ALL_MENU_SLOTS = {
        QuickHudPanel.TOGGLE_SLOT,
        QuickHudPanel.COORDS_SLOT,
        QuickHudPanel.BIOME_SLOT,
        QuickHudPanel.CLOCK_SLOT,
        QuickHudPanel.COMPASS_SLOT,
        QuickHudPanel.ARMOR_SLOT,
        QuickHudPanel.COMPACT_SLOT,
        QuickHudPanel.PREVIEW_SLOT,
        QuickHudPanel.ENABLE_ALL_SLOT,
        QuickHudPanel.RESET_SLOT,
        QuickHudPanel.CLOSE_SLOT
    };

    private record CommandResult(int code, List<String> chat, List<String> overlay, List<ClientboundSoundPacket> sounds) {
        String chatJoined() {
            return String.join(" | ", chat);
        }

        String overlayJoined() {
            return String.join(" | ", overlay);
        }
    }

    private static void collectPackets(
        Packet<?> packet, List<String> chat, List<String> overlay, List<ClientboundSoundPacket> sounds
    ) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(p -> collectPackets(p, chat, overlay, sounds));
        } else if (packet instanceof ClientboundSystemChatPacket system) {
            if (system.overlay()) {
                overlay.add(system.content().getString());
            } else {
                chat.add(system.content().getString());
            }
        } else if (packet instanceof ClientboundSoundPacket sound) {
            sounds.add(sound);
        }
    }

    private static List<String> drainOverlay(NativeSessionFixture.Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        List<ClientboundSoundPacket> sounds = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, overlay, sounds);
        }
        return overlay;
    }

    private static List<ClientboundSoundPacket> drainSounds(NativeSessionFixture.Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        List<ClientboundSoundPacket> sounds = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, overlay, sounds);
        }
        return sounds;
    }

    private static CommandResult drainPackets(NativeSessionFixture.Joined joined) {
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        List<ClientboundSoundPacket> sounds = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, overlay, sounds);
        }
        return new CommandResult(0, chat, overlay, sounds);
    }

    private static CommandResult exec(NativeSessionFixture.Joined joined, String command) {
        joined.drain();
        List<String> chat = new ArrayList<>();
        List<String> overlay = new ArrayList<>();
        List<ClientboundSoundPacket> sounds = new ArrayList<>();
        int code;
        try {
            code = joined.player.level().getServer().getCommands().getDispatcher()
                .execute(command, joined.player.createCommandSourceStack());
        } catch (CommandSyntaxException ex) {
            chat.add(ex.getMessage());
            code = 0;
        }
        for (Packet<?> packet : joined.wire.drain()) {
            collectPackets(packet, chat, overlay, sounds);
        }
        return new CommandResult(code, chat, overlay, sounds);
    }

    private static List<ItemStack> snapshotInventory(ServerPlayer p) {
        List<ItemStack> out = new ArrayList<>();
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            out.add(p.getInventory().getItem(i).copy());
        }
        for (EquipmentSlot slot : new EquipmentSlot[] {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.OFFHAND
        }) {
            out.add(p.getItemBySlot(slot).copy());
        }
        return out;
    }

    private static boolean validUtf16(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasForbiddenChars(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\u00A7'
                || Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || (cp >= 0xE000 && cp <= 0xF8FF)) {
                return true;
            }
        }
        return false;
    }

    private static String loreText(ItemStack stack) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Component line : lore.lines()) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(line.getString());
        }
        return sb.toString();
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> leasedChunks = new ArrayList<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final Set<UUID> preExistingItems = new HashSet<>();
        private boolean scenarioClosed;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            Set<ChunkPos> unique = new HashSet<>();
            for (int x = 0; x <= 10; x += 4) {
                for (int z = -2; z <= 6; z += 4) {
                    BlockPos pos = c.absolutePos(new BlockPos(x, 2, z));
                    unique.add(new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4));
                }
            }
            for (ChunkPos chunk : unique) {
                level.getChunkSource().addTicketWithRadius(ticket, chunk, 1);
                leasedChunks.add(chunk);
            }
            for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, dropArea())) {
                preExistingItems.add(entity.getUUID());
            }
        }

        AABB dropArea() {
            BlockPos min = c.absolutePos(new BlockPos(-4, 0, -4));
            BlockPos max = c.absolutePos(new BlockPos(14, 8, 10));
            return new AABB(
                Math.min(min.getX(), max.getX()),
                Math.min(min.getY(), max.getY()),
                Math.min(min.getZ(), max.getZ()),
                Math.max(min.getX(), max.getX()) + 1.0,
                Math.max(min.getY(), max.getY()) + 1.0,
                Math.max(min.getZ(), max.getZ()) + 1.0
            );
        }

        int newGroundDropCount() {
            return level.getEntitiesOfClass(ItemEntity.class, dropArea(),
                e -> !preExistingItems.contains(e.getUUID())).size();
        }

        @Override void start() {
            QuickHudPanel.resetRuntimeState();
            body.accept(this);
        }

        Joined joinSurvivor(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.LEGS, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.FEET, ItemStack.EMPTY);
            p.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
            p.setReducedDebugInfo(false);
            p.setShiftKeyDown(false);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            GameModes.state(p).remove(QuickHudPanel.STATE_KEY);
            GameModes.state(p).remove(WorldInspect.STATE_KEY);
            QuickHudPanel.clearRuntimeState(p.getUUID());
            joined.drain();
            return joined;
        }

        void onClose(Runnable action) {
            undo.add(action);
        }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        void awaitRaw(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) {
                next.run();
                return;
            }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            afterRaw(1, () -> awaitRaw(label, remaining - 1, ready, next));
        }

        void afterRaw(int ticks, Runnable action) {
            c.runAfterDelay(ticks, () -> {
                if (scenarioClosed) return;
                try {
                    action.run();
                } catch (RuntimeException | Error failure) {
                    try { close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
                    throw failure;
                }
            });
        }

        @Override void cleanup() {
            scenarioClosed = true;
            RuntimeException problem = null;
            try {
                for (int i = undo.size() - 1; i >= 0; i--) {
                    try {
                        undo.get(i).run();
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                QuickHudPanel.resetRuntimeState();
                for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, dropArea(),
                    e -> !preExistingItems.contains(e.getUUID()))) {
                    entity.discard();
                }
            } finally {
                for (ChunkPos chunk : leasedChunks) {
                    try {
                        level.getChunkSource().removeTicketWithRadius(ticket, chunk, 1);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
                leasedChunks.clear();
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    @GameTest(maxTicks = 1200)
    public void optInDefaultAndZeroStomp(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-def", 2);
            ServerPlayer p = joined.player;

            c.assertTrue(QuickHudPanel.isCurrentPlayer(p), "Joined player is current");
            c.assertTrue(QuickHudPanel.eligiblePlayer(p), "Survival player is eligible");
            c.assertTrue(QuickHudPanel.writable(p), "Fresh state is writable");
            c.assertFalse(QuickHudPanel.settings(p).enabled(), "Quick HUD defaults to OFF (opt-in)");
            c.assertFalse(QuickHudPanel.settings(p).compact(), "Compact mode defaults to OFF");
            c.assertTrue(QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p)).isEmpty(),
                "Disabled HUD renders empty string");

            long savesBefore = QuickHudPanel.saveCount;
            var status = exec(joined, "hud status");
            c.assertValueEqual(status.code(), 1, "/hud status succeeds on fresh player");
            c.assertTrue(status.chatJoined().contains("OFF"), "Status reports OFF: " + status.chatJoined());
            c.assertFalse(hasForbiddenChars(status.chatJoined()), "Status chat is sanitized");

            var help = exec(joined, "hud help");
            c.assertValueEqual(help.code(), 1, "/hud help succeeds on fresh player");
            c.assertFalse(hasForbiddenChars(help.chatJoined()), "Help chat is sanitized");
            c.assertFalse(GameModes.state(p).contains(QuickHudPanel.STATE_KEY),
                "Read-only status/help never create NBT key");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Read-only commands never save");

            QuickHudPanel.tick(s.server);
            c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 0,
                "Opted-out player never populates runtime state");
            s.afterRaw(QuickHudPanel.REFRESH_INTERVAL_TICKS + 2, () -> {
                List<String> overlays = drainOverlay(joined);
                c.assertTrue(overlays.isEmpty(), "Opted-out player receives zero HUD overlays: " + overlays);
                c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 0,
                    "Runtime state remains empty after ticks");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void realHudCommandSuiteAndInvalidRejection(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-cmd", 2);
            ServerPlayer p = joined.player;

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "/hud on succeeds");
            c.assertTrue(QuickHudPanel.settings(p).enabled(), "HUD is ON after /hud on");
            c.assertTrue(QuickHudPanel.settings(p).coords()
                && QuickHudPanel.settings(p).biome()
                && QuickHudPanel.settings(p).clock()
                && QuickHudPanel.settings(p).compass()
                && QuickHudPanel.settings(p).armor(), "All 5 modules default ON");

            c.assertValueEqual(exec(joined, "hud set biome off").code(), 1, "/hud set biome off succeeds");
            c.assertValueEqual(exec(joined, "hud set armor off").code(), 1, "/hud set armor off succeeds");
            var cfg = QuickHudPanel.settings(p);
            c.assertTrue(cfg.enabled() && !cfg.biome() && !cfg.armor(), "Biome and armor toggled OFF");

            var status = exec(joined, "hud status");
            c.assertValueEqual(status.code(), 1, "/hud status succeeds");
            c.assertTrue(status.chatJoined().contains("ON")
                && status.chatJoined().contains("biome=OFF")
                && status.chatJoined().contains("armor=OFF"),
                "Status accurately reflects module state: " + status.chatJoined());
            c.assertFalse(hasForbiddenChars(status.chatJoined()), "Status output sanitized");

            var help = exec(joined, "hud help");
            c.assertValueEqual(help.code(), 1, "/hud help succeeds");
            c.assertTrue(help.chatJoined().contains("/hud compact"), "Help documents compact mode");

            c.assertValueEqual(exec(joined, "hud toggle").code(), 1, "/hud toggle turns OFF");
            c.assertFalse(QuickHudPanel.settings(p).enabled(), "HUD is OFF after first toggle");
            c.assertValueEqual(exec(joined, "hud toggle").code(), 1, "/hud toggle turns ON");
            c.assertTrue(QuickHudPanel.settings(p).enabled(), "HUD is ON after second toggle");

            c.assertValueEqual(exec(joined, "hud set coords off").code(), 1, "coords off");
            c.assertValueEqual(exec(joined, "hud set clock off").code(), 1, "clock off");
            c.assertValueEqual(exec(joined, "hud set compass off").code(), 1, "compass off");
            var none = QuickHudPanel.settings(p);
            c.assertTrue(!none.coords() && !none.biome() && !none.clock() && !none.compass() && !none.armor(),
                "All 5 modules disabled cleanly");

            QuickHudPanel.Settings beforeInvalid = QuickHudPanel.settings(p);
            long savesBeforeInvalid = QuickHudPanel.saveCount;
            c.assertValueEqual(exec(joined, "hud set bogus off").code(), 0, "Invalid module rejected");
            c.assertValueEqual(exec(joined, "hud set biome maybe").code(), 0, "Invalid module state rejected");
            c.assertValueEqual(exec(joined, "hud compact maybe").code(), 0, "Invalid compact state rejected");
            c.assertValueEqual(exec(joined, "hud bogus").code(), 0, "Unknown subcommand rejected");
            c.assertValueEqual(QuickHudPanel.settings(p), beforeInvalid, "Invalid commands never alter settings");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBeforeInvalid, "Invalid commands never save");

            c.assertValueEqual(exec(joined, "hud reset").code(), 1, "/hud reset succeeds");
            c.assertValueEqual(QuickHudPanel.settings(p), QuickHudPanel.DEFAULT_SETTINGS,
                "/hud reset restores exact default settings");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void guardedMenuNormalFlowAndInPlaceUpdates(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-menu", 2);
            ServerPlayer p = joined.player;

            c.assertValueEqual(exec(joined, "hud").code(), 1, "/hud opens menu");
            c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Player container is QuickHudPanel.Handler");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            int openId = menu.containerId;
            c.assertValueEqual(menu.chest.getContainerSize(), 27, "Menu is strictly 27 slots");

            String toggleName = menu.getSlot(QuickHudPanel.TOGGLE_SLOT).getItem().getHoverName().getString();
            c.assertTrue(toggleName.contains("OFF"), "Master icon text includes explicit OFF: " + toggleName);

            menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(QuickHudPanel.settings(p).enabled(), "TOGGLE_SLOT enables HUD");
            c.assertTrue(p.containerMenu == menu && p.containerMenu.containerId == openId,
                "Toggling master updates menu in place without closing/reopening");
            c.assertTrue(menu.getSlot(QuickHudPanel.TOGGLE_SLOT).getItem().getHoverName().getString().contains("ON"),
                "Master icon updates to explicit ON");

            // QUICK_MOVE on a valid menu slot (empty cursor) toggles safely in place with zero item transfer.
            ItemStack moved = menu.quickMoveStack(p, QuickHudPanel.BIOME_SLOT);
            c.assertTrue(moved.isEmpty(), "quickMoveStack always returns EMPTY");
            menu.clicked(QuickHudPanel.BIOME_SLOT, 0, ContainerInput.QUICK_MOVE, p);
            c.assertFalse(QuickHudPanel.settings(p).biome(), "QUICK_MOVE on menu slot toggles module in place");
            c.assertTrue(p.containerMenu == menu && p.containerMenu.containerId == openId,
                "QUICK_MOVE menu toggle remains in place");
            c.assertTrue(menu.getSlot(QuickHudPanel.BIOME_SLOT).getItem().getHoverName().getString().contains("OFF"),
                "Biome icon updates to explicit OFF");

            menu.clicked(QuickHudPanel.COORDS_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.CLOCK_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COMPASS_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.ARMOR_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
            var toggled = QuickHudPanel.settings(p);
            c.assertTrue(toggled.enabled() && toggled.compact()
                && !toggled.coords() && !toggled.biome() && !toggled.clock()
                && !toggled.compass() && !toggled.armor(),
                "All individual module slots and compact slot toggled in place");

            // Preview slot click is harmless and preserves menu.
            menu.clicked(QuickHudPanel.PREVIEW_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == menu && menu.getCarried().isEmpty(),
                "PREVIEW_SLOT click stays in place with empty cursor");

            // ENABLE_ALL_SLOT enables HUD + all 5 modules while preserving compact mode.
            menu.clicked(QuickHudPanel.ENABLE_ALL_SLOT, 0, ContainerInput.PICKUP, p);
            var allOn = QuickHudPanel.settings(p);
            c.assertTrue(allOn.enabled() && allOn.compact()
                && allOn.coords() && allOn.biome() && allOn.clock() && allOn.compass() && allOn.armor(),
                "ENABLE_ALL_SLOT enables HUD + all 5 modules while preserving compact");

            // RESET_SLOT restores full defaults including compact = false.
            menu.clicked(QuickHudPanel.RESET_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(QuickHudPanel.settings(p), QuickHudPanel.DEFAULT_SETTINGS,
                "RESET_SLOT restores defaults");
            c.assertTrue(p.containerMenu == menu && p.containerMenu.containerId == openId,
                "RESET_SLOT updates menu in place");

            // CLOSE_SLOT closes cleanly.
            menu.clicked(QuickHudPanel.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "CLOSE_SLOT closes menu cleanly");

            // Re-open via /hud menu and confirm persisted toggle.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "/hud menu opens menu");
            c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Reopened menu is Handler");
            QuickHudPanel.Handler reopened = (QuickHudPanel.Handler) p.containerMenu;
            reopened.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(QuickHudPanel.settings(p).enabled(), "Toggle persisted after reopen");
            reopened.clicked(QuickHudPanel.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void adversarialMenuAntiTheftAntiDupeAntiDeposit(GameTestHelper c) {
        run(c, s -> {
            var ownerJoin = s.joinSurvivor("hud-sec", 2);
            var otherJoin = s.joinSurvivor("hud-intrude", 6);
            ServerPlayer p = ownerJoin.player;
            ServerPlayer other = otherJoin.player;

            p.getInventory().setItem(0, new ItemStack(Items.NETHERITE_SWORD, 1));
            p.getInventory().setItem(9, new ItemStack(Items.DIAMOND, 32));
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING, 1));
            List<ItemStack> initialInv = snapshotInventory(p);
            int initialDrops = s.newGroundDropCount();

            c.assertValueEqual(exec(ownerJoin, "hud menu").code(), 1, "Owner opens menu");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            QuickHudPanel.Settings before = QuickHudPanel.settings(p);
            long savesBefore = QuickHudPanel.saveCount;

            // Block player-inventory QUICK_MOVE (>= 27) and negative/out-of-range slots (-999, -1, 999).
            for (int slot : new int[] {27, 36, 54, 62, 999, -999, -1}) {
                menu.clicked(slot, 0, ContainerInput.QUICK_MOVE, p);
                menu.clicked(slot, 0, ContainerInput.PICKUP, p);
            }

            // Block SWAP, THROW, PICKUP_ALL, CLONE, QUICK_CRAFT across every menu slot and player slots.
            for (int slot : ALL_MENU_SLOTS) {
                menu.clicked(slot, 0, ContainerInput.SWAP, p);
                menu.clicked(slot, 40, ContainerInput.SWAP, p);
                menu.clicked(slot, 0, ContainerInput.THROW, p);
                menu.clicked(slot, 1, ContainerInput.THROW, p);
                menu.clicked(slot, 0, ContainerInput.PICKUP_ALL, p);
                menu.clicked(slot, 2, ContainerInput.CLONE, p);
                for (int b : new int[] {0, 1, 2, 4, 5, 6, 8, 9, 10}) {
                    menu.clicked(slot, b, ContainerInput.QUICK_CRAFT, p);
                }
                // Invalid PICKUP buttons must be blocked.
                menu.clicked(slot, 2, ContainerInput.PICKUP, p);
                menu.clicked(slot, -1, ContainerInput.PICKUP, p);
            }

            // Also verify non-empty cursor deposit attack against every menu slot.
            ItemStack deposit = new ItemStack(Items.NETHERITE_INGOT, 7);
            deposit.set(DataComponents.CUSTOM_NAME, Component.literal("ValuableIngot"));
            try {
                menu.setCarried(deposit.copy());
                for (int slot : ALL_MENU_SLOTS) {
                    menu.clicked(slot, 0, ContainerInput.PICKUP, p);
                    menu.clicked(slot, 0, ContainerInput.QUICK_MOVE, p);
                    c.assertTrue(ItemStack.matches(menu.getCarried(), deposit),
                        "Carried player item unchanged after blocked deposit on slot " + slot);
                }
            } finally {
                menu.setCarried(ItemStack.EMPTY);
            }

            // Foreign player attempting to click owner's menu must be silently ignored.
            other.getInventory().setItem(0, new ItemStack(Items.EMERALD, 16));
            List<ItemStack> otherBefore = snapshotInventory(other);
            menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, other);
            menu.clicked(QuickHudPanel.ENABLE_ALL_SLOT, 0, ContainerInput.PICKUP, other);
            c.assertTrue(ItemStack.listMatches(otherBefore, snapshotInventory(other)),
                "Foreign player inventory untouched");

            // Verify zero icons leaked, zero player items lost/duped/deposited, zero ground drops, zero mutations.
            c.assertTrue(ItemStack.listMatches(initialInv, snapshotInventory(p)),
                "Owner inventory/offhand/armor byte-for-byte unchanged");
            c.assertTrue(menu.getCarried().isEmpty(), "Cursor is empty");
            c.assertValueEqual(s.newGroundDropCount(), initialDrops, "Zero ground item drops leaked");
            c.assertValueEqual(QuickHudPanel.settings(p), before, "Blocked actions never changed settings");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Blocked actions never triggered saves");
            c.assertTrue(p.containerMenu == menu, "Menu remained open through blocked actions");
            for (int i = 0; i < menu.chest.getContainerSize(); i++) {
                ItemStack inSlot = menu.chest.getItem(i);
                c.assertFalse(inSlot.is(Items.NETHERITE_INGOT) || inSlot.is(Items.NETHERITE_SWORD)
                    || inSlot.is(Items.DIAMOND) || inSlot.is(Items.TOTEM_OF_UNDYING),
                    "Zero player items deposited into menu slot " + i);
            }

            p.closeContainer();
            // Stale handler clicks after closing container must never mutate settings or inventory.
            menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.ENABLE_ALL_SLOT, 0, ContainerInput.QUICK_MOVE, p);
            c.assertValueEqual(QuickHudPanel.settings(p), before, "Closed stale handler cannot mutate settings");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Closed stale handler never saves");
            c.assertTrue(ItemStack.listMatches(initialInv, snapshotInventory(p)),
                "Closed stale handler leaves inventory untouched");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeSpectatorScreenCursorAndConnectionGuards(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-grd", 2);
            ServerPlayer p = joined.player;

            // 1. Another open screen blocks /hud and /hud menu.
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, new SimpleContainer(27)),
                Component.literal("Other Menu")));
            c.assertFalse(InfinityJourney.emptyScreen(p), "emptyScreen is false with another menu open");
            c.assertValueEqual(exec(joined, "hud").code(), 0, "/hud refused while another menu is open");
            c.assertValueEqual(exec(joined, "hud menu").code(), 0, "/hud menu refused while another menu is open");
            p.closeContainer();

            // 2. Non-empty cursor blocks /hud and /hud menu.
            try {
                p.inventoryMenu.setCarried(new ItemStack(Items.GOLD_INGOT, 1));
                c.assertFalse(InfinityJourney.emptyScreen(p), "emptyScreen is false with carried cursor item");
                c.assertValueEqual(exec(joined, "hud").code(), 0, "/hud refused with non-empty cursor");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "/hud menu refused with non-empty cursor");
            } finally {
                p.inventoryMenu.setCarried(ItemStack.EMPTY);
            }

            // 3. Switching to SPECTATOR invalidates stillValid, closes menu on click, blocks HUD rendering.
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD enabled in Survival");
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Menu opened in Survival");
            QuickHudPanel.Handler specMenu = (QuickHudPanel.Handler) p.containerMenu;
            try {
                p.setGameMode(GameType.SPECTATOR);
                c.assertFalse(QuickHudPanel.eligiblePlayer(p), "Spectator is ineligible");
                c.assertFalse(specMenu.stillValid(p), "Menu invalid in Spectator");
                c.assertTrue(QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p)).isEmpty(),
                    "Spectator renders empty HUD line");
                specMenu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Clicking invalidated Spectator menu closes it");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // 4. Switching GameType Survival -> Creative invalidates stillValid and closes menu.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Menu reopened in Survival");
            QuickHudPanel.Handler modeTypeMenu = (QuickHudPanel.Handler) p.containerMenu;
            try {
                p.setGameMode(GameType.CREATIVE);
                c.assertFalse(modeTypeMenu.stillValid(p), "GameType change invalidates open menu");
                modeTypeMenu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Click closes menu after GameType change");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // 4b. Explicit GameType.ADVENTURE rejection (eligiblePlayer, commands, stillValid, close on click, HUD line).
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Menu reopened before Adventure check");
            QuickHudPanel.Handler advMenu = (QuickHudPanel.Handler) p.containerMenu;
            QuickHudPanel.Settings beforeAdv = QuickHudPanel.settings(p);
            long savesBeforeAdv = QuickHudPanel.saveCount;
            try {
                p.setGameMode(GameType.ADVENTURE);
                c.assertFalse(QuickHudPanel.eligiblePlayer(p), "Adventure mode is ineligible");
                c.assertFalse(advMenu.stillValid(p), "Adventure mode invalidates open menu");
                c.assertTrue(QuickHudPanel.renderHudLine(p, beforeAdv).isEmpty(),
                    "Adventure mode renders empty HUD line");
                c.assertValueEqual(exec(joined, "hud on").code(), 0, "Adventure mode rejects /hud on");
                c.assertValueEqual(exec(joined, "hud off").code(), 0, "Adventure mode rejects /hud off");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "Adventure mode rejects /hud menu");
                advMenu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Adventure click closes invalidated menu");
                c.assertValueEqual(QuickHudPanel.settings(p), beforeAdv, "Adventure rejections never mutate settings");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBeforeAdv, "Adventure rejections never save");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // 5. Replaced connection invalidates stillValid and blocks clicks.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Menu reopened before connection swap");
            QuickHudPanel.Handler connMenu = (QuickHudPanel.Handler) p.containerMenu;
            QuickHudPanel.Settings beforeSwap = QuickHudPanel.settings(p);
            ServerGamePacketListenerImpl oldConn = p.connection;
            NativePlayConnection dummyWire = new NativePlayConnection(c.getLevel().registryAccess());
            try {
                p.connection = new ServerGamePacketListenerImpl(
                    s.server, dummyWire.connection, p, CommonListenerCookie.createInitial(p.getGameProfile(), false));
                c.assertFalse(connMenu.stillValid(p), "Replaced connection invalidates menu");
                connMenu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertValueEqual(QuickHudPanel.settings(p), beforeSwap,
                    "Replaced connection cannot mutate settings");
            } finally {
                p.connection = oldConn;
                dummyWire.channel.finishAndReleaseAll();
                p.closeContainer();
            }

            // 6. Mode/dimension mismatch refuses rendering and mutations.
            String prevActive = GameModes.state(p).getStringOr("active", GameModes.Mode.SURVIVAL.name());
            try {
                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                c.assertFalse(QuickHudPanel.eligiblePlayer(p), "Mode mismatch is ineligible");
                c.assertTrue(QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p, GameModes.Mode.SURVIVAL)).isEmpty(),
                    "Mode mismatch suppresses renderHudLine");
                c.assertValueEqual(exec(joined, "hud off").code(), 0, "Mode mismatch refuses /hud off");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "Mode mismatch refuses /hud menu");
            } finally {
                GameModes.state(p).putString("active", prevActive);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void perModeSubCompoundIsolationAcrossRealRealmSwitch(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-mode", 2);
            ServerPlayer p = joined.player;
            s.onClose(() -> GameModes.cancelPending(p));

            // Configure Survival sub-compound.
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "Enable HUD in Survival");
            c.assertValueEqual(exec(joined, "hud set biome off").code(), 1, "Disable biome in Survival");
            CompoundTag rootSurvival = QuickHudPanel.rawState(p);
            c.assertValueEqual(rootSurvival.getIntOr("format", -1), QuickHudPanel.FORMAT_VERSION,
                "Format version is 1");
            c.assertTrue(rootSurvival.contains("survival"), "survival sub-compound created");
            c.assertFalse(rootSurvival.contains("hardcore"), "hardcore sub-compound not created yet");

            // Check strict ByteTag storage.
            CompoundTag survSub = rootSurvival.getCompoundOrEmpty("survival");
            c.assertTrue(survSub.get("enabled") instanceof ByteTag && survSub.getByteOr("enabled", (byte) -1) == 1,
                "enabled stored as strict ByteTag(1)");
            c.assertTrue(survSub.get("biome") instanceof ByteTag && survSub.getByteOr("biome", (byte) -1) == 0,
                "biome stored as strict ByteTag(0)");

            // Direct per-mode isolation inside GameModes.state before realm switch.
            c.assertFalse(QuickHudPanel.settings(p, GameModes.Mode.HARDCORE).enabled(),
                "Hardcore defaults OFF independently of Survival");
            c.assertFalse(QuickHudPanel.settings(p, GameModes.Mode.CREATIVE).enabled(),
                "Creative defaults OFF independently of Survival");

            // Real realm switch to Hardcore and back.
            GameModes.switchNow(p, GameModes.Mode.HARDCORE, null);
            s.await("Hardcore realm entry", 240, () -> {
                boolean entered = GameModes.current(p) == GameModes.Mode.HARDCORE
                    && GameModes.of(p.level()) == GameModes.Mode.HARDCORE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(p.getUUID()),
                    "Hardcore transition remains pending or completed");
                return entered;
            }, () -> {
                c.assertFalse(QuickHudPanel.settings(p).enabled(),
                    "Survival HUD ON does NOT leak into Hardcore realm");
                c.assertValueEqual(exec(joined, "hud compact on").code(), 1, "Toggle compact ON in Hardcore");
                c.assertTrue(QuickHudPanel.settings(p, GameModes.Mode.HARDCORE).compact(),
                    "Hardcore compact is ON");
                c.assertFalse(QuickHudPanel.settings(p, GameModes.Mode.HARDCORE).enabled(),
                    "Hardcore master remains OFF");
                c.assertFalse(QuickHudPanel.settings(p, GameModes.Mode.SURVIVAL).compact(),
                    "Hardcore compact change does NOT leak into Survival");

                GameModes.switchNow(p, GameModes.Mode.SURVIVAL, null);
                s.await("Return to Survival realm", 240, () -> {
                    boolean back = GameModes.current(p) == GameModes.Mode.SURVIVAL
                        && GameModes.of(p.level()) == GameModes.Mode.SURVIVAL;
                    c.assertTrue(back || GameModes.PENDING.containsKey(p.getUUID()),
                        "Survival return remains pending or completed");
                    return back;
                }, () -> {
                    var after = QuickHudPanel.settings(p);
                    c.assertTrue(after.enabled() && !after.biome() && !after.compact(),
                        "Survival settings fully intact after round-trip realm switch");
                    CompoundTag finalRoot = QuickHudPanel.rawState(p);
                    c.assertTrue(finalRoot.contains("survival") && finalRoot.contains("hardcore"),
                        "Both survival and hardcore sub-compounds preserved in quick_hud_panel_v1");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void sanitizationPuaAndCodePointCapNoSurrogateSplitting(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-san", 2);
            ServerPlayer p = joined.player;

            c.assertValueEqual(QuickHudPanel.sanitize(null), "", "sanitize(null) == empty");
            c.assertValueEqual(QuickHudPanel.sanitize(""), "", "sanitize(empty) == empty");

            String dirty = "\u00A7aHello\u00A7l \u00A7kWorld\n\r\0\u0007\u001B\u007F\u0085"
                + "\u200B\u202E\uFEFF\u2066\u2069\u061C\u00AD"
                + "\uE000\uE100\uF8FFOK\u00A7";
            String cleaned = QuickHudPanel.sanitize(dirty);
            c.assertValueEqual(cleaned, "Hello WorldOK",
                "sanitize strips § pairs, stray trailing §, controls, FORMAT, and PUA U+E000..U+F8FF: " + cleaned);
            c.assertFalse(hasForbiddenChars(cleaned), "Sanitized output has no forbidden code points");

            // Surrogate pair capping at 120 and 45 (shield emoji U+1F6E1).
            String shields = "\uD83D\uDEE1".repeat(150);
            String cap120 = QuickHudPanel.capOverlay(shields);
            c.assertValueEqual(cap120.codePointCount(0, cap120.length()), 120,
                "capOverlay caps emoji string at exactly 120 code points");
            c.assertTrue(validUtf16(cap120), "cap120 has valid UTF-16 surrogates");
            c.assertFalse(Character.isHighSurrogate(cap120.charAt(cap120.length() - 1)),
                "cap120 does not end with orphan high surrogate");

            String cap45 = QuickHudPanel.capOverlay("A" + shields, QuickHudPanel.MAX_COMPACT_CODE_POINTS);
            c.assertValueEqual(cap45.codePointCount(0, cap45.length()), 45,
                "capOverlay(odd, 45) caps at exactly 45 code points");
            c.assertTrue(validUtf16(cap45), "cap45 has valid UTF-16 surrogates");
            c.assertFalse(Character.isHighSurrogate(cap45.charAt(cap45.length() - 1)),
                "cap45 does not end with orphan high surrogate");

            // Live rendered full line uses · separator and obeys cap & sanitization.
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            String fullLine = QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p));
            c.assertTrue(!fullLine.isEmpty() && fullLine.contains(" \u00B7 "),
                "Full HUD line uses · separator: " + fullLine);
            c.assertTrue(fullLine.codePointCount(0, fullLine.length()) <= QuickHudPanel.MAX_OVERLAY_CODE_POINTS,
                "Full HUD line <= 120 code points");
            c.assertTrue(validUtf16(fullLine) && !hasForbiddenChars(fullLine),
                "Full HUD line is valid UTF-16 and free of forbidden chars");

            // Verify menu icons/lore contain explicit ON/OFF plain text.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open menu");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            String masterName = menu.getSlot(QuickHudPanel.TOGGLE_SLOT).getItem().getHoverName().getString();
            String compactName = menu.getSlot(QuickHudPanel.COMPACT_SLOT).getItem().getHoverName().getString();
            c.assertTrue(masterName.contains("ON") && compactName.contains("OFF"),
                "Menu icons expose plain ON/OFF text: " + masterName + " | " + compactName);
            p.closeContainer();
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void compactBedrockModeAndLineCap(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-cmp", 2);
            ServerPlayer p = joined.player;

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            c.assertValueEqual(exec(joined, "hud compact on").code(), 1, "/hud compact on");
            c.assertTrue(QuickHudPanel.settings(p).compact(), "Compact ON");

            String compactLine = QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p));
            c.assertTrue(!compactLine.isEmpty(), "Compact HUD line non-empty");
            c.assertTrue(compactLine.codePointCount(0, compactLine.length()) <= QuickHudPanel.MAX_COMPACT_CODE_POINTS,
                "Compact HUD line <= 45 code points: " + compactLine);
            c.assertTrue(validUtf16(compactLine) && !hasForbiddenChars(compactLine),
                "Compact HUD line valid and sanitized");
            c.assertTrue(compactLine.contains("\u00B7"), "Compact HUD line uses · separator");

            c.assertValueEqual(exec(joined, "hud compact off").code(), 1, "/hud compact off");
            c.assertFalse(QuickHudPanel.settings(p).compact(), "Compact OFF");
            c.assertValueEqual(exec(joined, "hud compact").code(), 1, "/hud compact toggles ON");
            c.assertTrue(QuickHudPanel.settings(p).compact(), "Compact toggled back ON");

            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open menu");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            menu.clicked(QuickHudPanel.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertFalse(QuickHudPanel.settings(p).compact(), "COMPACT_SLOT toggles compact OFF");
            menu.clicked(QuickHudPanel.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertTrue(QuickHudPanel.settings(p).compact(), "COMPACT_SLOT toggles compact ON");
            p.closeContainer();
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void reducedDebugInfoHidesCoordsAndBiome(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-rdi", 2);
            ServerPlayer p = joined.player;
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");

            String baseline = QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p));
            c.assertTrue(baseline.contains("XYZ "), "Baseline line includes XYZ coords: " + baseline);

            // 1. GameRules.REDUCED_DEBUG_INFO enforces hiding coords & biome while keeping clock/facing/armor.
            boolean prevRule = s.level.getGameRules().get(GameRules.REDUCED_DEBUG_INFO);
            try {
                s.level.getGameRules().set(GameRules.REDUCED_DEBUG_INFO, true, s.server);
                c.assertTrue(QuickHudPanel.isReducedDebugInfo(p), "GameRule enables reducedDebugInfo");
                String line = QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p));
                c.assertFalse(line.contains("XYZ") || line.contains(String.valueOf(p.blockPosition().getZ()) + ","),
                    "reducedDebugInfo hides coords: " + line);
                c.assertTrue(line.contains("Armor ") && line.contains(":"),
                    "reducedDebugInfo keeps safe modules (clock & armor): " + line);

                // Verify menu lore acknowledges reducedDebugInfo.
                c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open menu under reducedDebugInfo");
                QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
                String coordsLore = loreText(menu.getSlot(QuickHudPanel.COORDS_SLOT).getItem());
                String biomeLore = loreText(menu.getSlot(QuickHudPanel.BIOME_SLOT).getItem());
                c.assertTrue(coordsLore.contains("reducedDebugInfo") && biomeLore.contains("reducedDebugInfo"),
                    "Menu lore notes reducedDebugInfo restriction");
                p.closeContainer();
            } finally {
                s.level.getGameRules().set(GameRules.REDUCED_DEBUG_INFO, prevRule, s.server);
            }

            // 2. Per-player setReducedDebugInfo(true) hides coords & biome even when gamerule is false.
            try {
                p.setReducedDebugInfo(true);
                c.assertTrue(QuickHudPanel.isReducedDebugInfo(p), "Player flag enables reducedDebugInfo");
                String line = QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p));
                c.assertFalse(line.contains("XYZ"), "Player reducedDebugInfo hides coords: " + line);
                c.assertTrue(line.contains("Armor "), "Player reducedDebugInfo keeps armor: " + line);

                QuickHudPanel.Settings onlySensitive = new QuickHudPanel.Settings(
                    true, false, true, true, false, false, false);
                String restricted = QuickHudPanel.renderHudLine(p, onlySensitive);
                c.assertTrue(restricted.contains("reduced debug"),
                    "Only-sensitive modules show safe placeholder: " + restricted);
            } finally {
                p.setReducedDebugInfo(false);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void unloadedChunkBiomeGuardZeroSyncLoads(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-bio", 2);
            ServerPlayer p = joined.player;

            c.assertValueEqual(QuickHudPanel.formatBiomeName("minecraft:cherry_grove"), "Cherry Grove",
                "Formats namespaced biome ID");
            c.assertValueEqual(QuickHudPanel.formatBiomeName("deep_dark"), "Deep Dark",
                "Formats bare biome ID");
            c.assertFalse(hasForbiddenChars(QuickHudPanel.formatBiomeName("§c\u202E\uE001bad_biome")),
                "Sanitizes adversarial biome ID");

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            BlockPos farPos = new BlockPos(160000, 64, 160000);
            int farCx = farPos.getX() >> 4;
            int farCz = farPos.getZ() >> 4;
            c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                "Target far chunk starts unloaded");

            double origX = p.getX();
            double origY = p.getY();
            double origZ = p.getZ();
            try {
                // Move raw coordinates without teleport/chunkSource.move so no chunk load is initiated.
                p.setPosRaw(farPos.getX() + 0.5, farPos.getY(), farPos.getZ() + 0.5);
                c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "Far chunk still unloaded after setPosRaw");

                String biome = QuickHudPanel.readBiomeSafe(p);
                c.assertValueEqual(biome, "", "readBiomeSafe returns empty for unloaded chunk");
                c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "readBiomeSafe never triggered a sync chunk load");

                String hud = QuickHudPanel.renderHudLine(p, QuickHudPanel.settings(p));
                c.assertTrue(!hud.isEmpty(), "renderHudLine still renders remaining modules safely");
                c.assertTrue(s.level.getChunkSource().getChunkNow(farCx, farCz) == null,
                    "renderHudLine never triggered a sync chunk load");
            } finally {
                p.setPosRaw(origX, origY, origZ);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void armorDurabilityLongArithmeticClockAndCompassFormatting(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-fmt", 2);
            ServerPlayer p = joined.player;

            // Armor durability: empty -> "--"
            c.assertValueEqual(QuickHudPanel.formatArmorDurability(p), "Armor --", "No armor reports --");

            // Damaged vanilla armor exact calculation.
            ItemStack chest = new ItemStack(Items.DIAMOND_CHESTPLATE);
            chest.setDamageValue(chest.getMaxDamage() / 4);
            ItemStack helm = new ItemStack(Items.DIAMOND_HELMET);
            long expectedRem = (chest.getMaxDamage() - chest.getDamageValue()) + helm.getMaxDamage();
            long expectedMax = chest.getMaxDamage() + helm.getMaxDamage();
            p.setItemSlot(EquipmentSlot.CHEST, chest);
            p.setItemSlot(EquipmentSlot.HEAD, helm);
            c.assertValueEqual(QuickHudPanel.formatArmorDurability(p),
                "Armor " + QuickHudPanel.formatArmorPercent(expectedRem, expectedMax),
                "Damaged vanilla armor matches exact combined percent");

            // Long arithmetic overflow safety.
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(3_000_000_000L, 4_000_000_000L), "75%",
                "3B / 4B == 75%");
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(Long.MAX_VALUE / 2L, Long.MAX_VALUE), "49%",
                "Long.MAX_VALUE/2 / Long.MAX_VALUE avoids overflow");
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(Long.MAX_VALUE, Long.MAX_VALUE), "100%",
                "Long.MAX_VALUE / Long.MAX_VALUE == 100%");
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(Long.MAX_VALUE - 1L, Long.MAX_VALUE), "99%",
                "(Long.MAX_VALUE - 1) / Long.MAX_VALUE avoids overflow");
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(0L, 100L), "0%", "0 / 100 == 0%");
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(10L, 0L), "--", "max <= 0 returns --");
            c.assertValueEqual(QuickHudPanel.formatArmorPercent(-5L, 100L), "0%", "negative clamps to 0%");

            // Clock formatting (including negative dayTime & wrap).
            c.assertValueEqual(QuickHudPanel.formatClock(0L), "06:00", "dayTime 0 -> 06:00");
            c.assertValueEqual(QuickHudPanel.formatClock(6000L), "12:00", "dayTime 6000 -> 12:00");
            c.assertValueEqual(QuickHudPanel.formatClock(18000L), "00:00", "dayTime 18000 -> 00:00");
            c.assertValueEqual(QuickHudPanel.formatClock(-6000L), "00:00", "negative dayTime safe");
            c.assertValueEqual(QuickHudPanel.formatClock(24000L), "06:00", "dayTime 24000 wraps -> 06:00");

            // Facing compass formatting (including wrap and non-finite guards).
            c.assertValueEqual(QuickHudPanel.formatFacing(0f), "S", "yaw 0 -> S");
            c.assertValueEqual(QuickHudPanel.formatFacing(90f), "W", "yaw 90 -> W");
            c.assertValueEqual(QuickHudPanel.formatFacing(180f), "N", "yaw 180 -> N");
            c.assertValueEqual(QuickHudPanel.formatFacing(-90f), "E", "yaw -90 -> E");
            c.assertValueEqual(QuickHudPanel.formatFacing(450f), "W", "yaw 450 wraps -> W");
            c.assertValueEqual(QuickHudPanel.formatFacing(Float.NaN), "--", "NaN yaw safe");
            c.assertValueEqual(QuickHudPanel.formatFacing(Float.POSITIVE_INFINITY), "--", "Inf yaw safe");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void actionBarCadenceEarlySendAndYield(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-tick", 2);
            ServerPlayer p = joined.player;

            // Keep time frozen so clock text doesn't randomly change mid-cadence assertion.
            boolean prevAdvance = s.level.getGameRules().get(GameRules.ADVANCE_TIME);
            s.onClose(() -> s.level.getGameRules().set(GameRules.ADVANCE_TIME, prevAdvance, s.server));
            s.level.getGameRules().set(GameRules.ADVANCE_TIME, false, s.server);

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            drainOverlay(joined);

            // 1. First tick sends immediately.
            s.afterRaw(1, () -> {
                long firstSentTick = QuickHudPanel.currentClock(s.server) - 1L;
                List<String> first = drainOverlay(joined);
                c.assertValueEqual(first.size(), 1, "First active tick sends exactly 1 overlay: " + first);
                c.assertTrue(first.get(0).contains("\u00B7")
                    && first.get(0).codePointCount(0, first.get(0).length()) <= QuickHudPanel.MAX_OVERLAY_CODE_POINTS
                    && validUtf16(first.get(0)) && !hasForbiddenChars(first.get(0)),
                    "Overlay packet sanitized and capped: " + first.get(0));
                c.assertTrue(QuickHudPanel.runtimeStateCount() >= 1, "Runtime state populated");

                // 2. Next tick unchanged is deduplicated (0 packets).
                s.afterRaw(1, () -> {
                    List<String> dedup = drainOverlay(joined);
                    c.assertTrue(dedup.isEmpty(), "Unchanged line deduplicated next tick: " + dedup);

                    // 3. Claude Web P1: changed text within < MIN_SEND_INTERVAL_TICKS (10) sends 0 premature overlays,
                    //    then sends cleanly at tick +10 (earlier than the 25-tick steady refresh).
                    p.setYRot(90f);
                    int ticksUntilMinSend = (int) (firstSentTick + QuickHudPanel.MIN_SEND_INTERVAL_TICKS
                        - QuickHudPanel.currentClock(s.server));
                    c.assertTrue(ticksUntilMinSend > 0,
                        "Still strictly inside MIN_SEND_INTERVAL_TICKS window: remaining=" + ticksUntilMinSend);
                    s.afterRaw(ticksUntilMinSend, () -> {
                        c.assertValueEqual(QuickHudPanel.currentClock(s.server) - firstSentTick,
                            (long) QuickHudPanel.MIN_SEND_INTERVAL_TICKS,
                            "Clock reached firstSentTick+10 before END_SERVER_TICK");
                        List<String> throttled = drainOverlay(joined);
                        c.assertTrue(throttled.isEmpty(),
                            "Changed HUD text throttled through tick +9 (< MIN_SEND_INTERVAL_TICKS=10): " + throttled);

                        s.afterRaw(1, () -> {
                            List<String> early = drainOverlay(joined);
                            c.assertValueEqual(early.size(), 1,
                                "Changed HUD text sends cleanly at tick +10: " + early);
                            c.assertTrue(early.get(0).contains("W"),
                                "Early send reflects new facing W: " + early.get(0));

                            // 4. Stays silent through tick 24, refreshes once at tick 25.
                            s.afterRaw(QuickHudPanel.REFRESH_INTERVAL_TICKS - 1, () -> {
                                List<String> silent = drainOverlay(joined);
                                c.assertTrue(silent.isEmpty(),
                                    "Unchanged HUD stays silent through tick 24: " + silent);

                                s.afterRaw(1, () -> {
                                    List<String> refresh = drainOverlay(joined);
                                    c.assertValueEqual(refresh.size(), 1,
                                        "Unchanged HUD refreshes once at tick 25: " + refresh);

                                    // 5a. yieldHud(p, 40) suppresses overlays for the full 40 ticks even while moving/rotating.
                                    double origX = p.getX();
                                    double origY = p.getY();
                                    double origZ = p.getZ();
                                    long yieldMoveStart = QuickHudPanel.currentClock(s.server);
                                    QuickHudPanel.yieldHud(p, QuickHudPanel.YIELD_TICKS);
                                    p.setPosRaw(origX + 1.0, origY, origZ);
                                    p.setYRot(180f);
                                    s.afterRaw(1, () -> {
                                        c.assertTrue(drainOverlay(joined).isEmpty(),
                                            "yieldHud suppresses coord/facing change at tick +1");
                                        s.afterRaw(QuickHudPanel.YIELD_TICKS - 1, () -> {
                                            long elapsedBefore = QuickHudPanel.currentClock(s.server) - yieldMoveStart;
                                            c.assertValueEqual(elapsedBefore, (long) QuickHudPanel.YIELD_TICKS,
                                                "Clock reached yieldMoveStart+40 before END_SERVER_TICK");
                                            c.assertTrue(drainOverlay(joined).isEmpty(),
                                                "yieldHud still suppresses coord/facing change through tick +39");
                                            s.afterRaw(1, () -> {
                                                List<String> resumed = drainOverlay(joined);
                                                c.assertValueEqual(resumed.size(), 1,
                                                    "HUD resumes cleanly on tick +40 after move/rotate yield: " + resumed);
                                                c.assertTrue(resumed.get(0).contains("N"),
                                                    "Resumed overlay shows updated facing N: " + resumed.get(0));
                                                String settledLine = resumed.get(0);

                                                // 5b. ChatGPT Web P2-08: standing still with identical text (ADVANCE_TIME=false),
                                                //     yieldHud(p, 40) immediately re-sends on tick +40 (dedup invalidated).
                                                long yieldSameStart = QuickHudPanel.currentClock(s.server);
                                                QuickHudPanel.yieldHud(p, QuickHudPanel.YIELD_TICKS);
                                                s.afterRaw(QuickHudPanel.YIELD_TICKS, () -> {
                                                    long elapsedSame = QuickHudPanel.currentClock(s.server) - yieldSameStart;
                                                    c.assertValueEqual(elapsedSame, (long) QuickHudPanel.YIELD_TICKS,
                                                        "Clock reached yieldSameStart+40 before END_SERVER_TICK");
                                                    c.assertTrue(drainOverlay(joined).isEmpty(),
                                                        "yieldHud(40) suppresses identical-text HUD through tick +39");
                                                    s.afterRaw(1, () -> {
                                                        List<String> resumedSame = drainOverlay(joined);
                                                        c.assertValueEqual(resumedSame.size(), 1,
                                                            "HUD immediately re-sends identical text on tick +40: " + resumedSame);
                                                        c.assertValueEqual(resumedSame.get(0), settledLine,
                                                            "Re-sent overlay matches prior identical HUD text");
                                                        p.setPosRaw(origX, origY, origZ);
                                                        s.succeed();
                                                    });
                                                });
                                            });
                                        });
                                    });
                                });
                            });
                        });
                    });
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void noOpSaveSkippingRefusalRateLimitAndSilentSpectators(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-rate", 2);
            ServerPlayer p = joined.player;

            // 1. No-op commands skip PlayerPersistence.save completely.
            long saves = QuickHudPanel.saveCount;
            c.assertValueEqual(exec(joined, "hud off").code(), 1, "Idempotent /hud off succeeds");
            c.assertValueEqual(exec(joined, "hud set coords on").code(), 1, "Idempotent module on succeeds");
            c.assertValueEqual(exec(joined, "hud compact off").code(), 1, "Idempotent compact off succeeds");
            c.assertValueEqual(exec(joined, "hud reset").code(), 1, "Idempotent reset succeeds");
            c.assertValueEqual(QuickHudPanel.saveCount, saves, "No-op commands skipped all saves");

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "Real /hud on saves once");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 1, "Exactly one save for real change");
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "Repeated /hud on is idempotent");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 1, "Repeated /hud on skipped save");

            // 2. Repeated refusals within 20 ticks are rate-limited to max 1/s.
            var r1 = exec(joined, "hud set bogus off");
            var r2 = exec(joined, "hud set bogus off");
            // Bypass attempt: running /hud off between refusals must NOT reset refusal cooldown.
            exec(joined, "hud off");
            var r3 = exec(joined, "hud set bogus off");
            c.assertTrue(r1.code() == 0 && r2.code() == 0 && r3.code() == 0, "All bogus commands refused");
            c.assertValueEqual(r1.chat().size(), 1, "First refusal emits 1 message");
            c.assertValueEqual(r2.chat().size(), 0, "Second refusal within 20 ticks suppressed");
            c.assertValueEqual(r3.chat().size(), 0,
                "Refusal rate-limit cannot be bypassed by running /hud off between refusals");

            // 3. Silent spectators receive zero chat and zero overlay on every /hud command.
            try {
                p.setGameMode(GameType.SPECTATOR);
                for (String cmd : List.of("hud", "hud on", "hud off", "hud all",
                    "hud preset compact", "hud preset bogus", "hud set coords off",
                    "hud compact on", "hud status", "hud help", "hud reset")) {
                    var res = exec(joined, cmd);
                    c.assertValueEqual(res.code(), 0, "Spectator refused for: " + cmd);
                    c.assertTrue(res.chat().isEmpty() && res.overlay().isEmpty() && res.sounds().isEmpty(),
                        "Spectator refusal is completely silent for: " + cmd);
                }
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // Wait past REFUSAL_COOLDOWN_TICKS and confirm refusal chat delivers again.
            s.afterRaw(QuickHudPanel.REFUSAL_COOLDOWN_TICKS + 1, () -> {
                var afterCooldown = exec(joined, "hud set bogus off");
                c.assertValueEqual(afterCooldown.code(), 0, "Refusal after cooldown still fails");
                c.assertValueEqual(afterCooldown.chat().size(), 1,
                    "Refusal message resumes once cooldown elapses");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void diskReloadPersistenceAndDisconnectRuntimeCleanup(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-disk", 2);
            ServerPlayer stale = joined.player;

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            c.assertValueEqual(exec(joined, "hud compact on").code(), 1, "Compact ON");
            c.assertValueEqual(exec(joined, "hud set biome off").code(), 1, "Biome OFF");
            c.assertValueEqual(exec(joined, "hud set compass off").code(), 1, "Compass OFF");

            QuickHudPanel.tick(s.server);
            int beforeDisconnect = QuickHudPanel.runtimeStateCount();
            c.assertTrue(beforeDisconnect >= 1, "Runtime state populated before disconnect");

            s.reconnect(joined, reconnected -> {
                ServerPlayer rp = reconnected.player;
                c.assertTrue(QuickHudPanel.runtimeStateCount() < beforeDisconnect,
                    "Disconnect cleaned up player runtime state");

                var loaded = QuickHudPanel.settings(rp);
                c.assertTrue(loaded.enabled() && loaded.compact()
                    && loaded.coords() && !loaded.biome()
                    && loaded.clock() && !loaded.compass() && loaded.armor(),
                    "Exact custom settings survived vanilla disk reload: " + loaded);

                // Stale disconnected ServerPlayer handle fails all identity/eligibility guards & mutators.
                long savesBeforeStale = QuickHudPanel.saveCount;
                c.assertFalse(QuickHudPanel.isCurrentPlayer(stale), "Stale player is not current");
                c.assertFalse(QuickHudPanel.eligiblePlayer(stale), "Stale player is not eligible");
                c.assertValueEqual(QuickHudPanel.setEnabled(stale, false), 0, "setEnabled rejects stale");
                c.assertValueEqual(QuickHudPanel.toggleEnabled(stale), 0, "toggleEnabled rejects stale");
                c.assertValueEqual(QuickHudPanel.setCompact(stale, false), 0, "setCompact rejects stale");
                c.assertValueEqual(QuickHudPanel.setModule(stale, "coords", "off"), 0, "setModule rejects stale");
                c.assertValueEqual(QuickHudPanel.resetSettings(stale), 0, "resetSettings rejects stale");
                c.assertValueEqual(QuickHudPanel.openMenu(stale), 0, "openMenu rejects stale");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBeforeStale, "Stale mutators never save");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void unknownFutureFormatPreservedByteForByteFailClosed(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-fut", 2);
            ServerPlayer p = joined.player;

            CompoundTag future = new CompoundTag();
            future.putInt("format", 2);
            future.putString("future_flag", "keep_me");
            CompoundTag sub = new CompoundTag();
            sub.putBoolean("enabled", true);
            sub.putBoolean("coords", false);
            future.put("survival", sub);

            GameModes.state(p).put(QuickHudPanel.STATE_KEY, future.copy());
            long savesBefore = QuickHudPanel.saveCount;

            c.assertFalse(QuickHudPanel.writable(p), "format=2 is not writable");
            c.assertFalse(QuickHudPanel.settings(p).enabled(), "format=2 fails closed (disabled)");
            c.assertValueEqual(exec(joined, "hud on").code(), 0, "/hud on fails closed on format=2");
            c.assertValueEqual(exec(joined, "hud set coords off").code(), 0, "/hud set fails closed on format=2");
            c.assertValueEqual(exec(joined, "hud compact on").code(), 0, "/hud compact fails closed on format=2");
            c.assertValueEqual(exec(joined, "hud reset").code(), 0, "/hud reset fails closed on format=2");
            c.assertValueEqual(exec(joined, "hud menu").code(), 0, "/hud menu fails closed on format=2");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu never opened on format=2");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "format=2 never triggers save");
            c.assertTrue(future.equals(GameModes.state(p).get(QuickHudPanel.STATE_KEY)),
                "format=2 NBT preserved byte-for-byte");

            s.reconnect(joined, reconnected -> {
                c.assertTrue(future.equals(GameModes.state(reconnected.player).get(QuickHudPanel.STATE_KEY)),
                    "format=2 NBT preserved untouched across disk reload");
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void malformedNbtTypesPreservedUntouchedFailClosed(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-bad", 2);
            ServerPlayer p = joined.player;

            List<Tag> cases = new ArrayList<>();

            // 1. Unsupported format=0.
            CompoundTag oldFmt = new CompoundTag();
            oldFmt.putInt("format", 0);
            oldFmt.putBoolean("enabled", true);
            cases.add(oldFmt);

            // 2. Top-level invalid ByteTag (2).
            CompoundTag badTopByte = new CompoundTag();
            badTopByte.putInt("format", 1);
            badTopByte.put("enabled", ByteTag.valueOf((byte) 2));
            cases.add(badTopByte);

            // 3. Sub-compound invalid ByteTag (2).
            CompoundTag badSubByte = new CompoundTag();
            badSubByte.putInt("format", 1);
            CompoundTag sub2 = new CompoundTag();
            sub2.put("enabled", ByteTag.valueOf((byte) 2));
            badSubByte.put("survival", sub2);
            cases.add(badSubByte);

            // 4. Wrong tag type (enabled = IntTag).
            CompoundTag badInt = new CompoundTag();
            badInt.putInt("format", 1);
            badInt.put("enabled", IntTag.valueOf(1));
            cases.add(badInt);

            // 5. Wrong module tag type (survival.biome = StringTag).
            CompoundTag badMod = new CompoundTag();
            badMod.putInt("format", 1);
            CompoundTag subStr = new CompoundTag();
            subStr.put("biome", StringTag.valueOf("true"));
            badMod.put("survival", subStr);
            cases.add(badMod);

            // 6. Non-CompoundTag mode entry.
            CompoundTag badModeTag = new CompoundTag();
            badModeTag.putInt("format", 1);
            badModeTag.put("survival", StringTag.valueOf("bad"));
            cases.add(badModeTag);

            // 7. Non-CompoundTag root payload.
            cases.add(StringTag.valueOf("corrupt_payload"));

            for (int i = 0; i < cases.size(); i++) {
                Tag payload = cases.get(i);
                GameModes.state(p).put(QuickHudPanel.STATE_KEY, payload.copy());
                long savesBefore = QuickHudPanel.saveCount;

                c.assertFalse(QuickHudPanel.writable(p), "Case " + i + " not writable");
                c.assertFalse(QuickHudPanel.settings(p).enabled(), "Case " + i + " fails closed");
                c.assertValueEqual(exec(joined, "hud on").code(), 0, "Case " + i + " /hud on refused");
                c.assertValueEqual(exec(joined, "hud set biome off").code(), 0, "Case " + i + " /hud set refused");
                c.assertValueEqual(exec(joined, "hud reset").code(), 0, "Case " + i + " /hud reset refused");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "Case " + i + " /hud menu refused");
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Case " + i + " menu not opened");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Case " + i + " never saved");
                c.assertTrue(payload.equals(GameModes.state(p).get(QuickHudPanel.STATE_KEY)),
                    "Case " + i + " NBT preserved untouched");
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void overlayArbitrationMenuOpenAndWorldInspectYield(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-arb", 2);
            ServerPlayer p = joined.player;

            boolean prevAdvance = s.level.getGameRules().get(GameRules.ADVANCE_TIME);
            s.onClose(() -> s.level.getGameRules().set(GameRules.ADVANCE_TIME, prevAdvance, s.server));
            s.level.getGameRules().set(GameRules.ADVANCE_TIME, false, s.server);

            BlockPos targetPos = c.absolutePos(new BlockPos(2, 3, 4)).immutable();
            BlockState prevBlock = s.level.getBlockState(targetPos);
            s.onClose(() -> s.level.setBlock(targetPos, prevBlock,
                Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS));
            s.onClose(() -> GameModes.state(p).remove(WorldInspect.STATE_KEY));

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            drainOverlay(joined);

            // 1. Live HUD sends while screen is empty, pauses while a menu is open, then resumes after closing.
            s.afterRaw(1, () -> {
                List<String> first = drainOverlay(joined);
                c.assertTrue(first.stream().anyMatch(m -> m.contains("\u00B7")),
                    "Live HUD sends before opening menu: " + first);

                p.openMenu(new SimpleMenuProvider(
                    (sync, inv, who) -> ChestMenu.threeRows(sync, inv, new SimpleContainer(27)),
                    Component.literal("Arbitration Menu")));
                s.afterRaw(QuickHudPanel.REFRESH_INTERVAL_TICKS + 2, () -> {
                    List<String> duringMenu = drainOverlay(joined);
                    c.assertTrue(duringMenu.stream().noneMatch(m -> m.contains("\u00B7")),
                        "HUD pauses while another container menu is open: " + duringMenu);

                    p.closeContainer();
                    s.afterRaw(1, () -> {
                        List<String> resumed = drainOverlay(joined);
                        c.assertTrue(resumed.stream().anyMatch(m -> m.contains("\u00B7")),
                            "HUD resumes cleanly after closing menu: " + resumed);

                        // 2. Yield cleanly when WorldInspect is enabled and targeting a solid block.
                        s.level.setBlock(targetPos, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                        Vec3 eye = p.getEyePosition();
                        Vec3 center = Vec3.atCenterOf(targetPos);
                        double dx = center.x - eye.x;
                        double dy = center.y - eye.y;
                        double dz = center.z - eye.z;
                        double horiz = Math.sqrt(dx * dx + dz * dz);
                        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                        float pitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
                        p.setYRot(yaw);
                        p.setXRot(pitch);
                        p.yHeadRot = yaw;
                        p.setYBodyRot(yaw);
                        c.assertValueEqual(exec(joined, "inspect on").code(), 1, "WorldInspect ON");
                        c.assertTrue(WorldInspect.isEnabled(p) && WorldInspect.inspectTarget(p) != null,
                            "WorldInspect actively targets stone block");
                        drainOverlay(joined);

                        s.afterRaw(2, () -> {
                            List<String> yielded = drainOverlay(joined);
                            c.assertTrue(yielded.stream().noneMatch(m -> m.contains("XYZ ")),
                                "QuickHudPanel yields cleanly to active WorldInspect target: " + yielded);
                            s.succeed();
                        });
                    });
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void recognizedDimensionAllowedModeAndGameTypeAgreement(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p101", 2);
            ServerPlayer p = joined.player;

            // 1. isAllowedMode whitelist.
            c.assertTrue(QuickHudPanel.isAllowedMode(GameModes.Mode.SURVIVAL), "SURVIVAL allowed");
            c.assertTrue(QuickHudPanel.isAllowedMode(GameModes.Mode.HARDCORE), "HARDCORE allowed");
            c.assertTrue(QuickHudPanel.isAllowedMode(GameModes.Mode.CREATIVE), "CREATIVE allowed");
            c.assertFalse(QuickHudPanel.isAllowedMode(GameModes.Mode.HUB), "HUB disallowed");
            c.assertFalse(QuickHudPanel.isAllowedMode(GameModes.Mode.MINIGAMES), "MINIGAMES disallowed");
            c.assertFalse(QuickHudPanel.isAllowedMode(GameModes.Mode.ADVENTURE), "ADVENTURE disallowed");
            c.assertFalse(QuickHudPanel.isAllowedMode(null), "null mode disallowed");

            // 2. isRecognizedWorldForMode checks exact dimension binding.
            c.assertTrue(QuickHudPanel.isRecognizedWorldForMode(s.level, GameModes.Mode.SURVIVAL),
                "OVERWORLD recognized for SURVIVAL");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(s.level, GameModes.Mode.HARDCORE),
                "OVERWORLD rejected for HARDCORE");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(s.level, GameModes.Mode.CREATIVE),
                "OVERWORLD rejected for CREATIVE");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(s.level, GameModes.Mode.HUB),
                "OVERWORLD rejected for HUB");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(s.level, GameModes.Mode.MINIGAMES),
                "OVERWORLD rejected for MINIGAMES");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(s.level, GameModes.Mode.ADVENTURE),
                "OVERWORLD rejected for ADVENTURE");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(s.level, null), "null mode rejected");
            c.assertFalse(QuickHudPanel.isRecognizedWorldForMode(null, GameModes.Mode.SURVIVAL), "null level rejected");

            // 3. hasExactGameType enforces strict mode <-> GameType pairing.
            c.assertTrue(QuickHudPanel.hasExactGameType(p, GameModes.Mode.SURVIVAL), "SURVIVAL gt matches SURVIVAL");
            c.assertTrue(QuickHudPanel.hasExactGameType(p, GameModes.Mode.HARDCORE), "SURVIVAL gt matches HARDCORE");
            c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.CREATIVE), "SURVIVAL gt rejects CREATIVE");
            c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.HUB), "SURVIVAL gt rejects HUB");
            c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.MINIGAMES), "SURVIVAL gt rejects MINIGAMES");
            c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.ADVENTURE), "SURVIVAL gt rejects ADVENTURE");
            c.assertFalse(QuickHudPanel.hasExactGameType(p, null), "null mode rejected");
            c.assertFalse(QuickHudPanel.hasExactGameType(null, GameModes.Mode.SURVIVAL), "null player rejected");

            try {
                p.setGameMode(GameType.CREATIVE);
                c.assertTrue(QuickHudPanel.hasExactGameType(p, GameModes.Mode.CREATIVE),
                    "CREATIVE gt matches CREATIVE");
                c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.SURVIVAL),
                    "CREATIVE gt rejects SURVIVAL");
                c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.HARDCORE),
                    "CREATIVE gt rejects HARDCORE");

                p.setGameMode(GameType.ADVENTURE);
                c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.SURVIVAL),
                    "ADVENTURE gt rejects SURVIVAL");
                c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.HARDCORE),
                    "ADVENTURE gt rejects HARDCORE");
                c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.CREATIVE),
                    "ADVENTURE gt rejects CREATIVE");

                p.setGameMode(GameType.SPECTATOR);
                c.assertFalse(QuickHudPanel.hasExactGameType(p, GameModes.Mode.SURVIVAL),
                    "SPECTATOR gt rejects SURVIVAL");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // 4. HUB mode + GameType.SURVIVAL refused with zero NBT written and zero saves.
            String prevActive = GameModes.state(p).getStringOr("active", GameModes.Mode.SURVIVAL.name());
            long savesBefore = QuickHudPanel.saveCount;
            try {
                GameModes.state(p).putString("active", GameModes.Mode.HUB.name());
                c.assertFalse(QuickHudPanel.eligiblePlayer(p), "HUB mode + SURVIVAL gt is ineligible");
                c.assertTrue(QuickHudPanel.renderHudLine(p, new QuickHudPanel.Settings(
                    true, false, true, true, true, true, true)).isEmpty(), "HUB mode suppresses renderHudLine");
                c.assertValueEqual(exec(joined, "hud on").code(), 0, "HUB rejects /hud on");
                c.assertValueEqual(exec(joined, "hud all").code(), 0, "HUB rejects /hud all");
                c.assertValueEqual(exec(joined, "hud preset compact").code(), 0, "HUB rejects /hud preset compact");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "HUB rejects /hud menu");
                c.assertFalse(GameModes.state(p).contains(QuickHudPanel.STATE_KEY),
                    "HUB refusal writes zero NBT");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "HUB refusal triggers zero saves");
            } finally {
                GameModes.state(p).putString("active", prevActive);
            }

            // 5. SURVIVAL mode + GameType.CREATIVE refused with zero NBT written and zero saves.
            try {
                p.setGameMode(GameType.CREATIVE);
                c.assertFalse(QuickHudPanel.eligiblePlayer(p), "SURVIVAL mode + CREATIVE gt is ineligible");
                c.assertTrue(QuickHudPanel.renderHudLine(p, new QuickHudPanel.Settings(
                    true, false, true, true, true, true, true)).isEmpty(), "Mismatched CREATIVE suppresses render");
                c.assertValueEqual(exec(joined, "hud on").code(), 0, "SURVIVAL+CREATIVE rejects /hud on");
                c.assertValueEqual(exec(joined, "hud all").code(), 0, "SURVIVAL+CREATIVE rejects /hud all");
                c.assertValueEqual(exec(joined, "hud preset full").code(), 0, "SURVIVAL+CREATIVE rejects /hud preset");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "SURVIVAL+CREATIVE rejects /hud menu");
                c.assertFalse(GameModes.state(p).contains(QuickHudPanel.STATE_KEY),
                    "SURVIVAL+CREATIVE refusal writes zero NBT");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore,
                    "SURVIVAL+CREATIVE refusal triggers zero saves");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void overflowSafeLongTimerWindows(GameTestHelper c) {
        run(c, s -> {
            // isWithinWindow: normal & exact boundary.
            c.assertTrue(QuickHudPanel.isWithinWindow(10L, 5L, 10L), "10 in [5, 15)");
            c.assertTrue(QuickHudPanel.isWithinWindow(14L, 5L, 10L), "14 in [5, 15)");
            c.assertFalse(QuickHudPanel.isWithinWindow(15L, 5L, 10L), "Exact boundary now-start==duration is outside");
            c.assertTrue(QuickHudPanel.isWithinWindow(5L, 5L, 1L), "Start tick itself is inside duration=1");

            // isWithinWindow: Long.MAX_VALUE edge cases (no signed overflow).
            c.assertTrue(QuickHudPanel.isWithinWindow(Long.MAX_VALUE, Long.MAX_VALUE - 5L, 10L),
                "Long.MAX_VALUE within window of duration 10");
            c.assertFalse(QuickHudPanel.isWithinWindow(Long.MAX_VALUE, Long.MAX_VALUE - 5L, 5L),
                "Long.MAX_VALUE exact boundary now-start==5");
            c.assertTrue(QuickHudPanel.isWithinWindow(Long.MAX_VALUE, Long.MAX_VALUE, 1L),
                "Long.MAX_VALUE start==now inside duration 1");
            c.assertTrue(QuickHudPanel.isWithinWindow(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE),
                "Long.MAX_VALUE start==now inside Long.MAX_VALUE duration");

            // isWithinWindow: wrapped/future start > now.
            c.assertFalse(QuickHudPanel.isWithinWindow(10L, 15L, 10L), "Future start rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(Long.MAX_VALUE - 5L, Long.MAX_VALUE, 10L),
                "Future Long.MAX_VALUE start rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(0L, Long.MAX_VALUE, 10L), "Wrapped clock rejected");

            // isWithinWindow: negative now/start.
            c.assertFalse(QuickHudPanel.isWithinWindow(-1L, 0L, 10L), "Negative now rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(10L, -1L, 20L), "Negative start rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(-5L, -10L, 10L), "Both negative rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(Long.MIN_VALUE, 0L, 10L), "Long.MIN_VALUE now rejected");

            // isWithinWindow: duration <= 0.
            c.assertFalse(QuickHudPanel.isWithinWindow(10L, 5L, 0L), "duration 0 rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(10L, 5L, -5L), "Negative duration rejected");
            c.assertFalse(QuickHudPanel.isWithinWindow(Long.MAX_VALUE, Long.MAX_VALUE - 1L, Long.MIN_VALUE),
                "Long.MIN_VALUE duration rejected");

            // shouldRefreshSteady: normal & exact boundary.
            c.assertFalse(QuickHudPanel.shouldRefreshSteady(24L, 0L, 25L), "24 ticks elapsed does not refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(25L, 0L, 25L), "Exact boundary 25 ticks refreshes");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(100L, 0L, 25L), "100 ticks elapsed refreshes");

            // shouldRefreshSteady: Long.MAX_VALUE edge cases.
            c.assertFalse(QuickHudPanel.shouldRefreshSteady(Long.MAX_VALUE, Long.MAX_VALUE - 5L, 10L),
                "Long.MAX_VALUE elapsed 5 < 10 does not refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(Long.MAX_VALUE, Long.MAX_VALUE - 5L, 5L),
                "Long.MAX_VALUE elapsed 5 == 5 refreshes");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(Long.MAX_VALUE, 0L, Long.MAX_VALUE),
                "Long.MAX_VALUE elapsed == interval refreshes");

            // shouldRefreshSteady: wrapped/future, negative, and interval <= 0 force refresh safely.
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(5L, 10L, 25L), "Future lastSentTick forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(Long.MAX_VALUE - 5L, Long.MAX_VALUE, 25L),
                "Wrapped Long.MAX_VALUE lastSentTick forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(-1L, 0L, 25L), "Negative now forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(10L, -1L, 25L), "Negative lastSentTick forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(-5L, -10L, 25L), "Both negative forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(10L, 10L, 0L), "interval 0 forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(10L, 10L, -1L), "Negative interval forces refresh");
            c.assertTrue(QuickHudPanel.shouldRefreshSteady(Long.MAX_VALUE, Long.MAX_VALUE - 1L, Long.MIN_VALUE),
                "Long.MIN_VALUE interval forces refresh");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void staleActionBarClearingOnIneligibilityDisableAndSpectator(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p201", 2);
            ServerPlayer p = joined.player;

            // A. Switching to ADVENTURE clears stale action-bar overlay with empty string.
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            joined.drain();
            QuickHudPanel.tick(s.server);
            List<String> sent = drainOverlay(joined);
            c.assertValueEqual(sent.size(), 1, "Initial HUD line sent");
            c.assertTrue(!sent.get(0).isEmpty(), "Initial HUD line non-empty");
            c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 1, "Runtime state active");
            try {
                p.setGameMode(GameType.ADVENTURE);
                joined.drain();
                QuickHudPanel.tick(s.server);
                List<String> cleared = drainOverlay(joined);
                c.assertValueEqual(cleared.size(), 1, "ADVENTURE transition sends clearing overlay: " + cleared);
                c.assertValueEqual(cleared.get(0), "", "ADVENTURE clearing overlay is empty string");
                c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 0, "Runtime state cleared on ADVENTURE");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // B. Externally corrupted (!writable) NBT clears stale overlay on tick.
            joined.drain();
            QuickHudPanel.tick(s.server);
            c.assertValueEqual(drainOverlay(joined).size(), 1, "HUD line sent again in SURVIVAL");
            Tag validBackup = GameModes.state(p).get(QuickHudPanel.STATE_KEY).copy();
            try {
                CompoundTag future = new CompoundTag();
                future.putInt("format", 2);
                GameModes.state(p).put(QuickHudPanel.STATE_KEY, future);
                joined.drain();
                QuickHudPanel.tick(s.server);
                List<String> cleared = drainOverlay(joined);
                c.assertValueEqual(cleared.size(), 1, "Unwritable NBT sends clearing overlay: " + cleared);
                c.assertValueEqual(cleared.get(0), "", "Unwritable clearing overlay is empty string");
                c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 0, "Runtime state cleared on unwritable NBT");
            } finally {
                GameModes.state(p).put(QuickHudPanel.STATE_KEY, validBackup);
            }

            // C. Flipping enabled=0b directly in NBT clears stale overlay on tick.
            joined.drain();
            QuickHudPanel.tick(s.server);
            c.assertValueEqual(drainOverlay(joined).size(), 1, "HUD line sent before external disable");
            CompoundTag copy = GameModes.state(p).getCompoundOrEmpty(QuickHudPanel.STATE_KEY).copy();
            CompoundTag sub = copy.getCompoundOrEmpty("survival").copy();
            sub.putBoolean("enabled", false);
            copy.put("survival", sub);
            GameModes.state(p).put(QuickHudPanel.STATE_KEY, copy);
            joined.drain();
            QuickHudPanel.tick(s.server);
            List<String> disabledClear = drainOverlay(joined);
            c.assertValueEqual(disabledClear.size(), 1, "External enabled=0b sends clearing overlay");
            c.assertValueEqual(disabledClear.get(0), "", "External disable clearing overlay is empty string");
            c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 0, "Runtime state cleared on external disable");

            // D. Switching to SPECTATOR clears runtime state while sending ZERO packets.
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "Re-enable HUD before spectator check");
            joined.drain();
            QuickHudPanel.tick(s.server);
            c.assertValueEqual(drainOverlay(joined).size(), 1, "HUD line sent before spectator");
            c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 1, "Runtime state active before spectator");
            try {
                p.setGameMode(GameType.SPECTATOR);
                joined.drain();
                QuickHudPanel.tick(s.server);
                CommandResult specPackets = drainPackets(joined);
                c.assertTrue(specPackets.chat().isEmpty()
                    && specPackets.overlay().isEmpty()
                    && specPackets.sounds().isEmpty(),
                    "SPECTATOR receives ZERO packets on tick cleanup");
                c.assertValueEqual(QuickHudPanel.runtimeStateCount(), 0,
                    "SPECTATOR runtime state cleared on tick");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void tightenedWritableRejectsDeadTopLevelDisallowedAndWrongCaseModes(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p203", 2);
            ServerPlayer p = joined.player;

            List<CompoundTag> rejected = new ArrayList<>();

            // 1. Dead top-level valid ByteTag {format: 1, enabled: 1b}.
            CompoundTag deadTop = new CompoundTag();
            deadTop.putInt("format", 1);
            deadTop.put("enabled", ByteTag.valueOf((byte) 1));
            rejected.add(deadTop);

            // 2. Disallowed mode keys (hub, minigames, adventure).
            for (String disallowed : List.of("hub", "minigames", "adventure")) {
                CompoundTag bad = new CompoundTag();
                bad.putInt("format", 1);
                CompoundTag sub = new CompoundTag();
                sub.put("enabled", ByteTag.valueOf((byte) 1));
                bad.put(disallowed, sub);
                rejected.add(bad);
            }

            // 3. Wrong-case mode keys (SURVIVAL, Hardcore, CREATIVE).
            for (String wrongCase : List.of("SURVIVAL", "Hardcore", "CREATIVE")) {
                CompoundTag bad = new CompoundTag();
                bad.putInt("format", 1);
                CompoundTag sub = new CompoundTag();
                sub.put("enabled", ByteTag.valueOf((byte) 1));
                bad.put(wrongCase, sub);
                rejected.add(bad);
            }

            for (int i = 0; i < rejected.size(); i++) {
                CompoundTag payload = rejected.get(i);
                GameModes.state(p).put(QuickHudPanel.STATE_KEY, payload.copy());
                long savesBefore = QuickHudPanel.saveCount;

                c.assertFalse(QuickHudPanel.writable(p), "Case " + i + " must be unwritable: " + payload);
                c.assertFalse(QuickHudPanel.settings(p).enabled(), "Case " + i + " fails closed");
                c.assertValueEqual(exec(joined, "hud on").code(), 0, "Case " + i + " /hud on refused");
                c.assertValueEqual(exec(joined, "hud all").code(), 0, "Case " + i + " /hud all refused");
                c.assertValueEqual(exec(joined, "hud preset compact").code(), 0, "Case " + i + " /hud preset refused");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "Case " + i + " /hud menu refused");
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Case " + i + " menu not opened");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Case " + i + " never saved");
                c.assertTrue(payload.equals(GameModes.state(p).get(QuickHudPanel.STATE_KEY)),
                    "Case " + i + " NBT preserved byte-for-byte");
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void sleepingPlayerGuardBlocksCommandsAndInvalidatesOpenMenu(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p204", 2);
            ServerPlayer p = joined.player;

            BlockPos headPos = c.absolutePos(new BlockPos(4, 2, 5)).immutable();
            BlockPos footPos = c.absolutePos(new BlockPos(4, 2, 6)).immutable();
            BlockState prevHead = s.level.getBlockState(headPos);
            BlockState prevFoot = s.level.getBlockState(footPos);
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

            try {
                s.level.setBlock(headPos, Blocks.BED.red().defaultBlockState()
                    .setValue(BedBlock.FACING, Direction.NORTH)
                    .setValue(BedBlock.PART, BedPart.HEAD), flags);
                s.level.setBlock(footPos, Blocks.BED.red().defaultBlockState()
                    .setValue(BedBlock.FACING, Direction.NORTH)
                    .setValue(BedBlock.PART, BedPart.FOOT), flags);

                // A. /hud and /hud menu refused while sleeping.
                c.assertTrue(p.startSleeping(footPos) && p.isSleeping(), "Player starts sleeping in real bed");
                long savesBefore = QuickHudPanel.saveCount;
                var r1 = exec(joined, "hud");
                var r2 = exec(joined, "hud menu");
                c.assertValueEqual(r1.code(), 0, "/hud refused while sleeping");
                c.assertValueEqual(r2.code(), 0, "/hud menu refused while sleeping");
                c.assertTrue(r1.chatJoined().toLowerCase(java.util.Locale.ROOT).contains("sleeping"),
                    "Refusal explains sleeping guard: " + r1.chatJoined());
                c.assertTrue(p.containerMenu == p.inventoryMenu, "No menu opened while sleeping");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Sleeping refusal triggers zero saves");
                p.stopSleeping();
                c.assertFalse(p.isSleeping(), "Player stopped sleeping");

                // B. Open menu first, then start sleeping -> stillValid is false and clicked closes menu.
                c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Menu opens while awake");
                c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Handler open");
                QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
                QuickHudPanel.Settings before = QuickHudPanel.settings(p);

                c.assertTrue(p.startSleeping(footPos) && p.isSleeping(), "Player falls asleep with menu open");
                c.assertFalse(menu.stillValid(p), "Handler.stillValid returns false while sleeping");
                menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == p.inventoryMenu, "clicked closes menu when owner is sleeping");
                c.assertValueEqual(QuickHudPanel.settings(p), before, "Sleeping click never mutates settings");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Sleeping click never saves");
            } finally {
                if (p.isSleeping()) {
                    p.stopSleeping();
                }
                if (p.containerMenu != p.inventoryMenu) {
                    p.closeContainer();
                }
                s.level.setBlock(footPos, prevFoot, flags);
                s.level.setBlock(headPos, prevHead, flags);
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void enableAllCommandParityAndIdempotence(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p205", 2);
            ServerPlayer p = joined.player;

            c.assertValueEqual(exec(joined, "hud set biome off").code(), 1, "biome off");
            c.assertValueEqual(exec(joined, "hud set compass off").code(), 1, "compass off");
            c.assertValueEqual(exec(joined, "hud set armor off").code(), 1, "armor off");
            c.assertValueEqual(exec(joined, "hud compact on").code(), 1, "compact on");
            c.assertFalse(QuickHudPanel.settings(p).enabled(), "HUD still OFF before /hud all");

            long savesBefore = QuickHudPanel.saveCount;
            var all1 = exec(joined, "hud all");
            c.assertValueEqual(all1.code(), 1, "/hud all succeeds");
            var cfg = QuickHudPanel.settings(p);
            c.assertTrue(cfg.enabled() && cfg.compact()
                && cfg.coords() && cfg.biome() && cfg.clock() && cfg.compass() && cfg.armor(),
                "/hud all enables HUD + all 5 modules while preserving compact: " + cfg);
            c.assertValueEqual(QuickHudPanel.saveCount, savesBefore + 1L, "/hud all saves exactly once");
            c.assertValueEqual(all1.sounds().size(), 1, "/hud all plays 1 private toggle sound");
            c.assertTrue(all1.sounds().get(0).getSound().equals(SoundEvents.UI_BUTTON_CLICK),
                "/hud all uses UI_BUTTON_CLICK");

            // Idempotent repeat skips save and sound.
            var all2 = exec(joined, "hud all");
            c.assertValueEqual(all2.code(), 1, "Repeated /hud all succeeds");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBefore + 1L, "Repeated /hud all skips save");
            c.assertTrue(all2.sounds().isEmpty(), "Repeated /hud all plays zero sound");
            c.assertValueEqual(QuickHudPanel.settings(p), cfg, "Repeated /hud all preserves exact settings");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void immediateShortYieldReclaimWorldInspectResumeAndConcertStageYield(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p206", 2);
            ServerPlayer p = joined.player;

            boolean prevAdvance = s.level.getGameRules().get(GameRules.ADVANCE_TIME);
            s.onClose(() -> s.level.getGameRules().set(GameRules.ADVANCE_TIME, prevAdvance, s.server));
            s.level.getGameRules().set(GameRules.ADVANCE_TIME, false, s.server);

            BlockPos targetPos = c.absolutePos(new BlockPos(2, 3, 4)).immutable();
            BlockState prevBlock = s.level.getBlockState(targetPos);
            s.onClose(() -> s.level.setBlock(targetPos, prevBlock,
                Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS));
            s.onClose(() -> GameModes.state(p).remove(WorldInspect.STATE_KEY));
            s.onClose(() -> ConcertStage.leave(p));

            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON");
            drainOverlay(joined);

            // 1. Short yield (10 < REFRESH_INTERVAL_TICKS=25): suppressed through +9, resumes IMMEDIATELY at +10.
            s.afterRaw(1, () -> {
                c.assertValueEqual(drainOverlay(joined).size(), 1, "Initial HUD overlay sent");
                long yieldStart = QuickHudPanel.currentClock(s.server);
                QuickHudPanel.yieldHud(p, 10);
                p.setYRot(90f);

                // afterRaw(10) runs before END_SERVER_TICK of yieldStart+10, so drain sees through yieldStart+9.
                s.afterRaw(10, () -> {
                    long elapsedBefore = QuickHudPanel.currentClock(s.server) - yieldStart;
                    c.assertValueEqual(elapsedBefore, 10L, "Clock reached yieldStart+10 before END_SERVER_TICK");
                    c.assertTrue(drainOverlay(joined).isEmpty(),
                        "Short yield suppresses HUD through tick +9");

                    // afterRaw(1) sees END_SERVER_TICK of yieldStart+10 (immediate reclaim!).
                    s.afterRaw(1, () -> {
                        List<String> resumed = drainOverlay(joined);
                        c.assertValueEqual(resumed.size(), 1,
                            "HUD immediately resumes on tick +10 (no 15-tick wait): " + resumed);
                        c.assertTrue(resumed.get(0).contains("W"),
                            "Resumed line reflects updated facing W: " + resumed.get(0));

                        // 2. WorldInspect yield + /inspect off + wait YIELD_TICKS -> HUD resumes cleanly.
                        s.level.setBlock(targetPos, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                        Vec3 eye = p.getEyePosition();
                        Vec3 center = Vec3.atCenterOf(targetPos);
                        double dx = center.x - eye.x;
                        double dy = center.y - eye.y;
                        double dz = center.z - eye.z;
                        double horiz = Math.sqrt(dx * dx + dz * dz);
                        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                        float pitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
                        p.setYRot(yaw);
                        p.setXRot(pitch);
                        p.yHeadRot = yaw;
                        p.setYBodyRot(yaw);
                        c.assertValueEqual(exec(joined, "inspect on").code(), 1, "WorldInspect ON");
                        c.assertTrue(WorldInspect.isEnabled(p) && WorldInspect.inspectTarget(p) != null,
                            "WorldInspect actively targets stone block");
                        drainOverlay(joined);

                        // Wait a full WorldInspect poll cycle (5 ticks) so at least one % 5 poll tick fires while active.
                        s.afterRaw(WorldInspect.HUD_INTERVAL_TICKS, () -> {
                            List<String> inspectYielded = drainOverlay(joined);
                            c.assertTrue(inspectYielded.stream().noneMatch(m -> m.contains("XYZ ")),
                                "HUD suppressed while WorldInspect is active: " + inspectYielded);
                            c.assertValueEqual(exec(joined, "inspect off").code(), 1, "WorldInspect OFF");
                            drainOverlay(joined);
                            long inspectOffTick = QuickHudPanel.currentClock(s.server);

                            s.awaitRaw("HUD resume after WorldInspect off", QuickHudPanel.YIELD_TICKS + 10, () -> {
                                List<String> overlays = drainOverlay(joined);
                                boolean hasHud = overlays.stream().anyMatch(m -> m.contains("XYZ "));
                                if (hasHud) {
                                    long waited = QuickHudPanel.currentClock(s.server) - inspectOffTick;
                                    c.assertTrue(waited >= QuickHudPanel.YIELD_TICKS - WorldInspect.HUD_INTERVAL_TICKS,
                                        "HUD waited for inspect yield before resuming: waited=" + waited);
                                }
                                return hasHud;
                            }, () -> {
                                // 3. ConcertStage yield: suppressed while active, resumes after leave + YIELD_TICKS.
                                c.assertTrue(BannerConcert.read(p) != null
                                    && BannerConcert.read(p).song() == BannerConcert.Song.FREE,
                                    "BannerConcert is FREE for ConcertStage.start");
                                ConcertStage stage = new ConcertStage(p, List.of(StarLoom.Chart.KITE)) {
                                    @Override void linked(ServerPlayer who) {}
                                    @Override boolean playback(ServerPlayer who, int now) { return true; }
                                };
                                ConcertStage.start(p, stage, "QuickHUD Yield Test");
                                c.assertTrue(ConcertStage.current(p) == stage, "ConcertStage became active");
                                p.setYRot(-90f);
                                drainOverlay(joined);

                                s.afterRaw(3, () -> {
                                    List<String> concertYielded = drainOverlay(joined);
                                    c.assertTrue(concertYielded.stream().noneMatch(m -> m.contains("XYZ ")),
                                        "HUD suppressed while ConcertStage is active: " + concertYielded);

                                    ConcertStage.leave(p);
                                    c.assertTrue(ConcertStage.current(p) == null, "ConcertStage left cleanly");
                                    drainOverlay(joined);

                                    s.awaitRaw("HUD resume after ConcertStage leave",
                                        QuickHudPanel.YIELD_TICKS + 10,
                                        () -> drainOverlay(joined).stream()
                                            .anyMatch(m -> m.contains("XYZ ") && m.contains("E")),
                                        s::succeed);
                                });
                            });
                        });
                    });
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void saveCountResetAndCleanCompactTruncation(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-p302", 2);

            // [P3-02] saveCount tracks saves as long and resets cleanly to 0L.
            c.assertValueEqual(QuickHudPanel.saveCount, 0L, "saveCount starts at 0L");
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD ON increments saveCount");
            c.assertValueEqual(QuickHudPanel.saveCount, 1L, "saveCount incremented to 1L");
            QuickHudPanel.resetRuntimeState();
            c.assertValueEqual(QuickHudPanel.saveCount, 0L, "resetRuntimeState resets saveCount to 0L");

            // [P3-03] capCompactLine trims trailing separators/whitespace without splitting surrogate pairs.
            String sample = "12345,64,-12345 \u00B7 Cherry Grove \u00B7 12:30 \u00B7 SW \u00B7 A100%";
            String capped = QuickHudPanel.capCompactLine(sample, 45);
            c.assertTrue(capped.codePointCount(0, capped.length()) <= 45,
                "capCompactLine <= 45 code points: " + capped);
            c.assertFalse(capped.isEmpty(), "capCompactLine non-empty");
            int lastCp = capped.codePointBefore(capped.length());
            c.assertTrue(lastCp != '\u00B7' && !Character.isWhitespace(lastCp),
                "capCompactLine does not end with · or whitespace: '" + capped + "'");
            c.assertTrue(validUtf16(capped) && !hasForbiddenChars(capped),
                "capCompactLine is valid UTF-16 and sanitized");

            // Cut directly inside trailing separator / whitespace / surrogate pairs.
            String withEmoji = "12345,64,-12345 \u00B7 Cherry \u00B7 \uD83D\uDEE1\uD83D\uDEE1\uD83D\uDEE1";
            for (int limit : new int[] {16, 17, 18, 25, 26, 27, 28, 29, 30}) {
                String cut = QuickHudPanel.capCompactLine(withEmoji, limit);
                c.assertTrue(cut.codePointCount(0, cut.length()) <= limit, "limit=" + limit);
                c.assertTrue(validUtf16(cut), "valid UTF-16 at limit=" + limit);
                if (!cut.isEmpty()) {
                    int endCp = cut.codePointBefore(cut.length());
                    c.assertTrue(endCp != '\u00B7' && !Character.isWhitespace(endCp),
                        "No trailing ·/space at limit=" + limit + ": '" + cut + "'");
                }
            }
            c.assertValueEqual(QuickHudPanel.capCompactLine("   \u00B7 \u00B7   ", 45), "",
                "Separator-only compact line trims to empty");
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void presetsPrivateSoundCueAndMultiPlayerIsolationWithReconnect(GameTestHelper c) {
        run(c, s -> {
            var p1Join = s.joinSurvivor("hud-u1", 2);
            var p2Join = s.joinSurvivor("hud-u2", 3);
            ServerPlayer p1 = p1Join.player;
            ServerPlayer p2 = p2Join.player;

            boolean prevAdvance = s.level.getGameRules().get(GameRules.ADVANCE_TIME);
            s.onClose(() -> s.level.getGameRules().set(GameRules.ADVANCE_TIME, prevAdvance, s.server));
            s.level.getGameRules().set(GameRules.ADVANCE_TIME, false, s.server);

            p2.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE));

            // 1. /hud preset compact sends private positive sound to p1 ONLY.
            long saves = QuickHudPanel.saveCount;
            p2Join.drain();
            var rCompact = exec(p1Join, "hud preset compact");
            c.assertValueEqual(rCompact.code(), 1, "/hud preset compact succeeds");
            c.assertValueEqual(QuickHudPanel.settings(p1),
                new QuickHudPanel.Settings(true, true, true, true, true, true, true),
                "compact preset sets exact settings");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 1L, "compact preset saves once");
            c.assertValueEqual(rCompact.sounds().size(), 1, "p1 receives 1 sound packet on compact preset");
            c.assertTrue(rCompact.sounds().get(0).getSound().equals(SoundEvents.UI_BUTTON_CLICK)
                && rCompact.sounds().get(0).getSource() == SoundSource.PLAYERS
                && rCompact.sounds().get(0).getPitch() > 1.0F,
                "p1 sound is positive UI_BUTTON_CLICK");
            c.assertTrue(drainSounds(p2Join).isEmpty(), "Nearby p2 receives ZERO sound packets");

            // 2. /hud preset full sends private positive sound to p1 ONLY.
            p2Join.drain();
            var rFull = exec(p1Join, "hud preset full");
            c.assertValueEqual(rFull.code(), 1, "/hud preset full succeeds");
            c.assertValueEqual(QuickHudPanel.settings(p1),
                new QuickHudPanel.Settings(true, false, true, true, true, true, true),
                "full preset sets exact settings");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 2L, "full preset saves once");
            c.assertValueEqual(rFull.sounds().size(), 1, "p1 receives 1 sound packet on full preset");
            c.assertTrue(drainSounds(p2Join).isEmpty(), "Nearby p2 receives ZERO sound packets on full");

            // 3. /hud preset minimal sends private positive sound to p1 ONLY.
            p2Join.drain();
            var rMin = exec(p1Join, "hud preset minimal");
            c.assertValueEqual(rMin.code(), 1, "/hud preset minimal succeeds");
            QuickHudPanel.Settings minimal = new QuickHudPanel.Settings(true, true, true, false, true, false, false);
            c.assertValueEqual(QuickHudPanel.settings(p1), minimal, "minimal preset sets exact settings");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 3L, "minimal preset saves once");
            c.assertValueEqual(rMin.sounds().size(), 1, "p1 receives 1 sound packet on minimal preset");
            c.assertTrue(drainSounds(p2Join).isEmpty(), "Nearby p2 receives ZERO sound packets on minimal");

            // 4. Repeat /hud preset minimal is idempotent (no save, no sound).
            p2Join.drain();
            var rMinRepeat = exec(p1Join, "hud preset minimal");
            c.assertValueEqual(rMinRepeat.code(), 1, "Repeated /hud preset minimal succeeds");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 3L, "Repeated minimal skips save");
            c.assertTrue(rMinRepeat.sounds().isEmpty(), "Idempotent preset emits ZERO sound");
            c.assertTrue(drainSounds(p2Join).isEmpty(), "p2 receives ZERO sound on idempotent preset");

            // 5. Invalid preset refused with zero save and zero sound.
            var rBogus = exec(p1Join, "hud preset bogus");
            c.assertValueEqual(rBogus.code(), 0, "Invalid preset refused");
            c.assertValueEqual(QuickHudPanel.settings(p1), minimal, "Invalid preset keeps settings");
            c.assertValueEqual(QuickHudPanel.saveCount, saves + 3L, "Invalid preset skips save");
            c.assertTrue(rBogus.sounds().isEmpty(), "Invalid preset emits ZERO sound");

            // 6. Negative-pitch sound on /hud off is private to p1 only.
            p2Join.drain();
            var rOff = exec(p1Join, "hud off");
            c.assertValueEqual(rOff.code(), 1, "/hud off succeeds");
            c.assertValueEqual(rOff.sounds().size(), 1, "p1 receives 1 sound on /hud off");
            c.assertTrue(rOff.sounds().get(0).getSound().equals(SoundEvents.UI_BUTTON_CLICK)
                && rOff.sounds().get(0).getPitch() < 1.0F,
                "p1 /hud off plays lower-pitch UI_BUTTON_CLICK");
            c.assertTrue(drainSounds(p2Join).isEmpty(), "Nearby p2 receives ZERO sound on p1 /hud off");

            // 7. Restore p1=minimal, set p2=full -> independent HUD lines per player!
            c.assertValueEqual(exec(p1Join, "hud preset minimal").code(), 1, "p1 back to minimal");
            c.assertValueEqual(exec(p2Join, "hud preset full").code(), 1, "p2 set to full");
            QuickHudPanel.Settings full = new QuickHudPanel.Settings(true, false, true, true, true, true, true);
            p1Join.drain();
            p2Join.drain();
            QuickHudPanel.tick(s.server);
            List<String> o1 = drainOverlay(p1Join);
            List<String> o2 = drainOverlay(p2Join);
            c.assertValueEqual(o1.size(), 1, "p1 receives 1 HUD line: " + o1);
            c.assertValueEqual(o2.size(), 1, "p2 receives 1 HUD line: " + o2);
            c.assertTrue(!o1.get(0).contains("XYZ ") && !o1.get(0).contains("Armor ")
                && o1.get(0).codePointCount(0, o1.get(0).length()) <= QuickHudPanel.MAX_COMPACT_CODE_POINTS,
                "p1 receives compact minimal HUD line: " + o1.get(0));
            c.assertTrue(o2.get(0).contains("XYZ ") && o2.get(0).contains("Armor 100%"),
                "p2 receives full HUD line with XYZ & Armor 100%: " + o2.get(0));

            // 8. Both players survive disconnect/reconnect independently.
            s.reconnect(p1Join, p1Back -> {
                c.assertValueEqual(QuickHudPanel.settings(p1Back.player), minimal,
                    "p1 minimal preset survived reconnect");
                c.assertValueEqual(QuickHudPanel.settings(p2), full,
                    "p2 unaffected by p1 reconnect");
                s.reconnect(p2Join, p2Back -> {
                    c.assertValueEqual(QuickHudPanel.settings(p2Back.player), full,
                        "p2 full preset survived reconnect");
                    c.assertValueEqual(QuickHudPanel.settings(p1Back.player), minimal,
                        "p1 still minimal after p2 reconnect");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void codexWrongTypeActiveTagAndClosedConnectionGuards(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-cdx1", 2);
            ServerPlayer p = joined.player;

            // Codex Alert #1: wrong-type "active" tag (IntTag / ByteTag) fails closed with zero writes/saves.
            CompoundTag state = GameModes.state(p);
            boolean hadActive = state.contains("active");
            Tag origActive = hadActive ? state.get("active").copy() : null;
            Runnable restoreActive = () -> {
                CompoundTag st = GameModes.state(p);
                if (hadActive && origActive != null) {
                    st.put("active", origActive.copy());
                } else {
                    st.remove("active");
                }
            };
            s.onClose(restoreActive);

            QuickHudPanel.Settings enabledCfg = new QuickHudPanel.Settings(
                true, false, true, true, true, true, true);
            long savesBefore = QuickHudPanel.saveCount;
            try {
                for (Tag badActive : List.of(IntTag.valueOf(1), ByteTag.valueOf((byte) 1))) {
                    GameModes.state(p).put("active", badActive.copy());
                    c.assertTrue(QuickHudPanel.safeMode(p) == null,
                        "safeMode returns null for wrong-type active tag: " + badActive);
                    c.assertFalse(QuickHudPanel.eligiblePlayer(p),
                        "eligiblePlayer returns false for wrong-type active tag: " + badActive);
                    c.assertValueEqual(QuickHudPanel.renderHudLine(p, enabledCfg), "",
                        "renderHudLine returns empty for wrong-type active tag: " + badActive);
                    c.assertValueEqual(exec(joined, "hud on").code(), 0,
                        "/hud on fails closed for " + badActive);
                    c.assertValueEqual(exec(joined, "hud menu").code(), 0,
                        "/hud menu fails closed for " + badActive);
                    c.assertValueEqual(exec(joined, "hud all").code(), 0,
                        "/hud all fails closed for " + badActive);
                    c.assertValueEqual(exec(joined, "hud preset compact").code(), 0,
                        "/hud preset compact fails closed for " + badActive);
                    c.assertTrue(p.containerMenu == p.inventoryMenu,
                        "Menu never opened for wrong-type active tag: " + badActive);
                    c.assertFalse(GameModes.state(p).contains(QuickHudPanel.STATE_KEY),
                        "Zero HUD NBT written for wrong-type active tag: " + badActive);
                    c.assertTrue(badActive.equals(GameModes.state(p).get("active")),
                        "Wrong-type active tag preserved untouched: " + badActive);
                    c.assertValueEqual(QuickHudPanel.saveCount, savesBefore,
                        "Zero saveCount increments for wrong-type active tag: " + badActive);
                }
            } finally {
                restoreActive.run();
            }

            // Codex Alert #2: closing player's connection invalidates isCurrentPlayer and open menu stillValid/clicked.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open 27-slot menu before connection close");
            c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Player container is QuickHudPanel.Handler");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            QuickHudPanel.Settings beforeClose = QuickHudPanel.settings(p);
            long savesBeforeClose = QuickHudPanel.saveCount;

            p.connection.disconnect(Component.literal("test"));
            joined.wire.channel.runPendingTasks();

            c.assertFalse(p.connection.isAcceptingMessages(),
                "Disconnected connection reports isAcceptingMessages() == false");
            c.assertTrue(p.containerMenu == menu,
                "Menu still attached while verifying closed-connection guard directly");
            c.assertFalse(QuickHudPanel.isCurrentPlayer(p),
                "isCurrentPlayer returns false for closed connection");
            c.assertFalse(menu.stillValid(p),
                "Handler.stillValid returns false for closed connection");
            menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(QuickHudPanel.settings(p), beforeClose,
                "Click on closed-connection menu causes zero mutations");
            c.assertValueEqual(QuickHudPanel.saveCount, savesBeforeClose,
                "Click on closed-connection menu causes zero saves");

            joined.close();
            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void coalescedMenuSaveAmplificationDefenseAndYieldPreservation(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-cdx2", 2);
            ServerPlayer p = joined.player;

            boolean prevAdvance = s.level.getGameRules().get(GameRules.ADVANCE_TIME);
            s.onClose(() -> s.level.getGameRules().set(GameRules.ADVANCE_TIME, prevAdvance, s.server));
            s.level.getGameRules().set(GameRules.ADVANCE_TIME, false, s.server);

            // Codex Alert #3a: click-spam coalescing + close flush + reconnect disk persistence.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open /hud menu for coalescing test");
            c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Handler open");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            long before = QuickHudPanel.saveCount;

            menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COORDS_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.BIOME_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.CLOCK_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COMPASS_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);

            QuickHudPanel.Settings expected = new QuickHudPanel.Settings(
                true, true, false, false, false, false, true);
            c.assertValueEqual(QuickHudPanel.settings(p), expected,
                "All 6 same-tick menu clicks apply immediately in memory");
            c.assertValueEqual(QuickHudPanel.saveCount, before + 1L,
                "First click flushed once; clicks 2..6 coalesced without save amplification");

            p.closeContainer();
            c.assertValueEqual(QuickHudPanel.saveCount, before + 2L,
                "Closing menu flushes exactly one coalesced save");

            s.reconnect(joined, reconnected -> {
                ServerPlayer rp = reconnected.player;
                c.assertValueEqual(QuickHudPanel.settings(rp), expected,
                    "All 6 coalesced menu settings survived disk reload cleanly");

                // Codex Alert #3b: tick-based coalesced flush while menu stays open.
                c.assertValueEqual(exec(reconnected, "hud menu").code(), 1, "Reopen menu for tick flush test");
                c.assertTrue(rp.containerMenu instanceof QuickHudPanel.Handler, "Reopened handler open");
                QuickHudPanel.Handler menu2 = (QuickHudPanel.Handler) rp.containerMenu;
                long before2 = QuickHudPanel.saveCount;

                menu2.clicked(QuickHudPanel.ARMOR_SLOT, 0, ContainerInput.PICKUP, rp);
                menu2.clicked(QuickHudPanel.COORDS_SLOT, 0, ContainerInput.PICKUP, rp);
                c.assertValueEqual(QuickHudPanel.saveCount, before2 + 1L,
                    "Two same-tick clicks in reopened menu increment saveCount by 1");
                QuickHudPanel.Settings expectedAfter2 = new QuickHudPanel.Settings(
                    true, true, true, false, false, false, false);
                c.assertValueEqual(QuickHudPanel.settings(rp), expectedAfter2,
                    "Both reopened menu clicks applied immediately in memory");

                s.afterRaw((int) QuickHudPanel.MENU_SAVE_COOLDOWN_TICKS + 2, () -> {
                    c.assertTrue(rp.containerMenu == menu2, "Menu remained open through save cooldown");
                    c.assertValueEqual(QuickHudPanel.saveCount, before2 + 2L,
                        "tick() flushed coalesced save once automatically after cooldown");
                    rp.closeContainer();
                    c.assertValueEqual(QuickHudPanel.saveCount, before2 + 2L,
                        "Closing after automatic tick flush does not double-save");

                    // Integration Audit P1-X01: 1-arg yieldHud(p) preserved across mid-yield markDirtyForResend.
                    drainOverlay(reconnected);
                    s.afterRaw(1, () -> {
                        c.assertValueEqual(drainOverlay(reconnected).size(), 1,
                            "Initial HUD overlay sent before 1-arg yieldHud");
                        long yieldStart = QuickHudPanel.currentClock(s.server);
                        QuickHudPanel.yieldHud(rp);
                        drainOverlay(reconnected);

                        s.afterRaw(5, () -> {
                            c.assertTrue(drainOverlay(reconnected).isEmpty(),
                                "1-arg yieldHud suppressed HUD through tick +4");
                            c.assertValueEqual(exec(reconnected, "hud set biome on").code(), 1,
                                "Mid-yield /hud set biome on triggers markDirtyForResend");
                            drainOverlay(reconnected);

                            s.afterRaw(1, () -> {
                                c.assertTrue(drainOverlay(reconnected).isEmpty(),
                                    "HUD does NOT stomp active yield window at tick +6 after markDirtyForResend");

                                s.afterRaw(29, () -> {
                                    c.assertTrue(drainOverlay(reconnected).isEmpty(),
                                        "HUD still suppressed at tick +35 inside 40-tick yield window");

                                    s.afterRaw(6, () -> {
                                        long elapsed = QuickHudPanel.currentClock(s.server) - yieldStart;
                                        c.assertTrue(elapsed >= QuickHudPanel.YIELD_TICKS,
                                            "Elapsed ticks reached full 40-tick default yield: " + elapsed);
                                        List<String> resumed = drainOverlay(reconnected);
                                        c.assertValueEqual(resumed.size(), 1,
                                            "HUD cleanly resumes once 40-tick default yield finishes: " + resumed);
                                        String expectedLine = QuickHudPanel.renderHudLine(
                                            rp, QuickHudPanel.settings(rp));
                                        c.assertValueEqual(resumed.get(0), expectedLine,
                                            "Resumed overlay reflects mid-yield biome change");
                                        s.succeed();
                                    });
                                });
                            });
                        });
                    });
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void clocklessDimensionsWholeModuleCompactAndIsolatedSurrogates(GameTestHelper c) {
        run(c, s -> {
            // P2-05: clockless / fixed-time dimensions return "--:--"; overworld returns HH:MM.
            ServerLevel nether = s.server.getLevel(Level.NETHER);
            ServerLevel end = s.server.getLevel(Level.END);
            ServerLevel overworld = s.server.overworld();
            c.assertTrue(nether != null, "Nether level exists");
            c.assertTrue(end != null, "End level exists");
            c.assertTrue(overworld != null, "Overworld level exists");
            c.assertValueEqual(QuickHudPanel.formatWorldClock(nether), "--:--",
                "Nether clockless dimension returns --:--");
            c.assertValueEqual(QuickHudPanel.formatWorldClock(end), "--:--",
                "End clockless dimension returns --:--");
            String overworldClock = QuickHudPanel.formatWorldClock(overworld);
            c.assertFalse("--:--".equals(overworldClock),
                "Overworld clock is not --:--: " + overworldClock);
            c.assertTrue(overworldClock.matches("\\d{2}:\\d{2}"),
                "Overworld clock matches HH:MM: " + overworldClock);

            // P3-01: whole-module compact line preserves priority tokens and drops trailing whole modules cleanly.
            String compact = QuickHudPanel.formatCompactLine(
                "12345,64,-12345", "Old Growth Spruce Taiga", "12:34", "NE", "A99%", 45);
            c.assertTrue(compact.codePointCount(0, compact.length()) <= 45,
                "Compact line <= 45 code points: " + compact);
            c.assertTrue(compact.contains("12345,64,-12345")
                && compact.contains("12:34")
                && compact.contains("NE")
                && compact.contains("A99%"),
                "Compact line preserves whole priority modules without mid-clock slicing: " + compact);
            c.assertFalse(compact.isEmpty(), "Compact line non-empty");
            int compactEnd = compact.codePointBefore(compact.length());
            c.assertTrue(compactEnd != '\u00B7' && !Character.isWhitespace(compactEnd),
                "Compact line does not end with · or whitespace: '" + compact + "'");

            String longCoords = QuickHudPanel.formatCompactLine(
                "12345678,64,-12345678", "Old Growth Spruce Taiga", "12:34", "NE", "A99%", 45);
            c.assertTrue(longCoords.codePointCount(0, longCoords.length()) <= 45,
                "Long-coords compact line <= 45 code points: " + longCoords);
            c.assertTrue(longCoords.contains("12345678,64,-12345678")
                && longCoords.contains("12:34")
                && longCoords.contains("NE")
                && longCoords.contains("A99%")
                && !longCoords.contains("Taiga"),
                "Long-coords compact line drops biome cleanly and preserves whole priority modules: " + longCoords);
            int longEnd = longCoords.codePointBefore(longCoords.length());
            c.assertTrue(longEnd != '\u00B7' && !Character.isWhitespace(longEnd),
                "Long-coords compact line does not end with · or whitespace: '" + longCoords + "'");

            String ultraLongCoords = QuickHudPanel.formatCompactLine(
                "123456789012,64,-123456789012", "Old Growth Spruce Taiga", "12:34", "NE", "A99%", 45);
            c.assertTrue(ultraLongCoords.codePointCount(0, ultraLongCoords.length()) <= 45,
                "Ultra-long-coords compact line <= 45 code points: " + ultraLongCoords);
            c.assertTrue(ultraLongCoords.contains("123456789012,64,-123456789012")
                && ultraLongCoords.contains("12:34")
                && ultraLongCoords.contains("NE")
                && !ultraLongCoords.contains("A9")
                && !ultraLongCoords.contains("99%"),
                "Ultra-long-coords drops trailing whole module cleanly instead of slicing mid-token: " + ultraLongCoords);
            int ultraEnd = ultraLongCoords.codePointBefore(ultraLongCoords.length());
            c.assertTrue(ultraEnd != '\u00B7' && !Character.isWhitespace(ultraEnd),
                "Ultra-long-coords compact line does not end with · or whitespace: '" + ultraLongCoords + "'");

            // P3-03: isolated surrogates stripped while valid supplementary surrogate pairs are preserved.
            String sanitized = QuickHudPanel.sanitize("A\uD800B\uDC00C\uD83D\uDEE1D");
            c.assertValueEqual(sanitized, "ABC\uD83D\uDEE1D",
                "Isolated high/low surrogates stripped; valid supplementary pair preserved");
            c.assertTrue(validUtf16(sanitized), "Sanitized string is valid UTF-16");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void openMenuPrivacyRefreshCommandSyncAndCursorPause(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-r3p2", 2);
            ServerPlayer p = joined.player;
            boolean prevReducedRule = s.level.getGameRules().get(GameRules.REDUCED_DEBUG_INFO);
            s.onClose(() -> p.setReducedDebugInfo(false));
            s.onClose(() -> s.level.getGameRules().set(GameRules.REDUCED_DEBUG_INFO, prevReducedRule, s.server));
            s.onClose(() -> p.inventoryMenu.setCarried(ItemStack.EMPTY));
            s.level.getGameRules().set(GameRules.REDUCED_DEBUG_INFO, false, s.server);

            // P2-02: open menu refreshes PREVIEW_SLOT when reducedDebugInfo changes (player flag & game rule).
            c.assertValueEqual(exec(joined, "hud on").code(), 1, "HUD enabled");
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open /hud menu");
            c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Handler open");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            c.assertTrue(loreText(menu.getSlot(QuickHudPanel.PREVIEW_SLOT).getItem()).contains("XYZ"),
                "Initial PREVIEW_SLOT lore contains XYZ");

            try {
                p.setReducedDebugInfo(true);
                menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.THROW, p);
                c.assertFalse(loreText(menu.getSlot(QuickHudPanel.PREVIEW_SLOT).getItem()).contains("XYZ"),
                    "Refused click refreshes PREVIEW_SLOT lore to hide XYZ under player reducedDebugInfo");
            } finally {
                p.setReducedDebugInfo(false);
            }
            c.assertTrue(menu.stillValid(p), "Menu remains valid after restoring player reducedDebugInfo");
            c.assertTrue(loreText(menu.getSlot(QuickHudPanel.PREVIEW_SLOT).getItem()).contains("XYZ"),
                "stillValid refreshes PREVIEW_SLOT lore back to containing XYZ");

            try {
                s.level.getGameRules().set(GameRules.REDUCED_DEBUG_INFO, true, s.server);
                c.assertTrue(menu.stillValid(p), "Menu remains valid under GameRules.REDUCED_DEBUG_INFO");
                c.assertFalse(loreText(menu.getSlot(QuickHudPanel.PREVIEW_SLOT).getItem()).contains("XYZ"),
                    "stillValid refreshes PREVIEW_SLOT lore to hide XYZ under GameRules.REDUCED_DEBUG_INFO");
            } finally {
                s.level.getGameRules().set(GameRules.REDUCED_DEBUG_INFO, false, s.server);
            }
            c.assertTrue(menu.stillValid(p), "Menu remains valid after restoring GameRules.REDUCED_DEBUG_INFO");
            c.assertTrue(loreText(menu.getSlot(QuickHudPanel.PREVIEW_SLOT).getItem()).contains("XYZ"),
                "stillValid restores XYZ in PREVIEW_SLOT lore after clearing game rule");

            // P2-03: command executed behind open menu immediately updates BIOME_SLOT name.
            c.assertValueEqual(exec(joined, "hud set biome off").code(), 1, "/hud set biome off behind open menu");
            c.assertTrue(p.containerMenu == menu, "Menu remained open after command");
            String biomeName = menu.getSlot(QuickHudPanel.BIOME_SLOT).getItem().getHoverName().getString();
            c.assertTrue(biomeName.contains("OFF"),
                "BIOME_SLOT immediately updated to OFF behind open menu: " + biomeName);

            // P2-03: non-empty cursor pauses HUD ticks cleanly; clearing cursor resumes HUD.
            p.closeContainer();
            drainOverlay(joined);
            QuickHudPanel.tick(s.server);
            c.assertValueEqual(drainOverlay(joined).size(), 1, "Active HUD sends overlay before cursor pause");

            p.inventoryMenu.setCarried(new ItemStack(Items.STICK));
            drainOverlay(joined);
            s.afterRaw(QuickHudPanel.REFRESH_INTERVAL_TICKS + 2, () -> {
                try {
                    c.assertTrue(drainOverlay(joined).isEmpty(),
                        "Zero HUD overlays sent while inventory cursor holds an item");
                } finally {
                    p.inventoryMenu.setCarried(ItemStack.EMPTY);
                }
                s.afterRaw(1, () -> {
                    List<String> resumed = drainOverlay(joined);
                    c.assertValueEqual(resumed.size(), 1,
                        "HUD resumes cleanly on next tick after clearing cursor: " + resumed);
                    c.assertFalse(resumed.get(0).isEmpty(), "Resumed HUD overlay is non-empty");
                    s.succeed();
                });
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void strictSchemaEmptyUnknownKeysShutdownFlushAndOwnedOverlayClear(GameTestHelper c) {
        run(c, s -> {
            var joined = s.joinSurvivor("hud-r3p1", 2);
            ServerPlayer p = joined.player;

            // P2-04: empty mode compound, unknown root key, and unknown mode key fail closed untouched.
            CompoundTag emptyMode = new CompoundTag();
            emptyMode.putInt("format", 1);
            emptyMode.put("survival", new CompoundTag());

            CompoundTag unknownRoot = new CompoundTag();
            unknownRoot.putInt("format", 1);
            unknownRoot.putString("extra_root", "x");

            CompoundTag unknownModeField = new CompoundTag();
            unknownModeField.putInt("format", 1);
            CompoundTag survWithExtra = new CompoundTag();
            survWithExtra.put("enabled", ByteTag.valueOf((byte) 1));
            survWithExtra.put("extra_flag", ByteTag.valueOf((byte) 1));
            unknownModeField.put("survival", survWithExtra);

            List<CompoundTag> invalidSchemas = List.of(emptyMode, unknownRoot, unknownModeField);
            for (int i = 0; i < invalidSchemas.size(); i++) {
                CompoundTag payload = invalidSchemas.get(i);
                GameModes.state(p).put(QuickHudPanel.STATE_KEY, payload.copy());
                long savesBefore = QuickHudPanel.saveCount;

                c.assertFalse(QuickHudPanel.writable(p), "Schema case " + i + " must be unwritable: " + payload);
                c.assertValueEqual(exec(joined, "hud on").code(), 0, "Schema case " + i + " /hud on refused");
                c.assertValueEqual(exec(joined, "hud menu").code(), 0, "Schema case " + i + " /hud menu refused");
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Schema case " + i + " menu not opened");
                c.assertValueEqual(QuickHudPanel.saveCount, savesBefore, "Schema case " + i + " caused 0 saves");
                c.assertTrue(payload.equals(GameModes.state(p).get(QuickHudPanel.STATE_KEY)),
                    "Schema case " + i + " NBT preserved byte-for-byte");
            }
            GameModes.state(p).remove(QuickHudPanel.STATE_KEY);

            // P1-03: flushAllPendingSaves flushes coalesced menu writes cleanly without double-saving on close.
            c.assertValueEqual(exec(joined, "hud menu").code(), 1, "Open /hud menu for shutdown flush test");
            c.assertTrue(p.containerMenu instanceof QuickHudPanel.Handler, "Handler open");
            QuickHudPanel.Handler menu = (QuickHudPanel.Handler) p.containerMenu;
            long before = QuickHudPanel.saveCount;

            menu.clicked(QuickHudPanel.TOGGLE_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COORDS_SLOT, 0, ContainerInput.PICKUP, p);
            menu.clicked(QuickHudPanel.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);

            QuickHudPanel.Settings expected = new QuickHudPanel.Settings(
                true, true, false, true, true, true, true);
            c.assertValueEqual(QuickHudPanel.settings(p), expected,
                "All 3 same-tick clicks applied in memory");
            c.assertValueEqual(QuickHudPanel.saveCount, before + 1L,
                "1 immediate save + 2 coalesced dirty changes");

            QuickHudPanel.flushAllPendingSaves(s.server);
            c.assertValueEqual(QuickHudPanel.saveCount, before + 2L,
                "flushAllPendingSaves flushed coalesced dirty state once");
            p.closeContainer();
            c.assertValueEqual(QuickHudPanel.saveCount, before + 2L,
                "Closing menu after flushAllPendingSaves does NOT double-save");

            s.reconnect(joined, reconnected -> {
                ServerPlayer rp = reconnected.player;
                c.assertValueEqual(QuickHudPanel.settings(rp), expected,
                    "All 3 flushed settings survived reconnect");

                // P1-01: /hud off while yielding emits zero empty "" overlay clear packet.
                drainOverlay(reconnected);
                QuickHudPanel.tick(s.server);
                List<String> initial = drainOverlay(reconnected);
                c.assertValueEqual(initial.size(), 1, "HUD active and sent before yieldHud: " + initial);

                QuickHudPanel.yieldHud(rp, 40);
                drainOverlay(reconnected);
                var off = exec(reconnected, "hud off");
                c.assertValueEqual(off.code(), 1, "/hud off succeeds while yielding");
                c.assertTrue(off.overlay().isEmpty(),
                    "Zero empty overlay clear emitted during /hud off while yielding: " + off.overlay());
                c.assertTrue(drainOverlay(reconnected).isEmpty(),
                    "Zero delayed overlay clear emitted while yielding");
                s.succeed();
            });
        });
    }
}
