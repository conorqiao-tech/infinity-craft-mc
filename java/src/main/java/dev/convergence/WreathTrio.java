package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** A reversible arrangement of the three edges of a finished Wreath Cadence. */
record WreathTrio(List<Part> parts, int nextBeat, PetalCanon canon) {
    private static final int BEATS = 3;

    enum Part {
        DEPARTURE("Departure"), ARRIVAL("Arrival"), BOTH("Both");

        final String label;
        Part(String label) { this.label = label; }
    }

    WreathTrio { parts = List.copyOf(parts); }

    static WreathTrio start(ServerPlayer player, RosetteRound round) {
        ConcertStage.overlay(player, "Wreath Trio • " + edge(round, 0) + " • N: departure, S: arrival, sneak E: both");
        return new WreathTrio(List.of(), 0, null);
    }

    private static String edge(RosetteRound round, int beat) {
        return "Beat " + (beat + 1) + "/3 • Petals " + (round.petalAt(beat) + 1) + " → " + (round.petalAt(beat + 1) + 1);
    }

    WreathTrio tap(ServerPlayer player, RosetteRound round, Direction face) {
        if (face == Direction.WEST) {
            if (canon != null) return new WreathTrio(parts, nextBeat, canon.play(player, round, this));
            ConcertStage.overlay(player, "Petal Canon • Choose three beats, then replay all three with sneak-north");
            return this;
        }
        boolean replay = player.isShiftKeyDown() && face == Direction.NORTH;
        if (parts.size() == BEATS) {
            if (!replay) {
                if (canon != null && (face == Direction.EAST || canon.cutoff() != null)) {
                    return new WreathTrio(parts, nextBeat, canon.edit(player, round, this, face));
                }
                ConcertStage.overlay(player, "Wreath Trio ready • Sneak-north: play beat " + (nextBeat + 1) + " • Sneak-south: arrange again"
                    + (canon == null ? "" : " • Sneak-west: Petal Canon"));
                return this;
            }
            boolean last = nextBeat == BEATS - 1;
            sound(player, round, nextBeat, parts.get(nextBeat), "Playing", last ? " • Sneak-west: Petal Canon" : "");
            return new WreathTrio(parts, (nextBeat + 1) % BEATS, last && canon == null ? new PetalCanon(0, false, null) : canon);
        }
        int beat = parts.size();
        if (replay) {
            ConcertStage.overlay(player, "Wreath Trio • " + beat + "/3 chosen • " + edge(round, beat));
            return this;
        }
        Part part = switch (face) {
            case NORTH -> Part.DEPARTURE;
            case SOUTH -> Part.ARRIVAL;
            case EAST -> Part.BOTH;
            default -> throw new IllegalArgumentException("Unexpected trio input: " + face);
        };
        var arranged = new ArrayList<>(parts);
        arranged.add(part);
        sound(player, round, beat, part, "Set", beat == BEATS - 1 ? " • Sneak-north: play from 1" : "");
        return new WreathTrio(arranged, 0, null);
    }

    List<StarLoom.Chart> pitches(RosetteRound round, int beat) {
        return pitches(round, beat, parts.get(beat));
    }

    private static List<StarLoom.Chart> pitches(RosetteRound round, int beat, Part part) {
        var card = round.rosette();
        var score = card.bill().folio().score();
        var from = score.panelPitches(card.noteAtPetal(round.petalAt(beat)).panel());
        var to = score.panelPitches(card.noteAtPetal(round.petalAt(beat + 1)).panel());
        return switch (part) {
            case DEPARTURE -> from;
            case ARRIVAL -> to;
            case BOTH -> CodaScorefold.joinedPitches(from, to);
        };
    }

    private static void sound(ServerPlayer player, RosetteRound round, int beat, Part part, String action, String hint) {
        var pitches = pitches(round, beat, part);
        round.rosette().bill().folio().score().strip().swatch().soundNotes(player, pitches);
        String names = pitches.stream().map(pitch -> pitch.label).collect(Collectors.joining(" + "));
        ConcertStage.overlay(player, "Wreath Trio • " + action + " • " + edge(round, beat)
            + " • " + part.label + ": " + names + hint);
    }

    void draw(ServerPlayer player, BlockPos desk) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 2.02, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        if (canon != null) canon.draw(player, center.add(0, .40, 0), right);
        for (int i = 0; i < BEATS; i++) {
            var mark = center.add(right.scale((i - 1) * .29));
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, mark);
            if (i < parts.size()) {
                var part = parts.get(i);
                if (part != Part.ARRIVAL) GalleryTrail.spark(player, ParticleTypes.GLOW, mark.subtract(right.scale(.07)).add(0, .10, 0));
                if (part != Part.DEPARTURE) GalleryTrail.spark(player, ParticleTypes.WAX_ON, mark.add(right.scale(.07)).add(0, .10, 0));
            }
            int cue = parts.size() == BEATS ? nextBeat : parts.size();
            if (i == cue) GalleryTrail.spark(player, ParticleTypes.END_ROD, mark.add(0, -.10, 0));
        }
    }
}
