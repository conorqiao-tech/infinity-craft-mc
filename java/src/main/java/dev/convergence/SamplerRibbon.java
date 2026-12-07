package dev.convergence;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** A trace of the last completed sampler set, indexed by original source rather than the face tapped. */
record SamplerRibbon(List<Integer> route, int low, int high, RibbonRotation rotation) {
    SamplerRibbon { route = List.copyOf(route); }

    static SamplerRibbon start(List<Integer> route) {
        return new SamplerRibbon(route, 0, route.size() - 1, null);
    }

    SamplerRibbon withRotation(RibbonRotation updated) {
        return new SamplerRibbon(route, low, high, updated);
    }

    private int step() {
        int remaining = high - low + 1;
        return route.size() - remaining;
    }

    private String ends() { return "North " + (low + 1) + ", south " + (high + 1); }

    SamplerRibbon play(ServerPlayer player, RosetteRound round, List<Direction> lanes, Direction face) {
        if (face == Direction.NORTH || face == Direction.SOUTH) return trace(player, round, lanes, face);
        return new SamplerRibbon(route, low, high, rotation.tap(player, round, route, lanes, face));
    }

    private SamplerRibbon trace(ServerPlayer player, RosetteRound round, List<Direction> lanes, Direction face) {
        int step = step();
        int target = route.get(step);
        boolean north = face == Direction.NORTH;
        if ((north ? low : high) != target) {
            String hint = target == low ? "Sneak-north" : "Sneak-south";
            ConcertStage.overlay(player, "Sampler Ribbon • Step " + (step + 1) + "/4 • Try source " + (target + 1)
                + " • " + hint + " • " + ends());
            return this;
        }
        var lane = lanes.get(target);
        String part = FlipWeave.soundPulse(player, round, lane, target);
        boolean complete = low == high;
        var nextRotation = rotation;
        if (complete && nextRotation == null) {
            nextRotation = RibbonRotation.open();
            player.sendSystemMessage(Component.literal("Ribbon Rotation unlocked • Sneak-west/east: turn start • Sneak-top: play"));
        }
        var next = complete ? new SamplerRibbon(route, 0, route.size() - 1, nextRotation)
            : new SamplerRibbon(route, north ? low + 1 : low, north ? high : high - 1, nextRotation);
        String heading = complete ? "Ribbon complete" : "Sampler Ribbon • Step " + (step + 1) + "/4";
        String source = "Source " + (target + 1) + (complete ? "" : "/4");
        String hint = "Next: source " + (next.route.get(next.step()) + 1);
        if (!complete) hint += " • " + next.ends();
        ConcertStage.overlay(player, heading + " • " + source + " • " + FlipWeave.lane(lane) + " • " + part + " • " + hint);
        return next;
    }

    void draw(ServerPlayer player, BlockPos desk) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 2.22, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        int step = step();
        for (int i = 0; i < route.size(); i++) {
            int source = route.get(i);
            var knot = center.add(right.scale((i - 1.5) * .31)).add(0, source * .11, 0);
            GalleryTrail.spark(player, i < step ? ParticleTypes.GLOW : ParticleTypes.WAX_OFF, knot);
            if (i == step) GalleryTrail.spark(player, ParticleTypes.END_ROD, knot.add(0, .20, 0));
            if (source == low) GalleryTrail.spark(player, ParticleTypes.WAX_ON, knot.add(0, -.10, 0));
            if (source == high) GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, knot.add(0, .10, 0));
        }
    }
}
