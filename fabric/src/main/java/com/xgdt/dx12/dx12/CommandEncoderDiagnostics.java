package com.xgdt.dx12.dx12;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * P27 atlas dumps, P38 lightmap dumps, and P3 submit/draw/batch profiler reporting
 * extracted from {@link Dx12CommandEncoderBackend}.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderDiagnostics {
    /** P27：图集合成 pass 结束后 dump 图集纹理（定位按钮纹理错乱）。 */
    private static final int MAX_ATLAS_DUMPS = 14;
    private static final Set<Long> gDumpedAtlas = new HashSet<>();
    /**
     * P27: 按 ctx 记录待 submit 后 dump 的图集 pass。
     * 必须按 ctx 分组 + 只消费自己 ctx 的列表：atlas 上传（uploadInitialContents）在
     * 一次性 encoder 上连续创建多个 blit/interpolate pass，若用单一 pending 会被后续
     * pass 覆盖；若用全局 static 列表会被其它 encoder 的 submit() 抢消费（此时本 ctx
     * 命令尚未提交 GPU，读回全 0）。submit() 里 dx12Submit 提交 GPU 后执行 dump，
     * deviceWaitIdle 才能读到真实内容。
     */
    private static final Map<Long, List<Dx12RenderPassBackend>>
        gPendingAtlasByCtx = new HashMap<>();

    /** P38 诊断：submit()（共享 encoder = 每帧）后读回 16×16 lightmap，验证内容与朝向。 */
    private static final int MAX_LIGHTMAP_DUMPS = 5;
    private static final int LIGHTMAP_DUMP_INTERVAL = 120;
    private static int dx12DebugLightmapTick = 0;
    private static int dx12DebugLightmapDumps = 0;

    // -----------------------------------------------------------------------
    // P3 帧时间插桩（仅 DX12_PROF=1 时启用，正常游玩零开销）
    // -----------------------------------------------------------------------
    private static final int PROF_INTERVAL = 300;
    private static final long PROF_REPORT_INTERVAL_NS = 2_000_000_000L;
    private static long gProfAsyncFrames = 0;
    private static long gProfLastReportNs = 0;
    private static long gProfLastSubmitNs = 0;
    private static long gProfIntervalNs = 0;
    private static long gProfRecordingReadyNs = 0;
    private static long gProfWaitSubmitNs = 0;
    private static long gProfTotalNs = 0;

    private CommandEncoderDiagnostics() {}

    static void recordWaitSubmitNs(long dt) {
        gProfWaitSubmitNs += dt;
    }

    static void recordRecordingReadyNs(long dt) {
        gProfRecordingReadyNs += dt;
    }

    static void recordSubmitStart(long profStart) {
        if (gProfLastSubmitNs != 0) gProfIntervalNs += profStart - gProfLastSubmitNs;
        gProfLastSubmitNs = profStart;
    }

    static void onSubmitRenderPass(long ctx, @Nullable Dx12RenderPassBackend pass) {
        // P27 诊断：animate_sprite_blit / interpolate 图集合成 pass 结束 → 记录待 dump 的 pass。
        // 注意：dx12EndRenderPass 只在命令列表上记录 draw，GPU 要等 submit() 的
        // dx12Submit 才真正执行。因此 dump 必须推迟到 submit() 之后执行，否则
        // dbgReadbackTexturePixels 的 deviceWaitIdle 等待不到未提交的命令，读回全 0。
        // P29：dump 含 deviceWaitIdle，整条 P27 链路仅在 DX12_LOG_VERBOSE=1 时启用。
        if (Dx12Native.LOG_VERBOSE && pass != null && gDumpedAtlas.size() < MAX_ATLAS_DUMPS) {
            String loc = pass.pipelineLocation();
            if (loc != null && (loc.contains("animate") || loc.contains("sprite"))) {
                gPendingAtlasByCtx.computeIfAbsent(ctx, k -> new ArrayList<>()).add(pass);
                System.err.println("[dx12-java] P27 pending atlas dump ctx=0x"
                    + Long.toHexString(ctx)
                    + " pass=" + loc + " colorTex=0x" + Long.toHexString(pass.colorTargetHandle())
                    + " area=" + pass.areaX() + "," + pass.areaY()
                    + " " + pass.areaWidth() + "x" + pass.areaHeight());
                System.err.flush();
            }
        }
    }

    static void dumpAfterSubmit(long ctx, @Nullable Dx12Device device) {
        // P27: dx12Submit 已提交 GPU → 现在读回图集才是真实内容。
        if (Dx12Native.LOG_VERBOSE) {
            List<Dx12RenderPassBackend> atlasPasses = gPendingAtlasByCtx.remove(ctx);
            if (atlasPasses != null && !atlasPasses.isEmpty()) {
                for (Dx12RenderPassBackend dumpPass : atlasPasses) {
                    long h = dumpPass.colorTargetHandle();
                    if (!gDumpedAtlas.contains(h) && gDumpedAtlas.size() < MAX_ATLAS_DUMPS) {
                        gDumpedAtlas.add(h);
                        System.err.println("[dx12-java] P27 dump atlas (after submit) ctx=0x"
                            + Long.toHexString(ctx)
                            + " pass=" + dumpPass.pipelineLocation()
                            + " size=" + dumpPass.outputWidth() + "x" + dumpPass.outputHeight()
                            + " lastArea=" + dumpPass.areaX() + "," + dumpPass.areaY()
                            + " " + dumpPass.areaWidth() + "x" + dumpPass.areaHeight()
                            + " colorTex=0x" + Long.toHexString(h));
                        System.err.flush();
                        Dx12Native.dx12DumpTextureToFile(h,
                            "atlas_" + dumpPass.outputWidth() + "x" + dumpPass.outputHeight()
                            + "_" + Long.toHexString(h & 0xFFFF));
                    }
                }
            }
        }
        // P38 诊断：共享 encoder（device != null）的 submit 对应整帧提交；此时 lightmap 的
        // "Update light" pass 已执行，读回 16×16 光照纹理是真实内容。最多 dump MAX_LIGHTMAP_DUMPS 次、
        // 间隔 LIGHTMAP_DUMP_INTERVAL 帧，降低 waitIdle 同步气泡与日志量。
        if (device != null && Dx12Native.LOG_VERBOSE
            && dx12DebugLightmapDumps < MAX_LIGHTMAP_DUMPS) {
            long lmh = Dx12Device.getDebugLightmapHandle();
            if (lmh != 0L) {
                ++dx12DebugLightmapTick;
                if (dx12DebugLightmapTick % LIGHTMAP_DUMP_INTERVAL == 0) {
                    ++dx12DebugLightmapDumps;
                    System.err.println("[dx12-java] P38 dump lightmap #" + dx12DebugLightmapDumps
                        + " tex=0x" + Long.toHexString(lmh) + " after submit");
                    System.err.flush();
                    Dx12Native.dx12DumpTextureToFile(lmh, "lightmap_" + dx12DebugLightmapDumps);
                }
            }
        }
    }

    static void recordSubmitEndAndMaybeReport(long profStart) {
        ++gProfAsyncFrames;
        long profNow = System.nanoTime();
        gProfTotalNs += profNow - profStart;
        if (gProfLastReportNs == 0L) {
            gProfLastReportNs = profNow;
        }
        if (gProfAsyncFrames < PROF_INTERVAL || (profNow - gProfLastReportNs) < PROF_REPORT_INTERVAL_NS) {
            return;
        }
        long n = gProfAsyncFrames;
        double inv = 1.0 / n;
        System.err.println("[dx12-java] P3 prof n=" + n
            + " frameInterval=" + profMs(gProfIntervalNs * inv)
            + "ms recordingReady=" + profMs(gProfRecordingReadyNs * inv)
            + "ms waitSubmit=" + profMs(gProfWaitSubmitNs * inv)
            + "ms submitTotal=" + profMs(gProfTotalNs * inv) + "ms");
        // P3 绘制热路径：判断帧时间花在 mod 绘制路径还是 MC 自身逻辑。
        System.err.println("[dx12-java] P3 draw: batches/frame=" + (Dx12RenderPassBackend.gProfMultiBatches * inv)
            + " draws/frame=" + (Dx12RenderPassBackend.gProfMultiDraws * inv)
            + " batchPath=" + profMs(Dx12RenderPassBackend.gProfMultiPathNs * inv) + "ms"
            + " drawIndexedCalls/frame=" + (Dx12RenderPassBackend.gProfDrawIndexedCalls * inv)
            + " drawIndexed=" + profMs(Dx12RenderPassBackend.gProfDrawIndexedNs * inv) + "ms");
        // P3b：并行批量路径四段拆分（主线程串行 vs worker 并行）。
        System.err.println("[dx12-java] P3 batch: build=" + profMs(Dx12RenderPassBackend.gProfBuildNs * inv)
            + "ms prepare=" + profMs(Dx12RenderPassBackend.gProfPrepareNs * inv)
            + "ms workers=" + profMs(Dx12RenderPassBackend.gProfWorkersNs * inv)
            + "ms execute=" + profMs(Dx12RenderPassBackend.gProfExecuteNs * inv)
            + "ms fallbacks=" + (Dx12RenderPassBackend.gProfFallbacks * inv)
            + " | P62 batchDraws=" + Dx12RenderPassBackend.gProfSharedBatchDraws
            + " vbSame=" + Dx12RenderPassBackend.gProfSameVbBuf
            + " vbSameOff=" + Dx12RenderPassBackend.gProfSameVbOff
            + " ibSame=" + Dx12RenderPassBackend.gProfSameIbBuf
            + " ibSameType=" + Dx12RenderPassBackend.gProfSameIdxType
            + " | batches=" + Dx12RenderPassBackend.gProfBatches
            + " sharedDesc=" + Dx12RenderPassBackend.gProfSharedDescBatches
            + " singleBundle=" + Dx12RenderPassBackend.gProfSingleBundles
            + " srvVaryFallback=" + Dx12RenderPassBackend.gProfSrvVaryFallbacks
            + " slots=" + Dx12RenderPassBackend.gProfSlotsTotal
            + " | P62b bc=" + Dx12RenderPassBackend.gProfBcTotal
            + " cbvVary=" + Dx12RenderPassBackend.gProfCbvVary
            + " cbvSame=" + Dx12RenderPassBackend.gProfCbvSame
            + " srvVary=" + Dx12RenderPassBackend.gProfSrvVary
            + " srvSame=" + Dx12RenderPassBackend.gProfSrvSame
            + " vbSlotSame=" + Dx12RenderPassBackend.gProfVbSlotSame);
        Dx12RenderPassBackend.gProfMultiBatches = 0;
        Dx12RenderPassBackend.gProfMultiDraws = 0;
        Dx12RenderPassBackend.gProfMultiPathNs = 0;
        Dx12RenderPassBackend.gProfDrawIndexedCalls = 0;
        Dx12RenderPassBackend.gProfDrawIndexedNs = 0;
        Dx12RenderPassBackend.gProfBuildNs = 0;
        Dx12RenderPassBackend.gProfPrepareNs = 0;
        Dx12RenderPassBackend.gProfWorkersNs = 0;
        Dx12RenderPassBackend.gProfExecuteNs = 0;
        Dx12RenderPassBackend.gProfFallbacks = 0;
        Dx12RenderPassBackend.gProfSharedBatchDraws = 0;
        Dx12RenderPassBackend.gProfSameVbBuf = 0;
        Dx12RenderPassBackend.gProfSameVbOff = 0;
        Dx12RenderPassBackend.gProfSameIbBuf = 0;
        Dx12RenderPassBackend.gProfSameIdxType = 0;
        Dx12RenderPassBackend.gProfBatches = 0;
        Dx12RenderPassBackend.gProfSharedDescBatches = 0;
        Dx12RenderPassBackend.gProfSingleBundles = 0;
        Dx12RenderPassBackend.gProfSrvVaryFallbacks = 0;
        Dx12RenderPassBackend.gProfSlotsTotal = 0;
        Dx12RenderPassBackend.gProfBcTotal = 0;
        Dx12RenderPassBackend.gProfCbvVary = 0;
        Dx12RenderPassBackend.gProfCbvSame = 0;
        Dx12RenderPassBackend.gProfSrvVary = 0;
        Dx12RenderPassBackend.gProfSrvSame = 0;
        Dx12RenderPassBackend.gProfVbSlotSame = 0;
        gProfIntervalNs = 0; gProfRecordingReadyNs = 0;
        gProfWaitSubmitNs = 0; gProfTotalNs = 0;
        gProfAsyncFrames = 0;
        gProfLastReportNs = profNow;
    }

    /** P3 插桩：纳秒 -> 毫秒，保留两位小数。 */
    private static double profMs(double ns) {
        return Math.round(ns * 1e-6 * 100.0) / 100.0;
    }
}
