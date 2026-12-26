package dev.convergence;

import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Stitch 0 picks up the shuttle at the flower. Stitches 1–3 walk the triangle. */
record RosetteWeave(PostmarkTrail trail, boolean sun, int stitch) {
    private static final Map<ServerPlayer, RosetteWeave> looms = new WeakHashMap<>();

    static void open(ServerPlayer reader, PostmarkTrail trail, boolean sun) {
        looms.put(reader, new RosetteWeave(trail, sun, 0));
    }

    static void openAtStitchForTest(ServerPlayer reader, PostmarkTrail trail, boolean sun, int stitch) {
        looms.put(reader, new RosetteWeave(trail, sun, stitch));
    }

    static void clear(ServerPlayer reader) { looms.remove(reader); }

    private int bearing(int stop) {
        return switch (stop) {
            case 1 -> sun ? trail.mark().bearing() : trail.mark().recall();
            case 2 -> sun ? trail.mark().recall() : trail.mark().bearing();
            default -> trail.windBearing(sun);
        };
    }

    private Vec3 point(int stop) {
        return Vec3.atBottomCenterOf(trail.stoneAt(bearing(stop))).add(0, 1.24, 0);
    }

    static InteractionResult tap(ServerPlayer reader, BlockPos pos) {
        var weave = looms.get(reader);
        if (weave == null || weave.stitch > 3 || !weave.trail.dimension().equals(reader.level().dimension())
            || !pos.equals(weave.trail.stoneAt(weave.bearing(weave.stitch)))) return InteractionResult.PASS;
        if (reader.level().getChunkSource().getChunkNow(weave.trail.table().getX() >> 4, weave.trail.table().getZ() >> 4) == null)
            return InteractionResult.PASS;
        if (!reader.level().getBlockState(weave.trail.table()).is(Blocks.CARTOGRAPHY_TABLE)) {
            clear(reader);
            return InteractionResult.PASS;
        }
        if (CodaPostcard.canListen(reader)) weave.advance(reader);
        return InteractionResult.SUCCESS_SERVER;
    }

    static InteractionResult press(ServerPlayer reader, BlockPos pos) {
        var weave = looms.get(reader);
        if (weave == null || weave.stitch != 4 || !weave.trail.dimension().equals(reader.level().dimension())
            || !pos.equals(weave.trail.stoneAt(weave.bearing(0)))) return InteractionResult.PASS;
        if (reader.level().getChunkSource().getChunkNow(weave.trail.table().getX() >> 4, weave.trail.table().getZ() >> 4) == null)
            return InteractionResult.PASS;
        if (!reader.level().getBlockState(weave.trail.table()).is(Blocks.CARTOGRAPHY_TABLE)) {
            clear(reader);
            return InteractionResult.PASS;
        }
        if (CodaPostcard.canListen(reader)) {
            if (StarPrint.inkSheet(reader, new WovenSwatch(weave.trail.mark(), weave.sun).paper())) {
                clear(reader);
                ConcertStage.overlay(reader, "Swatch pressed • Hang it in a wall frame");
            } else ConcertStage.overlay(reader, "Make room for the remaining sheets and press again");
        }
        return InteractionResult.SUCCESS_SERVER;
    }

    private void advance(ServerPlayer reader) {
        var score = trail.mark().score();
        if (stitch > 0) {
            InfinityChimes.stopPlayback(reader);
            EncoreDuet.leave(reader);
            var note = stitch == 3 || bearing(stitch) == trail.mark().bearing() ? score.pitch() : score.chart();
            CircuitConductor.soundVoice(reader, score.voice(), note);
            if (stitch == 3 && score.chart() != note) CircuitConductor.soundVoice(reader, score.voice(), score.chart());
            for (int edge = 1; edge <= stitch; edge++) thread(reader, point(edge-1), point(edge));
        }
        if (stitch < 3) {
            var next = new RosetteWeave(trail, sun, stitch+1);
            looms.put(reader, next);
            GalleryTrail.spark(reader, ParticleTypes.END_ROD, next.point(next.stitch));
            ConcertStage.overlay(reader, "Rosette Weave • Stitch " + next.stitch + "/3 • " + PostmarkTrail.directionName(next.bearing(next.stitch)));
            return;
        }
        looms.put(reader, new RosetteWeave(trail, sun, 4));
        var flower = point(0);
        for (int row = 1; row <= 3; row++) {
            double fraction = row / 4.0;
            thread(reader, flower.lerp(point(1), fraction), flower.lerp(point(2), fraction));
        }
        ConcertStage.overlay(reader, (sun ? "Sun" : "Tide") + " weave complete • Press paper here for a swatch");
    }

    private void thread(ServerPlayer reader, Vec3 from, Vec3 to) {
        var ink = new DustParticleOptions(sun ? 0xffbf58 : 0x5cdace, .85f);
        for (int i = 0; i <= 8; i++) GalleryTrail.spark(reader, ink, from.lerp(to, i/8.0));
    }
}
