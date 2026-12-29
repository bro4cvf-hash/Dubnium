package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.util.List;

/**
 * Retains recently recycled {@link GpuBuffer} instances inside
 * {@code StagedVertexBuffer$GpuBufferPool} across frames instead of closing every available buffer
 * during {@code endFrame()}.
 *
 * <p>Controlled by:
 * <ul>
 *   <li>{@code -Ddx12.retainGpuBufferPool} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuPoolRetainMax} (default {@code 6}, min {@code 0})</li>
 * </ul>
 *
 * <p>Render-thread only: each {@code GpuBufferPool} instance is strictly private to one
 * {@code StagedVertexBuffer}. Pool {@code close()} is left untouched so all buffers are still
 * closed cleanly on shutdown or reload.
 */
public final class GpuBufferPoolRetention {
    public static final String PROP_ENABLE = "dx12.retainGpuBufferPool";
    public static final String PROP_MAX_RETAINED = "dx12.gpuPoolRetainMax";
    public static final int DEFAULT_MAX_RETAINED = 6;

    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty(PROP_ENABLE, "true"));
    private static final int MAX_RETAINED = parseMaxRetained(System.getProperty(PROP_MAX_RETAINED));

    private GpuBufferPoolRetention() {}

    public static boolean isEnabled() {
        return ENABLED;
    }

    public static int getMaxRetained() {
        return MAX_RETAINED;
    }

    /**
     * Handles the {@code this.available.isEmpty()} check inside
     * {@code StagedVertexBuffer$GpuBufferPool.endFrame(GpuDevice)}.
     *
     * @return {@code true} to skip vanilla's full close+clear branch when retention is active,
     *     or {@code available.isEmpty()} to preserve vanilla behavior when disabled.
     */
    public static boolean handleEndFrameAvailable(List<GpuBuffer> available) {
        if (!ENABLED) {
            return available.isEmpty();
        }
        trimAndKeepAvailable(available);
        return true;
    }

    /**
     * Closes only the oldest excess buffers beyond {@link #MAX_RETAINED}, keeping the most
     * recently recycled buffers available for reuse on upcoming frames.
     */
    public static void trimAndKeepAvailable(List<GpuBuffer> available) {
        if (available == null || available.isEmpty()) {
            return;
        }
        int size = available.size();
        if (size <= MAX_RETAINED) {
            return;
        }
        int excess = size - MAX_RETAINED;
        for (int i = 0; i < excess; i++) {
            GpuBuffer buffer = available.get(i);
            if (buffer != null) {
                buffer.close();
            }
        }
        if (MAX_RETAINED == 0) {
            available.clear();
        } else {
            available.subList(0, excess).clear();
        }
    }

    private static int parseMaxRetained(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_RETAINED;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return DEFAULT_MAX_RETAINED;
        }
    }
}
