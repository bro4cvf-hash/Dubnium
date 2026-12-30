package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.iris.IrisExpressionEvaluator;
import com.xgdt.dx12.shaderpack.iris.IrisPackData;
import com.xgdt.dx12.shaderpack.iris.IrisUniformLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Zero-allocation per-frame UBO writer matching {@link IrisUniformLayout} (customUniforms[64] at 1056). */
@Environment(EnvType.CLIENT)
final class IrisUniformWriter {
    static final int IRIS_CUSTOM_OFFSET = 1056;
    static final int IRIS_UBO_SLOT = 2304; // 256-byte aligned >= 2080 (1056 + 64 * 16)
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final String[] LOG_CUSTOM = { "timeAngle", "shadowFade", "timeBrightness", "sun_dir", "day_factor_u", "time_sunrise", "time_sunset", "dayNightMix", "dayMoment", "dayMixer", "nightMixer" };
    private static final float NEAR_PLANE = 0.05f, DEG2RAD = (float) (Math.PI / 180.0);

    private final Matrix4f modelView = new Matrix4f(), modelViewInv = new Matrix4f(), projection = new Matrix4f(), projectionInv = new Matrix4f(), prevModelView = new Matrix4f(), prevProjection = new Matrix4f();
    private final Matrix4f shadowModelView = new Matrix4f(), shadowModelViewInv = new Matrix4f(), shadowProjection = new Matrix4f(), shadowProjectionInv = new Matrix4f(), identity = new Matrix4f();
    private final Vector3f sunPos = new Vector3f(), moonPos = new Vector3f(), shadowLightPos = new Vector3f(), upPos = new Vector3f();
    private final Vector3f camPos = new Vector3f(), prevCamPos = new Vector3f(), skyCol = new Vector3f(), fogCol = new Vector3f(), tmpVec = new Vector3f();

    private final float[] matBuf = new float[16], exprOut = new float[4];
    private final float[] customBuf = new float[IrisUniformLayout.CUSTOM_UNIFORM_SLOTS * 4];
    private final Map<String, float[]> evalVars = new HashMap<>(64);
    private IrisExpressionEvaluator.SmoothState smoothState = new IrisExpressionEvaluator.SmoothState();
    private final IrisExpressionEvaluator.VarLookup varLookup = this::lookupBuiltin;

    private boolean hasPrev;
    private float wetness, eyeBrightBlockSmooth, eyeBrightSkySmooth = 240.0f, shadowDist = 128.0f;
    private float sunAngle, shadowAngle, rainStrength, farPlane = 256.0f;
    private float frameTime = 0.016f, frameTimeCounter;
    private int frameCounter, worldTime, worldDay, moonPhase, isEyeInWater, biomePrecipitation, eyeBrightBlock, eyeBrightSky = 240;
    private float nightVision, blindness, darknessFactor, screenBrightness;
    private int viewW = 1, viewH = 1, cachedBase = -1, cachedW = -1, cachedH = -1, shadowMapRes = 1024;
    private long cachedFrameIndex = -1L;
    private ShaderPack cachedPack, loggedPack;

    private Dx12GpuBuffer buffer;
    private GpuBufferSlice.MappedView view;
    private ByteBuffer mapped;

    long ensureBufferAndHandle() { ensureBuffer(); return this.buffer.handle(); }

    long handle() { return this.buffer != null && !this.buffer.isClosed() ? this.buffer.handle() : 0L; }
    void shadowViewProj(Matrix4f out) { out.set(this.shadowProjection).mul(this.shadowModelView); }
    float shadowDistance() { return this.shadowDist; }
    void camPos(Vector3f out) { out.set(this.camPos); }

    void capturePreviousCamera(Minecraft minecraft) {
        GameRenderState rs = minecraft.gameRenderer == null ? null : minecraft.gameRenderer.gameRenderState();
        LevelRenderState ls = rs == null ? null : rs.levelRenderState;
        CameraRenderState cam = ls == null ? null : ls.cameraRenderState;
        if (cam == null) { this.hasPrev = false; return; }
        this.prevModelView.set(cam.viewRotationMatrix); computeGlProjection(cam, rs, this.prevProjection);
        if (cam.pos != null) this.prevCamPos.set((float) cam.pos.x, (float) cam.pos.y, (float) cam.pos.z); else this.prevCamPos.zero();
        this.hasPrev = true;
    }

