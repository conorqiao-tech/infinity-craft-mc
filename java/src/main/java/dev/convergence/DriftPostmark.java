package dev.convergence;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

record DriftPostmark(Skyprint score, int bearing) {
    private static final String KEY = "infinity_drift_postmark_v1";

    int recall() {
        return (bearing + 4) % 8;
    }

    CompoundTag payload() {
        var payload = score.scoreTag();
        payload.putInt("bearing", bearing);
        return payload;
    }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Drift Postmark • " + bearing + " → " + recall(),
            score.caption(), "Tap the top of a cartography table to chart a Postmark Trail.",
            "Use in the air to play the flight chord. Sneak-use for a silent view.");
        var tag = new CompoundTag();
        tag.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return sheet;
    }

    static DriftPostmark read(ItemStack item) {
        if (!item.is(Items.PAPER)) return null;
        var data = item.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static DriftPostmark fromPayload(CompoundTag payload) {
        if (payload == null || !(payload.get("bearing") instanceof IntTag)) return null;
        int bearing = payload.getIntOr("bearing", -1);
        var score = Skyprint.fromScore(payload);
        return bearing >= 0 && bearing < 8 && score != null ? new DriftPostmark(score, bearing) : null;
    }

    void show(ServerPlayer reader) {
        if (!CodaPostcard.canListen(reader)
            || reader.pick(reader.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return;
        var forward = reader.getLookAngle().normalize();
        double yaw = Math.toRadians(reader.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = reader.getEyePosition().add(forward.scale(1.6));
        // Twin perforated edges frame the postmark; launch and recall lie on the same diameter.
        for (int side : new int[]{-1, 1}) {
            for (int x = -5; x <= 5; x++)
                GalleryTrail.spark(reader, ParticleTypes.WAX_ON, center.add(right.scale(x * .11)).add(up.scale(side * .36)));
        }
        for (int notch = 0; notch < 8; notch++) {
            double angle = notch * Math.PI / 4;
            var point = center.add(right.scale(.26 * Math.sin(angle))).add(up.scale(.26 * Math.cos(angle)));
            if (notch == bearing || notch == recall()) {
                var ink = new DustParticleOptions(notch == bearing ? 0xf4a9c7 : 0x82d9cc, .85f);
                for (int dot = 1; dot <= 5; dot++) GalleryTrail.spark(reader, ink, center.lerp(point, dot / 5.0));
            }
            GalleryTrail.spark(reader, notch == bearing ? ParticleTypes.END_ROD : ParticleTypes.GLOW, point);
        }
        if (!reader.isShiftKeyDown()) {
            InfinityChimes.stopPlayback(reader);
            EncoreDuet.leave(reader);
            CircuitConductor.soundVoice(reader, score.voice(), score.pitch());
            if (score.pitch() != score.chart()) CircuitConductor.soundVoice(reader, score.voice(), score.chart());
        }
        ConcertStage.overlay(reader, "Drift Postmark • Launch " + bearing + " • Recall " + recall() + " • " + score.caption());
    }
}
