package com.xgdt.dx12.dx12;

/**
 * Zero-allocation spike recorder and background MIN_PRIORITY report/spike logger thread
 * extracted from {@link Dx12RenderProf}.
 */
final class RenderProfSpikeLogger {
    static final long SPIKE_THRESHOLD_NS = resolveSpikeThresholdNs();
    static final long SPIKE_MAX_NS = 80_000_000L; // ignore pauses/loads >= 80ms
    static final int SPIKE_RING_SIZE = 32;

    static volatile int spikeWriteSeq;
    static volatile int spikeClippedCount;
    private static volatile long spikeClippedMaxNs;
    private static volatile long spikeClippedLastNs;
    static volatile boolean spikeThreadStarted;
    static volatile long lastRecordingReadyNs;
    static volatile long lastWaitSubmitNs;

    private static final long[] spikeInterval = new long[SPIKE_RING_SIZE];
    private static final long[] spikeCycles = new long[SPIKE_RING_SIZE];
    private static final long[] spikePf = new long[SPIKE_RING_SIZE];
    private static final long[] spikeKt100ns = new long[SPIKE_RING_SIZE];
    private static final long[] spikeUt100ns = new long[SPIKE_RING_SIZE];
    private static final long[] spikeCswAbs = new long[SPIKE_RING_SIZE];
    private static final long[] spikeOutside = new long[SPIKE_RING_SIZE];
    private static final long[] spikeRecReady = new long[SPIKE_RING_SIZE];
    private static final long[] spikeWaitSub = new long[SPIKE_RING_SIZE];
    private static final long[][] spikeStages = new long[SPIKE_RING_SIZE][Dx12RenderProf.N];
    private static final long[][] spikeWrd = new long[SPIKE_RING_SIZE][Dx12WorldProf.N];
    private static volatile double baselineCyclesPerMs;
    private static volatile boolean osStatsSupported = true;
    private static volatile boolean cswSupported = true;
    private static volatile boolean mtxSupported = true;
    private static final long[] OS_STATS_START = new long[4];
    private static final long[] OS_STATS_END = new long[4];
    private static long prevStartCyc, prevStartPf, prevStartKt, prevStartUt;

    static void sampleOsStatsStart(long[] outDelta) {
        // Keep per-frame Render-thread overhead at ~15ns: QueryThreadCycleTime only.
        // Heavy OS queries (NtQuerySystemInformation / K32GetProcessMemoryInfo) run on
        // the MIN_PRIORITY background logger thread once per 500ms spike window.
        long nowCyc = Dx12Native.dx12QueryThreadCycleTime();
        outDelta[0] = prevStartCyc != 0L ? Math.max(0L, nowCyc - prevStartCyc) : 0L;
        outDelta[1] = 0L; outDelta[2] = 0L; outDelta[3] = 0L;
        prevStartCyc = nowCyc;
    }

    static void sampleOsStatsEnd() {
        // No-op: avoid kernel working-set / timer syscalls on Render thread every frame.
    }

    private RenderProfSpikeLogger() {}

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

    static void recordFrame(long dtNs, long[] cur) {
        recordFrame(dtNs, 0L, cur);
    }

    static void recordFrame(long dtNs, long deltaCycles, long[] cur) {
        recordFrame(dtNs, deltaCycles, 0L, 0L, 0L, cur);
    }

