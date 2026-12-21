package com.xgdt.dx12.terrain;

/**
 * Pure Java EMA adaptive upload budget controller (no native/MC dependency).
 * Clamps frame-time outliers (e.g. alt-tab) and reacts asymmetrically:
 * backs off faster when over frame target, boosts gently when under target.
 */
final class GpuTerrainEmaBudget {
    static final double ALPHA = 0.125;
    static final long MAX_DT_CLAMP_NS = 100_000_000L;
    static final double DEFAULT_TARGET_FPS = 240.0;
    static final double MIN_TARGET_FPS = 30.0;
    static final double MAX_TARGET_FPS = 1000.0;
    static final double MIN_BUDGET_FACTOR = 0.20;
    static final long MIN_BUDGET_FLOOR_NS = 80_000L;

    private final long baseBudgetNs;
    private final int baseMaxUploads;
    private final long targetFrameNs;
    private final long minBudgetNs;
    private final long maxBudgetNs;
    private final boolean enabled;

    private long lastFrameStartNs = 0L;
    private double emaFrameNs;
    private long adaptiveBudgetNs;
    private int adaptiveMaxUploads;

    GpuTerrainEmaBudget(long baseBudgetNs, int baseMaxUploads, double targetFps, boolean enabled) {
        this.baseBudgetNs = Math.max(MIN_BUDGET_FLOOR_NS, baseBudgetNs);
        this.baseMaxUploads = Math.max(1, baseMaxUploads);
        double clampedFps = Math.max(MIN_TARGET_FPS, Math.min(MAX_TARGET_FPS, targetFps));
        this.targetFrameNs = Math.max(1L, Math.round(1_000_000_000.0 / clampedFps));
        this.minBudgetNs = Math.max(MIN_BUDGET_FLOOR_NS, (long) (this.baseBudgetNs * MIN_BUDGET_FACTOR));
        this.maxBudgetNs = Math.max(this.minBudgetNs, this.baseBudgetNs * 2L);
        this.enabled = enabled;
        this.emaFrameNs = this.targetFrameNs;
        this.adaptiveBudgetNs = this.baseBudgetNs;
        this.adaptiveMaxUploads = this.baseMaxUploads;
    }

    void onFrameStart(long nowNs) {
        if (!enabled) {
            adaptiveBudgetNs = baseBudgetNs;
            adaptiveMaxUploads = baseMaxUploads;
            return;
        }
        if (lastFrameStartNs == 0L) {
            lastFrameStartNs = nowNs;
            return;
        }
        long rawDt = nowNs - lastFrameStartNs;
        lastFrameStartNs = nowNs;
        if (rawDt <= 0L) {
            return;
        }
        long dtNs = Math.min(rawDt, MAX_DT_CLAMP_NS);
        emaFrameNs = ALPHA * dtNs + (1.0 - ALPHA) * emaFrameNs;

        double headroomNs = targetFrameNs - emaFrameNs;
        double desiredNs = headroomNs >= 0.0
                ? baseBudgetNs + headroomNs * 0.25
                : baseBudgetNs + headroomNs * 0.5;
        long budget = Math.max(minBudgetNs, Math.min(maxBudgetNs, Math.round(desiredNs)));
        // Never starve chunk upload batching at high FPS: throttling down to 1 upload/frame
        // stretches chunk-border bursts across dozens of frames, firing residencyEpoch++ and
        // arena barriers every frame. Drain in one clean batch while under frame target.
        adaptiveBudgetNs = budget;
        int uploads = (int) Math.round(baseMaxUploads * ((double) budget / baseBudgetNs));
        adaptiveMaxUploads = Math.max(1, Math.min(baseMaxUploads * 2, uploads));
    }

    long getBudgetNs() { return adaptiveBudgetNs; }
    int getMaxUploads() { return adaptiveMaxUploads; }
    double getEmaFrameNs() { return emaFrameNs; }
    long getTargetFrameNs() { return targetFrameNs; }
    long getMinBudgetNs() { return minBudgetNs; }
    long getMaxBudgetNs() { return maxBudgetNs; }
    boolean isEnabled() { return enabled; }
}
