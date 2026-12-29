package com.xgdt.dx12.item;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;

/**
 * Per-atlas direct staging buffers and uniform packing helpers for {@link GpuItemManager}.
 */
final class GpuItemBuffers {
    // Exact MC 26.2 TextureTransform.setupGlintTexturing() constants (matches GpuEntityUniformsAndSort).
    private static final float GLINT_ROT_RAD = 0.17453292f; // 10 degrees
    private static final float GLINT_COS = (float) Math.cos(GLINT_ROT_RAD);
    private static final float GLINT_SIN = (float) Math.sin(GLINT_ROT_RAD);
    private static final float ITEM_GLINT_SCALE = 0.5f;
    private static final double GLINT_SPEED_MULT = 8.0;
    private static final long GLINT_U_PERIOD = 110000L;
    private static final long GLINT_V_PERIOD = 30000L;

    static final class AtlasBucket {
        final Identifier atlasLocation;
        final int capacity;
        final ByteBuffer[] passBuffers = new ByteBuffer[GpuItemManager.PASS_COUNT];
        final int[] passCounts = new int[GpuItemManager.PASS_COUNT];

        AtlasBucket(Identifier atlasLocation, int maxInstances) {
            this.atlasLocation = atlasLocation;
            this.capacity = maxInstances;
            int bytes = maxInstances * GpuItemManager.INSTANCE_BYTES;
            for (int p = 0; p < GpuItemManager.PASS_COUNT; p++) {
                this.passBuffers[p] = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
            }
        }

        void clearPass(int pass) {
            this.passCounts[pass] = 0;
            this.passBuffers[pass].clear();
        }

        void clearAll() {
            for (int p = 0; p < GpuItemManager.PASS_COUNT; p++) {
                this.passCounts[p] = 0;
                this.passBuffers[p].clear();
            }
        }
    }

    private final AtlasBucket[] buckets = new AtlasBucket[GpuItemManager.MAX_ATLASES];
    private int bucketCount = 0;

