package com.xgdt.dx12.dx12;

/**
 * Interval summary formatting, JSON snapshot assembly, and GC stats helper
 * extracted from {@link Dx12RenderProf}.
 */
final class RenderProfReport {
    private static final String[] WAVE_NAMES = {
        "be", "trans", "pt", "items", "animTex", "worldText", "hud", "weather"
    };

    /** P52：本区间内 GC 次数/耗时增量 + 当前堆占用，用于判断是否有分配风暴。 */
    private static long gcCountBase = -1L;
    private static long gcTimeBase = -1L;
    private static long prevDirectOk;
    private static long prevDirectFb;
    private static long prevDirectErr;

    private RenderProfReport() {}

    static void printSummary(int n, long intervalNs, long[] localAcc,
            long[] localGpu, long[] localFallback, long[] localBytes) {
        double inv = 1.0 / n;
        System.err.println("[dx12-java] P50 render n=" + n
            + " frameInterval=" + ms(intervalNs * inv) + "ms"
            + " frame=" + ms(localAcc[Dx12RenderProf.FRAME] * inv) + "ms"
            + " extract=" + ms(localAcc[Dx12RenderProf.EXTRACT] * inv) + "ms"
            + " render=" + ms(localAcc[Dx12RenderProf.RENDER] * inv) + "ms"
            + "[world=" + ms(localAcc[Dx12RenderProf.WORLD] * inv)
            + " gui=" + ms(localAcc[Dx12RenderProf.GUI] * inv) + "]ms"
            + " acq=" + ms(localAcc[Dx12RenderProf.ACQUIRE] * inv) + "ms"
            + " blit=" + ms(localAcc[Dx12RenderProf.BLIT] * inv) + "ms"
            + " present=" + ms(localAcc[Dx12RenderProf.PRESENT] * inv) + "ms"
            + " bCmd=" + ms(localAcc[Dx12RenderProf.BEGIN_CMD] * inv) + "ms"
            + " aJoin=" + ms(localAcc[Dx12RenderProf.ASYNC_JOIN] * inv) + "ms"
            + " pso=" + ms(localAcc[Dx12RenderProf.PSO_COMPILE] * inv) + "ms"
            + " tick=" + ms(localAcc[Dx12RenderProf.CLIENT_TICK] * inv) + "ms");
        System.err.println("[dx12-java] P51 world n=" + n
            + " submitFeatures=" + ms(localAcc[Dx12RenderProf.SUBMIT_FEATURES] * inv) + "ms"
            + " prepareChunks=" + ms(localAcc[Dx12RenderProf.PREPARE_CHUNKS] * inv) + "ms"
            + " renderGroup=" + ms(localAcc[Dx12RenderProf.RENDER_GROUP] * inv) + "ms"
            + " compileSections=" + ms(localAcc[Dx12RenderProf.COMPILE_SECTIONS] * inv) + "ms"
            + " uploadTerrain=" + ms(localAcc[Dx12RenderProf.UPLOAD_TERRAIN] * inv) + "ms"
            + " occlusion=" + ms(localAcc[Dx12RenderProf.OCCLUSION] * inv) + "ms");
        System.err.println("[dx12-java] P52 world2 n=" + n
            + " prepareFeatures=" + ms(localAcc[Dx12RenderProf.PREPARE_FEATURES] * inv) + "ms"
            + " execFrameGraph=" + ms(localAcc[Dx12RenderProf.EXECUTE_FRAMEGRAPH] * inv) + "ms"
            + " [execFeaturesSolid=" + ms(localAcc[Dx12RenderProf.EXEC_FEATURES] * inv) + "ms]"
            + " " + gcStats(n));
        StringBuilder p53 = new StringBuilder(256);
        p53.append("[dx12-java] P53 waves n=").append(n)
            .append(" be=").append(ms(localAcc[Dx12RenderProf.BLOCK_ENTITIES] * inv)).append("ms")
            .append(" transSort=").append(ms(localAcc[Dx12RenderProf.TRANSLUCENT_SORT] * inv)).append("ms")
            .append(" transRender=").append(ms(localAcc[Dx12RenderProf.TRANSLUCENT_RENDER] * inv)).append("ms")
            .append(" pt=").append(ms(localAcc[Dx12RenderProf.PARTICLES] * inv)).append("ms")
            .append(" items=").append(ms(localAcc[Dx12RenderProf.ITEMS] * inv)).append("ms")
            // ANIM_TEXTURES fires at 20 Hz tick rate; dividing by all render frames n dilutes per-tick cost.
            .append(" animTexAvg=").append(ms(localAcc[Dx12RenderProf.ANIM_TEXTURES] * inv)).append("ms")
            .append(" guiPrep=").append(ms(localAcc[Dx12RenderProf.GUI_PREPARE] * inv)).append("ms")
            .append(" weather=").append(ms(localAcc[Dx12RenderProf.WEATHER] * inv)).append("ms");
        for (int i = 0; i < Dx12RenderProf.WAVE_COUNT; i++) {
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
            + " ext[occ=" + ms(localAcc[Dx12RenderProf.EXT_LEVEL_OCC] * inv)
            + " ent=" + ms(localAcc[Dx12RenderProf.EXT_ENTITIES] * inv)
            + " be=" + ms(localAcc[Dx12RenderProf.EXT_BLOCK_ENTITIES] * inv)
            + " pt=" + ms(localAcc[Dx12RenderProf.EXT_PARTICLES] * inv)
            + " gui=" + ms(localAcc[Dx12RenderProf.EXT_GUI] * inv)
            + " lm=" + ms(localAcc[Dx12RenderProf.EXT_LIGHTMAP] * inv) + "]ms"
            + " tick[ent=" + ms(localAcc[Dx12RenderProf.TICK_ENTITIES] * inv)
            + " be=" + ms(localAcc[Dx12RenderProf.TICK_BLOCK_ENTITIES] * inv)
            + " anim=" + ms(localAcc[Dx12RenderProf.TICK_ANIMATE] * inv)
            + " pkt=" + ms(localAcc[Dx12RenderProf.TICK_PACKETS] * inv)
            + " task=" + ms(localAcc[Dx12RenderProf.TICK_TASKS] * inv)
            + " light=" + ms(localAcc[Dx12RenderProf.TICK_LIGHT] * inv)
            + " pt=" + ms(localAcc[Dx12RenderProf.TICK_PARTICLES] * inv)
            + " chunks=" + ms(localAcc[Dx12RenderProf.TICK_CHUNKS] * inv)
            + " pick=" + ms(localAcc[Dx12RenderProf.TICK_PICK] * inv)
            + " snd=" + ms(localAcc[Dx12RenderProf.TICK_SOUND] * inv)
            + " gr=" + ms(localAcc[Dx12RenderProf.TICK_GAME_RENDERER] * inv)
            + " gui=" + ms(localAcc[Dx12RenderProf.TICK_GUI] * inv) + "]ms"
            + " drn=" + ms(localAcc[Dx12RenderProf.SLICER_DRAIN] * inv)
            + "[e=" + ms(localAcc[Dx12RenderProf.DRN_ENT] * inv)
            + " b=" + ms(localAcc[Dx12RenderProf.DRN_BE] * inv)
            + " a=" + ms(localAcc[Dx12RenderProf.DRN_ANIM] * inv)
            + " p=" + ms(localAcc[Dx12RenderProf.DRN_PT] * inv) + "]ms");
        Dx12WorldProf.printAndReset(n);
        if (Dx12RenderProf.STACK_SAMPLE_ENABLED) {
            System.err.println(Dx12StackSampler.report(10));
        }
    }

