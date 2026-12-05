package dev.convergence;

import java.lang.ref.WeakReference;
import java.util.List;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.phys.Vec3;

import dev.convergence.DuetCurtainCall.Voice;

/** At an empty lectern, identify three voices using the holder's printed playbill. */
record PlaybillSpotlight(WeakReference<LecternBlockEntity> lectern, RewindPlaybill bill, int lit, int marquee) {
    private static final List<Integer> CUES = List.of(2, 3, 6);
    private static final String FACES = "West: Lead • East: Answer";
    private static final AttachmentType<PlaybillSpotlight> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "playbill_spotlight"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || hand != InteractionHand.MAIN_HAND
                || p.isSpectator() || p.isShiftKeyDown()) return InteractionResult.PASS;
            var face = hit.getDirection();
            if (face == Direction.DOWN) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            var state = level.getBlockState(pos);
            if (!state.is(Blocks.LECTERN) || state.getValue(LecternBlock.HAS_BOOK)
                || !(level.getBlockEntity(pos) instanceof LecternBlockEntity stand)) return InteractionResult.PASS;
            var held = RewindPlaybill.read(p.getMainHandItem());
            if (held == null) return InteractionResult.PASS;
            var show = p.getAttached(ACTIVE);
            boolean sameStage = show != null && show.lectern.refersTo(stand) && held.equals(show.bill);
            boolean browse = face == Direction.NORTH || face == Direction.SOUTH;
            if (browse && (!sameStage || !show.complete())) return InteractionResult.PASS;
            if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
            if (browse) {
                show.turnMarquee(p, pos, face == Direction.NORTH);
                return InteractionResult.SUCCESS_SERVER;
            }
            if (!sameStage || (face == Direction.UP && show.complete())) {
                if (face != Direction.UP) {
                    ConcertStage.overlay(p, "Playbill Spotlight • Tap the top to start");
                    return InteractionResult.SUCCESS_SERVER;
                }
                show = new PlaybillSpotlight(new WeakReference<>(stand), held, 0, -1);
                p.setAttached(ACTIVE, show);
            }
            show.tap(p, pos, face);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private boolean complete() { return lit == CUES.size(); }

    private String cue() {
        if (complete()) return "Spotlight complete • 3/3 • Marquee: north next, south back • Top to replay";
        var note = bill.note(CUES.get(lit));
        return "Stamp " + note.stamp() + (note.reply() ? " reply" : " caller") + " • " + FACES;
    }

    private void tap(ServerPlayer p, BlockPos pos, Direction face) {
        var next = this;
        String result = "Playbill Spotlight";
        if (face != Direction.UP && !complete()) {
            var note = bill.note(CUES.get(lit));
            Voice choice = face == Direction.WEST ? Voice.LEAD : Voice.ANSWER;
            if (choice == note.voice()) {
                bill.folio().score().soundPanel(p, note.panel());
                next = new PlaybillSpotlight(lectern, bill, lit + 1, -1);
                p.setAttached(ACTIVE, next);
                result = "Lit " + next.lit + "/3 • " + note.label();
            } else {
                result = "Try again";
            }
        }
        next.draw(p, pos);
        ConcertStage.overlay(p, result + " • " + next.cue());
    }

    private void turnMarquee(ServerPlayer p, BlockPos pos, boolean forward) {
        // Before the first turn, enter the circle at the end appropriate to the direction.
        int previous = marquee == -1 && !forward ? 0 : marquee;
        int index = Math.floorMod(previous + (forward ? 1 : -1), CUES.size());
        var note = bill.note(CUES.get(index));
        bill.folio().score().soundPanel(p, note.panel());
        var next = new PlaybillSpotlight(lectern, bill, lit, index);
        p.setAttached(ACTIVE, next);
        next.draw(p, pos);
        ConcertStage.overlay(p, "Spotlight Marquee • " + note.label() + " • North next, south back");
    }

    private void draw(ServerPlayer p, BlockPos pos) {
        var center = Vec3.atBottomCenterOf(pos).add(0, 1.32, 0);
        double yaw = Math.toRadians(p.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int i = 0; i < CUES.size(); i++) {
            var lamp = center.add(right.scale((i - 1) * .34));
            GalleryTrail.spark(p, ParticleTypes.WAX_ON, lamp.add(0, -.1, 0));
            if (i < lit) {
                GalleryTrail.spark(p, ParticleTypes.FLAME, lamp);
                bill.note(CUES.get(i)).voice().light(p, lamp.add(0, .12, 0), right, false);
                if (i == marquee) {
                    for (double side : new double[]{-.13, .13}) {
                        var edge = lamp.add(right.scale(side));
                        GalleryTrail.spark(p, ParticleTypes.GLOW, edge.add(0, -.08, 0));
                        GalleryTrail.spark(p, ParticleTypes.GLOW, edge.add(0, .20, 0));
                    }
                }
            } else if (i == lit) {
                GalleryTrail.spark(p, ParticleTypes.ELECTRIC_SPARK, lamp);
            }
        }
    }
}
