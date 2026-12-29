package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuBlockEntitiesNative;
import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * Terrain-like per-16x16x16 chunk section batch for static closed block entities
 * (chests, double chests, ender chests, trapped chests, copper chests, shulker boxes, etc.).
 *
 * <p>Packs all static part records in a section into a single contiguous byte buffer in
 * section-origin-relative coordinates so an entire section (hundreds or thousands of chests/shulkers)
 * is emitted in ONE bulk {@code ByteBuffer.put} copy per frame instead of per-block-entity emission.
 */
final class StaticBlockEntitySectionBatch {
    final long sectionKey;
    final int ox, oy, oz;
    final ArrayList<StaticBlockEntityCache.CachedEntry> entries = new ArrayList<>(16);

    boolean dirty = true;
    boolean uploadedNative = false;
    boolean nativeRegistered = false;
    boolean uploadedToBeEngine = false;
    final StaticBeSectionVerify.SectionState skipState = new StaticBeSectionVerify.SectionState();
    int uniformPass = -1;
    private static ByteBuffer uploadScratch;
    private static ByteBuffer beUploadScratch;
    byte[] packedRecords;
    int[] passes;
    float[] baseTx, baseTy, baseTz;
    int partCount;
    int beCount;
    long lastEmitFrame = -1L;
    float minX, minY, minZ, maxX, maxY, maxZ;

    StaticBlockEntitySectionBatch(long sectionKey, int sx, int sy, int sz) {
        this.sectionKey = sectionKey;
        this.ox = sx << 4;
        this.oy = sy << 4;
        this.oz = sz << 4;
    }

    void addEntry(StaticBlockEntityCache.CachedEntry entry) {
        this.entries.add(entry);
        this.dirty = true;
        this.uploadedNative = false;
        this.skipState.invalidate();
    }

    void removeEntry(StaticBlockEntityCache.CachedEntry entry) {
        int idx = this.entries.indexOf(entry);
        if (idx >= 0) {
            int last = this.entries.size() - 1;
            if (idx != last) {
                this.entries.set(idx, this.entries.get(last));
            }
            this.entries.remove(last);
            this.dirty = true;
            this.uploadedNative = false;
            this.skipState.invalidate();
        }
    }

    boolean isEmpty() {
        return this.entries.isEmpty();
    }

    void markDirty() {
        this.dirty = true;
        this.uploadedNative = false;
        this.skipState.invalidate();
    }

    boolean ensureNativeUploaded(GpuEntityManager mgr) {
        if (this.uploadedNative && !this.dirty) {
            return true;
        }
        if (!rebuildIfDirty()) {
            unregisterNativeIfNeeded();
            return false;
        }
        if (this.uniformPass < 0 || this.partCount <= 0 || this.packedRecords == null
                || !mgr.isInitialized()) {
            unregisterNativeIfNeeded();
            return false;
        }
        if (GpuBeConfig.ENABLED && mgr.isBeEngineReady()) {
            if (tryUploadBeEngine(mgr)) {
                return true;
            }
        }
        if (!Dx12GpuEntitiesNative.isLibraryLoaded()) {
            unregisterNativeIfNeeded();
            return false;
        }
        if (this.nativeRegistered && this.uploadedToBeEngine) {
            Dx12GpuBlockEntitiesNative.removeSection(this.sectionKey);
            this.nativeRegistered = false;
            this.uploadedToBeEngine = false;
        }
        int needed = this.partCount * StaticBlockEntityCache.PART_BYTES;
        if (uploadScratch == null || uploadScratch.capacity() < needed) {
            int cap = Math.max(needed, 64 * StaticBlockEntityCache.PART_BYTES);
            uploadScratch = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
        }
        uploadScratch.clear();
        uploadScratch.put(this.packedRecords, 0, needed);
        if (Dx12GpuEntitiesNative.uploadStaticSection(
                this.sectionKey, this.ox, this.oy, this.oz, this.uniformPass,
                uploadScratch, 0, this.partCount)) {
            mgr.markStaticPendingUpload();
            this.uploadedNative = true;
            this.nativeRegistered = true;
            this.uploadedToBeEngine = false;
            return true;
        }
        unregisterNativeIfNeeded();
        return false;
    }

