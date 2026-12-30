package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scene views, intermediate targets, history buffer, and custom pack textures for
 * {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererResources {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");

    /** 主目标 / 深度纹理句柄 -> SRV 视图。 */
    private final Map<Long, Dx12GpuTextureView> sceneViews = new HashMap<>();
    private final List<ShaderPackRendererTypes.Intermediate> intermediates = new ArrayList<>();
    private final List<ShaderPackRendererTypes.Intermediate> intermediateAlts = new ArrayList<>();
    private final Map<String, ShaderPackRendererTypes.PackTexture> fallbacks = new HashMap<>();
    private final ShaderPackDepthConverter depthConverter = new ShaderPackDepthConverter();
    private Map<Integer, ShaderPackManifest.BufferSpec> bufferSpecs = Map.of();
    private final Map<String, ShaderPackRendererTypes.PackTexture> packTextures = new HashMap<>();
    private final Set<String> warnedMissingTextures = new HashSet<>();
    private ShaderPackRendererTypes.Intermediate history;
    private long seededNormalHandle, liveShadowView;
    private ShaderPackRendererTypes.Dx12TextureRef liveShadowRef;

    void setLiveShadowView(long viewHandle) {
        if (viewHandle == this.liveShadowView) return;
        this.liveShadowView = viewHandle;
        this.liveShadowRef = viewHandle != 0L ? IrisShadowRunner.wrapShadowRef(viewHandle) : null;
    }

    void setBufferSpecs(Map<Integer, ShaderPackManifest.BufferSpec> specs) {
        this.bufferSpecs = specs == null ? Map.of() : specs;
    }

    void ensureFallbacks(Dx12CommandEncoderBackend encoder, List<ShaderPackManifest.Pass> passes) {
        ShaderPackRendererTypes.ensureFallbacks(encoder, this.fallbacks, passes);
    }

    void ensureDepthConverted(long ctx, ShaderPack pack, Dx12GpuTexture sceneDepth,
                              Dx12GpuTextureView sceneDepthView, int width, int height,
                              boolean needDepth1, Minecraft minecraft, long uniformHandle,
                              int passIndex, long frameIndex, float deltaSeconds,
                              ShaderPackRendererPipelines pipelines,
                              ShaderPackRendererUniforms uniforms) {
        this.depthConverter.convert(ctx, pack, sceneDepth, sceneDepthView, width, height,
            needDepth1, minecraft, uniformHandle, passIndex, frameIndex, deltaSeconds,
            pipelines, uniforms);
    }

    void captureOpaqueDepth(long ctx, long depthTexHandle, int width, int height) {
        this.depthConverter.captureOpaqueDepth(ctx, depthTexHandle, width, height);
    }

    /** 分配上一帧画面副本（RGBA16F），首次分配时清成黑色避免读到未初始化内存。 */
    void ensureHistory(long ctx, int width, int height) {
        ShaderPackRendererTypes.Intermediate current = this.history;
        if (current != null && current.width() == width && current.height() == height) return;
        if (current != null) current.close();
        Dx12GpuTexture texture = new Dx12GpuTexture(
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
            "shaderpack history", GpuFormat.RGBA16_FLOAT, width, height, 1, 1);
        Dx12GpuTextureView view = new Dx12GpuTextureView(texture, 0, 1);
        this.history = new ShaderPackRendererTypes.Intermediate(texture, view, width, height);
        Dx12Native.dx12ClearColorTexture(ctx, texture.handle(), 0.0f, 0.0f, 0.0f, 1.0f);
    }

    private ShaderPackRendererTypes.Dx12TextureRef historyRef() {
        ShaderPackRendererTypes.Intermediate current = this.history;
        return new ShaderPackRendererTypes.Dx12TextureRef(current.texture(), current.view(),
            current.texture().getFormat().ordinal());
    }

    void captureHistory(long ctx, ShaderPack pack, Dx12GpuTexture color, Dx12GpuTextureView colorView,
                        int sceneFormat, int width, int height, Minecraft minecraft,
                        long uniformHandle, int passIndex, long frameIndex, float deltaSeconds,
                        ShaderPackRendererPipelines pipelines, ShaderPackRendererUniforms uniforms) {
        copyTexture(ctx, pack, this.history, color, colorView, sceneFormat, width, height, minecraft,
            uniformHandle, ShaderPackRendererShaders.UNIFORM_DATA_BYTES, passIndex, frameIndex,
            deltaSeconds, pipelines, uniforms);
    }

    static int detectPrimaryColorFx(List<ShaderPackManifest.Pass> passes) {
        for (ShaderPackManifest.Pass p : passes) {
            if (p.isCompute() || p.isRaytrace()) continue;
            List<String> in = p.inputs();
            return (in.contains("fx:1") && !in.contains("fx:0")) ? 1 : 0;
        }
        return 0;
    }

    void seedIrisColor0(long ctx, ShaderPack pack, Dx12GpuTexture color, Dx12GpuTextureView colorView,
                        int sceneFormat, int width, int height, Minecraft minecraft,
                        long uniformHandle, int uniformBytes, int passIndex, long frameIndex,
                        float deltaSeconds, int primaryColorFx, ShaderPackRendererPipelines pipelines,
                        ShaderPackRendererUniforms uniforms) {
        int dstFx = (primaryColorFx >= 0 && primaryColorFx < this.intermediates.size()) ? primaryColorFx : 0;
        copyTexture(ctx, pack, this.intermediate(dstFx, width, height), color, colorView, sceneFormat,
            width, height, minecraft, uniformHandle, uniformBytes, passIndex, frameIndex,
            deltaSeconds, pipelines, uniforms);
        if (dstFx != 1 && this.intermediates.size() > 1 && this.intermediates.get(1) != null) {
            ShaderPackRendererTypes.Intermediate fx1 = this.intermediates.get(1);
            ShaderPackManifest.BufferSpec spec1 = this.bufferSpecs.get(1);
            if ((spec1 == null || spec1.clear()) || fx1.texture().handle() != this.seededNormalHandle) {
                // Safe neutral view-space normal + full skylight avoids normalize(0) NaNs when gbuffers didn't run.
                Dx12Native.dx12ClearColorTexture(ctx, fx1.texture().handle(), 0.5f, 0.5f, 1.0f, 1.0f);
                this.seededNormalHandle = fx1.texture().handle();
            }
        }
    }

    private static void copyTexture(long ctx, ShaderPack pack, ShaderPackRendererTypes.Intermediate dst,
                                    Dx12GpuTexture src, Dx12GpuTextureView srcView, int srcFormat,
                                    int width, int height, Minecraft minecraft, long uniformHandle,
                                    int uniformBytes, int passIndex, long frameIndex, float deltaSeconds,
                                    ShaderPackRendererPipelines pipelines,
                                    ShaderPackRendererUniforms uniforms) {
        long pipeline = pipelines.copyPipeline(dst.format().ordinal());
        if (pipeline == 0L) return;
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{dst.texture().handle()},
            new int[]{0}, new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, dst.width(), dst.height());
        try {
            Dx12Native.dx12SetPipeline(ctx, pipeline, false);
            ShaderPackRendererPipelines.pushDescriptors(ctx,
                List.of(new ShaderPackRendererTypes.Dx12TextureRef(src, srcView, srcFormat)),
                uniformHandle, 0, uniformBytes);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally { Dx12Native.dx12EndRenderPass(ctx); }
    }

    ShaderPackRendererTypes.Dx12TextureRef resolveInput(String name, Dx12GpuTexture color,
                                                        Dx12GpuTextureView colorView,
                                                        Dx12GpuTexture depth,
                                                        Dx12GpuTextureView depthView) {
        if ("scene_color".equals(name))
            return new ShaderPackRendererTypes.Dx12TextureRef(color, colorView, color.getFormat().ordinal());
        if ("scene_depth".equals(name))
            return new ShaderPackRendererTypes.Dx12TextureRef(depth, depthView, depth.getFormat().ordinal());
        if ("history_color".equals(name)) return historyRef();
        if ("depthtex0".equals(name)) {
            ShaderPackRendererTypes.Dx12TextureRef ref = this.depthConverter.depthtex0Ref();
            return ref != null ? ref : new ShaderPackRendererTypes.Dx12TextureRef(depth, depthView, depth.getFormat().ordinal(), 10);
        }
        if ("depthtex1".equals(name)) {
            ShaderPackRendererTypes.Dx12TextureRef ref = IrisGbufferRuntime.depthtex1Ref();
            if (ref == null) ref = this.depthConverter.depthtex1Ref();
            return ref != null ? ref : new ShaderPackRendererTypes.Dx12TextureRef(depth, depthView, depth.getFormat().ordinal(), 10);
        }
        if (("shadowtex0".equals(name) || "shadowtex1".equals(name)) && this.liveShadowRef != null) return this.liveShadowRef;
        ShaderPackRendererTypes.PackTexture fb = this.fallbacks.get(name);
        if (fb != null)
            return new ShaderPackRendererTypes.Dx12TextureRef(fb.texture(), fb.view(), fb.texture().getFormat().ordinal(), fb.bindingType());
        if (name.startsWith("texture:")) {
            String textureName = name.substring("texture:".length()).trim();
            ShaderPackRendererTypes.PackTexture texture = this.packTextures.get(textureName);
            if (texture == null) texture = this.fallbacks.get(missingFallbackKey(textureName));
            if (texture == null) throw new IllegalArgumentException("未上传的自定义纹理: " + name);
            return new ShaderPackRendererTypes.Dx12TextureRef(texture.texture(), texture.view(), texture.texture().getFormat().ordinal(), texture.bindingType());
        }
        if (name.startsWith("fx:")) {
            try { return intermediateRef(Integer.parseInt(name.substring(3).trim()), color.getWidth(0), color.getHeight(0)); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("无效的输入目标: " + name); }
        }
        throw new IllegalArgumentException("未知的输入目标: " + name
            + "（可用：scene_color / scene_depth / history_color / fx:N / texture:NAME）");
    }

    /** 上传本帧被 pass 引用的自定义纹理（{@code texture:NAME}），已上传过的直接复用。 */
    void uploadPackTextures(Dx12CommandEncoderBackend encoder, ShaderPack pack,
                            ShaderPackManifest manifest, List<ShaderPackManifest.Pass> passes) {
        Set<String> referenced = new LinkedHashSet<>();
        for (ShaderPackManifest.Pass pass : passes) {
            for (String input : pass.inputs()) {
                if (input.startsWith("texture:")) referenced.add(input.substring("texture:".length()).trim());
            }
        }
        for (String name : referenced) {
            if (this.packTextures.containsKey(name)) continue;
            ShaderPackManifest.TextureDecl decl = manifest.texture(name);
            if (decl == null) {
                if (!pack.isIris()) throw new IllegalArgumentException("pass 引用了未声明的纹理: texture:" + name);
                if (!"tex".equalsIgnoreCase(name) && !"textureAtlas".equalsIgnoreCase(name)
                    && this.warnedMissingTextures.add(name)) {
                    LOGGER.warn("[shaderpack] Undeclared Iris texture 'texture:{}' — using fallback", name);
                }
                ensureFallbackForMissing(encoder, name);
                continue;
            }
            this.packTextures.put(name, ShaderPackRendererTypes.createPackTexture(encoder, pack, decl, LOGGER));
        }
    }

    private static String missingFallbackKey(String name) {
        if (name.equalsIgnoreCase("noisetex") || name.equalsIgnoreCase("noise")) return "noisetex";
        if (name.equalsIgnoreCase("tex") || name.equalsIgnoreCase("textureAtlas")) return "__iris_white__";
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("shadow")) return "shadowtex0";
        if (lower.contains("depth")) return "__iris_depth__";
        if (name.equalsIgnoreCase("normals")) return "normals";
        return "__iris_black__";
    }

    private void ensureFallbackForMissing(Dx12CommandEncoderBackend encoder, String name) {
        String key = missingFallbackKey(name);
        if (this.fallbacks.containsKey(key)) return;
        this.fallbacks.put(key, switch (key) {
            case "noisetex" -> ShaderPackRendererTypes.createNoiseFallback(encoder);
            case "shadowtex0" -> ShaderPackRendererTypes.createSolidFallback(encoder, "shaderpack shadowtex0", 255, 255, 255, 255, 8);
            case "__iris_depth__" -> ShaderPackRendererTypes.createSolidFallback(encoder, "shaderpack iris depth", 255, 255, 255, 255, 10);
            case "normals" -> ShaderPackRendererTypes.createSolidFallback(encoder, "shaderpack normals", 128, 128, 255, 255, 3);
            case "__iris_white__" -> ShaderPackRendererTypes.createSolidFallback(encoder, "shaderpack iris white", 255, 255, 255, 255, 3);
            default -> ShaderPackRendererTypes.createSolidFallback(encoder, "shaderpack iris black", 0, 0, 0, 255, 3);
        });
    }

    ShaderPackRendererTypes.Dx12TextureRef intermediateRef(int index, int width, int height) {
        ShaderPackRendererTypes.Intermediate intermediate = this.intermediate(index, width, height);
        return new ShaderPackRendererTypes.Dx12TextureRef(intermediate.texture(), intermediate.view(),
            intermediate.texture().getFormat().ordinal());
    }

    ShaderPackRendererTypes.Dx12TextureRef intermediateAltRef(int index, int width, int height) {
        ShaderPackRendererTypes.Intermediate alt = this.ensureIntermediateAlt(index, width, height);
        return new ShaderPackRendererTypes.Dx12TextureRef(alt.texture(), alt.view(),
            alt.texture().getFormat().ordinal());
    }

    void swapIntermediate(int index) {
        if (index < 0 || index >= this.intermediates.size() || index >= this.intermediateAlts.size()) return;
        ShaderPackRendererTypes.Intermediate main = this.intermediates.get(index);
        ShaderPackRendererTypes.Intermediate alt = this.intermediateAlts.get(index);
        if (main != null && alt != null) {
            this.intermediates.set(index, alt);
            this.intermediateAlts.set(index, main);
        }
    }

    ShaderPackManifest.BufferSpec clearSpec(int index) {
        ShaderPackManifest.BufferSpec spec = this.bufferSpecs.get(index);
        return (spec != null && spec.clear()) ? spec : null;
    }

    void clearConfiguredIntermediates(long ctx, int count, int width, int height) {
        clearConfiguredIntermediates(ctx, count, width, height, 0);
    }

    void clearConfiguredIntermediates(long ctx, int count, int width, int height, int skipMask) {
        for (int i = 0; i < count; i++) {
            if ((skipMask & (1 << i)) != 0) continue;
            ShaderPackManifest.BufferSpec spec = clearSpec(i);
            if (spec == null) continue;
            ShaderPackRendererTypes.Intermediate target = intermediate(i, width, height);
            float[] c = spec.clearColor();
            Dx12Native.dx12ClearColorTexture(ctx, target.texture().handle(), c[0], c[1], c[2], c[3]);
        }
    }

    ShaderPackRendererTypes.Intermediate intermediate(int index, int width, int height) {
        return ensureSlot(this.intermediates, index, width, height, "shaderpack fx:" + index);
    }

    ShaderPackRendererTypes.Intermediate ensureIntermediateAlt(int index, int width, int height) {
        return ensureSlot(this.intermediateAlts, index, width, height, "shaderpack fx:" + index + "_alt");
    }

    private ShaderPackRendererTypes.Intermediate ensureSlot(
        List<ShaderPackRendererTypes.Intermediate> pool, int index, int baseWidth, int baseHeight, String label) {
        while (pool.size() <= index) pool.add(null);
        ShaderPackManifest.BufferSpec spec = this.bufferSpecs.getOrDefault(index, ShaderPackManifest.BufferSpec.DEFAULT);
        boolean fixed = spec.fixedWidth() > 0 && spec.fixedHeight() > 0;
        int w = fixed ? spec.fixedWidth() : Math.max(1, Math.round(baseWidth * spec.scaleX()));
        int h = fixed ? spec.fixedHeight() : Math.max(1, Math.round(baseHeight * spec.scaleY()));
        GpuFormat fmt = ShaderPackRendererTypes.resolveBufferFormat(spec.format());
        ShaderPackRendererTypes.Intermediate current = pool.get(index);
        if (current != null && current.width() == w && current.height() == h && current.format() == fmt) return current;
        if (current != null) current.close();
        Dx12GpuTexture texture = new Dx12GpuTexture(
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT | ShaderPackRendererShaders.USAGE_UNORDERED_ACCESS,
            label, fmt, w, h, 1, 1);
        ShaderPackRendererTypes.Intermediate created = new ShaderPackRendererTypes.Intermediate(texture, new Dx12GpuTextureView(texture, 0, 1), w, h);
        pool.set(index, created);
        return created;
    }

    Dx12GpuTextureView view(Dx12GpuTexture texture) {
        long handle = texture.handle();
        Dx12GpuTextureView existing = this.sceneViews.get(handle);
        if (existing != null && !existing.isClosed()) return existing;
        if (existing != null) this.sceneViews.remove(handle);
        Dx12GpuTextureView created = new Dx12GpuTextureView(texture, 0, texture.getMipLevels());
        this.sceneViews.put(handle, created);
        return created;
    }

    /** 关闭除给定句柄之外的全部缓存视图（RenderTarget 重建后旧句柄已失效）。 */
    void retainViews(long keepA, long keepB) {
        var iterator = this.sceneViews.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, Dx12GpuTextureView> entry = iterator.next();
            if (entry.getKey() != keepA && entry.getKey() != keepB) {
                entry.getValue().close();
                iterator.remove();
            }
        }
    }

    void clear() {
        for (Dx12GpuTextureView v : this.sceneViews.values()) v.close();
        this.sceneViews.clear();
        for (ShaderPackRendererTypes.Intermediate i : this.intermediates) if (i != null) i.close();
        this.intermediates.clear();
        for (ShaderPackRendererTypes.Intermediate a : this.intermediateAlts) if (a != null) a.close();
        this.intermediateAlts.clear();
        for (ShaderPackRendererTypes.PackTexture fb : this.fallbacks.values()) fb.close();
        this.fallbacks.clear();
        this.depthConverter.clear(); this.seededNormalHandle = 0L;
        this.liveShadowView = 0L; this.liveShadowRef = null;
        this.bufferSpecs = Map.of();
        if (this.history != null) { this.history.close(); this.history = null; }
        for (ShaderPackRendererTypes.PackTexture t : this.packTextures.values()) t.close();
        this.packTextures.clear(); this.warnedMissingTextures.clear();
    }
}
