package com.xgdt.dx12.mixin;

import java.util.Arrays;
import net.minecraft.client.gui.Font;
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
    private Thread dx12_ownerThread;

    @Unique
    private boolean dx12_singleThreaded = true;

    // 2-way set-associative cache for prepareText(FormattedCharSequence, ...), which is the
    // overload GuiTextRenderState.ensurePrepared() actually calls for all HUD/GUI text in MC 26.2.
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
    private final SeqCollector dx12_seqCollector = new SeqCollector(DX12_CACHE_MAX_TEXT_LENGTH);

    @Unique
    private boolean dx12_seqStoreOnReturn = false;

    @Unique
    private int dx12_seqPendingHash;

    @Unique
    private int dx12_seqPendingXBits;

    @Unique
    private int dx12_seqPendingYBits;

    @Unique
    private byte dx12_seqPendingFlags;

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
            cached = dx12_lookup(h, text, xBits, yBits, color, dropShadow, backgroundColor);
        } else {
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
    private void dx12_store(
            int h,
            String text,
            int xBits,
            int yBits,
            int color,
            boolean dropShadow,
            int backgroundColor,
            Font.PreparedText value) {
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
        this.dx12_seqStoreOnReturn = false;
        if (text == null || text == FormattedCharSequence.EMPTY) {
            return;
        }
        Thread current = Thread.currentThread();
        Thread owner = this.dx12_ownerThread;
        if (owner == null) {
            this.dx12_ownerThread = current;
            owner = current;
        } else if (owner != current) {
            this.dx12_singleThreaded = false;
        }
        if (!this.dx12_singleThreaded || current != owner) {
            return;
        }

        SeqCollector collector = this.dx12_seqCollector;
        collector.reset();
        text.accept(collector);
        if (collector.aborted || collector.len == 0) {
            collector.clearStyleRefs();
            return;
        }

        int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
        int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
        byte flags = (byte) ((dropShadow ? 1 : 0) | (includeEmpty ? 2 : 0));
        int h = collector.hash;
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        h = 31 * h + flags;
        h = 31 * h + backgroundColor;

        Font.PreparedText cached =
                dx12_seqLookup(h, collector, xBits, yBits, color, flags, backgroundColor);
        if (cached != null) {
            collector.clearStyleRefs();
            cir.setReturnValue(cached);
            return;
        }
        this.dx12_seqPendingHash = h;
        this.dx12_seqPendingXBits = xBits;
        this.dx12_seqPendingYBits = yBits;
        this.dx12_seqPendingFlags = flags;
        this.dx12_seqStoreOnReturn = true;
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
        if (!this.dx12_seqStoreOnReturn) {
            return;
        }
        this.dx12_seqStoreOnReturn = false;
        SeqCollector collector = this.dx12_seqCollector;
        Font.PreparedText result = cir.getReturnValue();
        if (result != null && this.dx12_singleThreaded && Thread.currentThread() == this.dx12_ownerThread) {
            dx12_seqStore(
                    this.dx12_seqPendingHash,
                    collector,
                    this.dx12_seqPendingXBits,
                    this.dx12_seqPendingYBits,
                    color,
                    this.dx12_seqPendingFlags,
                    backgroundColor,
                    result);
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
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int way = this.dx12_seqLru[set] & 1;
        int slot = (set << 1) + way;
        int len = collector.len;
        this.dx12_seqCodepoints[slot] = Arrays.copyOf(collector.codepoints, len);
        this.dx12_seqStyles[slot] = Arrays.copyOf(collector.styles, len);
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
            if (style.isObfuscated()) {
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
