package com.xgdt.dx12.dx12;

/**
 * Lightweight opt-in sub-stage profiler for {@code GameRenderer.renderLevel}.
 * Zero overhead when {@link Dx12RenderProf#ENABLED} is false.
 */
public final class Dx12WorldProf {
    public static final int LEVEL_RENDER = 0;
    public static final int SHADER_PACK_HOOK = 1;
    public static final int DLSS_CAPTURE = 2;
    public static final int LOD_RENDER = 3;
    public static final int SHADER_PACK = 4;
    public static final int CLEAR_DEPTH = 5;
    public static final int HAND = 6;
    public static final int FEATURES_ALL = 7;
    public static final int CROSSHAIR = 8;
    public static final int PRE_LVL = 9;
    public static final int MID_LVL_CLR = 10;
    public static final int POST_CLR = 11;

    static final int N = 12;
    private static final long[] acc = new long[N];
    static final long[] cur = new long[N];
    private static final long[] mark = new long[N];
    private static long tHead;
    private static long tLvlEnd;
    private static long tClrEnd;

    private Dx12WorldProf() {}

    private static void add(int stage, long dt) {
        if (Dx12RenderProf.ENABLED) {
            acc[stage] += dt;
        }
        if (Dx12RenderProf.SPIKE_TRACE) {
            cur[stage] += dt;
        }
    }

    public static void onHead() {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) tHead = System.nanoTime();
    }

    public static void onLvlStart() {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) {
            long now = System.nanoTime();
            if (tHead != 0L) add(PRE_LVL, now - tHead);
            mark[LEVEL_RENDER] = now;
        }
    }

    public static void onLvlEnd() {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) {
            long now = System.nanoTime();
            add(LEVEL_RENDER, now - mark[LEVEL_RENDER]);
            tLvlEnd = now;
        }
    }

    public static void onClrStart() {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) {
            long now = System.nanoTime();
            if (tLvlEnd != 0L) add(MID_LVL_CLR, now - tLvlEnd);
            mark[CLEAR_DEPTH] = now;
        }
    }

    public static void onClrEnd() {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) {
            long now = System.nanoTime();
            add(CLEAR_DEPTH, now - mark[CLEAR_DEPTH]);
            tClrEnd = now;
        }
    }

    public static void onReturn() {
        if ((Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) && tClrEnd != 0L) {
            add(POST_CLR, System.nanoTime() - tClrEnd);
            tHead = 0L;
            tLvlEnd = 0L;
            tClrEnd = 0L;
        }
    }

    public static void begin(int stage) {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) {
            mark[stage] = System.nanoTime();
        }
    }

    public static void end(int stage) {
        if (Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE) {
            add(stage, System.nanoTime() - mark[stage]);
        }
    }

    public static void printAndReset(int n) {
        double inv = n > 0 ? 1.0 / n : 0.0;
        System.err.println("[dx12-java] P56 wrdSub n=" + n
            + " preLvl=" + RenderProfReport.ms(acc[PRE_LVL] * inv) + "ms"
            + " lvlRnd=" + RenderProfReport.ms(acc[LEVEL_RENDER] * inv) + "ms"
            + " mid=" + RenderProfReport.ms(acc[MID_LVL_CLR] * inv) + "ms"
            + "[dlss=" + RenderProfReport.ms(acc[DLSS_CAPTURE] * inv)
            + " lod=" + RenderProfReport.ms(acc[LOD_RENDER] * inv)
            + " sp=" + RenderProfReport.ms(acc[SHADER_PACK] * inv) + "]ms"
            + " clrD=" + RenderProfReport.ms(acc[CLEAR_DEPTH] * inv) + "ms"
            + " postClr=" + RenderProfReport.ms(acc[POST_CLR] * inv) + "ms"
            + "[hand=" + RenderProfReport.ms(acc[HAND] * inv)
            + " featAll=" + RenderProfReport.ms(acc[FEATURES_ALL] * inv)
            + " xhair=" + RenderProfReport.ms(acc[CROSSHAIR] * inv) + "]ms");
        java.util.Arrays.fill(acc, 0L);
    }
}