    int write(ShaderPack pack, int width, int height, Minecraft minecraft,
              int passIndex, long frameIndex, float deltaSeconds) {
        ensureBuffer();
        int frameSlot = (int) (frameIndex % ShaderPackRendererShaders.UNIFORM_FRAMES)
            * ShaderPackRendererShaders.UNIFORM_PASSES;
        int slot = frameSlot + Math.min(Math.max(passIndex, 0), ShaderPackRendererShaders.UNIFORM_PASSES - 1);
        int base = slot * IRIS_UBO_SLOT;
        ByteBuffer b = this.mapped;
        b.order(ByteOrder.LITTLE_ENDIAN);
        int w = Math.max(1, width), h = Math.max(1, height);
        if (frameIndex == this.cachedFrameIndex && pack == this.cachedPack && this.cachedBase >= 0) {
            if (base != this.cachedBase) b.put(base, b, this.cachedBase, IRIS_UBO_SLOT);
            if (w != this.cachedW || h != this.cachedH) {
                b.putFloat(base + 912, w); b.putFloat(base + 916, h); b.putFloat(base + 920, (float) w / (float) h);
                if (base == this.cachedBase) { this.cachedW = w; this.cachedH = h; }
            }
            return base;
        }

        GameRenderState rs = minecraft.gameRenderer == null ? null : minecraft.gameRenderer.gameRenderState();
        LevelRenderState ls = rs == null ? null : rs.levelRenderState;
        CameraRenderState cam = ls == null ? null : ls.cameraRenderState;
        SkyRenderState sky = ls == null ? null : ls.skyRenderState;
        IrisPackData iris = pack != null ? pack.irisData() : null;

        this.viewW = w; this.viewH = h;
        this.frameTime = Math.max(0.0f, deltaSeconds);
        this.frameTimeCounter = OfflineRender.shaderTime();
        this.frameCounter = (int) frameIndex;
        this.farPlane = cam == null ? 256.0f : Math.max(16.0f, cam.depthFar);

        if (cam != null) {
            this.modelView.set(cam.viewRotationMatrix); computeGlProjection(cam, rs, this.projection);
            if (cam.pos != null) this.camPos.set((float) cam.pos.x, (float) cam.pos.y, (float) cam.pos.z);
            else this.camPos.set(0.0f, 0.0f, 0.0f);
            this.isEyeInWater = mapFogType(cam.fogType);
        } else {
            this.modelView.identity(); this.projection.identity(); this.camPos.set(0.0f, 0.0f, 0.0f); this.isEyeInWater = 0;
        }
        this.modelViewInv.set(this.modelView).invert(); this.projectionInv.set(this.projection).invert();

        // MC 26.3 sky.sunAngle: 0 rad = noon, 270 deg = sunrise, 90 deg = sunset, 180 deg = midnight.
        float skyAngle = sky == null ? 0.0f : (sky.sunAngle / (float) (Math.PI * 2.0));
        skyAngle -= (float) Math.floor(skyAngle);
        this.sunAngle = skyAngle < 0.75f ? (skyAngle + 0.25f) : (skyAngle - 0.75f);
        this.shadowAngle = this.sunAngle < 0.5f ? this.sunAngle : (this.sunAngle - 0.5f);
        float sunRad = sky == null ? 0.0f : sky.sunAngle;
        float sunPathRot = (iris == null ? 0.0f : iris.sunPathRotation()) * DEG2RAD;
        float shadowDist = this.shadowDist = iris == null ? 128.0f : iris.shadowDistance();
        this.shadowMapRes = iris == null ? 1024 : Math.max(512, Math.min(2048, iris.shadowMapResolution()));

        // View-space sun/moon/shadow/up vectors scaled by 100.0 per Iris spec.
        this.tmpVec.set(-(float) Math.sin(sunRad), (float) Math.cos(sunRad), 0.0f);
        if (sunPathRot != 0.0f) this.tmpVec.rotateX(-sunPathRot);
        this.tmpVec.normalize();
        this.modelView.transformDirection(this.tmpVec, this.sunPos).mul(100.0f);
        this.moonPos.set(this.sunPos).negate();
        this.shadowLightPos.set(this.sunAngle < 0.5f ? this.sunPos : this.moonPos);
        if (this.sunAngle >= 0.5f) this.tmpVec.negate();
        float lx = this.tmpVec.x, ly = this.tmpVec.y, lz = this.tmpVec.z;
        float upY = Math.abs(ly) > 0.99f ? 0.0f : 1.0f, upZ = Math.abs(ly) > 0.99f ? -1.0f : 0.0f;
        this.shadowModelView.identity().lookAt(
            lx * shadowDist, ly * shadowDist, lz * shadowDist, 0.0f, 0.0f, 0.0f, 0.0f, upY, upZ);
        this.tmpVec.set(0.0f, 1.0f, 0.0f);
        this.modelView.transformDirection(this.tmpVec, this.upPos).mul(100.0f);
        this.shadowModelViewInv.set(this.shadowModelView).invert();
        this.shadowProjection.identity().ortho(-shadowDist, shadowDist, -shadowDist, shadowDist, 0.0f, shadowDist * 2.0f);
        this.shadowProjectionInv.set(this.shadowProjection).invert();

        if (sky != null && sky.skyColor != null) this.skyCol.set(sky.skyColor.x(), sky.skyColor.y(), sky.skyColor.z());
        else this.skyCol.set(0.5f, 0.7f, 1.0f);
        float fogStart = 0.0f, fogEnd = this.farPlane;
        if (cam != null && cam.fogData != null) {
            fogStart = cam.fogData.environmentalStart;
            fogEnd = cam.fogData.environmentalEnd;
            if (cam.fogData.color != null) this.fogCol.set(cam.fogData.color.x(), cam.fogData.color.y(), cam.fogData.color.z());
            else this.fogCol.set(this.skyCol);
        } else this.fogCol.set(this.skyCol);

        readEnvironment(minecraft, cam, sky);
        writeMatrices(b, base);
        writeVectorsAndScalars(b, base, fogStart, fogEnd, minecraft);
        evaluateAndWriteCustom(b, base, iris);
        logPackOnce(pack, iris);
        this.cachedFrameIndex = frameIndex; this.cachedBase = base; this.cachedPack = pack;
        this.cachedW = this.viewW; this.cachedH = this.viewH;
        return base;
    }

