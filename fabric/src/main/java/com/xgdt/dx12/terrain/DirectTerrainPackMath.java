package com.xgdt.dx12.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.minecraft.core.Direction;

/**
 * Shared vertex packing, normal classification, and color/light conversion helpers
 * for {@link DirectTerrainMesher}.
 */
final class DirectTerrainPackMath {
    static final int PACKED_STRIDE_16 = GpuTerrainVertexPacker.PACKED_STRIDE_16;
    static final int PACKED_STRIDE_20 = GpuTerrainVertexPacker.PACKED_STRIDE_20;
    static final int BUCKET_COUNT = GpuTerrainVertexPacker.BUCKET_COUNT;

    static final float POS_OFFSET = 16.0f;
    static final float POS_MIN = -16.0f;
    static final float POS_MAX = 47.99f;
    static final float POS_SCALE = 1024.0f;
    private static final float NORMAL_AXIS_THRESHOLD = 0.99f;
    private static final float NORMAL_AXIS_THRESHOLD_SQ = NORMAL_AXIS_THRESHOLD * NORMAL_AXIS_THRESHOLD;
    private static final float NORMAL_EPSILON_SQ = 1e-12f;

    static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private DirectTerrainPackMath() {}

    /**
     * Converts MC's packed {@code ARGB} int (from {@link QuadInstance#getColor(int)} or
     * {@link VertexConsumer#setColor(int)}) into the little-endian {@code RGBA8_UNORM}
     * ({@code ABGR}) int stored by {@code BufferBuilder.putRgba} and {@link GpuTerrainVertexPacker}.
     */
    static int argbToAbgr(int argb) {
        return (argb & 0xFF00FF00)
                | ((argb & 0x00FF0000) >>> 16)
                | ((argb & 0x000000FF) << 16);
    }

    /**
     * Maps MC 26.2 {@link Direction} to our cardinal bucket index:
     * {@code 0:+X(EAST), 1:-X(WEST), 2:+Y(UP), 3:-Y(DOWN), 4:+Z(SOUTH), 5:-Z(NORTH)},
     * or {@code -1} if {@code dir == null}.
     */
    static int directionToBucket(Direction dir) {
        if (dir == null) {
            return -1;
        }
        return switch (dir) {
            case EAST -> 0;
            case WEST -> 1;
            case UP -> 2;
            case DOWN -> 3;
            case SOUTH -> 4;
            case NORTH -> 5;
        };
    }

    /**
     * Packs MC's packed lightmap integer ({@code (sky << 16) | block}) into the exact
     * 16-bit light field produced by {@link GpuTerrainVertexPacker}.
     */
    static short packLightFromPacked(int packedLight) {
        int uv2x = (short) (packedLight & 0xFFFF);
        int uv2y = (short) ((packedLight >>> 16) & 0xFFFF);
        return (short) (clampU8(uv2x) | (clampU8(uv2y) << 8));
    }

    /**
     * Exact vertex packing matching {@link GpuTerrainVertexPackMath#packQuad} word-for-word.
     */
    static void writePackedVertex(
            int[] dst,
            int intOff,
            float x,
            float y,
            float z,
            int abgrColor,
            float u,
            float v,
            int packedLight,
            boolean use20ByteVerts) {
        int px = clampU16(Math.round((x + POS_OFFSET) * POS_SCALE));
        int py = clampU16(Math.round((y + POS_OFFSET) * POS_SCALE));
        int pz = clampU16(Math.round((z + POS_OFFSET) * POS_SCALE));
        int light = packLightFromPacked(packedLight) & 0xFFFF;

        dst[intOff] = (px & 0xFFFF) | ((py & 0xFFFF) << 16);
        dst[intOff + 1] = (pz & 0xFFFF) | (light << 16);
        dst[intOff + 2] = abgrColor;
        if (use20ByteVerts) {
            dst[intOff + 3] = Float.floatToRawIntBits(u);
            dst[intOff + 4] = Float.floatToRawIntBits(v);
        } else {
            int pu = clampU16(Math.round(u * 65535.0f));
            int pv = clampU16(Math.round(v * 65535.0f));
            dst[intOff + 3] = (pu & 0xFFFF) | ((pv & 0xFFFF) << 16);
        }
    }

    static int classifyNormalBucket(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2) {
        float e1x = x1 - x0, e1y = y1 - y0, e1z = z1 - z0;
        float e2x = x2 - x0, e2y = y2 - y0, e2z = z2 - z0;
        float nx = e1y * e2z - e1z * e2y;
        float ny = e1z * e2x - e1x * e2z;
        float nz = e1x * e2y - e1y * e2x;
        float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq <= NORMAL_EPSILON_SQ) {
            return 6;
        }
        float threshSq = NORMAL_AXIS_THRESHOLD_SQ * lenSq;
        if (nx * nx >= threshSq) return nx > 0.0f ? 0 : 1; // +X / -X
        if (ny * ny >= threshSq) return ny > 0.0f ? 2 : 3; // +Y / -Y
        if (nz * nz >= threshSq) return nz > 0.0f ? 4 : 5; // +Z / -Z
        return 6;
    }

    static int[] growIntArray(int[] arr, int needed) {
        int next = Math.max(arr.length, 64);
        while (next < needed) {
            next = Math.max(next * 2, needed);
        }
        return Arrays.copyOf(arr, next);
    }

    static int clampU8(int value) {
        if (value < 0) return 0;
        if (value > 255) return 255;
        return value;
    }

    static int clampU16(int value) {
        if (value < 0) return 0;
        if (value > 65535) return 65535;
        return value;
    }
}
