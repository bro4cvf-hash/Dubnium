package com.xgdt.dx12.dx12.lod;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Native;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * R8 vanilla depth coverage mask (stencil equivalent for D32_FLOAT main depth)
 * extracted from {@code Dx12LodRenderer}.
 */
public final class LodCoverageMask {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private static final int[] PASS_LOAD_OP_LOAD = {0};
    private static final byte[] PASS_CLEAR_COLOR = {1};
    private static final float[] MASK_CLEAR_WHITE = {1.0f, 1.0f, 1.0f, 1.0f};
    private static final int[] MASK_DESC_TYPES = {0, 3};
    private static final long[] MASK_DESC_OFFSETS = {0L, 0L};
    private static final long[] MASK_DESC_LENGTHS = {LodRenderConstants.UNIFORM_DATA_BYTES, 0L};
    private static final int[] MASK_DESC_TEXEL_FORMATS = {0, 0};

    private final long[] passColorHandles = new long[1];
    private final long[] maskDescBuffers = new long[2];
    private final long[] maskDescViews = new long[2];

    private Dx12GpuTexture coverageMaskTexture;
    private Dx12GpuTextureView coverageMaskView;
    private int coverageMaskWidth;
    private int coverageMaskHeight;
    private Dx12GpuTexture coverageDepthSource;
    private Dx12GpuTextureView coverageDepthView;
    private long coverageMaskPipeline;
    private boolean coverageMaskLogged;

    public Dx12GpuTextureView depthView() {
        return this.coverageDepthView;
    }

    public boolean hasPipeline() {
        return this.coverageMaskPipeline != 0L;
    }

    /**
     * 取得（必要时重建）原版深度覆盖遮罩及其深度 SRV。
     */
    public long ensureCoverageMask(Dx12GpuTexture depth, int width, int height) {
        if (this.coverageMaskTexture == null || this.coverageMaskWidth != width
            || this.coverageMaskHeight != height) {
            closeCoverageMask();
            try {
                this.coverageMaskTexture = new Dx12GpuTexture(
                    GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING,
                    "gl4dx12 lod coverage mask", GpuFormat.R8_UNORM, width, height, 1, 1);
                this.coverageMaskView = new Dx12GpuTextureView(this.coverageMaskTexture, 0, 1);
                this.coverageMaskWidth = width;
                this.coverageMaskHeight = height;
                if (!this.coverageMaskLogged) {
                    this.coverageMaskLogged = true;
                    LOGGER.info("[lod] 原版覆盖遮罩已启用：{}x{} R8_UNORM（像素级接缝）",
                        width, height);
                }
            } catch (Throwable t) {
                LOGGER.error("[lod] 原版覆盖遮罩创建失败，本帧跳过体素 LOD", t);
                closeCoverageMask();
                return 0L;
            }
        }
        if (this.coverageDepthView == null || this.coverageDepthView.isClosed()
            || this.coverageDepthSource != depth) {
            if (this.coverageDepthView != null) {
                try {
                    this.coverageDepthView.close();
                } catch (Throwable ignored) {
                }
                this.coverageDepthView = null;
            }
            try {
                this.coverageDepthView = new Dx12GpuTextureView(depth, 0, 1);
                this.coverageDepthSource = depth;
            } catch (Throwable t) {
                LOGGER.error("[lod] 原版深度 SRV 创建失败，本帧跳过体素 LOD", t);
                this.coverageDepthSource = null;
                return 0L;
            }
        }
        if (this.coverageMaskPipeline == 0L) {
            this.coverageMaskPipeline = LodPipelines.createCoverageMaskPipeline();
            if (this.coverageMaskPipeline == 0L) {
                LOGGER.error("[lod] 原版覆盖遮罩管线创建失败，本帧跳过体素 LOD");
                return 0L;
            }
        }
        return this.coverageMaskView.handle();
    }

    /** 全屏采样原版深度，写 R8 覆盖遮罩（原版已画=0，允许 LOD=1）。 */
    public void renderCoverageMask(long ctx, int width, int height, LodUniforms uniforms) {
        long mask = this.coverageMaskTexture == null ? 0L : this.coverageMaskTexture.handle();
        long depthView = this.coverageDepthView == null ? 0L : this.coverageDepthView.handle();
        if (mask == 0L || depthView == 0L || this.coverageMaskPipeline == 0L) {
            return;
        }
        uniforms.ensureUniformBuffer();
        this.passColorHandles[0] = mask;
        Dx12Native.dx12BeginRenderPass(ctx, this.passColorHandles, PASS_LOAD_OP_LOAD,
            PASS_CLEAR_COLOR, MASK_CLEAR_WHITE, 0L, 0, (byte) 0, 0.0,
            0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, this.coverageMaskPipeline, true);
            this.maskDescBuffers[0] = uniforms.bufferHandle();
            this.maskDescBuffers[1] = 0L;
            this.maskDescViews[0] = 0L;
            this.maskDescViews[1] = depthView;
            if (!Dx12Native.dx12PushDescriptors(ctx,
                MASK_DESC_TYPES,
                this.maskDescBuffers,
                MASK_DESC_OFFSETS,
                MASK_DESC_LENGTHS,
                MASK_DESC_TEXEL_FORMATS,
                this.maskDescViews)) {
                throw new IllegalStateException("原版覆盖遮罩描述符推送失败");
            }
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
    }

    private void closeCoverageMask() {
        if (this.coverageMaskView != null) {
            try {
                this.coverageMaskView.close();
            } catch (Throwable ignored) {
            }
            this.coverageMaskView = null;
        }
        if (this.coverageMaskTexture != null) {
            try {
                this.coverageMaskTexture.close();
            } catch (Throwable ignored) {
            }
            this.coverageMaskTexture = null;
        }
        this.coverageMaskWidth = 0;
        this.coverageMaskHeight = 0;
    }
}
