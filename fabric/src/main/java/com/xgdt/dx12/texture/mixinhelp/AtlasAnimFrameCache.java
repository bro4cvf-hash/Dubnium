package com.xgdt.dx12.texture.mixinhelp;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.texture.SpriteContents;

/**
 * Flat per-sprite animation frame cache eliminating repeated {@code VarHandle},
 * {@code Int2ObjectMap}, and {@code Long2IntOpenHashMap} lookups during 20 Hz ticks.
 *
 * <p>Keyed by the atlas's {@code List<AnimationState>} identity and size; slot IDs
 * are reset whenever the native frame-cache generation changes.
 */
final class AtlasAnimFrameCache {

    private List<SpriteContents.AnimationState> statesRef;
    private int stateCount;
    int[] frameOffsets;
    int[] frameCounts;
    int[] frameSlots;
    int[] frameTimes;
    int[] frameIndices;

    boolean matches(List<SpriteContents.AnimationState> states) {
        return states != null
            && this.statesRef == states
            && this.frameCounts != null
            && this.stateCount == states.size();
    }

    void rebuild(List<SpriteContents.AnimationState> states) {
        int n = states.size();
        int[] offsets = new int[n];
        int[] counts = new int[n];
        int totalFrames = 0;

        for (int i = 0; i < n; i++) {
            SpriteContents.AnimationState state = states.get(i);
            if (state == null) {
                continue;
            }
            Object animInfo = AnimTexHandles.VH_STATE_ANIM_INFO.get(state);
            if (animInfo == null) {
                continue;
            }
            @SuppressWarnings("unchecked")
            List<Object> frames = (List<Object>) AnimTexHandles.VH_ANIM_FRAMES.get(animInfo);
            if (frames == null || frames.isEmpty()) {
                continue;
            }
            int len = frames.size();
            offsets[i] = totalFrames;
            counts[i] = len;
            totalFrames += len;
        }

        int[] slots = new int[totalFrames];
        Arrays.fill(slots, -1);
        int[] times = new int[totalFrames];
        int[] indices = new int[totalFrames];

        for (int i = 0; i < n; i++) {
            int len = counts[i];
            if (len == 0) {
                continue;
            }
            SpriteContents.AnimationState state = states.get(i);
            Object animInfo = AnimTexHandles.VH_STATE_ANIM_INFO.get(state);
            @SuppressWarnings("unchecked")
            List<Object> frames = (List<Object>) AnimTexHandles.VH_ANIM_FRAMES.get(animInfo);
            int base = offsets[i];
            for (int f = 0; f < len; f++) {
                Object frame = frames.get(f);
                indices[base + f] = (int) AnimTexHandles.VH_FRAME_INDEX.get(frame);
                times[base + f] = (int) AnimTexHandles.VH_FRAME_TIME.get(frame);
            }
        }

        this.frameOffsets = offsets;
        this.frameCounts = counts;
        this.frameSlots = slots;
        this.frameTimes = times;
        this.frameIndices = indices;
        this.statesRef = states;
        this.stateCount = n;
    }

    int resolveSlot(AtlasAnimCache cache, SpriteContents.AnimationState state, int flatIdx) {
        int slot = this.frameSlots[flatIdx];
        if (slot >= 0) {
            return slot;
        }
        @SuppressWarnings("unchecked")
        Int2ObjectMap<GpuTextureView> texMap =
            (Int2ObjectMap<GpuTextureView>) AnimTexHandles.VH_STATE_FRAME_TEXTURES.get(state);
        if (texMap == null) {
            return -1;
        }
        GpuTextureView view = texMap.get(this.frameIndices[flatIdx]);
        if (!(view instanceof Dx12GpuTextureView dxView) || dxView.isClosed() || dxView.handle() == 0L) {
            return -1;
        }
        slot = cache.resolveFrameSlot(dxView.handle());
        if (slot >= 0) {
            this.frameSlots[flatIdx] = slot;
        }
        return slot;
    }

    void resetSlots() {
        if (this.frameSlots != null) {
            Arrays.fill(this.frameSlots, -1);
        }
    }

    void clear() {
        this.statesRef = null;
        this.stateCount = 0;
        this.frameOffsets = null;
        this.frameCounts = null;
        this.frameSlots = null;
        this.frameTimes = null;
        this.frameIndices = null;
    }
}