    final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(GpuItemManager.FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    int bucketCount() {
        return this.bucketCount;
    }

    AtlasBucket bucketAt(int index) {
        return this.buckets[index];
    }

    boolean writeInstance(Matrix4fc pose, Identifier atlasLocation, int pass,
                          int baseVertex, int baseIndex, int indexCount,
                          int tintColor, int lightCoords, int overlayCoords, int flags) {
        AtlasBucket bucket = getOrCreateBucket(atlasLocation);
        if (bucket == null || bucket.passCounts[pass] >= bucket.capacity) {
            return false;
        }
        ByteBuffer dst = bucket.passBuffers[pass];
        if (dst.remaining() < GpuItemManager.INSTANCE_BYTES) {
            return false;
        }

        // Convert JOML column-major Matrix4fc to row-major 4x3 affine matrix (48B @0)
        dst.putFloat(pose.m00()).putFloat(pose.m10()).putFloat(pose.m20()).putFloat(pose.m30());
        dst.putFloat(pose.m01()).putFloat(pose.m11()).putFloat(pose.m21()).putFloat(pose.m31());
        dst.putFloat(pose.m02()).putFloat(pose.m12()).putFloat(pose.m22()).putFloat(pose.m32());
        dst.putInt(tintColor);                               // 4B @48
        dst.putInt(packLightOverlay(lightCoords, overlayCoords)); // 4B @52
        dst.putInt(flags);                                   // 4B @56
        dst.putInt(baseIndex);                               // 4B @60
        dst.putInt(indexCount);                              // 4B @64
        dst.putInt(baseVertex);                              // 4B @68
        dst.putInt(0);                                       // _pad[0] @72
        dst.putInt(0);                                       // _pad[1] @76
        bucket.passCounts[pass]++;
        return true;
    }

    void flushPass(long cmdCtx, int pass, TextureManager texMgr,
                   long lightmapViewHandle, boolean hasDepth, boolean flipY, int width, int height) {
        int gpuFlushed = 0, fallbackFlushed = 0;
        long bytesUploaded = 0L;
        for (int i = 0; i < this.bucketCount; i++) {
            AtlasBucket bucket = this.buckets[i];
            int count = bucket.passCounts[pass];
            if (count <= 0) continue;
            long atlasViewHandle = resolveTextureViewHandle(texMgr, bucket.atlasLocation);
            if (atlasViewHandle == 0L) {
                fallbackFlushed += count;
                bucket.clearPass(pass);
                continue;
            }
            boolean ok = com.xgdt.dx12.dx12.Dx12GpuItemsNative.renderPass(
                cmdCtx, pass, bucket.passBuffers[pass], 0, count,
                atlasViewHandle, lightmapViewHandle, hasDepth, flipY, width, height);
            if (ok) {
                gpuFlushed += count;
                bytesUploaded += (long) count * GpuItemManager.INSTANCE_BYTES;
            } else {
                fallbackFlushed += count;
            }
            bucket.clearPass(pass);
        }
        com.xgdt.dx12.dx12.Dx12RenderProf.recordWave(
            com.xgdt.dx12.dx12.Dx12RenderProf.WAVE_ITEMS, gpuFlushed, fallbackFlushed, bytesUploaded);
    }

    int getPassCount(int pass) {
        int total = 0;
        for (int i = 0; i < this.bucketCount; i++) {
            total += this.buckets[i].passCounts[pass];
        }
        return total;
    }

    void clearPass(int pass) {
        for (int i = 0; i < this.bucketCount; i++) {
            this.buckets[i].clearPass(pass);
        }
    }

    void clearBuckets() {
        for (int i = 0; i < this.bucketCount; i++) {
            this.buckets[i].clearAll();
        }
    }

    AtlasBucket findBucket(Identifier atlasLocation) {
        for (int i = 0; i < this.bucketCount; i++) {
            AtlasBucket b = this.buckets[i];
            if (b.atlasLocation == atlasLocation || b.atlasLocation.equals(atlasLocation)) {
                return b;
            }
        }
        return null;
    }

    private AtlasBucket getOrCreateBucket(Identifier atlasLocation) {
        AtlasBucket existing = findBucket(atlasLocation);
        if (existing != null) {
            return existing;
        }
        if (this.bucketCount >= GpuItemManager.MAX_ATLASES) {
            return null;
        }
        AtlasBucket created = new AtlasBucket(atlasLocation, GpuItemConfig.MAX_INSTANCES);
        this.buckets[this.bucketCount++] = created;
        return created;
    }

    void writeFrameUniforms(
            Matrix4fc viewProj, int frameFlags,
            float l0x, float l0y, float l0z,
            float l1x, float l1y, float l1z,
            float alphaCutoff,
            boolean glintTransformExplicit,
            float glintOffsetX, float glintOffsetY, float glintScaleX, float glintScaleY) {
        ByteBuffer u = this.frameUniforms;
        u.clear();
        // viewProj[16] (64B @0)
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        // lightDir0[4] (16B @64)
        u.putFloat(l0x).putFloat(l0y).putFloat(l0z).putFloat(0.0f);
        // lightDir1[4] (16B @80)
        u.putFloat(l1x).putFloat(l1y).putFloat(l1z).putFloat(0.0f);
        // MC 26.2 TextureTransform.setupGlintTexturing(scale):
        //   T(-uShift, vShift, 0) * Rz(10 deg) * S(scale)
        float gox, goy, gsx, gsy;
        float r0x, r0y, r0z, r0w, r1x, r1y, r1z;
        if (glintTransformExplicit) {
            gox = glintOffsetX;
            goy = glintOffsetY;
            gsx = glintScaleX;
            gsy = glintScaleY;
            r0x = glintScaleX; r0y = 0.0f;        r0z = glintOffsetX; r0w = 1.0f;
            r1x = 0.0f;        r1y = glintScaleY; r1z = glintOffsetY;
        } else {
            double glintSpeed = 1.0;
            float glintStrength = 0.75f;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null && mc.gameRenderer.gameRenderState() != null) {
                OptionsRenderState opts = mc.gameRenderer.gameRenderState().optionsRenderState;
                if (opts != null) {
                    glintSpeed = opts.glintSpeed;
                    glintStrength = (float) opts.glintStrength;
                }
            }
            long tMs = (long) ((double) Util.getMillis() * glintSpeed * GLINT_SPEED_MULT);
            float uShift = (float) (tMs % GLINT_U_PERIOD) / (float) GLINT_U_PERIOD;
            float vShift = (float) (tMs % GLINT_V_PERIOD) / (float) GLINT_V_PERIOD;
            gox = -uShift;
            goy = vShift;
            gsx = ITEM_GLINT_SCALE;
            gsy = ITEM_GLINT_SCALE;
            r0x = ITEM_GLINT_SCALE * GLINT_COS;
            r0y = -ITEM_GLINT_SCALE * GLINT_SIN;
            r0z = -uShift;
            r0w = glintStrength;
            r1x = ITEM_GLINT_SCALE * GLINT_SIN;
            r1y = ITEM_GLINT_SCALE * GLINT_COS;
            r1z = vShift;
        }
        // glintTransform[4] (16B @96)
        u.putFloat(gox).putFloat(goy).putFloat(gsx).putFloat(gsy);
        // alphaCutoff (4B @112), flags (4B @116), _pad[2] (8B @120)
        u.putFloat(alphaCutoff).putInt(frameFlags).putInt(0).putInt(0);
        // glintRow0[4] (16B @128): (m00, m01, tx, glintStrength)
        u.putFloat(r0x).putFloat(r0y).putFloat(r0z).putFloat(r0w);
        // glintRow1[4] (16B @144): (m10, m11, ty, 0)
        u.putFloat(r1x).putFloat(r1y).putFloat(r1z).putFloat(0.0f);
        // _reserved[24] (96B @160)
        for (int i = 0; i < 24; i++) {
            u.putInt(0);
        }
        u.flip();
    }

    static long resolveTextureViewHandle(TextureManager texMgr, Identifier location) {
        if (location == null) {
            return 0L;
        }
        AbstractTexture texture = texMgr.getTexture(location);
        if (texture == null) {
            return 0L;
        }
        GpuTextureView view = texture.getTextureView();
        if (!(view instanceof Dx12GpuTextureView dx12View)) {
            return 0L;
        }
        return dx12View.handle();
    }

    private static int packLightOverlay(int lightCoords, int overlayCoords) {
        int lmU = lightCoords & 0xFF;
        int lmV = (lightCoords >>> 16) & 0xFF;
        int ovU = overlayCoords & 0xFF;
        int ovV = (overlayCoords >>> 16) & 0xFF;
        return lmU | (lmV << 8) | (ovU << 16) | (ovV << 24);
    }
}