    private boolean tryUploadBeEngine(GpuEntityManager mgr) {
        int needed = this.partCount * GpuBePalette.INSTANCE_BYTES;
        if (beUploadScratch == null || beUploadScratch.capacity() < needed) {
            int cap = Math.max(needed, 64 * GpuBePalette.INSTANCE_BYTES);
            beUploadScratch = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
        }
        GpuBePalette palette = GpuBePalette.getInstance();
        if (!palette.packFrom96B(this.packedRecords, this.partCount, beUploadScratch)) {
            return false;
        }
        if (!palette.syncToNative()) {
            return false;
        }
        if (this.nativeRegistered && !this.uploadedToBeEngine && Dx12GpuEntitiesNative.isLibraryLoaded()) {
            Dx12GpuEntitiesNative.removeStaticSection(this.sectionKey);
            this.nativeRegistered = false;
        }
        float localMinX = (this.minX - this.ox) - 0.125f;
        float localMinY = (this.minY - this.oy);
        float localMinZ = (this.minZ - this.oz) - 0.125f;
        float localMaxX = (this.maxX - this.ox) + 0.125f;
        float localMaxY = (this.maxY - this.oy) + 0.125f;
        float localMaxZ = (this.maxZ - this.oz) + 0.125f;
        if (!Dx12GpuBlockEntitiesNative.uploadSection(
                this.sectionKey, this.ox, this.oy, this.oz, this.uniformPass,
                localMinX, localMinY, localMinZ, localMaxX, localMaxY, localMaxZ,
                beUploadScratch, 0, this.partCount)) {
            return false;
        }
        mgr.markStaticPendingUpload();
        this.uploadedNative = true;
        this.nativeRegistered = true;
        this.uploadedToBeEngine = true;
        return true;
    }

    private void unregisterNativeIfNeeded() {
        if (this.nativeRegistered) {
            if (this.uploadedToBeEngine) {
                if (Dx12GpuBlockEntitiesNative.isLibraryLoaded()) {
                    Dx12GpuBlockEntitiesNative.removeSection(this.sectionKey);
                }
            } else if (Dx12GpuEntitiesNative.isLibraryLoaded()) {
                Dx12GpuEntitiesNative.removeStaticSection(this.sectionKey);
            }
        }
        this.nativeRegistered = false;
        this.uploadedNative = false;
        this.uploadedToBeEngine = false;
    }

