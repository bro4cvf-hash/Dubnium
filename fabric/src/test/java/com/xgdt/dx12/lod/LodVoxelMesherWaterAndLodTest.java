package com.xgdt.dx12.lod;

import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.Builder;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.alphaOfFirstVertex;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.facesOnPlane;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.unormUv;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/** Water surface, visibility pruning, greedy merging, and downsampling tests for {@link LodVoxelMesher}. */
class LodVoxelMesherWaterAndLodTest {

    @Test
    void waterIsMarkedInAlpha() {
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().put(5, 64, 5, water).build(), 0, 0, 0, 0, 0);
        // 水现在单独成一层：只发一个水面顶面，走透明段（alpha=0 是水体标记）。
        assertEquals(1, mesh.faces(), "单个水方块只应该有一个水面顶面");
        assertEquals(0, mesh.opaqueFaces(), "水不应进不透明段（要半透明看到海床）");
        assertEquals(0, alphaOfFirstVertex(mesh), "水体顶点的 alpha 标记应为 0");
    }

    @Test
    void sunkenFloorUnderThinObjectIsNotPruned() {
        // 城市里常见：一块比四周低的地面（街道/天井/高架旁），中心柱子上方还有
        // 树/路灯/桥面。旧剪枝只看「四邻最高点高出 16 格」，会把这块地面的顶面
        // 整片剪掉，从高处看就是一块透到天空的虚空洞。正上方是空气的格子不能被剪。
        Builder builder = new Builder();
        // 只在正中心放一块低处地面，避免四周地面的顶面干扰断言。
        builder.put(2, 63, 2, 0x808080);
        // 四邻各立一根 80 格高的柱子，让 minTop = 80，满足「高出 16 格」的旧条件。
        builder.put(1, 80, 2, 0x808080);
        builder.put(3, 80, 2, 0x808080);
        builder.put(2, 80, 1, 0x808080);
        builder.put(2, 80, 3, 0x808080);
        // 中心地面上方 90 格还有一根细柱（树/路灯），把 ownTop 抬到 90。
        builder.put(2, 90, 2, 0x808080);

        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertTrue(facesOnPlane(mesh, 64.0f) >= 1,
            "低处地面正上方是空气，顶面不能被剪掉，否则会透到天空");
    }

    @Test
    void waterSurfaceRendersOverMeshedSeabed() {
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        Builder builder = new Builder();
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                builder.put(x, 63, z, 0x808080); // 海床
                builder.put(x, 64, z, water);    // 水
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertTrue(mesh.opaqueFaces() >= 1, "海床必须进网格，否则半透明水面会透到天空");
        assertTrue(mesh.faces() > mesh.opaqueFaces(), "水面应单独走透明段");
    }

    @Test
    void waterSurfaceIsEmittedUnderOverhang() {
        // 看台/码头/桥这种悬空结构：最高实心方块在 y=100，水面在 y=64（间隔 36 格，
        // 超过旧的 16 格扫描深度）。旧实现扫到第一块实心后 16 格就停，水面永远
        // 找不到，结构下方直接透出天空，看起来像一块虚空洞。
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        Builder builder = new Builder();
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                builder.put(x, 100, z, 0x808080); // 悬空结构
                builder.put(x, 64, z, water);     // 结构下方的水
                builder.put(x, 63, z, 0x808080);  // 海床
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertTrue(mesh.opaqueFaces() >= 1, "结构要进网格");
        assertTrue(mesh.waterFaces() >= 1, "悬空结构下方必须补出水面，否则能直接看到天空");
        assertTrue(facesOnPlane(mesh, 65.0f) >= 1, "水面应画在水方块顶面 y=65");
    }

    @Test
    void undergroundWaterIsNotEmittedAsSurface() {
        // 地下含水层上方是实心方块，不能当成水面在洞里铺一层蓝面。
        int water = LodRegionCache.FLAG_WATER | 0x3F76E4;
        Builder builder = new Builder();
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                builder.put(x, 70, z, 0x808080); // 地表
                builder.put(x, 65, z, 0x808080); // 含水层上方的实心顶
                builder.put(x, 64, z, water);    // 被石头包住的水
                builder.put(x, 63, z, 0x808080);
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertEquals(0, mesh.glassFaces(), "地下含水层不应被当成水面发出来");
    }

    @Test
    void greedyMergesFlatSurfaceIntoOneQuad() {
        // 16×16 同材质平板：顶/底各 1 片，外加四条边界侧壁（填 LOD 档位接缝），
        // 所以是 6 片。等高相邻区块的那面墙埋在实心体内部，看不见。
        Builder builder = new Builder();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                builder.put(x, 64, z, 0x808080);
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        assertEquals(6, mesh.faces(), "16×16 平板：顶/底 + 四条边界侧壁");

        // UV 必须跨 16 个方块；若合并后仍写 0..1，大面会被拉成一块纯色。
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float maxU = 0.0f;
        float maxV = 0.0f;
        for (int v = 0; v < mesh.faces() * 4; v++) {
            int offset = v * LodVoxelMesher.VERTEX_STRIDE;
            maxU = Math.max(maxU, unormUv(buffer, offset + 16));
            maxV = Math.max(maxV, unormUv(buffer, offset + 18));
        }
        assertEquals(16.0f, maxU, 1.0e-3f);
        assertEquals(16.0f, maxV, 1.0e-3f);
    }

    @Test
    void downsampledQuadKeepsOneTexturePerLodCell() {
        // 16×16 平板按 2 方块降采样 → 8×8 个 LOD 格。UV 必须跨 8 格（每格一张贴图），
        // 而不是 16 个方块。按方块重复会让远处每个方块都缩成亚像素，mip 平均后糊成纯色；
        // voxy 的 quad_util.glsl 也是按 LOD 格计 UV（quadSizeAddin = quadSize）。
        Builder builder = new Builder();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                builder.put(x, 64, z, 0x808080);
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 1);
        assertEquals(6, mesh.faces(), "16×16 平板降采样：顶/底 + 四条边界侧壁");

        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        float maxU = 0.0f;
        float maxV = 0.0f;
        for (int v = 0; v < mesh.faces() * 4; v++) {
            int offset = v * LodVoxelMesher.VERTEX_STRIDE;
            maxU = Math.max(maxU, unormUv(buffer, offset + 16));
            maxV = Math.max(maxV, unormUv(buffer, offset + 18));
        }
        assertEquals(8.0f, maxU, 1.0e-3f, "UV 应按 8 个 LOD 格重复，而不是 16 个方块");
        assertEquals(8.0f, maxV, 1.0e-3f, "UV 应按 8 个 LOD 格重复，而不是 16 个方块");
    }

    @Test
    void downsamplingCoarsensGridAndKeepsSurface() {
        // 4×4×4 实心块，按 2 方块降采样后变成 2×2×2 格；贪心合并后两者都是 6 片。
        Builder builder = new Builder();
        for (int y = 64; y < 68; y++) {
            for (int z = 5; z < 9; z++) {
                for (int x = 5; x < 9; x++) {
                    builder.put(x, y, z, 0x808080);
                }
            }
        }
        LodVoxelMesher.Mesh full = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        LodVoxelMesher.Mesh half = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 1);
        assertEquals(6, full.faces(), "全精度 4×4×4 实心：每面 1 片");
        assertEquals(6, half.faces(), "2 方块降采样后：每面仍是 1 片");
        // 降采样后的格宽是 2，顶点 x/z 必须落在偶数坐标上（5..9 会被扩成 4..10）。
        ByteBuffer buffer = ByteBuffer.wrap(half.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        for (int v = 0; v < half.faces() * 4; v++) {
            int offset = v * LodVoxelMesher.VERTEX_STRIDE;
            assertEquals(0.0f, buffer.getFloat(offset) % 2.0f, 1.0e-4f);
            assertEquals(0.0f, buffer.getFloat(offset + 8) % 2.0f, 1.0e-4f);
        }
    }

    @Test
    void undergroundCaveFacesArePruned() {
        // 一整块 16×16×24 的实心地形：只有外表面。再在深处挖一个 4×4×4 的洞，
        // 洞壁在远景里永远看不到，面数必须和不挖洞时完全一样。
        Builder solid = new Builder();
        for (int y = 40; y <= 63; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    solid.put(x, y, z, 0x808080);
                }
            }
        }
        Builder cave = new Builder();
        for (int y = 40; y <= 63; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    boolean hole = x >= 6 && x < 10 && z >= 6 && z < 10 && y >= 40 && y < 44;
                    if (!hole) {
                        cave.put(x, y, z, 0x808080);
                    }
                }
            }
        }
        LodVoxelMesher.Mesh solidMesh = LodVoxelMesher.mesh(solid.build(), 0, 0, 0, 0, 0);
        LodVoxelMesher.Mesh caveMesh = LodVoxelMesher.mesh(cave.build(), 0, 0, 0, 0, 0);
        assertEquals(solidMesh.faces(), caveMesh.faces(), "地下洞穴的洞壁不该产生任何面");
    }
}
