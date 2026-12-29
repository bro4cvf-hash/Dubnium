package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.EntityRenderDistCache;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Shulker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Phase 2: Fast distance pre-check at {@code HEAD} of
 * {@link EntityRenderDispatcher#shouldRender}.
 *
 * <p>Skips {@code getRenderer(entity)} and {@code AABB#getSize()} for vanilla
 * entities that are strictly beyond their vanilla render distance threshold.
 * Excludes {@link EndCrystal}, {@link Guardian}, {@link Shulker} (whose
 * renderers can return {@code true} even when {@code super.shouldRender} is
 * {@code false}), non-vanilla entities, and any class overriding
 * {@code shouldRender} or {@code shouldRenderAtSqrDistance}.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityShouldRenderFastMixin {

    @Inject(
        method = "shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDF)Z",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private <E extends Entity> void dx12$precheckEntityDistance(
            E entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            float partialTick,
            CallbackInfoReturnable<Boolean> cir) {
        if (!EntityRenderDistCache.isEligibleVanillaClass(entity.getClass())) {
            return;
        }
        if (entity instanceof EndCrystal || entity instanceof Guardian || entity instanceof Shulker) {
            return;
        }
        if (EntityRenderDistCache.canSkipOutOfRange(
                entity.getX(),
                entity.getY(),
                entity.getZ(),
                camX,
                camY,
                camZ,
                entity.getBbWidth(),
                entity.getBbHeight(),
                Entity.getViewScale())) {
            cir.setReturnValue(false);
        }
    }
}
