package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.io.IOException;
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

    private static volatile boolean active, inLevelRender, gbuffersEnabled, opaqueDepthCaptured, firstOverrideLogged, firstDescLogged;
    private static volatile int packGeneration;
    private static volatile String loadedPackId = "";
    private static volatile ShaderPack activePack;
    private static volatile long[] gbufferRtvHandles;
    private static volatile int[] gbufferRtvFormats;
    private static volatile long lastOpaqueDepthHandle;
    private static volatile long activeIrisUboHandle, lastOverridePsoHandle;
    private static volatile int activeIrisUboOffset, activeIrisUboSize;
    private static volatile long whiteTexHandle, whiteViewHandle;
    private static ShaderPackDepthConverter depthConverter;
    private static final Map<String, String> PROGRAM_HLSL = new ConcurrentHashMap<>();
    private static final Map<String, String> PROGRAM_VS_HLSL = new ConcurrentHashMap<>();
    private static final Map<String, Long> PSO_CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, IrisGbufferVsAdapter.OverrideBindings> OVERRIDE_BINDINGS = new ConcurrentHashMap<>();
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
        gbufferRtvHandles = (rtvHandles == null || rtvHandles.length == 0) ? null : rtvHandles;
        gbufferRtvFormats = (rtvHandles == null || rtvHandles.length == 0) ? null : rtvFormats;
    }

    /** Registers the current frame's {@code IrisUniforms} CBV handle, byte offset, and byte size. */
    public static void setActiveIrisUbo(long handle, int offsetBytes, int sizeBytes) {
        activeIrisUboHandle = handle;
        activeIrisUboOffset = offsetBytes;
        activeIrisUboSize = sizeBytes;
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
    }

    public static void endLevelFrame() { inLevelRender = false; active = false; }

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
        if (!active || origColorTextures == null || origColorTextures.length != 1
            || mainColorHandle == 0L || origColorTextures[0] != mainColorHandle) {
            return origColorTextures;
        }
        long[] mrt = gbufferRtvHandles;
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
        int[] effectiveFormats = rtvFormats != null && rtvFormats.length > 0 ? rtvFormats : gbufferRtvFormats;
        String cacheKey = vanillaPipe.name() + "|" + program + "|" + formatKey(effectiveFormats);
        Long cached = PSO_CACHE.get(cacheKey);
        if (cached != null) { lastOverridePsoHandle = cached; return cached; }
        long compiled = compileOverridePso(vanillaPipe, program, effectiveFormats);
        PSO_CACHE.putIfAbsent(cacheKey, compiled);
        if (compiled != 0L && !firstOverrideLogged) {
            firstOverrideLogged = true;
            LOGGER.info("[shaderpack] Iris gbuffers MRT active for '{}': {} target(s), first override '{}'",
                loadedPackId, effectiveFormats == null ? 0 : effectiveFormats.length, program);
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
        Dx12GpuTextureView v0 = resolveTexView("Sampler0", pipeline, bindings, usingIndexBindings, indexBindings);
        Dx12GpuTextureView v2 = resolveTexView("Sampler2", pipeline, bindings, usingIndexBindings, indexBindings);
        long s0 = safeViewHandle(v0, ctx);
        long s2 = safeViewHandle(v2, ctx);
        int size = activeIrisUboSize > 0 ? activeIrisUboSize : IrisUniformWriter.IRIS_UBO_SLOT;
        int[] types = meta.descriptorTypes(), tf = new int[types.length];
        int cbufSlots = meta.hasDrawUbo() ? 2 : 1;
        long white = 0L;
        long[] bufs = new long[types.length], offs = new long[types.length];
        long[] lens = new long[types.length], views = new long[types.length], vTex = new long[types.length];
        bufs[0] = activeIrisUboHandle; offs[0] = activeIrisUboOffset; lens[0] = size;
        if (meta.hasDrawUbo()) {
            GpuBufferSlice draw = resolveUniformSlice(meta.drawUniformName(), pipeline, bindings, usingIndexBindings, indexBindings);
            boolean okDraw = draw != null && !draw.buffer().isClosed();
            bufs[1] = okDraw ? ((Dx12GpuBuffer) draw.buffer()).handle() : activeIrisUboHandle;
            offs[1] = okDraw ? draw.offset() : activeIrisUboOffset;
            lens[1] = okDraw ? draw.length() : size;
        }
        for (int i = cbufSlots; i < types.length; i++) {
            int tSlot = i - cbufSlots;
            if (tSlot == 0) views[i] = s0;
            else if (tSlot == 1) views[i] = s2;
            else {
                if (white == 0L) white = ensureWhiteView(ctx);
                views[i] = white;
            }
        }
        if (!firstDescLogged) {
            firstDescLogged = true;
            LOGGER.info("[shaderpack] First Iris override descriptors (idx={}): b0=({}@{}+{}), b1=({}@{}+{}), t0={}, t1={}, drawUbo={}",
                usingIndexBindings, bufs[0], offs[0], lens[0], cbufSlots > 1 ? bufs[1] : 0L,
                cbufSlots > 1 ? offs[1] : 0L, cbufSlots > 1 ? lens[1] : 0L, s0, s2, meta.drawUniformName());
        }
        if (encoder != null && encoder.matchesLastDescriptors(activePsoHandle, types.length, types, bufs, offs, lens, tf, views)) return true;
        boolean ok = Dx12Native.dx12PushDescriptors(ctx, types, bufs, offs, lens, tf, views);
        if (ok && encoder != null) encoder.recordLastDescriptors(activePsoHandle, types.length, types, bufs, offs, lens, tf, views, vTex);
        return ok;
    }

    private static @Nullable GpuBufferSlice resolveUniformSlice(@Nullable String name, @Nullable Dx12CompiledRenderPipeline pipeline,
            RenderPassBindings bindings, boolean usingIndex, @Nullable RenderPassIndexBindings indexBindings) {
        if (name == null) return null;
        GpuBufferSlice s = (usingIndex && indexBindings != null) ? indexBindings.getUniformByName(pipeline, name) : null;
        return s != null ? s : bindings.getUniform(name);
    }

    private static @Nullable Dx12GpuTextureView resolveTexView(String name, @Nullable Dx12CompiledRenderPipeline pipeline,
            RenderPassBindings bindings, boolean usingIndex, @Nullable RenderPassIndexBindings indexBindings) {
        Dx12GpuTextureView v = (usingIndex && indexBindings != null) ? indexBindings.getTextureViewByName(pipeline, name) : null;
        return v != null ? v : bindings.getTextureView(name);
    }

    public static void invalidate() {
        active = false; gbuffersEnabled = false; opaqueDepthCaptured = false; firstOverrideLogged = false; firstDescLogged = false;
        loadedPackId = ""; activePack = null; gbufferRtvHandles = null; gbufferRtvFormats = null;
        lastOpaqueDepthHandle = 0L; activeIrisUboHandle = 0L; activeIrisUboOffset = 0; activeIrisUboSize = 0;
        lastOverridePsoHandle = 0L;
        PROGRAM_HLSL.clear(); PROGRAM_VS_HLSL.clear(); OVERRIDE_BINDINGS.clear();
        WARNED_PROGRAMS.clear(); IrisGbufferProgramMap.clear();
        for (Long handle : PSO_CACHE.values()) {
            if (handle != null && handle != 0L) Dx12Native.dx12DestroyPipeline(handle);
        }
        PSO_CACHE.clear();
        if (whiteViewHandle != 0L) { Dx12Native.dx12DestroyResource(whiteViewHandle); whiteViewHandle = 0L; }
        if (whiteTexHandle != 0L) { Dx12Native.dx12DestroyResource(whiteTexHandle); whiteTexHandle = 0L; }
        if (depthConverter != null) { depthConverter.clear(); depthConverter = null; }
    }

    private static void indexPackGbuffers(ShaderPack pack) {
        for (String program : IrisGbufferProgramMap.CORE_PROGRAMS) {
            loadVirtualHlsl(pack, program, "shaders/iris_generated/" + program + ".fs.hlsl", PROGRAM_HLSL);
            loadVirtualHlsl(pack, program, "shaders/iris_generated/" + program + ".vs.hlsl", PROGRAM_VS_HLSL);
        }
        for (ShaderPackManifest.Pass pass : pack.manifest().passes()) {
            if (pass.enabled() && pass.name() != null && pass.name().startsWith("gbuffers_")) {
                loadVirtualHlsl(pack, pass.name(), pass.fragment(), PROGRAM_HLSL);
                loadVirtualHlsl(pack, pass.name(), pass.vertex(), PROGRAM_VS_HLSL);
            }
        }
    }

    private static void loadVirtualHlsl(ShaderPack pack, String program, String path, Map<String, String> target) {
        if (path == null) return;
        if (pack.irisData() != null) {
            String irisHlsl = pack.irisData().gbufferHlsl().get(path);
            if (irisHlsl != null && !irisHlsl.isEmpty()) {
                target.putIfAbsent(program, irisHlsl);
                return;
            }
        }
        if (!pack.isVirtual(path)) return;
        try {
            String hlsl = pack.readText(path);
            if (hlsl != null && !hlsl.isEmpty()) target.putIfAbsent(program, hlsl);
        } catch (IOException ignored) {
            // Skip unreadable virtual shader entry.
        }
    }

    private static long compileOverridePso(Dx12CompiledRenderPipeline vanillaPipe, String program, int[] rtvFormats) {
        if (VARIANT_INPUTS_VH == null) return 0L;
        Dx12CompiledRenderPipeline.VariantInputs inputs =
            (Dx12CompiledRenderPipeline.VariantInputs) VARIANT_INPUTS_VH.get(vanillaPipe);
        String fragHlsl = PROGRAM_HLSL.get(program);
        if (inputs == null || fragHlsl == null || fragHlsl.isEmpty()) return 0L;
        String vertHlsl = PROGRAM_VS_HLSL.getOrDefault(program, inputs.rawVertHlsl);
        try {
            IrisGbufferVsAdapter.AdaptedPipeline adapted =
                IrisGbufferVsAdapter.buildOverridePipeline(inputs, vertHlsl, fragHlsl, rtvFormats);
            if (adapted.desc() == null) return 0L;
            long handle = Dx12Native.dx12CreateGraphicsPipeline(adapted.desc());
            if (handle == 0L) warnOnce(program, "native PSO compile returned 0 for " + vanillaPipe.name());
            else OVERRIDE_BINDINGS.put(handle, adapted.bindings());
            return handle;
        } catch (Throwable t) {
            warnOnce(program, t.getMessage());
            return 0L;
        }
    }

    private static long safeViewHandle(@Nullable Dx12GpuTextureView view, long ctx) {
        return (view != null && !view.isClosed() && view.handle() != 0L) ? view.handle() : ensureWhiteView(ctx);
    }

    private static long ensureWhiteView(long ctx) {
        long cached = whiteViewHandle;
        if (cached != 0L) return cached;
        synchronized (IrisGbufferRuntime.class) {
            if (whiteViewHandle != 0L) return whiteViewHandle;
            long tex = Dx12Native.dx12CreateTexture(GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RGBA8_UNORM.ordinal(), 1, 1, 1, 1);
            if (tex == 0L) return 0L;
            Dx12Native.dx12ClearColorTexture(ctx, tex, 1.0f, 1.0f, 1.0f, 1.0f);
            long view = Dx12Native.dx12CreateTextureView(tex, 0, 1);
            if (view == 0L) { Dx12Native.dx12DestroyResource(tex); return 0L; }
            whiteTexHandle = tex;
            whiteViewHandle = view;
            return view;
        }
    }

    private static String formatKey(int[] formats) {
        if (formats == null || formats.length == 0) return "";
        StringBuilder sb = new StringBuilder(formats.length * 4);
        for (int i = 0; i < formats.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(formats[i]);
        }
        return sb.toString();
    }

    private static void warnOnce(String program, String reason) {
        if (WARNED_PROGRAMS.add(program)) {
            LOGGER.warn("[iris-gbuffer] Falling back to vanilla pipeline for '{}': {}", program, reason);
        }
    }
}
