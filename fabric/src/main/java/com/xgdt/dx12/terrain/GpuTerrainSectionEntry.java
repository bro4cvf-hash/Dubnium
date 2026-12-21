package com.xgdt.dx12.terrain;

/**
 * Render-thread residency record and async copy promotion record for GPU terrain sections.
 */
final class GpuTerrainSectionEntry {
    int slot;
    int solidVertexStart = -1;
    int solidVertexCount = 0;
    int cutoutVertexStart = -1;
    int cutoutVertexCount = 0;
    int translucentVertexStart = -1;
    int translucentVertexCount = 0;
    boolean coversTranslucent = false;
    long fadeStartNs = 0L;
    int lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
    boolean inFadingList = false;
    byte[] fadeDesc = null;

    GpuTerrainSectionEntry(int slot) {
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
        this.coversTranslucent = false;
        this.fadeStartNs = 0L;
        this.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
        this.inFadingList = false;
    }

    static final class PendingAsyncSection {
        long sectionNode;
        GpuTerrainSectionEntry entry;
        GpuTerrainSectionEntry oldEntryToFree;
        boolean isNew;
        int prevMask;
        int translucentVertCount;
        boolean coversTranslucent;
        boolean startFade;
        long copyFence;
    }
}
