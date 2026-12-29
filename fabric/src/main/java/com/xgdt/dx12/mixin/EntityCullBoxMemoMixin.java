package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.CullBoxMemo;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces the per-frame {@code AABB#inflate(0.5)} + {@code hasNaN()} + {@code getSize()}
 * + {@code Frustum#isVisible(AABB)} sequence inside {@link EntityRenderer#shouldRender}
 * with a direct zero-allocation {@link FrustumAccessor#dx12$cubeInFrustum} check when
 * {@link CullBoxMemo#isEnabled()} is true.
 *
 * <p>Falls through to vanilla for the rare {@code hasNaN}/{@code size == 0.0} 2-block box
 * fallback and when a culled-out entity is {@link Leashable} with an active holder.
 *
 * <p>MC 26.2 note: {@code Entity} does not declare {@code getBoundingBoxForCulling};
 * culling boxes are obtained via {@code EntityRenderer#getBoundingBoxForCulling(T, float)}
 * (defaulting to {@code Entity#getBoundingBox()}) and inflated in {@code shouldRender}.
 */
@Mixin(value = EntityRenderer.class, remap = false)
public abstract class EntityCullBoxMemoMixin<T extends Entity> {

    @Shadow
    protected abstract boolean affectedByCulling(T entity);

    @Shadow
    protected abstract AABB getBoundingBoxForCulling(T entity, float partialTick);

    @Inject(
        method = "shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDF)Z",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private void dx12$fastShouldRender(
            T entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfoReturnable<Boolean> cir) {
        if (!CullBoxMemo.isEnabled()) {
            return;
        }
        if (!entity.shouldRender(camX, camY, camZ)) {
            cir.setReturnValue(false);
            return;
        }
        if (!this.affectedByCulling(entity)) {
            cir.setReturnValue(true);
            return;
        }
        AABB box = this.getBoundingBoxForCulling(entity, partialTick);
        double minX = box.minX - 0.5;
        double minY = box.minY - 0.5;
        double minZ = box.minZ - 0.5;
        double maxX = box.maxX + 0.5;
        double maxY = box.maxY + 0.5;
        double maxZ = box.maxZ + 0.5;
        if (Double.isNaN(minX) || Double.isNaN(minY) || Double.isNaN(minZ)
                || Double.isNaN(maxX) || Double.isNaN(maxY) || Double.isNaN(maxZ)
                || ((maxX - minX) + (maxY - minY) + (maxZ - minZ)) / 3.0 == 0.0) {
            return;
        }
        int res = ((FrustumAccessor) frustum).dx12$cubeInFrustum(minX, minY, minZ, maxX, maxY, maxZ);
        if (res == -2 || res == -1) {
            cir.setReturnValue(true);
            return;
        }
        if (!(entity instanceof Leashable leashable) || leashable.getLeashHolder() == null) {
            cir.setReturnValue(false);
        }
    }
}
