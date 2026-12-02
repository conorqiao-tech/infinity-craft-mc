package dev.convergence;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** The four recorded beats on the outward swing and the first three on the return. */
record PendulumCoda(int played, boolean folded) {
    static final int SWINGS = 7;

    boolean complete() {
        return played == SWINGS;
    }

    static PendulumCoda start(ServerPlayer player, BlockPos desk) {
        var coda = new PendulumCoda(0, false);
        coda.show(player, desk, "");
        return coda;
    }

    PendulumCoda tap(ServerPlayer player, HearthWindow window, BlockPos selected) {
        var mosaic = window.mosaic();
        if (complete()) {
            show(player, window.desk(), "");
            return this;
        }
        int pane = mosaic.melody().panes().get(phraseIndex(played));
        if (!selected.equals(mosaic.tile(window.desk(), pane))) {
            show(player, window.desk(), "Try again • ");
            return this;
        }
        window.card().strip().soundCanon(player, 3 - pane);
        var next = new PendulumCoda(played + 1, false);
        next.show(player, window.desk(), next.played == 4 ? "Turn back • " : "");
        return next;
    }

    static int phraseIndex(int swing) {
        return Math.min(swing, SWINGS - 1 - swing);
    }

    private void show(ServerPlayer player, BlockPos desk, String prefix) {
        var pivot = Vec3.atCenterOf(desk).add(0, 1.85, 0);
        int beat = phraseIndex(Math.max(0, played - 1));
        double angle = Math.toRadians(-54 + 36 * beat);
        var bob = pivot.add(.92 * Math.sin(angle), -.92 * Math.cos(angle), 0);
        var silver = new DustParticleOptions(0xb9dade, .65f);
        for (int link = 0; link < 7; link++)
            GalleryTrail.spark(player, silver, pivot.lerp(bob, link / 7.0));
        GalleryTrail.spark(player, ParticleTypes.END_ROD, bob);

        if (complete()) {
            for (int ray = 0; ray < 8; ray++) {
                double direction = ray * Math.PI / 4;
                GalleryTrail.spark(player, ParticleTypes.WAX_ON, bob.add(.22 * Math.cos(direction), .22 * Math.sin(direction), 0));
            }
            ConcertStage.overlay(player, folded ? "Pendulum Coda complete • Tap the desk with iron to restart"
                : "Pendulum Coda complete • Tap the desk with paper to keep your score • Iron restarts");
        } else {
            ConcertStage.overlay(player, prefix + "Pendulum Coda • Swing " + (played + 1) + "/7 • Play phrase beat "
                + (phraseIndex(played) + 1) + "/4");
        }
    }
}
