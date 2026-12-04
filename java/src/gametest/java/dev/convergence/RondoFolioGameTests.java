package dev.convergence;

import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.protocol.Packet;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;

import static dev.convergence.EchoChallengeGameTests.overlays;
import static dev.convergence.GalleryTrailGameTests.particles;
import static dev.convergence.GalleryTrailGameTests.tapTrailBlock;
import static dev.convergence.ScorefoldMusicBoxGameTests.fillRondo;
import static dev.convergence.SealCipherGameTests.notes;

public class RondoFolioGameTests {
    private static List<Packet<?>> read(EncoreDuetGameTests.Gallery gallery, int who) {
        var player = gallery.players.get(who);
        gallery.drain(who);
        player.gameMode.useItem(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND);
        return gallery.drain(who);
    }

    private static void beat(GameTestHelper c, List<Packet<?>> packets, String cue, Float... pitches) {
        var played = notes(packets);
        c.assertValueEqual(played.stream().map(n -> n.getPitch()).toList(), List.of(pitches), "Captured source pitches");
        c.assertTrue(played.stream().allMatch(n -> n.getSound().equals(SoundEvents.NOTE_BLOCK_HARP))
            && particles(packets, ParticleTypes.WAX_ON).size() == 10 && particles(packets, ParticleTypes.END_ROD).size() == 1
            && overlays(packets).stream().anyMatch(s -> s.contains(cue)), "Printed instrument, five columns and cue " + cue);
    }

