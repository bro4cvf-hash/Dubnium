package com.xgdt.dx12.entity;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * LRU entry storage and chunk-keyed eviction index for {@link StaticBlockEntityCache}.
 */
final class StaticBlockEntityStore {
    private final Long2ObjectLinkedOpenHashMap<StaticBlockEntityCache.CachedEntry> entries =
        new Long2ObjectLinkedOpenHashMap<>(256);
    private final Long2ObjectOpenHashMap<LongArrayList> chunkIndex = new Long2ObjectOpenHashMap<>(64);
    private final Long2ObjectOpenHashMap<StaticBlockEntitySectionBatch> sectionBatches = new Long2ObjectOpenHashMap<>(64);
    private final ConcurrentLinkedQueue<StaticBlockEntityCache.CachedEntry> pendingRemovals = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> pendingRemovedPosKeys = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> pendingEvictChunks = new ConcurrentLinkedQueue<>();
    private final LongOpenHashSet dirtySectionKeys = new LongOpenHashSet();

    private int storeEpoch = 1;

    int size() { return this.entries.size(); } int getChunkCount() { return this.chunkIndex.size(); }
    int getSectionCount() { return this.sectionBatches.size(); } int getStoreEpoch() { return this.storeEpoch; }
    StaticBlockEntitySectionBatch getSectionBatch(long key) { return this.sectionBatches.get(key); }
    void invalidateSectionSkipForChunk(int cx, int cz) { for (StaticBlockEntitySectionBatch b : this.sectionBatches.values()) if ((b.ox >> 4) == cx && (b.oz >> 4) == cz) b.skipState.invalidate(); }

    StaticBlockEntityCache.CachedEntry getMatching(
            long posKey, Object blockState, int lightPacked, boolean xmasFlag, int epoch, long frameSerial) {
        StaticBlockEntityCache.CachedEntry entry = this.entries.get(posKey);
        if (entry == null) {
            return null;
        }
        if (entry.matches(blockState, lightPacked, xmasFlag, epoch)) {
            if (this.entries.size() >= StaticBlockEntityCache.MAX_ENTRIES - 256) {
                this.entries.getAndMoveToLast(posKey);
            }
            entry.lastAccessFrame = frameSerial;
            return entry;
        }
        invalidate(posKey);
        return null;
    }

    void ensureCapacityFor(long posKey) {
        if (!this.entries.containsKey(posKey) && this.entries.size() >= StaticBlockEntityCache.MAX_ENTRIES) {
            evictOldestEntry();
        }
    }

    StaticBlockEntityCache.CachedEntry putEntry(StaticBlockEntityCache.CachedEntry entry, long frameSerial) {
        if (entry == null || entry.partCount <= 0 || entry.records == null || entry.passes == null
                || entry.records.length < entry.partCount * StaticBlockEntityCache.PART_BYTES
                || entry.passes.length < entry.partCount) {
            return null;
        }
        StaticBlockEntityCache.CachedEntry existing = this.entries.get(entry.posKey);
        if (existing == null && this.entries.size() >= StaticBlockEntityCache.MAX_ENTRIES) {
            return null;
        }
        if (existing != null) {
            detachFromSectionBatch(existing);
            existing.markInvalid();
        }
        entry.lastAccessFrame = frameSerial;
        this.entries.putAndMoveToLast(entry.posKey, entry);
        attachToSectionBatch(entry);
        if (existing == null) {
            long chunkKey = StaticBlockEntityCache.packChunkKey(entry.wx >> 4, entry.wz >> 4);
            LongArrayList list = this.chunkIndex.get(chunkKey);
            if (list == null) {
                list = new LongArrayList(4);
                this.chunkIndex.put(chunkKey, list);
            }
            list.add(entry.posKey);
        }
        return entry;
    }

    boolean invalidate(long posKey) {
        StaticBlockEntityCache.CachedEntry removed = this.entries.remove(posKey);
        if (removed == null) {
            return false;
        }
        detachFromSectionBatch(removed);
        removed.markInvalid();
        removeFromChunkIndex(removed);
        return true;
    }

    int evictChunk(int chunkX, int chunkZ) {
        LongArrayList list = this.chunkIndex.remove(StaticBlockEntityCache.packChunkKey(chunkX, chunkZ));
        if (list == null || list.isEmpty()) {
            return 0;
        }
        int evicted = 0;
        for (int i = 0, n = list.size(); i < n; i++) {
            StaticBlockEntityCache.CachedEntry removed = this.entries.remove(list.getLong(i));
            if (removed != null) {
                detachFromSectionBatch(removed);
                removed.markInvalid();
                evicted++;
            }
        }
        return evicted;
    }

    boolean evictOldestEntry() {
        StaticBlockEntityCache.CachedEntry removed = this.entries.isEmpty() ? null : this.entries.removeFirst();
        if (removed == null) {
            return false;
        }
        detachFromSectionBatch(removed);
        removed.markInvalid();
        removeFromChunkIndex(removed);
        return true;
    }

