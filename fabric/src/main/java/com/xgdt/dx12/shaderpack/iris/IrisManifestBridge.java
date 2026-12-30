package com.xgdt.dx12.shaderpack.iris;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Builds an in-memory {@link ShaderPackManifest} and translated HLSL source maps for an Iris
 * shader pack (dimension-aware post passes, MRT {@code fx:0..19}, {@code BufferSpec}, blends,
 * pack textures, and active {@code gbuffers_*} VS+FS pairs).
 */
public final class IrisManifestBridge {
    private static final int MAX_FX_INDEX = 19;

    private IrisManifestBridge() {
    }

    public record IrisPackTranslation(
        ShaderPackManifest manifest, Map<String, String> translatedHlsl,
        List<String> skippedGeometryPasses, List<String> skippedShadowPasses, List<String> warnings
    ) {}

    public record FullTranslation(
        String manifestJson, ShaderPackManifest manifest, Map<String, String> translatedHlsl,
        Map<String, String> gbufferHlsl, IrisPackData packData,
        List<String> skippedGeometryPasses, List<String> skippedShadowPasses, List<String> warnings
    ) {}

    public static IrisPackTranslation build(IrisShaderPackDetector.DetectionResult detection,
                                            Map<String, String> options, Function<String, String> fileReader) {
        return build(detection, options, fileReader, true);
    }

    public static IrisPackTranslation build(IrisShaderPackDetector.DetectionResult detection,
                                            Map<String, String> options, Function<String, String> fileReader,
                                            boolean compileWithSpv) {
        if (detection == null || !detection.isIrisPack()) {
            throw new IllegalArgumentException("Detection result is not a valid Iris shader pack");
        }
        List<IrisShaderPackDetector.StageEntry> deferred = new ArrayList<>(), composite = new ArrayList<>();
        IrisShaderPackDetector.StageEntry finalPass = null;
        for (IrisShaderPackDetector.PassEntry p : detection.passes()) {
            IrisShaderPackDetector.StageEntry se = new IrisShaderPackDetector.StageEntry(
                p.name(), p.kind().name().toLowerCase(Locale.ROOT), p.index(), "",
                p.fragmentPath(), p.vertexPath(), null, null);
            switch (p.kind()) {
                case DEFERRED -> deferred.add(se);
                case COMPOSITE -> composite.add(se);
                case FINAL -> finalPass = se;
            }
        }
        List<IrisShaderPackDetector.StageEntry> shadows = new ArrayList<>();
        for (String s : detection.skippedShadowPasses()) {
            shadows.add(new IrisShaderPackDetector.StageEntry(s, "shadow", 0, "", null, null, null, null));
        }
        IrisShaderPackDetector.DimensionStages stages = new IrisShaderPackDetector.DimensionStages(
            0, List.of(), List.of(), shadows, List.of(),
            detection.skippedGeometryPasses(), deferred, composite, finalPass, Map.of());
        FullTranslation full = buildFull(stages, IrisPropertiesParser.parse(""), options, fileReader, compileWithSpv);
        List<String> allWarnings = new ArrayList<>(detection.warnings());
        allWarnings.addAll(full.warnings());
        return new IrisPackTranslation(full.manifest(), full.translatedHlsl(),
            full.skippedGeometryPasses(), full.skippedShadowPasses(), List.copyOf(allWarnings));
    }

