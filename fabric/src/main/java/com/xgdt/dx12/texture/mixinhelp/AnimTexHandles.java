package com.xgdt.dx12.texture.mixinhelp;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/**
 * Reflection {@link VarHandle} cache for {@link SpriteContents.AnimationState},
 * {@code AnimatedTexture}, {@code FrameInfo}, and {@link TextureAtlasSprite}.
 */
public final class AnimTexHandles {

    public static final boolean REFLECTION_READY;
    public static final VarHandle VH_STATE_FRAME;
    public static final VarHandle VH_STATE_SUB_FRAME;
    public static final VarHandle VH_STATE_ANIM_INFO;
    public static final VarHandle VH_STATE_FRAME_TEXTURES;
    public static final VarHandle VH_ANIM_FRAMES;
    public static final VarHandle VH_ANIM_INTERPOLATE;
    public static final VarHandle VH_ANIM_OUTER;
    public static final VarHandle VH_FRAME_INDEX;
    public static final VarHandle VH_FRAME_TIME;
    public static final VarHandle VH_SPRITE_PADDING;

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

    private AnimTexHandles() {
    }
}
