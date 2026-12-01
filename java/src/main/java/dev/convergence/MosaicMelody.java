package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Four pane indices, chosen by the player in the currently reflected floor. */
record MosaicMelody(List<Integer> panes, int nextBeat, PendulumCoda coda) {
    static final MosaicMelody EMPTY = new MosaicMelody(List.of(), 0, null);

    MosaicMelody { panes = List.copyOf(panes); }

    MosaicMelody tap(ServerPlayer player, HearthWindow window, BlockPos selected) {
        var mosaic = window.mosaic();
        if (selected.equals(window.desk())) {
            if (player.isShiftKeyDown()) {
                ConcertStage.overlay(player, "Mosaic Melody cleared • Tap four tiles with copper");
                return EMPTY;
            }
            if (panes.size() < 4) {
                ConcertStage.overlay(player, "Mosaic Melody • " + panes.size() + "/4 beats • Tap any tile with copper");
                return this;
            }
            play(player, window, nextBeat);
            return new MosaicMelody(panes, (nextBeat + 1) % 4, coda);
        }
        if (panes.size() == 4) {
            ConcertStage.overlay(player, "Phrase full • Tap the desk to play • Sneak-tap the desk to clear");
            return this;
        }
        for (int pane = 0; pane < 4; pane++) {
            if (!selected.equals(mosaic.tile(window.desk(), pane))) continue;
            var notes = new ArrayList<>(panes);
            notes.add(pane);
            var recorded = new MosaicMelody(notes, 0, null);
            recorded.play(player, window, notes.size() - 1);
            return recorded;
        }
        return this;
    }

    MosaicMelody tapCoda(ServerPlayer player, HearthWindow window, BlockPos pos) {
        var next = pos.equals(window.desk()) ? PendulumCoda.start(player, pos) : coda.tap(player, window, pos);
        return new MosaicMelody(panes, nextBeat, next);
    }

    private void play(ServerPlayer player, HearthWindow window, int beat) {
        window.card().strip().soundCanon(player, 3 - panes.get(beat));
        var copper = new DustParticleOptions(0xedaa77, .65f);
        Vec3 previous = null;
        for (int i = 0; i < panes.size(); i++) {
            var tile = window.mosaic().tile(window.desk(), panes.get(i));
            var point = Vec3.atCenterOf(tile).add(0, .63, 0);
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, point);
            if (previous != null) {
                for (int step = 1; step < 8; step++) {
                    double t = step / 8.0;
                    var arch = previous.lerp(point, t).add(0, .95 * t * (1 - t), 0);
                    GalleryTrail.spark(player, copper, arch);
                }
            }
            if (i == beat) GalleryTrail.spark(player, ParticleTypes.END_ROD, point.add(0, .3, 0));
            previous = point;
        }
        ConcertStage.overlay(player, "Mosaic Melody • Beat " + (beat + 1) + "/4"
            + (panes.size() == 4 ? " • Desk: copper plays • Iron nugget starts coda" : " • Tap a tile to add a beat"));
    }
}
