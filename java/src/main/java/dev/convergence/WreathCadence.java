package dev.convergence;

import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** A listening phrase follows the three directed edges of the player's last completed lap. */
record WreathCadence(int solved, boolean heardFrom, boolean heardTo, WreathTrio trio) {
    private static final int EDGES = 3;

    boolean complete() {
        return solved == EDGES;
    }

    String edgeLabel(RosetteRound round) {
        return "Edge " + (solved + 1) + "/3 • Petals " + (round.petalAt(solved) + 1) + " → " + (round.petalAt(solved + 1) + 1);
    }

    WreathCadence tap(ServerPlayer player, RosetteRound round, Direction face) {
        if (complete()) {
            if (player.isShiftKeyDown() && face == Direction.SOUTH) {
                return new WreathCadence(solved, heardFrom, heardTo, WreathTrio.start(player, round));
            }
            if (trio != null && face != Direction.WEST) {
                return new WreathCadence(solved, heardFrom, heardTo, trio.tap(player, round, face));
            }
            ConcertStage.overlay(player, "Wreath Cadence complete • Sneak-south: Wreath Trio • Sneak-top: replay");
            return this;
        }
        var rosette = round.rosette();
        var score = rosette.bill().folio().score();
        int from = rosette.noteAtPetal(round.petalAt(solved)).panel();
        int to = rosette.noteAtPetal(round.petalAt(solved + 1)).panel();
        var first = score.panelPitches(from);
        var second = score.panelPitches(to);
        if (face == Direction.NORTH || face == Direction.SOUTH) {
            boolean departure = face == Direction.NORTH;
            score.soundPanel(player, departure ? from : to);
            var next = new WreathCadence(solved, heardFrom || departure, heardTo || !departure, null);
            ConcertStage.overlay(player, edgeLabel(round) + " • From: " + pitches(next.heardFrom, first)
                + " • To: " + pitches(next.heardTo, second)
                + (next.heardFrom && next.heardTo ? " • Sneak W: Echo, E: Harmony" : ""));
            return next;
        }
        if (!heardFrom || !heardTo) {
            ConcertStage.overlay(player, edgeLabel(round) + " • Hear both petals: north from, south to");
            return this;
        }
        boolean echo = Set.copyOf(first).equals(Set.copyOf(second));
        if ((face == Direction.WEST) != echo) {
            ConcertStage.overlay(player, edgeLabel(round) + " • Try again • From: " + pitches(true, first)
                + " • To: " + pitches(true, second));
            return this;
        }
        score.playDuet(player, from, to);
        var next = new WreathCadence(solved + 1, false, false, null);
        ConcertStage.overlay(player, (echo ? "Echo" : "Harmony") + " • " + next.solved + "/3 • "
            + (next.complete() ? "Wreath Cadence complete • Sneak-south: Wreath Trio" : next.edgeLabel(round)));
        return next;
    }

    private static String pitches(boolean heard, List<StarLoom.Chart> chord) {
        return heard ? String.join(" + ", chord.stream().map(p -> p.label).toList()) : "unheard";
    }

    void draw(ServerPlayer player, BlockPos desk) {
        if (trio != null) {
            trio.draw(player, desk);
            return;
        }
        var center = Vec3.atBottomCenterOf(desk).add(0, 2.02, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int i = 0; i < EDGES; i++) {
            var beat = center.add(right.scale((i - 1) * .26));
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, beat);
            if (i < solved) {
                GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, beat.add(0, .14, 0));
            } else if (i == solved) {
                GalleryTrail.spark(player, ParticleTypes.END_ROD, beat.add(0, -.09, 0));
                if (heardFrom) GalleryTrail.spark(player, ParticleTypes.GLOW, beat.subtract(right.scale(.06)));
                if (heardTo) GalleryTrail.spark(player, ParticleTypes.GLOW, beat.add(right.scale(.06)));
            }
        }
    }
}
