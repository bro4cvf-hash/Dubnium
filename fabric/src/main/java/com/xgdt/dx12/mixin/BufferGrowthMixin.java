package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.BufferGrowth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Wave 3C (Polydium MC 26.2 port): replaces vanilla's 2 MiB capped growth increment inside
 * {@link ByteBufferBuilder#ensureCapacity(long)} with 50% geometric growth clamped to prevent
 * signed 32-bit overflow.
 */
@Mixin(value = ByteBufferBuilder.class, remap = false)
public abstract class BufferGrowthMixin {
    @Redirect(
        method = "ensureCapacity(J)V",
        at = @At(
            value = "INVOKE",
            target = "Ljava/lang/Math;min(JJ)J"
        ),
        remap = false
    )
    private long dx12$geometricGrowth(long capacity, long maxGrowthSize) {
        long vanilla = Math.min(capacity, maxGrowthSize);
        if (!Dx12Config.getInstance().isBufferGeometricGrowth()) {
            return vanilla;
        }
        return BufferGrowth.growth(capacity, vanilla);
    }
}
