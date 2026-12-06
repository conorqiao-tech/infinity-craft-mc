package dev.convergence;

import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** A four-pulse performance of the recorded trio with a second voice entering one pulse later. */
record PetalCanon(int nextPulse) {
    private static final int PULSES = 4;

    PetalCanon play(ServerPlayer player, RosetteRound round, WreathTrio trio) {
        boolean lead = nextPulse < PULSES - 1;
        boolean echo = nextPulse > 0;
        List<StarLoom.Chart> leadNotes = lead ? trio.pitches(round, nextPulse) : List.of();
        List<StarLoom.Chart> echoNotes = echo ? trio.pitches(round, nextPulse - 1) : List.of();
        var notes = CodaScorefold.joinedPitches(leadNotes, echoNotes);
        round.rosette().bill().folio().score().strip().swatch().soundNotes(player, notes);

        String voices = lead ? "Lead " + (nextPulse + 1) : "";
        if (echo) voices += (lead ? " + " : "") + "Echo " + nextPulse;
        String pitches = notes.stream().map(chart -> chart.label).collect(Collectors.joining(" + "));
        int next = (nextPulse + 1) % PULSES;
        ConcertStage.overlay(player, "Petal Canon • Pulse " + (nextPulse + 1) + "/4 • " + voices + " • "
            + pitches + " • Next: " + (next + 1));
        return new PetalCanon(next);
    }

    void draw(ServerPlayer player, Vec3 center, Vec3 right) {
        for (int i = 0; i < PULSES; i++) {
            var column = center.add(right.scale((i - 1.5) * .24));
            if (i < PULSES - 1) GalleryTrail.spark(player, ParticleTypes.GLOW, column.add(0, .10, 0));
            if (i > 0) GalleryTrail.spark(player, ParticleTypes.WAX_ON, column);
            if (i == nextPulse) GalleryTrail.spark(player, ParticleTypes.END_ROD, column.add(0, -.09, 0));
        }
    }
}
