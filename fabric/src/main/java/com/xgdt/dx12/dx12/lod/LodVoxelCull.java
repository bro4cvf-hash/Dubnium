package com.xgdt.dx12.dx12.lod;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Native;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GPU visibility culling, HZB depth-grid construction, indirect argument compaction,
 * and diagnostic counter readback extracted from {@code Dx12LodRenderer}.
 */
public final class LodVoxelCull {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    /** 单位矩阵：清计数模式不会用到 ViewProj，但根常量必须填满。 */
    private static final float[] IDENTITY_VIEW_PROJ = {
        1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1
    };

    public long voxelCullPipeline;
    public boolean voxelCullFailed;
    private final Dx12GpuBuffer[] voxelCullEntries =
        new Dx12GpuBuffer[LodRenderConstants.VOXEL_CULL_ENTRY_SLOTS];
    private final GpuBufferSlice.MappedView[] voxelCullEntriesViews =
        new GpuBufferSlice.MappedView[LodRenderConstants.VOXEL_CULL_ENTRY_SLOTS];
    private final ByteBuffer[] voxelCullEntriesData =
        new ByteBuffer[LodRenderConstants.VOXEL_CULL_ENTRY_SLOTS];
    private int voxelCullEntrySlot;
    private int voxelCullEntryCapacity;
    public int voxelCullEntryCount;

    public Dx12GpuBuffer voxelOpaqueArgsGpu;
    public Dx12GpuBuffer voxelGlassArgsGpu;
    public Dx12GpuBuffer voxelFarOpaqueArgsGpu;
    public Dx12GpuBuffer voxelFarGlassArgsGpu;
    public Dx12GpuBuffer voxelCullCounter;
    public Dx12GpuBuffer voxelCullReadback;
    public Dx12GpuBuffer voxelCullReadbackOuter;
    public final int[] voxelDrawnCommands = new int[10];
    public int voxelCullArgsCapacity;
    private final int[] voxelCullConstants = new int[LodRenderConstants.VOXEL_CULL_CONST_COUNT];

    private long hzbBuildPipeline;
    private Dx12GpuBuffer hzbGridBuffer;
    private final int[] hzbBuildConstants = new int[4];
    public boolean hzbDisabled;

