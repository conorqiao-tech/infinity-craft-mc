package dev.convergence;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Read the saved lanes in reverse while sounding each voice at its original source pulse. */
record ShuttleReturn(List<Direction> lanes, int nextStep, ShuttleSampler sampler) {
    ShuttleReturn { lanes = List.copyOf(lanes); }

    ShuttleReturn play(ServerPlayer player, RosetteRound round) {
        int source = lanes.size() - 1 - nextStep;
        var lane = lanes.get(source);
        String part = FlipWeave.soundPulse(player, round, lane, source);
        int next = (nextStep + 1) % lanes.size();
        boolean unlock = next == 0 && sampler == null;
        ConcertStage.overlay(player, "Shuttle Return • Return " + (nextStep + 1) + "/4 • Source " + (source + 1)
            + "/4 • " + FlipWeave.lane(lane) + " • " + part + " • Next: " + (next + 1) + "/4"
            + (unlock ? " • North/south: Shuttle Sampler" : ""));
        return new ShuttleReturn(lanes, next, unlock ? ShuttleSampler.start() : sampler);
    }

    ShuttleReturn sample(ServerPlayer player, RosetteRound round, Direction face) {
        return new ShuttleReturn(lanes, nextStep, sampler.play(player, round, lanes, face));
    }

    ShuttleReturn withSampler(ShuttleSampler updated) {
        return new ShuttleReturn(lanes, nextStep, updated);
    }

    void draw(ServerPlayer player, BlockPos desk) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 2.08, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        int played = Math.floorMod(nextStep - 1, lanes.size());
        Vec3 previous = null;
        for (int step = 0; step < lanes.size(); step++) {
            var lane = lanes.get(lanes.size() - 1 - step);
            var column = center.add(right.scale((step - 1.5) * .30));
            var bead = column.add(0, lane == Direction.WEST ? .16 : 0, 0);
            if (previous != null) {
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, previous.lerp(bead, 1.0 / 3));
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, previous.lerp(bead, 2.0 / 3));
            }
            GalleryTrail.spark(player, lane == Direction.WEST ? ParticleTypes.GLOW : ParticleTypes.WAX_ON, bead);
            if (step == played) GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, bead);
            if (step == nextStep) GalleryTrail.spark(player, ParticleTypes.END_ROD, column.add(0, -.10, 0));
            previous = bead;
        }
    }
}
