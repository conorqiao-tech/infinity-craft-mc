package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import dev.convergence.DuetCurtainCall.RewindNote;
import dev.convergence.DuetCurtainCall.Voice;

/** Callers are stored in printed stamp order (1, 2, 3). The folio supplies their original panels. */
record RewindPlaybill(RondoFolio folio, List<Voice> callers) {
    static final List<Integer> SPOTLIGHT_BEATS = List.of(2, 3, 6);
    private static final String KEY = "infinity_rewind_playbill_v1";
    private record Reading(RewindPlaybill bill, int beat) {}
    private static final Map<ServerPlayer, Reading> readers = new WeakHashMap<>();

    RewindPlaybill { callers = List.copyOf(callers); }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Rewind Playbill", folio.score().strip().swatch().mark().score().caption(),
            "Stamps 1 · 2 · 3 • Reply before call", "Use in air for one panel. Sneak-use to rewind silently.",
            "Tap the top of an empty lectern for Playbill Spotlight.");
        var root = new CompoundTag();
        root.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
        return sheet;
    }

    CompoundTag payload() {
        int answerMask = 0;
        for (int stamp = 0; stamp < callers.size(); stamp++) {
            if (callers.get(stamp) == Voice.ANSWER) answerMask |= 1 << stamp;
        }
        var print = new CompoundTag();
        print.put("folio", folio.payload());
        print.putInt("answerCallers", answerMask);
        return print;
    }

    static RewindPlaybill read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static RewindPlaybill fromPayload(CompoundTag print) {
        if (print == null || !(print.get("answerCallers") instanceof IntTag tag)) return null;
        int mask = tag.intValue();
        if (mask < 0 || mask > 7) return null;
        var folio = RondoFolio.fromPayload(print.getCompound("folio").orElse(null));
        if (folio == null) return null;
        var callers = new ArrayList<Voice>(3);
        for (int stamp = 0; stamp < 3; stamp++) callers.add((mask & (1 << stamp)) == 0 ? Voice.LEAD : Voice.ANSWER);
        return new RewindPlaybill(folio, callers);
    }

    RewindNote note(int beat) {
        int index = DuetCurtainCall.stampAt(beat) - 1;
        var pair = folio.pairs().get(FolioSoundcheck.stampMotion(folio, index));
        return RewindNote.of(beat, callers.get(index), pair);
    }

    void play(ServerPlayer player) {
        if (!CodaPostcard.canListen(player)
            || player.pick(player.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return;
        if (player.isShiftKeyDown()) {
            readers.remove(player);
            draw(player, 0);
            ConcertStage.overlay(player, "Rewind Playbill • Rewound • Next 1/6 • " + note(1).label());
            return;
        }
        var previous = readers.get(player);
        int beat = previous != null && equals(previous.bill) ? previous.beat % 6 + 1 : 1;
        var note = note(beat);
        folio.score().soundPanel(player, note.panel());
        readers.put(player, new Reading(this, beat));
        draw(player, beat);
        ConcertStage.overlay(player, "Rewind Playbill " + beat + "/6 • " + note.label());
    }

    void draw(ServerPlayer reader, int active) {
        var forward = reader.getLookAngle().normalize();
        double yaw = Math.toRadians(reader.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = reader.getEyePosition().add(forward.scale(1.5));
        for (int beat = 1; beat <= 6; beat++) {
            var note = note(beat);
            var col = center.add(right.scale((note.stamp() - 2) * .32));
            var mark = col.add(up.scale(note.reply() ? .12 : -.12));
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, mark);
            note.voice().light(reader, mark, right, beat == active);
        }
    }
}
