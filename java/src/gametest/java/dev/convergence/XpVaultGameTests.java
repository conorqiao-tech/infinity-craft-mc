package dev.convergence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Native connected sessions exercise XpVault math, persistence, mode isolation, crafting and menu guards. */
public class XpVaultGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 2300L;

    @SuppressWarnings("unused")
    private static TicketType nextTicket() {
        return new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
    }

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final List<Runnable> undo = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() { body.accept(this); }

        ServerPlayer survivor(String name, int x) {
            var p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            XpVault.setTotalXp(p, 0);
            GameModes.state(p).remove(XpVault.NBT_KEY);
            return p;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            var pos = c.absolutePos(new BlockPos(x, y, z));
            saved.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, Block.UPDATE_CLIENTS);
            return pos;
        }

        void onClose(Runnable action) { undo.add(action); }

        void await(String label, int remaining, BooleanSupplier ready, Runnable next) {
            if (ready.getAsBoolean()) { next.run(); return; }
            c.assertTrue(remaining > 0, label + " did not complete in time");
            later(1, () -> await(label, remaining - 1, ready, next));
        }

        @Override void cleanup() {
            RuntimeException problem = null;
            for (int i = undo.size() - 1; i >= 0; i--) {
                try { undo.get(i).run(); }
                catch (RuntimeException failure) {
                    if (problem == null) problem = failure;
                    else problem.addSuppressed(failure);
                }
            }
            var entries = new ArrayList<>(saved.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
            }
            if (problem != null) throw problem;
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static int count(ServerPlayer p, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            var stack = p.getInventory().getItem(i);
            if (stack.is(item)) total += stack.getCount();
        }
        return total;
    }

    private static List<ItemStack> snapshot(ServerPlayer p) {
        var copy = new ArrayList<ItemStack>(36);
        for (int i = 0; i < 36; i++) copy.add(p.getInventory().getItem(i).copy());
        return copy;
    }

    private static void unchanged(GameTestHelper c, ServerPlayer p, List<ItemStack> before, String message) {
        c.assertTrue(ItemStack.listMatches(before, snapshot(p)), message);
    }

    private static ItemStack tagged(Item item, int count) {
        var stack = new ItemStack(item, count);
        var tag = new CompoundTag();
        tag.putBoolean("server_item", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return stack;
    }

    private static BlockHitResult hitTop(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos).add(0, 0.5, 0), Direction.UP, pos, false);
    }

    private static XpVault.Handler menu(GameTestHelper c, ServerPlayer p) {
        c.assertTrue(p.containerMenu instanceof XpVault.Handler, "XP Vault opens its 27-slot ChestMenu");
        return (XpVault.Handler) p.containerMenu;
    }

    private static void seedVault(ServerPlayer p, GameModes.Mode mode, int amount) {
        var tag = new CompoundTag();
        tag.putInt("format", XpVault.FORMAT);
        tag.putInt("survival", mode == GameModes.Mode.SURVIVAL ? amount : 0);
        tag.putInt("hardcore", mode == GameModes.Mode.HARDCORE ? amount : 0);
        GameModes.state(p).put(XpVault.NBT_KEY, tag);
        PlayerPersistence.save(p);
    }

    private static ServerPlayer reloadDisk(ServerPlayer p) {
        try {
            return new CommonsGameTests().reloadDisk(p);
        } finally {
            p.getAdvancements().setPlayer(p);
        }
    }

    @GameTest(maxTicks = 1200)
    public void xpRoundTripConservationPersistenceAndCap(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("xpv-math", 2);

            // Exact vanilla curve check + 0-drift round-trip across levels 0, 1, 7, 15, 22, 30, 35.
            int[] levels = {0, 1, 7, 15, 22, 30, 35};
            for (int lv : levels) {
                p.setExperienceLevels(lv);
                p.setExperiencePoints(0);
                c.assertValueEqual(XpVault.xpNeededForNextLevel(lv), p.getXpNeededForNextLevel(),
                    "xpNeededForNextLevel matches vanilla at level " + lv);
                int exact = XpVault.xpForLevel(lv);
                XpVault.setTotalXp(p, exact);
                c.assertValueEqual(p.experienceLevel, lv, "Exact level restored for level " + lv);
                c.assertValueEqual(XpVault.totalXp(p), exact, "Zero drift at exact level " + lv);

                if (lv > 0) {
                    var dep = XpVault.depositAll(p);
                    c.assertValueEqual(dep.outcome(), XpVault.Outcome.OK, "Deposit all succeeds at level " + lv);
                    c.assertValueEqual(dep.moved(), exact, "Exact points deposited for level " + lv);
                    c.assertValueEqual(XpVault.totalXp(p), 0, "Player bar cleared after deposit all");
                    var wd = XpVault.withdrawAll(p);
                    c.assertValueEqual(wd.outcome(), XpVault.Outcome.OK, "Withdraw all succeeds at level " + lv);
                    c.assertValueEqual(wd.moved(), exact, "Exact points withdrawn for level " + lv);
                    c.assertValueEqual(XpVault.totalXp(p), exact, "Zero drift after round-trip at level " + lv);
                    c.assertValueEqual(p.experienceLevel, lv, "Exact level matches after round-trip at level " + lv);
                }

                // Also test partial progress near top of level.
                int partial = exact + Math.max(0, XpVault.xpNeededForNextLevel(lv) - 1);
                XpVault.setTotalXp(p, partial);
                c.assertValueEqual(XpVault.totalXp(p), partial, "Zero drift for partial progress at level " + lv);
                var depP = XpVault.depositAll(p);
                c.assertValueEqual(depP.moved(), partial, "Exact partial deposit at level " + lv);
                var wdP = XpVault.withdrawAll(p);
                c.assertValueEqual(wdP.moved(), partial, "Exact partial withdraw at level " + lv);
                c.assertValueEqual(XpVault.totalXp(p), partial, "Zero drift after partial round-trip at level " + lv);
            }

            // Deposit 1 Level & Withdraw 1 Level conserve exact XP.
            int startXp = XpVault.xpForLevel(15) + 10;
            XpVault.setTotalXp(p, startXp);
            var dep1 = XpVault.depositOneLevel(p);
            c.assertValueEqual(dep1.moved(), 10, "Deposit 1 level first drains partial progress");
            c.assertValueEqual(XpVault.totalXp(p) + dep1.balance(), startXp, "Total XP conserved on partial deposit");
            var dep2 = XpVault.depositOneLevel(p);
            c.assertValueEqual(dep2.moved(), XpVault.xpNeededForNextLevel(14), "Deposit 1 level moves full top level");
            c.assertValueEqual(XpVault.totalXp(p) + dep2.balance(), startXp, "Total XP conserved on full level deposit");
            var wd1 = XpVault.withdrawOneLevel(p);
            c.assertValueEqual(wd1.moved(), XpVault.xpNeededForNextLevel(14), "Withdraw 1 level restores exact next level");
            c.assertValueEqual(XpVault.totalXp(p) + wd1.balance(), startXp, "Total XP conserved on withdraw 1 level");

            // Disk persistence across simulated reload.
            var reloaded = reloadDisk(p);
            c.assertValueEqual(XpVault.balance(reloaded, GameModes.Mode.SURVIVAL), XpVault.balance(p, GameModes.Mode.SURVIVAL),
                "Vault balance survives disk reload");
            var savedTag = GameModes.state(reloaded).getCompound(XpVault.NBT_KEY).orElseThrow();
            c.assertValueEqual(savedTag.getIntOr("format", 0), XpVault.FORMAT, "Saved NBT records format = 1");

            // 50,000 cap clamping.
            XpVault.withdrawAll(p);
            XpVault.setTotalXp(p, XpVault.MAX_XP + 500);
            var capped = XpVault.depositAll(p);
            c.assertValueEqual(capped.outcome(), XpVault.Outcome.OK, "Deposit all clamps cleanly at 50,000 cap");
            c.assertValueEqual(capped.moved(), XpVault.MAX_XP, "Only 50,000 XP moves into vault");
            c.assertValueEqual(capped.balance(), XpVault.MAX_XP, "Vault balance stops at 50,000");
            c.assertValueEqual(XpVault.totalXp(p), 500, "Overflow 500 XP remains on the player");
            var fullRefusal = XpVault.depositAll(p);
            c.assertValueEqual(fullRefusal.outcome(), XpVault.Outcome.VAULT_FULL, "Full vault refuses further deposits");
            c.assertValueEqual(XpVault.totalXp(p), 500, "Refusal preserves remaining 500 XP");
            var exactOverCap = XpVault.depositExact(p, 100);
            c.assertValueEqual(exactOverCap.outcome(), XpVault.Outcome.VAULT_FULL, "Exact deposit over cap refuses");
            c.assertValueEqual(XpVault.totalXp(p), 500, "Exact over-cap refusal leaves player XP intact");
            c.assertValueEqual(XpVault.depositExact(p, 0).outcome(), XpVault.Outcome.INSUFFICIENT_XP, "Zero deposit rejected");
            c.assertValueEqual(XpVault.withdrawExact(p, -5).outcome(), XpVault.Outcome.INSUFFICIENT_XP, "Negative withdraw rejected");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void modeIsolationRefusalsAndFutureFormatPreservation(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("xpv-modes", 2);
            var hc = s.survivor("xpv-hc", 5);
            var level = c.getLevel();

            // Survival balance.
            XpVault.setTotalXp(p, 200);
            c.assertValueEqual(XpVault.depositAll(p).moved(), 200, "Survival deposit succeeds");
            c.assertValueEqual(XpVault.balance(p, GameModes.Mode.SURVIVAL), 200, "Survival holds 200 XP");
            c.assertValueEqual(XpVault.balance(p, GameModes.Mode.HARDCORE), 0, "Hardcore balance remains 0");

            // Refusals: Creative, Hub, Adventure mode tags, GameType.ADVENTURE, Spectator, transition, stale player.
            var root = GameModes.state(p);
            var active = root.getStringOr("active", "SURVIVAL");
            try {
                for (String blockedMode : List.of("CREATIVE", "HUB", "MINIGAMES", "ADVENTURE")) {
                    root.putString("active", blockedMode);
                    c.assertFalse(XpVault.usable(p), blockedMode + " mode is refused");
                    c.assertFalse(XpVault.open(p, null), blockedMode + " cannot open XP Vault");
                    c.assertValueEqual(XpVault.depositAll(p).outcome(), XpVault.Outcome.REFUSED, blockedMode + " deposit refused");
                    c.assertValueEqual(XpVault.withdrawAll(p).outcome(), XpVault.Outcome.REFUSED, blockedMode + " withdraw refused");
                }
            } finally {
                root.putString("active", active);
            }

            p.setGameMode(GameType.ADVENTURE);
            c.assertFalse(XpVault.usable(p), "GameType.ADVENTURE is refused");
            c.assertValueEqual(XpVault.withdrawAll(p).outcome(), XpVault.Outcome.REFUSED, "Adventure withdraw refused");
            p.setGameMode(GameType.SPECTATOR);
            c.assertFalse(XpVault.usable(p), "Spectator is refused");
            p.setGameMode(GameType.SURVIVAL);

            GameModes.TRANSITIONS.add(p.getUUID());
            try {
                c.assertFalse(XpVault.usable(p), "Player in mode transition is refused");
                c.assertFalse(XpVault.open(p, null), "Transition player cannot open XP Vault");
            } finally {
                GameModes.TRANSITIONS.remove(p.getUUID());
            }

            var stale = new ServerPlayer(s.server, level, p.getGameProfile(), p.clientInformation());
            try {
                c.assertFalse(XpVault.usable(stale), "Stale player instance is refused");
                c.assertValueEqual(XpVault.withdrawAll(stale).outcome(), XpVault.Outcome.REFUSED, "Stale withdraw refused");
            } finally {
                // Constructing a same-UUID ServerPlayer rebinds PlayerAdvancements.player to the stale instance.
                p.getAdvancements().setPlayer(p);
            }
            c.assertValueEqual(XpVault.balance(p, GameModes.Mode.SURVIVAL), 200, "Refusals never alter Survival balance");

            // Future format = 2 compound is preserved completely untouched.
            var future = new CompoundTag();
            future.putInt("format", 2);
            future.putInt("survival", 777);
            future.putString("future_note", "preserve-me");
            root.put(XpVault.NBT_KEY, future);
            XpVault.setTotalXp(p, 50);
            c.assertFalse(XpVault.formatWritable(p), "Future format is read-only");
            c.assertFalse(XpVault.open(p, null), "Future format refuses menu open");
            c.assertValueEqual(XpVault.depositAll(p).outcome(), XpVault.Outcome.UNSUPPORTED_FORMAT, "Future format refuses deposit");
            c.assertValueEqual(XpVault.withdrawAll(p).outcome(), XpVault.Outcome.UNSUPPORTED_FORMAT, "Future format refuses withdraw");
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.UNSUPPORTED_FORMAT, "Future format refuses bottle XP");
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.UNSUPPORTED_FORMAT, "Future format refuses extract");
            var preserved = root.getCompound(XpVault.NBT_KEY).orElseThrow();
            c.assertValueEqual(preserved.getIntOr("format", 0), 2, "Future format number preserved");
            c.assertValueEqual(preserved.getIntOr("survival", 0), 777, "Future survival value preserved");
            c.assertValueEqual(preserved.getStringOr("future_note", ""), "preserve-me", "Future extra field preserved");
            c.assertValueEqual(XpVault.totalXp(p), 50, "Player XP unchanged on future format refusal");

            // Non-compound tag is also preserved untouched.
            root.putString(XpVault.NBT_KEY, "corrupt-marker");
            c.assertFalse(XpVault.formatWritable(p), "Non-compound tag is non-writable");
            c.assertValueEqual(XpVault.depositAll(p).outcome(), XpVault.Outcome.UNSUPPORTED_FORMAT, "Non-compound tag refuses mutation");
            c.assertValueEqual(root.getStringOr(XpVault.NBT_KEY, ""), "corrupt-marker", "Non-compound tag preserved untouched");

            // Real Hardcore realm isolation.
            GameModes.switchNow(hc, GameModes.Mode.HARDCORE, null);
            s.onClose(() -> GameModes.cancelPending(hc));
            s.await("Hardcore realm entry", 240, () -> {
                boolean entered = GameModes.current(hc) == GameModes.Mode.HARDCORE
                    && GameModes.of(hc.level()) == GameModes.Mode.HARDCORE;
                c.assertTrue(entered || GameModes.PENDING.containsKey(hc.getUUID()),
                    "Hardcore entry request is still pending");
                return entered;
            }, () -> {
                seedVault(hc, GameModes.Mode.SURVIVAL, 1234);
                XpVault.setTotalXp(hc, 90);
                var hcDep = XpVault.depositAll(hc);
                c.assertValueEqual(hcDep.outcome(), XpVault.Outcome.OK, "Hardcore deposit succeeds");
                c.assertValueEqual(hcDep.moved(), 90, "Hardcore deposits 90 XP");
                c.assertValueEqual(XpVault.balance(hc, GameModes.Mode.HARDCORE), 90, "Hardcore holds 90 XP");
                c.assertValueEqual(XpVault.balance(hc, GameModes.Mode.SURVIVAL), 1234, "Survival balance stays untouched during Hardcore deposit");
                var hcWd = XpVault.withdrawAll(hc);
                c.assertValueEqual(hcWd.moved(), 90, "Hardcore withdraw returns only Hardcore XP");
                c.assertValueEqual(XpVault.balance(hc, GameModes.Mode.SURVIVAL), 1234, "Survival balance stays untouched after Hardcore withdraw");
                GameModes.switchNow(hc, GameModes.Mode.SURVIVAL, null);
                s.succeed();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void bottleXpAtomicCrafting(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("xpv-bottle", 2);
            var inv = p.getInventory();

            // Insufficient stored XP.
            seedVault(p, GameModes.Mode.SURVIVAL, XpVault.BOTTLE_XP_COST - 1);
            inv.setItem(0, new ItemStack(Items.GLASS_BOTTLE, 1));
            var snap = snapshot(p);
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.INSUFFICIENT_XP, "Less than 11 stored XP refuses bottling");
            unchanged(c, p, snap, "Insufficient XP refusal leaves bottles intact");

            // Missing bottle.
            seedVault(p, GameModes.Mode.SURVIVAL, 50);
            inv.clearContent();
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.MISSING_BOTTLE, "Missing bottle refuses bottling");
            c.assertValueEqual(XpVault.balance(p), 50, "Missing bottle spends no XP");

            // Custom-named bottle.
            var namedBottle = new ItemStack(Items.GLASS_BOTTLE);
            namedBottle.set(DataComponents.CUSTOM_NAME, Component.literal("Keepsake Bottle"));
            inv.setItem(0, namedBottle);
            snap = snapshot(p);
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.MISSING_BOTTLE, "Custom-named bottle is refused");
            unchanged(c, p, snap, "Custom-named bottle stays untouched");

            // Custom-data bottle.
            inv.setItem(0, tagged(Items.GLASS_BOTTLE, 1));
            snap = snapshot(p);
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.MISSING_BOTTLE, "Custom-data bottle is refused");
            unchanged(c, p, snap, "Custom-data bottle stays untouched");

            // Oversized glass bottle stack.
            inv.setItem(0, new ItemStack(Items.GLASS_BOTTLE, 65));
            snap = snapshot(p);
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.OVERSIZED, "Oversized glass bottle stack is refused");
            unchanged(c, p, snap, "Oversized glass bottle stack stays untouched");

            // Oversized experience bottle stack.
            inv.setItem(0, new ItemStack(Items.GLASS_BOTTLE, 1));
            inv.setItem(1, new ItemStack(Items.EXPERIENCE_BOTTLE, 65));
            snap = snapshot(p);
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.OVERSIZED, "Oversized experience bottle stack is refused");
            unchanged(c, p, snap, "Oversized experience bottle stack stays untouched");

            // Full inventory with 2 bottles refuses with NO_ROOM and zero loss.
            inv.clearContent();
            inv.setItem(0, new ItemStack(Items.GLASS_BOTTLE, 2));
            for (int i = 1; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            snap = snapshot(p);
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.NO_ROOM, "Full inventory without freed slot refuses");
            unchanged(c, p, snap, "NO_ROOM refusal loses nothing");
            c.assertValueEqual(XpVault.balance(p), 50, "NO_ROOM refusal spends no XP");

            // Exact-fit single bottle in full inventory succeeds (frees its slot for the Experience Bottle).
            inv.setItem(0, new ItemStack(Items.GLASS_BOTTLE, 1));
            c.assertValueEqual(XpVault.bottleXp(p), XpVault.Outcome.OK, "Exact-fit single bottle succeeds in full inventory");
            c.assertValueEqual(count(p, Items.GLASS_BOTTLE), 0, "Glass bottle consumed");
            c.assertValueEqual(count(p, Items.EXPERIENCE_BOTTLE), 1, "Experience bottle placed in freed slot");
            c.assertValueEqual(XpVault.balance(p), 50 - XpVault.BOTTLE_XP_COST, "Exactly 11 stored XP deducted");

            // Persistence check.
            var reloaded = reloadDisk(p);
            c.assertValueEqual(XpVault.balance(reloaded, GameModes.Mode.SURVIVAL), 50 - XpVault.BOTTLE_XP_COST,
                "Post-bottle balance persists to disk");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void bookExtractorMovesNonCurseKeepsCursesAndRefusesUnsafeItems(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("xpv-extract", 2);
            var inv = p.getInventory();
            var enchReg = p.level().registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
            var sharpness = enchReg.getOrThrow(Enchantments.SHARPNESS);
            var unbreaking = enchReg.getOrThrow(Enchantments.UNBREAKING);
            var vanishing = enchReg.getOrThrow(Enchantments.VANISHING_CURSE);

            // Reject convergence:* custom item.
            seedVault(p, GameModes.Mode.SURVIVAL, 100);
            var convSword = new ItemStack(Convergence.ITEMS.get("convergence:sword"));
            convSword.enchant(sharpness, 5);
            inv.setItem(0, convSword);
            inv.setItem(1, new ItemStack(Items.BOOK, 1));
            var snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.NO_ELIGIBLE_ITEM,
                "convergence:* items are rejected");
            unchanged(c, p, snap, "convergence:* sword untouched");

            // Reject CUSTOM_DATA vanilla item.
            var customSword = tagged(Items.DIAMOND_SWORD, 1);
            customSword.enchant(sharpness, 3);
            inv.setItem(0, customSword);
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.NO_ELIGIBLE_ITEM,
                "CUSTOM_DATA items are rejected");
            unchanged(c, p, snap, "CUSTOM_DATA sword untouched");

            // Reject curse-only item.
            var cursedOnly = new ItemStack(Items.IRON_SWORD);
            cursedOnly.enchant(vanishing, 1);
            inv.setItem(0, cursedOnly);
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.NO_ELIGIBLE_ITEM,
                "Curse-only items are rejected");
            unchanged(c, p, snap, "Curse-only sword untouched");

            // Reject already ENCHANTED_BOOK.
            var alreadyBook = new ItemStack(Items.ENCHANTED_BOOK);
            var storedMut = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            storedMut.set(sharpness, 2);
            alreadyBook.set(DataComponents.STORED_ENCHANTMENTS, storedMut.toImmutable());
            inv.setItem(0, alreadyBook);
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.NO_ELIGIBLE_ITEM,
                "Already enchanted books are rejected");
            unchanged(c, p, snap, "Existing enchanted book untouched");

            // Reject stacked gear.
            var stackedSword = new ItemStack(Items.IRON_SWORD, 2);
            stackedSword.enchant(sharpness, 2);
            inv.setItem(0, stackedSword);
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.STACKED_GEAR,
                "Stacked enchanted gear is rejected");
            unchanged(c, p, snap, "Stacked gear untouched");

            // Reject named / custom-data / oversized books.
            var validSword = new ItemStack(Items.DIAMOND_SWORD);
            validSword.enchant(sharpness, 4);
            validSword.enchant(unbreaking, 3);
            validSword.enchant(vanishing, 1);
            inv.setItem(0, validSword.copy());
            var namedBook = new ItemStack(Items.BOOK);
            namedBook.set(DataComponents.CUSTOM_NAME, Component.literal("Diary"));
            inv.setItem(1, namedBook);
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.MISSING_BOOK,
                "Named book is rejected");
            unchanged(c, p, snap, "Named book rejection changes nothing");

            inv.setItem(1, tagged(Items.BOOK, 1));
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.MISSING_BOOK,
                "Custom-data book is rejected");

            inv.setItem(1, new ItemStack(Items.BOOK, 65));
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.OVERSIZED,
                "Oversized book stack is rejected");

            // Full inventory with 2 books refuses atomically.
            inv.clearContent();
            inv.setItem(0, validSword.copy());
            inv.setItem(1, new ItemStack(Items.BOOK, 2));
            for (int i = 2; i < 36; i++) inv.setItem(i, new ItemStack(Items.DIRT, 64));
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.NO_ROOM,
                "Full inventory with no freed slot refuses extraction");
            unchanged(c, p, snap, "Full inventory refusal loses/dupes nothing");
            c.assertValueEqual(XpVault.balance(p), 100, "Refusal spends no XP");

            // Exact-fit single book succeeds: moves non-curse enchantments to ENCHANTED_BOOK, keeps curse on sword.
            inv.setItem(1, new ItemStack(Items.BOOK, 1));
            var res = XpVault.extractEnchantments(p);
            c.assertValueEqual(res.outcome(), XpVault.Outcome.OK, "Exact-fit book extraction succeeds");
            c.assertValueEqual(res.count(), 2, "Extracted both non-curse enchantments");
            c.assertValueEqual(res.source(), "vault", "Vault XP used first");
            c.assertValueEqual(XpVault.balance(p), 100 - XpVault.EXTRACT_XP_COST, "30 XP deducted from vault");
            c.assertValueEqual(count(p, Items.BOOK), 0, "Plain book consumed");
            c.assertValueEqual(count(p, Items.ENCHANTED_BOOK), 1, "One enchanted book produced");
            var swordAfter = inv.getItem(0);
            var swordEnch = swordAfter.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY);
            c.assertValueEqual(swordEnch.getLevel(sharpness), 0, "Sharpness stripped from sword");
            c.assertValueEqual(swordEnch.getLevel(unbreaking), 0, "Unbreaking stripped from sword");
            c.assertValueEqual(swordEnch.getLevel(vanishing), 1, "Curse of Vanishing stays on sword");
            var bookAfter = inv.getItem(1);
            c.assertTrue(bookAfter.is(Items.ENCHANTED_BOOK), "Extracted book sits in freed slot");
            var bookEnch = bookAfter.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY);
            c.assertValueEqual(bookEnch.getLevel(sharpness), 4, "Book stores Sharpness IV");
            c.assertValueEqual(bookEnch.getLevel(unbreaking), 3, "Book stores Unbreaking III");
            c.assertValueEqual(bookEnch.getLevel(vanishing), 0, "Curse was NOT copied to book");

            // Selected hotbar slot preferred, and falls back to player bar XP when vault < 30.
            inv.clearContent();
            seedVault(p, GameModes.Mode.SURVIVAL, 10);
            XpVault.setTotalXp(p, 45);
            var bagPick = new ItemStack(Items.IRON_PICKAXE);
            bagPick.enchant(unbreaking, 1);
            var hotbarPick = new ItemStack(Items.DIAMOND_PICKAXE);
            hotbarPick.enchant(unbreaking, 3);
            inv.setItem(0, bagPick);
            inv.setItem(4, hotbarPick);
            inv.setSelectedSlot(4);
            inv.setItem(10, new ItemStack(Items.BOOK, 1));
            var barRes = XpVault.extractEnchantments(p);
            c.assertValueEqual(barRes.outcome(), XpVault.Outcome.OK, "Extraction falls back to player bar XP");
            c.assertValueEqual(barRes.source(), "bar", "Reports bar XP source");
            c.assertValueEqual(XpVault.balance(p), 10, "Vault XP untouched when < 30");
            c.assertValueEqual(XpVault.totalXp(p), 15, "30 XP deducted from player bar");
            c.assertFalse(inv.getItem(4).has(DataComponents.ENCHANTMENTS), "ENCHANTMENTS component cleared when no curse remains");
            c.assertValueEqual(inv.getItem(0).getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).getLevel(unbreaking),
                1, "Unselected pickaxe was untouched");

            // Insufficient XP when both vault and bar < 30.
            XpVault.setTotalXp(p, 29);
            inv.setItem(10, new ItemStack(Items.BOOK, 1));
            snap = snapshot(p);
            c.assertValueEqual(XpVault.extractEnchantments(p).outcome(), XpVault.Outcome.INSUFFICIENT_XP,
                "Refuses when neither vault nor bar has 30 XP");
            unchanged(c, p, snap, "Insufficient XP refusal leaves items untouched");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 1200)
    public void menuSecurityGuardsTableAndCommandFallback(GameTestHelper c) {
        run(c, s -> {
            var p = s.survivor("xpv-menu", 2);
            var other = s.survivor("xpv-other", 6);
            var table = s.set(2, 2, 4, Blocks.ENCHANTING_TABLE.defaultBlockState());
            var level = c.getLevel();
            XpVault.setTotalXp(p, 100);

            // Non-sneak, non-empty main hand, and non-empty offhand return PASS.
            c.assertValueEqual(XpVault.use(p, level, InteractionHand.MAIN_HAND, hitTop(table)), InteractionResult.PASS,
                "Non-sneak right-click passes through");
            p.setShiftKeyDown(true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK));
            c.assertValueEqual(XpVault.use(p, level, InteractionHand.MAIN_HAND, hitTop(table)), InteractionResult.PASS,
                "Non-empty main hand passes through");
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            p.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.TORCH));
            c.assertValueEqual(XpVault.use(p, level, InteractionHand.MAIN_HAND, hitTop(table)), InteractionResult.PASS,
                "Non-empty offhand passes through");
            p.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);

            // Sneak + empty hands opens 27-slot XP Vault.
            c.assertValueEqual(XpVault.use(p, level, InteractionHand.MAIN_HAND, hitTop(table)), InteractionResult.SUCCESS_SERVER,
                "Sneak + empty hands opens XP Vault");
            var handler = menu(c, p);
            c.assertTrue(handler.getSlot(XpVault.BALANCE).getItem().is(Items.EXPERIENCE_BOTTLE), "Balance slot shows Experience Bottle");

            // Polymer check recognizes the handled interaction.
            boolean polymerHandled = eu.pb4.polymer.core.api.block.PolymerBlockUtils.POLYMER_BLOCK_INTERACTION_CHECK
                .invoker().isPolymerBlockInteraction(level.getBlockState(table), p, InteractionHand.MAIN_HAND,
                    ItemStack.EMPTY, level, hitTop(table), InteractionResult.SUCCESS_SERVER);
            c.assertTrue(polymerHandled, "Polymer interaction check recognizes handled Enchanting Table open");

            // Foreign click blocked.
            handler.clicked(XpVault.DEPOSIT_ALL, 0, ContainerInput.PICKUP, other);
            c.assertValueEqual(XpVault.totalXp(p), 100, "Foreign click cannot deposit owner XP");
            c.assertValueEqual(XpVault.balance(p), 0, "Vault stays empty after foreign click");

            // Unsupported click types, outside clicks and non-empty cursor blocked; icons non-stealable.
            for (var input : List.of(ContainerInput.SWAP, ContainerInput.CLONE, ContainerInput.THROW,
                ContainerInput.PICKUP_ALL, ContainerInput.QUICK_CRAFT)) {
                handler.clicked(XpVault.DEPOSIT_ALL, 0, input, p);
            }
            handler.clicked(-999, 0, ContainerInput.PICKUP, p);
            handler.setCarried(new ItemStack(Items.DIRT));
            handler.clicked(XpVault.DEPOSIT_ALL, 0, ContainerInput.PICKUP, p);
            handler.setCarried(ItemStack.EMPTY);
            c.assertValueEqual(XpVault.totalXp(p), 100, "Blocked click types and cursor do not mutate XP");
            handler.clicked(XpVault.BALANCE, 0, ContainerInput.PICKUP, p);
            c.assertTrue(handler.getCarried().isEmpty(), "Menu icons cannot be picked up");
            c.assertTrue(handler.getSlot(XpVault.BALANCE).getItem().is(Items.EXPERIENCE_BOTTLE), "Balance icon remains in slot 13");

            // Distance > 8 blocks closes screen.
            var savedPos = p.position();
            p.setPos(savedPos.x + 12, savedPos.y, savedPos.z);
            handler.clicked(XpVault.DEPOSIT_ALL, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Moving > 8 blocks closes XP Vault");
            c.assertValueEqual(XpVault.balance(p), 0, "Out-of-range click does nothing");
            p.setPos(savedPos.x, savedPos.y, savedPos.z);

            // Broken/removed Enchanting Table closes screen.
            c.assertTrue(XpVault.open(p, table), "Re-open XP Vault at table");
            handler = menu(c, p);
            level.setBlock(table, Blocks.AIR.defaultBlockState(), QUIET);
            handler.clicked(XpVault.DEPOSIT_ALL, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Breaking table closes XP Vault");
            c.assertValueEqual(XpVault.balance(p), 0, "Broken-table click does nothing");

            // Replaced connection cannot click an old screen.
            s.set(2, 2, 4, Blocks.ENCHANTING_TABLE.defaultBlockState());
            c.assertTrue(XpVault.open(p, table), "Re-open XP Vault for connection check");
            handler = menu(c, p);
            var oldConn = p.connection;
            var staleConn = new NativePlayConnection(level.registryAccess());
            try {
                p.connection = new ServerGamePacketListenerImpl(
                    s.server, staleConn.connection, p, CommonListenerCookie.createInitial(p.getGameProfile(), false));
                handler.clicked(XpVault.DEPOSIT_ALL, 0, ContainerInput.PICKUP, p);
                c.assertValueEqual(XpVault.balance(p), 0, "Replaced connection cannot click old screen");
            } finally {
                p.connection = oldConn;
                staleConn.channel.finishAndReleaseAll();
                p.closeContainer();
            }

            // /xpvault command fallback works without any table (great for Bedrock/iPad).
            var src = p.createCommandSourceStack();
            try {
                c.assertValueEqual(GameTestCommands.execute(s.server, "xpvault deposit 40", src), 1, "/xpvault deposit 40 succeeds");
                c.assertValueEqual(XpVault.balance(p), 40, "40 XP stored via command");
                c.assertValueEqual(XpVault.totalXp(p), 60, "60 XP remains on player");
                c.assertValueEqual(GameTestCommands.execute(s.server, "xpvault balance", src), 1, "/xpvault balance succeeds");
                c.assertValueEqual(GameTestCommands.execute(s.server, "xpvault withdraw 15", src), 1, "/xpvault withdraw 15 succeeds");
                c.assertValueEqual(XpVault.balance(p), 25, "25 XP remains in vault");
                c.assertValueEqual(XpVault.totalXp(p), 75, "75 XP on player");
                c.assertValueEqual(GameTestCommands.execute(s.server, "xpvault deposit all", src), 1, "/xpvault deposit all succeeds");
                c.assertValueEqual(XpVault.balance(p), 100, "100 XP stored after deposit all");
                c.assertValueEqual(GameTestCommands.execute(s.server, "xpvault withdraw all", src), 1, "/xpvault withdraw all succeeds");
                c.assertValueEqual(XpVault.totalXp(p), 100, "100 XP restored after withdraw all");
                c.assertValueEqual(GameTestCommands.execute(s.server, "xpvault", src), 1, "/xpvault command opens menu");
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                throw new AssertionError("Valid /xpvault command failed", ex);
            }
            handler = menu(c, p);
            handler.clicked(XpVault.CLOSE, 0, ContainerInput.PICKUP, p);
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Close button returns to inventoryMenu");

            for (String invalid : List.of("xpvault deposit 0", "xpvault withdraw -10")) {
                boolean rejected = false;
                try {
                    GameTestCommands.execute(s.server, invalid, src);
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException expected) {
                    rejected = true;
                }
                c.assertTrue(rejected, "Invalid command rejected by Brigadier: " + invalid);
            }

            // Overlay sanitization check.
            String dirty = "\u00A7a" + "A".repeat(150) + "\u0007\n";
            String clean = XpVault.sanitize(dirty);
            c.assertTrue(clean.codePointCount(0, clean.length()) <= 120, "Overlay clipped to <= 120 code points");
            c.assertFalse(clean.contains("\u00A7") || clean.contains("\n") || clean.contains("\u0007"),
                "Formatting and control characters stripped");

            // Extreme-level saturation checks (R11).
            c.assertTrue(XpVault.xpForLevelLong(-5L) == 0L, "Negative level returns 0L");
            c.assertTrue(XpVault.xpNeededForNextLevelLong(Integer.MAX_VALUE) == Long.MAX_VALUE,
                "Extreme xpNeededForNextLevelLong saturates to Long.MAX_VALUE");
            c.assertValueEqual(XpVault.xpNeededForNextLevel(Integer.MAX_VALUE), Integer.MAX_VALUE,
                "Extreme xpNeededForNextLevel clamps to Integer.MAX_VALUE");
            p.experienceLevel = 1_000_000_000;
            p.experienceProgress = 0.5F;
            c.assertValueEqual(XpVault.totalXp(p), Integer.MAX_VALUE,
                "totalXp saturates cleanly at level 1_000_000_000 (0.5 progress)");
            p.experienceLevel = Integer.MAX_VALUE;
            p.experienceProgress = 1.0F;
            c.assertValueEqual(XpVault.totalXp(p), Integer.MAX_VALUE,
                "totalXp saturates cleanly at Integer.MAX_VALUE level (1.0 progress)");
            XpVault.setTotalXp(p, 0);

            s.succeed();
        });
    }
}
