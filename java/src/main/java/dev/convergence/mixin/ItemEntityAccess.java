package dev.convergence.mixin;

import java.util.UUID;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes ItemEntity pickup delay and target UUID for opt-in magnet filtering. */
@Mixin(ItemEntity.class)
public interface ItemEntityAccess {
    @Accessor("pickupDelay")
    int infinity$getPickUpDelay();

    @Accessor("target")
    UUID infinity$getTarget();
}