    public static FullTranslation buildFull(IrisShaderPackDetector.DimensionStages stages,
                                            IrisPropertiesParser.PropertiesData props,
                                            Map<String, String> options,
                                            Function<String, String> fileReader,
                                            boolean compileWithSpv) {
        List<String> warnings = new ArrayList<>();
        Map<String, String> opts = options != null ? options : Map.of();
        IrisExpressionEvaluator.VarLookup optionLookup = name -> parseOptionNumber(opts.get(name));
        IrisPropertiesParser.PropertiesData p = props != null ? props : IrisPropertiesParser.parse("");
        IrisPackData.CompiledList compiled = IrisPackData.compileDeclarations(p);
        Map<String, String> customTypes = new LinkedHashMap<>();
        for (IrisPackData.CompiledDecl d : compiled.decls()) {
            if (d.isUniform() && d.slotIndex() >= 0) customTypes.put(d.name(), d.type());
        }

        List<IrisShaderPackDetector.StageEntry> activePost = collectActivePostPasses(stages, p, optionLookup);
        IrisDirectiveScanner.ScanResult scanned = scanDirectives(stages, activePost, fileReader);

        Map<String, String> translatedHlsl = new LinkedHashMap<>();
        JsonArray passesJson = new JsonArray();
        Set<Integer> usedFxIndices = new LinkedHashSet<>();

        int fxCursor = 1;
        String prevOutput = "scene_color";
        for (int i = 0; i < activePost.size(); i++) {
            IrisShaderPackDetector.StageEntry entry = activePost.get(i);
            boolean isLast = (i == activePost.size() - 1) || "final".equals(entry.name());
            if (entry.fragmentPath() == null) continue;
            String fshSource = fileReader == null ? null : fileReader.apply(entry.fragmentPath());
            if (fshSource == null) {
                warnings.add("Missing fragment shader for Iris pass '" + entry.name() + "': " + entry.fragmentPath());
                continue;
            }
            String vsHlslPath = null;
            IrisGlslPreprocessor.PreprocessResult vsPre = null;
            String vshSrc = (entry.vertexPath() == null || fileReader == null) ? null : fileReader.apply(entry.vertexPath());
            if (vshSrc != null) {
                vsPre = IrisGlslPreprocessor.preprocess(entry.vertexPath(), vshSrc, IrisGlslPreprocessor.Stage.VERTEX,
                    opts, fileReader, compiled.uniformSlots(), customTypes, true, null, 0);
                warnings.addAll(vsPre.warnings());
                String vsHlsl = translateStage(entry.name() + "_vs", vsPre, IrisGlslPreprocessor.Stage.VERTEX, compileWithSpv, warnings);
                if (vsHlsl != null) { vsHlslPath = "shaders/iris_generated/" + entry.name() + ".vs.hlsl"; translatedHlsl.put(vsHlslPath, vsHlsl); }
                else vsPre = null;
            }
            IrisGlslPreprocessor.PreprocessResult pre = IrisGlslPreprocessor.preprocess(
                entry.fragmentPath(), fshSource, IrisGlslPreprocessor.Stage.FRAGMENT, opts, fileReader,
                compiled.uniformSlots(), customTypes, false,
                vsPre != null ? vsPre.varyingLocations() : null, vsPre != null ? vsPre.nextVaryingLocation() : 0);
            warnings.addAll(pre.warnings());
            String hlslPath = "shaders/iris_generated/" + entry.name() + ".hlsl";
            String hlsl = translateStage(entry.name(), pre, IrisGlslPreprocessor.Stage.FRAGMENT, compileWithSpv, warnings);
            if (hlsl == null) continue;
            if (vsHlslPath != null) hlsl = IrisSpvBridge.alignPsInputToVsOutput(translatedHlsl.get(vsHlslPath), hlsl);
            translatedHlsl.put(hlslPath, hlsl);
            List<String> inputs = resolvePassInputs(pre.samplers(), prevOutput, p);
            List<String> outputs = resolvePassOutputs(pre.drawBuffers(), isLast, fxCursor, usedFxIndices);
            String primaryOutput = outputs.get(0);
            if (!isLast && primaryOutput.startsWith("fx:")) fxCursor = (fxCursor % 4) + 1;
            prevOutput = primaryOutput;
            JsonObject passObj = new JsonObject();
            passObj.addProperty("name", entry.name()); passObj.addProperty("type", "composite");
            if (vsHlslPath != null) passObj.addProperty("vertex", vsHlslPath);
            passObj.addProperty("fragment", hlslPath); passObj.addProperty("output", primaryOutput);
            passObj.add("outputs", toJsonArray(outputs)); passObj.add("inputs", toJsonArray(inputs));
            attachBlend(passObj, p.blendStates().get(entry.name()));
            Boolean flip = p.flips().get(entry.name());
            if (flip != null) passObj.addProperty("flipOutputs", flip);
            passesJson.add(passObj);
        }

        Map<String, String> gbufferHlsl = translateGbuffers(stages, p, optionLookup, opts, fileReader,
            compiled.uniformSlots(), customTypes, compileWithSpv, warnings);
        JsonObject root = new JsonObject();
        root.addProperty("version", ShaderPackManifest.SUPPORTED_VERSION);
        root.add("passes", passesJson);
        root.add("fxBuffers", buildFxBuffersJson(scanned, p, usedFxIndices));
        JsonArray texArr = buildTexturesJson(p);
        if (texArr.size() > 0) root.add("textures", texArr);
        String manifestJson = root.toString();
        ShaderPackManifest manifest = ShaderPackManifest.parse(manifestJson);

        IrisPackData packData = new IrisPackData(p, scanned, stages, gbufferHlsl,
            compiled.decls(), compiled.uniformSlots(), opts);
        List<String> skippedShadow = new ArrayList<>();
        for (IrisShaderPackDetector.StageEntry s : stages.shadowPasses()) skippedShadow.add(s.name());
        return new FullTranslation(manifestJson, manifest, Map.copyOf(translatedHlsl), Map.copyOf(gbufferHlsl),
            packData, stages.gbufferPasses(), List.copyOf(new LinkedHashSet<>(skippedShadow)), List.copyOf(warnings));
    }

