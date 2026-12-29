package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.textures.GpuTexture;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.joml.Vector4fc;

/**
 * Cross-pass descriptor cache and deferred full-texture clear tracker
 * extracted from {@link Dx12CommandEncoderBackend}.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderStateCache {
    static final long[] EMPTY_LONGS = new long[0];
    static final int[] EMPTY_INTS = new int[0];

    // Cross-pass descriptor cache (invalidated on pipeline/root-sig change, bundle execute,
    // indirect root-CBV rewrite, or resource transition via copy/write/clear/render-pass).
    boolean lastDescValid = false;
    private long lastDescPipelineHandle = 0L;
    private int lastDescCount = 0;
    private int[] lastDescTypes = EMPTY_INTS;
    private long[] lastDescBuffers = EMPTY_LONGS;
    private long[] lastDescOffsets = EMPTY_LONGS;
    private long[] lastDescLengths = EMPTY_LONGS;
    private int[] lastDescTexelFormats = EMPTY_INTS;
    private long[] lastDescViews = EMPTY_LONGS;
    private long[] lastDescViewTexHandles = EMPTY_LONGS;

    // Deferred full-texture clears (zero-allocation fixed arrays).
    private static final int MAX_PENDING_COLOR_CLEARS = 8;
    final long[] pendingColorClearHandles = new long[MAX_PENDING_COLOR_CLEARS];
    final int[] pendingColorClearWidths = new int[MAX_PENDING_COLOR_CLEARS];
    final int[] pendingColorClearHeights = new int[MAX_PENDING_COLOR_CLEARS];
    final float[] pendingColorClearRGBA = new float[MAX_PENDING_COLOR_CLEARS * 4];
    int pendingColorClearCount = 0;
    long pendingDepthClearHandle = 0L;
    int pendingDepthClearWidth = 0;
    int pendingDepthClearHeight = 0;
    double pendingDepthClearValue = 0.0;

    private final Dx12CommandEncoderBackend owner;

    CommandEncoderStateCache(Dx12CommandEncoderBackend owner) {
        this.owner = owner;
    }

    void invalidateDescriptors() {
        this.lastDescValid = false;
    }

    boolean matchesLastDescriptors(long pipelineHandle, int count, int[] types, long[] buffers,
        long[] offsets, long[] lengths, int[] texelFormats, long[] views) {
        if (!this.lastDescValid || this.lastDescPipelineHandle != pipelineHandle
            || this.lastDescCount != count) {
            return false;
        }
        final int[] lt = this.lastDescTypes;
        final long[] lb = this.lastDescBuffers;
        final long[] lo = this.lastDescOffsets;
        final long[] ll = this.lastDescLengths;
        final int[] ltf = this.lastDescTexelFormats;
        final long[] lv = this.lastDescViews;
        for (int i = 0; i < count; i++) {
            if (lt[i] != types[i] || lb[i] != buffers[i] || lo[i] != offsets[i]
                || ll[i] != lengths[i] || ltf[i] != texelFormats[i] || lv[i] != views[i]) {
                return false;
            }
        }
        return true;
    }

    void recordLastDescriptors(long pipelineHandle, int count, int[] types, long[] buffers,
        long[] offsets, long[] lengths, int[] texelFormats, long[] views, long[] viewTexHandles) {
        if (this.lastDescTypes.length < count) {
            this.lastDescTypes = new int[count];
            this.lastDescBuffers = new long[count];
            this.lastDescOffsets = new long[count];
            this.lastDescLengths = new long[count];
            this.lastDescTexelFormats = new int[count];
            this.lastDescViews = new long[count];
            this.lastDescViewTexHandles = new long[count];
        }
        System.arraycopy(types, 0, this.lastDescTypes, 0, count);
        System.arraycopy(buffers, 0, this.lastDescBuffers, 0, count);
        System.arraycopy(offsets, 0, this.lastDescOffsets, 0, count);
        System.arraycopy(lengths, 0, this.lastDescLengths, 0, count);
        System.arraycopy(texelFormats, 0, this.lastDescTexelFormats, 0, count);
        System.arraycopy(views, 0, this.lastDescViews, 0, count);
        System.arraycopy(viewTexHandles, 0, this.lastDescViewTexHandles, 0, count);
        this.lastDescPipelineHandle = pipelineHandle;
        this.lastDescCount = count;
        this.lastDescValid = true;
    }

    void invalidateDescIfTextureUsed(long texHandle) {
        if (!this.lastDescValid || texHandle == 0L) {
            return;
        }
        final int count = this.lastDescCount;
        final long[] texHandles = this.lastDescViewTexHandles;
        for (int i = 0; i < count; i++) {
            if (texHandles[i] == texHandle) {
                this.lastDescValid = false;
                return;
            }
        }
    }

    void invalidateDescIfBufferUsed(long bufHandle) {
        if (!this.lastDescValid || bufHandle == 0L) {
            return;
        }
        final int count = this.lastDescCount;
        final long[] bufHandles = this.lastDescBuffers;
        for (int i = 0; i < count; i++) {
            if (bufHandles[i] == bufHandle) {
                this.lastDescValid = false;
                return;
            }
        }
    }

    void recordPendingColorClear(GpuTexture texture, Vector4fc clearColor) {
        long handle = ((Dx12GpuTexture) texture).handle();
        int count = this.pendingColorClearCount;
        for (int i = 0; i < count; i++) {
            if (this.pendingColorClearHandles[i] == handle) {
                int base = i * 4;
                this.pendingColorClearRGBA[base] = clearColor.x();
                this.pendingColorClearRGBA[base + 1] = clearColor.y();
                this.pendingColorClearRGBA[base + 2] = clearColor.z();
                this.pendingColorClearRGBA[base + 3] = clearColor.w();
                this.pendingColorClearWidths[i] = texture.getWidth(0);
                this.pendingColorClearHeights[i] = texture.getHeight(0);
                return;
            }
        }
        if (count == MAX_PENDING_COLOR_CLEARS) {
            this.flushPendingClears();
            count = 0;
        }
        int base = count * 4;
        this.pendingColorClearHandles[count] = handle;
        this.pendingColorClearWidths[count] = texture.getWidth(0);
        this.pendingColorClearHeights[count] = texture.getHeight(0);
        this.pendingColorClearRGBA[base] = clearColor.x();
        this.pendingColorClearRGBA[base + 1] = clearColor.y();
        this.pendingColorClearRGBA[base + 2] = clearColor.z();
        this.pendingColorClearRGBA[base + 3] = clearColor.w();
        this.pendingColorClearCount = count + 1;
    }

    void recordPendingDepthClear(GpuTexture texture, double clearDepth) {
        long handle = ((Dx12GpuTexture) texture).handle();
        if (this.pendingDepthClearHandle != 0L && this.pendingDepthClearHandle != handle) {
            Dx12StickyPass.flushIfOpen(this.owner);
            this.owner.dx12EnsureListOpen();
            this.invalidateDescIfTextureUsed(this.pendingDepthClearHandle);
            Dx12Native.dx12ClearDepthTexture(this.owner.ctx, this.pendingDepthClearHandle,
                this.pendingDepthClearValue);
        }
        this.pendingDepthClearHandle = handle;
        this.pendingDepthClearWidth = texture.getWidth(0);
        this.pendingDepthClearHeight = texture.getHeight(0);
        this.pendingDepthClearValue = clearDepth;
    }

    void removePendingColorClearAt(int idx) {
        int last = this.pendingColorClearCount - 1;
        if (idx < last) {
            this.pendingColorClearHandles[idx] = this.pendingColorClearHandles[last];
            this.pendingColorClearWidths[idx] = this.pendingColorClearWidths[last];
            this.pendingColorClearHeights[idx] = this.pendingColorClearHeights[last];
            int dstBase = idx * 4;
            int srcBase = last * 4;
            this.pendingColorClearRGBA[dstBase] = this.pendingColorClearRGBA[srcBase];
            this.pendingColorClearRGBA[dstBase + 1] = this.pendingColorClearRGBA[srcBase + 1];
            this.pendingColorClearRGBA[dstBase + 2] = this.pendingColorClearRGBA[srcBase + 2];
            this.pendingColorClearRGBA[dstBase + 3] = this.pendingColorClearRGBA[srcBase + 3];
        }
        this.pendingColorClearCount = last;
    }

    void flushPendingClears() {
        int count = this.pendingColorClearCount;
        long depthHandle = this.pendingDepthClearHandle;
        if (count == 0 && depthHandle == 0L) {
            return;
        }
        Dx12StickyPass.flushIfOpen(this.owner);
        this.owner.dx12EnsureListOpen();
        for (int i = 0; i < count; i++) {
            long ch = this.pendingColorClearHandles[i];
            this.invalidateDescIfTextureUsed(ch);
            int base = i * 4;
            Dx12Native.dx12ClearColorTexture(this.owner.ctx, ch,
                this.pendingColorClearRGBA[base],
                this.pendingColorClearRGBA[base + 1],
                this.pendingColorClearRGBA[base + 2],
                this.pendingColorClearRGBA[base + 3]);
        }
        this.pendingColorClearCount = 0;
        if (depthHandle != 0L) {
            this.pendingDepthClearHandle = 0L;
            this.invalidateDescIfTextureUsed(depthHandle);
            Dx12Native.dx12ClearDepthTexture(this.owner.ctx, depthHandle, this.pendingDepthClearValue);
        }
    }

    boolean hasAnyPendingClears() {
        return this.pendingColorClearCount != 0 || this.pendingDepthClearHandle != 0L;
    }

    void consumePendingClearsForStickyPass(
            long color,
            long depth,
            byte[] outColorClearFlag,
            float[] outColorClearRgba,
            byte[] outDepthClearFlag,
            double[] outDepthClearValue) {
        outColorClearFlag[0] = 0;
        outDepthClearFlag[0] = 0;
        int count = this.pendingColorClearCount;
        long depthHandle = this.pendingDepthClearHandle;
        if (count == 0 && depthHandle == 0L) {
            return;
        }
        for (int i = 0; i < count; i++) {
            if (this.pendingColorClearHandles[i] == color) {
                int base = i * 4;
                outColorClearRgba[0] = this.pendingColorClearRGBA[base];
                outColorClearRgba[1] = this.pendingColorClearRGBA[base + 1];
                outColorClearRgba[2] = this.pendingColorClearRGBA[base + 2];
                outColorClearRgba[3] = this.pendingColorClearRGBA[base + 3];
                outColorClearFlag[0] = 1;
                this.removePendingColorClearAt(i);
                break;
            }
        }
        if (depth != 0L && this.pendingDepthClearHandle == depth) {
            outDepthClearValue[0] = this.pendingDepthClearValue;
            outDepthClearFlag[0] = 1;
            this.pendingDepthClearHandle = 0L;
        }
        if (this.pendingColorClearCount > 0 || this.pendingDepthClearHandle != 0L) {
            this.flushPendingClears();
        }
    }
}