    private void computeGlProjection(CameraRenderState cam, GameRenderState rs, Matrix4f out) {
        out.set(cam.projectionMatrix);
        ShaderPackRendererUniforms.applyCameraBob(out, cam, rs);
        float far = Math.max(NEAR_PLANE + 1.0f, cam.depthFar);
        out.m22(-(far + NEAR_PLANE) / (far - NEAR_PLANE));
        out.m32(-(2.0f * far * NEAR_PLANE) / (far - NEAR_PLANE));
        out.m23(-1.0f); out.m33(0.0f);
    }

    private void readEnvironment(Minecraft mc, CameraRenderState cam, SkyRenderState sky) {
        float rain = this.rainStrength = sky == null ? 0.0f : Math.max(0.0f, Math.min(1.0f, 1.0f - sky.rainBrightness));
        this.wetness += (rain - this.wetness) * (1.0f - (float) Math.exp(-this.frameTime / (rain > this.wetness ? 10.0f : 30.0f)));
        if (mc.level != null) {
            long dayTime = mc.level.getOverworldClockTime();
            this.worldTime = (int) (dayTime % 24000L); this.worldDay = (int) (dayTime / 24000L);
            this.moonPhase = (sky != null && sky.moonPhase != null) ? sky.moonPhase.ordinal() : (int) ((dayTime / 24000L) % 8L);
            if (cam != null && cam.blockPos != null) {
                BlockPos bp = cam.blockPos;
                this.eyeBrightBlock = mc.level.getBrightness(LightLayer.BLOCK, bp) * 16; this.eyeBrightSky = mc.level.getBrightness(LightLayer.SKY, bp) * 16;
                float ebAlpha = 1.0f - (float) Math.exp(-this.frameTime * 2.0f);
                this.eyeBrightBlockSmooth += (this.eyeBrightBlock - this.eyeBrightBlockSmooth) * ebAlpha; this.eyeBrightSkySmooth += (this.eyeBrightSky - this.eyeBrightSkySmooth) * ebAlpha;
            }
            this.biomePrecipitation = IrisBiomeUniforms.precipitationCode(mc.level, cam != null ? cam.blockPos : null);
        }
        LocalPlayer player = mc.player;
        this.nightVision = player != null && player.hasEffect(MobEffects.NIGHT_VISION) ? 1.0f : 0.0f;
        this.blindness = player != null && player.hasEffect(MobEffects.BLINDNESS) ? 1.0f : 0.0f;
        this.darknessFactor = player != null && player.hasEffect(MobEffects.DARKNESS) ? 1.0f : 0.0f;
        this.screenBrightness = mc.options != null ? mc.options.gamma().get().floatValue() : 0.5f;
    }

