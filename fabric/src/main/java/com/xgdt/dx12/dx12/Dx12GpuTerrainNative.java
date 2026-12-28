package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * JNI bridge for the native GPU-driven D3D12 terrain engine (dx12_mc.dll).
 *
 * <p>Native library loading is delegated to {@link Dx12Native}, which performs
 * byte-for-byte extraction from the mod JAR into {@code <user.dir>/dx12mod/}.
 */
public final class Dx12GpuTerrainNative {
    static {
        // Ensure dx12_mc.dll is extracted and loaded via Dx12Native.
        Dx12Native.isLoaded();
    }

    private Dx12GpuTerrainNative() {}

    /** Returns {@code true} if {@code dx12_mc.dll} was successfully loaded by {@link Dx12Native}. */
    public static boolean isLibraryLoaded() {
        return Dx12Native.isLoaded();
    }

    public static native boolean init(int maxVertices, int maxSections, boolean use20ByteVerts);
    public static native void shutdown();
    public static native boolean isReady();
    public static native int getMeshShaderTier();
    public static native int getRaytracingTier();

    public static native int allocVertices(int vertexCount);
    public static native void freeVertices(int vertexStart, int vertexCount);
    public static native boolean uploadVertices(ByteBuffer src, int srcOffset, int dstVertexOffset, int vertexCount);
    public static native boolean updateSection(int sectionSlot, ByteBuffer desc176, int byteOffset);
    public static native void removeSection(int sectionSlot);
    public static native void flushUploads(long cmdCtx);

    public static native boolean setFrameUniforms(long cmdCtx, ByteBuffer frameUniforms256, int byteOffset);
    public static native boolean setGraphVisBits(long cmdCtx, ByteBuffer bits, int byteOffset, int wordCount);
    public static native void buildHiZ(long cmdCtx, long depthTexHandle, int width, int height);
    public static native void dispatchCull(long cmdCtx, int maxSectionSlot);
    public static native void renderPass(long cmdCtx, int pass, long atlasViewHandle, long lightmapViewHandle, long samplerHandle, boolean useDepth, boolean flipY, int width, int height);
    public static native void renderSolidAndCutout(long cmdCtx, long atlasViewHandle, long lightmapViewHandle, long samplerHandle, boolean useDepth, boolean flipY, int width, int height);
    public static native void renderTranslucent(long cmdCtx, long atlasViewHandle, long lightmapViewHandle, long samplerHandle, boolean useDepth, boolean flipY, int width, int height);
    public static native boolean isTwoPhaseHiZSupported();
    public static native void renderPhase1Solid(long cmdCtx, long atlasViewHandle, long lightmapViewHandle, long samplerHandle, boolean useDepth, boolean flipY, int width, int height);
    public static native void renderPhase2SolidAndCutout(long cmdCtx, long atlasViewHandle, long lightmapViewHandle, long samplerHandle, boolean useDepth, boolean flipY, int width, int height);

    public static native int getArenaUsedVertices();
    public static native int getArenaCapacityVertices();
    public static native int getActiveSectionCount();
    public static native String getLastError();
}
