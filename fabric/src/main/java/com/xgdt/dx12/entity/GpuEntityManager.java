package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import java.nio.ByteBuffer;
import net.minecraft.client.model.Model;
import org.joml.Matrix4fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-frame zero-allocation collector and dispatcher for GPU-driven instanced entity rendering.
 *
 * <p>Binary layouts (little-endian):
 * <ul>
 *   <li>{@code GpuEntityPartInstance} (96B): {@code float m00..m23 (48B); int tintColor, lightOverlay, skinIndex, flags, baseIndex, indexCount, baseVertex; float u0, v0, u1, v1; int entityBiasBucket;}</li>
 *   <li>{@code GpuShadowInstance} (80B): {@code float m00..m23 (48B); float minX, maxX, y, minZ, maxZ, radius, alpha, _pad;}</li>
 *   <li>{@code GpuEntityFrameUniforms} (256B): {@code float viewProj[16] (64B); lightDir0[4]; lightDir1[4]; fogColor[4]; fogStart, fogEnd, alphaCutoff, flags; entityGlintRow0[4]; entityGlintRow1[4]; armorGlintRow0[4]; armorGlintRow1[4]; int[16] _reserved;}</li>
 * </ul>
 */
public final class GpuEntityManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");
    public static final int PASS_SOLID = 0;
    public static final int PASS_CUTOUT = 1;
    public static final int PASS_TRANSLUCENT = 2;
    public static final int PASS_GLINT = 3;
    public static final int PASS_DECAL = 4;
    public static final int PASS_CUTOUT_CULL = 5;
    public static final int PASS_COUNT = 6;

    public static final int FLAG_CUTOUT_DISCARD = 1;
    public static final int FLAG_NO_BACKFACE_CULL = 1 << 1;
    public static final int FLAG_EMISSIVE = 1 << 2;
    public static final int FLAG_TRANSLUCENT = 1 << 3;
    public static final int FLAG_SPRITE_UV = 1 << 4;
    public static final int FLAG_DEPTH_BIAS = 1 << 5;
    public static final int FLAG_GLINT = 1 << 6;
    public static final int FLAG_ARMOR_GLINT = 1 << 7;

    // Frame uniform flags (MUST match dx12_gpu_entities.h kFrameFlag*)
    public static final int FRAME_FLAG_FLIP_Y = 1;
    public static final int FRAME_FLAG_REVERSE_Z = 1 << 1;
    public static final int FRAME_FLAG_ENABLE_FOG = 1 << 2;

    public static final int PART_INSTANCE_BYTES = 96;
    public static final int SHADOW_INSTANCE_BYTES = 80;
    public static final int FRAME_UNIFORMS_BYTES = 256;
    private static final GpuEntityManager INSTANCE = new GpuEntityManager();
    public static GpuEntityManager getInstance() { return INSTANCE; }

    private final GpuEntityGeometryCache geometryCache = new GpuEntityGeometryCache();
    private final GpuEntitySkinRegistry skinRegistry = new GpuEntitySkinRegistry();
    private final GpuEntityPartWalker partWalker = new GpuEntityPartWalker();
    private final GpuEntityBuffers buffers;
    private final int[] skinFlagsOut = new int[1];
    private static boolean nativeSortAvailable = true;

    /** Native C++ stable back-to-front sort for 96-byte {@code GpuEntityPartInstance} records. */
    private static native int sortTranslucentNative(ByteBuffer src, ByteBuffer dst, int count);

    private long frameSerial = 1L;
    private int cacheEpoch = 1;
    private boolean initAttempted = false;
    private boolean initialized = false;
    private boolean inFrame = false;
    private boolean worldExtractActive = false;
    private boolean dirtyUploads = false;
    private boolean bootstrapFlushed = false;

    // Frame lighting/fog/glint defaults (updated via setters).
    private float l0x = 0.2f, l0y = 1.0f, l0z = -0.7f;
    private float l1x = -0.2f, l1y = 1.0f, l1z = 0.7f;
    private float fogR = 0.75f, fogG = 0.85f, fogB = 1.0f, fogA = 0.0f;
    private float fogStart = 10000.0f, fogEnd = 20000.0f;
    private float alphaCutoff = 0.1f;
    private float glintOffsetX = 0.0f, glintOffsetY = 0.0f;
    private float glintScaleX = 1.0f, glintScaleY = 1.0f;
    private boolean glintTransformExplicit = false;

    private GpuEntityManager() { this.buffers = new GpuEntityBuffers(GpuEntityConfig.MAX_INSTANCES, GpuEntityConfig.MAX_SHADOWS); }

    public boolean ensureInitialized() {
        if (this.initialized) return Dx12GpuEntitiesNative.isReady();
        if (this.initAttempted || !GpuEntityConfig.shouldUseGpuEntities()
                || !Dx12GpuEntitiesNative.isLibraryLoaded()
                || Dx12Device.sharedEncoder() == null) {
            return false;
        }
        this.initAttempted = true;
        boolean ok = Dx12GpuEntitiesNative.init(
            GpuEntityConfig.MAX_ARENA_VERTICES, GpuEntityConfig.MAX_ARENA_INDICES,
            GpuEntityConfig.MAX_INSTANCES, GpuEntityConfig.MAX_SHADOWS);
        this.initialized = ok;
        if (!ok) {
            System.err.println("[dx12-gpu-entity] init failed: " + Dx12GpuEntitiesNative.getLastError());
        }
        return ok;
    }

    public void setFrameLighting(float d0x, float d0y, float d0z, float d1x, float d1y, float d1z) {
        this.l0x = d0x; this.l0y = d0y; this.l0z = d0z; this.l1x = d1x; this.l1y = d1y; this.l1z = d1z;
    }
    public void setFrameFog(float r, float g, float b, float a, float start, float end, float cutoff) {
        this.fogR = r; this.fogG = g; this.fogB = b; this.fogA = a;
        this.fogStart = start; this.fogEnd = end; this.alphaCutoff = cutoff;
    }
    public void setGlintTransform(float ox, float oy, float sx, float sy) {
        this.glintOffsetX = ox; this.glintOffsetY = oy; this.glintScaleX = sx; this.glintScaleY = sy;
        this.glintTransformExplicit = true;
    }

    public boolean isInitialized() { return this.initialized; }
    public static boolean isNativeSortAvailable() { return nativeSortAvailable; }
    public boolean isInFrame() { return this.inFrame; }
    public boolean isModelEligible(Model<?> model) { return GpuEntityGeometryCache.isModelEligible(model); }
    public long getFrameSerial() { return this.frameSerial; }
    public int getCacheEpoch() { return this.cacheEpoch; }

    public void beginFrame() {
        this.frameSerial++;
        this.inFrame = true;
        this.worldExtractActive = false;
        if (this.skinRegistry.drainPendingSkinCloses(this.initialized)) this.cacheEpoch++;
        this.buffers.reset();
        StaticBlockEntityCache.getInstance().syncFrameAndEpoch(this.frameSerial, this.cacheEpoch);
    }

    public void beginWorldExtractFrame() {
        if (!GpuEntityConfig.shouldUseGpuEntities() || !ensureInitialized()) {
            this.inFrame = false;
            this.worldExtractActive = false;
            return;
        }
        beginFrame();
        this.worldExtractActive = true;
    }

    public void beginPrepareFrame() {
        if (this.worldExtractActive) {
            this.worldExtractActive = false;
            return;
        }
        beginFrame();
    }

    public boolean emitPrebakedEntry(StaticBlockEntityCache.CachedEntry hit, float dx, float dy, float dz) {
        if (!this.inFrame || hit == null || hit.partCount <= 0 || hit.records == null) return false;
        if (hit.uniformPass >= 0) {
            return this.buffers.emitPrebakedUniform(hit.records, hit.baseTx, hit.baseTy, hit.baseTz, hit.uniformPass, hit.partCount, dx, dy, dz);
        }
        return this.buffers.emitPrebakedInstance(hit.records, hit.passes, hit.partCount, dx, dy, dz);
    }

    /** Emits pre-baked 96-byte part records directly into the matching pass staging buffers. */
    public boolean emitPrebakedInstance(byte[] records, int[] passes, int partCount, float dx, float dy, float dz) {
        return this.inFrame && partCount > 0 && records != null && passes != null
            && this.buffers.emitPrebakedInstance(records, passes, partCount, dx, dy, dz);
    }

    public void rollbackShadows(int savedCount) { this.buffers.rollbackShadows(savedCount); }

    public boolean tryCaptureModel(Model<?> model, Object state, Matrix4fc pose,
                                   long textureViewHandle, int lightCoords, int overlayCoords,
                                   int tintedColor, int flags) {
        return tryCaptureModel(model, state, pose, textureViewHandle, lightCoords, overlayCoords,
            tintedColor, flags, 0.0f, 0.0f, 1.0f, 1.0f);
    }

    public boolean tryCaptureModel(Model<?> model, Object state, Matrix4fc pose,
                                   long textureViewHandle, int lightCoords, int overlayCoords,
                                   int tintedColor, int flags, float u0, float v0, float u1, float v1) {
        if (!this.inFrame || !GpuEntityConfig.shouldUseGpuEntities() || textureViewHandle == 0L || pose == null) {
            return false;
        }
        if (!ensureInitialized() || !GpuEntityGeometryCache.isModelEligible(model)) return false;
        this.skinFlagsOut[0] = 0;
        int skinSlot = this.skinRegistry.getOrRegisterSkin(textureViewHandle, this.frameSerial, this.skinFlagsOut);
        if ((this.skinFlagsOut[0] & 2) != 0) this.cacheEpoch++;
        if ((this.skinFlagsOut[0] & 1) != 0) this.dirtyUploads = true;
        if (skinSlot < 0) return false;

        int pass = ((flags & FLAG_GLINT) != 0) ? PASS_GLINT
            : ((flags & FLAG_DEPTH_BIAS) != 0) ? PASS_DECAL
            : ((flags & FLAG_TRANSLUCENT) != 0) ? PASS_TRANSLUCENT
            : ((flags & FLAG_NO_BACKFACE_CULL) != 0) ? PASS_CUTOUT
            : ((flags & FLAG_CUTOUT_DISCARD) != 0) ? PASS_CUTOUT_CULL
            : PASS_SOLID;
        ByteBuffer dst = this.buffers.passBuffers[pass];
        this.partWalker.loadRootPose(pose);
        boolean spriteUv = (flags & FLAG_SPRITE_UV) != 0;
        int depthBiasBucket = (state instanceof EntityStateReuse.EntityIdHolder holder)
            ? holder.dx12_getDepthBiasBucket() : 0;
        int savedPos = dst.position();
        int savedCount = this.buffers.passCounts[pass];
        int emitted = this.partWalker.walkPart(this.geometryCache, model.root(), 0, dst, pass,
            tintedColor, GpuEntityUniformsAndSort.packLightOverlay(lightCoords, overlayCoords),
            skinSlot, flags, spriteUv ? u0 : 0.0f, spriteUv ? v0 : 0.0f,
            spriteUv ? u1 : 1.0f, spriteUv ? v1 : 1.0f, depthBiasBucket);
        if (this.geometryCache.consumeDirtyUploads()) this.dirtyUploads = true;
        if (emitted < 0) {
            dst.position(savedPos);
            this.buffers.passCounts[pass] = savedCount;
            return false;
        }
        this.buffers.passCounts[pass] += emitted;
        return true;
    }

    public boolean captureShadow(Matrix4fc pose, float minX, float maxX, float y,
                                 float minZ, float maxZ, float radius, float alpha) {
        if (!this.inFrame || alpha <= 0.004f || radius <= 0.0f || maxX <= minX || maxZ <= minZ || pose == null) {
            return false;
        }
        if (!GpuEntityConfig.shouldUseGpuEntities() || !ensureInitialized()) return false;
        return this.buffers.writeShadow(pose, minX, maxX, y, minZ, maxZ, radius, alpha);
    }

    public boolean hasPendingUploads() { return this.dirtyUploads || !this.bootstrapFlushed; }

    public void onPrologueUploadsFlushed() {
        this.geometryCache.consumeDirtyUploads();
        this.dirtyUploads = false;
        this.bootstrapFlushed = true;
    }

    public boolean prepareDraw(long cmdCtx, Matrix4fc viewProj, boolean flipY) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null) return false;
        if (this.geometryCache.consumeDirtyUploads() || this.dirtyUploads || !this.bootstrapFlushed) {
            Dx12GpuEntitiesNative.flushMeshUploads(cmdCtx);
            this.dirtyUploads = false;
            this.bootstrapFlushed = true;
        }
        int frameFlags = FRAME_FLAG_REVERSE_Z | (flipY ? FRAME_FLAG_FLIP_Y : 0)
            | (this.fogA > 0.0f ? FRAME_FLAG_ENABLE_FOG : 0);
        GpuEntityUniformsAndSort.writeFrameUniforms(this.buffers.frameUniforms, viewProj, frameFlags,
            this.l0x, this.l0y, this.l0z, this.l1x, this.l1y, this.l1z,
            this.fogR, this.fogG, this.fogB, this.fogA, this.fogStart, this.fogEnd, this.alphaCutoff,
            this.glintTransformExplicit, this.glintOffsetX, this.glintOffsetY, this.glintScaleX, this.glintScaleY);
        return Dx12GpuEntitiesNative.setFrameUniforms(cmdCtx, this.buffers.frameUniforms, 0);
    }

    public void renderCapturedPass(long cmdCtx, int pass, long lightmapViewHandle,
                                   boolean hasDepth, boolean flipY, int width, int height) {
        if (!this.initialized || cmdCtx == 0L || pass < 0 || pass >= PASS_COUNT) return;
        int count = this.buffers.passCounts[pass];
        if (count <= 0) return;
        this.buffers.passCounts[pass] = 0;
        ByteBuffer buf = this.buffers.passBuffers[pass];
        if (pass == PASS_TRANSLUCENT && count > 1) buf = sortTranslucentBackToFront(buf, count);
        Dx12GpuEntitiesNative.renderParts(cmdCtx, pass, buf, 0, count, lightmapViewHandle, hasDepth, flipY, width, height);
        buf.clear();
    }

    private ByteBuffer sortTranslucentBackToFront(ByteBuffer src, int count) {
        ByteBuffer dst = this.buffers.sortScratch;
        if (nativeSortAvailable && Dx12GpuEntitiesNative.isLibraryLoaded()) {
            try {
                int rc = sortTranslucentNative(src, dst, count);
                if (rc == 0) return src;
                if (rc > 0) return this.buffers.swapTranslucentScratch(src, dst);
            } catch (UnsatisfiedLinkError e) {
                nativeSortAvailable = false;
                LOGGER.warn("Dx12GpuEntities native translucent sort unavailable; falling back to Java merge sort: {}",
                    e.toString());
            }
        }
        if (GpuEntityUniformsAndSort.sortTranslucentBackToFrontJava(
                src, dst, count, this.buffers.sortIdx, this.buffers.sortTmp, this.buffers.sortDistSq)) {
            return this.buffers.swapTranslucentScratch(src, dst);
        }
        return src;
    }

    public void renderCapturedShadows(long cmdCtx, long shadowTexViewHandle,
                                      boolean hasDepth, boolean flipY, int width, int height) {
        if (!this.initialized || cmdCtx == 0L || this.buffers.shadowCount <= 0) return;
        int count = this.buffers.shadowCount;
        this.buffers.shadowCount = 0;
        Dx12GpuEntitiesNative.renderShadows(cmdCtx, this.buffers.shadowInstances, 0, count,
            shadowTexViewHandle, hasDepth, flipY, width, height);
        this.buffers.shadowInstances.clear();
    }

    public void flushAndRenderPass(long cmdCtx, int pass, Matrix4fc viewProj,
                                   long lightmapViewHandle, boolean hasDepth, boolean flipY, int width, int height) {
        if (prepareDraw(cmdCtx, viewProj, flipY)) {
            renderCapturedPass(cmdCtx, pass, lightmapViewHandle, hasDepth, flipY, width, height);
        }
    }

    public void flushAndRenderShadows(long cmdCtx, Matrix4fc viewProj, long shadowTexViewHandle,
                                      boolean hasDepth, boolean flipY, int width, int height) {
        if (prepareDraw(cmdCtx, viewProj, flipY)) {
            renderCapturedShadows(cmdCtx, shadowTexViewHandle, hasDepth, flipY, width, height);
        }
    }

    public static void notifyTextureViewClosed(long viewHandle) {
        if (viewHandle != 0L && INSTANCE.initialized) INSTANCE.skinRegistry.notifyTextureViewClosed(viewHandle);
    }
    public static void clearAllIfInitialized() {
        if (INSTANCE.initialized || INSTANCE.inFrame || !INSTANCE.skinRegistry.isEmpty()) INSTANCE.clearAll();
    }
    public static void shutdownIfInitialized() { if (INSTANCE.initialized) INSTANCE.shutdown(); }
    public void onTextureClosed(long textureViewHandle) {
        if (this.skinRegistry.onTextureClosed(textureViewHandle, this.initialized)) this.cacheEpoch++;
    }

    public void clearAll() {
        this.cacheEpoch++;
        this.geometryCache.clear();
        this.skinRegistry.clear(this.initialized);
        this.dirtyUploads = false;
        this.inFrame = false;
        this.worldExtractActive = false;
        this.buffers.reset();
    }

    public void shutdown() {
        clearAll();
        if (this.initialized && Dx12GpuEntitiesNative.isLibraryLoaded()) Dx12GpuEntitiesNative.shutdown();
        this.initialized = false;
        this.initAttempted = false;
        this.inFrame = false;
        this.worldExtractActive = false;
        this.bootstrapFlushed = false;
    }

    public int getSolidCount() { return this.buffers.passCounts[PASS_SOLID]; }
    public int getCutoutCount() { return this.buffers.passCounts[PASS_CUTOUT]; }
    public int getCutoutCullCount() { return this.buffers.passCounts[PASS_CUTOUT_CULL]; }
    public int getTranslucentCount() { return this.buffers.passCounts[PASS_TRANSLUCENT]; }
    public int getGlintCount() { return this.buffers.passCounts[PASS_GLINT]; }
    public int getDecalCount() { return this.buffers.passCounts[PASS_DECAL]; }
    public int getShadowCount() { return this.buffers.shadowCount; }
}
