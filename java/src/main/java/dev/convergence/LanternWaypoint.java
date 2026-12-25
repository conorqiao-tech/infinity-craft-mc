package dev.convergence;

import java.util.ArrayList;
import java.util.List;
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

/** Survey the four compass bearings as consecutive steps, then brush their endpoint. */
record LanternWaypoint(LanternCompass route, int surveyed, int homeLights, boolean printed) {
    private static final AttachmentType<LanternWaypoint> ACTIVE =
        AttachmentRegistry.create(Identifier.fromNamespaceAndPath("convergence", "lantern_waypoint"));

    static void unlock(ServerPlayer player, LanternCompass route) {
        player.setAttached(ACTIVE, new LanternWaypoint(route, 0, 0, false));
    }

    static void setSurveyedForTest(ServerPlayer player, LanternCompass route, int surveyed) {
        player.setAttached(ACTIVE, new LanternWaypoint(route, surveyed, 0, false));
    }

    static void clear(ServerPlayer player) {
        player.removeAttached(ACTIVE);
    }

    static InteractionResult tap(ServerPlayer player, BlockPos pos) {
        var survey = player.getAttached(ACTIVE);
        if (survey == null || !survey.route.canon().score().dimension().equals(player.level().dimension()))
            return InteractionResult.PASS;
        var desk = survey.route.canon().score().desk();
        if (desk.getY() != pos.getY() || Math.abs(pos.getX() - desk.getX()) > 2
            || Math.abs(pos.getZ() - desk.getZ()) > 2
            || player.level().getChunkSource().getChunkNow(desk.getX() >> 4, desk.getZ() >> 4) == null
            || player.level().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null)
            return InteractionResult.PASS;
        if (!player.level().getBlockState(desk).is(Blocks.NOTE_BLOCK)) {
            CanonLanterns.clear(player);
            return InteractionResult.PASS;
        }
        var held = player.getMainHandItem();
        if (!held.getComponentsPatch().isEmpty()) return InteractionResult.PASS;
        if (held.is(Items.SPYGLASS) && pos.equals(desk)) {
            if (CodaPostcard.canListen(player)) survey.sight(player);
        } else if (held.is(Items.BRUSH) && survey.surveyed == 4 && isMarker(player, desk, pos)) {
            if (CodaPostcard.canListen(player)) survey.mark(player, pos);
        } else if (held.is(Items.GLOWSTONE_DUST) && survey.surveyed == 5 && survey.homeLights < 4) {
            return survey.lightHomeward(player, pos);
        } else if (held.is(Items.PAPER) && pos.equals(desk) && survey.homeLights == 4) {
            if (survey.printed) {
                ConcertStage.overlay(player, "Card already stamped • Survey again to print another");
            } else if (CodaPostcard.canListen(player)) {
                var card = new HearthPostcard(survey.route.canon().score().strip());
                if (StarPrint.inkSheet(player, card.paper())) {
                    player.setAttached(ACTIVE, new LanternWaypoint(survey.route, survey.surveyed, 4, true));
                    ConcertStage.overlay(player, "Hearth Postcard stamped • Use in air to play • Sneak to view");
                } else ConcertStage.overlay(player, "Make room for the spare paper, then stamp again");
            }
        } else return InteractionResult.PASS;
        return InteractionResult.SUCCESS_SERVER;
    }

    private static boolean isMarker(ServerPlayer player, BlockPos desk, BlockPos pos) {
        if (desk.equals(pos)) return true;
        int x = Math.abs(pos.getX() - desk.getX()), z = Math.abs(pos.getZ() - desk.getZ());
        return desk.getY() == pos.getY() && (x == 0 || x == 2) && (z == 0 || z == 2)
            && player.level().getBlockState(pos).is(Blocks.STONE);
    }

    private void sight(ServerPlayer player) {
        int beat = surveyed >= 4 ? 0 : surveyed;
        Direction bearing = Direction.NORTH;
        for (int i = 0; i <= beat; i++) bearing = route.turn(bearing, i);
        route.canon().sound(player, beat);
        if (beat < 3) plot(player, beat + 1);
        player.setAttached(ACTIVE, new LanternWaypoint(route, beat + 1, 0, false));
        ConcertStage.overlay(player, "Step " + (beat + 1) + "/4 • One block " + bearing.getName()
            + (beat == 3 ? " • Chart folded • Brush the endpoint, or survey again" : " • Tap the desk for the next step"));
    }

