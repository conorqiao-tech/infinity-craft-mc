package dev.convergence;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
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
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.phys.Vec3;

import dev.convergence.DuetCurtainCall.Voice;
import static dev.convergence.RewindPlaybill.SPOTLIGHT_BEATS;

/** At an empty lectern, identify three voices using the holder's printed playbill. */
record PlaybillSpotlight(WeakReference<LecternBlockEntity> lectern, RewindPlaybill bill, int lit, int marquee,
                        List<Integer> pins, int playedSlot, int encore, boolean rosetteClaimed) {
    // Nonnegative values count correct encore answers, including a finished round.
    private static final int ENCORE_LOCKED = -2;
    private static final int ENCORE_READY = -1;
    private static final String FACES = "West: Lead • East: Answer";
    private static final AttachmentType<PlaybillSpotlight> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "playbill_spotlight"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || hand != InteractionHand.MAIN_HAND
                || p.isSpectator()) return InteractionResult.PASS;
            var face = hit.getDirection();
            if (face == Direction.DOWN) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return InteractionResult.PASS;
            var state = level.getBlockState(pos);
            if (!state.is(Blocks.LECTERN) || state.getValue(LecternBlock.HAS_BOOK)
                || !(level.getBlockEntity(pos) instanceof LecternBlockEntity stand)) return InteractionResult.PASS;
            if (EncoreDuet.hasBaton(p)) return RosetteRound.useWeave(p, stand, face);
            var show = p.getAttached(ACTIVE);
            var stack = p.getMainHandItem();
            if (!p.isShiftKeyDown() && face == Direction.UP && stack.is(Items.PAPER) && stack.getComponentsPatch().isEmpty()
                && show != null && show.lectern.refersTo(stand) && show.encore == SPOTLIGHT_BEATS.size()) {
                if (CodaPostcard.canListen(p)) show.claimRosette(p);
                return InteractionResult.SUCCESS_SERVER;
            }
            if (p.isShiftKeyDown() && face == Direction.UP && stack.is(Items.PAPER) && stack.getComponentsPatch().isEmpty()) {
                return RosetteRound.claimKeepsake(p, stand);
            }
            var held = RewindPlaybill.read(stack);
            if (held == null) {
                var rosette = EncoreRosette.read(stack);
                return rosette == null ? InteractionResult.PASS : RosetteRound.use(p, stand, rosette, face);
            }
            boolean sameStage = show != null && show.lectern.refersTo(stand) && held.equals(show.bill);
            if (p.isShiftKeyDown() && (face != Direction.UP || !sameStage || show.encore == ENCORE_LOCKED)) return InteractionResult.PASS;
            boolean browse = face == Direction.NORTH || face == Direction.SOUTH;
            if (browse && (!sameStage || !show.complete())) return InteractionResult.PASS;
            if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
            if (p.isShiftKeyDown()) {
                show.updateEncore(p, pos, 0, "Medley Encore");
                return InteractionResult.SUCCESS_SERVER;
            }
            if (browse) {
                show.turnMarquee(p, pos, face == Direction.NORTH);
                return InteractionResult.SUCCESS_SERVER;
            }
            if (!sameStage || (face == Direction.UP && show.complete())) {
                if (face != Direction.UP) {
                    ConcertStage.overlay(p, "Playbill Spotlight • Tap the top to start");
                    return InteractionResult.SUCCESS_SERVER;
                }
                show = new PlaybillSpotlight(new WeakReference<>(stand), held, 0, -1, List.of(), -1, ENCORE_LOCKED, false);
                p.setAttached(ACTIVE, show);
            }
            show.tap(p, pos, face);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private boolean complete() { return lit == SPOTLIGHT_BEATS.size(); }

    private String cue() {
        if (complete()) return "Spotlight complete • 3/3 • Marquee: north next, south back • Top to replay";
        var note = bill.note(SPOTLIGHT_BEATS.get(lit));
        return "Stamp " + note.stamp() + (note.reply() ? " reply" : " caller") + " • " + FACES;
    }

    private void tap(ServerPlayer p, BlockPos pos, Direction face) {
        var next = this;
        String result = "Playbill Spotlight";
        if (complete() && marquee >= 0) {
            tapMedley(p, pos, face);
            return;
        }
        if (face != Direction.UP && !complete()) {
            var note = bill.note(SPOTLIGHT_BEATS.get(lit));
            Voice choice = face == Direction.WEST ? Voice.LEAD : Voice.ANSWER;
            if (choice == note.voice()) {
                bill.folio().score().soundPanel(p, note.panel());
                next = new PlaybillSpotlight(lectern, bill, lit + 1, -1, List.of(), -1, ENCORE_LOCKED, false);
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
        int index = Math.floorMod(previous + (forward ? 1 : -1), SPOTLIGHT_BEATS.size());
        var note = bill.note(SPOTLIGHT_BEATS.get(index));
        bill.folio().score().soundPanel(p, note.panel());
        var next = new PlaybillSpotlight(lectern, bill, lit, index, pins, playedSlot, encore, rosetteClaimed);
        p.setAttached(ACTIVE, next);
        next.draw(p, pos);
        ConcertStage.overlay(p, "Spotlight Marquee • " + note.label() + " • North next, south back • " + next.medleyHint());
    }

    private String medleyHint() {
        if (encore == ENCORE_READY) return "East: play medley • Sneak-top: start Encore";
        if (encore == SPOTLIGHT_BEATS.size()) return "Encore complete • 3/3 • "
            + (rosetteClaimed ? "Rosette kept" : "Tap top with plain paper for a rosette") + " • Sneak-top to replay";
        if (encore >= 0) return "Find slot " + (SPOTLIGHT_BEATS.size() - encore) + " • West: submit stamp";
        return pins.size() == SPOTLIGHT_BEATS.size() ? "East: play medley" : "West: pin stamp • " + pins.size() + "/3";
    }

    private void updateEncore(ServerPlayer player, BlockPos pos, int progress, String caption) {
        var next = new PlaybillSpotlight(lectern, bill, lit, marquee, pins, playedSlot, progress, false);
        player.setAttached(ACTIVE, next);
        next.draw(player, pos);
        ConcertStage.overlay(player, caption + " • " + next.medleyHint());
    }

    private void tapMedley(ServerPlayer player, BlockPos pos, Direction face) {
        var next = this;
        String caption = "Marquee Medley";
        if (face == Direction.WEST && encore >= 0 && encore < SPOTLIGHT_BEATS.size()) {
            if (marquee == pins.get(pins.size() - 1 - encore)) {
                var note = bill.note(SPOTLIGHT_BEATS.get(marquee));
                bill.folio().score().soundPanel(player, note.panel());
                updateEncore(player, pos, encore + 1, "Encore " + (encore + 1) + "/3 • " + note.label());
                return;
            }
            caption = "Try another stamp";
        } else if (face == Direction.WEST && pins.size() < SPOTLIGHT_BEATS.size()) {
            var updated = new ArrayList<>(pins);
            updated.add(marquee);
            next = new PlaybillSpotlight(lectern, bill, lit, marquee, List.copyOf(updated), -1, ENCORE_LOCKED, false);
            caption = "Pinned " + updated.size() + "/3 • " + bill.note(SPOTLIGHT_BEATS.get(marquee)).label();
        } else if (face == Direction.EAST && pins.size() == SPOTLIGHT_BEATS.size()) {
            int slot = (playedSlot + 1) % pins.size();
            var note = bill.note(SPOTLIGHT_BEATS.get(pins.get(slot)));
            bill.folio().score().soundPanel(player, note.panel());
            int progress = encore == ENCORE_LOCKED && slot == pins.size() - 1 ? ENCORE_READY : encore;
            next = new PlaybillSpotlight(lectern, bill, lit, marquee, pins, slot, progress, rosetteClaimed);
            caption = "Medley " + (slot + 1) + "/3 • " + note.label();
        }
        if (next != this) player.setAttached(ACTIVE, next);
        next.draw(player, pos);
        ConcertStage.overlay(player, caption + " • " + next.medleyHint());
    }

    private void claimRosette(ServerPlayer p) {
        if (rosetteClaimed) {
            ConcertStage.overlay(p, "Encore Rosette already kept • Finish another encore");
            return;
        }
        var rosette = new EncoreRosette(bill, pins);
        if (!StarPrint.inkSheet(p, rosette.paper())) {
            ConcertStage.overlay(p, "Make room for the spare paper, then press again");
            return;
        }
        p.setAttached(ACTIVE, new PlaybillSpotlight(lectern, bill, lit, marquee, pins, playedSlot, encore, true));
        rosette.draw(p, -1);
        ConcertStage.overlay(p, "Encore Rosette pressed • Use in air to play slots 3, 2, 1");
    }

    private void draw(ServerPlayer p, BlockPos pos) {
        var center = Vec3.atBottomCenterOf(pos).add(0, 1.32, 0);
        double yaw = Math.toRadians(p.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int i = 0; i < SPOTLIGHT_BEATS.size(); i++) {
            var lamp = center.add(right.scale((i - 1) * .34));
            GalleryTrail.spark(p, ParticleTypes.WAX_ON, lamp.add(0, -.1, 0));
            if (i < lit) {
                GalleryTrail.spark(p, ParticleTypes.FLAME, lamp);
                bill.note(SPOTLIGHT_BEATS.get(i)).voice().light(p, lamp.add(0, .12, 0), right, false);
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
        if (marquee >= 0) drawSetlist(p, center, right);
    }

    private void drawSetlist(ServerPlayer player, Vec3 center, Vec3 right) {
        for (int slot = 0; slot < SPOTLIGHT_BEATS.size(); slot++) {
            var pin = center.add(right.scale((slot - 1) * .34)).add(0, .4, 0);
            GalleryTrail.spark(player, ParticleTypes.WAX_OFF, pin);
            if (slot < pins.size()) {
                // One to three turquoise sparks identify the saved stamp, even for repeated pins.
                int stamp = pins.get(slot) + 1;
                for (int dot = 0; dot < stamp; dot++) {
                    GalleryTrail.spark(player, ParticleTypes.SOUL_FIRE_FLAME,
                        pin.add(right.scale((dot - (stamp - 1) / 2.0) * .09)).add(0, .08, 0));
                }
            }
            if (encore >= 0) {
                int targetSlot = pins.size() - 1 - encore;
                var mark = pin.add(0, .38, 0);
                if (slot > targetSlot) {
                    GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, mark);
                } else if (slot == targetSlot) {
                    GalleryTrail.spark(player, ParticleTypes.CRIT, mark.add(right.scale(-.09)));
                    GalleryTrail.spark(player, ParticleTypes.CRIT, mark.add(right.scale(.09)));
                }
            }
            if (slot == playedSlot) GalleryTrail.spark(player, ParticleTypes.HAPPY_VILLAGER, pin.add(0, .22, 0));
        }
    }
}
