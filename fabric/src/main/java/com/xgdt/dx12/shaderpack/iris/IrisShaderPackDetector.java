package com.xgdt.dx12.shaderpack.iris;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Detects Iris/OptiFine GLSL shader packs and inventories per-dimension stages.
 * Supports root {@code shaders/} and dimension overrides ({@code world0}, {@code world-1}, {@code world1}).
 */
public final class IrisShaderPackDetector {
    private static final Pattern STAGE_FILE = Pattern.compile("^([a-z0-9_]+)\\.(fsh|vsh|gsh|csh)$");
    private static final Pattern NUMBERED_PASS = Pattern.compile("^(setup|prepare|shadowcomp|deferred|composite)(\\d*)(_[a-z])?$");
    private static final Pattern SHADOW_PASS = Pattern.compile("^(shadow(?:_[a-z0-9_]+)?)$");
    private static final Pattern GBUFFERS_PASS = Pattern.compile("^(gbuffers_[a-z0-9_]+)$");

    private IrisShaderPackDetector() {}

    public enum PassKind {
        DEFERRED(0), COMPOSITE(1), FINAL(2);
        private final int order;
        PassKind(int order) { this.order = order; }
        public int order() { return this.order; }
    }

    public record PassEntry(PassKind kind, String name, int index, String fragmentPath, String vertexPath) {}

    public record StageEntry(
        String name, String stageType, int index, String subVariant,
        String fragmentPath, String vertexPath, String geometryPath, String computePath
    ) {
        public boolean isCompute() { return computePath != null && fragmentPath == null; }
    }

