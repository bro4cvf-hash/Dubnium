package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Iterator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;

/**
 * Per-frame zero-allocation collector and dispatcher for GPU-driven instanced entity rendering.
 *
 * <p>Binary layouts (little-endian):
 * <ul>
 *   <li>{@code GpuEntityPartInstance} (96B): {@code float m00..m23 (48B); int tintColor, lightOverlay, skinIndex, flags, baseIndex, indexCount, baseVertex; float u0, v0, u1, v1; int _pad;}</li>
 *   <li>{@code GpuShadowInstance} (80B): {@code float m00..m23 (48B); float minX, maxX, y, minZ, maxZ, radius, alpha, _pad;}</li>
 *   <li>{@code GpuEntityFrameUniforms} (256B): {@code float viewProj[16] (64B); lightDir0[4]; lightDir1[4]; fogColor[4]; fogStart, fogEnd, alphaCutoff, flags; entityGlintRow0[4]; entityGlintRow1[4]; armorGlintRow0[4]; armorGlintRow1[4]; int[16] _reserved;}</li>
 * </ul>
 */
public final class GpuEntityManager {
    public static final int PASS_SOLID = 0;
    public static final int PASS_CUTOUT = 1;
    public static final int PASS_TRANSLUCENT = 2;
    public static final int PASS_GLINT = 3;
    public static final int PASS_DECAL = 4;

    public static final int FLAG_CUTOUT_DISCARD = 1;
    public static final int FLAG_NO_BACKFACE_CULL = 1 << 1;
    public static final int FLAG_EMISSIVE = 1 << 2;
    public static final int FLAG_TRANSLUCENT = 1 << 3;
    public static final int FLAG_SPRITE_UV = 1 << 4;
    public static final int FLAG_DEPTH_BIAS = 1 << 5;
    public static final int FLAG_GLINT = 1 << 6;
    public static final int FLAG_ARMOR_GLINT = 1 << 7;

    // Exact MC 26.2 TextureTransform.setupGlintTexturing() constants (verified via javap).
    private static final float GLINT_ROT_RAD = 0.17453292f; // 10 degrees
    private static final float GLINT_COS = (float) Math.cos(GLINT_ROT_RAD);
    private static final float GLINT_SIN = (float) Math.sin(GLINT_ROT_RAD);
    private static final float ENTITY_GLINT_SCALE = 0.5f;
    private static final float ARMOR_GLINT_SCALE = 0.16f;
    private static final double GLINT_SPEED_MULT = 8.0;
    private static final long GLINT_U_PERIOD = 110000L;
    private static final long GLINT_V_PERIOD = 30000L;

    // Frame uniform flags (MUST match dx12_gpu_entities.h kFrameFlag*)
    public static final int FRAME_FLAG_FLIP_Y = 1;
    public static final int FRAME_FLAG_REVERSE_Z = 1 << 1;
    public static final int FRAME_FLAG_ENABLE_FOG = 1 << 2;

    public static final int PART_INSTANCE_BYTES = 96;
    public static final int SHADOW_INSTANCE_BYTES = 80;
    public static final int FRAME_UNIFORMS_BYTES = 256;

    private static final int MAX_STACK_DEPTH = 16;
    private static final float INV_16 = 1.0f / 16.0f;
    private static final int SKIN_EVICT_THRESHOLD = GpuEntityConfig.MAX_SKIN_SLOTS - 64;
    private static final int MAX_SKIN_EVICTIONS_PER_CALL = 8;

    private static final GpuEntityManager INSTANCE = new GpuEntityManager();

    public static GpuEntityManager getInstance() {
        return INSTANCE;
    }

    private static final class SkinEntry {
        final int slot;
        long lastUsedFrame;

        SkinEntry(int slot, long lastUsedFrame) {
            this.slot = slot;
            this.lastUsedFrame = lastUsedFrame;
        }
    }

    private final GpuEntityGeometryCache geometryCache = new GpuEntityGeometryCache();
    private final Long2ObjectOpenHashMap<SkinEntry> skinTable = new Long2ObjectOpenHashMap<>(256);

    // Flat affine 4x3 row-major matrix stack: 12 floats per depth level (no PoseStack/Quaternionf allocs).
    private final float[] matStack = new float[MAX_STACK_DEPTH * 12];

    private ByteBuffer solidInstances;
    private ByteBuffer cutoutInstances;
    private ByteBuffer translucentInstances;
    private ByteBuffer glintInstances;
    private ByteBuffer decalInstances;
    private ByteBuffer sortScratch;
    private ByteBuffer shadowInstances;
    private final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    // Zero-allocation scratch arrays for back-to-front translucent sorting (Java fallback).
    private final int[] sortIdx;
    private final int[] sortTmp;
    private final float[] sortDistSq;
    private static boolean nativeSortAvailable = true;

    /**
     * Native C++ stable back-to-front sort for 96-byte {@code GpuEntityPartInstance} records.
     *
     * @return {@code 1} if sorted output was written to {@code dst}, {@code 0} if {@code src} was
     *         already sorted descending ({@code dst} untouched), or {@code -1} on invalid args.
     */
    private static native int sortTranslucentNative(ByteBuffer src, ByteBuffer dst, int count);

