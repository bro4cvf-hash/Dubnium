package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodVoxelMesher.Mesh;
import com.xgdt.dx12.lod.LodVoxelMesher.VoxelSource;
import com.xgdt.dx12.lod.LodVoxelVertexEmitter.Emitter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link LodVoxelMesher} 的主构建管线：切片掩码、贪心矩形合并与层组装。
 */
final class LodVoxelMeshBuilder {

    /** 被上方遮挡（桥下/屋檐下/洞里）的面，顶点色按这个比例压暗。 */
    private static final int SKY_SHADOW_PERCENT = 45;
    /** mask key 的「背光」标记位（nameId 只占 24 位，55 位空闲）。 */
    private static final long SHADOW_BIT = 1L << 55;

    private LodVoxelMeshBuilder() {
    }

    static Mesh build(VoxelSource chunk, int regionWidth, int baseChunkX, int baseChunkZ,
                      int centerX, int centerZ, int shift, LodRegionCache cache,
                      boolean prune, boolean forceBoundary) {
        int size = 1 << shift;
        int cells = regionWidth >> shift;
        int cellsY = chunk.height() >> shift;
        int baseX = (baseChunkX << 4) - centerX;
        int baseZ = (baseChunkZ << 4) - centerZ;
        int minY = chunk.minY();
        int topCell = Math.min(cellsY - 1, (chunk.topY() - minY) >> shift);

        int[] cellTops = new int[cells * cells];
        int[] waterTopY = new int[cells * cells];
        int[] waterRgb = new int[cells * cells];
        int waterFloorY = cache == null ? minY : cache.waterSurfaceFloorY();
        LodVoxelGridSampler.scanColumns(chunk, cells, size, minY, shift, waterFloorY,
            cellTops, waterTopY, waterRgb);

        int gridW = cells + 2;
        long[] grid = new long[gridW * gridW * cellsY];
        boolean[] transparent = new boolean[grid.length];
        Map<String, Integer> nameIds = new HashMap<>();
        List<String> idNames = new ArrayList<>();
        LodVoxelGridSampler.populateGrid(chunk, cells, topCell, size, minY, gridW,
            grid, transparent, nameIds, idNames);

        boolean[] pruned = LodVoxelGridSampler.pruneUnderground(
            grid, cellTops, cells, cellsY, topCell, gridW, prune);

        Emitter opaqueOut = new Emitter();
        Emitter waterOut = new Emitter();
        Emitter glassOut = new Emitter();
        Emitter paneOut = new Emitter();
        int untexturedFaces = 0;
        long[] mask = new long[cells * cellsY];

        for (int dir = 0; dir < 6; dir++) {
            int slices = dir <= 1 ? cellsY : cells;
            int w = cells;
            int h = dir <= 1 ? cells : cellsY;
            for (int s = 0; s < slices; s++) {
                Arrays.fill(mask, 0, w * h, -1L);
                untexturedFaces += fillSliceMask(dir, s, w, h, cells, cellsY, size, gridW,
                    baseX, baseZ, minY, forceBoundary, grid, transparent, pruned, cellTops,
                    mask, opaqueOut, cache, idNames);
                untexturedFaces += emitGreedySlice(dir, s, w, h, cellsY, size, gridW,
                    baseX, baseZ, minY, shift, grid, mask, opaqueOut, glassOut, paneOut,
                    cache, idNames);
            }
        }

        untexturedFaces += LodVoxelLayerEmitter.emitGlassPanes(paneOut, grid, pruned, cells,
            topCell, gridW, baseX, baseZ, minY, shift, cache, idNames);
        untexturedFaces += LodVoxelLayerEmitter.emitWaterLayer(waterOut, waterTopY, waterRgb,
            cells, size, baseX, baseZ, cache);
        return LodVoxelVertexEmitter.packMesh(opaqueOut, waterOut, glassOut, paneOut, untexturedFaces);
    }

