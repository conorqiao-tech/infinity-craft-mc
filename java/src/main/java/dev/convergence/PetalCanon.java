package dev.convergence;

import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** A four-pulse performance of the recorded trio with a second voice entering one pulse later. */
record PetalCanon(int nextPulse, boolean playedThrough, CanonCutoff cutoff) {
    static final int PULSES = 4;

    enum Voice {
        LEAD("Lead", 0), ECHO("Echo", 1);

        final String label;
        final int delay;
        Voice(String label, int delay) { this.label = label; this.delay = delay; }

        Voice opposite() { return this == LEAD ? ECHO : LEAD; }

        boolean sounds(int pulse) { return pulse >= delay && pulse < PULSES - 1 + delay; }

        List<StarLoom.Chart> pitches(RosetteRound round, WreathTrio trio, int pulse) {
            return sounds(pulse) ? trio.pitches(round, pulse - delay) : List.of();
        }
    }

    PetalCanon play(ServerPlayer player, RosetteRound round, WreathTrio trio) {
        var lead = Voice.LEAD.pitches(round, trio, nextPulse);
        var echo = Voice.ECHO.pitches(round, trio, nextPulse);
        var notes = CodaScorefold.joinedPitches(lead, echo);
        round.rosette().bill().folio().score().strip().swatch().soundNotes(player, notes);

        String voices = lead.isEmpty() ? "" : "Lead " + (nextPulse + 1);
        if (!echo.isEmpty()) voices += (lead.isEmpty() ? "" : " + ") + "Echo " + nextPulse;
        String pitches = notes.stream().map(chart -> chart.label).collect(Collectors.joining(" + "));
        int next = (nextPulse + 1) % PULSES;
        ConcertStage.overlay(player, "Petal Canon • Pulse " + (nextPulse + 1) + "/4 • " + voices + " • "
            + pitches + " • Next: " + (next + 1) + (next == 0 && cutoff == null ? " • Sneak-east: Canon Cutoff" : ""));
        return new PetalCanon(next, playedThrough || next == 0, cutoff);
    }

    PetalCanon edit(ServerPlayer player, RosetteRound round, WreathTrio trio, Direction face) {
        if (!playedThrough) {
            ConcertStage.overlay(player, "Canon Cutoff • Play all four Petal Canon pulses with sneak-west");
            return this;
        }
        var edit = cutoff == null ? CanonCutoff.open(player) : cutoff.tap(player, round, trio, face);
        return new PetalCanon(nextPulse, true, edit);
    }

    void draw(ServerPlayer player, Vec3 center, Vec3 right) {
        for (int i = 0; i < PULSES; i++) {
            var column = center.add(right.scale((i - 1.5) * .24));
            if (Voice.LEAD.sounds(i)) GalleryTrail.spark(player, ParticleTypes.GLOW, column.add(0, .10, 0));
            if (Voice.ECHO.sounds(i)) GalleryTrail.spark(player, ParticleTypes.WAX_ON, column);
            if (i == nextPulse) GalleryTrail.spark(player, ParticleTypes.END_ROD, column.add(0, -.09, 0));
        }
        if (cutoff != null) cutoff.draw(player, center.add(0, .35, 0), right);
    }
}
