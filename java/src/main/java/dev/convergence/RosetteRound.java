package dev.convergence;

import java.lang.ref.WeakReference;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.phys.Vec3;

/** A player's circle on one empty lectern. Petal positions stay distinct even when their stamps repeat. */
record RosetteRound(WeakReference<LecternBlockEntity> lectern, EncoreRosette rosette, int petal,
                    int direction, int steps, WreathCadence cadence, FlipWeave weave) {
    private static final int PETALS = 3;
    private static final AttachmentType<RosetteRound> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "rosette_round"));

    static InteractionResult use(ServerPlayer player, LecternBlockEntity stand, EncoreRosette held, Direction face) {
        var round = player.getAttached(ACTIVE);
        boolean ownStand = round != null && round.lectern.refersTo(stand) && round.rosette.equals(held);
        if (player.isShiftKeyDown() || face == Direction.NORTH || face == Direction.SOUTH) {
            if (!ownStand || round.steps != PETALS) return InteractionResult.PASS;
            return round.useCadence(player, stand, face);
        }
        if (face != Direction.UP && face != Direction.EAST && face != Direction.WEST) return InteractionResult.PASS;
        if (!CodaPostcard.canListen(player)) return InteractionResult.SUCCESS_SERVER;
        String cue;
        if (face == Direction.UP) {
            round = new RosetteRound(new WeakReference<>(stand), held, 0, 0, 0, null, null);
            cue = "Petal 1 • East clockwise, west counterclockwise";
        } else {
            if (!ownStand) {
                ConcertStage.overlay(player, "Rosette Round • Tap the top to start");
                return InteractionResult.SUCCESS_SERVER;
            }
            int turn = face == Direction.EAST ? 1 : -1;
            boolean reversed = round.steps > 0 && round.steps < PETALS && turn != round.direction;
            int from = round.petal;
            int to = Math.floorMod(from + turn, PETALS);
            int streak = turn == round.direction && round.steps < PETALS ? round.steps + 1 : 1;
            held.bill().folio().score().playDuet(player, held.noteAtPetal(from).panel(), held.noteAtPetal(to).panel());
            round = new RosetteRound(round.lectern, held, to, turn, streak, null, null);
            cue = "Petals " + (from + 1) + " → " + (to + 1) + " • " + (turn > 0 ? "Clockwise " : "Counterclockwise ")
                + streak + "/" + PETALS + (reversed ? " • Reversed" : "") + (streak == PETALS ? " • Wreath complete • Sneak-top: Wreath Cadence" : "");
        }
        player.setAttached(ACTIVE, round);
        round.draw(player, Vec3.atBottomCenterOf(stand.getBlockPos()).add(0, 1.48, 0));
        ConcertStage.overlay(player, "Rosette Round • " + cue);
        return InteractionResult.SUCCESS_SERVER;
    }

    static InteractionResult useWeave(ServerPlayer player, LecternBlockEntity stand, Direction face) {
        var round = player.getAttached(ACTIVE);
        if (round == null || round.weave == null || !round.lectern.refersTo(stand)
            || !round.weave.accepts(face, player.isShiftKeyDown())) return InteractionResult.PASS;
        if (!CodaPostcard.canListen(player)) return InteractionResult.SUCCESS_SERVER;

        var next = round.weave.playStick(player, round, face);
        player.setAttached(ACTIVE, new RosetteRound(round.lectern, round.rosette, round.petal,
            round.direction, round.steps, round.cadence, next));
        next.drawStick(player, stand.getBlockPos(), face);
        return InteractionResult.SUCCESS_SERVER;
    }

    static InteractionResult claimKeepsake(ServerPlayer player, LecternBlockEntity stand) {
        var round = player.getAttached(ACTIVE);
        if (round == null || !round.lectern.refersTo(stand)) return InteractionResult.PASS;
        var weave = round.weave;
        var shuttle = weave == null ? null : weave.shuttle();
        var sampler = shuttle == null ? null : shuttle.sampler();
        var ribbon = sampler == null ? null : sampler.ribbon();
        var rotation = ribbon == null ? null : ribbon.rotation();
        if (rotation == null || !rotation.printAvailable()) return InteractionResult.PASS;
        if (!CodaPostcard.canListen(player)) return InteractionResult.SUCCESS_SERVER;
        var keepsake = RibbonKeepsake.capture(round);
        if (!StarPrint.inkSheet(player, keepsake.paper())) {
            ConcertStage.overlay(player, "Make room for the spare paper, then press again");
            return InteractionResult.SUCCESS_SERVER;
        }
        var claimed = ribbon.withRotation(rotation.claimed());
        var updated = weave.withShuttle(shuttle.withSampler(sampler.withRibbon(claimed)));
        player.setAttached(ACTIVE, new RosetteRound(round.lectern, round.rosette, round.petal,
            round.direction, round.steps, round.cadence, updated));
        keepsake.draw(player, -1, 0);
        ConcertStage.overlay(player, "Ribbon Keepsake printed • Use in air to play • Sneak-use to rewind");
        return InteractionResult.SUCCESS_SERVER;
    }

    int petalAt(int beat) {
        return Math.floorMod(petal + beat * direction, PETALS);
    }

    private InteractionResult useCadence(ServerPlayer player, LecternBlockEntity stand, Direction face) {
        boolean sneak = player.isShiftKeyDown();
        boolean start = sneak && face == Direction.UP;
        boolean audition = !sneak && (face == Direction.NORTH || face == Direction.SOUTH);
        boolean answer = sneak && (face == Direction.WEST || face == Direction.EAST);
        boolean arrange = cadence != null && cadence.complete() && sneak
            && (face == Direction.SOUTH || (face == Direction.NORTH && cadence.trio() != null));
        if (!start && (cadence == null || (!audition && !answer && !arrange))) return InteractionResult.PASS;
        if (!CodaPostcard.canListen(player)) return InteractionResult.SUCCESS_SERVER;
        WreathCadence next;
        if (start) {
            next = new WreathCadence(0, false, false, null);
            ConcertStage.overlay(player, "Wreath Cadence • " + next.edgeLabel(this) + " • North: from • South: to");
        } else {
            next = cadence.tap(player, this, face);
        }
        var nextWeave = weave;
        var canon = next.trio() == null ? null : next.trio().canon();
        if (canon == null || canon.cutoff() == null || !canon.cutoff().playedFlip()) {
            nextWeave = null;
        } else if (nextWeave == null) {
            nextWeave = FlipWeave.start();
            nextWeave.draw(player, stand.getBlockPos());
        }
        player.setAttached(ACTIVE, new RosetteRound(lectern, rosette, petal, direction, steps, next, nextWeave));
        next.draw(player, stand.getBlockPos());
        return InteractionResult.SUCCESS_SERVER;
    }

    private static Vec3 point(Vec3 center, Vec3 right, double index, double radius) {
        double angle = index * 2 * Math.PI / PETALS;
        return center.add(right.scale(radius * Math.sin(angle))).add(0, radius * Math.cos(angle), 0);
    }

    private void draw(ServerPlayer player, Vec3 center) {
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int i = 0; i < PETALS; i++) {
            var node = point(center, right, i, .34);
            GalleryTrail.spark(player, ParticleTypes.CHERRY_LEAVES, node);
            rosette.noteAtPetal(i).voice().light(player, node, right, i == petal);
        }
        // Trace the most recent edge in gold and the rest of this uninterrupted turn in silver.
        for (int edge = 0; edge < steps; edge++) {
            for (int dot = 1; dot <= 5; dot++) {
                double index = petal - direction * (edge + dot / 6.0);
                GalleryTrail.spark(player, edge == 0 ? ParticleTypes.WAX_ON : ParticleTypes.WAX_OFF,
                    point(center, right, index, .34));
            }
        }
        if (steps == PETALS) {
            for (int leaf = 0; leaf < 12; leaf++) {
                GalleryTrail.spark(player, ParticleTypes.HAPPY_VILLAGER, point(center, right, leaf / 4.0, .44));
            }
        }
    }
}
