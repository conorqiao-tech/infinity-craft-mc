package dev.convergence;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Turn the start of a recorded route or play from its independent circular cursor. */
record RibbonRotation(int start, int nextSlot, int lastPlayed, boolean printAvailable) {
    static RibbonRotation open() { return new RibbonRotation(0, 0, -1, false); }

    RibbonRotation claimed() {
        return new RibbonRotation(start, nextSlot, lastPlayed, false);
    }

    RibbonRotation tap(ServerPlayer player, RosetteRound round, List<Integer> route, List<Direction> lanes, Direction face) {
        if (face != Direction.UP) {
            int turned = Math.floorMod(start + (face == Direction.EAST ? 1 : -1), route.size());
            ConcertStage.overlay(player, "Ribbon Rotation • Start slot " + (turned + 1) + " • Source "
                + (route.get(turned) + 1) + " • Sneak-top: play");
            return new RibbonRotation(turned, turned, -1, false);
        }
        int source = route.get(nextSlot);
        var lane = lanes.get(source);
        String part = FlipWeave.soundPulse(player, round, lane, source);
        int next = (nextSlot + 1) % route.size();
        boolean finishedLap = next == start;
        boolean available = printAvailable || finishedLap;
        ConcertStage.overlay(player, "Rotation • Slot " + (nextSlot + 1) + " • Source " + (source + 1) + " • "
            + FlipWeave.lane(lane) + " • " + part + " • Next slot " + (next + 1));
        if (finishedLap && !printAvailable) {
            player.sendSystemMessage(Component.literal(
                "Ribbon Keepsake ready • Sneak-tap the lectern top with plain paper to print this rotation"));
        }
        return new RibbonRotation(start, next, nextSlot, available);
    }

    private static Vec3 point(Vec3 center, Vec3 right, double slot) {
        double angle = slot * 2 * Math.PI / PetalCanon.PULSES;
        return center.add(right.scale(.37 * Math.sin(angle))).add(0, .37 * Math.cos(angle), 0);
    }

    void draw(ServerPlayer player, BlockPos desk) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 2.42, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int slot = 0; slot < PetalCanon.PULSES; slot++) {
            var knot = point(center, right, slot);
            GalleryTrail.spark(player, ParticleTypes.GLOW, knot);
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, point(center, right, slot + 1.0 / 3));
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, point(center, right, slot + 2.0 / 3));
            if (slot == start) GalleryTrail.spark(player, ParticleTypes.WAX_ON, knot.subtract(right.scale(.07)));
            if (slot == nextSlot) GalleryTrail.spark(player, ParticleTypes.END_ROD, knot.add(right.scale(.07)));
            if (slot == lastPlayed) GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, knot);
        }
    }
}
