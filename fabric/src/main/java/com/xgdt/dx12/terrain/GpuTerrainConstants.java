package com.xgdt.dx12.terrain;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;

/**
 * Shared constants, system-property parsing, and pure fade/flag math helpers
 * for {@link GpuTerrainManager} and its collaborators.
 */
final class GpuTerrainConstants {
    static final int PASS_SOLID = 0;
    static final int PASS_CUTOUT = 1;
    static final int PASS_TRANSLUCENT = 2;

    static final int RESIDENT_OPAQUE = 1;
    static final int RESIDENT_TRANSLUCENT = 1 << 1;

    static final int UPLOAD_OPAQUE = 1;
    static final int UPLOAD_TRANSLUCENT = 1 << 1;

    static final Integer BOXED_RESIDENT_OPAQUE = RESIDENT_OPAQUE;
    static final Integer BOXED_RESIDENT_FULL = RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT;

    static final int DESC_SIZE_BYTES = 176;
    static final int FRAME_UNIFORMS_BYTES = 256;

    static final int FLAG_VALID = 1;
    static final int FLAG_HAS_SOLID = 1 << 1;
    static final int FLAG_HAS_CUTOUT = 1 << 2;
    static final int FLAG_HAS_TRANSLUCENT = 1 << 3;
    static final int FLAG_FULL_CUBE = 1 << 4;

    static final int FRAME_FLAG_HIZ_VALID = 1;
    static final int FRAME_FLAG_FLIP_Y = 1 << 1;
    static final int FRAME_FLAG_ENABLE_BUCKET_CULL = 1 << 2;
    static final int FRAME_FLAG_ENABLE_HIZ = 1 << 3;
    static final int FRAME_FLAG_REVERSE_Z = 1 << 4;
    static final int FRAME_FLAG_ENABLE_RGSS = 1 << 5;
    static final int FRAME_FLAG_ENABLE_FADE_IN = 1 << 6;
    static final int FRAME_FLAG_GRAPH_CULL = 1 << 7;
    static final int FRAME_FLAG_ENABLE_FOG_CULL = 1 << 8;

    static final long FADE_IN_DURATION_NS = 300_000_000L;
    static final int FADE_ONE_BITS = Float.floatToRawIntBits(1.0f);

    static final float DEFAULT_ALPHA_CUTOFF = 0.5f;
    static final int MAX_POOLED_OPS = 256;
    static final int MAX_POOLED_REMOVE_OPS = 512;
    static final int MAX_POOLED_SECTION_ENTRIES = 2048;
    static final int MAX_PRIORITY_SCAN = Math.max(1, getIntProp("dx12.gpuTerrainMaxPriorityScan", 2048));
    static final int URGENT_NEAR_DIST_SQ = Math.max(0, getIntProp("dx12.gpuTerrainUrgentDistSq", 4));
    static final int MAX_UPLOADS_PER_FRAME = Math.max(1, getIntProp("dx12.gpuTerrainMaxUploadsPerFrame", 16));
    static final int MAX_UPLOAD_BYTES_PER_FRAME = Math.max(
            65536, getIntProp("dx12.gpuTerrainMaxUploadBytesPerFrame", 4 * 1024 * 1024));
    static final long MAX_UPLOAD_BUDGET_NS = Math.max(
            100_000L, (long) (getDoubleProp("dx12.gpuTerrainUploadBudgetMs", 1.5) * 1_000_000.0));
    static final double TARGET_FPS = getDoubleProp("dx12.gpuTerrainTargetFps", GpuTerrainEmaBudget.DEFAULT_TARGET_FPS);
    static final boolean ADAPTIVE_UPLOAD_BUDGET = getBooleanProp("dx12.adaptiveUploadBudget", true);
    static final boolean SCENE_TERRAIN_UPLOAD = getBooleanProp("dx12.sceneTerrainUpload", true);
    static final boolean TWO_PHASE_HIZ_ENABLED = getBooleanProp("dx12.gpuTerrainTwoPhaseHiZ", true);
    static final int TWO_PHASE_HIZ_MIN_SECTIONS = Math.max(0, getIntProp("dx12.gpuTerrainTwoPhaseMinSections", 0));
    static final int MIN_POOLED_PAYLOAD_BYTES = 16 * 1024;
    static final int MAX_POOLED_PAYLOAD_BYTES = 2 * 1024 * 1024;

    private GpuTerrainConstants() {}

    static int buildFeatureFrameFlags(boolean rgss, boolean fadeIn) {
        int flags = 0;
        if (rgss) {
            flags |= FRAME_FLAG_ENABLE_RGSS;
        }
        if (fadeIn) {
            flags |= FRAME_FLAG_ENABLE_FADE_IN;
        }
        return flags;
    }

    static float computeFadeFactor(long startNs, long nowNs, long durationNs) {
        if (startNs <= 0L || durationNs <= 0L) {
            return 1.0f;
        }
        long elapsed = nowNs - startNs;
        if (elapsed <= 0L) {
            return 0.0f;
        }
        if (elapsed >= durationNs) {
            return 1.0f;
        }
        return (float) ((double) elapsed / (double) durationNs);
    }

    static int fadeFactorToBits(float factor) {
        if (!Float.isFinite(factor) || factor >= 1.0f) {
            return FADE_ONE_BITS;
        }
        if (factor <= 0.0f) {
            return 0;
        }
        return Float.floatToRawIntBits(factor);
    }

    static boolean isTerrainRgssEnabled() {
        try {
            return Dx12Config.getInstance().isTerrainRgss();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isTerrainFadeInEnabled() {
        try {
            return Dx12Config.getInstance().isTerrainFadeIn();
        } catch (Throwable t) {
            return false;
        }
    }

    static int computeMipCount(int width, int height) {
        int maxDim = Math.max(1, Math.max(width, height));
        return 32 - Integer.numberOfLeadingZeros(maxDim);
    }

    static String safeLastError() {
        try {
            String err = Dx12GpuTerrainNative.getLastError();
            return err != null ? err : "";
        } catch (Throwable t) {
            return t.getMessage() != null ? t.getMessage() : "";
        }
    }

    static int getIntProp(String name, int defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    static double getDoubleProp(String name, double defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    static boolean getBooleanProp(String name, boolean defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String trimmed = raw.trim();
        if (trimmed.equalsIgnoreCase("true") || trimmed.equals("1")) {
            return true;
        }
        if (trimmed.equalsIgnoreCase("false") || trimmed.equals("0")) {
            return false;
        }
        return defaultValue;
    }
}
