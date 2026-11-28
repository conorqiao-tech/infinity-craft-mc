package dev.convergence;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;

final class EchoBloom {
    static final int SEED = 1, CLOCKWISE = 2, COUNTERCLOCKWISE = 4, FULL = 7;

    private EchoBloom() {}

    static int root(Skyprint print) {
        return 2 - 2 * Integer.compare(print.chart().note, print.pitch().note);
    }

    static int petal(int root, int notch) {
        return switch (Math.floorMod(notch - root, 8)) {
            case 0 -> SEED;
            case 3 -> CLOCKWISE;
            case 5 -> COUNTERCLOCKWISE;
            default -> 0;
        };
    }

    static String hint(int root, int opened) {
        int clockwise = (root + 3) % 8;
        int counter = (root + 5) % 8;
        return switch (opened) {
            case 0 -> "Plant the seed at notch " + root;
            case SEED -> "Choose notch " + clockwise + " or " + counter;
            case SEED | CLOCKWISE -> "Open the last petal at notch " + counter;
            case SEED | COUNTERCLOCKWISE -> "Open the last petal at notch " + clockwise;
            default -> "All three petals open";
        };
    }

    static void draw(ServerPlayer reader, ItemFrame frame, Skyprint print, int opened) {
        var center = GalleryTrail.framePoint(frame);
        var right = StarPrint.frameRight(reader, frame);
        int root = root(print);
        for (int offset : new int[]{0, 3, 5}) {
            int notch = (root + offset) % 8;
            var axis = SkyDial.ray(right, notch);
            if ((opened & petal(root, notch)) == 0) {
                GalleryTrail.spark(reader, ParticleTypes.END_ROD, center.add(axis.scale(.43)));
                continue;
            }
            var cross = SkyDial.ray(right, notch + 2);
            int color = offset == 0 ? 0xf5cb69 : offset == 3 ? 0xf4a9c7 : 0x82d9cc;
            var dust = new DustParticleOptions(color, .8f);
            for (int i = 0; i < 14; i++) {
                double angle = 2 * Math.PI * i / 14;
                GalleryTrail.spark(reader, dust, center.add(axis.scale(.22 * (1 - Math.cos(angle))))
                    .add(cross.scale(.11 * Math.sin(angle))));
            }
        }
    }
}
