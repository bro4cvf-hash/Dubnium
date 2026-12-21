package com.xgdt.dx12.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * {@link LodVoxelMesher} 的顶点缓冲发射、AO 染色与图集 UV 映射辅助类。
 */
final class LodVoxelVertexEmitter {

    private LodVoxelVertexEmitter() {
    }

    /** 顶点缓冲 + 计数器。贪心合并后每个矩形 4 个顶点，索引由渲染端静态生成。 */
    static final class Emitter {
        ByteBuffer out;
        int vertex;
        int faces;

        Emitter() {
            this.out = ByteBuffer.allocate(4096 * LodVoxelMesher.VERTEX_STRIDE)
                .order(ByteOrder.LITTLE_ENDIAN);
        }

        void ensure(int vertices) {
            while ((this.vertex + vertices) * LodVoxelMesher.VERTEX_STRIDE > this.out.capacity()) {
                this.out = grow(this.out, this.out.capacity() * 2,
                    this.vertex * LodVoxelMesher.VERTEX_STRIDE);
            }
        }
    }

    /**
     * 发一个矩形面。{@code (x0,y0,z0)..(x1,y1,z1)} 是矩形包围盒，其中法线方向的两个
     * 端点相等；{@code u/v} 是 LOD 格空间 UV 的跨度（格数，不是方块数）。
     */
    static void emitFace(Emitter e, int dir,
                         float x0, float y0, float z0,
                         float x1, float y1, float z1,
                         float u, float v, int color, int alpha, float[] rect,
                         float[] ao) {
        e.ensure(4);
        int o = e.vertex;
        int c0 = shade(color, ao, 0);
        int c1 = shade(color, ao, 1);
        int c2 = shade(color, ao, 2);
        int c3 = shade(color, ao, 3);
        switch (dir) {
            case 0 -> { // DOWN
                putAtlas(e.out, o, x0, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x1, y0, z0, c1, alpha, u, 0, rect);
                putAtlas(e.out, o + 2, x1, y0, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x0, y0, z1, c3, alpha, 0, v, rect);
            }
            case 1 -> { // UP
                putAtlas(e.out, o, x0, y1, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x0, y1, z1, c3, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x1, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x1, y1, z0, c1, alpha, u, 0, rect);
            }
            case 2 -> { // NORTH
                putAtlas(e.out, o, x0, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x1, y0, z0, c1, alpha, u, 0, rect);
                putAtlas(e.out, o + 2, x1, y1, z0, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x0, y1, z0, c3, alpha, 0, v, rect);
            }
            case 3 -> { // SOUTH
                putAtlas(e.out, o, x0, y0, z1, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x0, y1, z1, c3, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x1, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x1, y0, z1, c1, alpha, u, 0, rect);
            }
            case 4 -> { // WEST
                putAtlas(e.out, o, x0, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x0, y1, z0, c3, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x0, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x0, y0, z1, c1, alpha, u, 0, rect);
            }
            default -> { // EAST
                putAtlas(e.out, o, x1, y0, z0, c0, alpha, 0, 0, rect);
                putAtlas(e.out, o + 1, x1, y0, z1, c1, alpha, 0, v, rect);
                putAtlas(e.out, o + 2, x1, y1, z1, c2, alpha, u, v, rect);
                putAtlas(e.out, o + 3, x1, y1, z0, c3, alpha, u, 0, rect);
            }
        }
        e.vertex += 4;
        e.faces++;
    }

    /** 顶点色按比例压暗（保持 alpha 不变）。 */
    static int darkenColor(int rgb, int percent) {
        int r = ((rgb >> 16) & 0xFF) * percent / 100;
        int g = ((rgb >> 8) & 0xFF) * percent / 100;
        int b = (rgb & 0xFF) * percent / 100;
        return (r << 16) | (g << 8) | b;
    }

