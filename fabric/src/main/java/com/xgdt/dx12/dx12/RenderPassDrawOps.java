package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.RenderPass;
import java.nio.IntBuffer;
import java.util.Collection;
import java.util.List;
import java.util.function.BiConsumer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Draw submission and multi-draw fallback helpers extracted from
 * {@link Dx12RenderPassBackend}.
 */
@Environment(EnvType.CLIENT)
final class RenderPassDrawOps {
    private RenderPassDrawOps() {}

    static void multiDrawIndexed(Dx12RenderPassBackend pass, RenderPassBatchScratch scratch,
        IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        if (drawCount >= RenderPassMultiDrawPlanner.INDIRECT_MIN_DRAWS
            && drawParameters.remaining() >= drawCount * 3) {
            final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
            scratch.ensureBatchCapacity(drawCount, 0);
            for (int i = 0; i < drawCount; i++) {
                scratch.batchFirstIdx[i] = drawParameters.get();
                scratch.batchIdxCount[i] = drawParameters.get();
                scratch.batchBaseVert[i] = drawParameters.get();
            }
            pass.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectBatch(pass.ctx(), scratch.batchIdxCount,
                scratch.batchFirstIdx, scratch.batchBaseVert, drawCount, instanceCount, firstInstance)) {
                if (profT0 != 0L) {
                    Dx12RenderPassBackend.gProfDrawIndexedCalls++;
                    Dx12RenderPassBackend.gProfDrawIndexedNs += System.nanoTime() - profT0;
                }
                return;
            }
            for (int i = 0; i < drawCount; i++) {
                pass.drawIndexed(scratch.batchIdxCount[i], instanceCount,
                    scratch.batchFirstIdx[i], scratch.batchBaseVert[i], firstInstance);
            }
            return;
        }
        for (int i = 0; i < drawCount; i++) {
            int firstIndex = drawParameters.get();
            int indexCount = drawParameters.get();
            int baseVertex = drawParameters.get();
            pass.drawIndexed(indexCount, instanceCount, firstIndex, baseVertex, firstInstance);
        }
    }

    static <T> void drawMultipleIndexed(Dx12RenderPassBackend pass, RenderPassBindings bindings,
        RenderPassBatchScratch scratch, RenderPassParallelBatch parallelBatch,
        RenderPass.UniformUploader uniformSetter, Collection<RenderPass.Draw<T>> draws,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        T uniformArgument) {
        if (pass.pipeline() == null || !pass.pipeline().isValid()) {
            throw new IllegalStateException("drawMultipleIndexed called without a valid pipeline");
        }
        final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        List<RenderPass.Draw<T>> batch = scratch.materialize(draws);
        final boolean usedScratch = batch == (List<?>) scratch.scratchDrawBatch;
        final int batchSize = batch.size();
        try {
            if (!RenderPassMultiDrawPlanner.tryPlanAndExecute(pass, bindings, scratch,
                parallelBatch, uniformSetter, batch, defaultIndexBuffer, defaultIndexType, uniformArgument)) {
                for (RenderPass.Draw<T> draw : batch) {
                    BiConsumer<T, RenderPass.UniformUploader> uploader = draw.uniformUploaderConsumer();
                    if (uploader != null) uploader.accept(uniformArgument, uniformSetter);
                    GpuBuffer ib = draw.indexBuffer() != null ? draw.indexBuffer() : defaultIndexBuffer;
                    IndexType it = draw.indexType() != null ? draw.indexType() : defaultIndexType;
                    if (ib == null || it == null) {
                        throw new IllegalStateException("No index buffer was set for draw");
                    }
                    pass.setIndexBuffer(ib, it);
                    pass.setVertexBufferRaw(draw.slot(), draw.vertexBuffer(), 0L);
                    pass.pushDescriptors();
                    pass.drawIndexed(draw.indexCount(), 1, draw.firstIndex(), draw.baseVertex(), 0);
                }
            }
        } finally {
            if (usedScratch) scratch.scratchDrawBatch.clear();
        }
        if (profT0 != 0L) {
            Dx12RenderPassBackend.gProfMultiBatches++;
            Dx12RenderPassBackend.gProfMultiDraws += batchSize;
            Dx12RenderPassBackend.gProfMultiPathNs += System.nanoTime() - profT0;
        }
    }
}
