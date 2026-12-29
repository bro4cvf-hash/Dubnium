package com.xgdt.dx12.dx12.lod;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.joml.Vector4f;

/**
 * Uniform ring buffer management and descriptor push helpers extracted from
 * {@code Dx12LodRenderer}.
 */
public final class LodUniforms {
    private static final int[] UNIFORM_DESC_TYPES = {0};
    private static final long[] UNIFORM_DESC_LENGTHS = {LodRenderConstants.UNIFORM_DATA_BYTES};
    private static final int[] UNIFORM_DESC_TEXEL_FORMATS = {0};
    private static final long[] UNIFORM_DESC_VIEWS = {0L};
    private static final int[] VOXEL_DESC_TYPES = {0, 3, 3};
    private static final long[] VOXEL_DESC_LENGTHS = {
        LodRenderConstants.UNIFORM_DATA_BYTES, 0L, 0L
    };
    private static final int[] VOXEL_DESC_TEXEL_FORMATS = {0, 0, 0};

    private final long[] uniformDescBuffers = new long[1];
    private final long[] uniformDescOffsets = new long[1];
    private final long[] voxelDescBuffers = new long[3];
    private final long[] voxelDescOffsets = new long[3];
    private final long[] voxelDescViews = new long[3];

    private Dx12GpuBuffer uniformBuffer;
    private GpuBufferSlice.MappedView uniformView;
    private ByteBuffer uniformMapped;
    private int uniformSlotIndex;

    public long bufferHandle() {
        return this.uniformBuffer.handle();
    }

