package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared render-thread residency tables, slot free-list, Hi-Z tracking state,
 * and native arena/entry release helpers for {@link GpuTerrainManager}.
 */
final class GpuTerrainResidencyState {
    final ConcurrentHashMap<Long, Integer> residentFlagsByNode = new ConcurrentHashMap<>();
    final Long2ObjectOpenHashMap<GpuTerrainSectionEntry> sections = new Long2ObjectOpenHashMap<>();

    int[] freeSlots = new int[0];
    int freeTop = 0;
    int highWaterSlot = 0;
    int residencyEpoch = 0;
    int maxSections = 0;

    boolean use20ByteVerts = false;
    boolean initAttempted = false;
    boolean initialized = false;
    volatile boolean activeCached = false;

    boolean hizBuiltOnce = false;
    boolean hizDirty = true;
    boolean hizValidForPrevDepth = false;
    boolean twoPhaseHiZSupported = false;
    boolean useTwoPhaseThisFrame = false;
    boolean hasPrevFrame = false;
    int lastHizWidth = 0;
    int lastHizHeight = 0;
    long lastHizDepthHandle = 0L;
    final float[] prevViewProj = new float[16];
    final float[] curViewProj = new float[16];
    double prevCamX = Double.NaN;
    double prevCamY = Double.NaN;
    double prevCamZ = Double.NaN;
    // Always updated in flushAndCull() regardless of Hi-Z state so upload
    // distance prioritization never stalls on cold start or with Hi-Z disabled.
    double uploadCamX = Double.NaN;
    double uploadCamY = Double.NaN;
    double uploadCamZ = Double.NaN;
    String lastInitError = "";

    final ByteBuffer descStaging =
            ByteBuffer.allocateDirect(GpuTerrainConstants.DESC_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    final MemorySegment descStagingSeg = MemorySegment.ofBuffer(descStaging);

    final GpuTerrainGraphVis graphVis = new GpuTerrainGraphVis();

    void resetHiZState() {
        hizBuiltOnce = false;
        hizDirty = true;
        hizValidForPrevDepth = false;
        useTwoPhaseThisFrame = false;
        hasPrevFrame = false;
        lastHizWidth = 0;
        lastHizHeight = 0;
        lastHizDepthHandle = 0L;
        prevCamX = Double.NaN;
    }

    void resetUploadCamera() {
        uploadCamX = Double.NaN;
        uploadCamY = Double.NaN;
        uploadCamZ = Double.NaN;
        graphVis.invalidate();
    }

    void resetFreeList(int count) {
        this.freeTop = count;
        for (int i = 0; i < count; i++) {
            this.freeSlots[i] = count - 1 - i;
        }
    }

    int allocSlot() {
        if (freeTop <= 0) {
            return -1;
        }
        int slot = freeSlots[--freeTop];
        if (slot + 1 > highWaterSlot) {
            highWaterSlot = slot + 1;
        }
        return slot;
    }

    void freeArena(GpuTerrainSectionEntry entry) {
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

    void freeEntry(
            GpuTerrainSectionEntry entry,
            GpuTerrainFadeController fadeController,
            GpuTerrainUploadQueue queue) {
        if (entry.inFadingList) {
            fadeController.removeFadingEntry(entry);
        }
        entry.fadeStartNs = 0L;
        entry.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
        freeArena(entry);
        Dx12GpuTerrainNative.removeSection(entry.slot);
        if (freeTop < freeSlots.length) {
            freeSlots[freeTop++] = entry.slot;
        }
        queue.recycleSectionEntry(entry);
    }

    void freeEntryNoNativeRemove(
            GpuTerrainSectionEntry entry,
            GpuTerrainFadeController fadeController,
            GpuTerrainUploadQueue queue) {
        if (entry.inFadingList) {
            fadeController.removeFadingEntry(entry);
        }
        entry.fadeStartNs = 0L;
        entry.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
        freeArena(entry);
        if (freeTop < freeSlots.length) {
            freeSlots[freeTop++] = entry.slot;
        }
        queue.recycleSectionEntry(entry);
    }

    void updateResidencyAfterUpload(
            long sectionNode,
            GpuTerrainSectionEntry entry,
            boolean isNew,
            boolean coversTranslucent,
            int prevMask) {
        if (isNew) {
            sections.put(sectionNode, entry);
        }
        residentFlagsByNode.put(sectionNode,
                coversTranslucent ? GpuTerrainConstants.BOXED_RESIDENT_FULL : GpuTerrainConstants.BOXED_RESIDENT_OPAQUE);
        int newMask = coversTranslucent
                ? (GpuTerrainConstants.RESIDENT_OPAQUE | GpuTerrainConstants.RESIDENT_TRANSLUCENT)
                : GpuTerrainConstants.RESIDENT_OPAQUE;
        if (isNew || newMask != prevMask) {
            residencyEpoch++;
        }
    }
}