    private int solidCount;
    private int cutoutCount;
    private int translucentCount;
    private int glintCount;
    private int decalCount;
    private int shadowCount;

    private long frameSerial = 1L;
    private int cacheEpoch = 1;
    private boolean initAttempted = false;
    private boolean initialized = false;
    private boolean inFrame = false;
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

    private GpuEntityManager() {
        int maxPart = GpuEntityConfig.MAX_INSTANCES;
        int maxShadow = GpuEntityConfig.MAX_SHADOWS;
        this.solidInstances = ByteBuffer.allocateDirect(maxPart * PART_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.cutoutInstances = ByteBuffer.allocateDirect(maxPart * PART_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.translucentInstances = ByteBuffer.allocateDirect(maxPart * PART_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.glintInstances = ByteBuffer.allocateDirect(maxPart * PART_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.decalInstances = ByteBuffer.allocateDirect(maxPart * PART_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.sortScratch = ByteBuffer.allocateDirect(maxPart * PART_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.shadowInstances = ByteBuffer.allocateDirect(maxShadow * SHADOW_INSTANCE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        this.sortIdx = new int[maxPart];
        this.sortTmp = new int[maxPart];
        this.sortDistSq = new float[maxPart];
    }

    public boolean ensureInitialized() {
        if (this.initialized) {
            return Dx12GpuEntitiesNative.isReady();
        }
        if (this.initAttempted) {
            return false;
        }
        if (!GpuEntityConfig.shouldUseGpuEntities()
                || !Dx12GpuEntitiesNative.isLibraryLoaded()
                || com.xgdt.dx12.dx12.Dx12Device.sharedEncoder() == null) {
            return false;
        }
        this.initAttempted = true;
        boolean ok = Dx12GpuEntitiesNative.init(
            GpuEntityConfig.MAX_ARENA_VERTICES,
            GpuEntityConfig.MAX_ARENA_INDICES,
            GpuEntityConfig.MAX_INSTANCES,
            GpuEntityConfig.MAX_SHADOWS
        );
        this.initialized = ok;
        if (!ok) {
            System.err.println("[dx12-gpu-entity] init failed: " + Dx12GpuEntitiesNative.getLastError());
        }
        return ok;
    }

    public void setFrameLighting(float d0x, float d0y, float d0z, float d1x, float d1y, float d1z) {
        this.l0x = d0x; this.l0y = d0y; this.l0z = d0z;
        this.l1x = d1x; this.l1y = d1y; this.l1z = d1z;
    }

    public void setFrameFog(float r, float g, float b, float a, float start, float end, float cutoff) {
        this.fogR = r; this.fogG = g; this.fogB = b; this.fogA = a;
        this.fogStart = start; this.fogEnd = end; this.alphaCutoff = cutoff;
    }

    public void setGlintTransform(float ox, float oy, float sx, float sy) {
        this.glintOffsetX = ox;
        this.glintOffsetY = oy;
        this.glintScaleX = sx;
        this.glintScaleY = sy;
        this.glintTransformExplicit = true;
    }

    public boolean isInFrame() {
        return this.inFrame;
    }

    public boolean isModelEligible(Model<?> model) {
        return GpuEntityGeometryCache.isModelEligible(model);
    }

    public long getFrameSerial() {
        return this.frameSerial;
    }

    public int getCacheEpoch() {
        return this.cacheEpoch;
    }

    public void beginFrame() {
        this.frameSerial++;
        this.inFrame = true;
        drainPendingSkinCloses();
        resetFrameBuffers();
        StaticBlockEntityCache.getInstance().syncFrameAndEpoch(this.frameSerial, this.cacheEpoch);
    }

    /**
     * Emits pre-baked 96-byte part records directly into the matching pass staging buffers,
     * adding {@code (dx, dy, dz)} to each record's translation floats {@code m03, m13, m23}.
     * Zero allocations, zero trig, zero {@code ModelPart} traversal.
     */
    public boolean emitPrebakedInstance(byte[] records, int[] passes, int partCount,
                                        float dx, float dy, float dz) {
        if (!this.inFrame || partCount <= 0 || records == null || passes == null) {
            return false;
        }
        int sCount = this.solidCount, sPos = this.solidInstances.position();
        int cCount = this.cutoutCount, cPos = this.cutoutInstances.position();
        int tCount = this.translucentCount, tPos = this.translucentInstances.position();
        int gCount = this.glintCount, gPos = this.glintInstances.position();
        int dCount = this.decalCount, dPos = this.decalInstances.position();

        for (int i = 0; i < partCount; i++) {
            int pass = passes[i];
            ByteBuffer dst = switch (pass) {
                case PASS_SOLID -> this.solidInstances;
                case PASS_CUTOUT -> this.cutoutInstances;
                case PASS_TRANSLUCENT -> this.translucentInstances;
                case PASS_GLINT -> this.glintInstances;
                case PASS_DECAL -> this.decalInstances;
                default -> null;
            };
            if (dst == null || dst.remaining() < PART_INSTANCE_BYTES) {
                this.solidCount = sCount; this.solidInstances.position(sPos);
                this.cutoutCount = cCount; this.cutoutInstances.position(cPos);
                this.translucentCount = tCount; this.translucentInstances.position(tPos);
                this.glintCount = gCount; this.glintInstances.position(gPos);
                this.decalCount = dCount; this.decalInstances.position(dPos);
                return false;
            }
            int base = i * PART_INSTANCE_BYTES;
            int outPos = dst.position();
            dst.put(records, base, PART_INSTANCE_BYTES);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M03,
                dst.getFloat(outPos + StaticBlockEntityCache.OFF_M03) + dx);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M13,
                dst.getFloat(outPos + StaticBlockEntityCache.OFF_M13) + dy);
            dst.putFloat(outPos + StaticBlockEntityCache.OFF_M23,
                dst.getFloat(outPos + StaticBlockEntityCache.OFF_M23) + dz);
            incrementPassCount(pass);
        }
        return true;
    }

    public void rollbackShadows(int savedCount) {
        if (savedCount >= 0 && savedCount < this.shadowCount) {
            this.shadowCount = savedCount;
            this.shadowInstances.position(savedCount * SHADOW_INSTANCE_BYTES);
        }
    }

    private void resetFrameBuffers() {
        this.solidCount = 0;
        this.cutoutCount = 0;
        this.translucentCount = 0;
        this.glintCount = 0;
        this.decalCount = 0;
        this.shadowCount = 0;
        this.solidInstances.clear();
        this.cutoutInstances.clear();
        this.translucentInstances.clear();
        this.glintInstances.clear();
        this.decalInstances.clear();
        this.sortScratch.clear();
        this.shadowInstances.clear();
    }

    /**
     * Captures a vanilla {@link Model} for GPU-driven instanced rendering.
     *
     * @return {@code true} if captured (caller should skip vanilla {@code renderToBuffer}),
     *         {@code false} to fall back seamlessly.
     */
    public boolean tryCaptureModel(Model<?> model, Object state, Matrix4fc pose,
                                   long textureViewHandle, int lightCoords, int overlayCoords,
                                   int tintedColor, int flags) {
        return tryCaptureModel(model, state, pose, textureViewHandle, lightCoords, overlayCoords,
            tintedColor, flags, 0.0f, 0.0f, 1.0f, 1.0f);
    }

    /**
     * Captures a vanilla {@link Model} with optional sprite UV remapping (when {@link #FLAG_SPRITE_UV} is set).
     *
     * @return {@code true} if captured (caller should skip vanilla {@code renderToBuffer}),
     *         {@code false} to fall back seamlessly.
     */
    public boolean tryCaptureModel(Model<?> model, Object state, Matrix4fc pose,
                                   long textureViewHandle, int lightCoords, int overlayCoords,
                                   int tintedColor, int flags,
                                   float u0, float v0, float u1, float v1) {
        if (!this.inFrame || !GpuEntityConfig.shouldUseGpuEntities() || textureViewHandle == 0L || pose == null) {
            return false;
        }
        if (!ensureInitialized() || !GpuEntityGeometryCache.isModelEligible(model)) {
            return false;
        }

        int skinSlot = getOrRegisterSkin(textureViewHandle);
        if (skinSlot < 0) {
            return false;
        }

        int lightOverlay = packLightOverlay(lightCoords, overlayCoords);
        ByteBuffer dst;
        int pass;
        if ((flags & FLAG_GLINT) != 0) {
            pass = PASS_GLINT;
            dst = this.glintInstances;
        } else if ((flags & FLAG_DEPTH_BIAS) != 0) {
            pass = PASS_DECAL;
            dst = this.decalInstances;
        } else if ((flags & FLAG_TRANSLUCENT) != 0) {
            pass = PASS_TRANSLUCENT;
            dst = this.translucentInstances;
        } else if ((flags & (FLAG_CUTOUT_DISCARD | FLAG_NO_BACKFACE_CULL)) != 0) {
            pass = PASS_CUTOUT;
            dst = this.cutoutInstances;
        } else {
            pass = PASS_SOLID;
            dst = this.solidInstances;
        }

        // Convert JOML column-major Matrix4fc to row-major 4x3 affine matrix at stack depth 0.
        float[] s = this.matStack;
        s[0] = pose.m00(); s[1] = pose.m10(); s[2] = pose.m20(); s[3] = pose.m30();
        s[4] = pose.m01(); s[5] = pose.m11(); s[6] = pose.m21(); s[7] = pose.m31();
        s[8] = pose.m02(); s[9] = pose.m12(); s[10] = pose.m22(); s[11] = pose.m32();

        float su0, sv0, su1, sv1;
        if ((flags & FLAG_SPRITE_UV) != 0) {
            su0 = u0; sv0 = v0; su1 = u1; sv1 = v1;
        } else {
            su0 = 0.0f; sv0 = 0.0f; su1 = 1.0f; sv1 = 1.0f;
        }

        int savedPos = dst.position();
        int savedCount = getPassCount(pass);
        int emitted = walkPart(model.root(), 0, dst, pass, tintedColor, lightOverlay, skinSlot, flags,
            su0, sv0, su1, sv1);
        if (this.geometryCache.consumeDirtyUploads()) {
            this.dirtyUploads = true;
        }
        if (emitted < 0) {
            dst.position(savedPos);
            setPassCount(pass, savedCount);
            return false;
        }
        return true;
    }

    private int getPassCount(int pass) {
        return switch (pass) {
            case PASS_SOLID -> this.solidCount;
            case PASS_CUTOUT -> this.cutoutCount;
            case PASS_TRANSLUCENT -> this.translucentCount;
            case PASS_GLINT -> this.glintCount;
            case PASS_DECAL -> this.decalCount;
            default -> 0;
        };
    }

    private void setPassCount(int pass, int count) {
        switch (pass) {
            case PASS_SOLID -> this.solidCount = count;
            case PASS_CUTOUT -> this.cutoutCount = count;
            case PASS_TRANSLUCENT -> this.translucentCount = count;
            case PASS_GLINT -> this.glintCount = count;
            case PASS_DECAL -> this.decalCount = count;
            default -> {}
        }
    }

    private void incrementPassCount(int pass) {
        switch (pass) {
            case PASS_SOLID -> this.solidCount++;
            case PASS_CUTOUT -> this.cutoutCount++;
            case PASS_TRANSLUCENT -> this.translucentCount++;
            case PASS_GLINT -> this.glintCount++;
            case PASS_DECAL -> this.decalCount++;
            default -> {}
        }
    }

    /**
     * Captures an entity blob shadow quad for instanced shadow rendering.
     */
    public boolean captureShadow(Matrix4fc pose, float minX, float maxX, float y,
                                 float minZ, float maxZ, float radius, float alpha) {
        if (!this.inFrame || alpha <= 0.004f || radius <= 0.0f || maxX <= minX || maxZ <= minZ || pose == null) {
            return false;
        }
        if (!GpuEntityConfig.shouldUseGpuEntities() || !ensureInitialized()) {
            return false;
        }
        if (this.shadowCount >= GpuEntityConfig.MAX_SHADOWS) {
            return false;
        }
        ByteBuffer buf = this.shadowInstances;
        buf.putFloat(pose.m00()).putFloat(pose.m10()).putFloat(pose.m20()).putFloat(pose.m30());
        buf.putFloat(pose.m01()).putFloat(pose.m11()).putFloat(pose.m21()).putFloat(pose.m31());
        buf.putFloat(pose.m02()).putFloat(pose.m12()).putFloat(pose.m22()).putFloat(pose.m32());
        buf.putFloat(minX).putFloat(maxX).putFloat(y).putFloat(minZ);
        buf.putFloat(maxZ).putFloat(radius).putFloat(alpha).putFloat(0.0f);
        this.shadowCount++;
        return true;
    }

    /**
     * Returns {@code true} if arena mesh uploads, new skin transitions, or one-time bootstrap
     * uploads still need to run outside an active render pass.
     */
    public boolean hasPendingUploads() {
        return this.dirtyUploads || !this.bootstrapFlushed;
    }

    /**
     * Clears pending upload flags after {@code Dx12FrameGraph.runPrologueIfNeeded} has executed
     * {@code gpu_entities::flushMeshUploads} outside a render pass.
     */
    public void onPrologueUploadsFlushed() {
        this.geometryCache.consumeDirtyUploads();
        this.dirtyUploads = false;
        this.bootstrapFlushed = true;
    }

    /**
     * Flushes any pending arena mesh uploads and writes per-frame uniforms.
     * Mesh upload flushing requires being <b>OUTSIDE</b> an active render pass (COPY_DEST barriers);
     * updating mapped frame uniforms alone is safe inside an open sticky render pass.
     */
    public boolean prepareDraw(long cmdCtx, Matrix4fc viewProj, boolean flipY) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null) {
            return false;
        }
        if (this.geometryCache.consumeDirtyUploads() || this.dirtyUploads || !this.bootstrapFlushed) {
            Dx12GpuEntitiesNative.flushMeshUploads(cmdCtx);
            this.dirtyUploads = false;
            this.bootstrapFlushed = true;
        }
        // MC 26.2 + DirectXmod renders the world with Reverse-Z (near=1.0, far=0.0).
        int frameFlags = FRAME_FLAG_REVERSE_Z
            | (flipY ? FRAME_FLAG_FLIP_Y : 0)
            | (this.fogA > 0.0f ? FRAME_FLAG_ENABLE_FOG : 0);
        writeFrameUniforms(viewProj, frameFlags);
        return Dx12GpuEntitiesNative.setFrameUniforms(cmdCtx, this.frameUniforms, 0);
    }

    /**
     * Dispatches captured instances for a single pass and resets that pass's count.
     * Safe to call <b>INSIDE</b> an active render pass (no COPY_DEST barriers).
     */
    public void renderCapturedPass(long cmdCtx, int pass, long lightmapViewHandle,
                                   boolean hasDepth, boolean flipY, int width, int height) {
        if (!this.initialized || cmdCtx == 0L) {
            return;
        }
        ByteBuffer buf;
        int count;
        switch (pass) {
            case PASS_SOLID -> {
                buf = this.solidInstances;
                count = this.solidCount;
                if (count <= 0) {
                    return;
                }
                this.solidCount = 0;
            }
            case PASS_CUTOUT -> {
                buf = this.cutoutInstances;
                count = this.cutoutCount;
                if (count <= 0) {
                    return;
                }
                this.cutoutCount = 0;
            }
            case PASS_TRANSLUCENT -> {
                buf = this.translucentInstances;
                count = this.translucentCount;
                if (count <= 0) {
                    return;
                }
                this.translucentCount = 0;
                if (count > 1) {
                    buf = sortTranslucentBackToFront(buf, count);
                }
            }
            case PASS_GLINT -> {
                buf = this.glintInstances;
                count = this.glintCount;
                if (count <= 0) {
                    return;
                }
                this.glintCount = 0;
            }
            case PASS_DECAL -> {
                buf = this.decalInstances;
                count = this.decalCount;
                if (count <= 0) {
                    return;
                }
                this.decalCount = 0;
            }
            default -> {
                return;
            }
        }
        Dx12GpuEntitiesNative.renderParts(cmdCtx, pass, buf, 0, count, lightmapViewHandle, hasDepth, flipY, width, height);
        buf.clear();
    }

    /**
     * Zero-allocation stable back-to-front sort by squared camera-relative translation distance
     * ({@code m03*m03 + m13*m13 + m23*m23}, descending). Uses native C++ ({@code std::stable_sort}
     * + {@code memcpy}) when available, falling back cleanly to the Java merge sort otherwise.
     */
    private ByteBuffer sortTranslucentBackToFront(ByteBuffer src, int count) {
        ByteBuffer dst = this.sortScratch;
        if (nativeSortAvailable && Dx12GpuEntitiesNative.isLibraryLoaded()) {
            try {
                int rc = sortTranslucentNative(src, dst, count);
                if (rc == 0) {
                    return src;
                }
                if (rc > 0) {
                    this.translucentInstances = dst;
                    this.sortScratch = src;
                    return dst;
                }
            } catch (UnsatisfiedLinkError ignored) {
                nativeSortAvailable = false;
            }
        }
        return sortTranslucentBackToFrontJava(src, count);
    }

    private ByteBuffer sortTranslucentBackToFrontJava(ByteBuffer src, int count) {
        int[] idx = this.sortIdx;
        float[] distSq = this.sortDistSq;
        boolean alreadySorted = true;
        float prev = Float.POSITIVE_INFINITY;
        for (int i = 0; i < count; i++) {
            int base = i * PART_INSTANCE_BYTES;
            float m03 = src.getFloat(base + 12);
            float m13 = src.getFloat(base + 28);
            float m23 = src.getFloat(base + 44);
            float d = m03 * m03 + m13 * m13 + m23 * m23;
            idx[i] = i;
            distSq[i] = d;
            if (d > prev) {
                alreadySorted = false;
            }
            prev = d;
        }
        if (alreadySorted) {
            return src;
        }

        mergeSortDesc(idx, this.sortTmp, distSq, 0, count);

        ByteBuffer dst = this.sortScratch;
        dst.clear();
        for (int i = 0; i < count; i++) {
            int sOff = idx[i] * PART_INSTANCE_BYTES;
            int dOff = i * PART_INSTANCE_BYTES;
            for (int b = 0; b < PART_INSTANCE_BYTES; b += 8) {
                dst.putLong(dOff + b, src.getLong(sOff + b));
            }
        }
        this.translucentInstances = dst;
        this.sortScratch = src;
        return dst;
    }

    private static void mergeSortDesc(int[] idx, int[] tmp, float[] distSq, int lo, int hi) {
        int len = hi - lo;
        if (len <= 16) {
            for (int i = lo + 1; i < hi; i++) {
                int key = idx[i];
                float keyDist = distSq[key];
                int j = i - 1;
                while (j >= lo && distSq[idx[j]] < keyDist) {
                    idx[j + 1] = idx[j];
                    j--;
                }
                idx[j + 1] = key;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        mergeSortDesc(idx, tmp, distSq, lo, mid);
        mergeSortDesc(idx, tmp, distSq, mid, hi);
        if (distSq[idx[mid - 1]] >= distSq[idx[mid]]) {
            return;
        }
        int i = lo, j = mid, k = lo;
        while (i < mid && j < hi) {
            if (distSq[idx[i]] >= distSq[idx[j]]) {
                tmp[k++] = idx[i++];
            } else {
                tmp[k++] = idx[j++];
            }
        }
        while (i < mid) {
            tmp[k++] = idx[i++];
        }
        while (j < hi) {
            tmp[k++] = idx[j++];
        }
        System.arraycopy(tmp, lo, idx, lo, len);
    }

    /**
     * Dispatches captured shadow quads and resets the shadow count.
     * Safe to call <b>INSIDE</b> an active render pass (no COPY_DEST barriers).
     */
    public void renderCapturedShadows(long cmdCtx, long shadowTexViewHandle,
                                      boolean hasDepth, boolean flipY, int width, int height) {
        if (!this.initialized || cmdCtx == 0L || this.shadowCount <= 0) {
            return;
        }
        int count = this.shadowCount;
        this.shadowCount = 0;
        Dx12GpuEntitiesNative.renderShadows(cmdCtx, this.shadowInstances, 0, count,
            shadowTexViewHandle, hasDepth, flipY, width, height);
        this.shadowInstances.clear();
    }

    public void flushAndRenderPass(long cmdCtx, int pass, Matrix4fc viewProj,
                                   long lightmapViewHandle, boolean hasDepth, boolean flipY,
                                   int width, int height) {
        if (!prepareDraw(cmdCtx, viewProj, flipY)) {
            return;
        }
        renderCapturedPass(cmdCtx, pass, lightmapViewHandle, hasDepth, flipY, width, height);
    }

    public void flushAndRenderShadows(long cmdCtx, Matrix4fc viewProj, long shadowTexViewHandle,
                                      boolean hasDepth, boolean flipY, int width, int height) {
        if (!prepareDraw(cmdCtx, viewProj, flipY)) {
            return;
        }
        renderCapturedShadows(cmdCtx, shadowTexViewHandle, hasDepth, flipY, width, height);
    }

    private final Object pendingSkinClosesLock = new Object();
    private final java.util.concurrent.atomic.AtomicBoolean hasPendingSkinCloses =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private it.unimi.dsi.fastutil.longs.LongArrayList pendingSkinCloses =
            new it.unimi.dsi.fastutil.longs.LongArrayList(16);
    private it.unimi.dsi.fastutil.longs.LongArrayList drainSkinCloses =
            new it.unimi.dsi.fastutil.longs.LongArrayList(16);

    private void drainPendingSkinCloses() {
        if (!this.hasPendingSkinCloses.get()) {
            return;
        }
        it.unimi.dsi.fastutil.longs.LongArrayList swap;
        synchronized (this.pendingSkinClosesLock) {
            if (this.pendingSkinCloses.isEmpty()) {
                this.hasPendingSkinCloses.set(false);
                return;
            }
            swap = this.pendingSkinCloses;
            this.pendingSkinCloses = this.drainSkinCloses;
            this.drainSkinCloses = swap;
            this.hasPendingSkinCloses.set(false);
        }
        try {
            for (int i = 0, n = swap.size(); i < n; i++) {
                onTextureClosed(swap.getLong(i));
            }
        } finally {
            swap.clear();
        }
    }

    public static void notifyTextureViewClosed(long viewHandle) {
        if (viewHandle != 0L && INSTANCE.initialized) {
            synchronized (INSTANCE.pendingSkinClosesLock) {
                INSTANCE.pendingSkinCloses.add(viewHandle);
                INSTANCE.hasPendingSkinCloses.set(true);
            }
        }
    }

    public static void clearAllIfInitialized() {
        if (INSTANCE.initialized || INSTANCE.inFrame || !INSTANCE.skinTable.isEmpty()) {
            INSTANCE.clearAll();
        }
    }

    public static void shutdownIfInitialized() {
        if (INSTANCE.initialized) {
            INSTANCE.shutdown();
        }
    }

    public void onTextureClosed(long textureViewHandle) {
        SkinEntry removed = this.skinTable.remove(textureViewHandle);
        if (removed != null) {
            this.cacheEpoch++;
            if (this.initialized && Dx12GpuEntitiesNative.isReady()) {
                Dx12GpuEntitiesNative.unregisterSkin(removed.slot);
            }
        }
    }

    public void clearAll() {
        this.cacheEpoch++;
        this.geometryCache.clear();
        if (this.initialized && Dx12GpuEntitiesNative.isReady()) {
            for (SkinEntry e : this.skinTable.values()) {
                Dx12GpuEntitiesNative.unregisterSkin(e.slot);
            }
        }
        this.skinTable.clear();
        synchronized (this.pendingSkinClosesLock) {
            this.pendingSkinCloses.clear();
        }
        this.dirtyUploads = false;
        this.inFrame = false;
        resetFrameBuffers();
    }

    public void shutdown() {
        clearAll();
        if (this.initialized && Dx12GpuEntitiesNative.isLibraryLoaded()) {
            Dx12GpuEntitiesNative.shutdown();
        }
        this.initialized = false;
        this.initAttempted = false;
        this.inFrame = false;
        this.bootstrapFlushed = false;
    }

    public int getSolidCount() { return this.solidCount; }
    public int getCutoutCount() { return this.cutoutCount; }
    public int getTranslucentCount() { return this.translucentCount; }
    public int getGlintCount() { return this.glintCount; }
    public int getDecalCount() { return this.decalCount; }
    public int getShadowCount() { return this.shadowCount; }

    private int getOrRegisterSkin(long textureViewHandle) {
        SkinEntry entry = this.skinTable.get(textureViewHandle);
        if (entry != null) {
            entry.lastUsedFrame = this.frameSerial;
            return entry.slot;
        }
        if (this.skinTable.size() >= SKIN_EVICT_THRESHOLD) {
            evictStaleSkins();
        }
        int slot = Dx12GpuEntitiesNative.registerSkin(textureViewHandle);
        if (slot < 0) {
            evictStaleSkins();
            slot = Dx12GpuEntitiesNative.registerSkin(textureViewHandle);
            if (slot < 0) {
                return -1;
            }
        }
        this.skinTable.put(textureViewHandle, new SkinEntry(slot, this.frameSerial));
        this.dirtyUploads = true;
        return slot;
    }

    private void evictStaleSkins() {
        long cutoff = this.frameSerial - 120L;
        int evicted = 0;
        Iterator<SkinEntry> it = this.skinTable.values().iterator();
        while (it.hasNext() && evicted < MAX_SKIN_EVICTIONS_PER_CALL) {
            SkinEntry e = it.next();
            if (e.lastUsedFrame < cutoff) {
                Dx12GpuEntitiesNative.unregisterSkin(e.slot);
                it.remove();
                evicted++;
            }
        }
        if (evicted > 0) {
            this.cacheEpoch++;
        }
    }

    /**
     * Recursive zero-alloc ModelPart walker matching {@code ModelPart.translateAndRotate} bit-for-bit:
     * {@code translate(x/16, y/16, z/16) -> rotationZYX(zRot, yRot, xRot) -> scale(xScale, yScale, zScale)}.
     */
    private int walkPart(ModelPart part, int depth, ByteBuffer dst, int pass,
                         int tintedColor, int lightOverlay, int skinSlot, int flags,
                         float u0, float v0, float u1, float v1) {
        if (!part.visible) {
            return 0;
        }
        GpuEntityGeometryCache.BakedPart baked = this.geometryCache.getOrBake(part);
        if (baked == null) {
            return -1;
        }
        if (!baked.hasGeometry && baked.children.length == 0) {
            return 0;
        }
        if (depth + 1 >= MAX_STACK_DEPTH) {
            return 0;
        }

        float[] s = this.matStack;
        int pOff = depth * 12;
        int cOff = (depth + 1) * 12;

        float pm00 = s[pOff],     pm01 = s[pOff + 1], pm02 = s[pOff + 2],  pm03 = s[pOff + 3];
        float pm10 = s[pOff + 4], pm11 = s[pOff + 5], pm12 = s[pOff + 6],  pm13 = s[pOff + 7];
        float pm20 = s[pOff + 8], pm21 = s[pOff + 9], pm22 = s[pOff + 10], pm23 = s[pOff + 11];

        // 1. translate(x/16, y/16, z/16)
        float tx = part.x * INV_16;
        float ty = part.y * INV_16;
        float tz = part.z * INV_16;
        float cm03 = pm00 * tx + pm01 * ty + pm02 * tz + pm03;
        float cm13 = pm10 * tx + pm11 * ty + pm12 * tz + pm13;
        float cm23 = pm20 * tx + pm21 * ty + pm22 * tz + pm23;

        // 2. rotationZYX(zRot, yRot, xRot)
        float cm00, cm01, cm02, cm10, cm11, cm12, cm20, cm21, cm22;
        if (part.xRot != 0.0f || part.yRot != 0.0f || part.zRot != 0.0f) {
            float cx = (float) Math.cos(part.xRot);
            float sx = (float) Math.sin(part.xRot);
            float cy = (float) Math.cos(part.yRot);
            float sy = (float) Math.sin(part.yRot);
            float cz = (float) Math.cos(part.zRot);
            float sz = (float) Math.sin(part.zRot);

            float r00 = cy * cz;
            float r01 = cz * sy * sx - sz * cx;
            float r02 = cz * sy * cx + sz * sx;
            float r10 = cy * sz;
            float r11 = sz * sy * sx + cz * cx;
            float r12 = sz * sy * cx - cz * sx;
            float r20 = -sy;
            float r21 = cy * sx;
            float r22 = cy * cx;

            cm00 = pm00 * r00 + pm01 * r10 + pm02 * r20;
            cm01 = pm00 * r01 + pm01 * r11 + pm02 * r21;
            cm02 = pm00 * r02 + pm01 * r12 + pm02 * r22;
            cm10 = pm10 * r00 + pm11 * r10 + pm12 * r20;
            cm11 = pm10 * r01 + pm11 * r11 + pm12 * r21;
            cm12 = pm10 * r02 + pm11 * r12 + pm12 * r22;
            cm20 = pm20 * r00 + pm21 * r10 + pm22 * r20;
            cm21 = pm20 * r01 + pm21 * r11 + pm22 * r21;
            cm22 = pm20 * r02 + pm21 * r12 + pm22 * r22;
        } else {
            cm00 = pm00; cm01 = pm01; cm02 = pm02;
            cm10 = pm10; cm11 = pm11; cm12 = pm12;
            cm20 = pm20; cm21 = pm21; cm22 = pm22;
        }

        // 3. scale(xScale, yScale, zScale)
        if (part.xScale != 1.0f || part.yScale != 1.0f || part.zScale != 1.0f) {
            float xs = part.xScale;
            float ys = part.yScale;
            float zs = part.zScale;
            cm00 *= xs; cm10 *= xs; cm20 *= xs;
            cm01 *= ys; cm11 *= ys; cm21 *= ys;
            cm02 *= zs; cm12 *= zs; cm22 *= zs;
        }

        s[cOff]     = cm00; s[cOff + 1] = cm01; s[cOff + 2]  = cm02; s[cOff + 3]  = cm03;
        s[cOff + 4] = cm10; s[cOff + 5] = cm11; s[cOff + 6]  = cm12; s[cOff + 7]  = cm13;
        s[cOff + 8] = cm20; s[cOff + 9] = cm21; s[cOff + 10] = cm22; s[cOff + 11] = cm23;

        int emitted = 0;
        if (!part.skipDraw && baked.hasGeometry) {
            if (dst.remaining() < PART_INSTANCE_BYTES) {
                return -1;
            }
            int partStartPos = dst.position();
            dst.putFloat(cm00).putFloat(cm01).putFloat(cm02).putFloat(cm03);
            dst.putFloat(cm10).putFloat(cm11).putFloat(cm12).putFloat(cm13);
            dst.putFloat(cm20).putFloat(cm21).putFloat(cm22).putFloat(cm23);
            dst.putInt(tintedColor);
            dst.putInt(lightOverlay);
            dst.putInt(skinSlot);
            dst.putInt(flags);
            dst.putInt(baked.baseIndex);
            dst.putInt(baked.indexCount);
            dst.putInt(baked.baseVertex);
            dst.putFloat(u0);
            dst.putFloat(v0);
            dst.putFloat(u1);
            dst.putFloat(v1);
            dst.putInt(0);
            if (StaticBlockEntityCache.isCapturing()) {
                StaticBlockEntityCache.getInstance().recordCapturedPart(dst, partStartPos, pass);
            }
            incrementPassCount(pass);
            emitted = 1;
        }

        ModelPart[] children = baked.children;
        for (int i = 0; i < children.length; i++) {
            int sub = walkPart(children[i], depth + 1, dst, pass, tintedColor, lightOverlay, skinSlot, flags,
                u0, v0, u1, v1);
            if (sub < 0) {
                return -1;
            }
            emitted += sub;
        }
        return emitted;
    }

    private void writeFrameUniforms(Matrix4fc viewProj, int frameFlags) {
        ByteBuffer u = this.frameUniforms;
        u.clear();
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        u.putFloat(this.l0x).putFloat(this.l0y).putFloat(this.l0z).putFloat(0.0f);
        u.putFloat(this.l1x).putFloat(this.l1y).putFloat(this.l1z).putFloat(0.0f);
        u.putFloat(this.fogR).putFloat(this.fogG).putFloat(this.fogB).putFloat(this.fogA);
        u.putFloat(this.fogStart).putFloat(this.fogEnd).putFloat(this.alphaCutoff).putInt(frameFlags);
        // MC 26.2 TextureTransform.setupGlintTexturing(scale):
        //   T(-uShift, vShift, 0) * Rz(10 deg) * S(scale)
        if (this.glintTransformExplicit) {
            float gox = this.glintOffsetX;
            float goy = this.glintOffsetY;
            float gsx = this.glintScaleX;
            float gsy = this.glintScaleY;
            // entityGlintRow0/1
            u.putFloat(gsx).putFloat(0.0f).putFloat(gox).putFloat(1.0f);
            u.putFloat(0.0f).putFloat(gsy).putFloat(goy).putFloat(0.0f);
            // armorGlintRow0/1
            u.putFloat(gsx).putFloat(0.0f).putFloat(gox).putFloat(1.0f);
            u.putFloat(0.0f).putFloat(gsy).putFloat(goy).putFloat(0.0f);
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
            // entityGlintRow0/1 (scale = 0.5f)
            float eM00 = ENTITY_GLINT_SCALE * GLINT_COS;
            float eM01 = -ENTITY_GLINT_SCALE * GLINT_SIN;
            float eM10 = ENTITY_GLINT_SCALE * GLINT_SIN;
            float eM11 = ENTITY_GLINT_SCALE * GLINT_COS;
            u.putFloat(eM00).putFloat(eM01).putFloat(-uShift).putFloat(glintStrength);
            u.putFloat(eM10).putFloat(eM11).putFloat(vShift).putFloat(0.0f);
            // armorGlintRow0/1 (scale = 0.16f)
            float aM00 = ARMOR_GLINT_SCALE * GLINT_COS;
            float aM01 = -ARMOR_GLINT_SCALE * GLINT_SIN;
            float aM10 = ARMOR_GLINT_SCALE * GLINT_SIN;
            float aM11 = ARMOR_GLINT_SCALE * GLINT_COS;
            u.putFloat(aM00).putFloat(aM01).putFloat(-uShift).putFloat(glintStrength);
            u.putFloat(aM10).putFloat(aM11).putFloat(vShift).putFloat(0.0f);
        }
        for (int i = 0; i < 16; i++) {
            u.putInt(0);
        }
        u.flip();
    }

    private static int packLightOverlay(int lightCoords, int overlayCoords) {
        int lmU = lightCoords & 0xFF;
        int lmV = (lightCoords >>> 16) & 0xFF;
        int ovU = overlayCoords & 0xFF;
        int ovV = (overlayCoords >>> 16) & 0xFF;
        return lmU | (lmV << 8) | (ovU << 16) | (ovV << 24);
    }
}
