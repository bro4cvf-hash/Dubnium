package com.xgdt.dx12.texture.mixinhelp;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.texture.GpuAnimTexConfig;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;

/**
 * Batched D3D12 compute dispatch helper for {@code TextureAtlas#uploadAnimationFrames()}.
 */
public final class AtlasAnimDispatcher {

    private static final int UPDATE_STRUCT_BYTES = 48;
    private static final int MIN_DIRTY_FOR_GPU = Math.max(1, Integer.getInteger("dx12.gpuAnimTexMinDirty", 1));
    // Default true: MinecraftClientTickProfMixin drains AtlasAnimPendingQueue on every unpaused
    // renderFrame HEAD while Batch.isValid() and cacheGen checks guard atlasTex lifetime and reloads.
    private static final boolean DEFER_SLICE_0 =
        Boolean.parseBoolean(System.getProperty("dx12.animDeferSlice0", "true"));

    private static boolean nativeInitAttempted;
    private static boolean errorLogged;
    private static ByteBuffer updateBuf;
    private static int[] srcASlots = new int[64];
    private static int[] srcBSlots = new int[64];
    private static int[] dstX = new int[64];
    private static int[] dstY = new int[64];
    private static int[] dstW = new int[64];
    private static int[] dstH = new int[64];
    private static int[] dstPad = new int[64];
    private static int[] flags = new int[64];
    private static float[] blends = new float[64];
    private static int[] interpOrder = new int[64];
    private static int[] stepOrder = new int[64];
    private static int[] mipLevelsScratch = new int[16];
    private static int[] mipCountsScratch = new int[16];

    private AtlasAnimDispatcher() {
    }

    /**
     * Attempts to dispatch animated sprite updates on the GPU.
     *
     * @return {@code true} if vanilla {@code uploadAnimationFrames} should be cancelled.
     */
    public static boolean uploadAnimationFrames(
            AbstractTexture atlas,
            AtlasAnimCache cache,
            List<TextureAtlasSprite> sprites,
            List<SpriteContents.AnimationState> states,
            int mips,
            Predicate<Identifier> animFilter) {
        if (!AnimTexHandles.REFLECTION_READY || !GpuAnimTexConfig.shouldUseGpuAnimTex()) {
            return false;
        }
        if (!Dx12Config.getInstance().isAnimBlocksMaster()) {
            return true;
        }
        if (states == null || states.isEmpty()) {
            return true;
        }
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null || encoder.dx12HasActiveRenderPass()) {
            return false;
        }
        if (!(atlas.getTexture() instanceof Dx12GpuTexture atlasTex)) {
            return false;
        }
        if (atlasTex.isClosed() || atlasTex.handle() == 0L) {
            return false;
        }
        if (!ensureNativeReady()) {
            return false;
        }
        if (mips <= 0) {
            // Defensive guard for uninitialized atlases only (mipmapLevels: 0 still has mipLevelCount == 1).
            return true;
        }

