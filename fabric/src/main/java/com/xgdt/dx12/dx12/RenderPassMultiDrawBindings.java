package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Binding map seeding and P62 profiler helpers extracted from
 * {@link RenderPassMultiDrawPlanner}.
 */
@Environment(EnvType.CLIENT)
final class RenderPassMultiDrawBindings {
    private RenderPassMultiDrawBindings() {}

    static void seedBindingMap(RenderPassBindings bindings, int[] bType, String[] bName,
        int bc, int[] bindingSlot, int[] cbvRoot) {
        int cbvCounter = 0;
        for (int j = 0; j < bc; j++) {
            int t = bType[j];
            if (t == 0) {
                bindingSlot[j] = bindings.findUniformSlot(bName[j]);
                cbvRoot[j] = cbvCounter++;
            } else if (t == 2) {
                bindingSlot[j] = bindings.findUniformSlot(bName[j]);
                cbvRoot[j] = -1;
            } else {
                bindingSlot[j] = bindings.findTexSlot(bName[j]);
                cbvRoot[j] = -1;
            }
        }
    }

    static boolean captureDraw0Bindings(RenderPassBindings bindings, int[] bType,
        String[] bName, int bc, RenderPassBatchScratch s, boolean canBundle) {
        for (int j = 0; j < bc; j++) {
            int t = bType[j];
            int slot = s.batchBindingSlot[j];
            if (t == 0 || t == 2) {
                if (slot < 0) {
                    slot = bindings.findUniformSlot(bName[j]);
                    s.batchBindingSlot[j] = slot;
                }
                GpuBufferSlice value = slot >= 0 ? bindings.uniformValues[slot] : null;
                if (value == null || value.buffer().isClosed()) return false;
                GpuBuffer buf = value.buffer();
                long h = ((Dx12GpuBuffer) buf).handle();
                s.batchBBufObj[j] = buf;
                s.batchBBuf[j] = h;
                s.batchBOff[j] = value.offset();
                s.batchBLen[j] = value.length();
                if (canBundle) s.cbvVbSet.add(h);
            } else {
                if (slot < 0) {
                    slot = bindings.findTexSlot(bName[j]);
                    s.batchBindingSlot[j] = slot;
                }
                Dx12GpuTextureView view = slot >= 0 ? bindings.texViews[slot] : null;
                if (view == null || view.isClosed()) return false;
                s.batchBTexViewObj[j] = view;
                s.batchBView[j] = view.handle();
            }
        }
        return true;
    }

    static void recordIndirectProf(long profP0) {
        if (profP0 != 0L) {
            Dx12RenderPassBackend.gProfBuildNs += System.nanoTime() - profP0;
            Dx12RenderPassBackend.gProfBatches++;
            Dx12RenderPassBackend.gProfSharedDescBatches++;
        }
    }

    static void recordBundleProf(RenderPassBatchScratch s, int[] bType, int bc, int n) {
        boolean sameVb = true, sameVbOff = true, sameIb = true, sameType = true, sameSlot = true;
        for (int d = 1; d < n; d++) {
            if (s.batchVbBuf[d] != s.batchVbBuf[0]) sameVb = false;
            if (s.batchVbOff[d] != s.batchVbOff[0]) sameVbOff = false;
            if (s.batchIdxBuf[d] != s.batchIdxBuf[0]) sameIb = false;
            if (s.batchIdxType[d] != s.batchIdxType[0]) sameType = false;
            if (s.batchVbSlot[d] != s.batchVbSlot[0]) sameSlot = false;
        }
        Dx12RenderPassBackend.gProfSharedBatchDraws += n;
        if (sameVb) Dx12RenderPassBackend.gProfSameVbBuf += n;
        if (sameVb && sameVbOff) Dx12RenderPassBackend.gProfSameVbOff += n;
        if (sameIb) Dx12RenderPassBackend.gProfSameIbBuf += n;
        if (sameIb && sameType) Dx12RenderPassBackend.gProfSameIdxType += n;
        if (sameSlot) Dx12RenderPassBackend.gProfVbSlotSame += n;
        Dx12RenderPassBackend.gProfBcTotal += bc;
        for (int j = 0; j < bc; j++) {
            boolean vary = false;
            for (int d = 1; d < n; d++) {
                if (bType[j] == 0) {
                    if (s.batchBBuf[d * bc + j] != s.batchBBuf[j]
                        || s.batchBOff[d * bc + j] != s.batchBOff[j]
                        || s.batchBLen[d * bc + j] != s.batchBLen[j]) {
                        vary = true;
                        break;
                    }
                } else if (s.batchBView[d * bc + j] != s.batchBView[j]) {
                    vary = true;
                    break;
                }
            }
            if (bType[j] == 0) {
                if (vary) Dx12RenderPassBackend.gProfCbvVary++;
                else Dx12RenderPassBackend.gProfCbvSame++;
            } else if (vary) Dx12RenderPassBackend.gProfSrvVary++;
            else Dx12RenderPassBackend.gProfSrvSame++;
        }
    }
}
