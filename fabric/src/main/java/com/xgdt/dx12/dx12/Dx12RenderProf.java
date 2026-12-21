package com.xgdt.dx12.dx12;

/**
 * P50：渲染线程分段计时。
 *
 * 目的：定位 frameInterval 中除 dx12 后端（P3 已覆盖）之外的 CPU 开销分布——
 * 是 MC 的渲染状态提取（extract）、命令录制（render）、世界渲染（renderLevel）、
 * GUI，还是 Present/提交。
 *
 * 各阶段由 mixin 在目标方法 HEAD/RETURN 处调用 begin/end 累加，每 INTERVAL 帧
 * 输出一次均值。开关沿用 DX12_PROF=1（或 DX12_LOG_VERBOSE=1）；关闭时每个埋点
 * 只是一次 static final boolean 判断，运行期无额外开销。
 *
 * 输出示例：
 *   [dx12-java] P50 render n=300 frameInterval=4.05ms frame=3.98ms extract=1.10ms
 *     render=2.40ms[world=2.10 gui=0.25]ms blit=0.05ms present=0.16ms
 *
 * 注：frame − (extract + render + blit + present) 即 update/executePendingTasks/
 * frameLimiter 等其余开销（未单独埋点，用残差观察）。
 */
public final class Dx12RenderProf {
    /** 环境变量或 config 里的 {@code prof=1} 打开；每帧只有一次 boolean 判断。 */
    public static volatile boolean ENABLED = Dx12Native.PROF;

    /** Zero-allocation spike recorder: logs frames >= threshold on a background daemon thread. */
    private static final long SPIKE_THRESHOLD_NS = resolveSpikeThresholdNs();
    private static final long SPIKE_MAX_NS = 80_000_000L; // ignore pauses/loads >= 80ms
    public static volatile boolean SPIKE_TRACE = SPIKE_THRESHOLD_NS > 0L;
    private static final int SPIKE_RING_SIZE = 32;
    private static volatile int spikeWriteSeq;
    private static volatile boolean spikeThreadStarted;
    public static volatile long lastRecordingReadyNs;
    public static volatile long lastWaitSubmitNs;

