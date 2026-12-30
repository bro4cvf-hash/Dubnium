package com.xgdt.dx12.d3d12;

import com.xgdt.dx12.dx12.Dx12Native;
import org.junit.jupiter.api.*;
import java.nio.ByteBuffer;
import static com.xgdt.dx12.d3d12.Dx12DeviceTestSupport.Counters;
import static com.xgdt.dx12.d3d12.Dx12DeviceTestSupport.orthoViewProj;
import static com.xgdt.dx12.d3d12.Dx12DeviceTestSupport.runCull;
import static com.xgdt.dx12.d3d12.Dx12DeviceTestSupport.writeEntry;
import static org.junit.jupiter.api.Assertions.*;

/** HZB 深度网格与遮挡判定（远景剔除正确性的离线验证）。 */
public class Dx12HzbCullTest {

    /**
     * HZB 深度网格：把一张已知的 R32_FLOAT「深度图」压成 128×128 最小深度网格。
     *
     * <p>这条链路包含 compute 纹理 SRV 绑定、深度图状态切换、屏幕坐标→网格对齐和
     * UAV 写回。任何一环坏掉，远景遮挡剔除都会静默失效（永远不剔）或误剔（整片闪洞），
     * 日志里却一点错都看不到，所以必须在构建期用真实 GPU 跑一遍。
     */
    @Test
    @Order(16)
    void testHzbGridBuildReadsDepthTexture() throws Exception {
        final int TEX = 256;
        final int GRID = 128;
        final int FORMAT_R32F = 44;
        final int USAGE_RW = 15; // COPY_DST | COPY_SRC | TEXTURE_BINDING | RENDER_ATTACHMENT
        final int GRID_BYTES = GRID * GRID * 4;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");
        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx);
        long tex = Dx12Native.dx12CreateTexture(USAGE_RW, FORMAT_R32F, TEX, TEX, 1, 1);
        assertNotEquals(0L, tex);
        long upload = Dx12Native.dx12CreateBuffer(2, (long) TEX * TEX * 4);
        long grid = Dx12Native.dx12CreateBuffer(1024, GRID_BYTES);
        long readback = Dx12Native.dx12CreateBuffer(1, GRID_BYTES);
        long view = Dx12Native.dx12CreateTextureView(tex, 0, 1);
        long pipeline = 0L;
        try {
            ByteBuffer up = Dx12Native.dx12MapBuffer(upload, 0, (long) TEX * TEX * 4, false, true);
            assertNotNull(up, "depth upload buffer must be mappable");
            up.order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int y = 0; y < TEX; y++) {
                for (int x = 0; x < TEX; x++) {
                    // 左上 64×64 = 天空（0），其余 0.9 = 近处表面。
                    up.putFloat((y * TEX + x) * 4, (x < 64 && y < 64) ? 0.0f : 0.9f);
                }
            }
            Dx12Native.dx12UnmapBuffer(upload);

            Dx12Native.dx12BeginCommandList(ctx);
            Dx12Native.dx12WriteToTexture(ctx, upload, 0, TEX, TEX, tex, 0, 0, 0, 0);
            long fence = Dx12Native.dx12Submit(ctx);
            assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");

