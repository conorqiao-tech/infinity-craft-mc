package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Both strands advance the same pulse. A baton can cross to the other strand at any beat. */
record FlipWeave(List<Direction> pending, ShuttleReturn shuttle) {
    FlipWeave { pending = List.copyOf(pending); }

    static FlipWeave start() { return new FlipWeave(List.of(), null); }

    static String lane(Direction strand) { return strand == Direction.WEST ? "West" : "East"; }

    static boolean kept(Direction strand, int pulse) {
        return (strand == Direction.WEST) == (pulse % 2 == 0);
    }

    FlipWeave withShuttle(ShuttleReturn updated) {
        return new FlipWeave(pending, updated);
    }

    static String soundPulse(ServerPlayer player, RosetteRound round, Direction strand, int pulse) {
        var trio = round.cadence().trio();
        var recorded = trio.canon().cutoff().choices().get(pulse);
        boolean useKept = kept(strand, pulse);
        var voice = useKept ? recorded : recorded.opposite();
        return (useKept ? "Kept" : "Flip") + " • " + CanonCutoff.soundPart(player, round, trio, voice, pulse);
    }

    FlipWeave play(ServerPlayer player, RosetteRound round, Direction strand) {
        int pulse = pending.size();
        String part = soundPulse(player, round, strand, pulse);
        var phrase = new ArrayList<>(pending);
        phrase.add(strand);
        boolean complete = phrase.size() == PetalCanon.PULSES;
        int next = complete ? 0 : phrase.size();
        ConcertStage.overlay(player, "Flip Weave • " + lane(strand) + " • Pulse " + (pulse + 1) + "/4 • "
            + part + " • Next: " + (next + 1) + (complete ? " • Top: Shuttle Return" : ""));
        return complete ? new FlipWeave(List.of(), new ShuttleReturn(phrase, 0, null)) : new FlipWeave(phrase, shuttle);
    }

    boolean accepts(Direction face, boolean sneaking) {
        if (sneaking) {
            var ribbon = shuttle == null || shuttle.sampler() == null ? null : shuttle.sampler().ribbon();
            return ribbon != null && (face == Direction.NORTH || face == Direction.SOUTH
                || (face != Direction.DOWN && ribbon.rotation() != null));
        }
        return switch (face) {
            case WEST, EAST -> true;
            case UP -> shuttle != null;
            case NORTH, SOUTH -> shuttle != null && shuttle.sampler() != null;
            default -> false;
        };
    }

    FlipWeave playStick(ServerPlayer player, RosetteRound round, Direction face) {
        if (player.isShiftKeyDown()) return new FlipWeave(pending, shuttle.sample(player, round, face));
        return switch (face) {
            case UP -> new FlipWeave(pending, shuttle.play(player, round));
            case NORTH, SOUTH -> new FlipWeave(pending, shuttle.sample(player, round, face));
            case WEST, EAST -> play(player, round, face);
            default -> throw new IllegalArgumentException("Unexpected weave face: " + face);
        };
    }

    void drawStick(ServerPlayer player, BlockPos desk, Direction face) {
        if (player.isShiftKeyDown()) {
            var ribbon = shuttle.sampler().ribbon();
            if (face == Direction.NORTH || face == Direction.SOUTH) ribbon.draw(player, desk);
            else ribbon.rotation().draw(player, desk);
            return;
        }
        switch (face) {
            case UP -> shuttle.draw(player, desk);
            case NORTH, SOUTH -> shuttle.sampler().draw(player, desk);
            case WEST, EAST -> draw(player, desk);
            default -> throw new IllegalArgumentException("Unexpected weave face: " + face);
        }
    }

    private static Vec3 point(Vec3 center, Vec3 right, Direction strand, int pulse) {
        return center.add(right.scale((pulse - 1.5) * .30)).add(0, kept(strand, pulse) ? .11 : -.11, 0);
    }

    void draw(ServerPlayer player, BlockPos desk) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 3.80, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        int nextPulse = pending.size();
        Direction lastStrand = pending.isEmpty() ? null : pending.getLast();
        if (lastStrand == null && shuttle != null) lastStrand = shuttle.lanes().getLast();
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
