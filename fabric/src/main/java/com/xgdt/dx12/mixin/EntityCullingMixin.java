package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.OcclusionCuller;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Skips extraction and submission of entities that are fully occluded behind
 * opaque full-cube terrain/walls.
 */
@Mixin(EntityRenderDispatcher.class)
public class EntityCullingMixin {

    @Inject(method = "shouldRender", at = @At("RETURN"), cancellable = true, remap = false)
    private <E extends Entity> void dx12$cullOccludedEntity(
        E entity,
        Frustum frustum,
        double camX,
        double camY,
        double camZ,
        float partialTick,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (!cir.getReturnValueZ()) {
            return;
        }
        if (OcclusionCuller.isEntityCulled(entity)) {
            cir.setReturnValue(false);
        }
    }
}