        try {
            int outIdx = collectDirtyUpdates(cache, states, sprites, animFilter);
            if (outIdx < 0) {
                return false;
            }
            if (outIdx == 0) {
                return true;
            }
            if (outIdx < MIN_DIRTY_FOR_GPU) {
                return false;
            }
            int staggerFrames = AnimTexStagger.DEFAULT_FRAMES;
            AtlasAnimPendingQueue.flushExistingForCache(encoder, cache);
            if (!AnimTexStagger.shouldStagger(outIdx, staggerFrames)) {
                if (DEFER_SLICE_0) {
                    AtlasAnimPendingQueue.enqueue(
                        cache, atlasTex, Dx12GpuAnimTexNative.getCacheGeneration(),
                        mips, outIdx, 0, outIdx,
                        srcASlots, srcBSlots, dstX, dstY, dstW, dstH, dstPad, flags, blends,
                        interpOrder, lastInterpCount, stepOrder, lastStepCount);
                    return true;
                }
                return dispatchMipsRange(encoder, atlasTex.handle(), mips, 0, outIdx);
            }
            int sliceSize = AnimTexStagger.computeSliceCount(outIdx, staggerFrames);
            int startCursor = 0;
            if (!DEFER_SLICE_0) {
                if (!dispatchMipsRange(encoder, atlasTex.handle(), mips, 0, sliceSize)) {
                    return false;
                }
                startCursor = sliceSize;
            }
            AtlasAnimPendingQueue.enqueue(
                cache, atlasTex, Dx12GpuAnimTexNative.getCacheGeneration(),
                mips, outIdx, startCursor, sliceSize,
                srcASlots, srcBSlots, dstX, dstY, dstW, dstH, dstPad, flags, blends,
                interpOrder, lastInterpCount, stepOrder, lastStepCount);
            return true;
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                System.err.println("[dx12-gpu-anim-tex] dispatch error: " + t);
            }
            return false;
        }
    }

    private static int collectDirtyUpdates(
            AtlasAnimCache cache,
            List<SpriteContents.AnimationState> states,
            List<TextureAtlasSprite> sprites,
            Predicate<Identifier> animFilter) {
        int stateCount = states.size();
        boolean initialized = false;
        int outIdx = 0;
        int interpCount = 0;
        int stepCount = 0;

        int[] cachedX = null, cachedY = null, cachedW = null, cachedH = null, cachedPad = null;
        boolean[] cachedValid = null, cachedInterp = null;
        Identifier[] cachedIds = null;
        AtlasAnimFrameCache frameCache = cache.frameCache;
        int[] frameOffsets = null, frameCounts = null, frameTimes = null;

        // Single pass over states: lazily sync cache generation on first dirty sprite and
        // partition interpolated vs step indices into reusable scratch arrays.
        for (int i = 0; i < stateCount; i++) {
            SpriteContents.AnimationState state = states.get(i);
            if (state == null || !state.needsToDraw()) {
                continue;
            }
            if (!initialized) {
                initialized = true;
                cache.syncCacheGeneration(Dx12GpuAnimTexNative.getCacheGeneration());
                cache.ensureSpriteCache(sprites, states);
                ensureScratchCapacity(stateCount);
                cachedX = cache.spriteX;
                cachedY = cache.spriteY;
                cachedW = cache.spriteW;
                cachedH = cache.spriteH;
                cachedPad = cache.spritePad;
                cachedValid = cache.spriteValid;
                cachedInterp = cache.spriteInterp;
                cachedIds = cache.spriteIds;
                frameOffsets = frameCache.frameOffsets;
                frameCounts = frameCache.frameCounts;
                frameTimes = frameCache.frameTimes;
            }
            if (!cachedValid[i]) {
                return -1;
            }
            if (animFilter != null && cachedIds[i] != null && !animFilter.test(cachedIds[i])) {
                continue;
            }
            int frameCount = frameCounts[i];
            if (frameCount == 0) {
                continue;
            }
            int frameIdx = (int) AnimTexHandles.VH_STATE_FRAME.get(state);
            int subFrame = (int) AnimTexHandles.VH_STATE_SUB_FRAME.get(state);
            if (frameIdx < 0 || frameIdx >= frameCount) {
                return -1;
            }
            int flatA = frameOffsets[i] + frameIdx;
            int slotA = frameCache.resolveSlot(cache, state, flatA);
            if (slotA < 0) {
                return -1;
            }

            boolean isInterp = cachedInterp[i];
            int slotB = slotA;
            int flag = 0;
            float blend = 0.0f;
            if (isInterp) {
                int nextIdx = (frameIdx + 1) < frameCount ? (frameIdx + 1) : 0;
                slotB = frameCache.resolveSlot(cache, state, frameOffsets[i] + nextIdx);
                if (slotB < 0) {
                    return -1;
                }
                int curTime = frameTimes[flatA];
                flag = 1;
                blend = curTime > 0 ? Math.min(1.0f, Math.max(0.0f, (float) subFrame / (float) curTime)) : 0.0f;
                interpOrder[interpCount++] = outIdx;
            } else {
                stepOrder[stepCount++] = outIdx;
            }

            srcASlots[outIdx] = slotA;
            srcBSlots[outIdx] = slotB;
            dstX[outIdx] = cachedX[i];
            dstY[outIdx] = cachedY[i];
            dstW[outIdx] = cachedW[i];
            dstH[outIdx] = cachedH[i];
            dstPad[outIdx] = cachedPad[i];
            flags[outIdx] = flag;
            blends[outIdx] = blend;
            outIdx++;
        }
        lastInterpCount = interpCount;
        lastStepCount = stepCount;
        return outIdx;
    }

    private static int lastInterpCount;
    private static int lastStepCount;

    /** Drains one staggered slice per pending atlas (call before any render pass is active). */
    public static void drainPendingStaggered() {
        AtlasAnimPendingQueue.drainOneSliceAll();
    }

    /** Clears all queued staggered animated-texture dispatches (e.g. on world unload). */
    public static void clearPendingStaggered() {
        AtlasAnimPendingQueue.clearAll();
    }

    private static boolean dispatchMipsRange(
            Dx12CommandEncoderBackend encoder, long atlasHandle, int mips, int start, int end) {
        int count = end - start;
        if (count <= 0) return true;
        encoder.dx12EnsureListOpen();
        long cmdCtx = encoder.dx12NativeHandle();
        if (cmdCtx == 0L) return false;
        int totalUpdates = mips * count;
        ensureMipScratch(mips, totalUpdates);
        ByteBuffer buf = updateBuf;
        buf.clear();
        for (int mip = 0; mip < mips; mip++) {
            mipLevelsScratch[mip] = mip;
            mipCountsScratch[mip] = count;
            int idx = 0;
            for (int k = 0; k < lastInterpCount; k++, idx++) {
                if (idx >= start && idx < end) putUpdate(buf, interpOrder[k], mip);
            }
            for (int k = 0; k < lastStepCount; k++, idx++) {
                if (idx >= start && idx < end) putUpdate(buf, stepOrder[k], mip);
            }
        }
        buf.flip();
        boolean ok = Dx12GpuAnimTexNative.dispatchAtlasMips(
            cmdCtx, atlasHandle, mipLevelsScratch, mipCountsScratch, mips, buf, 0, totalUpdates);
        encoder.dx12InvalidatePsoAndDescriptorCache();
        if (!ok) return false;
        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ANIM_TEX, totalUpdates, 0, 0L);
        return true;
    }

    private static void ensureMipScratch(int mips, int totalUpdates) {
        if (mipLevelsScratch.length < mips) {
            int cap = Math.max(mips, mipLevelsScratch.length * 2);
            mipLevelsScratch = new int[cap];
            mipCountsScratch = new int[cap];
        }
        int neededBytes = totalUpdates * UPDATE_STRUCT_BYTES;
        if (updateBuf == null || updateBuf.capacity() < neededBytes) {
            int newCapBytes = Math.max(neededBytes, AtlasAnimCache.INITIAL_CAPACITY * UPDATE_STRUCT_BYTES);
            updateBuf = ByteBuffer.allocateDirect(newCapBytes).order(ByteOrder.nativeOrder());
        }
    }

    private static void putUpdate(ByteBuffer buf, int i, int mip) {
        buf.putInt(srcASlots[i]).putInt(srcBSlots[i]);
        buf.putInt(dstX[i] >> mip).putInt(dstY[i] >> mip);
        buf.putInt(Math.max(1, dstW[i] >> mip)).putInt(Math.max(1, dstH[i] >> mip));
        buf.putInt(mip).putInt(flags[i]).putFloat(blends[i]);
        buf.putInt(dstPad[i] >> mip).putInt(0).putInt(0);
    }

    private static boolean ensureNativeReady() {
        if (!Dx12GpuAnimTexNative.isLibraryLoaded()) {
            return false;
        }
        try {
            if (Dx12GpuAnimTexNative.isReady()) {
                return true;
            }
            if (nativeInitAttempted) {
                return false;
            }
            nativeInitAttempted = true;
            return Dx12GpuAnimTexNative.init(AtlasAnimCache.INITIAL_CAPACITY);
        } catch (UnsatisfiedLinkError e) {
            nativeInitAttempted = true;
            return false;
        } catch (Throwable t) {
            nativeInitAttempted = true;
            if (!errorLogged) {
                errorLogged = true;
                System.err.println("[dx12-gpu-anim-tex] init error: " + t);
            }
            return false;
        }
    }

    private static void ensureScratchCapacity(int count) {
        if (srcASlots.length < count) {
            int newCap = Math.max(count, srcASlots.length * 2);
            srcASlots = new int[newCap];
            srcBSlots = new int[newCap];
            dstX = new int[newCap];
            dstY = new int[newCap];
            dstW = new int[newCap];
            dstH = new int[newCap];
            dstPad = new int[newCap];
            flags = new int[newCap];
            blends = new float[newCap];
            interpOrder = new int[newCap];
            stepOrder = new int[newCap];
        }
        int neededBytes = count * UPDATE_STRUCT_BYTES;
        if (updateBuf == null || updateBuf.capacity() < neededBytes) {
            int newCapBytes = Math.max(neededBytes, AtlasAnimCache.INITIAL_CAPACITY * UPDATE_STRUCT_BYTES);
            updateBuf = ByteBuffer.allocateDirect(newCapBytes).order(ByteOrder.nativeOrder());
        }
    }
}
