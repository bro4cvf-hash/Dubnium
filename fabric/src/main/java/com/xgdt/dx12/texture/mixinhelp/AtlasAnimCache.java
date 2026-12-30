package com.xgdt.dx12.texture.mixinhelp;

import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-{@code TextureAtlas} cache of animated sprite rectangles and native frame-texture slot IDs.
 */
public final class AtlasAnimCache {

    static final int INITIAL_CAPACITY = 1024;
    static final int MAX_FRAME_SLOT_CACHE = INITIAL_CAPACITY * 4;

    private static final Logger DX12_LOGGER = LoggerFactory.getLogger("gl4dx12");
    private static final AtomicBoolean DX12_LOGGED_CLEAR_CACHE_ERROR = new AtomicBoolean();

    private List<SpriteContents.AnimationState> cachedStatesRef;
    int[] spriteX;
    int[] spriteY;
    int[] spriteW;
    int[] spriteH;
    int[] spritePad;
    boolean[] spriteValid;
    boolean[] spriteInterp;
    Identifier[] spriteIds;
    final AtlasAnimFrameCache frameCache = new AtlasAnimFrameCache();
    final AtlasAnimVisibility visibility = new AtlasAnimVisibility();
    private Long2IntOpenHashMap frameSlotCache;
    private long lastCacheGen = Long.MIN_VALUE;

    public void syncCacheGeneration(long cacheGen) {
        if (cacheGen != this.lastCacheGen) {
            if (this.frameSlotCache != null) {
                this.frameSlotCache.clear();
            }
            this.frameCache.resetSlots();
            this.lastCacheGen = cacheGen;
        }
    }

    public int resolveFrameSlot(long texViewHandle) {
        Long2IntOpenHashMap cache = this.frameSlotCache;
        if (cache == null) {
            cache = new Long2IntOpenHashMap();
            cache.defaultReturnValue(-1);
            this.frameSlotCache = cache;
        }
        int slot = cache.get(texViewHandle);
        if (slot >= 0) {
            return slot;
        }
        slot = Dx12GpuAnimTexNative.registerFrameTex(texViewHandle);
        if (slot >= 0 && cache.size() < MAX_FRAME_SLOT_CACHE) {
            cache.put(texViewHandle, slot);
        }
        return slot;
    }

    public void ensureSpriteCache(
            List<TextureAtlasSprite> allSprites,
            List<SpriteContents.AnimationState> states) {
        if (this.cachedStatesRef == states
                && this.spriteX != null
                && this.spriteX.length == states.size()
                && this.frameCache.matches(states)) {
            return;
        }
        int n = states.size();
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] ws = new int[n];
        int[] hs = new int[n];
        int[] pads = new int[n];
        boolean[] valid = new boolean[n];
        boolean[] interp = new boolean[n];
        Identifier[] ids = new Identifier[n];
        Object[] contentsKeys = new Object[n];
        float[] u0s = new float[n];
        float[] v0s = new float[n];
        float[] u1s = new float[n];
        float[] v1s = new float[n];
        boolean isBlockAtlas = false;
        boolean sawAtlasLoc = false;

        IdentityHashMap<SpriteContents, TextureAtlasSprite> byContents = new IdentityHashMap<>();
        if (allSprites != null) {
            for (int i = 0, len = allSprites.size(); i < len; i++) {
                TextureAtlasSprite s = allSprites.get(i);
                if (s == null) {
                    continue;
                }
                if (!sawAtlasLoc) {
                    Identifier loc = s.atlasLocation();
                    if (loc != null) {
                        isBlockAtlas = TextureAtlas.LOCATION_BLOCKS.equals(loc);
                        sawAtlasLoc = true;
                    }
                }
                if (s.isAnimated()) {
                    SpriteContents c = s.contents();
                    if (c != null) {
                        byContents.put(c, s);
                    }
                }
            }
        }

        for (int i = 0; i < n; i++) {
            SpriteContents.AnimationState state = states.get(i);
            if (state == null) {
                continue;
            }
            Object animInfo = AnimTexHandles.VH_STATE_ANIM_INFO.get(state);
            if (animInfo == null) {
                continue;
            }
            SpriteContents contents = (SpriteContents) AnimTexHandles.VH_ANIM_OUTER.get(animInfo);
            TextureAtlasSprite sprite = contents != null ? byContents.get(contents) : null;
            if (sprite != null && contents.width() > 0 && contents.height() > 0) {
                xs[i] = sprite.getX();
                ys[i] = sprite.getY();
                ws[i] = contents.width();
                hs[i] = contents.height();
                pads[i] = Math.max(0, (int) AnimTexHandles.VH_SPRITE_PADDING.get(sprite));
                interp[i] = (boolean) AnimTexHandles.VH_ANIM_INTERPOLATE.get(animInfo);
                ids[i] = contents.name();
                contentsKeys[i] = contents;
                u0s[i] = sprite.getU0();
                v0s[i] = sprite.getV0();
                u1s[i] = sprite.getU1();
                v1s[i] = sprite.getV1();
                valid[i] = true;
            }
        }

        this.spriteX = xs;
        this.spriteY = ys;
        this.spriteW = ws;
        this.spriteH = hs;
        this.spritePad = pads;
        this.spriteValid = valid;
        this.spriteInterp = interp;
        this.spriteIds = ids;
        this.cachedStatesRef = states;
        this.frameCache.rebuild(states);
        boolean failOpen = !isBlockAtlas;
        this.visibility.rebuild(n, failOpen, contentsKeys, u0s, v0s, u1s, v1s, valid);
        if (isBlockAtlas) {
            AtlasAnimVisibility.setActiveBlockAtlas(this.visibility);
        } else {
            AtlasAnimVisibility.clearActiveBlockAtlas(this.visibility);
        }
        if (this.frameSlotCache != null) {
            this.frameSlotCache.clear();
        }
    }

    public void invalidateCache() {
        AtlasAnimPendingQueue.clearForCache(this);
        this.cachedStatesRef = null;
        this.spriteX = null;
        this.spriteY = null;
        this.spriteW = null;
        this.spriteH = null;
        this.spritePad = null;
        this.spriteValid = null;
        this.spriteInterp = null;
        this.spriteIds = null;
        AtlasAnimVisibility.clearActiveBlockAtlas(this.visibility);
        this.visibility.reset();
        this.frameCache.clear();
        if (this.frameSlotCache != null) {
            this.frameSlotCache.clear();
        }
        this.lastCacheGen = Long.MIN_VALUE;
        try {
            if (Dx12GpuAnimTexNative.isAvailable()) {
                Dx12GpuAnimTexNative.clearFrameCache();
            }
        } catch (Throwable t) {
            if (DX12_LOGGED_CLEAR_CACHE_ERROR.compareAndSet(false, true)) {
                DX12_LOGGER.warn(
                    "Dx12GpuAnimTexNative.clearFrameCache failed during atlas invalidation (further errors suppressed)",
                    t
                );
            }
        }
    }
}
