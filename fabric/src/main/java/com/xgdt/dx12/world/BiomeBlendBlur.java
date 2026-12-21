package com.xgdt.dx12.world;

import java.util.Arrays;

/**
 * Pure separable sliding-window 2D box blur kernels (OKLab &amp; integer RGB) and
 * zero-allocation thread-local scratch buffers for {@link BiomeBlendCache}.
 */
final class BiomeBlendBlur {
    private static final int MAX_DIAMETER = 16 + 2 * BiomeBlendCache.MAX_RADIUS; // 44
    private static final int MAX_GRID_CELLS = MAX_DIAMETER * MAX_DIAMETER; // 1936
    private static final int MAX_HORIZ_CELLS = MAX_DIAMETER * 16; // 704

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private BiomeBlendBlur() {}

    static void computeLayer(
        int baseX,
        int y,
        int baseZ,
        int radius,
        boolean oklab,
        BiomeBlendCache.SampleFn sampler,
        int[] outLayer
    ) {
        int r = BiomeBlendCache.clampRadius(radius);
        if (r == 0) {
            for (int lz = 0; lz < 16; lz++) {
                int wz = baseZ + lz;
                int row = lz << 4;
                for (int lx = 0; lx < 16; lx++) {
                    outLayer[row | lx] = 0xFF000000 | (sampler.sample(baseX + lx, y, wz) & 0x00FFFFFF);
                }
            }
            return;
        }

        int size = 16 + 2 * r;
        int startX = baseX - r;
        int startZ = baseZ - r;
        Scratch s = SCRATCH.get();
        int[] raw = s.raw;

        int firstColor = sampler.sample(startX, y, startZ) & 0x00FFFFFF;
        raw[0] = firstColor;
        boolean allSame = true;

        for (int gz = 0; gz < size; gz++) {
            int wz = startZ + gz;
            int rowOff = gz * size;
            int gxStart = (gz == 0) ? 1 : 0;
            for (int gx = gxStart; gx < size; gx++) {
                int c = sampler.sample(startX + gx, y, wz) & 0x00FFFFFF;
                raw[rowOff + gx] = c;
                if (c != firstColor) {
                    allSame = false;
                }
            }
        }

        // Uniform fast path: ~80% of chunks in oceans/plains/deserts skip all blur math.
        if (allSame) {
            Arrays.fill(outLayer, 0xFF000000 | firstColor);
            return;
        }

        int window = 2 * r + 1;
        if (oklab) {
            blurOklab(raw, size, window, s, outLayer);
        } else {
            blurRgb(raw, size, window, s, outLayer);
        }
    }

    private static void blurOklab(int[] raw, int size, int window, Scratch s, int[] outLayer) {
        BiomeBlendOklab.ColorMemo memo = BiomeBlendOklab.threadLocalMemo();
        float[] srcL = s.srcL;
        float[] srcA = s.srcA;
        float[] srcB = s.srcB;
        float[] hL = s.hL;
        float[] hA = s.hA;
        float[] hB = s.hB;

        int total = size * size;
        for (int i = 0; i < total; i++) {
            BiomeBlendOklab.encodeCached(memo, raw[i], srcL, srcA, srcB, i);
        }

        double invW = 1.0 / window;

        // Horizontal sliding window: (size x size) -> (size x 16)
        for (int gz = 0; gz < size; gz++) {
            int srcRow = gz * size;
            int dstRow = gz << 4;
            double sumL = 0.0;
            double sumA = 0.0;
            double sumB = 0.0;
            for (int k = 0; k < window; k++) {
                int i = srcRow + k;
                sumL += srcL[i];
                sumA += srcA[i];
                sumB += srcB[i];
            }
            hL[dstRow] = (float) (sumL * invW);
            hA[dstRow] = (float) (sumA * invW);
            hB[dstRow] = (float) (sumB * invW);
            for (int lx = 1; lx < 16; lx++) {
                int outIdx = srcRow + lx - 1;
                int inIdx = srcRow + lx + window - 1;
                sumL += srcL[inIdx] - srcL[outIdx];
                sumA += srcA[inIdx] - srcA[outIdx];
                sumB += srcB[inIdx] - srcB[outIdx];
                hL[dstRow | lx] = (float) (sumL * invW);
                hA[dstRow | lx] = (float) (sumA * invW);
                hB[dstRow | lx] = (float) (sumB * invW);
            }
        }

        // Vertical sliding window: (size x 16) -> (16 x 16)
        for (int lx = 0; lx < 16; lx++) {
            double sumL = 0.0;
            double sumA = 0.0;
            double sumB = 0.0;
            for (int k = 0; k < window; k++) {
                int i = (k << 4) | lx;
                sumL += hL[i];
                sumA += hA[i];
                sumB += hB[i];
            }
            outLayer[lx] = BiomeBlendOklab.decode((float) (sumL * invW), (float) (sumA * invW), (float) (sumB * invW));
            for (int lz = 1; lz < 16; lz++) {
                int outIdx = ((lz - 1) << 4) | lx;
                int inIdx = ((lz + window - 1) << 4) | lx;
                sumL += hL[inIdx] - hL[outIdx];
                sumA += hA[inIdx] - hA[outIdx];
                sumB += hB[inIdx] - hB[outIdx];
                outLayer[(lz << 4) | lx] = BiomeBlendOklab.decode(
                    (float) (sumL * invW),
                    (float) (sumA * invW),
                    (float) (sumB * invW));
            }
        }
    }

