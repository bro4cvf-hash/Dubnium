package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.PerfClock;
import java.util.Arrays;
import net.minecraft.client.StringSplitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 12B: Per-instance 2-way set-associative primitive cache for
 * {@link StringSplitter#stringWidth(String)}.
 *
 * <p>Skips {@code MutableFloat} allocation, {@code StringDecomposer.iterateFormatted}, and
 * {@code lambda$stringWidth$0} on repeated HUD strings (FPS labels, biome names, item names,
 * coords prefixes, scoreboard labels) with zero {@code Float} boxing and zero linked-list relinking.
 *
 * <p>Other MC 26.2 overloads ({@code stringWidth(FormattedText)} and
 * {@code stringWidth(FormattedCharSequence)}) are intentionally not cached because
 * {@code FormattedText} may be mutable ({@code MutableComponent}) and
 * {@code FormattedCharSequence} is a functional interface with identity semantics.
 */
@Mixin(value = StringSplitter.class, remap = false)
public abstract class StringWidthCacheMixin {
    @Unique
    private static final int DX12_CACHE_SETS = 256;

    @Unique
    private static final int DX12_CACHE_SET_MASK = DX12_CACHE_SETS - 1;

    @Unique
    private static final int DX12_CACHE_SLOTS = DX12_CACHE_SETS * 2;

    @Unique
    private static final int DX12_CACHE_MAX_TEXT_LENGTH = 128;

    @Unique
    private final String[] dx12_keys = new String[DX12_CACHE_SLOTS];

    @Unique
    private final int[] dx12_hashes = new int[DX12_CACHE_SLOTS];

    @Unique
    private final float[] dx12_values = new float[DX12_CACHE_SLOTS];

    @Unique
    private final byte[] dx12_lru = new byte[DX12_CACHE_SETS];

    @Unique
    private static final ThreadLocal<Boolean> DX12_LAST_HIT_TL = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Unique
    private Object dx12_cacheLock;

    @Unique
    private Object dx12_lock() {
        Object lock = this.dx12_cacheLock;
        if (lock == null) {
            synchronized (this) {
                lock = this.dx12_cacheLock;
                if (lock == null) {
                    lock = new Object();
                    this.dx12_cacheLock = lock;
                }
            }
        }
        return lock;
    }

    @Unique
    private Thread dx12_ownerThread;

    @Unique
    private boolean dx12_singleThreaded = true;

    @Unique
    private int dx12_fontGen = -1;

    @Unique
    private boolean dx12_lastHit;

    @Inject(
            method = "stringWidth(Ljava/lang/String;)F",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_stringWidthCacheGet(String text, CallbackInfoReturnable<Float> cir) {
        if (text == null || text.isEmpty() || text.length() > DX12_CACHE_MAX_TEXT_LENGTH) {
            return;
        }
        int h = text.hashCode();
        int fontGen = PerfClock.fontGeneration;
        Thread current = Thread.currentThread();
        Thread owner = this.dx12_ownerThread;
        if (owner == null) {
            this.dx12_ownerThread = current;
            owner = current;
        } else if (owner != current) {
            this.dx12_singleThreaded = false;
        }
        if (this.dx12_singleThreaded && current == owner) {
            if (this.dx12_fontGen != fontGen) {
                dx12_clear();
                this.dx12_fontGen = fontGen;
            }
            this.dx12_lastHit = dx12_lookupAndReturn(h, text, cir);
        } else {
            boolean hit;
            synchronized (dx12_lock()) {
                if (this.dx12_fontGen != fontGen) {
                    dx12_clear();
                    this.dx12_fontGen = fontGen;
                }
                hit = dx12_lookupAndReturn(h, text, cir);
            }
            DX12_LAST_HIT_TL.set(hit ? Boolean.TRUE : Boolean.FALSE);
        }
    }

    @Inject(
            method = "stringWidth(Ljava/lang/String;)F",
            at = @At("RETURN"),
            remap = false)
    private void dx12_stringWidthCachePut(String text, CallbackInfoReturnable<Float> cir) {
        if (text == null || text.isEmpty() || text.length() > DX12_CACHE_MAX_TEXT_LENGTH) {
            return;
        }
        if (this.dx12_singleThreaded && Thread.currentThread() == this.dx12_ownerThread) {
            if (this.dx12_lastHit) {
                this.dx12_lastHit = false;
                return;
            }
            float result = cir.getReturnValueF();
            int h = text.hashCode();
            int fontGen = PerfClock.fontGeneration;
            if (this.dx12_fontGen != fontGen) {
                dx12_clear();
                this.dx12_fontGen = fontGen;
            }
            dx12_store(h, text, result);
        } else {
            if (Boolean.TRUE.equals(DX12_LAST_HIT_TL.get())) {
                DX12_LAST_HIT_TL.set(Boolean.FALSE);
                return;
            }
            float result = cir.getReturnValueF();
            int h = text.hashCode();
            int fontGen = PerfClock.fontGeneration;
            synchronized (dx12_lock()) {
                if (this.dx12_fontGen != fontGen) {
                    dx12_clear();
                    this.dx12_fontGen = fontGen;
                }
                dx12_store(h, text, result);
            }
        }
    }

    @Unique
    private boolean dx12_lookupAndReturn(int h, String text, CallbackInfoReturnable<Float> cir) {
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int s0 = set << 1;
        String k0 = this.dx12_keys[s0];
        if (k0 != null && this.dx12_hashes[s0] == h && (k0 == text || k0.equals(text))) {
            this.dx12_lru[set] = 1;
            cir.setReturnValue(this.dx12_values[s0]);
            return true;
        }
        int s1 = s0 + 1;
        String k1 = this.dx12_keys[s1];
        if (k1 != null && this.dx12_hashes[s1] == h && (k1 == text || k1.equals(text))) {
            this.dx12_lru[set] = 0;
            cir.setReturnValue(this.dx12_values[s1]);
            return true;
        }
        return false;
    }

    @Unique
    private void dx12_store(int h, String text, float value) {
        int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
        int way = this.dx12_lru[set] & 1;
        int slot = (set << 1) + way;
        this.dx12_keys[slot] = text;
        this.dx12_hashes[slot] = h;
        this.dx12_values[slot] = value;
        this.dx12_lru[set] = (byte) (way ^ 1);
    }

    @Unique
    private void dx12_clear() {
        Arrays.fill(this.dx12_keys, null);
        Arrays.fill(this.dx12_hashes, 0);
        Arrays.fill(this.dx12_values, 0.0f);
        Arrays.fill(this.dx12_lru, (byte) 0);
    }
}
