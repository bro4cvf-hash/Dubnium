package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 8B (ImmediatelyFast-style): Skips redundant staging buffer mapping, CPU copy, and GPU
 * buffer upload in {@link StagedVertexBuffer#uploadDrawsToBuffers} when a small static vertex
 * buffer ({@code <= 64 KB}, no quad sorting / index buffer) matches the exact byte size and
 * 64-bit FNV-1a content hash last uploaded into that same pooled {@link GpuBuffer} instance.
 *
 * <p>Wave 11B: Tightens the cache cap to {@code <= 16 KB} and {@code <= 32} draws (small static
 * HUD buffers only) and adds per-slot adaptive miss backoff so dynamic buffers that change every
 * frame stop paying FNV-1a hashing overhead (2 consecutive misses back off for
 * {@code min(64, 4 << backoff)} frames, clearing the stored hash sentinel {@code size = -1} while
 * skipping so wake-up probes can never false-hit against stale GPU contents).
 *
 * <p>Verified via MC 26.2 bytecode: {@code StagedVertexBuffer.GpuBufferPool} is strictly private
 * to each {@code StagedVertexBuffer} instance, so tracking up to 4 pooled {@link GpuBuffer}
 * entries per instance and invalidating any entry whenever that buffer is overwritten guarantees
 * zero stale geometry. Always calls {@code Draw.freeVertexData()} before cancelling to avoid
 * native off-heap memory leaks.
 */
@Mixin(value = StagedVertexBuffer.class, remap = false)
public abstract class StagedVertexBufferPerfMixin {
    @Unique
    private static final int DX12_MAX_CACHED_BYTES = 16384;

    @Unique
    private static final int DX12_MAX_CACHED_DRAWS = 32;

    @Unique
    private static final int DX12_MAX_SKIP_FRAMES = 64;

    @Unique
    private static final int DX12_MISS_THRESHOLD = 2;

    @Unique
    private static final int DX12_CACHE_SLOTS = 4;

    @Unique
    private static final long DX12_FNV1A_OFFSET = 0xcbf29ce484222325L;

    @Unique
    private static final long DX12_FNV1A_PRIME = 0x100000001b3L;

    @Unique
    private static final VarHandle DX12_DRAW_QUAD_SORTING_VH;
    @Unique
    private static final VarHandle DX12_DRAW_VERTEX_SLICES_VH;
    @Unique
    private static final VarHandle DX12_DRAW_VERTEX_OFFSET_VH;
    @Unique
    private static final VarHandle DX12_DRAW_VERTEX_COUNT_VH;
    @Unique
    private static final MethodHandle DX12_DRAW_FREE_VERTEX_DATA_MH;
    @Unique
    private static final boolean DX12_HANDLES_OK;

    static {
        VarHandle quadSortingVh = null;
        VarHandle vertexSlicesVh = null;
        VarHandle vertexOffsetVh = null;
        VarHandle vertexCountVh = null;
        MethodHandle freeVertexDataMh = null;
        boolean ok = false;
        try {
            Class<?> drawClass = Class.forName(
                    "net.minecraft.client.renderer.StagedVertexBuffer$Draw",
                    false,
                    StagedVertexBuffer.class.getClassLoader());
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(drawClass, MethodHandles.lookup());
            quadSortingVh = lookup.findVarHandle(
                    drawClass, "quadSorting", com.mojang.blaze3d.vertex.VertexSorting.class);
            vertexSlicesVh = lookup.findVarHandle(drawClass, "vertexBufferSlices", List.class);
            vertexOffsetVh = lookup.findVarHandle(drawClass, "vertexOffset", int.class);
            vertexCountVh = lookup.findVarHandle(drawClass, "vertexCount", int.class);
            MethodHandle rawFree = lookup.findVirtual(
                    drawClass, "freeVertexData", MethodType.methodType(void.class));
            freeVertexDataMh = rawFree.asType(MethodType.methodType(void.class, Object.class));
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        DX12_DRAW_QUAD_SORTING_VH = quadSortingVh;
        DX12_DRAW_VERTEX_SLICES_VH = vertexSlicesVh;
        DX12_DRAW_VERTEX_OFFSET_VH = vertexOffsetVh;
        DX12_DRAW_VERTEX_COUNT_VH = vertexCountVh;
        DX12_DRAW_FREE_VERTEX_DATA_MH = freeVertexDataMh;
        DX12_HANDLES_OK = ok;
    }

    @Unique
    private final GpuBuffer[] dx12_cacheBufs = new GpuBuffer[DX12_CACHE_SLOTS];
    @Unique
    private final int[] dx12_cacheSizes = new int[DX12_CACHE_SLOTS];
    @Unique
    private final long[] dx12_cacheHashes = new long[DX12_CACHE_SLOTS];
    @Unique
    private final int[] dx12_cacheMisses = new int[DX12_CACHE_SLOTS];
    @Unique
    private final int[] dx12_cacheBackoff = new int[DX12_CACHE_SLOTS];
    @Unique
    private final int[] dx12_cacheSkipRemaining = new int[DX12_CACHE_SLOTS];
    @Unique
    private int dx12_nextSlot;

    @Inject(method = "uploadDrawsToBuffers", at = @At("HEAD"), cancellable = true, remap = false)
    @SuppressWarnings("unchecked")
    private void dx12_skipIdenticalUpload(
            GpuDevice device,
            List<?> draws,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            int vertexSize,
            int indexSize,
            CallbackInfo ci) {
        if (!DX12_HANDLES_OK || vertexBuffer == null || vertexBuffer.isClosed()) {
            return;
        }
        if (indexBuffer != null || indexSize != 0 || vertexSize <= 0 || vertexSize > DX12_MAX_CACHED_BYTES) {
            dx12_invalidateBuffer(vertexBuffer);
            return;
        }
        if (draws == null || draws.isEmpty()) {
            return;
        }
        int drawCount = draws.size();
        if (drawCount > DX12_MAX_CACHED_DRAWS) {
            dx12_invalidateBuffer(vertexBuffer);
            return;
        }

        int matchIdx = dx12_findSlot(vertexBuffer);
        if (matchIdx >= 0 && this.dx12_cacheSkipRemaining[matchIdx] > 0) {
            this.dx12_cacheSkipRemaining[matchIdx]--;
            // Invalidate stored baseline hash while skipping so wake-up can never false-hit stale GPU data.
            this.dx12_cacheSizes[matchIdx] = -1;
            return;
        }

        try {
            long hash = DX12_FNV1A_OFFSET;
            hash = dx12_mixInt(hash, vertexSize);
            hash = dx12_mixInt(hash, drawCount);
            for (int i = 0; i < drawCount; i++) {
                Object draw = draws.get(i);
                int vCount = (int) DX12_DRAW_VERTEX_COUNT_VH.get(draw);
                if (vCount == 0) {
                    continue;
                }
                if (DX12_DRAW_QUAD_SORTING_VH.get(draw) != null) {
                    dx12_invalidateBuffer(vertexBuffer);
                    return;
                }
                int vOffset = (int) DX12_DRAW_VERTEX_OFFSET_VH.get(draw);
                hash = dx12_mixInt(hash, vOffset);
                hash = dx12_mixInt(hash, vCount);

                List<ByteBufferBuilder.Result> slices =
                        (List<ByteBufferBuilder.Result>) DX12_DRAW_VERTEX_SLICES_VH.get(draw);
                int sliceCount = slices.size();
                for (int s = 0; s < sliceCount; s++) {
                    ByteBuffer buf = slices.get(s).byteBuffer();
                    int pos = buf.position();
                    int limit = buf.limit();
                    hash = dx12_mixInt(hash, limit - pos);
                    int idx = pos;
                    int end8 = limit - 8;
                    while (idx <= end8) {
                        hash = dx12_mixLong(hash, buf.getLong(idx));
                        idx += 8;
                    }
                    while (idx < limit) {
                        hash ^= (buf.get(idx) & 0xffL);
                        hash *= DX12_FNV1A_PRIME;
                        idx++;
                    }
                }
            }

            if (matchIdx >= 0
                    && this.dx12_cacheSizes[matchIdx] == vertexSize
                    && this.dx12_cacheHashes[matchIdx] == hash) {
                this.dx12_cacheMisses[matchIdx] = 0;
                this.dx12_cacheBackoff[matchIdx] = 0;
                this.dx12_cacheSkipRemaining[matchIdx] = 0;
                for (int i = 0; i < drawCount; i++) {
                    Object draw = draws.get(i);
                    if ((int) DX12_DRAW_VERTEX_COUNT_VH.get(draw) != 0) {
                        DX12_DRAW_FREE_VERTEX_DATA_MH.invokeExact(draw);
                    }
                }
                ci.cancel();
                return;
            }

            if (matchIdx >= 0) {
                boolean hadBaseline = this.dx12_cacheSizes[matchIdx] > 0;
                this.dx12_cacheSizes[matchIdx] = vertexSize;
                this.dx12_cacheHashes[matchIdx] = hash;
                if (hadBaseline) {
                    int misses = ++this.dx12_cacheMisses[matchIdx];
                    if (misses >= DX12_MISS_THRESHOLD) {
                        int backoff = this.dx12_cacheBackoff[matchIdx];
                        this.dx12_cacheSkipRemaining[matchIdx] = Math.min(DX12_MAX_SKIP_FRAMES, 4 << backoff);
                        if (backoff < 4) {
                            this.dx12_cacheBackoff[matchIdx] = backoff + 1;
                        }
                        this.dx12_cacheMisses[matchIdx] = 0;
                        // Keep this frame's uploaded baseline; only skipping a future frame clears it to -1.
                    }
                }
            } else {
                int slot = this.dx12_nextSlot;
                this.dx12_nextSlot = (slot + 1) & (DX12_CACHE_SLOTS - 1);
                this.dx12_cacheBufs[slot] = vertexBuffer;
                this.dx12_cacheSizes[slot] = vertexSize;
                this.dx12_cacheHashes[slot] = hash;
                this.dx12_cacheMisses[slot] = 0;
                this.dx12_cacheBackoff[slot] = 0;
                this.dx12_cacheSkipRemaining[slot] = 0;
            }
        } catch (Throwable ignored) {
            dx12_invalidateBuffer(vertexBuffer);
        }
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void dx12_clearUploadCacheOnClose(CallbackInfo ci) {
        Arrays.fill(this.dx12_cacheBufs, null);
        Arrays.fill(this.dx12_cacheSizes, 0);
        Arrays.fill(this.dx12_cacheHashes, 0L);
        Arrays.fill(this.dx12_cacheMisses, 0);
        Arrays.fill(this.dx12_cacheBackoff, 0);
        Arrays.fill(this.dx12_cacheSkipRemaining, 0);
        this.dx12_nextSlot = 0;
    }

    @Unique
    private int dx12_findSlot(GpuBuffer buf) {
        for (int i = 0; i < DX12_CACHE_SLOTS; i++) {
            if (this.dx12_cacheBufs[i] == buf) {
                return i;
            }
        }
        return -1;
    }

    @Unique
    private void dx12_invalidateBuffer(GpuBuffer buf) {
        int idx = dx12_findSlot(buf);
        if (idx >= 0) {
            this.dx12_cacheBufs[idx] = null;
            this.dx12_cacheSizes[idx] = 0;
            this.dx12_cacheHashes[idx] = 0L;
            this.dx12_cacheMisses[idx] = 0;
            this.dx12_cacheBackoff[idx] = 0;
            this.dx12_cacheSkipRemaining[idx] = 0;
        }
    }

    @Unique
    private static long dx12_mixInt(long hash, int value) {
        hash ^= (value & 0xffffffffL);
        return hash * DX12_FNV1A_PRIME;
    }

    @Unique
    private static long dx12_mixLong(long hash, long value) {
        hash ^= value;
        hash *= DX12_FNV1A_PRIME;
        return hash;
    }
}
