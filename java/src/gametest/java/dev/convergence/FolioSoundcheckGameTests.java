package dev.convergence;

import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import dev.convergence.DuetCurtainCall.Voice;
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

    private static void seal(EncoreDuetGameTests.Gallery g, BlockPos desk, Direction... proof) {
        for (var face : proof) {
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, face);
        }
    }

    @GameTest public void reprisePlaysPrintedPairsBackwardsAndKeepsPrivateProgress(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Reprise")) {
            var p = g.players.get(1);
            var friend = g.players.get(2);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17));
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 0, 3, 0));
            var paper = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
            var print = paper.copy();
            p.setYRot(0); // With the reader facing south, screen-right is west.
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            friend.setItemInHand(InteractionHand.MAIN_HAND, print.copy());
            float lead = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float answer = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);

            check(c, air(g, 1), "1/5 Cross", lead, answer);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Tap the top to start");
            seal(g, desk, Direction.NORTH, Direction.EAST);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Round 3/3 • Tap the top");
            check(c, tap(g, 1, desk, Direction.UP), "Round 3/3", answer);
            check(c, tap(g, 1, desk, Direction.WEST), "Soundcheck sealed");
            check(c, tap(g, 1, desk, Direction.WEST), "Soundcheck sealed");
            var start = tap(g, 1, desk, Direction.SOUTH);
            check(c, start, "Step 1/3 • Stamp 3 (beat 4) • Lead 4 → answer 4");
            c.assertValueEqual(particles(start, ParticleTypes.END_ROD).size(), 1, "First reprise position lit");
            double centerX = desk.getX() + .5;
            c.assertTrue(particles(start, ParticleTypes.END_ROD).getFirst().x < centerX - .30, "Reprise starts below the right stamp");
            check(c, tap(g, 1, desk, Direction.NORTH), "Try again • Step 1/3");
            var one = tap(g, 1, desk, Direction.WEST);
            check(c, one, "Reprise 1/3 • Meet • Lead 4 → answer 4", answer);
            c.assertValueEqual(particles(one, ParticleTypes.DUST).size(), 27 + 8, "Meet diamond joins sealed proof");
            var gold = particles(one, ParticleTypes.DUST).stream().filter(v -> v.y < desk.getY() + 1.40).toList();
            c.assertTrue(gold.size() == 8 && gold.stream().allMatch(v -> v.x < centerX - .20),
                "Gold diamond directly below the rightmost proof stamp");
            c.assertTrue(Math.abs(particles(one, ParticleTypes.END_ROD).getFirst().x - centerX) < .01,
                "Cursor moved to the center stamp");
            check(c, tap(g, 1, desk, Direction.UP), "Read stamps right to left");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 2/3 • Stamp 2 (beat 2) • Lead 1 → answer 7");
            var two = tap(g, 1, desk, Direction.EAST);
            check(c, two, "Reprise 2/3 • Return • Lead 1 → answer 7", lead);
            c.assertValueEqual(particles(two, ParticleTypes.DUST).size(), 27 + 8 + 10, "Returning arrow in second position");
            c.assertTrue(particles(two, ParticleTypes.END_ROD).getFirst().x > centerX + .30, "Last cursor is under the left stamp");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 3/3 • Stamp 1 (beat 1) • Lead 5 → answer 4");
            var three = tap(g, 1, desk, Direction.NORTH);
            check(c, three, "Reprise complete • 3/3 • Cross • Lead 5 → answer 4", lead, answer);
            c.assertValueEqual(particles(three, ParticleTypes.DUST).size(), 54, "All three proof and reprise symbols");
            c.assertTrue(particles(three, ParticleTypes.END_ROD).isEmpty(), "No cursor beyond the last chord");
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty() && particles(other, ParticleTypes.DUST).isEmpty(),
                "No private performance sent to bystander");
            check(c, tap(g, 2, desk, Direction.SOUTH), "Tap the top to start");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 1/3");
            check(c, tap(g, 1, desk, Direction.WEST), "Reprise 1/3", answer);
            p.setShiftKeyDown(true);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Reprise cleared • Seal kept");
            p.setShiftKeyDown(false);
            check(c, tap(g, 1, desk, Direction.WEST), "Soundcheck sealed");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 1/3");
            p.setShiftKeyDown(true);
            check(c, tap(g, 1, desk, Direction.UP), "Reset • Tap the top for round 1");
            p.setShiftKeyDown(false);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Round 1/3 • Tap the top");
            check(c, air(g, 1), "2/5 Return", lead);
            c.assertTrue(p.getMainHandItem() == paper && ItemStack.matches(paper, print)
                && p.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 17, "Folio stack, components and tuning retained");
        }
        c.succeed();
    }

    @GameTest public void repriseDistinguishesUnisonAndRequiresMatchingSealedDeskAndFolio(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RepriseScope")) {
            var p = g.players.get(1);
            var first = p.blockPosition().atY(100);
            var second = first.east(2);
            for (var desk : List.of(first, second)) p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState());
            var original = CodaScorefoldGameTests.strip().swatch().mark().score();
            var chime = new Skyprint(original.chart(), original.column(), 0, original.pitch());
            var strip = new ReelStrip(new WovenSwatch(new DriftPostmark(chime, 1), false), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var paper = new RondoFolio(score, Motion.MEET, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            seal(g, first, Direction.WEST, Direction.NORTH, Direction.EAST);
            check(c, tap(g, 1, first, Direction.SOUTH), "Step 1/3 • Stamp 3 (beat 4) • Lead 1 → answer 7");
            check(c, tap(g, 1, second, Direction.SOUTH), "Tap the top to start");
            var savedWorld = p.level();
            var nether = savedWorld.getServer().getLevel(Level.NETHER);
            var previous = nether.getBlockState(first);
            try {
                nether.setBlockAndUpdate(first, Blocks.NOTE_BLOCK.defaultBlockState());
                p.setServerLevel(nether);
                check(c, tap(g, 1, first, Direction.EAST), "Tap the top to start");
            } finally {
                p.setServerLevel(savedWorld);
                nether.setBlockAndUpdate(first, previous);
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, new RondoFolio(score, Motion.CROSS, PAIRS).paper());
            check(c, tap(g, 1, first, Direction.EAST), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            var directions = List.of(Direction.EAST, Direction.NORTH, Direction.WEST);
            var labels = List.of("Return • Lead 1 → answer 7", "Cross • Lead 5 → answer 4", "Meet • Lead 4 → answer 4");
            for (int i = 0; i < directions.size(); i++) {
                check(c, tap(g, 1, first, directions.get((i + 1) % 3)), "Try again • Step " + (i + 1) + "/3");
                var packets = tap(g, 1, first, directions.get(i));
                var sounds = notes(packets);
                c.assertTrue(sounds.size() == 1 && sounds.getFirst().getPitch() == NoteBlock.getPitchFromNote(chime.pitch().note)
                    && sounds.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_CHIME), "Shared pitch uses printed chime voice");
                String label = labels.get(i);
                c.assertTrue(overlays(packets).stream().anyMatch(s -> s.contains(label)), "Distinct motion and panels: " + label);
            }
        }
        c.succeed();
    }

    private static List<Packet<?>> sneak(EncoreDuetGameTests.Gallery g, BlockPos desk, Direction face) {
        var player = g.players.get(1);
        player.setShiftKeyDown(true);
        try {
            return tap(g, 1, desk, face);
        } finally {
            player.setShiftKeyDown(false);
        }
    }

    private static void reprise(EncoreDuetGameTests.Gallery g, BlockPos desk, Direction... proof) {
        seal(g, desk, proof);
        tap(g, 1, desk, Direction.SOUTH);
        for (int i = proof.length - 1; i >= 0; i--) tap(g, 1, desk, proof[i]);
    }

    @GameTest public void duetSeparatesPrintedCallAndReplyAndKeepsBeatBetweenTaps(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "DuetCalls")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17));
            var base = CodaScorefoldGameTests.strip();
            var strip = new ReelStrip(base.swatch(), List.of(1, 1, 1));
            // The Cross lead (panel 5) contains two notes; its reply (panel 4) contains just one.
            var score = new CodaScorefold(strip, true, List.of(3, 0, 2, 0));
            var paper = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
            var original = paper.copy();
            float low = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float high = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            p.setYRot(0);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, original.copy());
            check(c, air(g, 1), "1/5 Cross", low, high);
            reprise(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
            check(c, tap(g, 1, desk, Direction.NORTH), "Duet 1/3 • Stamp 3 • Sneak-north");
            var first = sneak(g, desk, Direction.NORTH);
            check(c, first, "Duet 1/3 • Stamp 3 • Lead 4 → answer 4", high);
            c.assertTrue(overlays(first).stream().anyMatch(s -> s.contains("Panel #: W lower · N same · E higher")),
                "Directions compare numbered panels, including when pitches match");
            var lights = particles(first, ParticleTypes.END_ROD);
            c.assertTrue(lights.size() == 1 && lights.getFirst().x < desk.getX() + .5, "Call under the rightmost stamp");
            check(c, sneak(g, desk, Direction.NORTH), "Duet 1/3 • Stamp 3", high);
            check(c, tap(g, 1, desk, Direction.WEST), "Try again • Duet 1/3");
            check(c, tap(g, 2, desk, Direction.NORTH), "Tap the top to start");
            var same = tap(g, 1, desk, Direction.NORTH);
            check(c, same, "Answered 1/3 • Panel 4", high);
            c.assertValueEqual(particles(same, ParticleTypes.END_ROD).size(), 3, "Paired reply lights join the call");
            check(c, tap(g, 1, desk, Direction.EAST), "Duet 2/3 • Stamp 2 • Sneak-north");
            check(c, sneak(g, desk, Direction.NORTH), "Duet 2/3 • Stamp 2 • Lead 1 → answer 7", low);
            check(c, tap(g, 1, desk, Direction.EAST), "Answered 2/3 • Panel 7", low);
            check(c, sneak(g, desk, Direction.NORTH), "Duet 3/3 • Stamp 1 • Lead 5 → answer 4", low, high);
            check(c, tap(g, 1, desk, Direction.UP), "Soundcheck sealed");
            var last = tap(g, 1, desk, Direction.WEST);
            check(c, last, "Answered 3/3 • Panel 4 • Duet complete", high);
            c.assertValueEqual(particles(last, ParticleTypes.END_ROD).size(), 9, "Call plus response at each source");
            check(c, tap(g, 1, desk, Direction.WEST), "Duet complete • 3/3");
            check(c, sneak(g, desk, Direction.NORTH), "Duet 1/3 • Stamp 3", high);
            check(c, sneak(g, desk, Direction.WEST), "Duet cleared • Reprise kept");
            check(c, tap(g, 1, desk, Direction.NORTH), "Duet 1/3 • Stamp 3 • Sneak-north");
            check(c, sneak(g, desk, Direction.NORTH), "Duet 1/3 • Stamp 3", high);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 1/3 • Stamp 3");
            check(c, sneak(g, desk, Direction.NORTH), "Try again • Step 1/3");
            check(c, air(g, 1), "2/5 Return", low);
            c.assertTrue(p.getMainHandItem() == paper && ItemStack.matches(original, paper)
                && p.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 17, "Paper, cursor and tuning retained");
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && overlays(bystander).isEmpty()
                && particles(bystander, ParticleTypes.END_ROD).isEmpty(), "No calls, replies or cues sent to bystander");
        }
        c.succeed();
    }

    @GameTest public void duetComparesPanelNumbersOnUnisonFolioAndGuardsItsDesk(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "DuetScope")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, Blocks.NOTE_BLOCK.defaultBlockState());
            var old = CodaScorefoldGameTests.strip().swatch().mark().score();
            var chime = new Skyprint(old.chart(), old.column(), 0, old.pitch());
            var strip = new ReelStrip(new WovenSwatch(new DriftPostmark(chime, 1), false), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var paper = new RondoFolio(score, Motion.MEET, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            reprise(g, desk, Direction.WEST, Direction.NORTH, Direction.EAST);
            var answers = List.of(Direction.EAST, Direction.WEST, Direction.NORTH);
            var panels = List.of("Lead 1 → answer 7", "Lead 5 → answer 4", "Lead 4 → answer 4");
            for (int step = 0; step < 3; step++) {
                var call = sneak(g, desk, Direction.NORTH);
                String clue = panels.get(step);
                c.assertTrue(overlays(call).stream().anyMatch(s -> s.contains(clue)), "Original numbered panels: " + clue);
                check(c, sneak(g, spare, Direction.NORTH), "Tap the top to start");
                p.setItemInHand(InteractionHand.MAIN_HAND, new RondoFolio(score, Motion.RETURN, PAIRS).paper());
                check(c, tap(g, 1, desk, answers.get(step)), "Tap the top to start");
                p.setItemInHand(InteractionHand.MAIN_HAND, paper);
                check(c, tap(g, 1, desk, answers.get((step + 1) % 3)), "Try again • Duet " + (step + 1));
                var reply = tap(g, 1, desk, answers.get(step));
                for (var packets : List.of(call, reply)) {
                    var sound = notes(packets);
                    c.assertTrue(sound.size() == 1 && sound.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_CHIME)
                        && sound.getFirst().getPitch() == NoteBlock.getPitchFromNote(chime.pitch().note),
                        "Lead and answer keep the same recorded instrument and pitch");
                }
            }
            check(c, sneak(g, desk, Direction.UP), "Reset • Tap the top for round 1");
            check(c, sneak(g, desk, Direction.NORTH), "Round 1/3 • Tap the top to hear the pair");
            check(c, tap(g, 1, desk, Direction.WEST), "Tap the top to hear the pair");
        }
        c.succeed();
    }

    private static void finishDuet(EncoreDuetGameTests.Gallery g, BlockPos desk, Direction... replies) {
        for (Direction face : replies) {
            sneak(g, desk, Direction.NORTH);
            tap(g, 1, desk, face);
        }
    }

    @GameTest public void inversionExchangesCapturedPanelsAndLightsWithoutAdvancingReader(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Inversion")) {
            var player = g.players.get(1);
            var desk = player.blockPosition().above();
            player.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17));
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 0, 2, 0));
            var paper = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
            var original = paper.copy();
            player.setItemInHand(InteractionHand.MAIN_HAND, paper);
            player.setYRot(0);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            float low = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float high = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            check(c, air(g, 1), "1/5 Cross", low, high);
            reprise(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
            check(c, sneak(g, desk, Direction.EAST), "Duet 1/3 • Stamp 3 • Sneak-north");
            finishDuet(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);

            var first = sneak(g, desk, Direction.EAST);
            check(c, first, "Inversion 1/3 • Stamp 3 • Hear answer 4 → Play lead 4", high);
            var lights = particles(first, ParticleTypes.END_ROD);
            c.assertTrue(lights.size() == 2 && lights.stream().allMatch(v -> v.x < desk.getX() + .5 - .31),
                "The printed answer's two lights appear first on the right of stamp three");
            check(c, tap(g, 1, desk, Direction.WEST), "Try again • Inversion 1/3");
            check(c, sneak(g, desk, Direction.EAST), "Hear answer 4 → Play lead 4", high);
            var reply = tap(g, 1, desk, Direction.NORTH);
            check(c, reply, "Lead 4", high);
            c.assertValueEqual(particles(reply, ParticleTypes.END_ROD).size(), 3, "Single lead light joins the answer pair");
            check(c, tap(g, 1, desk, Direction.WEST), "Inversion 2/3 • Stamp 2 • Sneak-east");
            check(c, sneak(g, desk, Direction.EAST), "Inversion 2/3 • Stamp 2 • Hear answer 7 → Play lead 1", low);
            check(c, tap(g, 1, desk, Direction.EAST), "Try again • Inversion 2/3");
            check(c, tap(g, 1, desk, Direction.WEST), "Lead 1", low);
            check(c, sneak(g, desk, Direction.EAST), "Inversion 3/3 • Stamp 1 • Hear answer 4 → Play lead 5", high);
            check(c, tap(g, 1, desk, Direction.EAST), "Inversion complete", low, high);
            check(c, tap(g, 1, desk, Direction.NORTH), "Inversion complete");
            check(c, sneak(g, desk, Direction.EAST), "Inversion 1/3", high);
            check(c, sneak(g, desk, Direction.NORTH), "Duet 1/3 • Stamp 3 • Lead 4 → answer 4", high);
            check(c, sneak(g, desk, Direction.EAST), "Try again • Duet 1/3");
            check(c, air(g, 1), "2/5 Return", low);
            c.assertTrue(ItemStack.matches(original, paper) && player.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 17,
                "Exchanging roles preserves the paper and desk tuning");
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && overlays(bystander).isEmpty()
                && particles(bystander, ParticleTypes.END_ROD).isEmpty(), "Calls, lights and cues are private");
        }
        c.succeed();
    }

    @GameTest public void inversionUsesPanelNumbersOnUnisonScoreAndIsBoundToEarnedDuet(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "InversionScope")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, Blocks.NOTE_BLOCK.defaultBlockState());
            var old = CodaScorefoldGameTests.strip().swatch().mark().score();
            var chime = new Skyprint(old.chart(), old.column(), 0, old.pitch());
            var strip = new ReelStrip(new WovenSwatch(new DriftPostmark(chime, 1), false), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var paper = new RondoFolio(score, Motion.MEET, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            reprise(g, desk, Direction.WEST, Direction.NORTH, Direction.EAST);
            finishDuet(g, desk, Direction.EAST, Direction.WEST, Direction.NORTH);
            var replies = List.of(Direction.WEST, Direction.EAST, Direction.NORTH);
            var clues = List.of("Hear answer 7 → Play lead 1", "Hear answer 4 → Play lead 5", "Hear answer 4 → Play lead 4");
            for (int i = 0; i < replies.size(); i++) {
                var call = sneak(g, desk, Direction.EAST);
                String clue = clues.get(i);
                c.assertTrue(overlays(call).stream().anyMatch(v -> v.contains(clue)), "Printed order: " + clue);
                check(c, sneak(g, spare, Direction.EAST), "Tap the top to start");
                p.setItemInHand(InteractionHand.MAIN_HAND, new RondoFolio(score, Motion.CROSS, PAIRS).paper());
                check(c, tap(g, 1, desk, replies.get(i)), "Tap the top to start");
                p.setItemInHand(InteractionHand.MAIN_HAND, paper);
                check(c, tap(g, 1, desk, replies.get((i + 1) % 3)), "Try again • Inversion");
                var reply = tap(g, 1, desk, replies.get(i));
                for (var packets : List.of(call, reply)) {
                    var sounds = notes(packets);
                    c.assertTrue(sounds.size() == 1 && sounds.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_CHIME)
                        && sounds.getFirst().getPitch() == NoteBlock.getPitchFromNote(chime.pitch().note),
                        "Same-pitch panels keep their printed instrument for all three comparisons");
                }
            }
            check(c, sneak(g, desk, Direction.WEST), "Duet cleared");
            check(c, sneak(g, desk, Direction.EAST), "Duet 1/3 • Stamp 3 • Sneak-north");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 1/3");
            check(c, sneak(g, desk, Direction.UP), "Reset • Tap the top");
            check(c, sneak(g, desk, Direction.EAST), "Round 1/3 • Tap the top");
        }
        c.succeed();
    }

    private static void finishInversion(EncoreDuetGameTests.Gallery g, BlockPos desk, Direction... replies) {
        for (Direction reply : replies) {
            sneak(g, desk, Direction.EAST);
            tap(g, 1, desk, reply);
        }
    }

    @GameTest public void curtainCallSeparatesChosenPanelsAndRemembersEachCaller(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CurtainOrder")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17));
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 0, 2, 0));
            var paper = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
            var original = paper.copy();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, original.copy());
            float low = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float high = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            p.setYRot(0);
            check(c, air(g, 1), "1/5 Cross", low, high);
            reprise(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
            finishDuet(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
            finishInversion(g, desk, Direction.NORTH, Direction.WEST, Direction.EAST);

            var call = tap(g, 1, desk, Direction.WEST);
            check(c, call, "Stamp 3 • Lead 4 calls • North: Answer 4 replies", high);
            var lights = particles(call, ParticleTypes.END_ROD);
            c.assertTrue(lights.size() == 1 && Math.abs(lights.getFirst().y - desk.getY() - 1.57) < .001,
                "A pending stamp shows just its chosen caller on the upper row");
            check(c, tap(g, 1, desk, Direction.EAST), "Lead called • North: Answer 4 replies");
            check(c, tap(g, 1, desk, Direction.WEST), "Lead called • North: Answer 4 replies");
            check(c, tap(g, 2, desk, Direction.NORTH), "Tap the top to start");
            var reply = tap(g, 1, desk, Direction.NORTH);
            check(c, reply, "Answer 4 replied • Stamp 2", high);
            c.assertValueEqual(particles(reply, ParticleTypes.END_ROD).size(), 3, "A reply joins the lower row");
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 2 • West: Lead calls");
            check(c, tap(g, 1, desk, Direction.EAST), "Stamp 2 • Answer 7 calls • North: Lead 1 replies", low);
            check(c, tap(g, 1, desk, Direction.NORTH), "Lead 1 replied • Stamp 1", low);
            check(c, tap(g, 1, desk, Direction.EAST), "Stamp 1 • Answer 4 calls • North: Lead 5 replies", high);
            var finalBeat = tap(g, 1, desk, Direction.NORTH);
            check(c, finalBeat, "Lead 5 replied • Curtain Call complete • Callers: Lead → Answer → Answer", low, high);
            var finalLights = particles(finalBeat, ParticleTypes.END_ROD);
            c.assertValueEqual(finalLights.size(), 9, "Three complete call and reply marks");
            double middle = desk.getX() + .5;
            for (int i = 0; i < 3; i++) {
                double center = middle + (i - 1) * .31;
                var callers = finalLights.stream().filter(v -> Math.abs(v.x - center) < .15 && v.y > desk.getY() + 1.54).toList();
                c.assertValueEqual(callers.size(), i == 0 ? 1 : 2, "Chosen caller remains legible on stamp " + (3 - i));
                boolean lead = i == 0;
                c.assertTrue(callers.stream().allMatch(v -> lead ? v.x > center : v.x < center), "Original role's side");
            }
            check(c, tap(g, 1, desk, Direction.NORTH), "Callers: Lead → Answer → Answer");
            check(c, tap(g, 1, desk, Direction.EAST), "Stamp 3 • Answer 4 calls", high);
            check(c, tap(g, 1, desk, Direction.NORTH), "Lead 4 replied", high);
            check(c, tap(g, 1, desk, Direction.WEST), "Stamp 2 • Lead 1 calls", low);
            check(c, tap(g, 1, desk, Direction.NORTH), "Answer 7 replied", low);
            check(c, tap(g, 1, desk, Direction.WEST), "Stamp 1 • Lead 5 calls", low, high);
            check(c, tap(g, 1, desk, Direction.NORTH), "Callers: Answer → Lead → Lead", high);
            check(c, air(g, 1), "2/5 Return", low);
            c.assertTrue(p.getMainHandItem() == paper && ItemStack.matches(original, paper)
                && p.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 17, "Reader, paper and tuning retained");
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && overlays(bystander).isEmpty() && particles(bystander, ParticleTypes.END_ROD).isEmpty(),
                "Chords, stamps and cues go only to the performer");
        }
        c.succeed();
    }

    private static void chime(GameTestHelper c, List<Packet<?>> packets, String cue, float pitch) {
        var sound = notes(packets);
        c.assertTrue(overlays(packets).stream().anyMatch(s -> s.contains(cue)), "Expected " + cue + " got " + overlays(packets));
        c.assertTrue(sound.size() == 1 && sound.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_CHIME)
            && sound.getFirst().getPitch() == pitch, "Recorded chime on " + cue);
    }

    @GameTest public void curtainCallKeepsUnisonRolesDeskAndEarlierRestarts(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CurtainScope")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, Blocks.NOTE_BLOCK.defaultBlockState());
            var old = CodaScorefoldGameTests.strip().swatch().mark().score();
            var print = new Skyprint(old.chart(), old.column(), 0, old.pitch());
            var strip = new ReelStrip(new WovenSwatch(new DriftPostmark(print, 1), false), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var paper = new RondoFolio(score, Motion.MEET, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            float pitch = NoteBlock.getPitchFromNote(print.pitch().note);
            reprise(g, desk, Direction.WEST, Direction.NORTH, Direction.EAST);
            finishDuet(g, desk, Direction.EAST, Direction.WEST, Direction.NORTH);
            finishInversion(g, desk, Direction.WEST, Direction.EAST, Direction.NORTH);

            chime(c, tap(g, 1, desk, Direction.EAST), "Stamp 3 • Answer 7 calls • North: Lead 1 replies", pitch);
            check(c, tap(g, 1, spare, Direction.NORTH), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND, new RondoFolio(score, Motion.RETURN, PAIRS).paper());
            check(c, tap(g, 1, desk, Direction.NORTH), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            check(c, tap(g, 1, desk, Direction.WEST), "Answer called");
            chime(c, tap(g, 1, desk, Direction.NORTH), "Lead 1 replied • Stamp 2", pitch);
            chime(c, tap(g, 1, desk, Direction.WEST), "Stamp 2 • Lead 5 calls", pitch);
            chime(c, sneak(g, desk, Direction.EAST), "Inversion 1/3 • Stamp 3 • Hear answer 7", pitch);
            chime(c, tap(g, 1, desk, Direction.WEST), "Answered 1/3 • Lead 1", pitch);
            finishInversion(g, desk, Direction.EAST, Direction.NORTH);
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 3 • West: Lead calls");
            chime(c, tap(g, 1, desk, Direction.WEST), "Stamp 3 • Lead 1 calls", pitch);
            chime(c, sneak(g, desk, Direction.NORTH), "Duet 1/3 • Stamp 3 • Lead 1", pitch);
            check(c, tap(g, 1, desk, Direction.NORTH), "Try again • Duet 1/3");
            chime(c, tap(g, 1, desk, Direction.EAST), "Answered 1/3 • Panel 7", pitch);
            finishDuet(g, desk, Direction.WEST, Direction.NORTH);
            finishInversion(g, desk, Direction.WEST, Direction.EAST, Direction.NORTH);
            chime(c, tap(g, 1, desk, Direction.EAST), "Stamp 3 • Answer 7 calls", pitch);
            check(c, sneak(g, desk, Direction.WEST), "Duet cleared • Reprise kept");
            check(c, tap(g, 1, desk, Direction.NORTH), "Duet 1/3 • Stamp 3 • Sneak-north");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Step 1/3 • Stamp 3");
            check(c, sneak(g, desk, Direction.UP), "Reset • Tap the top");
            check(c, tap(g, 1, desk, Direction.WEST), "Round 1/3 • Tap the top");
        }
        c.succeed();
    }

    private static void arrange(EncoreDuetGameTests.Gallery g, BlockPos desk, Direction... callers) {
        for (var face : callers) {
            tap(g, 1, desk, face);
            tap(g, 1, desk, Direction.NORTH);
        }
    }

    @GameTest public void rewindPlaysRecordedRepliesAndCallersInReverse(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RewindScore")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17));
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 0, 2, 0));
            var paper = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
            var original = paper.copy();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            p.setYRot(0);
            float low = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float high = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            check(c, air(g, 1), "1/5 Cross", low, high);
            reprise(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
            finishDuet(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
            finishInversion(g, desk, Direction.NORTH, Direction.WEST, Direction.EAST);
            arrange(g, desk, Direction.WEST, Direction.EAST, Direction.EAST);

            var roles = List.of("Lead reply", "Answer call", "Lead reply", "Answer call", "Answer reply", "Lead call");
            var panels = List.of(5, 4, 1, 7, 4, 4);
            var chords = List.of(List.of(low, high), List.of(high), List.of(low), List.of(low), List.of(high), List.of(high));
            for (int i = 0; i < 6; i++) {
                int stamp = 1 + i / 2;
                var played = tap(g, 1, desk, Direction.UP);
                check(c, played, "Curtain Rewind " + (i + 1) + "/6 • Stamp " + stamp + " • " + roles.get(i)
                    + " • Panel " + panels.get(i), chords.get(i).toArray(Float[]::new));
                var brackets = particles(played, ParticleTypes.ELECTRIC_SPARK);
                double centerX = desk.getX() + .5 + (2 - stamp) * .31 + (roles.get(i).startsWith("Lead") ? .08 : -.08);
                double centerY = desk.getY() + (i % 2 == 0 ? 1.39 : 1.57);
                c.assertTrue(brackets.size() == 2 && brackets.stream().allMatch(v -> Math.abs(v.y - centerY) < .001
                    && Math.abs(Math.abs(v.x - centerX) - .045) < .001) && (brackets.get(0).x - centerX) * (brackets.get(1).x - centerX) < 0,
                    "The two sparks bracket the played voice on its original stamp and row for beat " + (i + 1));
                c.assertValueEqual(particles(played, ParticleTypes.END_ROD).size(), 9, "All caller and reply marks remain");
                if (i == 0) {
                    check(c, air(g, 1), "2/5 Return", low);
                    check(c, tap(g, 1, desk, Direction.NORTH), "Callers: Lead → Answer → Answer");
                }
            }
            check(c, tap(g, 1, desk, Direction.UP), "Curtain Rewind 1/6 • Stamp 1 • Lead reply • Panel 5", low, high);
            check(c, tap(g, 1, desk, Direction.EAST), "Stamp 3 • Answer 4 calls", high);
            var waiting = tap(g, 1, desk, Direction.UP);
            check(c, waiting, "Soundcheck sealed");
            c.assertTrue(particles(waiting, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "New choices clear the rewind highlight");
            tap(g, 1, desk, Direction.NORTH);
            arrange(g, desk, Direction.WEST, Direction.WEST);
            check(c, tap(g, 1, desk, Direction.UP), "Curtain Rewind 1/6 • Stamp 1 • Answer reply • Panel 4", high);
            c.assertTrue(ItemStack.matches(original, paper) && p.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 17,
                "Rewind preserves the paper and the block's tuning");
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && overlays(bystander).isEmpty()
                && particles(bystander, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "Rewind stays with the performing player");
        }
        c.succeed();
    }

    @GameTest public void rewindKeepsUnisonPartsDistinctAndChecksTheActiveDesk(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RewindScope")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, Blocks.NOTE_BLOCK.defaultBlockState());
            var old = CodaScorefoldGameTests.strip().swatch().mark().score();
            var print = new Skyprint(old.chart(), old.column(), 0, old.pitch());
            var strip = new ReelStrip(new WovenSwatch(new DriftPostmark(print, 1), false), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var paper = new RondoFolio(score, Motion.MEET, PAIRS).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            float pitch = NoteBlock.getPitchFromNote(print.pitch().note);
            reprise(g, desk, Direction.WEST, Direction.NORTH, Direction.EAST);
            finishDuet(g, desk, Direction.EAST, Direction.WEST, Direction.NORTH);
            finishInversion(g, desk, Direction.WEST, Direction.EAST, Direction.NORTH);
            arrange(g, desk, Direction.WEST, Direction.WEST);
            check(c, tap(g, 1, desk, Direction.UP), "Soundcheck sealed");
            arrange(g, desk, Direction.WEST);
            chime(c, tap(g, 1, desk, Direction.UP), "Curtain Rewind 1/6 • Stamp 1 • Answer reply • Panel 4", pitch);
            check(c, tap(g, 2, desk, Direction.NORTH), "Tap the top to start");
            check(c, tap(g, 1, spare, Direction.NORTH), "Tap the top to start");
            chime(c, tap(g, 1, desk, Direction.UP), "Curtain Rewind 2/6 • Stamp 1 • Lead call • Panel 4", pitch);
            chime(c, sneak(g, desk, Direction.EAST), "Inversion 1/3", pitch);
            check(c, tap(g, 1, desk, Direction.UP), "Soundcheck sealed");
            finishInversion(g, desk, Direction.WEST, Direction.EAST, Direction.NORTH);
            arrange(g, desk, Direction.EAST, Direction.EAST, Direction.EAST);
            chime(c, tap(g, 1, desk, Direction.UP), "Curtain Rewind 1/6 • Stamp 1 • Lead reply • Panel 4", pitch);
            check(c, sneak(g, desk, Direction.UP), "Reset • Tap the top");
            check(c, tap(g, 1, desk, Direction.WEST), "Round 1/3 • Tap the top");
        }
        c.succeed();
    }

    private static ItemStack preparePlaybill(EncoreDuetGameTests.Gallery g, BlockPos desk) {
        var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
        var score = new CodaScorefold(strip, true, List.of(3, 0, 2, 0));
        var folio = new RondoFolio(score, Motion.CROSS, PAIRS).paper();
        g.players.get(1).setItemInHand(InteractionHand.MAIN_HAND, folio);
        reprise(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
        finishDuet(g, desk, Direction.NORTH, Direction.EAST, Direction.WEST);
        finishInversion(g, desk, Direction.NORTH, Direction.WEST, Direction.EAST);
        arrange(g, desk, Direction.WEST, Direction.EAST, Direction.EAST);
        return folio;
    }

    @GameTest public void playbillTransfersRecordedPanelsAndPrivateReaderToAnotherPlayer(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "BillGift")) {
            var author = g.players.get(1);
            var friend = g.players.get(2);
            var desk = author.blockPosition().above();
            author.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState().setValue(NoteBlock.NOTE, 17));
            var folio = preparePlaybill(g, desk);
            for (int i = 0; i < 7; i++) tap(g, 1, desk, Direction.UP);
            author.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.NORTH), "Rewind Playbill printed");
            var gift = author.getMainHandItem().copy();
            c.assertValueEqual(gift.getHoverName().getString(), "Rewind Playbill", "Named paper survives item copying");
            c.assertTrue(RondoFolio.read(gift) == null && CodaScorefold.read(gift) == null, "Playbill is a distinct keepsake");

            author.setItemInHand(InteractionHand.MAIN_HAND, folio);
            sneak(g, desk, Direction.UP);
            friend.setItemInHand(InteractionHand.MAIN_HAND, gift);
            var source = CodaScorefoldGameTests.strip().swatch().mark().score();
            float low = NoteBlock.getPitchFromNote(source.pitch().note);
            float high = NoteBlock.getPitchFromNote(source.chart().note);
            var roles = List.of("Lead reply", "Answer call", "Lead reply", "Answer call", "Answer reply", "Lead call");
            var panels = List.of(5, 4, 1, 7, 4, 4);
            var pitches = List.of(List.of(low, high), List.of(high), List.of(low), List.of(low), List.of(high), List.of(high));
            for (int i = 0; i < 6; i++) {
                var played = air(g, 2);
                check(c, played, "Rewind Playbill " + (i + 1) + "/6 • Stamp " + (1 + i / 2) + " • "
                    + roles.get(i) + " • Panel " + panels.get(i), pitches.get(i).toArray(Float[]::new));
                c.assertValueEqual(particles(played, ParticleTypes.END_ROD).size(), 9, "All six voice marks preserve their shapes");
                c.assertValueEqual(particles(played, ParticleTypes.ELECTRIC_SPARK).size(), 2, "Only the played mark is bracketed");
                if (i == 2) {
                    var bystander = g.drain(1);
                    c.assertTrue(notes(bystander).isEmpty() && particles(bystander, ParticleTypes.ELECTRIC_SPARK).isEmpty(),
                        "Only the holder receives the playback");
                    author.setItemInHand(InteractionHand.MAIN_HAND, gift.copy());
                    check(c, air(g, 1), "Rewind Playbill 1/6", low, high);
                }
            }
            check(c, air(g, 2), "Rewind Playbill 1/6", low, high);
            friend.setShiftKeyDown(true);
            var quiet = air(g, 2);
            check(c, quiet, "Rewound • Next 1/6 • Stamp 1 • Lead reply");
            c.assertTrue(particles(quiet, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "A rewound page highlights no played note");
            friend.setShiftKeyDown(false);
            check(c, air(g, 2), "Rewind Playbill 1/6", low, high);
            c.assertValueEqual(author.level().getBlockState(desk).getValue(NoteBlock.NOTE), 17, "Printing preserves note tuning");

            for (int bad : List.of(-1, 8)) {
                var invalid = gift.copy();
                var data = invalid.get(DataComponents.CUSTOM_DATA).copyTag();
                data.getCompoundOrEmpty("infinity_rewind_playbill_v1").putInt("answerCallers", bad);
                invalid.set(DataComponents.CUSTOM_DATA, CustomData.of(data));
                friend.setItemInHand(InteractionHand.MAIN_HAND, invalid);
                c.assertTrue(notes(air(g, 2)).isEmpty(), "Invalid caller masks cannot be played");
            }
            var invalid = gift.copy();
            var data = invalid.get(DataComponents.CUSTOM_DATA).copyTag();
            data.getCompoundOrEmpty("infinity_rewind_playbill_v1").getCompoundOrEmpty("folio").remove("refrain");
            invalid.set(DataComponents.CUSTOM_DATA, CustomData.of(data));
            friend.setItemInHand(InteractionHand.MAIN_HAND, invalid);
            c.assertTrue(notes(air(g, 2)).isEmpty(), "An invalid source folio cannot be played");
        }
        c.succeed();
    }

    @GameTest public void playbillEarnsOnePrintPerArrangementAndRetriesWithSpace(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "BillStock")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState());
            var folio = preparePlaybill(g, desk);
            for (int i = 0; i < 5; i++) tap(g, 1, desk, Direction.UP);
            var blanks = new ItemStack(Items.PAPER, 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            check(c, tap(g, 1, desk, Direction.NORTH), "Finish all six rewind beats");
            c.assertValueEqual(blanks.getCount(), 3, "No sheet spent early");
            p.setItemInHand(InteractionHand.MAIN_HAND, folio);
            tap(g, 1, desk, Direction.UP);

            var spare = desk.east();
            p.level().setBlockAndUpdate(spare, Blocks.NOTE_BLOCK.defaultBlockState());
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tap(g, 1, spare, Direction.NORTH);
            tap(g, 1, desk, Direction.UP);
            var guest = g.players.get(2);
            guest.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tap(g, 2, desk, Direction.NORTH);
            c.assertTrue(p.getMainHandItem() == blanks && guest.getMainHandItem().getComponentsPatch().isEmpty()
                && p.level().getBlockState(spare).getValue(NoteBlock.NOTE) == 1 && p.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 2,
                "Other desks, other players and the original top gesture pass through");

            var inventory = p.getInventory();
            while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.DIRT));
            check(c, tap(g, 1, desk, Direction.NORTH), "Make room");
            c.assertTrue(p.getMainHandItem() == blanks && blanks.getCount() == 3, "Failed printing preserves the blank stack");
            int free = (inventory.getSelectedSlot() + 1) % 9;
            inventory.setItem(free, ItemStack.EMPTY);
            check(c, tap(g, 1, desk, Direction.NORTH), "Rewind Playbill printed");
            c.assertValueEqual(inventory.getItem(free).getCount(), 2, "Only one sheet was inked");
            var originalBill = p.getMainHandItem().copy();
            p.setItemInHand(InteractionHand.MAIN_HAND, folio);
            for (int i = 0; i < 6; i++) tap(g, 1, desk, Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.NORTH), "Playbill already printed");
            c.assertTrue(p.getMainHandItem().getComponentsPatch().isEmpty(), "Replaying cannot duplicate an arrangement");
            p.setItemInHand(InteractionHand.MAIN_HAND, folio);
            arrange(g, desk, Direction.WEST, Direction.WEST, Direction.WEST);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.NORTH), "Finish all six rewind beats");
            p.setItemInHand(InteractionHand.MAIN_HAND, folio);
            for (int i = 0; i < 6; i++) tap(g, 1, desk, Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.NORTH), "Rewind Playbill printed");
            var differentBill = p.getMainHandItem().copy();
            tap(g, 1, desk, Direction.NORTH);
            var source = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(source.pitch().note);
            float hi = NoteBlock.getPitchFromNote(source.chart().note);
            p.setItemInHand(InteractionHand.MAIN_HAND, originalBill);
            check(c, air(g, 1), "Lead reply • Panel 5", lo, hi);
            p.setItemInHand(InteractionHand.MAIN_HAND, differentBill);
            check(c, air(g, 1), "Answer reply • Panel 4", hi);
            c.assertTrue(!ItemStack.matches(originalBill, differentBill), "Later choices produce a different printed score");
        }
        c.succeed();
    }

    @GameTest public void spotlightSoundsThePrintedCallerReplyCallerAndKeepsReaderPlace(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SpotCue")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var score = new CodaScorefold(strip, true, List.of(3, 0, 2, 0));
            var folio = new RondoFolio(score, Motion.CROSS, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER)).paper();
            var original = paper.copy();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            float lo = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float hi = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);

            check(c, air(g, 1), "Rewind Playbill 1/6 • Stamp 1 • Answer reply • Panel 4", hi);
            check(c, tap(g, 1, desk, Direction.WEST), "Tap the top to start");
            var start = tap(g, 1, desk, Direction.UP);
            check(c, start, "Stamp 1 caller • West: Lead • East: Answer");
            c.assertValueEqual(particles(start, ParticleTypes.WAX_ON).size(), 3, "Three unlit lamp bases");
            c.assertValueEqual(particles(start, ParticleTypes.ELECTRIC_SPARK).size(), 1, "Spark over the waiting lamp");
            check(c, tap(g, 1, desk, Direction.EAST), "Try again • Stamp 1 caller");
            var first = tap(g, 1, desk, Direction.WEST);
            check(c, first, "Lit 1/3 • Stamp 1 • Lead call • Panel 5", lo, hi);
            c.assertValueEqual(particles(first, ParticleTypes.FLAME).size(), 1, "The first lamp lights");
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 2 reply • West: Lead • East: Answer");
            check(c, tap(g, 1, desk, Direction.EAST), "Try again • Stamp 2 reply");
            check(c, air(g, 1), "Rewind Playbill 2/6 • Stamp 1 • Lead call • Panel 5", lo, hi);
            check(c, tap(g, 1, desk, Direction.WEST), "Lit 2/3 • Stamp 2 • Lead reply • Panel 1", lo);
            check(c, tap(g, 1, desk, Direction.WEST), "Try again • Stamp 3 caller");
            var finale = tap(g, 1, desk, Direction.EAST);
            check(c, finale, "Lit 3/3 • Stamp 3 • Answer call • Panel 4 • Spotlight complete", hi);
            c.assertValueEqual(particles(finale, ParticleTypes.FLAME).size(), 3, "All three lamps light");
            c.assertValueEqual(particles(finale, ParticleTypes.END_ROD).size(), 4, "One mark for each Lead, two for Answer");
            c.assertTrue(particles(finale, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "No waiting lamp after the last cue");
            check(c, tap(g, 1, desk, Direction.EAST), "Spotlight complete");
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && particles(bystander, ParticleTypes.FLAME).isEmpty(),
                "Only the performer receives sounds and stage lights");
            c.assertTrue(ItemStack.matches(original, paper)
                && !p.level().getBlockState(desk).getValue(LecternBlock.HAS_BOOK), "The print and lectern stay intact");
        }
        c.succeed();
    }

    @GameTest public void marqueePlaysTheStampedPanelsInEitherDirectionAndFramesOneLamp(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "MarqTurn")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 0, 2, 0)), Motion.CROSS, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            float lo = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float hi = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            check(c, air(g, 1), "Rewind Playbill 1/6", hi);

            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            var finale = tap(g, 1, desk, Direction.EAST);
            check(c, finale, "Marquee: north next, south back", hi);
            var first = tap(g, 1, desk, Direction.NORTH);
            check(c, first, "Spotlight Marquee • Stamp 1 • Lead call • Panel 5", lo, hi);
            var second = tap(g, 1, desk, Direction.NORTH);
            check(c, second, "Stamp 2 • Lead reply • Panel 1", lo);
            var third = tap(g, 1, desk, Direction.NORTH);
            check(c, third, "Stamp 3 • Answer call • Panel 4", hi);
            var panels = List.of(first, second, third);
            for (int i = 0; i < panels.size(); i++) {
                var lamps = particles(panels.get(i), ParticleTypes.FLAME);
                var frame = particles(panels.get(i), ParticleTypes.GLOW);
                c.assertValueEqual(lamps.size(), 3, "The completed row remains lit");
                c.assertValueEqual(frame.stream().distinct().count(), 4L, "Four distinct Marquee corners");
                var selected = lamps.get(i);
                c.assertTrue(frame.stream().allMatch(corner -> corner.distanceTo(selected) < .25
                    && lamps.stream().noneMatch(lamp -> corner.distanceTo(lamp) < corner.distanceTo(selected))),
                    "Only the selected lamp is framed");
            }
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 1 • Lead call • Panel 5", lo, hi);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Stamp 3 • Answer call • Panel 4", hi);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Stamp 2 • Lead reply • Panel 1", lo);
            check(c, air(g, 1), "Rewind Playbill 2/6 • Stamp 1 • Lead call", lo, hi);
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && particles(bystander, ParticleTypes.GLOW).isEmpty(),
                "The Marquee performs only for its player");
        }
        c.succeed();
    }

    @GameTest public void marqueeStartsAtTheLastStampBackwardsAndRequiresItsOwnFinishedStage(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "MarqGate")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            var stand = Blocks.LECTERN.defaultBlockState();
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, stand);
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 3, 3, 3)), Motion.MEET, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.ANSWER, Voice.ANSWER, Voice.LEAD)).paper();
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            marqueePasses(c, p, desk);
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.WEST);
            marqueePasses(c, p, desk);
            tap(g, 1, desk, Direction.WEST);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Spotlight Marquee • Stamp 3 • Lead call", pitch);
            marqueePasses(c, g.players.get(2), desk);
            marqueePasses(c, p, spare);
            p.setItemInHand(InteractionHand.MAIN_HAND,
                new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.LEAD, Voice.LEAD)).paper());
            marqueePasses(c, p, desk);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 1 • Answer call", pitch);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WRITABLE_BOOK));
            tap(g, 1, desk, Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            c.assertTrue(p.level().getBlockState(desk).getValue(LecternBlock.HAS_BOOK), "Book mounted normally");
            marqueePasses(c, p, desk);
            p.level().setBlockAndUpdate(desk, Blocks.AIR.defaultBlockState());
            p.level().setBlockAndUpdate(desk, stand);
            marqueePasses(c, p, desk);
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 1 • Answer call", pitch);
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            marqueePasses(c, p, desk);
        }
        c.succeed();
    }

    @GameTest public void medleyPinsRepeatsSilentlyAndLoopsTheSavedChordsIndependentlyOfBrowsing(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "MedleyLoop")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 0, 2, 0)), Motion.CROSS, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER)).paper();
            var original = paper.copy();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            float lo = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float hi = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            check(c, air(g, 1), "Rewind Playbill 1/6", hi);
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.EAST);
            check(c, tap(g, 1, desk, Direction.WEST), "Spotlight complete");
            tap(g, 1, desk, Direction.SOUTH);
            var first = tap(g, 1, desk, Direction.WEST);
            check(c, first, "Pinned 1/3 • Stamp 3 • Answer call • Panel 4");
            c.assertValueEqual(particles(first, ParticleTypes.WAX_OFF).size(), 3, "Three private medley slot bases");
            c.assertValueEqual(particles(first, ParticleTypes.SOUL_FIRE_FLAME).size(), 3, "Three sparks identify stamp three");
            check(c, tap(g, 1, desk, Direction.EAST), "West: pin stamp • 1/3");
            check(c, tap(g, 1, desk, Direction.WEST), "Pinned 2/3 • Stamp 3");
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 1 • Lead call", lo, hi);
            var full = tap(g, 1, desk, Direction.WEST);
            check(c, full, "Pinned 3/3 • Stamp 1 • Lead call • Panel 5");
            c.assertValueEqual(particles(full, ParticleTypes.SOUL_FIRE_FLAME).size(), 7, "Stamp 3, 3, 1 pin marks");
            c.assertTrue(particles(full, ParticleTypes.HAPPY_VILLAGER).isEmpty(), "Setlist has not played yet");
            check(c, tap(g, 1, desk, Direction.WEST), "East: play medley");
            var beat1 = tap(g, 1, desk, Direction.EAST);
            check(c, beat1, "Medley 1/3 • Stamp 3 • Answer call • Panel 4", hi);
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 2 • Lead reply", lo);
            var beat2 = tap(g, 1, desk, Direction.EAST);
            check(c, beat2, "Medley 2/3 • Stamp 3 • Answer call • Panel 4", hi);
            check(c, tap(g, 1, desk, Direction.WEST), "East: play medley");
            var beat3 = tap(g, 1, desk, Direction.EAST);
            check(c, beat3, "Medley 3/3 • Stamp 1 • Lead call • Panel 5", lo, hi);
            var bars = List.of(beat1, beat2, beat3);
            for (int i = 0; i < bars.size(); i++) {
                var markers = particles(bars.get(i), ParticleTypes.HAPPY_VILLAGER);
                c.assertValueEqual(markers, List.of(particles(full, ParticleTypes.WAX_OFF).get(i).add(0, .22, 0)),
                    "Playback highlights slot " + (i + 1));
            }
            check(c, tap(g, 1, desk, Direction.EAST), "Medley 1/3 • Stamp 3", hi);
            check(c, air(g, 1), "Rewind Playbill 2/6 • Stamp 1 • Lead call", lo, hi);
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && particles(bystander, ParticleTypes.HAPPY_VILLAGER).isEmpty()
                && particles(bystander, ParticleTypes.SOUL_FIRE_FLAME).isEmpty(), "Medley playback stays private");
            c.assertTrue(ItemStack.matches(original, paper), "The print is intact");
        }
        c.succeed();
    }

    @GameTest public void medleySetlistBelongsToTheFinishedPrintPlayerAndLectern(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "MedleyScope")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var otherDesk = desk.east(2);
            var stand = Blocks.LECTERN.defaultBlockState();
            for (var pos : List.of(desk, otherDesk)) p.level().setBlockAndUpdate(pos, stand);
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 3, 3, 3)), Motion.MEET, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.ANSWER, Voice.ANSWER, Voice.LEAD)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.SOUTH);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.WEST);
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            check(c, tap(g, 1, desk, Direction.EAST), "Medley 1/3 • Stamp 3 • Lead call", pitch);
            check(c, tap(g, 2, desk, Direction.EAST), "Tap the top to start");
            check(c, tap(g, 1, otherDesk, Direction.EAST), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND,
                new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.ANSWER, Voice.LEAD)).paper());
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            check(c, tap(g, 1, desk, Direction.EAST), "Medley 2/3 • Stamp 3 • Lead call", pitch);
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.NORTH);
            check(c, tap(g, 1, desk, Direction.EAST), "West: pin stamp • 0/3");
            check(c, tap(g, 1, desk, Direction.WEST), "Pinned 1/3 • Stamp 1 • Answer call");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WRITABLE_BOOK));
            tap(g, 1, desk, Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            var occupied = tap(g, 1, desk, Direction.WEST);
            c.assertTrue(p.level().getBlockState(desk).getValue(LecternBlock.HAS_BOOK)
                && overlays(occupied).isEmpty() && notes(occupied).isEmpty(), "Occupied lecterns keep vanilla behavior");
            p.closeContainer(); // Finish reading the mounted book before using the replacement stand.
            p.level().setBlockAndUpdate(desk, Blocks.AIR.defaultBlockState());
            p.level().setBlockAndUpdate(desk, stand);
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to start");
        }
        c.succeed();
    }

    @GameTest public void medleyEncoreRetracesPrintedSlotsAndKeepsForwardPlaybackIndependent(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "EncoreReturn")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 0, 2, 0)), Motion.CROSS, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            float lo = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float hi = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            check(c, air(g, 1), "Rewind Playbill 1/6", hi);
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.SOUTH); // Pin 3, 3, 1.
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.NORTH);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.EAST);
            encorePasses(c, p, desk);
            check(c, tap(g, 1, desk, Direction.EAST), "Sneak-top: start Encore", lo, hi);
            check(c, tap(g, 1, desk, Direction.EAST), "Medley 1/3", hi);
            var start = sneak(g, desk, Direction.UP);
            check(c, start, "Medley Encore • Find slot 3");
            c.assertValueEqual(particles(start, ParticleTypes.CRIT).size(), 2, "Requested slot is bracketed");
            var first = tap(g, 1, desk, Direction.WEST);
            check(c, first, "Encore 1/3 • Stamp 1 • Lead call", lo, hi);
            c.assertValueEqual(particles(first, ParticleTypes.ENCHANTED_HIT).size(), 1, "One correct Encore mark");
            check(c, tap(g, 1, desk, Direction.WEST), "Try another stamp • Find slot 2");
            check(c, tap(g, 1, desk, Direction.EAST), "Medley 2/3 • Stamp 3", hi);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Stamp 3 • Answer call", hi);
            check(c, tap(g, 1, desk, Direction.WEST), "Encore 2/3 • Stamp 3", hi);
            var last = tap(g, 1, desk, Direction.WEST);
            check(c, last, "Encore complete • 3/3", hi);
            c.assertValueEqual(particles(last, ParticleTypes.ENCHANTED_HIT).size(), 3, "Three reverse cues marked");
            c.assertTrue(particles(last, ParticleTypes.CRIT).isEmpty(), "No slot left to request");
            check(c, tap(g, 1, desk, Direction.WEST), "Encore complete");
            check(c, tap(g, 1, desk, Direction.EAST), "Medley 3/3 • Stamp 1", lo, hi);
            check(c, air(g, 1), "Rewind Playbill 2/6", lo, hi);
            check(c, sneak(g, desk, Direction.UP), "Find slot 3");
            check(c, tap(g, 1, desk, Direction.WEST), "Try another stamp • Find slot 3");
            var bystander = g.drain(2);
            c.assertTrue(notes(bystander).isEmpty() && particles(bystander, ParticleTypes.ENCHANTED_HIT).isEmpty()
                && particles(bystander, ParticleTypes.CRIT).isEmpty(), "Encore notes and marks stay private");
        }
        c.succeed();
    }

    @GameTest public void medleyEncoreRequiresTheSameFinishedStageAndDistinctStampEvenInUnison(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "EncoreGate")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, Blocks.LECTERN.defaultBlockState());
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 3, 3, 3)), Motion.MEET, PAIRS);
            var paper = new RewindPlaybill(folio, List.of(Voice.ANSWER, Voice.ANSWER, Voice.LEAD)).paper();
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            encorePasses(c, p, desk);
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.SOUTH);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.WEST); // Three identical stamp 3s.
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
            encorePasses(c, g.players.get(2), desk);
            encorePasses(c, p, spare);
            p.setItemInHand(InteractionHand.MAIN_HAND,
                new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.LEAD, Voice.LEAD)).paper());
            encorePasses(c, p, desk);
            p.setItemInHand(InteractionHand.MAIN_HAND, paper);
            sneak(g, desk, Direction.UP);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Stamp 2 • Lead reply", pitch);
            check(c, tap(g, 1, desk, Direction.WEST), "Try another stamp • Find slot 3");
            check(c, tap(g, 1, desk, Direction.NORTH), "Stamp 3 • Lead call", pitch);
            check(c, tap(g, 1, desk, Direction.WEST), "Encore 1/3 • Stamp 3", pitch);
            check(c, sneak(g, desk, Direction.UP), "Find slot 3");
            check(c, tap(g, 1, desk, Direction.WEST), "Encore 1/3 • Stamp 3", pitch);
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            encorePasses(c, p, desk);
        }
        c.succeed();
    }

    /** Pin stamps 3, 3, 1 and play the medley. Stop one answer short if requested. */
    private static ItemStack rosetteStage(EncoreDuetGameTests.Gallery g, BlockPos desk, boolean finish) {
        var p = g.players.get(1);
        p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
        var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
        var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 0, 2, 0)), Motion.CROSS, PAIRS);
        var bill = new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER)).paper();
        p.setItemInHand(InteractionHand.MAIN_HAND, bill);
        tap(g, 1, desk, Direction.UP);
        tap(g, 1, desk, Direction.WEST);
        tap(g, 1, desk, Direction.WEST);
        tap(g, 1, desk, Direction.EAST);
        tap(g, 1, desk, Direction.SOUTH);
        tap(g, 1, desk, Direction.WEST);
        tap(g, 1, desk, Direction.WEST);
        tap(g, 1, desk, Direction.NORTH);
        tap(g, 1, desk, Direction.WEST);
        for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
        sneak(g, desk, Direction.UP);
        tap(g, 1, desk, Direction.WEST);
        tap(g, 1, desk, Direction.SOUTH);
        tap(g, 1, desk, Direction.WEST);
        if (finish) tap(g, 1, desk, Direction.WEST);
        return bill;
    }

    @GameTest public void encoreRosetteGiftReadsThreePetalsFromThePrintAfterStageReset(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "PetalGift")) {
            var p = g.players.get(1);
            var friend = g.players.get(2);
            var desk = p.blockPosition().above();
            var bill = rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            var gift = p.getMainHandItem().copy();
            c.assertValueEqual(gift.getHoverName().getString(), "Encore Rosette", "Physical named paper");
            c.assertTrue(RewindPlaybill.read(gift) == null, "Distinct from its source playbill");
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(score.pitch().note), hi = NoteBlock.getPitchFromNote(score.chart().note);
            p.setItemInHand(InteractionHand.MAIN_HAND, bill);
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            friend.setItemInHand(InteractionHand.MAIN_HAND, gift);
            var first = air(g, 2);
            check(c, first, "Petal 1/3 • Slot 3 • Stamp 1 • Lead call • Panel 5", lo, hi);
            c.assertValueEqual(particles(first, ParticleTypes.CHERRY_LEAVES).size(), 24, "Eight points on each of three petals");
            var marks = particles(first, ParticleTypes.ELECTRIC_SPARK);
            c.assertValueEqual(marks.size(), 2, "Playing petal has a pair of sparks");
            var second = air(g, 2);
            check(c, second, "Petal 2/3 • Slot 2 • Stamp 3 • Answer call • Panel 4", hi);
            var third = air(g, 2);
            check(c, third, "Petal 3/3 • Slot 1 • Stamp 3 • Answer call • Panel 4", hi);
            c.assertTrue(!particles(second, ParticleTypes.ELECTRIC_SPARK).equals(particles(third, ParticleTypes.ELECTRIC_SPARK)),
                "The repeated stamp still occupies two distinct petals");
            check(c, air(g, 2), "Petal 1/3", lo, hi);
            friend.setShiftKeyDown(true);
            var quiet = air(g, 2);
            check(c, quiet, "Rewound • Next: slot 3");
            c.assertTrue(particles(quiet, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "Quiet flower has no playing marker");
            friend.setShiftKeyDown(false);
            check(c, air(g, 2), "Petal 1/3", lo, hi);
            c.assertTrue(particles(g.drain(1), ParticleTypes.CHERRY_LEAVES).isEmpty(), "Portable petals stay private");
            for (var field : List.of("pins", "playbill")) {
                var damaged = gift.copy();
                var root = damaged.get(DataComponents.CUSTOM_DATA).copyTag();
                var print = root.getCompoundOrEmpty("infinity_encore_rosette_v1");
                if (field.equals("pins")) print.putIntArray(field, new int[]{2, 4, 0});
                else print.getCompoundOrEmpty(field).remove("answerCallers");
                damaged.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
                friend.setItemInHand(InteractionHand.MAIN_HAND, damaged);
                var ignored = air(g, 2);
                c.assertTrue(notes(ignored).isEmpty() && particles(ignored, ParticleTypes.CHERRY_LEAVES).isEmpty(),
                    "Invalid " + field + " cannot play");
            }
        }
        c.succeed();
    }

    @GameTest public void encoreRosetteCanRetryOnceWithPlainPaperAtItsOwnFinishedLectern(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "PetalPress")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            var bill = rosetteStage(g, desk, false);
            var blanks = new ItemStack(Items.PAPER, 3);
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tap(g, 1, desk, Direction.UP);
            c.assertTrue(p.getMainHandItem() == blanks, "Two answers cannot earn a rosette");
            p.setItemInHand(InteractionHand.MAIN_HAND, bill);
            tap(g, 1, desk, Direction.WEST);
            var renamed = new ItemStack(Items.PAPER);
            renamed.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Sketch"));
            p.setItemInHand(InteractionHand.MAIN_HAND, renamed);
            tap(g, 1, desk, Direction.UP);
            c.assertTrue(p.getMainHandItem() == renamed, "Personalized paper is preserved");
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tap(g, 1, spare, Direction.UP);
            tap(g, 1, desk, Direction.SOUTH);
            var guest = g.players.get(2);
            guest.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tap(g, 2, desk, Direction.UP);
            c.assertTrue(p.getMainHandItem() == blanks && guest.getMainHandItem().getComponentsPatch().isEmpty(),
                "Other lecterns, faces and players cannot claim it");
            var inventory = p.getInventory();
            while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.DIRT));
            check(c, tap(g, 1, desk, Direction.UP), "Make room for the spare paper");
            c.assertTrue(p.getMainHandItem() == blanks && blanks.getCount() == 3, "Failed claim keeps all sheets");
            int free = (inventory.getSelectedSlot() + 1) % 9;
            inventory.setItem(free, ItemStack.EMPTY);
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            c.assertValueEqual(inventory.getItem(free).getCount(), 2, "One sheet exchanged");
            p.setItemInHand(InteractionHand.MAIN_HAND, bill);
            tap(g, 1, desk, Direction.NORTH);
            tap(g, 1, desk, Direction.EAST);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette already kept");
            c.assertTrue(p.getMainHandItem().getComponentsPatch().isEmpty(), "Browsing and replay cannot reprint");
            p.setItemInHand(InteractionHand.MAIN_HAND, bill);
            sneak(g, desk, Direction.UP);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.SOUTH);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
        }
        c.succeed();
    }

    @GameTest public void rosetteRoundPlaysBothPanelsAndClosesOnlyThreeConsecutiveArcs(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "PetalCircuit")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(score.pitch().note), hi = NoteBlock.getPitchFromNote(score.chart().note);
            check(c, air(g, 1), "Petal 1/3", lo, hi);
            g.drain(2);
            check(c, tap(g, 1, desk, Direction.UP), "Rosette Round • Petal 1");
            var first = tap(g, 1, desk, Direction.EAST);
            check(c, first, "Petals 1 → 2 • Clockwise 1/3", lo, hi);
            var second = tap(g, 1, desk, Direction.EAST);
            check(c, second, "Petals 2 → 3 • Clockwise 2/3", hi);
            c.assertTrue(!particles(first, ParticleTypes.ELECTRIC_SPARK).equals(particles(second, ParticleTypes.ELECTRIC_SPARK)),
                "Petals with an identical stamp still occupy different points on the circle");
            var reverse = tap(g, 1, desk, Direction.WEST);
            check(c, reverse, "Petals 3 → 2 • Counterclockwise 1/3 • Reversed", hi);
            c.assertTrue(particles(reverse, ParticleTypes.WAX_OFF).isEmpty(), "Reversal clears older arcs");
            var two = tap(g, 1, desk, Direction.WEST);
            check(c, two, "Petals 2 → 1 • Counterclockwise 2/3", hi, lo);
            c.assertValueEqual(particles(two, ParticleTypes.WAX_OFF).size(), 5, "One previous arc");
            var close = tap(g, 1, desk, Direction.WEST);
            check(c, close, "Petals 1 → 3 • Counterclockwise 3/3 • Wreath complete", lo, hi);
            c.assertValueEqual(particles(close, ParticleTypes.WAX_OFF).size(), 10, "Two previous arcs");
            c.assertValueEqual(particles(close, ParticleTypes.WAX_ON).size(), 5, "Joined pair has its own arc");
            c.assertValueEqual(particles(close, ParticleTypes.HAPPY_VILLAGER).size(), 12, "Full wreath with twelve leaves");
            var restart = tap(g, 1, desk, Direction.WEST);
            check(c, restart, "Petals 3 → 2 • Counterclockwise 1/3", hi);
            c.assertTrue(particles(restart, ParticleTypes.HAPPY_VILLAGER).isEmpty(), "A new lap starts on the next step");
            check(c, tap(g, 1, desk, Direction.UP), "Rosette Round • Petal 1");
            check(c, tap(g, 1, desk, Direction.WEST), "Petals 1 → 3 • Counterclockwise 1/3", lo, hi);
            check(c, air(g, 1), "Petal 2/3", hi);
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty() && particles(other, ParticleTypes.WAX_ON).isEmpty(),
                "Only the performer receives the sound, captions and arcs");
        }
        c.succeed();
    }

    @GameTest public void rosetteRoundBelongsToItsReaderSnapshotAndEmptyLectern(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RoundScope")) {
            var p = g.players.get(1);
            var other = g.players.get(2);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            var bill = RewindPlaybill.read(rosetteStage(g, desk, true));
            var original = new EncoreRosette(bill, List.of(2, 2, 0)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, original);
            other.setItemInHand(InteractionHand.MAIN_HAND, original.copy());
            check(c, tap(g, 1, desk, Direction.UP), "Rosette Round • Petal 1");
            check(c, tap(g, 2, desk, Direction.EAST), "Tap the top to start");
            check(c, tap(g, 1, spare, Direction.WEST), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND, new EncoreRosette(bill, List.of(0, 2, 2)).paper());
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to start");
            p.setItemInHand(InteractionHand.MAIN_HAND, original);
            var ignored = sneak(g, desk, Direction.EAST);
            c.assertTrue(overlays(ignored).isEmpty() && notes(ignored).isEmpty(), "Sneak-side leaves the round alone");
            ignored = tap(g, 1, desk, Direction.NORTH);
            c.assertTrue(overlays(ignored).isEmpty() && notes(ignored).isEmpty(), "North passes through");
            p.level().setBlockAndUpdate(desk, Blocks.AIR.defaultBlockState());
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to start");
            tap(g, 1, desk, Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WRITABLE_BOOK));
            tap(g, 1, desk, Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND, original);
            var occupied = tap(g, 1, desk, Direction.WEST);
            c.assertTrue(p.level().getBlockState(desk).getValue(LecternBlock.HAS_BOOK)
                && notes(occupied).isEmpty() && overlays(occupied).isEmpty(), "Occupied lectern still serves its book");
        }
        c.succeed();
    }

    @GameTest public void wreathCadenceFollowsClosedWestLapAndComparesAuditionedPitches(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "WestCadence")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(score.pitch().note), hi = NoteBlock.getPitchFromNote(score.chart().note);
            check(c, air(g, 1), "Petal 1/3", lo, hi);
            tap(g, 1, desk, Direction.UP);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.WEST);
            var locked = sneak(g, desk, Direction.UP);
            c.assertTrue(notes(locked).isEmpty() && overlays(locked).isEmpty(), "Two arcs cannot start a cadence");
            check(c, tap(g, 1, desk, Direction.WEST), "Wreath complete", lo, hi);
            g.drain(2);
            check(c, sneak(g, desk, Direction.UP), "Wreath Cadence • Edge 1/3 • Petals 3 → 2");
            check(c, tap(g, 1, desk, Direction.SOUTH), "From: unheard • To: Ember Peaks", hi);
            check(c, sneak(g, desk, Direction.WEST), "Hear both petals");
            check(c, tap(g, 1, desk, Direction.NORTH), "From: Ember Peaks • To: Ember Peaks", hi);
            check(c, tap(g, 1, desk, Direction.NORTH), "From: Ember Peaks • To: Ember Peaks", hi);
            check(c, sneak(g, desk, Direction.EAST), "Try again");
            var matched = sneak(g, desk, Direction.WEST);
            check(c, matched, "Echo • 1/3 • Edge 2/3 • Petals 2 → 1", hi);
            c.assertValueEqual(particles(matched, ParticleTypes.ENCHANTED_HIT).size(), 1, "First cadence mark");
            check(c, sneak(g, desk, Direction.WEST), "Hear both petals");
            check(c, tap(g, 1, desk, Direction.NORTH), "From: Ember Peaks • To: unheard", hi);
            check(c, tap(g, 1, desk, Direction.SOUTH), "To: Half Moon + Ember Peaks", lo, hi);
            check(c, sneak(g, desk, Direction.WEST), "Try again");
            check(c, sneak(g, desk, Direction.EAST), "Harmony • 2/3 • Edge 3/3 • Petals 1 → 3", hi, lo);
            check(c, tap(g, 1, desk, Direction.NORTH), "From: Half Moon + Ember Peaks", lo, hi);
            check(c, tap(g, 1, desk, Direction.SOUTH), "To: Ember Peaks", hi);
            var closed = sneak(g, desk, Direction.EAST);
            check(c, closed, "Harmony • 3/3 • Wreath Cadence complete", lo, hi);
            c.assertValueEqual(particles(closed, ParticleTypes.ENCHANTED_HIT).size(), 3, "Three finished marks");
            check(c, sneak(g, desk, Direction.EAST), "Wreath Cadence complete");
            check(c, air(g, 1), "Petal 2/3", hi);
            check(c, sneak(g, desk, Direction.UP), "Edge 1/3 • Petals 3 → 2");
            check(c, tap(g, 1, desk, Direction.WEST), "Counterclockwise 1/3", hi);
            var ended = tap(g, 1, desk, Direction.SOUTH);
            c.assertTrue(notes(ended).isEmpty() && overlays(ended).isEmpty(), "New lap clears the cadence");
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty() && particles(other, ParticleTypes.ENCHANTED_HIT).isEmpty(),
                "The cadence, all auditions and the three marks belong only to the performer");
        }
        c.succeed();
    }

    @GameTest public void wreathCadenceEchoUsesPitchesAcrossPanelsAtItsOwnLectern(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "EchoCadence")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            var strip = CodaScorefoldGameTests.strip();
            var fold = new CodaScorefold(strip, false, List.of(3, 3, 3, 3));
            var bill = new RewindPlaybill(new RondoFolio(fold, Motion.CROSS, PAIRS),
                List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER));
            var rosette = new EncoreRosette(bill, List.of(0, 2, 0));
            c.assertTrue(rosette.noteAtPetal(0).panel() != rosette.noteAtPetal(1).panel(), "Different saved panel indices");
            var first = rosette.paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, first);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, first.copy());
            tap(g, 1, desk, Direction.UP);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
            check(c, sneak(g, desk, Direction.UP), "Wreath Cadence • Edge 1/3 • Petals 1 → 2");
            var differentDesk = tap(g, 1, spare, Direction.NORTH);
            var differentPlayer = tap(g, 2, desk, Direction.SOUTH);
            p.setItemInHand(InteractionHand.MAIN_HAND, new EncoreRosette(bill, List.of(2, 0, 0)).paper());
            var differentRosette = tap(g, 1, desk, Direction.NORTH);
            for (var ignored : List.of(differentDesk, differentPlayer, differentRosette)) {
                c.assertTrue(overlays(ignored).isEmpty() && notes(ignored).isEmpty(), "Foreign cadence input passes through");
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, first);
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            check(c, tap(g, 1, desk, Direction.NORTH), "From: Half Moon • To: unheard", pitch);
            check(c, tap(g, 1, desk, Direction.SOUTH), "To: Half Moon", pitch);
            check(c, sneak(g, desk, Direction.EAST), "Try again");
            check(c, sneak(g, desk, Direction.WEST), "Echo • 1/3", pitch);
            check(c, tap(g, 1, desk, Direction.UP), "Rosette Round • Petal 1");
            var reset = tap(g, 1, desk, Direction.NORTH);
            c.assertTrue(notes(reset).isEmpty() && overlays(reset).isEmpty(), "Plain top clears the cadence");
        }
        c.succeed();
    }

    private static void finishTrioCadence(GameTestHelper c, EncoreDuetGameTests.Gallery g, BlockPos desk,
                                          List<Direction> answers) {
        check(c, sneak(g, desk, Direction.UP), "Wreath Cadence • Edge 1/3");
        for (var answer : answers) {
            var locked = sneak(g, desk, Direction.SOUTH);
            c.assertTrue(notes(locked).isEmpty() && overlays(locked).isEmpty(), "An unfinished cadence cannot open the trio");
            tap(g, 1, desk, Direction.NORTH);
            tap(g, 1, desk, Direction.SOUTH);
            sneak(g, desk, answer);
        }
    }

    @GameTest public void wreathTrioArrangesDirectedPartsAndLoopsOneBeatPerTap(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "WestTrio")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(sound.pitch().note), hi = NoteBlock.getPitchFromNote(sound.chart().note);
            check(c, air(g, 1), "Petal 1/3", lo, hi);
            tap(g, 1, desk, Direction.UP);
            for (var turn : List.of(Direction.EAST, Direction.EAST, Direction.WEST, Direction.WEST, Direction.WEST)) {
                tap(g, 1, desk, turn);
            }
            finishTrioCadence(c, g, desk, List.of(Direction.WEST, Direction.EAST, Direction.EAST));
            g.drain(2);
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3 • Petals 3 → 2");
            check(c, sneak(g, desk, Direction.NORTH), "0/3 chosen");
            var first = tap(g, 1, desk, Direction.NORTH);
            check(c, first, "Set • Beat 1/3 • Petals 3 → 2 • Departure: Ember Peaks", hi);
            c.assertValueEqual(particles(first, ParticleTypes.GLOW).size(), 1, "Departure lights the left note");
            c.assertValueEqual(particles(first, ParticleTypes.WAX_ON).size(), 0, "Arrival note is dark");
            check(c, sneak(g, desk, Direction.NORTH), "1/3 chosen");
            var second = tap(g, 1, desk, Direction.SOUTH);
            check(c, second, "Set • Beat 2/3 • Petals 2 → 1 • Arrival: Half Moon + Ember Peaks", lo, hi);
            var third = sneak(g, desk, Direction.EAST);
            check(c, third, "Set • Beat 3/3 • Petals 1 → 3 • Both: Half Moon + Ember Peaks", lo, hi);
            c.assertValueEqual(particles(third, ParticleTypes.GLOW).size(), 2, "Departure and Both light left notes");
            c.assertValueEqual(particles(third, ParticleTypes.WAX_ON).size(), 2, "Arrival and Both light right notes");
            check(c, tap(g, 1, desk, Direction.NORTH), "Wreath Trio ready");
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3 • Petals 3 → 2 • Departure", hi);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 2/3 • Petals 2 → 1 • Arrival", lo, hi);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 3/3 • Petals 1 → 3 • Both", lo, hi);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3 • Petals 3 → 2 • Departure", hi);
            check(c, air(g, 1), "Petal 2/3", hi);
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty()
                && particles(other, ParticleTypes.GLOW).isEmpty(), "No trio feedback leaks to another player");
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3");
            check(c, sneak(g, desk, Direction.NORTH), "0/3 chosen");
            check(c, sneak(g, desk, Direction.EAST), "Both: Ember Peaks", hi);
            check(c, sneak(g, desk, Direction.UP), "Wreath Cadence • Edge 1/3");
            check(c, tap(g, 1, desk, Direction.NORTH), "From: Ember Peaks • To: unheard", hi);
        }
        c.succeed();
    }

    @GameTest public void wreathTrioKeepsRepeatedPartsLocalToItsClosedLap(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "TrioScope")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tap(g, 1, desk, Direction.UP);
            var held = p.getMainHandItem();
            var card = EncoreRosette.read(held);
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(sound.pitch().note), hi = NoteBlock.getPitchFromNote(sound.chart().note);
            tap(g, 1, desk, Direction.UP);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
            finishTrioCadence(c, g, desk, List.of(Direction.EAST, Direction.WEST, Direction.EAST));
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3 • Petals 1 → 2");
            var spare = desk.east();
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, held.copy());
            var wrongDesk = tap(g, 1, spare, Direction.NORTH);
            var wrongPlayer = tap(g, 2, desk, Direction.NORTH);
            p.setItemInHand(InteractionHand.MAIN_HAND, new EncoreRosette(card.bill(), List.of(1, 0, 2)).paper());
            var wrongRosette = tap(g, 1, desk, Direction.NORTH);
            for (var packets : List.of(wrongDesk, wrongPlayer, wrongRosette)) {
                c.assertTrue(notes(packets).isEmpty() && overlays(packets).isEmpty(), "Foreign choices cannot arrange the trio");
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, held);
            check(c, sneak(g, desk, Direction.EAST), "Set • Beat 1/3 • Petals 1 → 2 • Both", lo, hi);
            check(c, sneak(g, desk, Direction.EAST), "Set • Beat 2/3 • Petals 2 → 3 • Both", hi);
            check(c, sneak(g, desk, Direction.EAST), "Set • Beat 3/3 • Petals 3 → 1 • Both", hi, lo);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3 • Petals 1 → 2 • Both", lo, hi);
            check(c, tap(g, 1, desk, Direction.EAST), "Clockwise 1/3", lo, hi);
            var replay = sneak(g, desk, Direction.NORTH);
            c.assertTrue(notes(replay).isEmpty() && overlays(replay).isEmpty(), "A new lap clears the trio");
        }
        c.succeed();
    }

    @GameTest public void petalCanonLayersTheRecordedTrioAndKeepsIndependentCursors(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CanonWest")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(sound.pitch().note), hi = NoteBlock.getPitchFromNote(sound.chart().note);
            check(c, air(g, 1), "Petal 1/3", lo, hi);
            tap(g, 1, desk, Direction.UP);
            for (var turn : List.of(Direction.EAST, Direction.EAST, Direction.WEST, Direction.WEST, Direction.WEST)) {
                tap(g, 1, desk, turn);
            }
            finishTrioCadence(c, g, desk, List.of(Direction.WEST, Direction.EAST, Direction.EAST));
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3 • Petals 3 → 2");
            check(c, tap(g, 1, desk, Direction.NORTH), "Departure", hi);
            check(c, sneak(g, desk, Direction.EAST), "Both", hi, lo);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Arrival", hi);
            check(c, sneak(g, desk, Direction.WEST), "replay all three");
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3", hi);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 2/3", hi, lo);
            check(c, sneak(g, desk, Direction.WEST), "replay all three");
            var unlocked = sneak(g, desk, Direction.NORTH);
            check(c, unlocked, "Sneak-west: Petal Canon", hi);
            c.assertValueEqual(particles(unlocked, ParticleTypes.END_ROD).size(), 2, "Separate Trio and Canon cursors");
            var leadRow = particles(unlocked, ParticleTypes.GLOW).stream().filter(v -> v.y > desk.getY() + 2.4).toList();
            var echoRow = particles(unlocked, ParticleTypes.WAX_ON).stream().filter(v -> v.y > desk.getY() + 2.4).toList();
            c.assertValueEqual(leadRow.size(), 3, "Three visible lead beats");
            c.assertValueEqual(echoRow.size(), 3, "Three visible echo beats");
            for (int i = 0; i < 2; i++) {
                c.assertTrue(echoRow.get(i).add(0, .10, 0).distanceTo(leadRow.get(i + 1)) < .001,
                    "Echo row enters one column after the lead");
            }
            g.drain(2);
            var firstPulse = sneak(g, desk, Direction.WEST);
            check(c, firstPulse, "Pulse 1/4 • Lead 1 • Ember Peaks • Next: 2", hi);
            c.assertTrue(particles(firstPulse, ParticleTypes.END_ROD).stream()
                .anyMatch(v -> v.add(0, .09, 0).distanceTo(echoRow.getFirst()) < .001), "Next pulse lights column two");
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3", hi);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 2/4 • Lead 2 + Echo 1 • Ember Peaks + Half Moon", hi, lo);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 2/3", hi, lo);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 3/3", hi);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 3/4 • Lead 3 + Echo 2 • Ember Peaks + Half Moon", hi, lo);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 4/4 • Echo 3 • Ember Peaks • Next: 1", hi);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 1/4 • Lead 1", hi);
            check(c, air(g, 1), "Petal 2/3", hi);
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty()
                && particles(other, ParticleTypes.END_ROD).isEmpty(), "All canon feedback stays with the performer");
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3");
            check(c, sneak(g, desk, Direction.WEST), "replay all three");
            check(c, sneak(g, desk, Direction.UP), "Wreath Cadence • Edge 1/3");
            check(c, sneak(g, desk, Direction.WEST), "Hear both petals");
        }
        c.succeed();
    }

    @GameTest public void petalCanonKeepsUnisonVoicesDistinctOnItsOwnLap(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CanonEast")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            var strip = CodaScorefoldGameTests.strip();
            var fold = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var bill = new RewindPlaybill(new RondoFolio(fold, Motion.CROSS, PAIRS),
                List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER));
            var held = new EncoreRosette(bill, List.of(0, 2, 0)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, held);
            tap(g, 1, desk, Direction.UP);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
            finishTrioCadence(c, g, desk, List.of(Direction.WEST, Direction.WEST, Direction.WEST));
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3 • Petals 1 → 2");
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.EAST);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.NORTH);
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 1/4 • Lead 1", pitch);
            var wrongDesk = sneak(g, spare, Direction.WEST);
            p.setItemInHand(InteractionHand.MAIN_HAND, new EncoreRosette(bill, List.of(2, 0, 0)).paper());
            var wrongRosette = sneak(g, desk, Direction.WEST);
            for (var foreign : List.of(wrongDesk, wrongRosette)) {
                c.assertTrue(notes(foreign).isEmpty() && overlays(foreign).stream().noneMatch(s -> s.contains("Petal Canon")),
                    "Foreign inputs cannot play or advance the canon");
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, held);
            check(c, sneak(g, desk, Direction.WEST), "Lead 2 + Echo 1 • Half Moon • Next: 3", pitch);
            check(c, sneak(g, desk, Direction.WEST), "Lead 3 + Echo 2 • Half Moon • Next: 4", pitch);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 4/4 • Echo 3", pitch);
            check(c, tap(g, 1, desk, Direction.EAST), "Clockwise 1/3", pitch);
            var cleared = sneak(g, desk, Direction.WEST);
            c.assertTrue(notes(cleared).isEmpty() && overlays(cleared).stream().noneMatch(s -> s.contains("Petal Canon")),
                "A new lap clears the canon");
        }
        c.succeed();
    }

    @GameTest public void canonCutoffRecordsRestsAndReplaysTheChosenVoices(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CutoffWest")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            rosetteStage(g, desk, true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            check(c, tap(g, 1, desk, Direction.UP), "Encore Rosette pressed");
            tap(g, 1, desk, Direction.UP);
            for (var turn : List.of(Direction.EAST, Direction.EAST, Direction.WEST, Direction.WEST, Direction.WEST)) {
                tap(g, 1, desk, turn);
            }
            finishTrioCadence(c, g, desk, List.of(Direction.WEST, Direction.EAST, Direction.EAST));
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3 • Petals 3 → 2");
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lo = NoteBlock.getPitchFromNote(sound.pitch().note), hi = NoteBlock.getPitchFromNote(sound.chart().note);
            check(c, tap(g, 1, desk, Direction.NORTH), "Departure", hi);
            check(c, sneak(g, desk, Direction.EAST), "Both", hi, lo);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Arrival", hi);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.NORTH);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.WEST);
            check(c, sneak(g, desk, Direction.EAST), "Play all four Petal Canon pulses");
            check(c, sneak(g, desk, Direction.WEST), "Sneak-east: Canon Cutoff", hi);
            check(c, sneak(g, desk, Direction.EAST), "Canon Cutoff • Pulse 1/4");
            g.drain(2);
            var first = tap(g, 1, desk, Direction.SOUTH);
            check(c, first, "Kept • Pulse 1/4 • Echo rest");
            check(c, sneak(g, desk, Direction.EAST), "Choose pulse 2/4");
            check(c, sneak(g, desk, Direction.WEST), "Pulse 1/4 • Lead 1", hi);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3", hi);
            check(c, tap(g, 1, desk, Direction.NORTH), "Kept • Pulse 2/4 • Lead beat 2", hi, lo);
            check(c, tap(g, 1, desk, Direction.NORTH), "Kept • Pulse 3/4 • Lead beat 3", hi);
            var score = tap(g, 1, desk, Direction.NORTH);
            check(c, score, "Kept • Pulse 4/4 • Lead rest");
            var rests = particles(score, ParticleTypes.WAX_OFF).stream().filter(v -> v.y > desk.getY() + 2.8).toList();
            c.assertValueEqual(rests.size(), 4, "Two silver dashes mark the first and final rests");
            c.assertTrue(Math.abs(rests.get(0).distanceTo(rests.get(1)) - .07) < .001
                && Math.abs(rests.get(2).distanceTo(rests.get(3)) - .07) < .001
                && rests.get(2).y > rests.get(0).y, "High lead rest and low echo rest have separate lanes");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Sneak-east: replay");
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 1/4 • Echo rest");
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 2/4 • Lead beat 2", hi, lo);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 2/4 • Lead 2 + Echo 1", hi, lo);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 2/3", hi, lo);
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 3/4 • Lead beat 3", hi);
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 4/4 • Lead rest");
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 1/4 • Echo rest");
            check(c, air(g, 1), "Petal 1/3", lo, hi);
            var other = g.drain(2);
            c.assertTrue(notes(other).isEmpty() && overlays(other).isEmpty()
                && particles(other, ParticleTypes.WAX_OFF).isEmpty(), "The cut score stays private");
            check(c, tap(g, 1, desk, Direction.NORTH), "Canon Cutoff • Pulse 1/4");
            check(c, tap(g, 1, desk, Direction.NORTH), "Kept • Pulse 1/4 • Lead beat 1", hi);
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3");
            check(c, sneak(g, desk, Direction.EAST), "Set • Beat 1/3", hi);
        }
        c.succeed();
    }

    @GameTest public void canonCutoffKeepsUnisonBeatIdentityAndLecternScope(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CutoffEast")) {
            var p = g.players.get(1);
            var desk = p.blockPosition().above();
            var spare = desk.east();
            p.level().setBlockAndUpdate(desk, Blocks.LECTERN.defaultBlockState());
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            var strip = CodaScorefoldGameTests.strip();
            var fold = new CodaScorefold(strip, true, List.of(3, 3, 3, 3));
            var bill = new RewindPlaybill(new RondoFolio(fold, Motion.CROSS, PAIRS),
                List.of(Voice.LEAD, Voice.ANSWER, Voice.ANSWER));
            var held = new EncoreRosette(bill, List.of(0, 2, 0)).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND, held);
            tap(g, 1, desk, Direction.UP);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
            finishTrioCadence(c, g, desk, List.of(Direction.WEST, Direction.WEST, Direction.WEST));
            sneak(g, desk, Direction.SOUTH);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.EAST);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.NORTH);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.WEST);
            sneak(g, desk, Direction.EAST);
            float pitch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            check(c, tap(g, 1, desk, Direction.NORTH), "Kept • Pulse 1/4 • Lead beat 1", pitch);
            var wrongDesk = tap(g, 1, spare, Direction.SOUTH);
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, held.copy());
            var wrongPlayer = tap(g, 2, desk, Direction.SOUTH);
            p.setItemInHand(InteractionHand.MAIN_HAND, new EncoreRosette(bill, List.of(2, 0, 0)).paper());
            var wrongRosette = tap(g, 1, desk, Direction.SOUTH);
            for (var packets : List.of(wrongDesk, wrongPlayer, wrongRosette)) {
                c.assertTrue(notes(packets).isEmpty() && overlays(packets).stream().noneMatch(s -> s.contains("Canon Cutoff")),
                    "Another score, lectern or player cannot edit the cutoff");
            }
            p.setItemInHand(InteractionHand.MAIN_HAND, held);
            for (int beat = 1; beat <= 3; beat++) {
                check(c, tap(g, 1, desk, Direction.SOUTH), "Echo beat " + beat, pitch);
            }
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 1/4 • Lead beat 1", pitch);
            for (int beat = 1; beat <= 3; beat++) {
                check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse " + (beat + 1) + "/4 • Echo beat " + beat, pitch);
            }
            check(c, tap(g, 1, desk, Direction.WEST), "Counterclockwise 1/3", pitch);
            var cleared = sneak(g, desk, Direction.EAST);
            c.assertTrue(notes(cleared).isEmpty() && overlays(cleared).stream().noneMatch(s -> s.contains("Canon Cutoff")),
                "Stepping into a new lap clears the edit");
        }
        c.succeed();
    }

    private static BlockPos arrangeCutoff(EncoreDuetGameTests.Gallery g, GameTestHelper c, Direction... choices) {
        var p = g.players.get(1);
        var desk = p.blockPosition().above();
        rosetteStage(g, desk, true);
        p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
        tap(g, 1, desk, Direction.UP);
        tap(g, 1, desk, Direction.UP);
        for (var turn : List.of(Direction.EAST, Direction.EAST, Direction.WEST, Direction.WEST, Direction.WEST)) {
            tap(g, 1, desk, turn);
        }
        finishTrioCadence(c, g, desk, List.of(Direction.WEST, Direction.EAST, Direction.EAST));
        sneak(g, desk, Direction.SOUTH);
        tap(g, 1, desk, Direction.NORTH);
        sneak(g, desk, Direction.EAST);
        tap(g, 1, desk, Direction.SOUTH);
        for (int i = 0; i < 3; i++) sneak(g, desk, Direction.NORTH);
        for (int i = 0; i < 4; i++) sneak(g, desk, Direction.WEST);
        sneak(g, desk, Direction.EAST);
        for (var choice : choices) tap(g, 1, desk, choice);
        return desk;
    }

    @GameTest public void cutoffFlipRequiresReplayAndKeepsRestsAndCursors(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "FlipRests")) {
            var desk = arrangeCutoff(g, c, Direction.NORTH, Direction.NORTH, Direction.SOUTH, Direction.SOUTH);
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lead = NoteBlock.getPitchFromNote(sound.chart().note);
            float answer = NoteBlock.getPitchFromNote(sound.pitch().note);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.EAST);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Sneak-east: replay");
            check(c, sneak(g, desk, Direction.EAST), "South: Cutoff Flip", lead);
            g.drain(2);
            var rest = tap(g, 1, desk, Direction.SOUTH);
            check(c, rest, "Cutoff Flip • Pulse 1/4 • Kept Lead • Echo rest");
            var dashes = particles(rest, ParticleTypes.WAX_OFF).stream().filter(v -> v.y > desk.getY() + 3).toList();
            c.assertValueEqual(dashes.size(), 4, "Two silver dashes at each flipped rest");
            c.assertTrue(Math.abs(dashes.get(0).distanceTo(dashes.get(1)) - .07) < .001
                && Math.abs(dashes.get(2).distanceTo(dashes.get(3)) - .07) < .001
                && dashes.get(0).y < dashes.get(2).y, "The echo rest is lower than the lead rest");
            var cue = particles(rest, ParticleTypes.END_ROD).stream().filter(v -> v.y > desk.getY() + 3).toList();
            c.assertValueEqual(cue.size(), 1, "One active Flip cue");
            var lights = particles(rest, ParticleTypes.GLOW).stream().filter(v -> v.y > desk.getY() + 3).toList();
            var gold = particles(rest, ParticleTypes.WAX_ON).stream().filter(v -> v.y > desk.getY() + 3).toList();
            c.assertTrue(lights.size() == 1 && gold.size() == 1 && lights.get(0).y > gold.get(0).y,
                "Four comparison columns show two sounding voices and two rests");
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 1/4 • Lead beat 1", lead);
            check(c, sneak(g, desk, Direction.WEST), "Pulse 1/4 • Lead 1", lead);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3", lead);
            check(c, air(g, 1), "Petal 1/3", answer, lead);
            var second = tap(g, 1, desk, Direction.SOUTH);
            check(c, second, "Pulse 2/4 • Kept Lead • Echo beat 1 • " + sound.chart().label, lead);
            var moved = particles(second, ParticleTypes.END_ROD).stream().filter(v -> v.y > desk.getY() + 3).findFirst().orElseThrow();
            c.assertTrue(Math.abs(cue.get(0).distanceTo(moved) - .24) < .001, "Flip cue advances one column");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 3/4 • Kept Echo • Lead beat 3", lead);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 4/4 • Kept Echo • Lead rest");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 1/4 • Kept Lead • Echo rest");
            var friend = g.drain(2);
            c.assertTrue(notes(friend).isEmpty() && overlays(friend).isEmpty() && particles(friend, ParticleTypes.END_ROD).isEmpty(),
                "Only the performer receives the B-side");
        }
        c.succeed();
    }

    @GameTest public void cutoffFlipPlaysOppositeChordsAndClearsWithItsTake(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "FlipChords")) {
            var desk = arrangeCutoff(g, c, Direction.SOUTH, Direction.SOUTH, Direction.NORTH, Direction.NORTH);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float lead = NoteBlock.getPitchFromNote(sound.chart().note);
            float answer = NoteBlock.getPitchFromNote(sound.pitch().note);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 1/4 • Kept Echo • Lead beat 1", lead);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 2/4 • Kept Echo • Lead beat 2", lead, answer);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 3/4 • Kept Lead • Echo beat 2", lead, answer);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 4/4 • Kept Lead • Echo beat 3", lead);
            var spare = desk.east();
            var player = g.players.get(1);
            player.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            var wrong = tap(g, 1, spare, Direction.SOUTH);
            c.assertTrue(notes(wrong).isEmpty() && overlays(wrong).stream().noneMatch(s -> s.contains("Cutoff Flip")),
                "A second lectern cannot play the flip");
            check(c, tap(g, 1, desk, Direction.NORTH), "Canon Cutoff • Pulse 1/4");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Kept • Pulse 1/4 • Echo rest");
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.SOUTH);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Sneak-east: replay");
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Pulse 1/4 • Kept Echo • Lead beat 1", lead);
            check(c, sneak(g, desk, Direction.SOUTH), "Wreath Trio • Beat 1/3");
            check(c, tap(g, 1, desk, Direction.SOUTH), "Set • Beat 1/3 •", lead);
        }
        c.succeed();
    }

    private static void holdStick(EncoreDuetGameTests.Gallery g, int who) {
        g.players.get(who).setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK));
    }

    private static void noWeave(GameTestHelper c, List<Packet<?>> packets) {
        c.assertTrue(notes(packets).isEmpty() && overlays(packets).stream().noneMatch(s -> s.contains("Flip Weave"))
            && particles(packets, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "No private weave sound, text, or notch");
    }

    @GameTest public void flipWeaveSwitchesStrandsAtSharedPulseAndKeepsScoreCursors(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "WeaveSong")) {
            var desk = arrangeCutoff(g, c, Direction.SOUTH, Direction.NORTH, Direction.NORTH, Direction.SOUTH);
            var p = g.players.get(1);
            var rosette = p.getMainHandItem();
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.SOUTH);
            holdStick(g, 1);
            noWeave(c, tap(g, 1, desk, Direction.WEST));
            p.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Plain stick: west/east");
            holdStick(g, 1);
            g.drain(2);
            var first = tap(g, 1, desk, Direction.WEST);
            check(c, first, "Flip Weave • West • Pulse 1/4 • Kept • Echo rest");
            var west = particles(first, ParticleTypes.GLOW).stream().filter(v -> v.y > desk.getY() + 3.5).toList();
            var east = particles(first, ParticleTypes.WAX_ON).stream().filter(v -> v.y > desk.getY() + 3.5).toList();
            c.assertTrue(west.size() == 10 && east.size() == 10, "Both four-pulse strands include two connecting sparks per crossing");
            c.assertTrue(west.get(0).y > east.get(0).y && west.get(3).y < east.get(3).y
                && west.get(6).y > east.get(6).y && west.get(9).y < east.get(9).y, "The strands cross between every pulse");
            var mark = particles(first, ParticleTypes.ELECTRIC_SPARK);
            c.assertTrue(mark.size() == 1 && mark.getFirst().distanceTo(west.getFirst()) < .001, "A notch identifies the strand and pulse just played");
            var notch = particles(first, ParticleTypes.END_ROD);
            c.assertTrue(notch.size() == 1 && notch.getFirst().y < west.get(3).y,
                "The next-pulse notch sits below pulse two");
            var second = tap(g, 1, desk, Direction.EAST);
            check(c, second, "East • Pulse 2/4 • Kept • Lead beat 2 • "
                + sound.chart().label + " + " + sound.pitch().label, hi, lo);
            c.assertTrue(Math.abs(notch.getFirst().distanceTo(particles(second, ParticleTypes.END_ROD).getFirst()) - .30) < .001,
                "The notch advances exactly one column when switching strands");
            check(c, tap(g, 1, desk, Direction.EAST), "East • Pulse 3/4 • Flip • Echo beat 2", hi, lo);
            check(c, tap(g, 1, desk, Direction.EAST), "East • Pulse 4/4 • Kept • Echo beat 3", hi);
            var wrap = tap(g, 1, desk, Direction.EAST);
            check(c, wrap, "East • Pulse 1/4 • Flip • Lead beat 1", hi);
            c.assertTrue(particles(wrap, ParticleTypes.ELECTRIC_SPARK).getFirst().distanceTo(east.getFirst()) < .001,
                "Changing sides selects the other strand at the same pulse position");
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 2/4 • Flip • Echo beat 1", hi);
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 3/4 • Kept • Lead beat 3", hi);
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 4/4 • Flip • Lead rest");
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 1/4 • Kept • Echo rest");
            p.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Cutoff Flip • Pulse 1/4 • Kept Echo • Lead beat 1", hi);
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 1/4 • Echo rest");
            check(c, sneak(g, desk, Direction.WEST), "Pulse 1/4 • Lead 1", hi);
            check(c, sneak(g, desk, Direction.NORTH), "Playing • Beat 1/3", hi);
            check(c, air(g, 1), "Petal 1/3", lo, hi);
            holdStick(g, 1);
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 2/4 • Flip • Echo beat 1", hi);
            noWeave(c, g.drain(2));
            p.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.WEST), "Counterclockwise 1/3", hi);
            holdStick(g, 1);
            noWeave(c, tap(g, 1, desk, Direction.WEST));
        }
        c.succeed();
    }

    @GameTest public void flipWeaveScopesBatonAndClearsOnFreshTake(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "WeaveScope")) {
            var desk = arrangeCutoff(g, c, Direction.NORTH, Direction.SOUTH, Direction.NORTH, Direction.SOUTH);
            var p = g.players.get(1);
            var rosette = p.getMainHandItem();
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.SOUTH);
            holdStick(g, 2);
            noWeave(c, tap(g, 2, desk, Direction.WEST));
            var named = new ItemStack(Items.STICK);
            named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Other baton"));
            p.setItemInHand(InteractionHand.MAIN_HAND, named);
            noWeave(c, tap(g, 1, desk, Direction.EAST));
            holdStick(g, 1);
            var spare = desk.east();
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            noWeave(c, tap(g, 1, spare, Direction.WEST));
            noWeave(c, sneak(g, desk, Direction.EAST));
            noWeave(c, tap(g, 1, desk, Direction.NORTH));
            var stand = p.level().getBlockState(desk);
            p.level().setBlockAndUpdate(desk, stand.setValue(LecternBlock.HAS_BOOK, true));
            noWeave(c, tap(g, 1, desk, Direction.WEST));
            p.closeContainer();
            p.level().setBlockAndUpdate(desk, stand);
            check(c, tap(g, 1, desk, Direction.EAST), "East • Pulse 1/4 • Flip • Echo rest");
            p.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.NORTH), "Canon Cutoff • Pulse 1/4");
            holdStick(g, 1);
            noWeave(c, tap(g, 1, desk, Direction.WEST));
            p.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.NORTH);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.SOUTH);
            holdStick(g, 1);
            check(c, tap(g, 1, desk, Direction.EAST), "East • Pulse 1/4 • Flip • Echo rest");
            p.level().setBlockAndUpdate(desk, Blocks.AIR.defaultBlockState());
            p.level().setBlockAndUpdate(desk, stand);
            noWeave(c, tap(g, 1, desk, Direction.EAST));
        }
        c.succeed();
    }

    private static BlockPos openShuttleWeave(EncoreDuetGameTests.Gallery g, GameTestHelper c) {
        var desk = arrangeCutoff(g, c, Direction.SOUTH, Direction.NORTH, Direction.NORTH, Direction.SOUTH);
        for (int i = 0; i < 4; i++) sneak(g, desk, Direction.EAST);
        for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.SOUTH);
        return desk;
    }

    private static void noReturn(GameTestHelper c, List<Packet<?>> packets) {
        c.assertTrue(notes(packets).isEmpty() && overlays(packets).stream().noneMatch(s -> s.contains("Shuttle Return"))
            && particles(packets, ParticleTypes.ENCHANTED_HIT).isEmpty(), "No private return, note, or highlight");
    }

    @GameTest public void shuttleReturnPlaysMixedLanesBackwardsThroughRests(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "ShuttleMix")) {
            var desk = openShuttleWeave(g, c);
            var player = g.players.get(1);
            var rosette = player.getMainHandItem();
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            holdStick(g, 1);
            tap(g, 1, desk, Direction.WEST);
            tap(g, 1, desk, Direction.EAST);
            tap(g, 1, desk, Direction.EAST);
            noReturn(c, tap(g, 1, desk, Direction.UP));
            check(c, tap(g, 1, desk, Direction.WEST), "Top: Shuttle Return");
            g.drain(2);
            var first = tap(g, 1, desk, Direction.UP);
            check(c, first, "Return 1/4 • Source 4/4 • West • Flip • Lead rest • Next: 2/4");
            var west = particles(first, ParticleTypes.GLOW);
            var east = particles(first, ParticleTypes.WAX_ON);
            var mark = particles(first, ParticleTypes.ENCHANTED_HIT);
            var cursor = particles(first, ParticleTypes.END_ROD);
            c.assertTrue(west.size() == 2 && east.size() == 2 && mark.size() == 1 && cursor.size() == 1,
                "Four saved lane beads, one played bead and one next marker");
            c.assertTrue(mark.getFirst().distanceTo(west.getFirst()) < .001 && west.getFirst().y > east.getFirst().y,
                "Source four is on the upper west lane and visibly marked even when silent");
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 1/4 • Kept • Echo rest");
            var second = tap(g, 1, desk, Direction.UP);
            check(c, second, "Return 2/4 • Source 3/4 • East • Flip • Echo beat 2 • "
                + sound.chart().label + " + " + sound.pitch().label, hi, lo);
            c.assertTrue(particles(second, ParticleTypes.ENCHANTED_HIT).getFirst().distanceTo(east.getFirst()) < .001,
                "Second bead retains the east lane of the last complete lap");
            check(c, tap(g, 1, desk, Direction.UP), "Return 3/4 • Source 2/4 • East • Kept • Lead beat 2", hi, lo);
            check(c, tap(g, 1, desk, Direction.UP), "Return 4/4 • Source 1/4 • West • Kept • Echo rest • Next: 1/4");
            check(c, tap(g, 1, desk, Direction.UP), "Return 1/4 • Source 4/4 • West • Flip • Lead rest");
            player.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.SOUTH), "Cutoff Flip • Pulse 1/4 • Kept Echo • Lead beat 1", hi);
            check(c, sneak(g, desk, Direction.EAST), "Replayed • Pulse 1/4 • Echo rest");
            holdStick(g, 1);
            check(c, tap(g, 1, desk, Direction.UP), "Return 2/4 • Source 3/4 • East • Flip • Echo beat 2", hi, lo);
            noReturn(c, g.drain(2));
        }
        c.succeed();
    }

    @GameTest public void shuttleReturnReplacesOnlyFinishedPhrasesAndGuardsItsLectern(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "ShuttleSave")) {
            var desk = openShuttleWeave(g, c);
            var player = g.players.get(1);
            var rosette = player.getMainHandItem();
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            holdStick(g, 1);
            for (var strand : List.of(Direction.WEST, Direction.EAST, Direction.EAST, Direction.WEST)) tap(g, 1, desk, strand);
            check(c, tap(g, 1, desk, Direction.UP), "Return 1/4 • Source 4/4 • West • Flip • Lead rest");
            for (var strand : List.of(Direction.EAST, Direction.WEST, Direction.WEST)) tap(g, 1, desk, strand);
            var spare = desk.east();
            player.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            noReturn(c, tap(g, 1, spare, Direction.UP));
            noReturn(c, sneak(g, desk, Direction.UP));
            holdStick(g, 2);
            noReturn(c, tap(g, 2, desk, Direction.UP));
            var named = new ItemStack(Items.STICK);
            named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Other shuttle"));
            player.setItemInHand(InteractionHand.MAIN_HAND, named);
            noReturn(c, tap(g, 1, desk, Direction.UP));
            holdStick(g, 1);
            check(c, tap(g, 1, desk, Direction.UP), "Return 2/4 • Source 3/4 • East • Flip • Echo beat 2", hi, lo);
            check(c, tap(g, 1, desk, Direction.EAST), "East • Pulse 4/4 • Kept • Echo beat 3", hi);
            check(c, tap(g, 1, desk, Direction.UP), "Return 1/4 • Source 4/4 • East • Kept • Echo beat 3", hi);
            check(c, tap(g, 1, desk, Direction.UP), "Return 2/4 • Source 3/4 • West • Kept • Lead beat 3", hi);
            check(c, tap(g, 1, desk, Direction.UP), "Return 3/4 • Source 2/4 • West • Flip • Echo beat 1", hi);
            check(c, tap(g, 1, desk, Direction.UP), "Return 4/4 • Source 1/4 • East • Flip • Lead beat 1", hi);
            player.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.NORTH), "Canon Cutoff • Pulse 1/4");
            holdStick(g, 1);
            noReturn(c, tap(g, 1, desk, Direction.UP));
        }
        c.succeed();
    }

    private static void noSample(GameTestHelper c, List<Packet<?>> packets) {
        c.assertTrue(notes(packets).isEmpty() && overlays(packets).stream().noneMatch(s -> s.contains("Shuttle Sampler"))
            && particles(packets, ParticleTypes.ENCHANTED_HIT).isEmpty(), "No sampler sound, caption, or flash");
    }

    @GameTest public void shuttleSamplerDrawsFromEitherEndAndRearmsOnTheFourthPick(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SamplePool")) {
            var desk = openShuttleWeave(g, c);
            holdStick(g, 1);
            for (var strand : List.of(Direction.WEST, Direction.EAST, Direction.EAST, Direction.WEST)) tap(g, 1, desk, strand);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.UP);
            noSample(c, tap(g, 1, desk, Direction.NORTH));
            check(c, tap(g, 1, desk, Direction.UP), "North/south: Shuttle Sampler");
            g.drain(2);
            var first = tap(g, 1, desk, Direction.NORTH);
            check(c, first, "Shuttle Sampler • North • Source 1/4 • West • Kept • Echo rest • Next: north 2, south 4");
            var available = particles(first, ParticleTypes.GLOW);
            var spent = particles(first, ParticleTypes.WAX_OFF);
            var low = particles(first, ParticleTypes.WAX_ON);
            var high = particles(first, ParticleTypes.ELECTRIC_SPARK);
            c.assertTrue(available.size() == 3 && spent.size() == 1 && low.size() == 1 && high.size() == 1,
                "Three available sources, one spent source, and both next endpoints");
            c.assertTrue(Math.abs(available.getFirst().distanceTo(low.getFirst()) - .12) < .001
                && Math.abs(available.getLast().distanceTo(high.getFirst()) - .12) < .001
                && low.getFirst().y < available.getFirst().y && high.getFirst().y > available.getLast().y,
                "North pin sits below the lowest source and south pin above the highest");
            c.assertTrue(particles(first, ParticleTypes.ENCHANTED_HIT).getFirst().distanceTo(spent.getFirst()) < .001,
                "A silent source still flashes and leaves the pool");
            check(c, tap(g, 1, desk, Direction.UP), "Return 1/4 • Source 4/4 • West • Flip • Lead rest");
            check(c, tap(g, 1, desk, Direction.SOUTH), "South • Source 4/4 • West • Flip • Lead rest • Next: north 2, south 3");
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            String chord = sound.chart().label + " + " + sound.pitch().label;
            var third = tap(g, 1, desk, Direction.SOUTH);
            check(c, third, "South • Source 3/4 • East • Flip • Echo beat 2 • " + chord + " • Next: north 2, south 2", hi, lo);
            var remaining = particles(third, ParticleTypes.GLOW);
            c.assertValueEqual(remaining.size(), 1, "Both endpoints now share one available source");
            var bead = remaining.getFirst();
            var northPin = particles(third, ParticleTypes.WAX_ON);
            var southPin = particles(third, ParticleTypes.ELECTRIC_SPARK);
            c.assertValueEqual(northPin.size(), 1, "One north pin remains on the singleton");
            c.assertValueEqual(southPin.size(), 1, "One south pin remains on the singleton");
            c.assertTrue(northPin.getFirst().distanceTo(bead.add(0, -.12, 0)) < .001, "North pin directly below the lone bead");
            c.assertTrue(southPin.getFirst().distanceTo(bead.add(0, .12, 0)) < .001, "South pin directly above the lone bead");
            var fourth = tap(g, 1, desk, Direction.NORTH);
            check(c, fourth, "North • Source 2/4 • East • Kept • Lead beat 2 • " + chord + " • Next: north 1, south 4", hi, lo);
            c.assertTrue(particles(fourth, ParticleTypes.GLOW).size() == 4 && particles(fourth, ParticleTypes.WAX_OFF).isEmpty(),
                "A completed pool rearms all four sources");
            check(c, tap(g, 1, desk, Direction.SOUTH), "South • Source 4/4 • West • Flip • Lead rest");
            noSample(c, g.drain(2));
        }
        c.succeed();
    }

    @GameTest public void shuttleSamplerSurvivesPartialWeavesAndReearnsEachSnapshot(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SampleSave")) {
            var desk = openShuttleWeave(g, c);
            var p = g.players.get(1);
            var rosette = p.getMainHandItem();
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            holdStick(g, 1);
            for (var strand : List.of(Direction.WEST, Direction.EAST, Direction.EAST, Direction.WEST)) tap(g, 1, desk, strand);
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.UP);
            check(c, tap(g, 1, desk, Direction.SOUTH), "South • Source 4/4 • West • Flip • Lead rest");
            for (var strand : List.of(Direction.EAST, Direction.WEST, Direction.WEST)) tap(g, 1, desk, strand);
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.UP);
            var spare = desk.east();
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            noSample(c, tap(g, 1, spare, Direction.SOUTH));
            noSample(c, sneak(g, desk, Direction.NORTH));
            holdStick(g, 2);
            noSample(c, tap(g, 2, desk, Direction.SOUTH));
            var custom = new ItemStack(Items.STICK);
            custom.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Different sampler"));
            p.setItemInHand(InteractionHand.MAIN_HAND, custom);
            noSample(c, tap(g, 1, desk, Direction.NORTH));
            holdStick(g, 1);
            check(c, tap(g, 1, desk, Direction.SOUTH), "South • Source 3/4 • East • Flip • Echo beat 2", hi, lo);
            check(c, tap(g, 1, desk, Direction.EAST), "East • Pulse 4/4 • Kept • Echo beat 3", hi);
            noSample(c, tap(g, 1, desk, Direction.SOUTH));
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.UP);
            noSample(c, tap(g, 1, desk, Direction.NORTH));
            check(c, tap(g, 1, desk, Direction.UP), "Return 4/4 • Source 1/4 • East • Flip • Lead beat 1", hi);
            check(c, tap(g, 1, desk, Direction.NORTH), "North • Source 1/4 • East • Flip • Lead beat 1", hi);
            check(c, tap(g, 1, desk, Direction.SOUTH), "South • Source 4/4 • East • Kept • Echo beat 3", hi);
            p.setItemInHand(InteractionHand.MAIN_HAND, rosette);
            check(c, tap(g, 1, desk, Direction.NORTH), "Canon Cutoff • Pulse 1/4");
            holdStick(g, 1);
            noSample(c, tap(g, 1, desk, Direction.SOUTH));
        }
        c.succeed();
    }

    private static void openSampler(EncoreDuetGameTests.Gallery g, BlockPos desk) {
        holdStick(g, 1);
        for (var side : List.of(Direction.WEST, Direction.EAST, Direction.EAST, Direction.WEST)) tap(g, 1, desk, side);
        for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.UP);
    }

    private static void noRibbon(GameTestHelper c, List<Packet<?>> packets) {
        c.assertTrue(notes(packets).isEmpty() && overlays(packets).stream().noneMatch(s -> s.contains("Sampler Ribbon"))
            && particles(packets, ParticleTypes.END_ROD).isEmpty(), "No private ribbon, note or target");
    }

    @GameTest public void samplerRibbonTracesOriginalSourceOrderAndAcceptsEitherSingletonFace(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RibbonRoute")) {
            var desk = openShuttleWeave(g, c);
            openSampler(g, desk);
            // South, north, south, north records source 4, 1, 3, 2.
            tap(g, 1, desk, Direction.SOUTH);
            tap(g, 1, desk, Direction.NORTH);
            tap(g, 1, desk, Direction.SOUTH);
            noRibbon(c, sneak(g, desk, Direction.NORTH));
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            check(c, tap(g, 1, desk, Direction.NORTH), "Sampler Ribbon", hi, lo);
            g.drain(2);
            var wrong = sneak(g, desk, Direction.NORTH);
            check(c, wrong, "Try source 4 • Sneak-south • North 1, south 4");
            var knots = particles(wrong, ParticleTypes.WAX_OFF);
            c.assertTrue(knots.size() == 4 && knots.get(0).y > knots.get(2).y && knots.get(2).y > knots.get(3).y
                && knots.get(3).y > knots.get(1).y, "Four route knots encode the recorded source heights");
            check(c, tap(g, 1, desk, Direction.UP), "Return 1/4 • Source 4/4 • West • Flip • Lead rest");
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 1/4 • Kept • Echo rest");
            check(c, tap(g, 1, desk, Direction.NORTH), "North • Source 1/4 • West • Kept • Echo rest");
            check(c, sneak(g, desk, Direction.SOUTH), "Step 1/4 • Source 4/4 • West • Flip • Lead rest");
            check(c, sneak(g, desk, Direction.SOUTH), "Try source 1 • Sneak-north • North 1, south 3");
            check(c, sneak(g, desk, Direction.NORTH), "Step 2/4 • Source 1/4 • West • Kept • Echo rest");
            var third = sneak(g, desk, Direction.SOUTH);
            check(c, third, "Step 3/4 • Source 3/4 • East • Flip • Echo beat 2 • " + sound.chart().label + " + " + sound.pitch().label, hi, lo);
            var left = particles(third, ParticleTypes.WAX_OFF);
            c.assertTrue(left.size() == 1 && particles(third, ParticleTypes.GLOW).size() == 3, "Three traced knots leave one target");
            var bead = left.getFirst();
            var north = particles(third, ParticleTypes.WAX_ON);
            var south = particles(third, ParticleTypes.ELECTRIC_SPARK);
            var target = particles(third, ParticleTypes.END_ROD);
            c.assertTrue(north.size() == 1 && north.getFirst().distanceTo(bead.add(0, -.10, 0)) < .001
                && south.size() == 1 && south.getFirst().distanceTo(bead.add(0, .10, 0)) < .001
                && target.size() == 1 && target.getFirst().distanceTo(bead.add(0, .20, 0)) < .001,
                "Both physical endpoints and the step target stay visible at the singleton");
            // Recorded with north, now successfully traced with south.
            var last = sneak(g, desk, Direction.SOUTH);
            String completion = "Ribbon complete • Source 2 • East • Kept • Lead beat 2 • "
                + sound.chart().label + " + " + sound.pitch().label + " • Next: source 4";
            check(c, last, completion, hi, lo);
            c.assertTrue(overlays(last).contains(completion), "The completion caption ends with the next target");
            check(c, sneak(g, desk, Direction.SOUTH), "Step 1/4 • Source 4/4 • West • Flip • Lead rest");
            noRibbon(c, g.drain(2));
        }
        c.succeed();
    }

    @GameTest public void samplerRibbonKeepsPartialProgressUntilTheFourthPickAndClearsWithTheWeave(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RibbonScope")) {
            var desk = openShuttleWeave(g, c);
            openSampler(g, desk);
            for (var face : List.of(Direction.SOUTH, Direction.NORTH, Direction.SOUTH, Direction.SOUTH)) tap(g, 1, desk, face);
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            check(c, sneak(g, desk, Direction.SOUTH), "Step 1/4 • Source 4/4 • West • Flip • Lead rest");
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.NORTH);
            var p = g.players.get(1);
            var spare = desk.east();
            p.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            noRibbon(c, sneak(g, spare, Direction.NORTH));
            holdStick(g, 2);
            var friend = g.players.get(2);
            friend.setShiftKeyDown(true);
            try {
                noRibbon(c, tap(g, 2, desk, Direction.NORTH));
            } finally {
                friend.setShiftKeyDown(false);
            }
            var custom = new ItemStack(Items.STICK);
            custom.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Other ribbon"));
            p.setItemInHand(InteractionHand.MAIN_HAND, custom);
            noRibbon(c, sneak(g, desk, Direction.NORTH));
            holdStick(g, 1);
            check(c, sneak(g, desk, Direction.NORTH), "Step 2/4 • Source 1/4 • West • Kept • Echo rest");
            check(c, tap(g, 1, desk, Direction.SOUTH), "South • Source 4/4 • West • Flip • Lead rest");
            check(c, sneak(g, desk, Direction.SOUTH), "Try source 1 • Sneak-north • North 1, south 4");
            check(c, sneak(g, desk, Direction.NORTH), "Step 1/4 • Source 1/4 • West • Kept • Echo rest");
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.EAST);
            check(c, sneak(g, desk, Direction.NORTH), "Step 2/4 • Source 2/4 • East • Kept • Lead beat 2", hi, lo);
            tap(g, 1, desk, Direction.EAST);
            noRibbon(c, sneak(g, desk, Direction.NORTH));
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.UP);
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.SOUTH);
            noRibbon(c, sneak(g, desk, Direction.SOUTH));
            tap(g, 1, desk, Direction.SOUTH);
            check(c, sneak(g, desk, Direction.SOUTH), "Step 1/4 • Source 4/4 • East • Kept • Echo beat 3", hi);
        }
        c.succeed();
    }

    private static void recordRotationRoute(EncoreDuetGameTests.Gallery g, BlockPos desk) {
        openSampler(g, desk);
        for (var face : List.of(Direction.SOUTH, Direction.NORTH, Direction.SOUTH, Direction.NORTH)) tap(g, 1, desk, face);
    }

    private static boolean rotationHint(List<Packet<?>> packets) {
        return packets.stream().anyMatch(p -> p instanceof net.minecraft.network.protocol.game.ClientboundSystemChatPacket chat
            && !chat.overlay() && chat.content().getString().contains("Ribbon Rotation")
            && chat.content().getString().contains("Sneak-west/east") && chat.content().getString().contains("Sneak-top"));
    }

    private static void noRotation(GameTestHelper c, List<Packet<?>> packets) {
        c.assertTrue(notes(packets).isEmpty() && overlays(packets).stream().noneMatch(s -> s.contains("Rotation"))
            && !rotationHint(packets) && particles(packets, ParticleTypes.END_ROD).isEmpty(), "No rotation cue, sound or cursor");
    }

    @GameTest public void ribbonRotationTurnsFromTheStartAndLoopsTheRecordedRoute(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "TurnCircle")) {
            var desk = openShuttleWeave(g, c);
            recordRotationRoute(g, desk);
            for (var face : List.of(Direction.NORTH, Direction.SOUTH, Direction.NORTH, Direction.SOUTH)) sneak(g, desk, face);
            noRotation(c, sneak(g, desk, Direction.UP));
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            g.drain(2);
            var unlock = sneak(g, desk, Direction.SOUTH);
            check(c, unlock, "Ribbon complete", hi, lo);
            c.assertTrue(rotationHint(unlock), "Rotation controls arrive in private chat without replacing the completion caption");
            // Recorded slots 1..4 contain sources 4, 1, 3, 2 respectively.
            check(c, sneak(g, desk, Direction.UP), "Slot 1 • Source 4 • West • Flip • Lead rest • Next slot 2");
            var turn = sneak(g, desk, Direction.WEST);
            check(c, turn, "Start slot 4 • Source 2");
            var knots = particles(turn, ParticleTypes.GLOW);
            c.assertValueEqual(knots.size(), 4, "Four recorded knots on the dial");
            var center = knots.get(0).lerp(knots.get(2), .5);
            c.assertTrue(knots.stream().allMatch(v -> Math.abs(v.distanceTo(center) - .37) < .001)
                && knots.get(1).lerp(knots.get(3), .5).distanceTo(center) < .001
                && Math.abs(knots.get(0).distanceTo(knots.get(1)) - Math.sqrt(2) * .37) < .001,
                "Four knots form a circle in the player's view");
            var start = particles(turn, ParticleTypes.WAX_ON);
            var next = particles(turn, ParticleTypes.END_ROD);
            c.assertTrue(start.size() == 1 && next.size() == 1 && start.getFirst().lerp(next.getFirst(), .5).distanceTo(knots.get(3)) < .001
                && Math.abs(start.getFirst().distanceTo(next.getFirst()) - .14) < .001
                && particles(turn, ParticleTypes.ENCHANTED_HIT).isEmpty(), "Turn sets start and next on slot four and clears last");
            var play = sneak(g, desk, Direction.UP);
            check(c, play, "Slot 4 • Source 2 • East • Kept • Lead beat 2", hi, lo);
            var flash = particles(play, ParticleTypes.ENCHANTED_HIT);
            c.assertTrue(flash.size() == 1 && flash.getFirst().distanceTo(knots.get(3)) < .001
                && particles(play, ParticleTypes.WAX_ON).getFirst().distanceTo(start.getFirst()) < .001
                && Math.abs(particles(play, ParticleTypes.END_ROD).getFirst().distanceTo(knots.get(0)) - .07) < .001,
                "Start stays put, last flashes at four and next wraps to one");
            check(c, sneak(g, desk, Direction.UP), "Slot 1 • Source 4 • West • Flip • Lead rest");
            check(c, sneak(g, desk, Direction.UP), "Slot 2 • Source 1 • West • Kept • Echo rest");
            check(c, sneak(g, desk, Direction.UP), "Slot 3 • Source 3 • East • Flip • Echo beat 2", hi, lo);
            check(c, sneak(g, desk, Direction.UP), "Slot 4 • Source 2 • East • Kept • Lead beat 2", hi, lo);
            check(c, sneak(g, desk, Direction.EAST), "Start slot 1 • Source 4");
            check(c, sneak(g, desk, Direction.EAST), "Start slot 2 • Source 1");
            check(c, sneak(g, desk, Direction.UP), "Slot 2 • Source 1 • West • Kept • Echo rest");
            check(c, tap(g, 1, desk, Direction.UP), "Return 1/4 • Source 4/4 • West • Flip • Lead rest");
            check(c, tap(g, 1, desk, Direction.WEST), "West • Pulse 1/4 • Kept • Echo rest");
            check(c, sneak(g, desk, Direction.UP), "Slot 3 • Source 3 • East • Flip • Echo beat 2", hi, lo);
            noRotation(c, g.drain(2));
        }
        c.succeed();
    }

    @GameTest public void ribbonRotationPreservesStartAcrossRetracesAndRelocksOnReplacement(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "TurnScope")) {
            var desk = openShuttleWeave(g, c);
            recordRotationRoute(g, desk);
            var order = List.of(Direction.SOUTH, Direction.NORTH, Direction.SOUTH, Direction.NORTH);
            for (var face : order) sneak(g, desk, face);
            var sound = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(sound.chart().note), lo = NoteBlock.getPitchFromNote(sound.pitch().note);
            check(c, sneak(g, desk, Direction.EAST), "Start slot 2 • Source 1");
            check(c, sneak(g, desk, Direction.UP), "Slot 2 • Source 1 • West • Kept • Echo rest");
            for (var face : order) c.assertTrue(!rotationHint(sneak(g, desk, face)), "Retracing never announces a fresh unlock");
            for (int i = 0; i < 3; i++) tap(g, 1, desk, Direction.NORTH);
            var player = g.players.get(1);
            var spare = desk.east();
            player.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            noRotation(c, sneak(g, spare, Direction.UP));
            holdStick(g, 2);
            var friend = g.players.get(2);
            friend.setShiftKeyDown(true);
            try {
                noRotation(c, tap(g, 2, desk, Direction.WEST));
            } finally {
                friend.setShiftKeyDown(false);
            }
            var custom = new ItemStack(Items.STICK);
            custom.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Other dial"));
            player.setItemInHand(InteractionHand.MAIN_HAND, custom);
            noRotation(c, sneak(g, desk, Direction.UP));
            holdStick(g, 1);
            check(c, sneak(g, desk, Direction.UP), "Slot 3 • Source 3 • East • Flip • Echo beat 2", hi, lo);
            check(c, tap(g, 1, desk, Direction.NORTH), "North • Source 4/4 • West • Flip • Lead rest");
            noRotation(c, sneak(g, desk, Direction.UP));
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.NORTH);
            noRotation(c, sneak(g, desk, Direction.EAST));
            c.assertTrue(rotationHint(sneak(g, desk, Direction.SOUTH)), "A newly solved ribbon can unlock its own rotation");
            check(c, sneak(g, desk, Direction.UP), "Slot 1 • Source 1 • West • Kept • Echo rest");
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.EAST);
            noRotation(c, sneak(g, desk, Direction.UP));
        }
        c.succeed();
    }

    private static BlockPos openKeepsakeDial(EncoreDuetGameTests.Gallery g, GameTestHelper c) {
        var desk = openShuttleWeave(g, c);
        recordRotationRoute(g, desk);
        for (var face : List.of(Direction.SOUTH, Direction.NORTH, Direction.SOUTH, Direction.NORTH)) sneak(g, desk, face);
        return desk;
    }

    private static ItemStack pressRibbon(EncoreDuetGameTests.Gallery g, BlockPos desk) {
        var player = g.players.get(1);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
        sneak(g, desk, Direction.UP);
        return player.getMainHandItem();
    }

    @GameTest public void ribbonKeepsakePrintRequiresAFullLapAtTheChosenStart(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "KeepsakeGate")) {
            var desk = openKeepsakeDial(g, c);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.UP);
            c.assertTrue(pressRibbon(g, desk).getComponentsPatch().isEmpty(), "Three played slots cannot print");
            holdStick(g, 1);
            sneak(g, desk, Direction.WEST);
            sneak(g, desk, Direction.UP);
            c.assertTrue(pressRibbon(g, desk).getComponentsPatch().isEmpty(), "Turning discarded the partial lap");
            holdStick(g, 1);
            for (int i = 0; i < 3; i++) sneak(g, desk, Direction.UP);
            var spare = desk.east(2);
            var player = g.players.get(1);
            player.level().setBlockAndUpdate(spare, Blocks.LECTERN.defaultBlockState());
            c.assertTrue(pressRibbon(g, spare).getComponentsPatch().isEmpty(), "A different lectern cannot claim the print");
            var custom = new ItemStack(Items.PAPER);
            custom.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Letter"));
            player.setItemInHand(InteractionHand.MAIN_HAND, custom);
            sneak(g, desk, Direction.UP);
            c.assertTrue(player.getMainHandItem() == custom, "A personal letter is preserved");
            var blanks = new ItemStack(Items.PAPER, 3);
            player.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            var inventory = player.getInventory();
            while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.DIRT));
            sneak(g, desk, Direction.UP);
            c.assertTrue(player.getMainHandItem() == blanks && blanks.getCount() == 3, "A full inventory preserves the paper");
            int free = (inventory.getSelectedSlot() + 1) % 9;
            inventory.setItem(free, ItemStack.EMPTY);
            sneak(g, desk, Direction.UP);
            c.assertValueEqual(player.getMainHandItem().getHoverName().getString(), "Ribbon Keepsake", "One finished lap earns one print after retry");
            c.assertTrue(inventory.getItem(free).is(Items.PAPER) && inventory.getItem(free).getCount() == 2, "Only one sheet is used");
            c.assertTrue(pressRibbon(g, desk).getComponentsPatch().isEmpty(), "The same lap cannot print twice");
            holdStick(g, 1);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.UP);
            sneak(g, desk, Direction.EAST);
            c.assertTrue(pressRibbon(g, desk).getComponentsPatch().isEmpty(), "Turning discarded the unclaimed print");
            holdStick(g, 1);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.UP);
            c.assertValueEqual(pressRibbon(g, desk).getHoverName().getString(), "Ribbon Keepsake", "A fresh lap can earn another print");
        }
        c.succeed();
    }

    @GameTest public void ribbonKeepsakeGiftRemembersThePlayedStartAfterTheLoomIsReset(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "KeepsakeGift")) {
            var desk = openKeepsakeDial(g, c);
            var owner = g.players.get(1);
            var friend = g.players.get(2);
            sneak(g, desk, Direction.WEST);
            // Route 4,1,3,2 starts at slot four. Two extra plays move the dial cursor away from the saved start.
            for (int i = 0; i < 6; i++) sneak(g, desk, Direction.UP);
            var gift = pressRibbon(g, desk).copy();
            c.assertValueEqual(gift.getHoverName().getString(), "Ribbon Keepsake", "The unclaimed print survived extra playback");
            holdStick(g, 1);
            for (int i = 0; i < 4; i++) tap(g, 1, desk, Direction.EAST);
            friend.setItemInHand(InteractionHand.MAIN_HAND, gift);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float hi = NoteBlock.getPitchFromNote(score.chart().note), lo = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int pulse : List.of(2, 4, 1, 3, 2)) {
                var read = air(g, 2);
                boolean chord = pulse == 2 || pulse == 3;
                c.assertValueEqual(notes(read).stream().map(n -> n.getPitch()).toList(),
                    chord ? List.of(hi, lo) : List.of(), "Original pitches for source " + pulse);
                c.assertTrue(notes(read).stream().allMatch(n -> n.getSound().equals(SoundEvents.NOTE_BLOCK_HARP)), "The captured instrument plays the chord");
                c.assertTrue(overlays(read).stream().map(String::toLowerCase).anyMatch(s -> s.contains("source " + pulse)
                    && (chord || s.contains("rest"))), "The source and silent rest are visible: " + overlays(read));
            }
            owner.setItemInHand(InteractionHand.MAIN_HAND, gift.copy());
            check(c, air(g, 1), "Ribbon Keepsake", hi, lo);
            friend.setShiftKeyDown(true);
            var rewind = air(g, 2);
            c.assertTrue(notes(rewind).isEmpty() && overlays(rewind).stream().anyMatch(s -> s.toLowerCase().contains("rew")),
                "Rewind visibly returns to stitch one and stays quiet");
            friend.setShiftKeyDown(false);
            check(c, air(g, 2), "Ribbon Keepsake", hi, lo);
            check(c, air(g, 1), "Ribbon Keepsake");
            var damaged = gift.copy();
            var root = damaged.get(DataComponents.CUSTOM_DATA).copyTag();
            var payload = root.getCompoundOrEmpty("infinity_ribbon_keepsake_v1");
            payload.put("stitch1", payload.getCompoundOrEmpty("stitch0").copy());
            damaged.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
            friend.setItemInHand(InteractionHand.MAIN_HAND, damaged);
            var ignored = air(g, 2);
            c.assertTrue(notes(ignored).isEmpty() && overlays(ignored).stream().noneMatch(s -> s.contains("Keepsake")),
                "A malformed ribbon with a duplicated source cannot play");
        }
        c.succeed();
    }

    @GameTest(maxTicks = 30) public void ribbonKeepsakeRestAndRewindSilenceQueuedChimes(GameTestHelper c) {
        var g = new EncoreDuetGameTests.Gallery(c, "RibbonRests");
        try {
            var desk = openKeepsakeDial(g, c);
            for (int i = 0; i < 4; i++) sneak(g, desk, Direction.UP);
            var print = pressRibbon(g, desk);
            c.assertValueEqual(print.getHoverName().getString(), "Ribbon Keepsake", "Earned a ribbon with an opening rest");
            g.players.get(2).setItemInHand(InteractionHand.MAIN_HAND, print.copy());
            for (var player : g.players) InfinityChimes.play(player, List.of(0, 12));
            for (int i = 0; i < g.players.size(); i++) {
                c.assertTrue(EncoreDuetGameTests.music(g.drain(i)).stream().anyMatch(n -> n.getPitch() == .5f),
                    "Each player's own chime score has started");
            }
            var rest = air(g, 2);
            c.assertTrue(notes(rest).isEmpty() && overlays(rest).stream().anyMatch(s -> s.contains("rest")),
                "The first printed stitch is a rest");
            g.players.get(1).setShiftKeyDown(true);
            var rewind = air(g, 1);
            c.assertTrue(notes(rewind).isEmpty() && overlays(rewind).stream().anyMatch(s -> s.contains("Rewound")),
                "The other reader silently rewound");
        } catch (RuntimeException | Error e) { g.close(); throw e; }
        c.runAfterDelay(11, () -> {
            try {
                var control = EncoreDuetGameTests.music(g.drain(0));
                c.assertTrue(control.size() == 1 && control.getFirst().getPitch() == 1f,
                    "The control listener heard the scheduled second chime");
                c.assertTrue(EncoreDuetGameTests.music(g.drain(2)).isEmpty(), "A played rest cancels a previously queued chime");
                c.assertTrue(EncoreDuetGameTests.music(g.drain(1)).isEmpty(), "Rewind cancels a previously queued chime");
            } finally { g.close(); }
            c.succeed();
        });
    }

    private static ItemStack mountSignalRibbon(EncoreDuetGameTests.Gallery g, GameTestHelper c) {
        var desk = openKeepsakeDial(g, c);
        sneak(g, desk, Direction.WEST);
        for (int i = 0; i < 4; i++) sneak(g, desk, Direction.UP);
        var paper = pressRibbon(g, desk).copy();
        c.assertValueEqual(paper.getHoverName().getString(), "Ribbon Keepsake", "The displayed ribbon was earned");
        // Plays old signed copies, too. The new discovery lore is optional.
        paper.remove(DataComponents.LORE);
        g.frames.getFirst().setItem(paper.copy());
        return paper;
    }

    private static List<Packet<?>> signal(EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame,
                                          Item tool, boolean sneak) {
        var player = g.players.get(reader);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(tool));
        g.drain(reader);
        GalleryTrailGameTests.visit(player, frame, sneak);
        return g.drain(reader);
    }

    @GameTest public void stitchSignalsGradesTheAuditionAndLeavesTheHandheldReaderAlone(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SigLap")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            int rotation = frame.getRotation();
            var listener = g.players.get(2);
            listener.setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            check(c, air(g, 2), "Source 2", high, low);
            g.drain(0);
            var route = List.of(2, 4, 1, 3);
            for (int i = 0; i < route.size(); i++) {
                int source = route.get(i);
                boolean rest = source == 4 || source == 1;
                check(c, signal(g, 2, frame, Items.STICK, rest), "Listen");
                for (boolean crouch : List.of(false, true)) {
                    var audition = signal(g, 2, frame, Items.AMETHYST_SHARD, crouch);
                    check(c, audition, "Stitch " + (i + 1) + "/4", rest ? new Float[0] : new Float[]{high, low});
                    c.assertTrue(overlays(audition).stream().anyMatch(s -> s.contains("Source " + source)
                        && s.contains(rest ? "Rest" : " + ")), "The same stitch has a visible rest or chord on replay");
                    c.assertValueEqual(particles(audition, ParticleTypes.END_ROD).size(), 1, "One active flag");
                    c.assertTrue(rest ? particles(audition, ParticleTypes.WAX_OFF).size() == 2
                        : !particles(audition, ParticleTypes.ENCHANTED_HIT).isEmpty(), "The frame distinguishes rest from notes");
                }
                check(c, signal(g, 2, frame, Items.STICK, !rest), "Retry");
                var matched = signal(g, 2, frame, Items.STICK, rest);
                check(c, matched, "Matched " + (i + 1) + "/4");
                c.assertValueEqual(particles(matched, ParticleTypes.WAX_ON).size(), i + 1, "One raised mark per correct stitch");
            }
            check(c, signal(g, 2, frame, Items.STICK, false), "4/4 complete");
            check(c, signal(g, 2, frame, Items.AMETHYST_SHARD, false), "Stitch 1/4", high, low);
            var bystander = g.drain(0);
            c.assertTrue(notes(bystander).isEmpty() && particles(bystander, ParticleTypes.END_ROD).isEmpty(),
                "The visitor's sound and flags are private");
            c.assertValueEqual(frame.getRotation(), rotation, "Signal tools leave the display in place");
            listener.setItemInHand(InteractionHand.MAIN_HAND, paper);
            check(c, air(g, 2), "Source 4");
        }
        c.succeed();
    }

    @GameTest public void stitchSignalsScopesTheRoundToVisitorFrameAndPrintedScore(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SigScope")) {
            var original = mountSignalRibbon(g, c);
            var wall = g.frames.getFirst();
            var visitor = g.players.get(2);
            var floor = new GlowItemFrame(visitor.level(), wall.blockPosition().east(2), Direction.UP);
            floor.setItem(original.copy());
            c.assertTrue(visitor.level().addFreshEntity(floor), "Placed a glowing floor display");
            try {
                signal(g, 1, wall, Items.AMETHYST_SHARD, false);
                check(c, signal(g, 2, wall, Items.STICK, false), "Listen");
                check(c, signal(g, 1, wall, Items.STICK, false), "Matched 1/4");
                signal(g, 1, wall, Items.AMETHYST_SHARD, false);
                check(c, signal(g, 1, floor, Items.STICK, true), "Stitch 1/4");
                var sample = signal(g, 1, floor, Items.AMETHYST_SHARD, false);
                c.assertTrue(notes(sample).size() == 2 && particles(sample, ParticleTypes.END_ROD).size() == 1,
                    "A glowing floor display auditions the first chord");
                var ribbon = RibbonKeepsake.read(original);
                var stitches = ribbon.stitches();
                floor.setItem(new RibbonKeepsake(ribbon.voice(), List.of(stitches.get(1), stitches.get(2),
                    stitches.get(3), stitches.getFirst())).paper());
                check(c, signal(g, 1, floor, Items.STICK, true), "Listen");
                check(c, signal(g, 1, floor, Items.AMETHYST_SHARD, false), "Source 4");
                int before = floor.getRotation();
                var named = new ItemStack(Items.AMETHYST_SHARD);
                named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Souvenir"));
                visitor.setItemInHand(InteractionHand.MAIN_HAND, named);
                g.drain(2);
                GalleryTrailGameTests.visit(visitor, floor, false);
                c.assertTrue(overlays(g.drain(2)).stream().noneMatch(line -> line.contains("Stitch Signals")),
                    "A named shard never operates the signal board");
                c.assertValueEqual(floor.getRotation(), (before + 1) % 8, "Ordinary frame interaction still works");
            } finally { floor.discard(); }
        }
        c.succeed();
    }

    private static void finishSignals(EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, GameTestHelper c) {
        var ribbon = RibbonKeepsake.read(frame.getItem());
        for (var stitch : ribbon.stitches()) {
            signal(g, reader, frame, Items.AMETHYST_SHARD, false);
            check(c, signal(g, reader, frame, Items.STICK, stitch.notes().isEmpty()), "Matched");
        }
    }

    /** Checks the five Spool Coda columns each get one wax spark and only the sounded columns get an end rod. */
    private static void foldSparks(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame,
                                   List<Packet<?>> packets, List<Integer> lit, String label) {
        var right = StarPrint.frameRight(g.players.get(reader), frame);
        var up = frame.getDirection().getUnitVec3().cross(right);
        var center = GalleryTrail.framePoint(frame);
        var wax = particles(packets, ParticleTypes.WAX_OFF);
        var rods = particles(packets, ParticleTypes.END_ROD);
        for (int i = 0; i < 5; i++) {
            var column = center.add(right.scale((i - 2) * 0.17));
            var rod = column.add(up.scale(0.20));
            c.assertValueEqual(wax.stream().filter(p -> p.distanceTo(column) < 1e-6).count(), 1L,
                label + ": one wax spark on column " + (i + 1));
            c.assertValueEqual(rods.stream().filter(p -> p.distanceTo(rod) < 1e-6).count(), lit.contains(i) ? 1L : 0L,
                label + ": end rod on column " + (i + 1));
        }
        c.assertValueEqual(rods.size(), lit.size(), label + ": end rods only above sounded columns");
    }

    private static void quartzLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.QUARTZ, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain quartz rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Echo Cadence")), "No Echo Cadence " + when);
    }

    private static void lapisLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.LAPIS_LAZULI, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain lapis rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Cadence Refrain")), "No Cadence Refrain " + when);
    }

    private static void emeraldLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.EMERALD, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain emerald rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Refrain Pivot")), "No Refrain Pivot " + when);
    }

    private static void prismarineLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.PRISMARINE_SHARD, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain prismarine shard rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Pivot Mirror")), "No Pivot Mirror " + when);
    }

    private static void diamondLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.DIAMOND, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain diamond rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Mirror Bloom")), "No Mirror Bloom " + when);
    }

    private static void nautilusLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.NAUTILUS_SHELL, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain nautilus shell rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Bloom Spiral")), "No Bloom Spiral " + when);
    }

    private static void heartLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.HEART_OF_THE_SEA, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain heart of the sea rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Spiral Crest")), "No Spiral Crest " + when);
    }

    private static int soundPackets(List<Packet<?>> packets) {
        return (int) packets.stream().filter(p -> p instanceof ClientboundSoundPacket || p instanceof ClientboundSoundEntityPacket).count();
    }

    private static void scuteLocked(GameTestHelper c, EncoreDuetGameTests.Gallery g, int reader, ItemFrame frame, String when) {
        int rotation = frame.getRotation();
        var locked = signal(g, reader, frame, Items.TURTLE_SCUTE, false);
        c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain turtle scute rotates the frame " + when);
        c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Crest Tide")), "No Crest Tide " + when);
    }

    @GameTest public void crestTideLocksUntilThirdCrestBeatSwapsOpeningPairAndEbbsTogetherToPartnerWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "TideMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float sharedPitch = NoteBlock.getPitchFromNote(shared.note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            String leadLabels = original.get(0).notes().stream().map(n -> n.label).collect(java.util.stream.Collectors.joining(" + "));
            String partnerLabels = partner.notes().stream().map(n -> n.label).collect(java.util.stream.Collectors.joining(" + "));
            String togetherLabels = java.util.stream.Stream.concat(original.get(0).notes().stream(), partner.notes().stream())
                .distinct().map(n -> n.label).collect(java.util.stream.Collectors.joining(" + "));
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (boolean flip : List.of(false, true, false)) signal(g, 2, frame, Items.GOLD_INGOT, flip);
            for (boolean back : List.of(false, true, true, false, true, false)) signal(g, 2, frame, Items.IRON_INGOT, back);
            for (boolean accent : List.of(true, false, true)) signal(g, 2, frame, Items.QUARTZ, accent);
            for (boolean hush : List.of(false, false, true)) signal(g, 2, frame, Items.LAPIS_LAZULI, hush);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (boolean bloom : List.of(false, true, true)) signal(g, 2, frame, Items.DIAMOND, bloom);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            // Crest = [Outer LEAD (Beat 1), Center (Beat 4), Outer PARTNER (Beat 2)].
            // Kept Crest pass unlocks Tide on Beat 3/3 and swaps opening pair [1, 0, 2]:
            // Tide = [Center (Beat 4), Outer LEAD (Beat 1), Outer PARTNER (Beat 2)].
            scuteLocked(c, g, 2, frame, "before any Crest beat");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            scuteLocked(c, g, 2, frame, "after one Crest beat");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Center) • Beat 4");
            scuteLocked(c, g, 2, frame, "after two Crest beats");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 3/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            int rotation = frame.getRotation();
            String expCenterKept = "Crest Tide • Beat 1/3 • Kept (Center) • Beat 4 • Rest";
            String expCenterTide = "Crest Tide • Beat 1/3 • Tide (Center) • Beat 4 • Rest";
            String expLeadKept = "Crest Tide • Beat 2/3 • Kept (Solo) • Beat 1 • " + leadLabels;
            String expPartnerKept = "Crest Tide • Beat 3/3 • Kept (Partner) • Beat 2 • " + partnerLabels;
            String expTogetherBeat2Tide = "Crest Tide • Beat 2/3 • Tide (Together) • Beat 1 + 2 • " + togetherLabels;
            String expTogetherBeat3Tide = "Crest Tide • Beat 3/3 • Tide (Together) • Beat 1 + 2 • " + togetherLabels;
            String expTogetherBeat2Kept = "Crest Tide • Beat 2/3 • Kept (Together) • Beat 1 + 2 • " + togetherLabels;
            String expPartnerBeat2Tide = "Crest Tide • Beat 2/3 • Tide (Partner) • Beat 2 • " + partnerLabels;
            var tBeat1 = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, tBeat1, expCenterKept);
            c.assertValueEqual(overlays(tBeat1), List.of(expCenterKept), "Exact overlay for resting Tide Beat 1 Kept (Center)");
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked tide leaves the frame in place");
            foldSparks(c, g, 2, frame, tBeat1, List.of(2), "Tide Beat 1 Center");
            var tBeat2 = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, tBeat2, expLeadKept, high, low);
            c.assertValueEqual(overlays(tBeat2), List.of(expLeadKept), "Exact overlay for sounding Tide Beat 2 Kept (Solo)");
            foldSparks(c, g, 2, frame, tBeat2, List.of(0), "Tide Beat 2 Kept Solo lights only lead column");
            var tBeat3 = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, tBeat3, expPartnerKept, sharedPitch, third);
            c.assertValueEqual(overlays(tBeat3), List.of(expPartnerKept), "Exact overlay for sounding Tide Beat 3 Kept (Partner)");
            foldSparks(c, g, 2, frame, tBeat3, List.of(4), "Tide Beat 3 Kept Partner lights only partner column");
            // Sneak-tap keeps Center unchanged, swells LEAD -> BOTH and PARTNER -> BOTH without mutating captured tideVoices.
            var centerTide = signal(g, 2, frame, Items.TURTLE_SCUTE, true);
            check(c, centerTide, expCenterTide);
            c.assertValueEqual(overlays(centerTide), List.of(expCenterTide), "Exact overlay for resting Tide Beat 1 Tide (Center)");
            foldSparks(c, g, 2, frame, centerTide, List.of(2), "Tide Center stays single");
            var leadToBoth = signal(g, 2, frame, Items.TURTLE_SCUTE, true);
            check(c, leadToBoth, expTogetherBeat2Tide, high, low, third);
            c.assertValueEqual(overlays(leadToBoth), List.of(expTogetherBeat2Tide), "Exact overlay for Tide Solo -> Together");
            foldSparks(c, g, 2, frame, leadToBoth, List.of(0, 4), "Tide Solo -> Together lights both columns");
            var partnerToBoth = signal(g, 2, frame, Items.TURTLE_SCUTE, true);
            check(c, partnerToBoth, expTogetherBeat3Tide, high, low, third);
            c.assertValueEqual(overlays(partnerToBoth), List.of(expTogetherBeat3Tide), "Exact overlay for Tide Partner -> Together");
            foldSparks(c, g, 2, frame, partnerToBoth, List.of(0, 4), "Tide Partner -> Together lights both columns");
            // Subsequent Kept pass proves saved tideVoices were never mutated.
            var keptCenterAfter = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            c.assertValueEqual(overlays(keptCenterAfter), List.of(expCenterKept), "Kept preserves Center after Tide pass");
            check(c, keptCenterAfter, expCenterKept);
            var keptLeadAfter = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, keptLeadAfter, expLeadKept, high, low);
            c.assertValueEqual(overlays(keptLeadAfter), List.of(expLeadKept), "Same-slot Kept preserves Solo without mutation");
            foldSparks(c, g, 2, frame, keptLeadAfter, List.of(0), "Same-slot Kept preserves Solo column");
            var keptPartnerAfter = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, keptPartnerAfter, expPartnerKept, sharedPitch, third);
            c.assertValueEqual(overlays(keptPartnerAfter), List.of(expPartnerKept), "Same-slot Kept preserves Partner without mutation");
            foldSparks(c, g, 2, frame, keptPartnerAfter, List.of(4), "Same-slot Kept preserves Partner column");
            // Second Crest pass lifts Beat 1 LEAD -> BOTH -> swapped Tide has [Center, Outer BOTH, Outer PARTNER] to test BOTH -> PARTNER!
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, signal(g, 2, frame, Items.TURTLE_SCUTE, false), expCenterKept);
            var bothToPartner = signal(g, 2, frame, Items.TURTLE_SCUTE, true);
            check(c, bothToPartner, expPartnerBeat2Tide, sharedPitch, third);
            c.assertValueEqual(overlays(bothToPartner), List.of(expPartnerBeat2Tide), "Exact overlay for Tide Together -> Partner");
            foldSparks(c, g, 2, frame, bothToPartner, List.of(4), "Tide Together -> Partner lights only partner column");
            check(c, signal(g, 2, frame, Items.TURTLE_SCUTE, false), expPartnerKept, sharedPitch, third);
            check(c, signal(g, 2, frame, Items.TURTLE_SCUTE, false), expCenterKept);
            g.drain(0);
            var keptTogetherAfter = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, keptTogetherAfter, expTogetherBeat2Kept, high, low, third);
            c.assertValueEqual(overlays(keptTogetherAfter), List.of(expTogetherBeat2Kept), "Same-slot Kept preserves Together after BOTH -> PARTNER ebb");
            foldSparks(c, g, 2, frame, keptTogetherAfter, List.of(0, 4), "Same-slot Kept preserves Together columns");
            var observer = g.drain(0);
            c.assertTrue(overlays(observer).isEmpty() && notes(observer).isEmpty()
                && particles(observer, ParticleTypes.END_ROD).isEmpty()
                && particles(observer, ParticleTypes.WAX_OFF).isEmpty()
                && particles(observer, ParticleTypes.DUST).isEmpty(),
                "Only the performer hears and sees the tide");
        }
        c.succeed();
    }

    @GameTest public void crestTideRetainsMidPassReplacementsResetsPassVoicesSilencesRestingPicksAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "TideScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            String unisonLabels = RibbonKeepsake.read(paper).stitches().get(0).notes().stream()
                .map(n -> n.label).collect(java.util.stream.Collectors.joining(" + "));
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, i == 2);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, true);
            signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.DIAMOND, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            // Crest = [Center (3=Rest), Inner PARTNER (4=Rest), Outer TOGETHER (1+5)].
            // Tide swaps opening pair [1, 0, 2] -> [Inner PARTNER (4=Rest), Center (3=Rest), Outer TOGETHER (1+5)].
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            scuteLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.TURTLE_SCUTE));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand turtle scute rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Crest Tide")), "Off-hand turtle scute never plays the tide");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.TURTLE_SCUTE, 1, "Scute"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named turtle scute rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Crest Tide")), "Named turtle scute never plays the tide");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.TURTLE_SCUTE, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Turtle scute on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Crest Tide")), "Tide stays on its own frame");
            var empty = g.frames.get(2);
            empty.setItem(ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.TURTLE_SCUTE, 2));
            g.drain(2);
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertTrue(empty.getItem().is(Items.TURTLE_SCUTE) && player.getMainHandItem().getCount() == 1,
                "Plain turtle scute mounts into an empty frame even while Crest Tide is unlocked");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Crest Tide")), "Empty frame never plays the tide");
            // Advance Tide to Beat 2 (nonzero cursor slot 1), play an abandoned 2-beat Crest prefix [Center, Partner]
            // then replace Crest via 3 Nautilus beats: stale crestPassVoices reset while Tide retains slot 1 (Center, Beat 3 • Rest).
            var restingPartner = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, restingPartner, "Crest Tide • Beat 1/3 • Kept (Partner) • Beat 4 • Rest");
            c.assertValueEqual(soundPackets(restingPartner), 0, "Resting Tide Partner sends zero sound packets of any source");
            foldSparks(c, g, 2, frame, restingPartner, List.of(3), "Tide Beat 1 Partner lights only partner column");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, true), "Spiral Crest • Beat 1/3 • Crest (Center) • Beat 3 • Rest");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            // Partial spool refill (flint) and partial Crest beat (1 heart) also retain Tide at slot 1.
            signal(g, 2, frame, Items.FLINT, false);
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            var retainedBeat2 = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, retainedBeat2, "Crest Tide • Beat 2/3 • Kept (Center) • Beat 3 • Rest");
            c.assertValueEqual(soundPackets(retainedBeat2), 0, "Resting Tide Center sends zero sound packets of any source");
            foldSparks(c, g, 2, frame, retainedBeat2, List.of(2), "Tide Beat 2 Center lights only center column");
            // Second partial Crest beat retains Tide at slot 2; Beat 3 Together dedups shared unison pitches [a, b].
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            var unisonTogether = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, unisonTogether, "Crest Tide • Beat 3/3 • Kept (Together) • Beat 1 + 5 • " + unisonLabels, a, b);
            c.assertValueEqual(notes(unisonTogether).size(), 2, "Shared unison pitches dedup to two tones");
            foldSparks(c, g, 2, frame, unisonTogether, List.of(0, 4), "Tide Beat 3 Together lights outer columns");
            // Complete the varied Crest pass [Center (3), Inner TOGETHER (2+4), Outer SOLO (1)] while Tide cursor is nonzero (slot 1).
            // It differs from the abandoned [Center, Partner] prefix, so stale voice reuse would replay Partner instead of Together:
            // genuine snapshot replacement swaps opening pair [1, 0, 2] and resets cursor from slot 1 back to Beat 1/3!
            check(c, signal(g, 2, frame, Items.TURTLE_SCUTE, false), "Crest Tide • Beat 1/3 • Kept (Partner) • Beat 4 • Rest");
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            var replacedBeat1 = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, replacedBeat1, "Crest Tide • Beat 1/3 • Kept (Together) • Beat 2 + 4 • Rest");
            c.assertValueEqual(soundPackets(replacedBeat1), 0, "Replaced resting Tide Together sends zero sound packets of any source");
            foldSparks(c, g, 2, frame, replacedBeat1, List.of(1, 3), "Replaced Tide Beat 1 Together lights inner pair");
            // Unlock independent original Tide for player 1 on the same frame and interleave both players with offset cursors.
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, i == 2);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.LAPIS_LAZULI, false);
            signal(g, 1, frame, Items.EMERALD, false);
            signal(g, 1, frame, Items.EMERALD, true);
            signal(g, 1, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.DIAMOND, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.NAUTILUS_SHELL, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.HEART_OF_THE_SEA, false);
            // P2 is at slot 1 (Beat 2/3 Center); P1 starts at slot 0 (Beat 1/3 Inner Partner).
            check(c, signal(g, 1, frame, Items.TURTLE_SCUTE, false), "Crest Tide • Beat 1/3 • Kept (Partner) • Beat 4 • Rest");
            check(c, signal(g, 2, frame, Items.TURTLE_SCUTE, false), "Crest Tide • Beat 2/3 • Kept (Center) • Beat 3 • Rest");
            // P1 must still be on its own Beat 2 right after P2's Beat 2; a shared cursor would have advanced P1 to Beat 3.
            check(c, signal(g, 1, frame, Items.TURTLE_SCUTE, false), "Crest Tide • Beat 2/3 • Kept (Center) • Beat 3 • Rest");
            // P1 Beat 3 replays its own original Together snapshot, unlike P2's replaced Solo on the same slot.
            check(c, signal(g, 1, frame, Items.TURTLE_SCUTE, false), "Crest Tide • Beat 3/3 • Kept (Together) • Beat 1 + 5 • " + unisonLabels, a, b);
            // Cursors are now offset (P1 wrapped to slot 0, P2 at slot 2). Partial Signal Hocket retains P2 Tide;
            // P1 Stitch Signals restart clears P1 while leaving P2 intact at slot 2.
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            scuteLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            var p2Solo = signal(g, 2, frame, Items.TURTLE_SCUTE, false);
            check(c, p2Solo, "Crest Tide • Beat 3/3 • Kept (Solo) • Beat 1 • " + unisonLabels, a, b);
            foldSparks(c, g, 2, frame, p2Solo, List.of(0), "P2 replaced Tide Beat 3 Solo lights only lead column");
            // Beat 5 of Signal Hocket clears P2 Tide; re-unlocking needs 3 fresh Crest beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            scuteLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.DIAMOND, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            scuteLocked(c, g, 2, frame, "after two fresh Crest beats");
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, signal(g, 2, frame, Items.TURTLE_SCUTE, false), "Crest Tide • Beat 1/3 • Kept (Solo) • Beat 2 • Rest");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            scuteLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void spiralCrestLocksUntilThirdSpiralBeatRotatesBackwardAndLiftsWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CrestMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float sharedPitch = NoteBlock.getPitchFromNote(shared.note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (boolean flip : List.of(false, true, false)) signal(g, 2, frame, Items.GOLD_INGOT, flip);
            for (boolean back : List.of(false, true, true, false, true, false)) signal(g, 2, frame, Items.IRON_INGOT, back);
            for (boolean accent : List.of(true, false, true)) signal(g, 2, frame, Items.QUARTZ, accent);
            for (boolean hush : List.of(false, false, true)) signal(g, 2, frame, Items.LAPIS_LAZULI, hush);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (boolean bloom : List.of(false, true, true)) signal(g, 2, frame, Items.DIAMOND, bloom);
            // Spiral = [Center (Beat 4), Outer PARTNER (Beat 2), Outer LEAD (Beat 1)].
            // Kept Spiral pass unlocks Crest on Beat 3/3 and rotates backward 1 beat [3, 1, 2]:
            // Crest = [Outer LEAD (Beat 1), Center (Beat 4), Outer PARTNER (Beat 2)].
            heartLocked(c, g, 2, frame, "before any Spiral beat");
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Center) • Beat 4");
            heartLocked(c, g, 2, frame, "after one Spiral beat");
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 2/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            heartLocked(c, g, 2, frame, "after two Spiral beats");
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            int rotation = frame.getRotation();
            var cBeat1 = signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, cBeat1, "Spiral Crest • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked crest leaves the frame in place");
            foldSparks(c, g, 2, frame, cBeat1, List.of(0), "Crest Beat 1 Kept Solo lights only lead column");
            var cBeat2 = signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            check(c, cBeat2, "Spiral Crest • Beat 2/3 • Crest (Center) • Beat 4");
            c.assertTrue(overlays(cBeat2).stream().anyMatch(s -> s.contains("Rest")), "A silent crest center stays a rest");
            foldSparks(c, g, 2, frame, cBeat2, List.of(2), "Crest Beat 2 Center");
            var cBeat3 = signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, cBeat3, "Spiral Crest • Beat 3/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, cBeat3, List.of(4), "Crest Beat 3 Kept Partner lights only partner column");
            // Sneak-tap lifts LEAD -> BOTH and PARTNER -> BOTH without mutating captured crestVoices.
            var leadToBoth = signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            check(c, leadToBoth, "Spiral Crest • Beat 1/3 • Crest (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, leadToBoth, List.of(0, 4), "Crest Solo -> Together lights both columns");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Center) • Beat 4");
            var partnerToBoth = signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            check(c, partnerToBoth, "Spiral Crest • Beat 3/3 • Crest (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, partnerToBoth, List.of(0, 4), "Crest Partner -> Together lights both columns");
            var keptLeadAfter = signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, keptLeadAfter, "Spiral Crest • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, keptLeadAfter, List.of(0), "Same-slot Kept preserves Solo without mutation");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Center) • Beat 4");
            var keptPartnerAfter = signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, keptPartnerAfter, "Spiral Crest • Beat 3/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, keptPartnerAfter, List.of(4), "Same-slot Kept preserves Partner without mutation");
            // Second Spiral pass lifts Beat 2 PARTNER -> BOTH -> rotated Crest has [Outer LEAD, Center, Outer BOTH] to test BOTH -> LEAD!
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Center) • Beat 4");
            var bothToLead = signal(g, 2, frame, Items.HEART_OF_THE_SEA, true);
            check(c, bothToLead, "Spiral Crest • Beat 3/3 • Crest (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, bothToLead, List.of(0), "Crest Together -> Solo lights only lead column");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Center) • Beat 4");
            g.drain(0);
            var keptTogetherAfter = signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, keptTogetherAfter, "Spiral Crest • Beat 3/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptTogetherAfter, List.of(0, 4), "Same-slot Kept preserves Together after BOTH -> LEAD lift");
            var observer = g.drain(0);
            c.assertTrue(overlays(observer).isEmpty() && notes(observer).isEmpty()
                && particles(observer, ParticleTypes.END_ROD).isEmpty()
                && particles(observer, ParticleTypes.WAX_OFF).isEmpty()
                && particles(observer, ParticleTypes.DUST).isEmpty(),
                "Only the performer hears and sees the crest");
        }
        c.succeed();
    }

    @GameTest public void spiralCrestRetainsMidPassReplacementsResetsPassVoicesSilencesRestingPicksAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CrestScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, i == 2);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, true);
            signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.DIAMOND, false);
            // Spiral = [Inner PARTNER (4=Rest), Outer TOGETHER (1+5), Center (3=Rest)] -> Crest = [Center (3=Rest), Inner PARTNER (4=Rest), Outer TOGETHER (1+5)].
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            heartLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.HEART_OF_THE_SEA));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand heart of the sea rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Spiral Crest")), "Off-hand heart of the sea never plays the crest");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.HEART_OF_THE_SEA, 1, "Orb"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named heart of the sea rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Spiral Crest")), "Named heart of the sea never plays the crest");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.HEART_OF_THE_SEA, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Heart of the sea on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Spiral Crest")), "Crest stays on its own frame");
            var empty = g.frames.get(2);
            empty.setItem(ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.HEART_OF_THE_SEA, 2));
            g.drain(2);
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertTrue(empty.getItem().is(Items.HEART_OF_THE_SEA) && player.getMainHandItem().getCount() == 1,
                "Plain heart of the sea mounts into an empty frame even while Spiral Crest is unlocked");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Spiral Crest")), "Empty frame never plays the crest");
            // Advance Crest to Beat 2 (index = 1), play 2 Spiral beats then replace Spiral via 3 Diamond beats:
            // stale spiralPassVoices must clear while Crest retains Beat 2 (Inner Partner, Beat 4 • Rest).
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Center) • Beat 3");
            signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            var retainedBeat2 = signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            check(c, retainedBeat2, "Spiral Crest • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            foldSparks(c, g, 2, frame, retainedBeat2, List.of(3), "Crest Beat 2 Partner lights only partner column");
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 3/3 • Kept (Together) • Beat 1 + 5", a, b);
            // Beat 3 of fresh Spiral replaces Crest and resets cursor from Beat 2 to Beat 1 cleanly.
            signal(g, 2, frame, Items.HEART_OF_THE_SEA, false);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Center) • Beat 3");
            // Unlock independent Crest for player 1 on the same frame and interleave both players.
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.DIAMOND, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.NAUTILUS_SHELL, false);
            check(c, signal(g, 1, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            // Partial Signal Hocket retains P2 Crest; P1 Stitch Signals restart leaves P2 intact.
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            heartLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 3/3 • Kept (Together) • Beat 1 + 5", a, b);
            // Beat 5 of Signal Hocket clears Crest; re-unlocking needs 3 fresh Nautilus beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            heartLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            heartLocked(c, g, 2, frame, "after two fresh Spiral beats");
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, signal(g, 2, frame, Items.HEART_OF_THE_SEA, false), "Spiral Crest • Beat 1/3 • Kept (Center) • Beat 3");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            heartLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void bloomSpiralLocksUntilThirdBloomBeatRotatesPassAndCyclesInwardWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SpiralMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float sharedPitch = NoteBlock.getPitchFromNote(shared.note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (boolean flip : List.of(false, true, false)) signal(g, 2, frame, Items.GOLD_INGOT, flip);
            for (boolean back : List.of(false, true, true, false, true, false)) signal(g, 2, frame, Items.IRON_INGOT, back);
            for (boolean accent : List.of(true, false, true)) signal(g, 2, frame, Items.QUARTZ, accent);
            for (boolean hush : List.of(false, false, true)) signal(g, 2, frame, Items.LAPIS_LAZULI, hush);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            // Bloom has [Outer LEAD (Beat 1), Center (Beat 4), Outer BOTH (Beat 1+2)]:
            // Pass 1 plays [Kept LEAD, Bloom Center, Bloom(BOTH->PARTNER)] -> locks on Beat 3/3 and rotates [b1, b2, b3] -> [b2, b3, b1]:
            // Spiral = [Center (Beat 4), Outer PARTNER (Beat 2), Outer LEAD (Beat 1)].
            nautilusLocked(c, g, 2, frame, "before any Bloom beat");
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            nautilusLocked(c, g, 2, frame, "after one Bloom beat");
            check(c, signal(g, 2, frame, Items.DIAMOND, true), "Mirror Bloom • Beat 2/3 • Bloom (Center) • Beat 4");
            nautilusLocked(c, g, 2, frame, "after two Bloom beats");
            check(c, signal(g, 2, frame, Items.DIAMOND, true), "Mirror Bloom • Beat 3/3 • Bloom (Partner) • Beat 2 • ", sharedPitch, third);
            int rotation = frame.getRotation();
            var sBeat1 = signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            check(c, sBeat1, "Bloom Spiral • Beat 1/3 • Spiral (Center) • Beat 4");
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked spiral leaves the frame in place");
            c.assertTrue(overlays(sBeat1).stream().anyMatch(s -> s.contains("Rest")), "A silent spiral center stays a rest");
            foldSparks(c, g, 2, frame, sBeat1, List.of(2), "Spiral Beat 1 Center");
            var sBeat2 = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, sBeat2, "Bloom Spiral • Beat 2/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, sBeat2, List.of(4), "Spiral Beat 2 Kept Partner lights only partner column");
            var sBeat3 = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, sBeat3, "Bloom Spiral • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, sBeat3, List.of(0), "Spiral Beat 3 Kept Solo lights only lead column");
            // Sneak-tap cycles PARTNER -> BOTH and LEAD -> PARTNER without mutating captured spiralVoices.
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Center) • Beat 4");
            var partnerToBoth = signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            check(c, partnerToBoth, "Bloom Spiral • Beat 2/3 • Spiral (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, partnerToBoth, List.of(0, 4), "Spiral Partner -> Together lights both columns");
            var leadToPartner = signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            check(c, leadToPartner, "Bloom Spiral • Beat 3/3 • Spiral (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, leadToPartner, List.of(4), "Spiral Solo -> Partner lights only partner column");
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Center) • Beat 4");
            var keptPartnerAfterCycle = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, keptPartnerAfterCycle, "Bloom Spiral • Beat 2/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, keptPartnerAfterCycle, List.of(4), "Same-slot Kept preserves Partner without mutation");
            var keptLeadAfterCycle = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, keptLeadAfterCycle, "Bloom Spiral • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, keptLeadAfterCycle, List.of(0), "Same-slot Kept preserves Solo after LEAD -> PARTNER cycle");
            // Second Bloom pass plays [Bloom(LEAD->BOTH), Kept Center, Kept BOTH] -> rotated Spiral has [Center, Outer BOTH, Outer BOTH] to test BOTH -> LEAD!
            signal(g, 2, frame, Items.DIAMOND, true);
            signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.DIAMOND, false);
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Center) • Beat 4");
            var bothToLead = signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            check(c, bothToLead, "Bloom Spiral • Beat 2/3 • Spiral (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, bothToLead, List.of(0), "Spiral Together -> Solo lights only lead column");
            var keptTogetherSlot3 = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, keptTogetherSlot3, "Bloom Spiral • Beat 3/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptTogetherSlot3, List.of(0, 4), "Spiral Beat 3 Kept Together");
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Center) • Beat 4");
            g.drain(0);
            var keptTogetherAfterCycle = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, keptTogetherAfterCycle, "Bloom Spiral • Beat 2/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptTogetherAfterCycle, List.of(0, 4), "Same-slot Kept preserves Together after BOTH -> LEAD cycle");
            var observer = g.drain(0);
            c.assertTrue(overlays(observer).isEmpty() && notes(observer).isEmpty()
                && particles(observer, ParticleTypes.END_ROD).isEmpty()
                && particles(observer, ParticleTypes.WAX_OFF).isEmpty()
                && particles(observer, ParticleTypes.DUST).isEmpty(),
                "Only the performer hears and sees the spiral (zero bystander notes, particles, or overlays)");
        }
        c.succeed();
    }

    @GameTest public void bloomSpiralRetainsMidPassReplacementsResetsPassVoicesSilencesRestingPicksAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SpiralScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, i == 2);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, true);
            signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            // Bloom = [Center (3=Rest), Inner PARTNER (4=Rest), Outer TOGETHER (1+5)] -> Spiral = rotated [Inner PARTNER (4=Rest), Outer TOGETHER (1+5), Center (3=Rest)].
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.DIAMOND, false);
            // Visitor, off-hand nautilus, named nautilus, other frame, and empty/ordinary vanilla frame fall back cleanly.
            nautilusLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.NAUTILUS_SHELL));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand nautilus shell rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Bloom Spiral")), "Off-hand nautilus shell never plays the spiral");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.NAUTILUS_SHELL, 1, "Shell"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named nautilus shell rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Bloom Spiral")), "Named nautilus shell never plays the spiral");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.NAUTILUS_SHELL, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Nautilus shell on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Bloom Spiral")), "Spiral stays on its own frame");
            var empty = g.frames.get(2);
            empty.setItem(ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NAUTILUS_SHELL, 2));
            g.drain(2);
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertTrue(empty.getItem().is(Items.NAUTILUS_SHELL) && player.getMainHandItem().getCount() == 1,
                "Plain nautilus shell mounts into an empty frame even while Bloom Spiral is unlocked");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Bloom Spiral")), "Empty frame never plays the spiral");
            int emptyRot = empty.getRotation();
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertValueEqual(empty.getRotation(), (emptyRot + 1) % 8, "Tapping a non-ribbon frame rotates it in vanilla Survival");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Bloom Spiral")), "Ordinary frame tap never triggers Bloom Spiral");
            // Check Beat 1 silent Inner Partner lights partner column (3) -> Spiral cursor sits at Beat 2 (index = 1, non-zero!).
            var silentSpiralPartner = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, silentSpiralPartner, "Bloom Spiral • Beat 1/3 • Kept (Partner) • Beat 4 • Rest");
            foldSparks(c, g, 2, frame, silentSpiralPartner, List.of(3), "Spiral Beat 1 Partner lights only partner column");
            // Play 2 Bloom beats (Kept Center, Bloom Inner PARTNER -> LEAD), then replace Bloom via Beat 3 Mirror:
            // stale bloomPassVoices must clear while Spiral keeps Beat 2 (index = 1) -> then Beat 3 Bloom replaces & resets Spiral to Beat 1!
            signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.DIAMOND, true);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 2, frame, Items.DIAMOND, false);
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 2/3 • Kept (Together) • Beat 1 + 5", a, b);
            signal(g, 2, frame, Items.DIAMOND, false);
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 3/3 • Kept (Center) • Beat 3");
            // With 2 Bloom beats played on [0,1,2,3,4], prepare [4,3,0,1,2] through Lapis while Spiral sits at Beat 2, then Beat 3 Bloom replaces & resets Spiral to Beat 1!
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 0);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 2/3 • Kept (Together) • Beat 1 + 5", a, b);
            signal(g, 2, frame, Items.DIAMOND, false);
            // Cursor reset from Beat 3 to Beat 1 on [0,1,2,3,4]: Beat 1 is Inner Partner (Beat 4 = Rest) — wait: Mirror [Outer Together, Inner PARTNER, Center] reversed in Bloom was [Center, Inner PARTNER, Outer Together],
            // and 2nd Mirror was [Center, Inner PARTNER, Outer Together] -> Bloom was [Outer Together, Inner PARTNER, Center]? NO: Mirror was [Outer TOGETHER, Inner PARTNER, Center] -> Prismarine x3 was [Center, Inner PARTNER, Outer TOGETHER] -> Bloom Beat 1 = Center, Beat 2 = Inner PARTNER -> Beat 3 = Outer TOGETHER -> Spiral Beat 1 = Inner PARTNER (Beat 4 • Rest)!
            var cleanBeat1 = signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            check(c, cleanBeat1, "Bloom Spiral • Beat 1/3 • Kept (Partner) • Beat 4 • Rest");
            foldSparks(c, g, 2, frame, cleanBeat1, List.of(3), "Cleared bloomPassVoices gives Inner Partner Beat 4 (col 3) instead of stale Solo Beat 2");
            // Advance P2 through Emerald + Prismarine on [4,3,0,1,2] (Bloom = [Center(1=a,b), Inner(Rest), Outer PARTNER(3=Rest)]), advance P1 through Prismarine on [0,1,2,3,4] (Bloom = [Center(3=Rest), Inner(2+4=Together), Outer(1=Solo)]),
            // then INTERLEAVE P2 and P1 Diamond taps before Spiral unlock!
            for (boolean piv : List.of(true, false, false)) signal(g, 2, frame, Items.EMERALD, piv);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.PRISMARINE_SHARD, false);
            // Interleaved Diamond capture:
            signal(g, 2, frame, Items.DIAMOND, true);
            signal(g, 1, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 1, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 1, frame, Items.DIAMOND, false);
            // P2 Spiral = [Inner(Rest), Outer PARTNER(3=Rest), Center(1=a,b)]; P1 Spiral = [Inner Together(2+4), Outer Solo(1=a,b), Center(3=Rest)].
            signal(g, 2, frame, Items.NAUTILUS_SHELL, false);
            var restingPartnerToBoth = signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            check(c, restingPartnerToBoth, "Bloom Spiral • Beat 2/3 • Spiral (Together) • Beat 5 + 3", a, b);
            foldSparks(c, g, 2, frame, restingPartnerToBoth, List.of(0, 4), "Spiral resting Partner -> Together lights both columns");
            check(c, signal(g, 1, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Together) • Beat 2 + 4");
            var soundSpiralCenter = signal(g, 2, frame, Items.NAUTILUS_SHELL, true);
            check(c, soundSpiralCenter, "Bloom Spiral • Beat 3/3 • Spiral (Center) • Beat 1", a, b);
            foldSparks(c, g, 2, frame, soundSpiralCenter, List.of(2), "Spiral Center plays sounding Beat 1 once");
            check(c, signal(g, 1, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 2/3 • Kept (Solo) • Beat 1 • ", a, b);
            // Partial Signal Hocket retains P2 Spiral; P1 Stitch Signals restart leaves P2 intact.
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Solo) • Beat 4 • ");
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            nautilusLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 2/3 • Kept (Partner) • Beat 3 • Rest");
            // Beat 5 of Signal Hocket clears Spiral; re-unlocking needs 3 fresh Diamond beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            nautilusLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 2, frame, Items.DIAMOND, false);
            signal(g, 2, frame, Items.DIAMOND, false);
            nautilusLocked(c, g, 2, frame, "after two fresh Bloom beats");
            signal(g, 2, frame, Items.DIAMOND, false);
            check(c, signal(g, 2, frame, Items.NAUTILUS_SHELL, false), "Bloom Spiral • Beat 1/3 • Kept (Solo) • Beat 2");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            nautilusLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void mirrorBloomLocksUntilThirdMirrorBeatCapturesReversedVoicesAndCyclesTriadWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "BloomMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float sharedPitch = NoteBlock.getPitchFromNote(shared.note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (boolean flip : List.of(false, true, false)) signal(g, 2, frame, Items.GOLD_INGOT, flip);
            for (boolean back : List.of(false, true, true, false, true, false)) signal(g, 2, frame, Items.IRON_INGOT, back);
            for (boolean accent : List.of(true, false, true)) signal(g, 2, frame, Items.QUARTZ, accent);
            for (boolean hush : List.of(false, false, true)) signal(g, 2, frame, Items.LAPIS_LAZULI, hush);
            for (boolean piv : List.of(true, false, false)) signal(g, 2, frame, Items.EMERALD, piv);
            // Mirror Pass 1 plays [Mirror(PARTNER->LEAD), Kept(Center), Mirror(LEAD->PARTNER)],
            // locking Bloom only on Beat 3/3 and capturing reversed [Outer PARTNER, Center, Outer LEAD].
            diamondLocked(c, g, 2, frame, "before any Mirror beat");
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, true), "Pivot Mirror • Beat 1/3 • Mirror (Solo) • Beat 1 • ", high, low);
            diamondLocked(c, g, 2, frame, "after one Mirror beat");
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 2/3 • Kept (Center) • Beat 4");
            diamondLocked(c, g, 2, frame, "after two Mirror beats");
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, true), "Pivot Mirror • Beat 3/3 • Mirror (Partner) • Beat 2 • ", sharedPitch, third);
            // Bloom Kept replays reversed [Outer PARTNER (Beat 2), Center (Beat 4), Outer LEAD (Beat 1)].
            int rotation = frame.getRotation();
            var bBeat1 = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, bBeat1, "Mirror Bloom • Beat 1/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked bloom leaves the frame in place");
            foldSparks(c, g, 2, frame, bBeat1, List.of(4), "Bloom Beat 1 Kept Partner lights only partner column");
            var bBeat2 = signal(g, 2, frame, Items.DIAMOND, true);
            check(c, bBeat2, "Mirror Bloom • Beat 2/3 • Bloom (Center) • Beat 4");
            c.assertTrue(overlays(bBeat2).stream().anyMatch(s -> s.contains("Rest")), "A silent bloom center stays a rest");
            foldSparks(c, g, 2, frame, bBeat2, List.of(2), "Bloom Beat 2 Center");
            var bBeat3 = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, bBeat3, "Mirror Bloom • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, bBeat3, List.of(0), "Bloom Beat 3 Kept Solo lights only lead column");
            // Sneak-tap cycles PARTNER -> LEAD and LEAD -> BOTH without mutating captured bloomVoices.
            var partnerToLead = signal(g, 2, frame, Items.DIAMOND, true);
            check(c, partnerToLead, "Mirror Bloom • Beat 1/3 • Bloom (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, partnerToLead, List.of(0), "Bloom Partner -> Solo lights lead column");
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Center) • Beat 4");
            var leadToBoth = signal(g, 2, frame, Items.DIAMOND, true);
            check(c, leadToBoth, "Mirror Bloom • Beat 3/3 • Bloom (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, leadToBoth, List.of(0, 4), "Bloom Solo -> Together lights both columns");
            var keptPartnerAfterCycle = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, keptPartnerAfterCycle, "Mirror Bloom • Beat 1/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, keptPartnerAfterCycle, List.of(4), "Next Kept preserves Partner without mutation");
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Center) • Beat 4");
            var keptLeadAfterCycle = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, keptLeadAfterCycle, "Mirror Bloom • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, keptLeadAfterCycle, List.of(0), "Next Kept at same slot preserves Solo after LEAD -> BOTH cycle");
            // Second Pivot -> Mirror pass captures [Outer BOTH, Center, Outer PARTNER] -> reversed Bloom [PARTNER, Center, BOTH] tests BOTH -> PARTNER cycle!
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, true);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Center) • Beat 4");
            var bothToPartner = signal(g, 2, frame, Items.DIAMOND, true);
            check(c, bothToPartner, "Mirror Bloom • Beat 3/3 • Bloom (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, bothToPartner, List.of(4), "Bloom Together -> Partner lights only partner column");
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Center) • Beat 4");
            g.drain(0);
            var keptTogetherAfterCycle = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, keptTogetherAfterCycle, "Mirror Bloom • Beat 3/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptTogetherAfterCycle, List.of(0, 4), "Next Kept preserves Together after Bloom cycle");
            var observer = g.drain(0);
            c.assertTrue(overlays(observer).isEmpty() && notes(observer).isEmpty()
                && particles(observer, ParticleTypes.END_ROD).isEmpty()
                && particles(observer, ParticleTypes.WAX_OFF).isEmpty()
                && particles(observer, ParticleTypes.DUST).isEmpty(),
                "Only the performer hears and sees the bloom (zero bystander notes, particles, or overlays)");
        }
        c.succeed();
    }

    @GameTest public void mirrorBloomRetainsMidPassReplacementsResetsPassVoicesSilencesRestingPicksAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "BloomScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, i == 2);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            // Pivot [Outer Together (1+5), Inner Partner (4=Rest), Center (3=Rest)] -> Mirror Kept x3 -> Bloom captures reversed [Center (3=Rest), Inner Partner (4=Rest), Outer Together (1+5)].
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, true);
            signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            // Visitor, off-hand diamond, named diamond, other frame, and empty/ordinary vanilla frame fall back cleanly.
            diamondLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.DIAMOND));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand diamond rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Mirror Bloom")), "Off-hand diamond never plays the bloom");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.DIAMOND, 1, "Gem"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named diamond rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Mirror Bloom")), "Named diamond never plays the bloom");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.DIAMOND, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Diamond on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Mirror Bloom")), "Bloom stays on its own frame");
            var empty = g.frames.get(2);
            empty.setItem(ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND, 2));
            g.drain(2);
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertTrue(empty.getItem().is(Items.DIAMOND) && player.getMainHandItem().getCount() == 1,
                "Plain diamond mounts into an empty frame even while Mirror Bloom is unlocked");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Mirror Bloom")), "Empty frame never plays the bloom");
            int emptyRot = empty.getRotation();
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertValueEqual(empty.getRotation(), (emptyRot + 1) % 8, "Tapping a non-ribbon frame rotates it in vanilla Survival");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Mirror Bloom")), "Ordinary frame tap never triggers Mirror Bloom");
            // Beat 1 Center Rest + Beat 2 Inner Partner (Beat 4 = Rest, lights partner col 3) -> cursor sits at Beat 3 (index = 2, non-zero!).
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Center) • Beat 3");
            var silentBloomPartner = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, silentBloomPartner, "Mirror Bloom • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            foldSparks(c, g, 2, frame, silentBloomPartner, List.of(3), "Bloom Beat 2 Partner lights only partner column");
            // Play 2 Mirror beats, then replace Mirror via Beat 3 Pivot: stale mirrorPassVoices clear while Bloom keeps Beat 3 (index = 2).
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 3/3 • Kept (Together) • Beat 1 + 5", a, b);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Center) • Beat 3");
            // With 2 Mirror beats played on [0,1,2,3,4], build [4,3,0,1,2] through Lapis while Bloom sits at Beat 2, then Beat 3 Mirror replaces & resets Bloom to Beat 1!
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 0);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            // Cursor reset from Beat 3 back to Beat 1 on [0,1,2,3,4] -> Beat 1 is Center (Beat 3), Beat 2 is Together (Beat 2 + 4, cols 1 & 3) proving stale Inner PARTNER did not leak.
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Center) • Beat 3");
            var staleCleanBeat2 = signal(g, 2, frame, Items.DIAMOND, false);
            check(c, staleCleanBeat2, "Mirror Bloom • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            foldSparks(c, g, 2, frame, staleCleanBeat2, List.of(1, 3), "Cleared mirrorPassVoices gives Together Beat 2 + 4 instead of stale Partner Beat 4");
            // Advance player 2 through Emerald on [4,3,0,1,2], advance player 1 through Emerald on [0,1,2,3,4], then INTERLEAVE both players' Prismarine taps before Bloom!
            for (boolean piv : List.of(true, false, false)) signal(g, 2, frame, Items.EMERALD, piv);
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.COPPER_INGOT, i == 1);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.EMERALD, false);
            // Interleave Prismarine taps: P2 unlocks [Center(1=a,b), Inner Rest, Outer PARTNER(3=Rest)] while P1 unlocks [Center(3=Rest), Inner Together(2+4), Outer Solo(1)].
            signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            signal(g, 1, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 1, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 1, frame, Items.PRISMARINE_SHARD, false);
            var soundBloomCenter = signal(g, 2, frame, Items.DIAMOND, true);
            check(c, soundBloomCenter, "Mirror Bloom • Beat 1/3 • Bloom (Center) • Beat 1", a, b);
            foldSparks(c, g, 2, frame, soundBloomCenter, List.of(2), "Bloom Center plays sounding Beat 1 once");
            check(c, signal(g, 1, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Center) • Beat 3");
            signal(g, 2, frame, Items.DIAMOND, false);
            var restingLeadLoop = signal(g, 2, frame, Items.DIAMOND, true);
            check(c, restingLeadLoop, "Mirror Bloom • Beat 3/3 • Bloom (Together) • Beat 5 + 3", a, b);
            foldSparks(c, g, 2, frame, restingLeadLoop, List.of(0, 4), "Bloom resting Partner -> Together lights both columns");
            // Partial Signal Hocket retains player 2's Bloom [4,3,0,1,2]; finish interleaved player 1 + restart checks.
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Center) • Beat 1", a, b);
            check(c, signal(g, 1, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            diamondLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 2/3 • Kept (Solo) • Beat 4");
            // Beat 5 of Signal Hocket clears Bloom; re-unlocking needs 3 fresh Prismarine beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            diamondLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            diamondLocked(c, g, 2, frame, "after two fresh Mirror beats");
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, signal(g, 2, frame, Items.DIAMOND, false), "Mirror Bloom • Beat 1/3 • Kept (Center) • Beat 3");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            diamondLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void pivotMirrorLocksUntilThirdPivotBeatCapturesVoicesAndMirrorsWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "MirrorMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float sharedPitch = NoteBlock.getPitchFromNote(shared.note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (boolean flip : List.of(false, true, false)) signal(g, 2, frame, Items.GOLD_INGOT, flip);
            for (boolean back : List.of(false, true, true, false, true, false)) signal(g, 2, frame, Items.IRON_INGOT, back);
            for (boolean accent : List.of(true, false, true)) signal(g, 2, frame, Items.QUARTZ, accent);
            // Refrain pass [Outer Together, Center, Outer Solo] unlocks Pivot.
            for (boolean hush : List.of(false, false, true)) signal(g, 2, frame, Items.LAPIS_LAZULI, hush);
            prismarineLocked(c, g, 2, frame, "before any Pivot beat");
            check(c, signal(g, 2, frame, Items.EMERALD, true), "Refrain Pivot • Beat 1/3 • Pivot (Partner) • Beat 2 • ", sharedPitch, third);
            prismarineLocked(c, g, 2, frame, "after one Pivot beat");
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 2/3 • Kept (Center) • Beat 4");
            prismarineLocked(c, g, 2, frame, "after two Pivot beats");
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            // Mirror Pass 1 captures [Outer PARTNER (Beat 2), Center (Beat 4), Outer LEAD (Beat 1)].
            int rotation = frame.getRotation();
            var mBeat1 = signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, mBeat1, "Pivot Mirror • Beat 1/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked mirror leaves the frame in place");
            foldSparks(c, g, 2, frame, mBeat1, List.of(4), "Mirror Beat 1 Kept Partner lights only partner column");
            var mBeat2 = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, mBeat2, "Pivot Mirror • Beat 2/3 • Mirror (Center) • Beat 4");
            c.assertTrue(overlays(mBeat2).stream().anyMatch(s -> s.contains("Rest")), "A silent mirror center stays a rest");
            foldSparks(c, g, 2, frame, mBeat2, List.of(2), "Mirror Beat 2 Center");
            var mBeat3 = signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, mBeat3, "Pivot Mirror • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, mBeat3, List.of(0), "Mirror Beat 3 Kept Solo lights only lead column");
            // Sneak-tapping swaps PARTNER -> LEAD and LEAD -> PARTNER without mutating captured mirrorVoices.
            var swapToLead = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, swapToLead, "Pivot Mirror • Beat 1/3 • Mirror (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, swapToLead, List.of(0), "Mirror Partner -> Solo lights lead column");
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 2/3 • Kept (Center) • Beat 4");
            var swapToPartner = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, swapToPartner, "Pivot Mirror • Beat 3/3 • Mirror (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, swapToPartner, List.of(4), "Mirror Solo -> Partner lights partner column");
            var keptPartnerAgain = signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, keptPartnerAgain, "Pivot Mirror • Beat 1/3 • Kept (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, keptPartnerAgain, List.of(4), "Next Kept loop preserves Partner without mutation");
            // Finish a second Pivot pass capturing BOTH (Together), Center, PARTNER -> Beat 1 Mirror stays Together across the fold!
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, true);
            signal(g, 2, frame, Items.EMERALD, true);
            var keptTogether = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, keptTogether, "Pivot Mirror • Beat 1/3 • Mirror (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptTogether, List.of(0, 4), "Mirror on Both stays Together symmetrically");
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 2/3 • Kept (Center) • Beat 4");
            var mirroredThird = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, mirroredThird, "Pivot Mirror • Beat 3/3 • Mirror (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, mirroredThird, List.of(0), "Mirror Partner -> Solo on repeated Outer");
            var observer = g.drain(0);
            c.assertTrue(notes(observer).isEmpty() && particles(observer, ParticleTypes.END_ROD).isEmpty(),
                "Only the performer hears and sees the mirror");
        }
        c.succeed();
    }

    @GameTest public void pivotMirrorRetainsMidPassReplacementsResetsPassVoicesSilencesRestingPicksAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "MirrorScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, i == 2);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            // Pivot 1: Outer Together (1 + 5), Inner Partner (4 = Rest), Center (3 = Rest) -> unlocks Mirror 1.
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            check(c, signal(g, 2, frame, Items.EMERALD, true), "Refrain Pivot • Beat 2/3 • Pivot (Partner) • Beat 4 • Rest");
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 3/3 • Kept (Center) • Beat 3");
            // Visitor without Stitch Signals, off-hand prismarine shard, named prismarine shard, and other frames fall through to vanilla rotation.
            prismarineLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.PRISMARINE_SHARD));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand prismarine shard rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Pivot Mirror")), "Off-hand prismarine shard never plays the mirror");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.PRISMARINE_SHARD, 1, "Shard"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named prismarine shard rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Pivot Mirror")), "Named prismarine shard never plays the mirror");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.PRISMARINE_SHARD, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Prismarine shard on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Pivot Mirror")), "Mirror stays on its own frame");
            // Survival fallback on an empty frame (ribbon == null): mounts one shard cleanly and rotates on the next tap.
            var empty = g.frames.get(2);
            empty.setItem(ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PRISMARINE_SHARD, 2));
            g.drain(2);
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertTrue(empty.getItem().is(Items.PRISMARINE_SHARD) && player.getMainHandItem().getCount() == 1,
                "Plain shard mounts into an empty frame even while Pivot Mirror is unlocked");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Pivot Mirror")), "Empty frame never plays the mirror");
            int emptyRot = empty.getRotation();
            GalleryTrailGameTests.visit(player, empty, false);
            c.assertValueEqual(empty.getRotation(), (emptyRot + 1) % 8, "Tapping a non-ribbon frame rotates it in vanilla Survival");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Pivot Mirror")), "Ordinary frame tap never triggers Pivot Mirror");
            // Advance Mirror 1 to Beat 3 (index = 2, non-zero!) and verify empty Inner Partner sparks on partner column (slot 3).
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            var silentMirrorPartner = signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, silentMirrorPartner, "Pivot Mirror • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            foldSparks(c, g, 2, frame, silentMirrorPartner, List.of(3), "Mirror Beat 2 Partner lights only partner column");
            // Play 2 Pivot beats (starting with Kept), then replace Pivot via Beat 3 Refrain: stale pivotPassVoices must clear, while Mirror keeps beat 3.
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.EMERALD, true);
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 3/3 • Kept (Center) • Beat 3");
            signal(g, 2, frame, Items.EMERALD, false);
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            // With 2 Pivot beats played on order [0,1,2,3,4], build [4,3,0,1,2] through Echo Cadence (Mirror stays on Beat 2 of [0,1,2,3,4]),
            // then finish Pivot beat 3 on [0,1,2,3,4] while Mirror sits at Beat 3 -> Mirror replaces and resets cursor to Beat 1!
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, i == 0);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 2/3 • Kept (Partner) • Beat 4 • Rest");
            signal(g, 2, frame, Items.EMERALD, false);
            // Cursor reset from Beat 3 back to Beat 1 with new Mirror pass [Outer PARTNER (Beat 5), Inner BOTH, Center].
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 1/3 • Kept (Partner) • Beat 5 • ", a, b);
            // Cursor is now at Beat 2; finish 3 Lapis + 3 Emerald on [4,3,0,1,2] -> resets cursor back to Beat 1 on new order!
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.EMERALD, true);
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, false);
            // Mirror now sits at Beat 1 on [4,3,0,1,2]: Outer PARTNER (3=Rest, slot 4), Inner (Rest), Center (1=sound, slot 2).
            var mirrorRestPartner = signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            check(c, mirrorRestPartner, "Pivot Mirror • Beat 1/3 • Kept (Partner) • Beat 3 • Rest");
            foldSparks(c, g, 2, frame, mirrorRestPartner, List.of(4), "Kept resting partner on Mirror lights only partner column");
            signal(g, 2, frame, Items.PRISMARINE_SHARD, false);
            var mirrorSoundCenter = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, mirrorSoundCenter, "Pivot Mirror • Beat 3/3 • Mirror (Center) • Beat 1", a, b);
            foldSparks(c, g, 2, frame, mirrorSoundCenter, List.of(2), "Mirror Center still plays sounding Beat 1 once");
            var mirrorSwapRestingToSound = signal(g, 2, frame, Items.PRISMARINE_SHARD, true);
            check(c, mirrorSwapRestingToSound, "Pivot Mirror • Beat 1/3 • Mirror (Solo) • Beat 5 • ", a, b);
            foldSparks(c, g, 2, frame, mirrorSwapRestingToSound, List.of(0), "Mirroring resting partner back to lead restores sounding Beat 5");
            // Partial Signal Hocket (4 Feather taps) retains Mirror [4,3,0,1,2].
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            // Unlock an independent Mirror on the same frame for player 1: [Outer Solo (1), Inner Together (2 + 4), Center (3)].
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.EMERALD, false);
            // Interleave both unlocked players, then restart player 1 without disturbing player 2.
            check(c, signal(g, 1, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 2/3 • Kept (Solo) • Beat 4 • ");
            check(c, signal(g, 1, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            prismarineLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 3/3 • Kept (Center) • Beat 1", a, b);
            // Finishing beat 5 of Signal Hocket clears Mirror; re-unlocking needs 3 fresh Emerald beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            prismarineLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.EMERALD, false);
            prismarineLocked(c, g, 2, frame, "after two fresh Pivot beats");
            signal(g, 2, frame, Items.EMERALD, false);
            check(c, signal(g, 2, frame, Items.PRISMARINE_SHARD, false), "Pivot Mirror • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            prismarineLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void refrainPivotLocksUntilThirdRefrainBeatCapturesPerBeatModesAndPivotsPartnerWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "PivotMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float sharedPitch = NoteBlock.getPitchFromNote(shared.note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            // Pick order 1,5,4,3,2 -> Outer (1,2), Inner (5,3), Center 4. Columns: Outer 0 + 4, Inner 1 + 3, Center 2.
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (boolean flip : List.of(false, true, false)) signal(g, 2, frame, Items.GOLD_INGOT, flip);
            signal(g, 2, frame, Items.IRON_INGOT, false);
            signal(g, 2, frame, Items.IRON_INGOT, true);
            signal(g, 2, frame, Items.IRON_INGOT, true);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", high, low);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 1/3 • Backward (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", high, low);
            // Play Cadence [Outer, Center, Outer] as Accent Together, Kept Center, Accent Together -> Refrain captures [Together, Center, Together].
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 1/3 • Accent (Together) • Beat 1 + 2", high, low, third);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 3/3 • Accent (Together) • Beat 1 + 2", high, low, third);
            // Play Refrain [Outer, Center, Outer] as Kept (Together), Kept (Center), Hushed (Solo): holds distinct per-beat modes on repeated Outer.
            emeraldLocked(c, g, 2, frame, "before any Refrain beat");
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            emeraldLocked(c, g, 2, frame, "after one Refrain beat");
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Center) • Beat 4");
            emeraldLocked(c, g, 2, frame, "after two Refrain beats");
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, true), "Cadence Refrain • Beat 3/3 • Hushed (Solo) • Beat 1 • ", high, low);
            // Pivot starts at beat 1 with [Outer Together (1 + 2), Center (4), Outer Solo (1)].
            int rotation = frame.getRotation();
            var beat1 = signal(g, 2, frame, Items.EMERALD, false);
            check(c, beat1, "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked pivot leaves the frame in place");
            foldSparks(c, g, 2, frame, beat1, List.of(0, 4), "Pivot Beat 1 Kept Together");
            var beat2 = signal(g, 2, frame, Items.EMERALD, true);
            check(c, beat2, "Refrain Pivot • Beat 2/3 • Pivot (Center) • Beat 4");
            c.assertTrue(overlays(beat2).stream().anyMatch(s -> s.contains("Rest")), "A silent pivot center stays a rest");
            foldSparks(c, g, 2, frame, beat2, List.of(2), "Pivot Beat 2 Center");
            var beat3 = signal(g, 2, frame, Items.EMERALD, false);
            check(c, beat3, "Refrain Pivot • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, beat3, List.of(0), "Pivot Beat 3 Kept Solo on repeated Outer");
            // Sneak-tapping Beat 1 pivots onto partner (Beat 2) alone without mutating its recorded Together mode.
            var pivoted = signal(g, 2, frame, Items.EMERALD, true);
            check(c, pivoted, "Refrain Pivot • Beat 1/3 • Pivot (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, pivoted, List.of(4), "Pivoted Beat 1 lights only partner column");
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 2/3 • Kept (Center) • Beat 4");
            var pivotedSolo = signal(g, 2, frame, Items.EMERALD, true);
            check(c, pivotedSolo, "Refrain Pivot • Beat 3/3 • Pivot (Partner) • Beat 2 • ", sharedPitch, third);
            foldSparks(c, g, 2, frame, pivotedSolo, List.of(4), "Pivoted already-Solo Beat 3 plays partner alone");
            var keptAgain = signal(g, 2, frame, Items.EMERALD, false);
            check(c, keptAgain, "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptAgain, List.of(0, 4), "Next Kept loop restores Together");
            var observer = g.drain(0);
            c.assertTrue(notes(observer).isEmpty() && particles(observer, ParticleTypes.END_ROD).isEmpty(),
                "Only the performer hears and sees the pivot");
        }
        c.succeed();
    }

    @GameTest public void refrainPivotRetainsMidPassReplacementsResetsPassModesSilencesRestingPartnerAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "PivotScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, i == 2);
            // Refrain 1: [Outer Together (1 + 5), Inner Together (2 + 4), Center (3)].
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 3/3 • Kept (Center) • Beat 3");
            // Visitor without Stitch Signals, off-hand emerald, named emerald, and other frames fall through to vanilla frame rotation.
            emeraldLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.EMERALD));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand emerald rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Refrain Pivot")), "Off-hand emerald never plays the pivot");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.EMERALD, 1, "Beryl"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named emerald rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Refrain Pivot")), "Named emerald never plays the pivot");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.EMERALD, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Emerald on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Refrain Pivot")), "Pivot stays on its own frame");
            // Pivot 1 Beat 1: Outer Together (1 + 5).
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            // Pivoting Beat 2 drops empty Beat 2 and isolates empty Beat 4 -> Rest with spark only on partner column (index 3); cursor is now beat 3 (index 2).
            var silentPartner = signal(g, 2, frame, Items.EMERALD, true);
            check(c, silentPartner, "Refrain Pivot • Beat 2/3 • Pivot (Partner) • Beat 4 • Rest");
            foldSparks(c, g, 2, frame, silentPartner, List.of(3), "Pivoted empty partner lights only partner column");
            // While Pivot cursor sits at beat 3, play 2 Refrain beats starting with Hushed (false != Pivot beat 1's true), then replace Refrain via Echo Cadence:
            // stale refrainPassModes must reset, and Pivot stays intact on beat 3.
            signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            // One fresh Lapis tap preserves old Pivot beat 3; two fresh Lapis taps play Center (cursor -> 0), then Beat 1 (cursor -> 1, non-zero!).
            signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 3/3 • Kept (Center) • Beat 3");
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            // With 2 Refrain beats played on order [0,1,2,3,4], build a new Echo Cadence with order [4,3,0,1,2] (without completing Quartz):
            // old Pivot still keeps Beat 2, and completing the 3rd Lapis beat captures from refrainOrder [0,1,2,3,4], resetting Pivot cursor to Beat 1!
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 1", a, b);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            // Cursor sits at Beat 3 (index 2 != 0); completing beat 3 of active Refrain replaces Pivot, resets cursor to Beat 1 with Beat 1 Solo, and keeps Beat 5 partner!
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 3/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.EMERALD, true), "Refrain Pivot • Beat 1/3 • Pivot (Partner) • Beat 5 • ", a, b);
            // Now finish 3 Quartz beats + 3 Lapis beats on [4,3,0,1,2] (cursor at Beat 2 -> Beat 3):
            // captures [Outer Together (5=sound, 3=Rest), Inner Solo (4=Rest, 2=Rest), Center (1=sound)], proving cursor reset,
            // sounding lead + resting partner going silent on Pivot without fallback, and sounding Center playing on both Kept and Pivot!
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            var restingPartnerFromSoundingLead = signal(g, 2, frame, Items.EMERALD, true);
            check(c, restingPartnerFromSoundingLead, "Refrain Pivot • Beat 1/3 • Pivot (Partner) • Beat 3 • Rest");
            foldSparks(c, g, 2, frame, restingPartnerFromSoundingLead, List.of(4), "Sounding lead with resting partner lights only partner column when pivoted");
            signal(g, 2, frame, Items.EMERALD, false);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 3/3 • Kept (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 5 + 3", a, b);
            signal(g, 2, frame, Items.EMERALD, false);
            check(c, signal(g, 2, frame, Items.EMERALD, true), "Refrain Pivot • Beat 3/3 • Pivot (Center) • Beat 1", a, b);
            // Leave cursor on beat 1 -> advance once to Beat 2, then finish a second Refrain pass with Beat 1 Kept, Beat 2 Hushed -> cursor resets to Beat 1!
            signal(g, 2, frame, Items.EMERALD, false);
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 2/3 • Kept (Solo) • Beat 4 • ");
            // Partial Signal Hocket (4 Feather beats) retains Pivot [4,3,0,1,2].
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            // Unlock an independent Pivot on the same frame for player 1: [Outer Solo (1), Inner Together (2 + 4), Center (3)].
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.LAPIS_LAZULI, false);
            // Interleave both unlocked players, then restart player 1 without disturbing player 2.
            check(c, signal(g, 1, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 3/3 • Kept (Center) • Beat 1", a, b);
            check(c, signal(g, 1, frame, Items.EMERALD, false), "Refrain Pivot • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            emeraldLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Together) • Beat 5 + 3", a, b);
            // Finishing beat 5 of Signal Hocket clears Pivot; re-unlocking needs 3 fresh Lapis beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            emeraldLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            emeraldLocked(c, g, 2, frame, "after two fresh Refrain beats");
            signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, signal(g, 2, frame, Items.EMERALD, false), "Refrain Pivot • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            emeraldLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void cadenceRefrainLocksUntilThirdCadenceBeatReversesPerBeatModesAndHushesWithoutMutating(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RefrainMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var shared = original.get(3).notes().getLast();
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            // Pick order 1,5,4,3,2 -> Outer (1,2), Inner (5,3), Center 4. Columns: Outer 0 + 4, Inner 1 + 3, Center 2.
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 4");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Together) • Beat 5 + 3");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Solo) • Beat 1", high, low);
            // Walk 1 ends at cursor = 2 (Outer), then Walk 2 records [2, 0, 2] (Outer, Center, Outer).
            signal(g, 2, frame, Items.IRON_INGOT, false);
            signal(g, 2, frame, Items.IRON_INGOT, true);
            signal(g, 2, frame, Items.IRON_INGOT, true);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", high, low);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 1/3 • Backward (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", high, low);
            // Play Cadence [Outer, Center, Outer] as Kept (Solo), Kept (Center), Accent (Together).
            lapisLocked(c, g, 2, frame, "before any Cadence beat");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            lapisLocked(c, g, 2, frame, "after one Cadence beat");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Center) • Beat 4");
            lapisLocked(c, g, 2, frame, "after two Cadence beats");
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 3/3 • Accent (Together) • Beat 1 + 2", high, low, third);
            // Refrain reverses the three-beat pass with distinct per-beat modes on the repeated Outer step: [Outer Together, Center, Outer Solo].
            int rotation = frame.getRotation();
            var beat1 = signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, beat1, "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked refrain leaves the frame in place");
            foldSparks(c, g, 2, frame, beat1, List.of(0, 4), "Refrain Beat 1 Kept Together");
            var beat2 = signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            check(c, beat2, "Cadence Refrain • Beat 2/3 • Hushed (Center) • Beat 4");
            c.assertTrue(overlays(beat2).stream().anyMatch(s -> s.contains("Rest")), "A silent refrain center stays a rest");
            foldSparks(c, g, 2, frame, beat2, List.of(2), "Refrain Beat 2 Hushed Center");
            var beat3 = signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, beat3, "Cadence Refrain • Beat 3/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, beat3, List.of(0), "Refrain Beat 3 Kept Solo on repeated Outer");
            // Hushing Beat 1 suppresses the partner pitch and spark without mutating its recorded Together mode.
            var hushed = signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            check(c, hushed, "Cadence Refrain • Beat 1/3 • Hushed (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, hushed, List.of(0), "Hushed Beat 1 leaves partner dark");
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Center) • Beat 4");
            var hushedSolo = signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            check(c, hushedSolo, "Cadence Refrain • Beat 3/3 • Hushed (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, hushedSolo, List.of(0), "Hushed already-Solo Beat 3 stays Solo");
            var keptAgain = signal(g, 2, frame, Items.LAPIS_LAZULI, false);
            check(c, keptAgain, "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, keptAgain, List.of(0, 4), "Next Kept loop restores Together");
            var observer = g.drain(0);
            c.assertTrue(notes(observer).isEmpty() && particles(observer, ParticleTypes.END_ROD).isEmpty(),
                "Only the performer hears and sees the refrain");
        }
        c.succeed();
    }

    @GameTest public void cadenceRefrainRetainsMidPassReplacementsResetsPassModesAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "RefrainScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            // Cadence 1: [Center (3), Inner Together (2 + 4), Outer Accent Together (1 + 5)].
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 3/3 • Accent (Together) • Beat 1 + 5", a, b);
            // Visitor without Stitch Signals, off-hand lapis, named lapis, and other frames fall through to vanilla frame rotation.
            lapisLocked(c, g, 1, frame, "for a visitor without Stitch Signals");
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.LAPIS_LAZULI));
            int offHandRot = frame.getRotation();
            g.drain(2);
            player.setPos(frame.position().add(0, -1, -1.3));
            player.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.OFF_HAND, Vec3.ZERO, false));
            c.assertValueEqual(frame.getRotation(), (offHandRot + 1) % 8, "Off-hand lapis rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Cadence Refrain")), "Off-hand lapis never plays the refrain");
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.LAPIS_LAZULI, 1, "Azure"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named lapis rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Cadence Refrain")), "Named lapis never plays the refrain");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.LAPIS_LAZULI, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Lapis on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Cadence Refrain")), "Refrain stays on its own frame");
            // Refrain 1 reversed: Beat 1 Outer Together (1 + 5), Beat 2 Inner Together (2 + 4), Beat 3 Center (3).
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            // Play 2 Cadence beats, then replace Echo Cadence via 3 Iron taps; stale cadencePassModes must reset.
            signal(g, 2, frame, Items.QUARTZ, false);
            signal(g, 2, frame, Items.QUARTZ, false);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            signal(g, 2, frame, Items.IRON_INGOT, false);
            signal(g, 2, frame, Items.IRON_INGOT, true);
            signal(g, 2, frame, Items.IRON_INGOT, true);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 3/3 • Kept (Center) • Beat 3");
            // One Quartz tap on the replacement Cadence must not carry the 2 prior beats to replace Refrain.
            signal(g, 2, frame, Items.QUARTZ, false);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 5", a, b);
            // Full Spool [0,1,2,4,3], Spool Coda, Coda Unfold, Unfold Echo, and 4 Feather beats retain Refrain 1.
            for (boolean last : List.of(false, false, false, true, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 5", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            // Leave Refrain 1 on beat 3, then finish a new Quartz pass: cursor resets to beat 1 with [Outer Solo (1), Inner Together (2 + 5), Center (3)].
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.QUARTZ, false);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            // Hushing a resting lead paired with a sounding partner silences the partner completely.
            var hushedRestLead = signal(g, 2, frame, Items.LAPIS_LAZULI, true);
            check(c, hushedRestLead, "Cadence Refrain • Beat 2/3 • Hushed (Solo) • Beat 2 • Rest");
            foldSparks(c, g, 2, frame, hushedRestLead, List.of(1), "Hushed resting lead leaves sounding partner dark");
            // Leave cursor on beat 3 and complete a second Quartz pass on the same Echo Cadence with Beat 3 accented: resets to beat 1 with new mode.
            signal(g, 2, frame, Items.QUARTZ, false);
            signal(g, 2, frame, Items.QUARTZ, false);
            signal(g, 2, frame, Items.QUARTZ, true);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Together) • Beat 1 + 4", a, b);
            // Unlock an independent Refrain on the same frame for player 1: [Outer Solo (1), Inner Together (2 + 4), Center (3)].
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FLINT, false);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.IRON_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.QUARTZ, false);
            // Interleave both unlocked players, then restart player 1 without disturbing player 2.
            check(c, signal(g, 1, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Together) • Beat 2 + 5", a, b);
            check(c, signal(g, 1, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            lapisLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 3/3 • Kept (Center) • Beat 3");
            // Finishing beat 5 of Signal Hocket clears Refrain; re-unlocking needs 3 fresh Quartz beats.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            lapisLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            signal(g, 2, frame, Items.QUARTZ, false);
            signal(g, 2, frame, Items.QUARTZ, false);
            lapisLocked(c, g, 2, frame, "after two fresh Cadence beats");
            signal(g, 2, frame, Items.QUARTZ, false);
            check(c, signal(g, 2, frame, Items.LAPIS_LAZULI, false), "Cadence Refrain • Beat 1/3 • Kept (Solo) • Beat 1 • ", a, b);
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            lapisLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void echoCadenceLocksUntilThirdEchoTapAndReplaysTheWalkKeptOrAccented(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CadenceMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            // Beat 2 shares one pitch with beat 1 and adds a pitch only it plays.
            var shared = original.get(3).notes().getLast();
            c.assertTrue(original.get(0).notes().contains(shared), "Beat 2's first pitch is also in beat 1");
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            // Pick order 1,5,4,3,2 -> Outer (1,2), Inner (5,3), Center 4. Columns: Outer 1 + 5, Inner 2 + 4, Center 3.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", high, low);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 5");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 4");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 4");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Together) • Beat 5 + 3");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Solo) • Beat 1", high, low);
            // Echo records Inner Together and Outer Solo. Cadence stays locked until a full three-tap walk.
            quartzLocked(c, g, 2, frame, "before any Echo tap");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 4");
            quartzLocked(c, g, 2, frame, "after one Echo tap");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 2/3 • Backward (Together) • Beat 5 + 3");
            quartzLocked(c, g, 2, frame, "after two Echo taps");
            // Forward -> Backward -> Backward walks Center, Inner, Center.
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 1/3 • Backward (Center) • Beat 4");
            int rotation = frame.getRotation();
            var beat1 = signal(g, 2, frame, Items.QUARTZ, false);
            check(c, beat1, "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 4");
            c.assertTrue(overlays(beat1).stream().anyMatch(s -> s.contains("Rest")), "A silent center stays a rest");
            c.assertValueEqual(frame.getRotation(), rotation, "An unlocked cadence leaves the frame in place");
            foldSparks(c, g, 2, frame, beat1, List.of(2), "Cadence Center");
            var beat2 = signal(g, 2, frame, Items.QUARTZ, false);
            check(c, beat2, "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 5 + 3");
            foldSparks(c, g, 2, frame, beat2, List.of(1, 3), "Cadence Inner");
            var beat3 = signal(g, 2, frame, Items.QUARTZ, true);
            check(c, beat3, "Echo Cadence • Beat 3/3 • Accent (Center) • Beat 4");
            foldSparks(c, g, 2, frame, beat3, List.of(2), "Accented Center");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 4");
            // A partial new walk (1 and 2 taps) keeps the current cadence and its next beat.
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", high, low);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 5 + 3");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 3/3 • Accent (Center) • Beat 4");
            // The third tap of the new walk (Outer, Center, Inner) lands after two picks of a new spool pass.
            // It still copies the Echo snapshot, so the cadence replays order 1,5,4,3,2 and restarts at beat 1.
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 2/3 • Backward (Together) • Beat 5 + 3");
            var solo = signal(g, 2, frame, Items.QUARTZ, false);
            check(c, solo, "Echo Cadence • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, solo, List.of(0), "Kept Solo leaves the partner dark");
            var center = signal(g, 2, frame, Items.QUARTZ, true);
            check(c, center, "Echo Cadence • Beat 2/3 • Accent (Center) • Beat 4");
            foldSparks(c, g, 2, frame, center, List.of(2), "Accented Center plays once");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Together) • Beat 5 + 3");
            var accent = signal(g, 2, frame, Items.QUARTZ, true);
            check(c, accent, "Echo Cadence • Beat 1/3 • Accent (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, accent, List.of(0, 4), "Accent joins the Solo partner");
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 2/3 • Accent (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Together) • Beat 5 + 3");
            // Accent never rewrites the recorded mode: the Outer beat is Solo again when kept.
            var keptAgain = signal(g, 2, frame, Items.QUARTZ, false);
            check(c, keptAgain, "Echo Cadence • Beat 1/3 • Kept (Solo) • Beat 1 • ", high, low);
            foldSparks(c, g, 2, frame, keptAgain, List.of(0), "Kept Solo after an accent");
            var observer = g.drain(0);
            c.assertTrue(notes(observer).isEmpty() && particles(observer, ParticleTypes.END_ROD).isEmpty(),
                "Only the performer hears and sees the cadence");
        }
        c.succeed();
    }

    @GameTest public void echoCadenceRetainsPartialPassesReplacesOnThirdEchoTapAndClearsOnHocketOrGuest(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CadenceScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            // Pass 1: [0,1,2,3,4] -> Outer Solo (1), Inner Together (2 + 4), Center (3).
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 2 + 4");
            quartzLocked(c, g, 2, frame, "after two Echo taps");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", a, b);
            // Cadence 1 walks Center, Inner, Outer on order [0,1,2,3,4].
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.QUARTZ, 1, "Souvenir"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Named quartz rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Echo Cadence")), "Named quartz never plays the cadence");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.QUARTZ, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Quartz on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Echo Cadence")), "The cadence stays on its own frame");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            // Partial spool refill (2 and 4 picks) keeps the cadence. Its next beat survives each fifth pick.
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, true);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, true);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 1/3 • Accent (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.FLINT, false), "Spool complete", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            // A full new pass [4,3,0,1,2] ends on another fifth pick.
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
            // Partial and complete Spool Coda keep the cadence, even when the third fold replaces Coda Unfold.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 4 + 2");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
            // Partial Coda Unfold keeps the cadence.
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Solo) • Beat 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            // Two taps of a walk on the old Echo also keep the cadence.
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
            // The third Unfold step replaces Echo with [4,3,0,1,2] and drops the unfinished walk. The cadence stays.
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Together) • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            // One tap on the new Echo starts a fresh walk; carrying the old two taps would replace the cadence here.
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            // Partial Signal Hocket (2 and 4 beats) keeps the cadence.
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 1/3 • Accent (Center) • Beat 3");
            // Two more Echo taps finish the walk Center, Inner, Center on the new order (Inner Solo, Outer Together).
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 2/3 • Backward (Solo) • Beat 4");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 1/3 • Backward (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Solo) • Beat 4 • ");
            // Guest isolation: visitor 1 has no cadence, and the owner's next beat is unchanged.
            int guestRot = frame.getRotation();
            var guest = signal(g, 1, frame, Items.QUARTZ, false);
            c.assertValueEqual(frame.getRotation(), (guestRot + 1) % 8, "Guest quartz rotates the frame");
            c.assertTrue(overlays(guest).stream().noneMatch(s -> s.contains("Echo Cadence")), "Each performer earns their own cadence");
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 3/3 • Accent (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, true), "Echo Cadence • Beat 2/3 • Accent (Together) • Beat 4 + 2");
            // Finishing the Hocket on beat 5 clears the cadence. Re-unlocking needs a full Echo walk again.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            quartzLocked(c, g, 2, frame, "after a new five-beat Hocket");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            signal(g, 2, frame, Items.IRON_INGOT, false);
            signal(g, 2, frame, Items.IRON_INGOT, false);
            quartzLocked(c, g, 2, frame, "after two taps of a fresh walk");
            signal(g, 2, frame, Items.IRON_INGOT, false);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            // A fresh Stitch Signals round clears the cadence.
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            quartzLocked(c, g, 2, frame, "after a fresh Stitch Signals round");
        }
        c.succeed();
    }

    @GameTest public void echoCadenceCapturesFromEchoOrderMidUnfoldAndIsolatesTwoUnlockedPlayers(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CadenceDual")) {
            var frame = g.frames.getFirst();
            mountSignalRibbon(g, c);
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            // Echo 1 for player 2: order [0, 1, 2, 3, 4], Inner Together (Beat 2 + 4), Outer Solo (Beat 1).
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            // Replace Coda and Coda Unfold with [4, 3, 0, 1, 2] and play 2 Gold steps (flipping Inner -> Solo) without completing Step 3.
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 4 + 2");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Solo) • Beat 4");
            // Completing a 3-tap Iron walk before the 3rd Gold tap must capture echoOrder/echoInnerTogether, not unfoldOrder/unfoldInnerPlayedTogether.
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.IRON_INGOT, false);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
            // Unlock a distinct walk on the same frame for player 1: order [4, 3, 0, 1, 2], Inner Solo, walk [0, 1, 0].
            finishSignals(g, 1, frame, c);
            for (int i = 0; i < 5; i++) signal(g, 1, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 1, frame, Items.FLINT, last);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 3", a, b);
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 4");
            check(c, signal(g, 1, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 1", a, b);
            for (int i = 0; i < 3; i++) signal(g, 1, frame, Items.GOLD_INGOT, false);
            signal(g, 1, frame, Items.IRON_INGOT, false);
            signal(g, 1, frame, Items.IRON_INGOT, true);
            signal(g, 1, frame, Items.IRON_INGOT, true);
            // Interleave Quartz playback between both unlocked players, then restart player 1 without disturbing player 2's beat cursor.
            check(c, signal(g, 1, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 1/3 • Kept (Center) • Beat 3");
            check(c, signal(g, 1, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Solo) • Beat 4");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 2/3 • Kept (Together) • Beat 2 + 4");
            signal(g, 1, frame, Items.AMETHYST_SHARD, false);
            quartzLocked(c, g, 1, frame, "after player 1 restarts Stitch Signals");
            check(c, signal(g, 2, frame, Items.QUARTZ, false), "Echo Cadence • Beat 3/3 • Kept (Solo) • Beat 1", a, b);
        }
        c.succeed();
    }

    @GameTest public void unfoldEchoLocksUntilThirdUnfoldStepPlaysRecordedModesBidirectionallyAndDeduplicatesPitches(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "EchoMode")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            // Beat 2 shares one pitch with beat 1 and adds a pitch only it plays.
            var shared = original.get(3).notes().getLast();
            c.assertTrue(original.get(0).notes().contains(shared), "Beat 2's first pitch is also in beat 1");
            var unique = java.util.Arrays.stream(StarLoom.Chart.values())
                .filter(n -> !original.get(0).notes().contains(n)).findFirst().orElseThrow();
            var partner = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(shared, unique));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), partner, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            float third = NoteBlock.getPitchFromNote(unique.note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            // Pick order 1,5,4,3,2 -> Outer (1,2), Inner (5,3), Center 4.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", high, low);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 5");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 4");
            int rotation = frame.getRotation();
            var beforeUnfold = signal(g, 2, frame, Items.IRON_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain iron rotates frame before Coda Unfold completes");
            c.assertTrue(overlays(beforeUnfold).stream().noneMatch(s -> s.contains("Unfold Echo")), "Locked before unfold step 1");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 4");
            rotation = frame.getRotation();
            c.assertTrue(overlays(signal(g, 2, frame, Items.IRON_INGOT, false)).stream().noneMatch(s -> s.contains("Unfold Echo")),
                "Locked after unfold step 1");
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain iron rotates after unfold step 1");
            // Flip Inner and Outer to Together during Coda Unfold; Unfold Echo must lock until step 3 finishes.
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Together) • Beat 5 + 3");
            rotation = frame.getRotation();
            c.assertTrue(overlays(signal(g, 2, frame, Items.IRON_INGOT, false)).stream().noneMatch(s -> s.contains("Unfold Echo")),
                "Locked after unfold step 2");
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain iron rotates after unfold step 2");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 3/3 • Flipped (Together) • Beat 1 + 2", high, low, third);
            // Forward cycle: Step 1 -> 2 -> 3 -> 1. Each pitch of the outer pair sounds exactly once.
            // Columns follow pick order 1,5,4,3,2, so Center is column 3, Inner is columns 2 + 4, Outer is columns 1 + 5.
            rotation = frame.getRotation();
            var step1 = signal(g, 2, frame, Items.IRON_INGOT, false);
            check(c, step1, "Unfold Echo • Step 1/3 • Forward (Center) • Beat 4");
            c.assertTrue(overlays(step1).stream().anyMatch(s -> s.contains("Rest")), "Silent center stays a rest");
            c.assertValueEqual(frame.getRotation(), rotation, "Unlocked Unfold Echo leaves frame in place");
            foldSparks(c, g, 2, frame, step1, List.of(2), "Echo Center");
            var step2 = signal(g, 2, frame, Items.IRON_INGOT, false);
            check(c, step2, "Unfold Echo • Step 2/3 • Forward (Together) • Beat 5 + 3");
            c.assertTrue(overlays(step2).stream().anyMatch(s -> s.contains("Rest")), "Together rest pair stays silent");
            foldSparks(c, g, 2, frame, step2, List.of(1, 3), "Echo Inner");
            var step3 = signal(g, 2, frame, Items.IRON_INGOT, false);
            check(c, step3, "Unfold Echo • Step 3/3 • Forward (Together) • Beat 1 + 2", high, low, third);
            foldSparks(c, g, 2, frame, step3, List.of(0, 4), "Echo Outer");
            // Backward cycle from cursor 0: Step 1 -> wraps to Step 3 -> Step 2 -> Step 1 -> forward to Step 2.
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 1/3 • Backward (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 3/3 • Backward (Together) • Beat 1 + 2", high, low, third);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 2/3 • Backward (Together) • Beat 5 + 3");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 4");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 5 + 3");
        }
        c.succeed();
    }

    @GameTest public void unfoldEchoRetainsPartialPassesReplacesOnThirdStepAndClearsOnHocketOrGuest(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "EchoScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            // Pass 1: [0,1,2,3,4] -> Outer Solo (1), Inner Together (2+4), Center (3).
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 3");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 2/3 • Kept (Together) • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Solo) • Beat 1", a, b);
            // Modified iron ingot and other frames fall through to vanilla rotation without advancing or losing echo.
            var player = g.players.get(2);
            player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.IRON_INGOT, 1, "Souvenir"));
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Modified iron rotates frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Unfold Echo")), "Modified iron never triggers Unfold Echo");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.IRON_INGOT, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Iron on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Unfold Echo")), "Other frames do not play anchored echo");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            // Partial Hocket Spool refill (2 and 4 picks) retains echoOrder, recorded modes, and cursor.
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, true);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 2 + 4");
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, true);
            // Step backward from Outer so the cursor rests on Inner across the fifth pick.
            check(c, signal(g, 2, frame, Items.IRON_INGOT, true), "Unfold Echo • Step 3/3 • Backward (Solo) • Beat 1", a, b);
            // The fifth pick finishes refill [4,3,2,1,0]. Echo resumes on Inner instead of resetting to Center.
            check(c, signal(g, 2, frame, Items.FLINT, false), "Spool complete", a, b);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 2 + 4");
            // A full new pass [4,3,0,1,2] ends on another fifth pick. Echo resumes on Outer.
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", a, b);
            // Partial 1 and 2 coda folds on the new pass retain echo.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 4 + 2");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 2 + 4");
            // Even completing Fold 3 (replacing Coda Unfold) retains Echo until all 3 Unfold steps complete.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", a, b);
            // Partial Coda Unfold (1 and 2 steps with flipped Inner Solo) retains Echo.
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Solo) • Beat 4");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Together) • Beat 2 + 4");
            // Partial Signal Hocket (2 and 4 feather beats) also retains Echo (cursor currently at 2).
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Solo) • Beat 1", a, b);
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            // Completing Unfold Step 3 replaces Echo with [4,3,0,1,2] (Inner Solo, Outer Together) and resets echoCursor = 0.
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Together) • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 2/3 • Forward (Solo) • Beat 4");
            // Guest isolation: visitor 1 cannot play visitor 2's Unfold Echo, and owner's Step 3/3 stays intact.
            int guestRot = frame.getRotation();
            var guest = signal(g, 1, frame, Items.IRON_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (guestRot + 1) % 8, "Guest iron rotates frame instead of playing echo");
            c.assertTrue(overlays(guest).stream().noneMatch(s -> s.contains("Unfold Echo")), "Each performer earns their own Unfold Echo");
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 3/3 • Forward (Together) • Beat 5 + 3", a, b);
            // Completing the pending Signal Hocket on Beat 5/5 immediately clears Unfold Echo.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            int rotAfterHocket = frame.getRotation();
            var cleared = signal(g, 2, frame, Items.IRON_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotAfterHocket + 1) % 8, "Finished new hocket clears Unfold Echo");
            c.assertTrue(overlays(cleared).stream().noneMatch(s -> s.contains("Unfold Echo")), "No Unfold Echo after beat 5/5");
            // Re-unlock Echo, then verify starting a fresh Stitch Signals round also clears Unfold Echo.
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.GOLD_INGOT, false);
            check(c, signal(g, 2, frame, Items.IRON_INGOT, false), "Unfold Echo • Step 1/3 • Forward (Center) • Beat 3");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            int rotAfterReset = frame.getRotation();
            var afterReset = signal(g, 2, frame, Items.IRON_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotAfterReset + 1) % 8, "Fresh Stitch Signals round clears Unfold Echo");
            c.assertTrue(overlays(afterReset).stream().noneMatch(s -> s.contains("Unfold Echo")), "No Unfold Echo after Stitch Signals reset");
        }
        c.succeed();
    }

    @GameTest public void codaUnfoldReversesFinishedFoldsKeepsOrFlipsPairsAndDeduplicatesSharedPitches(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CodaUnfold")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches();
            var solo = new RibbonKeepsake.Stitch(original.get(3).source(), original.get(3).lane(),
                original.get(3).role(), List.of(original.get(3).notes().getLast()));
            frame.setItem(new RibbonKeepsake(ribbon.voice(),
                List.of(original.get(0), solo, original.get(1), original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (boolean last : List.of(false, true, true, true, false)) signal(g, 2, frame, Items.FLINT, last);
            // Pick order 1,5,4,3,2 -> Outer (1,2), Inner (5,3), Center 4.
            int rotation = frame.getRotation();
            var beforeFolds = signal(g, 2, frame, Items.GOLD_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain gold rotates frame before Spool Coda");
            c.assertTrue(overlays(beforeFolds).stream().noneMatch(s -> s.contains("Coda Unfold")), "Locked before fold 1");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 1 + 2", high, low);
            rotation = frame.getRotation();
            c.assertTrue(overlays(signal(g, 2, frame, Items.GOLD_INGOT, false)).stream().noneMatch(s -> s.contains("Coda Unfold")),
                "Locked after fold 1");
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain gold rotates after fold 1");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 5");
            rotation = frame.getRotation();
            c.assertTrue(overlays(signal(g, 2, frame, Items.GOLD_INGOT, false)).stream().noneMatch(s -> s.contains("Coda Unfold")),
                "Locked after fold 2");
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain gold rotates after fold 2");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 4");
            rotation = frame.getRotation();
            var step1 = signal(g, 2, frame, Items.GOLD_INGOT, false);
            check(c, step1, "Coda Unfold • Step 1/3 • Center • Beat 4");
            c.assertTrue(overlays(step1).stream().anyMatch(s -> s.contains("Rest")), "Silent center stays a rest");
            c.assertValueEqual(frame.getRotation(), rotation, "Unlocked Coda Unfold leaves frame in place");
            c.assertValueEqual(particles(step1, ParticleTypes.END_ROD).size(), 1, "Center sparks once");
            c.assertTrue(particles(step1, ParticleTypes.WAX_OFF).size() >= 5, "All five columns emit wax sparks");
            var step2 = signal(g, 2, frame, Items.GOLD_INGOT, false);
            check(c, step2, "Coda Unfold • Step 2/3 • Kept (Solo) • Beat 5");
            c.assertTrue(overlays(step2).stream().anyMatch(s -> s.contains("Rest")), "Solo rest stays silent");
            var step3 = signal(g, 2, frame, Items.GOLD_INGOT, false);
            check(c, step3, "Coda Unfold • Step 3/3 • Kept (Together) • Beat 1 + 2", high, low);
            c.assertValueEqual(particles(step3, ParticleTypes.END_ROD).size(), 2, "Both outer beats spark when together");
            // Loop back to Step 1/3 while sneaking: Center still plays once, Inner flips to Together, Outer flips to Solo.
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 1/3 • Center • Beat 4");
            var flippedInner = signal(g, 2, frame, Items.GOLD_INGOT, true);
            check(c, flippedInner, "Coda Unfold • Step 2/3 • Flipped (Together) • Beat 5 + 3");
            c.assertTrue(overlays(flippedInner).stream().anyMatch(s -> s.contains("Rest")), "Combined rests stay silent");
            c.assertValueEqual(particles(flippedInner, ParticleTypes.END_ROD).size(), 2, "Both rest columns spark when flipped together");
            var flippedOuter = signal(g, 2, frame, Items.GOLD_INGOT, true);
            check(c, flippedOuter, "Coda Unfold • Step 3/3 • Flipped (Solo) • Beat 1", high, low);
            c.assertValueEqual(particles(flippedOuter, ParticleTypes.END_ROD).size(), 1, "Solo outer beat sparks once");
        }
        c.succeed();
    }

    @GameTest public void codaUnfoldRetainsPartialPassesReplacesOnThirdFoldAndClearsOnNewHocketOrGuest(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "UnfoldScope")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            // Pass 1: [0,1,2,3,4] -> Outer (1,5) Solo, Inner (2,4) Together, Center 3.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 1/3 • Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 2/3 • Together • Beat 2 + 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 3");
            // Modified gold ingot and other frames fall through to vanilla rotation without losing unfold state.
            var player = g.players.get(2);
            var namedGold = CommonsEvents.named(Items.GOLD_INGOT, 1, "Souvenir");
            player.setItemInHand(InteractionHand.MAIN_HAND, namedGold);
            int rotation = frame.getRotation();
            g.drain(2);
            GalleryTrailGameTests.visit(player, frame, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Modified gold rotates the frame");
            c.assertTrue(overlays(g.drain(2)).stream().noneMatch(s -> s.contains("Coda Unfold")), "Modified gold never triggers Coda Unfold");
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            int otherRot = other.getRotation();
            var offFrame = signal(g, 2, other, Items.GOLD_INGOT, false);
            c.assertValueEqual(other.getRotation(), (otherRot + 1) % 8, "Gold on another frame rotates that frame");
            c.assertTrue(overlays(offFrame).stream().noneMatch(s -> s.contains("Coda Unfold")), "Other frames do not play anchored unfold");
            // Partial refill (2 and 4 picks) retains existing unfold and step progression.
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, true);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 3");
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FLINT, true);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 2/3 • Kept (Together) • Beat 2 + 4");
            // Finish 5th refill pick -> new order [4,3,2,1,0] (5,4,3,2,1) with opposite modes -> partial 1 and 2 folds retain old unfold.
            signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 1", a, b);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Solo) • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 4");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 3");
            // Partial Signal Hocket (2 and 4 feather taps) also retains existing unfold.
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 2/3 • Kept (Together) • Beat 2 + 4");
            for (int i = 0; i < 2; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Solo) • Beat 1", a, b);
            // Start a fresh 5-pick spool [4,3,0,1,2] (5,4,1,2,3) and complete all 3 folds -> replaces unfold and resets to Step 1/3.
            for (boolean last : List.of(true, true, false, false, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Fold 1/3 • Together • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 2/3 • Solo • Beat 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Fold 3/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, true), "Coda Unfold • Step 2/3 • Flipped (Together) • Beat 4 + 2");
            // Guest isolation: visitor 1 cannot play visitor 2's Coda Unfold, and owner's Outer step stays intact.
            int guestRot = frame.getRotation();
            var guest = signal(g, 1, frame, Items.GOLD_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (guestRot + 1) % 8, "Guest gold rotates frame instead of playing unfold");
            c.assertTrue(overlays(guest).stream().noneMatch(s -> s.contains("Coda Unfold")), "Each performer earns their own Coda Unfold");
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 3/3 • Kept (Together) • Beat 5 + 3", a, b);
            // Completing the pending Signal Hocket on Beat 5/5 immediately clears Coda Unfold.
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5");
            int rotAfterHocket = frame.getRotation();
            var cleared = signal(g, 2, frame, Items.GOLD_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotAfterHocket + 1) % 8, "Finished new hocket clears Coda Unfold");
            c.assertTrue(overlays(cleared).stream().noneMatch(s -> s.contains("Coda Unfold")), "No Coda Unfold after new 5-beat hocket");
            // Re-unlock, then verify starting a fresh Stitch Signals round also clears Coda Unfold.
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FLINT, false);
            for (int i = 0; i < 3; i++) signal(g, 2, frame, Items.COPPER_INGOT, false);
            check(c, signal(g, 2, frame, Items.GOLD_INGOT, false), "Coda Unfold • Step 1/3 • Center • Beat 3");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            int rotAfterReset = frame.getRotation();
            var afterReset = signal(g, 2, frame, Items.GOLD_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotAfterReset + 1) % 8, "Fresh Stitch Signals round clears Coda Unfold");
            c.assertTrue(overlays(afterReset).stream().noneMatch(s -> s.contains("Coda Unfold")), "No Coda Unfold after Stitch Signals reset");
        }
        c.succeed();
    }

    @GameTest public void spoolCodaFoldsActualPickOrderAndPlaysTheCenterOnce(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "CodaFold")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FLINT, false);
            int rotation = frame.getRotation();
            signal(g, 2, frame, Items.COPPER_INGOT, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Copper still rotates before the fifth pick");
            signal(g, 2, frame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Together • Beat 1 + 5", a, b);
            check(c, signal(g, 2, frame, Items.FLINT, true), "Hocket Spool • Beat 5", a, b);
            var other = g.frames.get(1);
            other.setItem(paper.copy());
            signal(g, 2, other, Items.COPPER_INGOT, false);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Solo • Beat 2");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Center • Beat 3");
            for (boolean last : List.of(false, true, false, true)) signal(g, 2, frame, Items.FLINT, last);
            // Pick order 5,1,4,2,3. Fold pairs are (5,3), (1,2), and center 4.
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Together • Beat 5 + 3", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Together • Beat 1 + 2", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Center • Beat 4");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Solo • Beat 5", a, b);
            // Move the sounding fifth beat to the center of a new fold.
            for (boolean last : List.of(false, false, true, false, false)) signal(g, 2, frame, Items.FLINT, last);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, false), "Solo • Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Together • Beat 2 + 3");
            check(c, signal(g, 2, frame, Items.COPPER_INGOT, true), "Center • Beat 5", a, b);
            var guest = signal(g, 1, frame, Items.COPPER_INGOT, false);
            c.assertTrue(overlays(guest).stream().noneMatch(s -> s.contains("Spool Coda")), "Each performer earns the coda");
            for (int i = 0; i < 5; i++) signal(g, 2, frame, Items.FEATHER, false);
            var fresh = signal(g, 2, frame, Items.COPPER_INGOT, true);
            c.assertTrue(overlays(fresh).stream().noneMatch(s -> s.contains("Spool Coda")), "New performance clears the old folds");
        }
        c.succeed();
    }

    @GameTest public void hocketSpoolUnwindsEitherEndAndKeepsOnlyFinishedTakes(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Spool")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            finishSignals(g, 2, frame, c);
            for (int i = 0; i < 4; i++) signal(g, 2, frame, Items.FEATHER, i == 3);
            int rotation = frame.getRotation();
            var otherFrame = g.frames.get(1);
            otherFrame.setItem(paper.copy());
            signal(g, 2, otherFrame, Items.FLINT, false);
            var locked = signal(g, 2, frame, Items.FLINT, false);
            c.assertValueEqual(frame.getRotation(), (rotation + 1) % 8, "Plain flint still rotates the frame before the spool opens");
            c.assertTrue(overlays(locked).stream().noneMatch(s -> s.contains("Spool")), "Wait for beat five");
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float a = NoteBlock.getPitchFromNote(score.chart().note), b = NoteBlock.getPitchFromNote(score.pitch().note);
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 5/5", a, b);
            rotation = frame.getRotation();
            signal(g, 2, otherFrame, Items.FLINT, false);
            check(c, signal(g, 2, frame, Items.FLINT, true), "Beat 5", a, b);
            c.assertValueEqual(frame.getRotation(), rotation, "Playing an unlocked spool leaves the frame in place");
            signal(g, 2, frame, Items.FEATHER, true);
            check(c, signal(g, 2, frame, Items.FLINT, false), "Beat 1", a, b);
            check(c, signal(g, 2, frame, Items.FLINT, true), "Beat 4");
            check(c, signal(g, 2, frame, Items.FLINT, false), "Beat 2");
            check(c, signal(g, 2, frame, Items.FLINT, true), "Spool complete");
            check(c, signal(g, 2, frame, Items.FLINT, true), "Beat 5", a, b);
            for (int i = 1; i < 5; i++) signal(g, 2, frame, Items.FEATHER, false);
            check(c, signal(g, 2, frame, Items.FLINT, true), "Beat 5");
            var guest = signal(g, 1, frame, Items.FLINT, false);
            c.assertTrue(overlays(guest).stream().noneMatch(s -> s.contains("Hocket Spool")), "Each visitor earns a spool");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            var reset = signal(g, 2, frame, Items.FLINT, false);
            c.assertTrue(overlays(reset).stream().noneMatch(s -> s.contains("Hocket Spool")), "New flags clear the spool");
        }
        c.succeed();
    }

    @GameTest public void signalHocketDefersMergesAndDrainsThePrintedPhrase(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "HocketTone")) {
            var ribbon = RibbonKeepsake.read(mountSignalRibbon(g, c));
            var frame = g.frames.getFirst();
            var original = ribbon.stitches(); // Printed sources 2, 4, 1, 3.
            var chord = original.get(3);
            var solo = new RibbonKeepsake.Stitch(original.get(0).source(), original.get(0).lane(),
                original.get(0).role(), List.of(chord.notes().getLast()));
            frame.setItem(new RibbonKeepsake(ribbon.voice(), List.of(original.get(1), chord, solo, original.get(2))).paper());
            finishSignals(g, 2, frame, c);
            g.drain(0);
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 1/5");
            check(c, signal(g, 2, frame, Items.FEATHER, true), "Beat 2/5");
            var overlap = signal(g, 2, frame, Items.FEATHER, false);
            check(c, overlap, "Beat 3/5", high, low);
            c.assertTrue(overlays(overlap).stream().anyMatch(s -> s.contains("Call 2") && s.contains("Reply 3")),
                "The two lanes name their original sources on the same beat");
            c.assertTrue(!particles(overlap, ParticleTypes.END_ROD).isEmpty(), "An active column is drawn for the visitor");
            check(c, signal(g, 2, frame, Items.FEATHER, true), "Beat 4/5");
            var tail = signal(g, 2, frame, Items.FEATHER, false);
            check(c, tail, "Complete");
            c.assertTrue(overlays(tail).stream().anyMatch(s -> s.contains("Reply 1") && s.contains("Rest")),
                "A queued rest is identified at the ending");
            var observer = g.drain(0);
            c.assertTrue(notes(observer).isEmpty() && particles(observer, ParticleTypes.END_ROD).isEmpty(),
                "Only the performer gets this phrase");
            check(c, signal(g, 2, frame, Items.FEATHER, true), "Beat 1/5");
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 2/5", high, low);
        }
        c.succeed();
    }

    @GameTest public void signalHocketKeepsItsUnlockAndTailPrivate(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "HocketGate")) {
            var paper = mountSignalRibbon(g, c);
            var frame = g.frames.getFirst();
            int start = frame.getRotation();
            signal(g, 2, frame, Items.FEATHER, false);
            c.assertValueEqual(frame.getRotation(), (start + 1) % 8, "The feather uses ordinary frame behavior before unlock");
            finishSignals(g, 2, frame, c);
            var listener = g.players.get(2);
            listener.setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            var score = CodaScorefoldGameTests.strip().swatch().mark().score();
            float high = NoteBlock.getPitchFromNote(score.chart().note), low = NoteBlock.getPitchFromNote(score.pitch().note);
            check(c, air(g, 2), "Source 2", high, low);
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 1/5", high, low);
            var guest = signal(g, 1, frame, Items.FEATHER, false);
            c.assertTrue(overlays(guest).stream().noneMatch(s -> s.contains("Signal Hocket")), "Another visitor needs their own four flags");
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 2/5");
            check(c, signal(g, 2, frame, Items.FEATHER, false), "Beat 3/5");
            check(c, signal(g, 2, frame, Items.FEATHER, true), "Beat 4/5");
            check(c, signal(g, 2, frame, Items.FEATHER, true), "Beat 5/5", high, low);
            listener.setShiftKeyDown(false);
            listener.setItemInHand(InteractionHand.MAIN_HAND, paper.copy());
            check(c, air(g, 2), "Source 4");
            signal(g, 2, frame, Items.AMETHYST_SHARD, false);
            var relocked = signal(g, 2, frame, Items.FEATHER, false);
            c.assertTrue(overlays(relocked).stream().noneMatch(s -> s.contains("Signal Hocket")), "Restarting the flags closes the phrase");
        }
        c.succeed();
    }

    @GameTest public void signalHocketClearsPendingRepliesOnDisplayOrScoreChanges(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "HocketFrame")) {
            var paper = mountSignalRibbon(g, c);
            var wall = g.frames.getFirst();
            var player = g.players.get(2);
            var floor = new GlowItemFrame(player.level(), wall.blockPosition().east(2), Direction.UP);
            floor.setItem(paper.copy());
            c.assertTrue(player.level().addFreshEntity(floor), "Placed the second printed score");
            try {
                finishSignals(g, 2, floor, c);
                var named = new ItemStack(Items.FEATHER);
                named.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Souvenir"));
                player.setItemInHand(InteractionHand.MAIN_HAND, named);
                int rotation = floor.getRotation();
                GalleryTrailGameTests.visit(player, floor, false);
                c.assertValueEqual(floor.getRotation(), (rotation + 1) % 8, "A named feather still rotates an unlocked frame");
                check(c, signal(g, 2, floor, Items.FEATHER, true), "Beat 1/5");
                signal(g, 2, wall, Items.FEATHER, false);
                var away = signal(g, 2, floor, Items.FEATHER, false);
                c.assertTrue(notes(away).isEmpty() && overlays(away).stream().noneMatch(s -> s.contains("Signal Hocket")),
                    "Moving to a different printed frame discarded the pending reply");
                finishSignals(g, 2, floor, c);
                check(c, signal(g, 2, floor, Items.FEATHER, true), "Beat 1/5");
                var card = RibbonKeepsake.read(paper);
                var parts = card.stitches();
                floor.setItem(new RibbonKeepsake(card.voice(),
                    List.of(parts.get(1), parts.get(2), parts.get(3), parts.get(0))).paper());
                var changed = signal(g, 2, floor, Items.FEATHER, false);
                c.assertTrue(notes(changed).isEmpty() && overlays(changed).stream().noneMatch(s -> s.contains("Signal Hocket")),
                    "A replacement score cannot play the old reply");
            } finally { floor.discard(); }
        }
        c.succeed();
    }

    private static void encorePasses(GameTestHelper c, ServerPlayer player, BlockPos pos) {
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
        player.setShiftKeyDown(true);
        try {
            c.assertTrue(UseBlockCallback.EVENT.invoker().interact(player, player.level(), InteractionHand.MAIN_HAND, hit)
                == InteractionResult.PASS, "Locked Encore passes sneak-top through to the lectern");
        } finally {
            player.setShiftKeyDown(false);
        }
    }

    private static void marqueePasses(GameTestHelper c, ServerPlayer player, BlockPos pos) {
        for (var face : List.of(Direction.NORTH, Direction.SOUTH)) {
            var hit = new BlockHitResult(Vec3.atCenterOf(pos), face, pos, false);
            var result = UseBlockCallback.EVENT.invoker()
                .interact(player, player.level(), InteractionHand.MAIN_HAND, hit);
            c.assertTrue(result == InteractionResult.PASS, "Locked Marquee passes " + face);
        }
    }

    @GameTest public void spotlightScopesUnisonShowsToTheirPrintLecternAndPerformer(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "SpotScope")) {
            var p = g.players.get(1);
            var other = g.players.get(2);
            var desk = p.blockPosition().above();
            var spare = desk.east(2);
            var stand = Blocks.LECTERN.defaultBlockState();
            for (var pos : List.of(desk, spare)) p.level().setBlockAndUpdate(pos, stand);
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var folio = new RondoFolio(new CodaScorefold(strip, true, List.of(3, 3, 3, 3)), Motion.MEET, PAIRS);
            var answers = new RewindPlaybill(folio, List.of(Voice.ANSWER, Voice.ANSWER, Voice.LEAD)).paper();
            var leads = new RewindPlaybill(folio, List.of(Voice.LEAD, Voice.LEAD, Voice.LEAD)).paper();
            float unison = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            p.setItemInHand(InteractionHand.MAIN_HAND, answers);
            other.setItemInHand(InteractionHand.MAIN_HAND, answers.copy());
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            check(c, tap(g, 1, desk, Direction.WEST), "Try again • Stamp 1 caller");
            check(c, tap(g, 1, desk, Direction.EAST), "Stamp 1 • Answer call • Panel 4", unison);
            check(c, tap(g, 2, desk, Direction.WEST), "Tap the top to start");
            check(c, tap(g, 2, desk, Direction.UP), "Stamp 1 caller");
            check(c, tap(g, 1, spare, Direction.WEST), "Tap the top to start");
            check(c, tap(g, 1, desk, Direction.WEST), "Stamp 2 • Lead reply • Panel 5", unison);
            p.setItemInHand(InteractionHand.MAIN_HAND, leads);
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to start");
            check(c, tap(g, 1, desk, Direction.UP), "Stamp 1 caller");
            check(c, tap(g, 1, desk, Direction.WEST), "Stamp 1 • Lead call • Panel 4", unison);
            check(c, tap(g, 1, spare, Direction.UP), "Stamp 1 caller");
            check(c, tap(g, 1, desk, Direction.EAST), "Tap the top to start");
            check(c, tap(g, 2, desk, Direction.EAST), "Stamp 1 • Answer call • Panel 4", unison);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WRITABLE_BOOK));
            tap(g, 1, spare, Direction.UP);
            c.assertTrue(p.level().getBlockState(spare).getValue(LecternBlock.HAS_BOOK), "Ordinary book still mounts");
            p.setItemInHand(InteractionHand.MAIN_HAND, leads);
            var occupied = tap(g, 1, spare, Direction.WEST);
            c.assertTrue(p.level().getBlockState(spare).getValue(LecternBlock.HAS_BOOK)
                && notes(occupied).isEmpty() && overlays(occupied).isEmpty(), "Occupied lecterns keep vanilla book interaction");
        }
        c.succeed();
    }
}
