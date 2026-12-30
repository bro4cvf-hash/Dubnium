package com.xgdt.dx12.dx12.lod;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GPU compute builder for heightfield quad vertices and shared static quad indices
 * extracted from {@code Dx12LodRenderer}.
 */
public final class LodHeightfieldCompute {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private Dx12GpuBuffer quadIndexBuffer;
    private GpuBufferSlice.MappedView quadIndexView;
    private int quadIndexCells;

    private Dx12GpuBuffer cornerBuffer;
    private GpuBufferSlice.MappedView cornerView;
    private ByteBuffer cornerData;
    private int cornerCapacity;

    private Dx12GpuBuffer axisBuffer;
    private GpuBufferSlice.MappedView axisView;
    private ByteBuffer axisData;
    private int axisCapacity;

    private long computePipeline;
    /** compute 建网任一环节失败后永久回退 CPU 路径，不再重试。 */
    private boolean computeFailed;

    public boolean isComputeFailed() {
        return this.computeFailed;
    }

    public void markComputeFailed() {
        this.computeFailed = true;
    }

    public Dx12GpuBuffer quadIndexBuffer() {
        return this.quadIndexBuffer;
    }

    /**
     * 准备 compute 资源：管线、坐标轴（t1）与角点（t0）。
     */
    public boolean ensureCompute(int n, int[] axis) {
        try {
            if (this.computePipeline == 0L) {
                long handle;
                try {
                    handle = Dx12Native.dx12CreateComputePipeline(
                        LodShadersCompute.COMPUTE_SHADER.getBytes(StandardCharsets.UTF_8),
                        2, 3, LodRenderConstants.COMPUTE_CONST_COUNT);
                } catch (Throwable t) {
                    LOGGER.error("[lod] compute 管线创建失败，回退 CPU 建网：{}", t.getMessage());
                    this.computeFailed = true;
                    return false;
                }
                if (handle == 0L) {
                    LOGGER.error("[lod] compute 管线创建失败，回退 CPU 建网");
                    this.computeFailed = true;
                    return false;
                }
                this.computePipeline = handle;
            }

            if (this.axisBuffer == null || this.axisBuffer.isClosed()
                || this.axisCapacity < n) {
                closeAxis();
                long bytes = (long) n * 4L;
                this.axisBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
                this.axisView = this.axisBuffer.map(0L, bytes, false, true);
                this.axisData = this.axisView.data();
                this.axisData.order(ByteOrder.LITTLE_ENDIAN);
                this.axisCapacity = n;
            }
            for (int i = 0; i < n; i++) {
                this.axisData.putInt(i * 4, axis[i]);
            }

            long vertexCount = (long) n * n;
            if (this.cornerBuffer == null || this.cornerBuffer.isClosed()
                || this.cornerCapacity < vertexCount) {
                closeCorners();
                long bytes = vertexCount * LodRenderConstants.CORNER_STRIDE;
                this.cornerBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
                this.cornerView = this.cornerBuffer.map(0L, bytes, false, true);
                this.cornerData = this.cornerView.data();
                this.cornerData.order(ByteOrder.LITTLE_ENDIAN);
                this.cornerCapacity = (int) vertexCount;
            }
            return true;
        } catch (Throwable t) {
            LOGGER.error("[lod] GPU 建网资源准备失败，回退 CPU 建网", t);
            this.computeFailed = true;
            return false;
        }
    }

