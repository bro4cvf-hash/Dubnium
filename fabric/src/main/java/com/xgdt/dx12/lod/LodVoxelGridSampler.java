package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodVoxelMesher.VoxelSource;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * {@link LodVoxelMesher} 的列高度/水面扫描、代表方块采样、地下剪枝与 AO 辅助类。
 */
final class LodVoxelGridSampler {

    /**
     * 地下剪枝的深度余量（格）。一格低于四邻列最高实心格超过这么多，就认为它被
     * 地表包住、永远看不见。
     */
    private static final int PRUNE_DEPTH = 16;

    private LodVoxelGridSampler() {
    }

    /** 扫描每列最高实心格与水面顶面高度/颜色。 */
    static void scanColumns(VoxelSource chunk, int cells, int size, int minY, int shift,
                            int waterFloorY, int[] cellTops, int[] waterTopY, int[] waterRgb) {
        Arrays.fill(cellTops, Integer.MIN_VALUE);
        Arrays.fill(waterTopY, Integer.MIN_VALUE);
        // 水下方块要往下扫：找到第一块“非水实心”（地表/海床）后再往下看一小段。
        final int waterScanDepth = 16;
        // 悬空结构（看台/立交/桥）可能离水面几十格。往下找水最多看这么多格。
        final int maxOverhangScan = 96;
        for (int cz = 0; cz < cells; cz++) {
            for (int cx = 0; cx < cells; cx++) {
                int best = Integer.MIN_VALUE;
                int topWaterY = Integer.MIN_VALUE;
                int topWaterRgb = -1;
                for (int sz = 0; sz < size; sz++) {
                    for (int sx = 0; sx < size; sx++) {
                        int x = cx * size + sx;
                        int z = cz * size + sz;
                        boolean haveSolid = false;
                        int solidY = Integer.MIN_VALUE;
                        boolean haveWater = false;
                        // 从 topY 往上（更低的 y）扫：prevAir 表示刚扫过的上方格是否空气。
                        boolean prevAir = true;
                        for (int y = chunk.topY(); y >= minY; y--) {
                            int rgb = chunk.color(x, y, z);
                            boolean air = rgb == -1;
                            if (air) {
                                // 空气：继续找下方的水和第一块实心。
                            } else if (LodRegionCache.isWater(rgb)) {
                                // 只有正上方是空气的水才是「水面」；水下的水格不算。
                                if (!haveWater && prevAir && y >= waterFloorY) {
                                    haveWater = true;
                                    if (y > topWaterY) {
                                        topWaterY = y;
                                        topWaterRgb = rgb;
                                    }
                                    if (haveSolid) {
                                        break;
                                    }
                                }
                            } else if (!haveSolid) {
                                haveSolid = true;
                                solidY = y;
                                best = Math.max(best, (y - minY) >> shift);
                            }
                            prevAir = air;
                            if (haveSolid) {
                                if (haveWater) {
                                    if (y < solidY - waterScanDepth) {
                                        break;
                                    }
                                } else if (y <= waterFloorY || y < solidY - maxOverhangScan) {
                                    break;
                                }
                            }
                        }
                    }
                }
                int idx = cz * cells + cx;
                cellTops[idx] = best;
                waterTopY[idx] = topWaterY;
                waterRgb[idx] = topWaterRgb;
            }
        }
    }

