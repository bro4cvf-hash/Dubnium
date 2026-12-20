package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for DirectXmod's GPU-driven instanced item renderer.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_<method>}.
 */
public final class Dx12GpuItemsNative {
    static {
        Dx12Native.isLoaded();
    }

    private Dx12GpuItemsNative() {}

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

    public static native boolean init(int maxVerts, int maxIndices, int maxInstances);
    public static native void shutdown();
    public static native boolean isReady();
    public static native void beginFrame();

    public static native int allocMesh(int vertCount, int idxCount, long[] outBaseVertAndIdx);
    public static native boolean uploadMesh(ByteBuffer verts, int vOff, int baseVertex, int vertCount,
                                            ByteBuffer indices, int iOff, int baseIndex, int idxCount);
    public static native void freeMesh(int baseVertex, int vertCount, int baseIndex, int idxCount);
    public static native boolean flushUploads(long cmdCtx);

    public static native boolean setFrameUniforms(long cmdCtx, ByteBuffer buf, int offset);
    public static native boolean renderPass(long cmdCtx, int pass, ByteBuffer instances, int offset, int count,
                                            long atlasViewHandle, long lightmapViewHandle,
                                            boolean hasDepth, boolean flipY, int width, int height);
}
