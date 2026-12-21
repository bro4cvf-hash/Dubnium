package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Thread-local off-heap scratch buffers for {@link GpuTerrainVertexPacker}.
 */
final class GpuTerrainVertexPackScratch {
    final GpuTerrainVertexPacker.PackResult result = new GpuTerrainVertexPacker.PackResult();
    final GpuTerrainVertexPacker.TranslucentPackResult translucentResult =
            new GpuTerrainVertexPacker.TranslucentPackResult();
    ByteBuffer solidOut = allocateDirectLE(64 * 1024);
    ByteBuffer cutoutOut = allocateDirectLE(32 * 1024);
    ByteBuffer translucentOut = allocateDirectLE(32 * 1024);
    byte[] solidQuadBucket = new byte[4096];
    byte[] cutoutQuadDest = new byte[4096]; // bit 7 = downgraded to SOLID, bits 0..2 = bucket
    final int[] solidCursor = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
    final int[] cutoutCursor = new int[GpuTerrainVertexPacker.BUCKET_COUNT];

    void ensureSolidOut(int bytesNeeded) {
        if (solidOut.capacity() < bytesNeeded) {
            solidOut = allocateDirectLE(growCapacity(solidOut.capacity(), bytesNeeded));
        }
        solidOut.clear();
        solidOut.limit(bytesNeeded);
    }

    void ensureCutoutOut(int bytesNeeded) {
        if (cutoutOut.capacity() < bytesNeeded) {
            cutoutOut = allocateDirectLE(growCapacity(cutoutOut.capacity(), bytesNeeded));
        }
        cutoutOut.clear();
        cutoutOut.limit(bytesNeeded);
    }

    void ensureTranslucentOut(int bytesNeeded) {
        if (translucentOut.capacity() < bytesNeeded) {
            translucentOut = allocateDirectLE(growCapacity(translucentOut.capacity(), bytesNeeded));
        }
        translucentOut.clear();
        translucentOut.limit(bytesNeeded);
    }

    void ensureSolidQuads(int quads) {
        if (solidQuadBucket.length < quads) {
            solidQuadBucket = new byte[growCapacity(solidQuadBucket.length, quads)];
        }
    }

    void ensureCutoutQuads(int quads) {
        if (cutoutQuadDest.length < quads) {
            cutoutQuadDest = new byte[growCapacity(cutoutQuadDest.length, quads)];
        }
    }

    private static int growCapacity(int current, int needed) {
        int next = Math.max(current, 64);
        while (next < needed) {
            next = Math.max(next * 2, needed);
        }
        return next;
    }

    private static ByteBuffer allocateDirectLE(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
}
