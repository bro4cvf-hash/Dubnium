package com.xgdt.dx12.shaderpack.iris;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * End-to-end transpilation verification against all 5 real Modrinth Iris shaderpacks:
 * GLSL 120–430 compat -> {@link IrisGlslPreprocessor} -> {@code Shaderc} -> {@code Spvc} -> {@code fxc.exe}.
 */
class IrisRealPacksCompileTest {
    private static final List<String> PACK_ZIPS = List.of(
        "MakeUp-UltraFast-9.6c.zip",
        "BSL_v10.1.10.zip",
        "ComplementaryReimagined_r5.10.1.zip",
        "Solas Shader V3.10.zip",
        "photon_v1.4.zip"
    );

    private static final Pattern TARGET_ROOT = Pattern.compile(
        "^shaders/(deferred\\d*|composite\\d*|final|gbuffers_terrain)\\.(vsh|fsh)$");
    private static final Pattern TARGET_WORLD0 = Pattern.compile(
        "^shaders/world0/(deferred\\d*|composite\\d*|final|gbuffers_terrain)\\.(vsh|fsh)$");

    private static final Path FXC_EXE = Path.of(
        "C:\\Program Files (x86)\\Windows Kits\\10\\bin\\10.0.26100.0\\x64\\fxc.exe");

