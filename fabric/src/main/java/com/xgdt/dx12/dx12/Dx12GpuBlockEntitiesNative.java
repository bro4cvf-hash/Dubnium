package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for DirectXmod's dedicated GPU-driven static block-entity renderer.
 * Symbols are exported by dx12_mc.dll under
 * {@code Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_<method>}.
 */
public final class Dx12GpuBlockEntitiesNative {
    static {
        Dx12Native.isLoaded();
    }

    private Dx12GpuBlockEntitiesNative() {}

    public static boolean isLibraryLoaded() {
        return Dx12Native.isLoaded();
    }

    public static native boolean init(int maxInstances);
    public static native void shutdown();
    public static native boolean isReady();

    public static native boolean syncBasesRange(ByteBuffer buf, int byteOffset, int dstStart, int count);
    public static native boolean syncMeshesRange(ByteBuffer buf, int byteOffset, int dstStart, int count);
    public static native boolean syncSpritesRange(ByteBuffer buf, int byteOffset, int dstStart, int count);

    public static native boolean uploadSection(long sectionKey, int ox, int oy, int oz, int passMode,
                                                 float minX, float minY, float minZ,
                                                 float maxX, float maxY, float maxZ,
                                                 ByteBuffer instBuf, int byteOffset, int instanceCount);
    public static native void removeSection(long sectionKey);
    public static native void clearSections();

    public static native void flushUploads(long cmdCtx);
    public static native boolean hasPendingUploads();

    public static native boolean setFrameUniforms(long cmdCtx, ByteBuffer uniforms256, int byteOffset);
    public static native boolean prepareAndCull(long cmdCtx, double camX, double camY, double camZ,
                                                  long lightmapViewHandle, boolean hasDepth, boolean flipY,
                                                  boolean enableHiZ, float maxDistBlocks);
    public static native void drawPrepared(long cmdCtx, boolean hasDepth, int width, int height);
    public static native void cullAndRender(long cmdCtx, double camX, double camY, double camZ,
                                            long lightmapViewHandle, boolean hasDepth, boolean flipY,
                                            boolean enableHiZ, float maxDistBlocks, int width, int height);

    public static native int getSectionCount();
    public static native int getDrawRangeCount();
    public static native int getInstanceCount();
    public static native int getBasisCount();
    public static native int getMeshCount();
    public static native int getSpriteCount();
    public static native String getLastError();
}
