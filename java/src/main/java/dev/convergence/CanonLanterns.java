package dev.convergence;

import java.util.LinkedHashSet;
import java.util.List;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/** The printed phrase enters first. Its transformed answer enters one pulse later. */
record CanonLanterns(StripCountermelody score, int pulse) {
    private static final AttachmentType<CanonLanterns> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "canon_lanterns"));
    private static final int PULSES = 4;

    static void unlock(ServerPlayer player, StripCountermelody finished) {
        player.setAttached(ACTIVE, new CanonLanterns(finished, -1));
    }

    static void clear(ServerPlayer player) {
        player.removeAttached(ACTIVE);
        LanternCompass.clear(player);
    }

    static InteractionResult tap(ServerPlayer player, BlockPos pos) {
        var round = player.getAttached(ACTIVE);
        var held = player.getMainHandItem();
        if (round == null || !round.score.desk().equals(pos) || !round.score.dimension().equals(player.level().dimension())
            || !held.getComponentsPatch().isEmpty()) return InteractionResult.PASS;
        if (held.is(Items.CLOCK)) {
            if (CodaPostcard.canListen(player)) {
                LanternCompass.clear(player);
                new CanonLanterns(round.score, 0).show(player, "");
            }
        } else if (held.is(Items.COMPASS) && round.pulse == PULSES) {
            if (CodaPostcard.canListen(player)) LanternCompass.start(player, round);
        } else {
            if (round.pulse < 0 || round.pulse >= PULSES || !(held.is(Items.LANTERN) || held.is(Items.SOUL_LANTERN)))
                return InteractionResult.PASS;
            if (CodaPostcard.canListen(player)) round.lift(player, held.is(Items.LANTERN) ? 1 : 2);
        }
        return InteractionResult.SUCCESS_SERVER;
    }

    private List<StarLoom.Chart> line(int column, boolean answer) {
        var strip = score.strip();
        if (column < 0 || column >= strip.pins().size()) return List.of();
        int pin = strip.pins().get(column);
        return strip.swatch().tones(answer ? score.opposite(pin) : pin);
    }

    List<StarLoom.Chart> notes(int beat) {
        var pitches = new LinkedHashSet<>(line(beat, false));
        pitches.addAll(line(beat - 1, true));
        return List.copyOf(pitches);
    }

    private void lift(ServerPlayer player, int choice) {
        var pitches = notes(pulse);
        if (choice != pitches.size()) {
            show(player, "Try again • ");
            return;
        }
        sound(player, pulse);
        new CanonLanterns(score, pulse + 1).show(player, "");
    }

    void sound(ServerPlayer player, int beat) {
        InfinityChimes.stopPlayback(player);
        EncoreDuet.leave(player);
        int voice = score.strip().swatch().mark().score().voice();
        for (var pitch : notes(beat)) CircuitConductor.soundVoice(player, voice, pitch);
    }

    private static String names(List<StarLoom.Chart> pitches) {
        return pitches.isEmpty() ? "rest" : String.join("+", pitches.stream().map(p -> p.label).toList());
    }

    private void show(ServerPlayer player, String prefix) {
        player.setAttached(ACTIVE, this);
        var center = Vec3.atBottomCenterOf(score.desk()).add(0, 1.53, 0);
        double yaw = Math.toRadians(player.getYRot());
        var right = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        for (int beat = 0; beat < PULSES; beat++) {
            var lamp = center.add(right.scale((beat - 1.5) * .25));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, lamp.add(0, .14, 0));
            if (beat < pulse) {
                var fire = notes(beat).size() == 1 ? ParticleTypes.FLAME : ParticleTypes.SOUL_FIRE_FLAME;
                GalleryTrail.spark(player, fire, lamp);
                var brass = new DustParticleOptions(0xf5cf88, .55f);
                for (int side : List.of(-1, 1))
                    GalleryTrail.spark(player, brass, lamp.add(right.scale(side * .075)).add(0, -.065, 0));
            } else if (beat == pulse) GalleryTrail.spark(player, ParticleTypes.END_ROD, lamp);
        }
        if (pulse == PULSES) ConcertStage.overlay(player, "Canon Lanterns complete • Compass: chart the lanterns • Clock: play again");
        else ConcertStage.overlay(player, prefix + "Pulse " + (pulse + 1) + "/4 • Print: " + names(line(pulse, false))
            + " • Echo: " + names(line(pulse - 1, true)) + " • Lantern: 1 pitch / Soul: 2");
    }
}
