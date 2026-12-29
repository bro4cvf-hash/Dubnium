package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.nio.IntBuffer;
import java.util.Collection;
import java.util.List;
import java.util.function.BiConsumer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;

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

    static void multiDrawIndexedSeparate(Dx12RenderPassBackend pass, RenderPassBatchScratch scratch,
        PointerBuffer elementPointers, IntBuffer elementCounts, IntBuffer baseVertices, int drawCount) {
        if (drawCount <= 0) {
            return;
        }
        int pPos = elementPointers.position();
        int cPos = elementCounts.position();
        int bPos = baseVertices.position();
        if (elementPointers.remaining() < drawCount
            || elementCounts.remaining() < drawCount
            || baseVertices.remaining() < drawCount) {
            throw new IllegalArgumentException("multiDrawIndexed separate buffers have fewer than " + drawCount + " entries");
        }
        // GL-style element pointers are byte offsets into the bound index buffer (2 bytes for SHORT, 4 for INT).
        int indexShift = pass.lastIbType() == 0 ? 1 : 2;
        if (drawCount >= RenderPassMultiDrawPlanner.INDIRECT_MIN_DRAWS) {
            final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
            scratch.ensureBatchCapacity(drawCount, 0);
            for (int i = 0; i < drawCount; i++) {
                scratch.batchFirstIdx[i] = (int) (elementPointers.get(pPos + i) >>> indexShift);
                scratch.batchIdxCount[i] = elementCounts.get(cPos + i);
                scratch.batchBaseVert[i] = baseVertices.get(bPos + i);
            }
            pass.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectBatch(pass.ctx(), scratch.batchIdxCount,
                scratch.batchFirstIdx, scratch.batchBaseVert, drawCount, 1, 0)) {
                if (profT0 != 0L) {
                    Dx12RenderPassBackend.gProfDrawIndexedCalls++;
                    Dx12RenderPassBackend.gProfDrawIndexedNs += System.nanoTime() - profT0;
                }
                return;
            }
            for (int i = 0; i < drawCount; i++) {
                pass.drawIndexed(scratch.batchIdxCount[i], 1,
                    scratch.batchFirstIdx[i], scratch.batchBaseVert[i], 0);
            }
            return;
        }
        for (int i = 0; i < drawCount; i++) {
            int firstIndex = (int) (elementPointers.get(pPos + i) >>> indexShift);
            int indexCount = elementCounts.get(cPos + i);
            int baseVertex = baseVertices.get(bPos + i);
            pass.drawIndexed(indexCount, 1, firstIndex, baseVertex, 0);
        }
    }

    static void multiDrawSeparate(Dx12RenderPassBackend pass,
        IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
        if (drawCount <= 0) {
            return;
        }
        int fPos = firstVertices.position();
        int cPos = vertexCounts.position();
        if (firstVertices.remaining() < drawCount || vertexCounts.remaining() < drawCount) {
            throw new IllegalArgumentException("multiDraw separate buffers have fewer than " + drawCount + " entries");
        }
        for (int i = 0; i < drawCount; i++) {
            pass.draw(vertexCounts.get(cPos + i), 1, firstVertices.get(fPos + i), 0);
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