    /**
     * 保证共享静态索引模式够 {@code cells} 格用。
     */
    public void ensureQuadIndex(int cells) {
        if (cells <= this.quadIndexCells && this.quadIndexBuffer != null
            && !this.quadIndexBuffer.isClosed()) {
            return;
        }
        int capacity = Math.max(cells, Math.max(this.quadIndexCells * 2, 1024));
        long bytes = (long) capacity * 6L * 4L;
        try {
            if (this.quadIndexView != null) {
                try {
                    this.quadIndexView.close();
                } catch (Throwable ignored) {
                }
                this.quadIndexView = null;
            }
            if (this.quadIndexBuffer != null) {
                try {
                    this.quadIndexBuffer.close();
                } catch (Throwable ignored) {
                }
                this.quadIndexBuffer = null;
            }
            this.quadIndexCells = 0;
            Dx12GpuBuffer buffer = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_INDEX, bytes);
            GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true);
            IntBuffer indices = view.data().asIntBuffer();
            for (int k = 0; k < capacity; k++) {
                int v = k * 4;
                int o = k * 6;
                indices.put(o, v);
                indices.put(o + 1, v + 1);
                indices.put(o + 2, v + 2);
                indices.put(o + 3, v);
                indices.put(o + 4, v + 2);
                indices.put(o + 5, v + 3);
            }
            this.quadIndexBuffer = buffer;
            this.quadIndexView = view;
            this.quadIndexCells = capacity;
        } catch (Throwable t) {
            LOGGER.error("[lod] 共享静态索引缓冲创建失败，回退 CPU 建网", t);
            this.computeFailed = true;
        }
    }

    /**
     * 把采样好的角点交给 compute 展开成顶点。
     */
    public String dispatchVertexBuild(long ctx, LodHeightfieldSlot slot, int[] heights,
                                      int[] colors, int vertexCount, int n,
                                      int seaLevel, int snowLine, int maxVerts,
                                      int vanillaMinX, int vanillaMaxX,
                                      int vanillaMinZ, int vanillaMaxZ,
                                      int voxelMinX, int voxelMaxX,
                                      int voxelMinZ, int voxelMaxZ) {
        ByteBuffer corners = this.cornerData;
        for (int k = 0; k < vertexCount; k++) {
            int offset = k * LodRenderConstants.CORNER_STRIDE;
            corners.putInt(offset, heights[k]);
            corners.putInt(offset + 4, colors[k]);
        }
        int span = n - 1;
        int cellCount = span * span;
        long[] uavs = {
            slot.vertexBuffer.handle(),
            slot.counterBuffer.handle(),
            slot.argsBuffer.handle()
        };
        int[] uavOffsets = {0, 0, 0};
        int[] uavCounts = {maxVerts, 1, 5};
        int[] uavStrides = {LodRenderConstants.VERTEX_STRIDE, 4, 4};

        int[][] passes = {
            {2, 1},
            {0, (cellCount + LodRenderConstants.COMPUTE_GROUP_SIZE - 1)
                / LodRenderConstants.COMPUTE_GROUP_SIZE},
            {1, 1}
        };
        for (int[] pass : passes) {
            String failure = Dx12Native.dx12DispatchCompute(ctx, this.computePipeline,
                new int[]{n, maxVerts, seaLevel, snowLine, pass[0],
                    vanillaMinX, vanillaMaxX, vanillaMinZ, vanillaMaxZ,
                    voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ},
                new long[]{this.cornerBuffer.handle(), this.axisBuffer.handle()},
                new int[]{0, 0},
                new int[]{vertexCount, n},
                new int[]{LodRenderConstants.CORNER_STRIDE, 4},
                null,
                uavs, uavOffsets, uavCounts, uavStrides, null,
                pass[1], 1, 1);
            if (failure != null) {
                return failure;
            }
        }
        return null;
    }

    private void closeAxis() {
        if (this.axisView != null) {
            try {
                this.axisView.close();
            } catch (Throwable ignored) {
            }
            this.axisView = null;
        }
        this.axisData = null;
        if (this.axisBuffer != null) {
            try {
                this.axisBuffer.close();
            } catch (Throwable ignored) {
            }
            this.axisBuffer = null;
        }
        this.axisCapacity = 0;
    }

    private void closeCorners() {
        if (this.cornerView != null) {
            try {
                this.cornerView.close();
            } catch (Throwable ignored) {
            }
            this.cornerView = null;
        }
        this.cornerData = null;
        if (this.cornerBuffer != null) {
            try {
                this.cornerBuffer.close();
            } catch (Throwable ignored) {
            }
            this.cornerBuffer = null;
        }
        this.cornerCapacity = 0;
    }
}