    private static List<IrisShaderPackDetector.StageEntry> collectActivePostPasses(
        IrisShaderPackDetector.DimensionStages stages, IrisPropertiesParser.PropertiesData props,
        IrisExpressionEvaluator.VarLookup optionLookup) {
        List<IrisShaderPackDetector.StageEntry> out = new ArrayList<>();
        for (IrisShaderPackDetector.StageEntry s : stages.deferredPasses()) {
            if (!s.isCompute() && props.isProgramEnabled(s.name(), stages.dimensionId(), optionLookup)) out.add(s);
        }
        for (IrisShaderPackDetector.StageEntry s : stages.compositePasses()) {
            if (!s.isCompute() && props.isProgramEnabled(s.name(), stages.dimensionId(), optionLookup)) out.add(s);
        }
        if (stages.finalPass() != null && props.isProgramEnabled("final", stages.dimensionId(), optionLookup)) out.add(stages.finalPass());
        return out;
    }

    private static IrisDirectiveScanner.ScanResult scanDirectives(
        IrisShaderPackDetector.DimensionStages stages, List<IrisShaderPackDetector.StageEntry> activePost,
        Function<String, String> fileReader) {
        if (fileReader == null) return IrisDirectiveScanner.ScanResult.empty();
        IrisDirectiveScanner.ScanResult merged = IrisDirectiveScanner.ScanResult.empty();
        for (IrisShaderPackDetector.StageEntry s : activePost) {
            if (s.fragmentPath() != null) merged = merged.merge(IrisDirectiveScanner.scan(fileReader.apply(s.fragmentPath())));
        }
        for (String path : stages.resolvedStagePaths().values()) {
            if (path.endsWith(".fsh") || path.endsWith(".vsh")) merged = merged.merge(IrisDirectiveScanner.scan(fileReader.apply(path)));
        }
        return merged;
    }

    private static String translateStage(String name, IrisGlslPreprocessor.PreprocessResult pre,
                                         IrisGlslPreprocessor.Stage stage, boolean compileWithSpv, List<String> warnings) {
        if (compileWithSpv && IrisSpvBridge.isAvailable()) {
            try {
                IrisSpvBridge.TranslationResult tr = IrisSpvBridge.translateForFullUbo(name, pre.source(), stage);
                warnings.addAll(tr.warnings());
                return tr.hlsl();
            } catch (IrisSpvBridge.BridgeException e) {
                warnings.add("Failed to translate Iris pass '" + name + "': " + e.getMessage());
                return null;
            }
        }
        if (compileWithSpv) warnings.add("shaderc/spvc unavailable; stored preprocessed GLSL for pass '" + name + "'");
        return IrisUniformLayout.HLSL_CBUFFER
            + "\n// GLSL 450 intermediate (shaderc/spvc skipped or unavailable)\n" + pre.source();
    }

