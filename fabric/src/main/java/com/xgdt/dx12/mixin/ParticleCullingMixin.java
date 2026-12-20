package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.OcclusionCuller;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drops quad particles that are far beyond 64 blocks or well behind the camera frustum.
 * Coordinates passed to {@code QuadParticleRenderState.add} are camera-relative.
 */
@Mixin(QuadParticleRenderState.class)
public class ParticleCullingMixin {

    @Inject(method = "add", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$cullParticle(
        SingleQuadParticle.Layer layer,
        float x, float y, float z,
        float qx, float qy, float qz, float qw,
        float size,
        float u0, float u1, float v0, float v1,
        int color,
        int light,
        CallbackInfo ci
    ) {
        if (OcclusionCuller.isParticleCulled(x, y, z)) {
            ci.cancel();
        }
    }
}
