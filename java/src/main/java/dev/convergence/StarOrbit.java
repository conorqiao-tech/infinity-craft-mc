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
    private enum Phase { READY, OUTBOUND, RETURN, CLOSED, ECHOED }
    private record Flight(UUID frame, Skyprint print, Phase phase, int petals, int firstWing, int visited, int wings, ButterflyDrift drift) {
        Flight(UUID frame, Skyprint print, Phase phase) {
            this(frame, print, phase, 0, 0, 0, 0, null);
        }
    }
    // The session follows the reader. A flight never holds a reference to its player or world.
    private static final Map<ServerPlayer, Flight> flights = new WeakHashMap<>();

    private StarOrbit() {}

    static void read(ServerPlayer player, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(player)) return;
        int home = SkyDial.home(print);
        int satellite = (home + print.voice() + 1) % 8;
        int angle = Math.floorMod(frame.getRotation(), 8);
        var phase = phaseAt(player, frame, print);
        if (phase == Phase.CLOSED || phase == Phase.ECHOED) phase = Phase.READY;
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
            flights.put(player, new Flight(frame.getUUID(), print, phase));
            var pitch = atSatellite ? print.pitch() : print.chart();
            InfinityChimes.stopPlayback(player);
            EncoreDuet.leave(player);
            CircuitConductor.soundVoice(player, print.voice(), pitch);
            message = (atSatellite ? "Satellite • " : "Orbit closed • ") + pitch.label + " "
                + CircuitConductor.VOICES.get(print.voice()) + (atSatellite ? " • Return to notch " + home : " • Try an echo shard");
        }
        draw(player, frame, print, phase, angle, home, satellite);
        ConcertStage.overlay(player, "Star Orbit • " + message);
    }

    private static Phase phaseAt(ServerPlayer player, ItemFrame frame, Skyprint print) {
        var flight = flights.get(player);
        var phase = Phase.READY;
        if (flight != null && flight.frame().equals(frame.getUUID())) {
            if (flight.print().equals(print)) phase = flight.phase();
            else flights.remove(player);
        }
        return phase;
    }

    static void echo(ServerPlayer player, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(player)) return;
        var phase = phaseAt(player, frame, print);
        if (phase != Phase.CLOSED && phase != Phase.ECHOED) {
            ConcertStage.overlay(player, "Orbit Echo • Close your orbit on this print first");
            return;
        }
        String shape = OrbitEcho.pitchShape(print);
        String guess = OrbitEcho.selection(frame);
        boolean replay = phase == Phase.ECHOED;
        boolean joined = replay || shape.equals(guess);
        OrbitEcho.draw(player, frame, print, joined);
        if (!joined) {
            String hint = guess.isEmpty() ? "Choose a marked notch" : "Try again";
            ConcertStage.overlay(player, "Orbit Echo • " + hint + " • Up: rise / Right: level / Down: fall");
            return;
        }
        if (!replay) {
            flights.put(player, new Flight(frame.getUUID(), print, Phase.ECHOED));
            GalleryTrail.spark(player, ParticleTypes.FIREWORK, GalleryTrail.framePoint(frame));
            InfinityChimes.stopPlayback(player);
            EncoreDuet.leave(player);
            CircuitConductor.soundVoice(player, print.voice(), print.pitch());
            if (print.pitch() != print.chart()) CircuitConductor.soundVoice(player, print.voice(), print.chart());
        }
        ConcertStage.overlay(player, "Orbit Echo • " + shape + " • " + print.pitch().label + " → "
            + print.chart().label + " " + CircuitConductor.VOICES.get(print.voice()) + (replay ? " • Silent redraw" : " • Try bone meal"));
    }

    static void bloom(ServerPlayer player, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(player)) return;
        if (phaseAt(player, frame, print) != Phase.ECHOED) {
            ConcertStage.overlay(player, "Echo Bloom • Solve Orbit Echo on this print first");
            return;
        }
        int root = EchoBloom.root(print);
        var flight = flights.get(player);
        int petals = flight.petals();
        int next = EchoBloom.petal(root, frame.getRotation());
        boolean opens = next != 0 && (petals & next) == 0 && (petals != 0 || next == EchoBloom.SEED);
        if (opens) {
            int firstWing = petals == EchoBloom.SEED ? next : flight.firstWing();
            petals |= next;
            flights.put(player, new Flight(frame.getUUID(), print, Phase.ECHOED, petals, firstWing, 0, 0, null));
            InfinityChimes.stopPlayback(player);
            EncoreDuet.leave(player);
            var pitch = next == EchoBloom.CLOCKWISE ? print.chart() : print.pitch();
            if (petals == EchoBloom.FULL) {
                CircuitConductor.soundVoice(player, print.voice(), print.pitch());
                if (print.pitch() != print.chart()) CircuitConductor.soundVoice(player, print.voice(), print.chart());
                GalleryTrail.spark(player, ParticleTypes.FIREWORK, GalleryTrail.framePoint(frame));
            } else {
                CircuitConductor.soundVoice(player, print.voice(), pitch);
            }
        }
        EchoBloom.draw(player, frame, print, petals);
        ConcertStage.overlay(player, "Echo Bloom • " + EchoBloom.hint(root, petals)
            + (petals == EchoBloom.FULL ? " • Try honeycomb" : ""));
    }

    static void nectar(ServerPlayer player, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(player)) return;
        if (phaseAt(player, frame, print) != Phase.ECHOED || flights.get(player).petals() != EchoBloom.FULL) {
            ConcertStage.overlay(player, "Nectar Flight • Open all three petals on this bloom first");
            return;
        }
        var flight = flights.get(player);
        int root = EchoBloom.root(print);
        int visited = flight.visited();
        boolean landed = visited < NectarFlight.STOPS
            && frame.getRotation() == NectarFlight.notch(root, flight.firstWing(), visited);
        if (landed) {
            visited++;
            flights.put(player, new Flight(frame.getUUID(), print, Phase.ECHOED, EchoBloom.FULL, flight.firstWing(), visited, 0, null));
            InfinityChimes.stopPlayback(player);
            EncoreDuet.leave(player);
            if (visited == NectarFlight.STOPS) {
                CircuitConductor.soundVoice(player, print.voice(), print.pitch());
                if (print.pitch() != print.chart()) CircuitConductor.soundVoice(player, print.voice(), print.chart());
                GalleryTrail.spark(player, ParticleTypes.FIREWORK, GalleryTrail.framePoint(frame));
            } else {
                boolean rose = EchoBloom.petal(root, frame.getRotation()) == EchoBloom.CLOCKWISE;
                CircuitConductor.soundVoice(player, print.voice(), rose ? print.chart() : print.pitch());
            }
        }
        NectarFlight.draw(player, frame, root, flight.firstWing(), visited);
        String hint = switch (visited) {
            case 0 -> "Find the wing you opened last";
            case 1 -> "Visit the wing you opened first";
            case 2 -> "Return to the gold seed";
            default -> landed ? "Pollen delivered • Try an ink sac" : "Pollen delivered • Silent redraw • Try an ink sac";
        };
        ConcertStage.overlay(player, "Nectar Flight • " + visited + "/3 • " + hint);
    }

    static void pressPollen(ServerPlayer reader, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(reader)) return;
        if (phaseAt(reader, frame, print) != Phase.ECHOED || flights.get(reader).visited() != NectarFlight.STOPS) {
            ConcertStage.overlay(reader, "Pollen Print • Deliver the nectar on this print first");
            return;
        }
        var flight = flights.get(reader);
        int root = EchoBloom.root(print);
        int wing = EchoBloom.petal(root, frame.getRotation());
        int wings = flight.wings();
        if ((wing == EchoBloom.CLOCKWISE || wing == EchoBloom.COUNTERCLOCKWISE) && (wings & wing) == 0) {
            wings |= wing;
            flights.put(reader, new Flight(flight.frame(), print, flight.phase(), flight.petals(),
                flight.firstWing(), flight.visited(), wings, null));
            InfinityChimes.stopPlayback(reader);
            EncoreDuet.leave(reader);
            CircuitConductor.soundVoice(reader, print.voice(), wing == EchoBloom.CLOCKWISE ? print.chart() : print.pitch());
        }
        PollenPrint.draw(reader, frame, wings);
        ConcertStage.overlay(reader, "Pollen Print • " + PollenPrint.hint(root, wings));
    }

    static void drift(ServerPlayer reader, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(reader)) return;
        if (phaseAt(reader, frame, print) != Phase.ECHOED ||
                flights.get(reader).wings() != (EchoBloom.CLOCKWISE | EchoBloom.COUNTERCLOCKWISE)) {
            ConcertStage.overlay(reader, "Butterfly Drift • Print both wings with ink first");
            return;
        }
        var flight = flights.get(reader);
        var drift = flight.drift();
        int notch = Math.floorMod(frame.getRotation(), 8);
        boolean launch = drift == null;
        boolean recall = !launch && !drift.returned() && notch == drift.recallNotch();
        if (launch || recall) {
            drift = new ButterflyDrift(launch ? notch : drift.bearing(), recall);
            flights.put(reader, new Flight(flight.frame(), print, flight.phase(), flight.petals(),
                flight.firstWing(), flight.visited(), flight.wings(), drift));
            InfinityChimes.stopPlayback(reader);
            EncoreDuet.leave(reader);
            CircuitConductor.soundVoice(reader, print.voice(), launch ? print.pitch() : print.chart());
        }
        drift.draw(reader, frame, launch || recall);
        String message = drift.returned() ? "Home from notch " + drift.bearing() + (drift.stamped() ? " • Postmark kept" : " • Press plain paper for a postmark")
            : "Away at notch " + drift.bearing() + " • Call home at " + drift.recallNotch();
        ConcertStage.overlay(reader, "Butterfly Drift • " + message);
    }

    static void postmark(ServerPlayer reader, ItemFrame frame, Skyprint print) {
        if (!CodaPostcard.canListen(reader)) return;
        var flight = phaseAt(reader, frame, print) == Phase.ECHOED ? flights.get(reader) : null;
        var drift = flight == null ? null : flight.drift();
        String message;
        if (drift == null || !drift.returned()) {
            message = "Recall the butterfly on this print first";
        } else if (drift.stamped()) {
            message = "Already stamped this flight";
        } else if (StarPrint.inkSheet(reader, new DriftPostmark(print, drift.bearing()).paper())) {
            flights.put(reader, new Flight(flight.frame(), print, flight.phase(), flight.petals(), flight.firstWing(),
                flight.visited(), flight.wings(), new ButterflyDrift(drift.bearing(), true, true)));
            message = "Stamped • Use your postmark in the air";
        } else {
            message = "Hold one sheet or free a slot for your spare paper";
        }
        ConcertStage.overlay(reader, "Drift Postmark • " + message);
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
