package dev.convergence;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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

/** A portable copy of a player's composed tiles and the original canon behind them. */
record CodaScorefold(ReelStrip strip, boolean dusk, List<Integer> panes) {
    private static final String KEY = "infinity_coda_scorefold_v1";
    private record Reading(CodaScorefold score, int swing) {}
    private static final Map<ServerPlayer, Reading> readers = new WeakHashMap<>();

    CodaScorefold { panes = List.copyOf(panes); }

    private int pane(int swing) {
        return panes.get(PendulumCoda.phraseIndex(swing));
    }

    List<StarLoom.Chart> panelPitches(int swing) {
        return strip.canonNotes(3 - pane(swing));
    }

    void soundPanel(ServerPlayer player, int swing) {
        strip.swatch().soundNotes(player, panelPitches(swing));
    }

    static List<StarLoom.Chart> joinedPitches(List<StarLoom.Chart> leadNotes, List<StarLoom.Chart> answerNotes) {
        var pitches = new LinkedHashSet<>(leadNotes);
        pitches.addAll(answerNotes);
        return List.copyOf(pitches);
    }

    String playDuet(ServerPlayer player, int lead, int answer) {
        var leadNotes = panelPitches(lead);
        var answerNotes = panelPitches(answer);
        var pitches = joinedPitches(leadNotes, answerNotes);
        strip.swatch().soundNotes(player, pitches);
        if (lead == answer) return "Meet";
        // Each source chord is already unique. Equal sizes with the union imply equal pitch sets in any order.
        return pitches.size() == leadNotes.size() && pitches.size() == answerNotes.size() ? "Echo" : "Harmony";
    }

    String corner(int swing) {
        var offset = ShadowMosaic.cornerOffset(dusk, pane(swing));
        return (offset.getZ() < 0 ? "N" : "S") + (offset.getX() < 0 ? "W" : "E");
    }

    private String panelCorners() {
        return IntStream.range(0, PendulumCoda.SWINGS).mapToObj(this::corner)
            .collect(Collectors.joining(" · "));
    }

    ItemStack paper() {
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Coda Scorefold", strip.swatch().mark().score().caption(),
            (dusk ? "Dusk" : "Dawn") + " • " + panelCorners(), "Use in air to play one panel. Sneak-use to unfold silently.",
            "Tap the top of an empty jukebox to load a music box.");
        var tag = new CompoundTag();
        tag.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return sheet;
    }

    CompoundTag payload() {
        var score = new CompoundTag();
        score.put("strip", strip.payload());
        score.putString("light", dusk ? "Dusk" : "Dawn");
        score.putIntArray("panes", panes.stream().mapToInt(Integer::intValue).toArray());
        return score;
    }

    static CodaScorefold read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static CodaScorefold fromPayload(CompoundTag tag) {
        if (tag == null || !(tag.get("panes") instanceof IntArrayTag array) || array.size() != 4) return null;
        var panes = Arrays.stream(array.getAsIntArray()).boxed().toList();
        if (panes.stream().anyMatch(pane -> pane < 0 || pane > 3)) return null;
        var light = tag.getStringOr("light", "");
        if (!light.equals("Dawn") && !light.equals("Dusk")) return null;
        var strip = ReelStrip.fromPayload(tag.getCompound("strip").orElse(null));
        return strip == null ? null : new CodaScorefold(strip, light.equals("Dusk"), panes);
    }

    void show(ServerPlayer player) {
        if (!CodaPostcard.canListen(player)
            || player.pick(player.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return;
        var last = readers.get(player);
        int active = last != null && equals(last.score) ? (last.swing + 1) % PendulumCoda.SWINGS : 0;
        boolean quiet = player.isShiftKeyDown();
        if (!quiet) {
            readers.put(player, new Reading(this, active));
            soundPanel(player, active);
        }
        var forward = player.getLookAngle().normalize();
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = player.getEyePosition().add(forward.scale(1.6));
        for (int panel = 0; panel < PendulumCoda.SWINGS; panel++) {
            var crease = center.add(right.scale((panel - 3) * .19)).add(forward.scale((panel % 2) * .09));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, crease.add(up.scale(.18)));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, crease.add(up.scale(-.18)));
            int pane = pane(panel);
            boolean twin = strip.canonNotes(3 - pane).size() == 2;
            var ink = new DustParticleOptions(twin ? 0x63dede : 0xffba64, .65f);
            var note = crease.add(up.scale((1.5 - pane) * .065));
            GalleryTrail.spark(player, ink, note);
            if (twin) GalleryTrail.spark(player, ink, note.add(right.scale(.055)));
            if (panel == active)
                GalleryTrail.spark(player, quiet ? ParticleTypes.GLOW : ParticleTypes.END_ROD, crease.add(up.scale(-.25)));
        }
        String position = (active + 1) + "/7 • " + corner(active);
        String light = dusk ? "Dusk" : "Dawn";
        ConcertStage.overlay(player, quiet ? light + " • Silent view • Next " + position + " • " + panelCorners()
            : "Coda Scorefold • Panel " + position + " • " + String.join(" + ",
                panelPitches(active).stream().map(pitch -> pitch.label).toList()));
    }
}
