package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import dev.convergence.EscapementDial.Pair;

/** The three callers chosen for a completed inversion, in performance order. */
record DuetCurtainCall(List<Voice> finished, Voice pending) {
    static final DuetCurtainCall EMPTY = new DuetCurtainCall(List.of(), null);
    static final String CHOOSE = "West: Lead calls • East: Answer calls";

    enum Voice {
        LEAD("Lead"), ANSWER("Answer");
        final String label;
        Voice(String label) { this.label = label; }
        Voice other() { return this == LEAD ? ANSWER : LEAD; }
        int panel(Pair pair) { return this == LEAD ? pair.lead() : pair.answer(); }

        void light(ServerPlayer player, Vec3 center, Vec3 right) {
            var mark = center.add(right.scale(this == LEAD ? -.08 : .08));
            GalleryTrail.spark(player, ParticleTypes.END_ROD, mark);
            if (this == ANSWER) GalleryTrail.spark(player, ParticleTypes.END_ROD, mark.add(0, .06, 0));
        }
    }

    boolean started() { return pending != null || !finished.isEmpty(); }
    boolean complete() { return finished.size() == 3; }
    int nextStep() { return complete() ? 0 : finished.size(); }

    DuetCurtainCall tap(ServerPlayer player, Direction face, CodaScorefold score, Pair pair) {
        if (face == Direction.NORTH) {
            if (pending == null) {
                ConcertStage.overlay(player, complete() ? finale() : "Inversion complete • Stamp " + (3 - finished.size()) + " • " + CHOOSE);
                return this;
            }
            Voice reply = pending.other();
            score.soundPanel(player, reply.panel(pair));
            var callers = new ArrayList<>(finished);
            callers.add(pending);
            var next = new DuetCurtainCall(List.copyOf(callers), null);
            String result = reply.label + " " + (reply.panel(pair) + 1) + " replied";
            ConcertStage.overlay(player, result + " • " + (next.complete() ? next.finale() :
                "Stamp " + (3 - callers.size()) + " • " + CHOOSE));
            return next;
        }
        if (pending != null) {
            ConcertStage.overlay(player, "Stamp " + (3 - finished.size()) + " • " + pending.label
                + " called • North: " + pending.other().label + " " + (pending.other().panel(pair) + 1) + " replies");
            return this;
        }
        Voice caller = face == Direction.WEST ? Voice.LEAD : Voice.ANSWER;
        score.soundPanel(player, caller.panel(pair));
        var next = new DuetCurtainCall(complete() ? List.of() : finished, caller);
        ConcertStage.overlay(player, "Stamp " + (3 - next.finished.size()) + " • " + caller.label + " "
            + (caller.panel(pair) + 1) + " calls • North: " + caller.other().label + " "
            + (caller.other().panel(pair) + 1) + " replies");
        return next;
    }

    private String finale() {
        String roles = finished.stream().map(voice -> voice.label).collect(Collectors.joining(" → "));
        return "Curtain Call complete • Callers: " + roles + " • West/East to replay";
    }

    void drawStamp(ServerPlayer player, int step, Vec3 slot, Vec3 right) {
        boolean replied = step < finished.size();
        if (step > finished.size()) return;
        Voice caller = replied ? finished.get(step) : pending;
        if (caller == null) return;
        caller.light(player, slot.add(0, .33, 0), right);
        if (replied) caller.other().light(player, slot.add(0, .15, 0), right);
    }
}
