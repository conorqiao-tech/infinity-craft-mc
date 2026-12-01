package dev.convergence;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.TrailParticleOption;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import static dev.convergence.BannerConcertGameTests.choose;
import static dev.convergence.BannerConcertGameTests.pitches;
import static dev.convergence.EchoChallengeGameTests.overlays;
import static dev.convergence.StarLoom.Chart.*;

public class GalleryTrailGameTests {
    static ItemFrame exhibit(ServerPlayer author, BlockPos pos, StarLoom.Chart... notes) {
        InfinityJourney.open(author, InfinityJourney.Page.MIRROR_COMPOSER);
        while (!MirrorComposer.score(author).isEmpty()) choose(author, "Undo last note");
        for (var note : notes) choose(author, "Add " + note.label);
        author.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
        choose(author, "Star Prints");
        choose(author, "Print my draft");
        author.closeContainer();
        var frame = new ItemFrame(author.level(), pos, Direction.NORTH);
        frame.setItem(author.getMainHandItem().copy());
        if (!author.level().addFreshEntity(frame)) throw new AssertionError("Exhibit could not be placed");
        return frame;
    }

    static void visit(ServerPlayer p, ItemFrame frame, boolean crouch) {
        p.setPos(frame.position().add(0, -1, -1.3));
        p.connection.handleInteract(new ServerboundInteractPacket(frame.getId(), InteractionHand.MAIN_HAND, Vec3.ZERO, crouch));
    }

    static List<Vec3> particles(List<Packet<?>> packets, ParticleType<?> type) {
        return packets.stream().filter(ClientboundLevelParticlesPacket.class::isInstance).map(ClientboundLevelParticlesPacket.class::cast)
            .filter(pkt -> pkt.particle().getType() == type).map(pkt -> new Vec3(pkt.x(), pkt.y(), pkt.z())).toList();
    }

    private static void touchAt(ServerPlayer reader, ItemFrame frame, int notch, ItemStack held) {
        reader.setItemInHand(InteractionHand.MAIN_HAND, held);
        frame.setRotation(notch);
        visit(reader, frame, false);
    }

    // Ember Peaks in the first column with a Half Moon harp solo.
    private static void preparePostmarkFlight(ServerPlayer reader, ItemFrame frame) {
        for (int notch : List.of(6,0,6)) touchAt(reader, frame, notch, new ItemStack(Items.CLOCK));
        touchAt(reader, frame, 0, new ItemStack(Items.ECHO_SHARD));
        for (int notch : List.of(0,3,5)) touchAt(reader, frame, notch, new ItemStack(Items.BONE_MEAL));
        for (int notch : List.of(5,3,0)) touchAt(reader, frame, notch, new ItemStack(Items.HONEYCOMB));
        for (int notch : List.of(3,5)) touchAt(reader, frame, notch, new ItemStack(Items.INK_SAC));
    }

