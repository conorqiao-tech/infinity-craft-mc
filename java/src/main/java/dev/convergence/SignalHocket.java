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
    private enum Voice { LEAD, BOTH, PARTNER }
    private final List<Boolean> delayed = new ArrayList<>(PetalCanon.PULSES);
    private int beat;
    private List<Boolean> recorded = List.of();
    private int first;
    private int last;
    private final List<Integer> picks = new ArrayList<>();
    private List<Integer> coda = List.of();
    private int fold;
    private boolean codaOuterTogether;
    private boolean codaInnerTogether;
    private List<Integer> unfoldOrder = List.of();
    private boolean unfoldOuterTogether;
    private boolean unfoldInnerTogether;
    private int unfoldStep;
    private boolean unfoldInnerPlayedTogether;
    private boolean unfoldOuterPlayedTogether;
    private List<Integer> echoOrder = List.of();
    private boolean echoOuterTogether;
    private boolean echoInnerTogether;
    private int echoCursor;
    private final List<Integer> echoWalk = new ArrayList<>(3);
    private List<Integer> cadenceOrder = List.of();
    private boolean cadenceOuterTogether;
    private boolean cadenceInnerTogether;
    private List<Integer> cadenceSteps = List.of();
    private int cadenceIndex;
    private final List<Boolean> cadencePassModes = new ArrayList<>(3);
    private List<Integer> refrainOrder = List.of();
    private List<Integer> refrainSteps = List.of();
    private List<Boolean> refrainModes = List.of();
    private int refrainIndex;
    private final List<Boolean> refrainPassModes = new ArrayList<>(3);
    private List<Integer> pivotOrder = List.of();
    private List<Integer> pivotSteps = List.of();
    private List<Boolean> pivotModes = List.of();
    private int pivotIndex;
    private final List<Voice> pivotPassVoices = new ArrayList<>(3);
    private List<Integer> mirrorOrder = List.of();
    private List<Integer> mirrorSteps = List.of();
    private List<Voice> mirrorVoices = List.of();
    private int mirrorIndex;
    private final List<Voice> mirrorPassVoices = new ArrayList<>(3);
    private List<Integer> bloomOrder = List.of();
    private List<Integer> bloomSteps = List.of();
    private List<Voice> bloomVoices = List.of();
    private int bloomIndex;
    private final List<Voice> bloomPassVoices = new ArrayList<>(3);
    private List<Integer> spiralOrder = List.of();
    private List<Integer> spiralSteps = List.of();
    private List<Voice> spiralVoices = List.of();
    private int spiralIndex;
    private final List<Voice> spiralPassVoices = new ArrayList<>(3);
    private List<Integer> crestOrder = List.of();
    private List<Integer> crestSteps = List.of();
    private List<Voice> crestVoices = List.of();
    private int crestIndex;
    private final List<Voice> crestPassVoices = new ArrayList<>(3);
    private List<Integer> tideOrder = List.of();
    private List<Integer> tideSteps = List.of();
    private List<Voice> tideVoices = List.of();
    private int tideIndex;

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
            picks.clear();
            coda = List.of();
            unfoldOrder = List.of();
            unfoldOuterTogether = false;
            unfoldInnerTogether = false;
            unfoldStep = 0;
            unfoldInnerPlayedTogether = false;
            unfoldOuterPlayedTogether = false;
            echoOrder = List.of();
            echoOuterTogether = false;
            echoInnerTogether = false;
            echoCursor = 0;
            echoWalk.clear();
            cadenceOrder = List.of();
            cadenceOuterTogether = false;
            cadenceInnerTogether = false;
            cadenceSteps = List.of();
            cadenceIndex = 0;
            cadencePassModes.clear();
            refrainOrder = List.of();
            refrainSteps = List.of();
            refrainModes = List.of();
            refrainIndex = 0;
            refrainPassModes.clear();
            pivotOrder = List.of();
            pivotSteps = List.of();
            pivotModes = List.of();
            pivotIndex = 0;
            pivotPassVoices.clear();
            mirrorOrder = List.of();
            mirrorSteps = List.of();
            mirrorVoices = List.of();
            mirrorIndex = 0;
            mirrorPassVoices.clear();
            bloomOrder = List.of();
            bloomSteps = List.of();
            bloomVoices = List.of();
            bloomIndex = 0;
            bloomPassVoices.clear();
            spiralOrder = List.of();
            spiralSteps = List.of();
            spiralVoices = List.of();
            spiralIndex = 0;
            spiralPassVoices.clear();
            crestOrder = List.of();
            crestSteps = List.of();
            crestVoices = List.of();
            crestIndex = 0;
            crestPassVoices.clear();
            tideOrder = List.of();
            tideSteps = List.of();
            tideVoices = List.of();
            tideIndex = 0;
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
            picks.clear();
            first = 0;
            last = recorded.size();
        }
        int selected = player.isShiftKeyDown() ? last-- : first++;
        picks.add(selected);
        if (first > last) {
            coda = List.copyOf(picks);
            fold = 0;
        }
        String cue = playBeat(player, card, recorded, selected);
        String next = first > last ? "Spool complete • Copper: solo or sneak for both" : "Remaining " + (first + 1) + "–" + (last + 1);
        ConcertStage.overlay(player, "Hocket Spool • Beat " + (selected + 1) + " • " + cue + " • " + next);
        draw(player, frame, card.stitches(), recorded, selected, first, last);
    }

    private static String playBeat(ServerPlayer player, RibbonKeepsake card, List<Boolean> choices, int column) {
        var stitches = card.stitches();
        var call = part(stitches, choices, column, false);
        var reply = part(stitches, choices, column, true);
        var notes = new LinkedHashSet<StarLoom.Chart>();
        addNotes(notes, call, reply);
        return "Call " + source(call) + " • Reply " + source(reply) + " • " + sound(player, card, notes);
    }

    private static void addNotes(LinkedHashSet<StarLoom.Chart> notes, RibbonKeepsake.Stitch call, RibbonKeepsake.Stitch reply) {
        if (reply != null) notes.addAll(reply.notes());
        if (call != null) notes.addAll(call.notes());
    }

    private static String sound(ServerPlayer player, RibbonKeepsake card, LinkedHashSet<StarLoom.Chart> notes) {
        for (var note : notes) CircuitConductor.soundVoice(player, card.voice(), note);
        return notes.isEmpty() ? "Rest" : notes.stream().map(n -> n.label).collect(Collectors.joining(" + "));
    }

    boolean hasCoda() {
        return !coda.isEmpty();
    }

    void playCoda(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int lead = coda.get(fold);
        int partner = coda.get(coda.size() - 1 - fold);
        boolean together = player.isShiftKeyDown() && lead != partner;
        if (fold == 0) codaOuterTogether = together;
        else if (fold == 1) codaInnerTogether = together;
        String mode = lead == partner ? "Center" : together ? "Together" : "Solo";
        emitFold(player, frame, card, coda, lead, partner, together, "Spool Coda • Fold " + (fold + 1) + "/3 • " + mode);
        if (fold == 2) {
            unfoldOrder = List.copyOf(coda);
            unfoldOuterTogether = codaOuterTogether;
            unfoldInnerTogether = codaInnerTogether;
            unfoldStep = 0;
            unfoldInnerPlayedTogether = false;
            unfoldOuterPlayedTogether = false;
        }
        fold = (fold + 1) % (coda.size() / 2 + 1);
    }

    boolean hasUnfold() {
        return !unfoldOrder.isEmpty();
    }

    void playUnfold(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int pairIndex = unfoldOrder.size() / 2 - unfoldStep;
        int lead = unfoldOrder.get(pairIndex);
        int partner = unfoldOrder.get(unfoldOrder.size() - 1 - pairIndex);
        boolean kept = !player.isShiftKeyDown();
        boolean recordedTogether = pairIndex == 0 ? unfoldOuterTogether : unfoldInnerTogether;
        boolean together = lead != partner && (kept ? recordedTogether : !recordedTogether);
        if (unfoldStep == 1) unfoldInnerPlayedTogether = together;
        else if (unfoldStep == 2) unfoldOuterPlayedTogether = together;
        String mode = lead == partner ? "Center" : (kept ? "Kept (" : "Flipped (") + (together ? "Together)" : "Solo)");
        emitFold(player, frame, card, unfoldOrder, lead, partner, together, "Coda Unfold • Step " + (unfoldStep + 1) + "/3 • " + mode);
        if (unfoldStep == 2) {
            echoOrder = List.copyOf(unfoldOrder);
            echoInnerTogether = unfoldInnerPlayedTogether;
            echoOuterTogether = unfoldOuterPlayedTogether;
            echoCursor = 0;
            echoWalk.clear();
        }
        unfoldStep = (unfoldStep + 1) % (unfoldOrder.size() / 2 + 1);
    }

    boolean hasEcho() {
        return !echoOrder.isEmpty();
    }

    void playEcho(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int step = echoCursor;
        int pairIndex = echoOrder.size() / 2 - step;
        int lead = echoOrder.get(pairIndex);
        int partner = echoOrder.get(echoOrder.size() - 1 - pairIndex);
        boolean together = lead != partner && (pairIndex == 0 ? echoOuterTogether : echoInnerTogether);
        boolean backward = player.isShiftKeyDown();
        String dir = backward ? "Backward" : "Forward";
        String mode = lead == partner ? "Center" : together ? "Together" : "Solo";
        emitFold(player, frame, card, echoOrder, lead, partner, together,
            "Unfold Echo • Step " + (step + 1) + "/3 • " + dir + " (" + mode + ")");
        int cycle = echoOrder.size() / 2 + 1;
        echoCursor = (step + (backward ? cycle - 1 : 1)) % cycle;
        echoWalk.add(step);
        if (echoWalk.size() == cycle) {
            cadenceOrder = List.copyOf(echoOrder);
            cadenceInnerTogether = echoInnerTogether;
            cadenceOuterTogether = echoOuterTogether;
            cadenceSteps = List.copyOf(echoWalk);
            cadenceIndex = 0;
            cadencePassModes.clear();
            echoWalk.clear();
        }
    }

    boolean hasCadence() {
        return !cadenceSteps.isEmpty();
    }

    void playCadence(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int beatIndex = cadenceIndex;
        int step = cadenceSteps.get(beatIndex);
        int pairIndex = cadenceOrder.size() / 2 - step;
        int lead = cadenceOrder.get(pairIndex);
        int partner = cadenceOrder.get(cadenceOrder.size() - 1 - pairIndex);
        boolean accent = player.isShiftKeyDown();
        boolean recordedTogether = pairIndex == 0 ? cadenceOuterTogether : cadenceInnerTogether;
        boolean together = lead != partner && (accent || recordedTogether);
        String mode = lead == partner ? "Center" : together ? "Together" : "Solo";
        emitFold(player, frame, card, cadenceOrder, lead, partner, together,
            "Echo Cadence • Beat " + (beatIndex + 1) + "/" + cadenceSteps.size() + " • " + (accent ? "Accent" : "Kept") + " (" + mode + ")");
        if (beatIndex == 0) cadencePassModes.clear();
        cadencePassModes.add(together);
        if (beatIndex == cadenceSteps.size() - 1 && cadencePassModes.size() == cadenceSteps.size()) {
            refrainOrder = List.copyOf(cadenceOrder);
            refrainSteps = List.copyOf(cadenceSteps.reversed());
            refrainModes = List.copyOf(cadencePassModes.reversed());
            refrainIndex = 0;
            cadencePassModes.clear();
            refrainPassModes.clear();
        }
        cadenceIndex = (beatIndex + 1) % cadenceSteps.size();
    }

    boolean hasRefrain() {
        return !refrainSteps.isEmpty();
    }

    void playRefrain(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = refrainIndex;
        int step = refrainSteps.get(slot);
        int pairIndex = refrainOrder.size() / 2 - step;
        int lead = refrainOrder.get(pairIndex);
        int partner = refrainOrder.get(refrainOrder.size() - 1 - pairIndex);
        boolean hushed = player.isShiftKeyDown();
        boolean together = lead != partner && !hushed && refrainModes.get(slot);
        String mode = lead == partner ? "Center" : together ? "Together" : "Solo";
        emitFold(player, frame, card, refrainOrder, lead, partner, together,
            "Cadence Refrain • Beat " + (slot + 1) + "/" + refrainSteps.size() + " • " + (hushed ? "Hushed" : "Kept") + " (" + mode + ")");
        if (slot == 0) refrainPassModes.clear();
        refrainPassModes.add(together);
        if (slot == refrainSteps.size() - 1 && refrainPassModes.size() == refrainSteps.size()) {
            pivotOrder = List.copyOf(refrainOrder);
            pivotSteps = List.copyOf(refrainSteps);
            pivotModes = List.copyOf(refrainPassModes);
            pivotIndex = 0;
            refrainPassModes.clear();
            pivotPassVoices.clear();
        }
        refrainIndex = (slot + 1) % refrainSteps.size();
    }

    boolean hasPivot() {
        return !pivotSteps.isEmpty();
    }

    void playPivot(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = pivotIndex;
        int step = pivotSteps.get(slot);
        int pairIndex = pivotOrder.size() / 2 - step;
        int lead = pivotOrder.get(pairIndex);
        int partner = pivotOrder.get(pivotOrder.size() - 1 - pairIndex);
        boolean pivot = player.isShiftKeyDown();
        boolean center = lead == partner;
        boolean partnerOnly = !center && pivot;
        boolean together = !center && !pivot && pivotModes.get(slot);
        String mode = center ? "Center" : partnerOnly ? "Partner" : together ? "Together" : "Solo";
        emitFold(player, frame, card, pivotOrder, partnerOnly ? partner : lead, partnerOnly ? lead : partner, together,
            "Refrain Pivot • Beat " + (slot + 1) + "/" + pivotSteps.size() + " • " + (pivot ? "Pivot" : "Kept") + " (" + mode + ")");
        if (slot == 0) pivotPassVoices.clear();
        pivotPassVoices.add(partnerOnly ? Voice.PARTNER : together ? Voice.BOTH : Voice.LEAD);
        if (slot == pivotSteps.size() - 1 && pivotPassVoices.size() == pivotSteps.size()) {
            mirrorOrder = List.copyOf(pivotOrder);
            mirrorSteps = List.copyOf(pivotSteps);
            mirrorVoices = List.copyOf(pivotPassVoices);
            mirrorIndex = 0;
            pivotPassVoices.clear();
            mirrorPassVoices.clear();
        }
        pivotIndex = (slot + 1) % pivotSteps.size();
    }

    boolean hasMirror() {
        return !mirrorSteps.isEmpty();
    }

    void playMirror(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = mirrorIndex;
        Voice nextVoice = switch (mirrorVoices.get(slot)) {
            case LEAD -> Voice.PARTNER;
            case PARTNER -> Voice.LEAD;
            case BOTH -> Voice.BOTH;
        };
        Voice playedVoice = emitVoiceBeat(player, frame, card, mirrorOrder, mirrorSteps, mirrorVoices,
            slot, player.isShiftKeyDown(), "Pivot Mirror", "Mirror", nextVoice);
        if (slot == 0) mirrorPassVoices.clear();
        mirrorPassVoices.add(playedVoice);
        if (slot == mirrorSteps.size() - 1 && mirrorPassVoices.size() == mirrorSteps.size()) {
            bloomOrder = List.copyOf(mirrorOrder);
            bloomSteps = List.copyOf(mirrorSteps.reversed());
            bloomVoices = List.copyOf(mirrorPassVoices.reversed());
            bloomIndex = 0;
            mirrorPassVoices.clear();
            bloomPassVoices.clear();
        }
        mirrorIndex = (slot + 1) % mirrorSteps.size();
    }

    boolean hasBloom() {
        return !bloomSteps.isEmpty();
    }

    void playBloom(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = bloomIndex;
        Voice nextVoice = switch (bloomVoices.get(slot)) {
            case LEAD -> Voice.BOTH;
            case BOTH -> Voice.PARTNER;
            case PARTNER -> Voice.LEAD;
        };
        Voice playedVoice = emitVoiceBeat(player, frame, card, bloomOrder, bloomSteps, bloomVoices,
            slot, player.isShiftKeyDown(), "Mirror Bloom", "Bloom", nextVoice);
        if (slot == 0) bloomPassVoices.clear();
        bloomPassVoices.add(playedVoice);
        if (slot == bloomSteps.size() - 1 && bloomPassVoices.size() == bloomSteps.size()) {
            spiralOrder = List.copyOf(bloomOrder);
            spiralSteps = List.of(bloomSteps.get(1), bloomSteps.get(2), bloomSteps.get(0));
            spiralVoices = List.of(bloomPassVoices.get(1), bloomPassVoices.get(2), bloomPassVoices.get(0));
            spiralIndex = 0;
            bloomPassVoices.clear();
            spiralPassVoices.clear();
        }
        bloomIndex = (slot + 1) % bloomSteps.size();
    }

    boolean hasSpiral() {
        return !spiralSteps.isEmpty();
    }

    void playSpiral(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = spiralIndex;
        Voice nextVoice = switch (spiralVoices.get(slot)) {
            case LEAD -> Voice.PARTNER;
            case PARTNER -> Voice.BOTH;
            case BOTH -> Voice.LEAD;
        };
        Voice playedVoice = emitVoiceBeat(player, frame, card, spiralOrder, spiralSteps, spiralVoices,
            slot, player.isShiftKeyDown(), "Bloom Spiral", "Spiral", nextVoice);
        if (slot == 0) spiralPassVoices.clear();
        spiralPassVoices.add(playedVoice);
        if (slot == spiralSteps.size() - 1 && spiralPassVoices.size() == spiralSteps.size()) {
            crestOrder = List.copyOf(spiralOrder);
            crestSteps = List.of(spiralSteps.get(2), spiralSteps.get(0), spiralSteps.get(1));
            crestVoices = List.of(spiralPassVoices.get(2), spiralPassVoices.get(0), spiralPassVoices.get(1));
            crestIndex = 0;
            spiralPassVoices.clear();
            crestPassVoices.clear();
        }
        spiralIndex = (slot + 1) % spiralSteps.size();
    }

    boolean hasCrest() {
        return !crestSteps.isEmpty();
    }

    void playCrest(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = crestIndex;
        Voice nextVoice = switch (crestVoices.get(slot)) {
            case LEAD, PARTNER -> Voice.BOTH;
            case BOTH -> Voice.LEAD;
        };
        Voice playedVoice = emitVoiceBeat(player, frame, card, crestOrder, crestSteps, crestVoices,
            slot, player.isShiftKeyDown(), "Spiral Crest", "Crest", nextVoice);
        if (slot == 0) crestPassVoices.clear();
        crestPassVoices.add(playedVoice);
        if (slot == crestSteps.size() - 1 && crestPassVoices.size() == crestSteps.size()) {
            tideOrder = List.copyOf(crestOrder);
            tideSteps = List.of(crestSteps.get(1), crestSteps.get(0), crestSteps.get(2));
            tideVoices = List.of(crestPassVoices.get(1), crestPassVoices.get(0), crestPassVoices.get(2));
            tideIndex = 0;
            crestPassVoices.clear();
        }
        crestIndex = (slot + 1) % crestSteps.size();
    }

    boolean hasTide() {
        return !tideSteps.isEmpty();
    }

    void playTide(ServerPlayer player, ItemFrame frame, RibbonKeepsake card) {
        int slot = tideIndex;
        Voice nextVoice = switch (tideVoices.get(slot)) {
            case LEAD, PARTNER -> Voice.BOTH;
            case BOTH -> Voice.PARTNER;
        };
        emitVoiceBeat(player, frame, card, tideOrder, tideSteps, tideVoices,
            slot, player.isShiftKeyDown(), "Crest Tide", "Tide", nextVoice);
        tideIndex = (slot + 1) % tideSteps.size();
    }

    private Voice emitVoiceBeat(ServerPlayer player, ItemFrame frame, RibbonKeepsake card,
                                List<Integer> order, List<Integer> steps, List<Voice> voices,
                                int slot, boolean shifted, String title, String shiftVerb,
                                Voice nextVoice) {
        int step = steps.get(slot);
        int pairIndex = order.size() / 2 - step;
        int lead = order.get(pairIndex);
        int partner = order.get(order.size() - 1 - pairIndex);
        boolean center = lead == partner;
        Voice playedVoice = center ? Voice.LEAD : shifted ? nextVoice : voices.get(slot);
        boolean partnerOnly = !center && playedVoice == Voice.PARTNER;
        boolean together = !center && playedVoice == Voice.BOTH;
        String mode = center ? "Center" : partnerOnly ? "Partner" : together ? "Together" : "Solo";
        emitFold(player, frame, card, order, partnerOnly ? partner : lead, partnerOnly ? lead : partner, together,
            title + " • Beat " + (slot + 1) + "/" + steps.size() + " • " + (shifted ? shiftVerb : "Kept") + " (" + mode + ")");
        return playedVoice;
    }

    private void emitFold(ServerPlayer player, ItemFrame frame, RibbonKeepsake card, List<Integer> order,
                          int lead, int partner, boolean together, String prefix) {
        var notes = new LinkedHashSet<StarLoom.Chart>();
        var stitches = card.stitches();
        addNotes(notes, part(stitches, recorded, lead, false), part(stitches, recorded, lead, true));
        if (together) addNotes(notes, part(stitches, recorded, partner, false), part(stitches, recorded, partner, true));
        String beats = "Beat " + (lead + 1) + (together ? " + " + (partner + 1) : "");
        ConcertStage.overlay(player, prefix + " • " + beats + " • " + sound(player, card, notes));
        var right = StarPrint.frameRight(player, frame);
        var up = frame.getDirection().getUnitVec3().cross(right);
        var center = GalleryTrail.framePoint(frame);
        for (int i = 0; i < order.size(); i++) {
            var point = center.add(right.scale((i - 2) * 0.17));
            int column = order.get(i);
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, point);
            if (column == lead || (together && column == partner)) {
                GalleryTrail.spark(player, ParticleTypes.END_ROD, point.add(up.scale(0.20)));
                drawPart(player, point.add(up.scale(0.10)), right, part(stitches, recorded, column, false), 0xECC88A);
                drawPart(player, point.add(up.scale(-0.10)), right, part(stitches, recorded, column, true), 0x83CBBE);
            }
        }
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
