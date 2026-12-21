package com.xgdt.dx12.mixin;

import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Phase 6B: Accessor invoker for private {@code Frustum#calculateFrustum(Matrix4fc, Matrix4f)}.
 */
@Mixin(Frustum.class)
public interface FrustumAccessor {
    @Invoker("calculateFrustum")
    void dx12$calculateFrustum(Matrix4fc modelView, Matrix4f projection);

    /**
     * Zero-allocation AABB frustum test. Returns {@code -2} (INSIDE) or {@code -1} (INTERSECT)
     * when visible, and {@code >= 0} (clipping plane index) when outside.
     */
    @Invoker("cubeInFrustum")
    int dx12$cubeInFrustum(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);
}
