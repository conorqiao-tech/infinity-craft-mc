package dev.convergence;

import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.Packet;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;

import static dev.convergence.EchoChallengeGameTests.overlays;
import static dev.convergence.GalleryTrailGameTests.particles;
import static dev.convergence.GalleryTrailGameTests.tapTrailBlock;
import static dev.convergence.SealCipherGameTests.notes;

public class ScorefoldMusicBoxGameTests {
    private static List<Packet<?>> tap(EncoreDuetGameTests.Gallery gallery, int reader, BlockPos box, Direction face) {
        gallery.drain(reader);
        tapTrailBlock(gallery.players.get(reader), box, face);
        return gallery.drain(reader);
    }

    private static void silent(GameTestHelper c, List<Packet<?>> packets, int count, String cue) {
        c.assertTrue(notes(packets).isEmpty() && particles(packets, ParticleTypes.END_ROD).isEmpty(),
            "Loading, trimming and restoring do not play a panel");
        c.assertTrue(particles(packets, ParticleTypes.WAX_ON).size() == count && particles(packets, ParticleTypes.GLOW).size() == 1
            && overlays(packets).stream().anyMatch(s -> s.contains(cue)), "Range, next corner and barrel pins: " + cue);
    }

    private static void ignored(GameTestHelper c, List<Packet<?>> packets) {
        c.assertTrue(notes(packets).isEmpty() && particles(packets, ParticleTypes.GLOW).isEmpty()
            && overlays(packets).stream().noneMatch(s -> s.contains("Music Box")), "An unrelated tap leaves the private loop alone");
    }

    @GameTest public void trimAndCrankPreserveOriginalPanelsAndPrivatePlayheads(GameTestHelper c) {
        for (boolean dusk : List.of(false, true)) {
            try (var gallery = new EncoreDuetGameTests.Gallery(c, dusk ? "BoxDusk" : "BoxDawn")) {
                var p = gallery.players.get(1);
                var friend = gallery.players.get(2);
                var box = p.blockPosition().above(1);
                p.level().setBlockAndUpdate(box, Blocks.JUKEBOX.defaultBlockState());
                var strip = CodaScorefoldGameTests.strip();
                var score = new CodaScorefold(strip, dusk, List.of(2,0,0,3));
                var sheet = score.paper();
                p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
                friend.setItemInHand(InteractionHand.MAIN_HAND, sheet.copy());
                var corners = dusk ? List.of("NW","SW","SW","NE","SW","SW","NW") : List.of("SE","NE","NE","SW","NE","NE","SE");

                ignored(c, tap(gallery, 1, box, Direction.WEST));
                silent(c, tap(gallery, 1, box, Direction.UP), 7, "Loop 1–7 • Next 1/7 " + corners.get(0));
                silent(c, tap(gallery, 1, box, Direction.WEST), 6, "Loop 2–7 • Next 2/7 " + corners.get(1));
                silent(c, tap(gallery, 1, box, Direction.EAST), 5, "Loop 2–6 • Next 2/7 " + corners.get(1));
                ignored(c, tap(gallery, 1, box, Direction.NORTH));
                silent(c, tap(gallery, 2, box, Direction.UP), 7, "Loop 1–7 • Next 1/7 " + corners.get(0));
                var route = List.of(2,0,0,3,0,0,2);
                for (int panel : List.of(1,2,3,4,5,1)) {
                    var played = tap(gallery, 1, box, Direction.UP);
                    var pitches = strip.canonNotes(3-route.get(panel));
                    var sounds = notes(played);
                    int next = panel==5 ? 1 : panel+1;
                    String cue = "Loop 2–6 • Played " + (panel+1) + "/7 " + corners.get(panel)
                        + " • Next " + (next+1) + "/7 " + corners.get(next);
                    c.assertTrue(overlays(played).stream().anyMatch(s -> s.contains(cue) && s.endsWith(" • Wrap") == (panel == 5)), cue);
                    c.assertValueEqual(sounds.stream().map(s -> s.getPitch()).toList(),
                        pitches.stream().map(n -> NoteBlock.getPitchFromNote(n.note)).toList(), "Exact recorded voices on each crank");
                    c.assertTrue(sounds.stream().allMatch(s -> s.getSound().equals(SoundEvents.NOTE_BLOCK_HARP)),
                        "Original instrument survives the handoff");
                    var playedPin = particles(played, ParticleTypes.END_ROD).getFirst();
                    var nextPin = particles(played, ParticleTypes.GLOW).getFirst();
                    c.assertTrue(Math.abs(playedPin.x-(box.getX()+.5+(panel-3)*.13)) < .001
                        && Math.abs(nextPin.x-(box.getX()+.5+(next-3)*.13)) < .001,
                        "Repeated corners keep distinct numbered pin positions");
                    c.assertTrue(notes(gallery.drain(2)).isEmpty(), "A second listener receives no music");
                }
                var friendFirst = tap(gallery, 2, box, Direction.UP);
                c.assertTrue(overlays(friendFirst).stream().anyMatch(s -> s.contains("Loop 1–7 • Played 1/7 " + corners.get(0))),
                    "Second player controls their own full range");
                for (int stop = 5; stop >= 2; stop--)
                    silent(c, tap(gallery, 1, box, Direction.EAST), stop-1, "Loop 2–" + stop + " • Next 2/7 " + corners.get(1));
                for (var face : List.of(Direction.EAST, Direction.WEST))
                    silent(c, tap(gallery, 1, box, face), 1, "Loop 2–2 • Next 2/7 " + corners.get(1));
                for (int count = 0; count < 2; count++)
                    c.assertTrue(overlays(tap(gallery, 1, box, Direction.UP)).stream().anyMatch(s -> s.contains(
                        "Loop 2–2 • Played 2/7 " + corners.get(1) + " • Next 2/7 " + corners.get(1) + " • Again")), "One pin keeps playing");
                p.setShiftKeyDown(true);
                silent(c, tap(gallery, 1, box, Direction.UP), 7, "Loop 1–7 • Next 1/7 " + corners.get(0));
                p.setShiftKeyDown(false);
                c.assertTrue(p.getMainHandItem() == sheet && sheet.getCount()==1
                    && ((JukeboxBlockEntity)p.level().getBlockEntity(box)).getTheItem().isEmpty(), "No paper or disc inserted");
                p.setPos(p.position().add(0, 4, 0));
                p.setXRot(-85);
                p.gameMode.useItem(p, p.level(), sheet, InteractionHand.MAIN_HAND);
                c.assertTrue(overlays(gallery.drain(1)).stream().anyMatch(s -> s.contains("Coda Scorefold • Panel 1/7")),
                    "Handheld playback did not advance when cranking the box");
            }
        }
        c.succeed();
    }

