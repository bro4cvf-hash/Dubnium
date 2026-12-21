package com.xgdt.dx12.cull;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;

/**
 * Pooled target AABB maps, lock guarding, dirty collection, and pressure eviction
 * for {@link OcclusionCuller}. Lock order: always {@code SNAPSHOT_LOCK} before {@code TARGETS_LOCK}.
 */
final class OcclusionTargets {
    private static final double AABB_EXPAND = 0.25; // safety margin around entity/BE bounds
    private static final int MAX_CACHE_ENTRIES = Math.max(1024, Integer.getInteger("dx12.occlusionMaxCache", 32768));
    private static final int PRESSURE_THRESHOLD = (MAX_CACHE_ENTRIES * 85) / 100;
    private static final long EVICT_UNUSED_MS = 5000L;
    private static final long PRESSURE_EVICT_MS = 1000L;

    static final class AabbEntry {
        volatile int version; // even = stable, odd = update in progress
        volatile boolean dirty;
        double minX, minY, minZ;
        double maxX, maxY, maxZ;
        volatile long lastRequestedMs;

        AabbEntry(double minX, double minY, double minZ,
                  double maxX, double maxY, double maxZ, long now) {
            this.minX = minX; this.minY = minY; this.minZ = minZ;
            this.maxX = maxX; this.maxY = maxY; this.maxZ = maxZ;
            this.lastRequestedMs = now;
            this.dirty = true;
            this.version = 0;
        }

        void update(double minX, double minY, double minZ,
                    double maxX, double maxY, double maxZ, long now) {
            int v = this.version;
            this.version = v + 1;
            this.minX = minX; this.minY = minY; this.minZ = minZ;
            this.maxX = maxX; this.maxY = maxY; this.maxZ = maxZ;
            this.lastRequestedMs = now;
            this.version = v + 2;
            this.dirty = true;
        }
    }

    private static final ReentrantLock TARGETS_LOCK = new ReentrantLock();
    /** Primitive pooled AABB maps (zero Integer/Long boxing; never held during raytracing). */
    private static final Int2ObjectOpenHashMap<AabbEntry> ENTITY_TARGETS = new Int2ObjectOpenHashMap<>(512);
    private static final Long2ObjectOpenHashMap<AabbEntry> BE_TARGETS = new Long2ObjectOpenHashMap<>(1024);

    private OcclusionTargets() {}

