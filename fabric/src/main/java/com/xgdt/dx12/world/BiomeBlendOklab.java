package com.xgdt.dx12.world;

/**
 * Perceptual OKLab color space helpers with precomputed sRGB LUTs and a tiny thread-local
 * direct-mapped RGB-&gt;OKLab cache.
 *
 * <p>Typical chunk neighborhoods contain only 1-6 unique biome tint colors, so the 32-slot
 * direct-mapped cache hits &gt;99% of the time and eliminates almost all {@code cbrt}/matrix work
 * compared to naive per-pixel OKLab blending.
 */
public final class BiomeBlendOklab {

    private static final float[] SRGB_TO_LINEAR = new float[256];
    private static final int LINEAR_LUT_SIZE = 4096;
    private static final int LINEAR_LUT_MAX = LINEAR_LUT_SIZE - 1;
    private static final int[] LINEAR_TO_SRGB = new int[LINEAR_LUT_SIZE];

    private static final int CACHE_SIZE = 32;
    private static final int CACHE_MASK = CACHE_SIZE - 1;

    private static final ThreadLocal<ColorMemo> MEMO = ThreadLocal.withInitial(ColorMemo::new);

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            double lin = c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
            SRGB_TO_LINEAR[i] = (float) lin;
        }
        for (int i = 0; i < LINEAR_LUT_SIZE; i++) {
            double lin = i / (double) LINEAR_LUT_MAX;
            double s = lin <= 0.0031308 ? 12.92 * lin : 1.055 * Math.pow(lin, 1.0 / 2.4) - 0.055;
            int v = (int) Math.round(s * 255.0);
            if (v < 0) {
                v = 0;
            } else if (v > 255) {
                v = 255;
            }
            LINEAR_TO_SRGB[i] = v;
        }
    }

    private BiomeBlendOklab() {}

    public static ColorMemo threadLocalMemo() {
        return MEMO.get();
    }

    /**
     * Converts packed linear-sRGB ({@code 0x00RRGGBB}) into OKLab components stored in
     * {@code out[idx]}. Uses a 32-slot direct-mapped cache per thread.
     */
    public static void encodeCached(
        ColorMemo memo,
        int rgb,
        float[] outL,
        float[] outA,
        float[] outB,
        int idx
    ) {
        int masked = rgb & 0x00FFFFFF;
        int slot = ((masked * 0x9E3779B1) >>> 27) & CACHE_MASK;
        if (memo.keys[slot] == masked) {
            outL[idx] = memo.l[slot];
            outA[idx] = memo.a[slot];
            outB[idx] = memo.b[slot];
            return;
        }
        float r = SRGB_TO_LINEAR[(masked >>> 16) & 0xFF];
        float g = SRGB_TO_LINEAR[(masked >>> 8) & 0xFF];
        float b = SRGB_TO_LINEAR[masked & 0xFF];

        // Ottosson sRGB linear -> LMS
        float l = 0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b;
        float m = 0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b;
        float s = 0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b;

        float l_ = (float) Math.cbrt(l);
        float m_ = (float) Math.cbrt(m);
        float s_ = (float) Math.cbrt(s);

        float okL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_;
        float okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_;
        float okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_;

        memo.keys[slot] = masked;
        memo.l[slot] = okL;
        memo.a[slot] = okA;
        memo.b[slot] = okB;

        outL[idx] = okL;
        outA[idx] = okA;
        outB[idx] = okB;
    }

    /**
     * Converts OKLab components back to packed {@code 0xFFRRGGBB} sRGB via precomputed LUT
     * (matches vanilla {@code ClientLevel.calculateBlockTint} opaque alpha contract).
     */
    public static int decode(float okL, float okA, float okB) {
        float l_ = okL + 0.3963377774f * okA + 0.2158037573f * okB;
        float m_ = okL - 0.1055613458f * okA - 0.0638541728f * okB;
        float s_ = okL - 0.0894841775f * okA - 1.2914855480f * okB;

        float l = l_ * l_ * l_;
        float m = m_ * m_ * m_;
        float s = s_ * s_ * s_;

        float r = +4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s;
        float g = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s;
        float b = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s;

        return 0xFF000000 | (linearToSrgb(r) << 16) | (linearToSrgb(g) << 8) | linearToSrgb(b);
    }

    private static int linearToSrgb(float v) {
        if (v <= 0.0f) {
            return 0;
        }
        if (v >= 1.0f) {
            return 255;
        }
        return LINEAR_TO_SRGB[(int) (v * LINEAR_LUT_MAX + 0.5f)];
    }

    /** Thread-local 32-slot direct-mapped RGB -&gt; OKLab memo table. */
    public static final class ColorMemo {
        final int[] keys = new int[CACHE_SIZE];
        final float[] l = new float[CACHE_SIZE];
        final float[] a = new float[CACHE_SIZE];
        final float[] b = new float[CACHE_SIZE];

        ColorMemo() {
            java.util.Arrays.fill(keys, -1);
        }
    }
}