    private void writeMatrices(ByteBuffer b, int base) {
        putMat(b, base, this.modelView); putMat(b, base + 64, this.modelViewInv); putMat(b, base + 128, this.projection); putMat(b, base + 192, this.projectionInv);
        putMat(b, base + 256, this.hasPrev ? this.prevModelView : this.modelView); putMat(b, base + 320, this.hasPrev ? this.prevProjection : this.projection);
        putMat(b, base + 384, this.shadowModelView); putMat(b, base + 448, this.shadowModelViewInv); putMat(b, base + 512, this.shadowProjection); putMat(b, base + 576, this.shadowProjectionInv);
        putMat(b, base + 640, this.identity); putMat(b, base + 704, this.identity);
    }

    private void writeVectorsAndScalars(ByteBuffer b, int base, float fogStart, float fogEnd, Minecraft mc) {
        putVec3f(b, base + 768, this.sunPos, this.sunAngle); putVec3f(b, base + 784, this.moonPos, this.shadowAngle);
        putVec3f(b, base + 800, this.shadowLightPos, this.rainStrength); putVec3f(b, base + 816, this.upPos, this.wetness);
        putVec3f(b, base + 832, this.camPos, this.camPos.y); putVec3f(b, base + 848, this.hasPrev ? this.prevCamPos : this.camPos, 0.5f);
        putVec3f(b, base + 864, this.skyCol, this.nightVision); putVec3f(b, base + 880, this.fogCol, this.blindness);
        b.putFloat(base + 896, 0f); b.putFloat(base + 900, 0f); b.putFloat(base + 904, 0f); b.putFloat(base + 908, 0f);
        b.putFloat(base + 912, this.viewW); b.putFloat(base + 916, this.viewH);
        b.putFloat(base + 920, (float) this.viewW / (float) this.viewH); b.putFloat(base + 924, NEAR_PLANE);
        b.putFloat(base + 928, this.farPlane); b.putFloat(base + 932, 0f); b.putFloat(base + 936, 0f);
        b.putFloat(base + 940, this.frameTime); b.putFloat(base + 944, this.frameTimeCounter);
        b.putInt(base + 948, this.frameCounter); b.putInt(base + 952, this.worldTime);
        b.putInt(base + 956, this.worldDay); b.putInt(base + 960, this.moonPhase);
        b.putInt(base + 964, this.isEyeInWater); b.putFloat(base + 968, this.darknessFactor); b.putFloat(base + 972, 0f);
        b.putInt(base + 976, this.eyeBrightBlock); b.putInt(base + 980, this.eyeBrightSky);
        b.putInt(base + 984, Math.round(this.eyeBrightBlockSmooth)); b.putInt(base + 988, Math.round(this.eyeBrightSkySmooth));
        b.putInt(base + 992, this.shadowMapRes); b.putInt(base + 996, this.shadowMapRes);
        b.putFloat(base + 1000, this.screenBrightness); b.putInt(base + 1004, 0);
        b.putInt(base + 1008, -1); b.putInt(base + 1012, -1); b.putInt(base + 1016, -1); b.putInt(base + 1020, 0);
        b.putInt(base + 1024, -1); b.putInt(base + 1028, 0);
        b.putInt(base + 1032, 0); b.putFloat(base + 1036, 0.1f);
        b.putInt(base + 1040, this.biomePrecipitation); b.putFloat(base + 1044, fogStart);
        b.putFloat(base + 1048, fogEnd); b.putInt(base + 1052, 9729);
    }

