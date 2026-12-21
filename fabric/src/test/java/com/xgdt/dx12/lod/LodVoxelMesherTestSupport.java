package com.xgdt.dx12.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/** Shared voxel chunk builder and mesh inspection helpers for {@link LodVoxelMesher} tests. */
final class LodVoxelMesherTestSupport {

    /** 主世界：minY = -64、总高 384。用真实的 minY 才能测出「绝对 y / 区块内 y」混用。 */
    static final int MIN_Y = -64;
    static final int HEIGHT = 384;

    private LodVoxelMesherTestSupport() {
    }

    /** 一个小方块集合 → VoxelChunk 的简易构造器。 */
    static final class Builder {
        private final Map<Integer, Integer> cells = new HashMap<>();
        private final Map<Integer, String> cellNames = new HashMap<>();
        private final Map<Integer, Byte> cellShapes = new HashMap<>();
        private int topY = MIN_Y;

        Builder put(int x, int y, int z, int rgb) {
            return put(x, y, z, rgb, "minecraft:stone");
        }

        Builder put(int x, int y, int z, int rgb, String blockName) {
            int key = ((y - MIN_Y) * 16 + z) * 16 + x;
            this.cells.put(key, rgb);
            this.cellNames.put(key, blockName);
            this.topY = Math.max(this.topY, y);
            return this;
        }

        /** 放一个非整格形状（半砖/楼梯）。 */
        Builder putShape(int x, int y, int z, int rgb, String blockName, byte shape) {
            put(x, y, z, rgb, blockName);
            this.cellShapes.put(((y - MIN_Y) * 16 + z) * 16 + x, shape);
            return this;
        }

        LodRegionCache.VoxelChunk build() {
            short[] blocks = new short[16 * 16 * HEIGHT];
            // 先收集所有不重复的 (rgb, name) 对
            Map<String, Integer> unique = new HashMap<>();
            int next = 1;
            for (int key : this.cells.keySet()) {
                int rgb = this.cells.get(key);
                String name = this.cellNames.get(key);
                byte shape = this.cellShapes.getOrDefault(key, LodVoxelMesher.SHAPE_CUBE);
                String compoundKey = rgb + "\0" + name + "\0" + shape;
                if (!unique.containsKey(compoundKey)) {
                    unique.put(compoundKey, next++);
                }
            }
            int paletteSize = next;
            int[] palette = new int[paletteSize];
            String[] paletteNames = new String[paletteSize];
            byte[] paletteShapes = new byte[paletteSize];
            palette[0] = -1;
            paletteNames[0] = null;
            // 必须写回到 unique 里分配的同一个下标：HashMap 的迭代顺序和分配顺序
            // 不一定一致，按顺序再填一遍会把不同方块的颜色/名字错位。
            for (Map.Entry<String, Integer> entry : unique.entrySet()) {
                int idx = entry.getValue();
                String[] parts = entry.getKey().split("\0");
                palette[idx] = Integer.parseInt(parts[0]);
                paletteNames[idx] = parts[1];
                paletteShapes[idx] = Byte.parseByte(parts[2]);
            }
            for (int key : this.cells.keySet()) {
                int rgb = this.cells.get(key);
                String name = this.cellNames.get(key);
                byte shape = this.cellShapes.getOrDefault(key, LodVoxelMesher.SHAPE_CUBE);
                int paletteIdx = unique.get(rgb + "\0" + name + "\0" + shape);
                blocks[key] = (short) paletteIdx;
            }
            return new LodRegionCache.VoxelChunk(MIN_Y, HEIGHT, this.topY,
                palette, paletteNames, paletteShapes, blocks);
        }
    }

    /** 面片在某个水平面上的数量：四个顶点的 y 都等于 {@code planeY}。 */
    static int facesOnPlane(LodVoxelMesher.Mesh mesh, float planeY) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        int count = 0;
        for (int face = 0; face < mesh.faces(); face++) {
            boolean flat = true;
            for (int corner = 0; corner < 4; corner++) {
                int offset = (face * 4 + corner) * LodVoxelMesher.VERTEX_STRIDE;
                if (Math.abs(buffer.getFloat(offset + 4) - planeY) > 1.0e-4f) {
                    flat = false;
                    break;
                }
            }
            if (flat) {
                count++;
            }
        }
        return count;
    }

    /** 顶点 uv 存的是 UNORM16 的 {@code uv/64}，测试里还原成 LOD 格数。 */
    static float unormUv(ByteBuffer buffer, int offset) {
        return (buffer.getShort(offset) & 0xFFFF) / 65535.0f * 64.0f;
    }

    static int alphaOfFirstVertex(LodVoxelMesher.Mesh mesh) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        return (buffer.getInt(12) >>> 24) & 0xFF;
    }

    /**
     * 给区块源接一个固定的邻居边界颜色，模拟 Voxy 的 acquireNeighborData：
     * 边界外是空气时边界面必须保留，是实心时才剔除。
     */
    static LodVoxelMesher.VoxelSource bordered(LodVoxelMesher.VoxelSource inner,
                                               int borderRgb) {
        return bordered(inner, borderRgb, borderRgb < 0 ? null : "minecraft:stone");
    }

    static LodVoxelMesher.VoxelSource bordered(LodVoxelMesher.VoxelSource inner,
                                               int borderRgb, String borderName) {
        return new LodVoxelMesher.VoxelSource() {
            @Override
            public int minY() {
                return inner.minY();
            }

            @Override
            public int height() {
                return inner.height();
            }

            @Override
            public int topY() {
                return inner.topY();
            }

            @Override
            public int color(int x, int y, int z) {
                return inner.color(x, y, z);
            }

            @Override
            public String blockName(int x, int y, int z) {
                return inner.blockName(x, y, z);
            }

            @Override
            public int borderColor(int x, int y, int z) {
                return borderRgb;
            }

            @Override
            public String borderName(int x, int y, int z) {
                return borderName;
            }
        };
    }

    /** 某个水平面上第一张面的顶点颜色（打包 r|g<<8|b<<16|a<<24）。 */
    static int colorOnPlane(LodVoxelMesher.Mesh mesh, float planeY) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        for (int face = 0; face < mesh.faces(); face++) {
            boolean flat = true;
            for (int corner = 0; corner < 4; corner++) {
                int offset = (face * 4 + corner) * LodVoxelMesher.VERTEX_STRIDE;
                if (Math.abs(buffer.getFloat(offset + 4) - planeY) > 1.0e-4f) {
                    flat = false;
                    break;
                }
            }
            if (flat) {
                return buffer.getInt(face * 4 * LodVoxelMesher.VERTEX_STRIDE + 12);
            }
        }
        return 0;
    }

    /** 网格里最大的 y（相对原点）——用来验证薄片厚度。 */
    static float maxY(LodVoxelMesher.Mesh mesh) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < mesh.faces() * 4; i++) {
            max = Math.max(max, buffer.getFloat(i * LodVoxelMesher.VERTEX_STRIDE + 4));
        }
        return max - 64.0f;
    }

    /** 网格里最大的 z（相对方块坐标 5）。 */
    static float maxZ(LodVoxelMesher.Mesh mesh) {
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float max = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < mesh.faces() * 4; i++) {
            max = Math.max(max, buffer.getFloat(i * LodVoxelMesher.VERTEX_STRIDE + 8));
        }
        return max - 5.0f;
    }
}
