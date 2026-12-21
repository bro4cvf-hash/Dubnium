package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.PerfClock;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 6: 2-way set-associative flat array cache for
 * {@link Font#prepareText(String, float, float, int, boolean, int)}.
 *
 * <p>Verified via MC 26.2 bytecode: {@code Font$PreparedTextBuilder.visit()} and {@code bounds()}
 * never mutate glyph, effect, emptyArea, or bounds state, so cached {@link Font.PreparedText}
 * instances are safely reusable across frames and produce 100% pixel-identical output.
 *
 * <p>Phase 2B: Lock-free per-thread {@link #DX12_THREAD_CACHE} replaces the permanent
 * {@code dx12_singleThreaded = false} lock latch and nested {@code synchronized} blocks so
 * background text calls never force lock contention onto the render thread.
 */
@Mixin(Font.class)
public abstract class FontPrepareCacheMixin {
    @Unique
    private static final int DX12_CACHE_SETS = 512;

    @Unique
    private static final int DX12_CACHE_SET_MASK = DX12_CACHE_SETS - 1;

    @Unique
    private static final int DX12_CACHE_SLOTS = DX12_CACHE_SETS * 2;

    @Unique
    private static final int DX12_CACHE_MAX_TEXT_LENGTH = 256;

    @Unique
    private static final byte DX12_FLAG_DROP_SHADOW = 1;

    @Unique
    private static final byte DX12_FLAG_INCLUDE_EMPTY = 2;

    @Unique
    private static final byte DX12_FLAG_OUTLINE = 8;

    @Unique
    private static final AtomicInteger DX12_NEXT_FONT_ID = new AtomicInteger(1);

    @Unique
    private static final ThreadLocal<CacheSlot> DX12_THREAD_CACHE =
            ThreadLocal.withInitial(CacheSlot::new);

    @Unique
    private volatile int dx12_fontId;

    @Shadow
    public abstract boolean isBidirectional();

    @Unique
    private int dx12_getFontId() {
        int id = this.dx12_fontId;
        if (id == 0) {
            id = DX12_NEXT_FONT_ID.getAndIncrement();
            this.dx12_fontId = id;
        }
        return id;
    }

    @Unique
    private CacheSlot dx12_slotForCurrentFont() {
        CacheSlot slot = DX12_THREAD_CACHE.get();
        int fontId = dx12_getFontId();
        int gen = PerfClock.fontGeneration;
        if (slot.fontGen != gen || slot.fontId != fontId) {
            slot.clearAll();
            slot.fontGen = gen;
            slot.fontId = fontId;
        }
        return slot;
    }

    @Inject(
            method = "prepareText(Ljava/lang/String;FFIZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_prepareTextCacheGet(
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        CacheSlot slot = dx12_slotForCurrentFont();
        slot.strStoreOnReturn = false;
        if (text == null || text.isEmpty() || text.length() > DX12_CACHE_MAX_TEXT_LENGTH) {
            return;
        }
        if (this.isBidirectional() || dx12_hasObfuscation(text)) {
            return;
        }

        int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
        int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
        int h = dx12_computeHash(text, xBits, yBits, color, dropShadow, backgroundColor);

        StrCache strCache = slot.strCache();
        Font.PreparedText cached = strCache.lookup(h, text, xBits, yBits, color, dropShadow, backgroundColor);
        if (cached != null) {
            cir.setReturnValue(cached);
            return;
        }
        slot.strPendingHash = h;
        slot.strPendingXBits = xBits;
        slot.strPendingYBits = yBits;
        slot.strStoreOnReturn = true;
    }

    @Inject(
            method = "prepareText(Ljava/lang/String;FFIZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_prepareTextCachePut(
            String text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        CacheSlot slot = DX12_THREAD_CACHE.get();
        if (!slot.strStoreOnReturn) {
            return;
        }
        slot.strStoreOnReturn = false;
        Font.PreparedText result = cir.getReturnValue();
        if (result == null) {
            return;
        }
        if (slot.fontGen != PerfClock.fontGeneration || slot.fontId != dx12_getFontId()) {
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

    @Unique
    private static int dx12_computeHash(
            String text, int xBits, int yBits, int color, boolean dropShadow, int backgroundColor) {
        int h = text.hashCode();
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        h = 31 * h + (dropShadow ? 1231 : 1237);
        return 31 * h + backgroundColor;
    }

    @Inject(
            method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_prepareSeqCacheGet(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            boolean includeEmpty,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        byte flags =
                (byte) ((dropShadow ? DX12_FLAG_DROP_SHADOW : 0) | (includeEmpty ? DX12_FLAG_INCLUDE_EMPTY : 0));
        dx12_seqCacheGetCommon(text, x, y, color, flags, backgroundColor, cir);
    }

    @Inject(
            method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_prepareSeqCachePut(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            boolean dropShadow,
            boolean includeEmpty,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        dx12_seqCachePutCommon(color, backgroundColor, cir);
    }

    @Inject(
            method = "prepare8xTextOutline(Lnet/minecraft/util/FormattedCharSequence;FFI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_prepare8xTextOutlineCacheGet(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        dx12_seqCacheGetCommon(text, x, y, color, DX12_FLAG_OUTLINE, 0, cir);
    }

    @Inject(
            method = "prepare8xTextOutline(Lnet/minecraft/util/FormattedCharSequence;FFI)Lnet/minecraft/client/gui/Font$PreparedText;",
            at = @At("RETURN"),
            remap = false)
    private void dx12_prepare8xTextOutlineCachePut(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        dx12_seqCachePutCommon(color, 0, cir);
    }

    @Unique
    private void dx12_seqCacheGetCommon(
            FormattedCharSequence text,
            float x,
            float y,
            int color,
            byte flags,
            int backgroundColor,
            CallbackInfoReturnable<Font.PreparedText> cir) {
        CacheSlot slot = dx12_slotForCurrentFont();
        slot.seqStoreOnReturn = false;
        if (text == null || text == FormattedCharSequence.EMPTY || this.isBidirectional()) {
            return;
        }

        SeqCollector collector = slot.collector();
        collector.reset();
        text.accept(collector);
        if (collector.aborted || collector.len == 0) {
            collector.clearStyleRefs();
            return;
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
            cir.setReturnValue(cached);
            return;
        }
        slot.seqPendingHash = h;
        slot.seqPendingXBits = xBits;
        slot.seqPendingYBits = yBits;
        slot.seqPendingFlags = flags;
        slot.seqStoreOnReturn = true;
    }

    @Unique
    private void dx12_seqCachePutCommon(
            int color, int backgroundColor, CallbackInfoReturnable<Font.PreparedText> cir) {
        CacheSlot slot = DX12_THREAD_CACHE.get();
        if (!slot.seqStoreOnReturn) {
            return;
        }
        slot.seqStoreOnReturn = false;
        SeqCollector collector = slot.collector;
        Font.PreparedText result = cir.getReturnValue();
        if (result != null && collector != null
                && slot.fontGen == PerfClock.fontGeneration
                && slot.fontId == dx12_getFontId()) {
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

    @Unique
    private static boolean dx12_seqMatches(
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

    @Unique
    private static final class CacheSlot {
        int fontId;
        int fontGen = -1;

        StrCache strCache;
        boolean strStoreOnReturn;
        int strPendingHash;
        int strPendingXBits;
        int strPendingYBits;

        SeqCache seqCache;
        SeqCollector collector;
        boolean seqStoreOnReturn;
        int seqPendingHash;
        int seqPendingXBits;
        int seqPendingYBits;
        byte seqPendingFlags;

        StrCache strCache() {
            StrCache c = this.strCache;
            if (c == null) {
                c = new StrCache();
                this.strCache = c;
            }
            return c;
        }

        SeqCache seqCache() {
            SeqCache c = this.seqCache;
            if (c == null) {
                c = new SeqCache();
                this.seqCache = c;
            }
            return c;
        }

        SeqCollector collector() {
            SeqCollector c = this.collector;
            if (c == null) {
                c = new SeqCollector(DX12_CACHE_MAX_TEXT_LENGTH);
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

    @Unique
    private static final class StrCache {
        final String[] texts = new String[DX12_CACHE_SLOTS];
        final int[] xBits = new int[DX12_CACHE_SLOTS];
        final int[] yBits = new int[DX12_CACHE_SLOTS];
        final int[] colors = new int[DX12_CACHE_SLOTS];
        final boolean[] dropShadows = new boolean[DX12_CACHE_SLOTS];
        final int[] bgColors = new int[DX12_CACHE_SLOTS];
        final int[] hashes = new int[DX12_CACHE_SLOTS];
        final Font.PreparedText[] values = new Font.PreparedText[DX12_CACHE_SLOTS];
        final byte[] lru = new byte[DX12_CACHE_SETS];
        long usedFrame = -1L;
        int insertsThisFrame = 0;

        Font.PreparedText lookup(
                int h, String text, int x, int y, int color, boolean dropShadow, int backgroundColor) {
            int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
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

        void store(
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
                if (this.insertsThisFrame >= DX12_CACHE_SLOTS) {
                    return;
                }
                this.insertsThisFrame++;
            }
            int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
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

        void clear() {
            Arrays.fill(this.texts, null);
            Arrays.fill(this.values, null);
            Arrays.fill(this.lru, (byte) 0);
            this.usedFrame = -1L;
            this.insertsThisFrame = 0;
        }
    }

    @Unique
    private static final class SeqCache {
        final int[][] codepoints = new int[DX12_CACHE_SLOTS][];
        final Style[][] styles = new Style[DX12_CACHE_SLOTS][];
        final int[] lengths = new int[DX12_CACHE_SLOTS];
        final int[] xBits = new int[DX12_CACHE_SLOTS];
        final int[] yBits = new int[DX12_CACHE_SLOTS];
        final int[] colors = new int[DX12_CACHE_SLOTS];
        final byte[] flags = new byte[DX12_CACHE_SLOTS];
        final int[] bgColors = new int[DX12_CACHE_SLOTS];
        final int[] hashes = new int[DX12_CACHE_SLOTS];
        final Font.PreparedText[] values = new Font.PreparedText[DX12_CACHE_SLOTS];
        final byte[] lru = new byte[DX12_CACHE_SETS];
        long usedFrame = -1L;
        int insertsThisFrame = 0;

        Font.PreparedText lookup(
                int h, SeqCollector collector, int x, int y, int color, byte f, int backgroundColor) {
            int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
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
                    && dx12_seqMatches(this.codepoints[s0], this.styles[s0], cp, st, len)) {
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
                    && dx12_seqMatches(this.codepoints[s1], this.styles[s1], cp, st, len)) {
                this.lru[set] = 0;
                return this.values[s1];
            }
            return null;
        }

        void store(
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
                if (this.insertsThisFrame >= DX12_CACHE_SLOTS) {
                    return;
                }
                this.insertsThisFrame++;
            }
            int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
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

        void clear() {
            Arrays.fill(this.codepoints, null);
            Arrays.fill(this.styles, null);
            Arrays.fill(this.lengths, 0);
            Arrays.fill(this.values, null);
            Arrays.fill(this.lru, (byte) 0);
            this.usedFrame = -1L;
            this.insertsThisFrame = 0;
        }
    }

    @Unique
    private static final class SeqCollector implements FormattedCharSink {
        final int[] codepoints;
        final Style[] styles;
        int len;
        int hash;
        boolean aborted;

        SeqCollector(int maxLen) {
            this.codepoints = new int[maxLen];
            this.styles = new Style[maxLen];
        }

        void reset() {
            this.len = 0;
            this.hash = 1;
            this.aborted = false;
        }

        void clearStyleRefs() {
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

    @Unique
    private static boolean dx12_hasObfuscation(String text) {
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
}
