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
    static int[] srcASlots = new int[64];
    static int[] srcBSlots = new int[64];
    static int[] dstX = new int[64];
    static int[] dstY = new int[64];
    static int[] dstW = new int[64];
    static int[] dstH = new int[64];
    static int[] dstPad = new int[64];
    static int[] flags = new int[64];
    static float[] blends = new float[64];
    static int[] interpOrder = new int[64];
    static int[] stepOrder = new int[64];
    private static int[] mipLevelsScratch = new int[16];
    private static int[] mipCountsScratch = new int[16];
    private static final AtlasAnimDirtyCollector COLLECTOR = new AtlasAnimDirtyCollector();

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
            if (!AtlasAnimDirtyCollector.collect(cache, states, sprites, animFilter, COLLECTOR)) {
                return false;
            }
            int outIdx = COLLECTOR.outIdx;
            lastInterpCount = COLLECTOR.interpCount;
            lastStepCount = COLLECTOR.stepCount;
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

    static void ensureScratchCapacity(int count) {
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
