package com.xgdt.dx12.lod;

import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.Builder;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.bordered;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.colorOnPlane;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.facesOnPlane;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.maxY;
import static com.xgdt.dx12.lod.LodVoxelMesherTestSupport.maxZ;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * 体素网格化器的离线测试。
 *
 * <p>核心要验证的是「3D」这件事本身：高度场只能把一列画成一个实心方块，而这里必须
 * 画出屋顶、屋顶下方的空气、以及地面。下面的「小房子」用例把这三层都摆出来，逐个
 * 平面数面片。
 */
class LodVoxelMesherTest {

    @Test
    void boundaryWallIsKeptWhenNeighborIsAir() {
        // 贴着区块 x=0 边界的孤立方块：邻居是空气时，朝外的西面必须画出来。
        // 旧实现「水平越界=实心」会把它整片剔掉，城市里贴区块边界的墙就只剩楼板。
        LodRegionCache.VoxelChunk chunk = new Builder().put(0, 64, 5, 0x808080).build();
        LodVoxelMesher.Mesh air = LodVoxelMesher.mesh(
            bordered(chunk, -1), 16, 0, 0, 0, 0, 0, null);
        assertEquals(6, air.faces(), "邻居是空气时，边界墙必须保留");

        LodVoxelMesher.Mesh solid = LodVoxelMesher.mesh(
            bordered(chunk, 0x808080), 16, 0, 0, 0, 0, 0, null);
        // 不同 LOD 档位的相邻网格是分开建的，粗档位 cell 顶面比细档位实际顶面更高，
        // 所以即使邻居格“实心”边界侧壁也要发出来填缝，否则接缝会露出虚空竖缝。
        assertEquals(6, solid.faces(), "邻居是实心时边界墙也必须保留（填 LOD 接缝）");
    }

    @Test
    void glassBoundaryFaceIsNotDuplicatedAgainstNeighbor() {
        // 贴区块边界的玻璃：透明格不能再走「边界强制发面」。
        // 否则左右两个网格会在同一平面各发一张半透明面，双重混合后接缝更暗，
        // 相机动起来还会因为两层浮点深度差闪。
        int glassRgb = 0x88CCFF;
        LodRegionCache.VoxelChunk chunk = new Builder()
            .put(0, 64, 5, glassRgb, "minecraft:glass")
            .build();

        LodVoxelMesher.Mesh glassNeighbor = LodVoxelMesher.mesh(
            bordered(chunk, glassRgb, "minecraft:glass"), 16, 0, 0, 0, 0, 0, null);
        assertEquals(5, glassNeighbor.faces(), "邻居是玻璃时，共享平面只应保留一张面");

        LodVoxelMesher.Mesh stoneNeighbor = LodVoxelMesher.mesh(
            bordered(chunk, 0x808080, "minecraft:stone"), 16, 0, 0, 0, 0, 0, null);
        assertEquals(5, stoneNeighbor.faces(), "邻居是不透明墙时，墙内的玻璃面应剔除");

        LodVoxelMesher.Mesh airNeighbor = LodVoxelMesher.mesh(
            bordered(chunk, -1, null), 16, 0, 0, 0, 0, 0, null);
        assertEquals(6, airNeighbor.faces(), "邻居是空气时，玻璃外表面必须保留");
    }

