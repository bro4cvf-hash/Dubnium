package com.xgdt.dx12.text.mixinhelp;

import com.xgdt.dx12.dx12.PerfClock;
import com.xgdt.dx12.dx12.RenderThreadFast;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;

/**
 * Lock-free per-thread cache state and lookup/store entry points for {@code FontPrepareCacheMixin}.
 */
public final class FontPrepareCacheSupport {
    public static final int CACHE_SETS = 512;
    public static final int CACHE_SET_MASK = CACHE_SETS - 1;
    public static final int CACHE_SLOTS = CACHE_SETS * 2;
    public static final int CACHE_MAX_TEXT_LENGTH = 256;

    public static final byte FLAG_DROP_SHADOW = 1;
    public static final byte FLAG_INCLUDE_EMPTY = 2;
    public static final byte FLAG_OUTLINE = 8;

    private static final AtomicInteger NEXT_FONT_ID = new AtomicInteger(1);

    private static final CacheSlot RENDER_CACHE_SLOT = new CacheSlot();
    private static final ThreadLocal<CacheSlot> THREAD_CACHE =
            ThreadLocal.withInitial(CacheSlot::new);

    private FontPrepareCacheSupport() {}

    public static int nextFontId() {
        return NEXT_FONT_ID.getAndIncrement();
    }

    private static CacheSlot currentCacheSlot() {
        return RenderThreadFast.isRenderThread() ? RENDER_CACHE_SLOT : THREAD_CACHE.get();
    }

    private static CacheSlot slotForCurrentFont(int fontId) {
        CacheSlot slot = currentCacheSlot();
        int gen = PerfClock.fontGeneration;
        if (slot.fontGen != gen || slot.fontId != fontId) {
            slot.clearAll();
            slot.fontGen = gen;
            slot.fontId = fontId;
        }
        return slot;
    }

    public static Font.PreparedText strCacheGet(
            int fontId,
            boolean bidirectional,
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor) {
        CacheSlot slot = slotForCurrentFont(fontId);
        slot.strStoreOnReturn = false;
        if (text == null || text.isEmpty() || text.length() > CACHE_MAX_TEXT_LENGTH) {
            return null;
        }
        if (bidirectional || FontStrCache.hasObfuscation(text)) {
            return null;
        }

        int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
        int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
        int h = FontStrCache.computeHash(text, xBits, yBits, color, dropShadow, backgroundColor);

        Font.PreparedText cached = slot.strCache().lookup(h, text, xBits, yBits, color, dropShadow, backgroundColor);
        if (cached != null) {
            return cached;
        }
        slot.strPendingHash = h;
        slot.strPendingXBits = xBits;
        slot.strPendingYBits = yBits;
        slot.strStoreOnReturn = true;
        return null;
    }

    public static void strCachePut(
            int fontId,
            String text,
            int color,
            boolean dropShadow,
            int backgroundColor,
            Font.PreparedText result) {
        CacheSlot slot = currentCacheSlot();
        if (!slot.strStoreOnReturn) {
            return;
        }
        slot.strStoreOnReturn = false;
        if (result == null) {
            return;
        }
        if (slot.fontGen != PerfClock.fontGeneration || slot.fontId != fontId) {
            return;
        }
        slot.strCache().store(
                slot.strPendingHash,
                text,
                slot.strPendingXBits,
                slot.strPendingYBits,
                color,
                dropShadow,
                backgroundColor,
                result);
    }

    public static Font.PreparedText seqCacheGet(
            int fontId,
            boolean bidirectional,
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            byte flags,
            int backgroundColor) {
        CacheSlot slot = slotForCurrentFont(fontId);
        slot.seqStoreOnReturn = false;
        if (text == null || text == FormattedCharSequence.EMPTY || bidirectional) {
            return null;
        }

        FontSeqCache.SeqCollector collector = slot.collector();
        collector.reset();
        text.accept(collector);
        if (collector.aborted || collector.len == 0) {
            collector.clearStyleRefs();
            return null;
        }

        int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
        int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
        int h = collector.hash;
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        h = 31 * h + flags;
        h = 31 * h + backgroundColor;

        Font.PreparedText cached = slot.seqCache().lookup(h, collector, xBits, yBits, color, flags, backgroundColor);
        if (cached != null) {
            collector.clearStyleRefs();
            return cached;
        }
        slot.seqPendingHash = h;
        slot.seqPendingXBits = xBits;
        slot.seqPendingYBits = yBits;
        slot.seqPendingFlags = flags;
        slot.seqStoreOnReturn = true;
        return null;
    }

    public static void seqCachePut(
            int fontId,
            int color,
            int backgroundColor,
            Font.PreparedText result) {
        CacheSlot slot = currentCacheSlot();
        if (!slot.seqStoreOnReturn) {
            return;
        }
        slot.seqStoreOnReturn = false;
        FontSeqCache.SeqCollector collector = slot.collector;
        if (result != null && collector != null
                && slot.fontGen == PerfClock.fontGeneration
                && slot.fontId == fontId) {
            slot.seqCache().store(
                    slot.seqPendingHash,
                    collector,
                    slot.seqPendingXBits,
                    slot.seqPendingYBits,
                    color,
                    slot.seqPendingFlags,
                    backgroundColor,
                    result);
        }
        if (collector != null) {
            collector.clearStyleRefs();
        }
    }

    private static final class CacheSlot {
        int fontId;
        int fontGen = -1;

        FontStrCache strCache;
        boolean strStoreOnReturn;
        int strPendingHash;
        int strPendingXBits;
        int strPendingYBits;

        FontSeqCache seqCache;
        FontSeqCache.SeqCollector collector;
        boolean seqStoreOnReturn;
        int seqPendingHash;
        int seqPendingXBits;
        int seqPendingYBits;
        byte seqPendingFlags;

        FontStrCache strCache() {
            FontStrCache c = this.strCache;
            if (c == null) {
                c = new FontStrCache();
                this.strCache = c;
            }
            return c;
        }

        FontSeqCache seqCache() {
            FontSeqCache c = this.seqCache;
            if (c == null) {
                c = new FontSeqCache();
                this.seqCache = c;
            }
            return c;
        }

        FontSeqCache.SeqCollector collector() {
            FontSeqCache.SeqCollector c = this.collector;
            if (c == null) {
                c = new FontSeqCache.SeqCollector(CACHE_MAX_TEXT_LENGTH);
                this.collector = c;
            }
            return c;
        }

        void clearAll() {
            if (this.strCache != null) {
                this.strCache.clear();
            }
            if (this.seqCache != null) {
                this.seqCache.clear();
            }
            this.strStoreOnReturn = false;
            this.seqStoreOnReturn = false;
        }
    }
}
