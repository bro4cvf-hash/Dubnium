package com.xgdt.dx12.dx12;

import java.nio.ByteBuffer;

/**
 * Low-level JNI bridge for the native {@code Dx12Scene} frame-graph and
 * persistent {@code MemorySegment}-backed dynamic/static upload slabs.
 *
 * <p>Library loading is delegated to {@link Dx12Native#isLoaded()}.
 * Native symbols follow the {@code Java_com_xgdt_dx12_dx12_Dx12SceneNative_*}
 * naming convention matching {@code jni_bridge*.cpp}.
 */
public final class Dx12SceneNative {
    private Dx12SceneNative() {}

    /** Returns {@code true} if {@code dx12_mc.dll} has been loaded by {@link Dx12Native}. */
    public static boolean isLoaded() {
        return Dx12Native.isLoaded();
    }

    public static native boolean init(int maxArenaVerts, int maxSections, int maxInstances, boolean use20ByteVerts);

    public static native void shutdown();

    public static native boolean isReady();

    public static native boolean isGpuUploadHeap();

    public static native boolean isAsyncCopyQueueActive();

    public static native int getVertexStrideBytes();

    public static native ByteBuffer mapDynamicRing();

    public static native ByteBuffer mapStaticUploadSlab();

    public static native int getDynamicSlotBytes();

    public static native int getStaticSlabSlotBytes();

    public static native int beginFrameSlot(int frameSlot);

    public static native long submitStaticTerrainCopies(
            int slabSlot,
            int sectionOpCount,
            ByteBuffer sectionOps,
            int copyOpCount,
            ByteBuffer copyOps);

    public static native int pollCompletedStaticCopies();

    public static native long submitStaticTerrainCopiesToActiveTerrain(
            long cmdCtx,
            int slabSlot,
            int sectionOpCount,
            ByteBuffer sectionOps,
            int copyOpCount,
            ByteBuffer copyOps);

    public static native void flushPendingStaticCopies(long cmdCtx);

    public static native boolean runPrologue(
            long cmdCtx,
            long depthTexHandle,
            int depthW,
            int depthH,
            int maxSectionCount,
            boolean flushTerrain,
            boolean flushEntities,
            boolean flushItems);

    public static native boolean executeFrameGraph(
            long cmdCtx,
            int frameSlot,
            long colorTex,
            long depthTex,
            int width,
            int height,
            int cmdCount,
            int cmdOffset);

    public static native long getLastCopyFence();

    public static native long getCompletedCopyFence();

    public static native int getValidSectionCount();

    public static native int getPendingCopySectionCount();

    public static native String getLastError();
}
