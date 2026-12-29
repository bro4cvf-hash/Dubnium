package com.xgdt.dx12.cull;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Background daemon worker, double-buffered snapshot maps, and delta publication
 * for {@link OcclusionCuller}.
 */
final class OcclusionWorker {
    private static final int MAX_RAYS_PER_PASS = 4096;
    private static final long BACKLOG_PARK_NANOS = 1_000_000L; // 1 ms when ray budget exhausted
    private static final long[] IDLE_BACKOFF_NANOS = {
        4_000_000L, 8_000_000L, 16_000_000L, 25_000_000L, 50_000_000L
    };

    /** Double-buffered primitive maps: reader reads published map, worker updates back map via deltas (zero clone). */
    private static final Int2LongOpenHashMap[] ENTITY_MAPS = {
        new Int2LongOpenHashMap(512), new Int2LongOpenHashMap(512)
    };
    private static final Long2LongOpenHashMap[] BE_MAPS = {
        new Long2LongOpenHashMap(1024), new Long2LongOpenHashMap(1024)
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

    private static int workerRaysBudget;
    private static final int[] RAYS_OUT = new int[1];
    private static final IntArrayList WORKER_ENTITY_KEYS = new IntArrayList(256);
    private static final DoubleArrayList WORKER_ENTITY_BOXES = new DoubleArrayList(256 * 6);
    private static final LongArrayList WORKER_BE_KEYS = new LongArrayList(256);
    private static final DoubleArrayList WORKER_BE_BOXES = new DoubleArrayList(256 * 6);

    private static volatile Thread workerThread;
    private static final AtomicBoolean WORKER_STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean WORK_PENDING = new AtomicBoolean(false);
    private static volatile long lastPruneMs;

    // Worker-only cached camera position to detect movement without locking
    private static double workerLastCamX = Double.NaN;
    private static double workerLastCamY = Double.NaN;
    private static double workerLastCamZ = Double.NaN;

    private OcclusionWorker() {}

    static long getEntityPacked(int id) {
        Int2LongOpenHashMap snap = entityStateSnapshot;
        if (snap == null || snap.isEmpty()) {
            return 0L;
        }
        return snap.get(id);
    }

    static boolean hasEntitySnapshot() {
        Int2LongOpenHashMap snap = entityStateSnapshot;
        return snap != null && !snap.isEmpty();
    }

    static long getBePacked(long key) {
        return beStateSnapshot.get(key);
    }

    static void clearSnapshots(ClientLevel newLevel, Runnable onAfterClear) {
        synchronized (SNAPSHOT_LOCK) {
            OcclusionCuller.activeLevel = newLevel;
            cacheGen++;
            OcclusionTargets.clear();
            Int2LongOpenHashMap emptyE = new Int2LongOpenHashMap(0);
            emptyE.defaultReturnValue(0L);
            Long2LongOpenHashMap emptyB = new Long2LongOpenHashMap(0);
            emptyB.defaultReturnValue(0L);
            entityStateSnapshot = emptyE;
            beStateSnapshot = emptyB;
            workerLastCamX = Double.NaN;
            workerLastCamY = Double.NaN;
            workerLastCamZ = Double.NaN;
            onAfterClear.run();
        }
    }

    static void ensureWorkerStarted() {
        if (WORKER_STARTED.get()) {
            return;
        }
        if (WORKER_STARTED.compareAndSet(false, true)) {
            Thread t = new Thread(OcclusionWorker::workerLoop, "dx12-occlusion-culler");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            workerThread = t;
            t.start();
        }
    }

    static void wakeWorker() {
        if (!WORK_PENDING.getAndSet(true)) {
            Thread t = workerThread;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }
    }

    private static void workerResetMaps() {
        ENTITY_MAPS[0].clear(); ENTITY_MAPS[1].clear();
        BE_MAPS[0].clear(); BE_MAPS[1].clear();
        ENTITY_PREV_KEYS.clear(); ENTITY_PREV_VALS.clear();
        ENTITY_CURR_KEYS.clear(); ENTITY_CURR_VALS.clear();
        BE_PREV_KEYS.clear(); BE_PREV_VALS.clear();
        BE_CURR_KEYS.clear(); BE_CURR_VALS.clear();
        entityFrontIdx = 0;
        beFrontIdx = 0;
    }

    private static void workerLoop() {
        int idlePasses = 0;
        while (true) {
            ClientLevel level = OcclusionCuller.activeLevel;
            if (level == null || OcclusionTargets.isEmpty()) {
                WORK_PENDING.set(false);
                LockSupport.parkNanos(IDLE_BACKOFF_NANOS[idlePasses]);
                if (idlePasses < IDLE_BACKOFF_NANOS.length - 1) idlePasses++;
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
            double cx = OcclusionCuller.camX, cy = OcclusionCuller.camY, cz = OcclusionCuller.camZ;
            boolean cameraMoved = Double.isNaN(workerLastCamX)
                || (cx - workerLastCamX) * (cx - workerLastCamX)
                + (cy - workerLastCamY) * (cy - workerLastCamY)
                + (cz - workerLastCamZ) * (cz - workerLastCamZ) > 0.04;
            workerLastCamX = cx; workerLastCamY = cy; workerLastCamZ = cz;
            if (!hadWork && !cameraMoved) {
                LockSupport.parkNanos(IDLE_BACKOFF_NANOS[idlePasses]);
                if (idlePasses < IDLE_BACKOFF_NANOS.length - 1) idlePasses++;
                continue;
            }

            idlePasses = 0;
            long now = System.currentTimeMillis();
            workerRaysBudget = MAX_RAYS_PER_PASS;
            try {
                ClientChunkCache chunkSource = level.getChunkSource();
                if (chunkSource != null && OcclusionCuller.activeLevel == level && cacheGen == gen) {
                    ENTITY_CURR_KEYS.clear(); ENTITY_CURR_VALS.clear();
                    BE_CURR_KEYS.clear(); BE_CURR_VALS.clear();
                    processEntityTargets(level, chunkSource, cx, cy, cz, now);
                    if (workerRaysBudget > 0) {
                        processBeTargets(level, chunkSource, cx, cy, cz, now);
                    }
                    if (OcclusionTargets.pruneAndEvictIfDue(now, (now - lastPruneMs) >= 2000L,
                            ENTITY_CURR_KEYS, ENTITY_CURR_VALS, BE_CURR_KEYS, BE_CURR_VALS)) {
                        lastPruneMs = now;
                    }
                    publishDeltas(level, gen);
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
                idlePasses = 1;
                LockSupport.parkNanos(IDLE_BACKOFF_NANOS[0]);
            }
        }
    }

    private static void publishDeltas(ClientLevel level, long gen) {
        synchronized (SNAPSHOT_LOCK) {
            if (OcclusionCuller.activeLevel != level || cacheGen != gen) return;
            if (!ENTITY_CURR_KEYS.isEmpty()) {
                int backIdx = entityFrontIdx ^ 1;
                Int2LongOpenHashMap back = ENTITY_MAPS[backIdx];
                applyEntityDeltas(back, ENTITY_PREV_KEYS, ENTITY_PREV_VALS);
                applyEntityDeltas(back, ENTITY_CURR_KEYS, ENTITY_CURR_VALS);
                entityFrontIdx = backIdx;
                entityStateSnapshot = back;
                ENTITY_PREV_KEYS.clear(); ENTITY_PREV_VALS.clear();
                ENTITY_PREV_KEYS.addAll(ENTITY_CURR_KEYS);
                ENTITY_PREV_VALS.addAll(ENTITY_CURR_VALS);
            }
            if (!BE_CURR_KEYS.isEmpty()) {
                int backIdx = beFrontIdx ^ 1;
                Long2LongOpenHashMap back = BE_MAPS[backIdx];
                applyBeDeltas(back, BE_PREV_KEYS, BE_PREV_VALS);
                applyBeDeltas(back, BE_CURR_KEYS, BE_CURR_VALS);
                beFrontIdx = backIdx;
                beStateSnapshot = back;
                BE_PREV_KEYS.clear(); BE_PREV_VALS.clear();
                BE_PREV_KEYS.addAll(BE_CURR_KEYS);
                BE_PREV_VALS.addAll(BE_CURR_VALS);
            }
        }
    }

    private static void applyEntityDeltas(Int2LongOpenHashMap map, IntArrayList keys, LongArrayList vals) {
        for (int i = 0, n = keys.size(); i < n; i++) {
            int k = keys.getInt(i); long v = vals.getLong(i);
            if (v == 0L) map.remove(k); else map.put(k, v);
        }
    }

    private static void applyBeDeltas(Long2LongOpenHashMap map, LongArrayList keys, LongArrayList vals) {
        for (int i = 0, n = keys.size(); i < n; i++) {
            long k = keys.getLong(i); long v = vals.getLong(i);
            if (v == 0L) map.remove(k); else map.put(k, v);
        }
    }

    private static void processEntityTargets(
            ClientLevel level, ClientChunkCache chunkSource,
            double cx, double cy, double cz, long now) {
        OcclusionTargets.collectDirtyEntities(now, WORKER_ENTITY_KEYS, WORKER_ENTITY_BOXES,
            ENTITY_CURR_KEYS, ENTITY_CURR_VALS);
        int count = WORKER_ENTITY_KEYS.size();
        int i = 0;
        for (; i < count && workerRaysBudget > 0; i++) {
            int bi = i * 6;
            boolean occluded = OcclusionRaytracer.isBoxOccluded(level, chunkSource, cx, cy, cz,
                WORKER_ENTITY_BOXES.getDouble(bi), WORKER_ENTITY_BOXES.getDouble(bi + 1),
                WORKER_ENTITY_BOXES.getDouble(bi + 2), WORKER_ENTITY_BOXES.getDouble(bi + 3),
                WORKER_ENTITY_BOXES.getDouble(bi + 4), WORKER_ENTITY_BOXES.getDouble(bi + 5), RAYS_OUT);
            workerRaysBudget -= RAYS_OUT[0];
            ENTITY_CURR_KEYS.add(WORKER_ENTITY_KEYS.getInt(i));
            ENTITY_CURR_VALS.add((now << 1) | (occluded ? 1L : 0L));
        }
        if (i < count) OcclusionTargets.markRemainingEntitiesDirty(WORKER_ENTITY_KEYS, i);
    }

    private static void processBeTargets(
            ClientLevel level, ClientChunkCache chunkSource,
            double cx, double cy, double cz, long now) {
        OcclusionTargets.collectDirtyBes(now, WORKER_BE_KEYS, WORKER_BE_BOXES,
            BE_CURR_KEYS, BE_CURR_VALS);
        int count = WORKER_BE_KEYS.size();
        int i = 0;
        for (; i < count && workerRaysBudget > 0; i++) {
            int bi = i * 6;
            boolean occluded = OcclusionRaytracer.isBoxOccluded(level, chunkSource, cx, cy, cz,
                WORKER_BE_BOXES.getDouble(bi), WORKER_BE_BOXES.getDouble(bi + 1),
                WORKER_BE_BOXES.getDouble(bi + 2), WORKER_BE_BOXES.getDouble(bi + 3),
                WORKER_BE_BOXES.getDouble(bi + 4), WORKER_BE_BOXES.getDouble(bi + 5), RAYS_OUT);
            workerRaysBudget -= RAYS_OUT[0];
            BE_CURR_KEYS.add(WORKER_BE_KEYS.getLong(i));
            BE_CURR_VALS.add((now << 1) | (occluded ? 1L : 0L));
        }
        if (i < count) OcclusionTargets.markRemainingBesDirty(WORKER_BE_KEYS, i);
    }
}
