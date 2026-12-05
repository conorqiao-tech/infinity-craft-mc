package dev.convergence;

import java.util.EnumMap;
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

import dev.convergence.EscapementDial.Motion;
import dev.convergence.EscapementDial.Pair;

/** A printed performance keeps the score, the three captured pairs, and the refrain from its last beat. */
record RondoFolio(CodaScorefold score, Motion refrain, Map<Motion, Pair> pairs) {
    private static final String KEY = "infinity_rondo_folio_v1";
    private static final int BEATS = 5;
    private record Reading(RondoFolio folio, int next) {}
    private static final Map<ServerPlayer, Reading> readers = new WeakHashMap<>();

    RondoFolio { pairs = Map.copyOf(pairs); }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Rondo Folio", score.strip().swatch().mark().score().caption(),
            refrain.label + " refrain • A B A C A", "Use in air to play a beat. Sneak-use to rewind silently.",
            "Tap the top of a note block for Folio Soundcheck.");
        var root = new CompoundTag();
        root.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
        return sheet;
    }

    CompoundTag payload() {
        var print = new CompoundTag();
        print.put("score", score.payload());
        print.putString("refrain", refrain.label);
        for (var motion : Motion.values()) {
            var pair = pairs.get(motion);
            print.putIntArray(motion.label, new int[]{pair.lead(), pair.answer()});
        }
        return print;
    }

    static RondoFolio read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static RondoFolio fromPayload(CompoundTag print) {
        if (print == null) return null;
        var score = CodaScorefold.fromPayload(print.getCompound("score").orElse(null));
        if (score == null) return null;
        String name = print.getStringOr("refrain", "");
        Motion refrain = null;
        var pairs = new EnumMap<Motion, Pair>(Motion.class);
        for (var motion : Motion.values()) {
            if (motion.label.equals(name)) refrain = motion;
            if (!(print.get(motion.label) instanceof IntArrayTag array) || array.size() != 2) return null;
            var panels = array.getAsIntArray();
            int lead = panels[0], answer = panels[1];
            if (lead < 0 || lead >= PendulumCoda.SWINGS || answer < 0 || answer >= PendulumCoda.SWINGS) return null;
            boolean possible = switch (motion) {
                case MEET -> lead == answer && lead > 0 && lead < PendulumCoda.SWINGS - 1;
                case CROSS -> lead == answer + 1;
                case RETURN -> lead < answer;
            };
            if (!possible) return null;
            pairs.put(motion, new Pair(lead, answer));
        }
        return refrain == null ? null : new RondoFolio(score, refrain, pairs);
    }

    void play(ServerPlayer reader) {
        if (!CodaPostcard.canListen(reader)
            || reader.pick(reader.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return;
        if (reader.isShiftKeyDown()) {
            readers.remove(reader);
            showPage(reader, -1);
            ConcertStage.overlay(reader, "Rondo Folio • Rewound • Next 1/5 " + refrain.label);
            return;
        }
        var last = readers.get(reader);
        int beat = last != null && equals(last.folio) ? last.next : 0;
        var motion = EscapementDial.rondoMotion(refrain, beat);
        var pair = pairs.get(motion);
        score.playDuet(reader, pair.lead(), pair.answer());
        readers.put(reader, new Reading(this, (beat + 1) % BEATS));
        showPage(reader, beat);
        ConcertStage.overlay(reader, "Rondo Folio • " + (beat + 1) + "/5 " + motion.label
            + " • " + (pair.lead() + 1) + " + " + (pair.answer() + 1));
    }

    private void showPage(ServerPlayer reader, int active) {
        var forward = reader.getLookAngle().normalize();
        double yaw = Math.toRadians(reader.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = reader.getEyePosition().add(forward.scale(1.5));
        var blue = new DustParticleOptions(0x66ceef, .7f);
        var gold = new DustParticleOptions(0xffcd74, .7f);
        for (int beat = 0; beat < BEATS; beat++) {
            var column = center.add(right.scale((beat - 2) * .19));
            var pair = pairs.get(EscapementDial.rondoMotion(refrain, beat));
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, column.add(up.scale(.25)));
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, column.add(up.scale(-.25)));
            GalleryTrail.spark(reader, gold, column.add(right.scale(-.034)).add(up.scale((3 - pair.lead()) * .054)));
            GalleryTrail.spark(reader, blue, column.add(right.scale(.034)).add(up.scale((3 - pair.answer()) * .054)));
            if (active == beat) GalleryTrail.spark(reader, ParticleTypes.END_ROD, column.add(up.scale(-.32)));
        }
    }
}
