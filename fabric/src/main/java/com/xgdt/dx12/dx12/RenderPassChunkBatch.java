package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Wave 12A zero-lambda / zero-setUniform fast path for terrain
 * {@link Dx12RenderPassBackend.ChunkSectionDrawUploader} indirect batches.
 */
@Environment(EnvType.CLIENT)
final class RenderPassChunkBatch {
    private static final int USAGE_VERTEX = 0x20;
    private static final int USAGE_INDEX = 0x40;

    private RenderPassChunkBatch() {}

    static <T> boolean tryChunkSectionIndirectBatch(Dx12RenderPassBackend pass,
        RenderPassBindings bindings, RenderPassBatchScratch scratch,
        List<RenderPass.Draw<T>> draws, Dx12CompiledRenderPipeline pl,
        int[] bType, String[] bName, int bc,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        GpuBufferSlice[] slices, RenderPass.Draw<T> draw0,
        Dx12RenderPassBackend.ChunkSectionDrawUploader csu0, long profP0) {
        final int n = draws.size();
        int chunkSectionBindingIdx = -1;
        int chunkSectionCbvRootIdx = -1;
        int cbvCounter = 0;
        for (int j = 0; j < bc; j++) {
            if (bType[j] == 0) {
                if ("ChunkSection".equals(bName[j])) {
                    chunkSectionBindingIdx = j;
                    chunkSectionCbvRootIdx = cbvCounter;
                }
                cbvCounter++;
            }
        }
        if (chunkSectionBindingIdx < 0 || chunkSectionCbvRootIdx < 0) {
            return false;
        }
        for (int j = 0; j < bc; j++) {
            if (j == chunkSectionBindingIdx) {
                continue;
            }
            int t = bType[j];
            if (t == 0 || t == 2) {
                GpuBufferSlice value = bindings.getUniform(bName[j]);
                if (value == null || value.buffer().isClosed()) {
                    return false;
                }
            } else {
                Dx12GpuTextureView view = bindings.getTextureView(bName[j]);
                if (view == null || view.isClosed()) {
                    return false;
                }
            }
        }
        final GpuBuffer rawIb0 = draw0.indexBuffer();
        final GpuBuffer ib0 = rawIb0 != null ? rawIb0 : defaultIndexBuffer;
        final IndexType rawIt0 = draw0.indexType();
        final IndexType it0 = rawIt0 != null ? rawIt0 : defaultIndexType;
        if (ib0 == null || it0 == null || ib0.isClosed() || (ib0.usage() & USAGE_INDEX) == 0) {
            return false;
        }
        final GpuBuffer vb0Buf = draw0.vertexBuffer();
        final int slot0 = draw0.slot();
        final int stride0 = pl.vertexStride(slot0);
        if (stride0 == 0 || vb0Buf.isClosed() || (vb0Buf.usage() & USAGE_VERTEX) == 0) {
            return false;
        }
        final int slicesLen = slices.length;
        final int csIdx0 = csu0.sectionIdx;
        if (csIdx0 < 0 || csIdx0 >= slicesLen) {
            return false;
        }
        final GpuBufferSlice csSlice0 = slices[csIdx0];
        if (csSlice0 == null || csSlice0.buffer().isClosed()) {
            return false;
        }
        final GpuBuffer csBuf0 = csSlice0.buffer();
        final long csOff0 = csSlice0.offset();
        if ((csOff0 & 255L) != 0L) {
            return false;
        }
        final long csLen0 = csSlice0.length();
        final long csHandle0 = ((Dx12GpuBuffer) csBuf0).handle();

        scratch.ensureBatchCapacity(n, 0);
        final long[] varCbvBuf = scratch.batchVarCbvBuf;
        final long[] varCbvOff = scratch.batchVarCbvOff;
        final int[] idxCount = scratch.batchIdxCount;
        final int[] firstIdx = scratch.batchFirstIdx;
        final int[] baseVert = scratch.batchBaseVert;
        varCbvBuf[0] = csHandle0;
        varCbvOff[0] = csOff0;
        idxCount[0] = draw0.indexCount();
        firstIdx[0] = draw0.firstIndex();
        baseVert[0] = draw0.baseVertex();

        GpuBuffer lastCsBuf = csBuf0;
        long lastCsHandle = csHandle0;
        final int maxCsIdx = slicesLen - 1;
        @SuppressWarnings("unchecked")
        final ArrayList<RenderPass.Draw<T>> arrayList =
            (draws instanceof ArrayList<?> al) ? (ArrayList<RenderPass.Draw<T>>) al : null;

        for (int d = 1; d < n; d++) {
            final RenderPass.Draw<T> draw = arrayList != null ? arrayList.get(d) : draws.get(d);
            if (!(draw.uniformUploaderConsumer() instanceof Dx12RenderPassBackend.ChunkSectionDrawUploader csu)) {
                return false;
            }
            if (draw.indexBuffer() != rawIb0 || draw.indexType() != rawIt0
                || draw.slot() != slot0 || draw.vertexBuffer() != vb0Buf) {
                return false;
            }
            final int csIdx = csu.sectionIdx;
            if ((csIdx | (maxCsIdx - csIdx)) < 0) {
                return false;
            }
            final GpuBufferSlice csSlice = slices[csIdx];
            if (csSlice == null) {
                return false;
            }
            final GpuBuffer csBuf = csSlice.buffer();
            final long csHandle;
            if (csBuf == lastCsBuf) {
                csHandle = lastCsHandle;
            } else {
                if (csBuf.isClosed()) {
                    return false;
                }
                csHandle = ((Dx12GpuBuffer) csBuf).handle();
                lastCsBuf = csBuf;
                lastCsHandle = csHandle;
            }
            final long csOff = csSlice.offset();
            if ((csOff & 255L) != 0L || csSlice.length() != csLen0) {
                return false;
            }
            varCbvBuf[d] = csHandle;
            varCbvOff[d] = csOff;
            idxCount[d] = draw.indexCount();
            firstIdx[d] = draw.firstIndex();
            baseVert[d] = draw.baseVertex();
        }

        int csUniformSlot = bindings.findUniformSlot("ChunkSection");
        if (csUniformSlot >= 0) {
            bindings.uniformValues[csUniformSlot] = csSlice0;
        } else {
            bindings.appendUniform("ChunkSection", csSlice0);
        }
        bindings.anyDescriptorDirty = true;
        pass.setIndexBuffer(ib0, it0);
        pass.setVertexBufferRaw(slot0, vb0Buf, 0L);
        pass.pushDescriptors();
        if (Dx12Native.dx12DrawIndexedIndirectCbvBatch(pass.ctx(), chunkSectionCbvRootIdx,
            varCbvBuf, varCbvOff, idxCount, firstIdx, baseVert, n, 1, 0)) {
            bindings.anyDescriptorDirty = true;
            pass.invalidateEncoderDescriptors();
            if (profP0 != 0L) {
                long profEnd = System.nanoTime();
                Dx12RenderPassBackend.gProfBuildNs += profEnd - profP0;
                Dx12RenderPassBackend.gProfBatches++;
                Dx12RenderPassBackend.gProfSharedDescBatches++;
            }
            return true;
        }
        return false;
    }
}
