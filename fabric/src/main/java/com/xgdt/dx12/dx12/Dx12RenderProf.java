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
    public static volatile boolean SPIKE_TRACE = RenderProfSpikeLogger.SPIKE_THRESHOLD_NS > 0L;
    public static volatile long lastRecordingReadyNs;
    public static volatile long lastWaitSubmitNs;

    private static final long REPORT_INTERVAL_NS = 2_000_000_000L;
    static final boolean STACK_SAMPLE_ENABLED = resolveStackSampleEnabled();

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

    static final int N = 52;
    private static final long[] cur = new long[N];

    // ---- P53：各 wave 活动计数（GPU / 回退 / 上传字节） ----
    public static final int WAVE_BLOCK_ENTITIES = 0;
    public static final int WAVE_TRANSLUCENT = 1;
    public static final int WAVE_PARTICLES = 2;
    public static final int WAVE_ITEMS = 3;
    public static final int WAVE_ANIM_TEX = 4;
    public static final int WAVE_WORLD_TEXT = 5;
    public static final int WAVE_HUD = 6;
    public static final int WAVE_WEATHER = 7;

    static final int WAVE_COUNT = 8;

    private static final long[] gpuCount = new long[WAVE_COUNT];
    private static final long[] fallbackCount = new long[WAVE_COUNT];
    private static final long[] uploadBytes = new long[WAVE_COUNT];

    private static final long[] acc = new long[N];
    private static final long[] mark = new long[N];
    static final long[] snapAcc = new long[N];
    static final long[] snapGpu = new long[WAVE_COUNT];
    static final long[] snapFallback = new long[WAVE_COUNT];
    static final long[] snapBytes = new long[WAVE_COUNT];
    static long snapIntervalNs;
    static int snapFrames;
    static volatile int reportWriteSeq;
    private static long lastFrameStartNs;
    private static long lastReportNs;
    private static long accIntervalNs;
    private static int frames;
    private static boolean samplerStarted;

    /** 常开的帧间隔平滑值（毫秒）：prof 关闭时也给 LOD 诊断行一个 FPS 参考。 */
    private static long idleLastFrameNs;
    private static long lastFrameStartCycles;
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
        long deltaCycles = 0L;
        if (SPIKE_TRACE && Dx12Native.isLoaded()) {
            long nowCycles = Dx12Native.dx12QueryThreadCycleTime();
            if (lastFrameStartCycles != 0L) {
                deltaCycles = Math.max(0L, nowCycles - lastFrameStartCycles);
            }
            lastFrameStartCycles = nowCycles;
        }
        // 常开：LOD 诊断行用平滑帧间隔判断「帧率低是 CPU 还是纯粹 GPU 慢」。
        if (idleLastFrameNs != 0L) {
            long dtNs = now - idleLastFrameNs;
            double dt = dtNs / 1_000_000.0;
            smoothFrameMs = smoothFrameMs <= 0.0 ? dt : smoothFrameMs * 0.9 + dt * 0.1;
            Dx12FpsOverlay.recordFrame(dtNs, now);
            if (SPIKE_TRACE) {
                RenderProfSpikeLogger.lastRecordingReadyNs = lastRecordingReadyNs;
                RenderProfSpikeLogger.lastWaitSubmitNs = lastWaitSubmitNs;
                lastRecordingReadyNs = 0L;
                lastWaitSubmitNs = 0L;
                RenderProfSpikeLogger.recordFrame(dtNs, deltaCycles, cur);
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
        if (!RenderProfSpikeLogger.spikeThreadStarted) {
            RenderProfSpikeLogger.startSpikeThread();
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

    /** Returns the last interval (or live accumulator if {@code clear} is true) as a JSON-friendly map. */
    public static java.util.Map<String, Object> snapshotMap(boolean clear) {
        long[] localAcc = new long[N];
        long[] localGpu = new long[WAVE_COUNT];
        long[] localFb = new long[WAVE_COUNT];
        long[] localBytes = new long[WAVE_COUNT];
        int n;
        long intervalNs;
        if (clear && frames > 0) {
            System.arraycopy(acc, 0, localAcc, 0, N);
            System.arraycopy(gpuCount, 0, localGpu, 0, WAVE_COUNT);
            System.arraycopy(fallbackCount, 0, localFb, 0, WAVE_COUNT);
            System.arraycopy(uploadBytes, 0, localBytes, 0, WAVE_COUNT);
            n = frames;
            intervalNs = accIntervalNs;
            java.util.Arrays.fill(acc, 0L);
            java.util.Arrays.fill(gpuCount, 0L);
            java.util.Arrays.fill(fallbackCount, 0L);
            java.util.Arrays.fill(uploadBytes, 0L);
            accIntervalNs = 0L;
            frames = 0;
        } else if (snapFrames > 0) {
            System.arraycopy(snapAcc, 0, localAcc, 0, N);
            System.arraycopy(snapGpu, 0, localGpu, 0, WAVE_COUNT);
            System.arraycopy(snapFallback, 0, localFb, 0, WAVE_COUNT);
            System.arraycopy(snapBytes, 0, localBytes, 0, WAVE_COUNT);
            n = snapFrames;
            intervalNs = snapIntervalNs;
        } else {
            System.arraycopy(acc, 0, localAcc, 0, N);
            System.arraycopy(gpuCount, 0, localGpu, 0, WAVE_COUNT);
            System.arraycopy(fallbackCount, 0, localFb, 0, WAVE_COUNT);
            System.arraycopy(uploadBytes, 0, localBytes, 0, WAVE_COUNT);
            n = frames;
            intervalNs = accIntervalNs;
        }
        return RenderProfReport.buildSnapshotMap(n, intervalNs, localAcc, localGpu, localFb, localBytes);
    }
}