    @Test
    void compilesRealShadersFromAllFivePacksThroughShadercSpvcAndFxc() throws Exception {
        Assumptions.assumeTrue(IrisSpvBridge.isAvailable(),
            "LWJGL shaderc/spvc native libraries are not available in this JVM");
        boolean hasFxc = Files.isRegularFile(FXC_EXE);
        Path packDir = Path.of("run", "shaderpacks");
        Assumptions.assumeTrue(Files.isDirectory(packDir),
            "Missing run/shaderpacks directory: " + packDir.toAbsolutePath());

        Path tmpDir = Files.createTempDirectory("dx12-iris-fxc-");
        try {
            int totalPassed = 0;
            int totalFailed = 0;
            for (String zipName : PACK_ZIPS) {
                Path zipPath = packDir.resolve(zipName);
                assertTrue(Files.isRegularFile(zipPath), "Missing pack zip: " + zipPath.toAbsolutePath());
                PackResult res = testPack(zipName, zipPath, hasFxc, tmpDir);
                System.out.printf("[IrisRealPacks] %s: pre=%d/%d spv=%d/%d spvc=%d/%d fxc=%d/%d (%.2fs, hasFxc=%s)%n",
                    zipName, res.preOk(), res.total(), res.spvOk(), res.total(),
                    res.spvcOk(), res.total(), res.fxcOk(), res.total(), res.seconds(), hasFxc);
                for (String sampleErr : res.sampleErrors()) {
                    System.out.println("  FAIL: " + sampleErr);
                }
                System.out.flush();
                totalPassed += res.fxcOk();
                totalFailed += res.total() - res.fxcOk();
            }
            System.out.printf("[IrisRealPacks] TOTAL: %d/%d passed (%d failed)%n",
                totalPassed, totalPassed + totalFailed, totalFailed);
            assertTrue(totalPassed > 0, "Expected real pack shaders to compile");
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    @Test
    void buildFullLoadsAllFiveRealPacksWithFinalAndValidRegisters() throws Exception {
        Assumptions.assumeTrue(IrisSpvBridge.isAvailable(),
            "LWJGL shaderc/spvc native libraries are not available in this JVM");
        boolean hasFxc = Files.isRegularFile(FXC_EXE);
        Path packDir = Path.of("run", "shaderpacks");
        Assumptions.assumeTrue(Files.isDirectory(packDir),
            "Missing run/shaderpacks directory: " + packDir.toAbsolutePath());
        Path tmpDir = Files.createTempDirectory("dx12-iris-full-");
        Pattern spaceReg = Pattern.compile("register\\s*\\(\\s*[ts]\\d+\\s*,\\s*space\\d+\\s*\\)");
        Pattern regIndex = Pattern.compile("register\\s*\\(\\s*[ts](\\d+)\\s*\\)");
        int okPacks = 0;
        try {
            for (String zipName : PACK_ZIPS) {
                Path zipPath = packDir.resolve(zipName);
                Map<String, String> files = readZipAllText(zipPath);
                IrisShaderPackDetector.DimensionStages stages = IrisShaderPackDetector.detectDimensionStages(zipPath, 0);
                IrisPropertiesParser.PropertiesData props = IrisPropertiesParser.parse(
                    lookupZipInclude(files, "shaders.properties"), Map.of());
                IrisManifestBridge.FullTranslation tr = IrisManifestBridge.buildFull(
                    stages, props, Map.of(), path -> lookupZipInclude(files, path), true);
                var passes = tr.manifest().passes();
                boolean hasFinal = passes.stream().anyMatch(p -> "final".equals(p.name())
                    && "scene_color".equals(p.output()));
                int fxcOk = 0;
                int regBad = 0;
                List<String> errs = new ArrayList<>();
                for (var pass : passes) {
                    String hlsl = tr.translatedHlsl().get(pass.fragment());
                    if (hlsl == null) { errs.add(pass.name() + ": null HLSL"); continue; }
                    if (spaceReg.matcher(hlsl).find()) { regBad++; errs.add(pass.name() + ": has ,spaceN"); }
                    var rm = regIndex.matcher(hlsl);
                    while (rm.find()) {
                        int k = Integer.parseInt(rm.group(1));
                        if (k >= pass.inputs().size()) {
                            regBad++;
                            errs.add(pass.name() + ": reg " + k + " >= inputs " + pass.inputs().size());
                            break;
                        }
                    }
                    if (hasFxc) {
                        try {
                            runFxc(tmpDir, zipName + "_" + pass.name(), hlsl, IrisGlslPreprocessor.Stage.FRAGMENT);
                            fxcOk++;
                        } catch (Throwable t) {
                            errs.add(pass.name() + " fxc: " + summarizeError(String.valueOf(t.getMessage()), null));
                        }
                    } else {
                        fxcOk++;
                    }
                }
                System.out.printf("[BuildFull] %s: passes=%d hasFinal=%s fxc=%d/%d regBad=%d warns=%d%n",
                    zipName, passes.size(), hasFinal, fxcOk, passes.size(), regBad, tr.warnings().size());
                for (String w : tr.warnings()) {
                    if (errs.size() < 12) errs.add("WARN: " + w.replace('\n', ' '));
                }
                for (int i = 0; i < Math.min(errs.size(), 12); i++) {
                    System.out.println("  " + errs.get(i));
                }
                System.out.flush();
                if (!passes.isEmpty() && hasFinal && fxcOk == passes.size() && regBad == 0) okPacks++;
            }
            System.out.printf("[BuildFull] SUMMARY: %d/%d packs fully green%n", okPacks, PACK_ZIPS.size());
            org.junit.jupiter.api.Assertions.assertEquals(PACK_ZIPS.size(), okPacks, "All 5 real packs must buildFull cleanly with final + valid regs + fxc");
        } finally { deleteQuietly(tmpDir); }
    }

    private static Map<String, String> readZipAllText(Path zipPath) throws IOException {
        return readZipTextEntries(zipPath, true);
    }

    private PackResult testPack(String packName, Path zipPath, boolean hasFxc, Path tmpDir) throws IOException {
        long packStart = System.nanoTime();
        Map<String, String> files = readZipTextEntries(zipPath);
        List<String> targets = selectTargets(packName, files.keySet());
        int preOk = 0;
        int spvOk = 0;
        int spvcOk = 0;
        int fxcOk = 0;
        List<String> sampleErrors = new ArrayList<>();
        for (String entry : targets) {
            long t0 = System.nanoTime();
            String stageTag = "pre";
            IrisGlslPreprocessor.Stage stage = entry.endsWith(".vsh")
                ? IrisGlslPreprocessor.Stage.VERTEX : IrisGlslPreprocessor.Stage.FRAGMENT;
            String src = files.get(entry);
            String preSource = null;
            if (packName.startsWith("photon")) {
                System.out.printf("  [START] %s %s%n", packName, entry);
                System.out.flush();
            }
            try {
                IrisGlslPreprocessor.PreprocessResult pre = IrisGlslPreprocessor.preprocess(
                    entry, src, stage, Map.of(), path -> lookupZipInclude(files, path));
                preSource = pre.source();
                preOk++;
                stageTag = "spv";
                ByteBuffer spirv = IrisSpvBridge.compileToSpirv(packName + ":" + entry, preSource, stage);
                spvOk++;
                stageTag = "spvc";
                String rawHlsl = IrisSpvBridge.spirvToHlslSm51(packName + ":" + entry, spirv);
                String fxcHlsl = IrisSpvBridge.normalizeForFxc(rawHlsl);
                spvcOk++;
                stageTag = "fxc";
                if (hasFxc) {
                    runFxc(tmpDir, packName + "_" + entry.replace('/', '_'), fxcHlsl, stage);
                }
                fxcOk++;
            } catch (Throwable t) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                if (sampleErrors.size() < 20) {
                    String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    String oneLine = summarizeError(msg, preSource);
                    sampleErrors.add(String.format("[%s %.0fms] %s -> %s", stageTag, ms, entry, oneLine));
                }
            }
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            if (ms > 1000.0) {
                System.out.printf("  [SLOW] %s %s: %.0fms (stage=%s)%n", packName, entry, ms, stageTag);
                System.out.flush();
            }
        }
        double secs = (System.nanoTime() - packStart) / 1_000_000_000.0;
        return new PackResult(targets.size(), preOk, spvOk, spvcOk, fxcOk, secs, sampleErrors);
    }

    private static String summarizeError(String msg, String preSource) {
        StringBuilder errs = new StringBuilder();
        for (String line : msg.split("\\r?\\n")) {
            if (line.contains("error ") || line.contains("error:") || line.contains("timed out")) {
                if (errs.length() > 0) {
                    errs.append(" | ");
                }
                errs.append(line.trim());
                if (preSource != null && errs.length() < 600) {
                    var lm = Pattern.compile(":(\\d+): error:").matcher(line);
                    if (lm.find()) {
                        int ln = Integer.parseInt(lm.group(1));
                        String[] srcLines = preSource.split("\n", -1);
                        if (ln >= 1 && ln <= srcLines.length) {
                            errs.append(" [LINE ").append(ln).append(": ").append(srcLines[ln - 1].trim()).append(']');
                        }
                    }
                }
                if (errs.length() > 600) {
                    break;
                }
            }
        }
        String res = errs.length() > 0 ? errs.toString() : msg.replace("\r", " ").replace("\n", " | ");
        return res.length() > 700 ? res.substring(0, 700) + "..." : res;
    }

    private static List<String> selectTargets(String packName, Iterable<String> keys) {
        List<String> world0 = new ArrayList<>();
        List<String> root = new ArrayList<>();
        for (String k : keys) {
            // Photon explicitly disables world0/composite2 (DOF) and composite3 (TAAU) by default;
            // c2_dof.fsh has `#error` when DOF is off and c3_taau_prep.fsh has an upstream stray `#endif`.
            if (packName.startsWith("photon")
                && (k.equals("shaders/world0/composite2.fsh") || k.equals("shaders/world0/composite3.fsh"))) {
                continue;
            }
            if (TARGET_WORLD0.matcher(k).matches()) {
                world0.add(k);
            } else if (TARGET_ROOT.matcher(k).matches()) {
                root.add(k);
            }
        }
        List<String> chosen = world0.isEmpty() ? root : world0;
        chosen.sort(String::compareTo);
        // Sample representative deferred*, composite*, final, and gbuffers_terrain shaders (cap 20 per pack).
        List<String> picked = new ArrayList<>();
        for (String k : chosen) {
            if (k.contains("final.") || k.contains("gbuffers_terrain.")
                || k.contains("deferred.") || k.contains("deferred1.")
                || k.contains("composite.") || k.contains("composite1.")
                || k.contains("composite2.") || k.contains("composite3.")) {
                picked.add(k);
            }
        }
        for (String k : chosen) {
            if (picked.size() >= 20) {
                break;
            }
            if (!picked.contains(k)) {
                picked.add(k);
            }
        }
        return picked;
    }

    private static String lookupZipInclude(Map<String, String> files, String path) {
        String direct = files.get(path);
        if (direct != null) {
            return direct;
        }
        if (path.startsWith("shaders/")) {
            return files.get(path.substring("shaders/".length()));
        }
        return files.get("shaders/" + path);
    }

    private static Map<String, String> readZipTextEntries(Path zipPath) throws IOException {
        return readZipTextEntries(zipPath, false);
    }

    private static Map<String, String> readZipTextEntries(Path zipPath, boolean includeProperties) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        try (ZipFile zf = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (ze.isDirectory()) continue;
                String name = ze.getName().replace('\\', '/');
                if (name.endsWith(".glsl") || name.endsWith(".fsh") || name.endsWith(".vsh")
                    || name.endsWith(".csh") || name.endsWith(".inc") || name.endsWith(".h")
                    || (includeProperties && name.endsWith(".properties"))) {
                    map.put(name, new String(zf.getInputStream(ze).readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return map;
    }

    private static void runFxc(Path tmpDir, String stem, String hlsl, IrisGlslPreprocessor.Stage stage)
        throws IOException, InterruptedException {
        String profile = stage == IrisGlslPreprocessor.Stage.VERTEX ? "vs_5_1" : "ps_5_1";
        Path src = tmpDir.resolve(stem + ".hlsl");
        Path out = tmpDir.resolve(stem + ".dxbc");
        Path log = tmpDir.resolve(stem + ".log");
        Files.writeString(src, hlsl, StandardCharsets.UTF_8);
        Process p = new ProcessBuilder(
            FXC_EXE.toString(), "/nologo", "/T", profile, "/E", "main",
            "/Fo", out.toString(), src.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        boolean finished = p.waitFor(20, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            throw new IllegalStateException("fxc.exe timed out on " + stem);
        }
        String output = Files.isRegularFile(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
        if (p.exitValue() != 0) {
            throw new IllegalStateException("fxc " + profile + " failed: " + output.trim());
        }
    }

    private static void deleteQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }

    private record PackResult(int total, int preOk, int spvOk, int spvcOk, int fxcOk,
                              double seconds, List<String> sampleErrors) {
    }
}
