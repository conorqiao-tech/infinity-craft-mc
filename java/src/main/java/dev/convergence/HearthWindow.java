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
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Four panes above a note block, each cut to match the next lamp on a carried postcard. */
record HearthWindow(HearthPostcard card, ResourceKey<Level> dimension, BlockPos desk, int fitted, ShadowMosaic mosaic) {
    private static final AttachmentType<HearthWindow> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "hearth_window"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || p.isSpectator() || hand != InteractionHand.MAIN_HAND
                || hit.getDirection() == Direction.DOWN)
                return InteractionResult.PASS;
            if (level.getChunkSource().getChunkNow(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) == null)
                return InteractionResult.PASS;
            var held = p.getMainHandItem();
            var material = held.getItem();
            if ((material == Items.COPPER_INGOT || material == Items.GOLD_NUGGET || material == Items.IRON_NUGGET) && held.getComponentsPatch().isEmpty() && hit.getDirection() == Direction.UP)
                return project(p, hit.getBlockPos(), material);
            if (!level.getBlockState(hit.getBlockPos()).is(Blocks.NOTE_BLOCK)) return InteractionResult.PASS;
            if (held.is(Items.PAPER) && held.getComponentsPatch().isEmpty()
                && hit.getDirection() == Direction.UP && !p.isShiftKeyDown()) {
                var window = p.getAttached(ACTIVE);
                if (window != null && window.dimension.equals(level.dimension()) && window.desk.equals(hit.getBlockPos())
                    && window.mosaic != null && window.mosaic.melody().coda() != null && window.mosaic.melody().coda().complete()) {
                    if (CodaPostcard.canListen(p)) window.foldScore(p);
                    return InteractionResult.SUCCESS_SERVER;
                }
            }
            var card = HearthPostcard.read(held);
            if (card == null) return InteractionResult.PASS;
            if (CodaPostcard.canListen(p)) {
                var window = p.getAttached(ACTIVE);
                if (window == null || window.fitted == 4 || !window.card.equals(card)
                    || !window.dimension.equals(level.dimension()) || !window.desk.equals(hit.getBlockPos()))
                    window = new HearthWindow(card, level.dimension(), hit.getBlockPos().immutable(), 0, null);
                window.fit(p, hit.getDirection() != Direction.UP);
            }
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private void foldScore(ServerPlayer p) {
        var melody = mosaic.melody();
        var coda = melody.coda();
        if (coda.folded()) {
            ConcertStage.overlay(p, "Scorefold already kept • Restart with iron for another");
            return;
        }
        var score = new CodaScorefold(card.strip(), mosaic.dusk(), melody.panes());
        if (!StarPrint.inkSheet(p, score.paper())) {
            ConcertStage.overlay(p, "Make room for the spare paper, then fold again");
            return;
        }
        var finished = new MosaicMelody(melody.panes(), melody.nextBeat(), new PendulumCoda(coda.played(), true));
        p.setAttached(ACTIVE, new HearthWindow(card, dimension, desk, fitted, new ShadowMosaic(mosaic.dusk(), mosaic.lit(), finished)));
        ConcertStage.overlay(p, "Coda Scorefold kept • Use it in air to play • Sneak to read silently");
    }

    private static InteractionResult project(ServerPlayer p, BlockPos pos, Item material) {
        var window = p.getAttached(ACTIVE);
        var level = p.level();
        if (window == null || window.fitted != 4 || !window.dimension.equals(level.dimension())
            || level.getChunkSource().getChunkNow(window.desk.getX() >> 4, window.desk.getZ() >> 4) == null
            || !level.getBlockState(window.desk).is(Blocks.NOTE_BLOCK))
            return InteractionResult.PASS;
        if (material != Items.GOLD_NUGGET && (window.mosaic == null || window.mosaic.lit() != 4)) return InteractionResult.PASS;
        boolean atDesk = window.desk.equals(pos);
        if (material == Items.IRON_NUGGET && (window.mosaic.melody().panes().size() != 4
            || (!atDesk && window.mosaic.melody().coda() == null))) return InteractionResult.PASS;
        if (!atDesk && (window.mosaic == null || pos.getY() != window.desk.getY()
            || Math.abs(pos.getX() - window.desk.getX()) != 1 || Math.abs(pos.getZ() - window.desk.getZ()) != 1
            || !level.getBlockState(pos).is(Blocks.STONE))) return InteractionResult.PASS;
        if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
        ShadowMosaic next;
        if (material != Items.GOLD_NUGGET) {
            var mosaic = window.mosaic;
            var melody = material == Items.IRON_NUGGET ? mosaic.melody().tapCoda(p, window, pos) : mosaic.melody().tap(p, window, pos);
            next = new ShadowMosaic(mosaic.dusk(), 4, melody);
        } else if (atDesk) {
            next = new ShadowMosaic(p.isShiftKeyDown(), 0, MosaicMelody.EMPTY);
            next.show(p, window, "");
        } else next = window.mosaic.tap(p, window, pos);
        p.setAttached(ACTIVE, new HearthWindow(window.card, window.dimension, window.desk, 4, next));
        return InteractionResult.SUCCESS_SERVER;
    }

    private boolean twin(int pane) {
        return card.strip().canonNotes(3 - pane).size() == 2;
    }

    private void fit(ServerPlayer p, boolean choseTwin) {
        boolean correct = choseTwin == twin(fitted);
        int filled = correct ? fitted + 1 : fitted;
        p.setAttached(ACTIVE, new HearthWindow(card, dimension, desk, filled, null));
        if (correct) card.strip().soundCanon(p, 3 - fitted);
        draw(p, filled);
        String message;
        if (filled == 4) message = "Hearth Window complete • Use gold on the desk for a Dawn mosaic • Sneak for Dusk";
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
