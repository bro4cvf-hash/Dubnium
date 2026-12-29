package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.lod.LodCoverageMask;
import com.xgdt.dx12.dx12.lod.LodHeightfieldBuilder;
import com.xgdt.dx12.dx12.lod.LodPipelines;
import com.xgdt.dx12.dx12.lod.LodRenderConstants;
import com.xgdt.dx12.dx12.lod.LodUniforms;
import com.xgdt.dx12.dx12.lod.LodVoxelDiag;
import com.xgdt.dx12.dx12.lod.LodVoxelPass;
import com.xgdt.dx12.dx12.lod.LodVoxelStore;
import com.xgdt.dx12.dx12.lod.LodVoxelUpdater;
import com.xgdt.dx12.lod.LodRegionCache;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.data.AtlasIds;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 远视距 LOD 渲染协调器：把体素缓存/剔除/HZB、高度场兜底、管线、uniform 与覆盖遮罩
 * 编排成每帧的渲染 pass。具体实现已拆分到 {@code com.xgdt.dx12.dx12.lod.*}。
 */
@Environment(EnvType.CLIENT)
public final class Dx12LodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private static final Dx12LodRenderer INSTANCE = new Dx12LodRenderer();

    private final LodPipelines pipelines = new LodPipelines();
    private final LodUniforms uniforms = new LodUniforms();
    private final LodCoverageMask coverageMask = new LodCoverageMask();
    private final LodHeightfieldBuilder heightfield = new LodHeightfieldBuilder();
    private final LodVoxelStore voxelStore = new LodVoxelStore();
    private final LodVoxelDiag voxelDiag = new LodVoxelDiag();
    private final LodVoxelPass voxelPass = new LodVoxelPass();

    private final Matrix4f projectionScratch = new Matrix4f();
    private final float[] viewProjScratch = new float[16];

    private double lodCpuMs;
    private boolean failureLogged;
    private boolean activeLogged;

    private Dx12GpuTextureView voxelAtlasMipView;
    private Dx12GpuTexture voxelAtlasMipTexture;
    private GpuTexture voxelAtlasSource;
    private boolean voxelAtlasViewLogged;
    private boolean voxelAtlasErrorLogged;

    private Dx12LodRenderer() {
    }

    public static Dx12LodRenderer getInstance() {
        return INSTANCE;
    }

    public void renderFrame() {
        if (!Dx12Config.getInstance().isLodActive() || !Dx12Device.isInitialized()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null || minecraft.gameRenderer == null) {
            return;
        }
        LodRegionCache.getInstance().prepare(level);
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null) {
            return;
        }
        RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
        GpuTexture colorTexture = target.getColorTexture();
        GpuTexture depthTexture = target.getDepthTexture();
        if (!(colorTexture instanceof Dx12GpuTexture color)
            || !(depthTexture instanceof Dx12GpuTexture depth)) {
            return;
        }
        int width = color.getWidth(0);
        int height = color.getHeight(0);
        if (width <= 0 || height <= 0) {
            return;
        }
        GameRenderState renderState = minecraft.gameRenderer.gameRenderState();
        LevelRenderState levelState = renderState == null ? null : renderState.levelRenderState;
        CameraRenderState camera = levelState == null ? null : levelState.cameraRenderState;
        if (camera == null || camera.pos == null) {
            return;
        }
        if (!this.activeLogged) {
            this.activeLogged = true;
            LOGGER.info("[lod] 远视距 LOD 已启用：distance={} quality={} 构建={}",
                Dx12Config.getInstance().getLodDistance(),
                Dx12Config.getInstance().getLodQuality(), buildInfo());
        }
        long frameStartNs = System.nanoTime();
        try {
            execute(encoder, minecraft, level, color, depth, width, height,
                camera, renderState, levelState);
            this.failureLogged = false;
        } catch (Throwable t) {
            if (!this.failureLogged) {
                this.failureLogged = true;
                LOGGER.error("[lod] 执行远视距 LOD 失败，本帧跳过", t);
            }
        }
        double lodMs = (System.nanoTime() - frameStartNs) / 1_000_000.0;
        this.lodCpuMs = this.lodCpuMs <= 0.0 ? lodMs : this.lodCpuMs * 0.9 + lodMs * 0.1;
    }

    private static String buildInfo() {
        try (java.io.InputStream in = Dx12LodRenderer.class
                .getResourceAsStream("/dx12-build.properties")) {
            if (in == null) {
                return "?";
            }
            java.util.Properties props = new java.util.Properties();
            props.load(in);
            return props.getProperty("commit", "?") + " 构建于 " + props.getProperty("built", "?");
        } catch (Throwable t) {
            return "?";
        }
    }

    private void execute(Dx12CommandEncoderBackend encoder, Minecraft minecraft, ClientLevel level,
                         Dx12GpuTexture color, Dx12GpuTexture depth, int width, int height,
                         CameraRenderState camera, GameRenderState renderState,
                         LevelRenderState levelState) {
        long ctx = encoder.nativeHandle();
        Dx12Config config = Dx12Config.getInstance();
        int quality = Mth.clamp(config.getLodQuality(), 0, 2);
        int base = quality == 0 ? 16 : quality == 1 ? 8 : 4;
        int radiusBlocks = Mth.clamp(config.getLodDistance() * 16, 256,
            LodRenderConstants.MAX_RADIUS_BLOCKS);
        int geomRadius = Math.min(radiusBlocks,
            Math.max(256, Math.round(LodRenderConstants.LOD_GEOMETRY_RADIUS_BLOCKS)));

        int cameraBlockX = Mth.floor(camera.pos.x);
        int cameraBlockZ = Mth.floor(camera.pos.z);
        int snap = Math.max(base, 64);
        int snapCenterX = Math.floorDiv(cameraBlockX, snap) * snap;
        int snapCenterZ = Math.floorDiv(cameraBlockZ, snap) * snap;

        int renderDistance = Math.max(2, minecraft.options.renderDistance().get());
        int cameraChunkX = Math.floorDiv(cameraBlockX, 16);
        int cameraChunkZ = Math.floorDiv(cameraBlockZ, 16);
        int vanillaMinX = (cameraChunkX - renderDistance) * 16;
        int vanillaMaxX = (cameraChunkX + renderDistance + 1) * 16;
        int vanillaMinZ = (cameraChunkZ - renderDistance) * 16;
        int vanillaMaxZ = (cameraChunkZ + renderDistance + 1) * 16;
        float vanillaInner = (renderDistance + 1) * 16.0f;

        this.voxelStore.refreshLiveInnerChunks(level, cameraChunkX, cameraChunkZ, renderDistance);

        int voxelRadius = Math.min(LodRenderConstants.VOXEL_RADIUS_BLOCKS, radiusBlocks);
        if (quality >= 2) {
            voxelRadius = Math.min(voxelRadius,
                Math.max(384, Math.min(1024, config.getLodNearDetail())));
        }
        voxelRadius = (voxelRadius >> 6) << 6;
        if (voxelRadius <= vanillaInner) {
            voxelRadius = 0;
        }
        LodVoxelUpdater.updateVoxelMesh(this.voxelStore, ctx, cameraBlockX, cameraBlockZ,
            voxelRadius, renderDistance, geomRadius, level.getMinY(), level.getMaxY());
        this.voxelDiag.logIfDue(this.voxelStore, this.coverageMask, this.heightfield,
            this.lodCpuMs, voxelRadius, camera.cullFrustum);

        int maxLag = Math.max(64, geomRadius / 4);
        int centerX;
        int centerZ;
        if (this.voxelStore.voxelFaceCount > 0
            && Math.abs(cameraBlockX - this.voxelStore.voxelDrawnCenterX) <= maxLag
            && Math.abs(cameraBlockZ - this.voxelStore.voxelDrawnCenterZ) <= maxLag) {
            centerX = this.voxelStore.voxelDrawnCenterX;
            centerZ = this.voxelStore.voxelDrawnCenterZ;
        } else {
            centerX = snapCenterX;
            centerZ = snapCenterZ;
        }
        int fineStart = Math.max(0, (int) vanillaInner - 16);
        int voxelMinX = this.voxelStore.voxelMaxBlockX > this.voxelStore.voxelMinBlockX
            ? this.voxelStore.voxelMinBlockX - centerX : 1;
        int voxelMaxX = this.voxelStore.voxelMaxBlockX > this.voxelStore.voxelMinBlockX
            ? this.voxelStore.voxelMaxBlockX - centerX : 0;
        int voxelMinZ = this.voxelStore.voxelMaxBlockZ > this.voxelStore.voxelMinBlockZ
            ? this.voxelStore.voxelMinBlockZ - centerZ : 1;
        int voxelMaxZ = this.voxelStore.voxelMaxBlockZ > this.voxelStore.voxelMinBlockZ
            ? this.voxelStore.voxelMaxBlockZ - centerZ : 0;

        this.heightfield.updateIfNeeded(ctx, level, centerX, centerZ, radiusBlocks, geomRadius,
            base, vanillaInner, vanillaInner, false, fineStart,
            vanillaMinX, vanillaMaxX, vanillaMinZ, vanillaMaxZ,
            voxelMinX, voxelMaxX, voxelMinZ, voxelMaxZ,
            cameraBlockX, cameraBlockZ,
            this.voxelStore.voxelFaceCount, this.voxelStore.voxelCoverRadius);

        boolean hasHeightfield = this.heightfield.hasHeightfield();
        long pipeline = this.pipelines.pipelineFor(color.getFormat().ordinal());
        if (pipeline == 0L) {
            return;
        }

        float far = Math.max(camera.depthFar, radiusBlocks * 1.6f);
        float zNear = 0.05f;
        float seamDistance = Math.max(vanillaInner, zNear * 4.0f);
        float depthScale = zNear * Mth.clamp((camera.depthFar - seamDistance) / camera.depthFar,
            0.2f, 1.0f);
        Matrix4f projection = this.projectionScratch.setPerspective(
            LodUniforms.fovY(camera.projectionMatrix),
            LodUniforms.aspect(camera.projectionMatrix), zNear, far, true);
        projection.m22(0.0f);
        projection.m32(depthScale);
        float[] viewProj = this.viewProjScratch;
        Dx12ShaderPackRenderer.applyCameraBob(projection, camera, renderState)
            .mul(camera.viewRotationMatrix)
            .get(viewProj);

        float fogFar = LodVoxelUpdater.updateFogRadius(this.voxelStore, geomRadius);
        float fogStart = fogFar * 0.95f;
        float fogEnd = fogFar;
        int seaLevel = level.getSeaLevel();
        int uniformOffset = (LodRenderConstants.HEIGHTFIELD_ENABLED && hasHeightfield)
            ? this.uniforms.writeUniforms(viewProj, camera, renderState, levelState,
                fogStart, fogEnd, centerX, centerZ, seaLevel)
            : 0;
        long voxelAtlas = ensureVoxelAtlasView(encoder, minecraft);
        long maskHandle = this.coverageMask.ensureCoverageMask(depth, width, height);
        if (maskHandle == 0L) {
            return;
        }
        this.coverageMask.renderCoverageMask(ctx, width, height, this.uniforms);

        this.voxelPass.renderPasses(ctx, config, this.voxelStore, this.heightfield,
            this.pipelines, this.uniforms, this.coverageMask, color, depth, width, height,
            pipeline, uniformOffset, hasHeightfield, camera, renderState, levelState,
            seaLevel, viewProj, fogStart, fogEnd, maskHandle, voxelAtlas);
    }

    /** 取得体素 LOD 用的图集 SRV（复用包私有 {@link LodMipAtlas}）。 */
    private long ensureVoxelAtlasView(Dx12CommandEncoderBackend encoder, Minecraft minecraft) {
        try {
            TextureAtlas atlas = minecraft.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
            GpuTexture source = atlas.getTexture();
            if (source == null) {
                return 0L;
            }
            if (this.voxelAtlasMipView != null && !this.voxelAtlasMipView.isClosed()
                && this.voxelAtlasSource == source) {
                return this.voxelAtlasMipView.handle();
            }
            closeVoxelAtlas();
            LodMipAtlas.Result built = LodMipAtlas.ensure(encoder, atlas);
            if (built == null) {
                return 0L;
            }
            this.voxelAtlasSource = source;
            this.voxelAtlasMipTexture = built.texture();
            this.voxelAtlasMipView = built.view();
            if (!this.voxelAtlasViewLogged) {
                this.voxelAtlasViewLogged = true;
                LOGGER.info("[lod] 体素图集 SRV 已绑定：{}x{} mips={}", source.getWidth(0),
                    source.getHeight(0), this.voxelAtlasMipView.mipLevels());
            }
            return this.voxelAtlasMipView.handle();
        } catch (Throwable t) {
            if (!this.voxelAtlasErrorLogged) {
                this.voxelAtlasErrorLogged = true;
                LOGGER.warn("[lod] 体素图集 SRV 获取失败", t);
            }
        }
        return 0L;
    }

    private void closeVoxelAtlas() {
        if (this.voxelAtlasMipView != null) {
            try {
                this.voxelAtlasMipView.close();
            } catch (Throwable ignored) {
            }
            this.voxelAtlasMipView = null;
        }
        if (this.voxelAtlasMipTexture != null) {
            try {
                this.voxelAtlasMipTexture.close();
            } catch (Throwable ignored) {
            }
            this.voxelAtlasMipTexture = null;
        }
        this.voxelAtlasSource = null;
    }
}
