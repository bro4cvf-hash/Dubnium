package com.xgdt.dx12.lod;

import com.xgdt.dx12.lod.LodVoxelVertexEmitter.Emitter;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link LodVoxelMesher} 的非整格方块形状几何发射器（半砖、楼梯、栅栏、墙、门、活板门、栅栏门）。
 */
final class LodVoxelShapeEmitter {

    private LodVoxelShapeEmitter() {
    }

    /**
     * 一个形状方块由哪些盒体组成（格内 0..1 坐标）：{@code x0,y0,z0,x1,y1,z1}。
     *
     * <p>目前支持半砖和楼梯。楼梯是「整层 + 背面半层」两个盒体，双盒体的接触面
     * 在发面时会被裁掉，不会出现同一平面两个三角形打架。
     */
    static float[][] shapeBoxes(byte shape, int conn) {
        if (shape == LodVoxelMesher.SHAPE_SLAB_BOTTOM) {
            return new float[][]{{0f, 0f, 0f, 1f, 0.5f, 1f}};
        }
        if (shape == LodVoxelMesher.SHAPE_SLAB_TOP) {
            return new float[][]{{0f, 0.5f, 0f, 1f, 1f, 1f}};
        }
        if (shape == LodVoxelMesher.SHAPE_FENCE) {
            // 立柱 4/16 见方、通高；四个方向各两根横杆（y 6/16~9/16 / 12/16~15/16）。
            float[] post = {0.375f, 0f, 0.375f, 0.625f, 1f, 0.625f};
            List<float[]> boxes = new ArrayList<>(9);
            boxes.add(post);
            addFenceRails(boxes, conn, 0.375f, 0.5625f);
            addFenceRails(boxes, conn, 0.75f, 0.9375f);
            return boxes.toArray(new float[0][]);
        }
        if (shape >= LodVoxelMesher.SHAPE_DOOR && shape < LodVoxelMesher.SHAPE_TRAPDOOR) {
            // 门：3/16 厚的一整片，贴在 facing 那一侧的格边上；打开时转 90°。
            int idx = shape - LodVoxelMesher.SHAPE_DOOR;
            int facing = idx >> 1;
            boolean open = (idx & 1) != 0;
            float t = 0.1875f;
            if (!open) {
                return new float[][]{switch (facing) {
                    case 0 -> new float[]{0f, 0f, 0f, 1f, 1f, t};
                    case 1 -> new float[]{0f, 0f, 1f - t, 1f, 1f, 1f};
                    case 2 -> new float[]{0f, 0f, 0f, t, 1f, 1f};
                    default -> new float[]{1f - t, 0f, 0f, 1f, 1f, 1f};
                }};
            }
            return new float[][]{switch (facing) {
                case 0 -> new float[]{0f, 0f, 0f, t, 1f, 1f};
                case 1 -> new float[]{1f - t, 0f, 0f, 1f, 1f, 1f};
                case 2 -> new float[]{0f, 0f, 0f, 1f, 1f, t};
                default -> new float[]{0f, 0f, 1f - t, 1f, 1f, 1f};
            }};
        }
        if (shape >= LodVoxelMesher.SHAPE_TRAPDOOR && shape < LodVoxelMesher.SHAPE_GATE) {
            // 活板门：关着是 3/16 厚的水平板（贴上半格或下半格），打开是竖直板。
            int idx = shape - LodVoxelMesher.SHAPE_TRAPDOOR;
            float t = 0.1875f;
            if (idx == 0) {
                return new float[][]{{0f, 0f, 0f, 1f, t, 1f}};
            }
            if (idx == 1) {
                return new float[][]{{0f, 1f - t, 0f, 1f, 1f, 1f}};
            }
            return new float[][]{switch (idx - 2) {
                case 0 -> new float[]{0f, 0f, 0f, 1f, 1f, t};
                case 1 -> new float[]{0f, 0f, 1f - t, 1f, 1f, 1f};
                case 2 -> new float[]{0f, 0f, 0f, t, 1f, 1f};
                default -> new float[]{1f - t, 0f, 0f, 1f, 1f, 1f};
            }};
        }
        if (shape >= LodVoxelMesher.SHAPE_GATE) {
            // 栅栏门：两端立柱 + 两根横杆，1.4 格高（原版栅栏门比一格高）。
            int idx = shape - LodVoxelMesher.SHAPE_GATE;
            int facing = idx >> 1;
            boolean open = (idx & 1) != 0;
            boolean alongX = !open ? facing <= 1 : facing >= 2;
            List<float[]> boxes = new ArrayList<>(6);
            if (alongX) {
                boxes.add(new float[]{0f, 0f, 0.375f, 0.125f, 1.4f, 0.625f});
                boxes.add(new float[]{0.875f, 0f, 0.375f, 1f, 1.4f, 0.625f});
                boxes.add(new float[]{0.125f, 0.375f, 0.375f, 0.875f, 0.5625f, 0.625f});
                boxes.add(new float[]{0.125f, 0.75f, 0.375f, 0.875f, 0.9375f, 0.625f});
            } else {
                boxes.add(new float[]{0.375f, 0f, 0f, 0.625f, 1.4f, 0.125f});
                boxes.add(new float[]{0.375f, 0f, 0.875f, 0.625f, 1.4f, 1f});
                boxes.add(new float[]{0.375f, 0.375f, 0.125f, 0.625f, 0.5625f, 0.875f});
                boxes.add(new float[]{0.375f, 0.75f, 0.125f, 0.625f, 0.9375f, 0.875f});
            }
            return boxes.toArray(new float[0][]);
        }
        if (shape == LodVoxelMesher.SHAPE_WALL) {
            // 立柱 8/16 见方、通高；四个方向各一条 12/16 高的矮墙臂。
            float[] post = {0.25f, 0f, 0.25f, 0.75f, 1f, 0.75f};
            List<float[]> boxes = new ArrayList<>(5);
            boxes.add(post);
            if ((conn & LodVoxelMesher.CONN_NORTH) != 0) {
                boxes.add(new float[]{0.25f, 0f, 0f, 0.75f, 0.75f, 0.25f});
            }
            if ((conn & LodVoxelMesher.CONN_SOUTH) != 0) {
                boxes.add(new float[]{0.25f, 0f, 0.75f, 0.75f, 0.75f, 1f});
            }
            if ((conn & LodVoxelMesher.CONN_WEST) != 0) {
                boxes.add(new float[]{0f, 0f, 0.25f, 0.25f, 0.75f, 0.75f});
            }
            if ((conn & LodVoxelMesher.CONN_EAST) != 0) {
                boxes.add(new float[]{0.75f, 0f, 0.25f, 1f, 0.75f, 0.75f});
            }
            return boxes.toArray(new float[0][]);
        }
        int idx = shape - LodVoxelMesher.SHAPE_STAIRS;
        int facing = idx >> 1;
        boolean top = (idx & 1) != 0;
        float ya0 = top ? 0.5f : 0f;
        float ya1 = top ? 1f : 0.5f;
        float yb0 = top ? 0f : 0.5f;
        float yb1 = top ? 0.5f : 1f;
        float[] a = {0f, ya0, 0f, 1f, ya1, 1f};
        float[] b = switch (facing) {
            case 0 -> new float[]{0f, yb0, 0.5f, 1f, yb1, 1f};   // 朝北：高的一侧在 +z
            case 1 -> new float[]{0f, yb0, 0f, 1f, yb1, 0.5f};   // 朝南：高的一侧在 -z
            case 2 -> new float[]{0.5f, yb0, 0f, 1f, yb1, 1f};   // 朝西：高的一侧在 +x
            default -> new float[]{0f, yb0, 0f, 0.5f, yb1, 1f};  // 朝东：高的一侧在 -x
        };
        return new float[][]{a, b};
    }

