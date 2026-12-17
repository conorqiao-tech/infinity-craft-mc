package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Collectors;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Immutable four-stitch snapshot of a completed Ribbon Rotation lap in played order. */
record RibbonKeepsake(int voice, List<Stitch> stitches) {
    private static final String KEY = "infinity_ribbon_keepsake_v1";
    private record Reading(RibbonKeepsake keepsake, int next) {}
    private static final Map<ServerPlayer, Reading> readers = new WeakHashMap<>();

    record Stitch(int source, Direction lane, PetalCanon.Voice role, List<StarLoom.Chart> notes) {
        Stitch { notes = List.copyOf(notes); }

        boolean kept() { return FlipWeave.kept(lane, source); }

        String summary() {
            String prefix = FlipWeave.lane(lane) + " • " + (kept() ? "Kept" : "Flip") + " • ";
            if (notes.isEmpty()) return prefix + role.label + " rest";
            String pitches = notes.stream().map(chart -> chart.label).collect(Collectors.joining(" + "));
            return prefix + role.label + " beat " + (source - role.delay + 1) + " • " + pitches;
        }
    }

    RibbonKeepsake { stitches = List.copyOf(stitches); }

    static RibbonKeepsake capture(RosetteRound round) {
        var trio = round.cadence().trio();
        var cutoff = trio.canon().cutoff();
        var shuttle = round.weave().shuttle();
        var ribbon = shuttle.sampler().ribbon();
        var rotation = ribbon.rotation();
        var route = ribbon.route();
        var lanes = shuttle.lanes();
        int voice = round.rosette().bill().folio().score().strip().swatch().mark().score().voice();
        var stitches = new ArrayList<Stitch>(PetalCanon.PULSES);
        for (int step = 0; step < PetalCanon.PULSES; step++) {
            int slot = (rotation.start() + step) % route.size();
            int source = route.get(slot);
            var lane = lanes.get(source);
            var recorded = cutoff.choices().get(source);
            boolean kept = FlipWeave.kept(lane, source);
            var role = kept ? recorded : recorded.opposite();
            var notes = role.pitches(round, trio, source);
            stitches.add(new Stitch(source, lane, role, notes));
        }
        return new RibbonKeepsake(voice, stitches);
    }

    ItemStack paper() {
        String sources = stitches.stream()
            .map(stitch -> String.valueOf(stitch.source() + 1))
            .collect(Collectors.joining(" · "));
        var sheet = CommonsEvents.named(Items.PAPER, 1, "Ribbon Keepsake",
            "Sources " + sources + " • " + CircuitConductor.VOICES.get(voice),
            "Use in air to play one stitch. Sneak-use to rewind silently.",
            "Frame it. Tap with amethyst to listen, then signal with a plain stick.");
        var root = new CompoundTag();
        root.put(KEY, payload());
        sheet.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
        return sheet;
    }

    CompoundTag payload() {
        var print = new CompoundTag();
        print.putInt("voice", voice);
        for (int i = 0; i < PetalCanon.PULSES; i++) {
            var stitch = stitches.get(i);
            var entry = new CompoundTag();
            entry.putInt("source", stitch.source());
            entry.putString("lane", FlipWeave.lane(stitch.lane()));
            entry.putString("role", stitch.role().label);
            entry.putIntArray("notes", stitch.notes().stream().mapToInt(chart -> chart.note).toArray());
            print.put("stitch" + i, entry);
        }
        return print;
    }

    static RibbonKeepsake read(ItemStack sheet) {
        if (!sheet.is(Items.PAPER)) return null;
        var data = sheet.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        return fromPayload(data.copyTag().getCompound(KEY).orElse(null));
    }

