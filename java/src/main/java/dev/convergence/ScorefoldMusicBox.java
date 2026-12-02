package dev.convergence;

import java.lang.ref.WeakReference;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.JukeboxBlock;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.phys.Vec3;

/** A reader trims a private loop while the physical jukebox stays available for discs. */
record ScorefoldMusicBox(WeakReference<JukeboxBlockEntity> box, CodaScorefold score, int first, int last, int next) {
    private static final AttachmentType<ScorefoldMusicBox> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "scorefold_music_box"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || p.isSpectator() || hand != InteractionHand.MAIN_HAND
                || !p.getMainHandItem().is(Items.PAPER)
                || !(level.getBlockEntity(hit.getBlockPos()) instanceof JukeboxBlockEntity target))
                return InteractionResult.PASS;
            var held = CodaScorefold.read(p.getMainHandItem());
            if (held == null) return InteractionResult.PASS;
            // Passing a scorefold click through to an occupied jukebox would eject its disc.
            if (!target.getTheItem().isEmpty() || target.getBlockState().getValue(JukeboxBlock.HAS_RECORD)) {
                ConcertStage.overlay(p, "Use an empty jukebox for the Scorefold Music Box");
                return InteractionResult.SUCCESS_SERVER;
            }
            var current = p.getAttached(ACTIVE);
            boolean loaded = current != null && current.box.get() == target && current.score.equals(held);
            Direction face = hit.getDirection();
            if (face != Direction.UP && (!loaded || (face != Direction.WEST && face != Direction.EAST)))
                return InteractionResult.PASS;
            if (!CodaPostcard.canListen(p)) return InteractionResult.SUCCESS_SERVER;
            int played = -1;
            if (!loaded || (face == Direction.UP && p.isShiftKeyDown())) {
                current = new ScorefoldMusicBox(new WeakReference<>(target), held, 0, PendulumCoda.SWINGS - 1, 0);
            } else if (face == Direction.UP) {
                played = current.next;
                held.soundPanel(p, played);
                int following = played == current.last ? current.first : played + 1;
                current = new ScorefoldMusicBox(current.box, held, current.first, current.last, following);
            } else if (current.first < current.last) {
                int first = current.first + (face == Direction.WEST ? 1 : 0);
                int last = current.last - (face == Direction.EAST ? 1 : 0);
                current = new ScorefoldMusicBox(current.box, held, first, last, first);
            }
            p.setAttached(ACTIVE, current);
            current.show(p, hit.getBlockPos(), played);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private void show(ServerPlayer player, BlockPos pos, int played) {
        var center = Vec3.atCenterOf(pos).add(0, .82, 0);
        var brass = new DustParticleOptions(0xe7ba68, .70f);
        var shaded = new DustParticleOptions(0x796a53, .55f);
        // Two circular end caps on a west-east axle, with one indexed pin per panel.
        for (int end : new int[]{-1, 1}) {
            for (int mark = 0; mark < 8; mark++) {
                double angle = mark * Math.PI / 4;
                GalleryTrail.spark(player, brass, center.add(end * .48, .14 * Math.cos(angle), .14 * Math.sin(angle)));
            }
        }
        for (int panel = 0; panel < PendulumCoda.SWINGS; panel++) {
            var pin = center.add((panel - 3) * .13, .14, 0);
            boolean included = panel >= first && panel <= last;
            GalleryTrail.spark(player, included ? brass : shaded, pin);
            if (included) GalleryTrail.spark(player, ParticleTypes.WAX_ON, pin.add(0, .055, 0));
            if (panel == played) GalleryTrail.spark(player, ParticleTypes.END_ROD, pin.add(0, .17, 0));
            if (panel == next) GalleryTrail.spark(player, ParticleTypes.GLOW, pin.add(0, -.23, -.17));
        }
        String playedCue = played < 0 ? "" : " • Played " + (played + 1) + "/7 " + score.corner(played);
        String seam = played == last ? (first == last ? " • Again" : " • Wrap") : "";
        ConcertStage.overlay(player, "Music Box • Loop " + (first + 1) + "–" + (last + 1) + playedCue
            + " • Next " + (next + 1) + "/7 " + score.corner(next) + seam);
    }
}
