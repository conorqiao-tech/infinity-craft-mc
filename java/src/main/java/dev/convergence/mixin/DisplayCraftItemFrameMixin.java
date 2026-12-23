package dev.convergence.mixin;

import dev.convergence.DisplayCraft;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ItemFrame.class)
public abstract class DisplayCraftItemFrameMixin {
    @Unique
    private boolean infinity$loading;

    @Inject(
        method = "hurtServer(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;F)Z",
        at = @At("HEAD"),
        cancellable = true
    )
    private void infinity$blockWaxedDamage(
        ServerLevel level,
        DamageSource source,
        float amount,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (DisplayCraft.shouldBlockFrameDamage((ItemFrame) (Object) this, source)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(
        method = "move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private void infinity$blockWaxedMove(MoverType type, Vec3 movement, CallbackInfo ci) {
        if (DisplayCraft.isWaxProtected((ItemFrame) (Object) this)) {
            ci.cancel();
        }
    }

    @Inject(method = "push(DDD)V", at = @At("HEAD"), cancellable = true)
    private void infinity$blockWaxedPush(double dx, double dy, double dz, CallbackInfo ci) {
        if (DisplayCraft.isWaxProtected((ItemFrame) (Object) this)) {
            ci.cancel();
        }
    }

    @Inject(method = "survives()Z", at = @At("HEAD"), cancellable = true)
    private void infinity$keepWaxedSurviving(CallbackInfoReturnable<Boolean> cir) {
        if (DisplayCraft.isWaxProtected((ItemFrame) (Object) this)) {
            cir.setReturnValue(true);
        }
    }

    @Inject(
        method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
        at = @At("HEAD")
    )
    private void infinity$beginFrameLoad(ValueInput input, CallbackInfo ci) {
        this.infinity$loading = true;
    }

    @Inject(
        method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
        at = @At("TAIL")
    )
    private void infinity$finishFrameLoad(ValueInput input, CallbackInfo ci) {
        this.infinity$loading = false;
        DisplayCraft.onFrameLoaded((ItemFrame) (Object) this);
    }

    @Inject(
        method = "setItem(Lnet/minecraft/world/item/ItemStack;Z)V",
        at = @At("HEAD")
    )
    private void infinity$clearStaleWaxOnRefill(ItemStack stack, boolean updateNeighbors, CallbackInfo ci) {
        if (!this.infinity$loading) {
            DisplayCraft.onFrameItemReplacing((ItemFrame) (Object) this, stack);
        }
    }

    @Inject(
        method = "setItem(Lnet/minecraft/world/item/ItemStack;Z)V",
        at = @At("TAIL")
    )
    private void infinity$resetEmptyManagedFrame(ItemStack stack, boolean updateNeighbors, CallbackInfo ci) {
        if (!this.infinity$loading) {
            DisplayCraft.onFrameItemChanged((ItemFrame) (Object) this);
        }
    }
}
