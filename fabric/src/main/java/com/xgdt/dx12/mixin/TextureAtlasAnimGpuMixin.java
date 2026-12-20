package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.texture.AnimationToggleRegistry;
import com.xgdt.dx12.texture.GpuAnimTexConfig;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla {@link TextureAtlas#uploadAnimationFrames()} per-sprite render-pass draws
 * with batched D3D12 compute dispatches via {@link Dx12GpuAnimTexNative}.
 */
@Mixin(TextureAtlas.class)
public abstract class TextureAtlasAnimGpuMixin {

    @Unique
    private static final int UPDATE_STRUCT_BYTES = 48;

    @Unique
    private static final int INITIAL_CAPACITY = 1024;

    @Unique
    private static final int MAX_FRAME_SLOT_CACHE = INITIAL_CAPACITY * 4;

    @Unique
    private static final int MIN_DIRTY_FOR_GPU = Math.max(1, Integer.getInteger("dx12.gpuAnimTexMinDirty", 96));

    @Unique
    private static final boolean REFLECTION_READY;

    @Unique
    private static final VarHandle VH_STATE_FRAME;

    @Unique
    private static final VarHandle VH_STATE_SUB_FRAME;

    @Unique
    private static final VarHandle VH_STATE_ANIM_INFO;

    @Unique
    private static final VarHandle VH_STATE_FRAME_TEXTURES;

    @Unique
    private static final VarHandle VH_ANIM_FRAMES;

    @Unique
    private static final VarHandle VH_ANIM_INTERPOLATE;

    @Unique
    private static final VarHandle VH_ANIM_OUTER;

    @Unique
    private static final VarHandle VH_FRAME_INDEX;

    @Unique
    private static final VarHandle VH_FRAME_TIME;

    @Unique
    private static final VarHandle VH_SPRITE_PADDING;

    static {
        VarHandle vhStateFrame = null;
        VarHandle vhStateSubFrame = null;
        VarHandle vhStateAnimInfo = null;
        VarHandle vhStateFrameTextures = null;
        VarHandle vhAnimFrames = null;
        VarHandle vhAnimInterpolate = null;
        VarHandle vhAnimOuter = null;
        VarHandle vhFrameIndex = null;
        VarHandle vhFrameTime = null;
        VarHandle vhSpritePadding = null;
        boolean ready = false;
        try {
            MethodHandles.Lookup base = MethodHandles.lookup();
            Class<?> stateCls = SpriteContents.AnimationState.class;
            Class<?> animCls = Class.forName(
                "net.minecraft.client.renderer.texture.SpriteContents$AnimatedTexture"
            );
            Class<?> frameCls = Class.forName(
                "net.minecraft.client.renderer.texture.SpriteContents$FrameInfo"
            );

            MethodHandles.Lookup stateLookup = MethodHandles.privateLookupIn(stateCls, base);
            vhStateFrame = stateLookup.findVarHandle(stateCls, "frame", int.class);
            vhStateSubFrame = stateLookup.findVarHandle(stateCls, "subFrame", int.class);
            vhStateAnimInfo = stateLookup.findVarHandle(stateCls, "animationInfo", animCls);
            vhStateFrameTextures = stateLookup.findVarHandle(
                stateCls, "frameTexturesByIndex", Int2ObjectMap.class
            );

            MethodHandles.Lookup animLookup = MethodHandles.privateLookupIn(animCls, base);
            vhAnimFrames = animLookup.findVarHandle(animCls, "frames", List.class);
            vhAnimInterpolate = animLookup.findVarHandle(animCls, "interpolateFrames", boolean.class);
            vhAnimOuter = animLookup.findVarHandle(animCls, "this$0", SpriteContents.class);

            MethodHandles.Lookup frameLookup = MethodHandles.privateLookupIn(frameCls, base);
            vhFrameIndex = frameLookup.findVarHandle(frameCls, "index", int.class);
            vhFrameTime = frameLookup.findVarHandle(frameCls, "time", int.class);

            MethodHandles.Lookup spriteLookup = MethodHandles.privateLookupIn(TextureAtlasSprite.class, base);
            vhSpritePadding = spriteLookup.findVarHandle(TextureAtlasSprite.class, "padding", int.class);
            ready = true;
        } catch (Throwable t) {
            System.err.println("[dx12-gpu-anim-tex] VarHandle init failed: " + t);
        }
        VH_STATE_FRAME = vhStateFrame;
        VH_STATE_SUB_FRAME = vhStateSubFrame;
        VH_STATE_ANIM_INFO = vhStateAnimInfo;
        VH_STATE_FRAME_TEXTURES = vhStateFrameTextures;
        VH_ANIM_FRAMES = vhAnimFrames;
        VH_ANIM_INTERPOLATE = vhAnimInterpolate;
        VH_ANIM_OUTER = vhAnimOuter;
        VH_FRAME_INDEX = vhFrameIndex;
        VH_FRAME_TIME = vhFrameTime;
        VH_SPRITE_PADDING = vhSpritePadding;
        REFLECTION_READY = ready;
    }

    @Unique
    private static boolean dx12$nativeInitAttempted;

    @Unique
    private static boolean dx12$errorLogged;

    /** Wave 7 stub hook: AnimationToggleRegistry may assign a sprite filter predicate here. */
    @Unique
    private static volatile Predicate<Identifier> dx12$animFilter = AnimationToggleRegistry::shouldTickSprite;

    @Unique
    private static ByteBuffer dx12$updateBuf;

    @Unique
    private static int[] dx12$srcASlots = new int[64];

    @Unique
    private static int[] dx12$srcBSlots = new int[64];

    @Unique
    private static int[] dx12$dstX = new int[64];

    @Unique
    private static int[] dx12$dstY = new int[64];

    @Unique
    private static int[] dx12$dstW = new int[64];

    @Unique
    private static int[] dx12$dstH = new int[64];

    @Unique
    private static int[] dx12$dstPad = new int[64];

    @Unique
    private static int[] dx12$flags = new int[64];

    @Unique
    private static float[] dx12$blends = new float[64];

    @Shadow
    private List<TextureAtlasSprite> sprites;

    @Shadow
    private List<SpriteContents.AnimationState> animatedTexturesStates;

    @Shadow
    private int mipLevelCount;

    @Unique
    private List<SpriteContents.AnimationState> dx12$cachedStatesRef;

    @Unique
    private int[] dx12$spriteX;

    @Unique
    private int[] dx12$spriteY;

    @Unique
    private int[] dx12$spriteW;

    @Unique
    private int[] dx12$spriteH;

    @Unique
    private int[] dx12$spritePad;

    @Unique
    private boolean[] dx12$spriteValid;

    @Unique
    private boolean[] dx12$spriteInterp;

    @Unique
    private Identifier[] dx12$spriteIds;

    @Unique
    private boolean dx12$deferredAnimPending;

    @Unique
    private Long2IntOpenHashMap dx12$frameSlotCache;

    @Unique
    private int dx12$resolveFrameSlot(long texViewHandle) {
        Long2IntOpenHashMap cache = this.dx12$frameSlotCache;
        if (cache == null) {
            cache = new Long2IntOpenHashMap();
            cache.defaultReturnValue(-1);
            this.dx12$frameSlotCache = cache;
        }
        int slot = cache.get(texViewHandle);
        if (slot >= 0) {
            return slot;
        }
        slot = Dx12GpuAnimTexNative.registerFrameTex(texViewHandle);
        if (slot >= 0) {
            if (cache.size() < MAX_FRAME_SLOT_CACHE) {
                cache.put(texViewHandle, slot);
            }
        }
        return slot;
    }

    @Unique
    private static boolean dx12$ensureNativeReady() {
        if (!Dx12GpuAnimTexNative.isLibraryLoaded()) {
            return false;
        }
        try {
            if (Dx12GpuAnimTexNative.isReady()) {
                return true;
            }
            if (dx12$nativeInitAttempted) {
                return false;
            }
            dx12$nativeInitAttempted = true;
            return Dx12GpuAnimTexNative.init(INITIAL_CAPACITY);
        } catch (UnsatisfiedLinkError e) {
            dx12$nativeInitAttempted = true;
            return false;
        } catch (Throwable t) {
            dx12$nativeInitAttempted = true;
            if (!dx12$errorLogged) {
                dx12$errorLogged = true;
                System.err.println("[dx12-gpu-anim-tex] init error: " + t);
            }
            return false;
        }
    }

    @Unique
    private static void dx12$ensureScratchCapacity(int count) {
        if (dx12$srcASlots.length < count) {
            int newCap = Math.max(count, dx12$srcASlots.length * 2);
            dx12$srcASlots = new int[newCap];
            dx12$srcBSlots = new int[newCap];
            dx12$dstX = new int[newCap];
            dx12$dstY = new int[newCap];
            dx12$dstW = new int[newCap];
            dx12$dstH = new int[newCap];
            dx12$dstPad = new int[newCap];
            dx12$flags = new int[newCap];
            dx12$blends = new float[newCap];
        }
        int neededBytes = count * UPDATE_STRUCT_BYTES;
        if (dx12$updateBuf == null || dx12$updateBuf.capacity() < neededBytes) {
            int newCapBytes = Math.max(neededBytes, INITIAL_CAPACITY * UPDATE_STRUCT_BYTES);
            dx12$updateBuf = ByteBuffer.allocateDirect(newCapBytes).order(ByteOrder.nativeOrder());
        }
    }

    @Unique
    private void dx12$ensureSpriteCache(List<SpriteContents.AnimationState> states) {
        if (this.dx12$cachedStatesRef == states && this.dx12$spriteX != null) {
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

        IdentityHashMap<SpriteContents, TextureAtlasSprite> byContents = new IdentityHashMap<>();
        List<TextureAtlasSprite> allSprites = this.sprites;
        if (allSprites != null) {
            for (int i = 0, len = allSprites.size(); i < len; i++) {
                TextureAtlasSprite s = allSprites.get(i);
                if (s != null && s.isAnimated()) {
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
            Object animInfo = VH_STATE_ANIM_INFO.get(state);
            if (animInfo == null) {
                continue;
            }
            SpriteContents contents = (SpriteContents) VH_ANIM_OUTER.get(animInfo);
            TextureAtlasSprite sprite = contents != null ? byContents.get(contents) : null;
            if (sprite != null && contents.width() > 0 && contents.height() > 0) {
                xs[i] = sprite.getX();
                ys[i] = sprite.getY();
                ws[i] = contents.width();
                hs[i] = contents.height();
                pads[i] = Math.max(0, (int) VH_SPRITE_PADDING.get(sprite));
                interp[i] = (boolean) VH_ANIM_INTERPOLATE.get(animInfo);
                ids[i] = contents.name();
                valid[i] = true;
            }
        }

        this.dx12$spriteX = xs;
        this.dx12$spriteY = ys;
        this.dx12$spriteW = ws;
        this.dx12$spriteH = hs;
        this.dx12$spritePad = pads;
        this.dx12$spriteValid = valid;
        this.dx12$spriteInterp = interp;
        this.dx12$spriteIds = ids;
        this.dx12$cachedStatesRef = states;
        if (this.dx12$frameSlotCache != null) {
            this.dx12$frameSlotCache.clear();
        }
    }

    @Unique
    private void dx12$invalidateCache() {
        this.dx12$cachedStatesRef = null;
        this.dx12$spriteX = null;
        this.dx12$spriteY = null;
        this.dx12$spriteW = null;
        this.dx12$spriteH = null;
        this.dx12$spritePad = null;
        this.dx12$spriteValid = null;
        this.dx12$spriteInterp = null;
        this.dx12$spriteIds = null;
        this.dx12$deferredAnimPending = false;
        if (this.dx12$frameSlotCache != null) {
            this.dx12$frameSlotCache.clear();
        }
        try {
            if (Dx12GpuAnimTexNative.isAvailable()) {
                Dx12GpuAnimTexNative.clearFrameCache();
            }
        } catch (Throwable ignored) {
        }
    }

    @Inject(method = "uploadAnimationFrames", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$uploadAnimationFramesGpu(CallbackInfo ci) {
        if (!REFLECTION_READY || !GpuAnimTexConfig.shouldUseGpuAnimTex()) {
            return;
        }
        Dx12Config cfg = Dx12Config.getInstance();
        if (!cfg.isAnimBlocksMaster()) {
            this.dx12$deferredAnimPending = false;
            ci.cancel();
            return;
        }
        List<SpriteContents.AnimationState> states = this.animatedTexturesStates;
        if (states == null || states.isEmpty()) {
            this.dx12$deferredAnimPending = false;
            ci.cancel();
            return;
        }
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null || encoder.dx12HasActiveRenderPass()) {
            return;
        }
        if (!(((AbstractTexture) (Object) this).getTexture() instanceof Dx12GpuTexture atlasTex)) {
            return;
        }
        if (atlasTex.isClosed() || atlasTex.handle() == 0L) {
            return;
        }
        if (!dx12$ensureNativeReady()) {
            return;
        }

        int stateCount = states.size();
        int dirtyCount = 0;
        for (int i = 0; i < stateCount; i++) {
            SpriteContents.AnimationState state = states.get(i);
            if (state != null && state.needsToDraw()) {
                dirtyCount++;
            }
        }
        if (dirtyCount == 0) {
            this.dx12$deferredAnimPending = false;
            ci.cancel();
            return;
        }
        // Wave 5C TextureTickDefer: defer heavy animation tick upload by at most 1 frame
        // so animations never stall forever when standing still.
        if (this.dx12$deferredAnimPending) {
            this.dx12$deferredAnimPending = false;
        } else if (cfg.isTextureTickDefer() && dirtyCount >= Math.max(MIN_DIRTY_FOR_GPU, stateCount / 2)) {
            this.dx12$deferredAnimPending = true;
            ci.cancel();
            return;
        }
        if (dirtyCount < MIN_DIRTY_FOR_GPU) {
            return;
        }

        int mips = this.mipLevelCount;
        if (mips <= 0) {
            ci.cancel();
            return;
        }

        try {
            this.dx12$ensureSpriteCache(states);
            dx12$ensureScratchCapacity(dirtyCount);

            int[] srcA = dx12$srcASlots;
            int[] srcB = dx12$srcBSlots;
            int[] dX = dx12$dstX;
            int[] dY = dx12$dstY;
            int[] dW = dx12$dstW;
            int[] dH = dx12$dstH;
            int[] dPad = dx12$dstPad;
            int[] flg = dx12$flags;
            float[] bl = dx12$blends;

            int[] cachedX = this.dx12$spriteX;
            int[] cachedY = this.dx12$spriteY;
            int[] cachedW = this.dx12$spriteW;
            int[] cachedH = this.dx12$spriteH;
            int[] cachedPad = this.dx12$spritePad;
            boolean[] cachedValid = this.dx12$spriteValid;
            boolean[] cachedInterp = this.dx12$spriteInterp;
            Identifier[] cachedIds = this.dx12$spriteIds;
            Predicate<Identifier> animFilter = dx12$animFilter;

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
                        return;
                    }
                    if (cachedInterp[i] != wantInterp) {
                        continue;
                    }
                    if (animFilter != null && cachedIds[i] != null && !animFilter.test(cachedIds[i])) {
                        continue;
                    }
                    Object animInfo = VH_STATE_ANIM_INFO.get(state);
                    @SuppressWarnings("unchecked")
                    List<Object> frames = (List<Object>) VH_ANIM_FRAMES.get(animInfo);
                    if (frames == null || frames.isEmpty()) {
                        continue;
                    }
                    boolean interpolate = wantInterp;
                    int frameIdx = (int) VH_STATE_FRAME.get(state);
                    int subFrame = (int) VH_STATE_SUB_FRAME.get(state);
                    if (frameIdx < 0 || frameIdx >= frames.size()) {
                        return;
                    }
                    @SuppressWarnings("unchecked")
                    Int2ObjectMap<GpuTextureView> texMap =
                        (Int2ObjectMap<GpuTextureView>) VH_STATE_FRAME_TEXTURES.get(state);
                    if (texMap == null) {
                        return;
                    }

                    Object curFrame = frames.get(frameIdx);
                    int curIndex = (int) VH_FRAME_INDEX.get(curFrame);
                    int curTime = (int) VH_FRAME_TIME.get(curFrame);
                    GpuTextureView viewA = texMap.get(curIndex);
                    if (!(viewA instanceof Dx12GpuTextureView dxViewA)
                        || dxViewA.isClosed() || dxViewA.handle() == 0L) {
                        return;
                    }
                    int slotA = this.dx12$resolveFrameSlot(dxViewA.handle());
                    if (slotA < 0) {
                        return;
                    }

                    int slotB = slotA;
                    int flag = 0;
                    float blend = 0.0f;
                    if (interpolate) {
                        int nextIdx = (frameIdx + 1) % frames.size();
                        Object nextFrame = frames.get(nextIdx);
                        int nextIndex = (int) VH_FRAME_INDEX.get(nextFrame);
                        GpuTextureView viewB = texMap.get(nextIndex);
                        if (!(viewB instanceof Dx12GpuTextureView dxViewB)
                            || dxViewB.isClosed() || dxViewB.handle() == 0L) {
                            return;
                        }
                        slotB = this.dx12$resolveFrameSlot(dxViewB.handle());
                        if (slotB < 0) {
                            return;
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

            if (outIdx == 0) {
                ci.cancel();
                return;
            }

            encoder.dx12EnsureListOpen();
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                return;
            }

            ByteBuffer buf = dx12$updateBuf;
            long atlasHandle = atlasTex.handle();
            int totalDispatched = 0;
            for (int mip = 0; mip < mips; mip++) {
                buf.clear();
                for (int i = 0; i < outIdx; i++) {
                    buf.putInt(srcA[i]);
                    buf.putInt(srcB[i]);
                    buf.putInt(dX[i] >> mip);
                    buf.putInt(dY[i] >> mip);
                    buf.putInt(Math.max(1, dW[i] >> mip));
                    buf.putInt(Math.max(1, dH[i] >> mip));
                    buf.putInt(mip);
                    buf.putInt(flg[i]);
                    buf.putFloat(bl[i]);
                    buf.putInt(dPad[i] >> mip);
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
                    return;
                }
                totalDispatched += outIdx;
            }

            if (totalDispatched > 0) {
                encoder.dx12InvalidatePipelineCache();
            }
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ANIM_TEX, totalDispatched, 0, 0L);
            ci.cancel();
        } catch (Throwable t) {
            if (!dx12$errorLogged) {
                dx12$errorLogged = true;
                System.err.println("[dx12-gpu-anim-tex] dispatch error: " + t);
            }
        }
    }

    @Inject(method = "clearTextureData", at = @At("HEAD"), remap = false)
    private void dx12$clearAnimCacheOnClear(CallbackInfo ci) {
        this.dx12$invalidateCache();
    }

    @Inject(method = "releaseTextures", at = @At("HEAD"), remap = false)
    private void dx12$clearAnimCacheOnRelease(CallbackInfo ci) {
        this.dx12$invalidateCache();
    }
}
