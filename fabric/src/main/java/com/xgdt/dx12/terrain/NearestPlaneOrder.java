package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Front-to-back quantized plane quad sorter (Polydium-style) for packed GPU terrain buckets.
 *
 * <p>Sorts quads inside each cardinal facing bucket ({@code 0:+X, 1:-X, 2:+Y, 3:-Y, 4:+Z, 5:-Z})
 * descending by quantized coordinate along the bucket normal so near faces draw first and
 * maximize hardware Early-Z rejection. Unoriented quads (bucket {@code 6}) are left untouched.
 *
 * <p>Uses thread-local scratch arrays ({@code long[] order}, {@code int[] dst}) and an early-exit
 * monotonicity scan for zero steady-state GC overhead.
 */
public final class NearestPlaneOrder {
    /** Quantized plane subdivisions per block (1/32 block resolution; matches Polydium). */
    public static final int STEPS_PER_PLANE = 32;
    /** Number of cardinal facing buckets ({@code 0:+X..5:-Z}); bucket {@code 6} is unoriented. */
    public static final int CARDINAL_BUCKET_COUNT = 6;

    // GpuTerrainVertexPacker quantizes position as round((coord + 16.0) * 1024.0) into uint16 [0..65535].
    private static final int COORD_SUBSTEPS_PER_BLOCK = 1024;
    private static final int PLANE_SHIFT = Integer.numberOfTrailingZeros(COORD_SUBSTEPS_PER_BLOCK / STEPS_PER_PLANE);
    private static final int MAX_PLANE = 65535 >>> PLANE_SHIFT; // 2047

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private NearestPlaneOrder() {}

    private static final class Scratch {
        long[] order = new long[512];
        int[] dst = new int[512 * (GpuTerrainVertexPacker.PACKED_STRIDE_20)];

        void ensure(int quadCount, int quadInts) {
            if (order.length < quadCount) {
                order = new long[growCapacity(order.length, quadCount)];
            }
            int neededInts = quadCount * quadInts;
            if (dst.length < neededInts) {
                dst = new int[growCapacity(dst.length, neededInts)];
            }
        }

        private static int growCapacity(int current, int needed) {
            int next = Math.max(current, 64);
            while (next < needed) {
                next = Math.max(next * 2, needed);
            }
            return next;
        }
    }

    /**
     * Sorts all cardinal buckets ({@code 0..5}) in both solid and cutout buffers of {@code res}.
     */
    public static void sortResult(GpuTerrainVertexPacker.PackResult res) {
        if (res == null) {
            return;
        }
        if (res.solidVertexCount > 0 && res.solidBuffer != null) {
            sortBuckets(res.solidBuffer, res.solidBucketOffsetVerts, res.solidBucketQuadCounts, res.vertexStride);
        }
        if (res.cutoutVertexCount > 0 && res.cutoutBuffer != null) {
            sortBuckets(res.cutoutBuffer, res.cutoutBucketOffsetVerts, res.cutoutBucketQuadCounts, res.vertexStride);
        }
    }

    /**
     * Sorts cardinal facing buckets ({@code 0:+X..5:-Z}) inside a packed vertex buffer.
     */
    public static void sortBuckets(
            ByteBuffer buffer,
            int[] bucketOffsetVerts,
            int[] bucketQuadCounts,
            int vertexStride) {
        if (buffer == null || bucketOffsetVerts == null || bucketQuadCounts == null) {
            return;
        }
        int count = Math.min(CARDINAL_BUCKET_COUNT, Math.min(bucketOffsetVerts.length, bucketQuadCounts.length));
        for (int b = 0; b < count; b++) {
            int quads = bucketQuadCounts[b];
            if (quads >= 2) {
                sortBucket(buffer, bucketOffsetVerts[b] * vertexStride, quads, vertexStride, b);
            }
        }
    }

    /**
     * Sorts {@code quadCount} packed quads starting at {@code baseByteOffset} inside {@code buffer}
     * descending along the cardinal normal of {@code bucket} ({@code 0:+X..5:-Z}).
     *
     * <p>Preserves all vertex bytes verbatim for both 16B and 20B vertex strides and is stable
     * for quads sharing the same quantized plane. Returns {@code true} if quads were reordered,
     * or {@code false} on early-exit (already sorted, {@code quadCount < 2}, or unoriented bucket).
     */
    public static boolean sortBucket(
            ByteBuffer buffer,
            int baseByteOffset,
            int quadCount,
            int vertexStride,
            int bucket) {
        if (buffer == null || quadCount < 2 || bucket < 0 || bucket >= CARDINAL_BUCKET_COUNT) {
            return false;
        }
        if (vertexStride != GpuTerrainVertexPacker.PACKED_STRIDE_16
                && vertexStride != GpuTerrainVertexPacker.PACKED_STRIDE_20) {
            return false;
        }

        final int axis = bucket >>> 1;           // 0=X, 1=Y, 2=Z
        final int axisByteOffset = axis << 1;    // offset 0, 2, or 4 within each packed vertex
        final boolean negative = (bucket & 1) != 0;
        final int quadBytes = vertexStride << 2;
        final int quadInts = vertexStride;       // (vertexStride * 4) / 4

        Scratch s = SCRATCH.get();
        s.ensure(quadCount, quadInts);
        long[] order = s.order;

        int prevKey = Integer.MAX_VALUE;
        boolean alreadySorted = true;
        for (int i = 0; i < quadCount; i++) {
            int qOff = baseByteOffset + i * quadBytes + axisByteOffset;
            int p0 = buffer.getShort(qOff) & 0xFFFF;
            int p1 = buffer.getShort(qOff + vertexStride) & 0xFFFF;
            int p2 = buffer.getShort(qOff + (vertexStride << 1)) & 0xFFFF;
            int p3 = buffer.getShort(qOff + vertexStride * 3) & 0xFFFF;
            int avgPlane = ((p0 + p1 + p2 + p3) >>> 2) >>> PLANE_SHIFT;
            int key = negative ? (MAX_PLANE - avgPlane) : avgPlane;
            if (key > prevKey) {
                alreadySorted = false;
            }
            prevKey = key;
            // Invert key so ascending Arrays.sort produces descending key order,
            // while ascending original index i preserves tie stability.
            order[i] = (((long) (MAX_PLANE - key)) << 32) | (i & 0xFFFFFFFFL);
        }

        if (alreadySorted) {
            return false;
        }

        Arrays.sort(order, 0, quadCount);

        int[] dst = s.dst;
        for (int outIdx = 0; outIdx < quadCount; outIdx++) {
            int srcIdx = (int) order[outIdx];
            int srcByteOff = baseByteOffset + srcIdx * quadBytes;
            int dstIntOff = outIdx * quadInts;
            for (int j = 0; j < quadInts; j++) {
                dst[dstIntOff + j] = buffer.getInt(srcByteOff + (j << 2));
            }
        }

        int totalInts = quadCount * quadInts;
        for (int j = 0; j < totalInts; j++) {
            buffer.putInt(baseByteOffset + (j << 2), dst[j]);
        }
        return true;
    }
}
