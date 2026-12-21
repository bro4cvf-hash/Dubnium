package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for DirectXmod's GPU compute animated texture atlas updater.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_<method>}.
 */
public final class Dx12GpuAnimTexNative {
    static {
        Dx12Native.isLoaded();
    }

    private Dx12GpuAnimTexNative() {}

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

    public static native boolean init(int maxUpdatesPerDispatch);
    public static native void shutdown();
    public static native boolean isReady();
    public static native int registerFrameTex(long texViewHandle);
    public static native void clearFrameCache();
    public static native long getCacheGeneration();
    public static native boolean dispatchAtlasUpdates(long cmdCtx, long atlasTexHandle, int mipLevel,
                                                      ByteBuffer updates, int offset, int count);
    public static native boolean dispatchAtlasUpdatesEx(long cmdCtx, long atlasTexHandle, int mipLevel,
                                                        ByteBuffer updates, int offset, int count,
                                                        boolean keepAtlasInUav);
    public static native boolean dispatchAtlasMips(long cmdCtx, long atlasTexHandle,
                                                   int[] mipLevels, int[] counts, int mipCount,
                                                   ByteBuffer updates, int offset, int totalUpdates);
    public static native void finalizeAtlas(long cmdCtx, long atlasTexHandle);
}
