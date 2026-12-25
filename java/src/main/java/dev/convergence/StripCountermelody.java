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
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

record StripCountermelody(ResourceKey<Level> dimension, BlockPos desk, ReelStrip strip, int solved) {
    private static final AttachmentType<StripCountermelody> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "strip_countermelody"));

    static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!(player instanceof ServerPlayer p) || p.isSpectator() || hand != InteractionHand.MAIN_HAND
                || hit.getDirection() != Direction.UP) return InteractionResult.PASS;
            if (level.getChunkSource().getChunkNow(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) == null) return InteractionResult.PASS;
            var held = p.getMainHandItem();
            if (held.is(Items.SPYGLASS) || held.is(Items.BRUSH) || held.is(Items.GLOWSTONE_DUST))
                return LanternWaypoint.tap(p, hit.getBlockPos());
            var block = level.getBlockState(hit.getBlockPos());
            if (block.is(Blocks.STONE)) return LanternCompass.tapStone(p, hit.getBlockPos());
            if (!block.is(Blocks.NOTE_BLOCK)) return InteractionResult.PASS;
            if (held.is(Items.PAPER) && held.getComponentsPatch().isEmpty())
                return LanternWaypoint.tap(p, hit.getBlockPos());
            var sheet = ReelStrip.read(held);
            if (sheet != null) {
                if (CodaPostcard.canListen(p)) {
                    var round = new StripCountermelody(level.dimension(), hit.getBlockPos().immutable(), sheet, 0);
                    CanonLanterns.clear(p);
                    p.setAttached(ACTIVE, round);
                    round.draw(p);
                    round.prompt(p, "");
                }
                return InteractionResult.SUCCESS_SERVER;
            }
            var round = p.getAttached(ACTIVE);
            if (round == null) return CanonLanterns.tap(p, hit.getBlockPos());
            if (!round.dimension.equals(level.dimension()) || !round.desk.equals(hit.getBlockPos()))
                return InteractionResult.PASS;
            int choice = round.chosenPin(held);
            if (choice < 0) return InteractionResult.PASS;
            if (CodaPostcard.canListen(p)) round.answer(p, choice);
            return InteractionResult.SUCCESS_SERVER;
        });
    }

    private int chosenPin(ItemStack stack) {
        if (!stack.getComponentsPatch().isEmpty()) return -1;
        var swatch = strip.swatch();
        if (stack.is(Items.FEATHER)) return swatch.mark().bearing();
        if (stack.is(Items.INK_SAC)) return swatch.mark().recall();
        return stack.is(Items.GLOW_INK_SAC) ? swatch.flowerNotch() : -1;
    }

    private void prompt(ServerPlayer p, String prefix) {
        var printed = strip.swatch().pinName(strip.pins().get(solved));
        ConcertStage.overlay(p, prefix + "Beat " + (solved + 1) + "/3 • Print: " + printed
            + " • Swap launch ↔ recall, keep chords • Feather / ink / glow ink");
    }

    private void answer(ServerPlayer p, int choice) {
        if (choice != strip.opposite(strip.pins().get(solved))) {
            draw(p);
            prompt(p, "Try again • ");
            return;
        }
        strip.swatch().sound(p, choice);
        var next = new StripCountermelody(dimension, desk, strip, solved + 1);
        next.draw(p);
        if (next.solved == strip.pins().size()) {
            p.removeAttached(ACTIVE);
            CanonLanterns.unlock(p, next);
            ConcertStage.overlay(p, "Countermelody complete • " + String.join(" · ", strip.pins().stream()
                .map(pin -> strip.swatch().pinName(strip.opposite(pin))).toList()) + " • Tap with a clock for Canon Lanterns");
        } else {
            p.setAttached(ACTIVE, next);
            next.prompt(p, "");
        }
    }

    private void draw(ServerPlayer p) {
        var center = Vec3.atBottomCenterOf(desk).add(0, 1.14, 0);
        double yaw = Math.toRadians(p.getYRot());
        var across = new Vec3(-Math.cos(yaw), 0, -Math.sin(yaw));
        var away = new Vec3(-Math.sin(yaw), 0, Math.cos(yaw));
        var print = new DustParticleOptions(strip.swatch().sun() ? 0xffbf58 : 0x5cdace, .65f);
        var answer = new DustParticleOptions(0xc6a1ff, .8f);
        for (int col = 0; col < strip.pins().size(); col++) {
            var column = center.add(across.scale((col - 1) * .32));
            int pin = strip.pins().get(col);
            punch(p, print, column.add(away.scale(.23)), away, pin);
            if (col < solved) punch(p, answer, column.add(away.scale(-.23)), away, strip.opposite(pin));
            if (col == solved || solved == 3) GalleryTrail.spark(p, ParticleTypes.END_ROD, column);
        }
    }

    private void punch(ServerPlayer p, DustParticleOptions ink, Vec3 center, Vec3 away, int pin) {
        var mark = strip.swatch().mark();
        if (pin != mark.recall()) GalleryTrail.spark(p, ink, center.add(away.scale(.075)));
        if (pin != mark.bearing()) GalleryTrail.spark(p, ink, center.add(away.scale(-.075)));
    }
}
