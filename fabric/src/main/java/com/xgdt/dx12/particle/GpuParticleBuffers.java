package com.xgdt.dx12.particle;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4fc;

/**
 * Per-layer direct staging buffers and uniform packing helpers for {@link GpuParticleManager}.
 */
final class GpuParticleBuffers {
    static final class LayerBucket {
        final SingleQuadParticle.Layer layer;
        final Identifier atlasLocation;
        final boolean translucent;
        final ByteBuffer staging;
        final int capacity;
        int count;

        LayerBucket(SingleQuadParticle.Layer layer, int maxParticles) {
            this.layer = layer;
            this.atlasLocation = layer.textureAtlasLocation();
            this.translucent = layer.translucent();
            this.capacity = maxParticles;
            this.staging = ByteBuffer.allocateDirect(maxParticles * GpuParticleManager.PARTICLE_INSTANCE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }

        void clear() {
            this.count = 0;
            this.staging.clear();
        }
    }

    private final IdentityHashMap<SingleQuadParticle.Layer, LayerBucket> buckets =
        new IdentityHashMap<>(GpuParticleManager.MAX_LAYERS * 2);
    private final LayerBucket[] bucketList = new LayerBucket[GpuParticleManager.MAX_LAYERS];
    private int bucketCount = 0;
    private SingleQuadParticle.Layer lastLayer = null;
    private LayerBucket lastBucket = null;

    final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(GpuParticleManager.FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    int bucketCount() {
        return this.bucketCount;
    }

    LayerBucket bucketAt(int index) {
        return this.bucketList[index];
    }

    LayerBucket getCachedBucket(SingleQuadParticle.Layer layer) {
        return (layer == this.lastLayer && this.lastBucket != null)
            ? this.lastBucket
            : getOrCreateBucket(layer);
    }

    LayerBucket getOrCreateBucket(SingleQuadParticle.Layer layer) {
        if (layer == this.lastLayer && this.lastBucket != null) {
            return this.lastBucket;
        }
        LayerBucket existing = this.buckets.get(layer);
        if (existing != null) {
            this.lastLayer = layer;
            this.lastBucket = existing;
            return existing;
        }
        if (this.bucketCount >= GpuParticleManager.MAX_LAYERS) {
            return null;
        }
        LayerBucket created = new LayerBucket(layer, GpuParticleConfig.MAX_PARTICLES);
        this.buckets.put(layer, created);
        this.bucketList[this.bucketCount++] = created;
        this.lastLayer = layer;
        this.lastBucket = created;
        return created;
    }

    static void writeInstance(
            LayerBucket bucket,
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float size,
            float u0, float u1, float v0, float v1,
            int color,
            int light) {
        ByteBuffer buf = bucket.staging;
        buf.putFloat(x).putFloat(y).putFloat(z).putFloat(size);
        buf.putFloat(u0).putFloat(v0).putFloat(u1).putFloat(v1);
        buf.putShort(packSnorm16(qx))
           .putShort(packSnorm16(qy))
           .putShort(packSnorm16(qz))
           .putShort(packSnorm16(qw));
        buf.putInt(color);
        int packedLight = (light & 0xFF) | (((light >>> 16) & 0xFF) << 8);
        buf.putInt(packedLight);
        bucket.count++;
    }

    int countAllParticles() {
        int total = 0;
        for (int i = 0; i < this.bucketCount; i++) {
            total += this.bucketList[i].count;
        }
        return total;
    }

    void clearBuckets() {
        for (int i = 0; i < this.bucketCount; i++) {
            this.bucketList[i].clear();
        }
        this.lastLayer = null;
        this.lastBucket = null;
    }

    void clearLastLayerRef() {
        this.lastLayer = null;
        this.lastBucket = null;
    }

    void writeFrameUniforms(Matrix4fc viewProj, int frameFlags, float alphaCutoff) {
        ByteBuffer u = this.frameUniforms;
        u.clear();
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        u.putFloat(alphaCutoff).putInt(frameFlags);
        // _pad[2] (8B) + _reserved[44] (176B)
        for (int i = 0; i < 46; i++) {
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

    private static short packSnorm16(float value) {
        if (value <= -1.0f) {
            return -32767;
        }
        if (value >= 1.0f) {
            return 32767;
        }
        return (short) Math.round(value * 32767.0f);
    }
}
