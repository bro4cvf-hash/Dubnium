package com.xgdt.dx12.gui.mixinhelp;

import java.util.Arrays;

/**
 * Pure-Java per-depth primitive rect store + 64-bit coarse tile mask for
 * {@link GuiRenderStateUnionTracker}. Replaces O(N) pointer-chasing
 * {@code list.get(i).bounds()} scans with a single contiguous {@code int[]}
 * buffer and an exact (zero false-negative) 8x8 wrapped 32px occupancy mask.
 */
public final class GuiDepthBoundsIndex {

    private static final int INITIAL_DEPTHS = 32;
    private static final int INITIAL_RECT_INTS = 64 * 4;
    private static final long FULL_MASK = ~0L;

    private int[][] depthRects;
    private int[] depthRectInts;
    private long[] depthTileMask;

    public GuiDepthBoundsIndex() {
        ensureDepths(INITIAL_DEPTHS);
    }

    private void ensureDepths(int required) {
        if (this.depthRects == null) {
            this.depthRects = new int[required][];
            this.depthRectInts = new int[required];
            this.depthTileMask = new long[required];
            return;
        }
        int oldCap = this.depthRects.length;
        if (required <= oldCap) {
            return;
        }
        int newCap = Math.max(oldCap << 1, required);
        this.depthRects = Arrays.copyOf(this.depthRects, newCap);
        this.depthRectInts = Arrays.copyOf(this.depthRectInts, newCap);
        this.depthTileMask = Arrays.copyOf(this.depthTileMask, newCap);
    }

    public void resetDepth(int depth) {
        ensureDepths(depth + 1);
        this.depthRectInts[depth] = 0;
        this.depthTileMask[depth] = 0L;
    }

    public void addRect(int depth, int left, int top, int right, int bottom) {
        ensureDepths(depth + 1);
        int[] buf = this.depthRects[depth];
        int len = this.depthRectInts[depth];
        if (buf == null) {
            buf = new int[INITIAL_RECT_INTS];
            this.depthRects[depth] = buf;
        } else if (len + 4 > buf.length) {
            buf = Arrays.copyOf(buf, buf.length << 1);
            this.depthRects[depth] = buf;
        }
        buf[len] = left;
        buf[len + 1] = top;
        buf[len + 2] = right;
        buf[len + 3] = bottom;
        this.depthRectInts[depth] = len + 4;
        this.depthTileMask[depth] |= computeMask64(left, top, right, bottom);
    }

    /**
     * Exact half-open integer rectangle intersection check matching vanilla
     * {@code ScreenRectangle.intersects}: {@code a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top}.
     */
    public boolean intersectsDepth(int depth, int bLeft, int bTop, int bRight, int bBottom) {
        if (this.depthRectInts == null || depth < 0 || depth >= this.depthRectInts.length) {
            return false;
        }
        int len = this.depthRectInts[depth];
        if (len == 0) {
            return false;
        }
        long queryMask = computeMask64(bLeft, bTop, bRight, bBottom);
        if ((this.depthTileMask[depth] & queryMask) == 0L) {
            return false;
        }
        int[] buf = this.depthRects[depth];
        for (int i = len - 4; i >= 0; i -= 4) {
            if (buf[i] < bRight
                    && buf[i + 2] > bLeft
                    && buf[i + 1] < bBottom
                    && buf[i + 3] > bTop) {
                return true;
            }
        }
        return false;
    }

    public int rectCount(int depth) {
        if (this.depthRectInts == null || depth < 0 || depth >= this.depthRectInts.length) {
            return 0;
        }
        return this.depthRectInts[depth] >>> 2;
    }

    /**
     * Computes a conservative 8x8 occupancy mask over 32px tiles wrapped mod 8.
     * Degenerate rects ({@code left >= right || top >= bottom}) return {@link #FULL_MASK}
     * because vanilla's strict inequality allows a zero-width rect strictly inside another
     * rect to report intersection.
     */
    static long computeMask64(int left, int top, int right, int bottom) {
        if (left >= right || top >= bottom) {
            return FULL_MASK;
        }
        int x0 = left >> 5;
        int x1 = (right - 1) >> 5;
        int y0 = top >> 5;
        int y1 = (bottom - 1) >> 5;
        int xm;
        if ((long) x1 - (long) x0 >= 7L) {
            xm = 0xFF;
        } else {
            xm = 0;
            for (int x = x0; x <= x1; x++) {
                xm |= 1 << (x & 7);
            }
        }
        if ((long) y1 - (long) y0 >= 7L) {
            return 0x0101010101010101L * (xm & 0xFFL);
        }
        long mask = 0L;
        long rowBits = xm & 0xFFL;
        for (int y = y0; y <= y1; y++) {
            mask |= rowBits << ((y & 7) << 3);
        }
        return mask;
    }
}
