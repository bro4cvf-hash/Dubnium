package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for DirectXmod's GPU-driven instanced weather column renderer.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_<method>}.
 */
public final class Dx12GpuWeatherNative {
    static {
        Dx12Native.isLoaded();
    }

    private Dx12GpuWeatherNative() {}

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

    public static native boolean init(int maxColumns);
    public static native void shutdown();
    public static native boolean isReady();
    public static native void beginFrame();
    public static native boolean setFrameUniforms(long cmdCtx, ByteBuffer buf, int offset);
    public static native boolean renderColumns(long cmdCtx, ByteBuffer columns, int offset, int count,
                                                 long textureViewHandle, long lightmapViewHandle,
                                                 boolean isSnow, boolean hasDepth, boolean flipY,
                                                 int width, int height);
}
