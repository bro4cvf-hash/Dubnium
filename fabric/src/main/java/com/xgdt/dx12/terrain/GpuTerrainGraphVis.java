package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compact 1-bit-per-section-slot cave-graph visibility bitmask sourced from
 * {@code LevelRenderer.visibleSections} (MC's {@code SectionOcclusionGraph} BFS).
 *
 * <p>Maximum footprint is 2 KB ({@code 512 x uint32}) for 16,384 section slots.
 * Fails open ({@code valid = false}) whenever disabled, empty, or invalidated so
 * {@code ASMain} never falsely culls terrain during loading or resets.
 */
final class GpuTerrainGraphVis {
    private ByteBuffer buffer;
    private int wordCapacity;
    private int wordCount;
    private int markedCount;
    private boolean valid;

    void ensureCapacity(int maxSections) {
        int neededWords = Math.max(1, (maxSections + 31) >>> 5);
        if (buffer != null && wordCapacity >= neededWords) {
            return;
        }
        buffer = ByteBuffer.allocateDirect(neededWords * 4).order(ByteOrder.LITTLE_ENDIAN);
        wordCapacity = neededWords;
    }

    void begin(int highWaterSlot) {
        int neededWords = Math.max(0, (highWaterSlot + 31) >>> 5);
        if (neededWords == 0) {
            wordCount = 0;
            markedCount = 0;
            valid = false;
            return;
        }
        ensureCapacity(highWaterSlot);
        for (int i = 0; i < neededWords; i++) {
            buffer.putInt(i << 2, 0);
        }
        wordCount = neededWords;
        markedCount = 0;
        valid = false;
    }

    void markSlot(int slot) {
        if (slot < 0 || buffer == null) {
            return;
        }
        int wordIdx = slot >>> 5;
        if (wordIdx >= wordCount) {
            return;
        }
        int byteOff = wordIdx << 2;
        int prev = buffer.getInt(byteOff);
        int bit = 1 << (slot & 31);
        if ((prev & bit) == 0) {
            buffer.putInt(byteOff, prev | bit);
            markedCount++;
        }
    }

    void finish() {
        valid = (markedCount > 0 && wordCount > 0);
    }

    void invalidate() {
        wordCount = 0;
        markedCount = 0;
        valid = false;
    }

    boolean isValid() {
        return valid;
    }

    int getWordCount() {
        return wordCount;
    }

    int getMarkedCount() {
        return markedCount;
    }

    ByteBuffer getBuffer() {
        return buffer;
    }

    boolean isSlotMarked(int slot) {
        if (slot < 0 || buffer == null) {
            return false;
        }
        int wordIdx = slot >>> 5;
        if (wordIdx >= wordCount) {
            return false;
        }
        return (buffer.getInt(wordIdx << 2) & (1 << (slot & 31))) != 0;
    }

    boolean upload(long cmdCtx) {
        if (!valid || wordCount <= 0 || buffer == null || cmdCtx == 0L) {
            return false;
        }
        return Dx12GpuTerrainNative.setGraphVisBits(cmdCtx, buffer, 0, wordCount);
    }
}
