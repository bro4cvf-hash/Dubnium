package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Uniform ring buffer management and camera matrix math for {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererUniforms {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final long PASS_OVERFLOW_WARN_INTERVAL_NANOS = 5_000_000_000L;

    private final Matrix4f prevViewProj = new Matrix4f();
    private final Vector3f prevCameraPos = new Vector3f();
    private final IrisUniformWriter irisWriter = new IrisUniformWriter();
    IrisUniformWriter irisWriter() { return this.irisWriter; }
    private boolean hasPrevFrame;
    private long lastPassOverflowWarnNanos;

    private Dx12GpuBuffer uniformBuffer;
    private GpuBufferSlice.MappedView uniformView;
    private ByteBuffer uniformMapped;

    long ensureUniformBufferAndHandle() {
        ensureUniformBuffer();
        return this.uniformBuffer.handle();
    }

    long ensureUniformBufferAndHandle(ShaderPack pack) {
        if (pack != null && pack.isIris()) {
            return this.irisWriter.ensureBufferAndHandle();
        }
        return ensureUniformBufferAndHandle();
    }

    long handle() {
        return this.uniformBuffer.handle();
    }

    long handle(ShaderPack pack) {
        if (pack != null && pack.isIris()) {
            return this.irisWriter.handle();
        }
        return handle();
    }

    /** 记录本帧相机矩阵与位置，作为下一帧的 {@code PrevViewProj} / {@code PrevCameraPosition}。 */
    void capturePreviousCamera(Minecraft minecraft) {
        GameRenderState renderState = minecraft.gameRenderer == null ? null
            : minecraft.gameRenderer.gameRenderState();
        LevelRenderState levelState = renderState == null ? null : renderState.levelRenderState;
        CameraRenderState camera = levelState == null ? null : levelState.cameraRenderState;
        if (camera == null) {
            this.hasPrevFrame = false;
            return;
        }
        this.prevViewProj.set(levelProjection(camera, renderState)).mul(camera.viewRotationMatrix);
        if (camera.pos != null) {
            this.prevCameraPos.set((float) camera.pos.x, (float) camera.pos.y, (float) camera.pos.z);
        } else {
            this.prevCameraPos.set(0.0f, 0.0f, 0.0f);
        }
        this.hasPrevFrame = true;
        this.irisWriter.capturePreviousCamera(minecraft);
    }

    int writeUniforms(ShaderPack pack, int width, int height, Minecraft minecraft,
                      float[] passParams, int passIndex, long frameIndex, float deltaSeconds) {
        if (pack != null && pack.isIris()) {
            return this.irisWriter.write(pack, width, height, minecraft, passIndex, frameIndex, deltaSeconds);
        }
        ensureUniformBuffer();
        if (passIndex >= ShaderPackRendererShaders.UNIFORM_PASSES) {
            long now = System.nanoTime();
            if (this.lastPassOverflowWarnNanos == 0L
                || now - this.lastPassOverflowWarnNanos >= PASS_OVERFLOW_WARN_INTERVAL_NANOS) {
                this.lastPassOverflowWarnNanos = now;
                LOGGER.warn(
                    "[shaderpack] passIndex {} >= UNIFORM_PASSES ({}); clamping to slot {} (frame {})",
                    passIndex, ShaderPackRendererShaders.UNIFORM_PASSES,
                    ShaderPackRendererShaders.UNIFORM_PASSES - 1, frameIndex);
            }
        }
        int frameSlot = (int) (frameIndex % ShaderPackRendererShaders.UNIFORM_FRAMES)
            * ShaderPackRendererShaders.UNIFORM_PASSES;
        int slot = frameSlot + Math.min(Math.max(passIndex, 0), ShaderPackRendererShaders.UNIFORM_PASSES - 1);
        int base = slot * ShaderPackRendererShaders.UNIFORM_SLOT;
        ByteBuffer buffer = this.uniformMapped;
        buffer.order(ByteOrder.LITTLE_ENDIAN);

        GameRenderState renderState = minecraft.gameRenderer == null ? null
            : minecraft.gameRenderer.gameRenderState();
        LevelRenderState levelState = renderState == null ? null : renderState.levelRenderState;
        CameraRenderState camera = levelState == null ? null : levelState.cameraRenderState;
        SkyRenderState sky = levelState == null ? null : levelState.skyRenderState;

        float cameraX = 0.0f, cameraY = 0.0f, cameraZ = 0.0f;
        if (camera != null && camera.pos != null) {
            cameraX = (float) camera.pos.x;
            cameraY = (float) camera.pos.y;
            cameraZ = (float) camera.pos.z;
        }

        buffer.putFloat(base, width);
        buffer.putFloat(base + 4, height);
        buffer.putFloat(base + 8, 1.0f / Math.max(1, width));
        buffer.putFloat(base + 12, 1.0f / Math.max(1, height));

        long gameTime = minecraft.level == null ? 0L : minecraft.level.getGameTime();
        buffer.putFloat(base + 16, OfflineRender.shaderTime());
        buffer.putFloat(base + 20, (float) frameIndex);
        buffer.putFloat(base + 24, deltaSeconds);
        buffer.putFloat(base + 28, gameTime / 20.0f);

        buffer.putFloat(base + 32, cameraX);
        buffer.putFloat(base + 36, cameraY);
        buffer.putFloat(base + 40, cameraZ);
        buffer.putFloat(base + 44, 1.0f);

        // 太阳方向：与原版 SkyRenderer 一致（Axis.YP(-90) 后绕 X 轴旋转 sunAngle）。
        float sunAngle = sky == null ? 0.0f : sky.sunAngle;
        float sunX = -(float) Math.sin(sunAngle);
        float sunY = (float) Math.cos(sunAngle);
        buffer.putFloat(base + 48, sunX);
        buffer.putFloat(base + 52, sunY);
        buffer.putFloat(base + 56, 0.0f);
        buffer.putFloat(base + 60, sunY);

        putFloats(buffer, base + 64, passParams);

        // Sky / SkyColor / SunsetColor
        buffer.putFloat(base + 80, sunAngle);
        buffer.putFloat(base + 84, sky == null ? 0.0f : sky.starBrightness);
        buffer.putFloat(base + 88, sky == null ? 1.0f : sky.rainBrightness);
        buffer.putFloat(base + 92, sky == null ? 0.0f : sky.skybox.ordinal());
        float endFlash = sky == null ? 0.0f : sky.endFlashIntensity;
        if (sky != null && sky.skyColor != null) {
            buffer.putFloat(base + 96, sky.skyColor.x());
            buffer.putFloat(base + 100, sky.skyColor.y());
            buffer.putFloat(base + 104, sky.skyColor.z());
            buffer.putFloat(base + 108, endFlash);
        } else {
            putArgb(buffer, base + 96, 0, endFlash);
        }
        if (sky != null && sky.sunriseAndSunsetColor != null) {
            buffer.putFloat(base + 112, sky.sunriseAndSunsetColor.x());
            buffer.putFloat(base + 116, sky.sunriseAndSunsetColor.y());
            buffer.putFloat(base + 120, sky.sunriseAndSunsetColor.z());
            buffer.putFloat(base + 124, 1.0f);
        } else {
            putArgb(buffer, base + 112, 0, 1.0f);
        }

        // Misc：视距 / 云层高度 / 月亮角 / 星空角
        buffer.putFloat(base + 128, camera == null ? 256.0f : camera.depthFar);
        float cloudHeight = levelState == null ? 0.0f : levelState.cloudHeight;
        buffer.putFloat(base + 132, cloudHeight > 1.0f ? cloudHeight : 192.0f);
        buffer.putFloat(base + 136, sky == null ? 0.0f : sky.moonAngle);
        buffer.putFloat(base + 140, sky == null ? 0.0f : sky.starAngle);

        // InvViewProj / ViewRotation（JOML 与 HLSL 默认列主序一致，直接按存储序写入）
        float[] matrix = new float[16];
        Matrix4f viewProj = new Matrix4f();
        if (camera != null) {
            viewProj.set(levelProjection(camera, renderState)).mul(camera.viewRotationMatrix);
        }
        Matrix4f invViewProj = new Matrix4f(viewProj).invert();
        invViewProj.get(matrix);
        for (int i = 0; i < 16; i++) {
            buffer.putFloat(base + 144 + i * 4, matrix[i]);
        }
        if (camera != null) {
            camera.viewRotationMatrix.get(matrix);
        } else {
            new Matrix4f().get(matrix);
        }
        for (int i = 0; i < 16; i++) {
            buffer.putFloat(base + 208 + i * 4, matrix[i]);
        }

        float[] options = ShaderPackManager.getInstance().settingValues(ShaderPackRendererShaders.MAX_OPTIONS);
        for (int i = 0; i < ShaderPackRendererShaders.MAX_OPTIONS; i++) {
            buffer.putFloat(base + 272 + i * 4, options[i]);
        }

        // ViewProj（本帧）/ PrevViewProj / PrevCameraPosition：运动模糊重投影用。
        viewProj.get(matrix);
        for (int i = 0; i < 16; i++) {
            buffer.putFloat(base + 368 + i * 4, matrix[i]);
        }
        Matrix4f prevVp = this.hasPrevFrame ? this.prevViewProj : viewProj;
        prevVp.get(matrix);
        for (int i = 0; i < 16; i++) {
            buffer.putFloat(base + 432 + i * 4, matrix[i]);
        }
        float prevX = this.hasPrevFrame ? this.prevCameraPos.x : cameraX;
        float prevY = this.hasPrevFrame ? this.prevCameraPos.y : cameraY;
        float prevZ = this.hasPrevFrame ? this.prevCameraPos.z : cameraZ;
        buffer.putFloat(base + 496, prevX);
        buffer.putFloat(base + 500, prevY);
        buffer.putFloat(base + 504, prevZ);
        buffer.putFloat(base + 508, 1.0f);
        return base;
    }

    /**
     * 还原 {@code GameRenderer.renderLevel} 实际用于世界渲染的投影矩阵。
     */
    static Matrix4f levelProjection(CameraRenderState camera, GameRenderState renderState) {
        return applyCameraBob(new Matrix4f(camera.projectionMatrix), camera, renderState);
    }

    /**
     * 把 {@code bobHurt} / {@code bobView} 叠加到给定投影矩阵上（投影本身由调用方决定，
     * LOD 用同一个摆动、但更远的远平面重建）。
     */
    static Matrix4f applyCameraBob(Matrix4f projection, CameraRenderState camera,
                                   GameRenderState renderState) {
        if (renderState == null) {
            return projection;
        }
        CameraEntityRenderState entity = camera.entityRenderState;
        PoseStack bobStack = new PoseStack();

        // GameRenderer.bobHurt
        if (entity.isLiving) {
            if (entity.isDeadOrDying) {
                float duration = Math.min(entity.deathTime, 20.0f);
                bobStack.rotateDegrees(Axis.ZP, 40.0f - 8000.0f / (duration + 200.0f));
            }
            float hurt = entity.hurtTime;
            if (hurt >= 0.0f) {
                hurt /= Math.max(1, entity.hurtDuration);
                hurt = Mth.sin(hurt * hurt * hurt * hurt * (float) Math.PI);
                float hurtDir = entity.hurtDir;
                bobStack.rotateDegrees(Axis.YP, -hurtDir);
                float tilt = (float) ((double) (-hurt) * 14.0
                    * renderState.optionsRenderState.damageTiltStrength);
                bobStack.rotateDegrees(Axis.ZP, tilt);
                bobStack.rotateDegrees(Axis.YP, hurtDir);
            }
        }

        // GameRenderer.bobView
        if (renderState.optionsRenderState.bobView && entity.isPlayer) {
            float walk = entity.backwardsInterpolatedWalkDistance;
            float bob = entity.bob;
            bobStack.translate(
                Mth.sin(walk * (float) Math.PI) * bob * 0.5f,
                -Math.abs(Mth.cos(walk * (float) Math.PI) * bob),
                0.0f);
            bobStack.rotateDegrees(Axis.ZP, Mth.sin(walk * (float) Math.PI) * bob * 3.0f);
            bobStack.rotateDegrees(Axis.XP,
                Math.abs(Mth.cos(walk * (float) Math.PI - 0.2f) * bob) * 5.0f);
        }

        projection.mul(bobStack.last().pose());
        return projection;
    }

    private static void putFloats(ByteBuffer buffer, int offset, float[] values) {
        for (int i = 0; i < 4; i++) {
            buffer.putFloat(offset + i * 4, values != null && i < values.length ? values[i] : 0.0f);
        }
    }

    /** ARGB32 -> rgb(0..1) + 自定义 alpha。 */
    private static void putArgb(ByteBuffer buffer, int offset, int argb, float alpha) {
        buffer.putFloat(offset, ((argb >> 16) & 0xFF) / 255.0f);
        buffer.putFloat(offset + 4, ((argb >> 8) & 0xFF) / 255.0f);
        buffer.putFloat(offset + 8, (argb & 0xFF) / 255.0f);
        buffer.putFloat(offset + 12, alpha);
    }

    private void ensureUniformBuffer() {
        if (this.uniformBuffer != null && !this.uniformBuffer.isClosed()) {
            return;
        }
        long ringBytes = (long) ShaderPackRendererShaders.UNIFORM_SLOT
            * ShaderPackRendererShaders.UNIFORM_RING;
        this.uniformBuffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, ringBytes);
        // 持有 MappedView（而不是只取 data()）：close 时才触发 dx12UnmapBuffer，
        // 避免每次重建都泄漏一个 map 引用。
        this.uniformView = this.uniformBuffer.map(0L, ringBytes, false, true);
        this.uniformMapped = this.uniformView.data();
        this.uniformMapped.order(ByteOrder.LITTLE_ENDIAN);
    }

    void close() {
        if (this.uniformView != null) {
            try {
                this.uniformView.close();
            } catch (Throwable ignored) {
                // 资源可能已随设备销毁。
            }
            this.uniformView = null;
            this.uniformMapped = null;
        }
        if (this.uniformBuffer != null) {
            try {
                this.uniformBuffer.close();
            } catch (Throwable ignored) {
                // 资源可能已随设备销毁。
            }
            this.uniformBuffer = null;
        }
        this.irisWriter.resetState();
        this.irisWriter.close();
        this.hasPrevFrame = false;
    }
}