    public record DimensionStages(
        int dimensionId,
        List<StageEntry> setupPasses, List<StageEntry> preparePasses,
        List<StageEntry> shadowPasses, List<StageEntry> shadowCompPasses,
        List<String> gbufferPasses, List<StageEntry> deferredPasses,
        List<StageEntry> compositePasses, StageEntry finalPass,
        Map<String, String> resolvedStagePaths
    ) {
        public static DimensionStages empty(int dimensionId) {
            return new DimensionStages(dimensionId, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), null, Map.of());
        }
    }

    public record DetectionResult(
        boolean isIrisPack, List<PassEntry> passes,
        List<String> skippedGeometryPasses, List<String> skippedShadowPasses, List<String> warnings
    ) {
        public static DetectionResult notIris() {
            return new DetectionResult(false, List.of(), List.of(), List.of(), List.of());
        }
    }

    public static boolean isIrisPack(Path packPath) {
        if (packPath == null || !Files.exists(packPath)) return false;
        try { return detect(packPath).isIrisPack(); } catch (IOException e) { return false; }
    }

    public static DetectionResult detect(Path packPath) throws IOException {
        return detect(packPath, 0);
    }

    public static DetectionResult detect(Path packPath, int dimensionId) throws IOException {
        if (packPath == null || !Files.exists(packPath)) return DetectionResult.notIris();
        return detect(listEntries(packPath), dimensionId);
    }

    public static DimensionStages detectDimensionStages(Path packPath, int dimensionId) throws IOException {
        if (packPath == null || !Files.exists(packPath)) return DimensionStages.empty(dimensionId);
        return detectDimensionStages(listEntries(packPath), dimensionId);
    }

    public static DetectionResult detect(Collection<String> entryPaths) {
        return detect(entryPaths, 0);
    }

    public static DetectionResult detect(Collection<String> entryPaths, int dimensionId) {
        if (entryPaths == null || entryPaths.isEmpty() || hasPipelineJson(entryPaths)) {
            return DetectionResult.notIris();
        }
        DimensionStages stages = detectDimensionStages(entryPaths, dimensionId);
        boolean hasIrisTrigger = stages.finalPass() != null
            || !stages.deferredPasses().isEmpty()
            || !stages.compositePasses().isEmpty()
            || !stages.gbufferPasses().isEmpty();
        if (!hasIrisTrigger) return DetectionResult.notIris();

        List<PassEntry> passes = new ArrayList<>();
        for (StageEntry s : stages.deferredPasses()) {
            if (s.fragmentPath() != null) {
                passes.add(new PassEntry(PassKind.DEFERRED, s.name(), s.index(), s.fragmentPath(), s.vertexPath()));
            }
        }
        for (StageEntry s : stages.compositePasses()) {
            if (s.fragmentPath() != null) {
                passes.add(new PassEntry(PassKind.COMPOSITE, s.name(), s.index(), s.fragmentPath(), s.vertexPath()));
            }
        }
        if (stages.finalPass() != null && stages.finalPass().fragmentPath() != null) {
            StageEntry f = stages.finalPass();
            passes.add(new PassEntry(PassKind.FINAL, "final", 0, f.fragmentPath(), f.vertexPath()));
        }
        passes.sort(Comparator.comparingInt((PassEntry p) -> p.kind().order())
            .thenComparingInt(PassEntry::index).thenComparing(PassEntry::name));

        List<String> skippedShadow = new ArrayList<>();
        for (StageEntry s : stages.shadowPasses()) skippedShadow.add(s.name());
        List<String> warnings = new ArrayList<>();
        if (!stages.gbufferPasses().isEmpty()) {
            warnings.add("Skipping " + stages.gbufferPasses().size()
                + " unsupported Iris geometry pass(es): " + String.join(", ", stages.gbufferPasses()));
        }
        if (!skippedShadow.isEmpty()) {
            warnings.add("Skipping " + skippedShadow.size()
                + " unsupported Iris shadow pass(es): " + String.join(", ", skippedShadow));
        }
        if (passes.isEmpty()) {
            warnings.add("No supported post-process passes (deferred*/composite*/final) found.");
        }
        return new DetectionResult(true, List.copyOf(passes), stages.gbufferPasses(),
            List.copyOf(new LinkedHashSet<>(skippedShadow)), List.copyOf(warnings));
    }

    public static DimensionStages detectDimensionStages(Collection<String> entryPaths, int dimensionId) {
        if (entryPaths == null || entryPaths.isEmpty()) return DimensionStages.empty(dimensionId);
        String dimPrefix = "shaders/world" + dimensionId + "/";
        Map<String, String> rootFiles = new HashMap<>(), dimFiles = new HashMap<>();
        for (String raw : entryPaths) {
            if (raw == null || raw.isBlank()) continue;
            String norm = normalizeEntry(raw);
            String lower = norm.toLowerCase(Locale.ROOT);
            if (lower.startsWith(dimPrefix)) {
                String rel = lower.substring(dimPrefix.length());
                if (!rel.contains("/") && STAGE_FILE.matcher(rel).matches()) dimFiles.put(rel, norm);
            } else if (lower.startsWith("shaders/")) {
                String rel = lower.substring("shaders/".length());
                if (!rel.contains("/") && STAGE_FILE.matcher(rel).matches()) rootFiles.put(rel, norm);
            }
        }
        Map<String, String> merged = new TreeMap<>(rootFiles);
        merged.putAll(dimFiles);

        Map<String, String[]> byStage = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : merged.entrySet()) {
            Matcher m = STAGE_FILE.matcher(e.getKey());
            if (!m.matches()) continue;
            String[] slots = byStage.computeIfAbsent(m.group(1), k -> new String[4]);
            switch (m.group(2)) {
                case "fsh" -> slots[0] = e.getValue();
                case "vsh" -> slots[1] = e.getValue();
                case "gsh" -> slots[2] = e.getValue();
                case "csh" -> slots[3] = e.getValue();
                default -> {}
            }
        }

        List<StageEntry> setup = new ArrayList<>(), prepare = new ArrayList<>(), shadow = new ArrayList<>();
        List<StageEntry> shadowComp = new ArrayList<>(), deferred = new ArrayList<>(), composite = new ArrayList<>();
        Set<String> gbuffers = new TreeSet<>();
        StageEntry finalPass = null;

        for (Map.Entry<String, String[]> e : byStage.entrySet()) {
            String name = e.getKey();
            String[] s = e.getValue();
            if ("final".equals(name)) {
                finalPass = new StageEntry(name, "final", 0, "", s[0], s[1], s[2], s[3]);
                continue;
            }
            Matcher nm = NUMBERED_PASS.matcher(name);
            if (nm.matches()) {
                String type = nm.group(1), digits = nm.group(2);
                String sub = nm.group(3) != null ? nm.group(3) : "";
                int idx = digits.isEmpty() ? -1 : Integer.parseInt(digits);
                StageEntry entry = new StageEntry(name, type, idx, sub, s[0], s[1], s[2], s[3]);
                switch (type) {
                    case "setup" -> setup.add(entry);
                    case "prepare" -> prepare.add(entry);
                    case "shadowcomp" -> shadowComp.add(entry);
                    case "deferred" -> deferred.add(entry);
                    case "composite" -> composite.add(entry);
                    default -> {}
                }
            } else if (GBUFFERS_PASS.matcher(name).matches()) {
                gbuffers.add(name);
            } else if (SHADOW_PASS.matcher(name).matches()) {
                shadow.add(new StageEntry(name, "shadow", 0, "", s[0], s[1], s[2], s[3]));
            }
        }

        Comparator<StageEntry> cmp = Comparator.comparingInt(StageEntry::index)
            .thenComparing(StageEntry::subVariant).thenComparing(StageEntry::name);
        setup.sort(cmp); prepare.sort(cmp); shadowComp.sort(cmp); deferred.sort(cmp); composite.sort(cmp);
        shadow.sort(Comparator.comparing(StageEntry::name));

        return new DimensionStages(dimensionId, List.copyOf(setup), List.copyOf(prepare),
            List.copyOf(shadow), List.copyOf(shadowComp), List.copyOf(gbuffers),
            List.copyOf(deferred), List.copyOf(composite), finalPass, Map.copyOf(merged));
    }

    private static boolean hasPipelineJson(Collection<String> entryPaths) {
        for (String raw : entryPaths) {
            if (raw == null || raw.isBlank()) continue;
            String norm = normalizeEntry(raw);
            if (norm.equalsIgnoreCase("shaders/pipeline.json") || norm.equalsIgnoreCase("pipeline.json")) return true;
        }
        return false;
    }

    private static List<String> listEntries(Path packPath) throws IOException {
        List<String> entries = new ArrayList<>();
        if (Files.isDirectory(packPath)) {
            try (Stream<Path> stream = Files.walk(packPath)) {
                stream.filter(Files::isRegularFile)
                    .forEach(p -> entries.add(packPath.relativize(p).toString().replace('\\', '/')));
            }
        } else {
            try (ZipFile zip = new ZipFile(packPath.toFile())) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry entry = en.nextElement();
                    if (!entry.isDirectory()) entries.add(entry.getName().replace('\\', '/'));
                }
            }
        }
        return entries;
    }

    private static String normalizeEntry(String raw) {
        String s = raw.replace('\\', '/').trim();
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }
}
