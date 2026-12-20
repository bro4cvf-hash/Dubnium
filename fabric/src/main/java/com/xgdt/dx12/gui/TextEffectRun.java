package com.xgdt.dx12.gui;

/**
 * Tracks a contiguous underline or strikethrough effect rectangle run inside
 * {@code Font$PreparedTextBuilder} so adjacent matching quads can be merged into
 * a single {@code TextRenderable} (Polydium {@code TextEffectRun} port).
 */
public final class TextEffectRun {
    public int index = -1;
    public float x0;
    public float y0;
    public float x1;
    public float y1;
    public float depth;
    public int color;
    public int shadowColor;
    public float shadowOffset;

    /**
     * Returns {@code true} when the incoming effect rect directly continues this run
     * with identical vertical bounds, depth, color, and shadow parameters.
     */
    public boolean canMerge(
            float nextX0,
            float nextY0,
            float nextY1,
            float nextDepth,
            int nextColor,
            int nextShadowColor,
            float nextShadowOffset
    ) {
        return this.index >= 0
                && this.x1 == nextX0
                && this.y0 == nextY0
                && this.y1 == nextY1
                && this.depth == nextDepth
                && this.color == nextColor
                && this.shadowColor == nextShadowColor
                && this.shadowOffset == nextShadowOffset;
    }

    /**
     * Extends the active run horizontally to {@code nextX1}.
     */
    public void extendTo(float nextX1) {
        this.x1 = nextX1;
    }

    /**
     * Starts tracking a new effect rect at {@code index} in the builder's {@code effects} list.
     */
    public void set(
            int index,
            float x0,
            float y0,
            float x1,
            float y1,
            float depth,
            int color,
            int shadowColor,
            float shadowOffset
    ) {
        this.index = index;
        this.x0 = x0;
        this.y0 = y0;
        this.x1 = x1;
        this.y1 = y1;
        this.depth = depth;
        this.color = color;
        this.shadowColor = shadowColor;
        this.shadowOffset = shadowOffset;
    }

    /**
     * Clears the active run so the next effect starts a fresh quad.
     */
    public void reset() {
        this.index = -1;
    }

    public boolean isActive() {
        return this.index >= 0;
    }
}