    /**
     * 发一个形状方块在某个方向上的所有面。
     *
     * <p>逐盒体求出该方向的矩形，再减去与本形状其它盒体共面的部分（楼梯两段的
     * 接触面）。{@code hideBoundary} 为真且该面落在格子边界上时整面跳过（被完整
     * 实心邻居挡住）。
     */
    static void emitShape(Emitter e, int dir, byte shape, int conn,
                          float ox, float oy, float oz, int color, int alpha,
                          float[] rect, boolean hideBoundary) {
        float[][] boxes = shapeBoxes(shape, conn);
        for (int bi = 0; bi < boxes.length; bi++) {
            float[] b = boxes[bi];
            float plane;
            float u0;
            float u1;
            float v0;
            float v1;
            boolean boundary;
            switch (dir) {
                case 0 -> {
                    plane = b[1]; boundary = b[1] <= 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[2]; v1 = b[5];
                }
                case 1 -> {
                    plane = b[4]; boundary = b[4] >= 1f - 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[2]; v1 = b[5];
                }
                case 2 -> {
                    plane = b[2]; boundary = b[2] <= 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[1]; v1 = b[4];
                }
                case 3 -> {
                    plane = b[5]; boundary = b[5] >= 1f - 1e-4f;
                    u0 = b[0]; u1 = b[3]; v0 = b[1]; v1 = b[4];
                }
                case 4 -> {
                    plane = b[0]; boundary = b[0] <= 1e-4f;
                    u0 = b[2]; u1 = b[5]; v0 = b[1]; v1 = b[4];
                }
                default -> {
                    plane = b[3]; boundary = b[3] >= 1f - 1e-4f;
                    u0 = b[2]; u1 = b[5]; v0 = b[1]; v1 = b[4];
                }
            }
            if (hideBoundary && boundary) {
                continue;
            }
            List<float[]> pieces = new ArrayList<>(2);
            pieces.add(new float[]{u0, v0, u1, v1});
            for (int oi = 0; oi < boxes.length && !pieces.isEmpty(); oi++) {
                if (oi == bi) {
                    continue;
                }
                float[] clip = boxFaceClip(dir, plane, boxes[oi]);
                if (clip != null) {
                    pieces = subtractRects(pieces, clip);
                }
            }
            for (float[] r : pieces) {
                emitShapeRect(e, dir, ox, oy, oz, plane, r, color, alpha, rect);
            }
        }
    }

