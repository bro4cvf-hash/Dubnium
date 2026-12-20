package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.PerfClock;
import java.util.Arrays;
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
 * <p>Phase 4: Flat parallel arrays replace {@code LinkedHashMap(accessOrder=true)} to eliminate
 * doubly-linked node relinking on every cache hit and key object allocation on every miss.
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
    private final String[] dx12_texts = new String[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_xBits = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_yBits = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_colors = new int[DX12_CACHE_SLOTS];

    @Unique
    private final boolean[] dx12_dropShadows = new boolean[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_bgColors = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_hashes = new int[DX12_CACHE_SLOTS];

    @Unique
    private final Font.PreparedText[] dx12_values = new Font.PreparedText[DX12_CACHE_SLOTS];

    @Unique
    private final byte[] dx12_lru = new byte[DX12_CACHE_SETS];

    @Unique
    private final Object dx12_cacheLock = new Object();

    @Unique
    private boolean dx12_storeOnReturn = false;

    @Unique
    private int dx12_pendingHash;

    @Unique
    private int dx12_pendingXBits;

    @Unique
    private int dx12_pendingYBits;

    @Unique
    private volatile Thread dx12_ownerThread;

    @Unique
    private volatile boolean dx12_singleThreaded = true;

    @Unique
    private volatile int dx12_fontGen = PerfClock.fontGeneration;

    @Unique
    private long dx12_usedFrame = -1L;

    @Unique
    private int dx12_insertsThisFrame = 0;

    // 2-way set-associative cache for prepareText(FormattedCharSequence, ...) and
    // prepare8xTextOutline(FormattedCharSequence, ...), which MC 26.2 uses for HUD/GUI text.
    @Unique
    private final Object dx12_seqLock = new Object();

    @Unique
    private final int[][] dx12_seqCodepoints = new int[DX12_CACHE_SLOTS][];

    @Unique
    private final Style[][] dx12_seqStyles = new Style[DX12_CACHE_SLOTS][];

    @Unique
    private final int[] dx12_seqLengths = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_seqXBits = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_seqYBits = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_seqColors = new int[DX12_CACHE_SLOTS];

    @Unique
    private final byte[] dx12_seqFlags = new byte[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_seqBgColors = new int[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_seqHashes = new int[DX12_CACHE_SLOTS];

    @Unique
    private final Font.PreparedText[] dx12_seqValues = new Font.PreparedText[DX12_CACHE_SLOTS];

    @Unique
    private final byte[] dx12_seqLru = new byte[DX12_CACHE_SETS];

    @Unique
    private long dx12_seqUsedFrame = -1L;

    @Unique
    private int dx12_seqInsertsThisFrame = 0;

    @Unique
    private static final ThreadLocal<SeqState> DX12_MT_SEQ_STATE =
            ThreadLocal.withInitial(() -> new SeqState(DX12_CACHE_MAX_TEXT_LENGTH));

    @Unique
    private final SeqState dx12_seqState = new SeqState(DX12_CACHE_MAX_TEXT_LENGTH);

    @Shadow
    public abstract boolean isBidirectional();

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
        this.dx12_storeOnReturn = false;
        if (text == null || text.isEmpty() || text.length() > DX12_CACHE_MAX_TEXT_LENGTH) {
            return;
        }
        if (this.isBidirectional() || dx12_hasObfuscation(text)) {
            return;
        }

        int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
        int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
        int h = dx12_computeHash(text, xBits, yBits, color, dropShadow, backgroundColor);

        Thread current = Thread.currentThread();
        Thread owner = this.dx12_ownerThread;
        if (owner == null) {
            this.dx12_ownerThread = current;
            owner = current;
        } else if (owner != current) {
            this.dx12_singleThreaded = false;
        }

        Font.PreparedText cached;
        if (this.dx12_singleThreaded && current == owner) {
            dx12_checkFontGeneration();
            cached = dx12_lookup(h, text, xBits, yBits, color, dropShadow, backgroundColor);
        } else {
            dx12_checkFontGeneration();
            synchronized (this.dx12_cacheLock) {
                cached = dx12_lookup(h, text, xBits, yBits, color, dropShadow, backgroundColor);
            }
        }
        if (cached != null) {
            cir.setReturnValue(cached);
            return;
        }
        this.dx12_pendingHash = h;
        this.dx12_pendingXBits = xBits;
        this.dx12_pendingYBits = yBits;
        this.dx12_storeOnReturn = true;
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
        if (!this.dx12_storeOnReturn) {
            return;
        }
        this.dx12_storeOnReturn = false;
        Font.PreparedText result = cir.getReturnValue();
        if (result == null) {
            return;
        }
        int h = this.dx12_pendingHash;
        int xBits = this.dx12_pendingXBits;
        int yBits = this.dx12_pendingYBits;
        if (this.dx12_singleThreaded && Thread.currentThread() == this.dx12_ownerThread) {
            dx12_store(h, text, xBits, yBits, color, dropShadow, backgroundColor, result);
        } else {
            synchronized (this.dx12_cacheLock) {
                dx12_store(h, text, xBits, yBits, color, dropShadow, backgroundColor, result);
            }
        }
    }

    @Unique
    private Font.PreparedText dx12_lookup(
            int h, String text, int xBits, int yBits, int color, boolean dropShadow, int backgroundColor) {
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int s0 = set << 1;
        String t0 = this.dx12_texts[s0];
        if (t0 != null
                && this.dx12_hashes[s0] == h
                && this.dx12_xBits[s0] == xBits
                && this.dx12_yBits[s0] == yBits
                && this.dx12_colors[s0] == color
                && this.dx12_dropShadows[s0] == dropShadow
                && this.dx12_bgColors[s0] == backgroundColor
                && (t0 == text || t0.equals(text))) {
            this.dx12_lru[set] = 1;
            return this.dx12_values[s0];
        }
        int s1 = s0 + 1;
        String t1 = this.dx12_texts[s1];
        if (t1 != null
                && this.dx12_hashes[s1] == h
                && this.dx12_xBits[s1] == xBits
                && this.dx12_yBits[s1] == yBits
                && this.dx12_colors[s1] == color
                && this.dx12_dropShadows[s1] == dropShadow
                && this.dx12_bgColors[s1] == backgroundColor
                && (t1 == text || t1.equals(text))) {
            this.dx12_lru[set] = 0;
            return this.dx12_values[s1];
        }
        return null;
    }

    @Unique
    private void dx12_checkFontGeneration() {
        int gen = PerfClock.fontGeneration;
        if (gen == this.dx12_fontGen) {
            return;
        }
        synchronized (this.dx12_cacheLock) {
            synchronized (this.dx12_seqLock) {
                if (gen == this.dx12_fontGen) {
                    return;
                }
                Arrays.fill(this.dx12_texts, null);
                Arrays.fill(this.dx12_values, null);
                Arrays.fill(this.dx12_lru, (byte) 0);
                this.dx12_usedFrame = -1L;
                this.dx12_insertsThisFrame = 0;

                Arrays.fill(this.dx12_seqCodepoints, null);
                Arrays.fill(this.dx12_seqStyles, null);
                Arrays.fill(this.dx12_seqLengths, 0);
                Arrays.fill(this.dx12_seqValues, null);
                Arrays.fill(this.dx12_seqLru, (byte) 0);
                this.dx12_seqUsedFrame = -1L;
                this.dx12_seqInsertsThisFrame = 0;

                this.dx12_fontGen = gen;
            }
        }
    }

    @Unique
    private void dx12_store(
            int h,
            String text,
            int xBits,
            int yBits,
            int color,
            boolean dropShadow,
            int backgroundColor,
            Font.PreparedText value) {
        if (Dx12Config.getInstance().isFontAntiThrash()) {
            long curFrame = PerfClock.frame;
            if (curFrame != this.dx12_usedFrame) {
                this.dx12_usedFrame = curFrame;
                this.dx12_insertsThisFrame = 0;
            }
            if (this.dx12_insertsThisFrame >= DX12_CACHE_SLOTS) {
                return;
            }
            this.dx12_insertsThisFrame++;
        }
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int way = this.dx12_lru[set] & 1;
        int slot = (set << 1) + way;
        this.dx12_texts[slot] = text;
        this.dx12_xBits[slot] = xBits;
        this.dx12_yBits[slot] = yBits;
        this.dx12_colors[slot] = color;
        this.dx12_dropShadows[slot] = dropShadow;
        this.dx12_bgColors[slot] = backgroundColor;
        this.dx12_hashes[slot] = h;
        this.dx12_values[slot] = value;
        this.dx12_lru[set] = (byte) (way ^ 1);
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
    private SeqState dx12_seqStateFor(Thread current) {
        Thread owner = this.dx12_ownerThread;
        if (owner == null) {
            this.dx12_ownerThread = current;
            owner = current;
        } else if (owner != current) {
            this.dx12_singleThreaded = false;
        }
        return current == owner ? this.dx12_seqState : DX12_MT_SEQ_STATE.get();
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
        Thread current = Thread.currentThread();
        SeqState state = dx12_seqStateFor(current);
        state.storeOnReturn = false;
        if (text == null || text == FormattedCharSequence.EMPTY || this.isBidirectional()) {
            return;
        }

        SeqCollector collector = state.collector;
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

        dx12_checkFontGeneration();

        Font.PreparedText cached;
        if (this.dx12_singleThreaded && current == this.dx12_ownerThread) {
            cached = dx12_seqLookup(h, collector, xBits, yBits, color, flags, backgroundColor);
        } else {
            synchronized (this.dx12_seqLock) {
                cached = dx12_seqLookup(h, collector, xBits, yBits, color, flags, backgroundColor);
            }
        }
        if (cached != null) {
            collector.clearStyleRefs();
            cir.setReturnValue(cached);
            return;
        }
        state.pendingHash = h;
        state.pendingXBits = xBits;
        state.pendingYBits = yBits;
        state.pendingFlags = flags;
        state.storeOnReturn = true;
    }

    @Unique
    private void dx12_seqCachePutCommon(
            int color, int backgroundColor, CallbackInfoReturnable<Font.PreparedText> cir) {
        Thread current = Thread.currentThread();
        SeqState state = dx12_seqStateFor(current);
        if (!state.storeOnReturn) {
            return;
        }
        state.storeOnReturn = false;
        SeqCollector collector = state.collector;
        Font.PreparedText result = cir.getReturnValue();
        if (result != null) {
            if (this.dx12_singleThreaded && current == this.dx12_ownerThread) {
                dx12_seqStore(
                        state.pendingHash,
                        collector,
                        state.pendingXBits,
                        state.pendingYBits,
                        color,
                        state.pendingFlags,
                        backgroundColor,
                        result);
            } else {
                synchronized (this.dx12_seqLock) {
                    dx12_seqStore(
                            state.pendingHash,
                            collector,
                            state.pendingXBits,
                            state.pendingYBits,
                            color,
                            state.pendingFlags,
                            backgroundColor,
                            result);
                }
            }
        }
        collector.clearStyleRefs();
    }

    @Unique
    private Font.PreparedText dx12_seqLookup(
            int h, SeqCollector collector, int xBits, int yBits, int color, byte flags, int backgroundColor) {
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int len = collector.len;
        int[] cp = collector.codepoints;
        Style[] st = collector.styles;
        int s0 = set << 1;
        if (this.dx12_seqLengths[s0] == len
                && this.dx12_seqHashes[s0] == h
                && this.dx12_seqXBits[s0] == xBits
                && this.dx12_seqYBits[s0] == yBits
                && this.dx12_seqColors[s0] == color
                && this.dx12_seqFlags[s0] == flags
                && this.dx12_seqBgColors[s0] == backgroundColor
                && dx12_seqMatches(this.dx12_seqCodepoints[s0], this.dx12_seqStyles[s0], cp, st, len)) {
            this.dx12_seqLru[set] = 1;
            return this.dx12_seqValues[s0];
        }
        int s1 = s0 + 1;
        if (this.dx12_seqLengths[s1] == len
                && this.dx12_seqHashes[s1] == h
                && this.dx12_seqXBits[s1] == xBits
                && this.dx12_seqYBits[s1] == yBits
                && this.dx12_seqColors[s1] == color
                && this.dx12_seqFlags[s1] == flags
                && this.dx12_seqBgColors[s1] == backgroundColor
                && dx12_seqMatches(this.dx12_seqCodepoints[s1], this.dx12_seqStyles[s1], cp, st, len)) {
            this.dx12_seqLru[set] = 0;
            return this.dx12_seqValues[s1];
        }
        return null;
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
    private void dx12_seqStore(
            int h,
            SeqCollector collector,
            int xBits,
            int yBits,
            int color,
            byte flags,
            int backgroundColor,
            Font.PreparedText value) {
        if (Dx12Config.getInstance().isFontAntiThrash()) {
            long curFrame = PerfClock.frame;
            if (curFrame != this.dx12_seqUsedFrame) {
                this.dx12_seqUsedFrame = curFrame;
                this.dx12_seqInsertsThisFrame = 0;
            }
            if (this.dx12_seqInsertsThisFrame >= DX12_CACHE_SLOTS) {
                return;
            }
            this.dx12_seqInsertsThisFrame++;
        }
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int way = this.dx12_seqLru[set] & 1;
        int slot = (set << 1) + way;
        int len = collector.len;
        int[] dstCp = this.dx12_seqCodepoints[slot];
        if (dstCp == null || dstCp.length < len) {
            dstCp = Arrays.copyOf(collector.codepoints, len);
            this.dx12_seqCodepoints[slot] = dstCp;
        } else {
            System.arraycopy(collector.codepoints, 0, dstCp, 0, len);
        }
        Style[] dstSt = this.dx12_seqStyles[slot];
        if (dstSt == null || dstSt.length < len) {
            dstSt = Arrays.copyOf(collector.styles, len);
            this.dx12_seqStyles[slot] = dstSt;
        } else {
            System.arraycopy(collector.styles, 0, dstSt, 0, len);
            int prevLen = this.dx12_seqLengths[slot];
            for (int i = len; i < prevLen; i++) {
                dstSt[i] = null;
            }
        }
        this.dx12_seqLengths[slot] = len;
        this.dx12_seqXBits[slot] = xBits;
        this.dx12_seqYBits[slot] = yBits;
        this.dx12_seqColors[slot] = color;
        this.dx12_seqFlags[slot] = flags;
        this.dx12_seqBgColors[slot] = backgroundColor;
        this.dx12_seqHashes[slot] = h;
        this.dx12_seqValues[slot] = value;
        this.dx12_seqLru[set] = (byte) (way ^ 1);
    }

    @Unique
    private static final class SeqState {
        final SeqCollector collector;
        boolean storeOnReturn;
        int pendingHash;
        int pendingXBits;
        int pendingYBits;
        byte pendingFlags;

        SeqState(int maxLen) {
            this.collector = new SeqCollector(maxLen);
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
