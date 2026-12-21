package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodVoxelVertexEmitter.Emitter;
import java.util.List;

/**
 * {@link LodVoxelMesher} 的特殊层发射器：近处玻璃板薄片与 2D 贪心合并水面层。
 */
final class LodVoxelLayerEmitter {

    private LodVoxelLayerEmitter() {
    }

    /**
     * 4.5) 近处玻璃板：按真实薄片发面。
     *
     * <p>方向和连接关系一致：东西相连→南北向薄片，南北相连→东西向薄片，
     * 四面都连→十字，孤立→南北向。远处（shift>0）仍用整格，省面。
     *
     * @return 新增的未贴图面数
     */
    static int emitGlassPanes(Emitter paneOut, long[] grid, boolean[] pruned,
                              int cells, int topCell, int gridW, int baseX, int baseZ,
                              int minY, int shift, LodRegionCache cache, List<String> idNames) {
        if (shift != 0 || cache == null) {
            return 0;
        }
        boolean hasPane = false;
        for (int i = 0; i < idNames.size(); i++) {
            if (LodVoxelMesher.isGlassPaneName(idNames.get(i))) {
                hasPane = true;
                break;
            }
        }
        if (!hasPane) {
            return 0;
        }
        int untextured = 0;
        for (int cy = 0; cy <= topCell; cy++) {
            for (int cz = 0; cz < cells; cz++) {
                for (int cx = 0; cx < cells; cx++) {
                    if (pruned[(cy * cells + cz) * cells + cx]) {
                        continue;
                    }
                    long key = grid[LodVoxelGridSampler.cellIndex(cx, cy, cz, gridW)];
                    if (key == -1L) {
                        continue;
                    }
                    int nameId = (int) ((key >>> 32) & 0x00FFFFFF);
                    if (nameId == 0) {
                        continue;
                    }
                    String name = idNames.get(nameId - 1);
                    if (!LodVoxelMesher.isGlassPaneName(name)) {
                        continue;
                    }
                    float[][] rects = cache.getSpriteUv(name);
                    int[] tints = cache.getSpriteTint(name);
                    float[] rect = LodVoxelVertexEmitter.pickRect(rects, 2);
                    if (rect == null) {
                        untextured++;
                    }
                    int color = LodVoxelVertexEmitter.faceColor(rect, tints, 2, (int) key);
                    float x0 = baseX + cx;
                    float z0 = baseZ + cz;
                    float y0 = minY + cy;
                    float x1 = x0 + 1.0f;
                    float z1 = z0 + 1.0f;
                    float y1 = y0 + 1.0f;
                    float xc = (x0 + x1) * 0.5f;
                    float zc = (z0 + z1) * 0.5f;
                    boolean west = grid[LodVoxelGridSampler.cellIndex(cx - 1, cy, cz, gridW)] != -1L;
                    boolean east = grid[LodVoxelGridSampler.cellIndex(cx + 1, cy, cz, gridW)] != -1L;
                    boolean north = grid[LodVoxelGridSampler.cellIndex(cx, cy, cz - 1, gridW)] != -1L;
                    boolean south = grid[LodVoxelGridSampler.cellIndex(cx, cy, cz + 1, gridW)] != -1L;
                    boolean xAxis = west || east;
                    boolean zAxis = north || south;
                    if (xAxis) {
                        LodVoxelVertexEmitter.emitFace(paneOut, 2, x0, y0, zc, x1, y1, zc,
                            1.0f, 1.0f, color, LodVoxelMesher.GLASS_ALPHA, rect, null);
                    }
                    if (zAxis) {
                        LodVoxelVertexEmitter.emitFace(paneOut, 4, xc, y0, z0, xc, y1, z1,
                            1.0f, 1.0f, color, LodVoxelMesher.GLASS_ALPHA, rect, null);
                    }
                    if (!xAxis && !zAxis) {
                        LodVoxelVertexEmitter.emitFace(paneOut, 2, x0, y0, zc, x1, y1, zc,
                            1.0f, 1.0f, color, LodVoxelMesher.GLASS_ALPHA, rect, null);
                    }
                }
            }
        }
        return untextured;
    }

    /**
     * 5) 水面单独一层：海床已经作为普通方块进了 grid，这里只发水面顶面。
     * 按 (水面 y, 颜色) 做 2D 贪心合并。
     *
     * @return 新增的未贴图面数
     */
    static int emitWaterLayer(Emitter waterOut, int[] waterTopY, int[] waterRgb,
                              int cells, int size, int baseX, int baseZ, LodRegionCache cache) {
        String waterName = "minecraft:water";
        float[][] waterRects = cache == null ? null : cache.getSpriteUv(waterName);
        int[] waterTints = cache == null ? null : cache.getSpriteTint(waterName);
        float[] waterRect = LodVoxelVertexEmitter.pickRect(waterRects, 1);
        int waterColor = LodVoxelVertexEmitter.faceColor(waterRect, waterTints, 1, 0x3F76E4);
        boolean[] waterUsed = new boolean[cells * cells];
        int untextured = 0;
        for (int cz = 0; cz < cells; cz++) {
            for (int cx = 0; cx < cells; cx++) {
                int start = cz * cells + cx;
                if (waterUsed[start]) {
                    continue;
                }
                int waterY = waterTopY[start];
                if (waterY == Integer.MIN_VALUE) {
                    continue;
                }
                int rgb = waterRgb[start];
                int w = 1;
                while (cx + w < cells) {
                    int i = start + w;
                    if (waterUsed[i] || waterTopY[i] != waterY || waterRgb[i] != rgb) {
                        break;
                    }
                    w++;
                }
                int h = 1;
                scan:
                while (cz + h < cells) {
                    for (int k = 0; k < w; k++) {
                        int i = (cz + h) * cells + cx + k;
                        if (waterUsed[i] || waterTopY[i] != waterY || waterRgb[i] != rgb) {
                            break scan;
                        }
                    }
                    h++;
                }
                for (int j = 0; j < h; j++) {
                    for (int k = 0; k < w; k++) {
                        waterUsed[(cz + j) * cells + cx + k] = true;
                    }
                }
                float x0 = baseX + cx * (float) size;
                float z0 = baseZ + cz * (float) size;
                float x1 = x0 + w * (float) size;
                float z1 = z0 + h * (float) size;
                float y = waterY + 1.0f;
                if (waterRect == null) {
                    untextured++;
                }
                LodVoxelVertexEmitter.emitFace(waterOut, 1, x0, y, z0, x1, y, z1,
                    w, h, waterColor, 0, waterRect, null);
            }
        }
        return untextured;
    }
}
