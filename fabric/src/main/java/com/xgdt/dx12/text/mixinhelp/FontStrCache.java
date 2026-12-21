package com.xgdt.dx12.text.mixinhelp;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.PerfClock;
import java.util.Arrays;
import net.minecraft.client.gui.Font;

/**
 * 2-way set-associative flat array cache for {@code Font#prepareText(String, ...)}.
 */
public final class FontStrCache {
    private static final int CACHE_SETS = FontPrepareCacheSupport.CACHE_SETS;
    private static final int CACHE_SET_MASK = FontPrepareCacheSupport.CACHE_SET_MASK;
    private static final int CACHE_SLOTS = FontPrepareCacheSupport.CACHE_SLOTS;

    private final String[] texts = new String[CACHE_SLOTS];
    private final int[] xBits = new int[CACHE_SLOTS];
    private final int[] yBits = new int[CACHE_SLOTS];
    private final int[] colors = new int[CACHE_SLOTS];
    private final boolean[] dropShadows = new boolean[CACHE_SLOTS];
    private final int[] bgColors = new int[CACHE_SLOTS];
    private final int[] hashes = new int[CACHE_SLOTS];
    private final Font.PreparedText[] values = new Font.PreparedText[CACHE_SLOTS];
    private final byte[] lru = new byte[CACHE_SETS];
    private long usedFrame = -1L;
    private int insertsThisFrame = 0;

    public static int computeHash(
            String text, int xBits, int yBits, int color, boolean dropShadow, int backgroundColor) {
        int h = text.hashCode();
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        h = 31 * h + (dropShadow ? 1231 : 1237);
        return 31 * h + backgroundColor;
    }

    public static boolean hasObfuscation(String text) {
        int idx = text.indexOf('\u00a7');
        if (idx < 0) {
            return false;
        }
        int len = text.length();
        while (idx >= 0 && idx + 1 < len) {
            char next = text.charAt(idx + 1);
            if (next == 'k' || next == 'K') {
                return true;
            }
            idx = text.indexOf('\u00a7', idx + 2);
        }
        return false;
    }

    public Font.PreparedText lookup(
            int h, String text, int x, int y, int color, boolean dropShadow, int backgroundColor) {
        int set = (h ^ (h >>> 16)) & CACHE_SET_MASK;
        int s0 = set << 1;
        String t0 = this.texts[s0];
        if (t0 != null
                && this.hashes[s0] == h
                && this.xBits[s0] == x
                && this.yBits[s0] == y
                && this.colors[s0] == color
                && this.dropShadows[s0] == dropShadow
                && this.bgColors[s0] == backgroundColor
                && (t0 == text || t0.equals(text))) {
            this.lru[set] = 1;
            return this.values[s0];
        }
        int s1 = s0 + 1;
        String t1 = this.texts[s1];
        if (t1 != null
                && this.hashes[s1] == h
                && this.xBits[s1] == x
                && this.yBits[s1] == y
                && this.colors[s1] == color
                && this.dropShadows[s1] == dropShadow
                && this.bgColors[s1] == backgroundColor
                && (t1 == text || t1.equals(text))) {
            this.lru[set] = 0;
            return this.values[s1];
        }
        return null;
    }

    public void store(
            int h,
            String text,
            int x,
            int y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            Font.PreparedText value) {
        if (Dx12Config.getInstance().isFontAntiThrash()) {
            long curFrame = PerfClock.frame;
            if (curFrame != this.usedFrame) {
                this.usedFrame = curFrame;
                this.insertsThisFrame = 0;
            }
            if (this.insertsThisFrame >= CACHE_SLOTS) {
                return;
            }
            this.insertsThisFrame++;
        }
        int set = (h ^ (h >>> 16)) & CACHE_SET_MASK;
        int way = this.lru[set] & 1;
        int slot = (set << 1) + way;
        this.texts[slot] = text;
        this.xBits[slot] = x;
        this.yBits[slot] = y;
        this.colors[slot] = color;
        this.dropShadows[slot] = dropShadow;
        this.bgColors[slot] = backgroundColor;
        this.hashes[slot] = h;
        this.values[slot] = value;
        this.lru[set] = (byte) (way ^ 1);
    }

    public void clear() {
        Arrays.fill(this.texts, null);
        Arrays.fill(this.values, null);
        Arrays.fill(this.lru, (byte) 0);
        this.usedFrame = -1L;
        this.insertsThisFrame = 0;
    }
}
