package dev.convergence;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** A north-up floor projection. Dawn reflects columns and dusk reflects rows. */
record ShadowMosaic(boolean dusk, int lit, MosaicMelody melody) {
    BlockPos tile(BlockPos desk, int pane) {
        return desk.offset(cornerOffset(dusk, pane));
    }

    static BlockPos cornerOffset(boolean dusk, int pane) {
        int east = pane % 2 == 0 ? -1 : 1;
        int south = pane < 2 ? -1 : 1;
        return new BlockPos(dusk ? east : -east, 0, dusk ? -south : south);
    }

    ShadowMosaic tap(ServerPlayer player, HearthWindow window, BlockPos selected) {
        if (lit == 4) {
            show(player, window, "");
            return this;
        }
        if (!selected.equals(tile(window.desk(), lit))) {
            show(player, window, "Try again • ");
            return this;
        }
        window.card().strip().soundCanon(player, 3 - lit);
        var next = new ShadowMosaic(dusk, lit + 1, MosaicMelody.EMPTY);
        next.show(player, window, "");
        return next;
    }

    void show(ServerPlayer player, HearthWindow window, String prefix) {
        for (int pane = 0; pane < lit; pane++) {
            var point = Vec3.atCenterOf(tile(window.desk(), pane)).add(0, .57, 0);
            boolean twin = window.card().strip().canonNotes(3 - pane).size() == 2;
            var ink = new DustParticleOptions(twin ? 0x58d6d1 : 0xffbe66, .85f);
            GalleryTrail.spark(player, ink, point.add(-.22, 0, 0));
            GalleryTrail.spark(player, ink, point.add(.22, 0, 0));
            GalleryTrail.spark(player, ink, point.add(0, 0, -.22));
            GalleryTrail.spark(player, ink, point.add(0, 0, .22));
            if (twin) {
                GalleryTrail.spark(player, ParticleTypes.WAX_ON, point.add(-.08, 0, 0));
                GalleryTrail.spark(player, ParticleTypes.WAX_ON, point.add(.08, 0, 0));
            } else GalleryTrail.spark(player, ParticleTypes.WAX_ON, point);
        }
        if (lit == 4) GalleryTrail.spark(player, ParticleTypes.END_ROD, Vec3.atCenterOf(window.desk()).add(0, .8, 0));
        String light = dusk ? "Dusk" : "Dawn";
        String cue = lit == 4 ? "Shadow Mosaic complete • Compose four tile taps with plain copper" : "Pane " + (lit + 1) + "/4 • "
            + (dusk ? "reflect north ↔ south" : "reflect east ↔ west");
        ConcertStage.overlay(player, prefix + light + " • " + cue);
    }
}
