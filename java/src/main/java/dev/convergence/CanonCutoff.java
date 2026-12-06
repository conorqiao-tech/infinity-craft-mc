package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Four choices of surviving canon voice. A voice's entry or exit rest also occupies a pulse. */
record CanonCutoff(List<PetalCanon.Voice> choices, int nextPulse) {
    CanonCutoff { choices = List.copyOf(choices); }

    static CanonCutoff open(ServerPlayer player) {
        ConcertStage.overlay(player, "Canon Cutoff • Pulse 1/4 • North: keep lead, south: keep echo • Echo rests");
        return new CanonCutoff(List.of(), 0);
    }

    CanonCutoff tap(ServerPlayer player, RosetteRound round, WreathTrio trio, Direction face) {
        if (choices.size() == PetalCanon.PULSES) {
            if (face == Direction.NORTH) return open(player);
            if (face == Direction.EAST) {
                int next = (nextPulse + 1) % PetalCanon.PULSES;
                perform(player, round, trio, choices.get(nextPulse), nextPulse, "Replayed", " • Next: " + (next + 1));
                return new CanonCutoff(choices, next);
            }
            ConcertStage.overlay(player, "Canon Cutoff • Sneak-east: replay • North: new score");
            return this;
        }
        int pulse = choices.size();
        if (face == Direction.EAST) {
            ConcertStage.overlay(player, "Canon Cutoff • Choose pulse " + (pulse + 1) + "/4 • North: keep lead, south: keep echo");
            return this;
        }
        var voice = face == Direction.NORTH ? PetalCanon.Voice.LEAD : PetalCanon.Voice.ECHO;
        var score = new ArrayList<>(choices);
        score.add(voice);
        String hint = score.size() == PetalCanon.PULSES ? " • Sneak-east: replay • North: new score"
            : " • Choose pulse " + (score.size() + 1) + "/4" + (score.size() == 3 ? " • Lead rests" : "");
        perform(player, round, trio, voice, pulse, "Kept", hint);
        return new CanonCutoff(score, 0);
    }

    private static void perform(ServerPlayer player, RosetteRound round, WreathTrio trio, PetalCanon.Voice voice,
                                int pulse, String action, String hint) {
        var notes = voice.pitches(round, trio, pulse);
        String part = voice.label + " rest";
        if (!notes.isEmpty()) {
            round.rosette().bill().folio().score().strip().swatch().soundNotes(player, notes);
            part = voice.label + " beat " + (pulse - voice.delay + 1) + " • "
                + notes.stream().map(chart -> chart.label).collect(Collectors.joining(" + "));
        }
        ConcertStage.overlay(player, "Canon Cutoff • " + action + " • Pulse " + (pulse + 1) + "/4 • " + part + hint);
    }

    void draw(ServerPlayer player, Vec3 center, Vec3 right) {
        int cursor = choices.size() == PetalCanon.PULSES ? nextPulse : choices.size();
        for (int i = 0; i < PetalCanon.PULSES; i++) {
            var column = center.add(right.scale((i - 1.5) * .24));
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, column);
            if (i < choices.size()) {
                var voice = choices.get(i);
                var mark = column.add(0, voice == PetalCanon.Voice.LEAD ? .16 : .07, 0);
                if (voice.sounds(i)) {
                    GalleryTrail.spark(player, voice == PetalCanon.Voice.LEAD ? ParticleTypes.GLOW : ParticleTypes.WAX_ON, mark);
                } else {
                    GalleryTrail.spark(player, ParticleTypes.WAX_OFF, mark.subtract(right.scale(.035)));
                    GalleryTrail.spark(player, ParticleTypes.WAX_OFF, mark.add(right.scale(.035)));
                }
            }
            if (i == cursor) GalleryTrail.spark(player, ParticleTypes.END_ROD, column.add(0, -.08, 0));
        }
    }
}
