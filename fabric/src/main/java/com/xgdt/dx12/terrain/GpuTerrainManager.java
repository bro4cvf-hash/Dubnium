package com.xgdt.dx12.terrain;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.Dx12Scene;
import com.xgdt.dx12.dx12.Dx12SceneNative;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates the GPU-driven D3D12 terrain engine lifecycle, async section
 * upload queue, arena allocations, frame uniforms, Hi-Z culling, and rendering.
 *
 * <p>Thread safety:
 * <ul>
 *   <li>{@link #uploadSection}, {@link #removeSection}, and {@link #clearAll}
 *       are lock-free and safe to call from MC chunk compiler/upload threads.</li>
 *   <li>{@link #flushAndCull}, {@link #renderPass}, {@link #renderFrame}, and
 *       {@link #shutdown} must be called on the render thread.</li>
 * </ul>
 */
public final class GpuTerrainManager {
    public static final int PASS_SOLID = 0;
    public static final int PASS_CUTOUT = 1;
    public static final int PASS_TRANSLUCENT = 2;

    public static final int RESIDENT_OPAQUE = 1;
    public static final int RESIDENT_TRANSLUCENT = 1 << 1;

    public static final int UPLOAD_OPAQUE = 1;
    public static final int UPLOAD_TRANSLUCENT = 1 << 1;

    private static final Integer BOXED_RESIDENT_OPAQUE = RESIDENT_OPAQUE;
    private static final Integer BOXED_RESIDENT_FULL = RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT;

    private static final int DESC_SIZE_BYTES = 176;
    private static final int FRAME_UNIFORMS_BYTES = 256;

    private static final int FLAG_VALID = 1;
    private static final int FLAG_HAS_SOLID = 1 << 1;
    private static final int FLAG_HAS_CUTOUT = 1 << 2;
    private static final int FLAG_HAS_TRANSLUCENT = 1 << 3;
    private static final int FLAG_FULL_CUBE = 1 << 4;

    private static final int FRAME_FLAG_HIZ_VALID = 1;
    private static final int FRAME_FLAG_FLIP_Y = 1 << 1;
    private static final int FRAME_FLAG_ENABLE_BUCKET_CULL = 1 << 2;
    private static final int FRAME_FLAG_ENABLE_HIZ = 1 << 3;
    private static final int FRAME_FLAG_REVERSE_Z = 1 << 4;
    static final int FRAME_FLAG_ENABLE_RGSS = 1 << 5;
    static final int FRAME_FLAG_ENABLE_FADE_IN = 1 << 6;

    static final long FADE_IN_DURATION_NS = 300_000_000L;
    static final int FADE_ONE_BITS = Float.floatToRawIntBits(1.0f);

    private static final float DEFAULT_ALPHA_CUTOFF = 0.5f;
    private static final int MAX_POOLED_OPS = 64;
    private static final int MAX_POOLED_REMOVE_OPS = 256;
    private static final int MAX_POOLED_SECTION_ENTRIES = 1024;
    private static final int MAX_PRIORITY_SCAN = 512;
    private static final int MAX_UPLOADS_PER_FRAME = Math.max(1, getIntProp("dx12.gpuTerrainMaxUploadsPerFrame", 6));
    private static final long MAX_UPLOAD_BUDGET_NS = Math.max(100_000L, (long) (getDoubleProp("dx12.gpuTerrainUploadBudgetMs", 0.65) * 1_000_000.0));
    private static final double TARGET_FPS = getDoubleProp("dx12.gpuTerrainTargetFps", EmaUploadBudget.DEFAULT_TARGET_FPS);
    private static final boolean ADAPTIVE_UPLOAD_BUDGET = getBooleanProp("dx12.adaptiveUploadBudget", true);
    private static final boolean SCENE_TERRAIN_UPLOAD = getBooleanProp("dx12.sceneTerrainUpload", true);
    private static final int MIN_POOLED_PAYLOAD_BYTES = 16 * 1024;
    private static final int MAX_POOLED_PAYLOAD_BYTES = 2 * 1024 * 1024;
    private static final GpuTerrainManager INSTANCE = new GpuTerrainManager();

    private final ConcurrentLinkedQueue<PendingOp> pendingOps = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<PendingOp> payloadPool = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<PendingOp> removeOpPool = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, Integer> residentFlagsByNode = new ConcurrentHashMap<>();
    private final AtomicInteger pooledOpCount = new AtomicInteger(0);
    private final AtomicInteger pooledRemoveOpCount = new AtomicInteger(0);
    private final AtomicBoolean clearRequested = new AtomicBoolean(false);

    // Render-thread owned state
    private final Long2ObjectOpenHashMap<SectionEntry> sections = new Long2ObjectOpenHashMap<>();
    private PendingOp stagedHead = null;
    private PendingOp stagedTail = null;
    private int stagedCount = 0;
    private final Long2ObjectOpenHashMap<PendingOp> stagedByNode = new Long2ObjectOpenHashMap<>();
    private final ArrayDeque<SectionEntry> sectionEntryPool = new ArrayDeque<>();
    private final ArrayList<SectionEntry> activeFadingSections = new ArrayList<>();
    private final LongArrayList deferredRemoveNodes = new LongArrayList();
    private int[] freeSlots = new int[0];
    private int freeTop = 0;
    private int highWaterSlot = 0;
    private int residencyEpoch = 0;
    private int maxSections = 0;
    private PendingOp[] priorityWindowOps = null;
    private long[] priorityWindowDistSq = null;
    private int priorityWindowSize = 0;
    private boolean use20ByteVerts = false;
    private boolean initAttempted = false;
    private boolean initialized = false;
    private volatile boolean activeCached = false;
    private boolean hizBuiltOnce = false;
    private boolean hizDirty = true;
    private boolean hizValidForPrevDepth = false;
    private boolean hasPrevFrame = false;
    private int lastHizWidth = 0;
    private int lastHizHeight = 0;
    private long lastHizDepthHandle = 0L;
    private final float[] prevViewProj = new float[16];
    private final float[] curViewProj = new float[16];
    private double prevCamX = Double.NaN;
    private double prevCamY = Double.NaN;
    private double prevCamZ = Double.NaN;
    private String lastInitError = "";

    private final ByteBuffer descStaging = ByteBuffer.allocateDirect(DESC_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final MemorySegment descStagingSeg = MemorySegment.ofBuffer(descStaging);
    private final ByteBuffer frameUniformsStaging = ByteBuffer.allocateDirect(FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final EmaUploadBudget uploadBudget = new EmaUploadBudget(
            MAX_UPLOAD_BUDGET_NS, MAX_UPLOADS_PER_FRAME, TARGET_FPS, ADAPTIVE_UPLOAD_BUDGET);

    // dx12_scene batched terrain upload state (render-thread owned; rollback via -Ddx12.sceneTerrainUpload=false)
    private Dx12Scene scene;
    private boolean sceneUploadDisabled = false;
    private ByteBuffer sceneSectionOpsBuf;
    private MemorySegment sceneSectionOpsSeg;
    private ByteBuffer sceneCopyOpsBuf;
    private MemorySegment sceneCopyOpsSeg;
    private final byte[] sceneZeroDesc = new byte[Dx12Scene.SECTION_DESC_BYTES];
    private int sceneSlabSlot = 0;
    private int sceneSlabCursor = 0;
    private boolean sceneSlabAdvancedThisFrame = false;
    private final ArrayList<PendingAsyncSection> pendingAsyncSections = new ArrayList<>();

    private GpuTerrainManager() {}

    public static GpuTerrainManager getInstance() {
        return INSTANCE;
    }

    /**
     * Lazily initializes the native GPU-driven terrain engine.
     * Returns {@code true} if the engine is ready for use.
     */
    public boolean ensureInitialized() {
        if (!GpuTerrainConfig.shouldUseGpuTerrain()) {
            activeCached = false;
            return false;
        }
        if (initialized) {
            boolean ready = Dx12GpuTerrainNative.isReady();
            activeCached = ready;
            return ready;
        }
        if (initAttempted) {
            return false;
        }
        initAttempted = true;

        if (!Dx12GpuTerrainNative.isLibraryLoaded() || com.xgdt.dx12.dx12.Dx12Device.sharedEncoder() == null) {
            lastInitError = "DX12 backend not active";
            return false;
        }

        int cfgMaxSections = GpuTerrainConfig.getMaxSections();
        int cfgArenaVerts = GpuTerrainConfig.getArenaVertexCapacity();
        boolean cfgUse20B = GpuTerrainConfig.use20ByteVerts();

        // Initialize dx12_scene FIRST so dx12_gpu_terrain::init() immediately aliases
        // its DEFAULT VRAM vertexArena & sectionBuffer (zero duplicate 128-160MB allocation).
        initSceneBatchUploader(cfgArenaVerts, cfgMaxSections, cfgUse20B);

        boolean ok;
        try {
            ok = Dx12GpuTerrainNative.init(cfgArenaVerts, cfgMaxSections, cfgUse20B);
        } catch (UnsatisfiedLinkError e) {
            lastInitError = "Missing JNI symbol: " + e.getMessage();
            System.err.println("[dx12-terrain] " + lastInitError);
            if (this.scene != null) {
                try { this.scene.shutdown(); } catch (Throwable ignored) {}
                this.scene = null;
            }
            return false;
        } catch (Throwable t) {
            lastInitError = t.getClass().getSimpleName() + ": " + t.getMessage();
            System.err.println("[dx12-terrain] init exception: " + lastInitError);
            if (this.scene != null) {
                try { this.scene.shutdown(); } catch (Throwable ignored) {}
                this.scene = null;
            }
            return false;
        }

        if (!ok) {
            lastInitError = safeLastError();
            System.err.println("[dx12-terrain] init failed: " + lastInitError);
            if (this.scene != null) {
                try { this.scene.shutdown(); } catch (Throwable ignored) {}
                this.scene = null;
            }
            return false;
        }

        this.maxSections = cfgMaxSections;
        this.use20ByteVerts = cfgUse20B;
        this.freeSlots = new int[cfgMaxSections];
        this.freeTop = cfgMaxSections;
        for (int i = 0; i < cfgMaxSections; i++) {
            this.freeSlots[i] = cfgMaxSections - 1 - i;
        }
        this.highWaterSlot = 0;
        this.initialized = true;
        this.activeCached = true;
        this.hizBuiltOnce = false;
        this.hizDirty = true;
        this.hizValidForPrevDepth = false;
        this.hasPrevFrame = false;
        this.lastHizWidth = 0;
        this.lastHizHeight = 0;
        this.lastHizDepthHandle = 0L;
        this.prevCamX = Double.NaN;
        this.lastInitError = "";
        System.out.println("[dx12-terrain] Initialized (maxSections=" + cfgMaxSections
                + ", arenaVerts=" + cfgArenaVerts
                + ", vertexBytes=" + (cfgUse20B ? 20 : 16)
                + ", sceneBatch=" + (this.scene != null && this.scene.isReady())
                + ", meshTier=" + Dx12GpuTerrainNative.getMeshShaderTier()
                + ", rtTier=" + Dx12GpuTerrainNative.getRaytracingTier() + ")");
        return true;
    }

    private void initSceneBatchUploader(int arenaVerts, int cfgMaxSections, boolean cfgUse20B) {
        if (!SCENE_TERRAIN_UPLOAD || sceneUploadDisabled) {
            return;
        }
        try {
            if (!Dx12SceneNative.isLoaded()) {
                return;
            }
            Dx12Scene s = new Dx12Scene();
            if (!s.initNative(arenaVerts, cfgMaxSections, 65536, cfgUse20B)) {
                sceneUploadDisabled = true;
                return;
            }
            int expectedStride = cfgUse20B ? 20 : 16;
            if (Dx12SceneNative.getVertexStrideBytes() != expectedStride) {
                s.shutdown();
                sceneUploadDisabled = true;
                return;
            }
            this.scene = s;
            ensureSceneOpCapacity(64, 128);
            this.sceneSlabSlot = 0;
            this.sceneSlabCursor = 0;
            this.sceneSlabAdvancedThisFrame = false;
        } catch (UnsatisfiedLinkError e) {
            sceneUploadDisabled = true;
            this.scene = null;
        } catch (Throwable t) {
            sceneUploadDisabled = true;
            this.scene = null;
        }
    }

    private void ensureSceneOpCapacity(int minSectionOps, int minCopyOps) {
        int secNeedBytes = minSectionOps * Dx12Scene.SECTION_OP_BYTES;
        if (sceneSectionOpsBuf == null || sceneSectionOpsBuf.capacity() < secNeedBytes) {
            int newCap = Math.max(secNeedBytes, sceneSectionOpsBuf != null ? sceneSectionOpsBuf.capacity() * 2 : 64 * Dx12Scene.SECTION_OP_BYTES);
            sceneSectionOpsBuf = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
            sceneSectionOpsSeg = MemorySegment.ofBuffer(sceneSectionOpsBuf);
        }
        int copyNeedBytes = minCopyOps * Dx12Scene.COPY_OP_BYTES;
        if (sceneCopyOpsBuf == null || sceneCopyOpsBuf.capacity() < copyNeedBytes) {
            int newCap = Math.max(copyNeedBytes, sceneCopyOpsBuf != null ? sceneCopyOpsBuf.capacity() * 2 : 128 * Dx12Scene.COPY_OP_BYTES);
            sceneCopyOpsBuf = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
            sceneCopyOpsSeg = MemorySegment.ofBuffer(sceneCopyOpsBuf);
        }
    }

    private boolean canUseSceneBatch() {
        return SCENE_TERRAIN_UPLOAD && !sceneUploadDisabled && scene != null && scene.isReady();
    }

    /** Returns {@code true} iff GPU-driven terrain is initialized, native-ready, and enabled (cached volatile read, zero JNI). */
    public boolean isActive() {
        return activeCached;
    }

    /** Refreshes the cached {@link #isActive()} flag against config and native readiness. Render thread only. */
    private boolean refreshActive() {
        boolean active = initialized
                && com.xgdt.dx12.dx12.Dx12Device.sharedEncoder() != null
                && GpuTerrainConfig.shouldUseGpuTerrain()
                && Dx12GpuTerrainNative.isReady();
        this.activeCached = active;
        return active;
    }

    /** Shuts down the singleton if initialization was ever attempted. Safe to call during device teardown. */
    public static void shutdownIfInitialized() {
        if (INSTANCE.initialized || INSTANCE.initAttempted) {
            INSTANCE.shutdown();
        }
    }

    /** Requests clearing all GPU-resident sections if the singleton is initialized. */
    public static void clearAllIfInitialized() {
        if (INSTANCE.initialized) {
            INSTANCE.clearAll();
        }
    }

    public boolean isSectionResident(long sectionNode) {
        return sections.containsKey(sectionNode);
    }

    public boolean hasTranslucentResident(long sectionNode) {
        SectionEntry entry = sections.get(sectionNode);
        return entry != null && entry.translucentVertexCount > 0;
    }

    /**
     * Zero-alloc render-thread lookup returning {@code 0} if not resident,
     * {@link #RESIDENT_OPAQUE} if SOLID/CUTOUT are GPU-resident, and
     * {@link #RESIDENT_TRANSLUCENT} additionally if TRANSLUCENT is GPU-resident.
     */
    public int getSectionResidentMask(long sectionNode) {
        SectionEntry entry = sections.get(sectionNode);
        if (entry == null) {
            return 0;
        }
        return entry.translucentVertexCount > 0
                ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                : RESIDENT_OPAQUE;
    }

    /**
     * Lock-free residency query safe to call from chunk compiler worker threads.
     * Returns {@code 0} if not resident, or a bitmask of {@link #RESIDENT_OPAQUE}
     * and {@link #RESIDENT_TRANSLUCENT}.
     */
    public int getResidentFlagsAsync(long sectionNode) {
        Integer flags = residentFlagsByNode.get(sectionNode);
        return flags != null ? flags : 0;
    }

    public int getMaxSectionSlot() {
        return highWaterSlot;
    }

    public int getResidencyEpoch() {
        return residencyEpoch;
    }

    public int getActiveSectionCount() {
        return initialized ? Dx12GpuTerrainNative.getActiveSectionCount() : 0;
    }

    public int getArenaUsedVertices() {
        return initialized ? Dx12GpuTerrainNative.getArenaUsedVertices() : 0;
    }

    public int getArenaCapacityVertices() {
        return initialized ? Dx12GpuTerrainNative.getArenaCapacityVertices() : 0;
    }

    public boolean isUse20ByteVerts() {
        return initialized ? this.use20ByteVerts : GpuTerrainConfig.use20ByteVerts();
    }

    public String getLastError() {
        return initialized ? safeLastError() : lastInitError;
    }

    /**
     * Packs and enqueues a section's {@code SOLID} and optional {@code CUTOUT} vertex buffers
     * for GPU-driven rendering. Safe to call from any thread.
     *
     * @return {@code true} if the section was packed and queued for GPU rendering,
     *         {@code false} if the caller should fall back to the vanilla uber buffer
     *         (e.g. vertex out of bounds, disabled config, or shader pack enabled).
     */
    public boolean uploadSection(
            long sectionNode,
            int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount,
            ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent) {
        return uploadSection(sectionNode, secX, secY, secZ,
                solidVb, solidVertCount, cutoutVb, cutoutVertCount,
                hasTranslucent, null, 0);
    }

    /**
     * Packs and enqueues a section's {@code SOLID}, optional {@code CUTOUT}, and optional
     * {@code TRANSLUCENT} vertex buffers for GPU-driven rendering. Safe to call from any thread.
     */
    public boolean uploadSection(
            long sectionNode,
            int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount,
            ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent,
            ByteBuffer translucentVb, int translucentVertCount) {
        return uploadSectionMask(sectionNode, secX, secY, secZ,
                solidVb, solidVertCount, cutoutVb, cutoutVertCount,
                hasTranslucent, translucentVb, translucentVertCount) != 0;
    }

    /**
     * Packs and enqueues a section's {@code SOLID}, optional {@code CUTOUT}, and optional
     * {@code TRANSLUCENT} vertex buffers for GPU-driven rendering. Safe to call from any thread.
     *
     * @return bitmask of {@link #UPLOAD_OPAQUE} and/or {@link #UPLOAD_TRANSLUCENT} for the
     *         layers actually packed and queued, or {@code 0} if the caller should fall back.
     */
    public int uploadSectionMask(
            long sectionNode,
            int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount,
            ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent,
            ByteBuffer translucentVb, int translucentVertCount) {
        if (!GpuTerrainConfig.shouldUseGpuTerrain()) {
            return 0;
        }
        int effectiveTranslucentVertCount =
                (GpuTerrainConfig.isWaterEnabled() && translucentVb != null && translucentVertCount > 0)
                        ? translucentVertCount : 0;
        if (solidVertCount == 0 && cutoutVertCount == 0 && effectiveTranslucentVertCount == 0) {
            removeSection(sectionNode);
            return UPLOAD_OPAQUE;
        }

        boolean use20B = initialized ? this.use20ByteVerts : GpuTerrainConfig.use20ByteVerts();
        GpuTerrainVertexPacker.PackResult packed = GpuTerrainVertexPacker.pack(
                solidVb, solidVertCount, cutoutVb, cutoutVertCount, use20B);
        if (packed == null) {
            // Bounds/format fallback: ensure any stale GPU entry for this section is removed.
            removeSection(sectionNode);
            return 0;
        }

        GpuTerrainVertexPacker.TranslucentPackResult tPacked = null;
        if (effectiveTranslucentVertCount > 0) {
            tPacked = GpuTerrainVertexPacker.packTranslucent(translucentVb, effectiveTranslucentVertCount, use20B);
            if (tPacked == null) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 0, 1, 0L);
            }
        }
        int packedTranslucentVerts = tPacked != null ? tPacked.translucentVertexCount : 0;

        if (packed.solidVertexCount == 0 && packed.cutoutVertexCount == 0 && packedTranslucentVerts == 0) {
            removeSection(sectionNode);
            return UPLOAD_OPAQUE;
        }

        int stride = packed.vertexStride;
        int solidBytes = packed.solidVertexCount * stride;
        int cutoutBytes = packed.cutoutVertexCount * stride;
        int translucentBytes = packedTranslucentVerts * stride;
        int totalBytes = solidBytes + cutoutBytes + translucentBytes;
        PendingOp op = acquirePooledOp();
        op.ensurePayloadCapacity(totalBytes);
        ByteBuffer payload = op.payload;
        payload.clear();
        if (solidBytes > 0) {
            ByteBuffer sBuf = packed.solidBuffer;
            sBuf.position(0).limit(solidBytes);
            payload.put(sBuf);
        }
        if (cutoutBytes > 0) {
            ByteBuffer cBuf = packed.cutoutBuffer;
            cBuf.position(0).limit(cutoutBytes);
            payload.put(cBuf);
        }
        if (translucentBytes > 0) {
            ByteBuffer tBuf = tPacked.translucentBuffer;
            tBuf.position(0).limit(translucentBytes);
            payload.put(tBuf);
        }
        payload.flip();

        float minX, minY, minZ, maxX, maxY, maxZ;
        boolean hasOpaque = packed.solidVertexCount + packed.cutoutVertexCount > 0;
        boolean hasTrans = tPacked != null && packedTranslucentVerts > 0;
        if (hasOpaque && hasTrans) {
            minX = Math.min(packed.localMinX, tPacked.localMinX);
            minY = Math.min(packed.localMinY, tPacked.localMinY);
            minZ = Math.min(packed.localMinZ, tPacked.localMinZ);
            maxX = Math.max(packed.localMaxX, tPacked.localMaxX);
            maxY = Math.max(packed.localMaxY, tPacked.localMaxY);
            maxZ = Math.max(packed.localMaxZ, tPacked.localMaxZ);
        } else if (hasTrans) {
            minX = tPacked.localMinX;
            minY = tPacked.localMinY;
            minZ = tPacked.localMinZ;
            maxX = tPacked.localMaxX;
            maxY = tPacked.localMaxY;
            maxZ = tPacked.localMaxZ;
        } else {
            minX = packed.localMinX;
            minY = packed.localMinY;
            minZ = packed.localMinZ;
            maxX = packed.localMaxX;
            maxY = packed.localMaxY;
            maxZ = packed.localMaxZ;
        }

        op.populateUpload(
                sectionNode, secX, secY, secZ,
                hasTranslucent || packedTranslucentVerts > 0, false,
                packed.solidVertexCount, packed.cutoutVertexCount, packedTranslucentVerts,
                packed.solidBucketMask, packed.cutoutBucketMask,
                packed.solidBucketOffsetVerts, packed.solidBucketQuadCounts,
                packed.cutoutBucketOffsetVerts, packed.cutoutBucketQuadCounts,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                stride);

        pendingOps.add(op);
        int uploadMask = 0;
        if (hasOpaque) {
            uploadMask |= UPLOAD_OPAQUE;
        }
        if (hasTrans) {
            uploadMask |= UPLOAD_TRANSLUCENT;
        }
        return uploadMask;
    }

    /**
     * Enqueues a section already packed by {@link DirectTerrainMesher.DirectSectionBuilder}
     * directly into the pooled upload buffer with zero intermediate {@code BufferBuilder},
     * {@code MeshData}, or {@code GpuTerrainVertexPacker} repack copies. Safe to call from any thread.
     *
     * @return {@code true} if the section was accepted and queued (or removed if empty),
     *         {@code false} if the caller should fall back to vanilla {@code SectionCompiler.compile}.
     */
    public boolean uploadDirectSection(
            long sectionNode,
            int secX, int secY, int secZ,
            DirectTerrainMesher.DirectSectionBuilder builder) {
        if (!GpuTerrainConfig.shouldUseGpuTerrain() || builder == null || builder.isOverflowOrInvalid()) {
            return false;
        }
        boolean expected20B = isUse20ByteVerts();
        if (builder.isUse20ByteVerts() != expected20B) {
            return false;
        }
        int solidVerts = builder.getSolidVertexCount();
        int cutoutVerts = builder.getCutoutVertexCount();
        int translucentVerts = builder.getTranslucentVertexCount();
        if (translucentVerts > 0 && !GpuTerrainConfig.isWaterEnabled()) {
            return false;
        }
        if (solidVerts == 0 && cutoutVerts == 0 && translucentVerts == 0) {
            removeSection(sectionNode);
            return true;
        }

        int stride = builder.getVertexStride();
        int solidBytes = solidVerts * stride;
        int cutoutBytes = cutoutVerts * stride;
        int translucentBytes = translucentVerts * stride;
        int totalBytes = solidBytes + cutoutBytes + translucentBytes;

        PendingOp op = acquirePooledOp();
        op.ensurePayloadCapacity(totalBytes);
        ByteBuffer payload = op.payload;
        payload.clear();
        MemorySegment dst = MemorySegment.ofBuffer(payload);
        long cursor = 0L;
        if (solidBytes > 0) {
            cursor += builder.emitSolid(dst, cursor);
        }
        if (cutoutBytes > 0) {
            cursor += builder.emitCutout(dst, cursor);
        }
        if (translucentBytes > 0) {
            cursor += builder.emitTranslucent(dst, cursor);
        }
        payload.position(0).limit((int) cursor);

        op.populateFromDirectBuilder(sectionNode, secX, secY, secZ, builder, solidVerts, cutoutVerts, translucentVerts);
        pendingOps.add(op);
        return true;
    }

    /** Enqueues removal of a section. Safe to call from any thread. */
    public void removeSection(long sectionNode) {
        residentFlagsByNode.remove(sectionNode);
        pendingOps.add(acquireRemoveOp(sectionNode));
    }

    /** Enqueues a full reset of all resident GPU terrain sections (dimension change / disconnect). */
    public void clearAll() {
        residentFlagsByNode.clear();
        clearRequested.set(true);
    }

    /**
     * Snapshots pending section uploads/removals on the render thread before
     * {@code LevelRenderer.prepareChunkRenders} iterates {@code visibleSections}.
     *
     * <p>This guarantees an atomic per-section handoff between vanilla Uber buffers
     * and GPU-driven terrain: a section is drawn by EITHER GPU terrain OR vanilla in
     * a given frame, never both (no Z-fighting) and never neither (no 1-frame holes).
     *
     * @return {@code true} if GPU-driven terrain is active for this frame.
     */
    public boolean beginPrepareFrame() {
        uploadBudget.onFrameStart(System.nanoTime());
        sceneSlabAdvancedThisFrame = false;
        if (!refreshActive()) {
            return false;
        }
        if (clearRequested.getAndSet(false)) {
            clearAllOnRenderThread();
        }
        if (!pendingAsyncSections.isEmpty() && canUseSceneBatch()) {
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder != null && !encoder.dx12HasActiveRenderPass()) {
                long cmdCtx = encoder.dx12NativeHandle();
                if (cmdCtx != 0L) {
                    Dx12StickyPass.flushIfOpen(encoder);
                    encoder.dx12EnsureListOpen();
                    pollAndPromoteAsyncSections(cmdCtx);
                }
            }
        }

        PendingOp op;
        while ((op = pendingOps.poll()) != null) {
            if (op.isRemove) {
                PendingOp prevStaged = stagedByNode.remove(op.sectionNode);
                if (prevStaged != null) {
                    unlinkStaged(prevStaged);
                    recycleOp(prevStaged);
                }
                if (sections.containsKey(op.sectionNode)) {
                    deferredRemoveNodes.add(op.sectionNode);
                }
                recycleRemoveOp(op);
                continue;
            }

            // Do NOT insert into `sections` yet: only commit residency inside applyUpload()
            // during drainStagedUploads() right here (BEFORE prepareChunkRenders checks
            // isSectionResident / hasTranslucentResident). That guarantees zero 1-frame
            // missing chunks (when upload cap defers a section) and zero dual-draw Z-fighting.
            // Immediately unlink & recycle any superseded staged op so rapid piston/water
            // rebuilds coalesce in O(1) without tombstones or payload retention.
            PendingOp prevStaged = stagedByNode.put(op.sectionNode, op);
            if (prevStaged != null) {
                unlinkStaged(prevStaged);
                recycleOp(prevStaged);
            }
            appendStaged(op);
        }

        if (stagedCount > 0 || !deferredRemoveNodes.isEmpty()) {
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder != null && !encoder.dx12HasActiveRenderPass()) {
                long cmdCtx = encoder.dx12NativeHandle();
                if (cmdCtx != 0L) {
                    Dx12StickyPass.flushIfOpen(encoder);
                    encoder.dx12EnsureListOpen();
                    drainStagedUploads(cmdCtx);
                }
            }
        }
        return true;
    }

    /**
     * Drains staged section uploads/removals, uploads frame uniforms, updates Hi-Z,
     * and dispatches GPU frustum/Hi-Z/bucket culling.
     *
     * <p>Must be called on the render thread.
     *
     * @return {@code true} if GPU-driven terrain is active and culling was dispatched.
     */
    public boolean flushAndCull(
            long cmdCtx,
            org.joml.Matrix4fc viewProj,
            double camX, double camY, double camZ,
            float nearPlane, float farPlane,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd,
            long depthTexHandle,
            boolean flipY,
            int width, int height) {
        if (!ensureInitialized() || !refreshActive()) {
            return false;
        }
        if (cmdCtx == 0L || viewProj == null || width <= 0 || height <= 0) {
            return false;
        }

        if (clearRequested.getAndSet(false)) {
            clearAllOnRenderThread();
        }

        // Uploads/removals are committed atomically inside beginPrepareFrame() BEFORE
        // prepareChunkRenders() queries isSectionResident() / hasTranslucentResident().
        // Never mutate `sections` or upload new geometry here, or both GPU and vanilla
        // would draw the same translucent water chunk on the upload frame.

        int hizWidth = width;
        int hizHeight = height;
        int hizMipCount = computeMipCount(hizWidth, hizHeight);
        int activeMaxSlot = highWaterSlot;

        int frameFlags = FRAME_FLAG_REVERSE_Z;
        if (flipY) {
            frameFlags |= FRAME_FLAG_FLIP_Y;
        }
        if (GpuTerrainConfig.isBucketCullEnabled()) {
            frameFlags |= FRAME_FLAG_ENABLE_BUCKET_CULL;
        }
        boolean wantHiZ = GpuTerrainConfig.isHiZEnabled() && depthTexHandle != 0L;
        viewProj.get(curViewProj);
        // depthTexHandle holds the PREVIOUS frame's depth buffer at OPAQUE HEAD.
        // Without reprojection, testing current viewProj against a mismatched-pose Hi-Z
        // falsely culls visible terrain and water chunks (flickering / missing sections).
        // Only build and enable Hi-Z culling when the previous frame's depth matches this pose.
        boolean cameraMatchesPrevDepth = wantHiZ && hasPrevFrame && !hizDirty
                && depthTexHandle == lastHizDepthHandle
                && width == lastHizWidth && height == lastHizHeight
                && camX == prevCamX && camY == prevCamY && camZ == prevCamZ;
        if (cameraMatchesPrevDepth) {
            for (int i = 0; i < 16; i++) {
                if (Float.floatToRawIntBits(curViewProj[i]) != Float.floatToRawIntBits(prevViewProj[i])) {
                    cameraMatchesPrevDepth = false;
                    break;
                }
            }
        }
        if (cameraMatchesPrevDepth) {
            frameFlags |= FRAME_FLAG_HIZ_VALID | FRAME_FLAG_ENABLE_HIZ;
        }
        boolean fadeInEnabled = isTerrainFadeInEnabled();
        frameFlags |= buildFeatureFrameFlags(isTerrainRgssEnabled(), fadeInEnabled);
        if (fadeInEnabled) {
            if (!activeFadingSections.isEmpty()) {
                updateFadingSections(cmdCtx, System.nanoTime());
            }
        } else if (!activeFadingSections.isEmpty()) {
            finishAllFadingSections(cmdCtx);
        }

        // Write frame uniforms BEFORE buildHiZ so gState.lastFrameFlags (isReverseZ)
        // is already current on frame 1! Also pass activeMaxSlot (not sections.size())
        // so unloaded slot holes never truncate high-slot sections.
        writeFrameUniforms(
                viewProj, camX, camY, camZ,
                nearPlane, farPlane,
                hizWidth, hizHeight, hizMipCount,
                activeMaxSlot, activeMaxSlot * 7, activeMaxSlot * 7,
                fogR, fogG, fogB, fogA,
                fogStart, fogEnd, DEFAULT_ALPHA_CUTOFF, frameFlags);

        if (!Dx12GpuTerrainNative.setFrameUniforms(cmdCtx, frameUniformsStaging, 0)) {
            return false;
        }

        if (wantHiZ) {
            if (cameraMatchesPrevDepth) {
                if (!hizValidForPrevDepth) {
                    Dx12GpuTerrainNative.buildHiZ(cmdCtx, depthTexHandle, width, height);
                    hizValidForPrevDepth = true;
                }
            } else {
                hizValidForPrevDepth = false;
                // Wait one frame after terrain upload/removal so depth reflects the new geometry.
                hizDirty = false;
            }
            lastHizDepthHandle = depthTexHandle;
            lastHizWidth = width;
            lastHizHeight = height;
            prevCamX = camX;
            prevCamY = camY;
            prevCamZ = camZ;
            System.arraycopy(curViewProj, 0, prevViewProj, 0, 16);
            hasPrevFrame = true;
        }
        hizBuiltOnce = true;

        if (activeMaxSlot > 0) {
            Dx12GpuTerrainNative.dispatchCull(cmdCtx, activeMaxSlot);
        }
        return true;
    }

    /**
     * Records a GPU-driven terrain draw pass ({@link #PASS_SOLID} or {@link #PASS_CUTOUT}).
     * Must be called on the render thread after {@link #flushAndCull}.
     */
    public void renderPass(
            long cmdCtx,
            int pass,
            long atlasViewHandle,
            long lightmapViewHandle,
            long samplerHandle,
            boolean useDepth,
            boolean flipY,
            int width, int height) {
        if (!isActive() || cmdCtx == 0L || highWaterSlot <= 0) {
            return;
        }
        Dx12GpuTerrainNative.renderPass(
                cmdCtx, pass, atlasViewHandle, lightmapViewHandle, samplerHandle,
                useDepth, flipY, width, height);
    }

    /**
     * Records both {@link #PASS_SOLID} and {@link #PASS_CUTOUT} inside a single native
     * descriptor-heap switch, single barrier/SRV setup, and single {@code restoreDeviceHeaps}.
     * Must be called on the render thread after {@link #flushAndCull}.
     */
    public void renderSolidAndCutout(
            long cmdCtx,
            long atlasViewHandle,
            long lightmapViewHandle,
            long samplerHandle,
            boolean useDepth,
            boolean flipY,
            int width, int height) {
        if (!isActive() || cmdCtx == 0L || highWaterSlot <= 0) {
            return;
        }
        Dx12GpuTerrainNative.renderSolidAndCutout(
                cmdCtx, atlasViewHandle, lightmapViewHandle, samplerHandle,
                useDepth, flipY, width, height);
    }

    /**
     * Records the GPU-driven {@link #PASS_TRANSLUCENT} pass (water/translucent blocks).
     * Must be called on the render thread after {@link #flushAndCull}.
     */
    public void renderTranslucent(
            long cmdCtx,
            long atlasHandle,
            long lightmapHandle,
            long samplerHandle,
            boolean hasDepth,
            boolean flipY,
            int width, int height) {
        if (!isActive() || !GpuTerrainConfig.isWaterEnabled() || cmdCtx == 0L || highWaterSlot <= 0) {
            return;
        }
        Dx12GpuTerrainNative.renderTranslucent(
                cmdCtx, atlasHandle, lightmapHandle, samplerHandle,
                hasDepth, flipY, width, height);
        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 1, 0, 0L);
    }

    /**
     * Convenience wrapper running {@link #flushAndCull} followed by {@link #PASS_SOLID}
     * and {@link #PASS_CUTOUT}.
     */
    public boolean renderFrame(
            long cmdCtx,
            org.joml.Matrix4fc viewProj,
            double camX, double camY, double camZ,
            float nearPlane, float farPlane,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd,
            long depthTexHandle,
            long atlasViewHandle,
            long lightmapViewHandle,
            long samplerHandle,
            boolean flipY,
            int width, int height) {
        if (!flushAndCull(
                cmdCtx, viewProj, camX, camY, camZ,
                nearPlane, farPlane,
                fogR, fogG, fogB, fogA, fogStart, fogEnd,
                depthTexHandle, flipY, width, height)) {
            return false;
        }
        renderSolidAndCutout(cmdCtx, atlasViewHandle, lightmapViewHandle, samplerHandle,
                true, flipY, width, height);
        return true;
    }

    /** Shuts down the native GPU-driven terrain engine and releases all tracked slots. */
    public void shutdown() {
        activeCached = false;
        pendingOps.clear();
        residentFlagsByNode.clear();
        recycleStagedOps();
        stagedByNode.clear();
        deferredRemoveNodes.clear();
        payloadPool.clear();
        removeOpPool.clear();
        sectionEntryPool.clear();
        pooledOpCount.set(0);
        pooledRemoveOpCount.set(0);
        clearRequested.set(false);
        sections.clear();
        freeSlots = new int[0];
        freeTop = 0;
        highWaterSlot = 0;
        residencyEpoch++;
        hizBuiltOnce = false;
        hizDirty = true;
        hizValidForPrevDepth = false;
        hasPrevFrame = false;
        lastHizWidth = 0;
        lastHizHeight = 0;
        lastHizDepthHandle = 0L;
        prevCamX = Double.NaN;
        pendingAsyncSections.clear();
        sceneSlabCursor = 0;
        sceneSlabAdvancedThisFrame = false;
        if (initialized) {
            initialized = false;
            try {
                Dx12GpuTerrainNative.shutdown();
            } catch (Throwable ignored) {}
        }
        if (this.scene != null) {
            try {
                this.scene.shutdown();
            } catch (Throwable ignored) {}
            this.scene = null;
        }
        sceneUploadDisabled = false;
        initAttempted = false;
    }

    private void clearAllOnRenderThread() {
        recycleStagedOps();
        for (int i = 0; i < deferredRemoveNodes.size(); i++) {
            SectionEntry removed = sections.remove(deferredRemoveNodes.getLong(i));
            if (removed != null) {
                freeEntry(removed);
            }
        }
        deferredRemoveNodes.clear();
        for (SectionEntry entry : sections.values()) {
            freeEntry(entry);
        }
        sections.clear();
        activeFadingSections.clear();
        residentFlagsByNode.clear();
        highWaterSlot = 0;
        residencyEpoch++;
        hizBuiltOnce = false;
        hizDirty = true;
        hizValidForPrevDepth = false;
        hasPrevFrame = false;
        lastHizWidth = 0;
        lastHizHeight = 0;
        lastHizDepthHandle = 0L;
        prevCamX = Double.NaN;
        pendingAsyncSections.clear();
        sceneSlabCursor = 0;
        sceneSlabAdvancedThisFrame = false;
        freeTop = maxSections;
        for (int i = 0; i < maxSections; i++) {
            freeSlots[i] = maxSections - 1 - i;
        }
    }

    private void drainStagedUploads(long cmdCtx) {
        if (canUseSceneBatch()) {
            drainStagedUploadsBatched(cmdCtx);
            return;
        }
        drainStagedUploadsLegacy(cmdCtx);
    }

    private void drainStagedUploadsBatched(long cmdCtx) {
        final boolean asyncCopyQueue = Dx12SceneNative.isAsyncCopyQueueActive();
        final int expectedStride = use20ByteVerts ? 20 : 16;
        final int slabSlotBytes = scene.getStaticSlabSlotBytes();
        if (!sceneSlabAdvancedThisFrame) {
            sceneSlabSlot = (sceneSlabSlot + 1) & (Dx12Scene.FRAME_SLOTS - 1);
            sceneSlabCursor = 0;
            sceneSlabAdvancedThisFrame = true;
        }
        final long slabBase = scene.getStaticSlabSlotBase(sceneSlabSlot);
        final MemorySegment slabSeg = scene.getStaticSlab();

        int secOpCount = 0;
        int copyOpCount = 0;
        int asyncStartIdx = pendingAsyncSections.size();
        boolean anyDirty = false;
        boolean needLegacyFlush = false;

        if (!deferredRemoveNodes.isEmpty()) {
            ensureSceneOpCapacity(secOpCount + deferredRemoveNodes.size(), copyOpCount);
            for (int i = 0; i < deferredRemoveNodes.size(); i++) {
                long node = deferredRemoveNodes.getLong(i);
                residentFlagsByNode.remove(node);
                SectionEntry removed = sections.remove(node);
                if (removed != null) {
                    int slot = removed.slot;
                    freeEntryNoNativeRemove(removed);
                    Dx12Scene.writeSectionOp(sceneSectionOpsSeg, secOpCount++, slot, 0, 0, sceneZeroDesc);
                    residencyEpoch++;
                    anyDirty = true;
                }
            }
            deferredRemoveNodes.clear();
        }

        boolean coldRamp = (highWaterSlot == 0 || !hizBuiltOnce);
        long startNs = System.nanoTime();
        long baseBudgetNs = uploadBudget.getBudgetNs();
        int baseMaxUploads = uploadBudget.getMaxUploads();
        long budgetNs = coldRamp
                ? Math.min(Math.max(baseBudgetNs * 2L, 1_000_000L), 1_500_000L)
                : baseBudgetNs;
        int maxUploads = coldRamp
                ? Math.min(Math.max(baseMaxUploads * 2, 8), 16)
                : baseMaxUploads;
        int uploaded = 0;

        boolean prioritize = Double.isFinite(prevCamX)
                && Double.isFinite(prevCamY)
                && Double.isFinite(prevCamZ)
                && stagedCount > maxUploads;
        int priorityIdx = 0;
        int priorityCount = 0;
        if (prioritize) {
            int camSecX = (int) Math.floor(prevCamX / 16.0);
            int camSecY = (int) Math.floor(prevCamY / 16.0);
            int camSecZ = (int) Math.floor(prevCamZ / 16.0);
            priorityCount = buildPriorityWindow(camSecX, camSecY, camSecZ, maxUploads);
        }

        try {
            while (stagedCount > 0) {
                PendingOp op;
                if (priorityIdx < priorityCount) {
                    op = priorityWindowOps[priorityIdx];
                    priorityWindowOps[priorityIdx] = null;
                    priorityIdx++;
                    unlinkStaged(op);
                } else {
                    op = pollStagedHead();
                }
                if (op == null) {
                    break;
                }
                if (stagedByNode.get(op.sectionNode) == op) {
                    stagedByNode.remove(op.sectionNode);
                }
                try {
                    int solidBytes = op.solidVertCount * op.stride;
                    int cutoutBytes = op.cutoutVertCount * op.stride;
                    int transBytes = op.translucentVertCount * op.stride;
                    int alignedSolid = (solidBytes + 15) & ~15;
                    int alignedCutout = (cutoutBytes + 15) & ~15;
                    int alignedTrans = (transBytes + 15) & ~15;
                    int totalAligned = alignedSolid + alignedCutout + alignedTrans;
                    boolean payloadOk = (totalAligned == 0)
                            || (op.payload != null && op.payload.capacity() >= solidBytes + cutoutBytes + transBytes);
                    boolean fitsSlab = op.stride == expectedStride
                            && payloadOk
                            && (sceneSlabCursor <= slabSlotBytes - totalAligned);

                    if (!fitsSlab) {
                        if (applyUpload(op)) {
                            anyDirty = true;
                            needLegacyFlush = true;
                            uploaded++;
                        }
                    } else {
                        ensureSceneOpCapacity(secOpCount + 1, copyOpCount + 3);
                        BatchedCounts bc = stageUploadBatched(
                                op, slabSeg, slabBase,
                                secOpCount, copyOpCount,
                                solidBytes, cutoutBytes, transBytes,
                                alignedSolid, alignedCutout, alignedTrans,
                                asyncCopyQueue);
                        if (bc != null) {
                            secOpCount = bc.secOpCount;
                            copyOpCount = bc.copyOpCount;
                            anyDirty = true;
                            uploaded++;
                        }
                    }
                } finally {
                    recycleOp(op);
                }
                if (uploaded >= maxUploads
                        || (uploaded > 0 && (System.nanoTime() - startNs) >= budgetNs)) {
                    break;
                }
            }
        } finally {
            if (priorityWindowSize > 0 && priorityWindowOps != null) {
                for (int i = priorityIdx; i < priorityWindowSize; i++) {
                    priorityWindowOps[i] = null;
                }
                priorityWindowSize = 0;
            }
        }

        if (secOpCount > 0 || copyOpCount > 0) {
            try {
                long copyFence = Dx12SceneNative.submitStaticTerrainCopiesToActiveTerrain(
                        cmdCtx, sceneSlabSlot,
                        secOpCount, sceneSectionOpsBuf,
                        copyOpCount, sceneCopyOpsBuf);
                if (copyFence > 0L && pendingAsyncSections.size() > asyncStartIdx) {
                    for (int i = asyncStartIdx; i < pendingAsyncSections.size(); i++) {
                        pendingAsyncSections.get(i).copyFence = copyFence;
                    }
                } else if (copyFence == 0L && pendingAsyncSections.size() > asyncStartIdx) {
                    // Synchronous/immediate promotion fallback (e.g. copy queue returned 0).
                    for (int i = asyncStartIdx; i < pendingAsyncSections.size(); i++) {
                        commitPendingAsyncSection(pendingAsyncSections.get(i));
                    }
                    pendingAsyncSections.subList(asyncStartIdx, pendingAsyncSections.size()).clear();
                }
            } catch (UnsatisfiedLinkError e) {
                sceneUploadDisabled = true;
            }
        }
        if (needLegacyFlush) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
        }
        if (anyDirty) {
            hizDirty = true;
            hizValidForPrevDepth = false;
        }
    }

    private static final class BatchedCounts {
        int secOpCount;
        int copyOpCount;
    }

    private final BatchedCounts batchedCountsScratch = new BatchedCounts();

    private static final class PendingAsyncSection {
        long sectionNode;
        SectionEntry entry;
        SectionEntry oldEntryToFree;
        boolean isNew;
        int prevMask;
        int translucentVertCount;
        boolean startFade;
        long copyFence;
    }

    private BatchedCounts stageUploadBatched(
            PendingOp op,
            MemorySegment slabSeg,
            long slabBase,
            int secOpCount,
            int copyOpCount,
            int solidBytes,
            int cutoutBytes,
            int transBytes,
            int alignedSolid,
            int alignedCutout,
            int alignedTrans,
            boolean asyncCopyQueue) {
        SectionEntry existing = sections.get(op.sectionNode);
        boolean isNew = (existing == null);
        int prevMask = 0;
        SectionEntry entry;
        SectionEntry oldEntryToFree = null;

        if (isNew) {
            int slot = allocSlot();
            if (slot < 0) {
                return null;
            }
            entry = acquireSectionEntry(slot);
        } else if (asyncCopyQueue) {
            // Keep existing section resident until async COPY queue fence signals (zero holes).
            prevMask = existing.translucentVertexCount > 0
                    ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                    : RESIDENT_OPAQUE;
            entry = acquireSectionEntry(existing.slot);
            oldEntryToFree = existing;
        } else {
            entry = existing;
            prevMask = entry.translucentVertexCount > 0
                    ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                    : RESIDENT_OPAQUE;
            freeArena(entry);
        }

        int solidStart = -1;
        if (op.solidVertCount > 0) {
            solidStart = Dx12GpuTerrainNative.allocVertices(op.solidVertCount);
            if (solidStart < 0) {
                if (!isNew && !asyncCopyQueue) {
                    sections.remove(op.sectionNode);
                    residentFlagsByNode.remove(op.sectionNode);
                    residencyEpoch++;
                    freeEntry(entry);
                } else if (isNew) {
                    freeEntry(entry);
                } else {
                    recycleSectionEntry(entry);
                }
                return null;
            }
        }

        int cutoutStart = -1;
        if (op.cutoutVertCount > 0) {
            cutoutStart = Dx12GpuTerrainNative.allocVertices(op.cutoutVertCount);
            if (cutoutStart < 0) {
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                if (!isNew && !asyncCopyQueue) {
                    sections.remove(op.sectionNode);
                    residentFlagsByNode.remove(op.sectionNode);
                    residencyEpoch++;
                    freeEntry(entry);
                } else if (isNew) {
                    freeEntry(entry);
                } else {
                    recycleSectionEntry(entry);
                }
                return null;
            }
        }

        int translucentStart = -1;
        if (op.translucentVertCount > 0) {
            translucentStart = Dx12GpuTerrainNative.allocVertices(op.translucentVertCount);
            if (translucentStart < 0) {
                if (cutoutStart >= 0) Dx12GpuTerrainNative.freeVertices(cutoutStart, op.cutoutVertCount);
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                if (!isNew && !asyncCopyQueue) {
                    sections.remove(op.sectionNode);
                    residentFlagsByNode.remove(op.sectionNode);
                    residencyEpoch++;
                    freeEntry(entry);
                } else if (isNew) {
                    freeEntry(entry);
                } else {
                    recycleSectionEntry(entry);
                }
                return null;
            }
        }

        MemorySegment srcSeg = (op.payload != null && (solidBytes + cutoutBytes + transBytes) > 0)
                ? MemorySegment.ofBuffer(op.payload)
                : null;
        if (op.solidVertCount > 0 && srcSeg != null) {
            long srcSlabOff = sceneSlabCursor;
            MemorySegment.copy(srcSeg, 0L, slabSeg, slabBase + srcSlabOff, solidBytes);
            Dx12Scene.writeCopyOp(sceneCopyOpsSeg, copyOpCount++, srcSlabOff, (long) solidStart * op.stride, solidBytes);
            sceneSlabCursor += alignedSolid;
        }
        if (op.cutoutVertCount > 0 && srcSeg != null) {
            long srcSlabOff = sceneSlabCursor;
            MemorySegment.copy(srcSeg, solidBytes, slabSeg, slabBase + srcSlabOff, cutoutBytes);
            Dx12Scene.writeCopyOp(sceneCopyOpsSeg, copyOpCount++, srcSlabOff, (long) cutoutStart * op.stride, cutoutBytes);
            sceneSlabCursor += alignedCutout;
        }
        if (op.translucentVertCount > 0 && srcSeg != null) {
            long srcSlabOff = sceneSlabCursor;
            MemorySegment.copy(srcSeg, (long) solidBytes + cutoutBytes, slabSeg, slabBase + srcSlabOff, transBytes);
            Dx12Scene.writeCopyOp(sceneCopyOpsSeg, copyOpCount++, srcSlabOff, (long) translucentStart * op.stride, transBytes);
            sceneSlabCursor += alignedTrans;
        }

        entry.solidVertexStart = solidStart;
        entry.solidVertexCount = op.solidVertCount;
        entry.cutoutVertexStart = cutoutStart;
        entry.cutoutVertexCount = op.cutoutVertCount;
        entry.translucentVertexStart = translucentStart;
        entry.translucentVertexCount = op.translucentVertCount;

        int translucentQuadCount = op.translucentVertCount >>> 2;
        int flags = FLAG_VALID;
        if (op.solidVertCount > 0) flags |= FLAG_HAS_SOLID;
        if (op.cutoutVertCount > 0) flags |= FLAG_HAS_CUTOUT;
        if (op.hasTranslucent || translucentQuadCount > 0) flags |= FLAG_HAS_TRANSLUCENT;
        if (op.isFullCube) flags |= FLAG_FULL_CUBE;

        descStaging.clear();
        descStaging.putInt(0, op.secX);
        descStaging.putInt(4, op.secY);
        descStaging.putInt(8, op.secZ);
        descStaging.putInt(12, flags);
        descStaging.putFloat(16, op.localMinX);
        descStaging.putFloat(20, op.localMinY);
        descStaging.putFloat(24, op.localMinZ);
        descStaging.putInt(28, op.solidBucketMask);
        descStaging.putFloat(32, op.localMaxX);
        descStaging.putFloat(36, op.localMaxY);
        descStaging.putFloat(40, op.localMaxZ);
        descStaging.putInt(44, op.cutoutBucketMask);

        int sBase = solidStart >= 0 ? solidStart : 0;
        int cBase = cutoutStart >= 0 ? cutoutStart : 0;
        for (int b = 0; b < GpuTerrainVertexPacker.BUCKET_COUNT; b++) {
            descStaging.putInt(48 + b * 4, op.solidBucketQuads[b] > 0 ? sBase + op.solidBucketOffsets[b] : 0);
            descStaging.putInt(76 + b * 4, op.solidBucketQuads[b]);
            descStaging.putInt(104 + b * 4, op.cutoutBucketQuads[b] > 0 ? cBase + op.cutoutBucketOffsets[b] : 0);
            descStaging.putInt(132 + b * 4, op.cutoutBucketQuads[b]);
        }

        boolean startFade = isNew && isTerrainFadeInEnabled();
        int fadeBits = startFade
                ? 0
                : (entry.inFadingList ? entry.lastFadeBits : FADE_ONE_BITS);
        int tBase = translucentStart >= 0 ? translucentStart : 0;
        descStaging.putInt(160, translucentQuadCount > 0 ? tBase : 0);
        descStaging.putInt(164, translucentQuadCount);
        descStaging.putInt(168, fadeBits);
        descStaging.putInt(172, 0);

        Dx12Scene.writeSectionOp(sceneSectionOpsSeg, secOpCount, entry.slot, flags, sBase, null);
        long dstDescOff = (long) secOpCount * Dx12Scene.SECTION_OP_BYTES + 16L;
        MemorySegment.copy(descStagingSeg, 0L, sceneSectionOpsSeg, dstDescOff, Dx12Scene.SECTION_DESC_BYTES);
        secOpCount++;

        if (asyncCopyQueue) {
            PendingAsyncSection pa = new PendingAsyncSection();
            pa.sectionNode = op.sectionNode;
            pa.entry = entry;
            pa.oldEntryToFree = oldEntryToFree;
            pa.isNew = isNew;
            pa.prevMask = prevMask;
            pa.translucentVertCount = op.translucentVertCount;
            pa.startFade = startFade;
            if (startFade || entry.inFadingList) {
                captureFadeDesc(entry);
            }
            pendingAsyncSections.add(pa);
        } else {
            if (startFade) {
                entry.fadeStartNs = System.nanoTime();
                entry.lastFadeBits = 0;
                captureFadeDesc(entry);
                if (!entry.inFadingList) {
                    entry.inFadingList = true;
                    activeFadingSections.add(entry);
                }
            } else if (entry.inFadingList) {
                captureFadeDesc(entry);
            } else {
                entry.fadeStartNs = 0L;
                entry.lastFadeBits = FADE_ONE_BITS;
            }
            if (isNew) {
                sections.put(op.sectionNode, entry);
            }
            residentFlagsByNode.put(op.sectionNode,
                    op.translucentVertCount > 0 ? BOXED_RESIDENT_FULL : BOXED_RESIDENT_OPAQUE);
            int newMask = op.translucentVertCount > 0
                    ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                    : RESIDENT_OPAQUE;
            if (isNew || newMask != prevMask) {
                residencyEpoch++;
            }
            if (translucentQuadCount > 0) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 1, 0,
                        (long) op.translucentVertCount * op.stride);
            }
        }

        batchedCountsScratch.secOpCount = secOpCount;
        batchedCountsScratch.copyOpCount = copyOpCount;
        return batchedCountsScratch;
    }

    private void pollAndPromoteAsyncSections(long cmdCtx) {
        Dx12SceneNative.flushPendingStaticCopies(cmdCtx);
        long completed = Dx12SceneNative.getCompletedCopyFence();
        if (completed == -1L) {
            return;
        }
        boolean anyPromoted = false;
        for (int i = pendingAsyncSections.size() - 1; i >= 0; i--) {
            PendingAsyncSection pa = pendingAsyncSections.get(i);
            if (pa.copyFence <= completed) {
                commitPendingAsyncSection(pa);
                int last = pendingAsyncSections.size() - 1;
                if (i != last) {
                    pendingAsyncSections.set(i, pendingAsyncSections.get(last));
                }
                pendingAsyncSections.remove(last);
                anyPromoted = true;
            }
        }
        if (anyPromoted) {
            hizDirty = true;
            hizValidForPrevDepth = false;
        }
    }

    private void commitPendingAsyncSection(PendingAsyncSection pa) {
        SectionEntry entry = pa.entry;
        if (pa.oldEntryToFree != null) {
            if (pa.oldEntryToFree.inFadingList) {
                removeFadingEntry(pa.oldEntryToFree);
            }
            freeArena(pa.oldEntryToFree);
            recycleSectionEntry(pa.oldEntryToFree);
        }
        if (pa.startFade) {
            entry.fadeStartNs = System.nanoTime();
            entry.lastFadeBits = 0;
            if (!entry.inFadingList) {
                entry.inFadingList = true;
                activeFadingSections.add(entry);
            }
        } else if (!entry.inFadingList) {
            entry.fadeStartNs = 0L;
            entry.lastFadeBits = FADE_ONE_BITS;
        }
        sections.put(pa.sectionNode, entry);
        residentFlagsByNode.put(pa.sectionNode,
                pa.translucentVertCount > 0 ? BOXED_RESIDENT_FULL : BOXED_RESIDENT_OPAQUE);
        int newMask = pa.translucentVertCount > 0
                ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                : RESIDENT_OPAQUE;
        if (pa.isNew || newMask != pa.prevMask) {
            residencyEpoch++;
        }
    }

    private void drainStagedUploadsLegacy(long cmdCtx) {
        boolean anyDirty = false;
        if (!deferredRemoveNodes.isEmpty()) {
            for (int i = 0; i < deferredRemoveNodes.size(); i++) {
                long node = deferredRemoveNodes.getLong(i);
                residentFlagsByNode.remove(node);
                SectionEntry removed = sections.remove(node);
                if (removed != null) {
                    freeEntry(removed);
                    residencyEpoch++;
                    anyDirty = true;
                }
            }
            deferredRemoveNodes.clear();
        }

        // Smooth time-sliced upload budgeting: steady state uses uploadBudget directly,
        // while cold-start / Hi-Z reset uses a bounded ramp (hard-capped at 1.5 ms / 16 ops)
        // so world load or resets never trigger a 10+ ms 0.1% low spike.
        boolean coldRamp = (highWaterSlot == 0 || !hizBuiltOnce);
        long startNs = System.nanoTime();
        long baseBudgetNs = uploadBudget.getBudgetNs();
        int baseMaxUploads = uploadBudget.getMaxUploads();
        long budgetNs = coldRamp
                ? Math.min(Math.max(baseBudgetNs * 2L, 1_000_000L), 1_500_000L)
                : baseBudgetNs;
        int maxUploads = coldRamp
                ? Math.min(Math.max(baseMaxUploads * 2, 8), 16)
                : baseMaxUploads;
        int uploaded = 0;

        boolean prioritize = Double.isFinite(prevCamX)
                && Double.isFinite(prevCamY)
                && Double.isFinite(prevCamZ)
                && stagedCount > maxUploads;
        int priorityIdx = 0;
        int priorityCount = 0;
        if (prioritize) {
            int camSecX = (int) Math.floor(prevCamX / 16.0);
            int camSecY = (int) Math.floor(prevCamY / 16.0);
            int camSecZ = (int) Math.floor(prevCamZ / 16.0);
            priorityCount = buildPriorityWindow(camSecX, camSecY, camSecZ, maxUploads);
        }

        try {
            while (stagedCount > 0) {
                PendingOp op;
                if (priorityIdx < priorityCount) {
                    op = priorityWindowOps[priorityIdx];
                    priorityWindowOps[priorityIdx] = null;
                    priorityIdx++;
                    unlinkStaged(op);
                } else {
                    op = pollStagedHead();
                }
                if (op == null) {
                    break;
                }
                if (stagedByNode.get(op.sectionNode) == op) {
                    stagedByNode.remove(op.sectionNode);
                }
                try {
                    if (applyUpload(op)) {
                        anyDirty = true;
                        uploaded++;
                    }
                } finally {
                    recycleOp(op);
                }
                if (uploaded >= maxUploads
                        || (uploaded > 0 && (System.nanoTime() - startNs) >= budgetNs)) {
                    break;
                }
            }
        } finally {
            if (priorityWindowSize > 0 && priorityWindowOps != null) {
                for (int i = priorityIdx; i < priorityWindowSize; i++) {
                    priorityWindowOps[i] = null;
                }
                priorityWindowSize = 0;
            }
        }

        if (anyDirty) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
            hizDirty = true;
            hizValidForPrevDepth = false;
        }
    }

    private boolean applyUpload(PendingOp op) {
        SectionEntry entry = sections.get(op.sectionNode);
        boolean isNew = false;
        int prevMask = 0;
        if (entry == null) {
            int slot = allocSlot();
            if (slot < 0) {
                return false;
            }
            entry = acquireSectionEntry(slot);
            isNew = true;
        } else {
            prevMask = entry.translucentVertexCount > 0
                    ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                    : RESIDENT_OPAQUE;
            freeArena(entry);
        }

        int solidBytes = op.solidVertCount * op.stride;
        int cutoutBytes = op.cutoutVertCount * op.stride;

        int solidStart = -1;
        if (op.solidVertCount > 0) {
            solidStart = Dx12GpuTerrainNative.allocVertices(op.solidVertCount);
            if (solidStart < 0 || !Dx12GpuTerrainNative.uploadVertices(op.payload, 0, solidStart, op.solidVertCount)) {
                if (solidStart >= 0) {
                    Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                }
                if (!isNew) {
                    sections.remove(op.sectionNode);
                    residentFlagsByNode.remove(op.sectionNode);
                    residencyEpoch++;
                }
                freeEntry(entry);
                return false;
            }
        }

        int cutoutStart = -1;
        if (op.cutoutVertCount > 0) {
            cutoutStart = Dx12GpuTerrainNative.allocVertices(op.cutoutVertCount);
            if (cutoutStart < 0 || !Dx12GpuTerrainNative.uploadVertices(op.payload, solidBytes, cutoutStart, op.cutoutVertCount)) {
                if (cutoutStart >= 0) {
                    Dx12GpuTerrainNative.freeVertices(cutoutStart, op.cutoutVertCount);
                }
                if (solidStart >= 0) {
                    Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                }
                if (!isNew) {
                    sections.remove(op.sectionNode);
                    residentFlagsByNode.remove(op.sectionNode);
                    residencyEpoch++;
                }
                freeEntry(entry);
                return false;
            }
        }

        int translucentStart = -1;
        if (op.translucentVertCount > 0) {
            translucentStart = Dx12GpuTerrainNative.allocVertices(op.translucentVertCount);
            if (translucentStart < 0 || !Dx12GpuTerrainNative.uploadVertices(
                    op.payload, solidBytes + cutoutBytes, translucentStart, op.translucentVertCount)) {
                if (translucentStart >= 0) {
                    Dx12GpuTerrainNative.freeVertices(translucentStart, op.translucentVertCount);
                }
                if (cutoutStart >= 0) {
                    Dx12GpuTerrainNative.freeVertices(cutoutStart, op.cutoutVertCount);
                }
                if (solidStart >= 0) {
                    Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                }
                if (!isNew) {
                    sections.remove(op.sectionNode);
                    residentFlagsByNode.remove(op.sectionNode);
                    residencyEpoch++;
                }
                freeEntry(entry);
                return false;
            }
        }

        entry.solidVertexStart = solidStart;
        entry.solidVertexCount = op.solidVertCount;
        entry.cutoutVertexStart = cutoutStart;
        entry.cutoutVertexCount = op.cutoutVertCount;
        entry.translucentVertexStart = translucentStart;
        entry.translucentVertexCount = op.translucentVertCount;

        int translucentQuadCount = op.translucentVertCount >>> 2;
        int flags = FLAG_VALID;
        if (op.solidVertCount > 0) flags |= FLAG_HAS_SOLID;
        if (op.cutoutVertCount > 0) flags |= FLAG_HAS_CUTOUT;
        if (op.hasTranslucent || translucentQuadCount > 0) flags |= FLAG_HAS_TRANSLUCENT;
        if (op.isFullCube) flags |= FLAG_FULL_CUBE;

        descStaging.clear();
        descStaging.putInt(0, op.secX);
        descStaging.putInt(4, op.secY);
        descStaging.putInt(8, op.secZ);
        descStaging.putInt(12, flags);

        descStaging.putFloat(16, op.localMinX);
        descStaging.putFloat(20, op.localMinY);
        descStaging.putFloat(24, op.localMinZ);
        descStaging.putInt(28, op.solidBucketMask);

        descStaging.putFloat(32, op.localMaxX);
        descStaging.putFloat(36, op.localMaxY);
        descStaging.putFloat(40, op.localMaxZ);
        descStaging.putInt(44, op.cutoutBucketMask);

        int sBase = solidStart >= 0 ? solidStart : 0;
        int cBase = cutoutStart >= 0 ? cutoutStart : 0;
        for (int b = 0; b < GpuTerrainVertexPacker.BUCKET_COUNT; b++) {
            descStaging.putInt(48 + b * 4, op.solidBucketQuads[b] > 0 ? sBase + op.solidBucketOffsets[b] : 0);
            descStaging.putInt(76 + b * 4, op.solidBucketQuads[b]);
            descStaging.putInt(104 + b * 4, op.cutoutBucketQuads[b] > 0 ? cBase + op.cutoutBucketOffsets[b] : 0);
            descStaging.putInt(132 + b * 4, op.cutoutBucketQuads[b]);
        }

        boolean startFade = isNew && isTerrainFadeInEnabled();
        int fadeBits = startFade
                ? 0
                : (entry.inFadingList ? entry.lastFadeBits : FADE_ONE_BITS);

        int tBase = translucentStart >= 0 ? translucentStart : 0;
        descStaging.putInt(160, translucentQuadCount > 0 ? tBase : 0);
        descStaging.putInt(164, translucentQuadCount);
        descStaging.putInt(168, fadeBits);
        descStaging.putInt(172, 0);

        if (!Dx12GpuTerrainNative.updateSection(entry.slot, descStaging, 0)) {
            if (!isNew) {
                sections.remove(op.sectionNode);
                residentFlagsByNode.remove(op.sectionNode);
                residencyEpoch++;
            }
            freeEntry(entry);
            return false;
        }
        if (startFade) {
            entry.fadeStartNs = System.nanoTime();
            entry.lastFadeBits = 0;
            captureFadeDesc(entry);
            if (!entry.inFadingList) {
                entry.inFadingList = true;
                activeFadingSections.add(entry);
            }
        } else if (entry.inFadingList) {
            captureFadeDesc(entry);
        } else {
            entry.fadeStartNs = 0L;
            entry.lastFadeBits = FADE_ONE_BITS;
        }
        if (isNew) {
            sections.put(op.sectionNode, entry);
        }
        residentFlagsByNode.put(op.sectionNode,
                op.translucentVertCount > 0 ? BOXED_RESIDENT_FULL : BOXED_RESIDENT_OPAQUE);
        int newMask = op.translucentVertCount > 0
                ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT)
                : RESIDENT_OPAQUE;
        if (isNew || newMask != prevMask) {
            residencyEpoch++;
        }
        if (translucentQuadCount > 0) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 1, 0,
                    (long) op.translucentVertCount * op.stride);
        }
        return true;
    }

    private void freeEntry(SectionEntry entry) {
        if (entry.inFadingList) {
            removeFadingEntry(entry);
        }
        entry.fadeStartNs = 0L;
        entry.lastFadeBits = FADE_ONE_BITS;
        freeArena(entry);
        Dx12GpuTerrainNative.removeSection(entry.slot);
        if (freeTop < freeSlots.length) {
            freeSlots[freeTop++] = entry.slot;
        }
        recycleSectionEntry(entry);
    }

    private void freeEntryNoNativeRemove(SectionEntry entry) {
        if (entry.inFadingList) {
            removeFadingEntry(entry);
        }
        entry.fadeStartNs = 0L;
        entry.lastFadeBits = FADE_ONE_BITS;
        freeArena(entry);
        if (freeTop < freeSlots.length) {
            freeSlots[freeTop++] = entry.slot;
        }
        recycleSectionEntry(entry);
    }

    private void captureFadeDesc(SectionEntry entry) {
        if (entry.fadeDesc == null) {
            entry.fadeDesc = new byte[DESC_SIZE_BYTES];
        }
        descStaging.position(0);
        descStaging.get(entry.fadeDesc, 0, DESC_SIZE_BYTES);
        descStaging.position(0);
    }

    private void removeFadingEntry(SectionEntry entry) {
        for (int i = activeFadingSections.size() - 1; i >= 0; i--) {
            if (activeFadingSections.get(i) == entry) {
                int last = activeFadingSections.size() - 1;
                if (i != last) {
                    activeFadingSections.set(i, activeFadingSections.get(last));
                }
                activeFadingSections.remove(last);
                break;
            }
        }
        entry.inFadingList = false;
    }

    private void updateFadingSections(long cmdCtx, long nowNs) {
        boolean anyUpdated = false;
        for (int i = activeFadingSections.size() - 1; i >= 0; i--) {
            SectionEntry entry = activeFadingSections.get(i);
            byte[] snap = entry.fadeDesc;
            if (snap == null || entry.fadeStartNs == 0L) {
                entry.inFadingList = false;
                entry.fadeStartNs = 0L;
                entry.lastFadeBits = FADE_ONE_BITS;
                int last = activeFadingSections.size() - 1;
                if (i != last) {
                    activeFadingSections.set(i, activeFadingSections.get(last));
                }
                activeFadingSections.remove(last);
                continue;
            }
            float factor = computeFadeFactor(entry.fadeStartNs, nowNs, FADE_IN_DURATION_NS);
            int bits = fadeFactorToBits(factor);
            if (bits == entry.lastFadeBits) {
                continue;
            }
            entry.lastFadeBits = bits;
            descStaging.clear();
            descStaging.put(snap, 0, DESC_SIZE_BYTES);
            descStaging.putInt(168, bits);
            descStaging.position(0);
            if (Dx12GpuTerrainNative.updateSection(entry.slot, descStaging, 0)) {
                anyUpdated = true;
            }
            if (bits == FADE_ONE_BITS) {
                entry.fadeStartNs = 0L;
                entry.inFadingList = false;
                int last = activeFadingSections.size() - 1;
                if (i != last) {
                    activeFadingSections.set(i, activeFadingSections.get(last));
                }
                activeFadingSections.remove(last);
            }
        }
        if (anyUpdated) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
        }
    }

    private void finishAllFadingSections(long cmdCtx) {
        boolean anyUpdated = false;
        for (int i = activeFadingSections.size() - 1; i >= 0; i--) {
            SectionEntry entry = activeFadingSections.get(i);
            byte[] snap = entry.fadeDesc;
            if (snap != null && entry.lastFadeBits != FADE_ONE_BITS) {
                descStaging.clear();
                descStaging.put(snap, 0, DESC_SIZE_BYTES);
                descStaging.putInt(168, FADE_ONE_BITS);
                descStaging.position(0);
                if (Dx12GpuTerrainNative.updateSection(entry.slot, descStaging, 0)) {
                    anyUpdated = true;
                }
            }
            entry.lastFadeBits = FADE_ONE_BITS;
            entry.fadeStartNs = 0L;
            entry.inFadingList = false;
        }
        activeFadingSections.clear();
        if (anyUpdated) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
        }
    }

    static int buildFeatureFrameFlags(boolean rgss, boolean fadeIn) {
        int flags = 0;
        if (rgss) {
            flags |= FRAME_FLAG_ENABLE_RGSS;
        }
        if (fadeIn) {
            flags |= FRAME_FLAG_ENABLE_FADE_IN;
        }
        return flags;
    }

    static float computeFadeFactor(long startNs, long nowNs, long durationNs) {
        if (startNs <= 0L || durationNs <= 0L) {
            return 1.0f;
        }
        long elapsed = nowNs - startNs;
        if (elapsed <= 0L) {
            return 0.0f;
        }
        if (elapsed >= durationNs) {
            return 1.0f;
        }
        return (float) ((double) elapsed / (double) durationNs);
    }

    static int fadeFactorToBits(float factor) {
        if (!Float.isFinite(factor) || factor >= 1.0f) {
            return FADE_ONE_BITS;
        }
        if (factor <= 0.0f) {
            return 0;
        }
        return Float.floatToRawIntBits(factor);
    }

    private static boolean isTerrainRgssEnabled() {
        try {
            return Dx12Config.getInstance().isTerrainRgss();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isTerrainFadeInEnabled() {
        try {
            return Dx12Config.getInstance().isTerrainFadeIn();
        } catch (Throwable t) {
            return false;
        }
    }

    private void freeArena(SectionEntry entry) {
        if (entry.solidVertexStart >= 0 && entry.solidVertexCount > 0) {
            Dx12GpuTerrainNative.freeVertices(entry.solidVertexStart, entry.solidVertexCount);
            entry.solidVertexStart = -1;
            entry.solidVertexCount = 0;
        }
        if (entry.cutoutVertexStart >= 0 && entry.cutoutVertexCount > 0) {
            Dx12GpuTerrainNative.freeVertices(entry.cutoutVertexStart, entry.cutoutVertexCount);
            entry.cutoutVertexStart = -1;
            entry.cutoutVertexCount = 0;
        }
        if (entry.translucentVertexStart >= 0 && entry.translucentVertexCount > 0) {
            Dx12GpuTerrainNative.freeVertices(entry.translucentVertexStart, entry.translucentVertexCount);
            entry.translucentVertexStart = -1;
            entry.translucentVertexCount = 0;
        }
    }

    private int allocSlot() {
        if (freeTop <= 0) {
            return -1;
        }
        int slot = freeSlots[--freeTop];
        if (slot + 1 > highWaterSlot) {
            highWaterSlot = slot + 1;
        }
        return slot;
    }

    private void writeFrameUniforms(
            org.joml.Matrix4fc m,
            double camX, double camY, double camZ,
            float nearPlane, float farPlane,
            int hizWidth, int hizHeight, int hizMipCount,
            int sectionCount, int maxSolidArgs, int maxCutoutArgs,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, float alphaCutoff, int flags) {
        ByteBuffer buf = frameUniformsStaging;
        buf.clear();

        // 0: float[16] viewProj (JOML column-major)
        m.get(0, buf);

        // 64: float[24] 6 normalized inward-facing frustum planes via Gribb-Hartmann.
        // Rows from column-major JOML Matrix4fc:
        float r0x = m.m00(), r0y = m.m10(), r0z = m.m20(), r0w = m.m30();
        float r1x = m.m01(), r1y = m.m11(), r1z = m.m21(), r1w = m.m31();
        float r2x = m.m02(), r2y = m.m12(), r2z = m.m22(), r2w = m.m32();
        float r3x = m.m03(), r3y = m.m13(), r3z = m.m23(), r3w = m.m33();

        writePlane(buf, 64,  r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w); // Left:   x >= -w
        writePlane(buf, 80,  r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w); // Right:  x <=  w
        writePlane(buf, 96,  r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w); // Bottom: y >= -w
        writePlane(buf, 112, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w); // Top:    y <=  w
        // D3D12 / MC 26.2 Reverse-Z [0, 1] depth range (z_clip in [0, w_clip]):
        // Near plane (z_ndc = 1, z_clip <= w_clip): row3 - row2 >= 0
        // Far  plane (z_ndc = 0, z_clip >= 0):      row2 >= 0
        writePlane(buf, 128, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w); // Near
        writePlane(buf, 144, r2x,       r2y,       r2z,       r2w);       // Far

        int camSecX = (int) Math.floor(camX / 16.0);
        int camSecY = (int) Math.floor(camY / 16.0);
        int camSecZ = (int) Math.floor(camZ / 16.0);
        float camFracX = (float) (camX - camSecX * 16.0);
        float camFracY = (float) (camY - camSecY * 16.0);
        float camFracZ = (float) (camZ - camSecZ * 16.0);

        // 160
        buf.putInt(160, camSecX);
        buf.putInt(164, camSecY);
        buf.putInt(168, camSecZ);
        buf.putFloat(172, camFracX);

        // 176
        buf.putFloat(176, camFracY);
        buf.putFloat(180, camFracZ);
        buf.putFloat(184, nearPlane);
        buf.putFloat(188, farPlane);

        // 192
        buf.putFloat(192, (float) hizWidth);
        buf.putFloat(196, (float) hizHeight);
        buf.putFloat(200, hizWidth > 0 ? 1.0f / hizWidth : 0.0f);
        buf.putFloat(204, hizHeight > 0 ? 1.0f / hizHeight : 0.0f);

        // 208
        buf.putInt(208, hizMipCount);
        buf.putInt(212, sectionCount);
        buf.putInt(216, maxSolidArgs);
        buf.putInt(220, maxCutoutArgs);

        // 224
        buf.putFloat(224, fogR);
        buf.putFloat(228, fogG);
        buf.putFloat(232, fogB);
        buf.putFloat(236, fogA);

        // 240
        buf.putFloat(240, fogStart);
        buf.putFloat(244, fogEnd);
        buf.putFloat(248, alphaCutoff);
        buf.putFloat(252, Float.intBitsToFloat(flags));
    }

    private static void writePlane(ByteBuffer buf, int offset, float nx, float ny, float nz, float d) {
        float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq > 1e-12f && Float.isFinite(lenSq)) {
            float invLen = (float) (1.0 / Math.sqrt(lenSq));
            buf.putFloat(offset, nx * invLen);
            buf.putFloat(offset + 4, ny * invLen);
            buf.putFloat(offset + 8, nz * invLen);
            buf.putFloat(offset + 12, d * invLen);
        } else {
            buf.putFloat(offset, 0.0f);
            buf.putFloat(offset + 4, 0.0f);
            buf.putFloat(offset + 8, 0.0f);
            buf.putFloat(offset + 12, 1.0f);
        }
    }

    private static int computeMipCount(int width, int height) {
        int maxDim = Math.max(1, Math.max(width, height));
        return 32 - Integer.numberOfLeadingZeros(maxDim);
    }

    private static String safeLastError() {
        try {
            String err = Dx12GpuTerrainNative.getLastError();
            return err != null ? err : "";
        } catch (Throwable t) {
            return t.getMessage() != null ? t.getMessage() : "";
        }
    }

    private static int getIntProp(String name, int defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static double getDoubleProp(String name, double defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static boolean getBooleanProp(String name, boolean defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String trimmed = raw.trim();
        if (trimmed.equalsIgnoreCase("true") || trimmed.equals("1")) {
            return true;
        }
        if (trimmed.equalsIgnoreCase("false") || trimmed.equals("0")) {
            return false;
        }
        return defaultValue;
    }

    /**
     * Pure Java EMA adaptive upload budget controller (no native/MC dependency).
     * Clamps frame-time outliers (e.g. alt-tab) and reacts asymmetrically:
     * backs off faster when over frame target, boosts gently when under target.
     */
    static final class EmaUploadBudget {
        static final double ALPHA = 0.125;
        static final long MAX_DT_CLAMP_NS = 100_000_000L;
        static final double DEFAULT_TARGET_FPS = 240.0;
        static final double MIN_TARGET_FPS = 30.0;
        static final double MAX_TARGET_FPS = 1000.0;
        static final double MIN_BUDGET_FACTOR = 0.20;
        static final long MIN_BUDGET_FLOOR_NS = 80_000L;

        private final long baseBudgetNs;
        private final int baseMaxUploads;
        private final long targetFrameNs;
        private final long minBudgetNs;
        private final long maxBudgetNs;
        private final boolean enabled;

        private long lastFrameStartNs = 0L;
        private double emaFrameNs;
        private long adaptiveBudgetNs;
        private int adaptiveMaxUploads;

        EmaUploadBudget(long baseBudgetNs, int baseMaxUploads, double targetFps, boolean enabled) {
            this.baseBudgetNs = Math.max(MIN_BUDGET_FLOOR_NS, baseBudgetNs);
            this.baseMaxUploads = Math.max(1, baseMaxUploads);
            double clampedFps = Math.max(MIN_TARGET_FPS, Math.min(MAX_TARGET_FPS, targetFps));
            this.targetFrameNs = Math.max(1L, Math.round(1_000_000_000.0 / clampedFps));
            this.minBudgetNs = Math.max(MIN_BUDGET_FLOOR_NS, (long) (this.baseBudgetNs * MIN_BUDGET_FACTOR));
            this.maxBudgetNs = Math.max(this.minBudgetNs, this.baseBudgetNs * 2L);
            this.enabled = enabled;
            this.emaFrameNs = this.targetFrameNs;
            this.adaptiveBudgetNs = this.baseBudgetNs;
            this.adaptiveMaxUploads = this.baseMaxUploads;
        }

        void onFrameStart(long nowNs) {
            if (!enabled) {
                adaptiveBudgetNs = baseBudgetNs;
                adaptiveMaxUploads = baseMaxUploads;
                return;
            }
            if (lastFrameStartNs == 0L) {
                lastFrameStartNs = nowNs;
                return;
            }
            long rawDt = nowNs - lastFrameStartNs;
            lastFrameStartNs = nowNs;
            if (rawDt <= 0L) {
                return;
            }
            long dtNs = Math.min(rawDt, MAX_DT_CLAMP_NS);
            emaFrameNs = ALPHA * dtNs + (1.0 - ALPHA) * emaFrameNs;

            double headroomNs = targetFrameNs - emaFrameNs;
            double desiredNs = headroomNs >= 0.0
                    ? baseBudgetNs + headroomNs * 0.25
                    : baseBudgetNs + headroomNs * 0.5;
            long budget = Math.max(minBudgetNs, Math.min(maxBudgetNs, Math.round(desiredNs)));
            // Cap upload budget proportionally to emaFrameNs when under target (high-FPS regime)
            // so fast frames never absorb full 1.3ms upload bursts that destroy 1% and 0.1% lows.
            if (emaFrameNs < targetFrameNs) {
                long frameCapNs = Math.max(minBudgetNs, Math.round(emaFrameNs * 0.5));
                if (budget > frameCapNs) {
                    budget = frameCapNs;
                }
            }
            adaptiveBudgetNs = budget;
            int uploads = (int) Math.round(baseMaxUploads * ((double) budget / baseBudgetNs));
            adaptiveMaxUploads = Math.max(1, Math.min(baseMaxUploads * 2, uploads));
        }

        long getBudgetNs() {
            return adaptiveBudgetNs;
        }

        int getMaxUploads() {
            return adaptiveMaxUploads;
        }

        double getEmaFrameNs() {
            return emaFrameNs;
        }

        long getTargetFrameNs() {
            return targetFrameNs;
        }

        long getMinBudgetNs() {
            return minBudgetNs;
        }

        long getMaxBudgetNs() {
            return maxBudgetNs;
        }

        boolean isEnabled() {
            return enabled;
        }
    }

    private static final class SectionEntry {
        int slot;
        int solidVertexStart = -1;
        int solidVertexCount = 0;
        int cutoutVertexStart = -1;
        int cutoutVertexCount = 0;
        int translucentVertexStart = -1;
        int translucentVertexCount = 0;
        long fadeStartNs = 0L;
        int lastFadeBits = FADE_ONE_BITS;
        boolean inFadingList = false;
        byte[] fadeDesc = null;

        SectionEntry(int slot) {
            this.slot = slot;
        }

        void reset(int slot) {
            this.slot = slot;
            this.solidVertexStart = -1;
            this.solidVertexCount = 0;
            this.cutoutVertexStart = -1;
            this.cutoutVertexCount = 0;
            this.translucentVertexStart = -1;
            this.translucentVertexCount = 0;
            this.fadeStartNs = 0L;
            this.lastFadeBits = FADE_ONE_BITS;
            this.inFadingList = false;
        }
    }

    private SectionEntry acquireSectionEntry(int slot) {
        SectionEntry entry = sectionEntryPool.pollFirst();
        if (entry != null) {
            entry.reset(slot);
            return entry;
        }
        return new SectionEntry(slot);
    }

    private void recycleSectionEntry(SectionEntry entry) {
        if (entry != null && sectionEntryPool.size() < MAX_POOLED_SECTION_ENTRIES) {
            sectionEntryPool.addFirst(entry);
        }
    }

    private PendingOp acquireRemoveOp(long sectionNode) {
        PendingOp op = removeOpPool.poll();
        if (op != null) {
            pooledRemoveOpCount.decrementAndGet();
            op.sectionNode = sectionNode;
            return op;
        }
        return new PendingOp(true, sectionNode);
    }

    private void recycleRemoveOp(PendingOp op) {
        if (op == null || !op.isRemove) {
            return;
        }
        if (pooledRemoveOpCount.incrementAndGet() <= MAX_POOLED_REMOVE_OPS) {
            removeOpPool.add(op);
        } else {
            pooledRemoveOpCount.decrementAndGet();
        }
    }

    private PendingOp acquirePooledOp() {
        PendingOp op = payloadPool.poll();
        if (op != null) {
            pooledOpCount.decrementAndGet();
            return op;
        }
        return new PendingOp(false, 0L);
    }

    private void recycleOp(PendingOp op) {
        if (op == null || op.isRemove || op.payload == null) {
            return;
        }
        if (op.payload.capacity() > MAX_POOLED_PAYLOAD_BYTES) {
            return;
        }
        if (pooledOpCount.incrementAndGet() <= MAX_POOLED_OPS) {
            payloadPool.add(op);
        } else {
            pooledOpCount.decrementAndGet();
        }
    }

    private void appendStaged(PendingOp op) {
        op.prev = stagedTail;
        op.next = null;
        if (stagedTail != null) {
            stagedTail.next = op;
        } else {
            stagedHead = op;
        }
        stagedTail = op;
        stagedCount++;
    }

    private void unlinkStaged(PendingOp op) {
        PendingOp p = op.prev;
        PendingOp n = op.next;
        if (p != null) {
            p.next = n;
        } else if (stagedHead == op) {
            stagedHead = n;
        }
        if (n != null) {
            n.prev = p;
        } else if (stagedTail == op) {
            stagedTail = p;
        }
        op.prev = null;
        op.next = null;
        stagedCount--;
    }

    private PendingOp pollStagedHead() {
        PendingOp op = stagedHead;
        if (op == null) {
            return null;
        }
        unlinkStaged(op);
        return op;
    }

    /**
     * Populates a reusable sorted window of up to {@code k} closest staged ops in a
     * single bounded scan (up to {@link #MAX_PRIORITY_SCAN}), avoiding repeated
     * per-pop linked-list rescans during {@link #drainStagedUploads(long)}.
     */
    private int buildPriorityWindow(int camSecX, int camSecY, int camSecZ, int maxK) {
        int k = Math.min(maxK, stagedCount);
        if (k <= 0) {
            priorityWindowSize = 0;
            return 0;
        }
        PendingOp[] ops = priorityWindowOps;
        long[] dists = priorityWindowDistSq;
        if (ops == null || ops.length < k) {
            int cap = Math.max(16, k);
            ops = new PendingOp[cap];
            dists = new long[cap];
            priorityWindowOps = ops;
            priorityWindowDistSq = dists;
        }
        int count = 0;
        int scanned = 0;
        for (PendingOp cur = stagedHead; cur != null && scanned < MAX_PRIORITY_SCAN; cur = cur.next, scanned++) {
            int dx = cur.secX - camSecX;
            int dy = cur.secY - camSecY;
            int dz = cur.secZ - camSecZ;
            long distSq = (long) dx * dx + (long) dy * dy + (long) dz * dz;
            if (count == k && distSq >= dists[count - 1]) {
                continue;
            }
            int pos = count < k ? count++ : k - 1;
            while (pos > 0 && distSq < dists[pos - 1]) {
                ops[pos] = ops[pos - 1];
                dists[pos] = dists[pos - 1];
                pos--;
            }
            ops[pos] = cur;
            dists[pos] = distSq;
            if (count == k && dists[k - 1] == 0L) {
                break;
            }
        }
        priorityWindowSize = count;
        return count;
    }

    private void recycleStagedOps() {
        PendingOp cur = stagedHead;
        stagedHead = null;
        stagedTail = null;
        stagedCount = 0;
        while (cur != null) {
            PendingOp next = cur.next;
            cur.prev = null;
            cur.next = null;
            recycleOp(cur);
            cur = next;
        }
        stagedByNode.clear();
    }

    private static final class PendingOp {
        final boolean isRemove;
        PendingOp prev;
        PendingOp next;
        long sectionNode;
        int secX, secY, secZ;
        boolean hasTranslucent;
        boolean isFullCube;
        int solidVertCount;
        int cutoutVertCount;
        int translucentVertCount;
        int solidBucketMask;
        int cutoutBucketMask;
        final int[] solidBucketOffsets;
        final int[] solidBucketQuads;
        final int[] cutoutBucketOffsets;
        final int[] cutoutBucketQuads;
        float localMinX, localMinY, localMinZ;
        float localMaxX, localMaxY, localMaxZ;
        int stride;
        ByteBuffer payload;

        PendingOp(boolean isRemove, long sectionNode) {
            this.isRemove = isRemove;
            this.sectionNode = sectionNode;
            if (isRemove) {
                this.solidBucketOffsets = null;
                this.solidBucketQuads = null;
                this.cutoutBucketOffsets = null;
                this.cutoutBucketQuads = null;
            } else {
                this.solidBucketOffsets = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
                this.solidBucketQuads = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
                this.cutoutBucketOffsets = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
                this.cutoutBucketQuads = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
            }
        }

        void ensurePayloadCapacity(int bytesNeeded) {
            if (this.payload == null || this.payload.capacity() < bytesNeeded) {
                int cap = this.payload != null ? Math.max(this.payload.capacity(), MIN_POOLED_PAYLOAD_BYTES) : MIN_POOLED_PAYLOAD_BYTES;
                while (cap < bytesNeeded) {
                    cap = Math.max(cap * 2, bytesNeeded);
                }
                this.payload = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
            }
        }

        void populateUpload(
                long sectionNode, int secX, int secY, int secZ,
                boolean hasTranslucent, boolean isFullCube,
                int solidVertCount, int cutoutVertCount, int translucentVertCount,
                int solidBucketMask, int cutoutBucketMask,
                int[] srcSolidOffsets, int[] srcSolidQuads,
                int[] srcCutoutOffsets, int[] srcCutoutQuads,
                float localMinX, float localMinY, float localMinZ,
                float localMaxX, float localMaxY, float localMaxZ,
                int stride) {
            this.sectionNode = sectionNode;
            this.secX = secX;
            this.secY = secY;
            this.secZ = secZ;
            this.hasTranslucent = hasTranslucent;
            this.isFullCube = isFullCube;
            this.solidVertCount = solidVertCount;
            this.cutoutVertCount = cutoutVertCount;
            this.translucentVertCount = translucentVertCount;
            this.solidBucketMask = solidBucketMask;
            this.cutoutBucketMask = cutoutBucketMask;
            System.arraycopy(srcSolidOffsets, 0, this.solidBucketOffsets, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
            System.arraycopy(srcSolidQuads, 0, this.solidBucketQuads, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
            System.arraycopy(srcCutoutOffsets, 0, this.cutoutBucketOffsets, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
            System.arraycopy(srcCutoutQuads, 0, this.cutoutBucketQuads, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
            this.localMinX = localMinX;
            this.localMinY = localMinY;
            this.localMinZ = localMinZ;
            this.localMaxX = localMaxX;
            this.localMaxY = localMaxY;
            this.localMaxZ = localMaxZ;
            this.stride = stride;
        }

        void populateFromDirectBuilder(
                long sectionNode, int secX, int secY, int secZ,
                DirectTerrainMesher.DirectSectionBuilder builder,
                int solidVertCount, int cutoutVertCount, int translucentVertCount) {
            this.sectionNode = sectionNode;
            this.secX = secX;
            this.secY = secY;
            this.secZ = secZ;
            this.hasTranslucent = translucentVertCount > 0;
            this.isFullCube = false;
            this.solidVertCount = solidVertCount;
            this.cutoutVertCount = cutoutVertCount;
            this.translucentVertCount = translucentVertCount;
            this.solidBucketMask = builder.getSolidBucketMask();
            this.cutoutBucketMask = builder.getCutoutBucketMask();
            builder.fillSolidBucketOffsets(this.solidBucketOffsets);
            builder.fillCutoutBucketOffsets(this.cutoutBucketOffsets);
            for (int b = 0; b < GpuTerrainVertexPacker.BUCKET_COUNT; b++) {
                this.solidBucketQuads[b] = builder.getSolidBucketQuadCount(b);
                this.cutoutBucketQuads[b] = builder.getCutoutBucketQuadCount(b);
            }
            this.localMinX = builder.getLocalMinX();
            this.localMinY = builder.getLocalMinY();
            this.localMinZ = builder.getLocalMinZ();
            this.localMaxX = builder.getLocalMaxX();
            this.localMaxY = builder.getLocalMaxY();
            this.localMaxZ = builder.getLocalMaxZ();
            this.stride = builder.getVertexStride();
        }

        static PendingOp remove(long sectionNode) {
            return new PendingOp(true, sectionNode);
        }
    }
}
