package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.RenderThreadFast;
import net.minecraft.world.phys.AABB;

/**
 * Render-thread memoization for {@link AABB#move(double, double, double)} and
 * {@link AABB#inflate(double)} keyed by {@code base} reference identity and
 * raw IEEE-754 double bits ({@link Double#doubleToRawLongBits(double)}).
 */
public final class CullBoxMemo {
    private static final CullBoxMemo RENDER_MEMO = new CullBoxMemo();
    private static final ThreadLocal<CullBoxMemo> THREAD_LOCAL = ThreadLocal.withInitial(CullBoxMemo::new);

    private static final int INFLATE_CACHE_SIZE = 256;
    private static final int INFLATE_CACHE_MASK = INFLATE_CACHE_SIZE - 1;
    private static final InflateCache RENDER_INFLATE_CACHE = new InflateCache();
    private static final ThreadLocal<InflateCache> INFLATE_CACHE = ThreadLocal.withInitial(InflateCache::new);

    private AABB lastMoveBase;
    private long lastDxBits;
    private long lastDyBits;
    private long lastDzBits;
    private AABB lastMoveResult;

    private AABB lastInflateBase;
    private long lastInflateMarginBits;
    private AABB lastInflateResult;

    /**
     * Returns whether cull-box memoization is enabled in {@link Dx12Config}.
     */
    public static boolean isEnabled() {
        return Dx12Config.getInstance().isCullBoxMemo();
    }

    /**
     * Returns the single-slot memoizer owned by the current thread.
     */
    public static CullBoxMemo forCurrentThread() {
        return RenderThreadFast.isRenderThread() ? RENDER_MEMO : THREAD_LOCAL.get();
    }

    /**
     * Memoizes {@code base.move(dx, dy, dz)} on the current thread when enabled.
     */
    public static AABB moveCached(AABB base, double dx, double dy, double dz) {
        if (base == null) {
            return null;
        }
        if (!isEnabled()) {
            return base.move(dx, dy, dz);
        }
        return (RenderThreadFast.isRenderThread() ? RENDER_MEMO : THREAD_LOCAL.get()).move(base, dx, dy, dz);
    }

    /**
     * Direct-mapped render-thread memoization for {@code EntityRenderer#shouldRender}'s
     * {@code AABB#inflate(0.5)} call. Avoids thrashing across entities sharing one renderer.
     */
    public static AABB inflateEntityCullBox(AABB base, double margin) {
        if (base == null) {
            return null;
        }
        if (!isEnabled()) {
            return base.inflate(margin);
        }
        return (RenderThreadFast.isRenderThread() ? RENDER_INFLATE_CACHE : INFLATE_CACHE.get()).inflate(base, margin);
    }

    /**
     * Memoizes {@code base.move(dx, dy, dz)} by {@code base} reference identity
     * and raw double bits of {@code (dx, dy, dz)}.
     */
    public AABB move(AABB base, double dx, double dy, double dz) {
        if (base == null) {
            return null;
        }
        long dxBits = Double.doubleToRawLongBits(dx);
        long dyBits = Double.doubleToRawLongBits(dy);
        long dzBits = Double.doubleToRawLongBits(dz);
        if (base == this.lastMoveBase
                && dxBits == this.lastDxBits
                && dyBits == this.lastDyBits
                && dzBits == this.lastDzBits) {
            return this.lastMoveResult;
        }
        AABB result = base.move(dx, dy, dz);
        this.lastMoveBase = base;
        this.lastDxBits = dxBits;
        this.lastDyBits = dyBits;
        this.lastDzBits = dzBits;
        this.lastMoveResult = result;
        return result;
    }

    /**
     * Memoizes {@code base.inflate(margin)} by {@code base} reference identity
     * and raw double bits of {@code margin}.
     */
    public AABB inflate(AABB base, double margin) {
        if (base == null) {
            return null;
        }
        long marginBits = Double.doubleToRawLongBits(margin);
        if (base == this.lastInflateBase && marginBits == this.lastInflateMarginBits) {
            return this.lastInflateResult;
        }
        AABB result = base.inflate(margin);
        this.lastInflateBase = base;
        this.lastInflateMarginBits = marginBits;
        this.lastInflateResult = result;
        return result;
    }

    /**
     * Clears both single-slot caches.
     */
    public void reset() {
        this.lastMoveBase = null;
        this.lastDxBits = 0L;
        this.lastDyBits = 0L;
        this.lastDzBits = 0L;
        this.lastMoveResult = null;
        this.lastInflateBase = null;
        this.lastInflateMarginBits = 0L;
        this.lastInflateResult = null;
    }

    /**
     * Small zero-allocation direct-mapped cache for per-frame entity {@link AABB#inflate(double)}.
     */
    private static final class InflateCache {
        private final AABB[] bases = new AABB[INFLATE_CACHE_SIZE];
        private final long[] marginBits = new long[INFLATE_CACHE_SIZE];
        private final AABB[] results = new AABB[INFLATE_CACHE_SIZE];

        AABB inflate(AABB base, double margin) {
            int slot = System.identityHashCode(base) & INFLATE_CACHE_MASK;
            long bits = Double.doubleToRawLongBits(margin);
            if (this.bases[slot] == base && this.marginBits[slot] == bits) {
                return this.results[slot];
            }
            AABB result = base.inflate(margin);
            this.bases[slot] = base;
            this.marginBits[slot] = bits;
            this.results[slot] = result;
            return result;
        }
    }
}
