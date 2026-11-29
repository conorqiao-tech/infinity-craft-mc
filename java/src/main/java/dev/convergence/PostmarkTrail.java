package dev.convergence;

import java.util.Map;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

record PostmarkTrail(ResourceKey<Level> dimension, BlockPos table, DriftPostmark mark, boolean launched) {
    private static final Map<ServerPlayer, PostmarkTrail> routes = new WeakHashMap<>();
    private static final String[] NAMES = {"north","northeast","east","southeast","south","southwest","west","northwest"};
    private static final int[] EAST = {0,1,1,1,0,-1,-1,-1};
    private static final int[] SOUTH = {-1,-1,0,1,1,1,0,-1};

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer reader) || hand != InteractionHand.MAIN_HAND || reader.isSpectator()
                || hit.getDirection() != Direction.UP) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            var block = level.getBlockState(pos);
            boolean chart = block.is(Blocks.CARTOGRAPHY_TABLE);
            var route = routes.get(reader);
            if (!chart && (route == null || !block.is(Blocks.STONE)
                || !route.dimension.equals(level.dimension()) || !pos.equals(route.nextStone()))) return InteractionResult.PASS;
            var paper = DriftPostmark.read(reader.getMainHandItem());
            if (paper == null || (!chart && !paper.equals(route.mark))) return InteractionResult.PASS;
            if (!chart && !level.getBlockState(route.table).is(Blocks.CARTOGRAPHY_TABLE)) {
                routes.remove(reader);
                return InteractionResult.PASS;
            }
            if (CodaPostcard.canListen(reader)) {
                if (chart) new PostmarkTrail(level.dimension(), pos.immutable(), paper, false).chart(reader);
                else route.visit(reader);
            }
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private int bearing() { return launched ? mark.recall() : mark.bearing(); }

    private BlockPos nextStone() {
        return table.offset(3 * EAST[bearing()], 0, 3 * SOUTH[bearing()]);
    }

    private void guide(ServerPlayer reader) {
        var origin = Vec3.atBottomCenterOf(table).add(0, 1.12, 0);
        var end = Vec3.atBottomCenterOf(nextStone()).add(0, 1.12, 0);
        var ink = new DustParticleOptions(launched ? 0x82d9cc : 0xf4a9c7, .85f);
        for (int step = 1; step <= 9; step++) GalleryTrail.spark(reader, ink, origin.lerp(end, step / 9.0));
        GalleryTrail.spark(reader, ParticleTypes.END_ROD, end);
        ConcertStage.overlay(reader, "Postmark Trail • " + (launched ? "Recall" : "Launch") + " • Tap the " + NAMES[bearing()] + " stone");
    }

    private void chart(ServerPlayer reader) {
        routes.put(reader, this);
        guide(reader);
    }

    private void visit(ServerPlayer reader) {
        InfinityChimes.stopPlayback(reader);
        EncoreDuet.leave(reader);
        var score = mark.score();
        CircuitConductor.soundVoice(reader, score.voice(), launched ? score.chart() : score.pitch());
        if (!launched) {
            new PostmarkTrail(dimension, table, mark, true).chart(reader);
            return;
        }
        routes.remove(reader);
        var center = Vec3.atBottomCenterOf(nextStone()).add(0, 1.16, 0);
        for (int i = 0; i < 16; i++) {
            double angle = i * Math.PI / 8;
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, center.add(.42 * Math.cos(angle), 0, .42 * Math.sin(angle)));
        }
        ConcertStage.overlay(reader, "Postmark delivered • " + NAMES[mark.bearing()] + " → " + NAMES[mark.recall()]);
    }
}
