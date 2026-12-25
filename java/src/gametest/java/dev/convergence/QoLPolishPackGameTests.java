package dev.convergence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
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
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.GameType;

/**
 * End-to-end connected native-session GameTests for QoLPolishPack (/qolpanel): read-only status
 * inspection across all 9 shipped QoL features, zero-save read-only and no-op behavior,
 * anti-theft/anti-exploit menu click hardening, foreign and own future-format NBT preservation,
 * mode-isolated compact preference persistence, sanitization, Spectator silence, refusal rate
 * limiting, and zero collision with CommunityEssentials /qol.
 */
public class QoLPolishPackGameTests {
    private static final List<String> ALL_QOL_KEYS = List.of(
        WorldInspect.STATE_KEY,
        AutoToolSwap.STATE_KEY,
        CropHarvesterHoe.STATE_KEY,
        EnderPouch.STATE_KEY,
        ItemMagnet.STATE_KEY,
        BountyBoard.STATE_KEY,
        CommunityEssentials.STATE_KEY,
        TradeCycle.NBT_KEY,
        QoLPolishPack.STATE_KEY
    );

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            body.accept(this);
        }

        Joined survivor(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            for (String key : ALL_QOL_KEYS) {
                GameModes.state(p).remove(key);
            }
            p.getInventory().clearContent();
            p.closeContainer();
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

        @Override void cleanup() {
            RuntimeException problem = null;
            for (int i = undo.size() - 1; i >= 0; i--) {
                try {
                    undo.get(i).run();
                } catch (RuntimeException failure) {
                    if (problem == null) problem = failure;
                    else problem.addSuppressed(failure);
                }
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static int command(ServerPlayer p, String cmd) {
        try {
            return p.level().getServer().getCommands().getDispatcher().execute(cmd, p.createCommandSourceStack());
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new RuntimeException("Command failed: " + cmd, e);
        }
    }

    private static List<ItemStack> snapshotInv(ServerPlayer p) {
        List<ItemStack> copy = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) copy.add(p.getInventory().getItem(i).copy());
        return copy;
    }

    private static void assertInvUnchanged(GameTestHelper c, ServerPlayer p, List<ItemStack> before, String msg) {
        c.assertTrue(ItemStack.listMatches(before, snapshotInv(p)), msg);
    }

    private static String slotTitle(QoLPolishPack.Handler menu, int slot) {
        Component name = menu.getSlot(slot).getItem().get(DataComponents.CUSTOM_NAME);
        return name == null ? "" : name.getString();
    }

    private static List<String> slotLore(QoLPolishPack.Handler menu, int slot) {
        ItemLore lore = menu.getSlot(slot).getItem().get(DataComponents.LORE);
        if (lore == null) return List.of();
        return lore.lines().stream().map(Component::getString).toList();
    }

    private static boolean hasGlint(QoLPolishPack.Handler menu, int slot) {
        return Boolean.TRUE.equals(menu.getSlot(slot).getItem().get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE));
    }

    private static void assertCleanText(GameTestHelper c, String text, String label) {
        c.assertFalse(text.contains("\u00A7"), label + " must not contain section sign");
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            c.assertFalse(Character.isISOControl(cp), label + " must not contain ISO control char");
            c.assertFalse(Character.getType(cp) == Character.FORMAT, label + " must not contain FORMAT char");
            c.assertFalse(cp >= 0xE000 && cp <= 0xF8FF, label + " must not contain PUA controller glyph");
        }
    }

    private static List<String> drainMessages(NativeSessionFixture.Joined joined, boolean overlayOnly) {
        List<String> out = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectMessages(packet, overlayOnly, false, out);
        }
        return out;
    }

    private static void drainChatAndOverlay(NativeSessionFixture.Joined joined, List<String> chat, List<String> overlay) {
        for (Packet<?> packet : joined.wire.drain()) {
            collectMessages(packet, false, true, chat);
            collectMessages(packet, true, false, overlay);
        }
    }

    private static void collectMessages(Packet<?> packet, boolean overlayOnly, boolean chatOnly, List<String> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectMessages(sub, overlayOnly, chatOnly, out));
        } else if (packet instanceof ClientboundSystemChatPacket chat) {
            if (overlayOnly && !chat.overlay()) return;
            if (chatOnly && chat.overlay()) return;
            out.add(chat.content().getString());
        }
    }

    private static byte[] readFileOrNull(Path path) {
        try {
            return Files.exists(path) ? Files.readAllBytes(path) : null;
        } catch (Exception e) {
            throw new IllegalStateException("Failed reading " + path, e);
        }
    }

    private static ServerPlayer reloadDisk(ServerPlayer p) {
        ServerPlayer fresh = new CommonsGameTests().reloadDisk(p);
        p.getAdvancements().setPlayer(p);
        return fresh;
    }

    private static void assertDiskSnapshotEqual(GameTestHelper c, byte[] before, byte[] after, String msg) {
        if (before == null) {
            c.assertTrue(after == null, msg + " (expected file not to be created)");
        } else {
            c.assertTrue(after != null && Arrays.equals(before, after), msg + " (expected disk bytes unchanged)");
        }
    }

    @GameTest(maxTicks = 1200)
    public void panelOpensWithAllNineDefaultsReadOnlyZeroSavesAndCommandHints(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.survivor("qol-open", 2);
            ServerPlayer p = joined.player;
            Path saveFile = GameModes.savedPlayerFile(s.server, p.getUUID());
            CompoundTag stateBefore = GameModes.state(p).copy();
            byte[] diskBefore = readFileOrNull(saveFile);

            for (String key : ALL_QOL_KEYS) {
                c.assertFalse(GameModes.state(p).contains(key), "Fresh player must not contain " + key);
            }

            c.assertValueEqual(command(p, "qolpanel"), 1, "/qolpanel opens the guarded Chest Menu");
            c.assertTrue(p.containerMenu instanceof QoLPolishPack.Handler, "Opened screen is QoLPolishPack.Handler");
            QoLPolishPack.Handler menu = (QoLPolishPack.Handler) p.containerMenu;
            try {
                c.assertValueEqual(menu.chest.getContainerSize(), QoLPolishPack.MENU_SIZE, "Panel is a 27-slot chest menu");
                c.assertTrue(menu.getSlot(QoLPolishPack.GUIDE_SLOT).getItem().is(Items.BOOK), "Guide slot uses Book");
                c.assertTrue(menu.getSlot(QoLPolishPack.COMPACT_SLOT).getItem().is(Items.MAP), "Default compact OFF uses Map");
                c.assertFalse(hasGlint(menu, QoLPolishPack.COMPACT_SLOT), "Default compact OFF has no glint");
                c.assertTrue(menu.getSlot(QoLPolishPack.TEXT_SUMMARY_SLOT).getItem().is(Items.WRITABLE_BOOK),
                    "Text summary slot uses Writable Book");
                c.assertTrue(menu.getSlot(QoLPolishPack.CLOSE_SLOT).getItem().is(Items.BARRIER), "Close slot uses Barrier");

                // Exact shipped defaults for all 9 QoL mods.
                Map<Integer, String> expectedTitles = new LinkedHashMap<>();
                expectedTitles.put(QoLPolishPack.WORLD_INSPECT_SLOT, "World Inspect: OFF");
                expectedTitles.put(QoLPolishPack.AUTO_TOOL_SWAP_SLOT, "Auto Tool Swap: OFF · Protect ON");
                expectedTitles.put(QoLPolishPack.CROP_HARVESTER_SLOT, "Crop Harvester: ON");
                expectedTitles.put(QoLPolishPack.ENDER_POUCH_SLOT, "Ender Pouch: ON");
                expectedTitles.put(QoLPolishPack.ITEM_MAGNET_SLOT, "Item Magnet: OFF · Range 6 · all");
                expectedTitles.put(QoLPolishPack.BOUNTY_BOARD_SLOT, "Bounty Board: ON · 0/3 ready · Done 0");
                expectedTitles.put(QoLPolishPack.COMMUNITY_ESSENTIALS_SLOT,
                    "Community QoL: Harvest ON · Doors ON · Death ON");
                expectedTitles.put(QoLPolishPack.TRADE_CYCLE_SLOT, "Trade Cycle: ON");
                expectedTitles.put(QoLPolishPack.DISPLAY_CRAFT_SLOT, "Display Craft: Available");

                Map<Integer, Item> expectedIcons = new LinkedHashMap<>();
                expectedIcons.put(QoLPolishPack.WORLD_INSPECT_SLOT, Items.SPYGLASS);
                expectedIcons.put(QoLPolishPack.AUTO_TOOL_SWAP_SLOT, Items.IRON_PICKAXE);
                expectedIcons.put(QoLPolishPack.CROP_HARVESTER_SLOT, Items.IRON_HOE);
                expectedIcons.put(QoLPolishPack.ENDER_POUCH_SLOT, Items.ENDER_CHEST);
                expectedIcons.put(QoLPolishPack.ITEM_MAGNET_SLOT, Items.LODESTONE);
                expectedIcons.put(QoLPolishPack.BOUNTY_BOARD_SLOT, Items.EMERALD);
                expectedIcons.put(QoLPolishPack.COMMUNITY_ESSENTIALS_SLOT, Items.CHEST);
                expectedIcons.put(QoLPolishPack.TRADE_CYCLE_SLOT, Items.LECTERN);
                expectedIcons.put(QoLPolishPack.DISPLAY_CRAFT_SLOT, Items.ARMOR_STAND);

                for (var entry : expectedTitles.entrySet()) {
                    int slot = entry.getKey();
                    c.assertTrue(menu.getSlot(slot).getItem().is(expectedIcons.get(slot)),
                        "Slot " + slot + " has expected icon " + expectedIcons.get(slot));
                    c.assertValueEqual(slotTitle(menu, slot), entry.getValue(),
                        "Slot " + slot + " reports exact shipped default status");
                    List<String> lore = slotLore(menu, slot);
                    c.assertTrue(lore.stream().anyMatch(l -> l.startsWith("Command: ")),
                        "Slot " + slot + " lore includes command hint");
                }

                // Clicking GUIDE_SLOT updates in place with a Last: feedback line in its lore.
                menu.clicked(QoLPolishPack.GUIDE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == menu, "Guide click keeps menu open");
                c.assertTrue(menu.getCarried().isEmpty(), "Guide click never steals item");
                c.assertFalse(menu.notice.isEmpty(), "Guide click sets menu.notice");
                List<String> guideLore = slotLore(menu, QoLPolishPack.GUIDE_SLOT);
                c.assertTrue(guideLore.stream().anyMatch(l -> l.startsWith("Last: ")),
                    "Guide slot lore displays Last: feedback line, got: " + guideLore);

                // Clicking every feature icon and text summary updates in place without closing/reopening.
                for (QoLPolishPack.Feature f : QoLPolishPack.Feature.values()) {
                    menu.clicked(f.slot, 0, ContainerInput.PICKUP, p);
                    c.assertTrue(p.containerMenu == menu, "Feature icon click keeps menu open for " + f.label);
                    c.assertTrue(menu.getCarried().isEmpty(), "Feature icon click never steals item for " + f.label);
                    c.assertTrue(menu.notice.contains(f.rootCommand),
                        "Notice contains root command hint for " + f.label);
                }

                joined.wire.drain();
                menu.clicked(QoLPolishPack.TEXT_SUMMARY_SLOT, 0, ContainerInput.QUICK_MOVE, p);
                c.assertTrue(p.containerMenu == menu, "Text summary button updates in place without closing");
                List<String> buttonOverlays = drainMessages(joined, true);
                c.assertFalse(buttonOverlays.isEmpty(), "Text summary button emits overlay");
                for (String ov : buttonOverlays) {
                    assertCleanText(c, ov, "Text summary overlay");
                    c.assertTrue(ov.codePointCount(0, ov.length()) <= QoLPolishPack.MAX_OVERLAY_CODE_POINTS,
                        "Text summary overlay stays <= 120 code points");
                }

                menu.clicked(QoLPolishPack.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == p.inventoryMenu, "Close button closes menu cleanly");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            // Crossplay text, summary alias, status, help, and idempotent no-op compact off must trigger ZERO saves/mutations.
            joined.wire.drain();
            c.assertValueEqual(command(p, "qolpanel text"), 1, "/qolpanel text succeeds without opening GUI");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "/qolpanel text leaves player without open GUI");
            List<String> textChat = new ArrayList<>();
            List<String> textOverlay = new ArrayList<>();
            drainChatAndOverlay(joined, textChat, textOverlay);
            c.assertFalse(textChat.isEmpty(), "/qolpanel text emits chat summary");
            c.assertTrue(textChat.size() >= 2, "/qolpanel text emits concise grouped chat lines (>= 2), got: " + textChat);
            for (String line : textChat) assertCleanText(c, line, "Text chat output");
            for (String line : textOverlay) assertCleanText(c, line, "Text overlay output");

            c.assertValueEqual(command(p, "qolpanel summary"), 1, "/qolpanel summary alias succeeds without opening GUI");
            c.assertTrue(p.containerMenu == p.inventoryMenu, "/qolpanel summary leaves player without open GUI");
            List<String> summaryChat = new ArrayList<>();
            List<String> summaryOverlay = new ArrayList<>();
            drainChatAndOverlay(joined, summaryChat, summaryOverlay);
            c.assertValueEqual(summaryChat, textChat, "/qolpanel summary emits exact same sanitized summary as /qolpanel text");
            c.assertValueEqual(summaryOverlay, textOverlay, "/qolpanel summary emits exact same overlay as /qolpanel text");
            for (String line : summaryChat) assertCleanText(c, line, "Summary chat output");
            for (String line : summaryOverlay) assertCleanText(c, line, "Summary overlay output");

            c.assertValueEqual(command(p, "qolpanel status"), 1, "/qolpanel status succeeds without opening GUI");
            List<String> statusChat = drainMessages(joined, false);
            c.assertFalse(statusChat.isEmpty(), "/qolpanel status emits chat output");
            for (String line : statusChat) assertCleanText(c, line, "Status chat output");

            c.assertValueEqual(command(p, "qolpanel help"), 1, "/qolpanel help succeeds");
            List<String> helpChat = drainMessages(joined, false);
            c.assertFalse(helpChat.isEmpty(), "/qolpanel help emits chat output");
            for (String line : helpChat) assertCleanText(c, line, "Help chat output");
            String helpJoined = String.join(" ", helpChat);
            c.assertTrue(helpJoined.contains("CommunityEssentials") && helpJoined.contains("/qol"),
                "/qolpanel help explicitly attributes /qol to CommunityEssentials, got: " + helpJoined);
            c.assertTrue(helpJoined.contains("summary"),
                "/qolpanel help lists summary alias, got: " + helpJoined);

            c.assertValueEqual(command(p, "qolpanel compact off"), 1, "Idempotent no-op /qolpanel compact off succeeds");
            List<String> noopChat = new ArrayList<>();
            List<String> noopOverlay = new ArrayList<>();
            drainChatAndOverlay(joined, noopChat, noopOverlay);
            c.assertFalse(noopChat.isEmpty(), "No-op /qolpanel compact off emits chat confirmation");
            c.assertFalse(noopOverlay.isEmpty(), "No-op /qolpanel compact off emits overlay confirmation");
            for (String line : noopChat) assertCleanText(c, line, "No-op compact off chat");
            for (String line : noopOverlay) assertCleanText(c, line, "No-op compact off overlay");
            c.assertTrue(noopChat.stream().anyMatch(m -> m.toLowerCase(Locale.ROOT).contains("unchanged")),
                "No-op /qolpanel compact off chat uses unified 'unchanged' wording, got: " + noopChat);
            c.assertTrue(noopOverlay.stream().anyMatch(m -> m.toLowerCase(Locale.ROOT).contains("unchanged")),
                "No-op /qolpanel compact off overlay uses unified 'unchanged' wording, got: " + noopOverlay);
            String summary = QoLPolishPack.formatSummaryText(p, GameModes.Mode.SURVIVAL);
            assertCleanText(c, summary, "Summary text");
            c.assertTrue(summary.contains("Compact: OFF"), "Summary shows explicit Compact: OFF");
            c.assertTrue(summary.contains("World Inspect: OFF"), "Summary shows World Inspect: OFF");
            c.assertTrue(summary.contains("Crop Harvester: ON"), "Summary shows Crop Harvester: ON");
            c.assertTrue(summary.contains("Ender Pouch: ON"), "Summary shows Ender Pouch: ON");
            c.assertTrue(summary.contains("Item Magnet: OFF"), "Summary shows Item Magnet: OFF");
            c.assertTrue(summary.contains("Trade Cycle: ON"), "Summary shows Trade Cycle: ON");

            // Zero keys created and zero disk writes performed for read-only + no-op operations.
            c.assertValueEqual(GameModes.state(p), stateBefore,
                "Read-only panel, icon clicks, text/summary/status/help, and no-op compact off mutate zero NBT");
            assertDiskSnapshotEqual(c, diskBefore, readFileOrNull(saveFile),
                "Read-only panel, summary, and no-op compact off trigger zero disk saves");

            // /qolpanel open alias also opens cleanly.
            c.assertValueEqual(command(p, "qolpanel open"), 1, "/qolpanel open opens menu");
            c.assertTrue(p.containerMenu instanceof QoLPolishPack.Handler, "/qolpanel open uses QoLPolishPack.Handler");
            p.closeContainer();
            c.assertTrue(p.containerMenu == p.inventoryMenu, "/qolpanel open closes cleanly");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void antiExploitClickHardeningForeignPlayerAndReplacedConnection(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivor("qol-anti", 2).player;
            ServerPlayer other = s.survivor("qol-other", 6).player;
            p.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 12));
            p.getInventory().setItem(1, ServerMenu.navigator(p));
            other.getInventory().setItem(0, new ItemStack(Items.IRON_INGOT, 5));

            List<ItemStack> ownerSnap = snapshotInv(p);
            List<ItemStack> otherSnap = snapshotInv(other);
            CompoundTag stateSnap = GameModes.state(p).copy();

            c.assertValueEqual(command(p, "qolpanel"), 1, "Owner opens /qolpanel");
            QoLPolishPack.Handler menu = (QoLPolishPack.Handler) p.containerMenu;
            try {
                // Foreign player clicks rejected without touching owner state or closing menu.
                c.assertFalse(menu.stillValid(other), "Foreign player fails stillValid");
                menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, other);
                menu.clicked(QoLPolishPack.WORLD_INSPECT_SLOT, 0, ContainerInput.PICKUP, other);
                menu.clicked(QoLPolishPack.CLOSE_SLOT, 0, ContainerInput.PICKUP, other);
                c.assertTrue(p.containerMenu == menu, "Foreign click keeps owner menu open");
                assertInvUnchanged(c, p, ownerSnap, "Foreign click leaves owner inventory intact");
                assertInvUnchanged(c, other, otherSnap, "Foreign click leaves intruder inventory intact");
                c.assertValueEqual(GameModes.state(p), stateSnap, "Foreign click mutates zero NBT");

                // Illegal click actions, bad buttons, out-of-range slots, and non-empty cursor rejected.
                int[] testSlots = {
                    QoLPolishPack.GUIDE_SLOT, QoLPolishPack.WORLD_INSPECT_SLOT, QoLPolishPack.COMPACT_SLOT,
                    QoLPolishPack.TEXT_SUMMARY_SLOT, QoLPolishPack.CLOSE_SLOT, 0
                };
                for (ContainerInput bad : List.of(ContainerInput.SWAP, ContainerInput.CLONE, ContainerInput.THROW,
                    ContainerInput.PICKUP_ALL, ContainerInput.QUICK_CRAFT)) {
                    for (int slot : testSlots) {
                        menu.clicked(slot, 0, bad, p);
                    }
                }
                menu.clicked(QoLPolishPack.COMPACT_SLOT, 2, ContainerInput.PICKUP, p);
                menu.clicked(QoLPolishPack.COMPACT_SLOT, -1, ContainerInput.PICKUP, p);
                menu.clicked(-999, 0, ContainerInput.PICKUP, p);
                menu.clicked(QoLPolishPack.MENU_SIZE, 0, ContainerInput.PICKUP, p);
                menu.clicked(QoLPolishPack.MENU_SIZE + 8, 0, ContainerInput.PICKUP, p);

                // Non-empty cursor blocks every interactive button including Close and Compact.
                ItemStack cursorDirt = new ItemStack(Items.DIRT, 3);
                menu.setCarried(cursorDirt.copy());
                menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.QUICK_MOVE, p);
                menu.clicked(QoLPolishPack.TEXT_SUMMARY_SLOT, 0, ContainerInput.PICKUP, p);
                menu.clicked(QoLPolishPack.WORLD_INSPECT_SLOT, 0, ContainerInput.PICKUP, p);
                menu.clicked(QoLPolishPack.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == menu, "Non-empty cursor blocks Close button safely");
                c.assertTrue(ItemStack.matches(menu.getCarried(), cursorDirt), "Carried cursor stack preserved untouched");
                menu.setCarried(ItemStack.EMPTY);

                // Decorative guide and empty filler slots never leak items or mutate state.
                menu.clicked(QoLPolishPack.GUIDE_SLOT, 0, ContainerInput.PICKUP, p);
                menu.clicked(0, 0, ContainerInput.PICKUP, p);
                c.assertTrue(menu.getCarried().isEmpty(), "No menu icon ever enters cursor");
                c.assertTrue(menu.getSlot(QoLPolishPack.WORLD_INSPECT_SLOT).getItem().is(Items.SPYGLASS),
                    "Feature icon remains intact");
                c.assertTrue(menu.getSlot(QoLPolishPack.CLOSE_SLOT).getItem().is(Items.BARRIER),
                    "Close icon remains intact");
                assertInvUnchanged(c, p, ownerSnap, "Blocked click actions never alter player inventory");
                c.assertValueEqual(GameModes.state(p), stateSnap, "Blocked click actions never mutate NBT");

                // Replaced connection cannot click old menu.
                ServerGamePacketListenerImpl oldConn = p.connection;
                NativePlayConnection dummyWire = new NativePlayConnection(c.getLevel().registryAccess());
                try {
                    p.connection = new ServerGamePacketListenerImpl(
                        s.server, dummyWire.connection, p, CommonListenerCookie.createInitial(p.getGameProfile(), false));
                    menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                    menu.clicked(QoLPolishPack.CLOSE_SLOT, 0, ContainerInput.PICKUP, p);
                    c.assertValueEqual(GameModes.state(p), stateSnap, "Replaced connection cannot toggle compact");
                } finally {
                    p.connection = oldConn;
                    dummyWire.channel.finishAndReleaseAll();
                }

                // Legitimate QUICK_MOVE click with empty cursor toggles compact ON in place without closing/reopening.
                menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.QUICK_MOVE, p);
                c.assertTrue(p.containerMenu == menu, "Compact toggle refreshes in place without closing menu");
                c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL), "QUICK_MOVE toggles compact ON");
                c.assertTrue(menu.getSlot(QoLPolishPack.COMPACT_SLOT).getItem().is(Items.PAPER),
                    "Compact ON icon updates in place to Paper");
                c.assertTrue(hasGlint(menu, QoLPolishPack.COMPACT_SLOT), "Compact ON icon gains glint");
                assertInvUnchanged(c, p, ownerSnap, "Compact toggle never alters player inventory");

                // Mode mismatch closes menu on next click without toggling compact back.
                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                try {
                    c.assertFalse(menu.stillValid(p), "Mode mismatch invalidates open menu");
                    menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                    c.assertTrue(p.containerMenu == p.inventoryMenu, "Mode mismatch closes menu on click");
                    c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL),
                        "Mode-mismatch click does not mutate Survival compact flag");
                } finally {
                    GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
                }
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void readOnlyForeignValidAndUnknownFutureNbtShowLockedAndStayByteForByteUntouched(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivor("qol-foreign", 2).player;

            // Phase 1: Valid foreign states reported accurately without mutating them.
            c.assertValueEqual(WorldInspect.setEnabled(p, true), 1, "Enable WorldInspect");
            c.assertValueEqual(ItemMagnet.setEnabled(p, true), 1, "Enable ItemMagnet");
            c.assertValueEqual(ItemMagnet.setRange(p, 5), 1, "Set ItemMagnet range 5");
            c.assertValueEqual(ItemMagnet.setMode(p, ItemMagnet.MODE_XP_ONLY), 1, "Set ItemMagnet mode xp_only");
            c.assertValueEqual(EnderPouch.setEnabled(p, false), 1, "Disable EnderPouch");
            c.assertValueEqual(CommunityEssentials.setToggle(p, CommunityEssentials.TOGGLE_DOORS, false), 1,
                "Disable CommunityEssentials doors");

            CompoundTag validSnap = GameModes.state(p).copy();
            c.assertValueEqual(command(p, "qolpanel"), 1, "Open panel with valid foreign states");
            QoLPolishPack.Handler validMenu = (QoLPolishPack.Handler) p.containerMenu;
            try {
                c.assertValueEqual(slotTitle(validMenu, QoLPolishPack.WORLD_INSPECT_SLOT), "World Inspect: ON",
                    "Valid WorldInspect ON reflected accurately");
                c.assertValueEqual(slotTitle(validMenu, QoLPolishPack.ITEM_MAGNET_SLOT),
                    "Item Magnet: ON · Range 5 · xp_only", "Valid ItemMagnet settings reflected accurately");
                c.assertValueEqual(slotTitle(validMenu, QoLPolishPack.ENDER_POUCH_SLOT), "Ender Pouch: OFF",
                    "Valid EnderPouch OFF reflected accurately");
                c.assertValueEqual(slotTitle(validMenu, QoLPolishPack.COMMUNITY_ESSENTIALS_SLOT),
                    "Community QoL: Harvest ON · Doors OFF · Death ON",
                    "Valid CommunityEssentials doors OFF reflected accurately");
                c.assertFalse(hasGlint(validMenu, QoLPolishPack.COMMUNITY_ESSENTIALS_SLOT),
                    "Partial CommunityEssentials ON has no full-ON glint");
                // BountyBoard key must NOT have been created by read-only inspection.
                c.assertFalse(GameModes.state(p).contains(BountyBoard.STATE_KEY),
                    "Read-only inspection never creates missing bounty_board_v1");
                c.assertValueEqual(GameModes.state(p), validSnap,
                    "Read-only inspection never mutates valid foreign NBT");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            // Phase 2: Unknown/future NBT (format = 99 + sentinel keys) across all 8 keyed foreign mods.
            List<String> foreignKeys = List.of(
                WorldInspect.STATE_KEY,
                AutoToolSwap.STATE_KEY,
                CropHarvesterHoe.STATE_KEY,
                EnderPouch.STATE_KEY,
                ItemMagnet.STATE_KEY,
                BountyBoard.STATE_KEY,
                CommunityEssentials.STATE_KEY,
                TradeCycle.NBT_KEY
            );
            Map<String, CompoundTag> expectedForeign = new LinkedHashMap<>();
            for (String key : foreignKeys) {
                CompoundTag future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("future_sentinel", "preserve_" + key);
                future.putByte("enabled", (byte) 1);
                GameModes.state(p).put(key, future.copy());
                expectedForeign.put(key, future);
            }

            c.assertValueEqual(command(p, "qolpanel"), 1, "Open panel with unknown/future foreign NBT");
            QoLPolishPack.Handler lockedMenu = (QoLPolishPack.Handler) p.containerMenu;
            try {
                List<QoLPolishPack.Feature> keyedFeatures = List.of(
                    QoLPolishPack.Feature.WORLD_INSPECT,
                    QoLPolishPack.Feature.AUTO_TOOL_SWAP,
                    QoLPolishPack.Feature.CROP_HARVESTER,
                    QoLPolishPack.Feature.ENDER_POUCH,
                    QoLPolishPack.Feature.ITEM_MAGNET,
                    QoLPolishPack.Feature.BOUNTY_BOARD,
                    QoLPolishPack.Feature.COMMUNITY_ESSENTIALS,
                    QoLPolishPack.Feature.TRADE_CYCLE
                );
                for (QoLPolishPack.Feature f : keyedFeatures) {
                    String title = slotTitle(lockedMenu, f.slot);
                    c.assertTrue(lockedMenu.getSlot(f.slot).getItem().is(Items.IRON_BARS),
                        f.label + " shows Iron Bars when locked by future save");
                    c.assertFalse(hasGlint(lockedMenu, f.slot),
                        f.label + " has no glint when locked");
                    c.assertTrue(title.contains(QoLPolishPack.LOCKED_STATUS),
                        f.label + " displays Locked (newer save), got: " + title);
                    c.assertFalse(title.endsWith(": OFF"),
                        f.label + " must never falsely report OFF for newer save");
                    lockedMenu.clicked(f.slot, 0, ContainerInput.PICKUP, p);
                }
                c.assertValueEqual(slotTitle(lockedMenu, QoLPolishPack.DISPLAY_CRAFT_SLOT),
                    "Display Craft: Available", "DisplayCraft remains Available (entity tags only)");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            String text = QoLPolishPack.formatSummaryText(p, GameModes.Mode.SURVIVAL);
            c.assertValueEqual(command(p, "qolpanel text"), 1, "/qolpanel text handles locked foreign NBT cleanly");
            c.assertValueEqual(command(p, "qolpanel status"), 1, "/qolpanel status handles locked foreign NBT cleanly");
            for (String key : foreignKeys) {
                c.assertTrue(GameModes.state(p).getCompoundOrEmpty(key).equals(expectedForeign.get(key)),
                    "Foreign NBT key " + key + " preserved byte-for-byte untouched");
            }
            c.assertTrue(text.contains("World Inspect: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Auto Tool Swap: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Crop Harvester: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Ender Pouch: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Item Magnet: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Bounty Board: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Community QoL: " + QoLPolishPack.LOCKED_STATUS)
                && text.contains("Trade Cycle: " + QoLPolishPack.LOCKED_STATUS),
                "Summary text reports Locked (newer save) for all 8 locked foreign features");
            c.assertFalse(GameModes.state(p).contains(QoLPolishPack.STATE_KEY),
                "Reading locked foreign NBT does not create qol_polish_pack_v1");

            // Phase 3: BountyBoard in Creative mode reports Survival/Hardcore only without creating NBT.
            ServerPlayer cr = s.survivor("qol-cr", 6).player;
            GameModes.switchNow(cr, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(cr));
            s.await("Creative mode entry", 240, () ->
                GameModes.current(cr) == GameModes.Mode.CREATIVE
                    && GameModes.of(cr.level()) == GameModes.Mode.CREATIVE
                    && cr.isCreative(),
                () -> s.later(5, () -> {
                    if (cr.containerMenu != cr.inventoryMenu) cr.closeContainer();
                    GameModes.state(cr).remove(BountyBoard.STATE_KEY);
                    QoLPolishPack.FeatureStatus fs = QoLPolishPack.readFeatureStatus(
                        cr, GameModes.Mode.CREATIVE, QoLPolishPack.Feature.BOUNTY_BOARD, false);
                    c.assertValueEqual(fs.status(), "Survival/Hardcore only",
                        "BountyBoard in Creative reports Survival/Hardcore only");
                    c.assertFalse(fs.locked(), "Creative BountyBoard status is not marked locked");
                    c.assertFalse(GameModes.state(cr).contains(BountyBoard.STATE_KEY),
                        "Creative BountyBoard inspection creates no NBT key");
                    s.succeed();
                }));
        });
    }

    @GameTest(maxTicks = 1200)
    public void ownCompactModeIsolationDiskPersistenceAndFailClosedUnknownFormat(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivor("qol-persist", 2).player;

            // Toggle compact ON in Survival via /qolpanel compact.
            c.assertValueEqual(command(p, "qolpanel compact"), 1, "/qolpanel compact toggles ON in Survival");
            c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL), "Survival compact flag is ON");

            CompoundTag saved = GameModes.state(p).getCompoundOrEmpty(QoLPolishPack.STATE_KEY);
            Tag formatTag = saved.get(QoLPolishPack.KEY_FORMAT);
            c.assertTrue(formatTag instanceof IntTag fmt && fmt.value() == 1,
                "format field is strictly IntTag(1)");
            Tag survCompactTag = saved.getCompoundOrEmpty("survival").get(QoLPolishPack.KEY_COMPACT);
            c.assertTrue(survCompactTag instanceof ByteTag flag && flag.value() == (byte) 1,
                "survival.compact field is strictly ByteTag(1)");

            // Switch to real Hardcore realm and verify mode isolation.
            GameModes.switchNow(p, GameModes.Mode.HARDCORE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Hardcore mode entry", 240, () -> {
                boolean entered = GameModes.current(p) == GameModes.Mode.HARDCORE
                    && GameModes.of(p.level()) == GameModes.Mode.HARDCORE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(p.getUUID()),
                    "Hardcore transition stays pending until entry");
                return entered;
            }, () -> {
                c.assertFalse(QoLPolishPack.isCompact(p, GameModes.Mode.HARDCORE),
                    "Hardcore compact starts isolated at OFF while Survival is ON");
                c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL),
                    "Survival compact remains ON after entering Hardcore");

                // Toggle compact ON in Hardcore via Chest Menu button and verify short labels appear in place.
                c.assertValueEqual(command(p, "qolpanel"), 1, "Open /qolpanel in Hardcore");
                QoLPolishPack.Handler menu = (QoLPolishPack.Handler) p.containerMenu;
                try {
                    c.assertTrue(menu.getSlot(QoLPolishPack.COMPACT_SLOT).getItem().is(Items.MAP),
                        "Hardcore starts with Map (OFF)");
                    menu.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                    c.assertTrue(p.containerMenu == menu, "Hardcore toggle updates in place");
                    c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.HARDCORE),
                        "Hardcore compact toggled ON via menu");
                    c.assertTrue(menu.getSlot(QoLPolishPack.COMPACT_SLOT).getItem().is(Items.PAPER),
                        "Hardcore compact ON shows Paper");
                    c.assertTrue(hasGlint(menu, QoLPolishPack.COMPACT_SLOT), "Hardcore compact ON shows glint");
                    c.assertTrue(slotTitle(menu, QoLPolishPack.WORLD_INSPECT_SLOT).startsWith("Inspect: "),
                        "Compact ON switches menu title to short label");
                } finally {
                    if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                }

                // Turn Hardcore compact OFF via command and verify disk reload retains Survival=ON, Hardcore=OFF.
                c.assertValueEqual(command(p, "qolpanel compact off"), 1, "Turn Hardcore compact OFF");
                ServerPlayer reloaded = reloadDisk(p);
                c.assertTrue(QoLPolishPack.isCompact(reloaded, GameModes.Mode.SURVIVAL),
                    "Disk reload preserves Survival compact=ON");
                c.assertFalse(QoLPolishPack.isCompact(reloaded, GameModes.Mode.HARDCORE),
                    "Disk reload preserves Hardcore compact=OFF");
                CompoundTag diskTag = GameModes.state(reloaded).getCompoundOrEmpty(QoLPolishPack.STATE_KEY);
                c.assertTrue(diskTag.getCompoundOrEmpty("hardcore").get(QoLPolishPack.KEY_COMPACT) instanceof ByteTag hcFlag
                    && hcFlag.value() == (byte) 0, "hardcore.compact persisted strictly as ByteTag(0)");

                // Fail-closed unknown/future/malformed own state cases must be preserved byte-for-byte.
                CompoundTag futureFmt = new CompoundTag();
                futureFmt.putInt("format", 99);
                futureFmt.putString("future_key", "keep_me");

                CompoundTag unknownMode = new CompoundTag();
                unknownMode.putInt("format", 1);
                CompoundTag uMode = new CompoundTag();
                uMode.putByte("compact", (byte) 1);
                unknownMode.put("future_mode", uMode);

                CompoundTag extraSubKey = new CompoundTag();
                extraSubKey.putInt("format", 1);
                CompoundTag exMode = new CompoundTag();
                exMode.putByte("compact", (byte) 1);
                exMode.putByte("extra_flag", (byte) 1);
                extraSubKey.put("hardcore", exMode);

                CompoundTag fixedInt = new CompoundTag();
                fixedInt.putInt("format", 1);
                CompoundTag fiMode = new CompoundTag();
                fiMode.put("compact", IntTag.valueOf(1));
                fixedInt.put("hardcore", fiMode);

                CompoundTag fixedByte2 = new CompoundTag();
                fixedByte2.putInt("format", 1);
                CompoundTag fbMode = new CompoundTag();
                fbMode.put("compact", ByteTag.valueOf((byte) 2));
                fixedByte2.put("hardcore", fbMode);

                CompoundTag fixedStr = new CompoundTag();
                fixedStr.putInt("format", 1);
                CompoundTag fsMode = new CompoundTag();
                fsMode.put("compact", StringTag.valueOf("yes"));
                fixedStr.put("hardcore", fsMode);

                CompoundTag emptyActiveMode = new CompoundTag();
                emptyActiveMode.putInt("format", 1);
                emptyActiveMode.put("hardcore", new CompoundTag());

                CompoundTag emptyInactiveMode = new CompoundTag();
                emptyInactiveMode.putInt("format", 1);
                emptyInactiveMode.put("survival", new CompoundTag());

                List<Tag> malformedCases = List.of(
                    futureFmt, fixedInt, fixedByte2, fixedStr, unknownMode, extraSubKey,
                    emptyActiveMode, emptyInactiveMode, StringTag.valueOf("bad")
                );
                for (int i = 0; i < malformedCases.size(); i++) {
                    Tag bad = malformedCases.get(i);
                    GameModes.state(p).put(QoLPolishPack.STATE_KEY, bad.copy());
                    c.assertFalse(QoLPolishPack.writable(p), "Malformed case " + i + " rejected by writable()");
                    c.assertFalse(QoLPolishPack.isCompact(p, GameModes.Mode.HARDCORE),
                        "Malformed case " + i + " fails closed to false");
                    c.assertValueEqual(command(p, "qolpanel compact"), 0,
                        "Malformed case " + i + " refuses /qolpanel compact");
                    c.assertValueEqual(command(p, "qolpanel compact on"), 0,
                        "Malformed case " + i + " refuses /qolpanel compact on");
                    c.assertValueEqual(command(p, "qolpanel compact off"), 0,
                        "Malformed case " + i + " refuses /qolpanel compact off");

                    c.assertValueEqual(command(p, "qolpanel"), 1,
                        "Panel still opens read-only for malformed own state case " + i);
                    QoLPolishPack.Handler m = (QoLPolishPack.Handler) p.containerMenu;
                    try {
                        c.assertTrue(m.getSlot(QoLPolishPack.COMPACT_SLOT).getItem().is(Items.IRON_BARS),
                            "Malformed case " + i + " displays Iron Bars on compact button");
                        c.assertTrue(slotTitle(m, QoLPolishPack.COMPACT_SLOT).contains(QoLPolishPack.LOCKED_STATUS),
                            "Malformed case " + i + " displays Locked (newer save) on compact button");
                        m.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                    } finally {
                        if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                    }
                    c.assertValueEqual(GameModes.state(p).get(QoLPolishPack.STATE_KEY), bad,
                        "Malformed case " + i + " preserved byte-for-byte untouched");
                }

                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void sanitizationSpectatorSilenceRateLimitingGuardsAndQolCoexistence(GameTestHelper c) {
        run(c, s -> {
            // 1. Sanitization: §. pairs, stray §, ISO controls, Unicode FORMAT, and PUA U+E000..U+F8FF.
            String dirty = "§aHello§l \u202E\u200B\uE000\uE0A0\uF8FF\n\r\tWorld!§";
            c.assertValueEqual(QoLPolishPack.sanitize(dirty), "Hello World!",
                "Sanitizer strips §., stray §, ISO controls, FORMAT, and Bedrock PUA glyphs");
            String longEmoji = "§a" + "😀".repeat(140) + "\u202E\uE001";
            String capped = QoLPolishPack.capOverlay(longEmoji);
            c.assertValueEqual(capped.codePointCount(0, capped.length()), QoLPolishPack.MAX_OVERLAY_CODE_POINTS,
                "capOverlay enforces exact 120 Unicode code point cap without splitting surrogate pairs");
            assertCleanText(c, capped, "Capped overlay");
            for (int i = 0; i < capped.length(); i++) {
                char ch = capped.charAt(i);
                if (Character.isHighSurrogate(ch)) {
                    c.assertTrue(i + 1 < capped.length() && Character.isLowSurrogate(capped.charAt(i + 1)),
                        "High surrogate has matching low surrogate");
                    i++;
                } else {
                    c.assertFalse(Character.isLowSurrogate(ch), "No orphaned low surrogate");
                }
            }

            // 2. Refusal notice rate limiter (max 1 per 20 ticks).
            UUID rateId = UUID.randomUUID();
            c.assertTrue(QoLPolishPack.allowRefusalNotice(rateId, 1000L), "First refusal notice allowed");
            c.assertFalse(QoLPolishPack.allowRefusalNotice(rateId, 1001L), "Immediate repeat refusal suppressed");
            c.assertFalse(QoLPolishPack.allowRefusalNotice(rateId, 1019L), "19-tick repeat refusal suppressed");
            c.assertTrue(QoLPolishPack.allowRefusalNotice(rateId, 1020L), "20-tick boundary refusal allowed again");

            // 3. Spectator silence: all commands refused with ZERO chat or overlay messages.
            NativeSessionFixture.Joined joined = s.survivor("qol-guard", 2);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SPECTATOR);
            joined.wire.drain();
            c.assertValueEqual(command(p, "qolpanel"), 0, "Spectator refused /qolpanel");
            c.assertValueEqual(command(p, "qolpanel open"), 0, "Spectator refused /qolpanel open");
            c.assertValueEqual(command(p, "qolpanel text"), 0, "Spectator refused /qolpanel text");
            c.assertValueEqual(command(p, "qolpanel status"), 0, "Spectator refused /qolpanel status");
            c.assertValueEqual(command(p, "qolpanel compact"), 0, "Spectator refused /qolpanel compact");
            c.assertValueEqual(command(p, "qolpanel compact on"), 0, "Spectator refused /qolpanel compact on");
            c.assertValueEqual(command(p, "qolpanel compact off"), 0, "Spectator refused /qolpanel compact off");
            c.assertValueEqual(command(p, "qolpanel help"), 0, "Spectator refused /qolpanel help");
            c.assertFalse(QoLPolishPack.setCompact(p, true), "Spectator refused direct setCompact");
            c.assertTrue(drainMessages(joined, false).isEmpty(), "Spectator receives ZERO messages on refusal");
            p.setGameMode(GameType.SURVIVAL);

            // 4. Mismatched mode, corrupt mode string, and transition guards (with rate-limit check).
            String prevActive = GameModes.state(p).getStringOr("active", GameModes.Mode.SURVIVAL.name());
            try {
                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                joined.wire.drain();
                c.assertValueEqual(command(p, "qolpanel"), 0, "Mismatched mode refused /qolpanel");
                c.assertValueEqual(command(p, "qolpanel text"), 0, "Mismatched mode refused /qolpanel text");
                c.assertValueEqual(command(p, "qolpanel compact"), 0, "Mismatched mode refused /qolpanel compact");
                List<String> rateLimited = drainMessages(joined, false);
                c.assertTrue(rateLimited.size() <= 1,
                    "Repeated same-tick refusals rate-limited to at most 1 message, got " + rateLimited.size());

                GameModes.state(p).putString("active", "BOGUS_MODE");
                c.assertValueEqual(command(p, "qolpanel"), 0, "Corrupt mode string caught safely");
                c.assertValueEqual(command(p, "qolpanel text"), 0, "Corrupt mode string caught safely for text");
                c.assertValueEqual(command(p, "qolpanel compact"), 0, "Corrupt mode string caught safely for compact");

                // Non-string active tag (e.g. IntTag) fails safeMode/usable and returns 0 on all commands.
                GameModes.state(p).put("active", IntTag.valueOf(1));
                c.assertTrue(QoLPolishPack.safeMode(p) == null, "Non-string active tag returns null from safeMode()");
                c.assertFalse(QoLPolishPack.usable(p), "Non-string active tag fails usable()");
                c.assertValueEqual(command(p, "qolpanel"), 0, "Non-string active tag refuses /qolpanel");
                c.assertValueEqual(command(p, "qolpanel text"), 0, "Non-string active tag refuses /qolpanel text");
                c.assertValueEqual(command(p, "qolpanel summary"), 0, "Non-string active tag refuses /qolpanel summary");
                c.assertValueEqual(command(p, "qolpanel compact on"), 0, "Non-string active tag refuses /qolpanel compact on");
            } finally {
                GameModes.state(p).putString("active", prevActive);
            }

            GameModes.TRANSITIONS.add(p.getUUID());
            s.onClose(() -> GameModes.TRANSITIONS.remove(p.getUUID()));
            try {
                c.assertFalse(QoLPolishPack.usable(p), "Transition player refused by ServerMenu.allowed");
                c.assertValueEqual(command(p, "qolpanel"), 0, "Transition player cannot open /qolpanel");
            } finally {
                GameModes.TRANSITIONS.remove(p.getUUID());
            }

            // 5. Busy screen and non-empty cursor refuse /qolpanel AND /qolpanel compact commands without clobbering.
            CompoundTag beforeBusy = GameModes.state(p).copy();
            SimpleContainer otherBox = new SimpleContainer(27);
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, otherBox),
                Component.literal("Other Box")
            ));
            var existingMenu = p.containerMenu;
            try {
                c.assertValueEqual(command(p, "qolpanel"), 0, "Open screen blocks /qolpanel");
                c.assertValueEqual(command(p, "qolpanel compact"), 0, "Open screen blocks /qolpanel compact");
                c.assertValueEqual(command(p, "qolpanel compact on"), 0, "Open screen blocks /qolpanel compact on");
                c.assertValueEqual(command(p, "qolpanel compact off"), 0, "Open screen blocks /qolpanel compact off");
                c.assertTrue(p.containerMenu == existingMenu, "Existing open screen left undisturbed");
                c.assertValueEqual(GameModes.state(p), beforeBusy, "Open-screen command refusals mutate zero NBT");
            } finally {
                p.closeContainer();
            }

            p.inventoryMenu.setCarried(new ItemStack(Items.COBBLESTONE, 2));
            try {
                c.assertValueEqual(command(p, "qolpanel"), 0, "Carried cursor item blocks /qolpanel");
                c.assertValueEqual(command(p, "qolpanel compact"), 0, "Carried cursor item blocks /qolpanel compact");
                c.assertValueEqual(command(p, "qolpanel compact on"), 0, "Carried cursor item blocks /qolpanel compact on");
                c.assertValueEqual(command(p, "qolpanel compact off"), 0, "Carried cursor item blocks /qolpanel compact off");
                c.assertValueEqual(GameModes.state(p), beforeBusy, "Cursor-non-empty command refusals mutate zero NBT");
            } finally {
                p.inventoryMenu.setCarried(ItemStack.EMPTY);
            }

            // While /qolpanel itself is open, /qolpanel compact command refuses cleanly while COMPACT_SLOT click works in place.
            c.assertValueEqual(command(p, "qolpanel"), 1, "Open /qolpanel to verify command vs button compact behavior");
            QoLPolishPack.Handler openPanel = (QoLPolishPack.Handler) p.containerMenu;
            try {
                c.assertValueEqual(command(p, "qolpanel compact"), 0,
                    "/qolpanel compact command refused while /qolpanel screen is open");
                c.assertFalse(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL),
                    "Blocked /qolpanel compact command did not toggle compact");
                openPanel.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(p.containerMenu == openPanel, "COMPACT_SLOT click updates open panel in place");
                c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL),
                    "COMPACT_SLOT click toggles compact ON while /qolpanel is open");
                // Immediate second same-tick COMPACT_SLOT click must be debounced (keeps compact ON).
                openPanel.clicked(QoLPolishPack.COMPACT_SLOT, 0, ContainerInput.PICKUP, p);
                c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL),
                    "Immediate same-tick repeat COMPACT_SLOT click is debounced and keeps compact ON");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }
            // Reset back to OFF cleanly before section 6 checks /qol vs /qolpanel independence.
            c.assertValueEqual(command(p, "qolpanel compact off"), 1, "Reset compact back to OFF via command");
            c.assertFalse(QoLPolishPack.isCompact(p, GameModes.Mode.SURVIVAL),
                "Compact reset back to OFF before section 6");

            // 6. Zero collision between /qol (CommunityEssentials) and /qolpanel (QoLPolishPack).
            c.assertValueEqual(command(p, "qol"), 1, "CommunityEssentials /qol root still works");
            c.assertValueEqual(command(p, "qol harvest off"), 1, "CommunityEssentials /qol harvest off works");
            c.assertFalse(CommunityEssentials.toggleEnabled(p, CommunityEssentials.TOGGLE_HARVEST),
                "/qol harvest off mutated CommunityEssentials state");
            CompoundTag ceSnap = GameModes.state(p).getCompoundOrEmpty(CommunityEssentials.STATE_KEY).copy();

            c.assertValueEqual(command(p, "qolpanel compact on"), 1, "/qolpanel compact on works independently");
            c.assertValueEqual(GameModes.state(p).getCompoundOrEmpty(CommunityEssentials.STATE_KEY), ceSnap,
                "/qolpanel compact never touches community_essentials_v1");
            String afterHarvestOff = QoLPolishPack.formatSummaryText(p, GameModes.Mode.SURVIVAL);
            c.assertTrue(afterHarvestOff.contains("H:OFF"),
                "Compact /qolpanel summary accurately reflects /qol harvest off");

            c.assertValueEqual(command(p, "qol harvest on"), 1, "CommunityEssentials /qol harvest on restores default");

            // 7. Disconnected / stale player refused everywhere.
            joined.close();
            c.assertFalse(QoLPolishPack.isCurrentPlayer(p), "Disconnected player fails isCurrentPlayer");
            c.assertValueEqual(QoLPolishPack.open(p), 0, "Stale player cannot open /qolpanel");
            c.assertValueEqual(QoLPolishPack.textCommand(p), 0, "Stale player cannot run text command");
            c.assertValueEqual(QoLPolishPack.toggleCompactCommand(p), 0, "Stale player cannot toggle compact");
            c.assertValueEqual(QoLPolishPack.setCompactCommand(p, true), 0, "Stale player cannot set compact");
            c.assertValueEqual(QoLPolishPack.helpCommand(p), 0, "Stale player cannot run help");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void exactGameTypeMismatchRefusesAllCommandsWithZeroWrites(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.survivor("qol-gt", 2);
            ServerPlayer p = joined.player;
            Path saveFile = GameModes.savedPlayerFile(s.server, p.getUUID());
            CompoundTag survStateBefore = GameModes.state(p).copy();
            byte[] survDiskBefore = readFileOrNull(saveFile);

            try {
                // SURVIVAL + GameType.ADVENTURE mismatch.
                p.setGameMode(GameType.ADVENTURE);
                c.assertFalse(QoLPolishPack.usable(p), "SURVIVAL + ADVENTURE fails usable()");
                c.assertValueEqual(command(p, "qolpanel"), 0, "SURVIVAL + ADVENTURE refuses /qolpanel");
                c.assertValueEqual(command(p, "qolpanel text"), 0, "SURVIVAL + ADVENTURE refuses /qolpanel text");
                c.assertValueEqual(command(p, "qolpanel summary"), 0, "SURVIVAL + ADVENTURE refuses /qolpanel summary");
                c.assertValueEqual(command(p, "qolpanel compact on"), 0, "SURVIVAL + ADVENTURE refuses /qolpanel compact on");
                c.assertTrue(p.containerMenu == p.inventoryMenu, "SURVIVAL + ADVENTURE opens no GUI");
                c.assertValueEqual(GameModes.state(p), survStateBefore, "SURVIVAL + ADVENTURE mutates zero NBT");
                assertDiskSnapshotEqual(c, survDiskBefore, readFileOrNull(saveFile),
                    "SURVIVAL + ADVENTURE triggers zero disk saves");

                // SURVIVAL + GameType.CREATIVE mismatch.
                p.setGameMode(GameType.CREATIVE);
                c.assertFalse(QoLPolishPack.usable(p), "SURVIVAL + CREATIVE fails usable()");
                c.assertValueEqual(command(p, "qolpanel"), 0, "SURVIVAL + CREATIVE refuses /qolpanel");
                c.assertValueEqual(command(p, "qolpanel compact on"), 0, "SURVIVAL + CREATIVE refuses /qolpanel compact on");
                c.assertTrue(p.containerMenu == p.inventoryMenu, "SURVIVAL + CREATIVE opens no GUI");
                c.assertValueEqual(GameModes.state(p), survStateBefore, "SURVIVAL + CREATIVE mutates zero NBT");
                assertDiskSnapshotEqual(c, survDiskBefore, readFileOrNull(saveFile),
                    "SURVIVAL + CREATIVE triggers zero disk saves");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // Real CREATIVE mode checks: mismatch with SURVIVAL and ADVENTURE refused, exact CREATIVE succeeds.
            GameModes.switchNow(p, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(p));
            s.await("Creative mode entry for GameType test", 240, () ->
                GameModes.current(p) == GameModes.Mode.CREATIVE
                    && GameModes.of(p.level()) == GameModes.Mode.CREATIVE
                    && p.isCreative(),
                () -> s.later(5, () -> {
                    if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                    CompoundTag crStateBefore = GameModes.state(p).copy();
                    byte[] crDiskBefore = readFileOrNull(saveFile);

                    try {
                        p.setGameMode(GameType.SURVIVAL);
                        c.assertFalse(QoLPolishPack.usable(p), "CREATIVE + SURVIVAL fails usable()");
                        c.assertValueEqual(command(p, "qolpanel"), 0, "CREATIVE + SURVIVAL refuses /qolpanel");
                        c.assertValueEqual(command(p, "qolpanel text"), 0, "CREATIVE + SURVIVAL refuses /qolpanel text");
                        c.assertValueEqual(command(p, "qolpanel summary"), 0, "CREATIVE + SURVIVAL refuses /qolpanel summary");
                        c.assertValueEqual(command(p, "qolpanel compact on"), 0, "CREATIVE + SURVIVAL refuses /qolpanel compact on");
                        c.assertValueEqual(GameModes.state(p), crStateBefore, "CREATIVE + SURVIVAL mutates zero NBT");
                        assertDiskSnapshotEqual(c, crDiskBefore, readFileOrNull(saveFile),
                            "CREATIVE + SURVIVAL triggers zero disk saves");

                        p.setGameMode(GameType.ADVENTURE);
                        c.assertFalse(QoLPolishPack.usable(p), "CREATIVE + ADVENTURE fails usable()");
                        c.assertValueEqual(command(p, "qolpanel"), 0, "CREATIVE + ADVENTURE refuses /qolpanel");
                        c.assertValueEqual(command(p, "qolpanel text"), 0, "CREATIVE + ADVENTURE refuses /qolpanel text");
                        c.assertValueEqual(command(p, "qolpanel summary"), 0, "CREATIVE + ADVENTURE refuses /qolpanel summary");
                        c.assertValueEqual(command(p, "qolpanel compact on"), 0, "CREATIVE + ADVENTURE refuses /qolpanel compact on");
                        c.assertValueEqual(GameModes.state(p), crStateBefore, "CREATIVE + ADVENTURE mutates zero NBT");
                        assertDiskSnapshotEqual(c, crDiskBefore, readFileOrNull(saveFile),
                            "CREATIVE + ADVENTURE triggers zero disk saves");
                    } finally {
                        p.setGameMode(GameType.CREATIVE);
                    }

                    // Exact CREATIVE + GameType.CREATIVE succeeds cleanly.
                    c.assertTrue(QoLPolishPack.usable(p), "CREATIVE + CREATIVE passes usable()");
                    c.assertValueEqual(command(p, "qolpanel"), 1, "CREATIVE + CREATIVE opens /qolpanel");
                    c.assertTrue(p.containerMenu instanceof QoLPolishPack.Handler, "CREATIVE + CREATIVE opens Handler");
                    p.closeContainer();
                    c.assertValueEqual(command(p, "qolpanel summary"), 1, "CREATIVE + CREATIVE runs /qolpanel summary");
                    c.assertValueEqual(command(p, "qolpanel compact on"), 1, "CREATIVE + CREATIVE runs /qolpanel compact on");
                    c.assertTrue(QoLPolishPack.isCompact(p, GameModes.Mode.CREATIVE),
                        "CREATIVE + CREATIVE persists compact ON");

                    // Codex P2-03 operational availability checks in CREATIVE: AutoToolSwap ON -> Paused here (no glint),
                    // DisplayCraft lore explicitly notes Java only.
                    c.assertValueEqual(AutoToolSwap.setEnabled(p, true), 1, "Enable AutoToolSwap in Creative for status check");
                    c.assertValueEqual(command(p, "qolpanel compact off"), 1, "Disable compact for full status title check");
                    c.assertValueEqual(command(p, "qolpanel"), 1, "Open /qolpanel in Creative with AutoToolSwap ON");
                    QoLPolishPack.Handler crMenu = (QoLPolishPack.Handler) p.containerMenu;
                    try {
                        String atsTitle = slotTitle(crMenu, QoLPolishPack.AUTO_TOOL_SWAP_SLOT);
                        c.assertTrue(atsTitle.contains("ON · Paused here"),
                            "Creative AutoToolSwap ON shows 'ON · Paused here', got: " + atsTitle);
                        c.assertFalse(hasGlint(crMenu, QoLPolishPack.AUTO_TOOL_SWAP_SLOT),
                            "Paused Creative AutoToolSwap icon has no glint");
                        List<String> dcLore = slotLore(crMenu, QoLPolishPack.DISPLAY_CRAFT_SLOT);
                        c.assertTrue(dcLore.stream().anyMatch(l -> l.contains("Java only")),
                            "DisplayCraft lore notes Java only restriction, got: " + dcLore);
                    } finally {
                        if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                    }

                    s.succeed();
                }));
        });
    }

    @GameTest(maxTicks = 1200)
    public void survivalCombatLockShowsOnCombatLockedWithoutGlint(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivor("qol-clock", 2).player;
            p.setPermanentlyInvulnerable(false);
            boolean hit = p.hurtServer(p.level(), p.level().damageSources().generic(), 2.0F);
            c.assertTrue(hit && p.isAlive(), "Player takes nonfatal 1-heart damage to trigger EnderPouch combat lock");
            c.assertTrue(EnderPouch.combatLockRemaining(p, s.server.getTickCount()) > 0,
                "EnderPouch combat lock is active");

            c.assertValueEqual(command(p, "qolpanel"), 1, "Open /qolpanel while combat-locked");
            QoLPolishPack.Handler menu = (QoLPolishPack.Handler) p.containerMenu;
            try {
                String epTitle = slotTitle(menu, QoLPolishPack.ENDER_POUCH_SLOT);
                c.assertTrue(epTitle.contains("ON · Combat locked"),
                    "Combat-locked EnderPouch ON shows 'ON · Combat locked', got: " + epTitle);
                c.assertFalse(hasGlint(menu, QoLPolishPack.ENDER_POUCH_SLOT),
                    "Combat-locked EnderPouch icon has no glint");
            } finally {
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            }

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void refusalRateLimitPersistsAcrossReconnectWithinCooldown(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.survivor("qol-rlim", 2);
            ServerPlayer p = joined.player;
            UUID originalId = p.getUUID();

            // Trigger initial refusal via mismatched GameType and verify it emits exactly 1 refusal message.
            long firstRefusalTick = QoLPolishPack.currentTick(p);
            try {
                p.setGameMode(GameType.ADVENTURE);
                joined.wire.drain();
                c.assertValueEqual(command(p, "qolpanel"), 0, "Initial mismatched refusal returns 0");
                List<String> firstMsgs = drainMessages(joined, false);
                c.assertValueEqual(firstMsgs.size(), 1, "Initial refusal emits exactly 1 message");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // Immediately disconnect and reconnect within the 20-tick cooldown window.
            s.reconnect(joined, rejoined -> {
                ServerPlayer rp = rejoined.player;
                c.assertTrue(rp.getUUID().equals(originalId), "Reconnect retains same player UUID");
                long afterReconnectTick = QoLPolishPack.currentTick(rp);
                long elapsed = afterReconnectTick - firstRefusalTick;
                c.assertTrue(elapsed >= 0L && elapsed < QoLPolishPack.REFUSAL_COOLDOWN_TICKS,
                    "Reconnect completed within 20-tick cooldown window, elapsed=" + elapsed);

                try {
                    rp.setGameMode(GameType.ADVENTURE);
                    rejoined.wire.drain();
                    c.assertValueEqual(command(rp, "qolpanel"), 0, "Post-reconnect refusal still returns 0");
                    List<String> throttledMsgs = drainMessages(rejoined, false);
                    c.assertTrue(throttledMsgs.isEmpty(),
                        "Active 20-tick refusal rate-limit preserved across reconnect, got: " + throttledMsgs);
                } finally {
                    rp.setGameMode(GameType.SURVIVAL);
                }

                // Wait until >= 20 ticks have elapsed since the initial refusal and verify notice is allowed again.
                int waitTicks = (int) (QoLPolishPack.REFUSAL_COOLDOWN_TICKS - elapsed + 1L);
                s.later(waitTicks, () -> {
                    long expiredElapsed = QoLPolishPack.currentTick(rp) - firstRefusalTick;
                    c.assertTrue(expiredElapsed >= QoLPolishPack.REFUSAL_COOLDOWN_TICKS,
                        "Cooldown expired after wait, elapsed=" + expiredElapsed);
                    try {
                        rp.setGameMode(GameType.ADVENTURE);
                        rejoined.wire.drain();
                        c.assertValueEqual(command(rp, "qolpanel"), 0, "Post-cooldown refusal returns 0");
                        List<String> allowedMsgs = drainMessages(rejoined, false);
                        c.assertValueEqual(allowedMsgs.size(), 1,
                            "Refusal notice allowed again once >= 20 ticks elapsed");
                    } finally {
                        rp.setGameMode(GameType.SURVIVAL);
                    }
                    s.succeed();
                });
            });
        });
    }
}