    void clear() {
        this.storeEpoch++;
        this.pendingRemovals.clear();
        this.pendingRemovedPosKeys.clear();
        this.pendingEvictChunks.clear();
        this.dirtySectionKeys.clear();
        for (StaticBlockEntityCache.CachedEntry e : this.entries.values()) {
            e.markInvalid();
        }
        this.entries.clear();
        this.chunkIndex.clear();
        for (StaticBlockEntitySectionBatch b : this.sectionBatches.values()) {
            b.reset();
        }
        if (!this.sectionBatches.isEmpty()) {
            GpuEntityManager.getInstance().clearStaticSections();
        } else {
            GpuBePalette.getInstance().clear();
        }
        this.sectionBatches.clear();
    }

    void enqueueRemoval(StaticBlockEntityCache.CachedEntry entry) {
        if (entry != null) {
            entry.markInvalid();
            this.pendingRemovals.add(entry);
        }
    }

    void enqueueRemovedPos(long posKey) {
        this.pendingRemovedPosKeys.add(posKey);
    }

    void enqueueEvictChunk(int chunkX, int chunkZ) {
        this.pendingEvictChunks.add(StaticBlockEntityCache.packChunkKey(chunkX, chunkZ));
    }

    void drainPendingRemovals() {
        Long chunkKey;
        while ((chunkKey = this.pendingEvictChunks.poll()) != null) {
            long ck = chunkKey;
            evictChunk((int) (ck >>> 32), (int) ck);
        }
        Long posKey;
        while ((posKey = this.pendingRemovedPosKeys.poll()) != null) {
            invalidate(posKey);
        }
        StaticBlockEntityCache.CachedEntry rem;
        while ((rem = this.pendingRemovals.poll()) != null) {
            if (rem.storeEpoch != this.storeEpoch) continue;
            StaticBlockEntityCache.CachedEntry cur = this.entries.get(rem.posKey);
            if (cur == rem) {
                this.entries.remove(rem.posKey);
                detachFromSectionBatch(rem);
                removeFromChunkIndex(rem);
            } else if (rem.sectionBatch != null) {
                detachFromSectionBatch(rem);
            }
        }
    }

    void flushPendingNativeSync(GpuEntityManager mgr, Level level) {
        drainPendingRemovals();
        if (level != null && !this.chunkIndex.isEmpty()) {
            LongArrayList unloaded = null;
            var cs = level.getChunkSource();
            var cit = this.chunkIndex.keySet().iterator();
            while (cit.hasNext()) {
                long ck = cit.nextLong();
                if (cs.getChunkNow((int) (ck >>> 32), (int) ck) == null) {
                    if (unloaded == null) unloaded = new LongArrayList(4);
                    unloaded.add(ck);
                }
            }
            if (unloaded != null) {
                for (int i = 0, n = unloaded.size(); i < n; i++) {
                    long ck = unloaded.getLong(i);
                    evictChunk((int) (ck >>> 32), (int) ck);
                }
            }
        }
        if (this.sectionBatches.isEmpty()) {
            this.dirtySectionKeys.clear();
            mgr.clearStaticSections();
            return;
        }
        if (this.dirtySectionKeys.isEmpty()) return;
        var it = this.dirtySectionKeys.iterator();
        while (it.hasNext()) {
            long secKey = it.nextLong();
            it.remove();
            StaticBlockEntitySectionBatch batch = this.sectionBatches.get(secKey);
            if (batch != null) {
                batch.ensureNativeUploaded(mgr);
            }
        }
    }

    private void attachToSectionBatch(StaticBlockEntityCache.CachedEntry entry) {
        int sx = entry.wx >> 4, sy = entry.wy >> 4, sz = entry.wz >> 4;
        long secKey = StaticBlockEntitySectionBatch.packSectionKey(sx, sy, sz);
        StaticBlockEntitySectionBatch batch = this.sectionBatches.get(secKey);
        if (batch == null) {
            batch = new StaticBlockEntitySectionBatch(secKey, sx, sy, sz);
            this.sectionBatches.put(secKey, batch);
        }
        entry.sectionBatch = batch;
        batch.addEntry(entry);
        this.dirtySectionKeys.add(secKey);
    }

    private void detachFromSectionBatch(StaticBlockEntityCache.CachedEntry entry) {
        StaticBlockEntitySectionBatch batch = entry.sectionBatch;
        if (batch == null) return;
        entry.sectionBatch = null;
        batch.removeEntry(entry);
        if (batch.isEmpty()) {
            this.dirtySectionKeys.remove(batch.sectionKey);
            this.sectionBatches.remove(batch.sectionKey);
            batch.reset();
        } else {
            this.dirtySectionKeys.add(batch.sectionKey);
        }
    }