    private static Map<String, String> translateGbuffers(
        IrisShaderPackDetector.DimensionStages stages, IrisPropertiesParser.PropertiesData props,
        IrisExpressionEvaluator.VarLookup optionLookup, Map<String, String> opts,
        Function<String, String> fileReader, Map<String, Integer> customSlots,
        Map<String, String> customTypes, boolean compileWithSpv, List<String> warnings) {
        Map<String, String> out = new LinkedHashMap<>();
        if (fileReader == null || stages.gbufferPasses().isEmpty()) return out;
        for (String name : stages.gbufferPasses()) {
            if (!props.isProgramEnabled(name, stages.dimensionId(), optionLookup)) continue;
            translateGbufferFile(name, ".vsh", "_vs", ".vs.hlsl", IrisGlslPreprocessor.Stage.VERTEX, stages, opts, fileReader, customSlots, customTypes, compileWithSpv, warnings, out);
            translateGbufferFile(name, ".fsh", "_fs", ".fs.hlsl", IrisGlslPreprocessor.Stage.FRAGMENT, stages, opts, fileReader, customSlots, customTypes, compileWithSpv, warnings, out);
        }
        return out;
    }

    private static void translateGbufferFile(String name, String ext, String suffix, String outExt,
                                             IrisGlslPreprocessor.Stage stage, IrisShaderPackDetector.DimensionStages stages,
                                             Map<String, String> opts, Function<String, String> fileReader,
                                             Map<String, Integer> customSlots, Map<String, String> customTypes,
                                             boolean compileWithSpv, List<String> warnings, Map<String, String> out) {
        String path = stages.resolvedStagePaths().get(name + ext);
        String src = path == null ? null : fileReader.apply(path);
        if (src == null) return;
        IrisGlslPreprocessor.PreprocessResult pre = IrisGlslPreprocessor.preprocess(
            path, src, stage, opts, fileReader, customSlots, customTypes);
        String hlsl = translateStage(name + suffix, pre, stage, compileWithSpv, warnings);
        if (hlsl != null) out.put("shaders/iris_generated/" + name + outExt, hlsl);
    }

    private static JsonObject buildFxBuffersJson(IrisDirectiveScanner.ScanResult scanned,
                                                 IrisPropertiesParser.PropertiesData props, Set<Integer> usedIndices) {
        JsonObject fx = new JsonObject();
        Set<Integer> all = new LinkedHashSet<>(usedIndices);
        all.addAll(scanned.colortexFormats().keySet());
        all.addAll(scanned.colortexClear().keySet());
        all.addAll(scanned.colortexClearColors().keySet());
        for (int idx : all) {
            if (idx < 0 || idx > MAX_FX_INDEX) continue;
            JsonObject b = new JsonObject();
            b.addProperty("format", scanned.colortexFormats().getOrDefault(idx, "RGBA16F"));
            IrisPropertiesParser.BufferSize bs = props.bufferSizes().get("colortex" + idx);
            if (bs != null) {
                b.addProperty("scaleX", parseScale(bs.xToken()));
                b.addProperty("scaleY", parseScale(bs.yToken()));
            }
            Boolean clear = scanned.colortexClear().get(idx);
            if (clear != null) b.addProperty("clear", clear);
            float[] cc = scanned.colortexClearColors().get(idx);
            if (cc != null) {
                JsonArray arr = new JsonArray();
                for (float v : cc) arr.add(v);
                b.add("clearColor", arr);
            }
            fx.add("fx:" + idx, b);
        }
        return fx;
    }

    private static JsonArray buildTexturesJson(IrisPropertiesParser.PropertiesData props) {
        JsonArray arr = new JsonArray();
        for (IrisPropertiesParser.CustomTexture t : props.textures()) {
            JsonObject o = new JsonObject();
            o.addProperty("name", t.sampler());
            String tp = t.path().replace('\\', '/').replaceFirst("^(?:\\./|/)+", "");
            o.addProperty("path", tp.startsWith("shaders/") ? tp : "shaders/" + tp);
            o.addProperty("format", 6); o.addProperty("width", 1); o.addProperty("height", 1);
            o.addProperty("depth", 1); o.addProperty("filter", "linear"); o.addProperty("wrap", true);
            arr.add(o);
        }
        return arr;
    }

