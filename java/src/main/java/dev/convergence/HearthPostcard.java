package dev.convergence;

import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** A portable impression of the four lamps, ordered from the seal back to the desk. */
record HearthPostcard(ReelStrip strip) {
    private static final String KEY = "infinity_hearth_postcard_v1";
    private record Reading(HearthPostcard card, int lamp) {}
    private static final Map<ServerPlayer, Reading> readers = new WeakHashMap<>();

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Hearth Postcard", strip.swatch().mark().score().caption(),
            "Use in air to play the next homeward lamp.", "Sneak-use to show all four lamps silently.",
            "Match lamps on a note block: top for single, side for twin.");
        var tag = new CompoundTag();
        tag.put(KEY, strip.payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return sheet;
    }

    static HearthPostcard read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        var score = ReelStrip.fromPayload(data.copyTag().getCompound(KEY).orElse(null));
        return score == null ? null : new HearthPostcard(score);
    }

    void show(ServerPlayer player) {
        if (player.pick(player.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS
            || !CodaPostcard.canListen(player)) return;
        int active = -1;
        if (!player.isShiftKeyDown()) {
            var last = readers.get(player);
            active = last != null && equals(last.card) ? (last.lamp + 1) % 4 : 0;
            readers.put(player, new Reading(this, active));
            strip.soundCanon(player, 3 - active);
        }
        var forward = player.getLookAngle().normalize();
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = player.getEyePosition().add(forward.scale(1.65));
        for (int lamp = 0; lamp < 4; lamp++) {
            var point = center.add(right.scale((lamp - 1.5) * .29));
            var ink = new DustParticleOptions(strip.canonNotes(3 - lamp).size() == 1 ? 0xffba64 : 0x63dede, .68f);
            GalleryTrail.spark(player, ink, point);
            GalleryTrail.spark(player, ink, point.add(up.scale(.07)));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, point.add(up.scale(.15)));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, point.add(up.scale(-.10)));
            if (lamp == active) GalleryTrail.spark(player, ParticleTypes.END_ROD, point.add(up.scale(-.20)));
        }
        ConcertStage.overlay(player, active < 0 ? "Hearth Postcard • Four homeward lamps • Silent view"
            : "Hearth Postcard • Lamp " + (active + 1) + "/4 • " + String.join(" + ",
                strip.canonNotes(3 - active).stream().map(note -> note.label).toList()));
    }
}
