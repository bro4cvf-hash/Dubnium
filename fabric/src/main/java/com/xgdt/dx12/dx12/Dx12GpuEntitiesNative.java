package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for DirectXmod's GPU-driven, instanced, bindless entity renderer.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_<method>}.
 */
public final class Dx12GpuEntitiesNative {
    static {
        Dx12Native.isLoaded();
    }

    private Dx12GpuEntitiesNative() {}

    public static boolean isLibraryLoaded() {
        return Dx12Native.isLoaded();
    }

    public static native boolean init(int maxArenaVertices, int maxArenaIndices, int maxInstances, int maxShadows);
    public static native void shutdown();
    public static native boolean isReady();

    public static native int allocMesh(int vertexCount, int indexCount, long[] outHandles2);
    public static native void freeMesh(int baseVertex, int vertexCount, int baseIndex, int indexCount);
    public static native boolean uploadMesh(ByteBuffer vertSrc, int vertSrcOffset, int dstVertexOffset, int vertexCount,
                                            ByteBuffer idxSrc, int idxSrcOffset, int dstIndexOffset, int indexCount);
    public static native void flushMeshUploads(long cmdCtx);
    public static native void prepareFrame(long cmdCtx, long lightmapViewHandle, long shadowTexViewHandle);
    public static native boolean syncMeshesRange(ByteBuffer meshes16, int srcOffset, int dstStart, int count);
    public static native boolean syncSpritesRange(ByteBuffer sprites16, int srcOffset, int dstStart, int count);

    public static native int registerSkin(long textureViewHandle);
    public static native void unregisterSkin(int skinSlot);

    public static native boolean setFrameUniforms(long cmdCtx, ByteBuffer uniforms256, int byteOffset);
    public static native void renderParts(long cmdCtx, int pass, ByteBuffer partInstances, int byteOffset, int instanceCount,
                                          long lightmapViewHandle, boolean hasDepth, boolean flipY, int width, int height);
    public static native void renderShadows(long cmdCtx, ByteBuffer shadowInstances, int byteOffset, int shadowCount,
                                            long shadowTexViewHandle, boolean hasDepth, boolean flipY, int width, int height);

    public static native int getActiveSkinCount();
    public static native int getArenaUsedVertices();
    public static native String getLastError();
}
