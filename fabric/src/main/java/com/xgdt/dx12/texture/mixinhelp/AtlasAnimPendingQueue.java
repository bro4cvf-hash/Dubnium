package com.xgdt.dx12.texture.mixinhelp;

import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Per-atlas pending staggered GPU animated-texture upload queue.
 * Keeps {@link AtlasAnimDispatcher} small while isolating multi-atlas state.
 */
final class AtlasAnimPendingQueue {

    private static final int UPDATE_STRUCT_BYTES = 48;

    private static Batch[] batches = new Batch[4];
    private static int batchCount;
    private static volatile boolean hasPending;
    private static ByteBuffer drainBuf;
    private static int[] mipLevelsScratch = new int[16];
    private static int[] mipCountsScratch = new int[16];

    private AtlasAnimPendingQueue() {
    }

    static boolean hasPending() {
        return hasPending;
    }

    static void flushExistingForCache(Dx12CommandEncoderBackend encoder, AtlasAnimCache cache) {
        Batch b = findBatch(cache);
        if (b == null || !b.active) {
            return;
        }
        if (b.isValid() && b.cacheGen == Dx12GpuAnimTexNative.getCacheGeneration()) {
            dispatchRange(encoder, b, b.cursor, b.total);
        }
        b.clear();
        recomputeHasPending();
    }

    static void enqueue(
            AtlasAnimCache cache,
            Dx12GpuTexture atlasTex,
            long cacheGen,
            int mips,
            int total,
            int startCursor,
            int sliceSize,
            int[] srcASlots,
            int[] srcBSlots,
            int[] dstX,
            int[] dstY,
            int[] dstW,
            int[] dstH,
            int[] dstPad,
            int[] flags,
            float[] blends,
            int[] interpOrder,
            int interpCount,
            int[] stepOrder,
            int stepCount) {
        int remaining = total - startCursor;
        if (remaining <= 0 || mips <= 0 || atlasTex == null || atlasTex.isClosed()) {
            return;
        }
        Batch b = findOrCreateBatch(cache);
        b.ensureCapacity(total);
        int out = 0;
        for (int k = 0; k < interpCount; k++) {
            out = copyEntry(b, out, interpOrder[k], srcASlots, srcBSlots, dstX, dstY, dstW, dstH, dstPad, flags, blends);
        }
        for (int k = 0; k < stepCount; k++) {
            out = copyEntry(b, out, stepOrder[k], srcASlots, srcBSlots, dstX, dstY, dstW, dstH, dstPad, flags, blends);
        }
        b.atlasTex = atlasTex;
        b.atlasHandle = atlasTex.handle();
        b.cacheGen = cacheGen;
        b.mips = mips;
        b.cursor = startCursor;
        b.total = out;
        b.sliceSize = Math.max(1, sliceSize);
        b.active = out > startCursor;
        recomputeHasPending();
    }

