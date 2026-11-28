package dev.convergence;

import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;

final class OrbitEcho {
    private OrbitEcho() {}

    static String pitchShape(Skyprint print) {
        int change = Integer.compare(print.chart().note, print.pitch().note);
        return switch (change) { case 1 -> "rise"; case -1 -> "fall"; default -> "level"; };
    }

    static String selection(ItemFrame frame) {
        return switch (Math.floorMod(frame.getRotation(), 8)) { case 0 -> "rise"; case 2 -> "level"; case 4 -> "fall"; default -> ""; };
    }

    static void draw(ServerPlayer player, ItemFrame frame, Skyprint print, boolean joined) {
        var center = GalleryTrail.framePoint(frame);
        var right = StarPrint.frameRight(player, frame);
        int change = Integer.compare(print.chart().note, print.pitch().note);
        var start = center.add(right.scale(-.32)).add(0, -.15 * change, 0);
        var end = center.add(right.scale(.32)).add(0, .15 * change, 0);
        // A diamond is the satellite note; a square is home. Both can be read with sound off.
        for (int i = 0; i < 4; i++) {
            GalleryTrail.spark(player, ParticleTypes.END_ROD, start.add(SkyDial.ray(right, i * 2).scale(.07)));
            GalleryTrail.spark(player, ParticleTypes.WAX_ON, end.add(SkyDial.ray(right, 1 + i * 2).scale(.07)));
        }
        if (joined) {
            for (int i = 1; i < 12; i++)
                GalleryTrail.spark(player, ParticleTypes.ELECTRIC_SPARK, start.lerp(end, i / 12.0));
        }
    }
}
