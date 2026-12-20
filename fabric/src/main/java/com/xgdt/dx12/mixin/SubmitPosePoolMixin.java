package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.entity.SubmitPosePool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 2E: routes {@link PoseStack.Pose#copy()} through the render-thread
 * {@link SubmitPosePool} when {@link Dx12Config#isSubmitPosePool()} is enabled.
 */
@Mixin(PoseStack.Pose.class)
public abstract class SubmitPosePoolMixin {

    @Inject(
            method = "copy()Lcom/mojang/blaze3d/vertex/PoseStack$Pose;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_pooledPoseCopy(CallbackInfoReturnable<PoseStack.Pose> cir) {
        if (!Dx12Config.getInstance().isSubmitPosePool()) {
            return;
        }
        PoseStack.Pose pooled = SubmitPosePool.tryCopy((PoseStack.Pose) (Object) this);
        if (pooled != null) {
            cir.setReturnValue(pooled);
        }
    }
}
