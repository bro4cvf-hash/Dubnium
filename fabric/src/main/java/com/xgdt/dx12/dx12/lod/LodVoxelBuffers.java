package com.xgdt.dx12.dx12.lod;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.lod.LodVoxelMesher;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Resident voxel vertex buffers, staging mirror, shared static quad index buffer,
 * CPU-fallback indirect args buffer, and best-fit free-range allocator extracted from
 * {@code Dx12LodRenderer}.
 */
public final class LodVoxelBuffers {
    public final Dx12GpuBuffer[] vertexBuffers =
        new Dx12GpuBuffer[LodRenderConstants.VOXEL_VERTEX_SLOTS];
    private final int[] vertexCapacity = new int[LodRenderConstants.VOXEL_VERTEX_SLOTS];
    public Dx12GpuBuffer vertexStaging;
    private GpuBufferSlice.MappedView vertexStagingView;
    private ByteBuffer vertexStagingData;
    public int vertexSlot;

    public Dx12GpuBuffer indexBuffer;
    private GpuBufferSlice.MappedView indexView;
    private Dx12GpuBuffer indexStaging;
    private int indexCapacity;

    public Dx12GpuBuffer argsBuffer;
    private GpuBufferSlice.MappedView argsView;
    private ByteBuffer argsData;
    private int argsCapacity;
    private int argsSlot;

    public final IdentityHashMap<LodVoxelMesher.Mesh, Integer> meshOffsets =
        new IdentityHashMap<>();
    public final List<int[]> freeRanges = new ArrayList<>();
    public int persistentUsed;
    public int frameCounter;

