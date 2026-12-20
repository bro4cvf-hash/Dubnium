package com.xgdt.dx12.dx12;

/**
 * JNI bridge for DirectXmod's unified native-first D3D12 frame graph coordinator.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12FrameGraphNative_<method>}.
 */
public final class Dx12FrameGraphNative {
    private static volatile boolean probed;
    private static volatile boolean available;

    static {
        Dx12Native.isLoaded();
    }

    private Dx12FrameGraphNative() {}

    public static boolean isLibraryLoaded() {
        return Dx12Native.isLoaded();
    }

    public static boolean isAvailable() {
        if (!Dx12Native.isLoaded()) {
            return false;
        }
        if (probed) {
            return available;
        }
        synchronized (Dx12FrameGraphNative.class) {
            if (probed) {
                return available;
            }
            boolean ok = false;
            try {
                getStats();
                ok = true;
            } catch (UnsatisfiedLinkError ignored) {
                ok = false;
            }
            available = ok;
            probed = true;
            return ok;
        }
    }

    public static void markUnavailable() {
        available = false;
        probed = true;
    }

    public static native boolean runPrologue(
            long ctx,
            long depthTexHandle,
            int depthW,
            int depthH,
            int maxSectionCount,
            boolean flushTerrain,
            boolean flushEntities,
            boolean flushItems);

    public static native boolean renderTerrainOpaque(
            long ctx,
            long atlasView,
            long lightmapView,
            long samplerObj,
            boolean hasDepth,
            boolean flipY,
            int width,
            int height);

    public static native boolean renderTerrainTranslucent(
            long ctx,
            long atlasView,
            long lightmapView,
            long samplerObj,
            boolean hasDepth,
            boolean flipY,
            int width,
            int height);

    public static native long[] getStats();
}