    private void evaluateAndWriteCustom(ByteBuffer b, int base, IrisPackData iris) {
        if (iris == null || iris.customDecls().isEmpty()) return;
        List<IrisPackData.CompiledDecl> decls = iris.customDecls();
        for (int i = 0; i < decls.size(); i++) {
            IrisPackData.CompiledDecl d = decls.get(i);
            d.expr().eval(this.varLookup, this.smoothState, this.frameTime, this.exprOut);
            float[] v = this.evalVars.computeIfAbsent(d.name(), k -> new float[4]);
            System.arraycopy(this.exprOut, 0, v, 0, 4);
            if (d.isUniform() && d.slotIndex() >= 0 && d.slotIndex() < IrisUniformLayout.CUSTOM_UNIFORM_SLOTS)
                System.arraycopy(this.exprOut, 0, this.customBuf, d.slotIndex() * 4, 4);
        }
        int dst = base + IRIS_CUSTOM_OFFSET, n = Math.min(iris.customUniformSlots().size(), IrisUniformLayout.CUSTOM_UNIFORM_SLOTS) * 4;
        for (int i = 0; i < n; i++) b.putFloat(dst + i * 4, this.customBuf[i]);
    }
    private float lookupBuiltin(String name) {
        float[] custom = this.evalVars.get(name);
        if (custom != null) return custom[0];
        int dot = name.indexOf('.');
        if (dot > 0) return lookupMember(name.substring(0, dot), name.substring(dot + 1));
        return switch (name) {
            case "sunAngle" -> this.sunAngle; case "shadowAngle" -> this.shadowAngle;
            case "rainStrength" -> this.rainStrength; case "wetness" -> this.wetness;
            case "frameTime" -> this.frameTime; case "frameTimeCounter" -> this.frameTimeCounter;
            case "frameCounter" -> this.frameCounter; case "worldTime" -> this.worldTime;
            case "worldDay" -> this.worldDay; case "moonPhase" -> this.moonPhase;
            case "isEyeInWater" -> this.isEyeInWater; case "eyeAltitude" -> this.camPos.y;
            case "nightVision" -> this.nightVision; case "blindness" -> this.blindness;
            case "darknessFactor" -> this.darknessFactor; case "screenBrightness" -> this.screenBrightness;
            case "viewWidth" -> this.viewW; case "viewHeight" -> this.viewH;
            case "aspectRatio" -> (float) this.viewW / (float) this.viewH;
            case "near" -> NEAR_PLANE; case "far" -> this.farPlane;
            default -> name.startsWith("BIOME_") ? IrisBiomeUniforms.lookupBiomeConst(name) : 0.0f;
        };
    }
    private float lookupMember(String base, String c) {
        if (c.length() == 1) {
            float[] cv = this.evalVars.get(base);
            if (cv != null) return switch (c.charAt(0)) {
                case 'x', 'r' -> cv[0]; case 'y', 'g' -> cv[1]; case 'z', 'b' -> cv[2]; case 'w', 'a' -> cv[3]; default -> 0.0f;
            };
            Vector3f v = switch (base) {
                case "sunPosition" -> this.sunPos; case "moonPosition" -> this.moonPos;
                case "shadowLightPosition" -> this.shadowLightPos; case "upPosition" -> this.upPos;
                case "cameraPosition" -> this.camPos; case "previousCameraPosition" -> this.prevCamPos;
                case "skyColor" -> this.skyCol; case "fogColor" -> this.fogCol; default -> null;
            };
            if (v != null) return switch (c.charAt(0)) {
                case 'x', 'r' -> v.x; case 'y', 'g' -> v.y; case 'z', 'b' -> v.z; default -> 0.0f;
            };
            return switch (base) {
                case "eyeBrightness" -> c.charAt(0) == 'x' ? this.eyeBrightBlock : c.charAt(0) == 'y' ? this.eyeBrightSky : 0.0f;
                case "eyeBrightnessSmooth" -> c.charAt(0) == 'x' ? this.eyeBrightBlockSmooth : c.charAt(0) == 'y' ? this.eyeBrightSkySmooth : 0.0f;
                default -> 0.0f;
            };
        }
        if (c.length() == 3 && c.charAt(1) == '.') {
            int col = c.charAt(0) - '0', row = c.charAt(2) - '0';
            if (col < 0 || col > 3 || row < 0 || row > 3) return 0.0f;
            Matrix4f m = switch (base) {
                case "gbufferProjection" -> this.projection; case "gbufferProjectionInverse" -> this.projectionInv;
                case "gbufferModelView" -> this.modelView; case "gbufferModelViewInverse" -> this.modelViewInv;
                case "shadowModelView" -> this.shadowModelView; case "shadowProjection" -> this.shadowProjection;
                default -> null;
            };
            return m != null ? m.get(col, row) : 0.0f;
        }
        return 0.0f;
    }

