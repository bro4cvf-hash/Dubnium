package com.xgdt.dx12.shaderpack.iris;

import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fallback loader that detects an Iris/OptiFine GLSL shader pack when {@code pipeline.json}
 * is absent, checks {@link IrisTranslationCache}, and otherwise builds an in-memory
 * {@link ShaderPackManifest}, translated HLSL maps, and {@link IrisPackData}.
 */
public final class IrisShaderPackLoader {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final String[] DEFAULT_MACRO_HEADERS = {
        "lib/common.glsl", "common.glsl", "lib/settings.glsl", "settings.glsl", "lib/config.glsl"
    };
    private static final Pattern NUMERIC_DEFINE = Pattern.compile(
        "^\\s*#\\s*define\\s+([A-Za-z_][A-Za-z0-9_]*)[ \\t]+([-+]?(?:\\d+\\.\\d*|\\.\\d+|\\d+))[fF]?(?:[ \\t]*(?://.*|/\\*.*\\*/))?\\s*$");
    private static final Pattern FLAG_DEFINE = Pattern.compile(
        "^\\s*#\\s*define\\s+([A-Za-z_][A-Za-z0-9_]*)[ \\t]*(?://.*|/\\*.*\\*/)?\\s*$");

    private IrisShaderPackLoader() {
    }

    public record Loaded(ShaderPackManifest manifest, Map<String, String> virtualFiles, IrisPackData irisData) {
        public Loaded(ShaderPackManifest manifest, Map<String, String> virtualFiles) {
            this(manifest, virtualFiles, null);
        }
    }

    public static Loaded tryLoad(Path packPath, String packId, Map<String, String> options,
                                 Function<String, String> fileReader) throws IOException {
        IrisShaderPackDetector.DetectionResult detection = IrisShaderPackDetector.detect(packPath, 0);
        if (!detection.isIrisPack()) {
            return null;
        }
        String propsText = fileReader == null ? null : fileReader.apply("shaders.properties");
        Map<String, String> mergedMacros = mergeDefaultMacros(options, fileReader);
        IrisPropertiesParser.PropertiesData props = IrisPropertiesParser.parse(propsText, mergedMacros);
        IrisShaderPackDetector.DimensionStages stages = IrisShaderPackDetector.detectDimensionStages(packPath, 0);

        IrisTranslationCache.CachedEntry cached = IrisTranslationCache.load(packPath, options);
        if (cached != null) {
            ShaderPackManifest manifest = ShaderPackManifest.parse(cached.manifestJson());
            if (!manifest.passes().isEmpty()) {
                IrisDirectiveScanner.ScanResult scanned = mergeCachedDirectives(
                    scanAllDirectives(stages, fileReader), cached);
                IrisPackData.CompiledList compiled = IrisPackData.compileDeclarations(props);
                IrisPackData packData = new IrisPackData(props, scanned, stages,
                    cached.gbufferHlsl(), compiled.decls(), compiled.uniformSlots(), options);
                LOGGER.info("[shaderpack] Iris cache hit '{}': {} post pass(es), {} gbuffer HLSL file(s)",
                    packId, manifest.passes().size(), cached.gbufferHlsl().size());
                return new Loaded(manifest, cached.virtualFiles(), packData);
            }
        }

        IrisManifestBridge.FullTranslation translation = IrisManifestBridge.buildFull(
            stages, props, options, fileReader, true, mergedMacros);
        if (translation.manifest().passes().isEmpty()) {
            LOGGER.warn("[shaderpack] Iris pack '{}' produced no usable post-process passes ({} warning(s)):",
                packId, translation.warnings().size());
            for (String w : translation.warnings()) {
                LOGGER.warn("[shaderpack]   - {}", w);
            }
            throw new IOException("Iris pack '" + packId
                + "' produced no usable post-process passes");
        }
        IrisDirectiveScanner.ScanResult dirs = translation.packData().directives();
        IrisTranslationCache.store(packPath, options, new IrisTranslationCache.CachedEntry(
            translation.manifestJson(),
            translation.translatedHlsl(),
            translation.gbufferHlsl(),
            translation.skippedGeometryPasses(),
            translation.skippedShadowPasses(),
            translation.warnings(),
            dirs.shadowMapResolution(),
            dirs.shadowDistance(),
            dirs.sunPathRotation(),
            dirs.noiseTextureResolution()
        ));
        logSummary(packId, translation);
        return new Loaded(translation.manifest(), translation.translatedHlsl(), translation.packData());
    }

