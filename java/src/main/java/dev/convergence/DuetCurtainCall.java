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
record DuetCurtainCall(List<Voice> finished, Voice pending, int rewindPlayed, Print print) {
    static final DuetCurtainCall EMPTY = new DuetCurtainCall(List.of(), null, 0, Print.LOCKED);
    static final String CHOOSE = "West: Lead calls • East: Answer calls";

    enum Print { LOCKED, READY, PRINTED }

    enum Voice {
        LEAD("Lead"), ANSWER("Answer");
        final String label;
        Voice(String label) { this.label = label; }
        Voice other() { return this == LEAD ? ANSWER : LEAD; }
        int panel(Pair pair) { return this == LEAD ? pair.lead() : pair.answer(); }

        void light(ServerPlayer player, Vec3 center, Vec3 right, boolean highlighted) {
            var mark = center.add(right.scale(this == LEAD ? -.08 : .08));
            GalleryTrail.spark(player, ParticleTypes.END_ROD, mark);
            if (this == ANSWER) GalleryTrail.spark(player, ParticleTypes.END_ROD, mark.add(0, .06, 0));
            if (highlighted) {
                GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, mark.add(right.scale(-.045)));
                GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, mark.add(right.scale(.045)));
            }
        }
    }

    record RewindNote(int stamp, Voice voice, boolean reply, int panel) {
        static RewindNote of(int beat, Voice caller, Pair pair) {
            boolean reply = beat % 2 == 1;
            var voice = reply ? caller.other() : caller;
            return new RewindNote(stampAt(beat), voice, reply, voice.panel(pair));
        }
        String label() {
            return "Stamp " + stamp + " • " + voice.label + (reply ? " reply" : " call") + " • Panel " + (panel + 1);
        }
    }

    static int stampAt(int beat) { return 1 + (beat - 1) / 2; }

    boolean started() { return pending != null || !finished.isEmpty(); }
    boolean complete() { return finished.size() == 3; }
    // Rewind visits the stored exchanges backwards, with the reply before the caller.
    private int rewindSlot(int beat) { return finished.size() - stampAt(beat); }
    private int nextRewindBeat() { return rewindPlayed % (finished.size() * 2) + 1; }

    int nextStep(Direction face) {
        if (face == Direction.UP) return rewindSlot(nextRewindBeat());
        return complete() ? 0 : finished.size();
    }

    DuetCurtainCall tap(ServerPlayer player, Direction face, CodaScorefold score, Pair pair) {
        if (face == Direction.UP) {
            int beat = nextRewindBeat();
            int step = rewindSlot(beat);
            var note = RewindNote.of(beat, finished.get(step), pair);
            score.soundPanel(player, note.panel());
            Print nextPrint = beat == 6 && print == Print.LOCKED ? Print.READY : print;
            String next = beat != 6 ? "Top for next" : "Top to replay";
            if (nextPrint == Print.READY && beat == 6) next += " • Paper on north to print";
            ConcertStage.overlay(player, "Curtain Rewind " + beat + "/6 • " + note.label() + " • " + next);
            return new DuetCurtainCall(finished, null, beat, nextPrint);
        }
        if (face == Direction.NORTH) {
            if (pending == null) {
                ConcertStage.overlay(player, complete() ? finale() : "Inversion complete • Stamp " + (3 - finished.size()) + " • " + CHOOSE);
                return this;
            }
            Voice reply = pending.other();
            score.soundPanel(player, reply.panel(pair));
            var callers = new ArrayList<>(finished);
            callers.add(pending);
            var next = new DuetCurtainCall(List.copyOf(callers), null, 0, Print.LOCKED);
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
        var next = new DuetCurtainCall(complete() ? List.of() : finished, caller, 0, Print.LOCKED);
        ConcertStage.overlay(player, "Stamp " + (3 - next.finished.size()) + " • " + caller.label + " "
            + (caller.panel(pair) + 1) + " calls • North: " + caller.other().label + " "
            + (caller.other().panel(pair) + 1) + " replies");
        return next;
    }

    private String finale() {
        String roles = finished.stream().map(voice -> voice.label).collect(Collectors.joining(" → "));
        return "Curtain Call complete • Callers: " + roles + " • Top to rewind • West/East to replay";
    }

    void drawStamp(ServerPlayer player, int step, Vec3 slot, Vec3 right) {
        boolean replied = step < finished.size();
        if (step > finished.size()) return;
        Voice caller = replied ? finished.get(step) : pending;
        if (caller == null) return;
        boolean rewindingHere = rewindPlayed > 0 && step == rewindSlot(rewindPlayed);
        caller.light(player, slot.add(0, .33, 0), right, rewindingHere && rewindPlayed % 2 == 0);
        if (replied) caller.other().light(player, slot.add(0, .15, 0), right, rewindingHere && rewindPlayed % 2 == 1);
    }
}
