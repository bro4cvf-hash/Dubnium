package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.CullBoxMemo;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Memoizes the per-frame {@code AABB#inflate(0.5)} allocation inside
 * {@link EntityRenderer#shouldRender} on the render thread when
 * {@link CullBoxMemo#isEnabled()} is true.
 *
 * <p>MC 26.2 note: {@code Entity} does not declare {@code getBoundingBoxForCulling};
 * culling boxes are obtained via {@code EntityRenderer#getBoundingBoxForCulling(T)}
 * (defaulting to {@code Entity#getBoundingBox()}) and inflated in {@code shouldRender}.
 */
@Mixin(value = EntityRenderer.class, remap = false)
public abstract class EntityCullBoxMemoMixin {

    @Redirect(
        method = "shouldRender",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/phys/AABB;inflate(D)Lnet/minecraft/world/phys/AABB;"
        ),
        remap = false
    )
    private AABB dx12$memoizeInflate(AABB box, double margin) {
        return CullBoxMemo.inflateEntityCullBox(box, margin);
    }
}