    private static void blurRgb(int[] raw, int size, int window, Scratch s, int[] outLayer) {
        int[] hR = s.hRi;
        int[] hG = s.hGi;
        int[] hB = s.hBi;
        int area = window * window;

        // Horizontal sliding window: store unnormalized sums to avoid rounding loss.
        for (int gz = 0; gz < size; gz++) {
            int srcRow = gz * size;
            int dstRow = gz << 4;
            int sumR = 0;
            int sumG = 0;
            int sumB = 0;
            for (int k = 0; k < window; k++) {
                int c = raw[srcRow + k];
                sumR += (c >>> 16) & 0xFF;
                sumG += (c >>> 8) & 0xFF;
                sumB += c & 0xFF;
            }
            hR[dstRow] = sumR;
            hG[dstRow] = sumG;
            hB[dstRow] = sumB;
            for (int lx = 1; lx < 16; lx++) {
                int cOut = raw[srcRow + lx - 1];
                int cIn = raw[srcRow + lx + window - 1];
                sumR += ((cIn >>> 16) & 0xFF) - ((cOut >>> 16) & 0xFF);
                sumG += ((cIn >>> 8) & 0xFF) - ((cOut >>> 8) & 0xFF);
                sumB += (cIn & 0xFF) - (cOut & 0xFF);
                hR[dstRow | lx] = sumR;
                hG[dstRow | lx] = sumG;
                hB[dstRow | lx] = sumB;
            }
        }

        // Vertical sliding window: divide once at the end for exact integer average.
        for (int lx = 0; lx < 16; lx++) {
            int sumR = 0;
            int sumG = 0;
            int sumB = 0;
            for (int k = 0; k < window; k++) {
                int i = (k << 4) | lx;
                sumR += hR[i];
                sumG += hG[i];
                sumB += hB[i];
            }
            outLayer[lx] = 0xFF000000 | ((sumR / area) << 16) | ((sumG / area) << 8) | (sumB / area);
            for (int lz = 1; lz < 16; lz++) {
                int outIdx = ((lz - 1) << 4) | lx;
                int inIdx = ((lz + window - 1) << 4) | lx;
                sumR += hR[inIdx] - hR[outIdx];
                sumG += hG[inIdx] - hG[outIdx];
                sumB += hB[inIdx] - hB[outIdx];
                outLayer[(lz << 4) | lx] = 0xFF000000 | ((sumR / area) << 16) | ((sumG / area) << 8) | (sumB / area);
            }
        }
    }

    private static final class Scratch {
        final int[] raw = new int[MAX_GRID_CELLS];
        final float[] srcL = new float[MAX_GRID_CELLS];
        final float[] srcA = new float[MAX_GRID_CELLS];
        final float[] srcB = new float[MAX_GRID_CELLS];
        final float[] hL = new float[MAX_HORIZ_CELLS];
        final float[] hA = new float[MAX_HORIZ_CELLS];
        final float[] hB = new float[MAX_HORIZ_CELLS];
        final int[] hRi = new int[MAX_HORIZ_CELLS];
        final int[] hGi = new int[MAX_HORIZ_CELLS];
        final int[] hBi = new int[MAX_HORIZ_CELLS];
    }
}
