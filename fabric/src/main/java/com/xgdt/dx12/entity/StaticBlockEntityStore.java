package com.xgdt.dx12.entity;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;

/**
 * LRU entry storage and chunk-keyed eviction index for {@link StaticBlockEntityCache}.
 */
final class StaticBlockEntityStore {
    private final Long2ObjectLinkedOpenHashMap<StaticBlockEntityCache.CachedEntry> entries =
        new Long2ObjectLinkedOpenHashMap<>(256);
    private final Long2ObjectOpenHashMap<LongArrayList> chunkIndex = new Long2ObjectOpenHashMap<>(64);

    int size() { return this.entries.size(); }
    int getChunkCount() { return this.chunkIndex.size(); }

    StaticBlockEntityCache.CachedEntry getMatching(
            long posKey, Object blockState, int lightPacked, boolean xmasFlag, int epoch, long frameSerial) {
        StaticBlockEntityCache.CachedEntry entry = this.entries.get(posKey);
        if (entry == null) {
            return null;
        }
        if (entry.matches(blockState, lightPacked, xmasFlag, epoch)) {
            this.entries.getAndMoveToLast(posKey);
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

    boolean put(long posKey, int wx, int wy, int wz, Object blockState,
                int lightPacked, boolean xmasFlag, int epoch,
                byte[] records, int[] passes, int partCount, long frameSerial) {
        if (partCount <= 0 || records == null || passes == null
                || records.length < partCount * StaticBlockEntityCache.PART_BYTES || passes.length < partCount) {
            return false;
        }
        StaticBlockEntityCache.CachedEntry existing = this.entries.get(posKey);
        if (existing == null && this.entries.size() >= StaticBlockEntityCache.MAX_ENTRIES) {
            return false;
        }
        StaticBlockEntityCache.CachedEntry entry = new StaticBlockEntityCache.CachedEntry(
            posKey, wx, wy, wz, blockState, lightPacked, xmasFlag, epoch, records, passes, partCount);
        entry.lastAccessFrame = frameSerial;
        this.entries.putAndMoveToLast(posKey, entry);
        if (existing == null) {
            long chunkKey = StaticBlockEntityCache.packChunkKey(wx >> 4, wz >> 4);
            LongArrayList list = this.chunkIndex.get(chunkKey);
            if (list == null) {
                list = new LongArrayList(4);
                this.chunkIndex.put(chunkKey, list);
            }
            list.add(posKey);
        }
        return true;
    }

    boolean invalidate(long posKey) {
        StaticBlockEntityCache.CachedEntry removed = this.entries.remove(posKey);
        if (removed == null) {
            return false;
        }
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
            if (this.entries.remove(list.getLong(i)) != null) {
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
        removeFromChunkIndex(removed);
        return true;
    }

    void clear() {
        this.entries.clear();
        this.chunkIndex.clear();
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
