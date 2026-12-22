package dev.convergence;

import com.mojang.authlib.GameProfile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.equipment.trim.ArmorTrim;
import net.minecraft.world.item.equipment.trim.TrimMaterials;
import net.minecraft.world.item.equipment.trim.TrimPatterns;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Real-session GameTests for SmartAnvil world restoration, material repair, sanitized rename, menu guards, and persistence. */
public class SmartAnvilGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 2900L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> savedBlocks = new HashMap<>();
        private final TicketType leaseTicket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> ticketedChunks = new ArrayList<>();

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            body.accept(this);
        }

        Joined joinSurvivor(String name, int x) {
            var joined = join(name, x);
            var p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.setExperienceLevels(0);
            p.setExperiencePoints(0);
            p.totalExperience = 0;
            var chunk = new ChunkPos(p.blockPosition().getX() >> 4, p.blockPosition().getZ() >> 4);
            c.getLevel().getChunkSource().addTicketWithRadius(leaseTicket, chunk, 1);
            ticketedChunks.add(chunk);
            joined.drain();
            return joined;
        }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos pos = c.absolutePos(new BlockPos(x, y, z));
            savedBlocks.computeIfAbsent(pos, c.getLevel()::getBlockState);
            c.getLevel().setBlock(pos, state, QUIET);
            return pos;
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
            var entries = new ArrayList<>(savedBlocks.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                c.getLevel().setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
            }
            for (var chunk : ticketedChunks) {
                c.getLevel().getChunkSource().removeTicketWithRadius(leaseTicket, chunk, 1);
            }
        }
    }

    private static void run(GameTestHelper c, Consumer<Scenario> body) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, body));
    }

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos).add(0, 0.5, 0), Direction.UP, pos, false);
    }

    private static InteractionResult useBlock(ServerPlayer p, BlockPos pos) {
        return UseBlockCallback.EVENT.invoker().interact(p, p.level(), InteractionHand.MAIN_HAND, hitAt(pos));
    }

    private static int runCommand(ServerPlayer player, String command) {
        var results = new int[1];
        var source = player.createCommandSourceStack().withCallback((success, value) -> results[0] = value);
        player.level().getServer().getCommands().performPrefixedCommand(source, command);
        return results[0];
    }

    private static List<Packet<?>> capturePackets(NativeSessionFixture.Joined joined) {
        var out = new ArrayList<Packet<?>>();
        for (Packet<?> packet : joined.wire.drain()) {
            flatten(packet, out);
        }
        return out;
    }

    private static void flatten(Packet<?> packet, List<Packet<?>> out) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            bundle.subPackets().forEach(sub -> flatten(sub, out));
        } else {
            out.add(packet);
        }
    }

    private static List<String> overlays(List<Packet<?>> packets) {
        var out = new ArrayList<String>();
        for (Packet<?> packet : packets) {
            if (packet instanceof ClientboundSystemChatPacket chat && chat.overlay()) {
                out.add(chat.content().getString());
            }
        }
        return out;
    }

    private static boolean hasAnvilSound(List<Packet<?>> packets) {
        var expected = SoundEvents.ANVIL_USE.location();
        for (Packet<?> packet : packets) {
            if (packet instanceof ClientboundSoundPacket sound && sound.getSound().value().location().equals(expected)) {
                return true;
            }
        }
        return false;
    }

    private static List<ItemStack> snapshot(ServerPlayer p) {
        var copy = new ArrayList<ItemStack>(SmartAnvil.MAIN_SLOTS);
        for (int i = 0; i < SmartAnvil.MAIN_SLOTS; i++) {
            copy.add(p.getInventory().getItem(i).copy());
        }
        return copy;
    }

    private static void assertUnchanged(GameTestHelper c, ServerPlayer p, List<ItemStack> before, long expectedXp, String message) {
        c.assertTrue(ItemStack.listMatches(before, snapshot(p)), message + " (inventory)");
        c.assertValueEqual(SmartAnvil.currentXpPoints(p), expectedXp, message + " (XP)");
    }

    private static ItemStack customDataItem(Item item, int count) {
        var stack = new ItemStack(item, count);
        var tag = new CompoundTag();
        tag.putBoolean("custom_test", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return stack;
    }

    @GameTest(maxTicks = 400)
    public void ironBlockAnvilRepairAndRefusals(GameTestHelper c) {
        run(c, s -> {
            var j = s.joinSurvivor("anvil-fixer", 2);
            var p = j.player;
            ServerLevel level = c.getLevel();
            BlockPos anvilPos = s.set(2, 2, 4, Blocks.DAMAGED_ANVIL.defaultBlockState().setValue(AnvilBlock.FACING, Direction.EAST));
            s.set(2, 1, 4, Blocks.STONE.defaultBlockState());

            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(0, new ItemStack(Items.IRON_BLOCK, 3));

            // Non-sneak click passes through cleanly to vanilla anvil screen without repairing.
            p.setShiftKeyDown(false);
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.PASS, "Non-sneak callback passes through");
            p.gameMode.useItemOn(p, level, p.getMainHandItem(), InteractionHand.MAIN_HAND, hitAt(anvilPos));
            c.assertTrue(p.containerMenu instanceof AnvilMenu, "Non-sneak click opens vanilla AnvilMenu");
            p.closeContainer();
            c.assertTrue(level.getBlockState(anvilPos).is(Blocks.DAMAGED_ANVIL), "Non-sneak click leaves DAMAGED_ANVIL unchanged");
            c.assertValueEqual(p.getMainHandItem().getCount(), 3, "Non-sneak click consumes no iron block");
            j.drain();

            // Sneak + plain IRON_BLOCK: DAMAGED_ANVIL -> CHIPPED_ANVIL preserving FACING.
            p.setShiftKeyDown(true);
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.SUCCESS_SERVER, "Sneak + Iron Block repairs DAMAGED_ANVIL");
            BlockState afterFirst = level.getBlockState(anvilPos);
            c.assertTrue(afterFirst.is(Blocks.CHIPPED_ANVIL), "Anvil progresses to CHIPPED_ANVIL");
            c.assertValueEqual(afterFirst.getValue(AnvilBlock.FACING), Direction.EAST, "AnvilBlock.FACING preserved on first repair");
            c.assertValueEqual(p.getMainHandItem().getCount(), 2, "First repair consumes 1 iron block");
            var firstPackets = capturePackets(j);
            c.assertTrue(hasAnvilSound(firstPackets), "First repair plays SoundEvents.ANVIL_USE");
            c.assertTrue(!overlays(firstPackets).isEmpty(), "First repair sends action-bar overlay");

            // Refuses named, custom-data, and oversized iron blocks on CHIPPED_ANVIL.
            var namedIron = new ItemStack(Items.IRON_BLOCK, 1);
            namedIron.set(DataComponents.CUSTOM_NAME, Component.literal("Special Iron"));
            p.getInventory().setItem(0, namedIron);
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.PASS, "Named iron block is refused");
            c.assertTrue(level.getBlockState(anvilPos).is(Blocks.CHIPPED_ANVIL), "Anvil unchanged on named iron block");

            p.getInventory().setItem(0, customDataItem(Items.IRON_BLOCK, 1));
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.PASS, "Custom-data iron block is refused");
            c.assertTrue(level.getBlockState(anvilPos).is(Blocks.CHIPPED_ANVIL), "Anvil unchanged on custom-data iron block");

            p.getInventory().setItem(0, new ItemStack(Items.IRON_BLOCK, 65));
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.PASS, "Oversized iron block stack is refused");
            c.assertValueEqual(p.getMainHandItem().getCount(), 65, "Oversized iron block stack count stays 65");
            c.assertTrue(level.getBlockState(anvilPos).is(Blocks.CHIPPED_ANVIL), "Anvil unchanged on oversized iron block");

            // Restore plain iron block and repair CHIPPED_ANVIL -> ANVIL.
            p.getInventory().setItem(0, new ItemStack(Items.IRON_BLOCK, 2));
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.SUCCESS_SERVER, "Sneak + Iron Block repairs CHIPPED_ANVIL");
            BlockState afterSecond = level.getBlockState(anvilPos);
            c.assertTrue(afterSecond.is(Blocks.ANVIL), "Anvil progresses to undamaged ANVIL");
            c.assertValueEqual(afterSecond.getValue(AnvilBlock.FACING), Direction.EAST, "AnvilBlock.FACING preserved on second repair");
            c.assertValueEqual(p.getMainHandItem().getCount(), 1, "Second repair consumes 1 iron block");

            // Refuses undamaged ANVIL.
            c.assertValueEqual(useBlock(p, anvilPos), InteractionResult.PASS, "Undamaged ANVIL is refused");
            c.assertValueEqual(p.getMainHandItem().getCount(), 1, "Undamaged ANVIL consumes no iron block");
            c.assertTrue(level.getBlockState(anvilPos).is(Blocks.ANVIL), "Undamaged ANVIL stays ANVIL");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 400)
    public void materialRepairRestoresDurabilityPreservesComponentsAndRejectsUnsafe(GameTestHelper c) {
        run(c, s -> {
            var j = s.joinSurvivor("mat-repair", 2);
            var p = j.player;
            var registries = c.getLevel().registryAccess();
            var prot = registries.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.PROTECTION);
            var trimMat = registries.lookupOrThrow(Registries.TRIM_MATERIAL).getOrThrow(TrimMaterials.GOLD);
            var trimPat = registries.lookupOrThrow(Registries.TRIM_PATTERN).getOrThrow(TrimPatterns.SENTRY);

            var plate = new ItemStack(Items.DIAMOND_CHESTPLATE);
            plate.enchant(prot, 4);
            var trim = new ArmorTrim(trimMat, trimPat);
            plate.set(DataComponents.TRIM, trim);
            plate.set(DataComponents.CUSTOM_NAME, Component.literal("Guardian Plate"));
            plate.setDamageValue(200);
            var expectedEnchants = plate.get(DataComponents.ENCHANTMENTS);

            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(0, plate);
            p.getInventory().setItem(3, new ItemStack(Items.DIAMOND, 2));
            p.giveExperiencePoints(10);

            int restore = Math.max(1, (int) Math.ceil(plate.getMaxDamage() / 3.0));
            c.assertValueEqual(runCommand(p, "repair item"), 1, "Material repair succeeds");
            ItemStack after1 = p.getInventory().getItem(0);
            c.assertValueEqual(after1.getDamageValue(), 200 - restore, "Restores +33% max durability");
            c.assertValueEqual(after1.get(DataComponents.ENCHANTMENTS), expectedEnchants, "Enchantments preserved");
            c.assertValueEqual(after1.get(DataComponents.TRIM), trim, "ArmorTrim preserved");
            c.assertValueEqual(after1.getHoverName().getString(), "Guardian Plate", "Custom name preserved");
            c.assertValueEqual(p.getInventory().getItem(3).getCount(), 1, "Consumed 1 Diamond");
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 5L, "Deducted exact 5 XP");

            // Second repair caps cleanly at 0 damage (full durability).
            c.assertValueEqual(runCommand(p, "repair item"), 1, "Second material repair succeeds and caps at full");
            c.assertValueEqual(p.getInventory().getItem(0).getDamageValue(), 0, "Damage capped at 0");
            c.assertTrue(p.getInventory().getItem(3).isEmpty(), "Consumed remaining Diamond");
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 0L, "Remaining 5 XP deducted");

            // Full-durability refusal.
            p.getInventory().setItem(3, new ItemStack(Items.DIAMOND, 1));
            p.giveExperiencePoints(5);
            var snapFull = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair item"), 0, "Full-durability item rejected");
            assertUnchanged(c, p, snapFull, 5L, "Full-durability rejection preserves state");

            // convergence:* item refusal.
            Item convergenceSword = Convergence.ITEMS.get("convergence:sword");
            c.assertTrue(convergenceSword != null, "convergence:sword exists");
            var convStack = new ItemStack(convergenceSword);
            p.getInventory().setItem(0, convStack);
            var snapConv = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair item"), 0, "convergence:* item rejected");
            assertUnchanged(c, p, snapConv, 5L, "convergence:* rejection preserves state");

            // CUSTOM_DATA refusal.
            var taggedSword = customDataItem(Items.DIAMOND_SWORD, 1);
            taggedSword.setDamageValue(50);
            p.getInventory().setItem(0, taggedSword);
            var snapCustom = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair item"), 0, "CUSTOM_DATA item rejected");
            assertUnchanged(c, p, snapCustom, 5L, "CUSTOM_DATA rejection preserves state");

            // Wrong ingredient refusal.
            var damagedSword = new ItemStack(Items.DIAMOND_SWORD);
            damagedSword.setDamageValue(50);
            p.getInventory().setItem(0, damagedSword);
            p.getInventory().setItem(3, new ItemStack(Items.IRON_INGOT, 4));
            var snapWrong = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair item"), 0, "Wrong ingredient rejected");
            assertUnchanged(c, p, snapWrong, 5L, "Wrong ingredient rejection preserves state");

            // Oversized ingredient stack (65) refusal even when another valid diamond exists — zero loss!
            p.getInventory().setItem(3, new ItemStack(Items.DIAMOND, 65));
            p.getInventory().setItem(4, new ItemStack(Items.DIAMOND, 1));
            var snapOversized = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair item"), 0, "Oversized ingredient stack (65) rejected");
            assertUnchanged(c, p, snapOversized, 5L, "Oversized stack rejection loses nothing");
            c.assertValueEqual(p.getInventory().getItem(3).getCount(), 65, "Oversized stack count remains 65");

            // Missing XP refusal.
            p.getInventory().setItem(3, new ItemStack(Items.DIAMOND, 1));
            p.getInventory().setItem(4, ItemStack.EMPTY);
            SmartAnvil.deductXpPoints(p, 5);
            p.giveExperiencePoints(4);
            var snapNoXp = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair item"), 0, "Missing XP (4 < 5) rejected");
            assertUnchanged(c, p, snapNoXp, 4L, "Missing XP rejection preserves state");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 400)
    public void renameSanitizesTextPreservesEmojiDeductsExactXpAndRejectsUnsafe(GameTestHelper c) {
        run(c, s -> {
            var j = s.joinSurvivor("renamer", 2);
            var p = j.player;
            p.getInventory().setSelectedSlot(0);
            p.getInventory().setItem(0, new ItemStack(Items.DIAMOND_SWORD));
            p.giveExperiencePoints(100);
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 100L, "Starts at 100 XP");

            // Strip §., stray §, control, zero-width, bidi override; preserve supplementary emoji 🔥 without splitting surrogates.
            String dirty = "  \u00A7a\u00A7lHero\u200B\u202E \uD83D\uDD25 Blade\u0007\u2028\u00A7  ";
            c.assertValueEqual(runCommand(p, "repair rename " + dirty), 1, "Sanitized rename with emoji succeeds");
            String renamed = p.getInventory().getItem(0).getHoverName().getString();
            c.assertValueEqual(renamed, "Hero \uD83D\uDD25 Blade", "Sanitized text strips §/control/bidi and keeps emoji intact");
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 93L, "Exact 7 XP deducted (100 -> 93)");

            // Cross level boundaries multiple times with zero rounding drift.
            c.assertValueEqual(runCommand(p, "repair rename Blade 2"), 1, "Second rename crosses/updates XP cleanly");
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 86L, "Exact 7 XP deducted (93 -> 86)");
            c.assertValueEqual(runCommand(p, "repair rename Blade 3"), 1, "Third rename crosses level cleanly");
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 79L, "Exact 7 XP deducted (86 -> 79)");

            // 32 code points with supplementary emoji accepted; 33 code points rejected.
            String thirtyTwo = "A".repeat(31) + "\uD83D\uDD25";
            c.assertValueEqual(runCommand(p, "repair rename " + thirtyTwo), 1, "32 code points with emoji accepted");
            c.assertValueEqual(p.getInventory().getItem(0).getHoverName().getString(), thirtyTwo, "32 code-point emoji name intact");
            c.assertValueEqual(SmartAnvil.currentXpPoints(p), 72L, "Exact 7 XP deducted (79 -> 72)");

            String thirtyThree = "A".repeat(32) + "\uD83D\uDD25";
            var snapLong = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair rename " + thirtyThree), 0, "33 code points rejected");
            assertUnchanged(c, p, snapLong, 72L, "Too-long name rejection preserves state");

            // Empty after sanitization rejected.
            var snapEmpty = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair rename \u00A7a\u00A7l\u200B\u202E\u0007   \u00A7"), 0, "Empty-after-sanitize rejected");
            assertUnchanged(c, p, snapEmpty, 72L, "Empty-after-sanitize rejection preserves state");

            // Rejects convergence:*, CUSTOM_DATA, stacked items, and < 7 XP.
            p.getInventory().setItem(0, new ItemStack(Convergence.ITEMS.get("convergence:sword")));
            var snapConv = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair rename BadConv"), 0, "convergence:* rejected for rename");
            assertUnchanged(c, p, snapConv, 72L, "convergence:* rename rejection preserves state");

            p.getInventory().setItem(0, customDataItem(Items.COMPASS, 1));
            var snapCustom = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair rename BadCustom"), 0, "CUSTOM_DATA item rejected for rename");
            assertUnchanged(c, p, snapCustom, 72L, "CUSTOM_DATA rename rejection preserves state");

            p.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 2));
            var snapStacked = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair rename Stacked"), 0, "Stacked items rejected for rename");
            assertUnchanged(c, p, snapStacked, 72L, "Stacked rename rejection preserves state");

            p.getInventory().setItem(0, new ItemStack(Items.COMPASS, 1));
            SmartAnvil.deductXpPoints(p, 66); // 72 -> 6 XP
            var snapLowXp = snapshot(p);
            c.assertValueEqual(runCommand(p, "repair rename LowXp"), 0, "6 XP (< 7) rejected for rename");
            assertUnchanged(c, p, snapLowXp, 6L, "Low XP rename rejection preserves state");

            s.succeed();
        });
    }

    @GameTest(maxTicks = 400)
    public void chestMenuSecurityGuardsAndCostAndItemCommands(GameTestHelper c) {
        run(c, s -> {
            var jOwner = s.joinSurvivor("menu-owner", 2);
            var jStranger = s.joinSurvivor("menu-stranger", 5);
            var owner = jOwner.player;
            var stranger = jStranger.player;

            var pick = new ItemStack(Items.DIAMOND_PICKAXE);
            pick.setDamageValue(1000);
            owner.getInventory().setSelectedSlot(0);
            owner.getInventory().setItem(0, pick);
            owner.getInventory().setItem(2, new ItemStack(Items.DIAMOND, 2));
            owner.giveExperiencePoints(15);

            // /repair cost inspects without mutating.
            var beforeCost = snapshot(owner);
            c.assertValueEqual(runCommand(owner, "repair cost"), 1, "/repair cost succeeds");
            assertUnchanged(c, owner, beforeCost, 15L, "/repair cost does not mutate inventory or XP");

            // /repair opens guarded 27-slot ChestMenu.
            c.assertValueEqual(runCommand(owner, "repair"), 1, "/repair opens Smart Anvil menu");
            c.assertTrue(owner.containerMenu instanceof SmartAnvil.Handler, "Player containerMenu is SmartAnvil.Handler");
            var menu = (SmartAnvil.Handler) owner.containerMenu;
            c.assertTrue(menu.getSlot(SmartAnvil.SLOT_REPAIR).getItem().is(Items.ANVIL), "Repair button slot populated");
            c.assertTrue(menu.getSlot(SmartAnvil.SLOT_PREVIEW).getItem().is(Items.DIAMOND_PICKAXE), "Preview slot shows held item");
            c.assertTrue(menu.getSlot(SmartAnvil.SLOT_COST).getItem().is(Items.PAPER), "Cost info slot populated");
            c.assertTrue(menu.getSlot(SmartAnvil.SLOT_CLOSE).getItem().is(Items.BARRIER), "Close slot populated");

            // Foreign player click blocked.
            var beforeGuards = snapshot(owner);
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.PICKUP, stranger);
            assertUnchanged(c, owner, beforeGuards, 15L, "Foreign click blocked");

            // Non-empty cursor click blocked.
            menu.setCarried(new ItemStack(Items.STICK));
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.PICKUP, owner);
            assertUnchanged(c, owner, beforeGuards, 15L, "Cursor click blocked");
            menu.setCarried(ItemStack.EMPTY);

            // Drag, swap, throw, clone, pick-all, invalid button, and icon theft blocked.
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.QUICK_CRAFT, owner);
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.SWAP, owner);
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.THROW, owner);
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.CLONE, owner);
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.PICKUP_ALL, owner);
            menu.clicked(SmartAnvil.SLOT_REPAIR, 2, ContainerInput.PICKUP, owner);
            c.assertValueEqual(menu.quickMoveStack(owner, SmartAnvil.SLOT_REPAIR), ItemStack.EMPTY, "quickMoveStack returns EMPTY");
            c.assertTrue(menu.getSlot(SmartAnvil.SLOT_REPAIR).getItem().is(Items.ANVIL), "Repair icon cannot be stolen");
            assertUnchanged(c, owner, beforeGuards, 15L, "Unsafe click actions blocked");

            // Valid PICKUP click on SLOT_REPAIR repairs held item (+33%).
            int expectedDamage = Math.max(0, 1000 - SmartAnvil.repairRestoreAmount(pick));
            menu.clicked(SmartAnvil.SLOT_REPAIR, 0, ContainerInput.PICKUP, owner);
            c.assertValueEqual(owner.getInventory().getItem(0).getDamageValue(), expectedDamage, "Menu repair lowers damage by +33%");
            c.assertValueEqual(owner.getInventory().getItem(2).getCount(), 1, "Menu repair consumes 1 diamond");
            c.assertValueEqual(SmartAnvil.currentXpPoints(owner), 10L, "Menu repair deducts 5 XP");

            // Close slot closes menu.
            menu.clicked(SmartAnvil.SLOT_CLOSE, 0, ContainerInput.PICKUP, owner);
            c.assertTrue(owner.containerMenu == owner.inventoryMenu, "Close button returns to player inventory");

            // /repair item works directly too.
            c.assertValueEqual(runCommand(owner, "repair item"), 1, "/repair item succeeds");
            c.assertValueEqual(owner.getInventory().getItem(0).getDamageValue(), 0, "Second repair caps at 0 damage");
            c.assertValueEqual(SmartAnvil.currentXpPoints(owner), 5L, "Second repair deducts 5 XP");

            // Mode change invalidates open menu and closes on tick.
            c.assertValueEqual(runCommand(owner, "repair"), 1, "Reopen menu for mode-change close test");
            c.assertTrue(owner.containerMenu instanceof SmartAnvil.Handler, "Menu reopened");
            owner.setGameMode(GameType.ADVENTURE);
            c.assertTrue(!owner.containerMenu.stillValid(owner), "Mode switch to ADVENTURE invalidates stillValid");
            s.await("Menu closes after mode change", 10, () -> owner.containerMenu == owner.inventoryMenu, () -> {
                // Death invalidates open menu and closes cleanly.
                owner.setGameMode(GameType.SURVIVAL);
                c.assertValueEqual(runCommand(owner, "repair"), 1, "Reopen menu for death close test");
                c.assertTrue(owner.containerMenu instanceof SmartAnvil.Handler, "Menu open before death");
                owner.setHealth(0.0F);
                c.assertTrue(!owner.containerMenu.stillValid(owner), "Death invalidates stillValid");
                s.await("Menu closes after death", 10, () -> owner.containerMenu == owner.inventoryMenu, s::succeed);
            });
        });
    }

    @GameTest(maxTicks = 600)
    public void diskReloadPersistenceFutureFormatPreservationAndModeRefusals(GameTestHelper c) {
        run(c, s -> {
            var j = s.joinSurvivor("persist-anvil", 2);
            var stalePlayer = j.player;
            stalePlayer.getInventory().setSelectedSlot(0);
            var axe = new ItemStack(Items.IRON_AXE);
            axe.setDamageValue(120);
            stalePlayer.getInventory().setItem(0, axe);
            stalePlayer.getInventory().setItem(1, new ItemStack(Items.IRON_INGOT, 2));
            stalePlayer.giveExperiencePoints(40);

            // Overlay length check with 32 supplementary emojis.
            String maxEmojiName = "\uD83D\uDD25".repeat(32);
            c.assertValueEqual(runCommand(stalePlayer, "repair item"), 1, "Initial repair increments repairs counter");
            c.assertValueEqual(runCommand(stalePlayer, "repair rename " + maxEmojiName), 1, "First rename increments renames counter");
            c.assertValueEqual(runCommand(stalePlayer, "repair rename Clean Axe"), 1, "Second rename increments renames counter");
            c.assertValueEqual(SmartAnvil.repairsCount(stalePlayer), 1, "repairs count is 1 before reload");
            c.assertValueEqual(SmartAnvil.renamesCount(stalePlayer), 2, "renames count is 2 before reload");

            for (String msg : overlays(capturePackets(j))) {
                c.assertTrue(msg.codePointCount(0, msg.length()) <= SmartAnvil.MAX_OVERLAY_CODE_POINTS,
                    "Overlay length bounded <= 120 code points: " + msg);
            }

            // Creative, Adventure, wrong-mode (HUB / mismatched mode) refusals.
            var beforeRefusals = snapshot(stalePlayer);
            long xpBeforeRefusals = SmartAnvil.currentXpPoints(stalePlayer);

            stalePlayer.setGameMode(GameType.CREATIVE);
            GameModes.state(stalePlayer).putString("active", GameModes.Mode.CREATIVE.name());
            c.assertValueEqual(runCommand(stalePlayer, "repair"), 0, "Creative refuses /repair");
            c.assertValueEqual(runCommand(stalePlayer, "repair item"), 0, "Creative refuses /repair item");
            c.assertValueEqual(runCommand(stalePlayer, "repair cost"), 0, "Creative refuses /repair cost");
            c.assertValueEqual(runCommand(stalePlayer, "repair rename X"), 0, "Creative refuses /repair rename");

            stalePlayer.setGameMode(GameType.ADVENTURE);
            GameModes.state(stalePlayer).putString("active", GameModes.Mode.SURVIVAL.name());
            c.assertValueEqual(runCommand(stalePlayer, "repair item"), 0, "Adventure game type refuses /repair item");
            c.assertValueEqual(runCommand(stalePlayer, "repair rename X"), 0, "Adventure game type refuses /repair rename");

            stalePlayer.setGameMode(GameType.SURVIVAL);
            GameModes.state(stalePlayer).putString("active", GameModes.Mode.HUB.name());
            c.assertValueEqual(runCommand(stalePlayer, "repair"), 0, "Wrong mode (HUB) refuses /repair");
            c.assertValueEqual(runCommand(stalePlayer, "repair item"), 0, "Wrong mode (HUB) refuses /repair item");

            // Restore SURVIVAL before disk reload.
            GameModes.state(stalePlayer).putString("active", GameModes.Mode.SURVIVAL.name());
            assertUnchanged(c, stalePlayer, beforeRefusals, xpBeforeRefusals, "Mode refusals mutate nothing");
            PlayerPersistence.save(stalePlayer);

            s.reconnect(j, reloaded -> {
                var active = reloaded.player;
                active.setGameMode(GameType.SURVIVAL);
                GameModes.state(active).putString("active", GameModes.Mode.SURVIVAL.name());

                // Stale disconnected player reference must be refused.
                c.assertValueEqual(SmartAnvil.repairItemCommand(stalePlayer), 0, "Stale player refused on repairItemCommand");
                c.assertValueEqual(SmartAnvil.renameCommand(stalePlayer, "Stale"), 0, "Stale player refused on renameCommand");
                c.assertValueEqual(SmartAnvil.openMenuCommand(stalePlayer), 0, "Stale player refused on openMenuCommand");
                c.assertValueEqual(SmartAnvil.costCommand(stalePlayer), 0, "Stale player refused on costCommand");
                c.assertValueEqual(SmartAnvil.useBlock(stalePlayer, c.getLevel(), InteractionHand.MAIN_HAND,
                    hitAt(c.absolutePos(new BlockPos(2, 2, 4)))), InteractionResult.PASS, "Stale player refused on useBlock");

                // Disk persistence verified.
                c.assertValueEqual(SmartAnvil.repairsCount(active), 1, "repairs count persisted across disk reload");
                c.assertValueEqual(SmartAnvil.renamesCount(active), 2, "renames count persisted across disk reload");

                // Unknown future format NBT must be preserved untouched across operations and another disk reload.
                var future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("future_field", "preserve-me");
                GameModes.state(active).put(SmartAnvil.STATE_KEY, future);
                c.assertValueEqual(runCommand(active, "repair rename Future Safe"), 1, "Rename still works with future NBT format");
                PlayerPersistence.save(active);

                s.reconnect(reloaded, reloaded2 -> {
                    var saved = GameModes.state(reloaded2.player).getCompoundOrEmpty(SmartAnvil.STATE_KEY);
                    c.assertValueEqual(saved.getIntOr("format", -1), 99, "Future format version preserved on disk");
                    c.assertValueEqual(saved.getStringOr("future_field", ""), "preserve-me", "Future custom NBT field preserved on disk");
                    s.succeed();
                });
            });
        });
    }
}