    public boolean ensureVoxelCull(int entries) {
        if (this.voxelCullFailed) {
            return false;
        }
        try {
            if (this.voxelCullPipeline == 0L) {
                long handle = Dx12Native.dx12CreateComputePipeline(
                    LodShadersCull.VOXEL_CULL_SHADER.getBytes(StandardCharsets.UTF_8),
                    2, 5, LodRenderConstants.VOXEL_CULL_CONST_COUNT);
                if (handle == 0L) {
                    LOGGER.error("[lod] GPU 剔除管线创建失败，回退 CPU 视锥筛选");
                    this.voxelCullFailed = true;
                    return false;
                }
                this.voxelCullPipeline = handle;
            }
            int capacity = Math.max(entries, 1024);
            boolean entriesMissing = this.voxelCullEntries[0] == null
                || this.voxelCullEntries[0].isClosed()
                || this.voxelCullEntryCapacity < capacity;
            if (entriesMissing) {
                int newCapacity = Math.max(capacity,
                    Math.max(this.voxelCullEntryCapacity * 2, 4096));
                closeVoxelCullBuffers();
                long bytes = (long) newCapacity * LodRenderConstants.VOXEL_CULL_ENTRY_STRIDE;
                for (int slot = 0; slot < LodRenderConstants.VOXEL_CULL_ENTRY_SLOTS; slot++) {
                    Dx12GpuBuffer buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
                    GpuBufferSlice.MappedView view = buffer.map(0L, bytes, false, true);
                    this.voxelCullEntries[slot] = buffer;
                    this.voxelCullEntriesViews[slot] = view;
                    this.voxelCullEntriesData[slot] = view.data().order(ByteOrder.LITTLE_ENDIAN);
                }
                this.voxelCullEntryCapacity = newCapacity;
                this.voxelCullEntryCount = 0;
                this.voxelCullEntrySlot = 0;
            }
            if (this.voxelOpaqueArgsGpu == null || this.voxelOpaqueArgsGpu.isClosed()
                || this.voxelCullArgsCapacity < capacity) {
                int newCapacity = Math.max(capacity,
                    Math.max(this.voxelCullArgsCapacity * 2, 4096));
                closeVoxelCullArgs();
                long bytes = (long) newCapacity * LodRenderConstants.VOXEL_DRAW_ARG_INTS * 4L;
                this.voxelOpaqueArgsGpu = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, bytes);
                this.voxelGlassArgsGpu = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, bytes);
                this.voxelFarOpaqueArgsGpu = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, bytes);
                this.voxelFarGlassArgsGpu = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, bytes);
                this.voxelCullCounter = new Dx12GpuBuffer(LodRenderConstants.BUFFER_USAGE_UAV, 32L);
                this.voxelCullArgsCapacity = newCapacity;
            }
            if (this.voxelCullReadback == null || this.voxelCullReadback.isClosed()
                || this.voxelCullReadbackOuter == null || this.voxelCullReadbackOuter.isClosed()) {
                this.voxelCullReadback = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_READ, 32L);
                this.voxelCullReadbackOuter = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_READ, 32L);
            }
            ensureHzbResources();
            return true;
        } catch (Throwable t) {
            LOGGER.error("[lod] GPU 剔除资源准备失败，回退 CPU 视锥筛选", t);
            this.voxelCullFailed = true;
            return false;
        }
    }

    public void rebuildVoxelCullEntries(List<LodMeshGpu> drawnGpu) {
        int count = drawnGpu.size();
        if (count == 0) {
            this.voxelCullEntryCount = 0;
            return;
        }
        if (!ensureVoxelCull(count)) {
            return;
        }
        this.voxelCullEntrySlot =
            (this.voxelCullEntrySlot + 1) % LodRenderConstants.VOXEL_CULL_ENTRY_SLOTS;
        ByteBuffer data = this.voxelCullEntriesData[this.voxelCullEntrySlot];
        if (data == null) {
            this.voxelCullEntryCount = 0;
            return;
        }
        double margin = LodRenderConstants.CULL_MARGIN;
        int offset = 0;
        for (int i = 0; i < count; i++) {
            LodMeshGpu gpu = drawnGpu.get(i);
            AABB box = gpu.aabb;
            data.putFloat(offset, (float) (box.minX - margin));
            data.putFloat(offset + 4, (float) box.minY);
            data.putFloat(offset + 8, (float) (box.minZ - margin));
            data.putFloat(offset + 12, 0.0f);
            data.putFloat(offset + 16, (float) (box.maxX + margin));
            data.putFloat(offset + 20, (float) box.maxY);
            data.putFloat(offset + 24, (float) (box.maxZ + margin));
            data.putFloat(offset + 28, 0.0f);
            data.putInt(offset + 32, gpu.opaqueOffset);
            data.putInt(offset + 36, gpu.opaqueFaces * 6);
            data.putInt(offset + 40, gpu.waterOffset);
            data.putInt(offset + 44, gpu.glassDrawFaces * 6);
            offset += LodRenderConstants.VOXEL_CULL_ENTRY_STRIDE;
        }
        this.voxelCullEntryCount = count;
    }

    public void dispatchVoxelCull(long ctx, float[] voxelViewProj,
                                  float cameraX, float cameraY, float cameraZ,
                                  int mode, int clearMask) {
        if (this.voxelCullEntryCount <= 0 || this.voxelCullPipeline == 0L) {
            return;
        }
        int[] c = this.voxelCullConstants;
        for (int i = 0; i < 16; i++) {
            c[i] = Float.floatToRawIntBits(voxelViewProj[i]);
        }
        c[16] = Float.floatToRawIntBits(cameraX);
        c[17] = Float.floatToRawIntBits(cameraY);
        c[18] = Float.floatToRawIntBits(cameraZ);
        c[19] = Float.floatToRawIntBits(LodRenderConstants.VOXEL_INNER_RADIUS);
        c[20] = this.voxelCullEntryCount;
        c[21] = mode;
        c[22] = this.voxelCullArgsCapacity;
        c[23] = clearMask;
        c[24] = LodRenderConstants.HZB_GRID;
        c[25] = LodRenderConstants.HZB_GRID;
        c[26] = 0;
        c[27] = 0;

        boolean gridReady = this.hzbGridBuffer != null && !this.hzbGridBuffer.isClosed();
        long[] srv = {
            this.voxelCullEntries[this.voxelCullEntrySlot].handle(),
            (gridReady ? this.hzbGridBuffer
                : this.voxelCullEntries[this.voxelCullEntrySlot]).handle()
        };
        int[] srvOffsets = {0, 0};
        int[] srvCounts = {this.voxelCullEntryCapacity,
            gridReady ? LodRenderConstants.HZB_GRID * LodRenderConstants.HZB_GRID : 1};
        int[] srvStrides = {LodRenderConstants.VOXEL_CULL_ENTRY_STRIDE, 4};
        long[] uav = {
            this.voxelOpaqueArgsGpu.handle(),
            this.voxelGlassArgsGpu.handle(),
            this.voxelFarOpaqueArgsGpu.handle(),
            this.voxelFarGlassArgsGpu.handle(),
            this.voxelCullCounter.handle()
        };
        int[] uavOffsets = {0, 0, 0, 0, 0};
        int argInts = this.voxelCullArgsCapacity * LodRenderConstants.VOXEL_DRAW_ARG_INTS;
        int[] uavCounts = {argInts, argInts, argInts, argInts, 8};
        int[] uavStrides = {4, 4, 4, 4, 4};

        int groups = (this.voxelCullEntryCount + LodRenderConstants.COMPUTE_GROUP_SIZE - 1)
            / LodRenderConstants.COMPUTE_GROUP_SIZE;
        if (mode == LodRenderConstants.VOXEL_CULL_MODE_CLEAR) {
            groups = 1;
        }
        String failure = Dx12Native.dx12DispatchCompute(ctx, this.voxelCullPipeline, c,
            srv, srvOffsets, srvCounts, srvStrides, null,
            uav, uavOffsets, uavCounts, uavStrides, null, groups, 1, 1);
        if (failure != null) {
            LOGGER.error("[lod] GPU 剔除 dispatch 失败（模式 {}），回退 CPU 筛选：{}", mode, failure);
            this.voxelCullFailed = true;
        }
    }

    public void dispatchVoxelCullClear(long ctx, int mask) {
        if (this.voxelCullEntryCount > 0 && this.voxelCullPipeline != 0L) {
            dispatchVoxelCull(ctx, IDENTITY_VIEW_PROJ, 0.0f, 0.0f, 0.0f,
                LodRenderConstants.VOXEL_CULL_MODE_CLEAR, mask);
        }
    }

    public boolean ensureHzbResources() {
        if (this.hzbDisabled) {
            return false;
        }
        try {
            if (this.hzbGridBuffer == null || this.hzbGridBuffer.isClosed()) {
                int grid = LodRenderConstants.HZB_GRID;
                this.hzbGridBuffer = new Dx12GpuBuffer(
                    LodRenderConstants.BUFFER_USAGE_UAV, (long) grid * grid * 4L);
            }
            if (this.hzbBuildPipeline == 0L) {
                long handle = Dx12Native.dx12CreateComputePipeline(
                    LodShadersCull.HZB_BUILD_SHADER.getBytes(StandardCharsets.UTF_8), 1, 1, 4);
                if (handle == 0L) {
                    LOGGER.error("[lod] HZB 深度网格管线创建失败，回退纯视锥剔除");
                    this.hzbDisabled = true;
                    return false;
                }
                this.hzbBuildPipeline = handle;
                LOGGER.info("[lod] HZB 遮挡剔除已启用：{}x{} 深度网格（近圈先画，远景按网格剔除）",
                    LodRenderConstants.HZB_GRID, LodRenderConstants.HZB_GRID);
            }
            return true;
        } catch (Throwable t) {
            LOGGER.error("[lod] HZB 资源准备失败，回退纯视锥剔除", t);
            this.hzbDisabled = true;
            return false;
        }
    }

    public boolean buildHzbGrid(long ctx, int width, int height, Dx12GpuTextureView depthView) {
        if (this.hzbDisabled || !ensureHzbResources()) {
            return false;
        }
        if (depthView == null || depthView.isClosed()) {
            return false;
        }
        int grid = LodRenderConstants.HZB_GRID;
        this.hzbBuildConstants[0] = Math.max(1, width);
        this.hzbBuildConstants[1] = Math.max(1, height);
        this.hzbBuildConstants[2] = grid;
        this.hzbBuildConstants[3] = 0;
        int groups = (grid + 7) / 8;
        String failure = Dx12Native.dx12DispatchCompute(ctx, this.hzbBuildPipeline,
            this.hzbBuildConstants,
            new long[]{0L}, new int[]{0}, new int[]{0}, new int[]{0},
            new long[]{depthView.handle()},
            new long[]{this.hzbGridBuffer.handle()},
            new int[]{0}, new int[]{grid * grid}, new int[]{4}, null,
            groups, groups, 1);
        if (failure != null) {
            LOGGER.error("[lod] HZB 深度网格 dispatch 失败，回退纯视锥剔除：{}", failure);
            this.hzbDisabled = true;
            return false;
        }
        return true;
    }

    public void copyCullCounters(long ctx, Dx12GpuBuffer target) {
        if (target != null && !target.isClosed() && this.voxelCullCounter != null
            && !this.voxelCullCounter.isClosed()) {
            Dx12Native.dx12CopyBuffer(ctx, this.voxelCullCounter.handle(), 0L,
                target.handle(), 0L, 32L);
        }
    }

    public void readCullCounters(Dx12GpuBuffer source, int base) {
        if (source == null || source.isClosed()) {
            return;
        }
        try {
            ByteBuffer rb = Dx12Native.dx12MapBuffer(source.handle(), 0L, 32L, true, false);
            if (rb != null) {
                rb.order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < 5; i++) {
                    this.voxelDrawnCommands[base + i] = rb.getInt(i * 4);
                }
                Dx12Native.dx12UnmapBuffer(source.handle());
            }
        } catch (Throwable ignored) {
        }
    }

    public void closeVoxelCullBuffers() {
        for (int slot = 0; slot < LodRenderConstants.VOXEL_CULL_ENTRY_SLOTS; slot++) {
            if (this.voxelCullEntriesViews[slot] != null) {
                try {
                    this.voxelCullEntriesViews[slot].close();
                } catch (Throwable ignored) {
                }
                this.voxelCullEntriesViews[slot] = null;
            }
            if (this.voxelCullEntries[slot] != null) {
                try {
                    this.voxelCullEntries[slot].close();
                } catch (Throwable ignored) {
                }
                this.voxelCullEntries[slot] = null;
            }
            this.voxelCullEntriesData[slot] = null;
        }
        this.voxelCullEntrySlot = 0;
        this.voxelCullEntryCapacity = 0;
        this.voxelCullEntryCount = 0;
    }

    public void closeVoxelCullArgs() {
        for (Dx12GpuBuffer buffer : new Dx12GpuBuffer[]{
            this.voxelOpaqueArgsGpu, this.voxelGlassArgsGpu,
            this.voxelFarOpaqueArgsGpu, this.voxelFarGlassArgsGpu,
            this.voxelCullCounter}) {
            if (buffer != null) {
                try {
                    buffer.close();
                } catch (Throwable ignored) {
                }
            }
        }
        this.voxelOpaqueArgsGpu = null;
        this.voxelGlassArgsGpu = null;
        this.voxelFarOpaqueArgsGpu = null;
        this.voxelFarGlassArgsGpu = null;
        this.voxelCullCounter = null;
        this.voxelCullArgsCapacity = 0;
    }
}
