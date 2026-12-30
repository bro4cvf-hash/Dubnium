package com.xgdt.dx12.texture.mixinhelp;

import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Visibility gating tracker for animated sprites on the block texture atlas.
 *
 * <p>Uses a conservative two-tier strategy with zero per-frame terrain overhead:
 * <ul>
 *   <li><b>Built-visible (persistent per world/reload)</b>: terrain, fluid, item, and block-entity
 *       build paths call {@link #markBlockSpriteBuilt(Object)} or
 *       {@link #markBlockUvBuilt(float, float, float, float)} once when geometry referencing an
 *       animated sprite is built. Those sprites stay animated until {@link #reset()} (world unload
 *       or resource reload), avoiding false freezes on stationary chunks or Hi-Z culled sections.</li>
 *   <li><b>Dynamic-visible (TTL)</b>: per-frame producers such as particles call
 *       {@link #markBlockUvDynamic(float, float, float, float)}, keeping the sprite active for
 *       {@link #DYNAMIC_TTL_FRAMES} frames after it was last seen.</li>
 * </ul>
 *
 * <p>Only gates GPU upload/dispatch — never cancels {@code AnimationState#tick()}, so resuming
 * sprites remain in exact phase and set {@link #consumeForceUpload(int)} to flush all mips.
 * Non-block atlases (e.g. {@code LOCATION_ITEMS}) and sprites without valid indexed UV bounds
 * fail open via {@code failOpenAtlas} / {@code alwaysVisible}.
 */
public final class AtlasAnimVisibility {

    public static final int STARTUP_GRACE_FRAMES = 60;
    public static final int DYNAMIC_TTL_FRAMES = 4;
    private static final int GRID_RES = 32;
    private static final float UV_EPS = 1.0e-5f;

    private static volatile AtlasAnimVisibility activeBlockAtlas;

    private final int graceFrames;
    private final AtomicInteger frameCounter = new AtomicInteger();

    private volatile boolean failOpenAtlas = true;
    private volatile int spriteCount;
    private volatile AtomicIntegerArray lastSeenFrame;
    private volatile AtomicIntegerArray builtVisible;
    private volatile AtomicIntegerArray wasVisible;
    private volatile AtomicIntegerArray forceUpload;
    private volatile boolean[] alwaysVisible;
    private volatile IdentityHashMap<Object, Integer> contentsToIndex;
    private volatile float[] rectU0;
    private volatile float[] rectV0;
    private volatile float[] rectU1;
    private volatile float[] rectV1;
    private volatile int[][] uvGrid;

    public AtlasAnimVisibility() {
        this(STARTUP_GRACE_FRAMES);
    }

    public AtlasAnimVisibility(int graceFrames) {
        this.graceFrames = Math.max(0, graceFrames);
    }

    public static AtlasAnimVisibility getActiveBlockAtlas() {
        return activeBlockAtlas;
    }

    public static void setActiveBlockAtlas(AtlasAnimVisibility visibility) {
        activeBlockAtlas = visibility;
    }

    public static void clearActiveBlockAtlas(AtlasAnimVisibility expected) {
        if (activeBlockAtlas == expected) {
            activeBlockAtlas = null;
        }
    }

    public static void markBlockSpriteBuilt(Object spriteContentsKey) {
        AtlasAnimVisibility v = activeBlockAtlas;
        if (v != null && spriteContentsKey != null) {
            v.markBuiltByContents(spriteContentsKey);
        }
    }

    public static boolean markBlockUvBuilt(float u0, float v0, float u1, float v1) {
        AtlasAnimVisibility v = activeBlockAtlas;
        return v != null && v.markVisibleByUv(u0, v0, u1, v1, true);
    }

    public static boolean markBlockUvDynamic(float u0, float v0, float u1, float v1) {
        AtlasAnimVisibility v = activeBlockAtlas;
        return v != null && v.markVisibleByUv(u0, v0, u1, v1, false);
    }

    public boolean isFailOpenAtlas() {
        return this.failOpenAtlas;
    }

    public int getSpriteCount() {
        return this.spriteCount;
    }

    public int currentFrame() {
        return this.frameCounter.get();
    }

    public int advanceFrame() {
        return this.frameCounter.incrementAndGet();
    }

    /**
     * Rebuilds per-sprite tracking arrays and the spatial UV lookup grid.
     *
     * @param count number of animation states
     * @param failOpenAtlas {@code true} for non-block atlases (e.g. {@code LOCATION_ITEMS})
     * @param contentsKeys optional {@code SpriteContents} keys aligned with state indices
     * @param u0s sprite min-U bounds (may be null)
     * @param v0s sprite min-V bounds (may be null)
     * @param u1s sprite max-U bounds (may be null)
     * @param v1s sprite max-V bounds (may be null)
     * @param validMask valid state mask (invalid entries fail open)
     */
    public void rebuild(
            int count,
            boolean failOpenAtlas,
            Object[] contentsKeys,
            float[] u0s,
            float[] v0s,
            float[] u1s,
            float[] v1s,
            boolean[] validMask) {
        int n = Math.max(0, count);
        AtomicIntegerArray seen = new AtomicIntegerArray(n);
        AtomicIntegerArray built = new AtomicIntegerArray(n);
        AtomicIntegerArray prev = new AtomicIntegerArray(n);
        AtomicIntegerArray force = new AtomicIntegerArray(n);
        boolean[] always = new boolean[n];
        IdentityHashMap<Object, Integer> byContents = new IdentityHashMap<>(Math.max(16, n * 2));
        float[] ru0 = new float[n];
        float[] rv0 = new float[n];
        float[] ru1 = new float[n];
        float[] rv1 = new float[n];
        int[][] counts = new int[GRID_RES * GRID_RES][];
        int[] cellCounts = new int[GRID_RES * GRID_RES];

        for (int i = 0; i < n; i++) {
            seen.set(i, -1);
            boolean valid = validMask == null || (i < validMask.length && validMask[i]);
            if (!valid || failOpenAtlas) {
                always[i] = true;
                continue;
            }
            if (contentsKeys != null && i < contentsKeys.length && contentsKeys[i] != null) {
                byContents.put(contentsKeys[i], Integer.valueOf(i));
            }
            if (u0s == null || v0s == null || u1s == null || v1s == null) {
                always[i] = true;
                continue;
            }
            float a0 = u0s[i], b0 = v0s[i], a1 = u1s[i], b1 = v1s[i];
            if (!isValidRect(a0, b0, a1, b1)) {
                always[i] = true;
                continue;
            }
            ru0[i] = a0;
            rv0[i] = b0;
            ru1[i] = a1;
            rv1[i] = b1;
            int gx0 = toGrid(a0), gx1 = toGrid(a1);
            int gy0 = toGrid(b0), gy1 = toGrid(b1);
            for (int gy = gy0; gy <= gy1; gy++) {
                int row = gy * GRID_RES;
                for (int gx = gx0; gx <= gx1; gx++) {
                    cellCounts[row + gx]++;
                }
            }
        }

        for (int c = 0; c < counts.length; c++) {
            if (cellCounts[c] > 0) {
                counts[c] = new int[cellCounts[c]];
                cellCounts[c] = 0;
            }
        }
        for (int i = 0; i < n; i++) {
            if (always[i]) {
                continue;
            }
            int gx0 = toGrid(ru0[i]), gx1 = toGrid(ru1[i]);
            int gy0 = toGrid(rv0[i]), gy1 = toGrid(rv1[i]);
            for (int gy = gy0; gy <= gy1; gy++) {
                int row = gy * GRID_RES;
                for (int gx = gx0; gx <= gx1; gx++) {
                    int c = row + gx;
                    counts[c][cellCounts[c]++] = i;
                }
            }
        }

        this.lastSeenFrame = seen;
        this.builtVisible = built;
        this.wasVisible = prev;
        this.forceUpload = force;
        this.alwaysVisible = always;
        this.contentsToIndex = byContents;
        this.rectU0 = ru0;
        this.rectV0 = rv0;
        this.rectU1 = ru1;
        this.rectV1 = rv1;
        this.uvGrid = counts;
        this.failOpenAtlas = failOpenAtlas || n == 0;
        this.spriteCount = n;
        this.frameCounter.set(0);
    }

    public void reset() {
        this.failOpenAtlas = true;
        this.spriteCount = 0;
        this.lastSeenFrame = null;
        this.builtVisible = null;
        this.wasVisible = null;
        this.forceUpload = null;
        this.alwaysVisible = null;
        this.contentsToIndex = null;
        this.rectU0 = null;
        this.rectV0 = null;
        this.rectU1 = null;
        this.rectV1 = null;
        this.uvGrid = null;
        this.frameCounter.set(0);
    }

    public void markBuiltVisible(int spriteIdx) {
        AtomicIntegerArray built = this.builtVisible;
        AtomicIntegerArray seen = this.lastSeenFrame;
        if (built == null || seen == null || spriteIdx < 0 || spriteIdx >= built.length()) {
            return;
        }
        built.set(spriteIdx, 1);
        seen.set(spriteIdx, this.frameCounter.get());
    }

    public void markDynamicVisible(int spriteIdx) {
        AtomicIntegerArray seen = this.lastSeenFrame;
        if (seen == null || spriteIdx < 0 || spriteIdx >= seen.length()) {
            return;
        }
        seen.set(spriteIdx, this.frameCounter.get());
    }

    public boolean markBuiltByContents(Object contentsKey) {
        IdentityHashMap<Object, Integer> map = this.contentsToIndex;
        if (map == null || contentsKey == null) {
            return false;
        }
        Integer idx = map.get(contentsKey);
        if (idx == null) {
            return false;
        }
        markBuiltVisible(idx.intValue());
        return true;
    }

    public boolean markVisibleByUv(float u0, float v0, float u1, float v1) {
        return markVisibleByUv(u0, v0, u1, v1, false);
    }

    public boolean markVisibleByUv(float u0, float v0, float u1, float v1, boolean persistent) {
        int[][] grid = this.uvGrid;
        float[] ru0 = this.rectU0, rv0 = this.rectV0, ru1 = this.rectU1, rv1 = this.rectV1;
        if (grid == null || ru0 == null || rv0 == null || ru1 == null || rv1 == null) {
            return false;
        }
        float minU = Math.min(u0, u1), maxU = Math.max(u0, u1);
        float minV = Math.min(v0, v1), maxV = Math.max(v0, v1);
        if (!Float.isFinite(minU) || !Float.isFinite(minV) || !Float.isFinite(maxU) || !Float.isFinite(maxV)) {
            return false;
        }
        int gx0 = toGrid(minU), gx1 = toGrid(maxU);
        int gy0 = toGrid(minV), gy1 = toGrid(maxV);
        boolean matched = false;
        for (int gy = gy0; gy <= gy1; gy++) {
            int row = gy * GRID_RES;
            for (int gx = gx0; gx <= gx1; gx++) {
                int[] bucket = grid[row + gx];
                if (bucket == null) {
                    continue;
                }
                for (int k = 0; k < bucket.length; k++) {
                    int idx = bucket[k];
                    if (maxU >= ru0[idx] - UV_EPS && minU <= ru1[idx] + UV_EPS
                            && maxV >= rv0[idx] - UV_EPS && minV <= rv1[idx] + UV_EPS) {
                        if (persistent) {
                            markBuiltVisible(idx);
                        } else {
                            markDynamicVisible(idx);
                        }
                        matched = true;
                    }
                }
            }
        }
        return matched;
    }

    public boolean shouldUpload(int spriteIdx, int frameId, boolean enabled) {
        if (!enabled || this.failOpenAtlas) {
            return true;
        }
        boolean[] always = this.alwaysVisible;
        AtomicIntegerArray built = this.builtVisible;
        AtomicIntegerArray seen = this.lastSeenFrame;
        AtomicIntegerArray prev = this.wasVisible;
        AtomicIntegerArray force = this.forceUpload;
        if (always == null || built == null || seen == null || prev == null || force == null
                || spriteIdx < 0 || spriteIdx >= always.length) {
            return true;
        }
        if (always[spriteIdx] || frameId <= this.graceFrames) {
            prev.set(spriteIdx, 1);
            return true;
        }
        int lastSeen = seen.get(spriteIdx);
        boolean visible = built.get(spriteIdx) != 0 || (lastSeen >= 0 && lastSeen >= frameId - DYNAMIC_TTL_FRAMES);
        boolean was = prev.getAndSet(spriteIdx, visible ? 1 : 0) != 0;
        if (visible && !was) {
            force.set(spriteIdx, 1);
        }
        return visible;
    }

    public boolean consumeForceUpload(int spriteIdx) {
        AtomicIntegerArray force = this.forceUpload;
        return force != null && spriteIdx >= 0 && spriteIdx < force.length()
                && force.getAndSet(spriteIdx, 0) != 0;
    }

    private static boolean isValidRect(float u0, float v0, float u1, float v1) {
        return Float.isFinite(u0) && Float.isFinite(v0) && Float.isFinite(u1) && Float.isFinite(v1)
                && u1 > u0 && v1 > v0 && u0 >= -UV_EPS && v0 >= -UV_EPS
                && u1 <= 1.0f + UV_EPS && v1 <= 1.0f + UV_EPS;
    }

    private static int toGrid(float uv) {
        int g = (int) (uv * GRID_RES);
        if (g < 0) return 0;
        if (g >= GRID_RES) return GRID_RES - 1;
        return g;
    }
}
