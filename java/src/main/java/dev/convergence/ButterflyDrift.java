package dev.convergence;

import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.TrailParticleOption;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;

record ButterflyDrift(int bearing, boolean returned, boolean stamped) {
    ButterflyDrift(int bearing, boolean returned) {
        this(bearing, returned, false);
    }

    int recallNotch() {
        return (bearing + 4) % 8;
    }

    void draw(ServerPlayer reader, ItemFrame frame, boolean moving) {
        var right = StarPrint.frameRight(reader, frame);
        var origin = GalleryTrail.framePoint(frame);
        var tip = origin.add(SkyDial.ray(right, bearing).scale(.92))
            .add(frame.getDirection().getUnitVec3().scale(.18));
        var spread = SkyDial.ray(right, bearing + 2).scale(.085);
        for (int side : new int[]{-1, 1}) {
            var offset = spread.scale(side);
            var from = (returned ? tip : origin).add(offset);
            var to = (returned ? origin : tip).add(offset);
            if (moving) {
                int color = side > 0 ? 0xf4a9c7 : 0x82d9cc;
                GalleryTrail.spark(reader, new TrailParticleOption(to, color, 16), from);
            }
            GalleryTrail.spark(reader, ParticleTypes.END_ROD, to);
        }
        GalleryTrail.spark(reader, ParticleTypes.WAX_ON, returned ? origin : tip);
    }
}
