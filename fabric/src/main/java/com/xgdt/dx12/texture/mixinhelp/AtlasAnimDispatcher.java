package com.xgdt.dx12.texture.mixinhelp;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.texture.GpuAnimTexConfig;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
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
        cache.syncCacheGeneration(Dx12GpuAnimTexNative.getCacheGeneration());

        int stateCount = states.size();
        int dirtyCount = 0;
        for (int i = 0; i < stateCount; i++) {
            SpriteContents.AnimationState state = states.get(i);
            if (state != null && state.needsToDraw()) {
                dirtyCount++;
            }
        }
        if (dirtyCount == 0) {
            return true;
        }
        if (dirtyCount < MIN_DIRTY_FOR_GPU) {
            return false;
        }
        if (mips <= 0) {
            return true;
        }

        try {
            cache.ensureSpriteCache(sprites, states);
            ensureScratchCapacity(dirtyCount);
            int outIdx = collectDirtyUpdates(cache, states, stateCount, animFilter);
            if (outIdx < 0) {
                return false;
            }
            if (outIdx == 0) {
                return true;
            }
            return dispatchMips(encoder, atlasTex.handle(), mips, outIdx);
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
            int stateCount,
            Predicate<Identifier> animFilter) {
        int[] srcA = srcASlots;
        int[] srcB = srcBSlots;
        int[] dX = dstX;
        int[] dY = dstY;
        int[] dW = dstW;
        int[] dH = dstH;
        int[] dPad = dstPad;
        int[] flg = flags;
        float[] bl = blends;

        int[] cachedX = cache.spriteX;
        int[] cachedY = cache.spriteY;
        int[] cachedW = cache.spriteW;
        int[] cachedH = cache.spriteH;
        int[] cachedPad = cache.spritePad;
        boolean[] cachedValid = cache.spriteValid;
        boolean[] cachedInterp = cache.spriteInterp;
        Identifier[] cachedIds = cache.spriteIds;

        // Wave 5C AnimatedSpriteOrder: partition interpolated sprites before step sprites
        // so native dispatchAtlasUpdatesEx can split CSMain vs CSMainStep with zero reordering.
        int outIdx = 0;
        for (int pass = 0; pass < 2; pass++) {
            boolean wantInterp = (pass == 0);
            for (int i = 0; i < stateCount; i++) {
                SpriteContents.AnimationState state = states.get(i);
                if (state == null || !state.needsToDraw()) {
                    continue;
                }
                if (!cachedValid[i]) {
                    return -1;
                }
                if (cachedInterp[i] != wantInterp) {
                    continue;
                }
                if (animFilter != null && cachedIds[i] != null && !animFilter.test(cachedIds[i])) {
                    continue;
                }
                Object animInfo = AnimTexHandles.VH_STATE_ANIM_INFO.get(state);
                @SuppressWarnings("unchecked")
                List<Object> frames = (List<Object>) AnimTexHandles.VH_ANIM_FRAMES.get(animInfo);
                if (frames == null || frames.isEmpty()) {
                    continue;
                }
                int frameIdx = (int) AnimTexHandles.VH_STATE_FRAME.get(state);
                int subFrame = (int) AnimTexHandles.VH_STATE_SUB_FRAME.get(state);
                if (frameIdx < 0 || frameIdx >= frames.size()) {
                    return -1;
                }
                @SuppressWarnings("unchecked")
                Int2ObjectMap<GpuTextureView> texMap =
                    (Int2ObjectMap<GpuTextureView>) AnimTexHandles.VH_STATE_FRAME_TEXTURES.get(state);
                if (texMap == null) {
                    return -1;
                }

                Object curFrame = frames.get(frameIdx);
                int curIndex = (int) AnimTexHandles.VH_FRAME_INDEX.get(curFrame);
                int curTime = (int) AnimTexHandles.VH_FRAME_TIME.get(curFrame);
                int slotA = resolveViewSlot(cache, texMap.get(curIndex));
                if (slotA < 0) {
                    return -1;
                }

                int slotB = slotA;
                int flag = 0;
                float blend = 0.0f;
                if (wantInterp) {
                    Object nextFrame = frames.get((frameIdx + 1) % frames.size());
                    int nextIndex = (int) AnimTexHandles.VH_FRAME_INDEX.get(nextFrame);
                    slotB = resolveViewSlot(cache, texMap.get(nextIndex));
                    if (slotB < 0) {
                        return -1;
                    }
                    flag = 1;
                    blend = curTime > 0 ? Math.min(1.0f, Math.max(0.0f, (float) subFrame / (float) curTime)) : 0.0f;
                }

                srcA[outIdx] = slotA;
                srcB[outIdx] = slotB;
                dX[outIdx] = cachedX[i];
                dY[outIdx] = cachedY[i];
                dW[outIdx] = cachedW[i];
                dH[outIdx] = cachedH[i];
                dPad[outIdx] = cachedPad[i];
                flg[outIdx] = flag;
                bl[outIdx] = blend;
                outIdx++;
            }
        }
        return outIdx;
    }

    private static int resolveViewSlot(AtlasAnimCache cache, GpuTextureView view) {
        if (!(view instanceof Dx12GpuTextureView dxView) || dxView.isClosed() || dxView.handle() == 0L) {
            return -1;
        }
        return cache.resolveFrameSlot(dxView.handle());
    }

    private static boolean dispatchMips(
            Dx12CommandEncoderBackend encoder, long atlasHandle, int mips, int outIdx) {
        encoder.dx12EnsureListOpen();
        long cmdCtx = encoder.dx12NativeHandle();
        if (cmdCtx == 0L) {
            return false;
        }

        ByteBuffer buf = updateBuf;
        int totalDispatched = 0;
        for (int mip = 0; mip < mips; mip++) {
            buf.clear();
            for (int i = 0; i < outIdx; i++) {
                buf.putInt(srcASlots[i]);
                buf.putInt(srcBSlots[i]);
                buf.putInt(dstX[i] >> mip);
                buf.putInt(dstY[i] >> mip);
                buf.putInt(Math.max(1, dstW[i] >> mip));
                buf.putInt(Math.max(1, dstH[i] >> mip));
                buf.putInt(mip);
                buf.putInt(flags[i]);
                buf.putFloat(blends[i]);
                buf.putInt(dstPad[i] >> mip);
                buf.putInt(0);
                buf.putInt(0);
            }
            buf.flip();
            boolean keepInUav = (mip < mips - 1);
            if (!Dx12GpuAnimTexNative.dispatchAtlasUpdatesEx(cmdCtx, atlasHandle, mip, buf, 0, outIdx, keepInUav)) {
                if (totalDispatched > 0) {
                    Dx12GpuAnimTexNative.finalizeAtlas(cmdCtx, atlasHandle);
                    encoder.dx12InvalidatePipelineCache();
                }
                return false;
            }
            totalDispatched += outIdx;
        }

        if (totalDispatched > 0) {
            encoder.dx12InvalidatePipelineCache();
        }
        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ANIM_TEX, totalDispatched, 0, 0L);
        return true;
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
        }
        int neededBytes = count * UPDATE_STRUCT_BYTES;
        if (updateBuf == null || updateBuf.capacity() < neededBytes) {
            int newCapBytes = Math.max(neededBytes, AtlasAnimCache.INITIAL_CAPACITY * UPDATE_STRUCT_BYTES);
            updateBuf = ByteBuffer.allocateDirect(newCapBytes).order(ByteOrder.nativeOrder());
        }
    }
}
