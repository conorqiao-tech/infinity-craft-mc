package dev.convergence;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** The three petals keep the pinned stamp identities, including repeated stamps. */
record EncoreRosette(RewindPlaybill bill, List<Integer> pins) {
    private static final String KEY = "infinity_encore_rosette_v1";
    private record Reading(EncoreRosette rosette, int next) {}
    private static final Map<ServerPlayer, Reading> readers = new WeakHashMap<>();

    EncoreRosette { pins = List.copyOf(pins); }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Encore Rosette",
            "Encore slots 3 · 2 · 1", "Use in air to play a petal. Sneak-use to rewind silently.",
            "Tap the top of an empty lectern for Rosette Round.");
        var print = new CompoundTag();
        print.put("playbill", bill.payload());
        print.putIntArray("pins", pins.stream().mapToInt(Integer::intValue).toArray());
        var root = new CompoundTag();
        root.put(KEY, print);
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
        return sheet;
    }

    static EncoreRosette read(ItemStack stack) {
        if (!stack.is(Items.PAPER)) return null;
        var data = stack.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        var print = data.copyTag().getCompound(KEY).orElse(null);
        if (print == null || !(print.get("pins") instanceof IntArrayTag array) || array.size() != 3) return null;
        var pins = array.getAsIntArray();
        for (int pin : pins) if (pin < 0 || pin >= RewindPlaybill.SPOTLIGHT_BEATS.size()) return null;
        var bill = RewindPlaybill.fromPayload(print.getCompound("playbill").orElse(null));
        return bill == null ? null : new EncoreRosette(bill, List.of(pins[0], pins[1], pins[2]));
    }

    DuetCurtainCall.RewindNote noteAtPetal(int petal) {
        int stamp = pins.get(pins.size() - 1 - petal);
        return bill.note(RewindPlaybill.SPOTLIGHT_BEATS.get(stamp));
    }

    void play(ServerPlayer p) {
        if (!CodaPostcard.canListen(p)
            || p.pick(p.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return;
        if (p.isShiftKeyDown()) {
            readers.remove(p);
            draw(p, -1);
            ConcertStage.overlay(p, "Encore Rosette • Rewound • Next: slot 3");
            return;
        }
        var reading = readers.get(p);
        int petal = reading != null && equals(reading.rosette) ? reading.next : 0;
        int slot = pins.size() - petal;
        var note = noteAtPetal(petal);
        bill.folio().score().soundPanel(p, note.panel());
        readers.put(p, new Reading(this, (petal + 1) % pins.size()));
        draw(p, petal);
        ConcertStage.overlay(p, "Encore Rosette • Petal " + (petal + 1) + "/3 • Slot " + slot + " • " + note.label());
    }

    void draw(ServerPlayer p, int active) {
        var forward = p.getLookAngle().normalize();
        double yaw = Math.toRadians(p.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = p.getEyePosition().add(forward.scale(1.5));
        GalleryTrail.spark(p, ParticleTypes.WAX_ON, center);
        for (int petal = 0; petal < pins.size(); petal++) {
            double angle = petal * Math.PI * 2 / pins.size();
            var radial = up.scale(Math.cos(angle)).add(right.scale(Math.sin(angle)));
            var across = right.scale(Math.cos(angle)).subtract(up.scale(Math.sin(angle)));
            var middle = center.add(radial.scale(.19));
            for (int j = 0; j < 8; j++) {
                double edge = j * Math.PI / 4;
                GalleryTrail.spark(p, ParticleTypes.CHERRY_LEAVES,
                    middle.add(radial.scale(.16 * Math.cos(edge))).add(across.scale(.11 * Math.sin(edge))));
            }
            var note = noteAtPetal(petal);
            note.voice().light(p, middle, right, petal == active);
        }
        for (int tail = 1; tail <= 3; tail++) {
            var base = center.add(up.scale(-.21 - tail * .07));
            GalleryTrail.spark(p, ParticleTypes.WAX_ON, base.add(right.scale(tail * .03)));
            GalleryTrail.spark(p, ParticleTypes.WAX_ON, base.subtract(right.scale(tail * .03)));
        }
    }
}
