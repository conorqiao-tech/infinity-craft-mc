package dev.convergence;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.phys.Vec3;

final class NectarFlight {
    static final int STOPS = 3;

    private NectarFlight() {}

    static int notch(int root, int firstWing, int stop) {
        int first = firstWing == EchoBloom.CLOCKWISE ? 3 : 5;
        int offset = switch (stop) {
            case 0 -> 8 - first;
            case 1 -> first;
            case 2 -> 0;
            default -> throw new IllegalArgumentException("Invalid nectar stop " + stop);
        };
        return (root + offset) % 8;
    }

    static void draw(ServerPlayer reader, ItemFrame frame, int root, int firstWing, int visited) {
        var center = GalleryTrail.framePoint(frame);
        var right = StarPrint.frameRight(reader, frame);
        Vec3 bee = center;
        for (int i = 0; i < STOPS; i++) {
            Vec3 tip = center.add(SkyDial.ray(right, notch(root, firstWing, i)).scale(.43));
            GalleryTrail.spark(reader, ParticleTypes.WAX_ON, tip);
            if (i >= visited) continue;
            if (i > 0) {
                for (int dot = 1; dot <= 8; dot++)
                    GalleryTrail.spark(reader, ParticleTypes.FALLING_NECTAR, bee.lerp(tip, dot / 9.0));
            }
            bee = tip;
        }
        GalleryTrail.spark(reader, new DustParticleOptions(0xffba37, 1.35f), bee);
        GalleryTrail.spark(reader, ParticleTypes.END_ROD, bee.add(right.scale(-.052)).add(0, .055, 0));
        GalleryTrail.spark(reader, ParticleTypes.END_ROD, bee.add(right.scale(.052)).add(0, .055, 0));
    }
}
