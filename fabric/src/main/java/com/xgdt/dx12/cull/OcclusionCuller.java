package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lock-free asynchronous 3D DDA voxel occlusion culler for entities, block entities,
 * and fast camera-relative distance/behind-camera culling for quad particles.
 *
 * <p>Design guarantees:
 * <ul>
 *   <li>Conservative multi-point (center + 8 expanded AABB corners) raytracing against
 *       {@link BlockState#isSolidRender()} only.</li>
 *   <li>Never culls within 6 blocks, never culls players/camera/vehicle/passengers/glowing/crosshair targets,
 *       and fails open (VISIBLE) on never-traced, stale, or unloaded chunks.</li>
 *   <li>Single low-priority daemon thread ({@code dx12-occlusion-culler}) reads only immutable AABB snapshots
 *       and non-blocking chunk lookups ({@code ChunkStatus.FULL, false}).</li>
 *   <li>Zero locks on render-thread reads.</li>
 * </ul>
 */
public final class OcclusionCuller {

    private static final double MIN_CULL_DIST_SQ = 36.0;         // 6.0 blocks
    private static final double AABB_EXPAND = 0.25;              // safety margin around entity/BE bounds
    private static final double RAY_TARGET_MARGIN = 0.35;        // avoid self-occlusion against adjacent wall
    private static final int MAX_RAY_STEPS = 192;
    private static final int MAX_RAYS_PER_PASS = 4096;
    private static final int MAX_CACHE_ENTRIES = Math.max(1024, Integer.getInteger("dx12.occlusionMaxCache", 32768));
    private static final int PRESSURE_THRESHOLD = (MAX_CACHE_ENTRIES * 85) / 100;

    private static final long RETRACE_VISIBLE_MS = 100L;
    private static final long RETRACE_OCCLUDED_MS = 30L;
    private static final long STALE_VISIBLE_MS = 600L;
    private static final long EVICT_UNUSED_MS = 5000L;
    private static final long PRESSURE_EVICT_MS = 1000L;
    private static final long BACKLOG_PARK_NANOS = 1_000_000L;   // 1 ms when ray budget exhausted
    private static final long[] IDLE_BACKOFF_NANOS = {
        4_000_000L,   // 4 ms
        8_000_000L,   // 8 ms
        16_000_000L,  // 16 ms
        25_000_000L,  // 25 ms
        50_000_000L   // 50 ms
    };

    // Particle culling (camera-relative coordinates from QuadParticleRenderState.add)
    private static final float PARTICLE_MAX_DIST_SQ = 4096.0f;   // 64^2 blocks
    private static final float PARTICLE_BEHIND_MIN_DIST_SQ = 16.0f; // 4^2 blocks
    private static final float PARTICLE_BEHIND_COS_SQ = 0.3025f; // (-0.55)^2, wide margin for >110° FOV

    /** Double-buffered primitive maps: reader reads published map, worker updates back map via deltas (zero clone). */
    private static final Int2LongOpenHashMap[] ENTITY_MAPS = {
        new Int2LongOpenHashMap(512),
        new Int2LongOpenHashMap(512)
    };
    private static final Long2LongOpenHashMap[] BE_MAPS = {
        new Long2LongOpenHashMap(1024),
        new Long2LongOpenHashMap(1024)
    };

    static {
        ENTITY_MAPS[0].defaultReturnValue(0L);
        ENTITY_MAPS[1].defaultReturnValue(0L);
        BE_MAPS[0].defaultReturnValue(0L);
        BE_MAPS[1].defaultReturnValue(0L);
    }

    /** Worker-only swap index and previous/current pass delta buffers (avoids full-map cloning). */
    private static int entityFrontIdx = 0;
    private static int beFrontIdx = 0;
    private static long workerCacheGen = 0L;
    private static final IntArrayList ENTITY_PREV_KEYS = new IntArrayList(256);
    private static final LongArrayList ENTITY_PREV_VALS = new LongArrayList(256);
    private static final IntArrayList ENTITY_CURR_KEYS = new IntArrayList(256);
    private static final LongArrayList ENTITY_CURR_VALS = new LongArrayList(256);
    private static final LongArrayList BE_PREV_KEYS = new LongArrayList(256);
    private static final LongArrayList BE_PREV_VALS = new LongArrayList(256);
    private static final LongArrayList BE_CURR_KEYS = new LongArrayList(256);
    private static final LongArrayList BE_CURR_VALS = new LongArrayList(256);

    /** Immutable-while-published primitive maps read lock-free with zero boxing on render thread. */
    private static volatile Int2LongOpenHashMap entityStateSnapshot = ENTITY_MAPS[0];
    private static volatile Long2LongOpenHashMap beStateSnapshot = BE_MAPS[0];
    private static volatile long cacheGen = 0L;
    /** Guards clearCaches() vs worker snapshot publication (never held on render-thread reads). */
    private static final Object SNAPSHOT_LOCK = new Object();

    /** Worker-only ray counters & reusable primitive batch scratch (zero boxing/iteration alloc). */
    private static int workerRaysUsed;
    private static int workerRaysBudget;
    private static final IntArrayList WORKER_ENTITY_KEYS = new IntArrayList(256);
    private static final DoubleArrayList WORKER_ENTITY_BOXES = new DoubleArrayList(256 * 6);
    private static final LongArrayList WORKER_BE_KEYS = new LongArrayList(256);
    private static final DoubleArrayList WORKER_BE_BOXES = new DoubleArrayList(256 * 6);

    /** Guards primitive target maps. Lock order: always SNAPSHOT_LOCK before TARGETS_LOCK. */
    private static final ReentrantLock TARGETS_LOCK = new ReentrantLock();
    /** Primitive pooled AABB maps (zero Integer/Long boxing; never held during raytracing). */
    private static final Int2ObjectOpenHashMap<AabbEntry> ENTITY_TARGETS = new Int2ObjectOpenHashMap<>(512);
    private static final Long2ObjectOpenHashMap<AabbEntry> BE_TARGETS = new Long2ObjectOpenHashMap<>(1024);

    private static volatile ClientLevel activeLevel;
    private static volatile double camX;
    private static volatile double camY;
    private static volatile double camZ;
    private static volatile float fwdX;
    private static volatile float fwdY;
    private static volatile float fwdZ;
    private static volatile long lastCameraMoveMs;
    private static volatile long lastPruneMs;
    private static long frameNowMs;
    private static long lastFrameNowNs;
    private static long lastCamUpdateMs;
    private static long lastProfitFrameNs;
    private static int cameraCheckSkip;

    /** Opt-in self-disabling profit gate (gated by {@link Dx12Config#isOcclusionProfitGate()}). */
    private static final GpuWaitMeter PROFIT_GATE = new GpuWaitMeter();

    /** Lightweight O(1) epoch-stamped section-visited pre-filter (direct-mapped, zero alloc, lock-free). */
    private static final int VISITED_SLOTS = 1 << 14; // 16384 slots
    private static final int VISITED_MASK = VISITED_SLOTS - 1;
    private static final AtomicLongArray VISITED_KEYS = new AtomicLongArray(VISITED_SLOTS);
    private static final AtomicIntegerArray VISITED_EPOCHS = new AtomicIntegerArray(VISITED_SLOTS);
    private static volatile int visitedEpoch = 1;
    private static volatile Thread workerThread;
    private static final AtomicBoolean WORKER_STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean WORK_PENDING = new AtomicBoolean(false);

    // Worker-only cached camera position to detect movement without locking
    private static double workerLastCamX = Double.NaN;
    private static double workerLastCamY = Double.NaN;
    private static double workerLastCamZ = Double.NaN;

    private static final class AabbEntry {
        volatile int version; // even = stable, odd = update in progress
        volatile boolean dirty;
        double minX, minY, minZ;
        double maxX, maxY, maxZ;
        volatile long lastRequestedMs;

        AabbEntry(double minX, double minY, double minZ,
                  double maxX, double maxY, double maxZ, long now) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.lastRequestedMs = now;
            this.dirty = true;
            this.version = 0;
        }

        void update(double minX, double minY, double minZ,
                    double maxX, double maxY, double maxZ, long now) {
            int v = this.version;
            this.version = v + 1;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.lastRequestedMs = now;
            this.version = v + 2;
            this.dirty = true;
        }

        boolean tryRead(double[] out6, long[] outTime) {
            int v1 = this.version;
            if ((v1 & 1) != 0) {
                return false;
            }
            out6[0] = this.minX;
            out6[1] = this.minY;
            out6[2] = this.minZ;
            out6[3] = this.maxX;
            out6[4] = this.maxY;
            out6[5] = this.maxZ;
            outTime[0] = this.lastRequestedMs;
            return this.version == v1;
        }
    }

    private OcclusionCuller() {}

    /**
     * Updates cached camera pose and timestamp once per frame (or when {@link ClientLevel} changes).
     */
    public static void updateCamera(Minecraft mc) {
        if (mc == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long nowNs = System.nanoTime();
        frameNowMs = now;
        lastFrameNowNs = nowNs;
        advanceVisitedEpoch();
        if (Dx12Config.getInstance().isOcclusionProfitGate()) {
            long prev = lastProfitFrameNs;
            lastProfitFrameNs = nowNs;
            if (prev != 0L) {
                PROFIT_GATE.recordFrame(nowNs - prev, 0L, nowNs);
            }
        }
        updateCameraWithTime(mc, now);
        cameraCheckSkip = 63;
    }

    /**
     * Feeds a measured frame duration and GPU wait time into the optional occlusion profit gate.
     * Safe to ignore when {@link Dx12Config#isOcclusionProfitGate()} is disabled.
     */
    public static void recordGpuWait(long frameTimeNs, long gpuWaitNs) {
        if (Dx12Config.getInstance().isOcclusionProfitGate()) {
            PROFIT_GATE.recordFrame(frameTimeNs, gpuWaitNs, System.nanoTime());
        }
    }

    /**
     * O(1) lock-free hook for the terrain visibility graph to mark a chunk section as visited
     * in the current frame epoch as a fast pre-filter before raycasting.
     *
     * @param sectionKey packed section coordinate key
     * @return {@code true} if the slot was not already marked with {@code sectionKey} this epoch
     */
    public static boolean markSectionVisited(long sectionKey) {
        int epoch = visitedEpoch;
        int slot = mixSectionSlot(sectionKey);
        boolean wasNew = VISITED_EPOCHS.get(slot) != epoch || VISITED_KEYS.get(slot) != sectionKey;
        VISITED_KEYS.set(slot, sectionKey);
        VISITED_EPOCHS.set(slot, epoch);
        return wasNew;
    }

    /**
     * O(1) lock-free query for whether {@code sectionKey} was marked visited in the current epoch.
     */
    public static boolean isSectionVisited(long sectionKey) {
        int epoch = visitedEpoch;
        int slot = mixSectionSlot(sectionKey);
        return VISITED_EPOCHS.get(slot) == epoch && VISITED_KEYS.get(slot) == sectionKey;
    }

    private static int mixSectionSlot(long key) {
        long h = key ^ (key >>> 32);
        h *= 0x9E3779B97F4A7C15L;
        return (int) (h >>> 32) & VISITED_MASK;
    }

    private static void advanceVisitedEpoch() {
        int next = visitedEpoch + 1;
        if (next == 0) {
            for (int i = 0; i < VISITED_SLOTS; i++) {
                VISITED_EPOCHS.set(i, 0);
            }
            next = 1;
        }
        visitedEpoch = next;
    }

    private static void maybeUpdateCamera(Minecraft mc) {
        if (mc.level != activeLevel) {
            updateCamera(mc);
            return;
        }
        long ns = System.nanoTime();
        if ((ns - lastFrameNowNs) >= 4_000_000L) {
            lastFrameNowNs = ns;
            frameNowMs = System.currentTimeMillis();
        }
        if (cameraCheckSkip > 0) {
            cameraCheckSkip--;
            return;
        }
        long now = frameNowMs;
        if ((now - lastCamUpdateMs) >= 4L) {
            updateCameraWithTime(mc, now);
        }
        cameraCheckSkip = 63;
    }

    private static void updateCameraWithTime(Minecraft mc, long now) {
        lastCamUpdateMs = now;
        ClientLevel level = mc.level;
        if (level != activeLevel) {
            clearCaches(level);
        }
        if (level == null || mc.gameRenderer == null) {
            return;
        }
        Camera camera = mc.gameRenderer.mainCamera();
        if (camera == null || !camera.isInitialized()) {
            return;
        }
        Vec3 pos = camera.position();
        double nx = pos.x();
        double ny = pos.y();
        double nz = pos.z();
        double dx = nx - camX;
        double dy = ny - camY;
        double dz = nz - camZ;
        if ((dx * dx + dy * dy + dz * dz) > 0.04) { // > 0.2 blocks
            lastCameraMoveMs = now;
            wakeWorker();
        }
        camX = nx;
        camY = ny;
        camZ = nz;

        Vector3fc fwd = camera.forwardVector();
        if (fwd != null) {
            fwdX = fwd.x();
            fwdY = fwd.y();
            fwdZ = fwd.z();
        }
    }

    /**
     * Fast lock-free check for whether an entity is occluded behind opaque full-cube blocks.
     * Always returns {@code false} (visible) for uncertain, near, special, or never-traced entities.
     */
    public static boolean isEntityCulled(Entity entity) {
        if (entity == null || entity.isRemoved()) {
            return false;
        }
        if (Dx12Config.getInstance().isOcclusionProfitGate() && !PROFIT_GATE.cullingPays()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            return false;
        }
        maybeUpdateCamera(mc);

        // Safety guards: never cull local player, camera entity, crosshair target, glowing, or vehicle/passengers
        if (entity == mc.player
            || entity == mc.getCameraEntity()
            || entity == mc.crosshairPickEntity
            || entity.isCurrentlyGlowing()
            || entity.getRootVehicle() == mc.player.getRootVehicle()) {
            return false;
        }

        double dx = entity.getX() - camX;
        double dy = entity.getY() - camY;
        double dz = entity.getZ() - camZ;
        if ((dx * dx + dy * dy + dz * dz) < MIN_CULL_DIST_SQ) {
            return false;
        }

        ensureWorkerStarted();

        long now = frameNowMs;
        int id = entity.getId();
        long packed = entityStateSnapshot.get(id);
        boolean occluded = false;
        long lastTraceMs = 0L;
        if (packed != 0L) {
            occluded = (packed & 1L) != 0L;
            lastTraceMs = packed >>> 1;
        }

        // Refresh mutable pooled snapshot in-place for worker thread when due
        long retraceInterval = occluded ? RETRACE_OCCLUDED_MS : RETRACE_VISIBLE_MS;
        if (lastCameraMoveMs > lastTraceMs) {
            retraceInterval = Math.min(retraceInterval, 25L);
        }
        if (packed == 0L || (now - lastTraceMs) >= retraceInterval) {
            AABB box = entity.getBoundingBox();
            boolean shouldWake = false;
            if (TARGETS_LOCK.tryLock()) {
                try {
                    AabbEntry existing = ENTITY_TARGETS.get(id);
                    if (existing != null) {
                        existing.update(
                            box.minX - AABB_EXPAND, box.minY - AABB_EXPAND, box.minZ - AABB_EXPAND,
                            box.maxX + AABB_EXPAND, box.maxY + AABB_EXPAND, box.maxZ + AABB_EXPAND,
                            now
                        );
                        shouldWake = true;
                    } else if (ENTITY_TARGETS.size() < MAX_CACHE_ENTRIES) {
                        ENTITY_TARGETS.put(id, new AabbEntry(
                            box.minX - AABB_EXPAND, box.minY - AABB_EXPAND, box.minZ - AABB_EXPAND,
                            box.maxX + AABB_EXPAND, box.maxY + AABB_EXPAND, box.maxZ + AABB_EXPAND,
                            now
                        ));
                        shouldWake = true;
                    }
                } finally {
                    TARGETS_LOCK.unlock();
                }
            }
            if (shouldWake) {
                wakeWorker();
            }
        }

        if (packed == 0L || (now - lastTraceMs) > STALE_VISIBLE_MS) {
            return false;
        }
        return occluded;
    }

    /**
     * Fast lock-free check for whether a block entity (chest, sign, banner, shulker, etc.)
     * is occluded behind opaque full-cube blocks or beyond its renderer view distance.
     */
    public static boolean isBlockEntityCulled(BlockEntity be, BlockEntityRenderer<?, ?> renderer) {
        if (be == null || renderer == null || be.isRemoved() || renderer.shouldRenderOffScreen()) {
            return false;
        }
        if (Dx12Config.getInstance().isOcclusionProfitGate() && !PROFIT_GATE.cullingPays()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return false;
        }
        maybeUpdateCamera(mc);

        BlockPos pos = be.getBlockPos();
        double cx = pos.getX() + 0.5;
        double cy = pos.getY() + 0.5;
        double cz = pos.getZ() + 0.5;
        double dx = cx - camX;
        double dy = cy - camY;
        double dz = cz - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;

        if (distSq < MIN_CULL_DIST_SQ) {
            return false;
        }

        int viewDist = renderer.getViewDistance();
        if (viewDist > 0 && distSq > (double) viewDist * (double) viewDist) {
            return true;
        }

        ensureWorkerStarted();

        long now = frameNowMs;
        long key = pos.asLong();
        long packed = beStateSnapshot.get(key);
        boolean occluded = false;
        long lastTraceMs = 0L;
        if (packed != 0L) {
            occluded = (packed & 1L) != 0L;
            lastTraceMs = packed >>> 1;
        }

        long retraceInterval = occluded ? RETRACE_OCCLUDED_MS : RETRACE_VISIBLE_MS;
        if (lastCameraMoveMs > lastTraceMs) {
            retraceInterval = Math.min(retraceInterval, 25L);
        }
        if (packed == 0L || (now - lastTraceMs) >= retraceInterval) {
            boolean shouldWake = false;
            if (TARGETS_LOCK.tryLock()) {
                try {
                    AabbEntry existing = BE_TARGETS.get(key);
                    if (existing != null) {
                        existing.lastRequestedMs = now;
                        existing.dirty = true;
                        shouldWake = true;
                    } else if (BE_TARGETS.size() < MAX_CACHE_ENTRIES) {
                        BE_TARGETS.put(key, new AabbEntry(
                            pos.getX() - AABB_EXPAND, pos.getY() - AABB_EXPAND, pos.getZ() - AABB_EXPAND,
                            pos.getX() + 1.0 + AABB_EXPAND, pos.getY() + 1.0 + AABB_EXPAND, pos.getZ() + 1.0 + AABB_EXPAND,
                            now
                        ));
                        shouldWake = true;
                    }
                } finally {
                    TARGETS_LOCK.unlock();
                }
            }
            if (shouldWake) {
                wakeWorker();
            }
        }

        if (packed == 0L || (now - lastTraceMs) > STALE_VISIBLE_MS) {
            return false;
        }
        return occluded;
    }

    /**
     * Ultra-fast synchronous particle check for camera-relative coordinates
     * (matching {@code QuadParticleRenderState.add}).
     * Culls particles beyond 64 blocks or well behind the camera frustum.
     */
    public static boolean isParticleCulled(float rx, float ry, float rz) {
        float distSq = rx * rx + ry * ry + rz * rz;
        if (distSq > PARTICLE_MAX_DIST_SQ) {
            return true;
        }
        if (distSq > PARTICLE_BEHIND_MIN_DIST_SQ) {
            float dot = rx * fwdX + ry * fwdY + rz * fwdZ;
            if (dot < 0.0f && (dot * dot) > distSq * PARTICLE_BEHIND_COS_SQ) {
                return true;
            }
        }
        return false;
    }

    /**
     * Clears all occlusion state caches (called automatically on level change/disconnect).
     */
    public static void clearCaches(ClientLevel newLevel) {
        synchronized (SNAPSHOT_LOCK) {
            activeLevel = newLevel;
            cacheGen++;
            TARGETS_LOCK.lock();
            try {
                ENTITY_TARGETS.clear();
                BE_TARGETS.clear();
            } finally {
                TARGETS_LOCK.unlock();
            }
            Int2LongOpenHashMap emptyE = new Int2LongOpenHashMap(0);
            emptyE.defaultReturnValue(0L);
            Long2LongOpenHashMap emptyB = new Long2LongOpenHashMap(0);
            emptyB.defaultReturnValue(0L);
            entityStateSnapshot = emptyE;
            beStateSnapshot = emptyB;
            workerLastCamX = Double.NaN;
            workerLastCamY = Double.NaN;
            workerLastCamZ = Double.NaN;
            lastProfitFrameNs = 0L;
            PROFIT_GATE.reset();
            advanceVisitedEpoch();
        }
    }

    private static void ensureWorkerStarted() {
        if (WORKER_STARTED.get()) {
            return;
        }
        if (WORKER_STARTED.compareAndSet(false, true)) {
            Thread t = new Thread(OcclusionCuller::workerLoop, "dx12-occlusion-culler");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            workerThread = t;
            t.start();
        }
    }

    private static void wakeWorker() {
        WORK_PENDING.set(true);
        Thread t = workerThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    private static void workerResetMaps() {
        ENTITY_MAPS[0].clear();
        ENTITY_MAPS[1].clear();
        BE_MAPS[0].clear();
        BE_MAPS[1].clear();
        ENTITY_PREV_KEYS.clear();
        ENTITY_PREV_VALS.clear();
        ENTITY_CURR_KEYS.clear();
        ENTITY_CURR_VALS.clear();
        BE_PREV_KEYS.clear();
        BE_PREV_VALS.clear();
        BE_CURR_KEYS.clear();
        BE_CURR_VALS.clear();
        entityFrontIdx = 0;
        beFrontIdx = 0;
    }

    private static void workerLoop() {
        int idlePasses = 0;
        while (true) {
            ClientLevel level = activeLevel;
            boolean targetsEmpty;
            TARGETS_LOCK.lock();
            try {
                targetsEmpty = ENTITY_TARGETS.isEmpty() && BE_TARGETS.isEmpty();
            } finally {
                TARGETS_LOCK.unlock();
            }
            if (level == null || targetsEmpty) {
                WORK_PENDING.set(false);
                long parkNanos = IDLE_BACKOFF_NANOS[Math.min(idlePasses, IDLE_BACKOFF_NANOS.length - 1)];
                if (idlePasses < IDLE_BACKOFF_NANOS.length - 1) {
                    idlePasses++;
                }
                LockSupport.parkNanos(parkNanos);
                continue;
            }

            long gen = cacheGen;
            if (gen != workerCacheGen) {
                workerResetMaps();
                synchronized (SNAPSHOT_LOCK) {
                    if (cacheGen == gen) {
                        workerCacheGen = gen;
                        entityStateSnapshot = ENTITY_MAPS[entityFrontIdx];
                        beStateSnapshot = BE_MAPS[beFrontIdx];
                    }
                }
            }

            boolean hadWork = WORK_PENDING.getAndSet(false);
            double cx = camX;
            double cy = camY;
            double cz = camZ;
            boolean cameraMoved = Double.isNaN(workerLastCamX)
                || (cx - workerLastCamX) * (cx - workerLastCamX)
                + (cy - workerLastCamY) * (cy - workerLastCamY)
                + (cz - workerLastCamZ) * (cz - workerLastCamZ) > 0.04;
            workerLastCamX = cx;
            workerLastCamY = cy;
            workerLastCamZ = cz;

            if (!hadWork && !cameraMoved) {
                long parkNanos = IDLE_BACKOFF_NANOS[Math.min(idlePasses, IDLE_BACKOFF_NANOS.length - 1)];
                if (idlePasses < IDLE_BACKOFF_NANOS.length - 1) {
                    idlePasses++;
                }
                LockSupport.parkNanos(parkNanos);
                continue;
            }

            idlePasses = 0;
            long now = System.currentTimeMillis();
            workerRaysBudget = MAX_RAYS_PER_PASS;

            try {
                ClientChunkCache chunkSource = level.getChunkSource();
                if (chunkSource != null) {
                    if (activeLevel != level || cacheGen != gen) {
                        continue;
                    }
                    ENTITY_CURR_KEYS.clear();
                    ENTITY_CURR_VALS.clear();
                    BE_CURR_KEYS.clear();
                    BE_CURR_VALS.clear();

                    processEntityTargets(level, chunkSource, cx, cy, cz, now);
                    if (workerRaysBudget > 0) {
                        processBeTargets(level, chunkSource, cx, cy, cz, now);
                    }
                    boolean regularPrune = (now - lastPruneMs) >= 2000L;
                    TARGETS_LOCK.lock();
                    try {
                        boolean entityPressure = ENTITY_TARGETS.size() > PRESSURE_THRESHOLD;
                        boolean bePressure = BE_TARGETS.size() > PRESSURE_THRESHOLD;
                        if (regularPrune || entityPressure || bePressure) {
                            if (regularPrune) {
                                lastPruneMs = now;
                            }
                            if (entityPressure) {
                                evictEntityUnderPressureLocked(now);
                            } else if (regularPrune) {
                                pruneEntityTargetsLocked(now, EVICT_UNUSED_MS);
                            }
                            if (bePressure) {
                                evictBeUnderPressureLocked(now);
                            } else if (regularPrune) {
                                pruneBeTargetsLocked(now, EVICT_UNUSED_MS);
                            }
                        }
                    } finally {
                        TARGETS_LOCK.unlock();
                    }

                    synchronized (SNAPSHOT_LOCK) {
                        if (activeLevel == level && cacheGen == gen) {
                            if (!ENTITY_CURR_KEYS.isEmpty()) {
                                int backIdx = entityFrontIdx ^ 1;
                                Int2LongOpenHashMap back = ENTITY_MAPS[backIdx];
                                for (int i = 0, n = ENTITY_PREV_KEYS.size(); i < n; i++) {
                                    int k = ENTITY_PREV_KEYS.getInt(i);
                                    long v = ENTITY_PREV_VALS.getLong(i);
                                    if (v == 0L) back.remove(k);
                                    else back.put(k, v);
                                }
                                for (int i = 0, n = ENTITY_CURR_KEYS.size(); i < n; i++) {
                                    int k = ENTITY_CURR_KEYS.getInt(i);
                                    long v = ENTITY_CURR_VALS.getLong(i);
                                    if (v == 0L) back.remove(k);
                                    else back.put(k, v);
                                }
                                entityFrontIdx = backIdx;
                                entityStateSnapshot = back;
                                ENTITY_PREV_KEYS.clear();
                                ENTITY_PREV_VALS.clear();
                                ENTITY_PREV_KEYS.addAll(ENTITY_CURR_KEYS);
                                ENTITY_PREV_VALS.addAll(ENTITY_CURR_VALS);
                            }
                            if (!BE_CURR_KEYS.isEmpty()) {
                                int backIdx = beFrontIdx ^ 1;
                                Long2LongOpenHashMap back = BE_MAPS[backIdx];
                                for (int i = 0, n = BE_PREV_KEYS.size(); i < n; i++) {
                                    long k = BE_PREV_KEYS.getLong(i);
                                    long v = BE_PREV_VALS.getLong(i);
                                    if (v == 0L) back.remove(k);
                                    else back.put(k, v);
                                }
                                for (int i = 0, n = BE_CURR_KEYS.size(); i < n; i++) {
                                    long k = BE_CURR_KEYS.getLong(i);
                                    long v = BE_CURR_VALS.getLong(i);
                                    if (v == 0L) back.remove(k);
                                    else back.put(k, v);
                                }
                                beFrontIdx = backIdx;
                                beStateSnapshot = back;
                                BE_PREV_KEYS.clear();
                                BE_PREV_VALS.clear();
                                BE_PREV_KEYS.addAll(BE_CURR_KEYS);
                                BE_PREV_VALS.addAll(BE_CURR_VALS);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Chunk unload or level teardown race: fail open safely
            }

            if (workerRaysBudget <= 0) {
                // Backlog remains: keep work pending and yield briefly so dense scenes converge fast.
                idlePasses = 0;
                WORK_PENDING.set(true);
                LockSupport.parkNanos(BACKLOG_PARK_NANOS);
            } else {
                long parkNanos = IDLE_BACKOFF_NANOS[0];
                idlePasses = 1;
                LockSupport.parkNanos(parkNanos);
            }
        }
    }

    private static void pruneEntityTargetsLocked(long now, long maxAgeMs) {
        ObjectIterator<Int2ObjectMap.Entry<AabbEntry>> eit =
            ENTITY_TARGETS.int2ObjectEntrySet().fastIterator();
        while (eit.hasNext()) {
            Int2ObjectMap.Entry<AabbEntry> e = eit.next();
            if ((now - e.getValue().lastRequestedMs) > maxAgeMs) {
                int k = e.getIntKey();
                eit.remove();
                ENTITY_CURR_KEYS.add(k);
                ENTITY_CURR_VALS.add(0L);
            }
        }
    }

    private static void pruneBeTargetsLocked(long now, long maxAgeMs) {
        ObjectIterator<Long2ObjectMap.Entry<AabbEntry>> bit =
            BE_TARGETS.long2ObjectEntrySet().fastIterator();
        while (bit.hasNext()) {
            Long2ObjectMap.Entry<AabbEntry> e = bit.next();
            if ((now - e.getValue().lastRequestedMs) > maxAgeMs) {
                long k = e.getLongKey();
                bit.remove();
                BE_CURR_KEYS.add(k);
                BE_CURR_VALS.add(0L);
            }
        }
    }

    private static void evictEntityUnderPressureLocked(long now) {
        pruneEntityTargetsLocked(now, PRESSURE_EVICT_MS);
        if (ENTITY_TARGETS.size() < MAX_CACHE_ENTRIES) {
            return;
        }
        long[] cutoffs = {500L, 250L, 100L, 50L, 0L};
        for (long cutoff : cutoffs) {
            if (ENTITY_TARGETS.size() <= PRESSURE_THRESHOLD) {
                return;
            }
            ObjectIterator<Int2ObjectMap.Entry<AabbEntry>> eit =
                ENTITY_TARGETS.int2ObjectEntrySet().fastIterator();
            while (eit.hasNext() && ENTITY_TARGETS.size() > PRESSURE_THRESHOLD) {
                Int2ObjectMap.Entry<AabbEntry> e = eit.next();
                if ((now - e.getValue().lastRequestedMs) >= cutoff) {
                    int k = e.getIntKey();
                    eit.remove();
                    ENTITY_CURR_KEYS.add(k);
                    ENTITY_CURR_VALS.add(0L);
                }
            }
        }
    }

    private static void evictBeUnderPressureLocked(long now) {
        pruneBeTargetsLocked(now, PRESSURE_EVICT_MS);
        if (BE_TARGETS.size() < MAX_CACHE_ENTRIES) {
            return;
        }
        long[] cutoffs = {500L, 250L, 100L, 50L, 0L};
        for (long cutoff : cutoffs) {
            if (BE_TARGETS.size() <= PRESSURE_THRESHOLD) {
                return;
            }
            ObjectIterator<Long2ObjectMap.Entry<AabbEntry>> bit =
                BE_TARGETS.long2ObjectEntrySet().fastIterator();
            while (bit.hasNext() && BE_TARGETS.size() > PRESSURE_THRESHOLD) {
                Long2ObjectMap.Entry<AabbEntry> e = bit.next();
                if ((now - e.getValue().lastRequestedMs) >= cutoff) {
                    long k = e.getLongKey();
                    bit.remove();
                    BE_CURR_KEYS.add(k);
                    BE_CURR_VALS.add(0L);
                }
            }
        }
    }

    private static void processEntityTargets(
        ClientLevel level,
        ClientChunkCache chunkSource,
        double cx, double cy, double cz,
        long now
    ) {
        WORKER_ENTITY_KEYS.clear();
        WORKER_ENTITY_BOXES.clear();
        TARGETS_LOCK.lock();
        try {
            ObjectIterator<Int2ObjectMap.Entry<AabbEntry>> it =
                ENTITY_TARGETS.int2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Int2ObjectMap.Entry<AabbEntry> entry = it.next();
                AabbEntry ae = entry.getValue();
                if (!ae.dirty) {
                    continue;
                }
                int key = entry.getIntKey();
                if ((now - ae.lastRequestedMs) > EVICT_UNUSED_MS) {
                    it.remove();
                    ENTITY_CURR_KEYS.add(key);
                    ENTITY_CURR_VALS.add(0L);
                    continue;
                }
                ae.dirty = false;
                WORKER_ENTITY_KEYS.add(key);
                WORKER_ENTITY_BOXES.add(ae.minX);
                WORKER_ENTITY_BOXES.add(ae.minY);
                WORKER_ENTITY_BOXES.add(ae.minZ);
                WORKER_ENTITY_BOXES.add(ae.maxX);
                WORKER_ENTITY_BOXES.add(ae.maxY);
                WORKER_ENTITY_BOXES.add(ae.maxZ);
            }
        } finally {
            TARGETS_LOCK.unlock();
        }

        int count = WORKER_ENTITY_KEYS.size();
        int i = 0;
        for (; i < count && workerRaysBudget > 0; i++) {
            int bi = i * 6;
            int key = WORKER_ENTITY_KEYS.getInt(i);
            workerRaysUsed = 0;
            boolean occluded = isBoxOccluded(level, chunkSource, cx, cy, cz,
                WORKER_ENTITY_BOXES.getDouble(bi),
                WORKER_ENTITY_BOXES.getDouble(bi + 1),
                WORKER_ENTITY_BOXES.getDouble(bi + 2),
                WORKER_ENTITY_BOXES.getDouble(bi + 3),
                WORKER_ENTITY_BOXES.getDouble(bi + 4),
                WORKER_ENTITY_BOXES.getDouble(bi + 5));
            workerRaysBudget -= workerRaysUsed;

            ENTITY_CURR_KEYS.add(key);
            ENTITY_CURR_VALS.add((now << 1) | (occluded ? 1L : 0L));
        }
        if (i < count) {
            TARGETS_LOCK.lock();
            try {
                for (; i < count; i++) {
                    AabbEntry ae = ENTITY_TARGETS.get(WORKER_ENTITY_KEYS.getInt(i));
                    if (ae != null) {
                        ae.dirty = true;
                    }
                }
            } finally {
                TARGETS_LOCK.unlock();
            }
        }
    }

    private static void processBeTargets(
        ClientLevel level,
        ClientChunkCache chunkSource,
        double cx, double cy, double cz,
        long now
    ) {
        WORKER_BE_KEYS.clear();
        WORKER_BE_BOXES.clear();
        TARGETS_LOCK.lock();
        try {
            ObjectIterator<Long2ObjectMap.Entry<AabbEntry>> it =
                BE_TARGETS.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Long2ObjectMap.Entry<AabbEntry> entry = it.next();
                AabbEntry ae = entry.getValue();
                if (!ae.dirty) {
                    continue;
                }
                long key = entry.getLongKey();
                if ((now - ae.lastRequestedMs) > EVICT_UNUSED_MS) {
                    it.remove();
                    BE_CURR_KEYS.add(key);
                    BE_CURR_VALS.add(0L);
                    continue;
                }
                ae.dirty = false;
                WORKER_BE_KEYS.add(key);
                WORKER_BE_BOXES.add(ae.minX);
                WORKER_BE_BOXES.add(ae.minY);
                WORKER_BE_BOXES.add(ae.minZ);
                WORKER_BE_BOXES.add(ae.maxX);
                WORKER_BE_BOXES.add(ae.maxY);
                WORKER_BE_BOXES.add(ae.maxZ);
            }
        } finally {
            TARGETS_LOCK.unlock();
        }

        int count = WORKER_BE_KEYS.size();
        int i = 0;
        for (; i < count && workerRaysBudget > 0; i++) {
            int bi = i * 6;
            long key = WORKER_BE_KEYS.getLong(i);
            workerRaysUsed = 0;
            boolean occluded = isBoxOccluded(level, chunkSource, cx, cy, cz,
                WORKER_BE_BOXES.getDouble(bi),
                WORKER_BE_BOXES.getDouble(bi + 1),
                WORKER_BE_BOXES.getDouble(bi + 2),
                WORKER_BE_BOXES.getDouble(bi + 3),
                WORKER_BE_BOXES.getDouble(bi + 4),
                WORKER_BE_BOXES.getDouble(bi + 5));
            workerRaysBudget -= workerRaysUsed;

            BE_CURR_KEYS.add(key);
            BE_CURR_VALS.add((now << 1) | (occluded ? 1L : 0L));
        }
        if (i < count) {
            TARGETS_LOCK.lock();
            try {
                for (; i < count; i++) {
                    AabbEntry ae = BE_TARGETS.get(WORKER_BE_KEYS.getLong(i));
                    if (ae != null) {
                        ae.dirty = true;
                    }
                }
            } finally {
                TARGETS_LOCK.unlock();
            }
        }
    }

    /**
     * Tests 9 points of the expanded AABB (center + 8 corners).
     * Returns {@code true} (occluded) ONLY if ALL 9 rays hit a solid full-cube opaque block
     * before reaching the target point.
     */
    private static boolean isBoxOccluded(
        ClientLevel level,
        ClientChunkCache chunkSource,
        double cx, double cy, double cz,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        double midX = (minX + maxX) * 0.5;
        double midY = (minY + maxY) * 0.5;
        double midZ = (minZ + maxZ) * 0.5;

        // Test center first — most visible objects early-out on ray 1!
        workerRaysUsed++;
        if (!isRayOccluded(level, chunkSource, cx, cy, cz, midX, midY, midZ)) {
            return false;
        }

        // Test all 8 corners
        for (int xi = 0; xi <= 1; xi++) {
            double tx = xi == 0 ? minX : maxX;
            for (int yi = 0; yi <= 1; yi++) {
                double ty = yi == 0 ? minY : maxY;
                for (int zi = 0; zi <= 1; zi++) {
                    double tz = zi == 0 ? minZ : maxZ;
                    workerRaysUsed++;
                    if (!isRayOccluded(level, chunkSource, cx, cy, cz, tx, ty, tz)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Conservative 3D Amanatides &amp; Woo DDA voxel raytracer with empty-section skipping.
     * Returns {@code true} ONLY if an opaque full-cube block ({@link BlockState#isSolidRender()})
     * blocks the segment before reaching the target margin.
     * Unloaded chunks, exceptions, and out-of-bounds Y fail open (return {@code false}).
     */
    private static boolean isRayOccluded(
        ClientLevel level,
        ClientChunkCache chunkSource,
        double sx, double sy, double sz,
        double ex, double ey, double ez
    ) {
        double dx = ex - sx;
        double dy = ey - sy;
        double dz = ez - sz;
        double rayLen = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double stopDist = rayLen - RAY_TARGET_MARGIN;
        if (stopDist <= 0.5) {
            return false;
        }

        double invLen = 1.0 / rayLen;
        double dirX = dx * invLen;
        double dirY = dy * invLen;
        double dirZ = dz * invLen;

        int x = Mth.floor(sx);
        int y = Mth.floor(sy);
        int z = Mth.floor(sz);

        int stepX = dirX > 0.0 ? 1 : (dirX < 0.0 ? -1 : 0);
        int stepY = dirY > 0.0 ? 1 : (dirY < 0.0 ? -1 : 0);
        int stepZ = dirZ > 0.0 ? 1 : (dirZ < 0.0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dirX) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dirY) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dirZ) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? (x + 1.0 - sx) * tDeltaX : (stepX < 0 ? (sx - x) * tDeltaX : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (y + 1.0 - sy) * tDeltaY : (stepY < 0 ? (sy - y) * tDeltaY : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (z + 1.0 - sz) * tDeltaZ : (stepZ < 0 ? (sz - z) * tDeltaZ : Double.POSITIVE_INFINITY);

        int lastChunkX = Integer.MIN_VALUE;
        int lastChunkZ = Integer.MIN_VALUE;
        int lastSectionY = Integer.MIN_VALUE;
        LevelChunk cachedChunk = null;
        LevelChunkSection cachedSection = null;
        boolean cachedSectionEmpty = true;

        for (int step = 0; step < MAX_RAY_STEPS; step++) {
            double t;
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    t = tMaxX;
                    x += stepX;
                    tMaxX += tDeltaX;
                } else {
                    t = tMaxZ;
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else {
                if (tMaxY < tMaxZ) {
                    t = tMaxY;
                    y += stepY;
                    tMaxY += tDeltaY;
                } else {
                    t = tMaxZ;
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            }

            if (t >= stopDist) {
                return false;
            }
            if (level.isOutsideBuildHeight(y)) {
                return false;
            }

            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            if (chunkX != lastChunkX || chunkZ != lastChunkZ) {
                lastChunkX = chunkX;
                lastChunkZ = chunkZ;
                lastSectionY = Integer.MIN_VALUE;
                try {
                    cachedChunk = chunkSource.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                } catch (Throwable ignored) {
                    return false;
                }
                if (cachedChunk == null) {
                    return false;
                }
            }

            int sectionY = y >> 4;
            if (sectionY != lastSectionY) {
                lastSectionY = sectionY;
                try {
                    int secIdx = cachedChunk.getSectionIndex(y);
                    LevelChunkSection[] sections = cachedChunk.getSections();
                    if (secIdx >= 0 && secIdx < sections.length) {
                        cachedSection = sections[secIdx];
                        cachedSectionEmpty = (cachedSection == null || cachedSection.hasOnlyAir());
                    } else {
                        cachedSection = null;
                        cachedSectionEmpty = true;
                    }
                } catch (Throwable ignored) {
                    return false;
                }
            }
            if (cachedSectionEmpty) {
                continue;
            }

            try {
                BlockState state = cachedSection.getBlockState(x & 15, y & 15, z & 15);
                if (state != null && state.isSolidRender()) {
                    return true;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }
}
