package com.xgdt.dx12.texture.mixinhelp;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;

/**
 * Collects dirty animated sprite updates into {@link AtlasAnimDispatcher}'s reusable scratch
 * arrays while applying {@link AtlasAnimVisibility} upload gating.
 */
final class AtlasAnimDirtyCollector {

    int outIdx;
    int interpCount;
    int stepCount;

    static boolean collect(
            AtlasAnimCache cache,
            List<SpriteContents.AnimationState> states,
            List<TextureAtlasSprite> sprites,
            Predicate<Identifier> animFilter,
            AtlasAnimDirtyCollector out) {
        int stateCount = states.size();
        boolean visEnabled = isAnimateOnlyVisibleSafe();
        AtlasAnimVisibility vis = cache.visibility;
        int frameId = vis.advanceFrame();
        boolean initialized = false;
        int outIdx = 0;
        int interpCount = 0;
        int stepCount = 0;

        int[] cachedX = null, cachedY = null, cachedW = null, cachedH = null, cachedPad = null;
        boolean[] cachedValid = null, cachedInterp = null;
        Identifier[] cachedIds = null;
        AtlasAnimFrameCache frameCache = cache.frameCache;
        int[] frameOffsets = null, frameCounts = null, frameTimes = null;

        boolean gateActive = visEnabled && !vis.isFailOpenAtlas() && vis.getSpriteCount() == stateCount;
        for (int i = 0; i < stateCount; i++) {
            SpriteContents.AnimationState state = states.get(i);
            if (state == null) {
                continue;
            }
            boolean forced = false;
            if (gateActive) {
                if (!vis.shouldUpload(i, frameId, true)) {
                    continue;
                }
                forced = vis.consumeForceUpload(i);
            }
            if (!forced && !state.needsToDraw()) {
                continue;
            }
            if (!initialized) {
                initialized = true;
                cache.syncCacheGeneration(Dx12GpuAnimTexNative.getCacheGeneration());
                cache.ensureSpriteCache(sprites, states);
                AtlasAnimDispatcher.ensureScratchCapacity(stateCount);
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
                gateActive = visEnabled && !vis.isFailOpenAtlas() && vis.getSpriteCount() == stateCount;
                if (gateActive && !forced && !vis.shouldUpload(i, frameId, true)) {
                    continue;
                }
            }
            if (!cachedValid[i]) {
                return false;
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
                return false;
            }
            int flatA = frameOffsets[i] + frameIdx;
            int slotA = frameCache.resolveSlot(cache, state, flatA);
            if (slotA < 0) {
                return false;
            }

            boolean isInterp = cachedInterp[i];
            int slotB = slotA;
            int flag = 0;
            float blend = 0.0f;
            if (isInterp) {
                int nextIdx = (frameIdx + 1) < frameCount ? (frameIdx + 1) : 0;
                slotB = frameCache.resolveSlot(cache, state, frameOffsets[i] + nextIdx);
                if (slotB < 0) {
                    return false;
                }
                int curTime = frameTimes[flatA];
                flag = 1;
                blend = curTime > 0 ? Math.min(1.0f, Math.max(0.0f, (float) subFrame / (float) curTime)) : 0.0f;
                AtlasAnimDispatcher.interpOrder[interpCount++] = outIdx;
            } else {
                AtlasAnimDispatcher.stepOrder[stepCount++] = outIdx;
            }

            AtlasAnimDispatcher.srcASlots[outIdx] = slotA;
            AtlasAnimDispatcher.srcBSlots[outIdx] = slotB;
            AtlasAnimDispatcher.dstX[outIdx] = cachedX[i];
            AtlasAnimDispatcher.dstY[outIdx] = cachedY[i];
            AtlasAnimDispatcher.dstW[outIdx] = cachedW[i];
            AtlasAnimDispatcher.dstH[outIdx] = cachedH[i];
            AtlasAnimDispatcher.dstPad[outIdx] = cachedPad[i];
            AtlasAnimDispatcher.flags[outIdx] = flag;
            AtlasAnimDispatcher.blends[outIdx] = blend;
            outIdx++;
        }
        out.outIdx = outIdx;
        out.interpCount = interpCount;
        out.stepCount = stepCount;
        return true;
    }

    private static boolean isAnimateOnlyVisibleSafe() {
        try {
            return Dx12Config.getInstance().isAnimateOnlyVisible();
        } catch (Throwable t) {
            return false;
        }
    }
}