    /** 把 AO 乘进顶点 RGB；{@code ao == null} 表示不遮蔽。 */
    static int shade(int color, float[] ao, int corner) {
        if (ao == null) {
            return color;
        }
        float f = ao[corner];
        if (f >= 0.999f) {
            return color;
        }
        int r = Math.round(((color >> 16) & 0xFF) * f);
        int g = Math.round(((color >> 8) & 0xFF) * f);
        int b = Math.round((color & 0xFF) * f);
        return (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    /** 取某方向（{@code Direction.ordinal()}）的图集 UV 矩形；缺失返回 {@code null}。 */
    static float[] pickRect(float[][] rects, int ordinal) {
        if (rects == null || ordinal < 0 || ordinal >= rects.length) {
            return null;
        }
        return rects[ordinal];
    }

    /**
     * 一个面的顶点色：有图集矩形时写「生物群系染色值」（白 = 不染色，着色器乘 1），
     * 没有贴图时退回方块自己的 MapColor 兜底。
     */
    static int faceColor(float[] rect, int[] tints, int ordinal, int base) {
        if (rect == null) {
            return base;
        }
        if (tints == null || ordinal < 0 || ordinal >= tints.length) {
            return 0xFFFFFF;
        }
        return tints[ordinal];
    }

    /** 把 0..1 的图集 UV 写成 UNORM16（缺失视为 0，着色器据此退回顶点色）。 */
    static int unorm16(float[] rect, int index) {
        if (rect == null) {
            return 0;
        }
        float value = Math.max(0f, Math.min(1f, rect[index]));
        return Math.round(value * 65535f);
    }

    static ByteBuffer grow(ByteBuffer buffer, int capacity, int used) {
        ByteBuffer bigger = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
        System.arraycopy(buffer.array(), 0, bigger.array(), 0, used);
        return bigger;
    }

    /**
     * 写一个 28B 顶点：position + color + LOD 格空间 uv + 图集矩形（4×UNORM16）。
     *
     * <p>uv 是「LOD 格空间」坐标（一个 LOD 格 1.0，整面 {@code 0..格数}），像素着色器
     * {@code frac} 之后再用矩形还原到图集里那一格。
     */
    static void putAtlas(ByteBuffer buffer, int vertex, float x, float y, float z,
                         int rgb, int alpha, float u, float v, float[] rect) {
        int offset = vertex * LodVoxelMesher.VERTEX_STRIDE;
        buffer.putFloat(offset, x);
        buffer.putFloat(offset + 4, y);
        buffer.putFloat(offset + 8, z);
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        buffer.putInt(offset + 12, r | (g << 8) | (b << 16) | ((alpha & 0xFF) << 24));
        // uv 以 1/64 格为单位存 UNORM16；着色器里再乘回 64。
        buffer.putShort(offset + 16,
            (short) Math.round(Math.min(1.0f, Math.max(0.0f, u / 64.0f)) * 65535.0f));
        buffer.putShort(offset + 18,
            (short) Math.round(Math.min(1.0f, Math.max(0.0f, v / 64.0f)) * 65535.0f));
        buffer.putShort(offset + 20, (short) unorm16(rect, 0));
        buffer.putShort(offset + 22, (short) unorm16(rect, 1));
        buffer.putShort(offset + 24, (short) unorm16(rect, 2));
        buffer.putShort(offset + 26, (short) unorm16(rect, 3));
    }

    static LodVoxelMesher.Mesh packMesh(Emitter opaqueOut, Emitter waterOut,
                                        Emitter glassOut, Emitter paneOut,
                                        int untexturedFaces) {
        int opaqueFaces = opaqueOut.faces;
        int waterFaces = waterOut.faces;
        int glassFaces = glassOut.faces;
        int paneFaces = paneOut.faces;
        int totalFaces = opaqueFaces + waterFaces + glassFaces + paneFaces;
        if (totalFaces == 0) {
            return LodVoxelMesher.Mesh.EMPTY;
        }
        int stride = LodVoxelMesher.VERTEX_STRIDE;
        int opaqueBytes = opaqueOut.vertex * stride;
        int waterBytes = waterOut.vertex * stride;
        int glassBytes = glassOut.vertex * stride;
        int paneBytes = paneOut.vertex * stride;
        byte[] vertices = new byte[opaqueBytes + waterBytes + glassBytes + paneBytes];
        System.arraycopy(opaqueOut.out.array(), 0, vertices, 0, opaqueBytes);
        System.arraycopy(waterOut.out.array(), 0, vertices, opaqueBytes, waterBytes);
        System.arraycopy(glassOut.out.array(), 0, vertices, opaqueBytes + waterBytes, glassBytes);
        System.arraycopy(paneOut.out.array(), 0, vertices,
            opaqueBytes + waterBytes + glassBytes, paneBytes);
        // 真实世界 Y 范围：剔除 AABB 用它，别再用整个建造高度。
        float meshMinY = Float.POSITIVE_INFINITY;
        float meshMaxY = Float.NEGATIVE_INFINITY;
        ByteBuffer scan = ByteBuffer.wrap(vertices).order(ByteOrder.LITTLE_ENDIAN);
        for (int o = 0; o + stride <= vertices.length; o += stride) {
            float y = scan.getFloat(o + 4);
            if (y < meshMinY) {
                meshMinY = y;
            }
            if (y > meshMaxY) {
                meshMaxY = y;
            }
        }
        if (meshMinY > meshMaxY) {
            meshMinY = 0f;
            meshMaxY = 0f;
        }
        return new LodVoxelMesher.Mesh(vertices, totalFaces, opaqueFaces, waterFaces,
            glassFaces, paneFaces, untexturedFaces, meshMinY, meshMaxY);
    }
}
