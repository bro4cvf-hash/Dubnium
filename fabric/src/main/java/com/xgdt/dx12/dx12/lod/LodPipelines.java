package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.dx12.Dx12Native;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Graphics pipeline creation and format-keyed caching for heightfield, voxel,
 * glass voxel, and coverage mask passes extracted from {@code Dx12LodRenderer}.
 */
public final class LodPipelines {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private final Map<Integer, Long> pipelines = new HashMap<>();
    private final Map<Integer, Long> voxelPipelines = new HashMap<>();
    private final Map<Integer, Long> voxelGlassPipelines = new HashMap<>();
    private int lastPipelineFormat = -1;
    private long lastPipelineHandle;
    private int lastVoxelPipelineFormat = -1;
    private long lastVoxelPipelineHandle;
    private int lastVoxelGlassPipelineFormat = -1;
    private long lastVoxelGlassPipelineHandle;

    public long pipelineFor(int colorFormat) {
        if (colorFormat == this.lastPipelineFormat) {
            return this.lastPipelineHandle;
        }
        Long cached = this.pipelines.get(colorFormat);
        long handle;
        if (cached != null) {
            handle = cached;
        } else {
            handle = createPipeline(colorFormat);
            this.pipelines.put(colorFormat, handle);
            if (handle == 0L) {
                LOGGER.error("[lod] LOD 管线创建失败（颜色格式 ordinal={}）", colorFormat);
            }
        }
        this.lastPipelineFormat = colorFormat;
        this.lastPipelineHandle = handle;
        return handle;
    }

    public long voxelPipelineFor(int colorFormat) {
        if (colorFormat == this.lastVoxelPipelineFormat) {
            return this.lastVoxelPipelineHandle;
        }
        Long cached = this.voxelPipelines.get(colorFormat);
        long handle;
        if (cached != null) {
            handle = cached;
        } else {
            handle = createVoxelPipeline(colorFormat, false);
            this.voxelPipelines.put(colorFormat, handle);
            if (handle == 0L) {
                LOGGER.error("[lod] 体素 LOD 管线创建失败（颜色格式 ordinal={}）", colorFormat);
            }
        }
        this.lastVoxelPipelineFormat = colorFormat;
        this.lastVoxelPipelineHandle = handle;
        return handle;
    }

    public long voxelGlassPipelineFor(int colorFormat) {
        if (colorFormat == this.lastVoxelGlassPipelineFormat) {
            return this.lastVoxelGlassPipelineHandle;
        }
        Long cached = this.voxelGlassPipelines.get(colorFormat);
        long handle;
        if (cached != null) {
            handle = cached;
        } else {
            handle = createVoxelPipeline(colorFormat, true);
            this.voxelGlassPipelines.put(colorFormat, handle);
            if (handle == 0L) {
                LOGGER.error("[lod] 玻璃体素管线创建失败（颜色格式 ordinal={}）", colorFormat);
            }
        }
        this.lastVoxelGlassPipelineFormat = colorFormat;
        this.lastVoxelGlassPipelineHandle = handle;
        return handle;
    }

    public static long createPipeline(int colorFormat) {
        byte[] vs = (LodShadersCore.UNIFORM_HEADER + LodShadersCore.VERTEX_SHADER)
            .getBytes(StandardCharsets.UTF_8);
        byte[] ps = (LodShadersCore.UNIFORM_HEADER + LodShadersCore.PIXEL_SHADER)
            .getBytes(StandardCharsets.UTF_8);
        String[] semantics = {"POSITION", "COLOR"};

        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;
        size += 1 + 14;
        size += 4 + 1 + 4;
        size += 4 + 24 * 2;
        size += 4;
        for (String semantic : semantics) {
            size += 4 + semantic.length();
        }
        size += 4 + 2;

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);

        desc.putInt(1);
        desc.putInt(colorFormat);
        desc.put((byte) 0x0F);
        desc.put((byte) 0);
        for (int i = 0; i < 6; i++) {
            desc.put((byte) 0);
        }

        desc.put((byte) 1);
        desc.putInt(51);
        desc.put((byte) 1);
        desc.put((byte) 5);
        desc.putFloat(0.0f);
        desc.putFloat(0.0f);

        desc.putInt(4);
        desc.put((byte) 0);
        desc.putInt(0);