    private static int fillSliceMask(int dir, int s, int w, int h, int cells, int cellsY,
                                     int size, int gridW, int baseX, int baseZ, int minY,
                                     boolean forceBoundary, long[] grid, boolean[] transparent,
                                     boolean[] pruned, int[] cellTops, long[] mask,
                                     Emitter opaqueOut, LodRegionCache cache, List<String> idNames) {
        int untextured = 0;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int cx = dir <= 3 ? i : s;
                int cy = dir <= 1 ? s : j;
                int cz = dir <= 1 ? j : (dir <= 3 ? s : i);
                int localIdx = (cy * cells + cz) * cells + cx;
                int gridIdx = LodVoxelGridSampler.cellIndex(cx, cy, cz, gridW);
                long key = grid[gridIdx];
                if (key == -1L || pruned[localIdx]) {
                    continue;
                }
                int nx = cx + (dir == 4 ? -1 : (dir == 5 ? 1 : 0));
                int ny = cy + (dir == 0 ? -1 : (dir == 1 ? 1 : 0));
                int nz = cz + (dir == 2 ? -1 : (dir == 3 ? 1 : 0));
                if (size == 1 && (key >>> 56) != 0L) {
                    untextured += emitNonCubeCell(dir, cx, cy, cz, nx, ny, nz, key, size, cells,
                        cellsY, gridW, baseX, baseZ, minY, forceBoundary, grid, transparent,
                        cellTops, opaqueOut, cache, idNames);
                    continue;
                }
                boolean transparentCell = transparent[gridIdx];
                boolean boundarySide = forceBoundary && dir >= 2 && !transparentCell && (
                    (nx < 0 && cx == 0) || (nx >= cells && cx == cells - 1)
                    || (nz < 0 && cz == 0) || (nz >= cells && cz == cells - 1));
                if (LodVoxelGridSampler.cullFace(grid, transparent, gridIdx, nx, ny, nz,
                    gridW, cellsY, boundarySide)) {
                    continue;
                }
                long maskValue = key;
                if (size == 1 && (dir == 0
                    || LodVoxelGridSampler.skyShadowed(cellTops, cells, nx, ny, nz))) {
                    maskValue |= SHADOW_BIT;
                }
                mask[j * w + i] = maskValue;
            }
        }
        return untextured;
    }

    private static int emitNonCubeCell(int dir, int cx, int cy, int cz, int nx, int ny, int nz,
                                       long key, int size, int cells, int cellsY, int gridW,
                                       int baseX, int baseZ, int minY, boolean forceBoundary,
                                       long[] grid, boolean[] transparent, int[] cellTops,
                                       Emitter opaqueOut, LodRegionCache cache,
                                       List<String> idNames) {
        int untextured = 0;
        byte shape = (byte) (key >>> 56);
        int shapeRgb = (int) key;
        int shapeNameId = (int) ((key >>> 32) & 0x00FFFFFF);
        String shapeName = shapeNameId == 0 ? null : idNames.get(shapeNameId - 1);
        float[][] shapeRects = cache == null ? null : cache.getSpriteUv(shapeName);
        float[] shapeRect = LodVoxelVertexEmitter.pickRect(shapeRects, dir);
        int[] shapeTints = cache == null ? null : cache.getSpriteTint(shapeName);
        int shapeColor = LodVoxelVertexEmitter.faceColor(shapeRect, shapeTints, dir, shapeRgb);
        if (shapeRect == null) {
            untextured = 1;
        }
        if (dir == 0 || LodVoxelGridSampler.skyShadowed(cellTops, cells, nx, ny, nz)) {
            shapeColor = LodVoxelVertexEmitter.darkenColor(shapeColor, SKY_SHADOW_PERCENT);
        }
        boolean solidNeighbor = LodVoxelGridSampler.solidNeighbor(
            grid, transparent, nx, ny, nz, gridW, cellsY);
        int boundaryShape = forceBoundary && dir >= 2 && (
            (nx < 0 && cx == 0) || (nx >= cells && cx == cells - 1)
            || (nz < 0 && cz == 0) || (nz >= cells && cz == cells - 1)) ? 1 : 0;
        int conn = 0;
        if (LodVoxelMesher.isConnectedShape(shape)) {
            if (LodVoxelGridSampler.solidNeighbor(grid, transparent, cx, cy, cz - 1, gridW, cellsY)) {
                conn |= LodVoxelMesher.CONN_NORTH;
            }
            if (LodVoxelGridSampler.solidNeighbor(grid, transparent, cx, cy, cz + 1, gridW, cellsY)) {
                conn |= LodVoxelMesher.CONN_SOUTH;
            }
            if (LodVoxelGridSampler.solidNeighbor(grid, transparent, cx - 1, cy, cz, gridW, cellsY)) {
                conn |= LodVoxelMesher.CONN_WEST;
            }
            if (LodVoxelGridSampler.solidNeighbor(grid, transparent, cx + 1, cy, cz, gridW, cellsY)) {
                conn |= LodVoxelMesher.CONN_EAST;
            }
        }
        LodVoxelShapeEmitter.emitShape(opaqueOut, dir, shape, conn,
            baseX + cx * (float) size, minY + cy * (float) size,
            baseZ + cz * (float) size, shapeColor, 255,
            shapeRect, solidNeighbor && boundaryShape == 0);
        return untextured;
    }

    private static int emitGreedySlice(int dir, int s, int w, int h, int cellsY, int size,
                                       int gridW, int baseX, int baseZ, int minY, int shift,
                                       long[] grid, long[] mask, Emitter opaqueOut,
                                       Emitter glassOut, Emitter paneOut,
                                       LodRegionCache cache, List<String> idNames) {
        int untextured = 0;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                long key = mask[j * w + i];
                if (key == -1L) {
                    continue;
                }
                int width = 1;
                while (i + width < w && mask[j * w + i + width] == key) {
                    width++;
                }
                int height = 1;
                scan:
                while (j + height < h) {
                    int row = (j + height) * w;
                    for (int k = 0; k < width; k++) {
                        if (mask[row + i + k] != key) {
                            break scan;
                        }
                    }
                    height++;
                }
                for (int jj = 0; jj < height; jj++) {
                    int row = (j + jj) * w;
                    for (int k = 0; k < width; k++) {
                        mask[row + i + k] = -1L;
                    }
                }
                int cx = dir <= 3 ? i : s;
                int cy = dir <= 1 ? s : j;
                int cz = dir <= 1 ? j : (dir <= 3 ? s : i);
                long cellKey = grid[LodVoxelGridSampler.cellIndex(cx, cy, cz, gridW)];
                int rgb = (int) cellKey;
                int nameId = (int) ((cellKey >>> 32) & 0x00FFFFFF);
                String name = nameId == 0 ? null : idNames.get(nameId - 1);
                if (shift == 0 && LodVoxelMesher.isGlassPaneName(name)) {
                    continue;
                }
                float[][] rects = cache == null ? null : cache.getSpriteUv(name);
                int[] tints = cache == null ? null : cache.getSpriteTint(name);
                float[] rect = LodVoxelVertexEmitter.pickRect(rects, dir);
                if (rect == null) {
                    untextured++;
                }
                boolean shadowed = (key & SHADOW_BIT) != 0L;
                boolean emissive = LodVoxelMesher.isEmissiveBlock(name);
                int color = LodVoxelVertexEmitter.faceColor(rect, tints, dir, rgb);
                if (shadowed && !emissive) {
                    color = LodVoxelVertexEmitter.darkenColor(color, SKY_SHADOW_PERCENT);
                }
                boolean glass = LodVoxelMesher.isGlassName(name);
                boolean water = LodRegionCache.isWater(rgb);
                int alpha = emissive ? LodVoxelMesher.EMISSIVE_ALPHA
                    : glass ? LodVoxelMesher.GLASS_ALPHA : water ? 0 : 255;
                Emitter out = LodVoxelMesher.isGlassPaneName(name) ? paneOut
                    : glass ? glassOut : opaqueOut;
                float spanU = width * (float) size;
                float spanV = height * (float) size;
                float[] ao = LodVoxelGridSampler.faceAo(grid, gridW, cellsY, dir,
                    cx, cy, cz, width, height);
                emitQuadForDir(out, dir, s, i, j, size, baseX, baseZ, minY,
                    spanU, spanV, width, height, color, alpha, rect, ao);
            }
        }
        return untextured;
    }

    private static void emitQuadForDir(Emitter out, int dir, int s, int i, int j, int size,
                                       int baseX, int baseZ, int minY, float spanU, float spanV,
                                       float u, float v, int color, int alpha, float[] rect,
                                       float[] ao) {
        switch (dir) {
            case 0 -> {
                float x0 = baseX + i * (float) size;
                float z0 = baseZ + j * (float) size;
                float y = minY + s * (float) size;
                LodVoxelVertexEmitter.emitFace(out, dir, x0, y, z0, x0 + spanU, y, z0 + spanV,
                    u, v, color, alpha, rect, ao);
            }
            case 1 -> {
                float x0 = baseX + i * (float) size;
                float z0 = baseZ + j * (float) size;
                float y = minY + (s + 1) * (float) size;
                LodVoxelVertexEmitter.emitFace(out, dir, x0, y, z0, x0 + spanU, y, z0 + spanV,
                    u, v, color, alpha, rect, ao);
            }
            case 2 -> {
                float x0 = baseX + i * (float) size;
                float y0 = minY + j * (float) size;
                float z = baseZ + s * (float) size;
                LodVoxelVertexEmitter.emitFace(out, dir, x0, y0, z, x0 + spanU, y0 + spanV, z,
                    u, v, color, alpha, rect, ao);
            }
            case 3 -> {
                float x0 = baseX + i * (float) size;
                float y0 = minY + j * (float) size;
                float z = baseZ + (s + 1) * (float) size;
                LodVoxelVertexEmitter.emitFace(out, dir, x0, y0, z, x0 + spanU, y0 + spanV, z,
                    u, v, color, alpha, rect, ao);
            }
            case 4 -> {
                float z0 = baseZ + i * (float) size;
                float y0 = minY + j * (float) size;
                float x = baseX + s * (float) size;
                LodVoxelVertexEmitter.emitFace(out, dir, x, y0, z0, x, y0 + spanV, z0 + spanU,
                    u, v, color, alpha, rect, ao);
            }
            default -> {
                float z0 = baseZ + i * (float) size;
                float y0 = minY + j * (float) size;
                float x = baseX + (s + 1) * (float) size;
                LodVoxelVertexEmitter.emitFace(out, dir, x, y0, z0, x, y0 + spanV, z0 + spanU,
                    u, v, color, alpha, rect, ao);
            }
        }
    }
}