    static void recordFrame(
            long dtNs,
            long deltaCycles,
            long deltaPf,
            long deltaKt100ns,
            long deltaUt100ns,
            long[] cur) {
        if (!spikeThreadStarted) {
            startSpikeThread();
        }
        long rdy = lastRecordingReadyNs;
        long wsub = lastWaitSubmitNs;
        lastRecordingReadyNs = 0L;
        lastWaitSubmitNs = 0L;
        if (dtNs > 50_000L && dtNs < 500_000L && deltaCycles > 0L) {
            double cpm = deltaCycles * 1_000_000.0 / dtNs;
            double base = baselineCyclesPerMs;
            baselineCyclesPerMs = base <= 0.0 ? cpm : base * 0.99 + cpm * 0.01;
        }
        if (dtNs >= SPIKE_THRESHOLD_NS && dtNs < SPIKE_MAX_NS) {
            int idx = spikeWriteSeq & (SPIKE_RING_SIZE - 1);
            spikeInterval[idx] = dtNs;
            spikeCycles[idx] = deltaCycles;
            spikePf[idx] = deltaPf;
            spikeKt100ns[idx] = deltaKt100ns;
            spikeUt100ns[idx] = deltaUt100ns;
            spikeCswAbs[idx] = -1L;
            spikeOutside[idx] = dtNs - cur[Dx12RenderProf.FRAME];
            spikeRecReady[idx] = rdy;
            spikeWaitSub[idx] = wsub;
            System.arraycopy(cur, 0, spikeStages[idx], 0, Dx12RenderProf.N);
            System.arraycopy(Dx12WorldProf.cur, 0, spikeWrd[idx], 0, Dx12WorldProf.N);
            spikeWriteSeq = spikeWriteSeq + 1;
        } else if (dtNs >= SPIKE_MAX_NS) {
            spikeClippedLastNs = dtNs;
            if (dtNs > spikeClippedMaxNs) {
                spikeClippedMaxNs = dtNs;
            }
            spikeClippedCount = spikeClippedCount + 1;
        }
        java.util.Arrays.fill(cur, 0L);
        java.util.Arrays.fill(Dx12WorldProf.cur, 0L);
    }

