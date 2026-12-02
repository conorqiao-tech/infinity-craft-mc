package dev.convergence;

import java.util.HashSet;
import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.Packet;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.phys.Vec3;

import static dev.convergence.EchoChallengeGameTests.overlays;
import static dev.convergence.GalleryTrailGameTests.particles;
import static dev.convergence.GalleryTrailGameTests.tapTrailBlock;
import static dev.convergence.SealCipherGameTests.notes;
import static dev.convergence.StarLoom.Chart.EMBER_PEAKS;
import static dev.convergence.StarLoom.Chart.HALF_MOON;

public class CodaScorefoldGameTests {
    private static ReelStrip strip() {
        var score = new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON);
        return new ReelStrip(new WovenSwatch(new DriftPostmark(score, 1), false), List.of(1, 5, 7));
    }

    @GameTest public void scorefoldRejectsInvalidPanesOrSourceScore(GameTestHelper c) {
        var expected = new CodaScorefold(strip(), false, List.of(2, 0, 0, 3));
        var sheet = expected.paper();
        c.assertValueEqual(CodaScorefold.read(sheet.copy()), expected, "Four chosen panes and source strip survive an item copy");
        for (var bad : List.of(new int[]{2, 0, 3}, new int[]{2, -1, 0, 3}, new int[]{2, 0, 0, 4})) {
            var tag = expected.paper().get(DataComponents.CUSTOM_DATA).copyTag();
            tag.getCompoundOrEmpty("infinity_coda_scorefold_v1").putIntArray("panes", bad);
            sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
            c.assertTrue(CodaScorefold.read(sheet) == null, "Malformed pane sequences cannot become scores");
        }
        var missingLight = expected.paper().get(DataComponents.CUSTOM_DATA).copyTag();
        missingLight.getCompoundOrEmpty("infinity_coda_scorefold_v1").remove("light");
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(missingLight));
        c.assertTrue(CodaScorefold.read(sheet) == null, "An unknown reflection does not become a different floor");
        var tag = expected.paper().get(DataComponents.CUSTOM_DATA).copyTag();
        tag.getCompoundOrEmpty("infinity_coda_scorefold_v1").getCompoundOrEmpty("strip").putInt("voice", 99);
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        c.assertTrue(CodaScorefold.read(sheet) == null, "Invalid instruments in the nested strip are rejected");
        c.assertTrue(CodaScorefold.read(new HearthPostcard(strip()).paper()) == null
            && HearthPostcard.read(expected.paper()) == null, "Each printed keepsake has its own format");
        c.succeed();
    }

    @GameTest public void completedCodaPrintsOneTransferablePlayableFold(GameTestHelper c) {
        checkEarnAndRead(c, false);
        checkEarnAndRead(c, true);
        c.succeed();
    }

    private static void checkEarnAndRead(GameTestHelper c, boolean dusk) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, dusk ? "Dusk" : "Dawn")) {
            var player = gallery.players.get(1);
            var friend = gallery.players.get(2);
            var level = player.level();
            var desk = player.blockPosition().above(1);
            level.setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState());
            var strip = strip();
            var panes = List.of(2, 0, 0, 3);
            var floor = dusk ? List.of(desk.south().west(), desk.south().east(), desk.north().west(), desk.north().east())
                : List.of(desk.north().east(), desk.north().west(), desk.south().east(), desk.south().west());
            var corners = dusk ? List.of("NW", "SW", "SW", "NE", "SW", "SW", "NW")
                : List.of("SE", "NE", "NE", "SW", "NE", "NE", "SE");
            for (var tile : floor) level.setBlockAndUpdate(tile, Blocks.STONE.defaultBlockState());
            player.setItemInHand(InteractionHand.MAIN_HAND, new HearthPostcard(strip).paper());
            for (int pane = 0; pane < 4; pane++)
                tapTrailBlock(player, desk, strip.canonNotes(3 - pane).size() == 1 ? Direction.UP : Direction.WEST);
            player.setShiftKeyDown(dusk);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.GOLD_NUGGET));
            tapTrailBlock(player, desk, Direction.UP);
            player.setShiftKeyDown(false);
            for (var tile : floor) tapTrailBlock(player, tile, Direction.UP);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COPPER_INGOT));
            for (int pane : panes) tapTrailBlock(player, floor.get(pane), Direction.UP);
            var iron = new ItemStack(Items.IRON_NUGGET);
            player.setItemInHand(InteractionHand.MAIN_HAND, iron);
            tapTrailBlock(player, desk, Direction.UP);
            var route = List.of(2, 0, 0, 3, 0, 0, 2);
            for (int pane : route.subList(0, 6)) tapTrailBlock(player, floor.get(pane), Direction.UP);
            var blanks = new ItemStack(Items.PAPER, 2);
            player.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tapTrailBlock(player, desk, Direction.UP);
            c.assertTrue(player.getMainHandItem() == blanks && blanks.getCount() == 2, "Six swings do not earn a fold");
            player.setItemInHand(InteractionHand.MAIN_HAND, iron);
            tapTrailBlock(player, floor.get(2), Direction.UP);
            var plain = new ItemStack(Items.PAPER);
            friend.setItemInHand(InteractionHand.MAIN_HAND, plain);
            tapTrailBlock(friend, desk, Direction.UP);
            c.assertTrue(friend.getMainHandItem() == plain, "A bystander cannot press another player's score");
            var souvenir = CommonsEvents.named(Items.PAPER, 1, "Signed paper");
            player.setItemInHand(InteractionHand.MAIN_HAND, souvenir);
            tapTrailBlock(player, desk, Direction.UP);
            c.assertTrue(player.getMainHandItem() == souvenir, "Signed paper is never consumed");
            player.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tapTrailBlock(player, desk, Direction.WEST);
            var otherDesk = desk.east(2);
            level.setBlockAndUpdate(otherDesk, Blocks.NOTE_BLOCK.defaultBlockState());
            tapTrailBlock(player, otherDesk, Direction.UP);
            player.setShiftKeyDown(true);
            tapTrailBlock(player, desk, Direction.UP);
            player.setShiftKeyDown(false);
            c.assertTrue(player.getMainHandItem() == blanks && blanks.getCount() == 2,
                "Side faces, a different desk and sneaking do not claim the fold");
            int tuning = level.getBlockState(desk).getValue(NoteBlock.NOTE);
            var inventory = player.getInventory();
            while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.DIRT));
            tapTrailBlock(player, desk, Direction.UP);
            c.assertTrue(player.getMainHandItem() == blanks && blanks.getCount() == 2, "Full pockets preserve both blanks");
            int spare = (inventory.getSelectedSlot() + 1) % 9;
            inventory.setItem(spare, ItemStack.EMPTY);
            tapTrailBlock(player, desk, Direction.UP);
            var gift = player.getMainHandItem().copy();
            c.assertValueEqual(CodaScorefold.read(gift), new CodaScorefold(strip, dusk, panes), "Retry prints the performed composition");
            c.assertTrue(inventory.getItem(spare).is(Items.PAPER) && inventory.getItem(spare).getCount() == 1,
                "Folding spends exactly one sheet");
            player.setItemInHand(InteractionHand.MAIN_HAND, plain.copy());
            tapTrailBlock(player, desk, Direction.UP);
            c.assertTrue(player.getMainHandItem().getComponentsPatch().isEmpty()
                && level.getBlockState(desk).getValue(NoteBlock.NOTE) == tuning, "Repeated pressing preserves blank and tuning");

            player.setItemInHand(InteractionHand.MAIN_HAND, iron);
            tapTrailBlock(player, desk, Direction.UP);
            for (int pane : route) tapTrailBlock(player, floor.get(pane), Direction.UP);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(player, desk, Direction.UP);
            c.assertValueEqual(CodaScorefold.read(player.getMainHandItem()), CodaScorefold.read(gift),
                "Finishing a new performance earns exactly one more scorefold");

            // The paper must work after recasting and physically leaving the desk.
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.GOLD_NUGGET));
            tapTrailBlock(player, desk, Direction.UP);
            for (var reader : List.of(player, friend)) {
                reader.setPos(reader.position().add(0, 4, 0));
                reader.setXRot(-85);
                reader.setItemInHand(InteractionHand.MAIN_HAND, gift.copy());
            }
            gallery.drain(1);
            gallery.drain(2);
            var marks = new HashSet<Vec3>();
            for (int i = 0; i < 8; i++) {
                friend.setShiftKeyDown(true);
                var quiet = useFold(gallery, 2);
                String next = "Next " + (i % 7 + 1) + "/7 • " + corners.get(i % 7);
                c.assertTrue(notes(quiet).isEmpty() && particles(quiet, ParticleTypes.WAX_ON).size() == 14
                    && particles(quiet, ParticleTypes.END_ROD).isEmpty()
                    && particles(quiet, ParticleTypes.GLOW).size() == 1
                    && overlays(quiet).stream().anyMatch(s -> s.contains(String.join(" · ", corners)) && s.contains(next)),
                    "Silent view shows all seven panels without moving the cursor");
                friend.setShiftKeyDown(false);
                var played = useFold(gallery, 2);
                checkPanel(c, played, i % 7, route, corners, strip);
                var mark = particles(played, ParticleTypes.END_ROD).getFirst();
                var quietMark = particles(quiet, ParticleTypes.GLOW).getFirst();
                c.assertTrue(Math.abs(mark.x - quietMark.x) < .001 && Math.abs(mark.z - quietMark.z) < .001,
                    "Quiet reading points to the upcoming panel");
                c.assertTrue(i == 7 ? marks.contains(mark) : marks.add(mark),
                    "Even repeated corners have separate panel positions, and the eighth tap wraps");
                if (i == 2) checkPanel(c, useFold(gallery, 1), 0, route, corners, strip);
                c.assertTrue(notes(gallery.drain(1)).isEmpty() && particles(gallery.drain(2), ParticleTypes.END_ROD).isEmpty(),
                    "Each reader controls their own music and light");
            }
        }
    }

    private static List<Packet<?>> useFold(EncoreDuetGameTests.Gallery gallery, int index) {
        var player = gallery.players.get(index);
        player.gameMode.useItem(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND);
        return gallery.drain(index);
    }

    private static void checkPanel(GameTestHelper c, List<Packet<?>> packets, int index, List<Integer> route, List<String> corners, ReelStrip strip) {
        var sound = notes(packets);
        var original = strip.canonNotes(3 - route.get(index));
        c.assertValueEqual(sound.stream().map(s -> s.getPitch()).toList(),
            original.stream().map(p -> NoteBlock.getPitchFromNote(p.note)).toList(), "The performed pulse survives transfer and recast");
        c.assertTrue(sound.stream().allMatch(s -> s.getSound().equals(SoundEvents.NOTE_BLOCK_HARP))
            && overlays(packets).stream().anyMatch(s -> s.contains("Panel " + (index + 1) + "/7 • " + corners.get(index)))
            && particles(packets, ParticleTypes.END_ROD).size() == 1, "One panel and its original instrument play per tap");
    }
}
