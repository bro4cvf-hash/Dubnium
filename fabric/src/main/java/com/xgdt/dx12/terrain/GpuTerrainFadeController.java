package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * Tracks newly loaded GPU terrain sections during their fade-in transition.
 */
final class GpuTerrainFadeController {
    private final ArrayList<GpuTerrainSectionEntry> activeFadingSections = new ArrayList<>();

    boolean hasActiveFading() {
        return !activeFadingSections.isEmpty();
    }

    void clear() {
        activeFadingSections.clear();
    }

    void addFading(GpuTerrainSectionEntry entry) {
        if (!entry.inFadingList) {
            entry.inFadingList = true;
            activeFadingSections.add(entry);
        }
    }

    void captureFadeDesc(GpuTerrainSectionEntry entry, ByteBuffer descStaging) {
        if (entry.fadeDesc == null) {
            entry.fadeDesc = new byte[GpuTerrainConstants.DESC_SIZE_BYTES];
        }
        descStaging.position(0);
        descStaging.get(entry.fadeDesc, 0, GpuTerrainConstants.DESC_SIZE_BYTES);
        descStaging.position(0);
    }

    void removeFadingEntry(GpuTerrainSectionEntry entry) {
        for (int i = activeFadingSections.size() - 1; i >= 0; i--) {
            if (activeFadingSections.get(i) == entry) {
                int last = activeFadingSections.size() - 1;
                if (i != last) {
                    activeFadingSections.set(i, activeFadingSections.get(last));
                }
                activeFadingSections.remove(last);
                break;
            }
        }
        entry.inFadingList = false;
    }

    void applyPostUploadFade(
            GpuTerrainSectionEntry entry,
            boolean startFade,
            ByteBuffer descStaging) {
        if (startFade) {
            entry.fadeStartNs = System.nanoTime();
            entry.lastFadeBits = 0;
            captureFadeDesc(entry, descStaging);
            addFading(entry);
        } else if (entry.inFadingList) {
            captureFadeDesc(entry, descStaging);
        } else {
            entry.fadeStartNs = 0L;
            entry.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
        }
    }

    void updateFadingSections(long cmdCtx, long nowNs, ByteBuffer descStaging) {
        boolean anyUpdated = false;
        for (int i = activeFadingSections.size() - 1; i >= 0; i--) {
            GpuTerrainSectionEntry entry = activeFadingSections.get(i);
            byte[] snap = entry.fadeDesc;
            if (snap == null || entry.fadeStartNs == 0L) {
                entry.inFadingList = false;
                entry.fadeStartNs = 0L;
                entry.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
                int last = activeFadingSections.size() - 1;
                if (i != last) {
                    activeFadingSections.set(i, activeFadingSections.get(last));
                }
                activeFadingSections.remove(last);
                continue;
            }
            float factor = GpuTerrainConstants.computeFadeFactor(
                    entry.fadeStartNs, nowNs, GpuTerrainConstants.FADE_IN_DURATION_NS);
            int bits = GpuTerrainConstants.fadeFactorToBits(factor);
            if (bits == entry.lastFadeBits) {
                continue;
            }
            entry.lastFadeBits = bits;
            descStaging.clear();
            descStaging.put(snap, 0, GpuTerrainConstants.DESC_SIZE_BYTES);
            descStaging.putInt(168, bits);
            descStaging.position(0);
            if (Dx12GpuTerrainNative.updateSection(entry.slot, descStaging, 0)) {
                anyUpdated = true;
            }
            if (bits == GpuTerrainConstants.FADE_ONE_BITS) {
                entry.fadeStartNs = 0L;
                entry.inFadingList = false;
                int last = activeFadingSections.size() - 1;
                if (i != last) {
                    activeFadingSections.set(i, activeFadingSections.get(last));
                }
                activeFadingSections.remove(last);
            }
        }
        if (anyUpdated) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
        }
    }

    void finishAllFadingSections(long cmdCtx, ByteBuffer descStaging) {
        boolean anyUpdated = false;
        for (int i = activeFadingSections.size() - 1; i >= 0; i--) {
            GpuTerrainSectionEntry entry = activeFadingSections.get(i);
            byte[] snap = entry.fadeDesc;
            if (snap != null && entry.lastFadeBits != GpuTerrainConstants.FADE_ONE_BITS) {
                descStaging.clear();
                descStaging.put(snap, 0, GpuTerrainConstants.DESC_SIZE_BYTES);
                descStaging.putInt(168, GpuTerrainConstants.FADE_ONE_BITS);
                descStaging.position(0);
                if (Dx12GpuTerrainNative.updateSection(entry.slot, descStaging, 0)) {
                    anyUpdated = true;
                }
            }
            entry.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
            entry.fadeStartNs = 0L;
            entry.inFadingList = false;
        }
        activeFadingSections.clear();
        if (anyUpdated) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
        }
    }
}
