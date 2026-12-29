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
    public static final int PASS_SOLID = GpuEntityPassRouter.PASS_SOLID, PASS_CUTOUT = GpuEntityPassRouter.PASS_CUTOUT,
        PASS_TRANSLUCENT = GpuEntityPassRouter.PASS_TRANSLUCENT, PASS_GLINT = GpuEntityPassRouter.PASS_GLINT,
        PASS_DECAL = GpuEntityPassRouter.PASS_DECAL, PASS_CUTOUT_CULL = GpuEntityPassRouter.PASS_CUTOUT_CULL, PASS_COUNT = GpuEntityPassRouter.PASS_COUNT;
    public static final int FLAG_CUTOUT_DISCARD = GpuEntityPassRouter.FLAG_CUTOUT_DISCARD, FLAG_NO_BACKFACE_CULL = GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL,
        FLAG_EMISSIVE = GpuEntityPassRouter.FLAG_EMISSIVE, FLAG_TRANSLUCENT = GpuEntityPassRouter.FLAG_TRANSLUCENT;
    public static final int FLAG_SPRITE_UV = GpuEntityPassRouter.FLAG_SPRITE_UV, FLAG_DEPTH_BIAS = GpuEntityPassRouter.FLAG_DEPTH_BIAS,
        FLAG_GLINT = GpuEntityPassRouter.FLAG_GLINT, FLAG_ARMOR_GLINT = GpuEntityPassRouter.FLAG_ARMOR_GLINT;
    public static final int FRAME_FLAG_FLIP_Y = 1, FRAME_FLAG_REVERSE_Z = 1 << 1, FRAME_FLAG_ENABLE_FOG = 1 << 2;
    public static final int PART_INSTANCE_BYTES = 96;
    public static final int SHADOW_INSTANCE_BYTES = 80;
    public static final int FRAME_UNIFORMS_BYTES = 256;
    private static final GpuEntityManager INSTANCE = new GpuEntityManager();
    public static GpuEntityManager getInstance() { return INSTANCE; }

    private final GpuEntityGeometryCache geometryCache = new GpuEntityGeometryCache();
    private final GpuEntitySkinRegistry skinRegistry = new GpuEntitySkinRegistry();
    private final GpuEntityPartWalker partWalker = new GpuEntityPartWalker();
    private final GpuEntityPoseBatcher poseBatcher = new GpuEntityPoseBatcher();
    private final GpuBeRuntime beRuntime = new GpuBeRuntime();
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
    private boolean worldStaticPending = false;
    private boolean dirtyUploads = false;
    private boolean staticPendingUploads = false;
    private boolean bootstrapFlushed = false;
    private int lastSolidDrawn, lastCutoutDrawn, lastCutoutCullDrawn;
    private float l0x = 0.2f, l0y = 1.0f, l0z = -0.7f, l1x = -0.2f, l1y = 1.0f, l1z = 0.7f;
    private float fogR = 0.75f, fogG = 0.85f, fogB = 1.0f, fogA = 0.0f, fogStart = 10000.0f, fogEnd = 20000.0f, alphaCutoff = 0.1f;
    private float glintOffsetX = 0.0f, glintOffsetY = 0.0f, glintScaleX = 1.0f, glintScaleY = 1.0f;
    private boolean glintTransformExplicit = false;

    private GpuEntityManager() { this.buffers = new GpuEntityBuffers(GpuEntityConfig.MAX_INSTANCES, GpuEntityConfig.MAX_SHADOWS); }

    public boolean ensureInitialized() {
        if (this.initialized) { if (GpuBeConfig.ENABLED) this.beRuntime.ensureInitialized(); return Dx12GpuEntitiesNative.isReady(); }
        if (this.initAttempted || !GpuEntityConfig.shouldUseGpuEntities()
                || !Dx12GpuEntitiesNative.isLibraryLoaded() || Dx12Device.sharedEncoder() == null) return false;
        this.initAttempted = true;
        boolean ok = Dx12GpuEntitiesNative.init(
            GpuEntityConfig.MAX_ARENA_VERTICES, GpuEntityConfig.MAX_ARENA_INDICES,
            GpuEntityConfig.MAX_INSTANCES, GpuEntityConfig.MAX_SHADOWS);
        this.initialized = ok;
        if (!ok) System.err.println("[dx12-gpu-entity] init failed: " + Dx12GpuEntitiesNative.getLastError());
        else if (GpuBeConfig.ENABLED) this.beRuntime.ensureInitialized();
        return ok;
    }

    public void setFrameLighting(float d0x, float d0y, float d0z, float d1x, float d1y, float d1z) { this.l0x = d0x; this.l0y = d0y; this.l0z = d0z; this.l1x = d1x; this.l1y = d1y; this.l1z = d1z; }
    public void setFrameFog(float r, float g, float b, float a, float start, float end, float cutoff) { this.fogR = r; this.fogG = g; this.fogB = b; this.fogA = a; this.fogStart = start; this.fogEnd = end; this.alphaCutoff = cutoff; }
    public void setGlintTransform(float ox, float oy, float sx, float sy) { this.glintOffsetX = ox; this.glintOffsetY = oy; this.glintScaleX = sx; this.glintScaleY = sy; this.glintTransformExplicit = true; }

    public boolean isInitialized() { return this.initialized; }
    public boolean isBeEngineReady() { return this.beRuntime.isReady(); }
    public java.util.Map<String, Object> snapshotBeDiag() { return this.beRuntime.snapshotDiag(); }
    public static boolean isNativeSortAvailable() { return nativeSortAvailable; }
    public boolean isInFrame() { return this.inFrame; }
    public boolean isModelEligible(Model<?> model) { return GpuEntityGeometryCache.isModelEligible(model); }
    public long getFrameSerial() { return this.frameSerial; }
    public int getCacheEpoch() { return this.cacheEpoch; }

    public void beginFrame() {
        this.frameSerial++;
        this.inFrame = true;
        this.worldExtractActive = false; this.worldStaticPending = false;
        if (this.skinRegistry.drainPendingSkinCloses(this.initialized)) this.cacheEpoch++;
        this.buffers.reset(); this.poseBatcher.reset();
        StaticBlockEntityCache.getInstance().syncFrameAndEpoch(this.frameSerial, this.cacheEpoch);
    }

    public void beginWorldExtractFrame() {
        if (!GpuEntityConfig.shouldUseGpuEntities() || !ensureInitialized()) {
            this.inFrame = false; this.worldExtractActive = false; this.worldStaticPending = false;
            return;
        }
        beginFrame();
        this.worldExtractActive = true;
    }

    public void beginPrepareFrame() {
        if (this.worldExtractActive) {
            this.worldExtractActive = false; this.worldStaticPending = true;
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

    boolean emitSectionBatch(StaticBlockEntitySectionBatch batch, float secDx, float secDy, float secDz) {
        if (!this.inFrame || batch == null || batch.partCount <= 0 || batch.packedRecords == null) return false;
        if (batch.uniformPass >= 0) {
            return this.buffers.emitSectionUniform(batch.packedRecords, batch.baseTx, batch.baseTy, batch.baseTz,
                batch.uniformPass, batch.partCount, secDx, secDy, secDz);
        }
        return this.buffers.emitPrebakedInstance(batch.packedRecords, batch.passes, batch.partCount, secDx, secDy, secDz);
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

        int pass = GpuEntityPassRouter.resolvePass(flags, GpuEntityConfig.ENTITY_CUTOUT_CULL_FIX);
        boolean spriteUv = (flags & FLAG_SPRITE_UV) != 0;
        float u0v = spriteUv ? u0 : 0.0f, v0v = spriteUv ? v0 : 0.0f, u1v = spriteUv ? u1 : 1.0f, v1v = spriteUv ? v1 : 1.0f;
        int lightOverlay = GpuEntityUniformsAndSort.packLightOverlay(lightCoords, overlayCoords);
        int bias = (state instanceof EntityStateReuse.EntityIdHolder h) ? h.dx12_getDepthBiasBucket() : 0;
        if (GpuEntityPoseBatcher.ENABLED && !StaticBlockEntityCache.isCapturing()) {
            int emitted = this.poseBatcher.captureModel(this.geometryCache, model.root(), pose, pass, tintedColor, lightOverlay, skinSlot, flags, u0v, v0v, u1v, v1v, bias);
            if (this.geometryCache.consumeDirtyUploads()) this.dirtyUploads = true;
            return emitted >= 0;
        }
        ByteBuffer dst = this.buffers.passBuffers[pass];
        this.partWalker.loadRootPose(pose);
        int savedPos = dst.position(), savedCount = this.buffers.passCounts[pass];
        int emitted = this.partWalker.walkPart(this.geometryCache, model.root(), 0, dst, pass, tintedColor, lightOverlay, skinSlot, flags, u0v, v0v, u1v, v1v, bias);
        if (this.geometryCache.consumeDirtyUploads()) this.dirtyUploads = true;
        if (emitted < 0) { dst.position(savedPos); this.buffers.passCounts[pass] = savedCount; return false; }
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

    public boolean hasPendingUploads() { return this.dirtyUploads || this.staticPendingUploads || !this.bootstrapFlushed || this.beRuntime.hasPendingUploads(); }
    public void markStaticPendingUpload() { this.staticPendingUploads = true; }
    public boolean isWorldStaticPending() { return this.worldStaticPending; }
    public boolean consumeWorldStaticDraw() { boolean p = this.worldStaticPending; this.worldStaticPending = false; return p; }
    public boolean hasStaticSections() { return this.beRuntime.hasSections() || (this.initialized && Dx12GpuEntitiesNative.isLibraryLoaded() && Dx12GpuEntitiesNative.getStaticSectionCount() > 0); }
    public void drawPreparedBe(long cmdCtx, boolean hasDepth, int w, int h) { this.beRuntime.drawPrepared(cmdCtx, hasDepth, w, h); }
    public void clearStaticSections() { this.beRuntime.clearSections(); if (this.initialized && Dx12GpuEntitiesNative.isLibraryLoaded()) Dx12GpuEntitiesNative.clearStaticSections(); this.staticPendingUploads = false; }
    public void renderStaticSections(long cmdCtx, double camX, double camY, double camZ, long lm, boolean hasDepth, boolean flipY, int w, int h) {
        if (this.initialized && cmdCtx != 0L && Dx12GpuEntitiesNative.getStaticSectionCount() > 0) Dx12GpuEntitiesNative.renderStaticSections(cmdCtx, camX, camY, camZ, lm, hasDepth, flipY, w, h);
    }
    public void renderStaticSectionsWithViewProj(long cmdCtx, Matrix4fc viewProj, double camX, double camY, double camZ, long lightmapViewHandle, boolean hasDepth, boolean flipY, int width, int height) {
        this.beRuntime.render(cmdCtx, viewProj, camX, camY, camZ, this.l0x, this.l0y, this.l0z, this.l1x, this.l1y, this.l1z,
            this.fogR, this.fogG, this.fogB, this.fogA, this.fogStart, this.fogEnd, this.alphaCutoff, lightmapViewHandle, hasDepth, flipY, width, height);
        renderStaticSections(cmdCtx, camX, camY, camZ, lightmapViewHandle, hasDepth, flipY, width, height);
    }
    public void onPrologueUploadsFlushed() {
        this.geometryCache.consumeDirtyUploads();
        this.dirtyUploads = false; this.staticPendingUploads = false; this.bootstrapFlushed = true;
    }

    public boolean preparePrePass(long cmdCtx, Matrix4fc viewProj, double camX, double camY, double camZ, long lm, long shadowTex, boolean hasDepth, boolean flipY) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null) return false;
        if (!prepareDraw(cmdCtx, viewProj, flipY)) return false;
        Dx12GpuEntitiesNative.prepareFrame(cmdCtx, lm, shadowTex);
        if (!this.beRuntime.hasSections()) return false;
        return this.beRuntime.prepareAndCull(cmdCtx, viewProj, camX, camY, camZ, this.l0x, this.l0y, this.l0z, this.l1x, this.l1y, this.l1z,
            this.fogR, this.fogG, this.fogB, this.fogA, this.fogStart, this.fogEnd, this.alphaCutoff, lm, hasDepth, flipY);
    }
    public boolean prepareDraw(long cmdCtx, Matrix4fc viewProj, boolean flipY) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null) return false;
        if (this.geometryCache.consumeDirtyUploads() || this.dirtyUploads || this.staticPendingUploads || !this.bootstrapFlushed || this.beRuntime.hasPendingUploads()) {
            Dx12GpuEntitiesNative.flushMeshUploads(cmdCtx);
            this.beRuntime.flushUploads(cmdCtx);
            this.dirtyUploads = false; this.staticPendingUploads = false; this.bootstrapFlushed = true;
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
        int drawn = Math.max(0, count);
        if (count > 0) {
            this.buffers.passCounts[pass] = 0;
            ByteBuffer buf = this.buffers.passBuffers[pass];
            if (pass == PASS_TRANSLUCENT && count > 1) buf = sortTranslucentBackToFront(buf, count);
            Dx12GpuEntitiesNative.renderParts(cmdCtx, pass, buf, 0, count, lightmapViewHandle, hasDepth, flipY, width, height);
            buf.clear();
        }
        if (this.poseBatcher.hasPending(pass)) {
            int posed = this.poseBatcher.flushPass(cmdCtx, pass, lightmapViewHandle, hasDepth, flipY, width, height);
            if (posed > 0) drawn += posed;
        }
        if (drawn > 0) {
            if (pass == PASS_SOLID) this.lastSolidDrawn = drawn;
            else if (pass == PASS_CUTOUT) this.lastCutoutDrawn = drawn;
            else if (pass == PASS_CUTOUT_CULL) this.lastCutoutCullDrawn = drawn;
        }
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
        clearStaticSections();
        this.dirtyUploads = false;
        this.inFrame = false;
        this.worldExtractActive = false;
        this.buffers.reset(); this.poseBatcher.reset();
    }

    public void shutdown() {
        clearAll();
        this.beRuntime.shutdown();
        if (this.initialized && Dx12GpuEntitiesNative.isLibraryLoaded()) Dx12GpuEntitiesNative.shutdown();
        this.initialized = false; this.initAttempted = false; this.inFrame = false; this.worldExtractActive = false; this.bootstrapFlushed = false;
    }

    public int getSolidCount() { return this.buffers.passCounts[PASS_SOLID] + this.poseBatcher.getPendingCmdCount(PASS_SOLID); }
    public int getCutoutCount() { return this.buffers.passCounts[PASS_CUTOUT] + this.poseBatcher.getPendingCmdCount(PASS_CUTOUT); }
    public int getCutoutCullCount() { return this.buffers.passCounts[PASS_CUTOUT_CULL] + this.poseBatcher.getPendingCmdCount(PASS_CUTOUT_CULL); }
    public int getTranslucentCount() { return this.buffers.passCounts[PASS_TRANSLUCENT] + this.poseBatcher.getPendingCmdCount(PASS_TRANSLUCENT); }
    public int getGlintCount() { return this.buffers.passCounts[PASS_GLINT] + this.poseBatcher.getPendingCmdCount(PASS_GLINT); }
    public int getDecalCount() { return this.buffers.passCounts[PASS_DECAL] + this.poseBatcher.getPendingCmdCount(PASS_DECAL); }
    public int getShadowCount() { return this.buffers.shadowCount; }
    public int getLastSolidDrawn() { return this.lastSolidDrawn; }
    public int getLastCutoutDrawn() { return this.lastCutoutDrawn; }
    public int getLastCutoutCullDrawn() { return this.lastCutoutCullDrawn; }
}
