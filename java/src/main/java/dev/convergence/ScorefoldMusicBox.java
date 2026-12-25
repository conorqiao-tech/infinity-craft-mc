package dev.convergence;

import java.lang.ref.WeakReference;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.JukeboxBlock;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.phys.Vec3;

/** A reader trims a private loop while the physical jukebox stays available for discs. */
record ScorefoldMusicBox(WeakReference<JukeboxBlockEntity> box, CodaScorefold score, int first, int last, int next, boolean duet, EscapementDial dial) {
    private static final AttachmentType<ScorefoldMusicBox> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "scorefold_music_box"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || p.isSpectator() || hand != InteractionHand.MAIN_HAND
                || !p.getMainHandItem().is(Items.PAPER)
                || level.getChunkSource().getChunkNow(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) == null
                || !(level.getBlockEntity(hit.getBlockPos()) instanceof JukeboxBlockEntity target))
                return InteractionResult.PASS;
            var sheet = p.getMainHandItem();
            var held = CodaScorefold.read(sheet);
            var current = p.getAttached(ACTIVE);
            Direction face = hit.getDirection();
            boolean sameBox = current != null && current.box.get() == target;
            boolean press = sameBox && current.dial != null && sheet.getComponentsPatch().isEmpty()
                && face == Direction.DOWN;
            if (held == null && !press) return InteractionResult.PASS;
            // Both a scorefold and a printing attempt must leave an occupied jukebox's disc alone.
            if (!target.getTheItem().isEmpty() || target.getBlockState().getValue(JukeboxBlock.HAS_RECORD)) {
                ConcertStage.overlay(p, "Use an empty jukebox for the Scorefold Music Box");
                return InteractionResult.SUCCESS_SERVER;
            }
            if (press) {
                if (CodaPostcard.canListen(p) && current.duet) current.dial.printFolio(p);
                return InteractionResult.SUCCESS_SERVER;
            }
            boolean loaded = sameBox && current.score.equals(held);
            if (face != Direction.UP && (!loaded || !current.acceptsSide(face))) return InteractionResult.PASS;
            if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
            if (face == Direction.DOWN) {
                current.dial.conduct(p, hit.getBlockPos(), held);
                return InteractionResult.SUCCESS_SERVER;
            }
            if (face == Direction.SOUTH) {
                if (current.dial == null || p.isShiftKeyDown()) {
                    current = new ScorefoldMusicBox(current.box, held, current.first, current.last, current.next, true, new EscapementDial());
                    p.setAttached(ACTIVE, current);
                }
                current.dial.visit(p, hit.getBlockPos(), held);
                return InteractionResult.SUCCESS_SERVER;
            }
            var dial = loaded ? current.dial : null;
            int played = -1;
            String pairing = "";
            String caught = "";
            if (!loaded || (face == Direction.UP && p.isShiftKeyDown())) {
                if (dial != null) dial.interrupt();
                current = new ScorefoldMusicBox(new WeakReference<>(target), held, 0, PendulumCoda.SWINGS - 1, 0, loaded && current.duet, dial);
            } else if (face == Direction.NORTH) {
                if (dial != null) dial.interrupt();
                current = new ScorefoldMusicBox(current.box, held, current.first, current.last, current.next, !current.duet, dial);
            } else if (face == Direction.UP) {
                played = current.next;
                if (current.duet) {
                    int answer = current.answer(played);
                    pairing = held.playDuet(p, played, answer);
                    if (dial != null) caught = dial.record(current.first, current.last, played, answer);
                } else held.soundPanel(p, played);
                int following = played == current.last ? current.first : played + 1;
                current = new ScorefoldMusicBox(current.box, held, current.first, current.last, following, current.duet, dial);
            } else if (current.first < current.last) {
                int first = current.first + (face == Direction.WEST ? 1 : 0);
                int last = current.last - (face == Direction.EAST ? 1 : 0);
                if (dial != null) dial.interrupt();
                current = new ScorefoldMusicBox(current.box, held, first, last, first, current.duet, dial);
            }
            p.setAttached(ACTIVE, current);
            current.show(p, hit.getBlockPos(), played, pairing, caught);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private boolean acceptsSide(Direction face) {
        return switch (face) {
            case NORTH, EAST, WEST -> true;
            case SOUTH -> duet;
            case DOWN -> duet && dial != null && dial.complete();
            default -> false;
        };
    }

    private int answer(int lead) {
        return first + last - lead;
    }

    private String panel(int index) {
        return (index + 1) + "/7 " + score.corner(index);
    }

    private void show(ServerPlayer player, BlockPos pos, int played, String pairing, String caught) {
        var center = Vec3.atCenterOf(pos).add(0, .82, 0);
        var brass = new DustParticleOptions(0xe7ba68, .70f);
        var shaded = new DustParticleOptions(0x796a53, .55f);
        // Two circular end caps on a west-east axle, with one indexed pin per panel.
        for (int end : new int[]{-1, 1}) {
            for (int mark = 0; mark < 8; mark++) {
                double angle = mark * Math.PI / 4;
                GalleryTrail.spark(player, brass, center.add(end * .48, .14 * Math.cos(angle), .14 * Math.sin(angle)));
            }
        }
        for (int panel = 0; panel < PendulumCoda.SWINGS; panel++) {
            var pin = center.add((panel - 3) * .13, .14, 0);
            boolean included = panel >= first && panel <= last;
            GalleryTrail.spark(player, included ? brass : shaded, pin);
            if (included) GalleryTrail.spark(player, ParticleTypes.WAX_ON, pin.add(0, .055, 0));
            if (panel == played) GalleryTrail.spark(player, ParticleTypes.END_ROD, pin.add(0, .17, 0));
            if (panel == next) GalleryTrail.spark(player, ParticleTypes.GLOW, pin.add(0, -.23, -.17));
        }
        String seam = played == last ? (first == last ? " • Again" : " • Wrap") : "";
        if (duet) {
            if (dial != null) dial.draw(player, pos);
            showDuet(player, center, played, seam, pairing, caught);
        } else {
            String playedCue = played < 0 ? "" : " • Played " + panel(played);
            String hint = played < 0 ? " • North face: duet" : "";
            ConcertStage.overlay(player, "Music Box • Loop " + (first + 1) + "–" + (last + 1) + playedCue
                + " • Next " + panel(next) + seam + hint);
        }
    }

    private void showDuet(ServerPlayer player, Vec3 center, int played, String seam, String pairing, String caught) {
        // Facing rails distinguish the two readers even when they point to the same corner.
        var answerPin = center.add((answer(next) - 3) * .13, -.09, .17);
        GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, answerPin);
        GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, answerPin.add(0, .06, 0));
        String playedCue = "";
        if (played >= 0) {
            int opposite = answer(played);
            var pin = center.add((opposite - 3) * .13, .31, .12);
            GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, pin);
            if (opposite == played) {
                for (int point = 0; point < 4; point++) {
                    double angle = point * Math.PI / 2;
                    GalleryTrail.spark(player, ParticleTypes.WAX_OFF, pin.add(.08 * Math.cos(angle), .08 * Math.sin(angle), 0));
                }
            }
            if (!caught.isEmpty()) {
                ConcertStage.overlay(player, "Escapement Dial • " + caught + " • " + panel(played) + " + " + panel(opposite));
                return;
            }
            playedCue = " • Lead " + panel(played) + " + Answer " + panel(opposite) + " • " + pairing;
        }
        ConcertStage.overlay(player, "Clockwork Duet " + (first + 1) + "–" + (last + 1) + playedCue
            + " • Next lead " + panel(next) + " + answer " + panel(answer(next)) + seam
            + (played < 0 && dial == null ? " • South: dial" : ""));
    }
}
