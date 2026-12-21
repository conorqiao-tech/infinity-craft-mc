package dev.convergence;

import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.stream.Collectors;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Transient per-visitor Stitch Signals ear-training run anchored to a framed Ribbon Keepsake. */
final class StitchSignals {
    private static final int ANSWERED_INK = 0x7FE3A0;
    private static final int WAITING_INK = 0xFFD68B;
    private static final int UNPLAYED_INK = 0x6E7B8B;

    private record Run(UUID frameId, RibbonKeepsake card, int solved, boolean heard, SignalHocket hocket) {
        boolean matches(ItemFrame frame, RibbonKeepsake other) {
            return frameId.equals(frame.getUUID()) && card.equals(other);
        }
    }

    private static final Map<ServerPlayer, Run> runs = new WeakHashMap<>();

    private StitchSignals() {}

    static void use(ServerPlayer p, ItemFrame frame, RibbonKeepsake card, boolean listen) {
        if (!CodaPostcard.canListen(p)) return;
        InfinityChimes.stopPlayback(p);
        EncoreDuet.leave(p);

        int total = card.stitches().size();
        var run = runs.get(p);
        if (run == null || !run.matches(frame, card) || (listen && run.solved() == total)) {
            run = new Run(frame.getUUID(), card, 0, false, null);
        }
        int index = run.solved();
        String message;
        if (index == total) {
            message = "4/4 complete • Feather: Signal Hocket • Listen to start again";
        } else {
            var stitch = card.stitches().get(index);
            String cue = "Stitch " + (index + 1) + "/" + total + " • Source " + (stitch.source() + 1);
            if (listen) {
                for (var pitch : stitch.notes()) CircuitConductor.soundVoice(p, card.voice(), pitch);
                run = new Run(run.frameId(), card, index, true, null);
                message = cue + " • " + readout(stitch) + " • Stick: notes • Sneak-stick: rest";
            } else if (!run.heard()) {
                message = cue + " • Listen with amethyst first";
            } else if (p.isShiftKeyDown() != stitch.notes().isEmpty()) {
                message = "Retry • " + cue + " • Signal again or replay";
            } else {
                int matched = index + 1;
                run = new Run(run.frameId(), card, matched, false, matched == total ? new SignalHocket() : null);
                message = "Matched " + matched + "/" + total + (matched == total
                    ? " • Round complete • Feather: Signal Hocket • Listen to start again" : " • Listen to stitch " + (matched + 1));
            }
        }
        runs.put(p, run);
        draw(p, frame, run);
        ConcertStage.overlay(p, "Stitch Signals • " + message);
    }

    static boolean playHocket(ServerPlayer player, ItemFrame frame, RibbonKeepsake card, Item tool) {
        var run = runs.get(player);
        if (run == null || (tool != Items.FEATHER && !run.frameId().equals(frame.getUUID()))) return false;
        if (!run.matches(frame, card)) {
            runs.remove(player);
            return false;
        }
        if (run.hocket() == null || (tool == Items.FLINT && !run.hocket().hasSpool())
            || (tool == Items.COPPER_INGOT && !run.hocket().hasCoda())
            || (tool == Items.GOLD_INGOT && !run.hocket().hasUnfold())
            || (tool == Items.IRON_INGOT && !run.hocket().hasEcho())
            || (tool == Items.QUARTZ && !run.hocket().hasCadence())
            || (tool == Items.LAPIS_LAZULI && !run.hocket().hasRefrain())
            || (tool == Items.EMERALD && !run.hocket().hasPivot())
            || (tool == Items.PRISMARINE_SHARD && !run.hocket().hasMirror())
            || (tool == Items.DIAMOND && !run.hocket().hasBloom())
            || (tool == Items.NAUTILUS_SHELL && !run.hocket().hasSpiral())
            || (tool == Items.HEART_OF_THE_SEA && !run.hocket().hasCrest())
            || (tool == Items.TURTLE_SCUTE && !run.hocket().hasTide())) return false;
        if (CodaPostcard.canListen(player)) {
            InfinityChimes.stopPlayback(player);
            EncoreDuet.leave(player);
            if (tool == Items.TURTLE_SCUTE) run.hocket().playTide(player, frame, card);
            else if (tool == Items.HEART_OF_THE_SEA) run.hocket().playCrest(player, frame, card);
            else if (tool == Items.NAUTILUS_SHELL) run.hocket().playSpiral(player, frame, card);
            else if (tool == Items.DIAMOND) run.hocket().playBloom(player, frame, card);
            else if (tool == Items.PRISMARINE_SHARD) run.hocket().playMirror(player, frame, card);
            else if (tool == Items.EMERALD) run.hocket().playPivot(player, frame, card);
            else if (tool == Items.LAPIS_LAZULI) run.hocket().playRefrain(player, frame, card);
            else if (tool == Items.QUARTZ) run.hocket().playCadence(player, frame, card);
            else if (tool == Items.IRON_INGOT) run.hocket().playEcho(player, frame, card);
            else if (tool == Items.GOLD_INGOT) run.hocket().playUnfold(player, frame, card);
            else if (tool == Items.COPPER_INGOT) run.hocket().playCoda(player, frame, card);
            else if (tool == Items.FLINT) run.hocket().unwind(player, frame, card);
            else run.hocket().tap(player, frame, card);
        }
        return true;
    }

