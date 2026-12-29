package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuWeatherNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.weather.GpuWeatherConfig;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts {@link WeatherEffectRenderer#render} and renders rain/snow columns via
 * {@link Dx12GpuWeatherNative} using a single reusable direct staging buffer.
 *
 * <p>Binary layout for {@code GpuWeatherColumn} (32B, little-endian):
 * {@code float x, z, yMin, yMax, uOffset, vOffset; int color; int flags;}.
 */
@Mixin(WeatherEffectRenderer.class)
public class WeatherEffectRendererGpuMixin {

    @Unique
    private static final int DX12_COLUMN_BYTES = 32;

    @Unique
    private static final int DX12_FRAME_UNIFORMS_BYTES = 256;

    @Unique
    private static final Identifier DX12_RAIN_LOCATION =
        Identifier.withDefaultNamespace("textures/environment/rain.png");

    @Unique
    private static final Identifier DX12_SNOW_LOCATION =
        Identifier.withDefaultNamespace("textures/environment/snow.png");

    @Unique
    private static final Matrix4f DX12_VIEW_PROJ = new Matrix4f();

    @Unique
    private static final FrustumIntersection DX12_WEATHER_FRUSTUM = new FrustumIntersection();

    @Unique
    private static final ByteBuffer DX12_FRAME_UNIFORMS =
        ByteBuffer.allocateDirect(DX12_FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    @Unique
    private static ByteBuffer dx12$columnBuffer;

    @Unique
    private static boolean dx12$initAttempted;

    @Unique
    private static boolean dx12$initialized;

    @Unique
    private static boolean dx12$errorLogged;

    @Inject(method = "render(Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$renderGpuWeather(WeatherRenderState renderState, RenderPass renderPass, CallbackInfo ci) {
        if (renderState == null || renderState.intensity <= 0.0f) {
            return;
        }
        List<WeatherEffectRenderer.ColumnInstance> rainCols = renderState.rainColumns;
        List<WeatherEffectRenderer.ColumnInstance> snowCols = renderState.snowColumns;
        int rainCount = rainCols != null ? rainCols.size() : 0;
        int snowCount = snowCols != null ? snowCols.size() : 0;
        int totalCols = rainCount + snowCount;
        if (totalCols <= 0) {
            return;
        }
        if (!GpuWeatherConfig.shouldUseGpuWeather()) {
            return;
        }

        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null || encoder.dx12HasActiveRenderPass()) {
            return;
        }

        try {
            if (!dx12$ensureInitialized()) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameRenderer == null) {
                return;
            }
            RenderTarget rt = mc.gameRenderer.mainRenderTarget();
            Camera camera = mc.gameRenderer.mainCamera();
            Vec3 camPos = camera != null ? camera.position() : null;
            TextureManager texMgr = mc.getTextureManager();
            if (rt == null || rt.width <= 0 || rt.height <= 0 || camera == null || camPos == null || texMgr == null) {
                return;
            }
            if (!(rt.getColorTexture() instanceof Dx12GpuTexture colorTex)) {
                return;
            }
            long lightmapHandle = dx12$extractViewHandle(mc.gameRenderer.lightmap());
            if (lightmapHandle == 0L) {
                return;
            }

            long rainViewHandle = rainCount > 0 ? dx12$lookupTextureView(texMgr, DX12_RAIN_LOCATION) : 0L;
            if (rainCount > 0 && rainViewHandle == 0L) {
                return;
            }
            long snowViewHandle = snowCount > 0 ? dx12$lookupTextureView(texMgr, DX12_SNOW_LOCATION) : 0L;
            if (snowCount > 0 && snowViewHandle == 0L) {
                return;
            }

            encoder.dx12EnsureListOpen();
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                return;
            }

            ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);
            boolean frustumCull = Dx12Config.getInstance().isWeatherFrustumCull();
            if (frustumCull) {
                DX12_WEATHER_FRUSTUM.set(DX12_VIEW_PROJ);
            }

            ByteBuffer buf = dx12$ensureColumnBuffer(totalCols);
            buf.clear();
            float radiusSq = Math.max(1.0f, (float) (renderState.radius * renderState.radius));
            float intensity = renderState.intensity;

            int visibleRain = 0;
            if (rainCount > 0) {
                visibleRain = dx12$packColumns(buf, rainCols, camPos, radiusSq, 1.0f, intensity, 0, frustumCull);
            }
            int snowByteOffset = buf.position();
            int visibleSnow = 0;
            if (snowCount > 0) {
                visibleSnow = dx12$packColumns(buf, snowCols, camPos, radiusSq, 0.8f, intensity, 1, frustumCull);
            }
            buf.flip();

            int visibleTotal = visibleRain + visibleSnow;
            if (visibleTotal <= 0) {
                ci.cancel();
                return;
            }

            Dx12GpuWeatherNative.beginFrame();

            DX12_FRAME_UNIFORMS.clear();
            DX12_VIEW_PROJ.get(0, DX12_FRAME_UNIFORMS);
            DX12_FRAME_UNIFORMS.putInt(64, 0); // flags (flipY = false); bytes 68..255 remain zero-initialized
            DX12_FRAME_UNIFORMS.position(0).limit(DX12_FRAME_UNIFORMS_BYTES);

            if (!Dx12GpuWeatherNative.setFrameUniforms(cmdCtx, DX12_FRAME_UNIFORMS, 0)) {
                return;
            }

            long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                ? depthTex.handle()
                : 0L;
            boolean hasDepth = depthHandle != 0L;
            boolean flipY = false;

            boolean ok = true;
            if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                try {
                    if (visibleRain > 0) {
                        ok &= Dx12GpuWeatherNative.renderColumns(
                            cmdCtx, buf, 0, visibleRain, rainViewHandle, lightmapHandle,
                            false, hasDepth, flipY, rt.width, rt.height);
                    }
                    if (ok && visibleSnow > 0) {
                        ok &= Dx12GpuWeatherNative.renderColumns(
                            cmdCtx, buf, snowByteOffset, visibleSnow, snowViewHandle, lightmapHandle,
                            true, hasDepth, flipY, rt.width, rt.height);
                    }
                } catch (Throwable t) {
                    Dx12StickyPass.flushIfOpen(encoder);
                    throw t;
                }
            } else {
                ok = false;
            }

            if (ok) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_WEATHER, visibleTotal, 0, (long) visibleTotal * DX12_COLUMN_BYTES);
                ci.cancel();
            } else {
                Dx12StickyPass.flushIfOpen(encoder);
            }
        } catch (Throwable t) {
            if (!dx12$errorLogged) {
                dx12$errorLogged = true;
                System.err.println("[dx12-gpu-weather] render error: " + t);
            }
        }
    }

    @Unique
    private static boolean dx12$ensureInitialized() {
        if (dx12$initialized) {
            return Dx12GpuWeatherNative.isAvailable();
        }
        if (dx12$initAttempted) {
            return false;
        }
        if (!Dx12GpuWeatherNative.isLibraryLoaded()) {
            return false;
        }
        dx12$initAttempted = true;
        try {
            dx12$initialized = Dx12GpuWeatherNative.init(GpuWeatherConfig.MAX_COLUMNS);
            return dx12$initialized;
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    @Unique
    private static ByteBuffer dx12$ensureColumnBuffer(int columnCount) {
        int needed = columnCount * DX12_COLUMN_BYTES;
        if (dx12$columnBuffer == null || dx12$columnBuffer.capacity() < needed) {
            int alloc = Math.max(needed, GpuWeatherConfig.MAX_COLUMNS * DX12_COLUMN_BYTES);
            dx12$columnBuffer = ByteBuffer.allocateDirect(alloc).order(ByteOrder.LITTLE_ENDIAN);
        }
        return dx12$columnBuffer;
    }

    @Unique
    private static int dx12$packColumns(
        ByteBuffer buf,
        List<WeatherEffectRenderer.ColumnInstance> cols,
        Vec3 camPos,
        float radiusSq,
        float alphaBase,
        float intensity,
        int flags,
        boolean frustumCull
    ) {
        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        int packed = 0;
        for (int i = 0, n = cols.size(); i < n; i++) {
            WeatherEffectRenderer.ColumnInstance col = cols.get(i);
            float dx = (float) (col.x() + 0.5 - camX);
            float dz = (float) (col.z() + 0.5 - camZ);
            float yMin = (float) (col.bottomY() - camY);
            float yMax = (float) (col.topY() - camY);
            if (frustumCull && !DX12_WEATHER_FRUSTUM.testAab(
                    dx - 0.75f, yMin, dz - 0.75f, dx + 0.75f, yMax, dz + 0.75f)) {
                continue;
            }
            float distSq = dx * dx + dz * dz;
            float alpha = Mth.lerp(Math.min(distSq / radiusSq, 1.0f), alphaBase, 0.5f) * intensity;
            int color = ARGB.white(alpha);
            buf.putFloat(dx);
            buf.putFloat(dz);
            buf.putFloat(yMin);
            buf.putFloat(yMax);
            buf.putFloat(col.uOffset());
            buf.putFloat(col.vOffset());
            buf.putInt(color);
            buf.putInt(flags);
            packed++;
        }
        return packed;
    }

    @Unique
    private static long dx12$lookupTextureView(TextureManager texMgr, Identifier id) {
        AbstractTexture tex = texMgr.getTexture(id);
        if (tex == null) {
            return 0L;
        }
        return dx12$extractViewHandle(tex.getTextureView());
    }

    @Unique
    private static long dx12$extractViewHandle(GpuTextureView view) {
        if (view instanceof Dx12GpuTextureView dx12View) {
            return dx12View.handle();
        }
        return 0L;
    }
}
