package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.GpuEntityConfig;
import com.xgdt.dx12.entity.GpuEntityManager;
import java.util.List;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ShadowFeatureRenderer;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks MC 26.2 {@link ShadowFeatureRenderer} to capture entity blob shadow quads
 * into {@link GpuEntityManager} for single-draw instanced rendering.
 *
 * <p>Falls back seamlessly to vanilla {@code buildGroup} if GPU entities are disabled,
 * uninitialized, or the shadow buffer overflows.
 *
 * <p>Note: {@code executeGroup} and {@code finishExecute} are declared on superclass
 * {@code RenderTypeFeatureRenderer}, not {@link ShadowFeatureRenderer}. Shadow draw
 * dispatch must be hooked on {@code RenderTypeFeatureRenderer} (or
 * {@code FeatureRenderDispatcher}) rather than injected here.
 */
@Mixin(ShadowFeatureRenderer.class)
public abstract class ShadowFeatureRendererGpuMixin {

    @Inject(method = "buildGroup", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_captureShadows(
            FeatureFrameContext context,
            List<ShadowFeatureRenderer.Submit> submits,
            CallbackInfo ci) {
        if (!GpuEntityConfig.shouldUseGpuEntities() || GpuEntityConfig.isOffscreenOrGuiPass()) {
            return;
        }
        if (submits == null || submits.isEmpty()) {
            return;
        }
        GpuEntityManager mgr = GpuEntityManager.getInstance();
        if (!mgr.ensureInitialized()) {
            return;
        }

        int savedShadowCount = mgr.getShadowCount();
        boolean allCaptured = true;
        for (int i = 0, n = submits.size(); i < n; i++) {
            ShadowFeatureRenderer.Submit submit = submits.get(i);
            Matrix4fc pose = submit.pose();
            float radius = submit.radius();
            List<EntityRenderState.ShadowPiece> pieces = submit.pieces();
            for (int j = 0, m = pieces.size(); j < m; j++) {
                EntityRenderState.ShadowPiece piece = pieces.get(j);
                float alpha = piece.alpha();
                if (alpha <= 0.004f || radius <= 0.0f) {
                    continue;
                }
                AABB bounds = piece.shapeBelow().bounds();
                float minX = piece.relativeX() + (float) bounds.minX;
                float maxX = piece.relativeX() + (float) bounds.maxX;
                float y = piece.relativeY() + (float) bounds.minY;
                float minZ = piece.relativeZ() + (float) bounds.minZ;
                float maxZ = piece.relativeZ() + (float) bounds.maxZ;
                if (maxX <= minX || maxZ <= minZ) {
                    continue;
                }
                if (!mgr.captureShadow(pose, minX, maxX, y, minZ, maxZ, radius, alpha)) {
                    allCaptured = false;
                    break;
                }
            }
            if (!allCaptured) {
                break;
            }
        }
        if (allCaptured) {
            ci.cancel();
        } else {
            mgr.rollbackShadows(savedShadowCount);
        }
    }
}
