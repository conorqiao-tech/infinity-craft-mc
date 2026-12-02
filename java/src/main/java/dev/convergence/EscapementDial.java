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
    private enum Motion {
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
    private record Pair(int lead, int answer) {}
    private final EnumMap<Motion, Pair> captures = new EnumMap<>(Motion.class);
    private int previous = -1;
    private int recital;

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
            + (captures.size() == ORDER.size() ? " • South: play Meet" : "");
    }

    void visit(ServerPlayer player, BlockPos box, CodaScorefold score) {
        Motion active = null;
        String message;
        if (captures.size() == ORDER.size()) {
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
