package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;

/**
 * Buffers {@code setVertexBuffer} calls issued before {@code setPipeline} (valid in Blaze3D /
 * OpenGL / Vulkan, used by mods such as Distant Horizons) until a pipeline with vertex stride
 * metadata is bound.
 */
final class RenderPassPendingVbs {
    private static final int MAX_SLOTS = 16;
    private final GpuBuffer[] buffers = new GpuBuffer[MAX_SLOTS];
    private final long[] offsets = new long[MAX_SLOTS];
    private int mask = 0;

    void defer(int slot, GpuBuffer buffer, long offset) {
        if (slot < 0 || slot >= MAX_SLOTS) {
            throw new IllegalStateException("setVertexBuffer: cannot derive stride for slot " + slot);
        }
        this.buffers[slot] = buffer;
        this.offsets[slot] = offset;
        this.mask |= (1 << slot);
    }

    void clearSlot(int slot) {
        if (slot >= 0 && slot < MAX_SLOTS) {
            this.buffers[slot] = null;
            this.mask &= ~(1 << slot);
        }
    }

    void clear() {
        int m = this.mask;
        while (m != 0) {
            int s = Integer.numberOfTrailingZeros(m);
            this.buffers[s] = null;
            m &= m - 1;
        }
        this.mask = 0;
    }

    void flush(Dx12RenderPassBackend pass) {
        int m = this.mask;
        if (m == 0) {
            return;
        }
        this.mask = 0;
        while (m != 0) {
            int s = Integer.numberOfTrailingZeros(m);
            GpuBuffer buf = this.buffers[s];
            long off = this.offsets[s];
            this.buffers[s] = null;
            if (buf != null && !buf.isClosed()) {
                pass.setVertexBufferRaw(s, buf, off);
            }
            m &= m - 1;
        }
    }
}
