package com.xgdt.dx12.terrain;

/**
 * Sorts packed translucent terrain quads back-to-front by squared centroid distance
 * from a reference point (default section center {@code (8, 8, 8)}).
 *
 * <p>Supports both 16-byte and 20-byte packed vertex strides produced by
 * {@link DirectTerrainPackMath#writePackedVertex}. Pure Java with zero Minecraft
 * dependencies so sorting behavior can be unit tested directly.
 */
public final class TranslucentQuadSorter {
    public static final int STRIDE_16 = 16;
    public static final int STRIDE_20 = 20;
    public static final int VERTS_PER_QUAD = 4;
    public static final float DEFAULT_REF = 8.0f;

    /** Controlled by {@code -Ddx12.translucentQuadSort} (default {@code true}). */
    public static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("dx12.translucentQuadSort", "true"));

    private static final int INSERTION_SORT_THRESHOLD = 32;
    private static final float POS_OFFSET = DirectTerrainPackMath.POS_OFFSET;
    private static final float INV_POS_SCALE = 1.0f / DirectTerrainPackMath.POS_SCALE;

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private TranslucentQuadSorter() {}

    /** Sorts {@code byte[]}-packed translucent quads outer-to-inner around section center. */
    public static void sortBackToFront(byte[] data, int quadCount, int vertexStride) {
        sortBackToFront(data, quadCount, vertexStride, DEFAULT_REF, DEFAULT_REF, DEFAULT_REF);
    }

    /** Sorts {@code byte[]}-packed translucent quads back-to-front from {@code (refX, refY, refZ)}. */
    public static void sortBackToFront(
            byte[] data, int quadCount, int vertexStride, float refX, float refY, float refZ) {
        if (!ENABLED || data == null || quadCount <= 1 || !isValidStride(vertexStride)) {
            return;
        }
        int quadBytes = vertexStride * VERTS_PER_QUAD;
        int totalBytes = quadCount * quadBytes;
        if (data.length < totalBytes) {
            return;
        }

        Scratch s = SCRATCH.get();
        s.ensureQuads(quadCount);
        float[] keys = s.keys;
        int[] order = s.order;
        boolean sorted = true;
        float prevKey = Float.POSITIVE_INFINITY;

        for (int q = 0; q < quadCount; q++) {
            float key = quadDistSqBytes(data, q * quadBytes, vertexStride, refX, refY, refZ);
            keys[q] = key;
            order[q] = q;
            if (key > prevKey) {
                sorted = false;
            }
            prevKey = key;
        }
        if (sorted) {
            return;
        }

        sortOrderDescendingStable(order, s.mergeOrder, keys, quadCount);
        s.ensureBytes(totalBytes);
        byte[] tmp = s.tmpBytes;
        for (int i = 0; i < quadCount; i++) {
            System.arraycopy(data, order[i] * quadBytes, tmp, i * quadBytes, quadBytes);
        }
        System.arraycopy(tmp, 0, data, 0, totalBytes);
    }

    /** Sorts {@code int[]}-packed translucent quads outer-to-inner around section center. */
    public static void sortBackToFrontInts(int[] data, int quadCount, int vertexStride) {
        sortBackToFrontInts(data, quadCount, vertexStride, DEFAULT_REF, DEFAULT_REF, DEFAULT_REF);
    }

    /** Sorts {@code int[]}-packed translucent quads back-to-front from {@code (refX, refY, refZ)}. */
    public static void sortBackToFrontInts(
            int[] data, int quadCount, int vertexStride, float refX, float refY, float refZ) {
        if (!ENABLED || data == null || quadCount <= 1 || !isValidStride(vertexStride)) {
            return;
        }
        int vertInts = vertexStride >>> 2;
        int quadInts = vertInts * VERTS_PER_QUAD;
        int totalInts = quadCount * quadInts;
        if (data.length < totalInts) {
            return;
        }

        Scratch s = SCRATCH.get();
        s.ensureQuads(quadCount);
        float[] keys = s.keys;
        int[] order = s.order;
        boolean sorted = true;
        float prevKey = Float.POSITIVE_INFINITY;

        for (int q = 0; q < quadCount; q++) {
            float key = quadDistSqInts(data, q * quadInts, vertInts, refX, refY, refZ);
            keys[q] = key;
            order[q] = q;
            if (key > prevKey) {
                sorted = false;
            }
            prevKey = key;
        }
        if (sorted) {
            return;
        }

        sortOrderDescendingStable(order, s.mergeOrder, keys, quadCount);
        s.ensureInts(totalInts);
        int[] tmp = s.tmpInts;
        for (int i = 0; i < quadCount; i++) {
            System.arraycopy(data, order[i] * quadInts, tmp, i * quadInts, quadInts);
        }
        System.arraycopy(tmp, 0, data, 0, totalInts);
    }

    private static boolean isValidStride(int vertexStride) {
        return vertexStride == STRIDE_16 || vertexStride == STRIDE_20;
    }

    private static float quadDistSqBytes(
            byte[] data, int quadByteOff, int vertexStride, float refX, float refY, float refZ) {
        int sumPx = 0;
        int sumPy = 0;
        int sumPz = 0;
        for (int v = 0; v < VERTS_PER_QUAD; v++) {
            int off = quadByteOff + v * vertexStride;
            sumPx += (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
            sumPy += (data[off + 2] & 0xFF) | ((data[off + 3] & 0xFF) << 8);
            sumPz += (data[off + 4] & 0xFF) | ((data[off + 5] & 0xFF) << 8);
        }
        return centroidDistSq(sumPx, sumPy, sumPz, refX, refY, refZ);
    }

    private static float quadDistSqInts(
            int[] data, int quadIntOff, int vertInts, float refX, float refY, float refZ) {
        int sumPx = 0;
        int sumPy = 0;
        int sumPz = 0;
        for (int v = 0; v < VERTS_PER_QUAD; v++) {
            int off = quadIntOff + v * vertInts;
            int w0 = data[off];
            int w1 = data[off + 1];
            sumPx += w0 & 0xFFFF;
            sumPy += (w0 >>> 16) & 0xFFFF;
            sumPz += w1 & 0xFFFF;
        }
        return centroidDistSq(sumPx, sumPy, sumPz, refX, refY, refZ);
    }

    private static float centroidDistSq(
            int sumPx, int sumPy, int sumPz, float refX, float refY, float refZ) {
        float dx = (sumPx * 0.25f) * INV_POS_SCALE - POS_OFFSET - refX;
        float dy = (sumPy * 0.25f) * INV_POS_SCALE - POS_OFFSET - refY;
        float dz = (sumPz * 0.25f) * INV_POS_SCALE - POS_OFFSET - refZ;
        return dx * dx + dy * dy + dz * dz;
    }

    /** Stable descending sort: ties preserve original index order. */
    private static void sortOrderDescendingStable(int[] order, int[] aux, float[] keys, int n) {
        if (n <= INSERTION_SORT_THRESHOLD) {
            for (int i = 1; i < n; i++) {
                int idx = order[i];
                float key = keys[idx];
                int j = i - 1;
                while (j >= 0 && keys[order[j]] < key) {
                    order[j + 1] = order[j];
                    j--;
                }
                order[j + 1] = idx;
            }
            return;
        }

        int[] src = order;
        int[] dst = aux;
        for (int width = 1; width < n; width <<= 1) {
            for (int left = 0; left < n; left += width << 1) {
                int mid = Math.min(left + width, n);
                int right = Math.min(left + (width << 1), n);
                int i = left;
                int j = mid;
                int k = left;
                while (i < mid && j < right) {
                    if (keys[src[i]] >= keys[src[j]]) {
                        dst[k++] = src[i++];
                    } else {
                        dst[k++] = src[j++];
                    }
                }
                while (i < mid) dst[k++] = src[i++];
                while (j < right) dst[k++] = src[j++];
            }
            int[] swap = src;
            src = dst;
            dst = swap;
        }
        if (src != order) {
            System.arraycopy(src, 0, order, 0, n);
        }
    }

    private static final class Scratch {
        int[] order = new int[64];
        int[] mergeOrder = new int[64];
        float[] keys = new float[64];
        byte[] tmpBytes = new byte[0];
        int[] tmpInts = new int[0];

        void ensureQuads(int quadCount) {
            if (order.length < quadCount) {
                int cap = growCap(order.length, quadCount);
                order = new int[cap];
                mergeOrder = new int[cap];
                keys = new float[cap];
            }
        }

        void ensureBytes(int byteCount) {
            if (tmpBytes.length < byteCount) {
                tmpBytes = new byte[growCap(Math.max(tmpBytes.length, 256), byteCount)];
            }
        }

        void ensureInts(int intCount) {
            if (tmpInts.length < intCount) {
                tmpInts = new int[growCap(Math.max(tmpInts.length, 64), intCount)];
            }
        }

        private static int growCap(int current, int needed) {
            int next = Math.max(current, 64);
            while (next < needed) {
                next = Math.max(next << 1, needed);
            }
            return next;
        }
    }
}
