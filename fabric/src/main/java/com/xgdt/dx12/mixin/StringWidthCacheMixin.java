package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.PerfClock;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.StringSplitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 12B: Per-thread 2-way set-associative primitive cache for
 * {@link StringSplitter#stringWidth(String)}.
 *
 * <p>Skips {@code MutableFloat} allocation, {@code StringDecomposer.iterateFormatted}, and
 * {@code lambda$stringWidth$0} on repeated HUD strings (FPS labels, biome names, item names,
 * coords prefixes, scoreboard labels) with zero {@code Float} boxing and zero linked-list relinking.
 *
 * <p>Phase 2B: Lock-free per-thread {@link #DX12_THREAD_CACHE} replaces the permanent
 * {@code dx12_singleThreaded = false} lock latch so background calls never force
 * {@code synchronized} contention onto the render thread.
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
    private static final AtomicInteger DX12_NEXT_SPLITTER_ID = new AtomicInteger(1);

    @Unique
    private static final ThreadLocal<CacheSlot> DX12_THREAD_CACHE =
            ThreadLocal.withInitial(CacheSlot::new);

    @Unique
    private volatile int dx12_splitterId;

    @Unique
    private int dx12_getSplitterId() {
        int id = this.dx12_splitterId;
        if (id == 0) {
            id = DX12_NEXT_SPLITTER_ID.getAndIncrement();
            this.dx12_splitterId = id;
        }
        return id;
    }

    @Unique
    private CacheSlot dx12_slotForCurrentSplitter() {
        CacheSlot slot = DX12_THREAD_CACHE.get();
        int splitterId = dx12_getSplitterId();
        int fontGen = PerfClock.fontGeneration;
        if (slot.fontGen != fontGen || slot.splitterId != splitterId) {
            slot.clear();
            slot.fontGen = fontGen;
            slot.splitterId = splitterId;
        }
        return slot;
    }

    @Inject(
            method = "stringWidth(Ljava/lang/String;)F",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_stringWidthCacheGet(String text, CallbackInfoReturnable<Float> cir) {
        if (text == null || text.isEmpty() || text.length() > DX12_CACHE_MAX_TEXT_LENGTH) {
            return;
        }
        CacheSlot slot = dx12_slotForCurrentSplitter();
        slot.lastHit = slot.lookupAndReturn(text.hashCode(), text, cir);
    }

    @Inject(
            method = "stringWidth(Ljava/lang/String;)F",
            at = @At("RETURN"),
            remap = false)
    private void dx12_stringWidthCachePut(String text, CallbackInfoReturnable<Float> cir) {
        if (text == null || text.isEmpty() || text.length() > DX12_CACHE_MAX_TEXT_LENGTH) {
            return;
        }
        CacheSlot slot = DX12_THREAD_CACHE.get();
        if (slot.lastHit) {
            slot.lastHit = false;
            return;
        }
        int fontGen = PerfClock.fontGeneration;
        int splitterId = dx12_getSplitterId();
        if (slot.fontGen != fontGen || slot.splitterId != splitterId) {
            slot.clear();
            slot.fontGen = fontGen;
            slot.splitterId = splitterId;
        }
        slot.store(text.hashCode(), text, cir.getReturnValueF());
    }

    @Unique
    private static final class CacheSlot {
        final String[] keys = new String[DX12_CACHE_SLOTS];
        final int[] hashes = new int[DX12_CACHE_SLOTS];
        final float[] values = new float[DX12_CACHE_SLOTS];
        final byte[] lru = new byte[DX12_CACHE_SETS];
        int splitterId;
        int fontGen = -1;
        boolean lastHit;

        boolean lookupAndReturn(int h, String text, CallbackInfoReturnable<Float> cir) {
            int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
            int s0 = set << 1;
            String k0 = this.keys[s0];
            if (k0 != null && this.hashes[s0] == h && (k0 == text || k0.equals(text))) {
                this.lru[set] = 1;
                cir.setReturnValue(this.values[s0]);
                return true;
            }
            int s1 = s0 + 1;
            String k1 = this.keys[s1];
            if (k1 != null && this.hashes[s1] == h && (k1 == text || k1.equals(text))) {
                this.lru[set] = 0;
                cir.setReturnValue(this.values[s1]);
                return true;
            }
            return false;
        }

        void store(int h, String text, float value) {
            int set = (h ^ (h >>> 16)) & DX12_CACHE_SET_MASK;
            int way = this.lru[set] & 1;
            int slot = (set << 1) + way;
            this.keys[slot] = text;
            this.hashes[slot] = h;
            this.values[slot] = value;
            this.lru[set] = (byte) (way ^ 1);
        }

        void clear() {
            Arrays.fill(this.keys, null);
            Arrays.fill(this.hashes, 0);
            Arrays.fill(this.values, 0.0f);
            Arrays.fill(this.lru, (byte) 0);
            this.lastHit = false;
        }
    }
}
