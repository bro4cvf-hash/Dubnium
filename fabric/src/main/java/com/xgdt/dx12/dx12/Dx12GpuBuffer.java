package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
public class Dx12GpuBuffer extends GpuBuffer {
    private static final Runnable NO_OP_CLOSE = () -> {};
    private final long handle;
    private ByteBuffer mappedBase;
    private boolean closed;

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
            ByteBuffer view = this.mappedBase.slice((int) offset, (int) length).order(ByteOrder.LITTLE_ENDIAN);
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
        this.mappedBase = null;
        Dx12Native.dx12DestroyResource(this.handle);
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }
}