    private static long resolveSpikeThresholdNs() {
        String s = System.getProperty("dx12.spikeMs", System.getenv("DX12_SPIKE_MS"));
        if (s == null || s.isBlank()) {
            return 0L; // opt-in only via -Ddx12.spikeMs or DX12_SPIKE_MS
        }
        try {
            double ms = Double.parseDouble(s.trim());
            return ms > 0.0 ? (long) (ms * 1_000_000.0) : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static final long REPORT_INTERVAL_NS = 2_000_000_000L;
    private static final boolean STACK_SAMPLE_ENABLED = resolveStackSampleEnabled();

    private static boolean resolveStackSampleEnabled() {
        String prop = System.getProperty("dx12.stackSample");
        if (prop != null) {
            String trimmed = prop.trim();
            return "1".equals(trimmed) || Boolean.parseBoolean(trimmed);
        }
        String env = System.getenv("DX12_STACK_SAMPLE");
        if (env == null) {
            return false;
        }
        String trimmed = env.trim();
        return "1".equals(trimmed) || "true".equalsIgnoreCase(trimmed);
    }

    /** Minecraft.renderFrame 全程（含 extract/render/present）。 */
    public static final int FRAME = 0;
    /** GameRenderer.extract：渲染状态提取。 */
    public static final int EXTRACT = 1;
    /** GameRenderer.render：本帧命令录制。 */
    public static final int RENDER = 2;
    /** GameRenderer.renderLevel：世界渲染（RENDER 的子集）。 */
    public static final int WORLD = 3;
    /** GuiRenderer.render（RENDER 的子集）。 */
    public static final int GUI = 4;
    /** Dx12GpuSurface.blitFromTexture：等 back buffer + blit 录制。 */
    public static final int BLIT = 5;
    /** Dx12GpuSurface.present：swapchain Present。 */
    public static final int PRESENT = 6;

    // ---- P51：renderLevel（WORLD）内部细分，定位世界渲染 2~3.6ms 的构成 ----
    /** LevelRenderer.submitFeatures：实体/方块实体/Gizmo 提交。 */
    public static final int SUBMIT_FEATURES = 7;
    /** LevelRenderer.prepareChunkRenders：遍历可见 section × layer 生成绘制列表。 */
    public static final int PREPARE_CHUNKS = 8;
    /** LevelRenderer.compileSections：分发区块重建任务。 */
    public static final int COMPILE_SECTIONS = 9;
    /** SectionRenderDispatcher.uploadTerrainBuffersToGpu：地形顶点/索引上传。 */
    public static final int UPLOAD_TERRAIN = 10;
    /** ChunkSectionsToRender.renderGroup：实际绘制 pass（含 multidraw 批量）。 */
    public static final int RENDER_GROUP = 11;
    /** SectionOcclusionGraph.update：可见性/遮挡图更新。 */
    public static final int OCCLUSION = 12;

    // ---- P52：world 中尚未归因的 ~1.1ms 继续细分 ----
    /** FeatureRenderDispatcher.prepareFrame：实体/方块实体提交排序与准备。 */
    public static final int PREPARE_FEATURES = 13;
    /** FrameGraphBuilder.execute：整帧所有 pass 体的执行（含 renderGroup）。 */
    public static final int EXECUTE_FRAMEGRAPH = 14;
    /** PreparedFrame.executeSolid：实体/方块实体实际绘制。 */
    public static final int EXEC_FEATURES = 15;

    // ---- P53：各 GPU 化 wave 阶段细分 ----
    public static final int BLOCK_ENTITIES = 16;
    public static final int TRANSLUCENT_SORT = 17;
    public static final int TRANSLUCENT_RENDER = 18;
    public static final int PARTICLES = 19;
    public static final int ITEMS = 20;
    public static final int ANIM_TEXTURES = 21;
    public static final int GUI_PREPARE = 22;
    public static final int WEATHER = 23;
    // ---- P54：命令录制/异步等待/PSO编译/客户端 tick 细分 ----
    public static final int BEGIN_CMD = 24;
    public static final int ASYNC_JOIN = 25;
    public static final int PSO_COMPILE = 26;
    public static final int CLIENT_TICK = 27;

    // ---- Phase 2A: EXTRACT & CLIENT_TICK sub-timers ----
    public static final int EXT_LEVEL_OCC = 28;
    public static final int EXT_ENTITIES = 29;
    public static final int EXT_BLOCK_ENTITIES = 30;
    public static final int EXT_PARTICLES = 31;
    public static final int EXT_GUI = 32;
    public static final int EXT_LIGHTMAP = 33;
    public static final int TICK_ENTITIES = 34;
    public static final int TICK_LIGHT = 35;
    public static final int TICK_PARTICLES = 36;
    public static final int TICK_CHUNKS = 37;
    /** Dx12GpuSurface.ensureAcquired: deferred back-buffer acquire wait before blit. */
    public static final int ACQUIRE = 38;
    public static final int TICK_BLOCK_ENTITIES = 39;
    public static final int TICK_ANIMATE = 40;
    public static final int TICK_PACKETS = 41;
    public static final int TICK_PICK = 42;
    public static final int TICK_SOUND = 43;
    public static final int TICK_GAME_RENDERER = 44;
    public static final int TICK_GUI = 45;
    /** Per-frame slicer drain time (separate from pure Minecraft.tick() sub-timers). */
    public static final int SLICER_DRAIN = 46;
    /** Minecraft.runAllTasks() scheduled executables time inside runTick(Z)V. */
    public static final int TICK_TASKS = 47;
    public static final int DRN_ENT  = 48;
    public static final int DRN_BE   = 49;
    public static final int DRN_ANIM = 50;
    public static final int DRN_PT   = 51;

    private static final int N = 52;
    private static final long[] cur = new long[N];
    private static final long[] spikeInterval = new long[SPIKE_RING_SIZE];
    private static final long[] spikeOutside = new long[SPIKE_RING_SIZE];
    private static final long[] spikeRecReady = new long[SPIKE_RING_SIZE];
    private static final long[] spikeWaitSub = new long[SPIKE_RING_SIZE];
    private static final long[][] spikeStages = new long[SPIKE_RING_SIZE][N];

    // ---- P53：各 wave 活动计数（GPU / 回退 / 上传字节） ----
    public static final int WAVE_BLOCK_ENTITIES = 0;
    public static final int WAVE_TRANSLUCENT = 1;
    public static final int WAVE_PARTICLES = 2;
    public static final int WAVE_ITEMS = 3;
    public static final int WAVE_ANIM_TEX = 4;
    public static final int WAVE_WORLD_TEXT = 5;
    public static final int WAVE_HUD = 6;
    public static final int WAVE_WEATHER = 7;

    private static final int WAVE_COUNT = 8;
    private static final String[] WAVE_NAMES = {
        "be", "trans", "pt", "items", "animTex", "worldText", "hud", "weather"
    };

    private static final long[] gpuCount = new long[WAVE_COUNT];
    private static final long[] fallbackCount = new long[WAVE_COUNT];
    private static final long[] uploadBytes = new long[WAVE_COUNT];

    private static final long[] acc = new long[N];
    private static final long[] mark = new long[N];
    private static final long[] snapAcc = new long[N];
    private static final long[] snapGpu = new long[WAVE_COUNT];
    private static final long[] snapFallback = new long[WAVE_COUNT];
    private static final long[] snapBytes = new long[WAVE_COUNT];
    private static long snapIntervalNs;
    private static int snapFrames;
    private static volatile int reportWriteSeq;
    private static long lastFrameStartNs;
    private static long lastReportNs;
    private static long accIntervalNs;
    private static int frames;
    private static boolean samplerStarted;

    /** 常开的帧间隔平滑值（毫秒）：prof 关闭时也给 LOD 诊断行一个 FPS 参考。 */
    private static long idleLastFrameNs;
    private static volatile double smoothFrameMs;

    private Dx12RenderProf() {}

    /** 最近一段时间的平均帧间隔（毫秒，指数平滑）；没有数据时返回 0。 */
    public static double frameMs() {
        return smoothFrameMs;
    }

    public static void begin(int stage) {
        if (ENABLED || SPIKE_TRACE) {
            mark[stage] = System.nanoTime();
        }
    }

    public static void end(int stage) {
        if (ENABLED || SPIKE_TRACE) {
            long dt = System.nanoTime() - mark[stage];
            if (ENABLED) {
                acc[stage] += dt;
            }
            if (SPIKE_TRACE) {
                cur[stage] += dt;
            }
        }
    }

    /** Records an already-measured stage duration (nanoseconds) without re-reading System.nanoTime(). */
    public static void recordStageNs(int stage, long dtNs) {
        if (dtNs <= 0L) {
            return;
        }
        if (ENABLED) {
            acc[stage] += dtNs;
        }
        if (SPIKE_TRACE) {
            cur[stage] += dtNs;
        }
    }

    public static void recordWave(int wave, int gpu, int fallback, long bytes) {
        if (!ENABLED) {
            return;
        }
        gpuCount[wave] += gpu;
        fallbackCount[wave] += fallback;
        uploadBytes[wave] += bytes;
    }

    /** 帧首：累计相邻帧起始的时间差（即真实 frameInterval）。 */
    public static void frameStart() {
        long now = System.nanoTime();
        // 常开：LOD 诊断行用平滑帧间隔判断「帧率低是 CPU 还是纯粹 GPU 慢」。
        if (idleLastFrameNs != 0L) {
            long dtNs = now - idleLastFrameNs;
            double dt = dtNs / 1_000_000.0;
            smoothFrameMs = smoothFrameMs <= 0.0 ? dt : smoothFrameMs * 0.9 + dt * 0.1;
            Dx12FpsOverlay.recordFrame(dtNs, now);
            if (SPIKE_TRACE) {
                if (!spikeThreadStarted) {
                    startSpikeThread();
                }
                long rdy = lastRecordingReadyNs;
                long wsub = lastWaitSubmitNs;
                lastRecordingReadyNs = 0L;
                lastWaitSubmitNs = 0L;
                if (dtNs >= SPIKE_THRESHOLD_NS && dtNs < SPIKE_MAX_NS) {
                    int idx = spikeWriteSeq & (SPIKE_RING_SIZE - 1);
                    spikeInterval[idx] = dtNs;
                    spikeOutside[idx] = dtNs - cur[FRAME];
                    spikeRecReady[idx] = rdy;
                    spikeWaitSub[idx] = wsub;
                    System.arraycopy(cur, 0, spikeStages[idx], 0, N);
                    spikeWriteSeq = spikeWriteSeq + 1;
                }
                java.util.Arrays.fill(cur, 0L);
            }
        }
        idleLastFrameNs = now;
        if (!ENABLED) {
            return;
        }
        if (!samplerStarted && STACK_SAMPLE_ENABLED) {
            samplerStarted = true;
            Dx12StackSampler.attach();
            Dx12StackSampler.start();
        }
        if (!spikeThreadStarted) {
            startSpikeThread();
        }
        if (lastFrameStartNs != 0L) {
            accIntervalNs += now - lastFrameStartNs;
        }
        lastFrameStartNs = now;
    }

    /** 帧尾：每 REPORT_INTERVAL_NS（2.0s）做一次零分配快照，由后台 MIN_PRIORITY 线程输出。 */
    public static void frameEnd() {
        if (!ENABLED) {
            return;
        }
        ++frames;
        long now = System.nanoTime();
        if (lastReportNs == 0L) {
            lastReportNs = now;
            return;
        }
        if (now - lastReportNs < REPORT_INTERVAL_NS) {
            return;
        }
        lastReportNs = now;
        System.arraycopy(acc, 0, snapAcc, 0, N);
        System.arraycopy(gpuCount, 0, snapGpu, 0, WAVE_COUNT);
        System.arraycopy(fallbackCount, 0, snapFallback, 0, WAVE_COUNT);
        System.arraycopy(uploadBytes, 0, snapBytes, 0, WAVE_COUNT);
        snapIntervalNs = accIntervalNs;
        snapFrames = frames;
        reportWriteSeq = reportWriteSeq + 1;

        java.util.Arrays.fill(acc, 0L);
        java.util.Arrays.fill(gpuCount, 0L);
        java.util.Arrays.fill(fallbackCount, 0L);
        java.util.Arrays.fill(uploadBytes, 0L);
        accIntervalNs = 0L;
        frames = 0;
    }

    private static void startSpikeThread() {
        spikeThreadStarted = true;
        Thread t = new Thread(() -> {
            int readSeq = spikeWriteSeq;
            int readReportSeq = reportWriteSeq;
            long prevGcCount = -1L;
            long prevGcTimeMs = -1L;
            long[] localAcc = new long[N];
            long[] localGpu = new long[WAVE_COUNT];
            long[] localFallback = new long[WAVE_COUNT];
            long[] localBytes = new long[WAVE_COUNT];
            while (true) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                    return;
                }
                int rSeq = reportWriteSeq;
                if (rSeq != readReportSeq) {
                    readReportSeq = rSeq;
                    System.arraycopy(snapAcc, 0, localAcc, 0, N);
                    System.arraycopy(snapGpu, 0, localGpu, 0, WAVE_COUNT);
                    System.arraycopy(snapFallback, 0, localFallback, 0, WAVE_COUNT);
                    System.arraycopy(snapBytes, 0, localBytes, 0, WAVE_COUNT);
                    long localIntervalNs = snapIntervalNs;
                    int n = snapFrames;
                    if (n > 0) {
                        printSummary(n, localIntervalNs, localAcc, localGpu, localFallback, localBytes);
                    }
                }
                int w = spikeWriteSeq;
                if (w == readSeq) {
                    continue;
                }
                int total = w - readSeq;
                if (total > SPIKE_RING_SIZE) {
                    readSeq = w - SPIKE_RING_SIZE;
                }
                // Pick the single worst spike in this 500ms window to keep logs crisp.
                int bestSeq = readSeq;
                long bestDt = -1L;
                for (int s = readSeq; s < w; s++) {
                    long d = spikeInterval[s & (SPIKE_RING_SIZE - 1)];
                    if (d > bestDt) {
                        bestDt = d;
                        bestSeq = s;
                    }
                }
                int idx = bestSeq & (SPIKE_RING_SIZE - 1);
                long[] st = spikeStages[idx];
                long gcCnt = 0L;
                long gcMs = 0L;
                for (java.lang.management.GarbageCollectorMXBean gc
                        : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
                    long c = gc.getCollectionCount();
                    long tm = gc.getCollectionTime();
                    if (c > 0L) gcCnt += c;
                    if (tm > 0L) gcMs += tm;
                }
                long dGcC = prevGcCount < 0L ? 0L : gcCnt - prevGcCount;
                long dGcMs = prevGcTimeMs < 0L ? 0L : gcMs - prevGcTimeMs;
                prevGcCount = gcCnt;
                prevGcTimeMs = gcMs;
                System.err.println("[dx12-spike] n=" + total
                    + " dt=" + ms(spikeInterval[idx]) + "ms"
                    + " out=" + ms(spikeOutside[idx]) + "ms"
                    + " frm=" + ms(st[FRAME]) + "ms"
                    + " ext=" + ms(st[EXTRACT]) + "ms"
                    + " rnd=" + ms(st[RENDER]) + "ms"
                    + " wrd=" + ms(st[WORLD]) + "ms"
                    + " gui=" + ms(st[GUI]) + "ms"
                    + " acq=" + ms(st[ACQUIRE]) + "ms"
                    + " blit=" + ms(st[BLIT]) + "ms"
                    + " prs=" + ms(st[PRESENT]) + "ms"
                    + " waitSub=" + ms(spikeWaitSub[idx]) + "ms"
                    + " recRdy=" + ms(spikeRecReady[idx]) + "ms"
                    + " upT=" + ms(st[UPLOAD_TERRAIN]) + "ms"
                    + " prepC=" + ms(st[PREPARE_CHUNKS]) + "ms"
                    + " occ=" + ms(st[OCCLUSION]) + "ms"
                    + " fg=" + ms(st[EXECUTE_FRAMEGRAPH]) + "ms"
                    + " feat=" + ms(st[EXEC_FEATURES]) + "ms"
                    + " anim=" + ms(st[ANIM_TEXTURES]) + "ms"
                    + " bCmd=" + ms(st[BEGIN_CMD]) + "ms"
                    + " aJoin=" + ms(st[ASYNC_JOIN]) + "ms"
                    + " pso=" + ms(st[PSO_COMPILE]) + "ms"
                    + " tick=" + ms(st[CLIENT_TICK]) + "ms"
                    + " extGui=" + ms(st[EXT_GUI]) + "ms"
                    + " extLm=" + ms(st[EXT_LIGHTMAP]) + "ms"
                    + " tEnt=" + ms(st[TICK_ENTITIES]) + "ms"
                    + (st[TICK_BLOCK_ENTITIES] != 0L ? " tBe=" + ms(st[TICK_BLOCK_ENTITIES]) + "ms" : "")
                    + (st[TICK_ANIMATE] != 0L ? " tAnim=" + ms(st[TICK_ANIMATE]) + "ms" : "")
                    + (st[TICK_PACKETS] != 0L ? " tPkt=" + ms(st[TICK_PACKETS]) + "ms" : "")
                    + (st[TICK_TASKS] >= 5_000L ? " tTask=" + ms(st[TICK_TASKS]) + "ms" : "")
                    + (st[TICK_CHUNKS] >= 5_000L ? " tChk=" + ms(st[TICK_CHUNKS]) + "ms" : "")
                    + (st[TICK_PICK] >= 5_000L ? " tPick=" + ms(st[TICK_PICK]) + "ms" : "")
                    + (st[TICK_SOUND] >= 5_000L ? " tSnd=" + ms(st[TICK_SOUND]) + "ms" : "")
                    + (st[TICK_GAME_RENDERER] >= 5_000L ? " tGr=" + ms(st[TICK_GAME_RENDERER]) + "ms" : "")
                    + (st[TICK_GUI] >= 5_000L ? " tGui=" + ms(st[TICK_GUI]) + "ms" : "")
                    + (st[SLICER_DRAIN] >= 5_000L ? " tDrn=" + ms(st[SLICER_DRAIN]) + "ms" : "")
                    + (st[DRN_ENT] >= 5_000L ? " dEnt=" + ms(st[DRN_ENT]) + "ms" : "")
                    + (st[DRN_BE] >= 5_000L ? " dBe=" + ms(st[DRN_BE]) + "ms" : "")
                    + (st[DRN_ANIM] >= 5_000L ? " dAnim=" + ms(st[DRN_ANIM]) + "ms" : "")
                    + (st[DRN_PT] >= 5_000L ? " dPt=" + ms(st[DRN_PT]) + "ms" : "")
                    + " tPt=" + ms(st[TICK_PARTICLES]) + "ms"
                    + " gc500=" + dGcC + "/" + dGcMs + "ms");
                readSeq = w;
            }
        }, "dx12-spike-logger");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void printSummary(int n, long intervalNs, long[] localAcc,
            long[] localGpu, long[] localFallback, long[] localBytes) {
        double inv = 1.0 / n;
        System.err.println("[dx12-java] P50 render n=" + n
            + " frameInterval=" + ms(intervalNs * inv) + "ms"
            + " frame=" + ms(localAcc[FRAME] * inv) + "ms"
            + " extract=" + ms(localAcc[EXTRACT] * inv) + "ms"
            + " render=" + ms(localAcc[RENDER] * inv) + "ms"
            + "[world=" + ms(localAcc[WORLD] * inv) + " gui=" + ms(localAcc[GUI] * inv) + "]ms"
            + " acq=" + ms(localAcc[ACQUIRE] * inv) + "ms"
            + " blit=" + ms(localAcc[BLIT] * inv) + "ms"
            + " present=" + ms(localAcc[PRESENT] * inv) + "ms"
            + " bCmd=" + ms(localAcc[BEGIN_CMD] * inv) + "ms"
            + " aJoin=" + ms(localAcc[ASYNC_JOIN] * inv) + "ms"
            + " pso=" + ms(localAcc[PSO_COMPILE] * inv) + "ms"
            + " tick=" + ms(localAcc[CLIENT_TICK] * inv) + "ms");
        System.err.println("[dx12-java] P51 world n=" + n
            + " submitFeatures=" + ms(localAcc[SUBMIT_FEATURES] * inv) + "ms"
            + " prepareChunks=" + ms(localAcc[PREPARE_CHUNKS] * inv) + "ms"
            + " renderGroup=" + ms(localAcc[RENDER_GROUP] * inv) + "ms"
            + " compileSections=" + ms(localAcc[COMPILE_SECTIONS] * inv) + "ms"
            + " uploadTerrain=" + ms(localAcc[UPLOAD_TERRAIN] * inv) + "ms"
            + " occlusion=" + ms(localAcc[OCCLUSION] * inv) + "ms");
        System.err.println("[dx12-java] P52 world2 n=" + n
            + " prepareFeatures=" + ms(localAcc[PREPARE_FEATURES] * inv) + "ms"
            + " execFrameGraph=" + ms(localAcc[EXECUTE_FRAMEGRAPH] * inv) + "ms"
            + " [execFeaturesSolid=" + ms(localAcc[EXEC_FEATURES] * inv) + "ms]"
            + " " + gcStats(n));
        StringBuilder p53 = new StringBuilder(256);
        p53.append("[dx12-java] P53 waves n=").append(n)
            .append(" be=").append(ms(localAcc[BLOCK_ENTITIES] * inv)).append("ms")
            .append(" transSort=").append(ms(localAcc[TRANSLUCENT_SORT] * inv)).append("ms")
            .append(" transRender=").append(ms(localAcc[TRANSLUCENT_RENDER] * inv)).append("ms")
            .append(" pt=").append(ms(localAcc[PARTICLES] * inv)).append("ms")
            .append(" items=").append(ms(localAcc[ITEMS] * inv)).append("ms")
            .append(" animTex=").append(ms(localAcc[ANIM_TEXTURES] * inv)).append("ms")
            .append(" guiPrep=").append(ms(localAcc[GUI_PREPARE] * inv)).append("ms")
            .append(" weather=").append(ms(localAcc[WEATHER] * inv)).append("ms");
        for (int i = 0; i < WAVE_COUNT; i++) {
            long g = localGpu[i];
            long f = localFallback[i];
            long b = localBytes[i];
            if (g != 0L || f != 0L || b != 0L) {
                p53.append(' ').append(WAVE_NAMES[i])
                    .append("[gpu=").append(String.format(java.util.Locale.ROOT, "%.1f", g * inv))
                    .append(" fb=").append(String.format(java.util.Locale.ROOT, "%.1f", f * inv))
                    .append(" B=").append(String.format(java.util.Locale.ROOT, "%.0f", b * inv))
                    .append(']');
            }
        }
        long dmOk = com.xgdt.dx12.terrain.DirectTerrainMesher.getDirectOkCount();
        long dmFb = com.xgdt.dx12.terrain.DirectTerrainMesher.getDirectFallbackCount();
        long dmErr = com.xgdt.dx12.terrain.DirectTerrainMesher.getDirectErrorCount();
        long dDmOk = dmOk - prevDirectOk;
        long dDmFb = dmFb - prevDirectFb;
        long dDmErr = dmErr - prevDirectErr;
        prevDirectOk = dmOk;
        prevDirectFb = dmFb;
        prevDirectErr = dmErr;
        p53.append(" dirMesh[ok=").append(dDmOk).append('/').append(dmOk)
            .append(" fb=").append(dDmFb).append('/').append(dmFb)
            .append(" err=").append(dDmErr).append('/').append(dmErr)
            .append(']');
        System.err.println(p53.toString());
        System.err.println("[dx12-java] P55 extTick n=" + n
            + " ext[occ=" + ms(localAcc[EXT_LEVEL_OCC] * inv)
            + " ent=" + ms(localAcc[EXT_ENTITIES] * inv)
            + " be=" + ms(localAcc[EXT_BLOCK_ENTITIES] * inv)
            + " pt=" + ms(localAcc[EXT_PARTICLES] * inv)
            + " gui=" + ms(localAcc[EXT_GUI] * inv)
            + " lm=" + ms(localAcc[EXT_LIGHTMAP] * inv) + "]ms"
            + " tick[ent=" + ms(localAcc[TICK_ENTITIES] * inv)
            + " be=" + ms(localAcc[TICK_BLOCK_ENTITIES] * inv)
            + " anim=" + ms(localAcc[TICK_ANIMATE] * inv)
            + " pkt=" + ms(localAcc[TICK_PACKETS] * inv)
            + " task=" + ms(localAcc[TICK_TASKS] * inv)
            + " light=" + ms(localAcc[TICK_LIGHT] * inv)
            + " pt=" + ms(localAcc[TICK_PARTICLES] * inv)
            + " chunks=" + ms(localAcc[TICK_CHUNKS] * inv)
            + " pick=" + ms(localAcc[TICK_PICK] * inv)
            + " snd=" + ms(localAcc[TICK_SOUND] * inv)
            + " gr=" + ms(localAcc[TICK_GAME_RENDERER] * inv)
            + " gui=" + ms(localAcc[TICK_GUI] * inv) + "]ms"
            + " drn=" + ms(localAcc[SLICER_DRAIN] * inv)
            + "[e=" + ms(localAcc[DRN_ENT] * inv)
            + " b=" + ms(localAcc[DRN_BE] * inv)
            + " a=" + ms(localAcc[DRN_ANIM] * inv)
            + " p=" + ms(localAcc[DRN_PT] * inv) + "]ms");
        if (STACK_SAMPLE_ENABLED) {
            System.err.println(Dx12StackSampler.report(10));
        }
    }

    private static String ms(double ns) {
        return String.format(java.util.Locale.ROOT, "%.2f", ns / 1_000_000.0);
    }

    /** P52：本区间内 GC 次数/耗时增量 + 当前堆占用，用于判断是否有分配风暴。 */
    private static long gcCountBase = -1L;
    private static long gcTimeBase = -1L;
    private static long prevDirectOk;
    private static long prevDirectFb;
    private static long prevDirectErr;

    private static String gcStats(int n) {
        long count = 0L;
        long time = 0L;
        for (java.lang.management.GarbageCollectorMXBean gc
                : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0L) {
                count += c;
            }
            if (t > 0L) {
                time += t;
            }
        }
        if (gcCountBase < 0L) {
            gcCountBase = count;
            gcTimeBase = time;
        }
        long dc = count - gcCountBase;
        long dt = time - gcTimeBase;
        gcCountBase = count;
        gcTimeBase = time;
        long usedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20;
        return String.format(java.util.Locale.ROOT,
            "gc(per%dF)=%d/%.1fms heap=%dMB", n, dc, (double) dt, usedMb);
    }
}
