package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Skin texture slot registry, stale eviction, and deferred close queue for {@link GpuEntityManager}.
 */
final class GpuEntitySkinRegistry {
    private static final int SKIN_EVICT_THRESHOLD = GpuEntityConfig.MAX_SKIN_SLOTS - 64;
    private static final int MAX_SKIN_EVICTIONS_PER_CALL = 8;

    static final class SkinEntry {
        final int slot;
        long lastUsedFrame;

        SkinEntry(int slot, long lastUsedFrame) {
            this.slot = slot;
            this.lastUsedFrame = lastUsedFrame;
        }
    }

    private final Long2ObjectOpenHashMap<SkinEntry> skinTable = new Long2ObjectOpenHashMap<>(256);
    private final Object pendingSkinClosesLock = new Object();
    private final AtomicBoolean hasPendingSkinCloses = new AtomicBoolean(false);
    private LongArrayList pendingSkinCloses = new LongArrayList(16);
    private LongArrayList drainSkinCloses = new LongArrayList(16);

    boolean isEmpty() {
        return this.skinTable.isEmpty();
    }

    void notifyTextureViewClosed(long viewHandle) {
        synchronized (this.pendingSkinClosesLock) {
            this.pendingSkinCloses.add(viewHandle);
            this.hasPendingSkinCloses.set(true);
        }
    }

    boolean drainPendingSkinCloses(boolean initialized) {
        if (!this.hasPendingSkinCloses.get()) {
            return false;
        }
        LongArrayList swap;
        synchronized (this.pendingSkinClosesLock) {
            if (this.pendingSkinCloses.isEmpty()) {
                this.hasPendingSkinCloses.set(false);
                return false;
            }
            swap = this.pendingSkinCloses;
            this.pendingSkinCloses = this.drainSkinCloses;
            this.drainSkinCloses = swap;
            this.hasPendingSkinCloses.set(false);
        }
        boolean epochChanged = false;
        try {
            for (int i = 0, n = swap.size(); i < n; i++) {
                if (onTextureClosed(swap.getLong(i), initialized)) {
                    epochChanged = true;
                }
            }
        } finally {
            swap.clear();
        }
        return epochChanged;
    }

    boolean onTextureClosed(long textureViewHandle, boolean initialized) {
        SkinEntry removed = this.skinTable.remove(textureViewHandle);
        if (removed != null) {
            if (initialized && Dx12GpuEntitiesNative.isReady()) {
                Dx12GpuEntitiesNative.unregisterSkin(removed.slot);
            }
            return true;
        }
        return false;
    }

    /**
     * Registers or refreshes {@code textureViewHandle}.
     * Encodes dirty/epoch side-effects via {@code outFlags[0]}: bit 0 = dirtyUploads, bit 1 = epochChanged.
     */
    int getOrRegisterSkin(long textureViewHandle, long frameSerial, int[] outFlags) {
        SkinEntry entry = this.skinTable.get(textureViewHandle);
        if (entry != null) {
            entry.lastUsedFrame = frameSerial;
            return entry.slot;
        }
        int flags = 0;
        if (this.skinTable.size() >= SKIN_EVICT_THRESHOLD) {
            if (evictStaleSkins(frameSerial)) {
                flags |= 2;
            }
        }
        int slot = Dx12GpuEntitiesNative.registerSkin(textureViewHandle);
        if (slot < 0) {
            if (evictStaleSkins(frameSerial)) {
                flags |= 2;
            }
            slot = Dx12GpuEntitiesNative.registerSkin(textureViewHandle);
            if (slot < 0) {
                outFlags[0] = flags;
                return -1;
            }
        }
        this.skinTable.put(textureViewHandle, new SkinEntry(slot, frameSerial));
        outFlags[0] = flags | 1;
        return slot;
    }

    private boolean evictStaleSkins(long frameSerial) {
        long cutoff = frameSerial - 120L;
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
        return evicted > 0;
    }

    void clear(boolean initialized) {
        if (initialized && Dx12GpuEntitiesNative.isReady()) {
            for (SkinEntry e : this.skinTable.values()) {
                Dx12GpuEntitiesNative.unregisterSkin(e.slot);
            }
        }
        this.skinTable.clear();
        synchronized (this.pendingSkinClosesLock) {
            this.pendingSkinCloses.clear();
        }
    }
}
