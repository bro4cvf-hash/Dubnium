package com.xgdt.dx12.particle;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuParticlesNative;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4fc;

/**
 * Per-frame zero-allocation staging collector and dispatcher for GPU-driven instanced quad particles.
 *
 * <p>Binary layouts (little-endian):
 * <ul>
 *   <li>{@code GpuParticleInstance} (48B): {@code float x, y, z, size (16B); float u0, v0, u1, v1 (16B); int16 qx, qy, qz, qw (8B); int color (4B); int light (4B);}</li>
 *   <li>{@code GpuParticleFrameUniforms} (256B): {@code float viewProj[16] (64B); float alphaCutoff (4B); int flags (4B); int _pad[2] (8B); int _reserved[44] (176B);}</li>
 * </ul>
 */
public final class GpuParticleManager {
    public static final int PARTICLE_INSTANCE_BYTES = 48;
    public static final int FRAME_UNIFORMS_BYTES = 256;
    public static final int MAX_LAYERS = 6;

    // Frame uniform flags (matches native dx12_gpu_particles.h kFrameFlag*)
    public static final int FRAME_FLAG_FLIP_Y = 1;
    public static final int FRAME_FLAG_REVERSE_Z = 1 << 1;
    public static final int FRAME_FLAG_CUTOUT = 1 << 2;

    private static final GpuParticleManager INSTANCE = new GpuParticleManager();

    public static GpuParticleManager getInstance() {
        return INSTANCE;
    }

    private static final class LayerBucket {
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
            this.staging = ByteBuffer.allocateDirect(maxParticles * PARTICLE_INSTANCE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }

        void clear() {
            this.count = 0;
            this.staging.clear();
        }
    }

    private final IdentityHashMap<SingleQuadParticle.Layer, LayerBucket> buckets =
        new IdentityHashMap<>(MAX_LAYERS * 2);
    private final LayerBucket[] bucketList = new LayerBucket[MAX_LAYERS];
    private int bucketCount = 0;
    private SingleQuadParticle.Layer lastLayer = null;
    private LayerBucket lastBucket = null;

    private final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private boolean initAttempted = false;
    private boolean initialized = false;
    private boolean inFrame = false;
    private boolean frameConfigValid = false;
    private boolean cachedParticlesEnabled = false;

    private float fogR = 0.75f, fogG = 0.85f, fogB = 1.0f, fogA = 0.0f;
    private float fogStart = 10000.0f, fogEnd = 20000.0f;
    private float alphaCutoff = 0.01f;

    private GpuParticleManager() {}

    private void refreshFrameConfig() {
        this.cachedParticlesEnabled = GpuParticleConfig.shouldUseGpuParticles();
        this.frameConfigValid = true;
    }

    public boolean ensureInitialized() {
        if (this.initialized) {
            return Dx12GpuParticlesNative.isAvailable();
        }
        if (this.initAttempted) {
            return false;
        }
        if (!GpuParticleConfig.shouldUseGpuParticles()
                || !Dx12GpuParticlesNative.isLibraryLoaded()
                || Dx12Device.sharedEncoder() == null) {
            return false;
        }
        this.initAttempted = true;
        try {
            boolean ok = Dx12GpuParticlesNative.init(GpuParticleConfig.MAX_PARTICLES);
            this.initialized = ok;
            return ok;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    public void setFrameFog(float r, float g, float b, float a, float start, float end, float cutoff) {
        this.fogR = r;
        this.fogG = g;
        this.fogB = b;
        this.fogA = a;
        this.fogStart = start;
        this.fogEnd = end;
        this.alphaCutoff = cutoff;
    }

    public boolean isInFrame() {
        return this.inFrame;
    }

    public void beginFrame() {
        clearBuckets();
        refreshFrameConfig();
        this.inFrame = true;
        if (this.initialized && Dx12GpuParticlesNative.isAvailable()) {
            Dx12GpuParticlesNative.beginFrame();
        }
    }

    /**
     * Captures a single quad particle into its per-layer direct staging buffer.
     * Parameter order matches MC 26.2 {@code QuadParticleRenderState.add}.
     *
     * @return {@code true} if captured, {@code false} if not ready, disabled, or bucket is full.
     */
    public boolean capture(
            SingleQuadParticle.Layer layer,
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float size,
            float u0, float u1, float v0, float v1,
            int color,
            int light) {
        boolean allowed = this.frameConfigValid
            ? this.cachedParticlesEnabled
            : GpuParticleConfig.shouldUseGpuParticles();
        if (layer == null || !allowed || (!this.initialized && !ensureInitialized())) {
            return false;
        }
        LayerBucket bucket = getOrCreateBucket(layer);
        if (bucket == null || bucket.count >= bucket.capacity) {
            return false;
        }

        writeInstance(bucket, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light);
        return true;
    }

    /**
     * Fast-path capture for direct {@code SingleQuadParticle} extraction.
     * Skips redundant {@code ensureInitialized()} and {@code IdentityHashMap} lookups when the
     * particle layer matches the previous particle in the same frame.
     *
     * <p>Produces bit-for-bit identical 48-byte instance encoding to {@link #capture}.
     *
     * @return {@code true} if captured, {@code false} if disabled, uninitialized, or bucket is full.
     */
    public boolean captureFast(
            SingleQuadParticle.Layer layer,
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float size,
            float u0, float u1, float v0, float v1,
            int color,
            int light) {
        if (layer == null) {
            return false;
        }
        if (!this.inFrame) {
            boolean allowed = this.frameConfigValid
                ? this.cachedParticlesEnabled
                : GpuParticleConfig.shouldUseGpuParticles();
            if (!allowed || (!this.initialized && !ensureInitialized())) {
                return false;
            }
            beginFrame();
        } else if (!this.initialized || !this.cachedParticlesEnabled) {
            return false;
        }

        LayerBucket bucket = (layer == this.lastLayer && this.lastBucket != null)
            ? this.lastBucket
            : getOrCreateBucket(layer);
        if (bucket == null || bucket.count >= bucket.capacity) {
            return false;
        }
        writeInstance(bucket, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light);
        return true;
    }

    private static void writeInstance(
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

    /**
     * Writes per-frame uniforms, flushes all non-empty layer buckets via
     * {@link Dx12GpuParticlesNative#renderBatch}, records {@link Dx12RenderProf#WAVE_PARTICLES},
     * and clears all staging buckets.
     */
    public void flushAll(long cmdCtx, Matrix4fc viewProj, TextureManager texMgr,
                         long lightmapHandle, boolean hasDepth, boolean flipY,
                         int width, int height) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null || texMgr == null) {
            int dropped = countAllParticles();
            if (dropped > 0) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, 0, dropped, 0L);
            }
            clearBuckets();
            this.inFrame = false;
            this.frameConfigValid = false;
            return;
        }