    private static Map<String, String> mergeDefaultMacros(Map<String, String> options,
                                                          Function<String, String> fileReader) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (options != null && !options.isEmpty()) {
            merged.putAll(options);
        }
        if (fileReader == null) {
            return merged;
        }
        for (String header : DEFAULT_MACRO_HEADERS) {
            String src = fileReader.apply(header);
            if (src == null || src.isEmpty()) {
                continue;
            }
            collectNumericDefines(src, merged);
        }
        return merged;
    }

    private static void collectNumericDefines(String source, Map<String, String> out) {
        boolean inBlockComment = false;
        String[] lines = source.split("\\r?\\n");
        for (String raw : lines) {
            String line = stripBlockComment(raw, inBlockComment);
            inBlockComment = nextBlockCommentState(raw, inBlockComment);
            if (line.isEmpty() || line.indexOf('#') < 0) {
                continue;
            }
            Matcher m = NUMERIC_DEFINE.matcher(line);
            if (m.matches()) {
                out.putIfAbsent(m.group(1), m.group(2));
            } else {
                Matcher f = FLAG_DEFINE.matcher(line);
                if (f.matches()) {
                    out.putIfAbsent(f.group(1), "1");
                }
            }
        }
    }

    private static String stripBlockComment(String line, boolean inBlock) {
        StringBuilder sb = new StringBuilder(line.length());
        int i = 0;
        int n = line.length();
        boolean block = inBlock;
        while (i < n) {
            if (block) {
                int end = line.indexOf("*/", i);
                if (end < 0) break;
                i = end + 2;
                block = false;
            } else {
                int sl = line.indexOf("//", i);
                int bl = line.indexOf("/*", i);
                if (sl >= 0 && (bl < 0 || sl < bl)) {
                    sb.append(line, i, sl);
                    break;
                }
                if (bl >= 0) {
                    sb.append(line, i, bl);
                    i = bl + 2;
                    block = true;
                } else {
                    sb.append(line, i, n);
                    break;
                }
            }
        }
        return sb.toString();
    }

    private static boolean nextBlockCommentState(String line, boolean inBlock) {
        int i = 0;
        int n = line.length();
        boolean block = inBlock;
        while (i < n) {
            if (block) {
                int end = line.indexOf("*/", i);
                if (end < 0) return true;
                i = end + 2;
                block = false;
            } else {
                int sl = line.indexOf("//", i);
                int bl = line.indexOf("/*", i);
                if (sl >= 0 && (bl < 0 || sl < bl)) return false;
                if (bl >= 0) {
                    i = bl + 2;
                    block = true;
                } else {
                    return false;
                }
            }
        }
        return block;
    }

    private static IrisDirectiveScanner.ScanResult scanAllDirectives(
        IrisShaderPackDetector.DimensionStages stages,
        Function<String, String> fileReader
    ) {
        if (fileReader == null) {
            return IrisDirectiveScanner.ScanResult.empty();
        }
        IrisDirectiveScanner.ScanResult merged = IrisDirectiveScanner.ScanResult.empty();
        for (String path : stages.resolvedStagePaths().values()) {
            if (path.endsWith(".fsh") || path.endsWith(".vsh")) {
                merged = merged.merge(IrisDirectiveScanner.scan(fileReader.apply(path)));
            }
        }
        return merged;
    }

    private static IrisDirectiveScanner.ScanResult mergeCachedDirectives(
        IrisDirectiveScanner.ScanResult base,
        IrisTranslationCache.CachedEntry cached
    ) {
        return base.merge(new IrisDirectiveScanner.ScanResult(
            Map.of(), Map.of(), Map.of(), Map.of(),
            cached.shadowMapResolution(),
            cached.shadowDistance(),
            cached.sunPathRotation(),
            cached.noiseTextureResolution(),
            null
        ));
    }

    private static void logSummary(String packId, IrisManifestBridge.FullTranslation tr) {
        int passCount = tr.manifest().passes().size();
        int gbufCount = tr.gbufferHlsl().size();
        int skippedGeo = tr.skippedGeometryPasses().size();
        int skippedShadow = tr.skippedShadowPasses().size();
        int warnCount = tr.warnings().size();
        if (skippedGeo > 0 || skippedShadow > 0 || warnCount > 0) {
            LOGGER.warn("[shaderpack] Iris bridge '{}': {} post pass(es), {} gbuf HLSL, skipped gbuffers={} shadow={} ({} warning(s))",
                packId, passCount, gbufCount, skippedGeo, skippedShadow, warnCount);
        } else {
            LOGGER.info("[shaderpack] Iris bridge '{}': {} post pass(es), {} gbuf HLSL loaded",
                packId, passCount, gbufCount);
        }
    }
}
