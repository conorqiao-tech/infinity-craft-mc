package dev.convergence;

import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Four panes above a note block, each cut to match the next lamp on a carried postcard. */
record HearthWindow(HearthPostcard card, ResourceKey<Level> dimension, BlockPos desk, int fitted) {
    private static final AttachmentType<HearthWindow> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "hearth_window"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || p.isSpectator() || hand != InteractionHand.MAIN_HAND
                || hit.getDirection() == Direction.DOWN || !level.getBlockState(hit.getBlockPos()).is(Blocks.NOTE_BLOCK))
                return InteractionResult.PASS;
            var card = HearthPostcard.read(p.getMainHandItem());
            if (card == null) return InteractionResult.PASS;
            if (CodaPostcard.canListen(p)) {
                var window = p.getAttached(ACTIVE);
                if (window == null || window.fitted == 4 || !window.card.equals(card)
                    || !window.dimension.equals(level.dimension()) || !window.desk.equals(hit.getBlockPos()))
                    window = new HearthWindow(card, level.dimension(), hit.getBlockPos().immutable(), 0);
                window.fit(p, hit.getDirection() != Direction.UP);
            }
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private boolean twin(int pane) {
        return card.strip().canonNotes(3 - pane).size() == 2;
    }

    private void fit(ServerPlayer p, boolean choseTwin) {
        boolean correct = choseTwin == twin(fitted);
        int filled = correct ? fitted + 1 : fitted;
        p.setAttached(ACTIVE, new HearthWindow(card, dimension, desk, filled));
        if (correct) card.strip().soundCanon(p, 3 - fitted);
        draw(p, filled);
        String message;
        if (filled == 4) message = "Hearth Window complete • Four panes lit • Tap to play again";
        else if (!correct) message = "Try this pane again • " + (twin(filled) ? "Twin lamp: tap a side" : "Single lamp: tap the top");
        else message = "Hearth Window • " + filled + "/4 panes lit • Match the next lamp";
        ConcertStage.overlay(p, message);
    }

    private void draw(ServerPlayer p, int filled) {
        var facing = p.getDirection().getClockWise();
        var right = new Vec3(facing.getStepX(), 0, facing.getStepZ());
        var middle = Vec3.atCenterOf(desk).add(0, 1.35, 0);
        for (int pane = 0; pane < 4; pane++) {
            var center = middle.add(right.scale(pane % 2 == 0 ? -.17 : .17)).add(0, pane < 2 ? .17 : -.17, 0);
            int color = pane >= filled ? 0x656d80 : twin(pane) ? 0x55d6ca : 0xffbb62;
            var glass = new DustParticleOptions(color, .65f);
            GalleryTrail.spark(p, glass, center.add(0, .13, 0));
            GalleryTrail.spark(p, glass, center.add(right.scale(.13)));
            GalleryTrail.spark(p, glass, center.add(0, -.13, 0));
            GalleryTrail.spark(p, glass, center.subtract(right.scale(.13)));
            if (pane < filled) {
                if (twin(pane)) {
                    GalleryTrail.spark(p, ParticleTypes.WAX_ON, center.add(right.scale(.045)));
                    GalleryTrail.spark(p, ParticleTypes.WAX_ON, center.subtract(right.scale(.045)));
                } else GalleryTrail.spark(p, ParticleTypes.WAX_ON, center);
            }
        }
        if (filled == 4) GalleryTrail.spark(p, ParticleTypes.END_ROD, middle);
    }
}