    static void drainOneSliceAll() {
        if (!hasPending) {
            return;
        }
        if (!Dx12GpuAnimTexNative.isLibraryLoaded() || !Dx12GpuAnimTexNative.isReady()) {
            clearAll();
            return;
        }
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null || encoder.dx12HasActiveRenderPass()) {
            return;
        }
        boolean anyActive = false;
        long liveGen = Dx12GpuAnimTexNative.getCacheGeneration();
        for (int i = 0; i < batchCount; i++) {
            Batch b = batches[i];
            if (b == null || !b.active) {
                continue;
            }
            if (!b.isValid() || b.cacheGen != liveGen) {
                b.clear();
                continue;
            }
            int end = AnimTexStagger.nextSliceEnd(b.cursor, b.sliceSize, b.total);
            if (end > b.cursor) {
                if (!dispatchRange(encoder, b, b.cursor, end)) {
                    b.clear();
                    continue;
                }
                b.cursor = end;
            }
            if (b.cursor >= b.total) {
                b.clear();
            } else {
                anyActive = true;
            }
        }
        hasPending = anyActive;
    }

    static void clearForCache(AtlasAnimCache cache) {
        if (cache == null || !hasPending) {
            return;
        }
        Batch b = findBatch(cache);
        if (b != null) {
            b.clear();
            recomputeHasPending();
        }
    }

    static void clearAll() {
        for (int i = 0; i < batchCount; i++) {
            if (batches[i] != null) {
                batches[i].clear();
            }
        }
        hasPending = false;
    }

    private static boolean dispatchRange(Dx12CommandEncoderBackend encoder, Batch b, int start, int end) {
        int count = end - start;
        if (count <= 0) {
            return true;
        }
        encoder.dx12EnsureListOpen();
        long cmdCtx = encoder.dx12NativeHandle();
        if (cmdCtx == 0L) {
            return false;
        }
        int totalUpdates = b.mips * count;
        ensureDrainScratch(b.mips, totalUpdates);
        ByteBuffer buf = drainBuf;
        buf.clear();
        for (int mip = 0; mip < b.mips; mip++) {
            mipLevelsScratch[mip] = mip;
            mipCountsScratch[mip] = count;
            for (int i = start; i < end; i++) {
                buf.putInt(b.srcASlots[i]);
                buf.putInt(b.srcBSlots[i]);
                buf.putInt(b.dstX[i] >> mip);
                buf.putInt(b.dstY[i] >> mip);
                buf.putInt(Math.max(1, b.dstW[i] >> mip));
                buf.putInt(Math.max(1, b.dstH[i] >> mip));
                buf.putInt(mip);
                buf.putInt(b.flags[i]);
                buf.putFloat(b.blends[i]);
                buf.putInt(b.dstPad[i] >> mip);
                buf.putInt(0);
                buf.putInt(0);
            }
        }
        buf.flip();
        boolean ok = Dx12GpuAnimTexNative.dispatchAtlasMips(
            cmdCtx, b.atlasHandle, mipLevelsScratch, mipCountsScratch, b.mips, buf, 0, totalUpdates);
        encoder.dx12InvalidatePsoAndDescriptorCache();
        if (!ok) {
            return false;
        }
        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ANIM_TEX, totalUpdates, 0, 0L);
        return true;
    }

    private static int copyEntry(
            Batch b, int out, int srcIdx,
            int[] srcASlots, int[] srcBSlots, int[] dstX, int[] dstY,
            int[] dstW, int[] dstH, int[] dstPad, int[] flags, float[] blends) {
        b.srcASlots[out] = srcASlots[srcIdx];
        b.srcBSlots[out] = srcBSlots[srcIdx];
        b.dstX[out] = dstX[srcIdx];
        b.dstY[out] = dstY[srcIdx];
        b.dstW[out] = dstW[srcIdx];
        b.dstH[out] = dstH[srcIdx];
        b.dstPad[out] = dstPad[srcIdx];
        b.flags[out] = flags[srcIdx];
        b.blends[out] = blends[srcIdx];
        return out + 1;
    }

    private static Batch findBatch(AtlasAnimCache cache) {
        for (int i = 0; i < batchCount; i++) {
            Batch b = batches[i];
            if (b != null && b.cache == cache) {
                return b;
            }
        }
        return null;
    }

    private static Batch findOrCreateBatch(AtlasAnimCache cache) {
        Batch existing = findBatch(cache);
        if (existing != null) {
            return existing;
        }
        if (batchCount == batches.length) {
            batches = Arrays.copyOf(batches, batches.length << 1);
        }
        Batch created = new Batch(cache);
        batches[batchCount++] = created;
        return created;
    }

    private static void recomputeHasPending() {
        for (int i = 0; i < batchCount; i++) {
            if (batches[i] != null && batches[i].active) {
                hasPending = true;
                return;
            }
        }
        hasPending = false;
    }

    private static void ensureDrainScratch(int mips, int totalUpdates) {
        if (mipLevelsScratch.length < mips) {
            int cap = Math.max(mips, mipLevelsScratch.length * 2);
            mipLevelsScratch = new int[cap];
            mipCountsScratch = new int[cap];
        }
        int neededBytes = totalUpdates * UPDATE_STRUCT_BYTES;
        if (drainBuf == null || drainBuf.capacity() < neededBytes) {
            int capBytes = Math.max(neededBytes, AtlasAnimCache.INITIAL_CAPACITY * UPDATE_STRUCT_BYTES);
            drainBuf = ByteBuffer.allocateDirect(capBytes).order(ByteOrder.nativeOrder());
        }
    }

    private static final class Batch {
        final AtlasAnimCache cache;
        Dx12GpuTexture atlasTex;
        long atlasHandle;
        long cacheGen;
        int mips;
        int cursor;
        int total;
        int sliceSize;
        boolean active;
        int[] srcASlots = new int[64];
        int[] srcBSlots = new int[64];
        int[] dstX = new int[64];
        int[] dstY = new int[64];
        int[] dstW = new int[64];
        int[] dstH = new int[64];
        int[] dstPad = new int[64];
        int[] flags = new int[64];
        float[] blends = new float[64];

        Batch(AtlasAnimCache cache) {
            this.cache = cache;
        }

        boolean isValid() {
            return this.active
                && this.atlasTex != null
                && !this.atlasTex.isClosed()
                && this.atlasTex.handle() == this.atlasHandle
                && this.atlasHandle != 0L;
        }

        void ensureCapacity(int count) {
            if (this.srcASlots.length >= count) {
                return;
            }
            int cap = Math.max(count, this.srcASlots.length << 1);
            this.srcASlots = new int[cap];
            this.srcBSlots = new int[cap];
            this.dstX = new int[cap];
            this.dstY = new int[cap];
            this.dstW = new int[cap];
            this.dstH = new int[cap];
            this.dstPad = new int[cap];
            this.flags = new int[cap];
            this.blends = new float[cap];
        }

        void clear() {
            this.active = false;
            this.atlasTex = null;
            this.atlasHandle = 0L;
            this.cursor = 0;
            this.total = 0;
        }
    }
}
