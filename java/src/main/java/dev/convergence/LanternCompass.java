package dev.convergence;

import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** A four-turn chart in world coordinates. Tapping a wrong pad never rotates the needle. */
record LanternCompass(CanonLanterns canon, int steps, Direction heading) {
    private static final AttachmentType<LanternCompass> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "lantern_compass"));

    static void start(ServerPlayer player, CanonLanterns canon) {
        clear(player);
        new LanternCompass(canon, 0, Direction.NORTH).show(player, "");
    }

    static void setActiveForTest(ServerPlayer player, LanternCompass route) {
        player.setAttached(ACTIVE, route);
    }

    static void clear(ServerPlayer player) {
        player.removeAttached(ACTIVE);
        LanternWaypoint.clear(player);
    }

    static InteractionResult tapStone(ServerPlayer player, BlockPos pos) {
        var held = player.getMainHandItem();
        if (!held.is(Items.COMPASS) || !held.getComponentsPatch().isEmpty()) return InteractionResult.PASS;
        var route = player.getAttached(ACTIVE);
        if (route == null || !route.canon.score().dimension().equals(player.level().dimension())) return InteractionResult.PASS;
        var desk = route.canon.score().desk();
        if (desk.getY() != pos.getY() || desk.distManhattan(pos) != 1) return InteractionResult.PASS;
        if (player.level().getChunkSource().getChunkNow(desk.getX() >> 4, desk.getZ() >> 4) == null) return InteractionResult.PASS;
        if (!player.level().getBlockState(desk).is(Blocks.NOTE_BLOCK)) {
            CanonLanterns.clear(player);
            return InteractionResult.PASS;
        }
        if (CodaPostcard.canListen(player)) {
            var target = route.turn(route.heading, route.steps);
            if (desk.relative(target).equals(pos)) {
                route.canon.sound(player, route.steps);
                new LanternCompass(route.canon, route.steps + 1, target).show(player, "");
            } else route.show(player, "Try again • ");
        }
        return InteractionResult.SUCCESS_SERVER;
    }

    Direction turn(Direction from, int beat) {
        return canon.notes(beat).size() == 1 ? from.getCounterClockWise() : from.getClockWise();
    }

    private static Vec3 point(Vec3 center, Direction dir, double length) {
        return center.add(dir.getStepX() * length, 0, dir.getStepZ() * length);
    }

    private void show(ServerPlayer player, String prefix) {
        var center = Vec3.atBottomCenterOf(canon.score().desk()).add(0, 1.22, 0);
        for (var dir : Direction.Plane.HORIZONTAL)
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, point(center, dir, .47));
        var previous = Direction.NORTH;
        for (int beat = 0; beat < steps; beat++) {
            var next = turn(previous, beat);
            var ink = new DustParticleOptions(canon.notes(beat).size() == 1 ? 0xffb456 : 0x63eee4, .65f);
            var origin = center.add(0, beat * .035, 0);
            for (int dot = 0; dot <= 6; dot++)
                GalleryTrail.spark(player, ink, point(origin, previous, .4).lerp(point(origin, next, .4), dot / 6.0));
            previous = next;
        }
        GalleryTrail.spark(player, ParticleTypes.END_ROD, point(center, heading, .47));
        if (steps == 4) {
            clear(player);
            LanternWaypoint.unlock(player, this);
            ConcertStage.overlay(player, "Lantern Compass complete • Final bearing: " + heading.getName() + " • Spyglass: survey the route");
        } else {
            player.setAttached(ACTIVE, this);
            String hint = canon.notes(steps).size() == 1 ? "Amber: turn left" : "Soul: turn right";
            ConcertStage.overlay(player, prefix + "Turn " + (steps + 1) + "/4 • Facing " + heading.getName()
                + " • " + hint + " • Tap the stone on that side");
        }
    }
}
