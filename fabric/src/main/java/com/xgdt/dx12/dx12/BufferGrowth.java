package com.xgdt.dx12.dx12;

/**
 * Wave 3C (Polydium MC 26.2 port): geometric growth helper for {@code ByteBufferBuilder}.
 *
 * <p>Vanilla caps growth at {@code 2 MiB} ({@code min(capacity, 2097152L)}), causing repeated
 * {@code realloc} + copy passes when a buffer grows well past a few megabytes. This helper
 * returns {@code max(vanilla, capacity >> 1)} clamped to {@code Integer.MAX_VALUE - capacity}
 * so {@code capacity + growth} stays within signed 32-bit range when {@code capacity < MAX_VALUE}.
 */
public final class BufferGrowth {
    private BufferGrowth() {
    }

    /**
     * Computes the byte growth increment for a buffer of the given current {@code capacity}.
     *
     * @param capacity current buffer capacity in bytes
     * @param vanilla  vanilla growth increment in bytes
     * @return {@code max(vanilla, capacity >> 1)} clamped to {@code [0, Integer.MAX_VALUE - capacity]}
     */
    public static long growth(long capacity, long vanilla) {
        if (capacity <= 0L) {
            return Math.max(0L, vanilla);
        }
        if (capacity >= Integer.MAX_VALUE) {
            return 0L;
        }
        long geometric = capacity >> 1;
        long chosen = Math.max(Math.max(0L, vanilla), geometric);
        long maxGrowth = Integer.MAX_VALUE - capacity;
        return Math.min(chosen, maxGrowth);
    }
}