    static RibbonKeepsake fromPayload(CompoundTag print) {
        if (print == null || !(print.get("voice") instanceof IntTag)) return null;
        int voice = print.getIntOr("voice", -1);
        if (voice < 0 || voice >= CircuitConductor.VOICES.size()) return null;
        int seenSources = 0;
        var stitches = new ArrayList<Stitch>(PetalCanon.PULSES);
        for (int i = 0; i < PetalCanon.PULSES; i++) {
            var entry = print.getCompound("stitch" + i).orElse(null);
            if (entry == null || !(entry.get("source") instanceof IntTag)
                || !(entry.get("notes") instanceof IntArrayTag pitches)) return null;
            int source = entry.getIntOr("source", -1);
            if (source < 0 || source >= PetalCanon.PULSES || (seenSources & (1 << source)) != 0) return null;
            seenSources |= 1 << source;
            Direction lane = switch (entry.getStringOr("lane", "")) {
                case "West" -> Direction.WEST;
                case "East" -> Direction.EAST;
                default -> null;
            };
            if (lane == null) return null;
            PetalCanon.Voice role = switch (entry.getStringOr("role", "")) {
                case "Lead" -> PetalCanon.Voice.LEAD;
                case "Echo" -> PetalCanon.Voice.ECHO;
                default -> null;
            };
            if (role == null || pitches.size() > StarLoom.Chart.values().length) return null;
            var notes = MirrorComposer.decode(pitches);
            if (notes == null || Set.copyOf(notes).size() != notes.size()
                || role.sounds(source) == notes.isEmpty()) return null;
            stitches.add(new Stitch(source, lane, role, notes));
        }
        return new RibbonKeepsake(voice, stitches);
    }

    boolean play(ServerPlayer player) {
        if (player.pick(player.blockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return false;
        if (!CodaPostcard.canListen(player)) return true;
        InfinityChimes.stopPlayback(player);
        EncoreDuet.leave(player);
        if (player.isShiftKeyDown()) {
            readers.remove(player);
            draw(player, -1, 0);
            var first = stitches.getFirst();
            ConcertStage.overlay(player, "Ribbon Keepsake • Rewound • Next 1/4 • Source "
                + (first.source() + 1) + " • " + first.summary());
            return true;
        }
        var reading = readers.get(player);
        int index = reading != null && equals(reading.keepsake) ? reading.next : 0;
        int next = (index + 1) % stitches.size();
        var stitch = stitches.get(index);
        for (var pitch : stitch.notes()) CircuitConductor.soundVoice(player, voice, pitch);
        readers.put(player, new Reading(this, next));
        draw(player, index, next);
        ConcertStage.overlay(player, "Ribbon Keepsake • " + (index + 1) + "/4 • Source " + (stitch.source() + 1)
            + " • " + stitch.summary() + " • Next " + (next + 1) + "/4");
        return true;
    }

    void draw(ServerPlayer player, int played, int next) {
        var forward = player.getLookAngle().normalize();
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var up = right.cross(forward).normalize();
        var center = player.getEyePosition().add(forward.scale(1.55));
        Vec3 previous = null;
        for (int i = 0; i < stitches.size(); i++) {
            var stitch = stitches.get(i);
            var column = center.add(right.scale((i - 1.5) * .28));
            var base = column.add(up.scale(stitch.kept() ? .08 : -.08));
            if (previous != null) {
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, previous.lerp(base, 1.0 / 3));
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, previous.lerp(base, 2.0 / 3));
            }
            if (stitch.notes().isEmpty()) {
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, base.subtract(right.scale(.04)));
                GalleryTrail.spark(player, ParticleTypes.WAX_OFF, base.add(right.scale(.04)));
            } else {
                var firstInk = new DustParticleOptions(stitch.notes().getFirst().ink, .7f);
                var secondInk = new DustParticleOptions(stitch.notes().getLast().ink, .7f);
                GalleryTrail.spark(player, firstInk, base.subtract(right.scale(.05)).subtract(up.scale(.05)));
                GalleryTrail.spark(player, firstInk, base.add(right.scale(.05)).add(up.scale(.05)));
                GalleryTrail.spark(player, secondInk, base.subtract(right.scale(.05)).add(up.scale(.05)));
                GalleryTrail.spark(player, secondInk, base.add(right.scale(.05)).subtract(up.scale(.05)));
                GalleryTrail.spark(player, stitch.lane() == Direction.WEST ? ParticleTypes.GLOW : ParticleTypes.WAX_ON, base);
            }
            if (i == played) GalleryTrail.spark(player, ParticleTypes.ENCHANTED_HIT, base.add(up.scale(.13)));
            if (i == next) GalleryTrail.spark(player, ParticleTypes.END_ROD, column.add(up.scale(-.20)));
            previous = base;
        }
    }
}
