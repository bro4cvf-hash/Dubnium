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
}
