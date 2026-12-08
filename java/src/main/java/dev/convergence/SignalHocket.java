package dev.convergence;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.phys.Vec3;

/** One performer's four routing choices and the extra beat that releases the final reply. */
final class SignalHocket {
    private final List<Boolean> delayed = new ArrayList<>(PetalCanon.PULSES);
    private int beat;
    private List<Boolean> recorded = List.of();
    private int first;
    private int last;

    void tap(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        var stitches = card.stitches();
        int ending = stitches.size();
        if (beat > ending) {
            delayed.clear();
            beat = 0;
        }
        if (beat < ending) delayed.add(player.isShiftKeyDown());
        String cue = playBeat(player, card, delayed, beat);
        if (beat == ending) {
            recorded = List.copyOf(delayed);
            first = 0;
            last = ending;
        }
        String route = beat < ending && delayed.get(beat) ? " • Pass " + (stitches.get(beat).source() + 1) + " to next beat" : "";
        ConcertStage.overlay(player, "Signal Hocket • Beat " + (beat + 1) + "/" + (ending + 1)
            + " • " + cue + route
            + (beat == ending ? " • Complete • Flint: unwind first or sneak for last" : ""));
        draw(player, frame, stitches, delayed, beat, 0, ending);
        beat++;
    }

    boolean hasSpool() {
        return !recorded.isEmpty();
    }

    void unwind(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        if (first > last) {
            first = 0;
            last = recorded.size();
        }
        int selected = player.isShiftKeyDown() ? last-- : first++;
        String cue = playBeat(player, card, recorded, selected);
        String next = first > last ? "Spool complete" : "Remaining " + (first + 1) + "–" + (last + 1);
        ConcertStage.overlay(player, "Hocket Spool • Beat " + (selected + 1) + " • " + cue + " • " + next);
        draw(player, frame, card.stitches(), recorded, selected, first, last);
    }

    private static String playBeat(ServerPlayer player, RibbonKeepsake card, List<Boolean> choices, int column) {
        var stitches = card.stitches();
        var call = part(stitches, choices, column, false);
        var reply = part(stitches, choices, column, true);
        var notes = new LinkedHashSet<StarLoom.Chart>();
        if (reply != null) notes.addAll(reply.notes());
        if (call != null) notes.addAll(call.notes());
        for (var note : notes) CircuitConductor.soundVoice(player, card.voice(), note);

        String pitches = notes.isEmpty() ? "Rest" : notes.stream().map(n -> n.label).collect(Collectors.joining(" + "));
        return "Call " + source(call) + " • Reply " + source(reply) + " • " + pitches;
    }

    private static RibbonKeepsake.Stitch part(List<RibbonKeepsake.Stitch> stitches, List<Boolean> choices, int column, boolean reply) {
        int index = reply ? column - 1 : column;
        if (index < 0 || index >= choices.size() || choices.get(index) != reply) return null;
        return stitches.get(index);
    }

    private static String source(RibbonKeepsake.Stitch part) {
        return part == null ? "–" : Integer.toString(part.source() + 1);
    }

    private static void draw(ServerPlayer player, ItemFrame frame, List<RibbonKeepsake.Stitch> stitches,
                             List<Boolean> choices, int active, int first, int last) {
        var right = StarPrint.frameRight(player, frame);
        var up = frame.getDirection().getUnitVec3().cross(right);
        var center = GalleryTrail.framePoint(frame);
        for (int column = 0; column <= stitches.size(); column++) {
            var point = center.add(right.scale((column - stitches.size() * 0.5) * 0.17));
            if (column == active) {
                GalleryTrail.spark(player, ParticleTypes.END_ROD, point.add(up.scale(0.22)));
                GalleryTrail.spark(player, ParticleTypes.END_ROD, point.add(up.scale(-0.22)));
            }
            if (column < first || column > last) {
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, point);
                if (column != active) continue;
            }
            drawPart(player, point.add(up.scale(0.12)), right, part(stitches, choices, column, false), 0xECC88A);
            drawPart(player, point.add(up.scale(-0.12)), right, part(stitches, choices, column, true), 0x83CBBE);
        }
    }

    private static void drawPart(ServerPlayer player, Vec3 cell, Vec3 right, RibbonKeepsake.Stitch stitch, int railInk) {
        GalleryTrail.spark(player, new DustParticleOptions(railInk, 0.40f), cell);
        if (stitch == null) return;
        if (stitch.notes().isEmpty()) {
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, cell.add(right.scale(-0.04)));
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, cell.add(right.scale(0.04)));
        } else {
            var notes = stitch.notes();
            for (int i = 0; i < notes.size(); i++) {
                double offset = (i - (notes.size() - 1) * 0.5) * 0.07;
                GalleryTrail.spark(player, new DustParticleOptions(notes.get(i).ink, 0.76f), cell.add(right.scale(offset)));
            }
        }
    }
}
