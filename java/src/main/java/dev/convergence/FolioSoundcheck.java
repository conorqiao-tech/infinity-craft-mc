package dev.convergence;

import java.util.List;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import dev.convergence.EscapementDial.Motion;

/** The first occurrence of each voice in a printed A–B–A–C–A phrase. */
record FolioSoundcheck(ResourceKey<Level> dimension, BlockPos desk, RondoFolio folio, int proved, boolean heard) {
    private static final List<Integer> BEATS = List.of(0, 1, 3);
    private static final String FACES = "West Meet • North Cross • East Return";
    private static final AttachmentType<FolioSoundcheck> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "folio_soundcheck"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || hand != InteractionHand.MAIN_HAND || p.isSpectator()
                || !level.getBlockState(hit.getBlockPos()).is(Blocks.NOTE_BLOCK)) return InteractionResult.PASS;
            var folio = RondoFolio.read(p.getMainHandItem());
            if (folio == null) return InteractionResult.PASS;
            if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
            var pos = hit.getBlockPos();
            var face = hit.getDirection();
            var current = p.getAttached(ACTIVE);
            if (current == null || !current.desk.equals(pos) || !current.dimension.equals(level.dimension())
                || !current.folio.equals(folio)) {
                if (face != Direction.UP) {
                    ConcertStage.overlay(p, "Folio Soundcheck • Tap the top to start");
                    return InteractionResult.SUCCESS_SERVER;
                }
                current = new FolioSoundcheck(level.dimension(), pos.immutable(), folio, 0, false);
            }
            current.tap(p, face);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private Motion motion(int round) {
        return EscapementDial.rondoMotion(folio.refrain(), BEATS.get(round));
    }

    private FolioSoundcheck progress(ServerPlayer player, int count, boolean listen) {
        var next = new FolioSoundcheck(dimension, desk, folio, count, listen);
        player.setAttached(ACTIVE, next);
        return next;
    }

    private void tap(ServerPlayer player, Direction face) {
        if (face == Direction.UP && player.isShiftKeyDown()) {
            progress(player, 0, false).draw(player);
            ConcertStage.overlay(player, "Folio Soundcheck • Reset • Tap the top for round 1");
            return;
        }
        if (proved == BEATS.size()) {
            draw(player);
            ConcertStage.overlay(player, "Soundcheck sealed • 3/3 • Sneak-tap top to restart");
            return;
        }
        var pair = folio.pairs().get(motion(proved));
        String panelCue = "Lead " + (pair.lead() + 1) + " → answer " + (pair.answer() + 1);
        String round = "Round " + (proved + 1) + "/3";
        if (face == Direction.UP) {
            folio.score().playDuet(player, pair.lead(), pair.answer());
            progress(player, proved, true).draw(player);
            ConcertStage.overlay(player, round + " • " + panelCue + " • " + FACES);
            return;
        }
        if (!heard) {
            ConcertStage.overlay(player, round + " • Tap the top to hear the pair");
            return;
        }
        var choice = switch (face) {
            case WEST -> Motion.MEET;
            case NORTH -> Motion.CROSS;
            case EAST -> Motion.RETURN;
            default -> null;
        };
        if (choice != motion(proved)) {
            ConcertStage.overlay(player, (choice == null ? "" : "Try again • ") + panelCue + " • " + FACES);
            return;
        }
        var next = progress(player, proved + 1, false);
        next.draw(player);
        String result = next.proved == BEATS.size() ? "Soundcheck sealed • 3/3" :
            choice.label + " stamped • " + next.proved + "/3 • Tap top for round " + (next.proved + 1);
        ConcertStage.overlay(player, result);
    }

    private void draw(ServerPlayer player) {
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var rail = Vec3.atBottomCenterOf(desk).add(0, 1.24, 0);
        var ink = new DustParticleOptions(0x75d7cf, .63f);
        for (int index = 0; index < BEATS.size(); index++) {
            var slot = rail.add(right.scale((index - 1) * .31));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, slot.add(0, -.14, 0));
            if (index < proved) {
                // A lozenge, crossing strokes and a returning arrow match the printed motion symbols.
                int[][] points = switch (motion(index)) {
                    case MEET -> MEET_STAMP;
                    case CROSS -> CROSS_STAMP;
                    case RETURN -> RETURN_STAMP;
                };
                for (int[] point : points)
                    GalleryTrail.spark(player, ink, slot.add(right.scale(point[0] * .045)).add(0, point[1] * .045, 0));
            } else if (index == proved) {
                GalleryTrail.spark(player, ParticleTypes.END_ROD, slot);
            }
        }
        if (proved == BEATS.size()) {
            for (int point = 0; point < 12; point++) {
                double angle = point * Math.PI / 6;
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, rail.add(right.scale(.47 * Math.cos(angle)))
                    .add(0, .21 * Math.sin(angle), 0));
            }
        }
    }

    private static final int[][] MEET_STAMP = {{0,2},{1,1},{2,0},{1,-1},{0,-2},{-1,-1},{-2,0},{-1,1}};
    private static final int[][] CROSS_STAMP = {{-2,2},{-1,1},{0,0},{1,-1},{2,-2},{-2,-2},{-1,-1},{1,1},{2,2}};
    private static final int[][] RETURN_STAMP = {{-1,-1},{0,-2},{1,-1},{2,0},{1,1},{0,2},{-1,1},{-2,0},{-2,2},{0,0}};
}
