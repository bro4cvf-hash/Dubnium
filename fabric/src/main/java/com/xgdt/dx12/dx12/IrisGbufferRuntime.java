package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fast runtime hook layer routing MC 26.3 RenderPearl world geometry passes through
 * translated Iris {@code gbuffers_*} programs and capturing {@code depthtex1} before translucents.
 */
@Environment(EnvType.CLIENT)
public final class IrisGbufferRuntime {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-iris-gbuffer");
    private static final boolean RUNTIME_ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.irisGbuffers", "true"));
    // Guarded until Iris gbuffers_* vertex layout + b0 UBO root-sig parity is verified in Wave 10 QA.
    private static final boolean OVERRIDE_PSO_ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.irisGbuffersOverride", "false"));
    private static final VarHandle VARIANT_INPUTS_VH;

    static {
        VarHandle vh = null;
        try {
            vh = MethodHandles.privateLookupIn(Dx12CompiledRenderPipeline.class, MethodHandles.lookup())
                .findVarHandle(Dx12CompiledRenderPipeline.class, "variantInputs",
                    Dx12CompiledRenderPipeline.VariantInputs.class);
        } catch (Throwable ignored) {
            // Reflection unavailable; override PSO compilation falls back to vanilla.
        }
        VARIANT_INPUTS_VH = vh;
    }

    private static volatile boolean active, inLevelRender, gbuffersEnabled, opaqueDepthCaptured, firstOverrideLogged, firstDescLogged, firstTerrainDescLogged, firstSkyDescLogged;
    private static volatile int packGeneration;
    private static volatile String loadedPackId = "";
    private static volatile ShaderPack activePack;
    private static volatile long[] gbufferRtvHandles, unionRtvHandles;
    private static volatile int[] gbufferRtvFormats, unionRtvFormats, unionTargets;
    private static volatile long lastOpaqueDepthHandle, activeDepth1ViewHandle, activeShadowViewHandle;
    private static volatile long activeIrisUboHandle, lastOverridePsoHandle;
    private static volatile int activeIrisUboOffset, activeIrisUboSize;
    private static final long[] FB_TEX = new long[5], FB_VIEW = new long[5], activeFxSrvHandles = new long[IrisGbufferTargets.MAX_COLORTEX];
    private static volatile int activeFxSrvCount;
    private static volatile long noiseStagingHandle;
    private static ShaderPackDepthConverter depthConverter;
    private static final Map<String, String> PROGRAM_HLSL = new ConcurrentHashMap<>(), PROGRAM_VS_HLSL = new ConcurrentHashMap<>();
    private static final Map<String, int[]> PROGRAM_DRAW_BUFFERS = new ConcurrentHashMap<>();
    private static final Map<String, Long> PSO_CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, IrisGbufferVsAdapter.OverrideBindings> OVERRIDE_BINDINGS = new ConcurrentHashMap<>();
    private static final Map<Long, Map<Integer, Integer>> OVERRIDE_FX_REGS = new ConcurrentHashMap<>();
    private static final Set<String> WARNED_PROGRAMS = ConcurrentHashMap.newKeySet();

    private IrisGbufferRuntime() {}

    public static boolean isActive() { return active; }
    public static boolean isOverrideEnabled() { return OVERRIDE_PSO_ENABLED; }
    public static boolean hasActiveOverride() { return active && OVERRIDE_PSO_ENABLED; }
    public static boolean isOpaqueDepthCaptured() { return opaqueDepthCaptured; }
    public static long lastOpaqueDepthHandle() { return lastOpaqueDepthHandle; }
    public static long activeIrisUboHandle() { return activeIrisUboHandle; }
    public static int activeIrisUboOffset() { return activeIrisUboOffset; }
    public static int activeIrisUboSize() { return activeIrisUboSize; }

    static ShaderPackRendererTypes.Dx12TextureRef depthtex1Ref() {
        ShaderPackDepthConverter dc = depthConverter;
        return dc == null ? null : dc.depthtex1Ref();
    }

    public static void setGbufferTargets(long[] rtvHandles, int[] rtvFormats) {
        if (!OVERRIDE_PSO_ENABLED || rtvHandles == null || rtvHandles.length == 0 || rtvFormats == null || rtvFormats.length == 0) {
            gbufferRtvHandles = null; gbufferRtvFormats = null;
            unionTargets = null; unionRtvHandles = null; unionRtvFormats = null;
            return;
        }
        gbufferRtvHandles = rtvHandles;
        gbufferRtvFormats = rtvFormats;
        int allocated = Math.min(rtvHandles.length, rtvFormats.length);
        int[] union = IrisGbufferTargets.computeUnionTargets(PROGRAM_DRAW_BUFFERS, allocated);
        unionTargets = union;
        unionRtvHandles = IrisGbufferTargets.selectHandles(union, rtvHandles);
        unionRtvFormats = IrisGbufferTargets.selectFormats(union, rtvFormats);
    }