    private List<BlockPos> footprints() {
        var path = new ArrayList<BlockPos>(5);
        path.add(route.canon().score().desk());
        var bearing = Direction.NORTH;
        for (int beat = 0; beat < 4; beat++) {
            bearing = route.turn(bearing, beat);
            path.add(path.getLast().relative(bearing));
        }
        return path;
    }

    private void mark(ServerPlayer player, BlockPos marker) {
        var path = footprints();
        var end = path.getLast();
        if (!end.equals(marker)) {
            ConcertStage.overlay(player, "Try another marker • Spyglass: survey the four steps again");
            return;
        }
        plot(player, 4);
        var center = Vec3.atBottomCenterOf(end).add(0, 1.18, 0);
        for (int i = 0; i < 12; i++) {
            double angle = i * Math.PI / 6;
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, center.add(.32 * Math.cos(angle), 0, .32 * Math.sin(angle)));
        }
        player.setAttached(ACTIVE, new LanternWaypoint(route, 5, 0, false));
        ConcertStage.overlay(player, "Lantern Waypoint sealed • Glowstone: retrace the path • " + returnClue(path, 3));
    }

    private static String returnClue(List<BlockPos> path, int beat) {
        var delta = path.get(beat + 1).subtract(path.get(beat));
        var outward = Direction.getNearest(delta, Direction.NORTH);
        return "Outward step " + (beat + 1) + " went " + outward.getName();
    }

    private InteractionResult lightHomeward(ServerPlayer player, BlockPos pos) {
        var path = footprints();
        int beat = 3 - homeLights;
        if (path.get(beat + 1).distManhattan(pos) != 1
            || !(pos.equals(path.getFirst()) || player.level().getBlockState(pos).is(Blocks.STONE)))
            return InteractionResult.PASS;
        if (!CodaPostcard.canListen(player)) return InteractionResult.SUCCESS_SERVER;
        if (!pos.equals(path.get(beat))) {
            ConcertStage.overlay(player, "Try another step • " + returnClue(path, beat));
            return InteractionResult.SUCCESS_SERVER;
        }
        route.canon().sound(player, beat);
        for (int i = 3; i >= beat; i--) {
            var lamp = Vec3.atBottomCenterOf(path.get(i)).add(0, 1.25, 0);
            var flame = route.canon().notes(i).size() == 1 ? ParticleTypes.FLAME : ParticleTypes.SOUL_FIRE_FLAME;
            GalleryTrail.spark(player, flame, lamp);
            for (int side : new int[]{-1, 1})
                GalleryTrail.spark(player, ParticleTypes.WAX_ON, lamp.add(.09 * side, -.1, 0));
        }
        player.setAttached(ACTIVE, new LanternWaypoint(route, surveyed, homeLights + 1, false));
        ConcertStage.overlay(player, beat == 0 ? "Homeward Lights complete • Tap the desk with plain paper for a Hearth Postcard"
            : "Homeward light " + (homeLights + 1) + "/4 • " + returnClue(path, beat - 1));
        return InteractionResult.SUCCESS_SERVER;
    }

    private void plot(ServerPlayer player, int steps) {
        var point = Vec3.atBottomCenterOf(route.canon().score().desk()).add(0, 1.35, 0);
        Direction bearing = Direction.NORTH;
        for (int i = 0; i < steps; i++) {
            bearing = route.turn(bearing, i);
            var next = point.add(.19 * bearing.getStepX(), .025, .19 * bearing.getStepZ());
            var ink = new DustParticleOptions(route.canon().notes(i).size() == 1 ? 0xffbc6c : 0x65ddd3, .55f);
            for (int dot = 1; dot <= 4; dot++) GalleryTrail.spark(player, ink, point.lerp(next, dot / 4.0));
            point = next;
        }
        GalleryTrail.spark(player, ParticleTypes.END_ROD, point);
    }
}
