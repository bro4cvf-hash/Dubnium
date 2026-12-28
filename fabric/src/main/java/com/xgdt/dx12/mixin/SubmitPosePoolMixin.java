package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.entity.SubmitPosePool;
import net.minecraft.client.renderer.SubmitNodeCollection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Wave 2E: routes frame-scoped {@link PoseStack.Pose#copy()} snapshots inside
 * {@link SubmitNodeCollection} through the render-thread {@link SubmitPosePool}
 * when {@link Dx12Config#isSubmitPosePool()} is enabled.
 *
 * <p>Do NOT hook {@link PoseStack.Pose#copy()} globally: {@link PoseStack#pushPose()}
 * retains the returned mutable {@link PoseStack.Pose} permanently inside its stack list,
 * which aliases and overwrites unrelated entities' submitted poses once the pool recycles
 * on the next frame (e.g. displaced mounts, floating helmets, or misplaced bows).
 */
@Mixin(SubmitNodeCollection.class)
public abstract class SubmitPosePoolMixin {

    @Redirect(
            method = {
                "submitFlame",
                "submitModel",
                "submitBlockModel",
                "submitBreakingBlockModel",
                "submitShapeOutline",
                "submitItem",
                "submitCustomGeometry"
            },
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/vertex/PoseStack$Pose;copy()Lcom/mojang/blaze3d/vertex/PoseStack$Pose;"
            ),
            remap = false)
    private PoseStack.Pose dx12_pooledPoseCopy(PoseStack.Pose pose) {
        if (Dx12Config.getInstance().isSubmitPosePool()) {
            PoseStack.Pose pooled = SubmitPosePool.tryCopy(pose);
            if (pooled != null) {
                return pooled;
            }
        }
        return pose.copy();
    }
}