    static int activeUnionZeroSlot() {
        int[] u = unionTargets;
        return u == null ? -1 : IrisGbufferTargets.findSlot(u, 0);
    }

    static int[] getCurrentProgramTargets(String program) {
        return PROGRAM_DRAW_BUFFERS.getOrDefault(program, IrisGbufferTargets.DEFAULT_TARGETS);
    }

    static int maxRequiredTargets() {
        return IrisGbufferTargets.maxRequiredTargets(PROGRAM_DRAW_BUFFERS);
    }

    public static void setActiveIrisUbo(long handle, int offsetBytes, int sizeBytes) {
        activeIrisUboHandle = handle; activeIrisUboOffset = offsetBytes; activeIrisUboSize = sizeBytes;
    }

    public static void setActiveDepthView(long depth1ViewHandle) { activeDepth1ViewHandle = depth1ViewHandle; }
    public static void setActiveShadowView(long shadowViewHandle) { activeShadowViewHandle = shadowViewHandle; }
    public static void setActiveFxSrvHandles(@Nullable long[] srvHandles, int count) {
        int n = srvHandles == null ? 0 : Math.min(Math.max(0, count), activeFxSrvHandles.length);
        if (n > 0) System.arraycopy(srvHandles, 0, activeFxSrvHandles, 0, n);
        for (int i = n; i < activeFxSrvHandles.length; i++) activeFxSrvHandles[i] = 0L;
        activeFxSrvCount = n;
    }

    public static void beginLevelFrame() {
        opaqueDepthCaptured = false;
        if (!RUNTIME_ENABLED) { gbuffersEnabled = false; inLevelRender = false; active = false; return; }
        ShaderPack pack = ShaderPackManager.getInstance().activeIfEnabled();
        if (pack == null || !ShaderPackManager.getInstance().hasActiveIrisGbuffers()) {
            if (!loadedPackId.isEmpty()) invalidate();
            gbuffersEnabled = false; inLevelRender = false; active = false; return;
        }
        if (!pack.id().equals(loadedPackId) || activePack != pack) {
            invalidate();
            loadedPackId = pack.id();
            activePack = pack;
            packGeneration++;
            indexPackGbuffers(pack);
        }
        gbuffersEnabled = !PROGRAM_HLSL.isEmpty();
        inLevelRender = true;
        active = gbuffersEnabled;
        if (active && FB_VIEW[1] == 0L) {
            Dx12CommandEncoderBackend enc = Dx12Device.sharedEncoder();
            if (enc != null && enc.dx12NativeHandle() != 0L) {
                for (int k = 0; k < FB_VIEW.length; k++) ensureFallbackView(enc.dx12NativeHandle(), k);
            }
        }
    }

    public static void endLevelFrame() { inLevelRender = false; active = false; activeShadowViewHandle = 0L; activeFxSrvCount = 0; }

