package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.BlockEntityLightCache;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndLightGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Redirects block entity light lookups in {@link BlockEntityRenderState#extractBase} through
 * {@link BlockEntityLightCache}.
 *
 * <p>Section invalidation ({@link BlockEntityLightCache#invalidateAround} on
 * {@code ClientChunkCache#onLightUpdate} and {@link BlockEntityLightCache#forgetChunk} on
 * {@code ClientChunkCache#drop}) should be wired into {@code ClientChunkUnloadCacheMixin}.
 */
@Mixin(BlockEntityRenderState.class)
public abstract class BlockEntityLightCacheMixin {

    @Redirect(
        method = "extractBase",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/util/LightCoordsUtil;getLightCoords(Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;)I"
        ),
        remap = false
    )
    private static int dx12$getCachedBlockEntityLight(BlockAndLightGetter level, BlockPos pos) {
        return BlockEntityLightCache.getLightCoordsCached(level, pos);
    }
}
