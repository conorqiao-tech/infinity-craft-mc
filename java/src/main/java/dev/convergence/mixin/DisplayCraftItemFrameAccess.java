package dev.convergence.mixin;

import net.minecraft.world.entity.decoration.ItemFrame;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ItemFrame.class)
public interface DisplayCraftItemFrameAccess {
    @Accessor("fixed")
    boolean infinity$isFixed();
}
