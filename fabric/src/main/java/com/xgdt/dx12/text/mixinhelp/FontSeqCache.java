package com.xgdt.dx12.text.mixinhelp;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.PerfClock;
import java.util.Arrays;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSink;

/**
 * 2-way set-associative flat array cache for {@code Font#prepareText(FormattedCharSequence, ...)}
 * and {@code Font#prepare8xTextOutline(FormattedCharSequence, ...)}.
 */
public final class FontSeqCache {
    private static final int CACHE_SETS = FontPrepareCacheSupport.CACHE_SETS;
    private static final int CACHE_SET_MASK = FontPrepareCacheSupport.CACHE_SET_MASK;
    private static final int CACHE_SLOTS = FontPrepareCacheSupport.CACHE_SLOTS;

    private final int[][] codepoints = new int[CACHE_SLOTS][];
    private final Style[][] styles = new Style[CACHE_SLOTS][];
    private final int[] lengths = new int[CACHE_SLOTS];
    private final int[] xBits = new int[CACHE_SLOTS];
    private final int[] yBits = new int[CACHE_SLOTS];
    private final int[] colors = new int[CACHE_SLOTS];
    private final byte[] flags = new byte[CACHE_SLOTS];
    private final int[] bgColors = new int[CACHE_SLOTS];
    private final int[] hashes = new int[CACHE_SLOTS];
    private final Font.PreparedText[] values = new Font.PreparedText[CACHE_SLOTS];
    private final byte[] lru = new byte[CACHE_SETS];
    private long usedFrame = -1L;
    private int insertsThisFrame = 0;

    public Font.PreparedText lookup(
            int h, SeqCollector collector, int x, int y, int color, byte f, int backgroundColor) {
        int set = (h ^ (h >>> 16)) & CACHE_SET_MASK;
        int len = collector.len;
        int[] cp = collector.codepoints;
        Style[] st = collector.styles;
        int s0 = set << 1;
        if (this.lengths[s0] == len
                && this.hashes[s0] == h
                && this.xBits[s0] == x
                && this.yBits[s0] == y
                && this.colors[s0] == color
                && this.flags[s0] == f
                && this.bgColors[s0] == backgroundColor
                && seqMatches(this.codepoints[s0], this.styles[s0], cp, st, len)) {
            this.lru[set] = 1;
            return this.values[s0];
        }
        int s1 = s0 + 1;
        if (this.lengths[s1] == len
                && this.hashes[s1] == h
                && this.xBits[s1] == x
                && this.yBits[s1] == y
                && this.colors[s1] == color
                && this.flags[s1] == f
                && this.bgColors[s1] == backgroundColor
                && seqMatches(this.codepoints[s1], this.styles[s1], cp, st, len)) {
            this.lru[set] = 0;
            return this.values[s1];
        }
        return null;
    }

    public void store(
            int h,
            SeqCollector collector,
            int x,
            int y,
            int color,
            byte f,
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
        int len = collector.len;
        int[] dstCp = this.codepoints[slot];
        if (dstCp == null || dstCp.length < len) {
            dstCp = Arrays.copyOf(collector.codepoints, len);
            this.codepoints[slot] = dstCp;
        } else {
            System.arraycopy(collector.codepoints, 0, dstCp, 0, len);
        }
        Style[] dstSt = this.styles[slot];
        if (dstSt == null || dstSt.length < len) {
            dstSt = Arrays.copyOf(collector.styles, len);
            this.styles[slot] = dstSt;
        } else {
            System.arraycopy(collector.styles, 0, dstSt, 0, len);
            int prevLen = this.lengths[slot];
            for (int i = len; i < prevLen; i++) {
                dstSt[i] = null;
            }
        }
        this.lengths[slot] = len;
        this.xBits[slot] = x;
        this.yBits[slot] = y;
        this.colors[slot] = color;
        this.flags[slot] = f;
        this.bgColors[slot] = backgroundColor;
        this.hashes[slot] = h;
        this.values[slot] = value;
        this.lru[set] = (byte) (way ^ 1);
    }

    public void clear() {
        Arrays.fill(this.codepoints, null);
        Arrays.fill(this.styles, null);
        Arrays.fill(this.lengths, 0);
        Arrays.fill(this.values, null);
        Arrays.fill(this.lru, (byte) 0);
        this.usedFrame = -1L;
        this.insertsThisFrame = 0;
    }

    private static boolean seqMatches(
            int[] cachedCp, Style[] cachedSt, int[] cp, Style[] st, int len) {
        if (cachedCp == null || cachedSt == null) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (cachedCp[i] != cp[i] || cachedSt[i] != st[i]) {
                return false;
            }
        }
        return true;
    }

    public static final class SeqCollector implements FormattedCharSink {
        final int[] codepoints;
        final Style[] styles;
        public int len;
        public int hash;
        public boolean aborted;

        SeqCollector(int maxLen) {
            this.codepoints = new int[maxLen];
            this.styles = new Style[maxLen];
        }

        public void reset() {
            this.len = 0;
            this.hash = 1;
            this.aborted = false;
        }

        public void clearStyleRefs() {
            int n = this.len;
            Style[] st = this.styles;
            for (int i = 0; i < n; i++) {
                st[i] = null;
            }
        }

        @Override
        public boolean accept(int index, Style style, int codePoint) {
            if (style.isObfuscated() || !(style.getFont() instanceof FontDescription.Resource)) {
                this.aborted = true;
                return false;
            }
            int i = this.len;
            if (i >= this.codepoints.length) {
                this.aborted = true;
                return false;
            }
            this.codepoints[i] = codePoint;
            this.styles[i] = style;
            this.len = i + 1;
            this.hash = 31 * (31 * this.hash + codePoint) + System.identityHashCode(style);
            return true;
        }
    }
}
