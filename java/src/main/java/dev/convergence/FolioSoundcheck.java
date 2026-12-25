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
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import dev.convergence.EscapementDial.Motion;
import dev.convergence.EscapementDial.Pair;

/** The first occurrence of each voice in a printed A–B–A–C–A phrase. */
record FolioSoundcheck(ResourceKey<Level> dimension, BlockPos desk, RondoFolio folio, int proved, boolean heard, int played,
                      Duet duet, DuetCurtainCall curtain) {
    record Duet(int answered, boolean called, boolean inverted) {
        int callPanel(Pair pair) { return inverted ? pair.answer() : pair.lead(); }
        int replyPanel(Pair pair) { return inverted ? pair.lead() : pair.answer(); }
        String cue() {
            return (inverted ? "Inversion " : "Duet ") + (answered + 1) + "/3 • Stamp " + (BEATS.size() - answered);
        }
        String panelCue(Pair pair) {
            return (inverted ? "Hear answer " : "Lead ") + (callPanel(pair) + 1) + (inverted ? " → Play lead " : " → answer ")
                + (replyPanel(pair) + 1);
        }
    }
    private static final List<Integer> BEATS = List.of(0, 1, 3);
    private static final int REPRISE_IDLE = -1;
    private static final String SEALED = "Soundcheck sealed • 3/3";
    private static final String FACES = "West Meet • North Cross • East Return";
    private static final AttachmentType<FolioSoundcheck> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "folio_soundcheck"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || hand != InteractionHand.MAIN_HAND || p.isSpectator()
                || level.getChunkSource().getChunkNow(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) == null
                || !level.getBlockState(hit.getBlockPos()).is(Blocks.NOTE_BLOCK)) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            var face = hit.getDirection();
            var current = p.getAttached(ACTIVE);
            var held = p.getMainHandItem();
            if (face == Direction.NORTH && !p.isShiftKeyDown() && held.is(Items.PAPER) && held.getComponentsPatch().isEmpty()
                && current != null && current.dimension.equals(level.dimension()) && current.desk.equals(pos) && current.curtain.complete()) {
                if (CodaPostcard.canListen(p)) current.printPlaybill(p);
                return InteractionResult.SUCCESS_SERVER;
            }
            var folio = RondoFolio.read(held);
            if (folio == null) return InteractionResult.PASS;
            if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
            if (current == null || !current.desk.equals(pos) || !current.dimension.equals(level.dimension())
                || !current.folio.equals(folio)) {
                if (face != Direction.UP) {
                    ConcertStage.overlay(p, "Folio Soundcheck • Tap the top to start");
                    return InteractionResult.SUCCESS_SERVER;
                }
                current = new FolioSoundcheck(level.dimension(), pos.immutable(), folio, 0, false, REPRISE_IDLE, null, DuetCurtainCall.EMPTY);
            }
            current.tap(p, face);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    static Motion stampMotion(RondoFolio folio, int round) {
        return EscapementDial.rondoMotion(folio.refrain(), BEATS.get(round));
    }

    private FolioSoundcheck progress(ServerPlayer player, int count, boolean listen, int reprise) {
        return save(player, count, listen, reprise, null);
    }

    private FolioSoundcheck save(ServerPlayer player, int count, boolean listen, int reprise, Duet performance) {
        var next = new FolioSoundcheck(dimension, desk, folio, count, listen, reprise, performance, DuetCurtainCall.EMPTY);
        player.setAttached(ACTIVE, next);
        return next;
    }

    private void tap(ServerPlayer player, Direction face) {
        if (face == Direction.UP && player.isShiftKeyDown()) {
            progress(player, 0, false, REPRISE_IDLE).draw(player);
            ConcertStage.overlay(player, "Folio Soundcheck • Reset • Tap the top for round 1");
            return;
        }
        if (proved == BEATS.size()) {
            tapSealed(player, face);
            return;
        }
        var pair = folio.pairs().get(stampMotion(folio, proved));
        String panelCue = panels(stampMotion(folio, proved));
        String round = "Round " + (proved + 1) + "/3";
        if (face == Direction.UP) {
            folio.score().playDuet(player, pair.lead(), pair.answer());
            progress(player, proved, true, REPRISE_IDLE).draw(player);
            ConcertStage.overlay(player, round + " • " + panelCue + " • " + FACES);
            return;
        }
        if (!heard) {
            ConcertStage.overlay(player, round + " • Tap the top to hear the pair");
            return;
        }
        var choice = faceMotion(face);
        if (choice != stampMotion(folio, proved)) {
            ConcertStage.overlay(player, (choice == null ? "" : "Try again • ") + panelCue + " • " + FACES);
            return;
        }
        var next = progress(player, proved + 1, false, REPRISE_IDLE);
        next.draw(player);
        String result = next.proved == BEATS.size() ? SEALED + " • South starts Reprise" :
            choice.label + " stamped • " + next.proved + "/3 • Tap top for round " + (next.proved + 1);
        ConcertStage.overlay(player, result);
    }

    private static Motion faceMotion(Direction face) {
        return switch (face) {
            case WEST -> Motion.MEET;
            case NORTH -> Motion.CROSS;
            case EAST -> Motion.RETURN;
            default -> null;
        };
    }

    private Motion repriseMotion(int slot) {
        return stampMotion(folio, BEATS.size() - 1 - slot);
    }

    private String panels(Motion voice) {
        var pair = folio.pairs().get(voice);
        return "Lead " + (pair.lead() + 1) + " → answer " + (pair.answer() + 1);
    }

    private String progressCue() {
        int source = BEATS.size() - 1 - played;
        return "Step " + (played + 1) + "/3 • Stamp " + (source + 1) + " (beat " + (BEATS.get(source) + 1)
            + ") • " + panels(stampMotion(folio, source)) + " • " + FACES;
    }

    private void tapSealed(ServerPlayer player, Direction face) {
        if (face == Direction.UP && curtain.complete()) {
            tapCurtain(player, face);
            return;
        }
        if (face == Direction.SOUTH) {
            if (player.isShiftKeyDown()) {
                progress(player, proved, false, REPRISE_IDLE).draw(player);
                ConcertStage.overlay(player, "Reprise cleared • Seal kept • South starts Reprise");
            } else {
                var next = played == REPRISE_IDLE || played == BEATS.size() ? progress(player, proved, false, 0) : this;
                next.draw(player);
                ConcertStage.overlay(player, next.progressCue());
            }
            return;
        }

        var choice = faceMotion(face);
        if (played == BEATS.size() && choice != null) {
            if (player.isShiftKeyDown() && face == Direction.NORTH) callDuet(player, false);
            else if (player.isShiftKeyDown() && face == Direction.EAST && duet != null
                && (duet.inverted || duet.answered == BEATS.size())) callDuet(player, true);
            else if (!player.isShiftKeyDown() && duet != null && duet.inverted && duet.answered == BEATS.size())
                tapCurtain(player, face);
            else answerDuet(player, face);
            return;
        }
        if (choice == null || played == REPRISE_IDLE) {
            draw(player);
            String cue = played == BEATS.size() ? "Sneak-north for Reprise Duet" : "Read stamps right to left";
            ConcertStage.overlay(player, SEALED + " • " + cue + " • South for Reprise");
            return;
        }
        if (choice != repriseMotion(played)) {
            draw(player);
            ConcertStage.overlay(player, "Try again • " + progressCue());
            return;
        }
        var pair = folio.pairs().get(choice);
        folio.score().playDuet(player, pair.lead(), pair.answer());
        var next = progress(player, proved, false, played + 1);
        next.draw(player);
        String result = next.played == BEATS.size() ? "Reprise complete • 3/3" : "Reprise " + next.played + "/3";
        ConcertStage.overlay(player, result + " • " + choice.label + " • " + panels(choice)
            + (next.played == BEATS.size() ? " • Sneak-north for Reprise Duet" : " • South for next clue"));
    }

    private void tapCurtain(ServerPlayer player, Direction face) {
        var pair = folio.pairs().get(repriseMotion(curtain.nextStep(face)));
        var next = curtain.tap(player, face, folio.score(), pair);
        if (next == curtain) {
            draw(player);
            return;
        }
        withCurtain(player, next).draw(player);
    }

    private FolioSoundcheck withCurtain(ServerPlayer player, DuetCurtainCall next) {
        var updated = new FolioSoundcheck(dimension, desk, folio, proved, heard, played, duet, next);
        player.setAttached(ACTIVE, updated);
        return updated;
    }

    private void printPlaybill(ServerPlayer player) {
        switch (curtain.print()) {
            case LOCKED -> ConcertStage.overlay(player, "Finish all six rewind beats to print");
            case PRINTED -> ConcertStage.overlay(player, "Playbill already printed • Arrange a new curtain call for another");
            case READY -> {
                var bill = new RewindPlaybill(folio, curtain.finished().reversed());
                if (!StarPrint.inkSheet(player, bill.paper())) {
                    ConcertStage.overlay(player, "Make room for the spare paper, then print again");
                    return;
                }
                withCurtain(player, new DuetCurtainCall(curtain.finished(), null, curtain.rewindPlayed(), DuetCurtainCall.Print.PRINTED));
                bill.draw(player, 0);
                ConcertStage.overlay(player, "Rewind Playbill printed • Use in air to play");
            }
        }
    }

    private void callDuet(ServerPlayer player, boolean inverted) {
        int step = duet == null || duet.inverted != inverted || duet.answered == BEATS.size() ? 0 : duet.answered;
        var call = new Duet(step, true, inverted);
        var pair = folio.pairs().get(repriseMotion(step));
        folio.score().soundPanel(player, call.callPanel(pair));
        save(player, proved, heard, played, call).draw(player);
        ConcertStage.overlay(player, call.cue() + " • " + call.panelCue(pair) + " • Panel #: W lower · N same · E higher");
    }

    private void answerDuet(ServerPlayer player, Direction face) {
        if (duet != null && face == Direction.WEST && player.isShiftKeyDown()) {
            save(player, proved, heard, played, null).draw(player);
            ConcertStage.overlay(player, "Duet cleared • Reprise kept • Sneak-north for call 1");
            return;
        }
        if (duet == null || !duet.called) {
            draw(player);
            if (duet != null && duet.answered == BEATS.size()) {
                String cue = duet.inverted ? "Inversion complete" : "Duet complete";
                ConcertStage.overlay(player, cue + " • 3/3 • Sneak-east for inversion • Sneak-north for duet");
            } else {
                String cue = duet == null ? "Duet 1/3 • Stamp 3" : duet.cue();
                String side = duet != null && duet.inverted ? "east" : "north";
                ConcertStage.overlay(player, cue + " • Sneak-" + side + " to hear the call");
            }
            return;
        }

        var pair = folio.pairs().get(repriseMotion(duet.answered));
        int replyPanel = duet.replyPanel(pair);
        Direction answer = switch (Integer.compare(replyPanel, duet.callPanel(pair))) {
            case -1 -> Direction.WEST;
            case 0 -> Direction.NORTH;
            default -> Direction.EAST;
        };
        if (face != answer) {
            draw(player);
            ConcertStage.overlay(player, "Try again • " + duet.cue() + " • " + duet.panelCue(pair));
            return;
        }
        folio.score().soundPanel(player, replyPanel);
        int count = duet.answered + 1;
        save(player, proved, heard, played, new Duet(count, false, duet.inverted)).draw(player);
        String next;
        if (count == BEATS.size()) {
            next = duet.inverted ? "Inversion complete • Curtain Call: " + DuetCurtainCall.CHOOSE : "Duet complete • Sneak-east to invert • Sneak-north to repeat";
        } else {
            next = duet.inverted ? "Sneak-east for next call" : "Sneak-north for next call";
        }
        String role = duet.inverted ? "Lead " : "Panel ";
        ConcertStage.overlay(player, "Answered " + count + "/3 • " + role + (replyPanel + 1) + " • " + next);
    }

    private void draw(ServerPlayer player) {
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var rail = Vec3.atBottomCenterOf(desk).add(0, played == REPRISE_IDLE ? 1.24 : 1.72, 0);
        var ink = new DustParticleOptions(0x75d7cf, .63f);
        for (int index = 0; index < BEATS.size(); index++) {
            var slot = rail.add(right.scale((index - 1) * .31));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, slot.add(0, -.14, 0));
            if (index < proved) {
                stamp(player, stampMotion(folio, index), ink, slot, right);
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
        if (played != REPRISE_IDLE) {
            var gold = new DustParticleOptions(0xfac665, .7f);
            for (int index = 0; index < BEATS.size(); index++) {
                var slot = rail.add(right.scale((1 - index) * .31)).add(0, -.48, 0);
                GalleryTrail.spark(player, ParticleTypes.WAX_ON, slot.add(0, -.14, 0));
                if (index < played) stamp(player, repriseMotion(index), gold, slot, right);
                else if (index == played) GalleryTrail.spark(player, ParticleTypes.END_ROD, slot);
                if (curtain.started()) {
                    curtain.drawStamp(player, index, slot, right);
                } else if (duet != null) {
                    // One left light belongs to the printed lead; two right lights belong to the printed answer.
                    var voices = slot.add(0, .22, 0);
                    boolean pending = index == duet.answered && duet.called;
                    if (index < duet.answered || (pending && !duet.inverted))
                        GalleryTrail.spark(player, ParticleTypes.END_ROD, voices.add(right.scale(-.08)));
                    if (index < duet.answered || (pending && duet.inverted)) {
                        var reply = voices.add(right.scale(.08));
                        GalleryTrail.spark(player, ParticleTypes.END_ROD, reply);
                        GalleryTrail.spark(player, ParticleTypes.END_ROD, reply.add(0, .07, 0));
                    }
                }
            }
        }
    }

    private static void stamp(ServerPlayer player, Motion motion, DustParticleOptions ink, Vec3 slot, Vec3 right) {
        int[][] points = switch (motion) {
            case MEET -> MEET_STAMP;
            case CROSS -> CROSS_STAMP;
            case RETURN -> RETURN_STAMP;
        };
        for (int[] point : points)
            GalleryTrail.spark(player, ink, slot.add(right.scale(point[0] * .045)).add(0, point[1] * .045, 0));
    }

    private static final int[][] MEET_STAMP = {{0,2},{1,1},{2,0},{1,-1},{0,-2},{-1,-1},{-2,0},{-1,1}};
    private static final int[][] CROSS_STAMP = {{-2,2},{-1,1},{0,0},{1,-1},{2,-2},{-2,-2},{-1,-1},{1,1},{2,2}};
    private static final int[][] RETURN_STAMP = {{-1,-1},{0,-2},{1,-1},{2,0},{1,1},{0,2},{-1,1},{-2,0},{-2,2},{0,0}};
}
