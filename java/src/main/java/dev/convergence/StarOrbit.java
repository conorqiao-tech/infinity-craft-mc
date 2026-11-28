package dev.convergence;

import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.phys.Vec3;

final class StarOrbit {
    private enum Phase { READY, OUTBOUND, RETURN, CLOSED }
    private record Flight(UUID frame, Skyprint print, Phase phase) {}
    // The session follows the reader. A flight never holds a reference to its player or world.
    private static final Map<ServerPlayer, Flight> flights = new WeakHashMap<>();

    private StarOrbit() {}

    static void read(ServerPlayer player, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(player)) return;
        int home = SkyDial.home(print);
        int satellite = (home + print.voice() + 1) % 8;
        int angle = Math.floorMod(frame.getRotation(), 8);
        var flight = flights.get(player);
        var phase = Phase.READY;
        if (flight != null && flight.frame().equals(frame.getUUID())) {
            if (flight.print().equals(print)) phase = flight.phase();
            else flights.remove(player);
        }
        int goal = phase == Phase.OUTBOUND ? satellite : home;
        String message;
        if (angle != goal) {
            int turns = Math.floorMod(goal - angle, 8);
            message = (phase == Phase.OUTBOUND ? "Satellite" : "Home") + " in " + turns
                + (turns == 1 ? " clockwise turn" : " clockwise turns");
        } else if (phase == Phase.READY) {
            phase = Phase.OUTBOUND;
            flights.put(player, new Flight(frame.getUUID(), print, phase));
            message = "Launched • Satellite at notch " + satellite + " • Turn clockwise " + (print.voice() + 1);
        } else {
            boolean atSatellite = phase == Phase.OUTBOUND;
            phase = atSatellite ? Phase.RETURN : Phase.CLOSED;
            if (atSatellite) flights.put(player, new Flight(frame.getUUID(), print, phase));
            else flights.remove(player);
            var pitch = atSatellite ? print.pitch() : print.chart();
            InfinityChimes.stopPlayback(player);
            EncoreDuet.leave(player);
            CircuitConductor.soundVoice(player, print.voice(), pitch);
            message = (atSatellite ? "Satellite • " : "Orbit closed • ") + pitch.label + " "
                + CircuitConductor.VOICES.get(print.voice()) + (atSatellite ? " • Return to notch " + home : "");
        }
        draw(player, frame, print, phase, angle, home, satellite);
        ConcertStage.overlay(player, "Star Orbit • " + message);
    }

    private static void draw(ServerPlayer player, ItemFrame frame, Skyprint print, Phase phase, int angle, int home, int satellite) {
        var center = GalleryTrail.framePoint(frame);
        var right = StarPrint.frameRight(player, frame);
        var ink = new DustParticleOptions(print.chart().ink, .72f);
        for (int i = 0; i < 8; i++)
            GalleryTrail.spark(player, ink, center.add(SkyDial.ray(right, i).scale(.46)));
        // Trace the arc already sounded. The completed loop has all eight sections.
        int arc = phase == Phase.CLOSED ? 8 : phase == Phase.RETURN ? print.voice() + 1 : 0;
        for (int i = 0; i < arc * 4; i++)
            GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, center.add(SkyDial.ray(right, home + i / 4.0).scale(.46)));
        var homePoint = center.add(SkyDial.ray(right, home).scale(.46));
        var moonPoint = center.add(SkyDial.ray(right, satellite).scale(.46));
        for (int i = 0; i < 4; i++) {
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, homePoint.add(SkyDial.ray(right, 1 + i * 2).scale(.08)));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, moonPoint.add(SkyDial.ray(right, i * 2).scale(.08)));
        }
        if (phase == Phase.CLOSED) GalleryTrail.spark(player, ParticleTypes.FIREWORK, center);
        else GalleryTrail.spark(player, ParticleTypes.GLOW, phase == Phase.OUTBOUND ? moonPoint : homePoint);
        var needle = SkyDial.ray(right, angle);
        for (int i = 0; i < 6; i++)
            GalleryTrail.spark(player, ParticleTypes.END_ROD, center.add(needle.scale(i * .073)));
    }
}
