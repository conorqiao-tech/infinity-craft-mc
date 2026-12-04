package dev.convergence;

import java.util.EnumMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** One reader's first three physical motions on one loaded score. Panel numbers are zero-based here. */
final class EscapementDial {
    enum Motion {
        MEET("Meet", "meet at an odd center"),
        CROSS("Cross", "swap the two even centers"),
        RETURN("Return", "crank from last to first");

        final String label;
        final String hint;

        Motion(String label, String hint) {
            this.label = label;
            this.hint = hint;
        }
    }

    private static final List<Motion> ORDER = List.of(Motion.MEET, Motion.CROSS, Motion.RETURN);
    // Offsets in the three captured motions. The chosen refrain returns on beats 1, 3 and 5.
    private static final List<Integer> RONDO = List.of(0, 1, 0, 2, 0);
    record Pair(int lead, int answer) {}
    private final EnumMap<Motion, Pair> captures = new EnumMap<>(Motion.class);
    private int previous = -1;
    private int recital;
    private int lastAudition;
    private int rondoBeat;
    private int rondoRefrain;
    private RondoFolio unprinted;

    void printFolio(ServerPlayer player) {
        if (unprinted == null) {
            ConcertStage.overlay(player, "Finish five Rondo beats for a new folio");
        } else if (StarPrint.inkSheet(player, unprinted.paper())) {
            unprinted = null;
            ConcertStage.overlay(player, "Rondo Folio printed • Use in air to play");
        } else {
            ConcertStage.overlay(player, "Make room for the spare paper, then print again");
        }
    }

    boolean complete() {
        return captures.size() == ORDER.size();
    }

    void interrupt() {
        previous = -1;
    }

    String record(int first, int last, int lead, int answer) {
        Motion motion = null;
        if (first < last) {
            if (lead == answer) motion = Motion.MEET;
            else if (lead == first && previous == last) motion = Motion.RETURN;
            else if (previous == lead - 1 && previous == answer) motion = Motion.CROSS;
        }
        previous = lead;
        if (motion == null || captures.containsKey(motion)) return "";
        captures.put(motion, new Pair(lead, answer));
        return "Caught " + motion.label + " • " + captures.size() + "/3"
            + (complete() ? " • South: play Meet • Below: rondo" : "");
    }

    void visit(ServerPlayer player, BlockPos box, CodaScorefold score) {
        Motion active = null;
        String message;
        if (complete()) {
            lastAudition = recital;
            active = ORDER.get(recital);
            var pair = captures.get(active);
            score.playDuet(player, pair.lead, pair.answer);
            recital = (recital + 1) % ORDER.size();
            message = active.label + " • " + (pair.lead + 1) + "/7 " + score.corner(pair.lead)
                + " + " + (pair.answer + 1) + "/7 " + score.corner(pair.answer)
                + " • Next " + ORDER.get(recital).label;
        } else {
            var missing = ORDER.stream().filter(m -> !captures.containsKey(m)).toList();
            message = captures.size() + "/3 • Need " + String.join(", ", missing.stream().map(m -> m.label).toList())
                + " • " + missing.getFirst().hint;
        }
        draw(player, box, active);
        ConcertStage.overlay(player, "Escapement Dial • " + message);
    }

    void conduct(ServerPlayer player, BlockPos box, CodaScorefold score) {
        if (player.isShiftKeyDown()) {
            rondoBeat = 0;
            drawRondo(player, box, -1);
            ConcertStage.overlay(player, "Dial Rondo • Rewound • Next 1/5 " + ORDER.get(lastAudition).label);
            return;
        }
        if (rondoBeat == 0) rondoRefrain = lastAudition;
        Motion motion = rondoMotion(rondoBeat);
        var pair = captures.get(motion);
        score.playDuet(player, pair.lead, pair.answer);
        drawRondo(player, box, rondoBeat);
        int played = rondoBeat + 1;
        rondoBeat = played % RONDO.size();
        if (rondoBeat == 0) unprinted = new RondoFolio(score, ORDER.get(rondoRefrain), captures);
        String cue = rondoBeat == 0 ? "Complete • Plain paper below to print" : "Next " + rondoMotion(rondoBeat).label;
        ConcertStage.overlay(player, "Dial Rondo • " + played + "/5 " + motion.label + " • "
            + (pair.lead + 1) + " + " + (pair.answer + 1) + " • " + cue);
    }

    private Motion rondoMotion(int beat) {
        return rondoMotion(ORDER.get(rondoRefrain), beat);
    }

    static Motion rondoMotion(Motion refrain, int beat) {
        return ORDER.get((ORDER.indexOf(refrain) + RONDO.get(beat)) % ORDER.size());
    }

    private void drawRondo(ServerPlayer player, BlockPos box, int played) {
        // Viewed from below: three refrain beads on the rail, with the two answering beads on opposite sides.
        var center = Vec3.atBottomCenterOf(box).add(0, -.07, 0);
        var brass = new DustParticleOptions(0xe7ba68, .64f);
        for (int beat = 0; beat < RONDO.size(); beat++) {
            double depth = switch (RONDO.get(beat)) {
                case 1 -> -.14;
                case 2 -> .14;
                default -> 0;
            };
            var bead = center.add((beat - 2) * .18, 0, depth);
            for (int point = 0; point < 6; point++) {
                double angle = point * Math.PI / 3;
                GalleryTrail.spark(player, brass, bead.add(.055 * Math.cos(angle), 0, .055 * Math.sin(angle)));
            }
            if (beat <= played) GalleryTrail.spark(player, ParticleTypes.SCRAPE, bead);
            if (beat == played) GalleryTrail.spark(player, ParticleTypes.END_ROD, bead.add(0, -.06, 0));
        }
    }

    void draw(ServerPlayer player, BlockPos box) {
        draw(player, box, null);
    }

    private void draw(ServerPlayer player, BlockPos box, Motion active) {
        var center = Vec3.atCenterOf(box).add(0, .04, .54);
        var brass = new DustParticleOptions(0xc99c58, .65f);
        for (int tick = 0; tick < 12; tick++) {
            double angle = tick * Math.PI / 6;
            GalleryTrail.spark(player, brass, center.add(.40 * Math.sin(angle), .40 * Math.cos(angle), 0));
        }
        for (int slot = 0; slot < ORDER.size(); slot++) {
            var motion = ORDER.get(slot);
            var window = center.add((slot - 1) * .19, 0, .025);
            var rim = new DustParticleOptions(captures.containsKey(motion) ? 0x8ae3d0 : 0x736851, .64f);
            // Empty windows have an outline. Filled windows gain a center spark, and the playing one a hand.
            for (int corner = 0; corner < 4; corner++)
                GalleryTrail.spark(player, rim, window.add((corner % 2 == 0 ? -1 : 1) * .055, (corner < 2 ? -1 : 1) * .08, 0));
            if (captures.containsKey(motion)) GalleryTrail.spark(player, ParticleTypes.SCRAPE, window);
            if (motion == active) GalleryTrail.spark(player, ParticleTypes.END_ROD, window.add(0, .15, 0));
        }
    }
}