    /** 采样内部格与四圈边界格，填入 {@code grid} 与 {@code transparent}。 */
    static void populateGrid(VoxelSource chunk, int cells, int topCell, int size, int minY,
                             int gridW, long[] grid, boolean[] transparent,
                             Map<String, Integer> nameIds, List<String> idNames) {
        Arrays.fill(grid, -1L);
        boolean[] transparentScratch = new boolean[1];
        for (int cy = 0; cy <= topCell; cy++) {
            for (int cz = 0; cz < cells; cz++) {
                for (int cx = 0; cx < cells; cx++) {
                    long key = sampleCell(chunk, cx, cy, cz, size, minY,
                        false, nameIds, idNames, transparentScratch);
                    if (key == -1L) {
                        continue;
                    }
                    int idx = cellIndex(cx, cy, cz, gridW);
                    grid[idx] = key;
                    transparent[idx] = transparentScratch[0];
                }
            }
            // 四圈边界格；四个角格不会被任何面邻居查询用到，不填。
            for (int cz = 0; cz < cells; cz++) {
                fillBorderCell(grid, transparent, chunk, -1, cy, cz, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
                fillBorderCell(grid, transparent, chunk, cells, cy, cz, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
            }
            for (int cx = 0; cx < cells; cx++) {
                fillBorderCell(grid, transparent, chunk, cx, cy, -1, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
                fillBorderCell(grid, transparent, chunk, cx, cy, cells, size, minY, gridW,
                    nameIds, idNames, transparentScratch);
            }
        }
    }

    /** 标记被四邻列地表包住的地下格。 */
    static boolean[] pruneUnderground(long[] grid, int[] cellTops, int cells, int cellsY,
                                      int topCell, int gridW, boolean prune) {
        boolean[] pruned = new boolean[cells * cellsY * cells];
        if (!prune) {
            return pruned;
        }
        for (int cy = 0; cy <= topCell; cy++) {
            for (int cz = 0; cz < cells; cz++) {
                for (int cx = 0; cx < cells; cx++) {
                    int idx = (cy * cells + cz) * cells + cx;
                    if (grid[cellIndex(cx, cy, cz, gridW)] == -1L) {
                        continue;
                    }
                    // 本列自己的地表层永远不能剪。
                    int ownTop = cellTops[cz * cells + cx];
                    if (ownTop == Integer.MIN_VALUE || cy >= ownTop) {
                        continue;
                    }
                    int minTop = Integer.MAX_VALUE;
                    if (cx > 0) {
                        int t = cellTops[cz * cells + cx - 1];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    if (cx + 1 < cells) {
                        int t = cellTops[cz * cells + cx + 1];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    if (cz > 0) {
                        int t = cellTops[(cz - 1) * cells + cx];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    if (cz + 1 < cells) {
                        int t = cellTops[(cz + 1) * cells + cx];
                        if (t != Integer.MIN_VALUE) {
                            minTop = Math.min(minTop, t);
                        }
                    }
                    // 只有「正上方也是实心格」的格子才真的埋在地下，才能剪。
                    if (cy + 1 >= cellsY
                        || grid[cellIndex(cx, cy + 1, cz, gridW)] == -1L) {
                        continue;
                    }
                    if (minTop != Integer.MAX_VALUE && cy < minTop - PRUNE_DEPTH) {
                        pruned[idx] = true;
                    }
                }
            }
        }
        return pruned;
    }

    /** 邻居格是否是「任何实心方块」（不区分整格/形状），供形状方块剔除边界面。 */
    static boolean solidNeighbor(long[] grid, boolean[] transparent,
                                 int x, int y, int z, int gridW, int cellsY) {
        if (y < 0 || y >= cellsY) {
            return false;
        }
        int idx = cellIndex(x, y, z, gridW);
        return grid[idx] != -1L && !transparent[idx];
    }

    /** 面朝向的那一格是否处于「天空被挡住」的状态。 */
    static boolean skyShadowed(int[] cellTops, int cells, int nx, int ny, int nz) {
        if (nx < 0 || nx >= cells || nz < 0 || nz >= cells) {
            return false;
        }
        return ny < cellTops[nz * cells + nx];
    }

    static boolean cullFace(long[] grid, boolean[] transparent, int curIdx,
                            int x, int y, int z, int gridW, int cellsY,
                            boolean boundarySide) {
        if (y < 0 || y >= cellsY) {
            return false;
        }
        if (boundarySide) {
            return false;
        }
        int nIdx = cellIndex(x, y, z, gridW);
        long neighborKey = grid[nIdx];
        if (neighborKey == -1L) {
            return false;
        }
        // 邻居是非整格形状：不能当成整格把面剔掉。
        if ((neighborKey >>> 56) != 0L) {
            return false;
        }
        // 邻居是透明、当前是不透明：必须保留这面墙。
        if (transparent[nIdx] && !transparent[curIdx]) {
            return false;
        }
        return true;
    }

    /** 边界格网格下标；cx/cz 从 -1 开始，内部整体偏移 1。 */
    static int cellIndex(int cx, int cy, int cz, int gridW) {
        return (cy * gridW + (cz + 1)) * gridW + (cx + 1);
    }

    /** 采样一个 LOD 格的「代表方块」：这一团 {@code size³} 里最上面的实心方块。 */
    static long sampleCell(VoxelSource source, int cx, int cy, int cz, int size,
                           int minY, boolean border, Map<String, Integer> nameIds,
                           List<String> idNames, boolean[] transparentOut) {
        int x0 = cx * size;
        int z0 = cz * size;
        int y0 = minY + cy * size;
        boolean unknown = false;
        for (int y = y0 + size - 1; y >= y0; y--) {
            for (int z = z0; z < z0 + size; z++) {
                for (int x = x0; x < x0 + size; x++) {
                    int rgb = border ? source.borderColor(x, y, z) : source.color(x, y, z);
                    if (rgb == LodVoxelMesher.UNKNOWN_COLOR) {
                        unknown = true;
                        continue;
                    }
                    if (rgb < 0) {
                        continue;
                    }
                    // 水不参与“每列代表方块”：水单独成一层水面。
                    if (LodRegionCache.isWater(rgb)) {
                        continue;
                    }
                    String name = border
                        ? source.borderName(x, y, z) : source.blockName(x, y, z);
                    int nameId = 0;
                    if (name != null) {
                        Integer id = nameIds.get(name);
                        if (id == null) {
                            id = idNames.size() + 1;
                            nameIds.put(name, id);
                            idNames.add(name);
                        }
                        nameId = id;
                    }
                    transparentOut[0] = LodVoxelMesher.isGlassName(name) || LodRegionCache.isWater(rgb);
                    long shapeBits = 0L;
                    if (size == 1) {
                        byte shape = border ? LodVoxelMesher.SHAPE_CUBE : source.shape(x, y, z);
                        shapeBits = (long) (shape & 0xFF) << 56;
                    }
                    return shapeBits | ((long) nameId << 32) | (rgb & 0xFFFFFFFFL);
                }
            }
        }
        if (unknown) {
            transparentOut[0] = false;
            return -1L;
        }
        return -1L;
    }

    /** 填一个边界格（x/z 越界，由 {@link VoxelSource#borderColor} 解析邻居）。 */
    static void fillBorderCell(long[] grid, boolean[] transparent, VoxelSource source,
                               int cx, int cy, int cz, int size, int minY, int gridW,
                               Map<String, Integer> nameIds, List<String> idNames,
                               boolean[] transparentScratch) {
        long key = sampleCell(source, cx, cy, cz, size, minY,
            true, nameIds, idNames, transparentScratch);
        if (key == -1L) {
            return;
        }
        int idx = cellIndex(cx, cy, cz, gridW);
        grid[idx] = key;
        transparent[idx] = transparentScratch[0];
    }

    /** 四角环境光遮蔽（AO）。 */
    static float[] faceAo(long[] grid, int gridW, int cellsY, int dir,
                          int cx, int cy, int cz, int width, int height) {
        float[] out = new float[4];
        int uMin = dir >= 4 ? cz : cx;
        int vMin = dir <= 1 ? cz : cy;
        int uMax = uMin + width - 1;
        int vMax = vMin + height - 1;
        for (int k = 0; k < 4; k++) {
            boolean maxU = (k == 1 || k == 2);
            boolean maxV = (k >= 2);
            int bu = maxU ? uMax : uMin;
            int bv = maxV ? vMax : vMin;
            int du = maxU ? 1 : -1;
            int dv = maxV ? 1 : -1;
            boolean s1 = aoSolid(grid, gridW, cellsY, dir, cx, cy, cz, bu + du, bv);
            boolean s2 = aoSolid(grid, gridW, cellsY, dir, cx, cy, cz, bu, bv + dv);
            boolean co = aoSolid(grid, gridW, cellsY, dir, cx, cy, cz, bu + du, bv + dv);
            int level = (s1 && s2) ? 0 : 3 - (s1 ? 1 : 0) - (s2 ? 1 : 0) - (co ? 1 : 0);
            out[k] = 0.55f + level * 0.15f;
        }
        return out;
    }

    private static boolean aoSolid(long[] grid, int gridW, int cellsY, int dir,
                                   int cx, int cy, int cz, int u, int v) {
        int x;
        int y;
        int z;
        switch (dir) {
            case 0 -> { x = u; y = cy - 1; z = v; }
            case 1 -> { x = u; y = cy + 1; z = v; }
            case 2 -> { x = u; y = v; z = cz - 1; }
            case 3 -> { x = u; y = v; z = cz + 1; }
            case 4 -> { x = cx - 1; y = v; z = u; }
            default -> { x = cx + 1; y = v; z = u; }
        }
        if (y < 0 || y >= cellsY || x < -1 || x > gridW - 2 || z < -1 || z > gridW - 2) {
            return false;
        }
        return grid[cellIndex(x, y, z, gridW)] != -1L;
    }
}