    private static void attachBlend(JsonObject passObj, IrisPropertiesParser.BlendState bs) {
        if (bs == null) return;
        JsonObject b = new JsonObject();
        b.addProperty("enabled", bs.enabled());
        if (bs.enabled()) {
            b.addProperty("srcColor", mapGlBlendFactor(bs.srcColor()));
            b.addProperty("dstColor", mapGlBlendFactor(bs.dstColor()));
            b.addProperty("srcAlpha", mapGlBlendFactor(bs.srcAlpha()));
            b.addProperty("dstAlpha", mapGlBlendFactor(bs.dstAlpha()));
            b.addProperty("colorOp", "ADD");
            b.addProperty("alphaOp", "ADD");
        }
        passObj.add("blend", b);
    }

    private static String mapGlBlendFactor(String gl) {
        if (gl == null) return "ONE";
        return switch (gl.trim().toUpperCase(Locale.ROOT)) {
            case "ZERO" -> "ZERO"; case "ONE" -> "ONE"; case "SRC_COLOR" -> "SRC_COLOR";
            case "ONE_MINUS_SRC_COLOR" -> "ONE_MINUS_SRC_COLOR"; case "DST_COLOR", "DEST_COLOR" -> "DST_COLOR";
            case "ONE_MINUS_DST_COLOR", "ONE_MINUS_DEST_COLOR" -> "ONE_MINUS_DST_COLOR";
            case "SRC_ALPHA" -> "SRC_ALPHA"; case "ONE_MINUS_SRC_ALPHA" -> "ONE_MINUS_SRC_ALPHA";
            case "DST_ALPHA", "DEST_ALPHA" -> "DST_ALPHA"; case "ONE_MINUS_DST_ALPHA", "ONE_MINUS_DEST_ALPHA" -> "ONE_MINUS_DST_ALPHA";
            case "SRC_ALPHA_SATURATE" -> "SRC_ALPHA_SAT"; default -> "ONE";
        };
    }

    private static List<String> resolvePassInputs(List<String> samplers, String prevOutput,
                                                  IrisPropertiesParser.PropertiesData props) {
        if (samplers == null || samplers.isEmpty()) return List.of(prevOutput);
        boolean hasNoise = props != null && props.textures().stream().anyMatch(t -> "noise".equalsIgnoreCase(t.sampler()));
        Map<String, String> overrides = hasNoise ? Map.of("noisetex", "texture:noise") : Map.of();
        List<String> inputs = new ArrayList<>(samplers.size());
        for (String sampler : samplers) {
            String endpoint = IrisUniformAdapter.resolveSamplerEndpoint(sampler, overrides);
            inputs.add("scene_color".equals(endpoint) && !"scene_color".equals(prevOutput) ? prevOutput : endpoint);
        }
        return inputs;
    }

    private static List<String> resolvePassOutputs(List<Integer> drawBuffers, boolean isLast,
                                                   int fallbackFx, Set<Integer> usedFxIndices) {
        if (isLast) return List.of("scene_color");
        if (drawBuffers == null || drawBuffers.isEmpty()) { usedFxIndices.add(fallbackFx); return List.of("fx:" + fallbackFx); }
        List<String> out = new ArrayList<>();
        for (int idx : drawBuffers) {
            int clamped = Math.max(0, Math.min(idx, MAX_FX_INDEX));
            usedFxIndices.add(clamped);
            String target = "fx:" + clamped;
            if (!out.contains(target) && out.size() < 8) out.add(target);
        }
        if (out.isEmpty()) { usedFxIndices.add(fallbackFx); return List.of("fx:" + fallbackFx); }
        return out;
    }

    private static JsonArray toJsonArray(List<String> list) {
        JsonArray arr = new JsonArray(); list.forEach(arr::add); return arr;
    }
    private static float parseScale(String token) {
        try { float v = Float.parseFloat(token.trim()); return v > 0.0f && v <= 4.0f ? v : 1.0f; }
        catch (NumberFormatException e) { return 1.0f; }
    }
    private static float parseOptionNumber(String val) {
        if (val == null || val.isBlank()) return 0.0f;
        String t = val.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(t)) return 1.0f;
        if ("false".equals(t)) return 0.0f;
        try { return Float.parseFloat(t); } catch (NumberFormatException e) { return 0.0f; }
    }
}
