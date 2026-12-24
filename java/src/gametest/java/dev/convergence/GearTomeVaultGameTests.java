package dev.convergence;

import com.mojang.authlib.GameProfile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.equipment.trim.ArmorTrim;
import net.minecraft.world.item.equipment.trim.TrimMaterial;
import net.minecraft.world.item.equipment.trim.TrimMaterials;
import net.minecraft.world.item.equipment.trim.TrimPattern;
import net.minecraft.world.item.equipment.trim.TrimPatterns;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Adversarial native connected-session GameTests for GearTomeVault (/tome):
 * two-step preview+confirm (menu & command), isEnchantable() and REPAIR_COST preservation,
 * curse protection, above-max-level refusal, full-inventory safety (Survival & Creative),
 * anti-dupe/item guards, double-click/close/disconnect safety, mode/screen/spectator/border
 * guards, mode-keyed disk persistence, unknown/malformed NBT preservation, and sanitization.
 */
public class GearTomeVaultGameTests {
    private static long ticketSequence = 5100L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final ServerLevel level;
        private final List<Runnable> undo = new ArrayList<>();
        private final Set<ChunkPos> leasedChunks = new LinkedHashSet<>();
        private final TicketType ticket = new TicketType(
            ++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
        );

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            BlockPos originPos = c.absolutePos(new BlockPos(2, 2, 2));
            ChunkPos origin = new ChunkPos(originPos.getX() >> 4, originPos.getZ() >> 4);
            leasedChunks.add(origin);
            level.getChunkSource().addTicketWithRadius(ticket, origin, 2);
        }

        @Override
        void start() {
            body.accept(this);
        }

        Joined survivorSession(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.setExperienceLevels(0);
            p.experienceProgress = 0.0f;
            p.totalExperience = 0;
            p.getInventory().setSelectedSlot(0);
            GameModes.state(p).putString("active", GameModes.of(level).name());
            GameModes.state(p).remove(GearTomeVault.STATE_KEY);
            return joined;
        }

        int runCmd(ServerPlayer p, String command) {
            int[] res = {0};
            CommandResultCallback cb = (ok, val) -> res[0] = val;
            server.getCommands().performPrefixedCommand(p.createCommandSourceStack().withCallback(cb), command);
            return res[0];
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

        AABB area() {
            return new AABB(
                Vec3.atCenterOf(c.absolutePos(new BlockPos(-4, -2, -4))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(14, 12, 14)))
            );
        }

        @Override
        void cleanup() {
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
                for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class, area())) {
                    drop.discard();
                }
                for (Joined j : players) {
                    try {
                        if (j.player != null) GameModes.state(j.player).remove(GearTomeVault.STATE_KEY);
                    } catch (RuntimeException failure) {
                        if (problem == null) problem = failure;
                        else problem.addSuppressed(failure);
                    }
                }
            } finally {
                for (ChunkPos chunk : leasedChunks) {
                    try {
                        level.getChunkSource().removeTicketWithRadius(ticket, chunk, 2);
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

    private static Holder<Enchantment> enchant(ServerLevel level, ResourceKey<Enchantment> key) {
        HolderLookup.RegistryLookup<Enchantment> lookup = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        return lookup.getOrThrow(key);
    }

    private static ItemStack makeGear(ServerLevel level, ItemStack base, List<EnchantEntry> entries, int repairCost) {
        ItemStack stack = base.copy();
        ItemEnchantments.Mutable mut = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        for (EnchantEntry e : entries) {
            mut.set(enchant(level, e.key), e.level);
        }
        stack.set(DataComponents.ENCHANTMENTS, mut.toImmutable());
        if (repairCost > 0) {
            stack.set(DataComponents.REPAIR_COST, repairCost);
        }
        return stack;
    }

    private record EnchantEntry(ResourceKey<Enchantment> key, int level) {}

    private static List<ItemStack> findEnchantedBooks(ServerPlayer p) {
        List<ItemStack> books = new ArrayList<>();
        for (int i = 0; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.is(Items.ENCHANTED_BOOK)) {
                books.add(st);
            }
        }
        return books;
    }

    private static int countPlainBooks(ServerPlayer p) {
        int total = 0;
        for (int i = 0; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (GearTomeVault.isValidBlankBook(st)) {
                total += st.getCount();
            }
        }
        return total;
    }

    private static void assertCleanText(GameTestHelper c, String text, String label) {
        c.assertTrue(text != null, label + " text is non-null");
        c.assertTrue(text.codePointCount(0, text.length()) <= GearTomeVault.MAX_OVERLAY_CODE_POINTS,
            label + " exceeds max overlay code points: " + text);
        c.assertFalse(text.contains("§"), label + " contains section sign: " + text);
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            c.assertFalse(Character.isISOControl(cp), label + " contains ISO control char");
            c.assertFalse(Character.getType(cp) == Character.FORMAT, label + " contains Unicode FORMAT char");
            c.assertFalse(cp >= 0xE000 && cp <= 0xF8FF, label + " contains PUA code point");
            i += Character.charCount(cp);
        }
    }

    private static void assertCleanBookLore(GameTestHelper c, ItemStack book, String label) {
        c.assertFalse(book.has(DataComponents.CUSTOM_DATA), label + " must not carry DataComponents.CUSTOM_DATA");
        ItemLore lore = book.get(DataComponents.LORE);
        c.assertTrue(lore != null && !lore.lines().isEmpty(), label + " carries Bedrock-readable LORE lines");
        for (Component line : lore.lines()) {
            assertCleanText(c, line.getString(), label + " lore line");
        }
    }

    /** [Claude P2] Delivered inventory enchanted books must be pure vanilla (no CUSTOM_DATA, no static LORE). */
    private static void assertPureVanillaExtractedBook(GameTestHelper c, ItemStack book, String label) {
        c.assertTrue(book.is(Items.ENCHANTED_BOOK), label + " is minecraft:enchanted_book");
        c.assertFalse(book.has(DataComponents.CUSTOM_DATA), label + " must not carry DataComponents.CUSTOM_DATA");
        c.assertFalse(book.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty(),
            label + " carries STORED_ENCHANTMENTS");
        ItemLore lore = book.get(DataComponents.LORE);
        c.assertTrue(lore == null || lore.lines().isEmpty(),
            label + " must NOT carry static DataComponents.LORE");
    }

    private static void collectActionBars(Packet<?> packet, List<String> bars) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectActionBars(sub, bars));
        } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
            bars.add(bar.text().getString());
        } else if (packet instanceof ClientboundSystemChatPacket sys && sys.overlay()) {
            bars.add(sys.content().getString());
        }
    }

    private static List<String> drainActionBars(NativeSessionFixture.Joined joined) {
        List<String> out = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectActionBars(packet, out);
        }
        return out;
    }

    private static void collectMessages(Packet<?> packet, List<String> chatAndOverlay) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> collectMessages(sub, chatAndOverlay));
        } else if (packet instanceof ClientboundSetActionBarTextPacket bar) {
            chatAndOverlay.add(bar.text().getString());
        } else if (packet instanceof ClientboundSystemChatPacket sys) {
            chatAndOverlay.add(sys.content().getString());
        }
    }

    private static List<String> drainMessages(NativeSessionFixture.Joined joined) {
        List<String> out = new ArrayList<>();
        for (Packet<?> packet : joined.wire.drain()) {
            collectMessages(packet, out);
        }
        return out;
    }

    private static CompoundTag readDiskRoot(ServerPlayer source) {
        try {
            Path file = GameModes.savedPlayerFile(source.level().getServer(), source.getUUID());
            return NbtIo.readCompressed(file, NbtAccounter.create(64L * 1024L * 1024L));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to read player .dat from disk", e);
        }
    }

    private static ServerPlayer reloadFromDisk(ServerPlayer source) {
        try {
            CompoundTag disk = readDiskRoot(source);
            ServerPlayer fresh = new ServerPlayer(
                source.level().getServer(),
                source.level(),
                new GameProfile(UUID.randomUUID(), NativeSessionFixture.nativeProfileName("tv-disk-read")),
                source.clientInformation()
            );
            fresh.load(TagValueInput.create(ProblemReporter.DISCARDING, source.registryAccess(), disk));
            return fresh;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to reload player data from disk", e);
        }
    }

    private static CompoundTag extractVaultTag(ServerPlayer p) {
        return GameModes.state(p).getCompoundOrEmpty(GearTomeVault.STATE_KEY);
    }

    private static CompoundTag extractModeTag(ServerPlayer p, GameModes.Mode mode) {
        return extractVaultTag(p).getCompoundOrEmpty("modes").getCompoundOrEmpty(mode.name());
    }

    // ---- 1. Single extraction, two-step command flow, isEnchantable(), REPAIR_COST, cooldown ----

    @GameTest(maxTicks = 1200)
    public void singleExtractionPreservesEnchantableRepairCostAndEnforcesCooldown(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-single", 2).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);
            Holder<Enchantment> unbreak = enchant(c.getLevel(), Enchantments.UNBREAKING);

            ItemStack sword = makeGear(
                c.getLevel(),
                new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5), new EnchantEntry(Enchantments.UNBREAKING, 3)),
                7
            );
            c.assertTrue(sword.has(DataComponents.ENCHANTMENTS), "Initial enchanted sword has ENCHANTMENTS component");
            c.assertFalse(sword.isEnchantable(),
                "In MC 26.4-snapshot-5, an already-enchanted sword returns isEnchantable() == false");
            c.assertValueEqual(sword.getOrDefault(DataComponents.REPAIR_COST, 0), 7, "Initial REPAIR_COST is 7");

            p.getInventory().setItem(0, sword);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);

            // Informational command dispatch works cleanly without mutating state.
            s.runCmd(p, "tome help");
            s.runCmd(p, "tome status");
            s.runCmd(p, "tome inspect");
            s.runCmd(p, "tome stats");
            c.assertValueEqual(p.experienceLevel, 20, "Info commands never deduct XP");
            c.assertValueEqual(countPlainBooks(p), 2, "Info commands never consume blank books");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Info commands never stage a pending preview");

            // Step 1: /tome extract sharpness stages preview ONLY (no premature mutation).
            NativeSessionFixture.Joined singleJoined = s.players.getLast();
            c.assertValueEqual(s.runCmd(p, "tome extract sharpness"), 1, "/tome extract sharpness succeeds");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "/tome extract sharpness stages pending preview");
            drainMessages(singleJoined);
            c.assertValueEqual(s.runCmd(p, "tome status"), 1, "/tome status succeeds with preview pending");
            List<String> pendingStatusMsgs = drainMessages(singleJoined);
            c.assertTrue(pendingStatusMsgs.stream().anyMatch(m -> m.toLowerCase(java.util.Locale.ROOT).contains("preview pending")),
                "[P3-05] /tome status reports 'preview pending' while preview is staged, got: " + pendingStatusMsgs);
            c.assertValueEqual(p.experienceLevel, 20, "Preview stage must not deduct XP");
            c.assertValueEqual(countPlainBooks(p), 2, "Preview stage must not consume blank book");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 5,
                "Preview stage leaves Sharpness V on sword");
            c.assertTrue(findEnchantedBooks(p).isEmpty(), "Preview stage creates no enchanted book yet");

            // Step 2: /tome confirm executes atomically.
            int sharpCost = GearTomeVault.extractionLevelCost(5);
            c.assertValueEqual(sharpCost, 7, "extractionLevelCost(5) equals BASE_LEVEL_COST + 5 = 7");
            s.runCmd(p, "tome confirm");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Pending preview cleared after confirm");

            List<ItemStack> afterFirst = findEnchantedBooks(p);
            c.assertValueEqual(afterFirst.size(), 1, "Exactly one enchanted book created");
            ItemStack sharpBook = afterFirst.getFirst();
            ItemEnchantments storedSharp = sharpBook.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY);
            c.assertValueEqual(storedSharp.size(), 1, "Extracted book holds exactly 1 enchantment");
            c.assertValueEqual(storedSharp.getLevel(sharp), 5, "Extracted book holds Sharpness V");
            assertPureVanillaExtractedBook(c, sharpBook, "Sharpness V extracted book");

            ItemStack swordAfterFirst = p.getInventory().getItem(0);
            c.assertValueEqual(swordAfterFirst.getEnchantments().getLevel(sharp), 0, "Sharpness V removed from sword");
            c.assertValueEqual(swordAfterFirst.getEnchantments().getLevel(unbreak), 3, "Unbreaking III stays on sword");
            c.assertValueEqual(swordAfterFirst.getOrDefault(DataComponents.REPAIR_COST, 0), 7,
                "REPAIR_COST is preserved after single extraction");
            c.assertTrue(swordAfterFirst.has(DataComponents.ENCHANTMENTS),
                "ENCHANTMENTS component stays present after first extraction");
            c.assertFalse(swordAfterFirst.isEnchantable(),
                "Sword with remaining Unbreaking III returns isEnchantable() == false until fully stripped");
            c.assertValueEqual(p.experienceLevel, 13, "Exact 7 XP levels deducted (20 -> 13)");
            c.assertValueEqual(countPlainBooks(p), 1, "Exactly 1 blank book consumed (2 -> 1)");

            // [P3-04/P3-07] Immediate back-to-back extraction within COOLDOWN_TICKS is refused UPFRONT (no preview staged!).
            c.assertValueEqual(s.runCmd(p, "tome extract"), 0, "Cooldown refuses /tome extract upfront");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Cooldown must NOT stage a pending preview");
            c.assertValueEqual(p.experienceLevel, 13, "Cooldown blocks immediate second extraction XP deduction");
            c.assertValueEqual(countPlainBooks(p), 1, "Cooldown blocks immediate second blank book consumption");
            c.assertValueEqual(findEnchantedBooks(p).size(), 1, "Cooldown blocks second enchanted book");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(unbreak), 3,
                "Cooldown keeps Unbreaking III on sword");

            // After COOLDOWN_TICKS elapse, /tome extract (no arg = deterministic default) extracts Unbreaking III.
            s.later(GearTomeVault.COOLDOWN_TICKS + 1, () -> {
                s.runCmd(p, "tome extract");
                c.assertTrue(GearTomeVault.hasPendingPreview(p), "Default /tome extract stages preview after cooldown");
                s.runCmd(p, "tome confirm");

                List<ItemStack> afterSecond = findEnchantedBooks(p);
                c.assertValueEqual(afterSecond.size(), 2, "Second enchanted book created after cooldown");
                boolean foundUnbreakBook = afterSecond.stream().anyMatch(book -> {
                    ItemEnchantments stored = book.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY);
                    return stored.size() == 1 && stored.getLevel(unbreak) == 3;
                });
                c.assertTrue(foundUnbreakBook, "Deterministic default extraction produced Unbreaking III book");

                ItemStack strippedSword = p.getInventory().getItem(0);
                c.assertTrue(strippedSword.getEnchantments().isEmpty(), "Sword has zero remaining enchantments");
                c.assertTrue(strippedSword.has(DataComponents.ENCHANTMENTS),
                    "ENCHANTMENTS component remains set to EMPTY (never remove()d)");
                c.assertTrue(strippedSword.isEnchantable(),
                    "CRITICAL: sword.isEnchantable() stays true after ALL non-curse enchantments are stripped");
                c.assertValueEqual(strippedSword.getOrDefault(DataComponents.REPAIR_COST, 0), 7,
                    "REPAIR_COST is NEVER reset even when all enchantments are stripped");
                int unbreakCost = GearTomeVault.extractionLevelCost(3);
                c.assertValueEqual(p.experienceLevel, 13 - unbreakCost, "Exact 5 XP levels deducted (13 -> 8)");
                c.assertValueEqual(countPlainBooks(p), 0, "Final blank book consumed");
                s.succeed();
            });
        });
    }

    // ---- 2. Strip all + Curse protection (Vanishing & Binding) ----

    @GameTest(maxTicks = 1200)
    public void stripAllExtractsNonCursesAndProtectsBothCurses(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-curse", 2).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);
            Holder<Enchantment> mending = enchant(c.getLevel(), Enchantments.MENDING);
            Holder<Enchantment> vanish = enchant(c.getLevel(), Enchantments.VANISHING_CURSE);
            Holder<Enchantment> prot = enchant(c.getLevel(), Enchantments.PROTECTION);
            Holder<Enchantment> bind = enchant(c.getLevel(), Enchantments.BINDING_CURSE);

            c.assertTrue(GearTomeVault.isCurse(vanish), "VANISHING_CURSE recognized as curse");
            c.assertTrue(GearTomeVault.isCurse(bind), "BINDING_CURSE recognized as curse");
            c.assertFalse(GearTomeVault.isCurse(sharp), "SHARPNESS is not a curse");

            ItemStack cursedSword = makeGear(
                c.getLevel(),
                new ItemStack(Items.DIAMOND_SWORD),
                List.of(
                    new EnchantEntry(Enchantments.SHARPNESS, 4),
                    new EnchantEntry(Enchantments.MENDING, 1),
                    new EnchantEntry(Enchantments.VANISHING_CURSE, 1)
                ),
                3
            );
            p.getInventory().setItem(0, cursedSword);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);

            // Explicit curse extraction must be refused cleanly with zero mutation.
            c.assertValueEqual(GearTomeVault.extractSingle(p, "vanishing_curse"), 0,
                "Direct extractSingle(vanishing_curse) refused");
            s.runCmd(p, "tome extract vanishing_curse");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Curse extraction never stages a preview");
            c.assertValueEqual(p.experienceLevel, 20, "Curse refusal deducts 0 XP");
            c.assertValueEqual(countPlainBooks(p), 2, "Curse refusal consumes 0 books");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(vanish), 1,
                "Vanishing Curse remains intact after refusal");

            // Strip all extracts Sharpness IV + Mending I onto 1 book while preserving Curse of Vanishing.
            s.runCmd(p, "tome strip");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "/tome strip stages preview");
            s.runCmd(p, "tome confirm");

            int expectedCost = GearTomeVault.extractionLevelCost(4) + GearTomeVault.extractionLevelCost(1);
            c.assertValueEqual(expectedCost, 9, "Strip cost equals 6 + 3 = 9");
            c.assertValueEqual(p.experienceLevel, 11, "Exact 9 XP levels deducted (20 -> 11)");
            c.assertValueEqual(countPlainBooks(p), 1, "Single blank book consumed for strip-all");

            List<ItemStack> books = findEnchantedBooks(p);
            c.assertValueEqual(books.size(), 1, "Strip-all produced exactly 1 enchanted book");
            ItemEnchantments stored = books.getFirst().getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY);
            c.assertValueEqual(stored.size(), 2, "Stripped book has exactly 2 non-curse enchantments");
            c.assertValueEqual(stored.getLevel(sharp), 4, "Stripped book contains Sharpness IV");
            c.assertValueEqual(stored.getLevel(mending), 1, "Stripped book contains Mending I");
            c.assertValueEqual(stored.getLevel(vanish), 0, "Stripped book NEVER contains Curse of Vanishing");
            assertPureVanillaExtractedBook(c, books.getFirst(), "Strip-all book");

            ItemStack swordAfter = p.getInventory().getItem(0);
            c.assertValueEqual(swordAfter.getEnchantments().getLevel(sharp), 0, "Sharpness IV removed");
            c.assertValueEqual(swordAfter.getEnchantments().getLevel(mending), 0, "Mending I removed");
            c.assertValueEqual(swordAfter.getEnchantments().getLevel(vanish), 1, "Curse of Vanishing stays intact");
            c.assertValueEqual(swordAfter.getOrDefault(DataComponents.REPAIR_COST, 0), 3, "REPAIR_COST preserved");
            c.assertTrue(swordAfter.has(DataComponents.ENCHANTMENTS),
                "ENCHANTMENTS component stays present on curse-only sword");
            c.assertFalse(swordAfter.isEnchantable(),
                "Curse-only sword returns isEnchantable() == false while Vanishing Curse remains");

            // Running /tome strip or /tome extract on curse-only gear is refused cleanly.
            s.later(GearTomeVault.COOLDOWN_TICKS + 1, () -> {
                c.assertValueEqual(GearTomeVault.stripAll(p), 0, "stripAll refuses curse-only gear");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "extractSingle refuses curse-only gear");
                c.assertValueEqual(p.experienceLevel, 11, "Curse-only refusal leaves XP untouched");
                c.assertValueEqual(countPlainBooks(p), 1, "Curse-only refusal leaves blank book untouched");

                // Phase B: Helmet with Protection III + Curse of Binding.
                ItemStack cursedHelmet = makeGear(
                    c.getLevel(),
                    new ItemStack(Items.DIAMOND_HELMET),
                    List.of(
                        new EnchantEntry(Enchantments.PROTECTION, 3),
                        new EnchantEntry(Enchantments.BINDING_CURSE, 1)
                    ),
                    0
                );
                p.getInventory().setItem(0, cursedHelmet);
                c.assertValueEqual(GearTomeVault.extractSingle(p, "binding_curse"), 0,
                    "Direct extractSingle(binding_curse) refused");
                s.runCmd(p, "tome strip");
                s.runCmd(p, "tome confirm");

                ItemStack helmetAfter = p.getInventory().getItem(0);
                c.assertValueEqual(helmetAfter.getEnchantments().getLevel(prot), 0, "Protection III extracted");
                c.assertValueEqual(helmetAfter.getEnchantments().getLevel(bind), 1, "Curse of Binding stays intact");
                c.assertValueEqual(findEnchantedBooks(p).size(), 2, "Second book holds Protection III");
                s.succeed();
            });
        });
    }

    // ---- 3. XP, blank book validation, full-inventory safety (Survival & Creative) ----

    @GameTest(maxTicks = 1200)
    public void validatesXpBlankBooksAndFullInventorySafetyForSurvivalAndCreative(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-inv", 2).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);
            ItemStack sword = makeGear(
                c.getLevel(),
                new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 3)),
                0
            );
            p.getInventory().setItem(0, sword);
            p.getInventory().setSelectedSlot(0);

            // Insufficient XP (cost for Sharpness III is 5, give 4).
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            p.setExperienceLevels(4);
            c.assertValueEqual(s.runCmd(p, "tome extract"), 0, "Insufficient XP refuses /tome extract deterministically");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Insufficient XP stages no preview");
            c.assertValueEqual(p.experienceLevel, 4, "Insufficient XP deducts nothing");
            c.assertValueEqual(countPlainBooks(p), 1, "Insufficient XP consumes no book");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 3,
                "Insufficient XP leaves gear intact");

            // Missing blank book.
            p.setExperienceLevels(20);
            p.getInventory().setItem(1, ItemStack.EMPTY);
            c.assertValueEqual(s.runCmd(p, "tome extract"), 0, "Missing book refuses /tome extract deterministically");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Missing book stages no preview");
            c.assertValueEqual(p.experienceLevel, 20, "Missing book deducts nothing");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 3,
                "Missing book leaves gear intact");

            // Invalid blank books (renamed, lore, CUSTOM_DATA, enchanted, oversized, and [P1-02] component-patched books).
            ItemStack namedBook = new ItemStack(Items.BOOK, 1);
            namedBook.set(DataComponents.CUSTOM_NAME, Component.literal("Special Book"));
            ItemStack loreBook = new ItemStack(Items.BOOK, 1);
            loreBook.set(DataComponents.LORE, new ItemLore(List.of(Component.literal("Keep me"))));
            ItemStack customBook = new ItemStack(Items.BOOK, 1);
            CompoundTag customTag = new CompoundTag();
            customTag.putBoolean("relic", true);
            customBook.set(DataComponents.CUSTOM_DATA, CustomData.of(customTag));
            ItemStack enchantedBookItem = makeGear(
                c.getLevel(), new ItemStack(Items.BOOK, 1),
                List.of(new EnchantEntry(Enchantments.UNBREAKING, 1)), 0
            );
            ItemStack oversizedBook = new ItemStack(Items.BOOK, 65);
            ItemStack itemNameBook = new ItemStack(Items.BOOK, 1);
            itemNameBook.set(DataComponents.ITEM_NAME, Component.literal("Patched Item Name"));
            ItemStack glintBook = new ItemStack(Items.BOOK, 1);
            glintBook.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
            ItemStack repairCostBook = new ItemStack(Items.BOOK, 1);
            repairCostBook.set(DataComponents.REPAIR_COST, 3);
            ItemStack rarityBook = new ItemStack(Items.BOOK, 1);
            rarityBook.set(DataComponents.RARITY, Rarity.EPIC);

            for (ItemStack bad : List.of(
                namedBook, loreBook, customBook, enchantedBookItem, oversizedBook,
                itemNameBook, glintBook, repairCostBook, rarityBook
            )) {
                c.assertFalse(GearTomeVault.isValidBlankBook(bad),
                    "Invalid/component-patched blank book rejected: " + bad.getHoverName().getString());
                p.getInventory().setItem(1, bad.copy());
                c.assertValueEqual(s.runCmd(p, "tome extract"), 0,
                    "Rejected blank book refuses /tome extract deterministically");
                c.assertFalse(GearTomeVault.hasPendingPreview(p), "Rejected blank book stages no preview");
                c.assertValueEqual(p.getInventory().getItem(1).getCount(), bad.getCount(),
                    "Rejected blank book never consumed");
                c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 3,
                    "Rejected blank book leaves sword enchanted");
                c.assertValueEqual(p.experienceLevel, 20, "Rejected blank book deducts 0 XP");
            }

            // Full Survival inventory with blank book count == 2 -> refused BEFORE mutation.
            for (int i = 2; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            c.assertValueEqual(GearTomeVault.findEmptyMainSlot(p.getInventory()), -1, "All 36 slots full");
            c.assertValueEqual(s.runCmd(p, "tome extract"), 0,
                "Full inventory count=2 blank book refuses /tome extract deterministically");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Full inventory count=2 stages no preview");
            c.assertValueEqual(p.getInventory().getItem(1).getCount(), 2,
                "Full inventory with count=2 blank book refuses without consuming book");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 3,
                "Full inventory with count=2 blank book leaves sword intact");
            c.assertValueEqual(p.experienceLevel, 20, "Full inventory refuses without deducting XP");

            // Full Survival inventory with blank book count == 1 -> slot 1 frees on consume, book lands in slot 1!
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            s.runCmd(p, "tome extract");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "Full inventory count=1 blank book allows preview");
            s.runCmd(p, "tome confirm");
            ItemStack slot1After = p.getInventory().getItem(1);
            c.assertTrue(slot1After.is(Items.ENCHANTED_BOOK),
                "Count=1 blank book slot receives extracted enchanted book cleanly");
            c.assertValueEqual(slot1After.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).getLevel(sharp), 3,
                "Enchanted book in freed slot 1 holds Sharpness III");
            c.assertTrue(p.getInventory().getItem(0).getEnchantments().isEmpty(), "Sword stripped");
            c.assertTrue(p.getInventory().getItem(0).isEnchantable(), "Sword stays enchantable");
            c.assertValueEqual(p.experienceLevel, 15, "Exact 5 XP deducted (20 -> 15)");
            for (int i = 2; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                ItemStack cobble = p.getInventory().getItem(i);
                c.assertTrue(cobble.is(Items.COBBLESTONE) && cobble.getCount() == 64,
                    "Cobblestone slot " + i + " untouched");
            }

            // [P2-01] Full Survival inventory with stacked books in slot 1 (count=5) AND single book in slot 2 (count=1):
            // must pick the freed single-book slot (slot 2), leaving slot 1's 5 blank books untouched!
            ServerPlayer p2 = s.survivorSession("tv-inv-p2", 4).player;
            p2.getInventory().setItem(0, makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0
            ));
            p2.getInventory().setItem(1, new ItemStack(Items.BOOK, 5));
            p2.getInventory().setItem(2, new ItemStack(Items.BOOK, 1));
            for (int i = 3; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                p2.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            p2.getInventory().setSelectedSlot(0);
            p2.setExperienceLevels(20);
            s.runCmd(p2, "tome extract");
            c.assertTrue(GearTomeVault.hasPendingPreview(p2),
                "[P2-01] Full inventory with slot1=5 books & slot2=1 book stages preview");
            s.runCmd(p2, "tome confirm");
            c.assertTrue(p2.getInventory().getItem(2).is(Items.ENCHANTED_BOOK),
                "[P2-01] Extracted enchanted book lands in freed single-book slot 2");
            c.assertValueEqual(p2.getInventory().getItem(2)
                .getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).getLevel(sharp), 2,
                "[P2-01] Slot 2 enchanted book holds Sharpness II");
            c.assertTrue(GearTomeVault.isValidBlankBook(p2.getInventory().getItem(1))
                && p2.getInventory().getItem(1).getCount() == 5,
                "[P2-01] Slot 1 stacked 5 blank books remain completely untouched");
            c.assertValueEqual(p2.experienceLevel, 20 - GearTomeVault.extractionLevelCost(2),
                "[P2-01] Exact XP cost deducted");
            for (int i = 3; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                ItemStack cobble = p2.getInventory().getItem(i);
                c.assertTrue(cobble.is(Items.COBBLESTONE) && cobble.getCount() == 64,
                    "[P2-01] Cobblestone slot " + i + " untouched");
            }

            // [Codex P1-03] Component-patched book (MAX_STACK_SIZE=16) placed BEFORE genuine blank book (slot 2):
            // extraction MUST skip slot 1 and consume slot 2, leaving slot 1 completely untouched!
            ServerPlayer p3 = s.survivorSession("tv-inv-p3", 5).player;
            ItemStack patchedMaxStackBook = new ItemStack(Items.BOOK, 1);
            patchedMaxStackBook.set(DataComponents.MAX_STACK_SIZE, 16);
            c.assertFalse(GearTomeVault.isValidBlankBook(patchedMaxStackBook),
                "[Codex P1-03] MAX_STACK_SIZE=16 patched book rejected as blank book");
            p3.getInventory().setItem(0, makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0
            ));
            p3.getInventory().setItem(1, patchedMaxStackBook.copy());
            p3.getInventory().setItem(2, new ItemStack(Items.BOOK, 1));
            p3.getInventory().setSelectedSlot(0);
            p3.setExperienceLevels(20);
            c.assertValueEqual(s.runCmd(p3, "tome extract"), 1, "[Codex P1-03] Preview staged skipping slot 1");
            c.assertValueEqual(s.runCmd(p3, "tome confirm"), 1, "[Codex P1-03] Confirm consumes genuine slot 2");
            c.assertTrue(ItemStack.isSameItemSameComponents(p3.getInventory().getItem(1), patchedMaxStackBook)
                && p3.getInventory().getItem(1).getCount() == 1,
                "[Codex P1-03] Component-patched book in slot 1 stayed 100% untouched");
            c.assertTrue(p3.getInventory().getItem(2).isEmpty(),
                "[Codex P1-03] Genuine blank book in slot 2 was consumed");
            c.assertValueEqual(findEnchantedBooks(p3).size(), 1, "[Codex P1-03] One enchanted book delivered");
            assertPureVanillaExtractedBook(c, findEnchantedBooks(p3).getFirst(), "[Codex P1-03] Delivered book");

            // Creative parity & Creative full-inventory safety (no Inventory.add() deletion!).
            ServerPlayer cr = s.survivorSession("tv-cr", 6).player;
            GameModes.switchNow(cr, GameModes.Mode.CREATIVE, null);
            s.onClose(() -> GameModes.cancelPending(cr));

            s.await("Creative mode entry", 240, () ->
                GameModes.current(cr) == GameModes.Mode.CREATIVE
                    && GameModes.of(cr.level()) == GameModes.Mode.CREATIVE
                    && cr.isCreative(),
                () -> s.later(5, () -> {
                    if (cr.containerMenu != cr.inventoryMenu) cr.closeContainer();
                    cr.getInventory().clearContent();
                    cr.setExperienceLevels(0);

                    ItemStack crSword = makeGear(
                        cr.level(),
                        new ItemStack(Items.DIAMOND_SWORD),
                        List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)),
                        0
                    );
                    cr.getInventory().setItem(0, crSword);
                    cr.getInventory().setSelectedSlot(0);
                    // Fill slots 1..34 leaving only slot 35 free; 0 XP, 0 blank books.
                    for (int i = 1; i < 35; i++) {
                        cr.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                    }

                    // Creative full-inventory safety: fill slot 35 too (ALL 36 slots full).
                    cr.getInventory().setItem(35, new ItemStack(Items.COBBLESTONE, 64));
                    AABB box = cr.getBoundingBox().inflate(4.0);
                    Set<UUID> dropsBefore = new LinkedHashSet<>();
                    cr.level().getEntitiesOfClass(ItemEntity.class, box).forEach(e -> dropsBefore.add(e.getUUID()));

                    c.assertValueEqual(s.runCmd(cr, "tome extract"), 0,
                        "Creative full inventory (36/36) refuses /tome extract deterministically");
                    c.assertFalse(GearTomeVault.hasPendingPreview(cr),
                        "Creative full inventory stages no preview");
                    c.assertValueEqual(cr.getInventory().getItem(0).getEnchantments().getLevel(sharp), 2,
                        "Creative full inventory (36/36) refuses BEFORE mutating gear");
                    c.assertTrue(findEnchantedBooks(cr).isEmpty(), "Creative full inventory creates no phantom book");
                    List<ItemEntity> newDrops = cr.level().getEntitiesOfClass(ItemEntity.class, box,
                        e -> !dropsBefore.contains(e.getUUID()));
                    c.assertTrue(newDrops.isEmpty(), "Creative full inventory drops nothing (no Inventory.add deletion)");

                    // Now free slot 35: Creative succeeds with 0 XP and 0 blank books!
                    cr.getInventory().setItem(35, ItemStack.EMPTY);
                    s.runCmd(cr, "tome extract");
                    c.assertTrue(GearTomeVault.hasPendingPreview(cr), "Creative with 1 free slot stages preview");
                    s.runCmd(cr, "tome confirm");
                    c.assertValueEqual(cr.experienceLevel, 0, "Creative deducts 0 XP");
                    c.assertTrue(cr.getInventory().getItem(0).getEnchantments().isEmpty(), "Creative sword stripped");
                    ItemStack crBook = cr.getInventory().getItem(35);
                    c.assertTrue(crBook.is(Items.ENCHANTED_BOOK), "Creative enchanted book lands in free slot 35");
                    c.assertValueEqual(crBook.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).getLevel(sharp), 2,
                        "Creative enchanted book holds Sharpness II");
                    s.succeed();
                })
            );
        });
    }

    // ---- 4. Anti-dupe & protected item rejection ----

    @GameTest(maxTicks = 600)
    public void rejectsStackedNonVanillaNavigatorPickerCustomDataAndBooks(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-protect", 2).player;
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 3));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(30);

            // Stacked enchanted sword (count == 2)
            ItemStack stacked = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD, 2),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 3)), 0
            );
            // [P2-02] Non-vanilla convergence:sword (non-vacuous check!)
            var convItem = Convergence.ITEMS.get("convergence:sword");
            c.assertTrue(convItem != null, "[P2-02] convergence:sword must exist for non-vacuous non-vanilla check");
            c.assertFalse("minecraft".equals(BuiltInRegistries.ITEM.getKey(convItem).getNamespace()),
                "[P2-02] convergence:sword must have a non-minecraft namespace");
            ItemStack convSword = makeGear(
                c.getLevel(), new ItemStack(convItem), List.of(new EnchantEntry(Enchantments.SHARPNESS, 3)), 0
            );
            // ServerMenu navigator (enchanted copy)
            ItemStack nav = makeGear(
                c.getLevel(), ServerMenu.navigator(p),
                List.of(new EnchantEntry(Enchantments.UNBREAKING, 1)), 0
            );
            // CreativeGearPicker item (enchanted copy)
            ItemStack picker = makeGear(
                c.getLevel(), CreativeGearPicker.picker(),
                List.of(new EnchantEntry(Enchantments.UNBREAKING, 1)), 0
            );
            // Vanilla diamond sword with DataComponents.CUSTOM_DATA
            ItemStack customSword = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 3)), 0
            );
            CompoundTag customTag = new CompoundTag();
            customTag.putString("origin", "quest");
            customSword.set(DataComponents.CUSTOM_DATA, CustomData.of(customTag));
            // Enchanted book with STORED_ENCHANTMENTS
            ItemStack storedBook = new ItemStack(Items.ENCHANTED_BOOK);
            ItemEnchantments.Mutable bm = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            bm.set(enchant(c.getLevel(), Enchantments.MENDING), 1);
            storedBook.set(DataComponents.STORED_ENCHANTMENTS, bm.toImmutable());
            // Plain book
            ItemStack plainBook = new ItemStack(Items.BOOK);

            List<ItemStack> forbidden = new ArrayList<>(List.of(stacked, nav, picker, customSword, storedBook, plainBook));
            if (!convSword.isEmpty()) forbidden.add(convSword);

            for (ItemStack bad : forbidden) {
                c.assertFalse(GearTomeVault.isValidSourceGear(bad),
                    "isValidSourceGear rejects protected/invalid item: " + bad.getHoverName().getString());
                p.getInventory().setItem(0, bad.copy());
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "extractSingle rejects invalid source");
                c.assertValueEqual(GearTomeVault.stripAll(p), 0, "stripAll rejects invalid source");
                c.assertFalse(GearTomeVault.hasPendingPreview(p), "Invalid source never stages preview");
                c.assertValueEqual(p.experienceLevel, 30, "Invalid source deducts 0 XP");
                c.assertValueEqual(GearTomeVault.countBlankBooks(p.getInventory(), 0), 3,
                    "Invalid source consumes 0 blank books");
                c.assertValueEqual(p.getInventory().getItem(1).getCount(), 3,
                    "Blank book stack in slot 1 untouched");
                c.assertTrue(ItemStack.isSameItemSameComponents(p.getInventory().getItem(0), bad)
                    && p.getInventory().getItem(0).getCount() == bad.getCount(),
                    "Invalid source item stays completely untouched");
            }
            s.succeed();
        });
    }

    // ---- 5. Menu two-step preview+confirm, double-click, close mid-action, disconnect ----

    @GameTest(maxTicks = 1200)
    public void menuTwoStepConfirmDoubleClickCloseMidActionAndDisconnectSafety(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-menu", 2).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);
            Holder<Enchantment> unbreak = enchant(c.getLevel(), Enchantments.UNBREAKING);

            ItemStack sword = makeGear(
                c.getLevel(),
                new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5), new EnchantEntry(Enchantments.UNBREAKING, 3)),
                0
            );
            p.getInventory().setItem(0, sword);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(25);

            // Open guarded 27-slot menu via /tome.
            s.runCmd(p, "tome");
            c.assertTrue(p.containerMenu != p.inventoryMenu, "/tome opens guarded menu");
            AbstractContainerMenu menu = p.containerMenu;
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "Opening menu holding valid gear stages preview");

            ItemStack previewSrc = menu.getSlot(GearTomeVault.PREVIEW_SOURCE_SLOT).getItem();
            ItemStack previewBook = menu.getSlot(GearTomeVault.PREVIEW_BOOK_SLOT).getItem();
            c.assertFalse(previewSrc.isEmpty(), "Slot 11 shows preview source gear");
            c.assertTrue(previewBook.is(Items.ENCHANTED_BOOK), "Slot 15 shows preview enchanted book");
            c.assertFalse(previewBook.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty(),
                "Slot 15 preview book carries STORED_ENCHANTMENTS");
            assertCleanBookLore(c, previewBook, "Menu preview book");

            // [P2-06] Expanded virtual-menu refusal matrix (SWAP 0..8, invalid button 2, outside -999,
            // player inventory slots 27..53, QUICK_CRAFT, CLONE, THROW, PICKUP_ALL, QUICK_MOVE on preview,
            // canDragTo, canTakeItemForPickAll, quickMoveStack).
            ContainerSnapshot menuAttackSnap = new ContainerSnapshot(p);
            c.assertFalse(menu.canDragTo(menu.getSlot(0)), "[P2-06] canDragTo returns false");
            c.assertFalse(menu.canTakeItemForPickAll(ItemStack.EMPTY, menu.getSlot(GearTomeVault.CONFIRM_SLOT)),
                "[P2-06] canTakeItemForPickAll returns false");
            c.assertTrue(menu.quickMoveStack(p, GearTomeVault.CONFIRM_SLOT).isEmpty(),
                "[P2-06] quickMoveStack returns EMPTY");
            for (int targetSlot : new int[] { GearTomeVault.CONFIRM_SLOT, GearTomeVault.PREVIEW_BOOK_SLOT }) {
                for (int hotbarBtn = 0; hotbarBtn <= 8; hotbarBtn++) {
                    menu.clicked(targetSlot, hotbarBtn, ContainerInput.SWAP, p);
                }
                menu.clicked(targetSlot, 2, ContainerInput.PICKUP, p);
                menu.clicked(targetSlot, 0, ContainerInput.THROW, p);
                menu.clicked(targetSlot, 0, ContainerInput.QUICK_CRAFT, p);
                menu.clicked(targetSlot, 0, ContainerInput.CLONE, p);
                menu.clicked(targetSlot, 0, ContainerInput.PICKUP_ALL, p);
            }
            menu.clicked(GearTomeVault.PREVIEW_BOOK_SLOT, 0, ContainerInput.QUICK_MOVE, p);
            menu.clicked(-1, 0, ContainerInput.PICKUP, p);
            menu.clicked(-999, 0, ContainerInput.PICKUP, p);
            menu.clicked(99, 0, ContainerInput.PICKUP, p);
            for (int invSlot = 27; invSlot <= 53; invSlot++) {
                menu.clicked(invSlot, 0, ContainerInput.PICKUP, p);
            }
            menuAttackSnap.assertCompletelyUnchanged(c, p, "[P2-06] Blocked virtual-menu clicks");

            // Non-empty cursor click on CONFIRM_SLOT must be rejected without losing cursor item.
            menu.setCarried(new ItemStack(Items.EMERALD, 3));
            menu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(menu.getCarried().getCount(), 3, "Non-empty cursor emerald preserved");
            c.assertTrue(findEnchantedBooks(p).isEmpty(), "Non-empty cursor click on CONFIRM refuses extraction");
            c.assertValueEqual(p.experienceLevel, 25, "Non-empty cursor click deducts 0 XP");
            menu.setCarried(ItemStack.EMPTY);

            // Empty-cursor PICKUP on CONFIRM_SLOT succeeds atomically once!
            menu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, p);
            int booksAfterFirst = findEnchantedBooks(p).size();
            int xpAfterFirst = p.experienceLevel;
            int blankAfterFirst = countPlainBooks(p);
            c.assertValueEqual(booksAfterFirst, 1, "First CONFIRM click creates exactly 1 enchanted book");
            c.assertTrue(xpAfterFirst < 25, "First CONFIRM click deducts XP");
            c.assertValueEqual(blankAfterFirst, 1, "First CONFIRM click consumes exactly 1 blank book");

            // Immediate double-click on CONFIRM_SLOT MUST be refused cleanly (zero dupe!).
            menu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, p);
            c.assertValueEqual(findEnchantedBooks(p).size(), booksAfterFirst,
                "Double-click on CONFIRM must NOT duplicate enchanted book");
            c.assertValueEqual(p.experienceLevel, xpAfterFirst,
                "Double-click on CONFIRM must NOT deduct extra XP");
            c.assertValueEqual(countPlainBooks(p), blankAfterFirst,
                "Double-click on CONFIRM must NOT consume extra blank book");

            p.closeContainer();
            c.assertTrue(p.containerMenu == p.inventoryMenu, "Menu closes cleanly");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Closing menu clears any pending preview");

            // Phase B: Close menu mid-action WITHOUT confirming -> preview cleared, stale /tome confirm fails.
            s.later(GearTomeVault.COOLDOWN_TICKS + 1, () -> {
                ItemStack swordNow = p.getInventory().getItem(0);
                c.assertTrue(swordNow.getEnchantments().getLevel(sharp) > 0
                    || swordNow.getEnchantments().getLevel(unbreak) > 0, "Sword still has remaining enchant");
                int xpBeforeClose = p.experienceLevel;
                int blankBeforeClose = countPlainBooks(p);
                int booksBeforeClose = findEnchantedBooks(p).size();

                c.assertValueEqual(GearTomeVault.openMenu(p), 1, "Second menu open succeeds");
                c.assertTrue(GearTomeVault.hasPendingPreview(p), "Second menu open stages preview");
                p.closeContainer();
                c.assertFalse(GearTomeVault.hasPendingPreview(p), "Closing menu mid-action cancels preview");
                c.assertValueEqual(GearTomeVault.confirmPending(p), 0, "Stale confirm after menu close fails cleanly");
                c.assertValueEqual(p.experienceLevel, xpBeforeClose, "Mid-action close deducts 0 XP");
                c.assertValueEqual(countPlainBooks(p), blankBeforeClose, "Mid-action close consumes 0 blank books");
                c.assertValueEqual(findEnchantedBooks(p).size(), booksBeforeClose, "Mid-action close creates 0 books");

                // Phase C: Player disconnect while menu/preview is open -> zero dupe/loss on saved .dat!
                NativeSessionFixture.Joined discJoined = s.survivorSession("tv-disc", 6);
                ServerPlayer dp = discJoined.player;
                ItemStack dSword = makeGear(
                    c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                    List.of(new EnchantEntry(Enchantments.SHARPNESS, 4)), 0
                );
                dp.getInventory().setItem(0, dSword);
                dp.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                dp.getInventory().setSelectedSlot(0);
                dp.setExperienceLevels(15);

                c.assertValueEqual(GearTomeVault.openMenu(dp), 1, "Disconnect test player opens menu");
                c.assertTrue(GearTomeVault.hasPendingPreview(dp), "Disconnect test player has active preview");

                ServerPlayer staleRef = dp;
                discJoined.close();

                s.later(2, () -> {
                    c.assertFalse(GearTomeVault.isCurrentPlayer(staleRef), "Disconnected player fails isCurrentPlayer");
                    c.assertValueEqual(GearTomeVault.confirmPending(staleRef), 0, "Stale player cannot confirm preview");
                    c.assertFalse(GearTomeVault.hasPendingPreview(staleRef), "Disconnect cleans up pending preview");

                    ServerPlayer diskCopy = reloadFromDisk(staleRef);
                    c.assertValueEqual(diskCopy.getInventory().getItem(0).getEnchantments().getLevel(sharp), 4,
                        "Sword enchantment intact on saved .dat after disconnect");
                    c.assertValueEqual(countPlainBooks(diskCopy), 1,
                        "Blank book intact on saved .dat after disconnect");
                    c.assertTrue(findEnchantedBooks(diskCopy).isEmpty(),
                        "Zero enchanted books duped on saved .dat after disconnect");
                    c.assertValueEqual(diskCopy.experienceLevel, 15,
                        "XP intact on saved .dat after disconnect");
                    s.succeed();
                });
            });
        });
    }

    // ---- 6. Stale source swap between preview & confirm + above-vanilla max level refusal ----

    @GameTest(maxTicks = 600)
    public void rejectsStaleSourceSwapAndAboveVanillaMaxEnchantLevels(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-stale", 2).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);
            Holder<Enchantment> unbreak = enchant(c.getLevel(), Enchantments.UNBREAKING);

            ItemStack swordA = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5)), 0
            );
            ItemStack swordB = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.UNBREAKING, 2)), 0
            );
            p.getInventory().setItem(0, swordA);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);

            // Stage preview on sword A, then swap hand to sword B before confirming.
            c.assertValueEqual(GearTomeVault.previewSingle(p, "sharpness"), 1, "Preview staged on sword A");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "Preview is pending");
            p.getInventory().setItem(0, swordB.copy());
            c.assertValueEqual(GearTomeVault.confirmPending(p), 0, "Confirm refuses after source item swap");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(unbreak), 2,
                "Swapped sword B untouched");
            c.assertValueEqual(p.experienceLevel, 20, "Stale swap deducts 0 XP");
            c.assertValueEqual(countPlainBooks(p), 1, "Stale swap consumes 0 books");
            c.assertTrue(findEnchantedBooks(p).isEmpty(), "Stale swap creates 0 enchanted books");

            // Also modify metadata (REPAIR_COST) between preview and confirm.
            p.getInventory().setItem(0, swordA.copy());
            c.assertValueEqual(GearTomeVault.previewSingle(p, "sharpness"), 1, "Preview re-staged on sword A");
            p.getInventory().getItem(0).set(DataComponents.REPAIR_COST, 15);
            c.assertValueEqual(GearTomeVault.confirmPending(p), 0,
                "Confirm refuses after REPAIR_COST mutation between preview and confirm");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 5,
                "Modified sword A untouched");
            c.assertValueEqual(p.experienceLevel, 20, "Modified preview deducts 0 XP");

            // Above-vanilla max enchantment level (Sharpness VI, max is 5) refused across all paths.
            c.assertValueEqual(sharp.value().getMaxLevel(), 5, "Vanilla Sharpness max level is 5");
            ItemStack illegalSword = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 6)), 0
            );
            p.getInventory().setItem(0, illegalSword);
            c.assertFalse(GearTomeVault.isValidSourceGear(illegalSword),
                "isValidSourceGear rejects above-vanilla Sharpness VI");
            c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "extractSingle refuses Sharpness VI");
            c.assertValueEqual(GearTomeVault.extractSingle(p, "sharpness"), 0, "extractSingle(sharpness) refuses VI");
            c.assertValueEqual(GearTomeVault.stripAll(p), 0, "stripAll refuses Sharpness VI");
            if (GearTomeVault.openMenu(p) == 1) {
                p.containerMenu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, p);
                p.closeContainer();
            }
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 6,
                "Above-vanilla Sharpness VI sword remains untouched");
            c.assertValueEqual(p.experienceLevel, 20, "Above-vanilla refusal deducts 0 XP");
            c.assertValueEqual(countPlainBooks(p), 1, "Above-vanilla refusal consumes 0 books");
            c.assertTrue(findEnchantedBooks(p).isEmpty(), "Above-vanilla refusal creates 0 books");
            s.succeed();
        });
    }

    // ---- 7. Mode, screen, adventure, spectator (silent), border, toggle, idempotent on ----

    @GameTest(maxTicks = 1200)
    public void enforcesModeScreenAdventureSilentSpectatorBorderToggleAndIdempotency(GameTestHelper c) {
        run(c, s -> {
            NativeSessionFixture.Joined joined = s.survivorSession("tv-guards", 2);
            ServerPlayer p = joined.player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);
            ItemStack sword = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 3)), 0
            );
            p.getInventory().setItem(0, sword);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);

            // Idempotent /tome on when already defaulted ON skips no-op NBT write.
            c.assertFalse(GameModes.state(p).contains(GearTomeVault.STATE_KEY), "Fresh player has no vault NBT");
            c.assertValueEqual(GearTomeVault.setEnabled(p, true), 1, "Idempotent setEnabled(true) returns 1");
            c.assertFalse(GameModes.state(p).contains(GearTomeVault.STATE_KEY),
                "Idempotent setEnabled(true) skips no-op NBT write on fresh player");

            // [P1-03] Open container screen blocks extraction AND /tome on|off|toggle without clobbering existing screen or NBT.
            SimpleContainer box = new SimpleContainer(27);
            p.openMenu(new SimpleMenuProvider(
                (sync, inv, who) -> ChestMenu.threeRows(sync, inv, box),
                Component.literal("Other Chest")
            ));
            AbstractContainerMenu existing = p.containerMenu;
            Tag stateBeforeScreen = GameModes.state(p).get(GearTomeVault.STATE_KEY);
            Tag stateBeforeScreenCopy = stateBeforeScreen != null ? stateBeforeScreen.copy() : null;
            c.assertFalse(InfinityJourney.emptyScreen(p), "emptyScreen is false with container open");
            c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "Open screen refuses extractSingle");
            c.assertValueEqual(GearTomeVault.stripAll(p), 0, "Open screen refuses stripAll");
            c.assertValueEqual(GearTomeVault.openMenu(p), 0, "Open screen refuses openMenu");
            c.assertValueEqual(s.runCmd(p, "tome off"), 0, "[P1-03] Open unrelated screen refuses /tome off");
            c.assertValueEqual(s.runCmd(p, "tome on"), 0, "[P1-03] Open unrelated screen refuses /tome on");
            c.assertValueEqual(s.runCmd(p, "tome toggle"), 0, "[P1-03] Open unrelated screen refuses /tome toggle");
            c.assertValueEqual(GearTomeVault.setEnabled(p, false), 0, "[P1-03] Open unrelated screen refuses setEnabled(false)");
            c.assertValueEqual(GearTomeVault.toggleEnabled(p), 0, "[P1-03] Open unrelated screen refuses toggleEnabled");
            c.assertTrue(java.util.Objects.equals(GameModes.state(p).get(GearTomeVault.STATE_KEY), stateBeforeScreenCopy),
                "[P1-03] Open unrelated screen leaves vault NBT untouched");
            c.assertTrue(p.containerMenu == existing, "Existing container screen stays undisturbed");
            p.closeContainer();

            // [P1-03] With player's OWN TomeMenu open and empty cursor, /tome off succeeds, refreshes icons to OFF, and clears preview.
            c.assertValueEqual(GearTomeVault.openMenu(p), 1, "Own TomeMenu opens");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "Own TomeMenu stages preview");
            c.assertValueEqual(s.runCmd(p, "tome off"), 1, "[P1-03] /tome off succeeds with own TomeMenu open");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "[P1-03] /tome off clears pending preview in TomeMenu");
            c.assertFalse(GearTomeVault.state(p).enabled(), "[P1-03] /tome off disables vault");
            c.assertTrue(p.containerMenu.getSlot(GearTomeVault.STATUS_SLOT).getItem().getHoverName().getString().contains("OFF"),
                "[P1-03] TomeMenu STATUS_SLOT immediately refreshed to OFF");
            c.assertTrue(p.containerMenu.getSlot(GearTomeVault.TOGGLE_SLOT).getItem().getHoverName().getString().contains("OFF"),
                "[P1-03] TomeMenu TOGGLE_SLOT immediately refreshed to OFF");
            c.assertFalse(p.containerMenu.getSlot(GearTomeVault.CONFIRM_SLOT).getItem().is(Items.EMERALD),
                "[P1-03] TomeMenu CONFIRM_SLOT disarmed after /tome off");
            p.closeContainer();
            c.assertValueEqual(s.runCmd(p, "tome on"), 1, "Re-enable vault after own-menu /tome off check");

            // ADVENTURE game type refused.
            p.setGameMode(GameType.ADVENTURE);
            try {
                c.assertFalse(GearTomeVault.canMutate(p), "ADVENTURE refused by canMutate");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "ADVENTURE refuses extractSingle");
                c.assertValueEqual(GearTomeVault.openMenu(p), 0, "ADVENTURE refuses openMenu");
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // SPECTATOR game type refused SILENTLY (ZERO chat or overlay packets!).
            p.setGameMode(GameType.SPECTATOR);
            try {
                drainMessages(joined);
                c.assertFalse(GearTomeVault.canUseCommand(p), "SPECTATOR refused by canUseCommand");
                c.assertValueEqual(GearTomeVault.openMenu(p), 0, "SPECTATOR openMenu returns 0");
                c.assertValueEqual(GearTomeVault.showStatus(p), 0, "SPECTATOR showStatus returns 0");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "SPECTATOR extractSingle returns 0");
                c.assertValueEqual(GearTomeVault.confirmPending(p), 0, "SPECTATOR confirmPending returns 0");
                c.assertValueEqual(s.runCmd(p, "tome"), 0, "[P2-04] SPECTATOR /tome returns 0");
                c.assertValueEqual(s.runCmd(p, "tome status"), 0, "[P2-04] SPECTATOR /tome status returns 0");
                c.assertValueEqual(s.runCmd(p, "tome extract"), 0, "[P2-04] SPECTATOR /tome extract returns 0");
                c.assertValueEqual(s.runCmd(p, "tome confirm"), 0, "[P2-04] SPECTATOR /tome confirm returns 0");
                c.assertValueEqual(s.runCmd(p, "tome off"), 0, "[P2-04] SPECTATOR /tome off returns 0");
                List<String> spectatorMsgs = drainMessages(joined);
                c.assertTrue(spectatorMsgs.isEmpty(),
                    "SPECTATOR must receive ZERO chat/overlay messages, got: " + spectatorMsgs);
            } finally {
                p.setGameMode(GameType.SURVIVAL);
            }

            // Mode-world mismatch, HUB mode, and corrupted active mode string caught safely.
            String prevActive = GameModes.state(p).getStringOr("active", "SURVIVAL");
            try {
                GameModes.state(p).putString("active", GameModes.Mode.HUB.name());
                c.assertFalse(GearTomeVault.canMutate(p), "HUB mode in Survival world refused");
                GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
                c.assertFalse(GearTomeVault.canMutate(p), "CREATIVE mode in Survival world refused");
                GameModes.state(p).putString("active", "CORRUPTED_FUTURE_MODE");
                c.assertTrue(GearTomeVault.safeMode(p) == null, "safeMode catches IllegalStateException cleanly");
                c.assertFalse(GearTomeVault.canUseCommand(p), "Corrupted mode refused by canUseCommand");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "Corrupted mode refuses extractSingle");
                // Wrong-type "active" tag (IntTag instead of StringTag) must fail closed!
                GameModes.state(p).putInt("active", 1);
                c.assertTrue(GearTomeVault.safeMode(p) == null, "Wrong-type IntTag active fails safeMode closed");
                c.assertFalse(GearTomeVault.canUseCommand(p), "Wrong-type IntTag active refused by canUseCommand");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "Wrong-type IntTag active refuses extractSingle");
            } finally {
                GameModes.state(p).putString("active", prevActive);
            }

            // Transition marker blocks mutations.
            UUID id = p.getUUID();
            GameModes.TRANSITIONS.add(id);
            try {
                c.assertFalse(GearTomeVault.canMutate(p), "Active mode transition blocks canMutate");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "Transitioning player refused");
            } finally {
                GameModes.TRANSITIONS.remove(id);
            }

            // Outside world border refused cleanly (restore border immediately in finally).
            WorldBorder border = c.getLevel().getWorldBorder();
            double origX = border.getCenterX();
            double origZ = border.getCenterZ();
            double origSize = border.getSize();
            try {
                border.setCenter(p.getX() + 5000.0, p.getZ() + 5000.0);
                border.setSize(10.0);
                c.assertFalse(border.isWithinBounds(p.blockPosition()), "Player is outside shrunken world border");
                c.assertFalse(GearTomeVault.canMutate(p), "Outside world border blocks canMutate");
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "Outside world border refuses extractSingle");
                c.assertValueEqual(GearTomeVault.openMenu(p), 0, "Outside world border refuses openMenu");
            } finally {
                border.setCenter(origX, origZ);
                border.setSize(origSize);
            }

            // Toggle OFF pauses extraction; /tome toggle on re-enables.
            s.runCmd(p, "tome toggle");
            c.assertFalse(GearTomeVault.state(p).enabled(), "/tome toggle turns enabled=false");
            c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "Paused vault refuses extractSingle");
            s.runCmd(p, "tome extract");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Paused /tome extract stages no preview");
            c.assertValueEqual(p.getInventory().getItem(0).getEnchantments().getLevel(sharp), 3,
                "Paused vault leaves sword intact");

            s.runCmd(p, "tome toggle");
            c.assertTrue(GearTomeVault.state(p).enabled(), "/tome toggle on re-enables vault");
            c.assertValueEqual(GearTomeVault.extractSingle(p, null), 1, "Re-enabled vault stages preview");
            c.assertValueEqual(GearTomeVault.cancelPending(p), 1, "Cancel clears staged preview");
            c.assertFalse(GearTomeVault.hasPendingPreview(p), "Preview cleared after cancel");

            // [P3-08] Real non-Survival dimension check (HUB world via GameModes.switchNow).
            ServerPlayer hubP = s.survivorSession("tv-hub", 6).player;
            GameModes.switchNow(hubP, GameModes.Mode.HUB, null);
            s.onClose(() -> GameModes.cancelPending(hubP));
            s.await("[P3-08] HUB world entry", 240, () ->
                GameModes.current(hubP) == GameModes.Mode.HUB
                    && GameModes.of(hubP.level()) == GameModes.Mode.HUB,
                () -> {
                    hubP.getInventory().setItem(0, makeGear(
                        hubP.level(), new ItemStack(Items.DIAMOND_SWORD),
                        List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0
                    ));
                    hubP.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                    hubP.setExperienceLevels(10);
                    c.assertFalse(GearTomeVault.canUseCommand(hubP), "[P3-08] HUB world refused by canUseCommand");
                    c.assertFalse(GearTomeVault.canMutate(hubP), "[P3-08] HUB world refused by canMutate");
                    c.assertValueEqual(GearTomeVault.extractSingle(hubP, null), 0, "[P3-08] HUB world refuses extractSingle");
                    c.assertValueEqual(GearTomeVault.openMenu(hubP), 0, "[P3-08] HUB world refuses openMenu");
                    s.succeed();
                }
            );
        });
    }

    // ---- 8. Mode-keyed disk persistence, unknown/malformed NBT, PUA sanitization ----

    @GameTest(maxTicks = 1200)
    public void modeKeyedPersistencePreservesFutureMalformedNbtAndSanitizesPua(GameTestHelper c) {
        run(c, s -> {
            // Text sanitization: §. pairs, stray §, ISO controls, Unicode FORMAT, AND PUA U+E000-U+F8FF.
            String dirty = "§aHello§l World\u200B\u202E\n\r\t\u0000§";
            c.assertValueEqual(GearTomeVault.sanitize(dirty), "Hello World",
                "sanitize strips §., stray §, ISO controls, and FORMAT chars");
            String puaDirty = "§aTest\uE000\uE123\uF8FF\u200B\n";
            c.assertValueEqual(GearTomeVault.sanitize(puaDirty), "Test",
                "sanitize strips PUA U+E000-U+F8FF code points");
            String longEmoji = "§a" + "😀".repeat(140) + "\u202E\uE001";
            String capped = GearTomeVault.capOverlay(longEmoji);
            c.assertValueEqual(capped.codePointCount(0, capped.length()), GearTomeVault.MAX_OVERLAY_CODE_POINTS,
                "capOverlay caps at 120 Unicode code points without splitting surrogate pairs");
            assertCleanText(c, capped, "Capped emoji overlay");

            // Mode-keyed persistence across disk reload + mode isolation.
            NativeSessionFixture.Joined joined = s.survivorSession("tv-persist", 2);
            ServerPlayer p = joined.player;
            ItemStack sword = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5)), 0
            );
            p.getInventory().setItem(0, sword);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);

            long timeBefore = GearTomeVault.overworldTime(p);
            c.assertValueEqual(s.runCmd(p, "tome extract sharpness"), 1, "Preview succeeds before persist test");
            c.assertValueEqual(s.runCmd(p, "tome confirm"), 1, "Confirm succeeds before persist test");
            c.assertValueEqual(s.runCmd(p, "tome off"), 1, "/tome off succeeds before persist test");
            // [P2-03] No manual PlayerPersistence.save(p): reload BEFORE disconnect to prove GearTomeVault itself flushed .dat!
            ServerPlayer immediateDisk = reloadFromDisk(p);
            CompoundTag immVault = GameModes.state(immediateDisk).getCompoundOrEmpty(GearTomeVault.STATE_KEY);
            c.assertTrue(immVault.get("format") instanceof IntTag ifmt && ifmt.value() == GearTomeVault.FORMAT_VERSION,
                "[P2-03] GearTomeVault flushed format=IntTag(1) directly to .dat before disconnect");
            CompoundTag immSurv = immVault.getCompoundOrEmpty("modes").getCompoundOrEmpty(GameModes.Mode.SURVIVAL.name());
            c.assertTrue(immSurv.get("enabled") instanceof ByteTag ien && ien.value() == 0,
                "[P2-03] GearTomeVault flushed enabled=ByteTag(0) directly to .dat before disconnect");
            c.assertTrue(immSurv.get("extractions") instanceof LongTag iext && iext.value() == 1L,
                "[P2-03] GearTomeVault flushed extractions=LongTag(1) directly to .dat before disconnect");
            c.assertTrue(immSurv.get("xp_levels_spent") instanceof LongTag ixp && ixp.value() == 7L,
                "[P2-03] GearTomeVault flushed xp_levels_spent=LongTag(7) directly to .dat before disconnect");

            // Inspect raw NBT saved on disk before reconnect.
            CompoundTag survivalTag = extractModeTag(p, GameModes.Mode.SURVIVAL);
            CompoundTag rootVault = extractVaultTag(p);
            c.assertTrue(rootVault.get("format") instanceof IntTag fmt && fmt.value() == GearTomeVault.FORMAT_VERSION,
                "Root vault format is IntTag(1)");
            c.assertTrue(survivalTag.get("enabled") instanceof ByteTag en && en.value() == 0,
                "SURVIVAL enabled is strict ByteTag(0)");
            c.assertTrue(survivalTag.get("extractions") instanceof LongTag ext && ext.value() == 1L,
                "SURVIVAL extractions is LongTag(1)");
            c.assertTrue(survivalTag.get("enchants_extracted") instanceof LongTag ee && ee.value() == 1L,
                "SURVIVAL enchants_extracted is LongTag(1)");
            c.assertTrue(survivalTag.get("xp_levels_spent") instanceof LongTag xp && xp.value() == 7L,
                "SURVIVAL xp_levels_spent is LongTag(7)");
            c.assertTrue(survivalTag.get("last_extract_time") instanceof LongTag lt && lt.value() >= timeBefore,
                "SURVIVAL last_extract_time is LongTag >= overworld gameTime");

            // Confirm HARDCORE and CREATIVE mode tags were NOT touched by SURVIVAL extraction/toggle.
            CompoundTag modesTag = rootVault.getCompoundOrEmpty("modes");
            c.assertFalse(modesTag.contains(GameModes.Mode.HARDCORE.name()),
                "HARDCORE mode tag remains untouched/isolated");
            c.assertFalse(modesTag.contains(GameModes.Mode.CREATIVE.name()),
                "CREATIVE mode tag remains untouched/isolated");

            s.reconnect(joined, reconnected -> {
                ServerPlayer rp = reconnected.player;
                var loaded = GearTomeVault.state(rp);
                c.assertFalse(loaded.enabled(), "SURVIVAL enabled=false persisted across reconnect");
                c.assertValueEqual(loaded.extractions(), 1L, "SURVIVAL extractions=1 persisted");
                c.assertValueEqual(loaded.enchantsExtracted(), 1L, "SURVIVAL enchants_extracted=1 persisted");
                c.assertValueEqual(loaded.xpLevelsSpent(), 7L, "SURVIVAL xp_levels_spent=7 persisted");

                // Reload directly from saved .dat file to confirm disk schema matches.
                ServerPlayer diskReloaded = reloadFromDisk(rp);
                CompoundTag diskVault = GameModes.state(diskReloaded).getCompoundOrEmpty(GearTomeVault.STATE_KEY);
                c.assertTrue(diskVault.get("format") instanceof IntTag dfmt && dfmt.value() == GearTomeVault.FORMAT_VERSION,
                    "On-disk format is IntTag(1)");
                CompoundTag diskSurv = diskVault.getCompoundOrEmpty("modes").getCompoundOrEmpty(GameModes.Mode.SURVIVAL.name());
                c.assertTrue(diskSurv.get("enabled") instanceof ByteTag den && den.value() == 0,
                    "On-disk SURVIVAL enabled is strict ByteTag(0)");
                c.assertTrue(diskSurv.get("extractions") instanceof LongTag dext && dext.value() == 1L,
                    "On-disk SURVIVAL extractions is LongTag(1)");
                c.assertTrue(diskSurv.get("enchants_extracted") instanceof LongTag dee && dee.value() == 1L,
                    "On-disk SURVIVAL enchants_extracted is LongTag(1)");
                c.assertTrue(diskSurv.get("xp_levels_spent") instanceof LongTag dxp && dxp.value() == 7L,
                    "On-disk SURVIVAL xp_levels_spent is LongTag(7)");
                c.assertTrue(diskSurv.get("last_extract_time") instanceof LongTag dlt && dlt.value() >= timeBefore,
                    "On-disk SURVIVAL last_extract_time is LongTag >= overworld gameTime");

                // Prepare gear for fail-closed mutation checks against future/malformed NBT.
                rp.getInventory().clearContent();
                rp.getInventory().setItem(0, makeGear(
                    c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                    List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0
                ));
                rp.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                rp.setExperienceLevels(15);

                // Unknown future format = 99 with extra fields.
                CompoundTag future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("future_field", "preserve-me");
                CompoundTag futureModes = new CompoundTag();
                CompoundTag futureSurv = new CompoundTag();
                futureSurv.putByte("enabled", (byte) 1);
                futureModes.put("SURVIVAL", futureSurv);
                future.put("modes", futureModes);

                // Malformed format = StringTag("1").
                CompoundTag badFormat = new CompoundTag();
                badFormat.put("format", StringTag.valueOf("1"));
                badFormat.put("modes", new CompoundTag());

                // Malformed enabled = ByteTag(2).
                CompoundTag badEnabledByte = new CompoundTag();
                badEnabledByte.putInt("format", 1);
                CompoundTag bm1 = new CompoundTag();
                CompoundTag bs1 = new CompoundTag();
                bs1.putByte("enabled", (byte) 2);
                bm1.put("SURVIVAL", bs1);
                badEnabledByte.put("modes", bm1);

                // Malformed extractions = LongTag(-5).
                CompoundTag badNegative = new CompoundTag();
                badNegative.putInt("format", 1);
                CompoundTag bm2 = new CompoundTag();
                CompoundTag bs2 = new CompoundTag();
                bs2.putByte("enabled", (byte) 1);
                bs2.putLong("extractions", -5L);
                bm2.put("SURVIVAL", bs2);
                badNegative.put("modes", bm2);

                // Malformed enabled = StringTag("yes").
                CompoundTag badEnabledType = new CompoundTag();
                badEnabledType.putInt("format", 1);
                CompoundTag bm3 = new CompoundTag();
                CompoundTag bs3 = new CompoundTag();
                bs3.put("enabled", StringTag.valueOf("yes"));
                bm3.put("SURVIVAL", bs3);
                badEnabledType.put("modes", bm3);

                // [P1-01] Unknown mode key with string value inside "modes": {format: 1, modes: {FOO: "bad"}}.
                CompoundTag badUnknownModeType = new CompoundTag();
                badUnknownModeType.putInt("format", 1);
                CompoundTag bm4 = new CompoundTag();
                bm4.put("FOO", StringTag.valueOf("bad"));
                badUnknownModeType.put("modes", bm4);

                // [P1-01] Unknown future mode key with compound value: {format: 1, modes: {FUTURE_MODE: {enabled: 1b}}}.
                CompoundTag badFutureMode = new CompoundTag();
                badFutureMode.putInt("format", 1);
                CompoundTag bm5 = new CompoundTag();
                CompoundTag fm5 = new CompoundTag();
                fm5.putByte("enabled", (byte) 1);
                bm5.put("FUTURE_MODE", fm5);
                badFutureMode.put("modes", bm5);

                // [P2-05/P3-06] Root StringTag("corrupt").
                Tag badRootString = StringTag.valueOf("corrupt");

                // [P2-05/P3-06] {format: 1, modes: "not_a_compound"}.
                CompoundTag badModesType = new CompoundTag();
                badModesType.putInt("format", 1);
                badModesType.put("modes", StringTag.valueOf("not_a_compound"));

                // [P2-05/P3-06] Unknown top-level sibling key: {format: 1, extra_future: 1, modes: {}}.
                CompoundTag badTopLevelKey = new CompoundTag();
                badTopLevelKey.putInt("format", 1);
                badTopLevelKey.putInt("extra_future", 1);
                badTopLevelKey.put("modes", new CompoundTag());

                // [P2-05/P3-06] Unknown mode-level key: {format: 1, modes: {SURVIVAL: {enabled: 1b, future_stat: 7L}}}.
                CompoundTag badModeKey = new CompoundTag();
                badModeKey.putInt("format", 1);
                CompoundTag bm6 = new CompoundTag();
                CompoundTag bs6 = new CompoundTag();
                bs6.putByte("enabled", (byte) 1);
                bs6.putLong("future_stat", 7L);
                bm6.put("SURVIVAL", bs6);
                badModeKey.put("modes", bm6);

                Holder<Enchantment> sharp2 = enchant(c.getLevel(), Enchantments.SHARPNESS);
                List<Tag> untouchableTags = List.of(
                    future, badFormat, badEnabledByte, badNegative, badEnabledType,
                    badUnknownModeType, badFutureMode,
                    badRootString, badModesType, badTopLevelKey, badModeKey
                );
                boolean checkedStatusMsg = false;
                for (Tag raw : untouchableTags) {
                    Tag snapshot = raw.copy();
                    GameModes.state(rp).put(GearTomeVault.STATE_KEY, raw.copy());
                    c.assertFalse(GearTomeVault.writable(rp), "Unrecognized/malformed tag must be non-writable: " + raw);
                    if (!checkedStatusMsg) {
                        checkedStatusMsg = true;
                        drainMessages(reconnected);
                        c.assertValueEqual(s.runCmd(rp, "tome status"), 0,
                            "[P2-05] /tome status refuses unrecognized format");
                        List<String> statusMsgs = drainMessages(reconnected);
                        c.assertTrue(statusMsgs.stream().anyMatch(m -> m.toLowerCase(java.util.Locale.ROOT).contains("unrecognized")
                            || m.toLowerCase(java.util.Locale.ROOT).contains("preserved")),
                            "[P2-05] /tome status reports unrecognized/preserved format (not OFF), got: " + statusMsgs);
                        c.assertFalse(statusMsgs.stream().anyMatch(m -> m.contains("· OFF")),
                            "[P2-05] /tome status must NOT misreport unrecognized format as OFF: " + statusMsgs);
                    } else {
                        c.assertValueEqual(s.runCmd(rp, "tome status"), 0,
                            "[P2-05] /tome status refuses unrecognized format");
                    }
                    c.assertValueEqual(GearTomeVault.extractSingle(rp, null), 0, "extractSingle fails closed");
                    c.assertValueEqual(GearTomeVault.stripAll(rp), 0, "stripAll fails closed");
                    c.assertValueEqual(GearTomeVault.toggleEnabled(rp), 0, "toggleEnabled fails closed");
                    c.assertValueEqual(GearTomeVault.setEnabled(rp, true), 0, "setEnabled(true) fails closed");
                    c.assertValueEqual(GearTomeVault.setEnabled(rp, false), 0, "setEnabled(false) fails closed");
                    c.assertValueEqual(s.runCmd(rp, "tome extract"), 0, "Command /tome extract fails closed");
                    c.assertValueEqual(s.runCmd(rp, "tome strip"), 0, "Command /tome strip fails closed");
                    c.assertValueEqual(s.runCmd(rp, "tome toggle"), 0, "Command /tome toggle fails closed");
                    c.assertValueEqual(GameModes.state(rp).get(GearTomeVault.STATE_KEY), snapshot,
                        "Raw NBT tag MUST stay byte-for-byte identical after refused commands");
                    c.assertValueEqual(rp.getInventory().getItem(0).getEnchantments().getLevel(sharp2), 2,
                        "Refused NBT leaves Sharpness II on sword");
                    c.assertTrue(findEnchantedBooks(rp).isEmpty(), "Refused NBT creates zero enchanted books");
                    c.assertValueEqual(rp.experienceLevel, 15, "Refused NBT leaves XP untouched");
                    c.assertValueEqual(countPlainBooks(rp), 1, "Refused NBT leaves blank book untouched");
                }

                // Switch player to CREATIVE to prove mode isolation live (SURVIVAL disabled, CREATIVE defaults enabled=true, extractions=0).
                GameModes.state(rp).put(GearTomeVault.STATE_KEY, rootVault.copy());
                GameModes.switchNow(rp, GameModes.Mode.CREATIVE, null);
                s.onClose(() -> GameModes.cancelPending(rp));
                s.await("Creative mode isolation check", 240, () ->
                    GameModes.current(rp) == GameModes.Mode.CREATIVE
                        && GameModes.of(rp.level()) == GameModes.Mode.CREATIVE,
                    () -> {
                        if (rp.containerMenu != rp.inventoryMenu) rp.closeContainer();
                        var crState = GearTomeVault.state(rp);
                        c.assertTrue(crState.enabled(), "CREATIVE mode remains independently enabled=true");
                        c.assertValueEqual(crState.extractions(), 0L, "CREATIVE mode remains independently extractions=0");
                        s.succeed();
                    }
                );
            });
        });
    }

    // ---- Container snapshot helper for full conservation assertions ----

    private static final EquipmentSlot[] ARMOR_SLOTS = {
        EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static final class ContainerSnapshot {
        final ItemStack[] main = new ItemStack[GearTomeVault.MAIN_INVENTORY_SIZE];
        final ItemStack[] armor = new ItemStack[ARMOR_SLOTS.length];
        final ItemStack offhand;
        final ItemStack cursor;
        final int xpLevel;
        final float xpProgress;
        final int xpTotal;
        final Tag vaultState;
        final Set<UUID> existingDrops = new LinkedHashSet<>();
        final AABB dropBox;

        ContainerSnapshot(ServerPlayer p) {
            for (int i = 0; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                main[i] = p.getInventory().getItem(i).copy();
            }
            for (int i = 0; i < ARMOR_SLOTS.length; i++) {
                armor[i] = p.getItemBySlot(ARMOR_SLOTS[i]).copy();
            }
            this.offhand = p.getItemBySlot(EquipmentSlot.OFFHAND).copy();
            this.cursor = p.containerMenu.getCarried().copy();
            this.xpLevel = p.experienceLevel;
            this.xpProgress = p.experienceProgress;
            this.xpTotal = p.totalExperience;
            Tag rawVault = GameModes.state(p).get(GearTomeVault.STATE_KEY);
            this.vaultState = rawVault != null ? rawVault.copy() : null;
            this.dropBox = p.getBoundingBox().inflate(6.0);
            p.level().getEntitiesOfClass(ItemEntity.class, dropBox).forEach(e -> existingDrops.add(e.getUUID()));
        }

        private static boolean exactStackEqual(ItemStack a, ItemStack b) {
            if (a.isEmpty() && b.isEmpty()) return true;
            return a.getCount() == b.getCount() && ItemStack.isSameItemSameComponents(a, b);
        }

        void assertZeroDrops(GameTestHelper c, ServerPlayer p, String label) {
            List<ItemEntity> spawned = p.level().getEntitiesOfClass(
                ItemEntity.class, dropBox, e -> !existingDrops.contains(e.getUUID())
            );
            c.assertTrue(spawned.isEmpty(), label + " must spawn 0 ItemEntity drops, got " + spawned.size());
        }

        void assertArmorOffhandCursorUnchanged(GameTestHelper c, ServerPlayer p, String label) {
            for (int i = 0; i < ARMOR_SLOTS.length; i++) {
                c.assertTrue(exactStackEqual(armor[i], p.getItemBySlot(ARMOR_SLOTS[i])),
                    label + " armor slot " + ARMOR_SLOTS[i].name() + " unchanged");
            }
            c.assertTrue(exactStackEqual(offhand, p.getItemBySlot(EquipmentSlot.OFFHAND)),
                label + " offhand unchanged");
            c.assertTrue(exactStackEqual(cursor, p.containerMenu.getCarried()),
                label + " cursor unchanged");
        }

        void assertCompletelyUnchanged(GameTestHelper c, ServerPlayer p, String label) {
            for (int i = 0; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                c.assertTrue(exactStackEqual(main[i], p.getInventory().getItem(i)),
                    label + " main slot " + i + " unchanged");
            }
            assertArmorOffhandCursorUnchanged(c, p, label);
            c.assertValueEqual(p.experienceLevel, xpLevel, label + " XP level unchanged");
            c.assertTrue(Float.compare(p.experienceProgress, xpProgress) == 0, label + " XP progress unchanged");
            c.assertValueEqual(p.totalExperience, xpTotal, label + " total XP unchanged");
            Tag nowVault = GameModes.state(p).get(GearTomeVault.STATE_KEY);
            if (vaultState == null) {
                c.assertTrue(nowVault == null, label + " vault NBT remained absent");
            } else {
                c.assertValueEqual(nowVault, vaultState, label + " vault NBT unchanged");
            }
            assertZeroDrops(c, p, label);
        }
    }

    private static void equipNonMainContainers(ServerPlayer p) {
        p.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET));
        p.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
        p.setItemSlot(EquipmentSlot.LEGS, new ItemStack(Items.IRON_LEGGINGS));
        p.setItemSlot(EquipmentSlot.FEET, new ItemStack(Items.IRON_BOOTS));
        p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
    }

    // ---- 9. Vanilla AnvilMenu reuse + damage, name, REPAIR_COST preservation ----

    @GameTest(maxTicks = 1200)
    public void anvilReuseAndPreservationOfDamageNameAndRepairCost(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-anvil", 2).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);

            ItemStack sword = makeGear(
                c.getLevel(),
                new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5)),
                7
            );
            sword.set(DataComponents.DAMAGE, 42);
            sword.set(DataComponents.CUSTOM_NAME, Component.literal("Test Blade"));
            c.assertFalse(sword.isEnchantable(), "Enchanted sword reports isEnchantable() == false");

            p.getInventory().setItem(0, sword);
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);

            s.runCmd(p, "tome extract sharpness");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), "Preview staged for named damaged sword");
            s.runCmd(p, "tome confirm");

            ItemStack stripped = p.getInventory().getItem(0);
            c.assertValueEqual(stripped.getOrDefault(DataComponents.DAMAGE, 0), 42, "DAMAGE preserved at 42");
            c.assertValueEqual(stripped.getOrDefault(DataComponents.REPAIR_COST, 0), 7, "REPAIR_COST preserved at 7");
            Component strippedName = stripped.get(DataComponents.CUSTOM_NAME);
            c.assertTrue(strippedName != null && "Test Blade".equals(strippedName.getString()),
                "CUSTOM_NAME preserved as 'Test Blade'");
            c.assertTrue(stripped.has(DataComponents.ENCHANTMENTS),
                "ENCHANTMENTS component stays present as EMPTY (never remove()d)");
            c.assertTrue(stripped.isEnchantable(),
                "Stripped sword with ENCHANTMENTS=EMPTY reports isEnchantable() == true");

            // Prove why NEVER calling remove(ENCHANTMENTS) matters in MC 26.4-snapshot-5.
            ItemStack illegallyRemoved = stripped.copy();
            illegallyRemoved.remove(DataComponents.ENCHANTMENTS);
            c.assertFalse(illegallyRemoved.isEnchantable(),
                "Removing DataComponents.ENCHANTMENTS breaks isEnchantable() in MC 26.4-snapshot-5");

            List<ItemStack> books = findEnchantedBooks(p);
            c.assertValueEqual(books.size(), 1, "Single Sharpness V book produced");
            ItemStack sharpBook = books.getFirst();
            c.assertValueEqual(sharpBook.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).getLevel(sharp), 5,
                "Extracted book carries Sharpness V");

            // Real AnvilMenu reuse with a real placed Blocks.ANVIL (restored in try/finally).
            BlockPos anvilPos = c.absolutePos(new BlockPos(4, 2, 4));
            BlockState previousBlock = c.getLevel().getBlockState(anvilPos);
            c.getLevel().setBlock(anvilPos, Blocks.ANVIL.defaultBlockState(), Block.UPDATE_CLIENTS);
            try {
                AnvilMenu anvil = new AnvilMenu(1, p.getInventory(), ContainerLevelAccess.create(c.getLevel(), anvilPos));
                anvil.getSlot(AnvilMenu.INPUT_SLOT).set(stripped.copy());
                anvil.getSlot(AnvilMenu.ADDITIONAL_SLOT).set(sharpBook.copy());
                anvil.setItemName("Test Blade");
                anvil.createResult();
                ItemStack result = anvil.getSlot(AnvilMenu.RESULT_SLOT).getItem();
                c.assertFalse(result.isEmpty(), "Real AnvilMenu produces non-empty re-enchanted result");
                c.assertTrue(result.is(Items.DIAMOND_SWORD), "Anvil result is diamond sword");
                c.assertValueEqual(result.getEnchantments().getLevel(sharp), 5, "Anvil restores Sharpness V");
                c.assertValueEqual(result.getOrDefault(DataComponents.DAMAGE, 0), 42, "Anvil preserves DAMAGE == 42");
                Component resultName = result.get(DataComponents.CUSTOM_NAME);
                c.assertTrue(resultName != null && "Test Blade".equals(resultName.getString()),
                    "Anvil preserves CUSTOM_NAME == 'Test Blade'");
                int anvilCost = anvil.getCost();
                p.setExperienceLevels(Math.max(p.experienceLevel, anvilCost + 1));
                p.getInventory().setItem(0, ItemStack.EMPTY);
                p.getInventory().setItem(1, ItemStack.EMPTY);
                anvil.clicked(AnvilMenu.RESULT_SLOT, 0, ContainerInput.QUICK_MOVE, p);
                c.assertTrue(anvil.getSlot(AnvilMenu.INPUT_SLOT).getItem().isEmpty(),
                    "Taking Anvil result consumes input sword");
                c.assertTrue(anvil.getSlot(AnvilMenu.ADDITIONAL_SLOT).getItem().isEmpty(),
                    "Taking Anvil result consumes extracted enchanted book");
                // [P2-08] Verify player's inventory actually holds the re-enchanted sword with incremented REPAIR_COST.
                ItemStack reenchanted = ItemStack.EMPTY;
                for (int i = 0; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                    ItemStack st = p.getInventory().getItem(i);
                    if (st.is(Items.DIAMOND_SWORD)) {
                        reenchanted = st;
                        break;
                    }
                }
                c.assertFalse(reenchanted.isEmpty(), "[P2-08] Player inventory holds re-enchanted sword from AnvilMenu");
                c.assertValueEqual(reenchanted.getEnchantments().getLevel(sharp), 5,
                    "[P2-08] Inventory sword retains Sharpness V");
                c.assertValueEqual(reenchanted.getOrDefault(DataComponents.DAMAGE, 0), 42,
                    "[P2-08] Inventory sword retains DAMAGE == 42");
                Component invName = reenchanted.get(DataComponents.CUSTOM_NAME);
                c.assertTrue(invName != null && "Test Blade".equals(invName.getString()),
                    "[P2-08] Inventory sword retains CUSTOM_NAME == 'Test Blade'");
                c.assertTrue(reenchanted.getOrDefault(DataComponents.REPAIR_COST, 0) > 7,
                    "[P2-08] Inventory sword has incremented REPAIR_COST > 7");
            } finally {
                c.getLevel().setBlock(anvilPos, previousBlock, Block.UPDATE_CLIENTS);
            }

            // [P1-06] Armor DataComponents.TRIM & custom DataComponents.LORE preservation across extraction.
            // Plus [Claude P2] real AnvilMenu 2-book combine test & [Claude P3] multi-enchant action bar cap check!
            NativeSessionFixture.Joined anvilJoined = s.players.getFirst();
            s.later(GearTomeVault.COOLDOWN_TICKS + 2, () -> {
                Holder<Enchantment> prot = enchant(c.getLevel(), Enchantments.PROTECTION);
                Holder<TrimMaterial> trimMat = c.getLevel().registryAccess()
                    .lookupOrThrow(Registries.TRIM_MATERIAL).getOrThrow(TrimMaterials.GOLD);
                Holder<TrimPattern> trimPat = c.getLevel().registryAccess()
                    .lookupOrThrow(Registries.TRIM_PATTERN).getOrThrow(TrimPatterns.SENTRY);
                ArmorTrim expectedTrim = new ArmorTrim(trimMat, trimPat);
                ItemLore expectedLore = new ItemLore(List.of(Component.literal("Guild Armor")));

                ItemStack chest = makeGear(
                    c.getLevel(), new ItemStack(Items.DIAMOND_CHESTPLATE),
                    List.of(new EnchantEntry(Enchantments.PROTECTION, 4)), 0
                );
                chest.set(DataComponents.TRIM, expectedTrim);
                chest.set(DataComponents.LORE, expectedLore);
                p.getInventory().clearContent();
                p.getInventory().setItem(0, chest);
                p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                p.getInventory().setSelectedSlot(0);
                p.setExperienceLevels(20);
                if (p.containerMenu != p.inventoryMenu) p.closeContainer();
                p.inventoryMenu.setCarried(ItemStack.EMPTY);
                c.assertTrue(p.containerMenu == p.inventoryMenu && p.inventoryMenu.getCarried().isEmpty(),
                    "[P1-06] Player has empty screen and cursor before extraction");

                drainMessages(anvilJoined);
                int extRes = s.runCmd(p, "tome extract protection");
                List<String> extMsgs = drainMessages(anvilJoined);
                c.assertValueEqual(extRes, 1, "[P1-06] Preview staged for trimmed chestplate, msgs=" + extMsgs);
                c.assertValueEqual(s.runCmd(p, "tome confirm"), 1, "[P1-06] Confirm succeeds for trimmed chestplate");

                ItemStack strippedChest = p.getInventory().getItem(0);
                c.assertValueEqual(strippedChest.getEnchantments().getLevel(prot), 0, "[P1-06] Protection IV removed");
                c.assertValueEqual(strippedChest.get(DataComponents.TRIM), expectedTrim,
                    "[P1-06] DataComponents.TRIM preserved verbatim");
                c.assertValueEqual(strippedChest.get(DataComponents.LORE), expectedLore,
                    "[P1-06] Custom DataComponents.LORE preserved verbatim");
                c.assertTrue(strippedChest.has(DataComponents.ENCHANTMENTS),
                    "[P1-06] ENCHANTMENTS component stays present on stripped chestplate");
                c.assertTrue(strippedChest.isEnchantable(),
                    "[P1-06] Stripped chestplate remains enchantable");

                // [Claude P2] Real AnvilMenu 2-book combine: two extracted Sharpness IV books -> Sharpness V with NO stale LORE!
                s.later(GearTomeVault.COOLDOWN_TICKS + 2, () -> {
                    NativeSessionFixture.Joined combA = s.survivorSession("tv-comb-a", 4);
                    NativeSessionFixture.Joined combB = s.survivorSession("tv-comb-b", 6);
                    ItemStack s4a = makeGear(c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                        List.of(new EnchantEntry(Enchantments.SHARPNESS, 4)), 0);
                    combA.player.getInventory().setItem(0, s4a.copy());
                    combA.player.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                    combA.player.setExperienceLevels(20);
                    c.assertValueEqual(s.runCmd(combA.player, "tome extract sharpness"), 1, "combA preview");
                    c.assertValueEqual(s.runCmd(combA.player, "tome confirm"), 1, "combA confirm");
                    ItemStack bookA = findEnchantedBooks(combA.player).getFirst();
                    assertPureVanillaExtractedBook(c, bookA, "[Claude P2] Extracted Sharpness IV book A");

                    combB.player.getInventory().setItem(0, s4a.copy());
                    combB.player.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                    combB.player.setExperienceLevels(20);
                    c.assertValueEqual(s.runCmd(combB.player, "tome extract sharpness"), 1, "combB preview");
                    c.assertValueEqual(s.runCmd(combB.player, "tome confirm"), 1, "combB confirm");
                    ItemStack bookB = findEnchantedBooks(combB.player).getFirst();
                    assertPureVanillaExtractedBook(c, bookB, "[Claude P2] Extracted Sharpness IV book B");

                    BlockState prevB = c.getLevel().getBlockState(anvilPos);
                    c.getLevel().setBlock(anvilPos, Blocks.ANVIL.defaultBlockState(), Block.UPDATE_CLIENTS);
                    try {
                        AnvilMenu combAnvil = new AnvilMenu(2, combA.player.getInventory(),
                            ContainerLevelAccess.create(c.getLevel(), anvilPos));
                        combAnvil.getSlot(AnvilMenu.INPUT_SLOT).set(bookA.copy());
                        combAnvil.getSlot(AnvilMenu.ADDITIONAL_SLOT).set(bookB.copy());
                        combAnvil.createResult();
                        ItemStack combined = combAnvil.getSlot(AnvilMenu.RESULT_SLOT).getItem();
                        c.assertTrue(combined.is(Items.ENCHANTED_BOOK), "[Claude P2] 2-book combine yields enchanted_book");
                        c.assertValueEqual(combined.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY)
                            .getLevel(sharp), 5, "[Claude P2] 2x Sharpness IV combines into Sharpness V");
                        ItemLore combinedLore = combined.get(DataComponents.LORE);
                        c.assertTrue(combinedLore == null || combinedLore.lines().isEmpty(),
                            "[Claude P2] Combined Sharpness V book has NO stale LORE");
                    } finally {
                        c.getLevel().setBlock(anvilPos, prevB, Block.UPDATE_CLIENTS);
                    }

                    // [Claude P3] Multi-enchant /tome strip action bar keeps "/tome confirm" visible within <= 120 code points!
                    NativeSessionFixture.Joined barJ = s.survivorSession("tv-bar", 8);
                    ItemStack godSword = makeGear(
                        c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                        List.of(
                            new EnchantEntry(Enchantments.SHARPNESS, 5),
                            new EnchantEntry(Enchantments.UNBREAKING, 3),
                            new EnchantEntry(Enchantments.MENDING, 1),
                            new EnchantEntry(Enchantments.FIRE_ASPECT, 2),
                            new EnchantEntry(Enchantments.LOOTING, 3)
                        ),
                        0
                    );
                    barJ.player.getInventory().setItem(0, godSword);
                    barJ.player.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
                    barJ.player.setExperienceLevels(50);
                    drainActionBars(barJ);
                    c.assertValueEqual(s.runCmd(barJ.player, "tome strip"), 1, "[Claude P3] 5-enchant /tome strip succeeds");
                    List<String> bars = drainActionBars(barJ);
                    c.assertFalse(bars.isEmpty(), "[Claude P3] /tome strip sends action bar packet");
                    String previewBar = bars.getLast();
                    assertCleanText(c, previewBar, "[Claude P3] 5-enchant preview action bar");
                    c.assertTrue(previewBar.contains("/tome confirm"),
                        "[Claude P3] Preview action bar must keep '/tome confirm' visible <= 120 cp, got: " + previewBar);
                    c.assertValueEqual(s.runCmd(barJ.player, "tome cancel"), 1, "[Claude P3] Clean up preview");
                    s.succeed();
                });
            });
        });
    }

    // ---- 10. Survival / Hardcore / Creative capacity matrix + ItemMagnet ON/OFF conservation ----

    private static void verifyNonCreativeCapacityMatrix(
        GameTestHelper c,
        Scenario s,
        ServerPlayer p,
        String modeLabel,
        boolean magnetOn,
        Runnable next
    ) {
        Tag savedMagnet = GameModes.state(p).get(ItemMagnet.STATE_KEY);
        Tag magnetRestore = savedMagnet != null ? savedMagnet.copy() : null;
        s.onClose(() -> {
            if (magnetRestore != null) GameModes.state(p).put(ItemMagnet.STATE_KEY, magnetRestore.copy());
            else GameModes.state(p).remove(ItemMagnet.STATE_KEY);
        });
        if (magnetOn) {
            ItemMagnet.setEnabled(p, true);
            c.assertTrue(ItemMagnet.settings(p).enabled(), modeLabel + " ItemMagnet ON");
        } else {
            ItemMagnet.setEnabled(p, false);
            c.assertFalse(ItemMagnet.settings(p).enabled(), modeLabel + " ItemMagnet OFF");
        }

        String tag = modeLabel + "[magnet=" + (magnetOn ? "ON" : "OFF") + "]";
        Holder<Enchantment> sharp = enchant(p.level(), Enchantments.SHARPNESS);
        p.getInventory().clearContent();
        equipNonMainContainers(p);
        p.getInventory().setSelectedSlot(0);
        p.setExperienceLevels(20);
        p.experienceProgress = 0.0f;
        p.totalExperience = 0;

        // 1) Zero capacity: 36/36 full with blank book count == 2 -> refused with zero change.
        p.getInventory().setItem(0, makeGear(p.level(), new ItemStack(Items.DIAMOND_SWORD),
            List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0));
        p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
        for (int i = 2; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
            p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        ContainerSnapshot zeroSnap = new ContainerSnapshot(p);
        c.assertValueEqual(s.runCmd(p, "tome extract"), 0, tag + " zero-capacity refuses upfront");
        c.assertFalse(GearTomeVault.hasPendingPreview(p), tag + " zero-capacity stages no preview");
        zeroSnap.assertCompletelyUnchanged(c, p, tag + " zero-capacity");

        // 2) Exact capacity: 36/36 full with blank book count == 1 -> book slot freed and receives enchanted book.
        p.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
        ContainerSnapshot exactSnap = new ContainerSnapshot(p);
        s.runCmd(p, "tome extract");
        c.assertTrue(GearTomeVault.hasPendingPreview(p), tag + " exact-capacity preview staged");
        s.runCmd(p, "tome confirm");
        exactSnap.assertArmorOffhandCursorUnchanged(c, p, tag + " exact-capacity");
        exactSnap.assertZeroDrops(c, p, tag + " exact-capacity");
        c.assertValueEqual(p.experienceLevel, exactSnap.xpLevel - GearTomeVault.extractionLevelCost(2),
            tag + " exact-capacity exact XP delta");
        c.assertValueEqual(countPlainBooks(p), 0, tag + " exact-capacity consumed 1 blank book");
        c.assertValueEqual(findEnchantedBooks(p).size(), 1, tag + " exact-capacity created 1 enchanted book");
        c.assertTrue(p.getInventory().getItem(1).is(Items.ENCHANTED_BOOK),
            tag + " exact-capacity placed book in freed slot 1");
        c.assertTrue(p.getInventory().getItem(0).isEnchantable(),
            tag + " exact-capacity stripped sword is enchantable");

        // 3) [P2-07] Partial-slot contention: 35 occupied slots + 1 empty slot with stacked blank books (count=2).
        s.later(GearTomeVault.COOLDOWN_TICKS + 1, () -> {
            p.getInventory().clearContent();
            equipNonMainContainers(p);
            p.getInventory().setItem(0, makeGear(p.level(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0));
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            for (int i = 2; i < GearTomeVault.MAIN_INVENTORY_SIZE - 1; i++) {
                p.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(20);
            ContainerSnapshot contendSnap = new ContainerSnapshot(p);

            c.assertValueEqual(s.runCmd(p, "tome extract"), 1, tag + " contention preview succeeds");
            c.assertTrue(GearTomeVault.hasPendingPreview(p), tag + " contention preview staged");
            c.assertValueEqual(s.runCmd(p, "tome confirm"), 1, tag + " contention confirm succeeds");
            contendSnap.assertArmorOffhandCursorUnchanged(c, p, tag + " contention");
            contendSnap.assertZeroDrops(c, p, tag + " contention");
            c.assertValueEqual(p.getInventory().getItem(1).getCount(), 1, tag + " contention keeps 1 blank book");
            c.assertTrue(p.getInventory().getItem(GearTomeVault.MAIN_INVENTORY_SIZE - 1).is(Items.ENCHANTED_BOOK),
                tag + " contention puts extracted book in the single empty slot 35");
            c.assertValueEqual(p.experienceLevel, contendSnap.xpLevel - GearTomeVault.extractionLevelCost(2),
                tag + " contention exact XP delta");

            // 4) Partial capacity: wait cooldown, then extract with multiple free slots and non-main gear equipped.
            s.later(GearTomeVault.COOLDOWN_TICKS + 1, () -> {
                p.getInventory().clearContent();
                equipNonMainContainers(p);
                p.getInventory().setItem(0, makeGear(p.level(), new ItemStack(Items.DIAMOND_SWORD),
                    List.of(new EnchantEntry(Enchantments.SHARPNESS, 3)), 0));
                p.getInventory().setItem(1, new ItemStack(Items.BOOK, 3));
                p.getInventory().setSelectedSlot(0);
                p.setExperienceLevels(20);
                ContainerSnapshot partialSnap = new ContainerSnapshot(p);

                c.assertValueEqual(s.runCmd(p, "tome extract"), 1, tag + " partial-capacity preview succeeds");
                c.assertTrue(GearTomeVault.hasPendingPreview(p), tag + " partial-capacity preview staged");
                c.assertValueEqual(s.runCmd(p, "tome confirm"), 1, tag + " partial-capacity confirm succeeds");
                partialSnap.assertArmorOffhandCursorUnchanged(c, p, tag + " partial-capacity");
                partialSnap.assertZeroDrops(c, p, tag + " partial-capacity");
                c.assertValueEqual(p.experienceLevel, partialSnap.xpLevel - GearTomeVault.extractionLevelCost(3),
                    tag + " partial-capacity exact XP delta");
                c.assertValueEqual(countPlainBooks(p), 2, tag + " partial-capacity exact blank book delta (-1)");
                c.assertValueEqual(findEnchantedBooks(p).size(), 1, tag + " partial-capacity created 1 enchanted book");
                c.assertValueEqual(findEnchantedBooks(p).getFirst()
                    .getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).getLevel(sharp), 3,
                    tag + " partial-capacity book holds Sharpness III");

                if (magnetRestore != null) GameModes.state(p).put(ItemMagnet.STATE_KEY, magnetRestore.copy());
                else GameModes.state(p).remove(ItemMagnet.STATE_KEY);
                next.run();
            });
        });
    }

    @GameTest(maxTicks = 1200)
    public void survivalHardcoreCreativeCapacityMatrixWithMagnetConservation(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer surv = s.survivorSession("tv-cap-s", 2).player;
            verifyNonCreativeCapacityMatrix(c, s, surv, "SURVIVAL", false, () ->
                s.later(GearTomeVault.COOLDOWN_TICKS + 1, () ->
                    verifyNonCreativeCapacityMatrix(c, s, surv, "SURVIVAL", true, () -> {
                        ServerPlayer hc = s.survivorSession("tv-cap-hc", 5).player;
                        ServerPlayer cr = s.survivorSession("tv-cap-cr", 8).player;
                        GameModes.switchNow(hc, GameModes.Mode.HARDCORE, null);
                        GameModes.switchNow(cr, GameModes.Mode.CREATIVE, null);
                        s.onClose(() -> GameModes.cancelPending(hc));
                        s.onClose(() -> GameModes.cancelPending(cr));

                        s.await("Hardcore and Creative entry for capacity matrix", 240, () ->
                            GameModes.current(hc) == GameModes.Mode.HARDCORE
                                && GameModes.of(hc.level()) == GameModes.Mode.HARDCORE
                                && GameModes.current(cr) == GameModes.Mode.CREATIVE
                                && GameModes.of(cr.level()) == GameModes.Mode.CREATIVE
                                && cr.isCreative(),
                            () -> s.later(5, () -> {
                                if (cr.containerMenu != cr.inventoryMenu) cr.closeContainer();
                                verifyNonCreativeCapacityMatrix(c, s, hc, "HARDCORE", false, () ->
                                    s.later(GearTomeVault.COOLDOWN_TICKS + 1, () ->
                                        verifyNonCreativeCapacityMatrix(c, s, hc, "HARDCORE", true, () -> {
                                            // Creative matrix with ItemMagnet ON then OFF
                                            Holder<Enchantment> sharp = enchant(cr.level(), Enchantments.SHARPNESS);
                                            Tag savedCrMagnet = GameModes.state(cr).get(ItemMagnet.STATE_KEY);
                                            Tag crMagnetRestore = savedCrMagnet != null ? savedCrMagnet.copy() : null;
                                            s.onClose(() -> {
                                                if (crMagnetRestore != null) GameModes.state(cr).put(ItemMagnet.STATE_KEY, crMagnetRestore.copy());
                                                else GameModes.state(cr).remove(ItemMagnet.STATE_KEY);
                                            });
                                            for (boolean magnetOn : new boolean[] { true, false }) {
                                                String tag = "CREATIVE[magnet=" + (magnetOn ? "ON" : "OFF") + "]";
                                                ItemMagnet.setEnabled(cr, magnetOn);
                                                c.assertValueEqual(ItemMagnet.settings(cr).enabled(), magnetOn, tag + " ItemMagnet state");

                                                cr.getInventory().clearContent();
                                                equipNonMainContainers(cr);
                                                cr.getInventory().setSelectedSlot(0);
                                                cr.setExperienceLevels(0);
                                                cr.getInventory().setItem(0, makeGear(cr.level(), new ItemStack(Items.DIAMOND_SWORD),
                                                    List.of(new EnchantEntry(Enchantments.SHARPNESS, 2)), 0));
                                                for (int i = 1; i < GearTomeVault.MAIN_INVENTORY_SIZE; i++) {
                                                    cr.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                                                }

                                                // Zero capacity (36/36 full) -> refused with full conservation.
                                                ContainerSnapshot crZero = new ContainerSnapshot(cr);
                                                c.assertValueEqual(s.runCmd(cr, "tome extract"), 0,
                                                    tag + " zero-capacity refuses upfront");
                                                c.assertFalse(GearTomeVault.hasPendingPreview(cr),
                                                    tag + " zero-capacity stages no preview");
                                                crZero.assertCompletelyUnchanged(c, cr, tag + " zero-capacity");

                                                // Exact capacity (35/36, slot 35 free) -> succeeds, 0 XP, 0 books consumed, 0 drops.
                                                cr.getInventory().setItem(35, ItemStack.EMPTY);
                                                ContainerSnapshot crExact = new ContainerSnapshot(cr);
                                                s.runCmd(cr, "tome extract");
                                                s.runCmd(cr, "tome confirm");
                                                crExact.assertArmorOffhandCursorUnchanged(c, cr, tag + " exact-capacity");
                                                crExact.assertZeroDrops(c, cr, tag + " exact-capacity");
                                                c.assertValueEqual(cr.experienceLevel, 0, tag + " exact-capacity 0 XP delta");
                                                c.assertTrue(cr.getInventory().getItem(35).is(Items.ENCHANTED_BOOK),
                                                    tag + " exact-capacity book in slot 35");
                                                c.assertValueEqual(cr.getInventory().getItem(35)
                                                    .getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY)
                                                    .getLevel(sharp), 2, tag + " exact-capacity Sharpness II");

                                                // Partial capacity -> succeeds, 0 drops, armor & offhand untouched.
                                                cr.getInventory().clearContent();
                                                equipNonMainContainers(cr);
                                                cr.getInventory().setItem(0, makeGear(cr.level(), new ItemStack(Items.DIAMOND_SWORD),
                                                    List.of(new EnchantEntry(Enchantments.SHARPNESS, 4)), 0));
                                                cr.getInventory().setSelectedSlot(0);
                                                ContainerSnapshot crPartial = new ContainerSnapshot(cr);
                                                s.runCmd(cr, "tome extract");
                                                s.runCmd(cr, "tome confirm");
                                                crPartial.assertArmorOffhandCursorUnchanged(c, cr, tag + " partial-capacity");
                                                crPartial.assertZeroDrops(c, cr, tag + " partial-capacity");
                                                c.assertValueEqual(cr.experienceLevel, 0, tag + " partial-capacity 0 XP delta");
                                                List<ItemStack> crPartialBooks = findEnchantedBooks(cr);
                                                c.assertValueEqual(crPartialBooks.size(), 1,
                                                    tag + " partial-capacity created 1 book");
                                                c.assertValueEqual(crPartialBooks.getFirst()
                                                    .getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY)
                                                    .getLevel(sharp), 4,
                                                    "[P2-07] Creative partial-capacity book holds Sharpness IV");
                                                c.assertTrue(cr.getInventory().getItem(0).isEnchantable(),
                                                    "[P2-07] Creative partial-capacity stripped sword is enchantable");
                                            }
                                            if (crMagnetRestore != null) GameModes.state(cr).put(ItemMagnet.STATE_KEY, crMagnetRestore.copy());
                                            else GameModes.state(cr).remove(ItemMagnet.STATE_KEY);
                                            s.succeed();
                                        })
                                    )
                                );
                            })
                        );
                    })
                )
            );
        });
    }

    // ---- 11. Incompatible enchantments & unsupported item refusal ----

    @GameTest(maxTicks = 600)
    public void rejectsIncompatibleEnchantmentsAndUnsupportedItems(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer p = s.survivorSession("tv-incompat", 2).player;
            p.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            p.getInventory().setSelectedSlot(0);
            p.setExperienceLevels(25);

            // Diamond sword with mutually incompatible SHARPNESS V + SMITE V.
            ItemStack incompatibleSword = makeGear(
                c.getLevel(),
                new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5), new EnchantEntry(Enchantments.SMITE, 5)),
                0
            );
            // Vanilla stick with SHARPNESS V (unsupported item: canEnchant is false).
            ItemStack enchantedStick = makeGear(
                c.getLevel(),
                new ItemStack(Items.STICK),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5)),
                0
            );

            for (ItemStack bad : List.of(incompatibleSword, enchantedStick)) {
                String label = bad.getHoverName().getString();
                c.assertFalse(GearTomeVault.isValidSourceGear(bad),
                    "isValidSourceGear must reject " + label);
                p.getInventory().setItem(0, bad.copy());
                ContainerSnapshot snap = new ContainerSnapshot(p);
                c.assertValueEqual(GearTomeVault.extractSingle(p, null), 0, "extractSingle rejects " + label);
                c.assertValueEqual(GearTomeVault.stripAll(p), 0, "stripAll rejects " + label);
                c.assertFalse(GearTomeVault.hasPendingPreview(p), "No preview staged for " + label);
                snap.assertCompletelyUnchanged(c, p, "Rejected " + label);
            }
            s.succeed();
        });
    }

    // ---- 12. [P1-01, P1-04, P1-05] Foreign player attack, failed TomeMenu confirm re-arm guard, full TOCTOU matrix ----

    @GameTest(maxTicks = 600)
    public void foreignPlayerToctouMatrixAndFailedMenuConfirmReArmGuard(GameTestHelper c) {
        run(c, s -> {
            ServerPlayer owner = s.survivorSession("tv-toctou", 2).player;
            ServerPlayer foreign = s.survivorSession("tv-foreign", 6).player;
            Holder<Enchantment> sharp = enchant(c.getLevel(), Enchantments.SHARPNESS);

            ItemStack swordA = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5)), 0
            );
            ItemStack swordB = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.UNBREAKING, 3)), 0
            );
            ItemStack patchedBook = new ItemStack(Items.BOOK, 1);
            patchedBook.set(DataComponents.ITEM_NAME, Component.literal("Renamed Book"));

            owner.getInventory().setItem(0, swordA.copy());
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            owner.getInventory().setSelectedSlot(0);
            owner.setExperienceLevels(25);

            // [P1-04] Foreign second-player attack against open TomeMenu.
            c.assertValueEqual(GearTomeVault.openMenu(owner), 1, "[P1-04] Owner opens TomeMenu");
            AbstractContainerMenu menu = owner.containerMenu;
            c.assertTrue(menu.getSlot(GearTomeVault.CONFIRM_SLOT).getItem().is(Items.EMERALD),
                "CONFIRM_SLOT armed with emerald");
            ContainerSnapshot ownerSnapForeign = new ContainerSnapshot(owner);
            ContainerSnapshot foreignSnap = new ContainerSnapshot(foreign);
            menu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, foreign);
            c.assertTrue(menu.quickMoveStack(foreign, GearTomeVault.CONFIRM_SLOT).isEmpty(),
                "[P1-04] Foreign quickMoveStack returns EMPTY");
            ownerSnapForeign.assertCompletelyUnchanged(c, owner, "[P1-04] Foreign attack owner");
            foreignSnap.assertCompletelyUnchanged(c, foreign, "[P1-04] Foreign attack attacker");
            c.assertTrue(owner.containerMenu == menu, "[P1-04] Owner TomeMenu stays open after foreign attack");

            // [P1-01] Failed TomeMenu confirm NEVER re-arms CONFIRM_SLOT on unpreviewed sword B!
            owner.getInventory().setItem(0, swordB.copy());
            ContainerSnapshot swapB = new ContainerSnapshot(owner);
            menu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            c.assertFalse(GearTomeVault.hasPendingPreview(owner),
                "[P1-01] Failed TomeMenu confirm clears pending preview");
            c.assertFalse(menu.getSlot(GearTomeVault.CONFIRM_SLOT).getItem().is(Items.EMERALD),
                "[P1-01] Failed TomeMenu confirm must NOT re-arm CONFIRM_SLOT with emerald");
            // Immediate second click (double-tap simulation) must leave sword B completely untouched!
            menu.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            swapB.assertCompletelyUnchanged(c, owner, "[P1-01] Double-tap after failed TomeMenu confirm");
            owner.closeContainer();

            // [P1-05] Command preview-to-confirm TOCTOU matrix:
            // (a1) Blank book removed
            owner.getInventory().setItem(0, swordA.copy());
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            owner.setExperienceLevels(25);
            c.assertValueEqual(s.runCmd(owner, "tome preview sharpness"), 1, "[P1-05] Cmd (a1) preview staged");
            owner.getInventory().setItem(1, ItemStack.EMPTY);
            ContainerSnapshot cmdA1 = new ContainerSnapshot(owner);
            c.assertValueEqual(s.runCmd(owner, "tome confirm"), 0, "[P1-05] Cmd (a1) confirm refuses missing book");
            cmdA1.assertCompletelyUnchanged(c, owner, "[P1-05] Cmd (a1) missing book");

            // (a2) Blank book swapped for component-patched book
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            c.assertValueEqual(s.runCmd(owner, "tome preview sharpness"), 1, "[P1-05] Cmd (a2) preview staged");
            owner.getInventory().setItem(1, patchedBook.copy());
            ContainerSnapshot cmdA2 = new ContainerSnapshot(owner);
            c.assertValueEqual(s.runCmd(owner, "tome confirm"), 0, "[P1-05] Cmd (a2) confirm refuses patched book");
            cmdA2.assertCompletelyUnchanged(c, owner, "[P1-05] Cmd (a2) patched book");

            // (b) XP dropped below cost
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            owner.setExperienceLevels(25);
            c.assertValueEqual(s.runCmd(owner, "tome preview sharpness"), 1, "[P1-05] Cmd (b) preview staged");
            owner.setExperienceLevels(1);
            ContainerSnapshot cmdB = new ContainerSnapshot(owner);
            c.assertValueEqual(s.runCmd(owner, "tome confirm"), 0, "[P1-05] Cmd (b) confirm refuses low XP");
            cmdB.assertCompletelyUnchanged(c, owner, "[P1-05] Cmd (b) low XP");

            // (c) Last free inventory slot filled (with blank book count == 2)
            owner.setExperienceLevels(25);
            for (int i = 2; i < GearTomeVault.MAIN_INVENTORY_SIZE - 1; i++) {
                owner.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            owner.getInventory().setItem(GearTomeVault.MAIN_INVENTORY_SIZE - 1, ItemStack.EMPTY);
            c.assertValueEqual(s.runCmd(owner, "tome preview sharpness"), 1, "[P1-05] Cmd (c) preview staged");
            owner.getInventory().setItem(GearTomeVault.MAIN_INVENTORY_SIZE - 1, new ItemStack(Items.COBBLESTONE, 64));
            ContainerSnapshot cmdC = new ContainerSnapshot(owner);
            c.assertValueEqual(s.runCmd(owner, "tome confirm"), 0, "[P1-05] Cmd (c) confirm refuses full inventory");
            cmdC.assertCompletelyUnchanged(c, owner, "[P1-05] Cmd (c) full inventory");

            // [P1-05] TomeMenu preview-to-confirm TOCTOU matrix:
            // (a1) Blank book removed
            owner.getInventory().clearContent();
            owner.getInventory().setItem(0, swordA.copy());
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            owner.getInventory().setSelectedSlot(0);
            owner.setExperienceLevels(25);
            c.assertValueEqual(GearTomeVault.openMenu(owner), 1, "[P1-05] Menu (a1) opens");
            AbstractContainerMenu mA1 = owner.containerMenu;
            owner.getInventory().setItem(1, ItemStack.EMPTY);
            ContainerSnapshot menuA1 = new ContainerSnapshot(owner);
            mA1.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            menuA1.assertCompletelyUnchanged(c, owner, "[P1-05] Menu (a1) missing book");
            owner.closeContainer();

            // (a2) Blank book swapped for component-patched book
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            c.assertValueEqual(GearTomeVault.openMenu(owner), 1, "[P1-05] Menu (a2) opens");
            AbstractContainerMenu mA2 = owner.containerMenu;
            owner.getInventory().setItem(1, patchedBook.copy());
            ContainerSnapshot menuA2 = new ContainerSnapshot(owner);
            mA2.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            menuA2.assertCompletelyUnchanged(c, owner, "[P1-05] Menu (a2) patched book");
            owner.closeContainer();

            // (b) XP dropped below cost
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 2));
            owner.setExperienceLevels(25);
            c.assertValueEqual(GearTomeVault.openMenu(owner), 1, "[P1-05] Menu (b) opens");
            AbstractContainerMenu mB = owner.containerMenu;
            owner.setExperienceLevels(1);
            ContainerSnapshot menuB = new ContainerSnapshot(owner);
            mB.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            menuB.assertCompletelyUnchanged(c, owner, "[P1-05] Menu (b) low XP");
            owner.closeContainer();

            // (c) Last free inventory slot filled (with blank book count == 2)
            owner.setExperienceLevels(25);
            for (int i = 2; i < GearTomeVault.MAIN_INVENTORY_SIZE - 1; i++) {
                owner.getInventory().setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
            owner.getInventory().setItem(GearTomeVault.MAIN_INVENTORY_SIZE - 1, ItemStack.EMPTY);
            c.assertValueEqual(GearTomeVault.openMenu(owner), 1, "[P1-05] Menu (c) opens");
            AbstractContainerMenu mC = owner.containerMenu;
            owner.getInventory().setItem(GearTomeVault.MAIN_INVENTORY_SIZE - 1, new ItemStack(Items.COBBLESTONE, 64));
            ContainerSnapshot menuC = new ContainerSnapshot(owner);
            mC.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            menuC.assertCompletelyUnchanged(c, owner, "[P1-05] Menu (c) full inventory");
            c.assertValueEqual(owner.getInventory().getItem(0).getEnchantments().getLevel(sharp), 5,
                "[P1-05] All TOCTOU attacks leave Sharpness V intact");
            owner.closeContainer();

            // [Codex P1-02] Failed menu confirm -> close -> restore XP -> /tome confirm MUST return 0!
            owner.getInventory().clearContent();
            owner.getInventory().setItem(0, swordA.copy());
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            owner.getInventory().setSelectedSlot(0);
            owner.setExperienceLevels(25);
            c.assertValueEqual(GearTomeVault.openMenu(owner), 1, "[Codex P1-02] Menu opens with valid preview");
            AbstractContainerMenu mClose = owner.containerMenu;
            owner.setExperienceLevels(1);
            mClose.clicked(GearTomeVault.CONFIRM_SLOT, 0, ContainerInput.PICKUP, owner);
            owner.closeContainer();
            owner.setExperienceLevels(25);
            ContainerSnapshot p102Snap = new ContainerSnapshot(owner);
            c.assertFalse(GearTomeVault.hasPendingPreview(owner),
                "[Codex P1-02] Preview cleared after failed confirm + close");
            c.assertValueEqual(s.runCmd(owner, "tome confirm"), 0,
                "[Codex P1-02] /tome confirm returns 0 after failed menu confirm + close + restore");
            p102Snap.assertCompletelyUnchanged(c, owner, "[Codex P1-02] Restored resource confirm");

            // [Codex P2-01] Failed replacement command invalidates prior armed /tome strip!
            ItemStack multiSword = makeGear(
                c.getLevel(), new ItemStack(Items.DIAMOND_SWORD),
                List.of(new EnchantEntry(Enchantments.SHARPNESS, 5), new EnchantEntry(Enchantments.UNBREAKING, 3)),
                0
            );
            owner.getInventory().setItem(0, multiSword);
            owner.getInventory().setItem(1, new ItemStack(Items.BOOK, 1));
            owner.setExperienceLevels(25);
            c.assertValueEqual(s.runCmd(owner, "tome strip"), 1, "[Codex P2-01] /tome strip armed");
            c.assertTrue(GearTomeVault.hasPendingPreview(owner), "[Codex P2-01] Preview is armed");
            ContainerSnapshot p201Snap = new ContainerSnapshot(owner);
            c.assertValueEqual(s.runCmd(owner, "tome extract nonexistent_enchant"), 0,
                "[Codex P2-01] Failed replacement command returns 0");
            c.assertFalse(GearTomeVault.hasPendingPreview(owner),
                "[Codex P2-01] Failed replacement command invalidates prior /tome strip preview");
            c.assertValueEqual(s.runCmd(owner, "tome confirm"), 0,
                "[Codex P2-01] Subsequent /tome confirm returns 0");
            p201Snap.assertCompletelyUnchanged(c, owner, "[Codex P2-01] Invalidated strip preview");
            s.succeed();
        });
    }
}