    private static String readout(RibbonKeepsake.Stitch stitch) {
        if (stitch.notes().isEmpty()) return "Rest";
        return stitch.notes().stream().map(chart -> chart.label).collect(Collectors.joining(" + "));
    }

    private static void draw(ServerPlayer p, ItemFrame frame, Run run) {
        var normal = frame.getDirection().getUnitVec3();
        var right = StarPrint.frameRight(p, frame);
        var up = normal.cross(right);
        var center = GalleryTrail.framePoint(frame);
        var stitches = run.card().stitches();
        int solved = run.solved();
        int total = stitches.size();

        for (int i = 0; i < total; i++) {
            var slot = center.add(right.scale((i - (total - 1) * 0.5) * 0.22));
            if (solved == total) {
                GalleryTrail.spark(p, new DustParticleOptions(ANSWERED_INK, 0.7f), slot);
                GalleryTrail.spark(p, ParticleTypes.WAX_ON, slot.add(up.scale(0.10)));
                GalleryTrail.spark(p, ParticleTypes.GLOW, slot.add(up.scale(0.18)));
                continue;
            }
            if (i < solved) {
                GalleryTrail.spark(p, new DustParticleOptions(ANSWERED_INK, 0.65f), slot);
                GalleryTrail.spark(p, ParticleTypes.WAX_ON, slot.add(up.scale(0.12)));
                continue;
            }
            if (i == solved) {
                GalleryTrail.spark(p, ParticleTypes.END_ROD, slot.add(up.scale(-0.14)));
                if (!run.heard()) {
                    GalleryTrail.spark(p, new DustParticleOptions(WAITING_INK, 0.6f), slot);
                    continue;
                }
                var notes = stitches.get(i).notes();
                if (notes.isEmpty()) {
                    // Open gap at the listening slot framed by subtle side ticks signals a rest.
                    GalleryTrail.spark(p, ParticleTypes.WAX_OFF, slot.add(right.scale(-0.06)).add(up.scale(0.08)));
                    GalleryTrail.spark(p, ParticleTypes.WAX_OFF, slot.add(right.scale(0.06)).add(up.scale(0.08)));
                } else {
                    for (int n = 0; n < notes.size(); n++) {
                        GalleryTrail.spark(
                            p,
                            new DustParticleOptions(notes.get(n).ink, 0.75f),
                            slot.add(up.scale(0.05 + n * 0.08))
                        );
                    }
                    GalleryTrail.spark(p, ParticleTypes.ENCHANTED_HIT, slot.add(up.scale(0.05 + notes.size() * 0.08)));
                }
                continue;
            }
            GalleryTrail.spark(p, new DustParticleOptions(UNPLAYED_INK, 0.4f), slot);
        }
    }
}