    public void ensureVoxelBuffers(long ctx, int slot, int vertexCap, int indexCap) {
        if (this.vertexBuffers[slot] == null || this.vertexBuffers[slot].isClosed()
            || this.vertexCapacity[slot] < LodRenderConstants.VOXEL_MAX_VERTICES) {
            int capacity = LodRenderConstants.VOXEL_MAX_VERTICES;
            closeVoxelVertex(slot);
            long bytes = (long) capacity * LodRenderConstants.VOXEL_VERTEX_STRIDE;
            this.vertexBuffers[slot] = new Dx12GpuBuffer(GpuBuffer.USAGE_VERTEX, bytes);
            this.vertexCapacity[slot] = capacity;
        }
        if (this.vertexStaging == null || this.vertexStaging.isClosed()) {
            long bytes = (long) LodRenderConstants.VOXEL_MAX_VERTICES
                * LodRenderConstants.VOXEL_VERTEX_STRIDE;
            Dx12GpuBuffer staging = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
            GpuBufferSlice.MappedView view = staging.map(0L, bytes, false, true);
            this.vertexStaging = staging;
            this.vertexStagingView = view;
            this.vertexStagingData = view.data().order(ByteOrder.LITTLE_ENDIAN);
        }
        if (this.indexBuffer == null || this.indexBuffer.isClosed()) {
            int capacity = LodRenderConstants.VOXEL_INDEX_CAPACITY;
            closeVoxelIndex();
            long bytes = (long) capacity * 4L;
            Dx12GpuBuffer buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_INDEX, bytes);
            Dx12GpuBuffer staging = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
            GpuBufferSlice.MappedView view = staging.map(0L, bytes, false, true);
            IntBuffer indices = view.data().asIntBuffer();
            int quads = capacity / 6;
            for (int k = 0; k < quads; k++) {
                int v = k * 4;
                int o = k * 6;
                indices.put(o, v);
                indices.put(o + 1, v + 1);
                indices.put(o + 2, v + 2);
                indices.put(o + 3, v);
                indices.put(o + 4, v + 2);
                indices.put(o + 5, v + 3);
            }
            this.indexBuffer = buffer;
            this.indexView = view;
            this.indexStaging = staging;
            this.indexCapacity = capacity;
            Dx12Native.dx12CopyBuffer(ctx, staging.handle(), 0L, buffer.handle(), 0L, bytes);
        }
    }

    public void closeVoxelVertex(int slot) {
        if (this.vertexBuffers[slot] != null) {
            try {
                this.vertexBuffers[slot].close();
            } catch (Throwable ignored) {
            }
            this.vertexBuffers[slot] = null;
        }
        this.vertexCapacity[slot] = 0;
    }

    public void closeVoxelIndex() {
        if (this.indexView != null) {
            try {
                this.indexView.close();
            } catch (Throwable ignored) {
            }
            this.indexView = null;
        }
        if (this.indexBuffer != null) {
            try {
                this.indexBuffer.close();
            } catch (Throwable ignored) {
            }
            this.indexBuffer = null;
        }
        if (this.indexStaging != null) {
            try {
                this.indexStaging.close();
            } catch (Throwable ignored) {
            }
            this.indexStaging = null;
        }
        this.indexCapacity = 0;
    }

    public void ensureVoxelArgs(int commands) {
        int needed = Math.max(1, commands) * 5 * LodRenderConstants.VOXEL_ARGS_SLOTS;
        if (this.argsBuffer != null && !this.argsBuffer.isClosed()
            && this.argsCapacity >= needed) {
            return;
        }
        int capacity = Math.max(needed, Math.max(this.argsCapacity * 2, 5 * 256));
        closeVoxelArgs();
        long bytes = (long) capacity * 4L;
        Dx12GpuBuffer buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
        GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true);
        this.argsBuffer = buffer;
        this.argsView = view;
        this.argsData = view.data().order(ByteOrder.LITTLE_ENDIAN);
        this.argsCapacity = capacity;
    }

    public int fillVoxelArgs(List<LodMeshGpu> draws, boolean opaque) {
        ensureVoxelArgs(draws.size());
        int perSlot = Math.max(5, this.argsCapacity / LodRenderConstants.VOXEL_ARGS_SLOTS);
        int slot = this.argsSlot++ % LodRenderConstants.VOXEL_ARGS_SLOTS;
        int base = slot * perSlot;
        ByteBuffer data = this.argsData;
        for (int i = 0; i < draws.size(); i++) {
            LodMeshGpu g = draws.get(i);
            int offset = (base + i * 5) * 4;
            data.putInt(offset, (opaque ? g.opaqueFaces : g.glassDrawFaces) * 6);
            data.putInt(offset + 4, 1);
            data.putInt(offset + 8, 0);
            data.putInt(offset + 12, opaque ? g.opaqueOffset : g.waterOffset);
            data.putInt(offset + 16, 0);
        }
        return base;
    }

    public int allocVoxelVertices(int count) {
        int best = -1;
        for (int i = 0; i < this.freeRanges.size(); i++) {
            int[] range = this.freeRanges.get(i);
            if (range[2] + 2 > this.frameCounter || range[1] < count) {
                continue;
            }
            if (best < 0 || range[1] < this.freeRanges.get(best)[1]) {
                best = i;
            }
        }
        if (best >= 0) {
            int[] range = this.freeRanges.get(best);
            int offset = range[0];
            if (range[1] == count) {
                this.freeRanges.remove(best);
            } else {
                range[0] += count;
                range[1] -= count;
            }
            return offset;
        }
        int offset = this.persistentUsed;
        if (offset + count > LodRenderConstants.VOXEL_MAX_VERTICES) {
            return -1;
        }
        this.persistentUsed += count;
        return offset;
    }

    public void freeVoxelRange(int offset, int count) {
        int frame = this.frameCounter;
        for (int i = 0; i < this.freeRanges.size(); ) {
            int[] range = this.freeRanges.get(i);
            if (range[0] + range[1] == offset) {
                offset = range[0];
                count += range[1];
                frame = Math.max(frame, range[2]);
                this.freeRanges.remove(i);
                i = 0;
                continue;
            }
            if (offset + count == range[0]) {
                count += range[1];
                frame = Math.max(frame, range[2]);
                this.freeRanges.remove(i);
                i = 0;
                continue;
            }
            i++;
        }
        this.freeRanges.add(new int[]{offset, count, frame});
    }

    public int stageVoxelMesh(LodVoxelMesher.Mesh mesh, int offset) {
        ByteBuffer data = this.vertexStagingData;
        if (data == null) {
            return 0;
        }
        data.position(offset * LodRenderConstants.VOXEL_VERTEX_STRIDE);
        data.put(mesh.vertices());
        return mesh.vertices().length;
    }

    public void closeVoxelArgs() {
        if (this.argsView != null) {
            try {
                this.argsView.close();
            } catch (Throwable ignored) {
            }
            this.argsView = null;
        }
        if (this.argsBuffer != null) {
            try {
                this.argsBuffer.close();
            } catch (Throwable ignored) {
            }
            this.argsBuffer = null;
        }
        this.argsData = null;
        this.argsCapacity = 0;
    }
}
