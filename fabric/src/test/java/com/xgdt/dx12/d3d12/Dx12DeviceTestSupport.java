package com.xgdt.dx12.d3d12;

import com.xgdt.dx12.dx12.Dx12Native;
import java.nio.ByteBuffer;
import static org.junit.jupiter.api.Assertions.*;

/** Shared GPU test fixtures and helpers for {@code com.xgdt.dx12.d3d12} tests. */
final class Dx12DeviceTestSupport {

    private Dx12DeviceTestSupport() {
    }

    /** 写入可重复计算的 RGBA8 图案；上传/读回两端都用同一公式生成期望值。 */
    static void fillPattern(ByteBuffer buf, int w, int h, int seed) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = (y * w + x) * 4;
                buf.put(i, (byte) (x * 13 + y * 7 + seed));
                buf.put(i + 1, (byte) (x * 5 + y * 11 + seed * 3));
                buf.put(i + 2, (byte) (x * 3 + y * 17 + seed * 5));
                buf.put(i + 3, (byte) 0xFF);
            }
        }
    }

    /** 比较纹理 (dx,dy) 处 w×h 区域与 {@link #fillPattern} 的期望值。 */
    static int countMismatches(ByteBuffer out, int texW, int dx, int dy,
                               int w, int h, int seed) {
        int bad = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int o = ((dy + y) * texW + (dx + x)) * 4;
                int er = (x * 13 + y * 7 + seed) & 0xFF;
                int eg = (x * 5 + y * 11 + seed * 3) & 0xFF;
                int eb = (x * 3 + y * 17 + seed * 5) & 0xFF;
                int ar = out.get(o) & 0xFF;
                int ag = out.get(o + 1) & 0xFF;
                int ab = out.get(o + 2) & 0xFF;
                int aa = out.get(o + 3) & 0xFF;
                if (ar != er || ag != eg || ab != eb || aa != 0xFF) {
                    ++bad;
                }
            }
        }
        return bad;
    }

    /** 剔除计数的快照（对应分量见 Counters 字段）。 */
    static final class Counters {
        int innerOpaque;
        int nearGlass;
        int restOpaque;
        int farGlass;
    }

    /** 把一条剔除条目写进 UPLOAD 缓冲（布局必须和 HLSL 的 Entry 完全一致）。 */
    static void writeEntry(long entries, float minX, float minY, float minZ,
                           float maxX, float maxY, float maxZ,
                           int opaqueIndices, int glassIndices) {
        ByteBuffer e = Dx12Native.dx12MapBuffer(entries, 0, 48L, false, true);
        assertNotNull(e, "entry buffer must be mappable");
        e.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        e.putFloat(0, minX);
        e.putFloat(4, minY);
        e.putFloat(8, minZ);
        e.putFloat(12, 0f);
        e.putFloat(16, maxX);
        e.putFloat(20, maxY);
        e.putFloat(24, maxZ);
        e.putFloat(28, 0f);
        e.putInt(32, 0);              // 不透明 baseVertex
        e.putInt(36, opaqueIndices);  // 不透明索引数
        e.putInt(40, 0);              // 水 baseVertex
        e.putInt(44, glassIndices);   // 玻璃索引数
        Dx12Native.dx12UnmapBuffer(entries);
    }

    /** 正交投影 + 反向 Z：z_ndc = 1 - z/2048，x/y 用 ±2000 映射到 NDC。 */
    static float[] orthoViewProj() {
        org.joml.Matrix4f m = new org.joml.Matrix4f();
        m.m00(1f / 2000f);
        m.m11(1f / 2000f);
        m.m22(-1f / 2048f);
        m.m32(1f);
        float[] vp = new float[16];
        m.get(vp);
        return vp;
    }

    /**
     * 跑一次「填网格 → 清计数（可选）→ 剔除 dispatch → 回读计数」。
     */
    static void runCull(long ctx, long pipeline, long entries, long gridUpload,
                        long grid, long opaqueArgs, long glassArgs, long farOpaque,
                        long farGlass, long counters, long readback, float[] vp,
                        float gridValue, float innerRadius, int mode, int clearMask,
                        Counters out) {
        runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs, farOpaque,
            farGlass, counters, readback, vp, gridValue, innerRadius, mode, clearMask, 0, out);
    }

    /** 同 {@link #runCull}，但可以把网格上方 skyRows 行填成天空（深度 0）。 */
    static void runCull(long ctx, long pipeline, long entries, long gridUpload,
                        long grid, long opaqueArgs, long glassArgs, long farOpaque,
                        long farGlass, long counters, long readback, float[] vp,
                        float gridValue, float innerRadius, int mode, int clearMask,
                        int skyRows, Counters out) {
        final int GRID = 128;
        final long gridBytes = (long) GRID * GRID * 4L;
        ByteBuffer up = Dx12Native.dx12MapBuffer(gridUpload, 0, gridBytes, false, true);
        assertNotNull(up, "grid upload buffer must be mappable");
        up.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int y = 0; y < GRID; y++) {
            for (int x = 0; x < GRID; x++) {
                // skyRows 用来模拟屏幕上方那部分天空：该区域深度 0。
                up.putFloat((y * GRID + x) * 4, y < skyRows ? 0f : gridValue);
            }
        }
        Dx12Native.dx12UnmapBuffer(gridUpload);

        int[] c = new int[28];
        for (int i = 0; i < 16; i++) {
            c[i] = Float.floatToRawIntBits(vp[i]);
        }
        c[19] = Float.floatToRawIntBits(innerRadius);
        c[20] = 1;                 // 条目数
        c[22] = 16;                // 参数缓冲容量
        c[24] = GRID;
        c[25] = GRID;
        long[] srv = {entries, grid};
        int[] srvOffsets = {0, 0};
        int[] srvCounts = {1, GRID * GRID};
        int[] srvStrides = {48, 4};
        long[] uav = {opaqueArgs, glassArgs, farOpaque, farGlass, counters};
        int[] uavOffsets = {0, 0, 0, 0, 0};
        int[] uavCounts = {16 * 5, 16 * 5, 16 * 5, 16 * 5, 8};
        int[] uavStrides = {4, 4, 4, 4, 4};

        Dx12Native.dx12BeginCommandList(ctx);
        Dx12Native.dx12CopyBuffer(ctx, gridUpload, 0, grid, 0, gridBytes);
        if (clearMask != 0) {
            c[21] = 0;             // 模式 0：清计数
            c[23] = clearMask;
            String err = Dx12Native.dx12DispatchCompute(ctx, pipeline, c, srv,
                srvOffsets, srvCounts, srvStrides, null, uav, uavOffsets, uavCounts,
                uavStrides, null, 1, 1, 1);
            assertNull(err, "counter clear dispatch failed: " + err);
        }
        c[21] = mode;
        c[23] = 0;
        String err = Dx12Native.dx12DispatchCompute(ctx, pipeline, c, srv, srvOffsets,
            srvCounts, srvStrides, null, uav, uavOffsets, uavCounts, uavStrides, null, 1, 1, 1);
        assertNull(err, "cull dispatch failed: " + err);
        Dx12Native.dx12CopyBuffer(ctx, counters, 0, readback, 0, 32L);
        long fence = Dx12Native.dx12Submit(ctx);
        assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");
        ByteBuffer rb = Dx12Native.dx12MapBuffer(readback, 0, 32L, true, false);
        assertNotNull(rb, "counter readback must be mappable");
        rb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.innerOpaque = rb.getInt(0);
        out.nearGlass = rb.getInt(4);
        out.restOpaque = rb.getInt(8);
        out.farGlass = rb.getInt(12);
        Dx12Native.dx12UnmapBuffer(readback);
    }
}
