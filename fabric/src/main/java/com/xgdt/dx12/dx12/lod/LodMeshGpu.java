package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.lod.LodVoxelMesher;
import net.minecraft.world.phys.AABB;

/** 一个已拼进共享缓冲的区块/超级块：顶点偏移、面数和世界 AABB。 */
public final class LodMeshGpu {
    public final LodVoxelMesher.Mesh mesh;
    public int opaqueOffset;
    /** 水面段的起始顶点（玻璃紧随水面之后）。 */
    public int waterOffset;
    public final int opaqueFaces;
    public final int waterFaces;
    public final int glassFaces;
    public final int paneFaces;
    /**
     * 混合管线实际要画的面数，从 {@link #waterOffset} 起：水 → 整块玻璃 →
     * 玻璃板。近处（shift0）玻璃板是真实薄片，可以和原版叠加；远处仍是整格。
     */
    public final int glassDrawFaces;
    public final AABB aabb;

    public LodMeshGpu(LodVoxelMesher.Mesh mesh, int opaqueOffset, int waterOffset,
                      int opaqueFaces, int waterFaces, int glassFaces, int paneFaces,
                      boolean drawPane,
                      double minX, double minY, double minZ,
                      double maxX, double maxY, double maxZ) {
        this.mesh = mesh;
        this.opaqueOffset = opaqueOffset;
        this.waterOffset = waterOffset;
        this.opaqueFaces = opaqueFaces;
        this.waterFaces = waterFaces;
        this.glassFaces = glassFaces;
        this.paneFaces = paneFaces;
        this.glassDrawFaces = waterFaces + glassFaces + (drawPane ? paneFaces : 0);
        this.aabb = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    public static double centerDist2(LodMeshGpu gpu, double cx, double cz) {
        double dx = (gpu.aabb.minX + gpu.aabb.maxX) * 0.5 - cx;
        double dz = (gpu.aabb.minZ + gpu.aabb.maxZ) * 0.5 - cz;
        return dx * dx + dz * dz;
    }
}