    static boolean tryUpdateEntityTarget(int id, AABB box, long now) {
        if (!TARGETS_LOCK.tryLock()) {
            return false;
        }
        try {
            AabbEntry existing = ENTITY_TARGETS.get(id);
            if (existing != null) {
                existing.update(
                    box.minX - AABB_EXPAND, box.minY - AABB_EXPAND, box.minZ - AABB_EXPAND,
                    box.maxX + AABB_EXPAND, box.maxY + AABB_EXPAND, box.maxZ + AABB_EXPAND, now);
                return true;
            }
            if (ENTITY_TARGETS.size() < MAX_CACHE_ENTRIES) {
                ENTITY_TARGETS.put(id, new AabbEntry(
                    box.minX - AABB_EXPAND, box.minY - AABB_EXPAND, box.minZ - AABB_EXPAND,
                    box.maxX + AABB_EXPAND, box.maxY + AABB_EXPAND, box.maxZ + AABB_EXPAND, now));
                return true;
            }
            return false;
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static boolean tryUpdateBeTarget(long key, BlockPos pos, long now) {
        if (!TARGETS_LOCK.tryLock()) {
            return false;
        }
        try {
            AabbEntry existing = BE_TARGETS.get(key);
            if (existing != null) {
                existing.lastRequestedMs = now;
                existing.dirty = true;
                return true;
            }
            if (BE_TARGETS.size() < MAX_CACHE_ENTRIES) {
                BE_TARGETS.put(key, new AabbEntry(
                    pos.getX() - AABB_EXPAND, pos.getY() - AABB_EXPAND, pos.getZ() - AABB_EXPAND,
                    pos.getX() + 1.0 + AABB_EXPAND, pos.getY() + 1.0 + AABB_EXPAND, pos.getZ() + 1.0 + AABB_EXPAND, now));
                return true;
            }
            return false;
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static boolean isEmpty() {
        TARGETS_LOCK.lock();
        try {
            return ENTITY_TARGETS.isEmpty() && BE_TARGETS.isEmpty();
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static void clear() {
        TARGETS_LOCK.lock();
        try {
            ENTITY_TARGETS.clear();
            BE_TARGETS.clear();
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static void collectDirtyEntities(
            long now, IntArrayList outKeys, DoubleArrayList outBoxes,
            IntArrayList evictedKeys, LongArrayList evictedVals) {
        outKeys.clear();
        outBoxes.clear();
        TARGETS_LOCK.lock();
        try {
            ObjectIterator<Int2ObjectMap.Entry<AabbEntry>> it =
                ENTITY_TARGETS.int2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Int2ObjectMap.Entry<AabbEntry> entry = it.next();
                AabbEntry ae = entry.getValue();
                if (!ae.dirty) continue;
                int key = entry.getIntKey();
                if ((now - ae.lastRequestedMs) > EVICT_UNUSED_MS) {
                    it.remove();
                    evictedKeys.add(key);
                    evictedVals.add(0L);
                    continue;
                }
                ae.dirty = false;
                outKeys.add(key);
                outBoxes.add(ae.minX); outBoxes.add(ae.minY); outBoxes.add(ae.minZ);
                outBoxes.add(ae.maxX); outBoxes.add(ae.maxY); outBoxes.add(ae.maxZ);
            }
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static void collectDirtyBes(
            long now, LongArrayList outKeys, DoubleArrayList outBoxes,
            LongArrayList evictedKeys, LongArrayList evictedVals) {
        outKeys.clear();
        outBoxes.clear();
        TARGETS_LOCK.lock();
        try {
            ObjectIterator<Long2ObjectMap.Entry<AabbEntry>> it =
                BE_TARGETS.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                Long2ObjectMap.Entry<AabbEntry> entry = it.next();
                AabbEntry ae = entry.getValue();
                if (!ae.dirty) continue;
                long key = entry.getLongKey();
                if ((now - ae.lastRequestedMs) > EVICT_UNUSED_MS) {
                    it.remove();
                    evictedKeys.add(key);
                    evictedVals.add(0L);
                    continue;
                }
                ae.dirty = false;
                outKeys.add(key);
                outBoxes.add(ae.minX); outBoxes.add(ae.minY); outBoxes.add(ae.minZ);
                outBoxes.add(ae.maxX); outBoxes.add(ae.maxY); outBoxes.add(ae.maxZ);
            }
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static void markRemainingEntitiesDirty(IntArrayList keys, int startIdx) {
        TARGETS_LOCK.lock();
        try {
            for (int i = startIdx, n = keys.size(); i < n; i++) {
                AabbEntry ae = ENTITY_TARGETS.get(keys.getInt(i));
                if (ae != null) ae.dirty = true;
            }
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static void markRemainingBesDirty(LongArrayList keys, int startIdx) {
        TARGETS_LOCK.lock();
        try {
            for (int i = startIdx, n = keys.size(); i < n; i++) {
                AabbEntry ae = BE_TARGETS.get(keys.getLong(i));
                if (ae != null) ae.dirty = true;
            }
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    static boolean pruneAndEvictIfDue(
            long now, boolean regularPrune,
            IntArrayList entityCurrKeys, LongArrayList entityCurrVals,
            LongArrayList beCurrKeys, LongArrayList beCurrVals) {
        TARGETS_LOCK.lock();
        try {
            boolean entityPressure = ENTITY_TARGETS.size() > PRESSURE_THRESHOLD;
            boolean bePressure = BE_TARGETS.size() > PRESSURE_THRESHOLD;
            if (!regularPrune && !entityPressure && !bePressure) {
                return false;
            }
            if (entityPressure) {
                evictEntityUnderPressureLocked(now, entityCurrKeys, entityCurrVals);
            } else if (regularPrune) {
                pruneEntityTargetsLocked(now, EVICT_UNUSED_MS, entityCurrKeys, entityCurrVals);
            }
            if (bePressure) {
                evictBeUnderPressureLocked(now, beCurrKeys, beCurrVals);
            } else if (regularPrune) {
                pruneBeTargetsLocked(now, EVICT_UNUSED_MS, beCurrKeys, beCurrVals);
            }
            return regularPrune;
        } finally {
            TARGETS_LOCK.unlock();
        }
    }

    private static void pruneEntityTargetsLocked(long now, long maxAgeMs, IntArrayList ck, LongArrayList cv) {
        ObjectIterator<Int2ObjectMap.Entry<AabbEntry>> it = ENTITY_TARGETS.int2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Int2ObjectMap.Entry<AabbEntry> e = it.next();
            if ((now - e.getValue().lastRequestedMs) > maxAgeMs) {
                ck.add(e.getIntKey()); cv.add(0L); it.remove();
            }
        }
    }

    private static void pruneBeTargetsLocked(long now, long maxAgeMs, LongArrayList ck, LongArrayList cv) {
        ObjectIterator<Long2ObjectMap.Entry<AabbEntry>> it = BE_TARGETS.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<AabbEntry> e = it.next();
            if ((now - e.getValue().lastRequestedMs) > maxAgeMs) {
                ck.add(e.getLongKey()); cv.add(0L); it.remove();
            }
        }
    }

    private static void evictEntityUnderPressureLocked(long now, IntArrayList ck, LongArrayList cv) {
        pruneEntityTargetsLocked(now, PRESSURE_EVICT_MS, ck, cv);
        if (ENTITY_TARGETS.size() < MAX_CACHE_ENTRIES) return;
        for (long cutoff : new long[] {500L, 250L, 100L, 50L, 0L}) {
            if (ENTITY_TARGETS.size() <= PRESSURE_THRESHOLD) return;
            ObjectIterator<Int2ObjectMap.Entry<AabbEntry>> it = ENTITY_TARGETS.int2ObjectEntrySet().fastIterator();
            while (it.hasNext() && ENTITY_TARGETS.size() > PRESSURE_THRESHOLD) {
                Int2ObjectMap.Entry<AabbEntry> e = it.next();
                if ((now - e.getValue().lastRequestedMs) >= cutoff) {
                    ck.add(e.getIntKey()); cv.add(0L); it.remove();
                }
            }
        }
    }

    private static void evictBeUnderPressureLocked(long now, LongArrayList ck, LongArrayList cv) {
        pruneBeTargetsLocked(now, PRESSURE_EVICT_MS, ck, cv);
        if (BE_TARGETS.size() < MAX_CACHE_ENTRIES) return;
        for (long cutoff : new long[] {500L, 250L, 100L, 50L, 0L}) {
            if (BE_TARGETS.size() <= PRESSURE_THRESHOLD) return;
            ObjectIterator<Long2ObjectMap.Entry<AabbEntry>> it = BE_TARGETS.long2ObjectEntrySet().fastIterator();
            while (it.hasNext() && BE_TARGETS.size() > PRESSURE_THRESHOLD) {
                Long2ObjectMap.Entry<AabbEntry> e = it.next();
                if ((now - e.getValue().lastRequestedMs) >= cutoff) {
                    ck.add(e.getLongKey()); cv.add(0L); it.remove();
                }
            }
        }
    }
}