    @GameTest public void printCompletedRondoAndReadTransferredPhraseAfterReload(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Folio")) {
            var p = gallery.players.get(1);
            var friend = gallery.players.get(2);
            var box = p.blockPosition().above();
            var strip = new ReelStrip(CodaScorefoldGameTests.strip().swatch(), List.of(1, 1, 1));
            var sheet = new CodaScorefold(strip, true, List.of(3, 0, 3, 0)).paper();
            float launch = NoteBlock.getPitchFromNote(strip.swatch().mark().score().pitch().note);
            float recall = NoteBlock.getPitchFromNote(strip.swatch().mark().score().chart().note);
            p.level().setBlockAndUpdate(box, Blocks.JUKEBOX.defaultBlockState());
            p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
            fillRondo(gallery, 1, box);
            tapTrailBlock(p, box, Direction.SOUTH); // Meet
            tapTrailBlock(p, box, Direction.SOUTH); // Cross
            for (int i = 0; i < 4; i++) tapTrailBlock(p, box, Direction.DOWN);
            var blanks = new ItemStack(Items.PAPER, 2);
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem() == blanks && blanks.getCount() == 2, "Four beats cannot print");
            p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
            tapTrailBlock(p, box, Direction.DOWN); // Complete Cross
            tapTrailBlock(p, box, Direction.SOUTH); // Audition Return
            tapTrailBlock(p, box, Direction.DOWN); // Start Return, but print still contains Cross
            tapTrailBlock(p, box, Direction.NORTH); // solo
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem() == blanks, "Printing is paused in solo");
            p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
            tapTrailBlock(p, box, Direction.NORTH);
            var named = CommonsEvents.named(Items.PAPER, 1, "Player's note");
            p.setItemInHand(InteractionHand.MAIN_HAND, named);
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem() == named, "Custom paper is never consumed");
            var other = box.east(2);
            p.level().setBlockAndUpdate(other, Blocks.JUKEBOX.defaultBlockState());
            p.setItemInHand(InteractionHand.MAIN_HAND, blanks);
            tapTrailBlock(p, other, Direction.DOWN);
            tapTrailBlock(p, box, Direction.WEST);
            friend.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(friend, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem() == blanks && friend.getMainHandItem().getComponentsPatch().isEmpty(), "Exact reader, face and box");
            var jukebox = (JukeboxBlockEntity)p.level().getBlockEntity(box);
            jukebox.setTheItem(new ItemStack(Items.MUSIC_DISC_CAT));
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem() == blanks && jukebox.getTheItem().is(Items.MUSIC_DISC_CAT), "Pressing leaves disc and claim intact");
            jukebox.setTheItem(ItemStack.EMPTY);
            var inventory = p.getInventory();
            int spare = inventory.getFreeSlot();
            c.assertTrue(spare >= 0, "Fixture has room");
            while (inventory.getFreeSlot() >= 0) inventory.setItem(inventory.getFreeSlot(), new ItemStack(Items.STONE, 64));
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem() == blanks && blanks.getCount() == 2, "Full inventory leaves both blanks and claim");
            inventory.setItem(spare, ItemStack.EMPTY);
            tapTrailBlock(p, box, Direction.DOWN);
            var print = p.getMainHandItem();
            c.assertTrue(RondoFolio.read(print).refrain() == EscapementDial.Motion.CROSS &&
                inventory.getItem(spare).is(Items.PAPER) && inventory.getItem(spare).getCount() == 1, "One sheet became the completed Cross folio");
            var ops = p.level().registryAccess().createSerializationContext(NbtOps.INSTANCE);
            var gift = ItemStack.CODEC.parse(ops, ItemStack.CODEC.encodeStart(ops, print).getOrThrow()).getOrThrow();
            c.assertValueEqual(RondoFolio.read(gift), RondoFolio.read(print), "Save and reload preserve the complete portable score");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem().getComponentsPatch().isEmpty(), "Same finish cannot pay twice");
            for (var reader : List.of(p, friend)) {
                reader.setPos(reader.position().add(0, 4, 0));
                reader.setXRot(-85);
            }
            friend.setItemInHand(InteractionHand.MAIN_HAND, gift);
            beat(c, read(gallery, 2), "1/5 Cross • 5 + 4", launch, recall);
            beat(c, read(gallery, 2), "2/5 Return • 1 + 7", launch);
            p.setItemInHand(InteractionHand.MAIN_HAND, print);
            beat(c, read(gallery, 1), "1/5 Cross • 5 + 4", launch, recall);
            beat(c, read(gallery, 2), "3/5 Cross • 5 + 4", launch, recall);
            beat(c, read(gallery, 2), "4/5 Meet • 4 + 4", recall);
            beat(c, read(gallery, 2), "5/5 Cross • 5 + 4", launch, recall);
            beat(c, read(gallery, 2), "1/5 Cross • 5 + 4", launch, recall);
            friend.setShiftKeyDown(true);
            var rewind = read(gallery, 2);
            c.assertTrue(notes(rewind).isEmpty() && particles(rewind, ParticleTypes.END_ROD).isEmpty()
                && overlays(rewind).stream().anyMatch(s -> s.contains("Rewound • Next 1/5 Cross")), "Silent reader rewind");
            friend.setShiftKeyDown(false);
            beat(c, read(gallery, 2), "1/5 Cross • 5 + 4", launch, recall);
            beat(c, read(gallery, 1), "2/5 Return • 1 + 7", launch);
            p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
            for (int i = 0; i < 4; i++) tapTrailBlock(p, box, Direction.DOWN);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(RondoFolio.read(p.getMainHandItem()).refrain() == EscapementDial.Motion.RETURN, "Another finish earns a Return print");
        }
        c.succeed();
    }

    @GameTest public void newestFinishReplacesOutstandingPrintAndRearmingClearsIt(GameTestHelper c) {
        try (var gallery = new EncoreDuetGameTests.Gallery(c, "Edit")) {
            var p = gallery.players.get(1);
            var box = p.blockPosition().above();
            var sheet = new CodaScorefold(CodaScorefoldGameTests.strip(), false, List.of(1, 1, 1, 1)).paper();
            p.level().setBlockAndUpdate(box, Blocks.JUKEBOX.defaultBlockState());
            p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
            fillRondo(gallery, 1, box);
            for (int i = 0; i < 5; i++) tapTrailBlock(p, box, Direction.DOWN);
            tapTrailBlock(p, box, Direction.SOUTH);
            tapTrailBlock(p, box, Direction.SOUTH);
            for (int i = 0; i < 5; i++) tapTrailBlock(p, box, Direction.DOWN);
            p.setGameMode(GameType.CREATIVE);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER, 2));
            int spare = p.getInventory().getFreeSlot();
            tapTrailBlock(p, box, Direction.DOWN);
            var print = p.getMainHandItem();
            c.assertTrue(RondoFolio.read(print).refrain() == EscapementDial.Motion.CROSS && p.getInventory().getItem(spare).getCount() == 1,
                "Creative follows the existing one-sheet conversion");
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem().getComponentsPatch().isEmpty(), "No stockpiled claims");
            p.setItemInHand(InteractionHand.MAIN_HAND, sheet);
            for (int i = 0; i < 5; i++) tapTrailBlock(p, box, Direction.DOWN);
            p.setShiftKeyDown(true);
            tapTrailBlock(p, box, Direction.SOUTH);
            p.setShiftKeyDown(false);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            tapTrailBlock(p, box, Direction.DOWN);
            c.assertTrue(p.getMainHandItem().getComponentsPatch().isEmpty(), "Rearming clears the unprinted phrase");

            for (String field : List.of("Meet", "Cross", "Return", "refrain", "score")) {
                var tag = print.get(DataComponents.CUSTOM_DATA).copyTag();
                var payload = tag.getCompoundOrEmpty("infinity_rondo_folio_v1");
                if (field.equals("refrain")) payload.putString(field, "Other");
                else if (field.equals("score")) payload.getCompoundOrEmpty(field).getCompoundOrEmpty("strip").putInt("voice", 99);
                else payload.putIntArray(field, field.equals("Meet") ? new int[]{0, 0} : new int[]{6, 6});
                var bad = print.copy();
                bad.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
                c.assertTrue(RondoFolio.read(bad) == null, "Reject malformed " + field);
            }
            c.assertTrue(CodaScorefold.read(print) == null && RondoFolio.read(sheet) == null, "Distinct paper formats");
        }
        c.succeed();
    }
}
