package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.lod.LodRegionCache;
import com.xgdt.dx12.lod.LodVoxelCache;
import java.util.Locale;
import net.minecraft.client.renderer.culling.Frustum;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Throttled 5-second voxel LOD diagnostic logger extracted from {@code Dx12LodRenderer}.
 */
public final class LodVoxelDiag {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private long lastVoxelDiagnosticNanos;

    public void logIfDue(LodVoxelStore store, LodCoverageMask coverageMask,
                         LodHeightfieldBuilder heightfield, double lodCpuMs,
                         int voxelRadius, Frustum frustum) {
        if (voxelRadius <= 0) {
            return;
        }
        long now = System.nanoTime();
        if (now - this.lastVoxelDiagnosticNanos < 5_000_000_000L) {
            return;
        }
        this.lastVoxelDiagnosticNanos = now;
        store.cull.readCullCounters(store.cull.voxelCullReadback, 0);
        store.cull.readCullCounters(store.cull.voxelCullReadbackOuter, 5);
        LodVoxelCache cache = LodVoxelCache.getInstance();
        LodRegionCache region = LodRegionCache.getInstance();
        int untexturedFaces = 0;
        int glassFaces = 0;
        int nearMeshes = 0;
        int farMeshes = 0;
        int nearFaces = 0;
        int farFaces = 0;
        int visNearMeshes = 0;
        int visFarMeshes = 0;
        for (LodMeshGpu gpu : store.voxelDrawnGpu) {
            untexturedFaces += gpu.mesh.untexturedFaces();
            glassFaces += gpu.glassDrawFaces;
            boolean near = gpu.aabb.maxX - gpu.aabb.minX <= 16.5;
            if (near) {
                nearMeshes++;
                nearFaces += gpu.opaqueFaces + gpu.glassDrawFaces;
            } else {
                farMeshes++;
                farFaces += gpu.opaqueFaces + gpu.glassDrawFaces;
            }
            if (frustum == null || frustum.isVisible(gpu.aabb)) {
                if (near) {
                    visNearMeshes++;
                } else {
                    visFarMeshes++;
                }
            }
        }
        int[] cmd = store.cull.voxelDrawnCommands;
        LOGGER.info("[lod] 体素: 帧={}ms LOD={}ms 目标半径={} 覆盖半径={} 完整环={} 远环={} 面={} 玻璃面={} 无贴图面={} 近块={} 远块={} 可见={}/{} 绘制=内{}/外{}/远{} 玻璃={}/{} 剔除[外{} 远{}] 近面={} 远面={} 重排={} 顶点={}/{} 剔除={} 遮罩={} HZB={} 缓存[已建={} 缺={} 排队={} 完成={}] 锚点=({},{}) 高度场[重建={} 采样={}/{} 可见洞={}] UV={} 存储[{}]",
            String.format(Locale.ROOT, "%.1f", Dx12RenderProf.frameMs()),
            String.format(Locale.ROOT, "%.2f", lodCpuMs),
            voxelRadius, (int) store.voxelCoverRadius, store.voxelDrawnOuterRing,
            store.voxelDrawnFarOuterRing, store.voxelFaceCount, glassFaces, untexturedFaces,
            nearMeshes, farMeshes, visNearMeshes, visFarMeshes,
            cmd[0], cmd[7], cmd[2], cmd[1], cmd[3], cmd[9], cmd[4],
            nearFaces, farFaces,
            store.voxelRelayoutCount,
            store.buffers.persistentUsed, LodRenderConstants.VOXEL_MAX_VERTICES,
            store.cull.voxelCullFailed ? "CPU回退"
                : (store.cull.voxelCullPipeline != 0L ? "GPU" : "未启用"),
            coverageMask.hasPipeline() ? "开" : "关",
            store.cull.hzbDisabled ? "失败回退"
                : (Dx12Config.getInstance().getHzb() == 1
                    ? "开" + LodRenderConstants.HZB_GRID + "x" + LodRenderConstants.HZB_GRID
                    : "关"),
            cache.readyCount(), cache.missingCount(), cache.pendingCount(), cache.completedCount(),
            cache.anchorX(), cache.anchorZ(),
            heightfield.heightfieldBuilds(), heightfield.builtKnown(),
            heightfield.builtTotal(), heightfield.builtVisibleHoles(),
            region.isSpriteUvReady() ? "就绪" : "未就绪", region.storeStats());
    }
}
