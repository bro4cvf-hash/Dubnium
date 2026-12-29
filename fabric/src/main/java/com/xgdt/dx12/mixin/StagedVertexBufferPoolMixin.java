package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.xgdt.dx12.dx12.GpuBufferPoolRetention;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Stops {@code StagedVertexBuffer$GpuBufferPool.endFrame(GpuDevice)} from closing every available
 * buffer each frame by trimming excess entries via {@link GpuBufferPoolRetention}.
 *
 * <p>MC 26.3 bytecode verified in {@code endFrame(Lcom/mojang/renderpearl/api/device/GpuDevice;)V}:
 * {@code List.isEmpty()Z} ordinal 0 is {@code this.usedThisFrame.isEmpty()} (preserved) and
 * ordinal 1 (offset 62) is {@code this.available.isEmpty()} (redirected). {@code tryRecycleBuffers()}
 * and pool {@code close()} are completely untouched.
 */
@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool", remap = false)
public abstract class StagedVertexBufferPoolMixin {
    @Redirect(
            method = "endFrame(Lcom/mojang/renderpearl/api/device/GpuDevice;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;isEmpty()Z",
                    ordinal = 1))
    private boolean dx12$retainAvailableBuffers(List<GpuBuffer> available) {
        return GpuBufferPoolRetention.handleEndFrameAvailable(available);
    }
}