    private static void tapTrailBlock(ServerPlayer player, BlockPos pos, Direction face) {
        player.setPos(Vec3.atCenterOf(pos).add(0, 1.4, 0));
        var hit = new BlockHitResult(Vec3.atCenterOf(pos).add(new Vec3(face.getStepX(), face.getStepY(), face.getStepZ()).scale(.5)), face, pos, false);
        player.gameMode.useItemOn(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
    }

    @GameTest public void lanternCompassFollowsRelativeTurnsAtTheCompletedDesk(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Chart")) {
            var p = gallery.players.get(1);
            var guest = gallery.players.get(2);
            var level = p.level();
            var desk = p.blockPosition().above(2);
            var compass = new ItemStack(Items.COMPASS);
            for (boolean unison : List.of(false, true)) {
                level.setBlockAndUpdate(desk, Blocks.NOTE_BLOCK.defaultBlockState());
                for (var side : Direction.Plane.HORIZONTAL) level.setBlockAndUpdate(desk.relative(side), Blocks.STONE.defaultBlockState());
                var score = new Skyprint(EMBER_PEAKS, 0, 1, unison ? EMBER_PEAKS : HALF_MOON);
                var sheet = new ReelStrip(new WovenSwatch(new DriftPostmark(score, 1), false), List.of(1,5,7)).paper();
                p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
                tapTrailBlock(p, desk, Direction.UP);
                for (var item : List.of(Items.INK_SAC, Items.FEATHER, Items.GLOW_INK_SAC, Items.CLOCK,
                    Items.LANTERN, Items.LANTERN, unison ? Items.LANTERN : Items.SOUL_LANTERN, unison ? Items.LANTERN : Items.SOUL_LANTERN)) {
                    p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(item));
                    tapTrailBlock(p, desk, Direction.UP);
                }
                p.setItemInHand(InteractionHand.MAIN_HAND, compass);
                tapTrailBlock(p, desk, Direction.UP);
                c.assertTrue(overlays(gallery.drain(1)).stream().anyMatch(x -> x.contains("Facing north")), "The solved desk starts the course at world north");
                var west = desk.west();
                guest.setItemInHand(InteractionHand.MAIN_HAND, compass.copy());
                tapTrailBlock(guest, west, Direction.UP);
                p.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.COMPASS, 1, "Personal compass"));
                tapTrailBlock(p, west, Direction.UP);
                p.setItemInHand(InteractionHand.MAIN_HAND, compass);
                tapTrailBlock(p, west, Direction.NORTH);
                level.setBlockAndUpdate(west, Blocks.COBBLESTONE.defaultBlockState());
                tapTrailBlock(p, west, Direction.UP);
                level.setBlockAndUpdate(west, Blocks.STONE.defaultBlockState());
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(1)).isEmpty() && SealCipherGameTests.notes(gallery.drain(2)).isEmpty(),
                    "Other players, modified compasses, side faces and lookalike pads cannot move the needle");
                var directions = List.of(Direction.WEST, Direction.SOUTH, unison ? Direction.EAST : Direction.WEST, Direction.NORTH);
                for (int beat = 0; beat < 4; beat++) {
                    var correct = directions.get(beat);
                    tapTrailBlock(p, desk.relative(correct.getOpposite()), Direction.UP);
                    var miss = gallery.drain(1);
                    String label = "Try again • Turn " + (beat + 1) + "/4";
                    c.assertTrue(overlays(miss).stream().anyMatch(x -> x.contains(label)) && SealCipherGameTests.notes(miss).isEmpty(),
                        "A wrong stone leaves the bearing and beat available to retry");
                    tapTrailBlock(p, desk.relative(correct), Direction.UP);
                    var packets = gallery.drain(1);
                    var notes = SealCipherGameTests.notes(packets);
                    c.assertTrue(notes.size() == ((!unison && beat >= 2) ? 2 : 1)
                        && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote((beat == 1 ? score.chart() : score.pitch()).note)
                        && particles(packets, ParticleTypes.DUST).size() == 7 * (beat + 1),
                        "A correct pad sounds the printed pulse and extends the four-turn trail");
                    if (beat == 3) c.assertTrue(overlays(packets).stream().anyMatch(x -> x.contains("Final bearing: north")), "The sample closes at north");
                    var others = gallery.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(others).isEmpty() && particles(others, ParticleTypes.DUST).isEmpty(), "The route is private");
                }
                tapTrailBlock(p, west, Direction.UP);
                c.assertTrue(overlays(gallery.drain(1)).isEmpty(), "Pads are free after the fourth turn");
                var scope = new ItemStack(Items.SPYGLASS);
                var brush = new ItemStack(Items.BRUSH);
                var marker = desk.west(2);
                level.setBlockAndUpdate(marker, Blocks.STONE.defaultBlockState());
                level.setBlockAndUpdate(desk.east(2), Blocks.STONE.defaultBlockState());
                p.setItemInHand(InteractionHand.MAIN_HAND, scope);
                for (int step = 0; step < 4; step++) {
                    tapTrailBlock(p, desk, Direction.UP);
                    var sight = gallery.drain(1);
                    String clue = "One block " + directions.get(step).getName();
                    c.assertTrue(overlays(sight).stream().anyMatch(x -> x.contains(clue))
                        && SealCipherGameTests.notes(sight).size() == ((!unison && step >= 2) ? 2 : 1)
                        && particles(sight, ParticleTypes.DUST).size() == (step == 3 ? 0 : 4 * (step + 1)),
                        "The spyglass plays one pulse per step and folds on the fourth clue");
                }
                guest.setItemInHand(InteractionHand.MAIN_HAND, brush.copy());
                tapTrailBlock(guest, marker, Direction.UP);
                var guestView = gallery.drain(2);
                c.assertTrue(overlays(guestView).isEmpty() && particles(guestView, ParticleTypes.DUST).isEmpty()
                    && SealCipherGameTests.notes(guestView).isEmpty(), "A bystander cannot claim another survey");
                p.setItemInHand(InteractionHand.MAIN_HAND, brush);
                tapTrailBlock(p, desk.east(2), Direction.UP);
                var miss = gallery.drain(1);
                c.assertTrue(overlays(miss).stream().anyMatch(x -> x.contains("Try another marker"))
                    && SealCipherGameTests.notes(miss).isEmpty(), "Misses leave the folded chart available");
                tapTrailBlock(p, unison ? desk : marker, Direction.UP);
                var seal = gallery.drain(1);
                c.assertTrue(overlays(seal).stream().anyMatch(x -> x.contains("Waypoint sealed"))
                    && particles(seal, ParticleTypes.WAX_ON).size() == 12 && particles(seal, ParticleTypes.DUST).size() == 16
                    && SealCipherGameTests.notes(seal).isEmpty() && brush.getDamageValue() == 0,
                    "Mixed steps resolve two west and unison returns to the desk, with a silent private seal");
                var dust = new ItemStack(Items.GLOWSTONE_DUST, 3);
                var path = new java.util.ArrayList<BlockPos>();
                path.add(desk);
                for (var side : directions) {
                    var point = path.getLast().relative(side);
                    path.add(point);
                    if (!point.equals(desk)) level.setBlockAndUpdate(point, Blocks.STONE.defaultBlockState());
                }
                p.setItemInHand(InteractionHand.MAIN_HAND, dust);
                gallery.drain(2);
                for (int beat = 3; beat >= 0; beat--) {
                    var from = path.get(beat + 1);
                    var target = path.get(beat);
                    var wrong = List.of(from.north(), from.south(), from.east(), from.west()).stream()
                        .filter(q -> !q.equals(target) && !q.equals(desk) && Math.abs(q.getX() - desk.getX()) <= 2
                            && Math.abs(q.getZ() - desk.getZ()) <= 2).findFirst().orElseThrow();
                    level.setBlockAndUpdate(wrong, Blocks.STONE.defaultBlockState());
                    tapTrailBlock(p, wrong, Direction.UP);
                    var wrongStep = gallery.drain(1);
                    c.assertTrue(overlays(wrongStep).stream().anyMatch(x -> x.contains("Try another step"))
                        && SealCipherGameTests.notes(wrongStep).isEmpty(), "A missed return step stays quiet and holds the cursor");
                    tapTrailBlock(p, target, Direction.UP);
                    var lights = gallery.drain(1);
                    var heard = SealCipherGameTests.notes(lights);
                    c.assertTrue(heard.size() == ((!unison && beat >= 2) ? 2 : 1)
                        && heard.getFirst().getPitch() == NoteBlock.getPitchFromNote((beat == 1 ? score.chart() : score.pitch()).note)
                        && particles(lights, ParticleTypes.WAX_ON).size() == 2 * (4 - beat)
                        && particles(lights, ParticleTypes.FLAME).size() + particles(lights, ParticleTypes.SOUL_FIRE_FLAME).size() == 4 - beat,
                        "Each return footstep sounds its original beat and lights the trail behind the reader");
                    if (beat == 0) c.assertTrue(overlays(lights).stream().anyMatch(x -> x.contains("Homeward Lights complete")), "Fourth step finishes at the desk");
                }
                var otherLights = gallery.drain(2);
                c.assertTrue(SealCipherGameTests.notes(otherLights).isEmpty() && particles(otherLights, ParticleTypes.WAX_ON).isEmpty()
                    && dust.getCount() == 3 && level.getBlockState(desk).getValue(NoteBlock.NOTE) == 0,
                    "Return lights are private and spend no glowstone or note-block tuning");
                var blanks = new ItemStack(Items.PAPER, 2);
                p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
                var inventory = p.getInventory();
                while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.DIRT));
                tapTrailBlock(p, desk, Direction.UP);
                c.assertTrue(p.getMainHandItem() == blanks && blanks.getCount() == 2, "Full pockets preserve both paper and the stamp opportunity");
                int free = (inventory.getSelectedSlot() + 1) % 9;
                inventory.setItem(free, ItemStack.EMPTY);
                tapTrailBlock(p, desk, Direction.UP);
                var gift = p.getMainHandItem().copy();
                c.assertValueEqual(HearthPostcard.read(gift), new HearthPostcard(ReelStrip.read(sheet)), "A transferable card carries the earned score");
                c.assertTrue(inventory.getItem(free).is(Items.PAPER) && inventory.getItem(free).getCount() == 1
                    && ReelStrip.read(gift) == null, "Printing spends exactly one blank and uses a distinct item signature");
                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
                tapTrailBlock(p, desk, Direction.UP);
                c.assertTrue(HearthPostcard.read(p.getMainHandItem()) == null && level.getBlockState(desk).getValue(NoteBlock.NOTE) == 0,
                    "One completed walk prints one card without retuning the desk");
                guest.setItemInHand(InteractionHand.MAIN_HAND, gift);
                guest.setXRot(-80);
                gallery.drain(1);
                gallery.drain(2);
                for (int i = 0; i < 5; i++) {
                    guest.setShiftKeyDown(true);
                    guest.gameMode.useItem(guest, level, gift, InteractionHand.MAIN_HAND);
                    var silentCard = gallery.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(silentCard).isEmpty() && particles(silentCard, ParticleTypes.DUST).size() == 8
                        && particles(silentCard, ParticleTypes.END_ROD).isEmpty(), "Quiet view displays the complete card without selecting a lamp");
                    guest.setShiftKeyDown(false);
                    guest.gameMode.useItem(guest, level, gift, InteractionHand.MAIN_HAND);
                    var read = gallery.drain(2);
                    int beat = 3 - i % 4;
                    var heard = SealCipherGameTests.notes(read);
                    c.assertTrue(heard.size() == ((!unison && beat >= 2) ? 2 : 1)
                        && heard.getFirst().getPitch() == NoteBlock.getPitchFromNote((beat == 1 ? score.chart() : score.pitch()).note)
                        && particles(read, ParticleTypes.END_ROD).size() == 1, "Gifted score plays the four homeward lamps and wraps");
                }
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(1)).isEmpty(), "Card playback belongs to its reader");
                for (int pane = 0; pane < 4; pane++) {
                    boolean twin = !unison && pane < 2;
                    tapTrailBlock(guest, desk, twin ? Direction.UP : Direction.NORTH);
                    var wrongPane = gallery.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(wrongPane).isEmpty() && overlays(wrongPane).stream().anyMatch(x -> x.contains("Try this pane again")),
                        "Choosing the wrong glass holds the current pane silently");
                    tapTrailBlock(guest, desk, twin ? Direction.EAST : Direction.UP);
                    var match = gallery.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(match).size() == (twin ? 2 : 1)
                        && particles(match, ParticleTypes.DUST).size() == 16
                        && particles(match, ParticleTypes.END_ROD).size() == (pane == 3 ? 1 : 0),
                        "Each match fits one scored pane and the fourth lights the center");
                }
                var tiles = List.of(desk.north().west(), desk.north().east(), desk.south().west(), desk.south().east());
                for (var tile : tiles) level.setBlockAndUpdate(tile, Blocks.STONE.defaultBlockState());
                var gold = new ItemStack(Items.GOLD_NUGGET);
                guest.setItemInHand(InteractionHand.MAIN_HAND, gold);
                for (boolean dusk : List.of(false, true)) {
                    guest.setShiftKeyDown(dusk);
                    tapTrailBlock(guest, desk, Direction.UP);
                    guest.setShiftKeyDown(false);
                    var start = gallery.drain(2);
                    c.assertTrue(overlays(start).stream().anyMatch(x -> x.contains(dusk ? "Dusk" : "Dawn"))
                        && SealCipherGameTests.notes(start).isEmpty(), "Desk selects the reflection silently");
                    var reflected = dusk ? List.of(2,3,0,1) : List.of(1,0,3,2);
                    var firstTile = tiles.get(reflected.getFirst());
                    guest.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.GOLD_NUGGET, 1, "Keepsake"));
                    tapTrailBlock(guest, firstTile, Direction.UP);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, gold);
                    tapTrailBlock(guest, firstTile, Direction.NORTH);
                    level.setBlockAndUpdate(firstTile, Blocks.COBBLESTONE.defaultBlockState());
                    tapTrailBlock(guest, firstTile, Direction.UP);
                    level.setBlockAndUpdate(firstTile, Blocks.STONE.defaultBlockState());
                    p.setItemInHand(InteractionHand.MAIN_HAND, gold.copy());
                    tapTrailBlock(p, firstTile, Direction.UP);
                    c.assertTrue(SealCipherGameTests.notes(gallery.drain(2)).isEmpty() && SealCipherGameTests.notes(gallery.drain(1)).isEmpty(),
                        "Named gold, side taps, lookalike stone and bystanders cannot claim a pane");
                    for (int i = 0; i < 4; i++) {
                        tapTrailBlock(guest, tiles.get(reflected.get((i + 1) % 4)), Direction.UP);
                        var wrongTile = gallery.drain(2);
                        c.assertTrue(SealCipherGameTests.notes(wrongTile).isEmpty() && overlays(wrongTile).stream().anyMatch(x -> x.contains("Try again")),
                            "Wrong reflected tile preserves the pane");
                        var tile = tiles.get(reflected.get(i));
                        tapTrailBlock(guest, tile, Direction.UP);
                        var projected = gallery.drain(2);
                        var notes = SealCipherGameTests.notes(projected);
                        c.assertTrue(notes.size() == (!unison && i < 2 ? 2 : 1)
                            && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote((i==2 ? score.chart() : score.pitch()).note)
                            && particles(projected, ParticleTypes.DUST).size() == (i+1)*4
                            && particles(projected, ParticleTypes.END_ROD).size() == (i==3 ? 1 : 0),
                            "Reflected panes light in order and play the original score");
                    }
                    tapTrailBlock(guest, tiles.get(0), Direction.UP);
                    c.assertTrue(SealCipherGameTests.notes(gallery.drain(2)).isEmpty() && gold.getCount()==1,
                        "Finished mosaic redraws silently without spending gold");
                    var copper = new ItemStack(Items.COPPER_INGOT);
                    var paneOrder = List.of(2,0,0,3);
                    var phrasePitches = new ArrayList<List<Float>>();
                    guest.setItemInHand(InteractionHand.MAIN_HAND, copper);
                    tapTrailBlock(guest, desk, Direction.UP);
                    c.assertTrue(overlays(gallery.drain(2)).stream().anyMatch(x -> x.contains("0/4 beats")), "Each cast has its own empty melody");
                    for (int i = 0; i < 4; i++) {
                        int pane = paneOrder.get(i);
                        var tile = tiles.get(reflected.get(pane));
                        tapTrailBlock(guest, tile, Direction.NORTH);
                        guest.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.COPPER_INGOT, 1, "Token"));
                        tapTrailBlock(guest, tile, Direction.UP);
                        guest.setItemInHand(InteractionHand.MAIN_HAND, copper);
                        c.assertTrue(SealCipherGameTests.notes(gallery.drain(2)).isEmpty(), "Only the stone top and plain copper record a beat");
                        tapTrailBlock(guest, tile, Direction.UP);
                        var stroke = gallery.drain(2);
                        var notes = SealCipherGameTests.notes(stroke);
                        phrasePitches.add(notes.stream().map(note -> note.getPitch()).toList());
                        c.assertTrue(notes.size() == (!unison && pane < 2 ? 2 : 1)
                            && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote((pane==2 ? score.chart() : score.pitch()).note)
                            && particles(stroke, ParticleTypes.DUST).size() == 7*i
                            && particles(stroke, ParticleTypes.END_ROD).size() == 1, "The recorded order includes repeats and matches the floor reflection");
                    }
                    tapTrailBlock(guest, tiles.get(0), Direction.UP);
                    c.assertTrue(SealCipherGameTests.notes(gallery.drain(2)).isEmpty(), "A fifth tile cannot overwrite the score");
                    for (int i=0;i<5;i++) {
                        tapTrailBlock(guest, desk, Direction.UP);
                        int pane=paneOrder.get(i%4);
                        var playback=SealCipherGameTests.notes(gallery.drain(2));
                        c.assertTrue(playback.size()==(!unison && pane<2 ? 2 : 1)
                            && playback.getFirst().getPitch()==NoteBlock.getPitchFromNote((pane==2 ? score.chart() : score.pitch()).note),
                            "The copper desk replays the composed phrase and wraps");
                    }
                    var phraseTiles = paneOrder.stream().map(pane -> tiles.get(reflected.get(pane))).toList();
                    playPendulumCoda(c, gallery, desk, phraseTiles, phrasePitches);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, copper);
                    guest.setShiftKeyDown(true);
                    tapTrailBlock(guest,desk,Direction.UP);
                    guest.setShiftKeyDown(false);
                    var cleared=gallery.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(cleared).isEmpty() && overlays(cleared).stream().anyMatch(x->x.contains("cleared"))
                        && copper.getCount()==1 && level.getBlockState(desk).getValue(NoteBlock.NOTE)==0, "Clearing spends no copper and preserves tuning");
                    tapTrailBlock(guest,tiles.get(0),Direction.UP);
                    c.assertTrue(overlays(gallery.drain(2)).stream().anyMatch(x->x.contains("Beat 1/4")), "Clearing makes room for a fresh first beat");
                    var iron = new ItemStack(Items.IRON_NUGGET);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, iron);
                    tapTrailBlock(guest, phraseTiles.get(1), Direction.UP);
                    c.assertTrue(overlays(gallery.drain(2)).isEmpty(), "Clearing the copper phrase retires the iron coda");
                    guest.setItemInHand(InteractionHand.MAIN_HAND, copper);
                    for (int i = 1; i < 4; i++) tapTrailBlock(guest, phraseTiles.get(i), Direction.UP);
                    gallery.drain(2);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, iron);
                    tapTrailBlock(guest, phraseTiles.get(1), Direction.UP);
                    c.assertTrue(overlays(gallery.drain(2)).isEmpty(), "A rebuilt phrase waits for a new iron desk start");
                    tapTrailBlock(guest, desk, Direction.UP);
                    gallery.drain(2);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, gold);
                    tapTrailBlock(guest, desk, Direction.UP);
                    gallery.drain(2);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, iron);
                    tapTrailBlock(guest, phraseTiles.get(0), Direction.UP);
                    c.assertTrue(overlays(gallery.drain(2)).isEmpty(), "A gold recast retires the old pendulum");
                    guest.setItemInHand(InteractionHand.MAIN_HAND, gold);
                }
                guest.setItemInHand(InteractionHand.MAIN_HAND, gift);
                tapTrailBlock(guest, desk, unison ? Direction.UP : Direction.WEST);
                var replay = gallery.drain(2);
                c.assertTrue(overlays(replay).stream().anyMatch(x -> x.contains("1/4 panes"))
                    && level.getBlockState(desk).getValue(NoteBlock.NOTE) == 0 && gift.getCount() == 1,
                    "A new window starts with the original card and tuning");
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(1)).isEmpty(), "Only the glassworker hears a fitted pane");
                p.setItemInHand(InteractionHand.MAIN_HAND, scope);
                tapTrailBlock(p, desk, Direction.UP);
                c.assertTrue(overlays(gallery.drain(1)).stream().anyMatch(x -> x.contains("Step 1/4")), "A sealed route can be surveyed again");
                p.setItemInHand(InteractionHand.MAIN_HAND, compass);
                tapTrailBlock(p, desk, Direction.UP);
                tapTrailBlock(p, west, Direction.UP);
                p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                tapTrailBlock(p, desk, Direction.UP);
                gallery.drain(1);
                p.setItemInHand(InteractionHand.MAIN_HAND, compass);
                tapTrailBlock(p, desk.south(), Direction.UP);
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(1)).isEmpty() && compass.getCount() == 1
                    && level.getBlockState(desk).getValue(NoteBlock.NOTE) == 0, "Restarting the canon retires the route without charging the compass or retuning the desk");
            }
        }
        c.succeed();
    }


    private static void playPendulumCoda(GameTestHelper c, EncoreDuetGameTests.Gallery gallery, BlockPos desk,
                                         List<BlockPos> phrase, List<List<Float>> pitches) {
        var player = gallery.players.get(2);
        var other = gallery.players.get(1);
        var iron = new ItemStack(Items.IRON_NUGGET);
        var copper = new ItemStack(Items.COPPER_INGOT);
        player.setItemInHand(InteractionHand.MAIN_HAND, iron);
        tapTrailBlock(player, phrase.getFirst(), Direction.UP);
        c.assertTrue(overlays(gallery.drain(2)).isEmpty(), "A recorded phrase waits for the iron desk start");
        tapTrailBlock(player, desk, Direction.UP);
        var start = gallery.drain(2);
        c.assertTrue(SealCipherGameTests.notes(start).isEmpty() && overlays(start).stream().anyMatch(x -> x.contains("Swing 1/7")),
            "Starting cues the outward swing silently");
        tapTrailBlock(player, phrase.getFirst(), Direction.UP);
        gallery.drain(2);
        tapTrailBlock(player, desk, Direction.UP);
        var restart = gallery.drain(2);
        c.assertTrue(SealCipherGameTests.notes(restart).isEmpty() && overlays(restart).stream().anyMatch(x -> x.contains("Swing 1/7")),
            "Restarting a partial coda returns to swing one");

        var target = phrase.getFirst();
        tapTrailBlock(player, target, Direction.WEST);
        player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.IRON_NUGGET, 1, "Token"));
        tapTrailBlock(player, target, Direction.UP);
        player.setItemInHand(InteractionHand.MAIN_HAND, iron);
        player.level().setBlockAndUpdate(target, Blocks.COBBLESTONE.defaultBlockState());
        tapTrailBlock(player, target, Direction.UP);
        player.level().setBlockAndUpdate(target, Blocks.STONE.defaultBlockState());
        other.setItemInHand(InteractionHand.MAIN_HAND, iron.copy());
        tapTrailBlock(other, target, Direction.UP);
        c.assertTrue(overlays(gallery.drain(2)).isEmpty() && overlays(gallery.drain(1)).isEmpty(),
            "Side faces, named iron, lookalike tiles and bystanders cannot advance the coda");

        var beats = List.of(0, 1, 2, 3, 2, 1, 0);
        var bob = new ArrayList<Vec3>();
        for (int swing = 0; swing < beats.size(); swing++) {
            int beat = beats.get(swing);
            var expected = phrase.get(beat);
            var wrong = expected.equals(phrase.getFirst()) ? phrase.getLast() : phrase.getFirst();
            tapTrailBlock(player, wrong, Direction.UP);
            var miss = gallery.drain(2);
            String cue = "Swing " + (swing + 1) + "/7";
            c.assertTrue(SealCipherGameTests.notes(miss).isEmpty() && overlays(miss).stream().anyMatch(x -> x.contains(cue) && x.contains("Try again")),
                "A miss preserves the exact step even when the other tile has the same pitch");
            if (swing == 1) {
                player.setItemInHand(InteractionHand.MAIN_HAND, copper);
                tapTrailBlock(player, desk, Direction.UP);
                c.assertTrue(overlays(gallery.drain(2)).stream().anyMatch(x -> x.contains("Mosaic Melody")), "Copper playback stays available mid-coda");
                player.setItemInHand(InteractionHand.MAIN_HAND, iron);
            }
            tapTrailBlock(player, expected, Direction.UP);
            var hit = gallery.drain(2);
            c.assertValueEqual(SealCipherGameTests.notes(hit).stream().map(note -> note.getPitch()).toList(), pitches.get(beat),
                "The selected tile sounds its original pulse in pendulum order");
            var sparks = particles(hit, ParticleTypes.END_ROD);
            c.assertTrue(sparks.size() == 1 && particles(hit, ParticleTypes.WAX_ON).size() == (swing == 6 ? 8 : 0),
                "One bob rides the swing and the last beat lights its ring");
            bob.add(sparks.getFirst());
            if (swing == 3) c.assertTrue(overlays(hit).stream().anyMatch(x -> x.contains("Turn back")), "The fourth beat marks the turnaround");
        }
        c.assertTrue(bob.get(0).x < bob.get(1).x && bob.get(1).x < bob.get(2).x && bob.get(2).x < bob.get(3).x
            && bob.get(0).equals(bob.get(6)) && bob.get(1).equals(bob.get(5)) && bob.get(2).equals(bob.get(4)),
            "The pendulum crosses four distinct positions and retraces them");
        var bystander = gallery.drain(1);
        c.assertTrue(SealCipherGameTests.notes(bystander).isEmpty() && particles(bystander, ParticleTypes.END_ROD).isEmpty(),
            "Pendulum sound and light reach only the performer");
        tapTrailBlock(player, target, Direction.UP);
        var done = gallery.drain(2);
        c.assertTrue(SealCipherGameTests.notes(done).isEmpty() && overlays(done).stream().anyMatch(x -> x.contains("Pendulum Coda complete")),
            "A finished coda redraws silently until the desk restarts it");
        tapTrailBlock(player, desk, Direction.UP);
        tapTrailBlock(player, target, Direction.UP);
        gallery.drain(2);
        c.assertTrue(iron.getCount() == 1 && player.level().getBlockState(desk).getValue(NoteBlock.NOTE) == 0,
            "Playing and restarting preserve the nugget and desk tuning");
    }

    @GameTest public void canonLanternsCombineThePrintedPhraseAndItsDelayedAnswer(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Canon")) {
            var player = gallery.players.get(1);
            var other = gallery.players.get(2);
            var level = player.level();
            var desk = player.blockPosition().above(2);
            var second = desk.south(2);
            for (boolean unison : List.of(false, true)) {
                for (var pos : List.of(desk, second)) level.setBlockAndUpdate(pos, Blocks.NOTE_BLOCK.defaultBlockState());
                var score = new Skyprint(EMBER_PEAKS, 0, 1, unison ? EMBER_PEAKS : HALF_MOON);
                var swatch = new WovenSwatch(new DriftPostmark(score, 1), false);
                var sheet = new ReelStrip(swatch, List.of(1,5,7)).paper();
                player.setItemInHand(InteractionHand.MAIN_HAND, sheet);
                tapTrailBlock(player, desk, Direction.UP);
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                tapTrailBlock(player, desk, Direction.UP);
                for (var answer : List.of(Items.INK_SAC, Items.FEATHER, Items.GLOW_INK_SAC)) {
                    player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(answer));
                    tapTrailBlock(player, desk, Direction.UP);
                }
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                other.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                tapTrailBlock(other, desk, Direction.UP);
                tapTrailBlock(player, second, Direction.UP);
                tapTrailBlock(player, desk, Direction.NORTH);
                player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.CLOCK, 1, "Town clock"));
                tapTrailBlock(player, desk, Direction.UP);
                c.assertTrue(level.getBlockState(desk).getValue(NoteBlock.NOTE) == 4
                    && level.getBlockState(second).getValue(NoteBlock.NOTE) == 1, "Only a completed personal score accepts a plain clock on its desk top");
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                gallery.drain(1);
                tapTrailBlock(player, desk, Direction.UP);
                var opened = gallery.drain(1);
                c.assertTrue(SealCipherGameTests.notes(opened).isEmpty() && particles(opened, ParticleTypes.WAX_ON).size() == 4
                    && overlays(opened).stream().anyMatch(x -> x.contains("Echo: rest")), "Clock opens silently with four hangers and a resting echo");
                gallery.drain(2);
                for (int beat = 0; beat < 4; beat++) {
                    boolean pair = !unison && beat >= 2;
                    var wrong = pair ? Items.LANTERN : Items.SOUL_LANTERN;
                    player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(wrong));
                    tapTrailBlock(player, desk, Direction.UP);
                    var miss = gallery.drain(1);
                    String retry = "Try again • Pulse " + (beat + 1) + "/4";
                    c.assertTrue(SealCipherGameTests.notes(miss).isEmpty() && overlays(miss).stream().anyMatch(x -> x.contains(retry)),
                        "Misses preserve the pulse without playing it");
                    var right = new ItemStack(pair ? Items.SOUL_LANTERN : Items.LANTERN, 2);
                    player.setItemInHand(InteractionHand.MAIN_HAND, right);
                    tapTrailBlock(player, desk, Direction.UP);
                    var packets = gallery.drain(1);
                    var notes = SealCipherGameTests.notes(packets);
                    var expected = beat == 1 ? score.chart() : score.pitch();
                    c.assertTrue(notes.size() == (pair ? 2 : 1) && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote(expected.note)
                        && (!pair || notes.get(1).getPitch() == NoteBlock.getPitchFromNote(score.chart().note)),
                        "Print plays before its delayed answer, and shared notes sound once");
                    int doubleLamps = unison ? 0 : Math.max(0, beat - 1);
                    c.assertTrue(particles(packets, ParticleTypes.SOUL_FIRE_FLAME).size() == doubleLamps
                        && particles(packets, ParticleTypes.FLAME).size() == beat + 1 - doubleLamps
                        && right.getCount() == 2 && level.getBlockState(desk).getValue(NoteBlock.NOTE) == 4,
                        "Lamps record each answer without changing the desk or stack");
                    var bystander = gallery.drain(2);
                    c.assertTrue(particles(bystander, ParticleTypes.FLAME).isEmpty() && particles(bystander, ParticleTypes.SOUL_FIRE_FLAME).isEmpty()
                        && SealCipherGameTests.notes(bystander).isEmpty(), "Other players do not see or hear the lantern performance");
                }
                tapTrailBlock(player, desk, Direction.UP);
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                tapTrailBlock(player, desk, Direction.UP);
                c.assertTrue(overlays(gallery.drain(1)).stream().anyMatch(x -> x.contains("Pulse 1/4")), "Clock replays from the opening");
                player.setItemInHand(InteractionHand.MAIN_HAND, sheet);
                tapTrailBlock(player, second, Direction.UP);
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                tapTrailBlock(player, desk, Direction.UP);
                c.assertTrue(level.getBlockState(desk).getValue(NoteBlock.NOTE) == 6, "Finishing frees the lanterns; starting a new strip frees the old clock");
            }
        }
        c.succeed();
    }


    @GameTest public void stripCountermelodySwapsSinglesAndKeepsTheFlower(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Counter")) {
            var player = gallery.players.get(1);
            var guest = gallery.players.get(2);
            var level = player.level();
            var desk = player.blockPosition().above(2);
            var other = desk.south(2);
            var note = Blocks.NOTE_BLOCK.defaultBlockState();
            for (boolean unison : List.of(false, true)) {
                level.setBlockAndUpdate(desk, note);
                level.setBlockAndUpdate(other, note);
                var mark = new DriftPostmark(new Skyprint(EMBER_PEAKS, 0, 1, unison ? EMBER_PEAKS : HALF_MOON), 1);
                var swatch = new WovenSwatch(mark, unison);
                var sheet = new ReelStrip(swatch, List.of(mark.bearing(), mark.recall(), swatch.flowerNotch())).paper();
                player.setItemInHand(InteractionHand.MAIN_HAND, sheet);
                tapTrailBlock(player, desk, Direction.UP);
                var start = gallery.drain(1);
                c.assertTrue(particles(start, ParticleTypes.DUST).size() == 4 && SealCipherGameTests.notes(start).isEmpty()
                    && overlays(start).stream().anyMatch(x -> x.contains("Beat 1/3")), "Silent opening shows four source holes");
                guest.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.INK_SAC));
                tapTrailBlock(guest, desk, Direction.UP);
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.INK_SAC));
                tapTrailBlock(player, other, Direction.UP);
                tapTrailBlock(player, desk, Direction.NORTH);
                player.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.INK_SAC, 1, "Signed ink"));
                tapTrailBlock(player, desk, Direction.UP);
                c.assertTrue(level.getBlockState(desk).getValue(NoteBlock.NOTE) == 3
                    && level.getBlockState(other).getValue(NoteBlock.NOTE) == 1,
                    "Other players, blocks, faces and modified items still tune the note block");
                gallery.drain(1);
                gallery.drain(2);
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.FEATHER));
                tapTrailBlock(player, desk, Direction.UP);
                var miss = gallery.drain(1);
                c.assertTrue(SealCipherGameTests.notes(miss).isEmpty() && overlays(miss).stream().anyMatch(x -> x.contains("Try again • Beat 1/3")),
                    "A wrong answer is silent and preserves the beat");
                var answers = List.of(Items.INK_SAC, Items.FEATHER, Items.GLOW_INK_SAC);
                for (int i = 0; i < 3; i++) {
                    var held = new ItemStack(answers.get(i), 2);
                    player.setItemInHand(InteractionHand.MAIN_HAND, held);
                    tapTrailBlock(player, desk, Direction.UP);
                    var packets = gallery.drain(1);
                    var notes = SealCipherGameTests.notes(packets);
                    var first = i == 0 ? mark.score().chart() : mark.score().pitch();
                    c.assertTrue(notes.size() == (i == 2 && !unison ? 2 : 1)
                        && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote(first.note)
                        && (notes.size() == 1 || notes.get(1).getPitch() == NoteBlock.getPitchFromNote(EMBER_PEAKS.note)),
                        "Singles swap and the double hole plays both voices, once on unison");
                    c.assertTrue(particles(packets, ParticleTypes.DUST).size() == List.of(5, 6, 8).get(i)
                        && held.getCount() == 2 && level.getBlockState(desk).getValue(NoteBlock.NOTE) == 3,
                        "Each answer lights the second score and preserves the item and tuning");
                    if (i == 2) c.assertTrue(overlays(packets).stream().anyMatch(x -> x.contains("Countermelody complete")),
                        "Completing the third beat closes the exercise");
                    var others = gallery.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(others).isEmpty() && particles(others, ParticleTypes.DUST).isEmpty(),
                        "Bystanders receive neither the answer nor the score");
                }
                tapTrailBlock(player, desk, Direction.UP);
                c.assertTrue(level.getBlockState(desk).getValue(NoteBlock.NOTE) == 4, "Finishing restores ordinary tuning");
            }
        }
        c.succeed();
    }


    @GameTest public void reelStripsPreserveScoreAndTravelBetweenListeners(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Strip")) {
            var frame = g.frames.getFirst();
            var twin = g.frames.get(1);
            var writer = g.players.get(1);
            var guest = g.players.get(2);
            var string = new ItemStack(Items.STRING);
            for (boolean sun : List.of(false, true)) {
                var mark = new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,sun ? EMBER_PEAKS : HALF_MOON),1);
                var swatch = new WovenSwatch(mark,sun);
                int flower = sun ? 3 : 7;
                var pins = List.of(flower,5,flower);
                frame.setItem(swatch.paper());
                twin.setItem(swatch.paper());
                touchAt(writer,frame,flower,string);
                touchAt(writer,frame,5,string);
                var blanks = new ItemStack(Items.PAPER,3);
                touchAt(writer,frame,0,blanks);
                c.assertTrue(writer.getMainHandItem()==blanks,"Two beats cannot make a strip");
                touchAt(writer,frame,flower,string);
                touchAt(writer,frame,0,string);
                touchAt(guest,frame,0,new ItemStack(Items.PAPER));
                touchAt(writer,twin,0,blanks);
                c.assertTrue(ReelStrip.read(guest.getMainHandItem())==null && writer.getMainHandItem()==blanks,"Printing belongs to the reader and the original frame");
                touchAt(writer,frame,2,CommonsEvents.named(Items.PAPER,1,"Score notes"));
                c.assertTrue(ReelStrip.read(writer.getMainHandItem())==null,"Named paper cannot press a strip");
                writer.setItemInHand(InteractionHand.MAIN_HAND,blanks);
                var inv = writer.getInventory();
                while (inv.getFreeSlot()>=0) inv.setItem(inv.getFreeSlot(),new ItemStack(Items.DIRT));
                touchAt(writer,frame,2,blanks);
                c.assertTrue(writer.getMainHandItem()==blanks && blanks.getCount()==3,"A failed print preserves the blanks");
                int free = (inv.getSelectedSlot()+1)%9;
                inv.setItem(free,ItemStack.EMPTY);
                g.drain(1);
                touchAt(writer,frame,2,blanks);
                var gift = writer.getMainHandItem().copy();
                c.assertValueEqual(ReelStrip.read(gift),new ReelStrip(swatch,pins),"Press preserves original order, repeated chords and flower");
                c.assertTrue(inv.getItem(free).getCount()==2 && WovenSwatch.read(gift)==null && DriftPostmark.read(gift)==null
                    && frame.getRotation()==2 && SealCipherGameTests.notes(g.drain(1)).isEmpty(),"Exactly one blank is pressed silently");
                touchAt(writer,frame,0,string);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("Beat 2/3")),"Printing preserves the reel cursor");
                touchAt(writer,frame,0,new ItemStack(Items.PAPER));
                c.assertTrue(ReelStrip.read(writer.getMainHandItem())==null,"Cranking cannot restore the press");
                frame.setItem(ItemStack.EMPTY);
                writer.setItemInHand(InteractionHand.MAIN_HAND,gift);
                writer.setXRot(-80);
                writer.setShiftKeyDown(false);
                writer.gameMode.useItem(writer,writer.level(),gift,InteractionHand.MAIN_HAND);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("→ 1/3")),"Writer starts on the first column");
                guest.setItemInHand(InteractionHand.MAIN_HAND,gift.copy());
                guest.setXRot(-80);
                g.drain(2);
                int[] beats = {2,1,2,0};
                boolean[] backwards = {true,true,false,false};
                for (int i=0; i<beats.length; i++) {
                    guest.setShiftKeyDown(backwards[i]);
                    guest.gameMode.useItem(guest,guest.level(),guest.getMainHandItem(),InteractionHand.MAIN_HAND);
                    int beat = beats[i];
                    var packets = g.drain(2);
                    String label = (backwards[i] ? "← " : "→ ")+(beat+1)+"/3";
                    c.assertTrue(overlays(packets).stream().anyMatch(x->x.contains(label)),"Fresh reverse, direction changes and wrap use the last heard column");
                    var sounds = SealCipherGameTests.notes(packets);
                    boolean chord = beat!=1;
                    c.assertTrue(sounds.size()==(chord && !sun ? 2 : 1)
                        && sounds.getFirst().getPitch()==NoteBlock.getPitchFromNote((chord ? mark.score().pitch() : EMBER_PEAKS).note),"Recorded chord or recall plays with unison deduplicated");
                    c.assertTrue(particles(packets,ParticleTypes.DUST).size()==5 && particles(packets,ParticleTypes.END_ROD).size()==5
                        && particles(packets,ParticleTypes.WAX_ON).size()==6,"All five punched holes, six feed holes and the moving read bar are visible");
                    var others = g.drain(1);
                    c.assertTrue(SealCipherGameTests.notes(others).isEmpty() && particles(others,ParticleTypes.DUST).isEmpty(),"Strip reading is private");
                }
                guest.setShiftKeyDown(false);
                frame.setItem(swatch.paper());
                touchAt(writer,frame,1,string);
                writer.setShiftKeyDown(true);
                visit(writer,frame,true);
                writer.setShiftKeyDown(false);
                for (int pin : pins) touchAt(writer,frame,pin,string);
                frame.setItem(new WovenSwatch(mark,!sun).paper());
                touchAt(writer,frame,0,new ItemStack(Items.PAPER));
                frame.setItem(swatch.paper());
                touchAt(writer,frame,0,new ItemStack(Items.PAPER));
                c.assertTrue(ReelStrip.read(writer.getMainHandItem())==null,"Pressing a changed score invalidates the stale take even when the old paper returns");
                var tag = gift.get(DataComponents.CUSTOM_DATA).copyTag();
                tag.getCompound("infinity_reel_strip_v1").orElseThrow().putIntArray("pins",sun ? new int[]{1,5,2} : new int[]{1,5});
                gift.set(DataComponents.CUSTOM_DATA,net.minecraft.world.item.component.CustomData.of(tag));
                c.assertTrue(ReelStrip.read(gift)==null,"Wrong-length strips and silent pin columns are invalid");
            }
        }
        c.succeed();
    }


    @GameTest public void swatchReelsRecordAndLoopAtTheReadersOwnTempo(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Reel")) {
            var frame = g.frames.getFirst();
            var twin = g.frames.get(1);
            var player = g.players.get(1);
            var other = g.players.get(2);
            var string = new ItemStack(Items.STRING, 3);
            for (boolean sun : List.of(false, true)) {
                var mark = new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,sun ? EMBER_PEAKS : HALF_MOON),1);
                var sheet = new WovenSwatch(mark,sun).paper();
                frame.setItem(sheet);
                twin.setItem(sheet.copy());
                int flower = sun ? 3 : 7;
                touchAt(player,frame,0,string);
                var miss = g.drain(1);
                c.assertTrue(SealCipherGameTests.notes(miss).isEmpty() && particles(miss,ParticleTypes.WAX_ON).isEmpty(),"Quiet pins leave the reel empty");
                touchAt(player,frame,1,string);
                var first = g.drain(1);
                c.assertTrue(overlays(first).stream().anyMatch(x->x.contains("1/3")) && particles(first,ParticleTypes.WAX_ON).size()==3,"The first note opens three slots");
                touchAt(player,frame,5,new ItemStack(Items.FEATHER));
                c.assertTrue(particles(g.drain(1),ParticleTypes.WAX_ON).isEmpty(),"A feather auditions without recording");
                touchAt(player,frame,0,string);
                c.assertTrue(SealCipherGameTests.notes(g.drain(1)).isEmpty(),"A rest does not spend a slot");
                touchAt(other,frame,5,string.copy());
                c.assertTrue(overlays(g.drain(2)).stream().anyMatch(x->x.contains("Threaded 1/3")),"Second listener has an independent reel");
                touchAt(player,frame,1,string);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("2/3")),"The player can record a pin twice");
                touchAt(player,frame,flower,string);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("Reel wound")),"The third pin winds the reel");
                for (int beat=0; beat<4; beat++) {
                    touchAt(player,frame,0,string);
                    var packets = g.drain(1);
                    var notes = SealCipherGameTests.notes(packets);
                    c.assertValueEqual(notes.size(),beat==2 && !sun ? 2 : 1,"Replay uses the recorded pin at a quiet frame rotation");
                    c.assertTrue(notes.getFirst().getPitch()==NoteBlock.getPitchFromNote(mark.score().pitch().note),"The traveling pitch is retained");
                    if (notes.size()==2) c.assertTrue(notes.get(1).getPitch()==NoteBlock.getPitchFromNote(EMBER_PEAKS.note),"Flower includes the home pitch");
                    String label = "Beat " + (beat % 3 + 1) + "/3";
                    c.assertTrue(overlays(packets).stream().anyMatch(x->x.contains(label)),"The beat counter wraps after three taps");
                    c.assertTrue(particles(packets,ParticleTypes.ELECTRIC_SPARK).size()==1 && frame.getRotation()==0 && string.getCount()==3,"Active thread lights without consuming string or turning the frame");
                    var nearby = g.drain(2);
                    c.assertTrue(particles(nearby,ParticleTypes.WAX_ON).isEmpty() && SealCipherGameTests.notes(nearby).isEmpty(),"The phrase stays private");
                }
                player.setShiftKeyDown(true);
                visit(player,frame,true);
                player.setShiftKeyDown(false);
                c.assertTrue(SealCipherGameTests.notes(g.drain(1)).isEmpty(),"Unwinding is silent");
                touchAt(player,frame,5,string);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("Threaded 1/3")),"Reset starts fresh");
                touchAt(player,twin,5,string);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("Threaded 1/3")),"An identical second frame starts its own take");
                twin.setItem(new WovenSwatch(mark,!sun).paper());
                touchAt(player,twin,1,string);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x->x.contains("Threaded 1/3")),"Changing the flower on the same frame starts a new score");
                touchAt(player,frame,1,CommonsEvents.named(Items.STRING,1,"Trim"));
                c.assertTrue(frame.getRotation()==2 && SealCipherGameTests.notes(g.drain(1)).isEmpty(),"Decorated string retains ordinary frame rotation");
                var floor = new ItemFrame(player.level(),frame.blockPosition().above(sun ? 8 : 10),Direction.UP);
                c.assertTrue(player.level().addFreshEntity(floor),"Place a horizontal frame");
                g.frames.add(floor);
                floor.setItem(sheet);
                touchAt(player,floor,1,string);
                var ordinary = g.drain(1);
                c.assertTrue(floor.getRotation()==2 && SealCipherGameTests.notes(ordinary).isEmpty() &&
                    particles(ordinary,ParticleTypes.ELECTRIC_SPARK).isEmpty(),"The reel works on wall frames only");
            }
        }
        c.succeed();
    }


    @GameTest public void wovenSwatchCanBePressedOnceAndPluckedByAnotherPlayer(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Swatch")) {
            var table = c.absolutePos(new BlockPos(4,3,4));
            var author = g.players.get(1);
            var guest = g.players.get(2);
            var frame = g.frames.getFirst();
            var level = c.getLevel();
            for (boolean sun : List.of(false,true)) {
                var mark = new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,sun ? EMBER_PEAKS : HALF_MOON),1);
                var launch = table.north(3).east(3);
                var recall = table.south(3).west(3);
                var flower = sun ? table.south(3).east(3) : table.north(3).west(3);
                level.setBlockAndUpdate(table,Blocks.CARTOGRAPHY_TABLE.defaultBlockState());
                for (var stone : List.of(launch,recall,flower)) level.setBlockAndUpdate(stone,Blocks.STONE.defaultBlockState());
                author.setItemInHand(InteractionHand.MAIN_HAND,mark.paper());
                for (var pos : List.of(table,launch,recall,flower)) tapTrailBlock(author,pos,Direction.UP);
                var sheets = new ItemStack(Items.PAPER,3);
                var stick = new ItemStack(Items.STICK);
                author.setItemInHand(InteractionHand.MAIN_HAND,stick);
                for (var pos : List.of(flower,sun ? launch : recall,sun ? recall : launch)) tapTrailBlock(author,pos,Direction.UP);
                author.setItemInHand(InteractionHand.MAIN_HAND,sheets);
                tapTrailBlock(author,flower,Direction.UP);
                c.assertTrue(author.getMainHandItem()==sheets,"Paper before the final knot stays blank");
                author.setItemInHand(InteractionHand.MAIN_HAND,stick);
                tapTrailBlock(author,flower,Direction.UP);
                author.setItemInHand(InteractionHand.MAIN_HAND,sheets);
                tapTrailBlock(author,launch,Direction.UP);
                tapTrailBlock(author,flower,Direction.NORTH);
                guest.setItemInHand(InteractionHand.MAIN_HAND,new ItemStack(Items.PAPER));
                tapTrailBlock(guest,flower,Direction.UP);
                c.assertTrue(author.getMainHandItem()==sheets && WovenSwatch.read(guest.getMainHandItem())==null,"Only the weaver can press the flower top");
                author.setItemInHand(InteractionHand.MAIN_HAND,CommonsEvents.named(Items.PAPER,1,"Letter"));
                tapTrailBlock(author,flower,Direction.UP);
                c.assertTrue(WovenSwatch.read(author.getMainHandItem())==null,"Named paper stays intact");
                author.setItemInHand(InteractionHand.MAIN_HAND,sheets);
                var inv = author.getInventory();
                while (inv.getFreeSlot()>=0) inv.setItem(inv.getFreeSlot(),new ItemStack(Items.DIRT));
                tapTrailBlock(author,flower,Direction.UP);
                c.assertTrue(author.getMainHandItem()==sheets && sheets.getCount()==3,"A full inventory preserves every blank");
                int free = (inv.getSelectedSlot()+1)%9;
                inv.setItem(free,ItemStack.EMPTY);
                g.drain(1);
                tapTrailBlock(author,flower,Direction.UP);
                var gift = author.getMainHandItem().copy();
                c.assertValueEqual(WovenSwatch.read(gift),new WovenSwatch(mark,sun),"Retry keeps the correct flower and both pitches");
                c.assertTrue(inv.getItem(free).getCount()==2 && DriftPostmark.read(gift)==null && Skyprint.read(gift)==null
                    && SealCipherGameTests.notes(g.drain(1)).isEmpty(),"Exactly one sheet becomes a distinct silent swatch");
                author.setItemInHand(InteractionHand.MAIN_HAND,new ItemStack(Items.PAPER));
                tapTrailBlock(author,flower,Direction.UP);
                c.assertTrue(WovenSwatch.read(author.getMainHandItem())==null,"One press per knot");
                level.setBlockAndUpdate(table,Blocks.AIR.defaultBlockState());
                frame.setItem(gift);
                frame.setRotation(7);
                guest.setItemInHand(InteractionHand.MAIN_HAND,ItemStack.EMPTY);
                visit(guest,frame,false);
                c.assertValueEqual(frame.getRotation(),0,"Vanilla empty-hand turning wraps around the frame");
                g.drain(2);
                for (int n=0; n<8; n++) {
                    touchAt(guest,frame,n,new ItemStack(Items.FEATHER));
                    var packets = g.drain(2);
                    var notes = SealCipherGameTests.notes(packets);
                    boolean chord = n==(sun ? 3 : 7);
                    c.assertValueEqual(notes.size(),chord && !sun ? 2 : n==1 || n==5 || chord ? 1 : 0,"Only the three printed pins sound");
                    if (!notes.isEmpty()) c.assertTrue(notes.getFirst().getPitch()==NoteBlock.getPitchFromNote((n==5 ? mark.score().chart() : mark.score().pitch()).note),"The pin carries its printed pitch");
                    if (notes.size()==2) c.assertTrue(notes.get(1).getPitch()==NoteBlock.getPitchFromNote(EMBER_PEAKS.note),"Flower resolves to home");
                    c.assertTrue(frame.getRotation()==n && particles(packets,ParticleTypes.DUST).size()==42,"Feather reveals six threads without turning the frame");
                    var bystander = g.drain(1);
                    c.assertTrue(particles(bystander,ParticleTypes.DUST).isEmpty() && SealCipherGameTests.notes(bystander).isEmpty(),"Only the reader sees and hears the swatch");
                }
                var horizontal = new ItemFrame(level,frame.blockPosition().above(sun ? 8 : 10),Direction.UP);
                c.assertTrue(level.addFreshEntity(horizontal),"Place a floor frame");
                g.frames.add(horizontal);
                horizontal.setItem(gift);
                touchAt(guest,horizontal,1,new ItemStack(Items.FEATHER));
                var ordinary = g.drain(2);
                c.assertTrue(horizontal.getRotation()==2 && particles(ordinary,ParticleTypes.DUST).isEmpty()
                    && SealCipherGameTests.notes(ordinary).isEmpty(),"Floor frames keep ordinary feather handling");
                var tag = gift.get(DataComponents.CUSTOM_DATA).copyTag();
                var payload = tag.getCompound("infinity_woven_swatch_v1").orElseThrow();
                if (sun) payload.remove("flower");
                else payload.putInt("bearing",8);
                gift.set(DataComponents.CUSTOM_DATA,net.minecraft.world.item.component.CustomData.of(tag));
                c.assertTrue(WovenSwatch.read(gift)==null,"A missing flower or out-of-range pin cannot be read");
            }
        }
        c.succeed();
    }


    @GameTest public void rosetteWeaveThreadsOppositeOrdersForTwoReaders(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Weave")) {
            var table = c.absolutePos(new BlockPos(4,3,4));
            var level = c.getLevel();
            level.setBlockAndUpdate(table,Blocks.CARTOGRAPHY_TABLE.defaultBlockState());
            var launch = table.north(3).east(3);
            var recall = table.south(3).west(3);
            var sun = table.south(3).east(3);
            var tide = table.north(3).west(3);
            for (var stone : List.of(launch,recall,sun,tide)) level.setBlockAndUpdate(stone,Blocks.STONE.defaultBlockState());
            for (boolean unison : List.of(false,true)) {
                var satellite = unison ? EMBER_PEAKS : HALF_MOON;
                var paper = new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,satellite),1).paper();
                for (int id : List.of(1,2)) {
                    var p = g.players.get(id);
                    var flower = id == 1 ? sun : tide;
                    p.setItemInHand(InteractionHand.MAIN_HAND,paper.copy());
                    for (var pos : List.of(table,launch,recall,flower)) tapTrailBlock(p,pos,Direction.UP);
                    g.drain(id);
                    p.setItemInHand(InteractionHand.MAIN_HAND,CommonsEvents.named(Items.STICK,1,"Decorated shuttle"));
                    tapTrailBlock(p,flower,Direction.UP);
                    c.assertTrue(overlays(g.drain(id)).isEmpty(),"A named stick leaves the flower alone");
                    p.setItemInHand(InteractionHand.MAIN_HAND,new ItemStack(Items.STICK));
                    tapTrailBlock(p,id==1 ? tide : sun,Direction.UP);
                    tapTrailBlock(p,flower,Direction.NORTH);
                    c.assertTrue(overlays(g.drain(id)).isEmpty(),"Wrong flower and side taps cannot start weaving");
                    tapTrailBlock(p,flower,Direction.UP);
                    var pickup = g.drain(id);
                    c.assertTrue(SealCipherGameTests.notes(pickup).isEmpty() && overlays(pickup).stream().anyMatch(v->v.contains("Stitch 1/3")),
                        "The player's bloom starts its own silent shuttle");
                }
                for (int stitch=1; stitch<=3; stitch++) {
                    for (int id : List.of(1,2)) {
                        var p = g.players.get(id);
                        var flower = id==1 ? sun : tide;
                        boolean atLaunch = (stitch==1 && id==1) || (stitch==2 && id==2);
                        var target = stitch==3 ? flower : atLaunch ? launch : recall;
                        tapTrailBlock(p,stitch==3 ? launch : flower,Direction.UP);
                        c.assertTrue(SealCipherGameTests.notes(g.drain(id)).isEmpty(),"Missed and repeated stitches are silent");
                        tapTrailBlock(p,target,Direction.UP);
                        var packets = g.drain(id);
                        var notes = SealCipherGameTests.notes(packets);
                        c.assertValueEqual(notes.size(),stitch==3 && !unison ? 2 : 1,"One landing note, two distinct chord tones at the knot");
                        c.assertTrue(notes.stream().allMatch(n->n.getSound().equals(SoundEvents.NOTE_BLOCK_HARP)) &&
                            notes.getFirst().getPitch()==NoteBlock.getPitchFromNote((atLaunch || stitch==3 ? satellite : EMBER_PEAKS).note),
                            "Each color walks its own pitch order");
                        if (notes.size()==2) c.assertTrue(notes.get(1).getPitch()==NoteBlock.getPitchFromNote(EMBER_PEAKS.note),"Chord includes the home pitch");
                        var ink = particles(packets,ParticleTypes.DUST);
                        c.assertValueEqual(ink.size(),stitch==3 ? 54 : 9*stitch,"Each stitch draws its walked edges; the final triangle has three cross threads");
                        if (stitch==3) {
                            var middle = Vec3.atBottomCenterOf(flower).add(0,1.24,0)
                                .lerp(Vec3.atBottomCenterOf(table).add(0,1.24,0),.5);
                            c.assertTrue(ink.stream().anyMatch(v->v.distanceTo(middle)<.001),"The middle cross thread passes inside the triangle");
                        }
                        var other = g.drain(3-id);
                        c.assertTrue(particles(other,ParticleTypes.DUST).isEmpty() && SealCipherGameTests.notes(other).isEmpty(),"Stitches stay private");
                    }
                }
                for (int id : List.of(1,2)) {
                    var p = g.players.get(id);
                    for (var pos : List.of(id==1 ? sun : tide,launch,recall)) tapTrailBlock(p,pos,Direction.UP);
                    c.assertTrue(overlays(g.drain(id)).isEmpty() && p.getMainHandItem().getCount()==1,"One weave per bloom leaves the stick in hand");
                }
            }
            var p = g.players.get(1);
            var paper = new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,HALF_MOON),1).paper();
            p.setItemInHand(InteractionHand.MAIN_HAND,paper);
            for (var pos : List.of(table,launch,recall,sun)) tapTrailBlock(p,pos,Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND,new ItemStack(Items.STICK));
            tapTrailBlock(p,sun,Direction.UP);
            tapTrailBlock(p,launch,Direction.UP);
            p.setItemInHand(InteractionHand.MAIN_HAND,paper);
            tapTrailBlock(p,table,Direction.UP);
            g.drain(1);
            p.setItemInHand(InteractionHand.MAIN_HAND,new ItemStack(Items.STICK));
            tapTrailBlock(p,recall,Direction.UP);
            c.assertTrue(SealCipherGameTests.notes(g.drain(1)).isEmpty(),"Re-charting cancels an unfinished weave");
        }
        c.succeed();
    }

    @GameTest public void crosswindRosettesOfferOnePrivateChoicePerDelivery(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Rosette")) {
            var table = c.absolutePos(new BlockPos(4, 3, 4));
            var level = c.getLevel();
            level.setBlockAndUpdate(table, Blocks.CARTOGRAPHY_TABLE.defaultBlockState());
            var stones = List.of(table.north(3), table.north(3).east(3), table.east(3), table.south(3).east(3),
                table.south(3), table.south(3).west(3), table.west(3), table.north(3).west(3));
            for (var stone : stones) level.setBlockAndUpdate(stone, Blocks.STONE.defaultBlockState());
            for (int launch = 0; launch < stones.size(); launch++) {
                var satellite = launch == 0 ? EMBER_PEAKS : HALF_MOON;
                var paper = new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,satellite),launch).paper();
                var sun = stones.get((launch+2)%8);
                var tide = stones.get((launch+6)%8);
                for (int readerId : List.of(1,2)) {
                    var reader = gallery.players.get(readerId);
                    reader.setItemInHand(InteractionHand.MAIN_HAND,paper.copy());
                    tapTrailBlock(reader,table,Direction.UP);
                    tapTrailBlock(reader,sun,Direction.UP);
                    c.assertTrue(SealCipherGameTests.notes(gallery.drain(readerId)).isEmpty(),"Charting cannot skip to a crosswind");
                    tapTrailBlock(reader,stones.get(launch),Direction.UP);
                    tapTrailBlock(reader,stones.get((launch+4)%8),Direction.UP);
                    var delivery = gallery.drain(readerId);
                    c.assertTrue(overlays(delivery).stream().anyMatch(m->m.contains("Sun:") && m.contains("Tide:")),
                        "Delivery names the two optional destinations");
                }
                for (int readerId : List.of(1,2)) {
                    var reader = gallery.players.get(readerId);
                    var other = readerId == 1 ? 2 : 1;
                    boolean pickSun = readerId == 1;
                    var stone = pickSun ? sun : tide;
                    tapTrailBlock(reader,stones.get((launch+1)%8),Direction.UP);
                    tapTrailBlock(reader,stone,Direction.NORTH);
                    var gift = reader.getMainHandItem();
                    reader.setItemInHand(InteractionHand.MAIN_HAND,new DriftPostmark(new Skyprint(EMBER_PEAKS,0,1,satellite),(launch+1)%8).paper());
                    tapTrailBlock(reader,stone,Direction.UP);
                    reader.setItemInHand(InteractionHand.MAIN_HAND,gift);
                    c.assertTrue(SealCipherGameTests.notes(gallery.drain(readerId)).isEmpty(),"Wrong paper, face and bearing cannot claim a flower");
                    tapTrailBlock(reader,stone,Direction.UP);
                    var finish = gallery.drain(readerId);
                    var notes = SealCipherGameTests.notes(finish);
                    c.assertTrue(notes.size()==1 && notes.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_HARP)
                        && notes.getFirst().getPitch()==NoteBlock.getPitchFromNote((pickSun ? EMBER_PEAKS : satellite).note),
                        "The chosen quarter-turn plays its printed note once");
                    var dots = particles(finish,ParticleTypes.DUST);
                    var center = Vec3.atBottomCenterOf(stone).add(0,1.21,0);
                    int petals = pickSun ? 4 : 3;
                    c.assertTrue(dots.size()==petals*10 && dots.stream().filter(v->v.distanceTo(center)>.48).count()==petals,
                        "Only the selected stone blooms, with one outer tip per petal");
                    var bystander = gallery.drain(other);
                    c.assertTrue(particles(bystander,ParticleTypes.DUST).isEmpty() && SealCipherGameTests.notes(bystander).isEmpty(),
                        "Each reader hears and sees only their own choice");
                    for (var again : List.of(sun,tide)) tapTrailBlock(reader,again,Direction.UP);
                    c.assertTrue(SealCipherGameTests.notes(gallery.drain(readerId)).isEmpty() && reader.getMainHandItem()==gift,
                        "The other ending needs a new delivery and the postmark remains in hand");
                }
            }
        }
        c.succeed();
    }

    @GameTest public void postmarkTrailUsesWorldBearingsAndPrivateOrderedNotes(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Trail")) {
            var reader = gallery.players.get(2);
            var other = gallery.players.get(1);
            var table = c.absolutePos(new BlockPos(4, 3, 4));
            var level = reader.level();
            level.setBlockAndUpdate(table, Blocks.CARTOGRAPHY_TABLE.defaultBlockState());
            int[][] offsets = {{0,-3},{3,-3},{3,0},{3,3},{0,3},{-3,3},{-3,0},{-3,-3}};
            for (var offset : offsets) level.setBlockAndUpdate(table.offset(offset[0],0,offset[1]), Blocks.STONE.defaultBlockState());
            other.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(other, table, Direction.UP);
            c.assertTrue(other.containerMenu instanceof net.minecraft.world.inventory.CartographyTableMenu,
                "Plain paper still opens the vanilla table");
            other.closeContainer();
            for (int bearing = 0; bearing < 8; bearing++) {
                var satellite = bearing == 0 ? EMBER_PEAKS : HALF_MOON;
                var score = new Skyprint(EMBER_PEAKS,0,1,satellite);
                var paper = new DriftPostmark(score,bearing).paper();
                var gift = paper.copy();
                reader.setItemInHand(InteractionHand.MAIN_HAND, gift);
                other.setItemInHand(InteractionHand.MAIN_HAND, paper);
                reader.setYRot(93);
                var launch = table.offset(offsets[bearing][0],0,offsets[bearing][1]);
                var back = offsets[(bearing+4)%8];
                var recall = table.offset(back[0],0,back[1]);
                tapTrailBlock(reader, table, Direction.UP);
                var opening = gallery.drain(2);
                c.assertTrue(SealCipherGameTests.notes(opening).isEmpty()
                    && particles(opening, ParticleTypes.END_ROD).getFirst().distanceTo(Vec3.atBottomCenterOf(launch).add(0,1.12,0)) < .001,
                    "The map points to the launch stone in world coordinates");
                c.assertTrue(reader.containerMenu == reader.inventoryMenu, "Charting leaves the route playable");
                if (bearing == 1) {
                    for (var wrong : List.of(table.offset(-3,0,-3), table.offset(3,0,3), table.offset(2,0,-2), launch.above())) {
                        level.setBlockAndUpdate(wrong, Blocks.STONE.defaultBlockState());
                        tapTrailBlock(reader, wrong, Direction.UP);
                    }
                }
                tapTrailBlock(reader, recall, Direction.UP);
                tapTrailBlock(reader, launch, Direction.NORTH);
                tapTrailBlock(other, launch, Direction.UP);
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(1)).isEmpty()
                    && SealCipherGameTests.notes(gallery.drain(2)).isEmpty(), "Other readers, early recall and side taps cannot play a note");
                tapTrailBlock(reader, launch, Direction.UP);
                var first = SealCipherGameTests.notes(gallery.drain(2));
                c.assertTrue(first.size()==1 && first.getFirst().getPitch()==NoteBlock.getPitchFromNote(satellite.note)
                    && first.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_HARP), "Launch plays just the satellite on the printed voice");
                tapTrailBlock(reader, launch, Direction.UP);
                reader.setItemInHand(InteractionHand.MAIN_HAND, new DriftPostmark(score,(bearing+1)%8).paper());
                tapTrailBlock(reader, recall, Direction.UP);
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(2)).isEmpty(), "Repeated launch and substituted route stay silent");
                reader.setItemInHand(InteractionHand.MAIN_HAND, gift);
                tapTrailBlock(reader, recall, Direction.UP);
                var finish = gallery.drain(2);
                var second = SealCipherGameTests.notes(finish);
                c.assertTrue(second.size()==1 && second.getFirst().getPitch()==NoteBlock.getPitchFromNote(EMBER_PEAKS.note)
                    && particles(finish,ParticleTypes.WAX_ON).size()==16 && overlays(finish).stream().anyMatch(x->x.startsWith("Postmark delivered")),
                    "Recall plays the chart and draws a delivery ring, including on unison");
                var bystander = gallery.drain(1);
                c.assertTrue(SealCipherGameTests.notes(bystander).isEmpty() && particles(bystander,ParticleTypes.WAX_ON).isEmpty(),
                    "The other reader receives no delivery");
                tapTrailBlock(reader, recall, Direction.UP);
                c.assertTrue(SealCipherGameTests.notes(gallery.drain(2)).isEmpty() && reader.getMainHandItem()==gift && gift.getCount()==1,
                    "A delivery finishes once and the paper stays in hand");
            }
        }
        c.succeed();
    }

    @GameTest public void twoDriftPostmarksKeepTheirOwnLaunchOnOneFrame(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "TwoMarks")) {
            var frame = g.frames.getFirst();
            var print = new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON);
            frame.setItem(print.paper());
            for (int id : List.of(1,2)) {
                var reader = g.players.get(id);
                preparePostmarkFlight(reader, frame);
                int bearing = id == 1 ? 0 : 6;
                var feather = new ItemStack(Items.FEATHER);
                touchAt(reader,frame,bearing,feather);
                touchAt(reader,frame,(bearing+4)%8,feather);
            }
            for (int id : List.of(2,1)) {
                var reader = g.players.get(id);
                touchAt(reader,frame,5,new ItemStack(Items.PAPER));
                c.assertValueEqual(DriftPostmark.read(reader.getMainHandItem()), new DriftPostmark(print,id == 1 ? 0 : 6),
                    "Each reader stamps their own launch despite the same packing notch");
            }
            var reader = g.players.get(1);
            preparePostmarkFlight(reader,frame);
            touchAt(reader,frame,0,new ItemStack(Items.FEATHER));
            touchAt(reader,frame,4,new ItemStack(Items.FEATHER));
            frame.setItem(new Skyprint(HALF_MOON,1,2,HALF_MOON).paper());
            touchAt(reader,frame,0,new ItemStack(Items.PAPER));
            frame.setItem(print.paper());
            touchAt(reader,frame,4,new ItemStack(Items.PAPER));
            c.assertTrue(DriftPostmark.read(reader.getMainHandItem())==null,"Restoring an observed replacement cannot mint an old unclaimed stamp");
        }
        c.succeed();
    }

    @GameTest public void driftPostmarkSurvivesAHandOffAndAChangedExhibit(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Postmark")) {
            var frame = g.frames.getFirst();
            var twin = g.frames.get(1);
            var author = g.players.get(1);
            var recipient = g.players.get(2);
            var print = new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON);
            frame.setItem(print.paper());
            twin.setItem(print.paper());
            var paper = new ItemStack(Items.PAPER, 3);
            var feather = new ItemStack(Items.FEATHER);
            preparePostmarkFlight(author, frame);
            touchAt(author, frame, 7, feather);
            touchAt(author, frame, 3, paper);
            c.assertTrue(DriftPostmark.read(author.getMainHandItem()) == null && paper.getCount()==3, "Release alone cannot stamp");
            touchAt(author, frame, 3, feather);
            touchAt(author, twin, 2, paper);
            touchAt(recipient, frame, 2, new ItemStack(Items.PAPER));
            c.assertTrue(DriftPostmark.read(author.getMainHandItem()) == null && DriftPostmark.read(recipient.getMainHandItem()) == null,
                "A twin frame and a second reader cannot spend this flight");
            var inventory = author.getInventory();
            while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.DIRT));
            touchAt(author, frame, 2, paper);
            c.assertTrue(author.getMainHandItem() == paper && paper.getCount()==3, "A full inventory preserves the blanks");
            int free = (inventory.getSelectedSlot()+1)%9;
            inventory.setItem(free, ItemStack.EMPTY);
            g.drain(1);
            touchAt(author, frame, 2, paper);
            var gift = author.getMainHandItem().copy();
            c.assertValueEqual(DriftPostmark.read(gift), new DriftPostmark(print,7), "Stamp remembers launch 7, not recall 3 or current angle 2");
            c.assertValueEqual(frame.getRotation(), 2, "Stamp does not rotate the frame");
            c.assertValueEqual(inventory.getItem(free).getCount(), 2, "One sheet is used");
            c.assertTrue(SealCipherGameTests.notes(g.drain(1)).isEmpty() && Skyprint.read(gift)==null, "Making a postmark is silent and distinct from a Skyprint");
            touchAt(author, frame, 4, new ItemStack(Items.PAPER));
            c.assertTrue(DriftPostmark.read(author.getMainHandItem()) == null &&
                overlays(g.drain(1)).stream().anyMatch(x->x.contains("Already stamped")), "Another sheet cannot duplicate the flight");
            frame.setItem(new Skyprint(HALF_MOON, 1, 0, EMBER_PEAKS).paper());
            recipient.setItemInHand(InteractionHand.MAIN_HAND, gift);
            recipient.setXRot(-80);
            g.drain(2);
            for (boolean silent : List.of(false,true)) {
                recipient.setShiftKeyDown(silent);
                recipient.gameMode.useItem(recipient, recipient.level(), gift, InteractionHand.MAIN_HAND);
                var packets = g.drain(2);
                var notes = SealCipherGameTests.notes(packets);
                c.assertValueEqual(notes.size(), silent ? 0 : 2, "Recipient can replay or quietly inspect the gift");
                if (!silent) {
                    c.assertTrue(notes.get(0).getSound().equals(SoundEvents.NOTE_BLOCK_HARP) && notes.get(1).getSound().equals(SoundEvents.NOTE_BLOCK_HARP)
                        && notes.get(0).getPitch()==NoteBlock.getPitchFromNote(HALF_MOON.note)
                        && notes.get(1).getPitch()==NoteBlock.getPitchFromNote(EMBER_PEAKS.note), "Original flight chord survives the handoff");
                }
                c.assertValueEqual(particles(packets, ParticleTypes.WAX_ON).size(),22,"The recipient sees both perforated edges");
                c.assertTrue(overlays(packets).stream().anyMatch(x->x.contains("Launch 7 • Recall 3")), "Printed route is portable");
                var other = g.drain(1);
                c.assertTrue(SealCipherGameTests.notes(other).isEmpty() && particles(other,ParticleTypes.WAX_ON).isEmpty(), "The holder alone receives the chord and stamp");
            }
            recipient.setShiftKeyDown(false);
            var unison = new DriftPostmark(new Skyprint(HALF_MOON,1,2,HALF_MOON),0).paper();
            recipient.setItemInHand(InteractionHand.MAIN_HAND, unison);
            recipient.gameMode.useItem(recipient, recipient.level(), unison, InteractionHand.MAIN_HAND);
            c.assertValueEqual(SealCipherGameTests.notes(g.drain(2)).size(),1,"A unison plays once");
            var tag = gift.get(DataComponents.CUSTOM_DATA).copyTag();
            tag.getCompound("infinity_drift_postmark_v1").orElseThrow().putInt("bearing",8);
            gift.set(DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(tag));
            c.assertTrue(DriftPostmark.read(gift)==null, "Malformed bearings cannot become a postmark");
        }
        c.succeed();
    }

    @GameTest public void feathersRecallOnlyTheirReadersPrintedButterfly(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Drift")) {
            var frame = g.frames.getFirst();
            var twin = g.frames.get(1);
            var print = new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON);
            frame.setItem(print.paper());
            twin.setItem(print.paper());
            var feather = new ItemStack(Items.FEATHER, 4);
            var clock = new ItemStack(Items.CLOCK);
            int home = SkyDial.home(print);
            int root = EchoBloom.root(print);
            for (int id : List.of(1, 2)) {
                var reader = g.players.get(id);
                for (int n : List.of(home, (home+2)%8, home)) touchAt(reader, frame, n, clock);
                touchAt(reader, frame, root, new ItemStack(Items.ECHO_SHARD));
                for (int offset : List.of(0,3,5)) touchAt(reader, frame, (root+offset)%8, new ItemStack(Items.BONE_MEAL));
                for (int offset : List.of(5,3,0)) touchAt(reader, frame, (root+offset)%8, new ItemStack(Items.HONEYCOMB));
                touchAt(reader, frame, (root+3)%8, new ItemStack(Items.INK_SAC));
                g.drain(id);
                touchAt(reader, frame, 2, feather);
                var locked = g.drain(id);
                c.assertTrue(overlays(locked).stream().anyMatch(x -> x.contains("Print both wings"))
                    && SealCipherGameTests.notes(locked).isEmpty() && particles(locked, ParticleTypes.TRAIL).isEmpty(), "One wing cannot fly");
                touchAt(reader, frame, (root+5)%8, new ItemStack(Items.INK_SAC));
                g.drain(id);
            }
            for (int step = 0; step < 5; step++) {
                for (int id : List.of(1, 2)) {
                    int bearing = id == 1 ? 0 : 5;
                    var reader = g.players.get(id);
                    if (step == 0) {
                        touchAt(reader, twin, bearing, feather);
                        c.assertTrue(overlays(g.drain(id)).stream().anyMatch(x -> x.contains("Print both wings")), "Identical twin frame stays locked");
                    }
                    if (step == 1) {
                        touchAt(reader, frame, root, new ItemStack(Items.COMPASS));
                        touchAt(reader, frame, root, new ItemStack(Items.INK_SAC));
                        g.drain(id);
                    }
                    // Neither a reflected bearing nor another reader's recall notch returns this butterfly.
                    int recall = (bearing + 4) % 8;
                    int notch = List.of(bearing,(8-bearing)%8,id == 1 ? 1 : 4,recall,recall).get(step);
                    touchAt(reader, frame, notch, feather);
                    var packets = g.drain(id);
                    var notes = SealCipherGameTests.notes(packets);
                    boolean moving = step == 0 || step == 3;
                    c.assertValueEqual(notes.size(), moving ? 1 : 0, "One note per departure or recall");
                    if (moving) {
                        var pitch = step == 0 ? print.pitch() : print.chart();
                        c.assertTrue(notes.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_HARP)
                            && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote(pitch.note), "Departure and home have distinct pitches");
                    }
                    c.assertValueEqual(particles(packets, ParticleTypes.TRAIL).size(), moving ? 2 : 0, "Only accepted moves animate both wings");
                    c.assertValueEqual(frame.getRotation(), notch, "Feather reads the chosen notch");
                    var spectator = g.drain(3-id);
                    c.assertTrue(SealCipherGameTests.notes(spectator).isEmpty() && particles(spectator, ParticleTypes.TRAIL).isEmpty()
                        && particles(spectator, ParticleTypes.END_ROD).isEmpty(), "Flight and flight markers are private");
                }
            }
            c.assertValueEqual(feather.getCount(), 4, "Feather is reusable");
            var a = g.players.get(1);
            touchAt(a, frame, 1, CommonsEvents.named(Items.FEATHER, 1, "Quill", "Normal rotation"));
            c.assertValueEqual(frame.getRotation(), 2, "Named feather uses vanilla rotation");
            touchAt(a, frame, home, clock);
            touchAt(a, frame, 0, feather);
            c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Print both wings")), "Clock relaunch clears flight");
            touchAt(g.players.get(2), frame, 0, feather);
            c.assertTrue(overlays(g.drain(2)).stream().anyMatch(x -> x.contains("Home from notch 5")), "Second reader stays home");
            var b = g.players.get(2);
            frame.setItem(new Skyprint(HALF_MOON, 1, 2, HALF_MOON).paper());
            touchAt(b, frame, 0, feather);
            frame.setItem(print.paper());
            touchAt(b, frame, 0, feather);
            c.assertValueEqual(overlays(g.drain(2)).stream().filter(x -> x.contains("Print both wings")).count(),
                2L, "Observing a replacement prevents an old course from reappearing");
        }
        c.succeed();
    }

    @GameTest public void butterflyTrailsReverseOnEveryWallAndBearing(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "DriftMap")) {
            var reader = g.players.get(1);
            for (var face : List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)) {
                var frame = new ItemFrame(reader.level(), g.frames.getFirst().blockPosition(), face);
                var center = GalleryTrail.framePoint(frame);
                var normal = face.getUnitVec3();
                var right = face.getCounterClockWise().getUnitVec3();
                for (int bearing = 0; bearing < 8; bearing++) {
                    double angle = bearing * Math.PI / 4;
                    var expected = center.add(right.scale(.92 * Math.sin(angle))).add(0, .92 * Math.cos(angle), 0).add(normal.scale(.18));
                    var tangent = right.scale(Math.cos(angle)).add(0, -Math.sin(angle), 0);
                    for (boolean returning : List.of(false,true)) {
                        new ButterflyDrift(bearing, returning).draw(reader, frame, true);
                        var packets = g.drain(1).stream().filter(ClientboundLevelParticlesPacket.class::isInstance)
                            .map(ClientboundLevelParticlesPacket.class::cast).filter(p -> p.particle() instanceof TrailParticleOption).toList();
                        c.assertValueEqual(packets.size(), 2, "A pair of trails leaves the frame");
                        for (int i = 0; i < 2; i++) {
                            var packet = packets.get(i);
                            var trail = (TrailParticleOption) packet.particle();
                            var offset = tangent.scale(i == 0 ? -.085 : .085);
                            var source = new Vec3(packet.x(),packet.y(),packet.z());
                            c.assertTrue(source.distanceTo((returning ? expected : center).add(offset)) < .0001 &&
                                trail.target().distanceTo((returning ? center : expected).add(offset)) < .0001, "Trail endpoints " + face + " notch " + bearing);
                            c.assertValueEqual(trail.color(), i == 0 ? 0x82d9cc : 0xf4a9c7, "Wing color");
                        }
                    }
                }
            }
        }
        c.succeed();
    }

    @GameTest public void inkPrintsTwoPrivateButterflyWingsAfterDelivery(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Pollen")) {
            var frame = g.frames.getFirst();
            var twin = g.frames.get(1);
            var print = new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON);
            frame.setItem(print.paper());
            twin.setItem(print.paper());
            int home = SkyDial.home(print);
            int root = EchoBloom.root(print);
            var ink = new ItemStack(Items.INK_SAC, 4);
            var clock = new ItemStack(Items.CLOCK);
            for (int id : List.of(1, 2)) {
                var reader = g.players.get(id);
                for (int n : List.of(home, (home + 2) % 8, home)) touchAt(reader, frame, n, clock);
                touchAt(reader, frame, root, new ItemStack(Items.ECHO_SHARD));
                for (int offset : List.of(0, 3, 5)) touchAt(reader, frame, (root+offset)%8, new ItemStack(Items.BONE_MEAL));
                for (int offset : List.of(5, 3)) touchAt(reader, frame, (root+offset)%8, new ItemStack(Items.HONEYCOMB));
                g.drain(id);
                touchAt(reader, frame, (root+3)%8, ink);
                var locked = g.drain(id);
                c.assertTrue(overlays(locked).stream().anyMatch(x -> x.contains("Deliver the nectar"))
                    && SealCipherGameTests.notes(locked).isEmpty(), "Two landings cannot unlock ink");
                touchAt(reader, frame, root, new ItemStack(Items.HONEYCOMB));
                g.drain(id);
                touchAt(reader, twin, (root+3)%8, ink);
                c.assertTrue(overlays(g.drain(id)).stream().anyMatch(x -> x.contains("Deliver the nectar")), "An identical exhibit is independent");
            }
            for (int step = 0; step < 5; step++) {
                for (int id : List.of(1, 2)) {
                    var reader = g.players.get(id);
                    int first = id == 1 ? 3 : 5;
                    int offset = List.of(0, first, first, 8-first, first).get(step);
                    int notch = (root + offset) % 8;
                    if (step == 2) {
                        touchAt(reader, frame, notch, new ItemStack(Items.COMPASS));
                        touchAt(reader, frame, root, new ItemStack(Items.HONEYCOMB));
                        touchAt(reader, frame, (home+1)%8, clock);
                        g.drain(id);
                    }
                    touchAt(reader, frame, notch, ink);
                    var packets = g.drain(id);
                    var notes = SealCipherGameTests.notes(packets);
                    c.assertValueEqual(notes.size(), step == 1 || step == 3 ? 1 : 0, "Only a new impression sounds");
                    if (!notes.isEmpty()) {
                        var pitch = offset == 3 ? print.chart() : print.pitch();
                        c.assertTrue(notes.getFirst().getSound().equals(SoundEvents.NOTE_BLOCK_HARP)
                            && notes.getFirst().getPitch() == NoteBlock.getPitchFromNote(pitch.note), "Wing selects its own pitch");
                    }
                    c.assertValueEqual(particles(packets, ParticleTypes.DUST).size(), step == 0 ? 0 : step < 3 ? 22 : 44, "Each impression adds one wing");
                    c.assertValueEqual(particles(packets, ParticleTypes.WAX_ON).size(), step < 3 ? 0 : 5, "Body needs two distinct wings");
                    c.assertValueEqual(frame.getRotation(), notch, "Ink preserves frame angle");
                    var observer = g.drain(3-id);
                    c.assertTrue(SealCipherGameTests.notes(observer).isEmpty() && particles(observer, ParticleTypes.DUST).isEmpty()
                        && particles(observer, ParticleTypes.WAX_ON).isEmpty(), "Other readers receive neither the drawing nor its notes");
                }
            }
            c.assertValueEqual(ink.getCount(), 4, "Ink remains reusable");
            var reader = g.players.get(1);
            touchAt(reader, frame, 0, CommonsEvents.named(Items.INK_SAC, 1, "Personal ink", "Normal frame interaction"));
            c.assertValueEqual(frame.getRotation(), 1, "Named ink retains vanilla rotation");
            touchAt(reader, frame, home, clock);
            touchAt(reader, frame, root, ink);
            c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Deliver the nectar")), "Relaunch clears the impression");
            touchAt(g.players.get(2), frame, root, ink);
            c.assertTrue(overlays(g.drain(2)).stream().anyMatch(x -> x.contains("Butterfly complete")), "The second reader keeps their butterfly");
            frame.setItem(new Skyprint(HALF_MOON, 1, 2, HALF_MOON).paper());
            touchAt(g.players.get(2), frame, root, ink);
            frame.setItem(print.paper());
            touchAt(g.players.get(2), frame, root, ink);
            c.assertValueEqual(overlays(g.drain(2)).stream().filter(x -> x.contains("Deliver the nectar")).count(), 2L, "Observed score replacement clears the previous impression");
        }
        c.succeed();
    }

    @GameTest public void honeycombRetracesEachReadersOwnBloom(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Nectar")) {
            var frame = g.frames.getFirst();
            var twin = g.frames.get(1);
            var clock = new ItemStack(Items.CLOCK);
            var shard = new ItemStack(Items.ECHO_SHARD);
            var meal = new ItemStack(Items.BONE_MEAL);
            for (var print : List.of(new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON),
                    new Skyprint(HALF_MOON, 1, 2, HALF_MOON), new Skyprint(HALF_MOON, 1, 0, EMBER_PEAKS))) {
                frame.setItem(print.paper());
                twin.setItem(print.paper());
                int root = print.chart() == EMBER_PEAKS ? 0 : print.pitch() == EMBER_PEAKS ? 4 : 2;
                int home = SkyDial.home(print);
                var instrument = List.of(SoundEvents.NOTE_BLOCK_CHIME, SoundEvents.NOTE_BLOCK_HARP, SoundEvents.NOTE_BLOCK_BELL).get(print.voice());
                for (int id : List.of(1, 2)) {
                    var reader = g.players.get(id);
                    int first = id == 1 ? 3 : 5;
                    for (int n : List.of(home,(home + print.voice()+1)%8,home)) touchAt(reader, frame, n, clock);
                    touchAt(reader, frame, root, shard);
                    touchAt(reader, frame, root, meal);
                    touchAt(reader, frame, (root+first)%8, meal);
                    g.drain(id);
                    touchAt(reader, frame, (root+first)%8, new ItemStack(Items.HONEYCOMB));
                    c.assertTrue(overlays(g.drain(id)).stream().anyMatch(x -> x.contains("Open all three")), "Partial bloom cannot fly");
                    touchAt(reader, frame, (root+8-first)%8, meal);
                    g.drain(id);
                }
                var comb = new ItemStack(Items.HONEYCOMB, 3);
                for (int step = 0; step < 7; step++) {
                    for (int id : List.of(1, 2)) {
                        var reader = g.players.get(id);
                        int first = id == 1 ? 3 : 5, last = 8 - first;
                        if (step == 0) {
                            touchAt(reader, twin, (root+last)%8, comb);
                            c.assertTrue(overlays(g.drain(id)).stream().anyMatch(x -> x.contains("Open all three")), "Identical print in a second frame is locked");
                            var named = CommonsEvents.named(Items.HONEYCOMB, 1, "Wax seal", "Vanilla rotation");
                            touchAt(reader, frame, 0, named);
                            c.assertValueEqual(frame.getRotation(), 1, "Named honeycomb rotates normally");
                            g.drain(id);
                        }
                        int offset = List.of(first, last, last, 0, first, 0, 0).get(step);
                        int angle = (root + offset) % 8;
                        touchAt(reader, frame, angle, comb);
                        var packets = g.drain(id);
                        var notes = SealCipherGameTests.notes(packets);
                        var expected = switch (step) {
                            case 1, 4 -> List.of(offset == 3 ? print.chart() : print.pitch());
                            case 5 -> print.pitch() == print.chart() ? List.of(print.pitch()) : List.of(print.pitch(), print.chart());
                            default -> List.<StarLoom.Chart>of();
                        };
                        c.assertValueEqual(notes.size(), expected.size(), "Flight notes on step " + step);
                        for (int n = 0; n < expected.size(); n++)
                            c.assertTrue(notes.get(n).getSound().equals(instrument) && notes.get(n).getPitch() == NoteBlock.getPitchFromNote(expected.get(n).note), "The landed petal determines the pitch");
                        int dots = step <= 3 ? 0 : step == 4 ? 8 : 16;
                        c.assertValueEqual(particles(packets, ParticleTypes.FALLING_NECTAR).size(), dots, "Pollen follows accepted legs");
                        c.assertValueEqual(particles(packets, ParticleTypes.FIREWORK).size(), step == 5 ? 1 : 0, "One delivery burst");
                        c.assertValueEqual(frame.getRotation(), angle, "Honeycomb reads without rotating");
                        var observer = g.drain(3-id);
                        c.assertTrue(SealCipherGameTests.notes(observer).isEmpty() && particles(observer, ParticleTypes.FALLING_NECTAR).isEmpty(), "Private pollen and notes");
                    }
                }
                c.assertValueEqual(comb.getCount(), 3, "Honeycomb is reusable");
                for (int id : List.of(1, 2)) {
                    var reader = g.players.get(id);
                    touchAt(reader, frame, home, clock);
                    touchAt(reader, frame, root, comb);
                    c.assertTrue(overlays(g.drain(id)).stream().anyMatch(x -> x.contains("Open all three")), "A new launch erases delivery");
                }
            }
        }
        c.succeed();
    }

    @GameTest public void boneMealOpensThreePrivateEchoPetalsInEitherOrder(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Bloom")) {
            var frame = g.frames.getFirst();
            var reader = g.players.get(1);
            var guest = g.players.get(2);
            var meal = new ItemStack(Items.BONE_MEAL, 3);
            for (var print : List.of(new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON),
                    new Skyprint(HALF_MOON, 1, 2, HALF_MOON), new Skyprint(HALF_MOON, 1, 0, EMBER_PEAKS))) {
                for (int side : List.of(3, 5)) {
                    int home = SkyDial.home(print);
                    int root = print.chart() == EMBER_PEAKS ? 0 : print.pitch() == EMBER_PEAKS ? 4 : 2;
                    frame.setItem(print.paper());
                    reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.CLOCK));
                    for (int stop : List.of(home, (home + print.voice() + 1) % 8, home)) {
                        frame.setRotation(stop);
                        visit(reader, frame, false);
                    }
                    g.drain(1);
                    reader.setItemInHand(InteractionHand.MAIN_HAND, meal);
                    visit(reader, frame, false);
                    c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Solve Orbit Echo")), "Clock closure alone is insufficient");
                    frame.setRotation(root);
                    reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.ECHO_SHARD));
                    visit(reader, frame, false);
                    g.drain(1);
                    reader.setItemInHand(InteractionHand.MAIN_HAND, meal);
                    guest.setItemInHand(InteractionHand.MAIN_HAND, meal.copy());
                    visit(guest, frame, false);
                    c.assertTrue(overlays(g.drain(2)).stream().anyMatch(x -> x.contains("Solve Orbit Echo")), "Another reader cannot open the bloom");
                    var twin = g.frames.get(1);
                    twin.setItem(print.paper());
                    twin.setRotation(root);
                    visit(reader, twin, false);
                    c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Solve Orbit Echo")), "Another frame cannot reuse this print");
                    int step = 0;
                    for (int offset : List.of(side, 0, 0, 1, side, side, 8-side, 8-side)) {
                        frame.setRotation((root + offset) % 8);
                        visit(reader, frame, false);
                        var packets = g.drain(1);
                        var heard = SealCipherGameTests.notes(packets);
                        var expected = switch (step) {
                            case 1 -> List.of(print.pitch());
                            case 4 -> List.of(side == 3 ? print.chart() : print.pitch());
                            case 6 -> print.chart() == print.pitch() ? List.of(print.pitch()) : List.of(print.pitch(), print.chart());
                            default -> List.<StarLoom.Chart>of();
                        };
                        c.assertValueEqual(heard.size(), expected.size(), "Sound count at bloom step " + step);
                        var instrument = List.of(SoundEvents.NOTE_BLOCK_CHIME, SoundEvents.NOTE_BLOCK_HARP, SoundEvents.NOTE_BLOCK_BELL).get(print.voice());
                        for (int n = 0; n < expected.size(); n++) {
                            c.assertTrue(heard.get(n).getSound().equals(instrument) && heard.get(n).getPitch() == NoteBlock.getPitchFromNote(expected.get(n).note), "Selected wing and instrument");
                        }
                        int opened = step < 1 ? 0 : step < 4 ? 1 : step < 6 ? 2 : 3;
                        c.assertValueEqual(particles(packets, ParticleTypes.DUST).size(), opened * 14, "Opened petal outlines");
                        c.assertValueEqual(particles(packets, ParticleTypes.END_ROD).size(), 3 - opened, "Unopened tips");
                        c.assertValueEqual(particles(packets, ParticleTypes.FIREWORK).size(), step == 6 ? 1 : 0, "Burst only at first completion");
                        c.assertValueEqual(frame.getRotation(), (root + offset) % 8, "Bone meal preserves rotation");
                        step++;
                    }
                    c.assertValueEqual(meal.getCount(), 3, "Completed flower consumes no bone meal");
                    var bystander = g.drain(2);
                    c.assertTrue(SealCipherGameTests.notes(bystander).isEmpty() && particles(bystander, ParticleTypes.DUST).isEmpty(), "Petals and music are private");
                }
            }
        }
        c.succeed();
    }

    @GameTest public void shardAnswersOnlyItsReadersClosedOrbitWithTheRecordedContour(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Echo")) {
            var frame = g.frames.getFirst();
            var reader = g.players.get(1);
            var guest = g.players.get(2);
            var shard = new ItemStack(Items.ECHO_SHARD);
            var clock = new ItemStack(Items.CLOCK);
            var prints = List.of(new Skyprint(EMBER_PEAKS, 0, 1, KITE), new Skyprint(HALF_MOON, 1, 2, HALF_MOON),
                new Skyprint(HALF_MOON, 1, 0, EMBER_PEAKS));
            for (int i = 0; i < prints.size(); i++) {
                var print = prints.get(i);
                frame.setItem(print.paper());
                int home = i == 0 ? 6 : 0;
                int goal = i * 2;
                var instrument = List.of(SoundEvents.NOTE_BLOCK_HARP, SoundEvents.NOTE_BLOCK_BELL, SoundEvents.NOTE_BLOCK_CHIME).get(i);
                reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                for (int stop : List.of(home, (home + print.voice() + 1) % 8, home)) {
                    frame.setRotation(stop);
                    visit(reader, frame, false);
                }
                g.drain(1);
                var otherFrame = g.frames.get(1);
                otherFrame.setItem(print.paper());
                otherFrame.setRotation(goal);
                reader.setItemInHand(InteractionHand.MAIN_HAND, shard);
                visit(reader, otherFrame, false);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Close your orbit")), "Identical print in another frame is locked");
                reader.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.ECHO_SHARD, 1, "Named shard", "Ordinary frame use"));
                frame.setRotation(0);
                visit(reader, frame, false);
                c.assertValueEqual(frame.getRotation(), 1, "Named shard retains vanilla frame rotation");
                g.drain(1);
                guest.setItemInHand(InteractionHand.MAIN_HAND, shard.copy());
                frame.setRotation(goal);
                visit(guest, frame, false);
                var locked = g.drain(2);
                c.assertTrue(overlays(locked).stream().anyMatch(x -> x.contains("Close your orbit")), "No shared unlock");
                c.assertTrue(SealCipherGameTests.notes(locked).isEmpty(), "Guest cannot play the echo");
                // An off-home clock miss and a compass read must preserve the earned echo.
                frame.setRotation(7);
                reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                visit(reader, frame, false);
                reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                visit(reader, frame, false);
                g.drain(1);
                reader.setItemInHand(InteractionHand.MAIN_HAND, shard);
                for (int miss : List.of(7, (goal + 2) % 6)) {
                    frame.setRotation(miss);
                    visit(reader, frame, false);
                    var missPackets = g.drain(1);
                    c.assertTrue(SealCipherGameTests.notes(missPackets).isEmpty(), "Miss is silent");
                    c.assertTrue(particles(missPackets, ParticleTypes.ELECTRIC_SPARK).isEmpty(), "Miss leaves stars unjoined");
                    c.assertValueEqual(frame.getRotation(), miss, "Shard reads preserve rotation");
                }
                frame.setRotation(goal);
                visit(reader, frame, false);
                var success = g.drain(1);
                c.assertValueEqual(particles(success, ParticleTypes.FIREWORK).size(), 1, "First solve flashes");
                var heard = SealCipherGameTests.notes(success);
                var expected = print.pitch() == print.chart() ? List.of(print.pitch()) : List.of(print.pitch(), print.chart());
                c.assertValueEqual(heard.size(), expected.size(), "Unison sounds once, intervals sound both pitches");
                for (int note = 0; note < heard.size(); note++)
                    c.assertTrue(heard.get(note).getSound().equals(instrument)
                        && heard.get(note).getPitch() == NoteBlock.getPitchFromNote(expected.get(note).note), "Same instrument at both pitches");
                var line = particles(success, ParticleTypes.ELECTRIC_SPARK);
                c.assertValueEqual(line.size(), 11, "Two notes connected after the solve");
                c.assertValueEqual(Double.compare(line.getLast().y(), line.getFirst().y()), 1 - i, "Line rises, stays level or falls");
                c.assertTrue(particles(g.drain(2), ParticleTypes.ELECTRIC_SPARK).isEmpty(), "Only the solver sees the line");
                visit(reader, frame, false);
                var replay = g.drain(1);
                c.assertTrue(SealCipherGameTests.notes(replay).isEmpty(), "Solved echo redraw is silent");
                c.assertTrue(particles(replay, ParticleTypes.FIREWORK).isEmpty(), "No first-solve flash on redraw");
                c.assertValueEqual(particles(replay, ParticleTypes.ELECTRIC_SPARK).size(), 11, "Silent redraw keeps the line");
                reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                frame.setRotation(home);
                visit(reader, frame, false);
                g.drain(1);
                reader.setItemInHand(InteractionHand.MAIN_HAND, shard);
                visit(reader, frame, false);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Close your orbit")), "Relaunch resets echo");
                reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                frame.setRotation((home + print.voice() + 1) % 8);
                visit(reader, frame, false);
                frame.setRotation(home);
                visit(reader, frame, false);
                g.drain(1);
                reader.setItemInHand(InteractionHand.MAIN_HAND, shard);
                frame.setItem(prints.get((i + 1) % prints.size()).paper());
                visit(reader, frame, false);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Close your orbit")), "Changed score is locked");
                frame.setItem(print.paper());
                frame.setRotation(goal);
                visit(reader, frame, false);
                c.assertTrue(overlays(g.drain(1)).stream().anyMatch(x -> x.contains("Close your orbit")), "Restoring the old score does not revive the echo");
            }
        }
        c.succeed();
    }

    @GameTest public void clockTracesPrivateOrbitAndAnswersWithTheChartOnTheSameInstrument(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Orbit")) {
            var frame = g.frames.getFirst();
            var reader = g.players.get(1);
            var guest = g.players.get(2);
            var clock = new ItemStack(Items.CLOCK);
            var call = new ChordSeal(List.of(HALF_MOON, HALF_MOON, HALF_MOON), 0, 1);
            var answer = new ChordSeal(List.of(EMBER_PEAKS, EMBER_PEAKS, EMBER_PEAKS), 0, 1);
            for (int role = 0; role < 3; role++) {
                var paper = new Skyprint(EMBER_PEAKS, 0, role, HALF_MOON).paper();
                frame.setItem(paper.copy());
                frame.setRotation(6);
                reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                guest.setItemInHand(InteractionHand.MAIN_HAND, clock.copy());
                visit(reader, frame, false);
                var launch = g.drain(1);
                SealCipherGameTests.expectSounds(c, launch, call, List.of());
                c.assertTrue(overlays(launch).stream().anyMatch(t -> t.contains("Launched")), "Start at home");
                for (int turn = 1; turn <= 8; turn++) {
                    reader.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                    visit(reader, frame, false);
                    if (turn == 8) {
                        visit(guest, frame, false);
                        SealCipherGameTests.expectSounds(c, g.drain(2), call, List.of());
                        reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                        visit(reader, frame, false);
                        SealCipherGameTests.expectSounds(c, g.drain(1), call, List.of(role));
                    }
                    reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                    visit(reader, frame, false);
                    var packets = g.drain(1);
                    boolean satellite = turn == role + 1;
                    int arc = turn == 8 ? 8 : turn >= role + 1 ? role + 1 : 0;
                    SealCipherGameTests.expectSounds(c, packets, turn == 8 ? answer : call,
                        satellite || turn == 8 ? List.of(role) : List.of());
                    c.assertValueEqual(frame.getRotation(), (6 + turn) % 8, "Clock never turns the frame");
                    c.assertValueEqual(particles(packets, ParticleTypes.ELECTRIC_SPARK).size(), arc * 4, "Arc shows sounded sections");
                    if (satellite) {
                        var watchers = g.drain(2);
                        SealCipherGameTests.expectSounds(c, watchers, call, List.of());
                        c.assertTrue(particles(watchers, ParticleTypes.END_ROD).isEmpty(), "Orbit is private");
                        visit(guest, frame, false);
                        SealCipherGameTests.expectSounds(c, g.drain(2), call, List.of());
                        reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                        visit(reader, frame, false);
                        SealCipherGameTests.expectSounds(c, g.drain(1), call, List.of());
                        reader.setItemInHand(InteractionHand.MAIN_HAND, clock);
                        visit(reader, frame, false);
                        SealCipherGameTests.expectSounds(c, g.drain(1), call, List.of());
                    }
                }
                visit(reader, frame, false);
                SealCipherGameTests.expectSounds(c, g.drain(1), answer, List.of());
                frame.setRotation((7 + role) % 8);
                visit(guest, frame, false);
                SealCipherGameTests.expectSounds(c, g.drain(2), call, List.of(role));
                c.assertTrue(ItemStack.matches(frame.getItem(), paper), "Orbit leaves the original print intact");
            }
            // Another frame with the same score cannot finish this reader's journey.
            var second = g.frames.get(1);
            second.setItem(frame.getItem().copy());
            second.setRotation(6);
            frame.setRotation(6);
            visit(reader, frame, false);
            g.drain(1);
            frame.setRotation(1);
            visit(reader, frame, false);
            g.drain(1);
            visit(reader, second, false);
            var replacement = g.drain(1);
            c.assertTrue(overlays(replacement).stream().anyMatch(t -> t.contains("Launched")), "New frame launches its own orbit");
            SealCipherGameTests.expectSounds(c, replacement, answer, List.of());
            second.setItem(new Skyprint(EMBER_PEAKS, 0, 2, KITE).paper());
            second.setRotation(1);
            visit(reader, second, false);
            SealCipherGameTests.expectSounds(c, g.drain(1), answer, List.of());
            second.setItem(frame.getItem().copy());
            visit(reader, second, false);
            SealCipherGameTests.expectSounds(c, g.drain(1), call, List.of());
        }
        c.succeed();
    }

    @GameTest public void compassReadsAllEightSkyDialNotchesWithoutTurningTheFrame(GameTestHelper c) {
        try (var g = new EncoreDuetGameTests.Gallery(c, "Dial")) {
            var reader = g.players.get(1);
            var north = g.frames.getFirst();
            var walls = new ArrayList<ItemFrame>();
            walls.add(north);
            for (var face : List.of(Direction.EAST, Direction.SOUTH, Direction.WEST)) {
                var position = north.blockPosition().above(2 * walls.size());
                var wall = face == Direction.SOUTH ? new GlowItemFrame(reader.level(), position, face)
                    : new ItemFrame(reader.level(), position, face);
                c.assertTrue(reader.level().addFreshEntity(wall), "Place a dial facing " + face);
                walls.add(wall);
                g.frames.add(wall);
            }
            var score = new ChordSeal(List.of(KITE, HALF_MOON, EMBER_PEAKS), 0, 1);
            var prints = List.of(new Skyprint(EMBER_PEAKS, 0, 1, HALF_MOON), new Skyprint(HALF_MOON, 1, 0, KITE),
                new Skyprint(EMBER_PEAKS, 2, 2, EMBER_PEAKS));
            for (var frame : walls) for (var print : prints) {
                var paper = print.paper();
                frame.setItem(paper.copy());
                frame.setRotation(0);
                int target = List.of(6, 0, 2).get(print.column());
                var center = GalleryTrail.framePoint(frame);
                var right = frame.getDirection().getCounterClockWise().getUnitVec3();
                for (int angle = 0; angle < 8; angle++) {
                    reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                    visit(reader, frame, false);
                    var packets = g.drain(1);
                    int remaining = Math.floorMod(target - angle, 8);
                    SealCipherGameTests.expectSounds(c, packets, score, remaining == 0 ? List.of(print.voice()) : List.of());
                    c.assertValueEqual(frame.getRotation(), angle, "Compass reads preserve rotation");
                    var needle = particles(packets, ParticleTypes.END_ROD);
                    c.assertValueEqual(needle.size(), 6, "Six needle points on every reading");
                    double radians = angle * Math.PI / 4;
                    var tip = center.add(right.scale(.425 * Math.sin(radians))).add(0, .425 * Math.cos(radians), 0);
                    c.assertTrue(needle.stream().anyMatch(point -> point.distanceTo(tip) < .001), "Needle follows the wall face");
                    c.assertValueEqual(particles(packets, ParticleTypes.ELECTRIC_SPARK).size(), remaining == 0 ? 8 : 0,
                        "Only an aligned reading flashes");
                    if (remaining == 0) {
                        visit(reader, frame, false);
                        SealCipherGameTests.expectSounds(c, g.drain(1), score, List.of(print.voice()));
                    } else {
                        c.assertTrue(overlays(packets).stream().anyMatch(line -> line.contains(remaining + " clockwise turn")),
                            "Hint reports clockwise distance including wraparound");
                    }
                    reader.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                    visit(reader, frame, false);
                    c.assertValueEqual(frame.getRotation(), (angle + 1) % 8, "An empty hand uses vanilla frame rotation");
                    SealCipherGameTests.expectSounds(c, g.drain(1), score, List.of());
                }
                c.assertTrue(ItemStack.matches(frame.getItem(), paper), "Reading and turning retain the printed score");
            }
            for (var face : List.of(Direction.UP, Direction.DOWN)) {
                var horizontal = new ItemFrame(reader.level(), north.blockPosition().above(face == Direction.UP ? 8 : 10), face);
                c.assertTrue(reader.level().addFreshEntity(horizontal), "Place a horizontal frame");
                g.frames.add(horizontal);
                horizontal.setItem(prints.get(1).paper());
                reader.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
                visit(reader, horizontal, false);
                c.assertValueEqual(horizontal.getRotation(), 1, "Floor and ceiling frames keep ordinary compass interaction");
                var packets = g.drain(1);
                SealCipherGameTests.expectSounds(c, packets, score, List.of());
                c.assertTrue(particles(packets, ParticleTypes.END_ROD).isEmpty(), "A horizontal frame has no dial needle");
            }
            var visitor = g.drain(2);
            SealCipherGameTests.expectSounds(c, visitor, score, List.of());
            c.assertTrue(particles(visitor, ParticleTypes.END_ROD).isEmpty(), "Other players do not see the dial reading");
            reader.setItemInHand(InteractionHand.MAIN_HAND, CommonsEvents.named(Items.COMPASS, 1, "Named compass", "Ordinary frame use"));
            visit(reader, north, false);
            c.assertValueEqual(north.getRotation(), 1, "A named compass keeps vanilla frame interaction");
        }
        c.succeed();
    }

    @GameTest(maxTicks = 80) public void visitorSolvesThreeFramedMelodiesWithPrivateLinksAndHalos(GameTestHelper c) {
        var wire = new NativePlayConnection(c.getLevel().registryAccess());
        var otherWire = new NativePlayConnection(c.getLevel().registryAccess());
        var fixture = new ModeGameTests();
        var p = fixture.player(c, "trail-solver", wire.connection);
        var other = fixture.player(c, "trail-artist", otherWire.connection);
        var frames = new ArrayList<ItemFrame>();
        Runnable cleanup = () -> {
            frames.forEach(ItemFrame::discard);
            var f = new CommonsGameTests();
            InfinityJourneyGameTests.cleanup(f, p);
            InfinityJourneyGameTests.cleanup(f, other);
            wire.channel.finishAndReleaseAll();
            otherWire.channel.finishAndReleaseAll();
        };
        try {
            p.closeContainer(); other.closeContainer();
            p.setGameMode(GameType.SURVIVAL); other.setGameMode(GameType.SURVIVAL);
            var root = p.blockPosition().atY(p.level().getMaxY() - 9);
            frames.add(exhibit(other, root, KITE, HALF_MOON));
            frames.add(exhibit(other, root.offset(2, 2, 0), HALF_MOON, EMBER_PEAKS));
            frames.add(exhibit(other, root.offset(5, 0, 0), EMBER_PEAKS, KITE));
            other.setPos(frames.getFirst().position().add(1, -1, -1.2));
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            other.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            InfinityChimes.stopPlayback(other);
            wire.drain(); otherWire.drain();
            visit(p, frames.getFirst(), false);
        } catch (RuntimeException | Error e) { cleanup.run(); throw e; }
        int start = p.level().getServer().getTickCount();
        var notes = new ArrayList<Float>();
        var hints = new ArrayList<String>();
        var rings = new ArrayList<Vec3>();
        var link = new ArrayList<Vec3>();
        c.onEachTick(() -> {
            int elapsed = p.level().getServer().getTickCount() - start;
            try {
                if (elapsed == 10) {
                    visit(p, frames.getFirst(), false);
                    visit(p, frames.getLast(), false);
                }
                if (elapsed == 12) visit(p, frames.get(1), false);
                if (elapsed == 24) visit(p, frames.getLast(), false);
                var packets = wire.drain();
                hints.addAll(overlays(packets));
                notes.addAll(pitches(packets));
                if (elapsed < 24) link.addAll(particles(packets, ParticleTypes.END_ROD));
                rings.addAll(particles(packets, ParticleTypes.WAX_ON));
                var nearby = otherWire.drain();
                c.assertTrue(pitches(nearby).isEmpty() && particles(nearby, ParticleTypes.END_ROD).isEmpty()
                    && particles(nearby, ParticleTypes.WAX_ON).isEmpty(), "Visitor's notes, links and finale stay private");
                if (elapsed < 34) return;
                c.assertTrue(hints.contains("Trail 1/3 • Find a print opening on Half Moon")
                    && hints.contains("Trail 1/3 • Already visited. Find another print opening on Half Moon.")
                    && hints.contains("Trail 1/3 • Opens on Ember Peaks. Find one opening on Half Moon.")
                    && hints.contains("Trail 2/3 • Find a print opening on Ember Peaks")
                    && hints.contains("Gallery Trail complete • 3/3")
                    && hints.contains("Last frame • Feather for solo (Sneak reverses) • Each use a plain stick for a duet."), "Clues survive a duplicate and a wrong note");
                var expected = List.of(KITE, HALF_MOON, HALF_MOON, EMBER_PEAKS, EMBER_PEAKS, KITE);
                c.assertValueEqual(notes, expected.stream().map(chart -> NoteBlock.getPitchFromNote(chart.note)).toList(), "Each accepted score plays once");
                c.assertTrue(link.contains(GalleryTrail.framePoint(frames.getFirst())) && link.contains(GalleryTrail.framePoint(frames.get(1))),
                    "Bright link joins the first two displays");
                for (var frame : frames) {
                    Vec3 center = GalleryTrail.framePoint(frame);
                    c.assertValueEqual(rings.stream().filter(point -> Math.abs(point.distanceTo(center) - .32) < .0001
                        && Math.abs(point.z - center.z) < .0001).count(), 12L, "A complete gold halo lies on each frame's face");
                    c.assertValueEqual(frame.getRotation(), 0, "Compass leaves every exhibit intact");
                }
                visit(other, frames.get(1), false);
                c.assertTrue(overlays(otherWire.drain()).contains("Trail 1/3 • Find a print opening on Ember Peaks"), "Nearby artist starts an independent route");
                visit(p, frames.getFirst(), false);
                c.assertTrue(overlays(wire.drain()).contains("Trail 1/3 • Find a print opening on Half Moon"), "Completed trail can be played again");
            } catch (RuntimeException | Error e) { cleanup.run(); throw e; }
            cleanup.run();
            c.succeed();
        });
    }

    @GameTest public void distanceRestartAndChangedExhibitsUseTheCurrentDisplay(GameTestHelper c) {
        var wire = new NativePlayConnection(c.getLevel().registryAccess());
        var p = new ModeGameTests().player(c, "trail-curator", wire.connection);
        var frames = new ArrayList<ItemFrame>();
        try {
            p.closeContainer();
            p.setGameMode(GameType.SURVIVAL);
            var root = p.blockPosition().atY(p.level().getMaxY() - 15);
            var a = exhibit(p, root, KITE, HALF_MOON); frames.add(a);
            // Keep the radius boundary independent of the test world's random chunk alignment.
            var b = exhibit(p, root.below(12), HALF_MOON, EMBER_PEAKS); frames.add(b);
            var far = exhibit(p, root.below(13), HALF_MOON, KITE); frames.add(far);
            var special = new ItemStack(Items.COMPASS);
            special.set(DataComponents.CUSTOM_NAME, Component.literal("Keepsake"));
            p.setItemInHand(InteractionHand.MAIN_HAND, special);
            visit(p, a, false);
            c.assertValueEqual(a.getRotation(), 1, "Decorated compasses keep ordinary frame interaction");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COMPASS));
            wire.drain();
            visit(p, a, false);
            visit(p, far, false);
            visit(p, b, false);
            var hints = overlays(wire.drain());
            c.assertTrue(hints.contains("Trail 1/3 • Too far. Find a print within 12 blocks of the last frame.")
                && hints.contains("Trail 2/3 • Find a print opening on Ember Peaks"), "Exactly twelve blocks links, thirteen keeps the old route");
            visit(p, b, true);
            c.assertTrue(overlays(wire.drain()).contains("Trail 1/3 • Find a print opening on Ember Peaks"), "Sneak starts fresh at the tapped exhibit");
            b.setItem(new ItemStack(Items.APPLE));
            visit(p, far, false);
            c.assertTrue(overlays(wire.drain()).contains("Display changed • Trail 1/3 • Find a print opening on Kite"), "Replacing a visited print starts a fresh route");
        } finally {
            frames.forEach(ItemFrame::discard);
            InfinityJourneyGameTests.cleanup(new CommonsGameTests(), p);
            wire.channel.finishAndReleaseAll();
        }
        c.succeed();
    }
}