    private void logPackOnce(ShaderPack pack, IrisPackData iris) {
        if (pack == null || pack == this.loggedPack) return;
        this.loggedPack = pack;
        StringBuilder sb = new StringBuilder(); String slotLog = "";
        if (iris != null) {
            for (String k : LOG_CUSTOM) { float[] v = this.evalVars.get(k); if (v != null) sb.append(sb.isEmpty() ? "" : " ").append(k).append('=').append(fmtVal(v)); }
            slotLog = IrisBiomeUniforms.formatLogSlots(iris.customUniformSlots(), this.evalVars);
        }
        LOGGER.info("[shaderpack] Iris UBO '{}': sunAngle={} shadowRes={} eyeBright=({},{}) sky=({},{},{}) fog=({},{},{}) custom=[{}]{}",
            pack.id(), f3(this.sunAngle), this.shadowMapRes, this.eyeBrightBlock, this.eyeBrightSky, f3(this.skyCol.x), f3(this.skyCol.y), f3(this.skyCol.z), f3(this.fogCol.x), f3(this.fogCol.y), f3(this.fogCol.z), sb, slotLog);
    }
    private static String f3(float v) { return String.format(java.util.Locale.ROOT, "%.3f", v); }
    private static String fmtVal(float[] v) { return (v[1] != 0.0f || v[2] != 0.0f || v[3] != 0.0f) ? "(" + f3(v[0]) + "," + f3(v[1]) + "," + f3(v[2]) + (v[3] != 0.0f ? "," + f3(v[3]) : "") + ")" : f3(v[0]); }
    private static int mapFogType(FogType t) { return t == null ? 0 : switch (t) { case WATER -> 1; case LAVA -> 2; case POWDER_SNOW -> 3; default -> 0; }; }
    private void putMat(ByteBuffer b, int off, Matrix4f m) { m.get(this.matBuf); for (int i = 0; i < 16; i++) b.putFloat(off + i * 4, this.matBuf[i]); }
    private static void putVec3f(ByteBuffer b, int off, Vector3f v, float w) { b.putFloat(off, v.x); b.putFloat(off + 4, v.y); b.putFloat(off + 8, v.z); b.putFloat(off + 12, w); }

    private void ensureBuffer() {
        if (this.buffer != null && !this.buffer.isClosed()) return;
        long ringBytes = (long) IRIS_UBO_SLOT * ShaderPackRendererShaders.UNIFORM_RING;
        this.buffer = new Dx12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, ringBytes);
        this.view = this.buffer.map(0L, ringBytes, false, true);
        this.mapped = this.view.data(); this.mapped.order(ByteOrder.LITTLE_ENDIAN);
    }

    void resetState() {
        this.evalVars.clear(); this.smoothState = new IrisExpressionEvaluator.SmoothState();
        this.wetness = 0.0f; this.eyeBrightBlock = 0; this.eyeBrightSky = 240; this.eyeBrightBlockSmooth = 0.0f; this.eyeBrightSkySmooth = 240.0f;
        this.hasPrev = false; this.frameCounter = 0; this.cachedFrameIndex = -1L;
        this.cachedBase = -1; this.cachedPack = null; this.loggedPack = null; this.cachedW = -1; this.cachedH = -1;
        this.prevModelView.identity(); this.prevProjection.identity(); this.prevCamPos.zero();
    }

    void close() {
        if (this.view != null) { try { this.view.close(); } catch (Throwable ignored) {} this.view = null; this.mapped = null; }
        if (this.buffer != null) { try { this.buffer.close(); } catch (Throwable ignored) {} this.buffer = null; }
        this.hasPrev = false;
    }
}
