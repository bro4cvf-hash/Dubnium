package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Reusable grow-on-demand primitive scratch arrays and deduplication sets
 * for {@link Dx12RenderPassBackend} multi-draw and parallel bundle paths.
 */
@Environment(EnvType.CLIENT)
final class RenderPassBatchScratch {
    static final long[] EMPTY_LONG = new long[0];
    static final int[] EMPTY_INT = new int[0];
    static final GpuBuffer[] EMPTY_BUF = new GpuBuffer[0];
    static final Dx12GpuTextureView[] EMPTY_TEX_VIEW = new Dx12GpuTextureView[0];

    static final class LongSetScratch {
        private long[] data = new long[16];
        private int size = 0;
        private final long[][] exactPool = new long[17][];

        void clear() {
            this.size = 0;
        }

        void add(long value) {
            final long[] arr = this.data;
            final int s = this.size;
            for (int i = 0; i < s; i++) {
                if (arr[i] == value) {
                    return;
                }
            }
            if (s == arr.length) {
                long[] grown = java.util.Arrays.copyOf(arr, s << 1);
                this.data = grown;
                grown[s] = value;
            } else {
                arr[s] = value;
            }
            this.size = s + 1;
        }

        long[] toExactArray() {
            final int s = this.size;
            if (s == 0) {
                return EMPTY_LONG;
            }
            long[] out;
            if (s < this.exactPool.length) {
                out = this.exactPool[s];
                if (out == null) {
                    out = new long[s];
                    this.exactPool[s] = out;
                }
                System.arraycopy(this.data, 0, out, 0, s);
                return out;
            }
            return java.util.Arrays.copyOf(this.data, s);
        }
    }

    long[] batchIdxBuf = EMPTY_LONG;
    int[] batchIdxType = EMPTY_INT;
    int[] batchIdxCount = EMPTY_INT;
    int[] batchFirstIdx = EMPTY_INT;
    int[] batchBaseVert = EMPTY_INT;
    int[] batchVbSlot = EMPTY_INT;
    long[] batchVbBuf = EMPTY_LONG;
    long[] batchVbOff = EMPTY_LONG;
    int[] batchVbStride = EMPTY_INT;
    long[] batchBBuf = EMPTY_LONG;
    long[] batchBOff = EMPTY_LONG;
    long[] batchBLen = EMPTY_LONG;
    long[] batchBView = EMPTY_LONG;
    int[] batchBindingSlot = EMPTY_INT;
    int[] batchCbvRoot = EMPTY_INT;
    GpuBuffer[] batchBBufObj = EMPTY_BUF;
    Dx12GpuTextureView[] batchBTexViewObj = EMPTY_TEX_VIEW;
    long[] batchVarCbvBuf = EMPTY_LONG;
    long[] batchVarCbvOff = EMPTY_LONG;
    final LongSetScratch cbvVbSet = new LongSetScratch();
    final LongSetScratch indexBufSet = new LongSetScratch();
    final LongSetScratch texViewSet = new LongSetScratch();
    final ArrayList<RenderPass.Draw<?>> scratchDrawBatch = new ArrayList<>();

    void ensureBatchCapacity(int n, int cells) {
        if (this.batchIdxBuf.length < n) {
            this.batchIdxBuf = new long[n];
            this.batchIdxType = new int[n];
            this.batchIdxCount = new int[n];
            this.batchFirstIdx = new int[n];
            this.batchBaseVert = new int[n];
            this.batchVbSlot = new int[n];
            this.batchVbBuf = new long[n];
            this.batchVbOff = new long[n];
            this.batchVbStride = new int[n];
            this.batchVarCbvBuf = new long[n];
            this.batchVarCbvOff = new long[n];
        }
        if (this.batchBBuf.length < cells) {
            this.batchBBuf = new long[cells];
            this.batchBOff = new long[cells];
            this.batchBLen = new long[cells];
            this.batchBView = new long[cells];
        }
    }

    void ensureBindingScratch(int bc) {
        if (this.batchBindingSlot.length < bc) {
            this.batchBindingSlot = new int[bc];
            this.batchCbvRoot = new int[bc];
            this.batchBBufObj = new GpuBuffer[bc];
            this.batchBTexViewObj = new Dx12GpuTextureView[bc];
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    <T> List<RenderPass.Draw<T>> materialize(Collection<RenderPass.Draw<T>> draws) {
        if (draws instanceof List<?>) {
            return (List<RenderPass.Draw<T>>) draws;
        }
        this.scratchDrawBatch.clear();
        this.scratchDrawBatch.addAll((Collection) draws);
        return (List) this.scratchDrawBatch;
    }
}
