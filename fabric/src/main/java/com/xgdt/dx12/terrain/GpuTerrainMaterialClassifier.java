package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Conservative Sodium 0.6-style opaque-cutout material classifier.
 *
 * <p><b>Zero-visual-loss invariant:</b> a cutout quad is NEVER downgraded to
 * {@code SOLID} unless every single texel covered by its UV rectangle is
 * proven to have {@code alpha == 255}. When no atlas snapshot is available or
 * coordinates are out of range, classification conservatively returns
 * {@code false}.
 */
public final class GpuTerrainMaterialClassifier {
    private static final int TILE_SHIFT = 4; // 16x16 texels per tile
    private static final int TILE_SIZE = 1 << TILE_SHIFT;
    private static final int MAX_KNOWN_RECTS = 1024;

    private static final AtomicReference<OpacitySnapshot> SNAPSHOT = new AtomicReference<>();
    private static final AtomicReference<float[]> KNOWN_OPAQUE_RECTS = new AtomicReference<>(new float[0]);
    private static volatile boolean hasData = false;

    private GpuTerrainMaterialClassifier() {}

    /** Fast check returning {@code true} iff any atlas snapshot or known opaque rect is registered. */
    public static boolean hasData() {
        return hasData;
    }

    /** Returns {@code true} if an atlas opacity snapshot has been installed. */
    public static boolean hasAtlasSnapshot() {
        return SNAPSHOT.get() != null;
    }

    /** Clears any installed atlas snapshot (e.g. on resource reload). */
    public static void clearSnapshot() {
        SNAPSHOT.set(null);
        hasData = KNOWN_OPAQUE_RECTS.get().length > 0;
    }

    /** Clears any explicitly verified opaque UV rectangles. */
    public static void clearKnownOpaqueRects() {
        KNOWN_OPAQUE_RECTS.set(new float[0]);
        hasData = SNAPSHOT.get() != null;
    }

    /**
     * Registers a verified-opaque normalized UV rectangle {@code [uMin, vMin, uMax, vMax]}.
     * Callers must only register entries proven to have 100% {@code alpha == 255}.
     */
    public static void registerKnownOpaqueRect(float uMin, float vMin, float uMax, float vMax) {
        if (!isValidUvRect(uMin, vMin, uMax, vMax)) {
            return;
        }
        while (true) {
            float[] cur = KNOWN_OPAQUE_RECTS.get();
            if (cur.length / 4 >= MAX_KNOWN_RECTS) {
                return;
            }
            float[] next = new float[cur.length + 4];
            System.arraycopy(cur, 0, next, 0, cur.length);
            next[cur.length] = uMin;
            next[cur.length + 1] = vMin;
            next[cur.length + 2] = uMax;
            next[cur.length + 3] = vMax;
            if (KNOWN_OPAQUE_RECTS.compareAndSet(cur, next)) {
                hasData = true;
                return;
            }
        }
    }

    /**
     * Builds and atomically installs a conservative opacity tile table from a
     * packed 32-bit pixel array (ARGB or ABGR; alpha is in bits 24..31).
     */
    public static void updateAtlasSnapshot(int[] pixels, int width, int height) {
        if (pixels == null || width <= 0 || height <= 0 || (long) width * height > pixels.length) {
            return;
        }
        int tilesX = (width + TILE_SIZE - 1) >>> TILE_SHIFT;
        int tilesY = (height + TILE_SIZE - 1) >>> TILE_SHIFT;
        boolean[] tileOpaque = new boolean[tilesX * tilesY];

        for (int ty = 0; ty < tilesY; ty++) {
            int y0 = ty << TILE_SHIFT;
            int y1 = Math.min(height, y0 + TILE_SIZE);
            for (int tx = 0; tx < tilesX; tx++) {
                int x0 = tx << TILE_SHIFT;
                int x1 = Math.min(width, x0 + TILE_SIZE);
                boolean allOpaque = true;
                outer:
                for (int y = y0; y < y1; y++) {
                    int row = y * width;
                    for (int x = x0; x < x1; x++) {
                        if (((pixels[row + x] >>> 24) & 0xFF) != 255) {
                            allOpaque = false;
                            break outer;
                        }
                    }
                }
                tileOpaque[ty * tilesX + tx] = allOpaque;
            }
        }
        SNAPSHOT.set(new OpacitySnapshot(width, height, tilesX, tilesY, tileOpaque));
        hasData = true;
    }

