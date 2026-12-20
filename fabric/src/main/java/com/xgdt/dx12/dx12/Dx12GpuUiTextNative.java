package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for DirectXmod's GPU-driven world text glyph and 2D HUD quad renderer.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_<method>}.
 */
public final class Dx12GpuUiTextNative {
    static {
        Dx12Native.isLoaded();
    }

    private Dx12GpuUiTextNative() {}

    public static boolean isLibraryLoaded() {
        return Dx12Native.isLoaded();
    }

    public static boolean isAvailable() {
        if (!Dx12Native.isLoaded()) {
            return false;
        }
        try {
            return isReady();
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    public static native boolean init(int maxGlyphs, int maxUiQuads);
    public static native void shutdown();
    public static native boolean isReady();
    public static native void beginFrame();

    public static native int registerUiTex(long texViewHandle);
    public static native void clearUiTexCache();

    public static native boolean setFrameUniforms(long cmdCtx, ByteBuffer buf, int offset);
    public static native boolean renderGlyphs(long cmdCtx, ByteBuffer instances, int offset, int count,
                                              long fontTexViewHandle, long lightmapViewHandle,
                                              boolean seeThrough, boolean hasDepth, boolean flipY,
                                              int width, int height);
    public static native boolean renderUiQuads(long cmdCtx, ByteBuffer instances, int offset, int count,
                                               int width, int height, boolean hasDepth);

    public static boolean renderUiQuads(long cmdCtx, ByteBuffer instances, int offset, int count,
                                        int width, int height) {
        return renderUiQuads(cmdCtx, instances, offset, count, width, height, false);
    }
}
