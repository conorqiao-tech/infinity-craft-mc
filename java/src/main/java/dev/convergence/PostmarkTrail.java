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
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

record PostmarkTrail(ResourceKey<Level> dimension, BlockPos table, DriftPostmark mark, Phase phase) {
    enum Phase { LAUNCH, RECALL, CROSSWIND }

    private static final Map<ServerPlayer, PostmarkTrail> routes = new WeakHashMap<>();
    private static final String[] NAMES = {"north","northeast","east","southeast","south","southwest","west","northwest"};
    private static final int[] EAST = {0,1,1,1,0,-1,-1,-1};
    private static final int[] SOUTH = {-1,-1,0,1,1,1,0,-1};

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer reader) || hand != InteractionHand.MAIN_HAND || reader.isSpectator()
                || hit.getDirection() != Direction.UP) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return InteractionResult.PASS;
            var block = level.getBlockState(pos);
            var held = reader.getMainHandItem();
            if (held.is(Items.STICK) && held.getComponentsPatch().isEmpty() && block.is(Blocks.STONE))
                return RosetteWeave.tap(reader, pos);
            if (held.is(Items.PAPER) && held.getComponentsPatch().isEmpty() && block.is(Blocks.STONE))
                return RosetteWeave.press(reader, pos);
            boolean chart = block.is(Blocks.CARTOGRAPHY_TABLE);
            var route = routes.get(reader);
            if (!chart && (route == null || !block.is(Blocks.STONE)
                || !route.dimension.equals(level.dimension()) || !route.accepts(pos))) return InteractionResult.PASS;
            var paper = DriftPostmark.read(held);
            if (paper == null || (!chart && !paper.equals(route.mark))) return InteractionResult.PASS;
            if (!chart && level.getChunkSource().getChunkNow(route.table.getX() >> 4, route.table.getZ() >> 4) == null) {
                return InteractionResult.PASS;
            }
            if (!chart && !level.getBlockState(route.table).is(Blocks.CARTOGRAPHY_TABLE)) {
                routes.remove(reader);
                return InteractionResult.PASS;
            }
            if (CodaPostcard.canListen(reader)) {
                if (chart) new PostmarkTrail(level.dimension(), pos.immutable(), paper, Phase.LAUNCH).chart(reader);
                else route.visit(reader, pos);
            }
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private int trailBearing() { return phase == Phase.RECALL ? mark.recall() : mark.bearing(); }

    static String directionName(int bearing) { return NAMES[bearing]; }

    int windBearing(boolean sun) { return (mark.bearing() + (sun ? 2 : 6)) % 8; }

    private boolean accepts(BlockPos pos) {
        if (phase == Phase.CROSSWIND)
            return pos.equals(stoneAt(windBearing(true))) || pos.equals(stoneAt(windBearing(false)));
        return pos.equals(stoneAt(trailBearing()));
    }

    BlockPos stoneAt(int bearing) {
        return table.offset(3 * EAST[bearing], 0, 3 * SOUTH[bearing]);
    }

    private void guide(ServerPlayer reader) {
        var origin = Vec3.atBottomCenterOf(table).add(0, 1.12, 0);
        var end = Vec3.atBottomCenterOf(stoneAt(trailBearing())).add(0, 1.12, 0);
        var ink = new DustParticleOptions(phase == Phase.RECALL ? 0x82d9cc : 0xf4a9c7, .85f);
        for (int step = 1; step <= 9; step++) GalleryTrail.spark(reader, ink, origin.lerp(end, step / 9.0));
        GalleryTrail.spark(reader, ParticleTypes.END_ROD, end);
        ConcertStage.overlay(reader, "Postmark Trail • " + (phase == Phase.RECALL ? "Recall" : "Launch") + " • Tap the " + NAMES[trailBearing()] + " stone");
    }

    private void chart(ServerPlayer reader) {
        RosetteWeave.clear(reader);
        routes.put(reader, this);
        guide(reader);
    }

    private void visit(ServerPlayer reader, BlockPos pos) {
        InfinityChimes.stopPlayback(reader);
        EncoreDuet.leave(reader);
        if (phase == Phase.CROSSWIND) {
            bloom(reader, pos);
            return;
        }
        var score = mark.score();
        CircuitConductor.soundVoice(reader, score.voice(), phase == Phase.RECALL ? score.chart() : score.pitch());
        if (phase == Phase.LAUNCH) {
            new PostmarkTrail(dimension, table, mark, Phase.RECALL).chart(reader);
            return;
        }
        routes.put(reader, new PostmarkTrail(dimension, table, mark, Phase.CROSSWIND));
        var center = Vec3.atBottomCenterOf(stoneAt(trailBearing())).add(0, 1.16, 0);
        for (int i = 0; i < 16; i++) {
            double angle = i * Math.PI / 8;
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, center.add(.42 * Math.cos(angle), 0, .42 * Math.sin(angle)));
        }
        for (boolean sun : new boolean[]{true, false}) {
            var tip = Vec3.atBottomCenterOf(stoneAt(windBearing(sun))).add(0, 1.18, 0);
            GalleryTrail.spark(reader, petalInk(sun), tip);
        }
        ConcertStage.overlay(reader, "Postmark delivered • Sun: " + NAMES[windBearing(true)] + " • Tide: " + NAMES[windBearing(false)]);
    }

    private static DustParticleOptions petalInk(boolean sun) {
        return new DustParticleOptions(sun ? 0xffbf58 : 0x5cdace, 1f);
    }

    private void bloom(ServerPlayer reader, BlockPos pos) {
        boolean sun = pos.equals(stoneAt(windBearing(true)));
        routes.remove(reader);
        RosetteWeave.open(reader, this, sun);
        var score = mark.score();
        CircuitConductor.soundVoice(reader, score.voice(), sun ? score.chart() : score.pitch());
        var center = Vec3.atBottomCenterOf(pos).add(0, 1.21, 0);
        var ink = petalInk(sun);
        int petals = sun ? 4 : 3;
        int samples = petals * 10;
        for (int i = 0; i < samples; i++) {
            double angle = 2 * Math.PI * i / samples;
            double radius = .49 * (.58 + .42 * Math.cos(petals * angle));
            GalleryTrail.spark(reader, ink, center.add(radius * Math.sin(angle), 0, -radius * Math.cos(angle)));
        }
        GalleryTrail.spark(reader, ParticleTypes.END_ROD, center);
        ConcertStage.overlay(reader, (sun ? "Sun rosette • Four petals" : "Tide rosette • Three petals") + " • Tap here with a plain stick to weave");
    }
}