    static java.util.Map<String, Object> buildSnapshotMap(int n, long intervalNs,
            long[] localAcc, long[] localGpu, long[] localFb, long[] localBytes) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("enabled", Dx12RenderProf.ENABLED);
        out.put("frames", n);
        double inv = n > 0 ? 1.0 / (n * 1_000_000.0) : 0.0;
        out.put("frameIntervalMs", round2(intervalNs * inv));
        out.put("frameMs", round2(localAcc[Dx12RenderProf.FRAME] * inv));
        out.put("extractMs", round2(localAcc[Dx12RenderProf.EXTRACT] * inv));
        out.put("renderMs", round2(localAcc[Dx12RenderProf.RENDER] * inv));
        out.put("worldMs", round2(localAcc[Dx12RenderProf.WORLD] * inv));
        out.put("guiMs", round2(localAcc[Dx12RenderProf.GUI] * inv));
        out.put("acqMs", round2(localAcc[Dx12RenderProf.ACQUIRE] * inv));
        out.put("blitMs", round2(localAcc[Dx12RenderProf.BLIT] * inv));
        out.put("presentMs", round2(localAcc[Dx12RenderProf.PRESENT] * inv));
        out.put("beginCmdMs", round2(localAcc[Dx12RenderProf.BEGIN_CMD] * inv));
        out.put("asyncJoinMs", round2(localAcc[Dx12RenderProf.ASYNC_JOIN] * inv));
        out.put("psoCompileMs", round2(localAcc[Dx12RenderProf.PSO_COMPILE] * inv));
        out.put("clientTickMs", round2(localAcc[Dx12RenderProf.CLIENT_TICK] * inv));
        out.put("uploadTerrainMs", round2(localAcc[Dx12RenderProf.UPLOAD_TERRAIN] * inv));
        out.put("prepareChunksMs", round2(localAcc[Dx12RenderProf.PREPARE_CHUNKS] * inv));
        out.put("renderGroupMs", round2(localAcc[Dx12RenderProf.RENDER_GROUP] * inv));
        out.put("occlusionMs", round2(localAcc[Dx12RenderProf.OCCLUSION] * inv));
        java.util.Map<String, Object> waves = new java.util.LinkedHashMap<>();
        double perFrame = n > 0 ? 1.0 / n : 0.0;
        for (int i = 0; i < Dx12RenderProf.WAVE_COUNT; i++) {
            java.util.Map<String, Object> w = new java.util.LinkedHashMap<>();
            w.put("gpu", localGpu[i]);
            w.put("fallback", localFb[i]);
            w.put("bytes", localBytes[i]);
            w.put("gpuPerFrame", round2(localGpu[i] * perFrame));
            w.put("fallbackPerFrame", round2(localFb[i] * perFrame));
            w.put("bytesPerFrame", Math.round(localBytes[i] * perFrame));
            waves.put(WAVE_NAMES[i], w);
        }
        out.put("waves", waves);
        java.util.Map<String, Object> dm = new java.util.LinkedHashMap<>();
        dm.put("ok", com.xgdt.dx12.terrain.DirectTerrainMesher.getDirectOkCount());
        dm.put("fallback", com.xgdt.dx12.terrain.DirectTerrainMesher.getDirectFallbackCount());
        dm.put("error", com.xgdt.dx12.terrain.DirectTerrainMesher.getDirectErrorCount());
        out.put("directMesher", dm);
        return out;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static String ms(double ns) {
        return String.format(java.util.Locale.ROOT, "%.2f", ns / 1_000_000.0);
    }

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
