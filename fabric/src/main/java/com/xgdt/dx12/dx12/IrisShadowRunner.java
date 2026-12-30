package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.iris.IrisPackData;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.data.AtlasIds;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Renders the native D3D12 {@code shadowtex0} sun shadow map via
 * {@link Dx12Native#dx12GpuTerrainRenderShadow} using the 256B {@code kShadowFrameCb} layout.
 */
@Environment(EnvType.CLIENT)
final class IrisShadowRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.irisShadows", "true"));
    private static final int CB_BYTES = 256;
    private static final float SHADOW_Z_SCALE = 0.2f;
    private static final int SHADOW_BINDING_TYPE = 8;

    private static final ByteBuffer CB_BUF = ByteBuffer.allocateDirect(CB_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final Matrix4f SHADOW_VP = new Matrix4f();
    private static final Vector3f CAM_POS = new Vector3f();
    private static String lastLoggedShadowKey = "";

    private IrisShadowRunner() {}

    static boolean isActive() {
        return ENABLED && IrisGbufferRuntime.isActive();
    }

    static long renderIfActive(ShaderPack pack, long ctx, IrisUniformWriter writer, long frameIndex) {
        if (!ENABLED || pack == null || !pack.isIris() || ctx == 0L || writer == null) return 0L;
        IrisPackData iris = pack.irisData();
        if (iris == null) return 0L;
        int res = Math.max(512, Math.min(2048, iris.shadowMapResolution()));
        String idLower = pack.id() == null ? "" : pack.id().toLowerCase(Locale.ROOT);
        boolean isPhoton = idLower.contains("photon");
        int distortMode = isPhoton ? 2 : 1;
        float distortBias = isPhoton ? 0.85f : 0.85f;

        writer.shadowViewProj(SHADOW_VP);
        writer.camPos(CAM_POS);
        float shadowDist = Math.max(16.0f, writer.shadowDistance());
        packFrameCb(CB_BUF, SHADOW_VP, CAM_POS.x, CAM_POS.y, CAM_POS.z, res, shadowDist);

        long atlasView = resolveBlockAtlasView();
        long shadowView = Dx12Native.dx12GpuTerrainRenderShadow(
            ctx, CB_BUF, 0, atlasView, res, distortMode, distortBias, SHADOW_Z_SCALE);
        String shadowKey = idLower + "@" + res + ":" + distortMode + ":" + distortBias;
        if (shadowView != 0L && !shadowKey.equals(lastLoggedShadowKey)) {
            lastLoggedShadowKey = shadowKey;
            LOGGER.info("[shaderpack] Native shadowtex0 active: pack={} {}x{} mode={} bias={}",
                pack.id(), res, res, distortMode, distortBias);
        }
        return shadowView;
    }

    static void packFrameCb(ByteBuffer buf, Matrix4f vp, double camX, double camY, double camZ,
                            int res, float shadowDist) {
        buf.clear();
        vp.get(0, buf); // 0..63: row_major float4x4 viewProj (JOML col-major -> mul(float4(rp, 1), viewProj))
        // 64..159: 6 normalized inward frustum planes for GL ortho z in [-w, w]
        float r0x = vp.m00(), r0y = vp.m10(), r0z = vp.m20(), r0w = vp.m30();
        float r1x = vp.m01(), r1y = vp.m11(), r1z = vp.m21(), r1w = vp.m31();
        float r2x = vp.m02(), r2y = vp.m12(), r2z = vp.m22(), r2w = vp.m32();
        float r3x = vp.m03(), r3y = vp.m13(), r3z = vp.m23(), r3w = vp.m33();
        putPlane(buf, 64,  r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w);
        putPlane(buf, 80,  r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w);
        putPlane(buf, 96,  r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w);
        putPlane(buf, 112, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w);
        putPlane(buf, 128, r3x + r2x, r3y + r2y, r3z + r2z, r3w + r2w);
        putPlane(buf, 144, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w);
        int camSecX = (int) Math.floor(camX / 16.0), camSecY = (int) Math.floor(camY / 16.0), camSecZ = (int) Math.floor(camZ / 16.0);
        buf.putInt(160, camSecX); buf.putInt(164, camSecY); buf.putInt(168, camSecZ);
        buf.putFloat(172, (float) (camX - camSecX * 16.0));
        buf.putFloat(176, (float) (camY - camSecY * 16.0));
        buf.putFloat(180, (float) (camZ - camSecZ * 16.0));
        buf.putFloat(184, 0.0f); buf.putFloat(188, shadowDist * 2.0f);
        float invRes = res > 0 ? 1.0f / res : 0.0f;
        buf.putFloat(192, (float) res); buf.putFloat(196, (float) res); buf.putFloat(200, invRes); buf.putFloat(204, invRes);
        buf.putInt(208, 0); buf.putInt(212, 0); buf.putInt(216, 0); buf.putInt(220, 0);
        buf.putFloat(224, 0.0f); buf.putFloat(228, 0.0f); buf.putFloat(232, 0.0f); buf.putFloat(236, 0.0f);
        buf.putFloat(240, 0.0f); buf.putFloat(244, 0.0f); buf.putFloat(248, 0.1f); buf.putFloat(252, 0.0f);
    }

    static ShaderPackRendererTypes.Dx12TextureRef wrapShadowRef(long viewHandle) {
        if (viewHandle == 0L) return null;
        Dx12GpuTextureView view = Dx12GpuTextureView.wrapNonOwning(viewHandle);
        return new ShaderPackRendererTypes.Dx12TextureRef(null, view, GpuFormat.R32_FLOAT.ordinal(), SHADOW_BINDING_TYPE);
    }

    private static void putPlane(ByteBuffer buf, int off, float x, float y, float z, float w) {
        float lenSq = x * x + y * y + z * z;
        float inv = lenSq > 1e-12f ? (float) (1.0 / Math.sqrt(lenSq)) : 0.0f;
        buf.putFloat(off, x * inv); buf.putFloat(off + 4, y * inv); buf.putFloat(off + 8, z * inv); buf.putFloat(off + 12, w * inv);
    }

    private static long resolveBlockAtlasView() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getAtlasManager() == null) return 0L;
            GpuTextureView view = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS).getTextureView();
            return (view instanceof Dx12GpuTextureView dx12View) ? dx12View.handle() : 0L;
        } catch (Throwable ignored) { return 0L; }
    }
}