        desc.putInt(2);
        desc.putInt(0);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.FORMAT_POSITION);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.VERTEX_STRIDE);
        desc.putInt(0);
        desc.putInt(1);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.FORMAT_COLOR);
        desc.putInt(12);
        desc.putInt(LodRenderConstants.VERTEX_STRIDE);
        desc.putInt(0);

        desc.putInt(semantics.length);
        for (String semantic : semantics) {
            byte[] bytes = semantic.getBytes(StandardCharsets.UTF_8);
            desc.putInt(bytes.length);
            desc.put(bytes);
        }

        desc.putInt(1);
        desc.put((byte) 0);
        desc.put((byte) 0);

        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }

    public static long createVoxelPipeline(int colorFormat, boolean blend) {
        byte[] vs = (LodShadersCore.UNIFORM_HEADER + LodShadersVoxel.VOXEL_VERTEX_SHADER)
            .getBytes(StandardCharsets.UTF_8);
        byte[] ps = (LodShadersCore.UNIFORM_HEADER + LodShadersVoxel.VOXEL_PIXEL_SHADER)
            .getBytes(StandardCharsets.UTF_8);
        String[] semantics = {"POSITION", "COLOR", "TEXCOORD0", "TEXCOORD1"};

        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;
        size += 1 + 14;
        size += 4 + 1 + 4;
        size += 4 + 24 * 4;
        size += 4;
        for (String semantic : semantics) {
            size += 4 + semantic.length();
        }
        size += 4 + 3 * 2;

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);

        desc.putInt(1);
        desc.putInt(colorFormat);
        desc.put((byte) 0x0F);
        desc.put((byte) (blend ? 1 : 0));
        if (blend) {
            desc.put((byte) 11);
            desc.put((byte) 9);
            desc.put((byte) 0);
            desc.put((byte) 4);
            desc.put((byte) 9);
            desc.put((byte) 0);
        } else {
            for (int i = 0; i < 6; i++) {
                desc.put((byte) 0);
            }
        }

        desc.put((byte) 1);
        desc.putInt(51);
        desc.put((byte) (blend ? 0 : 1));
        desc.put((byte) 5);
        desc.putFloat(0.0f);
        desc.putFloat(0.0f);

        desc.putInt(4);
        desc.put((byte) 0);
        desc.putInt(0);

        int stride = LodRenderConstants.VOXEL_VERTEX_STRIDE;
        desc.putInt(4);
        desc.putInt(0);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.FORMAT_POSITION);
        desc.putInt(0);
        desc.putInt(stride);
        desc.putInt(0);
        desc.putInt(1);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.FORMAT_COLOR);
        desc.putInt(12);
        desc.putInt(stride);
        desc.putInt(0);
        desc.putInt(2);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.FORMAT_UV16);
        desc.putInt(16);
        desc.putInt(stride);
        desc.putInt(0);
        desc.putInt(3);
        desc.putInt(0);
        desc.putInt(LodRenderConstants.FORMAT_RECT);
        desc.putInt(20);
        desc.putInt(stride);
        desc.putInt(0);

        desc.putInt(semantics.length);
        for (String semantic : semantics) {
            byte[] bytes = semantic.getBytes(StandardCharsets.UTF_8);
            desc.putInt(bytes.length);
            desc.put(bytes);
        }

        desc.putInt(3);
        desc.put((byte) 0);
        desc.put((byte) 0);
        desc.put((byte) 4);
        desc.put((byte) 0);
        desc.put((byte) 4);
        desc.put((byte) 1);

        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }

    /** 覆盖遮罩管线：全屏三角形 + CBV b0 + 深度 SRV t0（线性/CLAMP 静态采样器）。 */
    public static long createCoverageMaskPipeline() {
        byte[] vs = (LodShadersCore.UNIFORM_HEADER + LodShadersCore.COVERAGE_MASK_VS)
            .getBytes(StandardCharsets.UTF_8);
        byte[] ps = (LodShadersCore.UNIFORM_HEADER + LodShadersCore.COVERAGE_MASK_PS)
            .getBytes(StandardCharsets.UTF_8);
        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;
        size += 1;
        size += 4 + 1 + 4;
        size += 4;
        size += 4;
        size += 4 + 2 * 2;
        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);
        desc.putInt(1);
        desc.putInt(0);
        desc.put((byte) 0x0F);
        desc.put((byte) 0);
        for (int i = 0; i < 6; i++) {
            desc.put((byte) 0);
        }
        desc.put((byte) 0);
        desc.putInt(4);
        desc.put((byte) 0);
        desc.putInt(0);
        desc.putInt(0);
        desc.putInt(0);
        desc.putInt(2);
        desc.put((byte) 0);
        desc.put((byte) 0);
        desc.put((byte) 3);
        desc.put((byte) 0);
        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }
}
