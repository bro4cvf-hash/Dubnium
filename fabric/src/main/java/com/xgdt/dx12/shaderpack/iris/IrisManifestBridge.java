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
                                            IrisPropertiesParser.PropertiesData props, Map<String, String> options,
                                            Function<String, String> fileReader, boolean compileWithSpv) {
        return buildFull(stages, props, options, fileReader, compileWithSpv, options);
    }

    public static FullTranslation buildFull(IrisShaderPackDetector.DimensionStages stages,
                                            IrisPropertiesParser.PropertiesData props, Map<String, String> options,
                                            Function<String, String> fileReader, boolean compileWithSpv,
                                            Map<String, String> programMacros) {
        List<String> warnings = new ArrayList<>();
        Map<String, String> opts = options != null ? options : Map.of();
        Map<String, String> macros = programMacros != null ? programMacros : opts;
        IrisExpressionEvaluator.VarLookup optionLookup = name -> parseOptionNumber(macros.get(name));
        IrisPropertiesParser.PropertiesData p = props != null ? props : IrisPropertiesParser.parse("");
        IrisPackData.CompiledList compiled = IrisPackData.compileDeclarations(p);
        Map<String, String> customTypes = new LinkedHashMap<>();
        for (IrisPackData.CompiledDecl d : compiled.decls())
            if (d.isUniform() && d.slotIndex() >= 0) customTypes.put(d.name(), d.type());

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
            if (fshSource == null) { warnings.add("Missing fragment shader for Iris pass '" + entry.name() + "': " + entry.fragmentPath()); continue; }
            String vsHlslPath = null, vsHlsl = null;
            IrisGlslPreprocessor.PreprocessResult vsPre = null;
            Map<String, Integer> sharedSamplers = new LinkedHashMap<>(); int[] sharedNext = {0};
            String vshSrc = (entry.vertexPath() == null || fileReader == null) ? null : fileReader.apply(entry.vertexPath());
            if (vshSrc != null) {
                vsPre = IrisGlslPreprocessor.preprocess(entry.vertexPath(), vshSrc, IrisGlslPreprocessor.Stage.VERTEX,
                    opts, fileReader, compiled.uniformSlots(), customTypes, true, null, 0, sharedSamplers, sharedNext);
                warnings.addAll(vsPre.warnings());
                vsHlsl = translateStage(entry.name() + "_vs", vsPre, IrisGlslPreprocessor.Stage.VERTEX, compileWithSpv, warnings);
                if (vsHlsl != null) { vsHlslPath = "shaders/iris_generated/" + entry.name() + ".vs.hlsl"; translatedHlsl.put(vsHlslPath, vsHlsl); }
                else { vsPre = null; sharedSamplers.clear(); sharedNext[0] = 0; }
            }
            IrisGlslPreprocessor.PreprocessResult pre = IrisGlslPreprocessor.preprocess(
                entry.fragmentPath(), fshSource, IrisGlslPreprocessor.Stage.FRAGMENT, opts, fileReader,
                compiled.uniformSlots(), customTypes, false,
                vsPre != null ? vsPre.varyingLocations() : null, vsPre != null ? vsPre.nextVaryingLocation() : 0, sharedSamplers, sharedNext);
            warnings.addAll(pre.warnings());
            String hlslPath = "shaders/iris_generated/" + entry.name() + ".hlsl";
            String hlsl = translateStage(entry.name(), pre, IrisGlslPreprocessor.Stage.FRAGMENT, compileWithSpv, warnings);
            if (hlsl == null) continue;
            if (vsHlslPath != null) hlsl = IrisSpvBridge.alignPsInputToVsOutput(vsHlsl, hlsl);
            translatedHlsl.put(hlslPath, hlsl);
            Set<String> s3d = IrisTextureAssetHelper.extractSampler3dNames(vsPre != null ? vsPre.source() : null, vsHlsl, pre.source(), hlsl);
            List<String> inputs = IrisTextureAssetHelper.resolvePassInputs(entry, List.copyOf(sharedSamplers.keySet()), prevOutput, p, s3d);
            for (String in : inputs) addFxIndexIfRef(in, usedFxIndices);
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
            Boolean flip = IrisTextureAssetHelper.resolvePassFlip(entry.name(), outputs, p.flips());
            if (flip != null) passObj.addProperty("flipOutputs", flip);
            else if (outputs.stream().anyMatch(o -> o.startsWith("fx:") && inputs.contains(o))) passObj.addProperty("flipOutputs", true);
            passesJson.add(passObj);
        }

        Map<String, String> gbufferHlsl = translateGbuffers(stages, p, optionLookup, opts, fileReader,
            compiled.uniformSlots(), customTypes, compileWithSpv, warnings, usedFxIndices);
        JsonObject root = new JsonObject();
        root.addProperty("version", ShaderPackManifest.SUPPORTED_VERSION);
        root.add("passes", passesJson);
        root.add("fxBuffers", buildFxBuffersJson(scanned, p, usedFxIndices));
        JsonArray texArr = IrisTextureAssetHelper.buildTexturesJson(p, fileReader);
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
        for (IrisShaderPackDetector.StageEntry s : stages.preparePasses())
            if (!s.isCompute() && props.isProgramEnabled(s.name(), stages.dimensionId(), optionLookup)) out.add(s);
        for (IrisShaderPackDetector.StageEntry s : stages.deferredPasses())
            if (!s.isCompute() && props.isProgramEnabled(s.name(), stages.dimensionId(), optionLookup)) out.add(s);
        for (IrisShaderPackDetector.StageEntry s : stages.compositePasses())
            if (!s.isCompute() && props.isProgramEnabled(s.name(), stages.dimensionId(), optionLookup)) out.add(s);
        if (stages.finalPass() != null && props.isProgramEnabled("final", stages.dimensionId(), optionLookup)) out.add(stages.finalPass());
        return out;
    }

    private static IrisDirectiveScanner.ScanResult scanDirectives(
        IrisShaderPackDetector.DimensionStages stages, List<IrisShaderPackDetector.StageEntry> activePost,
        Function<String, String> fileReader) {
        if (fileReader == null) return IrisDirectiveScanner.ScanResult.empty();
        IrisDirectiveScanner.ScanResult merged = IrisDirectiveScanner.ScanResult.empty();
        Set<String> visited = new LinkedHashSet<>();
        for (IrisShaderPackDetector.StageEntry s : activePost)
            if (s.fragmentPath() != null)
                merged = merged.merge(IrisDirectiveScanner.scanWithIncludes(s.fragmentPath(), fileReader.apply(s.fragmentPath()), fileReader, visited));
        for (String path : stages.resolvedStagePaths().values())
            if (path.endsWith(".fsh") || path.endsWith(".vsh"))
                merged = merged.merge(IrisDirectiveScanner.scanWithIncludes(path, fileReader.apply(path), fileReader, visited));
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
        Map<String, String> customTypes, boolean compileWithSpv, List<String> warnings, Set<Integer> usedFxIndices) {
        Map<String, String> out = new LinkedHashMap<>();
        if (fileReader == null || stages.gbufferPasses().isEmpty()) return out;
        for (String name : stages.gbufferPasses()) {
            if (!props.isProgramEnabled(name, stages.dimensionId(), optionLookup)) continue;
            Map<String, Integer> gbSamplers = new LinkedHashMap<>(); int[] gbNext = {0};
            translateGbufferFile(name, ".vsh", "_vs", ".vs.hlsl", IrisGlslPreprocessor.Stage.VERTEX, stages, opts, fileReader, customSlots, customTypes, compileWithSpv, warnings, usedFxIndices, out, gbSamplers, gbNext);
            translateGbufferFile(name, ".fsh", "_fs", ".fs.hlsl", IrisGlslPreprocessor.Stage.FRAGMENT, stages, opts, fileReader, customSlots, customTypes, compileWithSpv, warnings, usedFxIndices, out, gbSamplers, gbNext);
        }
        return out;
    }

    private static void translateGbufferFile(String name, String ext, String suffix, String outExt,
                                             IrisGlslPreprocessor.Stage stage, IrisShaderPackDetector.DimensionStages stages,
                                             Map<String, String> opts, Function<String, String> fileReader,
                                             Map<String, Integer> customSlots, Map<String, String> customTypes,
                                             boolean compileWithSpv, List<String> warnings,
                                             Set<Integer> usedFxIndices, Map<String, String> out,
                                             Map<String, Integer> sharedSamplers, int[] sharedNext) {
        String path = stages.resolvedStagePaths().get(name + ext);
        String src = path == null ? null : fileReader.apply(path);
        if (src == null) return;
        IrisGlslPreprocessor.PreprocessResult pre = IrisGlslPreprocessor.preprocess(
            path, src, stage, opts, fileReader, customSlots, customTypes, false, null, 0, sharedSamplers, sharedNext);
        String hlsl = translateStage(name + suffix, pre, stage, compileWithSpv, warnings);
        if (hlsl != null) {
            if (stage == IrisGlslPreprocessor.Stage.VERTEX) hlsl = IrisTextureAssetHelper.prependVsAttrsMarker(hlsl, pre.inAttrRoles());
            else if (stage == IrisGlslPreprocessor.Stage.FRAGMENT) {
                for (int idx : pre.drawBuffers()) if (idx >= 0 && idx <= MAX_FX_INDEX) usedFxIndices.add(idx);
                hlsl = IrisTextureAssetHelper.prependFsSamplersMarker(hlsl, pre.samplers());
                hlsl = IrisTextureAssetHelper.prependDrawBuffersMarker(hlsl, pre.drawBuffers());
            }
            out.put("shaders/iris_generated/" + name + outExt, hlsl);
        }
    }

    private static JsonObject buildFxBuffersJson(IrisDirectiveScanner.ScanResult scanned,
                                                 IrisPropertiesParser.PropertiesData props, Set<Integer> usedIndices) {
        JsonObject fx = new JsonObject();
        int maxIdx = maxValidIndex(-1, usedIndices);
        maxIdx = maxValidIndex(maxIdx, scanned.colortexFormats().keySet());
        maxIdx = maxValidIndex(maxIdx, scanned.colortexClear().keySet());
        maxIdx = maxValidIndex(maxIdx, scanned.colortexClearColors().keySet());
        for (int idx = 0; idx <= maxIdx; idx++) {
            JsonObject b = new JsonObject();
            b.addProperty("format", scanned.colortexFormats().getOrDefault(idx, "RGBA16F"));
            IrisPropertiesParser.BufferSize bs = props.bufferSizes().get("colortex" + idx);
            if (bs != null) {
                float rx = parseRawFloat(bs.xToken()), ry = parseRawFloat(bs.yToken());
                if (rx > 4.0f && ry > 4.0f) {
                    b.addProperty("fixedWidth", Math.round(rx)); b.addProperty("fixedHeight", Math.round(ry));
                } else {
                    b.addProperty("scaleX", rx > 0.0f && rx <= 4.0f ? rx : 1.0f);
                    b.addProperty("scaleY", ry > 0.0f && ry <= 4.0f ? ry : 1.0f);
                }
            }
            b.addProperty("clear", scanned.colortexClear().getOrDefault(idx, Boolean.TRUE));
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

    private static int maxValidIndex(int cur, Iterable<Integer> indices) {
        for (int idx : indices) if (idx >= 0 && idx <= MAX_FX_INDEX && idx > cur) cur = idx;
        return cur;
    }

    private static void addFxIndexIfRef(String endpoint, Set<Integer> usedFxIndices) {
        if (endpoint == null || !endpoint.startsWith("fx:")) return;
        try {
            int idx = Integer.parseInt(endpoint.substring(3).trim());
            if (idx >= 0 && idx <= MAX_FX_INDEX) usedFxIndices.add(idx);
        } catch (NumberFormatException ignored) { }
    }

    private static void attachBlend(JsonObject passObj, IrisPropertiesParser.BlendState bs) {
        if (bs == null) return;
        JsonObject b = new JsonObject(); b.addProperty("enabled", bs.enabled());
        if (bs.enabled()) {
            b.addProperty("srcColor", mapGlBlendFactor(bs.srcColor())); b.addProperty("dstColor", mapGlBlendFactor(bs.dstColor()));
            b.addProperty("srcAlpha", mapGlBlendFactor(bs.srcAlpha())); b.addProperty("dstAlpha", mapGlBlendFactor(bs.dstAlpha()));
            b.addProperty("colorOp", "ADD"); b.addProperty("alphaOp", "ADD");
        }
        passObj.add("blend", b);
    }

    private static String mapGlBlendFactor(String gl) {
        if (gl == null) return "ONE";
        return switch (gl.trim().toUpperCase(Locale.ROOT)) {
            case "ZERO" -> "ZERO"; case "SRC_COLOR" -> "SRC_COLOR"; case "ONE_MINUS_SRC_COLOR" -> "ONE_MINUS_SRC_COLOR";
            case "DST_COLOR", "DEST_COLOR" -> "DST_COLOR"; case "ONE_MINUS_DST_COLOR", "ONE_MINUS_DEST_COLOR" -> "ONE_MINUS_DST_COLOR";
            case "SRC_ALPHA" -> "SRC_ALPHA"; case "ONE_MINUS_SRC_ALPHA" -> "ONE_MINUS_SRC_ALPHA";
            case "DST_ALPHA", "DEST_ALPHA" -> "DST_ALPHA"; case "ONE_MINUS_DST_ALPHA", "ONE_MINUS_DEST_ALPHA" -> "ONE_MINUS_DST_ALPHA";
            case "SRC_ALPHA_SATURATE" -> "SRC_ALPHA_SAT"; default -> "ONE";
        };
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

    private static JsonArray toJsonArray(List<String> list) { JsonArray arr = new JsonArray(); list.forEach(arr::add); return arr; }
    private static float parseRawFloat(String token) { try { return Float.parseFloat(token.trim()); } catch (NumberFormatException e) { return 0.0f; } }
    private static float parseOptionNumber(String val) {
        if (val == null || val.isBlank()) return 0.0f;
        String t = val.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(t)) return 1.0f;
        return "false".equals(t) ? 0.0f : parseRawFloat(t);
    }
}
