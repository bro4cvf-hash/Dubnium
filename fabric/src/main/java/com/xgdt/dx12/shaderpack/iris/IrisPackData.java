package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parsed metadata and compiled expressions for an Iris/OptiFine GLSL shader pack.
 * Keeps {@code ShaderPack} lean while exposing dimension stages, scanned directives,
 * custom {@code shaders.properties} expressions, and translated {@code gbuffers_*} HLSL.
 */
public final class IrisPackData {
    public static final int MAX_CUSTOM_UNIFORMS = IrisUniformLayout.CUSTOM_UNIFORM_SLOTS;

    public record CompiledDecl(
        boolean isUniform,
        String type,
        String name,
        IrisExpressionEvaluator.Expr expr,
        int slotIndex
    ) {
        public boolean isVector() {
            return type.startsWith("vec") || type.startsWith("ivec") || type.startsWith("bvec");
        }
    }

    private final IrisPropertiesParser.PropertiesData properties;
    private final IrisDirectiveScanner.ScanResult directives;
    private final IrisShaderPackDetector.DimensionStages stages;
    private final Map<String, String> gbufferHlsl;
    private final List<CompiledDecl> customDecls;
    private final Map<String, Integer> customUniformSlots;
    private final Map<String, String> rawOptions;

    public IrisPackData(IrisPropertiesParser.PropertiesData properties,
                        IrisDirectiveScanner.ScanResult directives,
                        IrisShaderPackDetector.DimensionStages stages,
                        Map<String, String> gbufferHlsl,
                        List<CompiledDecl> customDecls,
                        Map<String, Integer> customUniformSlots,
                        Map<String, String> rawOptions) {
        this.properties = properties;
        this.directives = directives != null ? directives : IrisDirectiveScanner.ScanResult.empty();
        this.stages = stages;
        this.gbufferHlsl = gbufferHlsl != null ? Map.copyOf(gbufferHlsl) : Map.of();
        this.customDecls = customDecls != null ? List.copyOf(customDecls) : List.of();
        this.customUniformSlots = customUniformSlots != null ? Map.copyOf(customUniformSlots) : Map.of();
        this.rawOptions = rawOptions != null ? Map.copyOf(rawOptions) : Map.of();
    }

    public IrisPropertiesParser.PropertiesData properties() {
        return this.properties;
    }

    public IrisDirectiveScanner.ScanResult directives() {
        return this.directives;
    }

    public IrisShaderPackDetector.DimensionStages stages() {
        return this.stages;
    }

    public Map<String, String> gbufferHlsl() {
        return this.gbufferHlsl;
    }

    public List<CompiledDecl> customDecls() {
        return this.customDecls;
    }

    public Map<String, Integer> customUniformSlots() {
        return this.customUniformSlots;
    }

    public Map<String, String> rawOptions() {
        return this.rawOptions;
    }

    public float shadowDistance() {
        Float d = this.directives.shadowDistance();
        return (d != null && d > 0.0f) ? d : 128.0f;
    }

    public float sunPathRotation() {
        Float r = this.directives.sunPathRotation();
        return r != null ? r : 0.0f;
    }

    public int shadowMapResolution() {
        Integer r = this.directives.shadowMapResolution();
        return (r != null && r > 0) ? r : 1024;
    }

    public int noiseTextureResolution() {
        Integer r = this.directives.noiseTextureResolution();
        return (r != null && r > 0) ? r : 64;
    }

    /**
     * Compiles all {@code variable.*} and {@code uniform.*} declarations from
     * {@code shaders.properties}, assigning uniform slots in {@code [0, MAX_CUSTOM_UNIFORMS)}.
     */
    public static CompiledList compileDeclarations(IrisPropertiesParser.PropertiesData props) {
        if (props == null || props.declarations().isEmpty()) {
            return new CompiledList(List.of(), Map.of());
        }
        List<CompiledDecl> decls = new ArrayList<>(props.declarations().size());
        Map<String, Integer> slots = new LinkedHashMap<>();
        int nextSlot = 0;
        for (IrisPropertiesParser.CustomDecl d : props.declarations()) {
            IrisExpressionEvaluator.Expr expr = IrisExpressionEvaluator.compile(d.expression());
            int slot = -1;
            if (d.isUniform() && nextSlot < MAX_CUSTOM_UNIFORMS) {
                slot = nextSlot++;
                slots.put(d.name(), slot);
            }
            decls.add(new CompiledDecl(d.isUniform(), d.type(), d.name(), expr, slot));
        }
        return new CompiledList(List.copyOf(decls), Map.copyOf(slots));
    }

    public record CompiledList(List<CompiledDecl> decls, Map<String, Integer> uniformSlots) {
    }
}
