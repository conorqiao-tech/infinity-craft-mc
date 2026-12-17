package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Tap either end of the remaining contiguous interval of original source pulses. */
record ShuttleSampler(int low, int high, List<Integer> picks, SamplerRibbon ribbon) {
    ShuttleSampler { picks = List.copyOf(picks); }

    static ShuttleSampler start() { return new ShuttleSampler(0, PetalCanon.PULSES - 1, List.of(), null); }

    ShuttleSampler withRibbon(SamplerRibbon updated) {
        return new ShuttleSampler(low, high, picks, updated);
    }

    ShuttleSampler play(ServerPlayer player, RosetteRound round, List<Direction> lanes, Direction face) {
        if (player.isShiftKeyDown()) {
            return new ShuttleSampler(low, high, picks, ribbon.play(player, round, lanes, face));
        }
        boolean north = face == Direction.NORTH;
        int source = north ? low : high;
        var lane = lanes.get(source);
        String part = FlipWeave.soundPulse(player, round, lane, source);
        var order = new ArrayList<>(picks);
        order.add(source);
        boolean finished = low == high;
        int nextLow = finished ? 0 : north ? low + 1 : low;
        int nextHigh = finished ? lanes.size() - 1 : north ? high : high - 1;
        ConcertStage.overlay(player, "Shuttle Sampler • " + (north ? "North" : "South") + " • Source " + (source + 1)
            + "/4 • " + FlipWeave.lane(lane) + " • " + part + " • Next: north " + (nextLow + 1)
            + ", south " + (nextHigh + 1) + (finished ? " • New set • Sampler Ribbon: sneak north/south for source " + (order.getFirst() + 1) : ""));
        return finished ? new ShuttleSampler(nextLow, nextHigh, List.of(), SamplerRibbon.start(order))
            : new ShuttleSampler(nextLow, nextHigh, order, ribbon);
    }

    void draw(ServerPlayer player, BlockPos desk) {
        int lastSource = picks.isEmpty() ? -1 : picks.getLast();
        if (lastSource < 0 && ribbon != null) lastSource = ribbon.route().getLast();
        var center = Vec3.atBottomCenterOf(desk).add(0, 2.26, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int source = 0; source < PetalCanon.PULSES; source++) {
            var bead = center.add(right.scale((source - 1.5) * .30));
            boolean available = source >= low && source <= high;
            GalleryTrail.spark(player, available ? ParticleTypes.GLOW : ParticleTypes.WAX_OFF, bead);
            if (source == low) GalleryTrail.spark(player, ParticleTypes.WAX_ON, bead.add(0, -.12, 0));
            if (source == high) GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, bead.add(0, .12, 0));
            if (source == lastSource) GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, bead);
        }
    }
}