    /**
     * Builds and atomically installs a conservative opacity tile table from a
     * tightly packed RGBA8 byte buffer (alpha is at byte offset 3 per pixel).
     */
    public static void updateAtlasSnapshotRgbaBytes(ByteBuffer rgbaBytes, int width, int height) {
        if (rgbaBytes == null || width <= 0 || height <= 0) {
            return;
        }
        long required = (long) width * height * 4L;
        if (rgbaBytes.remaining() < required) {
            return;
        }
        int base = rgbaBytes.position();
        int tilesX = (width + TILE_SIZE - 1) >>> TILE_SHIFT;
        int tilesY = (height + TILE_SIZE - 1) >>> TILE_SHIFT;
        boolean[] tileOpaque = new boolean[tilesX * tilesY];

        for (int ty = 0; ty < tilesY; ty++) {
            int y0 = ty << TILE_SHIFT;
            int y1 = Math.min(height, y0 + TILE_SIZE);
            for (int tx = 0; tx < tilesX; tx++) {
                int x0 = tx << TILE_SHIFT;
                int x1 = Math.min(width, x0 + TILE_SIZE);
                boolean allOpaque = true;
                outer:
                for (int y = y0; y < y1; y++) {
                    int rowOff = base + (y * width << 2);
                    for (int x = x0; x < x1; x++) {
                        if ((rgbaBytes.get(rowOff + (x << 2) + 3) & 0xFF) != 255) {
                            allOpaque = false;
                            break outer;
                        }
                    }
                }
                tileOpaque[ty * tilesX + tx] = allOpaque;
            }
        }
        SNAPSHOT.set(new OpacitySnapshot(width, height, tilesX, tilesY, tileOpaque));
        hasData = true;
    }

    /** Convenience wrapper for 4-vertex quad UV coordinates. */
    public static boolean isOpaque(
            float u0, float v0,
            float u1, float v1,
            float u2, float v2,
            float u3, float v3) {
        float uMin = Math.min(Math.min(u0, u1), Math.min(u2, u3));
        float vMin = Math.min(Math.min(v0, v1), Math.min(v2, v3));
        float uMax = Math.max(Math.max(u0, u1), Math.max(u2, u3));
        float vMax = Math.max(Math.max(v0, v1), Math.max(v2, v3));
        return isQuadOpaque(uMin, vMin, uMax, vMax);
    }

    /**
     * Returns {@code true} strictly if the normalized UV rectangle is proven
     * 100% opaque ({@code alpha == 255}). Zero-allocation on the hot path.
     */
    public static boolean isQuadOpaque(float uMin, float vMin, float uMax, float vMax) {
        if (!hasData || !isValidUvRect(uMin, vMin, uMax, vMax)) {
            return false;
        }

        OpacitySnapshot snap = SNAPSHOT.get();
        if (snap != null) {
            int px0 = Math.max(0, Math.min(snap.width - 1, (int) Math.floor(uMin * snap.width)));
            int py0 = Math.max(0, Math.min(snap.height - 1, (int) Math.floor(vMin * snap.height)));
            int px1 = Math.max(0, Math.min(snap.width - 1, (int) Math.ceil(uMax * snap.width) - 1));
            int py1 = Math.max(0, Math.min(snap.height - 1, (int) Math.ceil(vMax * snap.height) - 1));
            if (px1 < px0) px1 = px0;
            if (py1 < py0) py1 = py0;

            int tx0 = px0 >>> TILE_SHIFT;
            int ty0 = py0 >>> TILE_SHIFT;
            int tx1 = px1 >>> TILE_SHIFT;
            int ty1 = py1 >>> TILE_SHIFT;

            boolean allOpaque = true;
            outer:
            for (int ty = ty0; ty <= ty1; ty++) {
                int row = ty * snap.tilesX;
                for (int tx = tx0; tx <= tx1; tx++) {
                    if (!snap.tileOpaque[row + tx]) {
                        allOpaque = false;
                        break outer;
                    }
                }
            }
            if (allOpaque) {
                return true;
            }
        }

        float[] known = KNOWN_OPAQUE_RECTS.get();
        for (int i = 0; i < known.length; i += 4) {
            if (uMin >= known[i] && vMin >= known[i + 1]
                    && uMax <= known[i + 2] && vMax <= known[i + 3]) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidUvRect(float uMin, float vMin, float uMax, float vMax) {
        return Float.isFinite(uMin) && Float.isFinite(vMin)
                && Float.isFinite(uMax) && Float.isFinite(vMax)
                && uMin >= 0.0f && vMin >= 0.0f
                && uMax <= 1.0f && vMax <= 1.0f
                && uMin <= uMax && vMin <= vMax;
    }

    private static final class OpacitySnapshot {
        final int width;
        final int height;
        final int tilesX;
        final int tilesY;
        final boolean[] tileOpaque;

        OpacitySnapshot(int width, int height, int tilesX, int tilesY, boolean[] tileOpaque) {
            this.width = width;
            this.height = height;
            this.tilesX = tilesX;
            this.tilesY = tilesY;
            this.tileOpaque = tileOpaque;
        }
    }
}
