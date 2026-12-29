package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.common.BaseGpuBuffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * D3D12-backed {@link GpuBuffer}.
 *
 * Mirrors the official {@code VulkanGpuBuffer.Direct}: the native side picks the
 * D3D12 heap type from the usage flags (UPLOAD for MAP_WRITE, READBACK for
 * MAP_READ, DEFAULT otherwise) and {@link #map} returns a direct ByteBuffer over
 * the persistently mapped memory.
 */
@Environment(EnvType.CLIENT)
public class Dx12GpuBuffer extends BaseGpuBuffer {
    private static final Runnable NO_OP_CLOSE = () -> {};
    private static final int SLICE_CACHE_SIZE = 64;
    private static final int SLICE_CACHE_MASK = SLICE_CACHE_SIZE - 1;
    private final long handle;
    private ByteBuffer mappedBase;
    private CachedMapView fullView;
    private CachedMapView[] sliceCache;
    private boolean closed;

    private static final class CachedMapView {
        final long offset;
        final int length;
        final ByteBuffer data;
        final GpuBufferSlice.MappedView view;
        final AtomicBoolean inUse = new AtomicBoolean();
        final Runnable release = () -> this.inUse.set(false);

        CachedMapView(GpuBuffer buffer, long offset, int length, ByteBuffer data) {
            this.offset = offset;
            this.length = length;
            this.data = data;
            this.view = new GpuBufferSlice.MappedView(buffer.slice(offset, length), data, this.release);
        }

        GpuBufferSlice.MappedView tryAcquire() {
            if (!this.inUse.compareAndSet(false, true)) {
                return null;
            }
            this.data.position(0).limit(this.length).order(ByteOrder.LITTLE_ENDIAN);
            return this.view;
        }
    }

    private static int sliceCacheSlot(long offset, int length) {
        if (length > 0 && (offset % length) == 0L) {
            return (int) (offset / length) & SLICE_CACHE_MASK;
        }
        int h = (int) (offset ^ (offset >>> 32));
        h = 31 * h + length;
        return (h ^ (h >>> 16)) & SLICE_CACHE_MASK;
    }

    public Dx12GpuBuffer(@Usage int usage, long size) {
        super(usage, size);
        this.handle = Dx12Native.dx12CreateBuffer(usage, size);
        if (this.handle == 0) {
            throw new IllegalStateException("dx12CreateBuffer returned a null handle");
        }
    }

    /** Native handle ({@code Dx12Object*} as long). */
    public long handle() {
        return this.handle;
    }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        if (this.closed) {
            throw new IllegalStateException("Buffer is closed");
        }
        if (length > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Mapping buffer slice larger than 2GB is not supported");
        }
        if (offset < 0 || length < 0 || offset > this.size() - length) {
            throw new IllegalArgumentException("map range out of bounds");
        }
        if (read && (this.usage() & USAGE_MAP_READ) == 0) {
            throw new IllegalStateException("mapBuffer: buffer lacks MAP_READ");
        }
        if (write && (this.usage() & USAGE_MAP_WRITE) == 0) {
            throw new IllegalStateException("mapBuffer: buffer lacks MAP_WRITE");
        }
        if (this.size() <= Integer.MAX_VALUE) {
            if (this.mappedBase == null) {
                ByteBuffer base = Dx12Native.dx12MapBuffer(this.handle, 0L, this.size(), read, write);
                if (base == null) {
                    throw new IllegalStateException("dx12MapBuffer returned null");
                }
                // P26 fix：NewDirectByteBuffer 默认 BIG_ENDIAN，而 D3D12 期望小端字节序。
                base.order(ByteOrder.LITTLE_ENDIAN);
                this.mappedBase = base;
            }
            int len = (int) length;
            if (offset == 0L && len == (int) this.size()) {
                CachedMapView full = this.fullView;
                if (full == null) {
                    full = new CachedMapView(this, 0L, len, this.mappedBase);
                    this.fullView = full;
                }
                GpuBufferSlice.MappedView reused = full.tryAcquire();
                if (reused != null) {
                    return reused;
                }
            } else {
                CachedMapView[] cache = this.sliceCache;
                if (cache == null) {
                    cache = new CachedMapView[SLICE_CACHE_SIZE];
                    this.sliceCache = cache;
                }
                int slot = sliceCacheSlot(offset, len);
                CachedMapView cached = cache[slot];
                if (cached == null || cached.offset != offset || cached.length != len) {
                    ByteBuffer sliced = this.mappedBase.slice((int) offset, len).order(ByteOrder.LITTLE_ENDIAN);
                    cached = new CachedMapView(this, offset, len, sliced);
                    cache[slot] = cached;
                }
                GpuBufferSlice.MappedView reused = cached.tryAcquire();
                if (reused != null) {
                    return reused;
                }
            }
            ByteBuffer view = this.mappedBase.slice((int) offset, len).order(ByteOrder.LITTLE_ENDIAN);
            return new GpuBufferSlice.MappedView(this.slice(offset, length), view, NO_OP_CLOSE);
        }
        ByteBuffer data = Dx12Native.dx12MapBuffer(this.handle, offset, length, read, write);
        if (data == null) {
            throw new IllegalStateException("dx12MapBuffer returned null");
        }
        data.order(ByteOrder.LITTLE_ENDIAN);
        return new GpuBufferSlice.MappedView(this.slice(offset, length), data,
            () -> Dx12Native.dx12UnmapBuffer(this.handle));
    }

    /**
     * Zero-allocation direct write into a persistently mapped UPLOAD buffer.
     * Preserves {@link ByteBuffer#put(ByteBuffer)} semantics by advancing {@code data.position()}.
     */
    boolean tryWriteDirect(long offset, ByteBuffer data) {
        if (this.closed || (this.usage() & USAGE_MAP_WRITE) == 0 || this.size() > Integer.MAX_VALUE) {
            return false;
        }
        int len = data.remaining();
        if (offset < 0 || offset > this.size() - len) {
            throw new IllegalArgumentException("write range out of bounds");
        }
        ByteBuffer base = this.mappedBase;
        if (base == null) {
            base = Dx12Native.dx12MapBuffer(this.handle, 0L, this.size(), false, true);
            if (base == null) {
                throw new IllegalStateException("dx12MapBuffer returned null");
            }
            base.order(ByteOrder.LITTLE_ENDIAN);
            this.mappedBase = base;
        }
        int srcPos = data.position();
        base.put((int) offset, data, srcPos, len);
        data.position(srcPos + len);
        return true;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.fullView = null;
        this.sliceCache = null;
        this.mappedBase = null;
        Dx12Native.dx12DestroyResource(this.handle);
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }
}
