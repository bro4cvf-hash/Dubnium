package com.xgdt.dx12.shaderpack.iris;

import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fallback loader that detects an Iris/OptiFine GLSL shader pack when {@code pipeline.json}
 * is absent, checks {@link IrisTranslationCache}, and otherwise builds an in-memory
 * {@link ShaderPackManifest}, translated HLSL maps, and {@link IrisPackData}.
 */
public final class IrisShaderPackLoader {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");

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
        IrisPropertiesParser.PropertiesData props = IrisPropertiesParser.parse(propsText, options);
        IrisShaderPackDetector.DimensionStages stages = IrisShaderPackDetector.detectDimensionStages(packPath, 0);

        IrisTranslationCache.CachedEntry cached = IrisTranslationCache.load(packPath, options);
        if (cached != null) {
            ShaderPackManifest manifest = ShaderPackManifest.parse(cached.manifestJson());
            if (!manifest.passes().isEmpty()) {
                IrisDirectiveScanner.ScanResult scanned = scanAllDirectives(stages, fileReader);
                IrisPackData.CompiledList compiled = IrisPackData.compileDeclarations(props);
                IrisPackData packData = new IrisPackData(props, scanned, stages,
                    cached.gbufferHlsl(), compiled.decls(), compiled.uniformSlots(), options);
                LOGGER.info("[shaderpack] Iris cache hit '{}': {} post pass(es), {} gbuffer HLSL file(s)",
                    packId, manifest.passes().size(), cached.gbufferHlsl().size());
                return new Loaded(manifest, cached.virtualFiles(), packData);
            }
        }

        IrisManifestBridge.FullTranslation translation = IrisManifestBridge.buildFull(
            stages, props, options, fileReader, true);
        if (translation.manifest().passes().isEmpty()) {
            LOGGER.warn("[shaderpack] Iris pack '{}' produced no usable post-process passes ({} warning(s)):",
                packId, translation.warnings().size());
            for (String w : translation.warnings()) {
                LOGGER.warn("[shaderpack]   - {}", w);
            }
            throw new IOException("Iris pack '" + packId
                + "' produced no usable post-process passes");
        }
        IrisTranslationCache.store(packPath, options, new IrisTranslationCache.CachedEntry(
            translation.manifestJson(),
            translation.translatedHlsl(),
            translation.gbufferHlsl(),
            translation.skippedGeometryPasses(),
            translation.skippedShadowPasses(),
            translation.warnings()
        ));
        logSummary(packId, translation);
        return new Loaded(translation.manifest(), translation.translatedHlsl(), translation.packData());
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