    public void ensureUniformBuffer() {
        if (this.uniformBuffer != null && !this.uniformBuffer.isClosed()) {
            return;
        }
        long bytes = (long) LodRenderConstants.UNIFORM_SLOT * LodRenderConstants.UNIFORM_RING;
        this.uniformBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, bytes);
        this.uniformView = this.uniformBuffer.map(0L, bytes, false, true);
        this.uniformMapped = this.uniformView.data();
        this.uniformMapped.order(ByteOrder.LITTLE_ENDIAN);
    }

    public int writeUniforms(float[] viewProj, CameraRenderState camera, GameRenderState gameState,
                             LevelRenderState levelState, float fogStart, float fogEnd,
                             int centerX, int centerZ, int seaLevel) {
        ensureUniformBuffer();
        int offset = (this.uniformSlotIndex++ % LodRenderConstants.UNIFORM_RING)
            * LodRenderConstants.UNIFORM_SLOT;
        ByteBuffer buffer = this.uniformMapped;
        buffer.order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < 16; i++) {
            buffer.putFloat(offset + i * 4, viewProj[i]);
        }
        buffer.putFloat(offset + 64, (float) (camera.pos.x - centerX));
        buffer.putFloat(offset + 68, (float) camera.pos.y);
        buffer.putFloat(offset + 72, (float) (camera.pos.z - centerZ));
        buffer.putFloat(offset + 76, 1.0f);

        buffer.putFloat(offset + 80, fogStart);
        buffer.putFloat(offset + 84, fogEnd);
        buffer.putFloat(offset + 88, worldBrightness(gameState, levelState));
        buffer.putFloat(offset + 92, 0.0f);

        SkyRenderState sky = levelState == null ? null : levelState.skyRenderState;
        float fogR = ((0x8090C0 >> 16) & 0xFF) / 255.0f;
        float fogG = ((0x8090C0 >> 8) & 0xFF) / 255.0f;
        float fogB = (0x8090C0 & 0xFF) / 255.0f;
        if (sky != null && sky.skyColor != null) {
            fogR = sky.skyColor.x();
            fogG = sky.skyColor.y();
            fogB = sky.skyColor.z();
        }
        Vector4f vanillaFog = camera == null || camera.fogData == null ? null : camera.fogData.color;
        if (vanillaFog != null && vanillaFog.w() > 0.0f) {
            fogR = vanillaFog.x();
            fogG = vanillaFog.y();
            fogB = vanillaFog.z();
        }
        buffer.putFloat(offset + 96, fogR);
        buffer.putFloat(offset + 100, fogG);
        buffer.putFloat(offset + 104, fogB);
        buffer.putFloat(offset + 108, 1.0f);

        float tintR = 1.0f;
        float tintG = 1.0f;
        float tintB = 1.0f;
        LightmapRenderState lightmap = gameState == null ? null : gameState.lightmapRenderState;
        if (lightmap != null && lightmap.skyLightColor != null) {
            Vector3fc color = lightmap.skyLightColor;
            tintR = 1.0f + (color.x() - 1.0f) * LodRenderConstants.SKY_TINT_STRENGTH;
            tintG = 1.0f + (color.y() - 1.0f) * LodRenderConstants.SKY_TINT_STRENGTH;
            tintB = 1.0f + (color.z() - 1.0f) * LodRenderConstants.SKY_TINT_STRENGTH;
        }
        buffer.putFloat(offset + 112, tintR);
        buffer.putFloat(offset + 116, tintG);
        buffer.putFloat(offset + 120, tintB);
        buffer.putFloat(offset + 124, 1.0f);

        buffer.putFloat(offset + 128, (float) seaLevel);
        buffer.putFloat(offset + 132, 0.0f);
        buffer.putFloat(offset + 136, 0.0f);
        buffer.putFloat(offset + 140, (float) Dx12Config.getInstance().getLodDebug());

        buffer.putFloat(offset + 144, 0.35f);
        buffer.putFloat(offset + 148, 0.85f);
        buffer.putFloat(offset + 152, 0.0f);
        buffer.putFloat(offset + 156, 0.0f);
        return offset;
    }

    public static float worldBrightness(GameRenderState gameState, LevelRenderState levelState) {
        LightmapRenderState lightmap = gameState == null ? null : gameState.lightmapRenderState;
        if (lightmap != null && lightmap.skyFactor > 0.0f) {
            return Math.min(1.0f, Math.max(LodRenderConstants.MIN_BRIGHTNESS, lightmap.skyFactor));
        }
        SkyRenderState sky = levelState == null ? null : levelState.skyRenderState;
        float r = ((0x8090C0 >> 16) & 0xFF) / 255.0f;
        float g = ((0x8090C0 >> 8) & 0xFF) / 255.0f;
        float b = (0x8090C0 & 0xFF) / 255.0f;
        if (sky != null && sky.skyColor != null) {
            r = sky.skyColor.x();
            g = sky.skyColor.y();
            b = sky.skyColor.z();
        }
        float luma = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        return Math.min(1.0f, Math.max(LodRenderConstants.MIN_BRIGHTNESS, luma));
    }

    public void pushUniform(long ctx, int offset) {
        this.uniformDescBuffers[0] = this.uniformBuffer.handle();
        this.uniformDescOffsets[0] = offset;
        if (!Dx12Native.dx12PushDescriptors(ctx, UNIFORM_DESC_TYPES,
            this.uniformDescBuffers, this.uniformDescOffsets,
            UNIFORM_DESC_LENGTHS, UNIFORM_DESC_TEXEL_FORMATS, UNIFORM_DESC_VIEWS)) {
            throw new IllegalStateException("dx12PushDescriptors 失败");
        }
    }

    public void pushVoxelTexture(long ctx, int uniformOffset, long atlasViewHandle,
                                 long maskViewHandle) {
        long atlas = atlasViewHandle != 0L ? atlasViewHandle : maskViewHandle;
        this.voxelDescBuffers[0] = this.uniformBuffer.handle();
        this.voxelDescOffsets[0] = uniformOffset;
        this.voxelDescViews[1] = atlas;
        this.voxelDescViews[2] = maskViewHandle;
        if (!Dx12Native.dx12PushDescriptors(ctx,
            VOXEL_DESC_TYPES,
            this.voxelDescBuffers,
            this.voxelDescOffsets,
            VOXEL_DESC_LENGTHS,
            VOXEL_DESC_TEXEL_FORMATS,
            this.voxelDescViews)) {
            throw new IllegalStateException("体素 LOD 描述符推送失败");
        }
    }

    public void pushVoxelNoTexture(long ctx, int uniformOffset, long maskViewHandle) {
        this.voxelDescBuffers[0] = this.uniformBuffer.handle();
        this.voxelDescOffsets[0] = uniformOffset;
        this.voxelDescViews[1] = maskViewHandle;
        this.voxelDescViews[2] = maskViewHandle;
        if (!Dx12Native.dx12PushDescriptors(ctx,
            VOXEL_DESC_TYPES,
            this.voxelDescBuffers,
            this.voxelDescOffsets,
            VOXEL_DESC_LENGTHS,
            VOXEL_DESC_TEXEL_FORMATS,
            this.voxelDescViews)) {
            throw new IllegalStateException("体素 LOD 描述符推送失败（无纹理）");
        }
    }

    public static float fovY(Matrix4f projection) {
        float m11 = projection.m11();
        return Math.abs(m11) < 1.0e-6f ? (float) (Math.PI / 2.0)
            : 2.0f * (float) Math.atan(1.0 / m11);
    }

    public static float aspect(Matrix4f projection) {
        float m00 = projection.m00();
        float m11 = projection.m11();
        if (Math.abs(m00) < 1.0e-6f || Math.abs(m11) < 1.0e-6f) {
            return 1.0f;
        }
        return m11 / m00;
    }
}
