package com.xgdt.dx12.gui;

/**
 * Pure-Java, zero-allocation structural dirty tracker for {@code GuiRenderState}.
 *
 * <p>Accumulates a compact 64-bit signature of strata and element bounding boxes during a frame
 * without retaining any Minecraft object references. Safe for unit testing without bootstrapping
 * Minecraft.
 */
public final class HudDirtyTracker {

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long STRATUM_MIX = 0x517CC1B727220A95L;
    private static final long NULL_MIX = 0x94D049BB133111EBL;

    private long currentHash = GOLDEN_GAMMA;
    private int currentElementCount;
    private int currentStratumCount;

    private long lastHash;
    private int lastElementCount;
    private int lastStratumCount;
    private long lastTick = Long.MIN_VALUE;
    private int unchangedFrames;
    private boolean hasLastFrame;
    private boolean dirty = true;
    private boolean lastFrameChanged = true;

    public void recordStratum() {
        this.currentStratumCount++;
        this.currentHash = mix64(this.currentHash ^ (STRATUM_MIX + this.currentStratumCount));
    }

    public void recordBounds(int left, int top, int right, int bottom) {
        long packed0 = ((long) left << 32) | (top & 0xFFFFFFFFL);
        long packed1 = ((long) right << 32) | (bottom & 0xFFFFFFFFL);
        this.currentElementCount++;
        long h = this.currentHash;
        h = mix64(h ^ packed0);
        h = mix64(h ^ packed1);
        this.currentHash = h;
    }

    public void recordNullElement() {
        this.currentElementCount++;
        this.currentHash = mix64(this.currentHash ^ (NULL_MIX + this.currentElementCount));
    }

    /**
     * Marks the current/next frame as dirty so {@link #finishFrame(long, boolean)} reports a
     * change even if the structural signature matches the prior frame.
     */
    public void invalidate() {
        this.dirty = true;
    }

    /**
     * Finalizes the accumulated frame signature and compares it against the prior frame.
     *
     * @param tick monotonic client tick (e.g. {@code PerfClock.tick})
     * @param forceDirty caller override for dynamic screens or animations
     * @return {@code true} if the HUD signature, counts, or tick state indicate a change
     */
    public boolean finishFrame(long tick, boolean forceDirty) {
        boolean changed = forceDirty
                || this.dirty
                || !this.hasLastFrame
                || tick != this.lastTick
                || this.currentHash != this.lastHash
                || this.currentElementCount != this.lastElementCount
                || this.currentStratumCount != this.lastStratumCount;

        this.lastHash = this.currentHash;
        this.lastElementCount = this.currentElementCount;
        this.lastStratumCount = this.currentStratumCount;
        this.lastTick = tick;
        this.hasLastFrame = true;
        this.dirty = false;
        this.lastFrameChanged = changed;
        if (changed) {
            this.unchangedFrames = 0;
        } else {
            this.unchangedFrames++;
        }

        this.currentHash = GOLDEN_GAMMA;
        this.currentElementCount = 0;
        this.currentStratumCount = 0;
        return changed;
    }

    public boolean lastFrameChanged() {
        return this.lastFrameChanged;
    }

    public long lastSignature() {
        return this.lastHash;
    }

    public int lastElementCount() {
        return this.lastElementCount;
    }

    public int lastStratumCount() {
        return this.lastStratumCount;
    }

    public int unchangedFrames() {
        return this.unchangedFrames;
    }

    public void reset() {
        this.currentHash = GOLDEN_GAMMA;
        this.currentElementCount = 0;
        this.currentStratumCount = 0;
        this.lastHash = 0L;
        this.lastElementCount = 0;
        this.lastStratumCount = 0;
        this.lastTick = Long.MIN_VALUE;
        this.unchangedFrames = 0;
        this.hasLastFrame = false;
        this.dirty = true;
        this.lastFrameChanged = true;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
