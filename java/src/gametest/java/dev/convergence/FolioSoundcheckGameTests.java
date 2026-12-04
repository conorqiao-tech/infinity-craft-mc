package dev.convergence;

import java.util.List;
import java.util.Map;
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

import dev.convergence.EscapementDial.Motion;
import dev.convergence.EscapementDial.Pair;
import static dev.convergence.EchoChallengeGameTests.overlays;
import static dev.convergence.GalleryTrailGameTests.particles;
import static dev.convergence.GalleryTrailGameTests.tapTrailBlock;
import static dev.convergence.SealCipherGameTests.notes;

public class FolioSoundcheckGameTests {
    private static final Map<Motion, Pair> PAIRS = Map.of(Motion.MEET, new Pair(3, 3),
        Motion.CROSS, new Pair(4, 3), Motion.RETURN, new Pair(0, 6));

    private static List<Packet<?>> tap(EncoreDuetGameTests.Gallery g, int reader, BlockPos desk, Direction face) {
        g.drain(reader);
        tapTrailBlock(g.players.get(reader), desk, face);
        return g.drain(reader);
    }

    private static List<Packet<?>> air(EncoreDuetGameTests.Gallery g, int reader) {
        var player = g.players.get(reader);
        player.setXRot(-85);
        g.drain(reader);
        player.gameMode.useItem(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND);
        return g.drain(reader);
    }

    private static void check(GameTestHelper c, List<Packet<?>> packets, String cue, Float... pitches) {
        var sounds = notes(packets);
        c.assertValueEqual(sounds.stream().map(n -> n.getPitch()).toList(), List.of(pitches), "Private pitches at " + cue);
        c.assertTrue(sounds.stream().allMatch(n -> n.getSound().equals(SoundEvents.NOTE_BLOCK_HARP)), "Folio's instrument");
        c.assertTrue(overlays(packets).stream().anyMatch(s -> s.contains(cue)), "Cue: " + cue + " got " + overlays(packets));
    }

    @GameTest public void identifyThreePairsWithPrivateReplayAndSilentStamps(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Soundcheck")) {
            var p = g.players.get(1);
            var friend = g.players.get(2);
            var desk = p.blockPosition().above();
            var block = Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17);
            p.level().setBlockAndUpdate(desk, block);
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 0, 3, 0));
            var paper = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            friend.setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            float lead = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float answer = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);

            check(c, air(g, 1), "1/5 Cross", lead, answer);
            check(c, tap(g, 1, desk, Direction.NORTH), "Tap the top to start");
            check(c, tap(g, 1, desk, Direction.UP), "Round 1/3 • Lead 5 → answer 4", lead, answer);
            check(c, tap(g, 1, desk, Direction.WEST), "Try again • Lead 5 → answer 4");
            check(c, tap(g, 1, desk, Direction.UP), "Round 1/3 • Lead 5 → answer 4", lead, answer);
            var one = tap(g, 1, desk, Direction.NORTH);
            check(c, one, "Cross stamped • 1/3");
            c.assertTrue(particles(one, ParticleTypes.DUST).size() == 9, "Cross-shaped first stamp");
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty()
                && particles(other, ParticleTypes.DUST).isEmpty(), "No sound, hint or stamp sent to bystander");
            check(c, tap(g, 2, desk, Direction.EAST), "Tap the top to start");
            check(c, tap(g, 2, desk, Direction.UP), "Round 1/3 • Lead 5 → answer 4", lead, answer);
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to hear the pair");
            check(c, tap(g, 1, desk, Direction.UP), "Round 2/3 • Lead 1 → answer 7", lead);
            var two = tap(g, 1, desk, Direction.EAST);
            check(c, two, "Return stamped • 2/3");
            c.assertTrue(particles(two, ParticleTypes.DUST).size() == 19, "Return arrow joins the cross");
            check(c, tap(g, 1, desk, Direction.UP), "Round 3/3 • Lead 4 → answer 4", answer);
            var complete = tap(g, 1, desk, Direction.WEST);
            check(c, complete, "Soundcheck sealed • 3/3");
            c.assertTrue(particles(complete, ParticleTypes.DUST).size() == 27 && particles(complete, ParticleTypes.WAX_OFF).size() == 12,
                "Three earned stamps inside the seal");
            check(c, tap(g, 1, desk, Direction.UP), "Soundcheck sealed • 3/3");
            p.setShiftKeyDown(true);
            check(c, tap(g, 1, desk, Direction.UP), "Reset • Tap the top for round 1");
            p.setShiftKeyDown(false);
            check(c, tap(g, 1, desk, Direction.NORTH), "Tap the top to hear the pair");
            check(c, air(g, 1), "2/5 Return", lead);
            c.assertTrue(p.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 17 && p.getMainHandItem() == paper
                && paper.getCount() == 1, "The players kept the folio and note tuning");
        }
        c.succeed();
    }

    @GameTest public void allUnisonRetainsDifferentMotionCluesAndDeskScope(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "UnisonProof")) {
            var p = g.players.get(1);
            var first = p.blockPosition().above();
            var second = first.east(2);
            for (var desk : List.of(first, second)) p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState());
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var unison = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            var meet = new RondoFolio(unison, Motion.MEET, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, meet);
            check(c, tap(g, 1, first, Direction.UP), "Round 1/3 • Lead 4 → answer 4", pitch);
            check(c, tap(g, 1, first, Direction.WEST), "Meet stamped • 1/3");
            check(c, tap(g, 1, first, Direction.UP), "Round 2/3 • Lead 5 → answer 4", pitch);
            check(c, tap(g, 1, second, Direction.NORTH), "Tap the top to start");
            check(c, tap(g, 1, second, Direction.UP), "Round 1/3 • Lead 4 → answer 4", pitch);
            check(c, tap(g, 1, first, Direction.UP), "Round 1/3 • Lead 4 → answer 4", pitch);
            check(c, tap(g, 1, first, Direction.WEST), "Meet stamped • 1/3");
            p.setItemInHand(InteractionHand.MAIN_HAND, new RondoFolio(unison, Motion.RETURN, PAIRS).paper());
            check(c, tap(g, 1, first, Direction.UP), "Round 1/3 • Lead 1 → answer 7", pitch);
            check(c, tap(g, 1, first, Direction.EAST), "Return stamped • 1/3");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tap(g, 1, first, Direction.UP);
            c.assertTrue(p.level().getBlockState(first).getValue(NoteBlock.NOTE) == 1, "Plain paper passes to vanilla tuning");
        }
        c.succeed();
    }
}