    @GameTest public void scorefoldProtectsDiscAndBindsToExactBoxAndScore(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "BoxDisc")) {
            var p = gallery.players.get(1);
            var box = p.blockPosition().above(1);
            var other = box.east(2);
            var level = p.level();
            level.setBlockAndUpdate(box, Blocks.JUKEBOX.defaultBlockState());
            level.setBlockAndUpdate(other, Blocks.JUKEBOX.defaultBlockState());
            var score = new CodaScorefold(CodaScorefoldGameTests.strip(), false, List.of(2,0,0,3));
            var first = score.paper();
            var second = new CodaScorefold(score.strip(), false, List.of(0,3,0,3)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, first);
            silent(c, tap(gallery, 1, box, Direction.UP), 7, "Loop 1–7 • Next 1/7 SE");
            silent(c, tap(gallery, 1, box, Direction.WEST), 6, "Loop 2–7 • Next 2/7 NE");
            ignored(c, tap(gallery, 1, other, Direction.EAST));
            p.setItemInHand(InteractionHand.MAIN_HAND, second);
            ignored(c, tap(gallery, 1, box, Direction.EAST));
            silent(c, tap(gallery, 1, box, Direction.UP), 7, "Loop 1–7 • Next 1/7 NE");
            silent(c, tap(gallery, 1, other, Direction.UP), 7, "Loop 1–7 • Next 1/7 NE");
            silent(c, tap(gallery, 1, other, Direction.WEST), 6, "Loop 2–7 • Next 2/7 SW");

            var jukebox = (JukeboxBlockEntity)level.getBlockEntity(other);
            jukebox.setTheItem(new ItemStack(Items.MUSIC_DISC_CAT));
            for (var face : Direction.values()) {
                var packets = tap(gallery, 1, other, face);
                c.assertTrue(jukebox.getTheItem().is(Items.MUSIC_DISC_CAT) && notes(packets).isEmpty()
                    && particles(packets, ParticleTypes.WAX_ON).isEmpty(), "Scorefold never ejects or overlays a disc on " + face);
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            tap(gallery, 1, other, Direction.UP);
            c.assertTrue(jukebox.getTheItem().isEmpty(), "Ordinary vanilla use still ejects the disc");
            level.setBlockAndUpdate(other, Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(other, Blocks.JUKEBOX.defaultBlockState());
            p.setItemInHand(InteractionHand.MAIN_HAND, second);
            ignored(c, tap(gallery, 1, other, Direction.WEST));
            silent(c, tap(gallery, 1, other, Direction.UP), 7, "Loop 1–7 • Next 1/7 NE");
        }
        c.succeed();
    }
}