    boolean recheckEntryLight(
            StaticBlockEntityCache.CachedEntry e, Level level, BlockPos pos,
            boolean fastLight, LongToIntFunction genFn) {
        int l = BlockEntityLightCache.getLightCoordsCached(level, pos);
        if (e.neighborChest instanceof BlockEntity nBe) {
            l = LightCoordsUtil.max(l, BlockEntityLightCache.getLightCoordsCached(level, nBe.getBlockPos()));
        }
        if (l == e.lightPacked && fastLight) {
            e.selfLightGen = genFn.applyAsInt(e.selfSectionKey);
            if (e.neighborChest != null) e.neighborLightGen = genFn.applyAsInt(e.neighborSectionKey);
            return true;
        }
        return false;
    }

    Map<String, Object> snapshotStats(long hits, long misses, long captures, long emittedParts) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("size", this.entries.size());
        m.put("chunks", this.chunkIndex.size());
        m.put("sections", this.sectionBatches.size());
        m.put("hits", hits);
        m.put("misses", misses);
        m.put("captures", captures);
        m.put("emittedParts", emittedParts);
        if (!this.entries.isEmpty()) {
            StaticBlockEntityCache.CachedEntry e = this.entries.values().iterator().next();
            if (e != null && e.records != null && e.records.length >= StaticBlockEntityCache.PART_BYTES) {
                byte[] r = e.records;
                m.put("samplePos", e.wx + "," + e.wy + "," + e.wz);
                m.put("samplePass", e.uniformPass);
                m.put("sampleParts", e.partCount);
                m.put("sampleTx", e.baseTx[0] + "," + e.baseTy[0] + "," + e.baseTz[0]);
                m.put("sampleTint", String.format("0x%08X", readIntLE(r, 48)));
                m.put("sampleSkin", readIntLE(r, 56));
                m.put("sampleFlags", String.format("0x%X", readIntLE(r, 60)));
                m.put("sampleIdxCount", readIntLE(r, 68));
                m.put("sampleUv", StaticBlockEntityCache.getFloatLE(r, 76) + ","
                    + StaticBlockEntityCache.getFloatLE(r, 80) + ","
                    + StaticBlockEntityCache.getFloatLE(r, 84) + ","
                    + StaticBlockEntityCache.getFloatLE(r, 88));
            }
        }
        StringBuilder dbg = new StringBuilder();
        int shown = 0;
        for (StaticBlockEntityCache.CachedEntry e : this.entries.values()) {
            if (shown++ >= 16) break;
            dbg.append(e.wx).append(',').append(e.wy).append(',').append(e.wz)
                .append(":tag").append(e.modelTypeTag).append(":p").append(e.partCount).append(":u").append(e.uniformPass);
            for (int pi = 0; pi < e.partCount && pi < 4; pi++) {
                int b = pi * StaticBlockEntityCache.PART_BYTES;
                dbg.append(" [p").append(pi).append(" m=");
                for (int k = 0; k < 12; k++) dbg.append(k > 0 ? "," : "").append(StaticBlockEntityCache.getFloatLE(e.records, b + k * 4));
                dbg.append(" sk=").append(readIntLE(e.records, b + 56)).append(" fl=").append(readIntLE(e.records, b + 60))
                    .append(" bi=").append(readIntLE(e.records, b + 64)).append(" ic=").append(readIntLE(e.records, b + 68))
                    .append(" bv=").append(readIntLE(e.records, b + 72)).append(" lt=").append(readIntLE(e.records, b + 52))
                    .append(" uv=").append(StaticBlockEntityCache.getFloatLE(e.records, b + 76)).append(',').append(StaticBlockEntityCache.getFloatLE(e.records, b + 80))
                    .append(',').append(StaticBlockEntityCache.getFloatLE(e.records, b + 84)).append(',').append(StaticBlockEntityCache.getFloatLE(e.records, b + 88))
                    .append(" bias=").append(readIntLE(e.records, b + 92)).append(']');
            }
            dbg.append(';');
        }
        m.put("rowEntries", dbg.toString());
        StringBuilder sb = new StringBuilder();
        for (StaticBlockEntitySectionBatch b : this.sectionBatches.values()) {
            sb.append(b.sectionKey).append(":").append(b.beCount).append("/").append(b.partCount)
                .append("/u").append(b.uniformPass).append("/up").append(b.uploadedNative).append("/d").append(b.dirty).append(";");
        }
        m.put("batches", sb.toString());
        return m;
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private void removeFromChunkIndex(StaticBlockEntityCache.CachedEntry removed) {
        long chunkKey = StaticBlockEntityCache.packChunkKey(removed.wx >> 4, removed.wz >> 4);
        LongArrayList list = this.chunkIndex.get(chunkKey);
        if (list == null) {
            return;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.getLong(i) == removed.posKey) {
                int last = list.size() - 1;
                if (i != last) {
                    list.set(i, list.getLong(last));
                }
                list.removeLong(last);
                break;
            }
        }
        if (list.isEmpty()) {
            this.chunkIndex.remove(chunkKey);
        }
    }
}