        int total = countAllParticles();
        if (total <= 0) {
            clearBuckets();
            this.inFrame = false;
            this.frameConfigValid = false;
            return;
        }

        if (!Dx12GpuParticlesNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, 0, total, 0L);
            clearBuckets();
            this.inFrame = false;
            this.frameConfigValid = false;
            return;
        }

        int frameFlags = FRAME_FLAG_REVERSE_Z
            | (flipY ? FRAME_FLAG_FLIP_Y : 0);
        writeFrameUniforms(viewProj, frameFlags);

        if (!Dx12GpuParticlesNative.setFrameUniforms(cmdCtx, this.frameUniforms, 0)) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, 0, total, 0L);
            clearBuckets();
            this.inFrame = false;
            this.frameConfigValid = false;
            return;
        }

        int gpuFlushed = 0;
        int fallbackFlushed = 0;
        long bytesUploaded = FRAME_UNIFORMS_BYTES;

        for (int i = 0; i < this.bucketCount; i++) {
            LayerBucket bucket = this.bucketList[i];
            int count = bucket.count;
            if (count <= 0) {
                continue;
            }
            long atlasViewHandle = resolveTextureViewHandle(texMgr, bucket.atlasLocation);
            if (atlasViewHandle == 0L) {
                fallbackFlushed += count;
                bucket.clear();
                continue;
            }

            boolean ok = Dx12GpuParticlesNative.renderBatch(
                cmdCtx,
                bucket.staging,
                0,
                count,
                atlasViewHandle,
                lightmapHandle,
                bucket.translucent,
                hasDepth,
                flipY,
                width,
                height
            );
            if (ok) {
                gpuFlushed += count;
                bytesUploaded += (long) count * PARTICLE_INSTANCE_BYTES;
            } else {
                fallbackFlushed += count;
            }
            bucket.clear();
        }

        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, gpuFlushed, fallbackFlushed, bytesUploaded);
        this.lastLayer = null;
        this.lastBucket = null;
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public int getTotalCapturedCount() {
        return countAllParticles();
    }

    public void clearAll() {
        clearBuckets();
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public void shutdown() {
        clearBuckets();
        if (this.initialized && Dx12GpuParticlesNative.isLibraryLoaded()) {
            try {
                Dx12GpuParticlesNative.shutdown();
            } catch (UnsatisfiedLinkError ignored) {}
        }
        this.initialized = false;
        this.initAttempted = false;
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public static void shutdownIfInitialized() {
        if (INSTANCE.initialized) {
            INSTANCE.shutdown();
        }
    }

    private LayerBucket getOrCreateBucket(SingleQuadParticle.Layer layer) {
        if (layer == this.lastLayer && this.lastBucket != null) {
            return this.lastBucket;
        }
        LayerBucket existing = this.buckets.get(layer);
        if (existing != null) {
            this.lastLayer = layer;
            this.lastBucket = existing;
            return existing;
        }
        if (this.bucketCount >= MAX_LAYERS) {
            return null;
        }
        LayerBucket created = new LayerBucket(layer, GpuParticleConfig.MAX_PARTICLES);
        this.buckets.put(layer, created);
        this.bucketList[this.bucketCount++] = created;
        this.lastLayer = layer;
        this.lastBucket = created;
        return created;
    }

    private int countAllParticles() {
        int total = 0;
        for (int i = 0; i < this.bucketCount; i++) {
            total += this.bucketList[i].count;
        }
        return total;
    }

    private void clearBuckets() {
        for (int i = 0; i < this.bucketCount; i++) {
            this.bucketList[i].clear();
        }
        this.lastLayer = null;
        this.lastBucket = null;
    }

    private static long resolveTextureViewHandle(TextureManager texMgr, Identifier location) {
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

    private void writeFrameUniforms(Matrix4fc viewProj, int frameFlags) {
        ByteBuffer u = this.frameUniforms;
        u.clear();
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        u.putFloat(this.alphaCutoff).putInt(frameFlags);
        // _pad[2] (8B) + _reserved[44] (176B)
        for (int i = 0; i < 46; i++) {
            u.putInt(0);
        }
        u.flip();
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
