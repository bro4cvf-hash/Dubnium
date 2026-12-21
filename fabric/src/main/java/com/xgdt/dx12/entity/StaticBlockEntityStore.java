package com.xgdt.dx12.entity;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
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

    private int storeEpoch = 1;

    int size() { return this.entries.size(); }
    int getChunkCount() { return this.chunkIndex.size(); }
    int getStoreEpoch() { return this.storeEpoch; }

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
            existing.markInvalid();
        }
        entry.lastAccessFrame = frameSerial;
        this.entries.putAndMoveToLast(entry.posKey, entry);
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
        removed.markInvalid();
        removeFromChunkIndex(removed);
        return true;
    }

    void clear() {
        this.storeEpoch++;
        for (StaticBlockEntityCache.CachedEntry e : this.entries.values()) {
            e.markInvalid();
        }
        this.entries.clear();
        this.chunkIndex.clear();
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
        m.put("hits", hits);
        m.put("misses", misses);
        m.put("captures", captures);
        m.put("emittedParts", emittedParts);
        return m;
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