    /** 往盒体列表里加一个高度区间上的四方向横杆（栅栏用）。 */
    private static void addFenceRails(List<float[]> boxes, int conn, float y0, float y1) {
        if ((conn & LodVoxelMesher.CONN_NORTH) != 0) {
            boxes.add(new float[]{0.375f, y0, 0f, 0.625f, y1, 0.375f});
        }
        if ((conn & LodVoxelMesher.CONN_SOUTH) != 0) {
            boxes.add(new float[]{0.375f, y0, 0.625f, 0.625f, y1, 1f});
        }
        if ((conn & LodVoxelMesher.CONN_WEST) != 0) {
            boxes.add(new float[]{0f, y0, 0.375f, 0.375f, y1, 0.625f});
        }
        if ((conn & LodVoxelMesher.CONN_EAST) != 0) {
            boxes.add(new float[]{0.625f, y0, 0.375f, 1f, y1, 0.625f});
        }
    }

    /** 盒体 {@code ob} 在 {@code dir} 方向上、与 {@code plane} 共面的那个矩形（没有则 null）。 */
    private static float[] boxFaceClip(int dir, float plane, float[] ob) {
        float eps = 1e-4f;
        // 注意要同时看盒体在该轴上的两个面：楼梯的另一段是「底面」贴在台阶面上，
        // 只看朝向一致的那个面会漏掉它，留下共面三角形互相打架。
        switch (dir) {
            case 0, 1 -> {
                if (Math.abs(ob[1] - plane) < eps || Math.abs(ob[4] - plane) < eps) {
                    return new float[]{ob[0], ob[2], ob[3], ob[5]};
                }
                return null;
            }
            case 2, 3 -> {
                if (Math.abs(ob[2] - plane) < eps || Math.abs(ob[5] - plane) < eps) {
                    return new float[]{ob[0], ob[1], ob[3], ob[4]};
                }
                return null;
            }
            default -> {
                if (Math.abs(ob[0] - plane) < eps || Math.abs(ob[3] - plane) < eps) {
                    return new float[]{ob[2], ob[1], ob[5], ob[4]};
                }
                return null;
            }
        }
    }

    /** 把矩形集合逐个减去 {@code clip}，返回互不重叠的剩余矩形。 */
    private static List<float[]> subtractRects(List<float[]> pieces, float[] clip) {
        List<float[]> out = new ArrayList<>(pieces.size() + 3);
        for (float[] r : pieces) {
            float x0 = Math.max(r[0], clip[0]);
            float y0 = Math.max(r[1], clip[1]);
            float x1 = Math.min(r[2], clip[2]);
            float y1 = Math.min(r[3], clip[3]);
            if (x1 <= x0 + 1e-5f || y1 <= y0 + 1e-5f) {
                out.add(r);
                continue;
            }
            if (r[1] < y0) {
                out.add(new float[]{r[0], r[1], r[2], y0});
            }
            if (y1 < r[3]) {
                out.add(new float[]{r[0], y1, r[2], r[3]});
            }
            if (r[0] < x0) {
                out.add(new float[]{r[0], y0, x0, y1});
            }
            if (x1 < r[2]) {
                out.add(new float[]{x1, y0, r[2], y1});
            }
        }
        return out;
    }

    /** 把平面上的矩形（u/v = 格内 0..1）发成世界坐标的一张面。 */
    private static void emitShapeRect(Emitter e, int dir, float ox, float oy, float oz,
                                      float plane, float[] r, int color, int alpha,
                                      float[] rect) {
        float x0;
        float y0;
        float z0;
        float x1;
        float y1;
        float z1;
        switch (dir) {
            case 0, 1 -> {
                x0 = ox + r[0]; x1 = ox + r[2];
                z0 = oz + r[1]; z1 = oz + r[3];
                y0 = oy + plane; y1 = y0;
            }
            case 2, 3 -> {
                x0 = ox + r[0]; x1 = ox + r[2];
                y0 = oy + r[1]; y1 = oy + r[3];
                z0 = oz + plane; z1 = z0;
            }
            default -> {
                z0 = oz + r[0]; z1 = oz + r[2];
                y0 = oy + r[1]; y1 = oy + r[3];
                x0 = ox + plane; x1 = x0;
            }
        }
        LodVoxelVertexEmitter.emitFace(e, dir, x0, y0, z0, x1, y1, z1, 1.0f, 1.0f, color, alpha, rect, null);
    }
}