    @Test
    void slabEmitsHalfHeightGeometry() {
        // 下半砖：顶面在 y+0.5，不再有 y+1 的顶面；面数 6（4 侧 + 顶 + 底）。
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x808080, "minecraft:stone_slab",
                LodVoxelMesher.SHAPE_SLAB_BOTTOM).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, mesh.faces(), "半砖应该有 6 个面（顶面降到半格高）");
        assertEquals(1, facesOnPlane(mesh, 64.5f), "下半砖的顶面必须在 y+0.5");
        assertEquals(0, facesOnPlane(mesh, 65.0f), "下半砖不能有 y+1 的顶面");
    }

    @Test
    void stairsEmitStepGeometry() {
        // 朝北的下半楼梯：底面 1 + 半格顶面 1 + 一级台阶顶面 1 + 四面侧壁共 8 块
        // （朝前只到半格高，朝后是整格高）→ 11 个面，比整格立方体的 6 个面多。
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x808080, "minecraft:stone_stairs",
                LodVoxelMesher.stairsShape(0, false)).build(),
            0, 0, 0, 0, 0);
        assertEquals(11, mesh.faces(), "朝北的下半楼梯应该有 11 个面");
        assertEquals(1, facesOnPlane(mesh, 64.5f), "楼梯的半步台面在 y+0.5");
        assertEquals(1, facesOnPlane(mesh, 65.0f), "楼梯的整步台面在 y+1");
        assertEquals(1, facesOnPlane(mesh, 64.0f), "楼梯底面在 y+0");
    }

    @Test
    void isolatedFenceAndWallEmitPostsOnly() {
        // 四周没有邻居 → 只发中间立柱（栅栏 4/16 见方、墙 8/16 见方），6 个面。
        LodVoxelMesher.Mesh fence = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x606060, "minecraft:oak_fence",
                LodVoxelMesher.SHAPE_FENCE).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, fence.faces(), "孤立栅栏只该有立柱的 6 个面");

        LodVoxelMesher.Mesh wall = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x808080, "minecraft:cobblestone_wall",
                LodVoxelMesher.SHAPE_WALL).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, wall.faces(), "孤立的墙只该有立柱的 6 个面");
    }

    @Test
    void connectedFenceAddsRails() {
        // 栅栏东侧接一块石头 → 发两根横杆（每根 4 个可见面，内端面被立柱盖掉、
        // 外端面被实心邻居挡住），加上石头自己的 6 面。
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder()
                .putShape(5, 64, 5, 0x606060, "minecraft:oak_fence",
                    LodVoxelMesher.SHAPE_FENCE)
                .put(6, 64, 5, 0x808080, "minecraft:stone")
                .build(),
            0, 0, 0, 0, 0);
        // 立柱 6 面里，朝东那面被两根横杆裁成 3 条 → 5 + 3 = 8 面；
        // 每根横杆：内端面被立柱盖掉、外端面被实心邻居挡住 → 4 面，两根 8 面；
        // 再加上石头自己的 6 面。合计 22。
        assertEquals(22, mesh.faces(), "栅栏连接后应多出两根横杆的面");
    }

    @Test
    void overhangDarkensSkyLight() {
        // 露天平台：顶面保持原色。
        LodVoxelMesher.Mesh open = LodVoxelMesher.mesh(
            new Builder()
                .put(5, 64, 5, 0xFFFFFF).put(6, 64, 5, 0xFFFFFF).put(7, 64, 5, 0xFFFFFF)
                .build(), 0, 0, 0, 0, 0);
        int openColor = colorOnPlane(open, 65.0f);
        assertEquals(0xFFFFFF, openColor & 0xFFFFFF, "露天顶面应保持原色");

        // 同样的地面，上方 3 格有屋顶 → 顶面被天空光遮蔽压暗。
        Builder covered = new Builder();
        for (int x = 5; x <= 7; x++) {
            covered.put(x, 64, 5, 0xFFFFFF);
            covered.put(x, 67, 5, 0xFFFFFF);
        }
        LodVoxelMesher.Mesh shaded = LodVoxelMesher.mesh(covered.build(), 0, 0, 0, 0, 0);
        int shadedColor = colorOnPlane(shaded, 65.0f);
        assertTrue((shadedColor & 0xFF) < 0xB0, "屋檐下的地面必须被压暗");
    }

    @Test
    void emissiveBlockIsMarkedSelfLit() {
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().put(5, 64, 5, 0xFFD966, "minecraft:glowstone").build(),
            0, 0, 0, 0, 0);
        ByteBuffer buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        for (int face = 0; face < mesh.faces(); face++) {
            for (int corner = 0; corner < 4; corner++) {
                int offset = (face * 4 + corner) * LodVoxelMesher.VERTEX_STRIDE;
                int packed = buffer.getInt(offset + 12);
                assertEquals(LodVoxelMesher.EMISSIVE_ALPHA, (packed >>> 24) & 0xFF,
                    "萤石必须标记为自发光");
            }
        }
    }

    @Test
    void doorTrapdoorAndGateEmitThinPanels() {
        // 朝北关着的门：一整片 3/16 厚的门板，6 个面，且所有顶点都贴在 z 边缘。
        LodVoxelMesher.Mesh door = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x7A5A3A, "minecraft:oak_door",
                LodVoxelMesher.doorShape(0, false)).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, door.faces(), "关着的门应该是一整片 6 个面");
        assertTrue(maxZ(door) <= 0.19f, "门板厚度必须是 3/16");

        // 下半格关着的活板门：3/16 厚的水平板。
        LodVoxelMesher.Mesh trapdoor = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x7A5A3A, "minecraft:oak_trapdoor",
                LodVoxelMesher.trapdoorShape(false, false, 0)).build(),
            0, 0, 0, 0, 0);
        assertEquals(6, trapdoor.faces(), "关着的活板门应该是一整片 6 个面");
        assertTrue(maxY(trapdoor) <= 0.19f, "活板门板厚度必须是 3/16");

        // 栅栏门：两端立柱 + 两根横杆，面数明显多于整格。
        LodVoxelMesher.Mesh gate = LodVoxelMesher.mesh(
            new Builder().putShape(5, 64, 5, 0x9A7A4A, "minecraft:oak_fence_gate",
                LodVoxelMesher.gateShape(0, false)).build(),
            0, 0, 0, 0, 0);
        assertTrue(gate.faces() > 6, "栅栏门应该有立柱和横杆，不止 6 个面");
    }

    @Test
    void singleBlockEmitsSixFaces() {
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(
            new Builder().put(5, 64, 5, 0x808080).build(), 0, 0, 0, 0, 0);
        assertEquals(6, mesh.faces(), "一个孤立方块应该有 6 个面");
        assertEquals(24, mesh.vertices().length / LodVoxelMesher.VERTEX_STRIDE);
        // 剔除用的 AABB 必须贴着真实几何，而不是整个建造高度（0..320）。
        // 以前这里是 384 格高的柱子，遮挡剔除永远剔不掉东西。
        assertEquals(64.0f, mesh.minY(), 1e-4f, "minY 必须是真实几何的世界 Y 下界");
        assertEquals(65.0f, mesh.maxY(), 1e-4f, "maxY 必须是真实几何的世界 Y 上界");
    }

    @Test
    void solidCubeCullsInteriorFaces() {
        Builder builder = new Builder();
        for (int y = 64; y < 66; y++) {
            for (int z = 5; z < 7; z++) {
                for (int x = 5; x < 7; x++) {
                    builder.put(x, y, z, 0x808080);
                }
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);
        // 2×2×2 实心：内部的 12 个面必须被剔除；外壳每个方向贪心合并成 1 片
        assertEquals(6, mesh.faces(), "实心立方体只该有外壳，且每面合并成 1 片");
        assertEquals(24, mesh.vertices().length / LodVoxelMesher.VERTEX_STRIDE);
    }

    @Test
    void hollowHouseKeepsRoofAirAndGround() {
        // 地面 5×5 @ y=63
        // 墙   y=64..65，只有外圈（中间 3×3 是空气）
        // 屋顶 5×5 @ y=66
        Builder builder = new Builder();
        for (int z = 5; z < 10; z++) {
            for (int x = 5; x < 10; x++) {
                builder.put(x, 63, z, 0x7A5A3A);          // 地面
                builder.put(x, 66, z, 0xB03A2E);          // 屋顶
            }
        }
        for (int y = 64; y < 66; y++) {
            for (int z = 5; z < 10; z++) {
                for (int x = 5; x < 10; x++) {
                    boolean ring = x == 5 || x == 9 || z == 5 || z == 9;
                    if (ring) {
                        builder.put(x, y, z, 0xD8C8A8);   // 墙
                    }
                }
            }
        }
        LodVoxelMesher.Mesh mesh = LodVoxelMesher.mesh(builder.build(), 0, 0, 0, 0, 0);

        // 屋顶顶面 5×5 同材质，贪心合并成 1 片
        assertEquals(1, facesOnPlane(mesh, 67.0f), "屋顶顶面应合并成 1 片");
        // 屋顶底面只出现在中间 3×3 的架空处 —— 高度场做不到这一点
        assertEquals(1, facesOnPlane(mesh, 66.0f), "屋顶底面（架空处）应合并成 1 片");
        // 地面顶面同样只在中间 3×3 露出来
        assertEquals(1, facesOnPlane(mesh, 64.0f), "地面顶面（墙内）应合并成 1 片");
        // 地面底面
        assertEquals(1, facesOnPlane(mesh, 63.0f), "地面底面应合并成 1 片");
        // 两层墙之间不该出现任何水平面
        assertEquals(0, facesOnPlane(mesh, 65.0f), "两层墙之间不该有水平面");
        // 总面数：地面 6 + 墙 8 + 屋顶 6 = 20
        assertEquals(20, mesh.faces(), "小房子总面数");
    }
}
