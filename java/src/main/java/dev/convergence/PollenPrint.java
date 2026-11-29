package dev.convergence;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;

final class PollenPrint {
    private PollenPrint() {}

    static String hint(int root, int wings) {
        int rose = (root + 3) % 8;
        int mint = (root + 5) % 8;
        return switch (wings) {
            case 0 -> "Press rose at " + rose + " or mint at " + mint;
            case EchoBloom.CLOCKWISE -> "Add mint at notch " + mint;
            case EchoBloom.COUNTERCLOCKWISE -> "Add rose at notch " + rose;
            default -> "Butterfly complete • Choose a notch and use a feather";
        };
    }

    static void draw(ServerPlayer reader, ItemFrame frame, int wings) {
        var center = GalleryTrail.framePoint(frame);
        var right = StarPrint.frameRight(reader, frame);
        for (int wing : new int[]{EchoBloom.CLOCKWISE, EchoBloom.COUNTERCLOCKWISE}) {
            if ((wings & wing) == 0) continue;
            int side = wing == EchoBloom.CLOCKWISE ? 1 : -1;
            var ink = new DustParticleOptions(side == 1 ? 0xf4a9c7 : 0x82d9cc, .74f);
            for (int i = 0; i < 22; i++) {
                double angle = 2 * Math.PI * i / 22;
                // Narrow the outline at its waist to separate the two lobes.
                double height = Math.sin(angle);
                double width = (.16 + .10 * Math.abs(height) + .025 * height) * (1 - Math.cos(angle));
                GalleryTrail.spark(reader, ink, center.add(right.scale(side * width)).add(0, .32 * height, 0));
            }
        }
        if (wings == (EchoBloom.CLOCKWISE | EchoBloom.COUNTERCLOCKWISE)) {
            for (int i = -2; i <= 2; i++)
                GalleryTrail.spark(reader, ParticleTypes.WAX_ON, center.add(0, i * .055, 0));
        }
    }
}
