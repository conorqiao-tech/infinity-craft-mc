package dev.convergence.mixin;

import net.minecraft.world.entity.decoration.ArmorStand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ArmorStand.class)
public interface DisplayCraftArmorStandAccess {
    @Accessor("disabledSlots")
    int infinity$disabledSlots();
}
