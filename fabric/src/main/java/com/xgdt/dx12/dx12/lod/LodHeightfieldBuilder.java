package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.lod.LodRegionCache;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Heightfield geometry builder and rebuild-trigger state extracted from
 * {@code Dx12LodRenderer}.
 */
public final class LodHeightfieldBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private final LodHeightfieldSlot[] slots = new LodHeightfieldSlot[LodRenderConstants.GEOMETRY_SLOTS];
    private final LodHeightfieldCompute compute = new LodHeightfieldCompute();
    private final LodHeightfieldFilter filter = new LodHeightfieldFilter();

    private int rebuildIndex;
    private LodHeightfieldSlot geometry;
    private long lastBuildNanos;
    private long lastBuildCostNanos;

    private int builtBase = -1;
    private int builtRadius = -1;
    private float builtVanillaInner = -1.0f;
    private float builtHeightInner = -1.0f;
    private boolean builtDrawInner;
    private float builtFineStart = -1.0f;
    private int builtCellX = Integer.MIN_VALUE;
    private int builtCellZ = Integer.MIN_VALUE;
    private long builtColumnVersion = -1L;
    private int builtTotal;
    private int builtVisibleHoles;
    private int heightfieldBuilds;
    private long lastHeightRetryNanos;
    private int builtKnown = -1;
    private int builtVoxelMinX = 1;
    private int builtVoxelMaxX = 0;
    private int builtVoxelMinZ = 1;
    private int builtVoxelMaxZ = 0;

    private int[] heightScratch = new int[0];
    private int[] colorScratch = new int[0];
    private long lastDiagnosticNanos;

    public LodHeightfieldSlot geometry() {
        return this.geometry;
    }

    public LodHeightfieldCompute compute() {
        return this.compute;
    }

    public int heightfieldBuilds() {
        return this.heightfieldBuilds;
    }

    public int builtKnown() {
        return this.builtKnown;
    }

    public int builtTotal() {
        return this.builtTotal;
    }

    public int builtVisibleHoles() {
        return this.builtVisibleHoles;
    }

    public boolean hasHeightfield() {
        LodHeightfieldSlot slot = this.geometry;
        return slot != null
            && (slot.quadMode ? this.compute.quadIndexBuffer() != null : slot.indexCount > 0);
    }

    public void updateIfNeeded(long ctx, ClientLevel level, int centerX, int centerZ,
                               int radiusBlocks, int geomRadius, int base,
                               float vanillaInner, float heightInner, boolean heightInnerDraw,
                               int fineStart, int vanillaMinX, int vanillaMaxX,
                               int vanillaMinZ, int vanillaMaxZ,
                               int voxelMinX, int voxelMaxX, int voxelMinZ, int voxelMaxZ,
                               int cameraBlockX, int cameraBlockZ,
                               int voxelFaceCount, float voxelCoverRadius) {
        LodRegionCache cache = LodRegionCache.getInstance();
        long columnVersion = cache.columnVersion();
        long now = System.nanoTime();
        boolean cooldownReady = now - this.lastBuildNanos
            > Math.max(LodRenderConstants.REBUILD_COOLDOWN_MS * 1_000_000L,
                this.lastBuildCostNanos * 4L);
        boolean holesRemain = this.builtVisibleHoles > 0;
        boolean retryHoles = holesRemain && cache.pendingCount() == 0
            && now - this.lastHeightRetryNanos > LodRenderConstants.HEIGHTFIELD_RETRY_NS;
        boolean rebuild = LodRenderConstants.HEIGHTFIELD_ENABLED && (this.geometry == null
            || base != this.builtBase
            || radiusBlocks != this.builtRadius
            || vanillaInner != this.builtVanillaInner
            || heightInner != this.builtHeightInner
            || heightInnerDraw != this.builtDrawInner
            || fineStart != this.builtFineStart
            || centerX != this.builtCellX
            || centerZ != this.builtCellZ
            || voxelMinX != this.builtVoxelMinX
            || voxelMaxX != this.builtVoxelMaxX
            || voxelMinZ != this.builtVoxelMinZ
            || voxelMaxZ != this.builtVoxelMaxZ
            || (cooldownReady && columnVersion != this.builtColumnVersion)
            || (cooldownReady && cache.pendingCount() > 0)
            || (cooldownReady && this.builtTotal > 0 && this.builtKnown == 0)
            || (cooldownReady && retryHoles));
        if (rebuild && this.geometry != null && now - this.lastBuildNanos < 100_000_000L) {
            rebuild = false;
        }
        if (!rebuild) {
            return;
        }
        long buildStart = System.nanoTime();
        this.heightfieldBuilds++;
        rebuildGeometry(ctx, level, centerX, centerZ, geomRadius, base,
            fineStart, vanillaMinX, vanillaMaxX, vanillaMinZ, vanillaMaxZ,
            voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ,
            cameraBlockX, cameraBlockZ, voxelFaceCount, voxelCoverRadius);
        this.lastBuildCostNanos = System.nanoTime() - buildStart;
        this.lastBuildNanos = System.nanoTime();
        this.lastHeightRetryNanos = this.lastBuildNanos;
        this.builtBase = base;
        this.builtRadius = radiusBlocks;
        this.builtVanillaInner = vanillaInner;
        this.builtHeightInner = heightInner;
        this.builtDrawInner = false;
        this.builtFineStart = fineStart;
        this.builtCellX = centerX;
        this.builtCellZ = centerZ;
        this.builtVoxelMinX = voxelMinX;
        this.builtVoxelMaxX = voxelMaxX;
        this.builtVoxelMinZ = voxelMinZ;
        this.builtVoxelMaxZ = voxelMaxZ;
        this.builtColumnVersion = columnVersion;
    }

    private void rebuildGeometry(long ctx, ClientLevel level, int centerX, int centerZ,
                                 int radiusBlocks, int base, float fineStart,
                                 int vanillaMinX, int vanillaMaxX,
                                 int vanillaMinZ, int vanillaMaxZ,
                                 int voxelMinX, int voxelMaxX,
                                 int voxelMinZ, int voxelMaxZ,
                                 int cameraBlockX, int cameraBlockZ,
                                 int voxelFaceCount, float voxelCoverRadius) {
        long startNanos = System.nanoTime();
        int vanillaRelMinX = vanillaMinX - centerX;
        int vanillaRelMaxX = vanillaMaxX - centerX;
        int vanillaRelMinZ = vanillaMinZ - centerZ;
        int vanillaRelMaxZ = vanillaMaxZ - centerZ;
        int[] axis = LodHeightfieldAxis.buildAxis(radiusBlocks, base, fineStart);
        axis = LodHeightfieldAxis.alignAxisToVoxelRect(axis, vanillaRelMinX, vanillaRelMaxX,
            vanillaRelMinZ, vanillaRelMaxZ);
        axis = LodHeightfieldAxis.alignAxisToVoxelRect(axis, voxelMinX, voxelMaxX,
            voxelMinZ, voxelMaxZ);
        int n = axis.length;
        int vertexCount = n * n;
        int cellCount = (n - 1) * (n - 1);
        boolean gpu = !this.compute.isComputeFailed() && this.compute.ensureCompute(n, axis);
        int quadVerts = Math.min(cellCount * 4, LodRenderConstants.MAX_QUAD_VERTS);

        int slotIndex = this.rebuildIndex % LodRenderConstants.GEOMETRY_SLOTS;
        LodHeightfieldSlot slot = this.slots[slotIndex];
        if (slot == null) {
            slot = new LodHeightfieldSlot();
            this.slots[slotIndex] = slot;
        }
        this.rebuildIndex++;
        slot.ensure(gpu ? quadVerts : vertexCount, gpu ? 0 : cellCount * 6, gpu);
        if (gpu) {
            this.compute.ensureQuadIndex(quadVerts / 4);
            if (this.compute.quadIndexBuffer() == null) {
                gpu = false;
                slot.ensure(vertexCount, cellCount * 6, false);
            }
        }

        int[] heights = this.heightScratch;
        int[] colors = this.colorScratch;
        if (heights.length < vertexCount) {
            heights = new int[vertexCount];
            colors = new int[vertexCount];
            this.heightScratch = heights;
            this.colorScratch = colors;
        }

        int minBuildY = level.getMinY();
        int maxBuildY = level.getMaxY();
        int known = 0;
        int needed = 0;
        int camOffX = cameraBlockX - centerX;
        int camOffZ = cameraBlockZ - centerZ;
        long holeRadius = (long) (LodRenderConstants.LOD_FOG_FAR_BLOCKS + 32.0f)
            * (long) (LodRenderConstants.LOD_FOG_FAR_BLOCKS + 32.0f);
        int visibleHoles = 0;
        LodRegionCache.getInstance().resetSampleStats();
        for (int j = 0; j < n; j++) {
            int z = centerZ + axis[j];
            int dz = axis[j] - camOffZ;
            for (int i = 0; i < n; i++) {
                int x = centerX + axis[i];
                int index = j * n + i;
                needed++;
                long sample = LodHeightfieldSampler.sampleCorner(level, x, z);
                int height = (int) (sample >> 32);
                if (height < minBuildY || height > maxBuildY) {
                    heights[index] = LodRenderConstants.UNKNOWN_HEIGHT;
                    colors[index] = -1;
                    int dx = axis[i] - camOffX;
                    if ((long) dx * dx + (long) dz * dz <= holeRadius) {
                        visibleHoles++;
                    }
                    continue;
                }
                heights[index] = height;
                colors[index] = (int) sample;
                known++;
            }
        }

        this.filter.removeIsolatedSpikes(heights, n, vertexCount);

        int seaLevel = level.getSeaLevel();
        int snowLine = seaLevel + LodRenderConstants.SNOW_ABOVE_SEA;

        boolean gpuOk = false;
        if (gpu) {
            String failure = this.compute.dispatchVertexBuild(ctx, slot, heights, colors,
                vertexCount, n, seaLevel, snowLine, quadVerts,
                vanillaRelMinX, vanillaRelMaxX, vanillaRelMinZ, vanillaRelMaxZ,
                voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ);
            if (failure == null) {
                gpuOk = true;
            } else {
                LOGGER.error("[lod] GPU 建网失败，永久回退 CPU 路径：{}", failure);
                this.compute.markComputeFailed();
                slot.ensure(vertexCount, cellCount * 6, false);
            }
        }
        if (!gpuOk) {
            this.filter.smoothHeights(axis, heights, n, vertexCount);
            int backdropCap = seaLevel + 8;
            for (int k = 0; k < heights.length; k++) {
                if (heights[k] != LodRenderConstants.UNKNOWN_HEIGHT) {
                    heights[k] = Math.min(heights[k], backdropCap);
                }
            }
            Arrays.fill(colors, 0x6E7B63);
            this.filter.writeVerticesCpu(axis, heights, colors, n,
                slot.vertexData, seaLevel, snowLine);
        }

        int indexCount = 0;
        int emitted = 0;
        if (!gpuOk) {
            ByteBuffer indices = slot.indexData;
            for (int j = 0; j < n - 1; j++) {
                for (int i = 0; i < n - 1; i++) {
                    int a = j * n + i;
                    int b = a + 1;
                    int d = a + n;
                    int c = d + 1;
                    if (heights[a] == LodRenderConstants.UNKNOWN_HEIGHT
                        || heights[b] == LodRenderConstants.UNKNOWN_HEIGHT
                        || heights[c] == LodRenderConstants.UNKNOWN_HEIGHT
                        || heights[d] == LodRenderConstants.UNKNOWN_HEIGHT) {
                        continue;
                    }
                    LodHeightfieldFilter.putIndex(indices, indexCount, a);
                    LodHeightfieldFilter.putIndex(indices, indexCount + 1, b);
                    LodHeightfieldFilter.putIndex(indices, indexCount + 2, c);
                    LodHeightfieldFilter.putIndex(indices, indexCount + 3, a);
                    LodHeightfieldFilter.putIndex(indices, indexCount + 4, c);
                    LodHeightfieldFilter.putIndex(indices, indexCount + 5, d);
                    indexCount += 6;
                    emitted++;
                }
            }
        }

        slot.indexCount = indexCount;
        this.geometry = slot;
        this.builtKnown = known;
        this.builtTotal = needed;
        this.builtVisibleHoles = visibleHoles;

        long now = System.nanoTime();
        if (this.heightfieldBuilds <= 10 || now - this.lastDiagnosticNanos > 5_000_000_000L) {
            this.lastDiagnosticNanos = now;
            int seamCell = 0;
            for (int k = 1; k + 1 < n; k++) {
                if (axis[k] >= fineStart) {
                    seamCell = axis[k + 1] - axis[k];
                    break;
                }
            }
            int farCell = 0;
            for (int k = n / 2; k + 1 < n; k++) {
                if (axis[k] >= fineStart) {
                    farCell = Math.max(farCell, axis[k + 1] - axis[k]);
                }
            }
            LOGGER.info("[lod] 网格={}x{} 重建={} 接缝格宽={} 远端格宽={} {} 已采样={}/{} 可见洞={} 地形格={} 顶点容量={} 索引={} 缓存区块={} 列版本={} 体素面={} 体素半径={} 磁盘采样[{}] 存储[{}] 耗时={}ms",
                n - 1, n - 1, this.heightfieldBuilds, seamCell, farCell, gpuOk ? "GPU-block" : "CPU",
                known, vertexCount, visibleHoles,
                gpuOk ? quadVerts / 4 : emitted,
                gpuOk ? quadVerts : vertexCount, gpuOk ? quadVerts / 4 * 6 : indexCount,
                LodRegionCache.getInstance().cachedCount(),
                LodRegionCache.getInstance().columnVersion(),
                voxelFaceCount, (int) voxelCoverRadius,
                LodRegionCache.getInstance().sampleStats(),
                LodRegionCache.getInstance().storeStats(),
                (System.nanoTime() - startNanos) / 1_000_000L);
        }
    }
}
