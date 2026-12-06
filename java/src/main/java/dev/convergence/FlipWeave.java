package dev.convergence;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Both strands advance the same pulse. A baton can cross to the other strand at any beat. */
record FlipWeave(int nextPulse, Direction lastStrand) {
    private static boolean kept(Direction strand, int pulse) {
        return (strand == Direction.WEST) == (pulse % 2 == 0);
    }

    FlipWeave play(ServerPlayer player, RosetteRound round, Direction strand) {
        var trio = round.cadence().trio();
        var recorded = trio.canon().cutoff().choices().get(nextPulse);
        boolean useKept = kept(strand, nextPulse);
        var voice = useKept ? recorded : recorded.opposite();
        var part = CanonCutoff.soundPart(player, round, trio, voice, nextPulse);
        int next = (nextPulse + 1) % PetalCanon.PULSES;
        ConcertStage.overlay(player, "Flip Weave • " + (strand == Direction.WEST ? "West" : "East")
            + " • Pulse " + (nextPulse + 1) + "/4 • " + (useKept ? "Kept" : "Flip") + " • " + part
            + " • Next: " + (next + 1));
        return new FlipWeave(next, strand);
    }

    private static Vec3 point(Vec3 center, Vec3 right, Direction strand, int pulse) {
        return center.add(right.scale((pulse - 1.5) * .30)).add(0, kept(strand, pulse) ? .11 : -.11, 0);
    }

    void draw(ServerPlayer player, BlockPos desk) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 3.80, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        int previous = Math.floorMod(nextPulse - 1, PetalCanon.PULSES);
        for (var strand : new Direction[]{Direction.WEST, Direction.EAST}) {
            var ink = strand == Direction.WEST ? ParticleTypes.GLOW : ParticleTypes.WAX_ON;
            for (int pulse = 0; pulse < PetalCanon.PULSES; pulse++) {
                var here = point(center, right, strand, pulse);
                if (pulse > 0) {
                    var from = point(center, right, strand, pulse - 1);
                    GalleryTrail.spark(player, ink, from.lerp(here, 1.0 / 3));
                    GalleryTrail.spark(player, ink, from.lerp(here, 2.0 / 3));
                }
                GalleryTrail.spark(player, ink, here);
                if (strand == lastStrand && pulse == previous) GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, here);
            }
        }
        GalleryTrail.spark(player, ParticleTypes.END_ROD, center.add(right.scale((nextPulse - 1.5) * .30)).add(0, -.19, 0));
    }
}