    static void startSpikeThread() {
        spikeThreadStarted = true;
        final int initialSpikeSeq = spikeWriteSeq;
        final int initialReportSeq = Dx12RenderProf.reportWriteSeq;
        final int initialClippedCount = spikeClippedCount;
        Thread t = new Thread(() -> {
            int readSeq = initialSpikeSeq;
            int readReportSeq = initialReportSeq;
            int readClippedCount = initialClippedCount;
            long prevGcCount = -1L;
            long prevGcTimeMs = -1L;
            long prevCsw = -1L;
            long[] mtxOut = new long[8];
            long[] localAcc = new long[Dx12RenderProf.N];
            long[] localGpu = new long[Dx12RenderProf.WAVE_COUNT];
            long[] localFallback = new long[Dx12RenderProf.WAVE_COUNT];
            long[] localBytes = new long[Dx12RenderProf.WAVE_COUNT];
            while (true) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                    return;
                }
                int rSeq = Dx12RenderProf.reportWriteSeq;
                if (rSeq != readReportSeq) {
                    readReportSeq = rSeq;
                    System.arraycopy(Dx12RenderProf.snapAcc, 0, localAcc, 0, Dx12RenderProf.N);
                    System.arraycopy(Dx12RenderProf.snapGpu, 0, localGpu, 0, Dx12RenderProf.WAVE_COUNT);
                    System.arraycopy(Dx12RenderProf.snapFallback, 0, localFallback, 0, Dx12RenderProf.WAVE_COUNT);
                    System.arraycopy(Dx12RenderProf.snapBytes, 0, localBytes, 0, Dx12RenderProf.WAVE_COUNT);
                    long localIntervalNs = Dx12RenderProf.snapIntervalNs;
                    int n = Dx12RenderProf.snapFrames;
                    if (n > 0) {
                        RenderProfReport.printSummary(n, localIntervalNs, localAcc, localGpu, localFallback, localBytes);
                    }
                }
                int curClipped = spikeClippedCount;
                if (curClipped != readClippedCount) {
                    int deltaClip = curClipped - readClippedCount;
                    readClippedCount = curClipped;
                    long maxClip = spikeClippedMaxNs;
                    long lastClip = spikeClippedLastNs;
                    spikeClippedMaxNs = 0L;
                    System.err.println("[dx12-spike-clipped] n=" + deltaClip
                        + " total=" + curClipped
                        + " max=" + RenderProfReport.ms(maxClip) + "ms"
                        + " last=" + RenderProfReport.ms(lastClip) + "ms"
                        + " threshold=" + RenderProfReport.ms(SPIKE_MAX_NS) + "ms");
                }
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
                long[] wrd = spikeWrd[idx];
                long cswAbs = -1L;
                if (cswSupported && Dx12Native.isLoaded()) {
                    try {
                        cswAbs = Dx12Native.dx12QueryContextSwitches();
                    } catch (UnsatisfiedLinkError ignored) {
                        cswSupported = false;
                    }
                }
                long cswDelta = (cswAbs >= 0L && prevCsw >= 0L && cswAbs >= prevCsw) ? (cswAbs - prevCsw) : -1L;
                if (cswAbs >= 0L) {
                    prevCsw = cswAbs;
                }
                if (osStatsSupported && Dx12Native.isLoaded()) {
                    try {
                        Dx12Native.dx12QueryThreadOsStats(OS_STATS_END);
                        if (prevStartPf > 0L && OS_STATS_END[1] >= prevStartPf) {
                            spikePf[idx] = OS_STATS_END[1] - prevStartPf;
                        }
                        prevStartPf = OS_STATS_END[1];
                    } catch (UnsatisfiedLinkError ignored) {
                        osStatsSupported = false;
                    }
                }
                boolean hasMtx = false;
                if (mtxSupported && Dx12Native.isLoaded()) {
                    try {
                        Dx12Native.dx12QueryMutexWaitStats(mtxOut);
                        hasMtx = (mtxOut[4] | mtxOut[5] | mtxOut[6] | mtxOut[7]) > 0L;
                    } catch (UnsatisfiedLinkError ignored) {
                        mtxSupported = false;
                    }
                }
                printSpike(total, idx, st, wrd, dGcC, dGcMs, cswDelta, hasMtx ? mtxOut : null);
                readSeq = w;
            }
        }, "dx12-spike-logger");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void printSpike(
            int total, int idx, long[] st, long[] wrd, long dGcC, long dGcMs, long cswDelta, long[] mtx) {
        long cyc = spikeCycles[idx];
        String cycSuffix = "";
        if (cyc > 0L) {
            double base = baselineCyclesPerMs;
            cycSuffix = " cyc=" + fmt2(cyc / 1_000_000.0) + "M";
            if (base > 0.0) {
                double estCpuMs = cyc / base;
                double wallMs = spikeInterval[idx] / 1_000_000.0;
                double ratio = wallMs > 0.0 ? estCpuMs / wallMs : 0.0;
                cycSuffix += " estCpu=" + fmt2(estCpuMs) + "ms ratio=" + fmt2(ratio)
                    + " cycPerMs=" + fmt2(base / 1_000_000.0) + "M";
            }
        }
        long pf = spikePf[idx];
        long kt = spikeKt100ns[idx];
        long ut = spikeUt100ns[idx];
        // 500ms-window deltas sampled on the background logger thread, not single-frame counts.
        String osSuffix = (pf > 0L || kt > 0L || ut > 0L)
            ? " pf500=" + pf + " kt=" + fmt2(kt / 10_000.0) + "ms ut=" + fmt2(ut / 10_000.0) + "ms"
            : "";
        if (cswDelta >= 0L) {
            osSuffix += " csw500=" + cswDelta;
        }
        if (mtx != null) {
            osSuffix += " mtxE=" + mtx[0] + "/" + mtx[4]
                + " mtxB=" + mtx[1] + "/" + mtx[5]
                + " mtxS=" + mtx[2] + "/" + mtx[6]
                + " mtxP=" + mtx[3] + "/" + mtx[7];
        }
        System.err.println("[dx12-spike] n=" + total
            + (spikeClippedCount > 0 ? " clip=" + spikeClippedCount : "")
            + " dt=" + RenderProfReport.ms(spikeInterval[idx]) + "ms"
            + cycSuffix
            + osSuffix
            + " out=" + RenderProfReport.ms(spikeOutside[idx]) + "ms"
            + " frm=" + RenderProfReport.ms(st[Dx12RenderProf.FRAME]) + "ms"
            + " ext=" + RenderProfReport.ms(st[Dx12RenderProf.EXTRACT]) + "ms"
            + " rnd=" + RenderProfReport.ms(st[Dx12RenderProf.RENDER]) + "ms"
            + " wrd=" + RenderProfReport.ms(st[Dx12RenderProf.WORLD]) + "ms"
            + " gui=" + RenderProfReport.ms(st[Dx12RenderProf.GUI]) + "ms"
            + " acq=" + RenderProfReport.ms(st[Dx12RenderProf.ACQUIRE]) + "ms"
            + " blit=" + RenderProfReport.ms(st[Dx12RenderProf.BLIT]) + "ms"
            + " prs=" + RenderProfReport.ms(st[Dx12RenderProf.PRESENT]) + "ms"
            + " waitSub=" + RenderProfReport.ms(spikeWaitSub[idx]) + "ms"
            + " recRdy=" + RenderProfReport.ms(spikeRecReady[idx]) + "ms"
            + " upT=" + RenderProfReport.ms(st[Dx12RenderProf.UPLOAD_TERRAIN]) + "ms"
            + " prepC=" + RenderProfReport.ms(st[Dx12RenderProf.PREPARE_CHUNKS]) + "ms"
            + " occ=" + RenderProfReport.ms(st[Dx12RenderProf.OCCLUSION]) + "ms"
            + " fg=" + RenderProfReport.ms(st[Dx12RenderProf.EXECUTE_FRAMEGRAPH]) + "ms"
            + " feat=" + RenderProfReport.ms(st[Dx12RenderProf.EXEC_FEATURES]) + "ms"
            + " anim=" + RenderProfReport.ms(st[Dx12RenderProf.ANIM_TEXTURES]) + "ms"
            + " bCmd=" + RenderProfReport.ms(st[Dx12RenderProf.BEGIN_CMD]) + "ms"
            + " aJoin=" + RenderProfReport.ms(st[Dx12RenderProf.ASYNC_JOIN]) + "ms"
            + " pso=" + RenderProfReport.ms(st[Dx12RenderProf.PSO_COMPILE]) + "ms"
            + " tick=" + RenderProfReport.ms(st[Dx12RenderProf.CLIENT_TICK]) + "ms"
            + " extGui=" + RenderProfReport.ms(st[Dx12RenderProf.EXT_GUI]) + "ms"
            + " extLm=" + RenderProfReport.ms(st[Dx12RenderProf.EXT_LIGHTMAP]) + "ms"
            + (st[Dx12RenderProf.EXT_LEVEL_OCC] >= 5_000L ? " eOcc=" + RenderProfReport.ms(st[Dx12RenderProf.EXT_LEVEL_OCC]) + "ms" : "")
            + (st[Dx12RenderProf.EXT_ENTITIES] >= 5_000L ? " eEnt=" + RenderProfReport.ms(st[Dx12RenderProf.EXT_ENTITIES]) + "ms" : "")
            + (st[Dx12RenderProf.EXT_BLOCK_ENTITIES] >= 5_000L ? " eBe=" + RenderProfReport.ms(st[Dx12RenderProf.EXT_BLOCK_ENTITIES]) + "ms" : "")
            + (st[Dx12RenderProf.EXT_PARTICLES] >= 5_000L ? " ePt=" + RenderProfReport.ms(st[Dx12RenderProf.EXT_PARTICLES]) + "ms" : "")
            + (st[Dx12RenderProf.SUBMIT_FEATURES] >= 5_000L ? " subF=" + RenderProfReport.ms(st[Dx12RenderProf.SUBMIT_FEATURES]) + "ms" : "")
            + (st[Dx12RenderProf.PREPARE_FEATURES] >= 5_000L ? " prepF=" + RenderProfReport.ms(st[Dx12RenderProf.PREPARE_FEATURES]) + "ms" : "")
            + (st[Dx12RenderProf.COMPILE_SECTIONS] >= 5_000L ? " cmpS=" + RenderProfReport.ms(st[Dx12RenderProf.COMPILE_SECTIONS]) + "ms" : "")
            + (wrd[Dx12WorldProf.PRE_LVL] >= 5_000L ? " wPre=" + RenderProfReport.ms(wrd[Dx12WorldProf.PRE_LVL]) + "ms" : "")
            + (wrd[Dx12WorldProf.LEVEL_RENDER] >= 5_000L ? " wLvl=" + RenderProfReport.ms(wrd[Dx12WorldProf.LEVEL_RENDER]) + "ms" : "")
            + (wrd[Dx12WorldProf.MID_LVL_CLR] >= 5_000L ? " wMid=" + RenderProfReport.ms(wrd[Dx12WorldProf.MID_LVL_CLR]) + "ms" : "")
            + (wrd[Dx12WorldProf.DLSS_CAPTURE] >= 5_000L ? " wDlss=" + RenderProfReport.ms(wrd[Dx12WorldProf.DLSS_CAPTURE]) + "ms" : "")
            + (wrd[Dx12WorldProf.LOD_RENDER] >= 5_000L ? " wLod=" + RenderProfReport.ms(wrd[Dx12WorldProf.LOD_RENDER]) + "ms" : "")
            + (wrd[Dx12WorldProf.SHADER_PACK] >= 5_000L ? " wSp=" + RenderProfReport.ms(wrd[Dx12WorldProf.SHADER_PACK]) + "ms" : "")
            + (wrd[Dx12WorldProf.CLEAR_DEPTH] >= 5_000L ? " wClr=" + RenderProfReport.ms(wrd[Dx12WorldProf.CLEAR_DEPTH]) + "ms" : "")
            + (wrd[Dx12WorldProf.POST_CLR] >= 5_000L ? " wPost=" + RenderProfReport.ms(wrd[Dx12WorldProf.POST_CLR]) + "ms" : "")
            + (wrd[Dx12WorldProf.HAND] >= 5_000L ? " wHand=" + RenderProfReport.ms(wrd[Dx12WorldProf.HAND]) + "ms" : "")
            + (wrd[Dx12WorldProf.FEATURES_ALL] >= 5_000L ? " wFeat=" + RenderProfReport.ms(wrd[Dx12WorldProf.FEATURES_ALL]) + "ms" : "")
            + (wrd[Dx12WorldProf.CROSSHAIR] >= 5_000L ? " wXhr=" + RenderProfReport.ms(wrd[Dx12WorldProf.CROSSHAIR]) + "ms" : "")
            + " tEnt=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_ENTITIES]) + "ms"
            + (st[Dx12RenderProf.TICK_BLOCK_ENTITIES] != 0L ? " tBe=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_BLOCK_ENTITIES]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_ANIMATE] != 0L ? " tAnim=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_ANIMATE]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_PACKETS] != 0L ? " tPkt=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_PACKETS]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_TASKS] >= 5_000L ? " tTask=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_TASKS]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_CHUNKS] >= 5_000L ? " tChk=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_CHUNKS]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_PICK] >= 5_000L ? " tPick=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_PICK]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_SOUND] >= 5_000L ? " tSnd=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_SOUND]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_GAME_RENDERER] >= 5_000L ? " tGr=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_GAME_RENDERER]) + "ms" : "")
            + (st[Dx12RenderProf.TICK_GUI] >= 5_000L ? " tGui=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_GUI]) + "ms" : "")
            + (st[Dx12RenderProf.SLICER_DRAIN] >= 5_000L ? " tDrn=" + RenderProfReport.ms(st[Dx12RenderProf.SLICER_DRAIN]) + "ms" : "")
            + (st[Dx12RenderProf.DRN_ENT] >= 5_000L ? " dEnt=" + RenderProfReport.ms(st[Dx12RenderProf.DRN_ENT]) + "ms" : "")
            + (st[Dx12RenderProf.DRN_BE] >= 5_000L ? " dBe=" + RenderProfReport.ms(st[Dx12RenderProf.DRN_BE]) + "ms" : "")
            + (st[Dx12RenderProf.DRN_ANIM] >= 5_000L ? " dAnim=" + RenderProfReport.ms(st[Dx12RenderProf.DRN_ANIM]) + "ms" : "")
            + (st[Dx12RenderProf.DRN_PT] >= 5_000L ? " dPt=" + RenderProfReport.ms(st[Dx12RenderProf.DRN_PT]) + "ms" : "")
            + " tPt=" + RenderProfReport.ms(st[Dx12RenderProf.TICK_PARTICLES]) + "ms"
            + " gc500=" + dGcC + "/" + dGcMs + "ms");
    }

    private static String fmt2(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }
}