    public static void onBeforeTranslucent() {
        if (!active || opaqueDepthCaptured) return;
        opaqueDepthCaptured = true;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) return;
        RenderTarget rt = mc.gameRenderer.mainRenderTarget();
        if (rt == null || rt.width <= 0 || rt.height <= 0) return;
        GpuTexture depthTex = rt.getDepthTexture();
        if (!(depthTex instanceof Dx12GpuTexture dx12Depth)) return;
        long depthHandle = dx12Depth.handle();
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (depthHandle == 0L || encoder == null) return;
        long ctx = encoder.dx12NativeHandle();
        if (ctx == 0L) return;
        if (depthConverter == null) depthConverter = new ShaderPackDepthConverter();
        depthConverter.captureOpaqueDepth(ctx, depthHandle, rt.width, rt.height);
        lastOpaqueDepthHandle = depthHandle;
    }

    static long[] redirectColorTargets(long[] origColorTextures, long mainColorHandle) {
        if (!active || !OVERRIDE_PSO_ENABLED || origColorTextures == null || origColorTextures.length != 1
            || mainColorHandle == 0L || origColorTextures[0] != mainColorHandle) {
            return origColorTextures;
        }
        long[] mrt = unionRtvHandles;
        return (mrt != null && mrt.length > 0) ? mrt : origColorTextures;
    }

    static long resolveOverridePipeline(Dx12CompiledRenderPipeline vanillaPipe,
                                        long nativeDevice, int[] rtvFormats) {
        if (!active || !OVERRIDE_PSO_ENABLED || vanillaPipe == null || nativeDevice == 0L) {
            lastOverridePsoHandle = 0L;
            return 0L;
        }
        String program = IrisGbufferProgramMap.resolve(vanillaPipe.name(), PROGRAM_HLSL::containsKey, packGeneration);
        if (program == null) { lastOverridePsoHandle = 0L; return 0L; }
        int[] effectiveFormats = (rtvFormats != null && rtvFormats.length > 0) ? rtvFormats : unionRtvFormats;
        String cacheKey = vanillaPipe.name() + "|" + program + "|" + IrisGbufferTargets.formatKey(effectiveFormats);
        Long cached = PSO_CACHE.get(cacheKey);
        if (cached != null) { lastOverridePsoHandle = cached; return cached; }
        long compiled = compileOverridePso(vanillaPipe, program, effectiveFormats);
        PSO_CACHE.putIfAbsent(cacheKey, compiled);
        if (compiled != 0L && !firstOverrideLogged) {
            firstOverrideLogged = true;
            LOGGER.info("[shaderpack] Iris gbuffers union MRT active for '{}': union={} -> {}, first override '{}'",
                loadedPackId, IrisGbufferTargets.formatKey(unionTargets), effectiveFormats == null ? 0 : effectiveFormats.length, program);
        }
        lastOverridePsoHandle = compiled;
        return compiled;
    }

    /** Pushes minimal Iris {@code (b0, t0, t1)} descriptors with 1x1 white fallback views. */
    static boolean pushOverrideDescriptorsIfActive(long ctx, long sampler0View, long sampler2View) {
        if (!active || !OVERRIDE_PSO_ENABLED || ctx == 0L || activeIrisUboHandle == 0L) return false;
        long s0 = sampler0View != 0L ? sampler0View : ensureWhiteView(ctx);
        long s2 = sampler2View != 0L ? sampler2View : ensureWhiteView(ctx);
        int size = activeIrisUboSize > 0 ? activeIrisUboSize : IrisUniformWriter.IRIS_UBO_SLOT;
        return Dx12Native.dx12PushDescriptors(ctx, new int[] {0, 1, 1},
            new long[] {activeIrisUboHandle, 0L, 0L}, new long[] {activeIrisUboOffset, 0L, 0L},
            new long[] {size, 0L, 0L}, new int[] {0, 0, 0}, new long[] {0L, s0, s2});
    }

    /** Pushes Iris override descriptors for the active draw, including optional {@code b1} draw UBO. */
    static boolean pushOverrideDescriptorsIfActive(
            long ctx, @Nullable Dx12CommandEncoderBackend encoder,
            @Nullable Dx12CompiledRenderPipeline pipeline, long activePsoHandle,
            RenderPassBindings bindings, boolean usingIndexBindings,
            @Nullable RenderPassIndexBindings indexBindings) {
        if (!active || !OVERRIDE_PSO_ENABLED || activePsoHandle == 0L
            || activePsoHandle != lastOverridePsoHandle || activeIrisUboHandle == 0L) return false;
        IrisGbufferVsAdapter.OverrideBindings meta = OVERRIDE_BINDINGS.get(activePsoHandle);
        if (meta == null) return false;
        if (usingIndexBindings && indexBindings != null) indexBindings.markClean();
        else bindings.anyDescriptorDirty = false;
        Dx12GpuTextureView v0 = IrisGbufferTargets.resolveTexView("Sampler0", pipeline, bindings, usingIndexBindings, indexBindings);
        Dx12GpuTextureView v2 = IrisGbufferTargets.resolveTexView("Sampler2", pipeline, bindings, usingIndexBindings, indexBindings);
        long s0 = safeViewHandle(v0, ctx);
        long s2 = safeViewHandle(v2, ctx);
        int size = activeIrisUboSize > 0 ? activeIrisUboSize : IrisUniformWriter.IRIS_UBO_SLOT;
        int[] types = meta.descriptorTypes(), tf = new int[types.length], regs = meta.descriptorRegs();
        int cbufSlots = meta.hasDrawUbo() ? 2 : 1;
        long[] bufs = new long[types.length], offs = new long[types.length], lens = new long[types.length], views = new long[types.length], vTex = new long[types.length];
        bufs[0] = activeIrisUboHandle; offs[0] = activeIrisUboOffset; lens[0] = size;
        if (meta.hasDrawUbo()) {
            GpuBufferSlice draw = IrisGbufferTargets.resolveUniformSlice(meta.drawUniformName(), pipeline, bindings, usingIndexBindings, indexBindings);
            boolean okDraw = draw != null && !draw.buffer().isClosed();
            bufs[1] = okDraw ? ((Dx12GpuBuffer) draw.buffer()).handle() : activeIrisUboHandle;
            offs[1] = okDraw ? draw.offset() : activeIrisUboOffset;
            lens[1] = okDraw ? draw.length() : size;
        }
        Set<Integer> s0Regs = meta.sampler0Regs(), s2Regs = meta.sampler2Regs(), nRegs = meta.noiseRegs(), nmRegs = meta.normalRegs(), bRegs = meta.blackRegs(), zRegs = meta.zeroRegs(), d1Regs = meta.depth1Regs(), shRegs = meta.shadowRegs();
        long white = ensureFallbackView(ctx, 0), depth1View = activeDepth1ViewHandle != 0L ? activeDepth1ViewHandle : white, shadowView = activeShadowViewHandle != 0L ? activeShadowViewHandle : white;
        Map<Integer, Integer> fxRegs = OVERRIDE_FX_REGS.get(activePsoHandle);
        int[] uTargets = unionTargets;
        for (int i = cbufSlots; i < types.length; i++) {
            int reg = regs[i];
            Integer fxIdx = fxRegs != null ? fxRegs.get(reg) : null;
            long fxHandle = (fxIdx != null && fxIdx >= 0 && fxIdx < activeFxSrvCount && (uTargets == null || IrisGbufferTargets.findSlot(uTargets, fxIdx) < 0)) ? activeFxSrvHandles[fxIdx] : 0L;
            if (s0Regs.contains(reg)) views[i] = s0;
            else if (s2Regs.contains(reg)) views[i] = s2;
            else if (d1Regs.contains(reg)) views[i] = depth1View;
            else if (shRegs.contains(reg)) views[i] = shadowView;
            else if (fxHandle != 0L) views[i] = fxHandle;
            else if (nRegs.contains(reg)) views[i] = ensureFallbackView(ctx, 1);
            else if (nmRegs.contains(reg)) views[i] = ensureFallbackView(ctx, 2);
            else if (bRegs.contains(reg)) views[i] = ensureFallbackView(ctx, 3);
            else if (zRegs.contains(reg)) views[i] = ensureFallbackView(ctx, 4);
            else views[i] = white;
        }
        boolean isTerrain = pipeline != null && pipeline.name().contains("terrain");
        boolean isSky = pipeline != null && pipeline.name().equals("minecraft:pipeline/sky");
        if (!firstDescLogged || (isTerrain && !firstTerrainDescLogged) || (isSky && !firstSkyDescLogged)) {
            if (!firstDescLogged) firstDescLogged = true;
            if (isTerrain) firstTerrainDescLogged = true;
            if (isSky) firstSkyDescLogged = true;
            long gaux4 = (7 < activeFxSrvCount && (uTargets == null || IrisGbufferTargets.findSlot(uTargets, 7) < 0)) ? activeFxSrvHandles[7] : 0L;
            LOGGER.info("[shaderpack] Iris override descriptors ({}, idx={}): b0=({}@{}+{}), b1=({}@{}+{}), t0={}, t1={}, s0Regs={}, s2Regs={}, fxRegs={}, gaux4={} (nonWhite={}), drawUbo={}",
                pipeline != null ? pipeline.name() : "?", usingIndexBindings, bufs[0], offs[0], lens[0], cbufSlots > 1 ? bufs[1] : 0L, cbufSlots > 1 ? offs[1] : 0L, cbufSlots > 1 ? lens[1] : 0L,
                s0, s2, s0Regs, s2Regs, fxRegs, gaux4, gaux4 != 0L && gaux4 != white, meta.drawUniformName());
        }
        if (encoder != null && encoder.matchesLastDescriptors(activePsoHandle, types.length, types, bufs, offs, lens, tf, views)) return true;
        boolean ok = Dx12Native.dx12PushDescriptors(ctx, types, bufs, offs, lens, tf, views);
        if (ok && encoder != null) encoder.recordLastDescriptors(activePsoHandle, types.length, types, bufs, offs, lens, tf, views, vTex);
        return ok;
    }

    public static void invalidate() {
        active = false; gbuffersEnabled = false; opaqueDepthCaptured = false;
        firstOverrideLogged = false; firstDescLogged = false; firstTerrainDescLogged = false; firstSkyDescLogged = false;
        loadedPackId = ""; activePack = null; gbufferRtvHandles = null; gbufferRtvFormats = null;
        unionTargets = null; unionRtvHandles = null; unionRtvFormats = null;
        lastOpaqueDepthHandle = 0L; activeDepth1ViewHandle = 0L; activeShadowViewHandle = 0L;
        activeIrisUboHandle = 0L; activeIrisUboOffset = 0; activeIrisUboSize = 0; lastOverridePsoHandle = 0L; activeFxSrvCount = 0;
        for (int i = 0; i < activeFxSrvHandles.length; i++) activeFxSrvHandles[i] = 0L;
        PROGRAM_HLSL.clear(); PROGRAM_VS_HLSL.clear(); PROGRAM_DRAW_BUFFERS.clear(); OVERRIDE_BINDINGS.clear(); OVERRIDE_FX_REGS.clear();
        WARNED_PROGRAMS.clear(); IrisGbufferProgramMap.clear();
        for (Long handle : PSO_CACHE.values()) {
            if (handle != null && handle != 0L) Dx12Native.dx12DestroyPipeline(handle);
        }
        PSO_CACHE.clear();
        for (int i = 0; i < FB_VIEW.length; i++) {
            if (FB_VIEW[i] != 0L) { Dx12Native.dx12DestroyResource(FB_VIEW[i]); FB_VIEW[i] = 0L; }
            if (FB_TEX[i] != 0L) { Dx12Native.dx12DestroyResource(FB_TEX[i]); FB_TEX[i] = 0L; }
        }
        if (noiseStagingHandle != 0L) { Dx12Native.dx12DestroyResource(noiseStagingHandle); noiseStagingHandle = 0L; }
        if (depthConverter != null) { depthConverter.clear(); depthConverter = null; }
    }

    private static void indexPackGbuffers(ShaderPack pack) {
        IrisGbufferTargets.indexPackGbuffers(pack, PROGRAM_HLSL, PROGRAM_VS_HLSL, PROGRAM_DRAW_BUFFERS);
    }

    private static long compileOverridePso(Dx12CompiledRenderPipeline vanillaPipe, String program, int[] rtvFormats) {
        if (VARIANT_INPUTS_VH == null) return 0L;
        Dx12CompiledRenderPipeline.VariantInputs inputs =
            (Dx12CompiledRenderPipeline.VariantInputs) VARIANT_INPUTS_VH.get(vanillaPipe);
        String fragHlsl = PROGRAM_HLSL.get(program);
        if (inputs == null || fragHlsl == null || fragHlsl.isEmpty()) return 0L;
        String vertHlsl = PROGRAM_VS_HLSL.getOrDefault(program, inputs.rawVertHlsl);
        try {
            IrisGbufferVsAdapter.AdaptedPipeline adapted = IrisGbufferVsAdapter.buildOverridePipeline(
                inputs, vertHlsl, fragHlsl, rtvFormats,
                PROGRAM_DRAW_BUFFERS.get(program), unionTargets, vanillaPipe.name());
            if (adapted.desc() == null) return 0L;
            long handle = Dx12Native.dx12CreateGraphicsPipeline(adapted.desc());
            if (handle == 0L) warnOnce(program, "native PSO compile returned 0 for " + vanillaPipe.name());
            else { OVERRIDE_BINDINGS.put(handle, adapted.bindings()); Map<Integer, Integer> fxRegs = IrisGbufferTargets.parseFxTexRegs(fragHlsl); if (!fxRegs.isEmpty()) OVERRIDE_FX_REGS.put(handle, fxRegs); }
            return handle;
        } catch (Throwable t) {
            warnOnce(program, t.getMessage());
            return 0L;
        }
    }

    private static long safeViewHandle(@Nullable Dx12GpuTextureView view, long ctx) {
        return (view != null && !view.isClosed() && view.handle() != 0L) ? view.handle() : ensureWhiteView(ctx);
    }

    private static long ensureWhiteView(long ctx) { return ensureFallbackView(ctx, 0); }

    private static long ensureFallbackView(long ctx, int kind) {
        long cached = FB_VIEW[kind];
        if (cached != 0L) return cached;
        synchronized (IrisGbufferRuntime.class) {
            if (FB_VIEW[kind] != 0L) return FB_VIEW[kind];
            long[] created = IrisGbufferVsTransforms.createFallbackTexAndView(ctx, kind);
            if (created == null) return 0L;
            FB_TEX[kind] = created[0]; FB_VIEW[kind] = created[1];
            if (created[2] != 0L) noiseStagingHandle = created[2];
            return created[1];
        }
    }

    private static void warnOnce(String program, String reason) {
        if (WARNED_PROGRAMS.add(program)) {
            LOGGER.warn("[iris-gbuffer] Falling back to vanilla pipeline for '{}': {}", program, reason);
        }
    }
}
