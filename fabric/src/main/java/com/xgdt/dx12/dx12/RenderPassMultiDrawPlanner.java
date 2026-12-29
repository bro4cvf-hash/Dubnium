package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.List;
import java.util.function.BiConsumer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Inspects multi-draw batches for ExecuteIndirect fast paths (Wave 3B/4B)
 * and delegates eligible batches to {@link RenderPassParallelBatch}.
 */
@Environment(EnvType.CLIENT)
final class RenderPassMultiDrawPlanner {
    static final int INDIRECT_MIN_DRAWS = 4;
    private static final int PARALLEL_MIN_DRAWS = 24;
    private static final int USAGE_VERTEX = 0x20;
    private static final int USAGE_INDEX = 0x40;

    private RenderPassMultiDrawPlanner() {}

    static <T> boolean tryPlanAndExecute(Dx12RenderPassBackend pass, RenderPassBindings bindings,
        RenderPassBatchScratch s, RenderPassParallelBatch parallel,
        RenderPass.UniformUploader uniformSetter, List<RenderPass.Draw<T>> draws,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        T uniformArgument) {
        final int n = draws.size();
        if (n < INDIRECT_MIN_DRAWS) {
            return false;
        }
        Dx12CompiledRenderPipeline pl = pass.pipeline();
        final int[] bType = pl.bindingTypes();
        final int bc = bType.length;
        if (bc == 0) {
            return false;
        }
        final long profP0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        final String[] bName = pl.bindingNames();
        final RenderPass.Draw<T> draw0 = draws.get(0);
        if (uniformArgument instanceof GpuBufferSlice[] slices
            && draw0.uniformUploaderConsumer() instanceof Dx12RenderPassBackend.ChunkSectionDrawUploader csu0
            && RenderPassChunkBatch.tryChunkSectionIndirectBatch(pass, bindings, s, draws, pl,
                bType, bName, bc, defaultIndexBuffer, defaultIndexType, slices, draw0, csu0, profP0)) {
            return true;
        }
        final Dx12AsyncContext async = Dx12AsyncContext.get();
        final boolean canBundle = async != null && async.available()
            && n >= PARALLEL_MIN_DRAWS && !pl.hasTexelBuffer();
        final long cells = (long) n * bc;
        if (canBundle && cells > Integer.MAX_VALUE) {
            return false;
        }
        s.ensureBatchCapacity(n, canBundle ? (int) cells : bc);
        s.ensureBindingScratch(bc);
        RenderPassMultiDrawBindings.seedBindingMap(bindings, bType, bName, bc, s.batchBindingSlot, s.batchCbvRoot);
        if (canBundle) {
            s.cbvVbSet.clear();
            s.indexBufSet.clear();
            s.texViewSet.clear();
        }
        BiConsumer<T, RenderPass.UniformUploader> uploader0 = draw0.uniformUploaderConsumer();
        if (uploader0 != null) {
            uploader0.accept(uniformArgument, uniformSetter);
        }
        final GpuBuffer firstIb = draw0.indexBuffer() != null ? draw0.indexBuffer() : defaultIndexBuffer;
        final IndexType firstIbType = draw0.indexType() != null ? draw0.indexType() : defaultIndexType;
        if (firstIb == null || firstIbType == null
            || firstIb.isClosed() || (firstIb.usage() & USAGE_INDEX) == 0) {
            return false;
        }
        final long ibHandle0 = ((Dx12GpuBuffer) firstIb).handle();
        final int it0 = firstIbType == IndexType.INT ? 1 : 0;
        s.batchIdxBuf[0] = ibHandle0;
        s.batchIdxType[0] = it0;
        if (canBundle) s.indexBufSet.add(ibHandle0);
        s.batchIdxCount[0] = draw0.indexCount();
        s.batchFirstIdx[0] = draw0.firstIndex();
        s.batchBaseVert[0] = draw0.baseVertex();

        final GpuBuffer vbBuffer0 = draw0.vertexBuffer();
        final int firstVbSlot = draw0.slot();
        final int vbStride0 = pl.vertexStride(firstVbSlot);
        if (vbStride0 == 0 || vbBuffer0.isClosed() || (vbBuffer0.usage() & USAGE_VERTEX) == 0) {
            return false;
        }
        final long vbHandle0 = ((Dx12GpuBuffer) vbBuffer0).handle();
        s.batchVbSlot[0] = firstVbSlot;
        s.batchVbBuf[0] = vbHandle0;
        s.batchVbOff[0] = 0L;
        s.batchVbStride[0] = vbStride0;
        if (canBundle) s.cbvVbSet.add(vbHandle0);
        if (!RenderPassMultiDrawBindings.captureDraw0Bindings(bindings, bType, bName, bc, s, canBundle)) {
            return false;
        }

        boolean blockUniform = true;
        boolean srvUniform = true;
        boolean vbIbUniform = true;
        int varyingCbvBinding = -1;
        int varyingCbvRootIdx = -1;
        int varyingCbvCount = 0;
        boolean varyingCbvValid = true;
        boolean hasVaryingTexel = false;

        GpuBuffer lastCheckedIb = firstIb;
        long lastCheckedIbHandle = ibHandle0;
        GpuBuffer lastCheckedVb = vbBuffer0;
        long lastCheckedVbHandle = vbHandle0;
        int lastVbSlot = firstVbSlot;
        int lastVbStride = vbStride0;

        for (int d = 1; d < n; d++) {
            RenderPass.Draw<T> draw = draws.get(d);
            BiConsumer<T, RenderPass.UniformUploader> uploader = draw.uniformUploaderConsumer();
            if (uploader != null) uploader.accept(uniformArgument, uniformSetter);
            GpuBuffer indexBuffer = draw.indexBuffer() != null ? draw.indexBuffer() : defaultIndexBuffer;
            IndexType indexType = draw.indexType() != null ? draw.indexType() : defaultIndexType;
            if (indexBuffer == null || indexType == null) return false;
            long ibHandle;
            if (indexBuffer == lastCheckedIb) {
                ibHandle = lastCheckedIbHandle;
            } else {
                if (indexBuffer.isClosed() || (indexBuffer.usage() & USAGE_INDEX) == 0) return false;
                ibHandle = ((Dx12GpuBuffer) indexBuffer).handle();
                lastCheckedIb = indexBuffer;
                lastCheckedIbHandle = ibHandle;
            }
            int it = indexType == IndexType.INT ? 1 : 0;
            s.batchIdxBuf[d] = ibHandle;
            s.batchIdxType[d] = it;
            if (canBundle && ibHandle != ibHandle0) s.indexBufSet.add(ibHandle);
            s.batchIdxCount[d] = draw.indexCount();
            s.batchFirstIdx[d] = draw.firstIndex();
            s.batchBaseVert[d] = draw.baseVertex();

            GpuBuffer vbBuffer = draw.vertexBuffer();
            int dSlot = draw.slot();
            int stride;
            if (dSlot == lastVbSlot) {
                stride = lastVbStride;
            } else {
                stride = pl.vertexStride(dSlot);
                if (stride == 0) return false;
                lastVbSlot = dSlot;
                lastVbStride = stride;
            }
            long vbHandle;
            if (vbBuffer == lastCheckedVb) {
                vbHandle = lastCheckedVbHandle;
            } else {
                if (vbBuffer.isClosed() || (vbBuffer.usage() & USAGE_VERTEX) == 0) return false;
                vbHandle = ((Dx12GpuBuffer) vbBuffer).handle();
                lastCheckedVb = vbBuffer;
                lastCheckedVbHandle = vbHandle;
            }
            s.batchVbSlot[d] = dSlot;
            s.batchVbBuf[d] = vbHandle;
            s.batchVbOff[d] = 0L;
            s.batchVbStride[d] = stride;
            if (canBundle && vbHandle != vbHandle0) s.cbvVbSet.add(vbHandle);
            if (vbIbUniform && (ibHandle != ibHandle0 || it != it0
                || dSlot != firstVbSlot || vbHandle != vbHandle0 || stride != vbStride0)) {
                vbIbUniform = false;
                if (!canBundle) return false;
            }

            int o = d * bc;
            for (int j = 0; j < bc; j++) {
                int t = bType[j];
                int slot = s.batchBindingSlot[j];
                if (t == 0 || t == 2) {
                    if (slot < 0) {
                        slot = bindings.findUniformSlot(bName[j]);
                        s.batchBindingSlot[j] = slot;
                    }
                    GpuBufferSlice value = slot >= 0 ? bindings.uniformValues[slot] : null;
                    if (value == null) return false;
                    GpuBuffer buf = value.buffer();
                    long h;
                    if (buf == s.batchBBufObj[j]) {
                        h = s.batchBBuf[j];
                    } else {
                        if (buf.isClosed()) return false;
                        h = ((Dx12GpuBuffer) buf).handle();
                        if (canBundle && h != s.batchBBuf[j]) s.cbvVbSet.add(h);
                    }
                    long off = value.offset();
                    long len = value.length();
                    if (canBundle) {
                        s.batchBBuf[o + j] = h;
                        s.batchBOff[o + j] = off;
                        s.batchBLen[o + j] = len;
                    }
                    if (t == 0) {
                        if (j == varyingCbvBinding && varyingCbvValid) {
                            if ((off & 255L) != 0L || len != s.batchBLen[j]) {
                                if (!canBundle) return false;
                                varyingCbvValid = false;
                            } else {
                                s.batchVarCbvBuf[d] = h;
                                s.batchVarCbvOff[d] = off;
                            }
                        } else if (h != s.batchBBuf[j] || off != s.batchBOff[j] || len != s.batchBLen[j]) {
                            blockUniform = false;
                            if (varyingCbvCount == 0) {
                                varyingCbvBinding = j;
                                varyingCbvRootIdx = s.batchCbvRoot[j];
                                varyingCbvCount = 1;
                                if ((s.batchBOff[j] & 255L) != 0L || (off & 255L) != 0L || len != s.batchBLen[j]) {
                                    if (!canBundle) return false;
                                    varyingCbvValid = false;
                                } else {
                                    long b0 = s.batchBBuf[j], o0 = s.batchBOff[j];
                                    for (int k = 0; k < d; k++) {
                                        s.batchVarCbvBuf[k] = b0;
                                        s.batchVarCbvOff[k] = o0;
                                    }
                                    s.batchVarCbvBuf[d] = h;
                                    s.batchVarCbvOff[d] = off;
                                }
                            } else if (varyingCbvBinding != j) {
                                if (!canBundle) return false;
                                varyingCbvCount++;
                                varyingCbvValid = false;
                            }
                        }
                    } else if (h != s.batchBBuf[j] || off != s.batchBOff[j] || len != s.batchBLen[j]) {
                        if (!canBundle) return false;
                        blockUniform = false;
                        hasVaryingTexel = true;
                    }
                } else {
                    if (slot < 0) {
                        slot = bindings.findTexSlot(bName[j]);
                        s.batchBindingSlot[j] = slot;
                    }
                    Dx12GpuTextureView view = slot >= 0 ? bindings.texViews[slot] : null;
                    if (view == null) return false;
                    long vh;
                    if (view == s.batchBTexViewObj[j]) {
                        vh = s.batchBView[j];
                    } else {
                        if (view.isClosed()) return false;
                        vh = view.handle();
                        if (vh != s.batchBView[j]) {
                            if (!canBundle) return false;
                            blockUniform = false;
                            srvUniform = false;
                        }
                    }
                    if (canBundle) s.batchBView[o + j] = vh;
                }
            }
        }

        if (vbIbUniform && blockUniform) {
            pass.setIndexBuffer(firstIb, firstIbType);
            pass.setVertexBufferRaw(firstVbSlot, vbBuffer0, 0L);
            pass.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectBatch(pass.ctx(),
                s.batchIdxCount, s.batchFirstIdx, s.batchBaseVert, n, 1, 0)) {
                RenderPassMultiDrawBindings.recordIndirectProf(profP0);
                return true;
            }
        }
        if (vbIbUniform && srvUniform && !hasVaryingTexel
            && varyingCbvCount == 1 && varyingCbvValid && varyingCbvRootIdx >= 0) {
            pass.setIndexBuffer(firstIb, firstIbType);
            pass.setVertexBufferRaw(firstVbSlot, vbBuffer0, 0L);
            pass.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectCbvBatch(pass.ctx(), varyingCbvRootIdx,
                s.batchVarCbvBuf, s.batchVarCbvOff, s.batchIdxCount, s.batchFirstIdx,
                s.batchBaseVert, n, 1, 0)) {
                bindings.anyDescriptorDirty = true;
                pass.invalidateEncoderDescriptors();
                RenderPassMultiDrawBindings.recordIndirectProf(profP0);
                return true;
            }
        }
        if (!canBundle) {
            return false;
        }
        if (Dx12Native.PROF) {
            RenderPassMultiDrawBindings.recordBundleProf(s, bType, bc, n);
        }
        return parallel.recordAndExecute(pass, async, s, pl, bType, bc, n,
            blockUniform, srvUniform, profP0);
    }
}