            String src = com.xgdt.dx12.dx12.lod.LodShadersCull.HZB_BUILD_SHADER;
            pipeline = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 1, 1, 4);
            assertNotEquals(0L, pipeline, "HZB build pipeline must be created");

            Dx12Native.dx12BeginCommandList(ctx);
            String err = Dx12Native.dx12DispatchCompute(ctx, pipeline,
                new int[]{TEX, TEX, GRID, 0},
                new long[]{0L}, new int[]{0}, new int[]{0}, new int[]{0},
                new long[]{view},
                new long[]{grid}, new int[]{0}, new int[]{GRID * GRID}, new int[]{4}, null,
                (GRID + 7) / 8, (GRID + 7) / 8, 1);
            assertNull(err, "HZB build dispatch failed: " + err);
            Dx12Native.dx12CopyBuffer(ctx, grid, 0, readback, 0, GRID_BYTES);
            fence = Dx12Native.dx12Submit(ctx);
            assertTrue(Dx12Native.dx12WaitForFence(ctx, fence, 10_000_000_000L), "GPU must finish");

            ByteBuffer out = Dx12Native.dx12MapBuffer(readback, 0, GRID_BYTES, true, false);
            assertNotNull(out, "grid readback must be mappable");
            out.order(java.nio.ByteOrder.LITTLE_ENDIAN);
            assertEquals(0.0f, out.getFloat(0), 1e-6, "top-left cell must be sky (0)");
            assertEquals(0.0f, out.getFloat((10 * GRID + 10) * 4), 1e-6,
                "cell inside the sky quadrant must stay 0");
            assertEquals(0.0f, out.getFloat((20 * GRID + 20) * 4), 1e-6,
                "cell inside the sky quadrant must stay 0");
            assertEquals(0.9f, out.getFloat((32 * GRID + 40) * 4), 1e-6,
                "first row fully below the sky quadrant must be 0.9");
            assertEquals(0.9f, out.getFloat((100 * GRID + 100) * 4), 1e-6,
                "cell in the geometry quadrant must be 0.9");
            Dx12Native.dx12UnmapBuffer(readback);
        } finally {
            if (pipeline != 0L) {
                Dx12Native.dx12DestroyComputePipeline(pipeline);
            }
            Dx12Native.dx12DestroyResource(view);
            Dx12Native.dx12DestroyResource(readback);
            Dx12Native.dx12DestroyResource(grid);
            Dx12Native.dx12DestroyResource(upload);
            Dx12Native.dx12DestroyResource(tex);
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    /**
     * 剔除着色器的遮挡判定：同一个远景超块，在「网格全是更近表面」时必须被剔除，
     * 在表面更远（或天空）时必须保留。直接读计数缓冲，能发现「HZB 永远不剔」这类
     * 静默失效，也能发现误剔导致的远景闪洞。
     */
    @Test
    @Order(17)
    void testVoxelCullOcclusionTest() throws Exception {
        final int GRID = 128;
        final int GRID_BYTES = GRID * GRID * 4;
        final int CAP = 16;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");
        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx);
        long entries = Dx12Native.dx12CreateBuffer(2, 48L);
        long gridUpload = Dx12Native.dx12CreateBuffer(2, GRID_BYTES);
        long grid = Dx12Native.dx12CreateBuffer(1024, GRID_BYTES);
        long opaqueArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long glassArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farOpaque = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farGlass = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long counters = Dx12Native.dx12CreateBuffer(1024, 32L);
        long readback = Dx12Native.dx12CreateBuffer(1, 32L);
        long pipeline = 0L;
        try {
            writeEntry(entries, 498f, 100f, 998f, 566f, 164f, 1066f, 6, 0);
            float[] vp = orthoViewProj();

            String src = com.xgdt.dx12.dx12.lod.LodShadersCull.VOXEL_CULL_SHADER;
            pipeline = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2, 5, 28);
            assertNotEquals(0L, pipeline, "cull pipeline must be created");

            Counters c = new Counters();
            // A：网格 0.9（比超块最近角 0.512 更近）→ 整块被挡住，剔除。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 6, 3, c);
            assertEquals(0, c.restOpaque, "occluded far superblock must be dropped");
            // B：网格 0.45（比最近角更远）→ 不能剔。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.45f, 0.0f, 6, 3, c);
            assertEquals(1, c.restOpaque,
                "far superblock in front of the grid surface must be kept");
            // C：网格全 0（天空）→ 不能剔。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.0f, 0.0f, 6, 3, c);
            assertEquals(1, c.restOpaque, "sky in the grid must keep the far superblock");
            // D：内圈模式只收半径内的区块；半径 0 时这个超块不能被算进内圈。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 2, 3, c);
            assertEquals(0, c.innerOpaque, "inner pass must not take blocks outside the radius");
            // E：近圈外圈模式只收 16 宽近圈区块，64 宽远景超块必须留给远景阶段
            //    （否则它会在第二个网格建好之前就被画掉，远景剔除失去意义）。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 3, 3, c);
            assertEquals(0, c.restOpaque, "outer near-ring pass must skip far superblocks");
            assertEquals(0, c.innerOpaque, "outer cull must not touch the inner counter");
            // F：半径 3000 时内圈模式收下它。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 3000.0f, 2, 3, c);
            assertEquals(1, c.innerOpaque, "inner pass must take blocks inside the radius");
            // G：网格上方有天空，但投影矩形完全落在几何区域（第 58~60 行）→ 必须剔除。
            //    这条守住「矩形不再向外多取一格」：多取一格就会把第 57 行天空带进来。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 6, 3, 58, c);
            assertEquals(0, c.restOpaque,
                "rect fully inside covered cells must be culled even if the screen has sky above");
            // H：天空下移一行（第 58 行也是天空）→ 矩形里有了 0，不能剔。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 6, 3, 59, c);
            assertEquals(1, c.restOpaque,
                "a single sky row inside the projected rect must keep the block");
        } finally {
            if (pipeline != 0L) {
                Dx12Native.dx12DestroyComputePipeline(pipeline);
            }
            for (long r : new long[]{readback, counters, farGlass, farOpaque,
                glassArgs, opaqueArgs, grid, gridUpload, entries}) {
                Dx12Native.dx12DestroyResource(r);
            }
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }

    /**
     * 内圈/外圈拆分与玻璃计数累加：内圈 pass 把近圈玻璃写进同一套计数，
     * 外圈 pass 只清自己那一对再追加其余玻璃。这里验证：
     *  1. 近处区块在内圈半径内 → 内圈计数 +1，近圈玻璃 +1；
     *  2. 外圈 pass 不清近圈计数（清了就是之前水消失的那个 bug）；
     *  3. 同一区块在半径外时由外圈 pass 收下，玻璃仍然记到近圈玻璃计数。
     */
    @Test
    @Order(18)
    void testVoxelCullInnerRestSplit() throws Exception {
        final int GRID = 128;
        final int GRID_BYTES = GRID * GRID * 4;
        final int CAP = 16;
        Dx12DeviceContext device = Dx12DeviceContext.create();
        assertNotNull(device, "Device context must be created");
        long ctx = Dx12Native.dx12CreateCommandEncoder();
        assertNotEquals(0L, ctx);
        long entries = Dx12Native.dx12CreateBuffer(2, 48L);
        long gridUpload = Dx12Native.dx12CreateBuffer(2, GRID_BYTES);
        long grid = Dx12Native.dx12CreateBuffer(1024, GRID_BYTES);
        long opaqueArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long glassArgs = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farOpaque = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long farGlass = Dx12Native.dx12CreateBuffer(1024, CAP * 5 * 4L);
        long counters = Dx12Native.dx12CreateBuffer(1024, 32L);
        long readback = Dx12Native.dx12CreateBuffer(1, 32L);
        long pipeline = 0L;
        try {
            // 近圈区块：16 宽（条目外扩后 20 宽），中心距相机约 148 格。
            writeEntry(entries, 90f, 60f, 100f, 110f, 124f, 120f, 6, 6);
            float[] vp = orthoViewProj();
            String src = com.xgdt.dx12.dx12.lod.LodShadersCull.VOXEL_CULL_SHADER;
            pipeline = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2, 5, 28);
            assertNotEquals(0L, pipeline);

            Counters c = new Counters();
            // 半径 192：内圈收下它；随后外圈只清远景对，近圈玻璃计数必须保留。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 192.0f, 2, 3, c);
            assertEquals(1, c.innerOpaque, "inner pass must take the block inside 192");
            assertEquals(1, c.nearGlass, "inner pass must queue its glass");
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 192.0f, 4, 2, c);
            assertEquals(0, c.restOpaque, "hzb pass must skip blocks inside the radius");
            assertEquals(1, c.nearGlass,
                "outer pass must keep the near glass counter written by the inner pass");
            // 半径 0：同一个区块改由外圈收下，不透明进外圈计数，玻璃仍记近圈。
            runCull(ctx, pipeline, entries, gridUpload, grid, opaqueArgs, glassArgs,
                farOpaque, farGlass, counters, readback, vp, 0.9f, 0.0f, 4, 3, c);
            assertEquals(1, c.restOpaque, "outer pass must take the block when outside the radius");
            assertEquals(1, c.nearGlass, "near blocks keep using the near glass counter");
            assertEquals(0, c.farGlass, "a 16-wide block must not go to the far glass counter");
        } finally {
            if (pipeline != 0L) {
                Dx12Native.dx12DestroyComputePipeline(pipeline);
            }
            for (long r : new long[]{readback, counters, farGlass, farOpaque,
                glassArgs, opaqueArgs, grid, gridUpload, entries}) {
                Dx12Native.dx12DestroyResource(r);
            }
            Dx12Native.dx12DestroyCommandEncoder(ctx);
        }
    }
}
