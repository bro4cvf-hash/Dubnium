package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;

/**
 * Lazily converts MC 26.3 reverse-Z {@code scene_depth} into OpenGL {@code [0, 1]}
 * {@code depthtex0} / {@code depthtex1} ({@code R32_FLOAT}) for Iris-compatible passes.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackDepthConverter {
    private static final String DEPTH_CONVERT_PS = """
        Texture2D<float> SceneDepth : register(t0);
        struct PSInput { float4 position : SV_POSITION; float2 uv : TEXCOORD0; };
        float main(PSInput input) : SV_TARGET
        {
            float dRev = SceneDepth.Load(int3(input.position.xy, 0));
            if (dRev <= 1.0e-7) return 1.0;
            // PassParams: x = near, y = far, z = (m22 == 0 ? 1 : 0)
            float dGl = 1.0 - dRev;
            if (PassParams.z > 0.5 && PassParams.y > PassParams.x)
            {
                dGl = saturate((PassParams.y / (PassParams.y - PassParams.x)) * (1.0 - dRev));
            }
            return dGl;
        }
        """;

    private ShaderPackRendererTypes.Intermediate depthTex0;
    private ShaderPackRendererTypes.Intermediate depthTex1;
    private boolean depthTex1Valid;

    void ensureTargets(int width, int height, boolean needDepth1) {
        this.depthTex0 = ensureTarget(this.depthTex0, "shaderpack depthtex0", width, height);
        if (needDepth1) {
            this.depthTex1 = ensureTarget(this.depthTex1, "shaderpack depthtex1", width, height);
        }
    }

    private static ShaderPackRendererTypes.Intermediate ensureTarget(
        ShaderPackRendererTypes.Intermediate current, String label, int width, int height) {
        if (current != null && current.width() == width && current.height() == height) {
            return current;
        }
        if (current != null) {
            current.close();
        }
        Dx12GpuTexture texture = new Dx12GpuTexture(
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
            label, GpuFormat.R32_FLOAT, width, height, 1, 1);
        Dx12GpuTextureView view = new Dx12GpuTextureView(texture, 0, 1);
        return new ShaderPackRendererTypes.Intermediate(texture, view, width, height);
    }

    void convert(long ctx, ShaderPack pack, Dx12GpuTexture sceneDepth,
                 Dx12GpuTextureView sceneDepthView, int width, int height,
                 boolean needDepth1, Minecraft minecraft, long uniformHandle,
                 int passIndex, long frameIndex, float deltaSeconds,
                 ShaderPackRendererPipelines pipelines,
                 ShaderPackRendererUniforms uniforms) {
        ensureTargets(width, height, needDepth1);
        long pipeline = pipelines.customPipeline("__depthtex_convert__",
            ShaderPackRendererShaders.FULLSCREEN_VS, DEPTH_CONVERT_PS,
            new int[]{GpuFormat.R32_FLOAT.ordinal()}, new int[]{3});
        if (pipeline == 0L) {
            return;
        }
        float[] params = buildDepthParams(minecraft);
        int offset = uniforms.writeUniforms(pack, width, height, minecraft, params,
            passIndex, frameIndex, deltaSeconds);
        runConvertPass(ctx, this.depthTex0.texture().handle(), pipeline,
            sceneDepth, sceneDepthView, uniformHandle, offset, width, height);
        if (needDepth1 && this.depthTex1 != null) {
            runConvertPass(ctx, this.depthTex1.texture().handle(), pipeline,
                sceneDepth, sceneDepthView, uniformHandle, offset, width, height);
            this.depthTex1Valid = true;
        }
    }

    /** Hook for capturing an opaque-only depth snapshot into {@code depthtex1}. */
    void captureOpaqueDepth(long ctx, long depthTexHandle, int width, int height) {
        if (depthTexHandle == 0L || width <= 0 || height <= 0) {
            return;
        }
        this.depthTex1 = ensureTarget(this.depthTex1, "shaderpack depthtex1", width, height);
        this.depthTex1Valid = false;
        // Native copy hook can overwrite depthtex1 prior to translucent rendering.
    }

    private static void runConvertPass(long ctx, long dstHandle, long pipeline,
                                       Dx12GpuTexture sceneDepth, Dx12GpuTextureView sceneDepthView,
                                       long uniformHandle, int offset, int width, int height) {
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{dstHandle},
            new int[]{0}, new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, pipeline, false);
            ShaderPackRendererPipelines.pushDescriptors(ctx,
                List.of(new ShaderPackRendererTypes.Dx12TextureRef(
                    sceneDepth, sceneDepthView, sceneDepth.getFormat().ordinal(), 3)),
                uniformHandle, offset);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
    }

    private static float[] buildDepthParams(Minecraft minecraft) {
        float near = 0.05f;
        float far = 256.0f;
        float m22Zero = 0.0f;
        if (minecraft != null && minecraft.options != null) {
            far = Math.max(16.0f, minecraft.options.renderDistance().get() * 16.0f * 4.0f);
        }
        if (minecraft != null && minecraft.gameRenderer != null) {
            var renderState = minecraft.gameRenderer.gameRenderState();
            var levelState = renderState == null ? null : renderState.levelRenderState;
            var camera = levelState == null ? null : levelState.cameraRenderState;
            if (camera != null && camera.projectionMatrix != null
                && Math.abs(camera.projectionMatrix.m22()) < 1.0e-6f) {
                m22Zero = 1.0f;
            }
        }
        return new float[]{near, far, m22Zero, 0.0f};
    }

    ShaderPackRendererTypes.Dx12TextureRef depthtex0Ref() {
        return this.depthTex0 == null ? null : new ShaderPackRendererTypes.Dx12TextureRef(
            this.depthTex0.texture(), this.depthTex0.view(), GpuFormat.R32_FLOAT.ordinal(), 10);
    }

    ShaderPackRendererTypes.Dx12TextureRef depthtex1Ref() {
        ShaderPackRendererTypes.Intermediate src = (this.depthTex1Valid && this.depthTex1 != null)
            ? this.depthTex1 : this.depthTex0;
        return src == null ? null : new ShaderPackRendererTypes.Dx12TextureRef(
            src.texture(), src.view(), GpuFormat.R32_FLOAT.ordinal(), 10);
    }

    void clear() {
        if (this.depthTex0 != null) {
            this.depthTex0.close();
            this.depthTex0 = null;
        }
        if (this.depthTex1 != null) {
            this.depthTex1.close();
            this.depthTex1 = null;
        }
        this.depthTex1Valid = false;
    }
}
