package com.xgdt.dx12.particle;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuParticlesNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.TextureManager;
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

    private final GpuParticleBuffers buffers = new GpuParticleBuffers();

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
        this.buffers.clearBuckets();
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
        GpuParticleBuffers.LayerBucket bucket = this.buffers.getOrCreateBucket(layer);
        if (bucket == null || bucket.count >= bucket.capacity) {
            return false;
        }

        GpuParticleBuffers.writeInstance(bucket, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light);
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

        GpuParticleBuffers.LayerBucket bucket = this.buffers.getCachedBucket(layer);
        if (bucket == null || bucket.count >= bucket.capacity) {
            return false;
        }
        GpuParticleBuffers.writeInstance(bucket, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light);
        return true;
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
            int dropped = this.buffers.countAllParticles();
            if (dropped > 0) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, 0, dropped, 0L);
            }
            endFrameAndClear();
            return;
        }

        int total = this.buffers.countAllParticles();
        if (total <= 0) {
            endFrameAndClear();
            return;
        }

        if (!Dx12GpuParticlesNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, 0, total, 0L);
            endFrameAndClear();
            return;
        }

        int frameFlags = FRAME_FLAG_REVERSE_Z
            | (flipY ? FRAME_FLAG_FLIP_Y : 0);
        this.buffers.writeFrameUniforms(viewProj, frameFlags, this.alphaCutoff);

        if (!Dx12GpuParticlesNative.setFrameUniforms(cmdCtx, this.buffers.frameUniforms, 0)) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_PARTICLES, 0, total, 0L);
            endFrameAndClear();
            return;
        }

        int gpuFlushed = 0;
        int fallbackFlushed = 0;
        long bytesUploaded = FRAME_UNIFORMS_BYTES;

        for (int i = 0, n = this.buffers.bucketCount(); i < n; i++) {
            GpuParticleBuffers.LayerBucket bucket = this.buffers.bucketAt(i);
            int count = bucket.count;
            if (count <= 0) {
                continue;
            }
            long atlasViewHandle = GpuParticleBuffers.resolveTextureViewHandle(texMgr, bucket.atlasLocation);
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
        this.buffers.clearLastLayerRef();
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    private void endFrameAndClear() {
        this.buffers.clearBuckets();
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public int getTotalCapturedCount() {
        return this.buffers.countAllParticles();
    }

    public void clearAll() {
        endFrameAndClear();
    }

    public void shutdown() {
        this.buffers.clearBuckets();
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
}
