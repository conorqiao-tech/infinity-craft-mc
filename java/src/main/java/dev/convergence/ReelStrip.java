package dev.convergence;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** The paper holds the score; each listener chooses their own beat and direction. */
record ReelStrip(WovenSwatch swatch, List<Integer> pins) {
    private static final String KEY = "infinity_reel_strip_v1";
    private record Reading(ReelStrip strip, int beat) {}
    private static final Map<ServerPlayer, Reading> readings = new WeakHashMap<>();

    ReelStrip { pins = List.copyOf(pins); }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, (swatch.sun() ? "Sun" : "Tide") + " Reel Strip",
            String.join(" • ", pins.stream().map(swatch::pinName).toList()),
            "Use in the air to step forward. Sneak-use to step backward.",
            "Tap the top of a note block to play Strip Countermelody.");
        var tag = new CompoundTag();
        tag.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return sheet;
    }

    CompoundTag payload() {
        var score = swatch.payload();
        score.putIntArray("pins", pins.stream().mapToInt(Integer::intValue).toArray());
        return score;
    }

    static ReelStrip read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static ReelStrip fromPayload(CompoundTag payload) {
        if (payload == null || !(payload.get("pins") instanceof IntArrayTag array) || array.size() != 3) return null;
        var swatch = WovenSwatch.fromPayload(payload);
        if (swatch == null) return null;
        var pins = Arrays.stream(array.getAsIntArray()).boxed().toList();
        return pins.stream().allMatch(pin -> swatch.pinName(pin) != null) ? new ReelStrip(swatch, pins) : null;
    }

    int opposite(int pin) {
        var mark = swatch.mark();
        if (pin == mark.bearing()) return mark.recall();
        if (pin == mark.recall()) return mark.bearing();
        return pin;
    }

    List<StarLoom.Chart> canonLine(int column, boolean answer) {
        if (column < 0 || column >= pins.size()) return List.of();
        int pin = pins.get(column);
        return swatch.tones(answer ? opposite(pin) : pin);
    }

    List<StarLoom.Chart> canonNotes(int beat) {
        var pitches = new LinkedHashSet<>(canonLine(beat, false));
        pitches.addAll(canonLine(beat - 1, true));
        return List.copyOf(pitches);
    }

    void soundCanon(ServerPlayer player, int beat) {
        InfinityChimes.stopPlayback(player);
        EncoreDuet.leave(player);
        int voice = swatch.mark().score().voice();
        for (var pitch : canonNotes(beat)) CircuitConductor.soundVoice(player, voice, pitch);
    }

    void play(ServerPlayer reader) {
        if (!CodaPostcard.canListen(reader)
            || reader.pick(reader.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return;
        boolean back = reader.isShiftKeyDown();
        var last = readings.get(reader);
        int beat = last == null || !equals(last.strip) ? (back ? 2 : 0) : Math.floorMod(last.beat + (back ? -1 : 1), 3);
        readings.put(reader, new Reading(this, beat));
        swatch.sound(reader, pins.get(beat));
        display(reader, beat);
        ConcertStage.overlay(reader, "Reel Strip " + (back ? "← " : "→ ") + (beat + 1) + "/3 • " + swatch.pinName(pins.get(beat)));
    }

    private void display(ServerPlayer reader, int active) {
        var forward = reader.getLookAngle().normalize();
        double yaw = Math.toRadians(reader.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = reader.getEyePosition().add(forward.scale(1.55));
        var ink = new DustParticleOptions(swatch.sun() ? 0xffbf58 : 0x5cdace, .7f);
        for (int beat = 0; beat < 3; beat++) {
            var column = center.add(right.scale((beat - 1) * .36));
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, column.add(up.scale(.26)));
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, column.add(up.scale(-.26)));
            int pin = pins.get(beat);
            // The flower punches both the traveling and the home row, even on a musical unison.
            if (pin != swatch.mark().recall()) GalleryTrail.spark(reader, ink, column.add(up.scale(.10)));
            if (pin != swatch.mark().bearing()) GalleryTrail.spark(reader, ink, column.add(up.scale(-.10)));
            if (beat == active) {
                for (int dot = -2; dot <= 2; dot++)
                    GalleryTrail.spark(reader, ParticleTypes.END_ROD, column.add(right.scale(-.12)).add(up.scale(dot * .09)));
            }
        }
    }
}
