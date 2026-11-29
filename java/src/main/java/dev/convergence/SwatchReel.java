package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;

/** A private three-beat phrase. The reader controls the tempo with each tap. */
record SwatchReel(UUID frameId, WovenSwatch swatch, List<Integer> pins, int nextBeat, boolean pressed) {
    private static final int LENGTH = 3;
    private static final Map<ServerPlayer, SwatchReel> reels = new WeakHashMap<>();

    static void tap(ServerPlayer player, ItemFrame frame, WovenSwatch swatch) {
        if (!CodaPostcard.canListen(player)) return;
        var reel = current(player, frame, swatch);
        boolean same = reel != null && reel.frameId.equals(frame.getUUID());
        if (player.isShiftKeyDown()) {
            if (same) reels.remove(player);
            ConcertStage.overlay(player, "Swatch Reel • Empty • Thread three musical pins");
            return;
        }
        if (same && reel.pins.size() == LENGTH) {
            int beat = reel.nextBeat;
            int pin = reel.pins.get(beat);
            swatch.playPin(player, frame, pin);
            reel.draw(player, frame, beat);
            ConcertStage.overlay(player, "Swatch Reel • Beat " + (beat + 1) + "/3 • " + swatch.pinName(pin));
            reels.put(player, new SwatchReel(frame.getUUID(), swatch, reel.pins, (beat + 1) % LENGTH, reel.pressed));
            return;
        }
        int pin = Math.floorMod(frame.getRotation(), 8);
        if (swatch.pinName(pin) == null) {
            ConcertStage.overlay(player, "Quiet thread • Turn to launch, recall or flower");
            return;
        }
        var pins = new ArrayList<Integer>();
        if (same) pins.addAll(reel.pins);
        pins.add(pin);
        var updated = new SwatchReel(frame.getUUID(), swatch, List.copyOf(pins), 0, false);
        reels.put(player, updated);
        swatch.playPin(player, frame, pin);
        updated.draw(player, frame, pins.size() - 1);
        ConcertStage.overlay(player, pins.size() == LENGTH ? "Reel wound • Play with string or press paper"
            : "Swatch Reel • Threaded " + pins.size() + "/3 • " + swatch.pinName(pin));
    }

    private static SwatchReel current(ServerPlayer player, ItemFrame frame, WovenSwatch swatch) {
        var reel = reels.get(player);
        if (reel != null && reel.frameId.equals(frame.getUUID()) && !reel.swatch.equals(swatch)) {
            reels.remove(player);
            return null;
        }
        return reel;
    }

    static void press(ServerPlayer player, ItemFrame frame, WovenSwatch swatch) {
        if (!CodaPostcard.canListen(player)) return;
        var reel = current(player, frame, swatch);
        if (reel == null || !reel.frameId.equals(frame.getUUID()) || reel.pins.size() != LENGTH) {
            ConcertStage.overlay(player, "Thread three pins on this frame to press a strip");
        } else if (reel.pressed) {
            ConcertStage.overlay(player, "Strip already pressed • Clear and wind a new reel for another");
        } else if (StarPrint.inkSheet(player, new ReelStrip(swatch, reel.pins).paper())) {
            reels.put(player, new SwatchReel(reel.frameId, swatch, reel.pins, reel.nextBeat, true));
            ConcertStage.overlay(player, "Reel Strip pressed • Use in the air or give it to a friend");
        } else {
            ConcertStage.overlay(player, "Make room for the remaining sheets and press again");
        }
    }

    private void draw(ServerPlayer player, ItemFrame frame, int active) {
        var right = StarPrint.frameRight(player, frame);
        var base = GalleryTrail.framePoint(frame).add(0, -.43, 0);
        var ink = new DustParticleOptions(swatch.sun() ? 0xffbf58 : 0x5cdace, .55f);
        for (int beat = 0; beat < LENGTH; beat++) {
            var center = base.add(right.scale((beat - 1) * .28));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, center);
            if (beat >= pins.size()) continue;
            var ray = SkyDial.ray(right, pins.get(beat));
            for (int i = 1; i <= 4; i++) GalleryTrail.spark(player, ink, center.add(ray.scale(i * .023)));
            if (beat == active) GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, center.add(ray.scale(.115)));
        }
    }
}