    boolean rebuildIfDirty() {
        if (!this.dirty) {
            return this.partCount > 0;
        }
        this.dirty = false;
        int totalParts = 0;
        int validBes = 0;
        int uPass = -2;
        float loX = Float.POSITIVE_INFINITY, loY = Float.POSITIVE_INFINITY, loZ = Float.POSITIVE_INFINITY;
        float hiX = Float.NEGATIVE_INFINITY, hiY = Float.NEGATIVE_INFINITY, hiZ = Float.NEGATIVE_INFINITY;

        for (int i = this.entries.size() - 1; i >= 0; i--) {
            StaticBlockEntityCache.CachedEntry e = this.entries.get(i);
            if (!e.valid || e.partCount <= 0 || e.records == null) {
                int last = this.entries.size() - 1;
                if (i != last) this.entries.set(i, this.entries.get(last));
                this.entries.remove(last);
                continue;
            }
            totalParts += e.partCount;
            validBes++;
            if (uPass == -2) {
                uPass = e.uniformPass;
            } else if (uPass != e.uniformPass) {
                uPass = -1;
            }
            float x = e.wx, y = e.wy, z = e.wz;
            if (x < loX) loX = x;
            if (y < loY) loY = y;
            if (z < loZ) loZ = z;
            if (x + 1.0f > hiX) hiX = x + 1.0f;
            if (y + 1.0f > hiY) hiY = y + 1.0f;
            if (z + 1.0f > hiZ) hiZ = z + 1.0f;
        }

        if (totalParts <= 0) {
            this.partCount = 0;
            this.beCount = 0;
            this.uniformPass = -1;
            return false;
        }

        int partBytes = StaticBlockEntityCache.PART_BYTES;
        int neededBytes = totalParts * partBytes;
        if (this.packedRecords == null || this.packedRecords.length < neededBytes) {
            int newBytes = Math.max(neededBytes, this.packedRecords == null ? 64 * partBytes : this.packedRecords.length * 2);
            this.packedRecords = new byte[newBytes];
        }
        if (this.baseTx == null || this.baseTx.length < totalParts) {
            int newCap = Math.max(totalParts, this.baseTx == null ? 64 : this.baseTx.length * 2);
            this.baseTx = new float[newCap];
            this.baseTy = new float[newCap];
            this.baseTz = new float[newCap];
        }
        if (uPass < 0) {
            if (this.passes == null || this.passes.length < totalParts) {
                int newCap = Math.max(totalParts, this.passes == null ? 64 : this.passes.length * 2);
                this.passes = new int[newCap];
            }
        }

        int cursor = 0;
        for (int ei = 0, en = this.entries.size(); ei < en; ei++) {
            StaticBlockEntityCache.CachedEntry e = this.entries.get(ei);
            int pc = e.partCount;
            float rx = e.wx - this.ox;
            float ry = e.wy - this.oy;
            float rz = e.wz - this.oz;
            System.arraycopy(e.records, 0, this.packedRecords, cursor * partBytes, pc * partBytes);
            for (int p = 0; p < pc; p++) {
                int outIdx = cursor + p;
                float tx = e.baseTx[p] + rx;
                float ty = e.baseTy[p] + ry;
                float tz = e.baseTz[p] + rz;
                this.baseTx[outIdx] = tx;
                this.baseTy[outIdx] = ty;
                this.baseTz[outIdx] = tz;
                int baseOff = outIdx * partBytes;
                StaticBlockEntityCache.putFloatLE(this.packedRecords, baseOff + StaticBlockEntityCache.OFF_M03, tx);
                StaticBlockEntityCache.putFloatLE(this.packedRecords, baseOff + StaticBlockEntityCache.OFF_M13, ty);
                StaticBlockEntityCache.putFloatLE(this.packedRecords, baseOff + StaticBlockEntityCache.OFF_M23, tz);
                if (uPass < 0) {
                    this.passes[outIdx] = e.passes[p];
                }
            }
            cursor += pc;
        }

        this.partCount = totalParts;
        this.beCount = validBes;
        this.uniformPass = uPass;
        this.minX = loX;
        this.minY = loY;
        this.minZ = loZ;
        this.maxX = hiX;
        this.maxY = hiY;
        this.maxZ = hiZ;
        return true;
    }

    void reset() {
        unregisterNativeIfNeeded();
        this.entries.clear();
        this.partCount = 0;
        this.beCount = 0;
        this.uniformPass = -1;
        this.dirty = true;
        this.skipState.invalidate();
        this.lastEmitFrame = -1L;
        if (this.packedRecords != null && this.packedRecords.length > 512 * 1024) {
            this.packedRecords = null;
        }
        if (this.passes != null && this.passes.length > 8192) {
            this.passes = null;
        }
        if (this.baseTx != null && this.baseTx.length > 8192) {
            this.baseTx = null;
            this.baseTy = null;
            this.baseTz = null;
        }
    }

    static long packSectionKey(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFL) << 42) | (((long) sy & 0xFFL) << 34) | (((long) sz & 0x3FFFFFL) << 12);
    }

    void trimUnused() {
        if (this.packedRecords != null && this.partCount > 0) {
            int used = this.partCount * StaticBlockEntityCache.PART_BYTES;
            if (this.packedRecords.length > used * 4) {
                this.packedRecords = Arrays.copyOf(this.packedRecords, used);
            }
        }
    }
}
