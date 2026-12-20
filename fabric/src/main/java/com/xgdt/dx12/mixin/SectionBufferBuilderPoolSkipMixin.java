package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.terrain.GpuTerrainConfig;
import net.minecraft.client.renderer.SectionBufferBuilderPool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Shrinks vanilla {@link SectionBufferBuilderPool#allocate(int)} to {@code 1} pack when
 * GPU terrain + skip-vanilla-reupload + GPU water are all active, avoiding redundant
 * off-heap {@code SectionBufferBuilderPack} allocations while keeping a valid pack for
 * compilation and fallback/shaderpack paths.
 */
@Mixin(SectionBufferBuilderPool.class)
public abstract class SectionBufferBuilderPoolSkipMixin {
    @ModifyVariable(method = "allocate", at = @At("HEAD"), argsOnly = true, remap = false)
    private static int dx12_shrinkVanillaBuilderPool(int requestedCount) {
        if (requestedCount <= 1) {
            return requestedCount;
        }
        try {
            if (Dx12Config.getInstance().isZeroVanillaBuilderPool()
                    && GpuTerrainConfig.shouldUseGpuTerrain()
                    && GpuTerrainConfig.shouldSkipVanillaReupload()
                    && GpuTerrainConfig.shouldUseGpuWater()) {
                return 1;
            }
        } catch (Throwable ignored) {
            // Keep vanilla pool size if config is not initialized yet.
        }
        return requestedCount;
    }
}
