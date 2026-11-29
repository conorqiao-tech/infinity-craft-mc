package dev.convergence;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.Vec3;

record WovenSwatch(DriftPostmark mark, boolean sun) {
    private static final String KEY = "infinity_woven_swatch_v1";

    private String flower() { return sun ? "Sun" : "Tide"; }
    private int flowerNotch() { return (mark.bearing() + (sun ? 2 : 6)) % 8; }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, flower() + " Woven Swatch", mark.score().caption(),
            "Hang in a wall frame. Turn empty-handed. Pluck with a plain feather.",
            "Thread three pins with string. Tap to replay. Sneak-tap to clear.",
            "0 is up. Launch " + mark.bearing() + " • Recall " + mark.recall() + " • Chord " + flowerNotch());
        var tag = new CompoundTag();
        tag.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return sheet;
    }

    CompoundTag payload() {
        var tag = mark.payload();
        tag.putString("flower", flower());
        return tag;
    }

    static WovenSwatch read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static WovenSwatch fromPayload(CompoundTag payload) {
        var mark = DriftPostmark.fromPayload(payload);
        if (mark == null) return null;
        return switch (payload.getStringOr("flower", "")) {
            case "Sun" -> new WovenSwatch(mark, true);
            case "Tide" -> new WovenSwatch(mark, false);
            default -> null;
        };
    }

    String pinName(int notch) {
        if (notch == mark.bearing()) return "Launch";
        if (notch == mark.recall()) return "Recall";
        return notch == flowerNotch() ? flower() + " chord" : null;
    }

    void pluck(ServerPlayer reader, ItemFrame frame) {
        if (!CodaPostcard.canListen(reader)) return;
        int notch = Math.floorMod(frame.getRotation(), 8);
        playPin(reader, frame, notch);
        var pin = pinName(notch);
        ConcertStage.overlay(reader, "Woven Swatch • " + notch + " • " + (pin == null ? "Quiet thread" : pin));
    }

    void playPin(ServerPlayer reader, ItemFrame frame, int notch) {
        var center = GalleryTrail.framePoint(frame);
        var right = StarPrint.frameRight(reader, frame);
        var first = center.add(SkyDial.ray(right, mark.bearing()).scale(.39));
        var second = center.add(SkyDial.ray(right, mark.recall()).scale(.39));
        var knot = center.add(SkyDial.ray(right, flowerNotch()).scale(.39));
        var ink = new DustParticleOptions(sun ? 0xffbf58 : 0x5cdace, .65f);
        thread(reader, ink, first, second);
        thread(reader, ink, first, knot);
        thread(reader, ink, second, knot);
        for (int row = 1; row <= 3; row++) {
            double t = row / 4.0;
            thread(reader, ink, knot.lerp(first, t), knot.lerp(second, t));
        }
        GalleryTrail.spark(reader, ParticleTypes.END_ROD, center.add(SkyDial.ray(right, notch).scale(.46)));
        sound(reader, notch);
    }

    void sound(ServerPlayer reader, int notch) {
        boolean launch = notch == mark.bearing(), recall = notch == mark.recall(), chord = notch == flowerNotch();
        var score = mark.score();
        if (launch || recall || chord) {
            InfinityChimes.stopPlayback(reader);
            EncoreDuet.leave(reader);
            if (launch || chord) CircuitConductor.soundVoice(reader, score.voice(), score.pitch());
            if (recall || (chord && score.pitch() != score.chart())) CircuitConductor.soundVoice(reader, score.voice(), score.chart());
        }
    }

    private static void thread(ServerPlayer reader, DustParticleOptions ink, Vec3 a, Vec3 b) {
        for (int i = 0; i <= 6; i++) GalleryTrail.spark(reader, ink, a.lerp(b, i / 6.0));
    }
}
