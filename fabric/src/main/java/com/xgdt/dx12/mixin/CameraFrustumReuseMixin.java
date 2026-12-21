package com.xgdt.dx12.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Phase 6B: Reuses a single per-{@link Camera} scratch {@link Frustum} inside
 * {@code Camera.prepareCullFrustum} when no frustum capture is active.
 *
 * <p>Skips {@code new Frustum}, {@code new FrustumIntersection}, and {@code new Matrix4f}
 * allocations every frame. When {@code captureFrustum} is set, vanilla allocates a fresh
 * {@link Frustum} so the debug captured frustum is never aliased or overwritten.
 */
@Mixin(Camera.class)
public class CameraFrustumReuseMixin {
    @Shadow
    private Frustum cullFrustum;

    @Shadow
    private Frustum capturedFrustum;

    @Shadow
    private boolean captureFrustum;

    @Unique
    private Frustum dx12_scratchFrustum;

    @Inject(
            method = "prepareCullFrustum(Lorg/joml/Matrix4fc;Lorg/joml/Matrix4f;Lnet/minecraft/world/phys/Vec3;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dx12_reuseCullFrustum(
            Matrix4fc modelView,
            Matrix4f projection,
            Vec3 pos,
            CallbackInfo ci) {
        if (this.capturedFrustum != null && !this.captureFrustum) {
            this.cullFrustum = this.capturedFrustum;
            ci.cancel();
            return;
        }
        if (this.captureFrustum) {
            // Let vanilla allocate a fresh Frustum to capture without aliasing our scratch instance.
            return;
        }
        Frustum reuse = this.dx12_scratchFrustum;
        if (reuse == null || reuse == this.capturedFrustum) {
            reuse = new Frustum(modelView, projection);
            this.dx12_scratchFrustum = reuse;
        } else {
            ((FrustumAccessor) reuse).dx12$calculateFrustum(modelView, projection);
        }
        reuse.prepare(pos.x(), pos.y(), pos.z());
        this.cullFrustum = reuse;
        ci.cancel();
    }
}
