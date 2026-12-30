package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.xgdt.dx12.shaderpack.iris.IrisSpvBridge;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Adapts translated Iris {@code gbuffers_*} vertex/fragment HLSL shaders to match a vanilla
 * RenderPearl {@link Dx12CompiledRenderPipeline.VariantInputs} vertex layout and MRT targets.
 */
@Environment(EnvType.CLIENT)
final class IrisGbufferVsAdapter {
    private static final Pattern INPUT_STRUCT_PAT = Pattern.compile("struct\\s+SPIRV_Cross_Input\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern OUTPUT_STRUCT_PAT = Pattern.compile("struct\\s+SPIRV_Cross_Output\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern FIELD_PAT = Pattern.compile("^\\s*([A-Za-z0-9_]+)\\s+([A-Za-z0-9_]+)\\s*:\\s*([A-Za-z0-9_]+)\\s*;\\s*$");
    private static final Pattern SV_TARGET_PAT = Pattern.compile("SV_Target([0-7])");
    private static final Pattern MAIN_STAGE_PAT = Pattern.compile("(SPIRV_Cross_Output\\s+main\\s*\\(\\s*SPIRV_Cross_Input\\s+stage_input\\s*\\)\\s*\\{)");
    private static final Pattern TEXTURE_REG_PAT = Pattern.compile("(Texture2D(?:<[^>]+>)?\\s+([A-Za-z0-9_]+)\\s*:\\s*register\\s*\\()t(\\d+)");
    private static final Pattern SAMPLER_REG_PAT = Pattern.compile("(SamplerState\\s+([A-Za-z0-9_]+)\\s*:\\s*register\\s*\\()s(\\d+)");
    private static final Pattern ANY_T_REG_PAT = Pattern.compile("register\\s*\\(\\s*t(\\d+)\\s*\\)");
    private static final Pattern ANY_S_REG_PAT = Pattern.compile("register\\s*\\(\\s*s(\\d+)\\s*\\)");
    private static final Pattern CMP_SAMPLER_REG_PAT = Pattern.compile("SamplerComparisonState\\s+[A-Za-z0-9_]+\\s*:\\s*register\\s*\\(\\s*s(\\d+)\\s*\\)");
    private static final Pattern TEXCOORD_FIELD_PAT = Pattern.compile("^\\s*((?:(?:nointerpolation|linear|centroid|noperspective|sample)\\s+)*)([A-Za-z0-9_]+)\\s+([A-Za-z0-9_]+)\\s*:\\s*TEXCOORD(\\d+)\\s*;\\s*$");
    private static final Pattern CBUFFER_B0_PAT = Pattern.compile("cbuffer\\s+IrisUniforms\\s*:\\s*register\\s*\\(\\s*b0\\s*\\)");
    private static final Pattern CBUFFER_B1_PAT = Pattern.compile("cbuffer\\s+[A-Za-z0-9_]+\\s*:\\s*register\\s*\\(\\s*b1\\s*\\)");

    record OverrideBindings(boolean hasDrawUbo, @Nullable String drawUniformName,
                            int targetWriteMask, int colorCount, int[] descriptorTypes) {}
    record AdaptedPipeline(@Nullable ByteBuffer desc, OverrideBindings bindings) {}
    private record FieldDecl(String type, String name, String semantic) {}

    private IrisGbufferVsAdapter() {}

    static AdaptedPipeline buildOverridePipeline(
            Dx12CompiledRenderPipeline.VariantInputs inputs,
            String irisVertHlsl, String irisFragHlsl, @Nullable int[] rtvFormats) {
        String drawUniformName = findDrawUniformName(inputs.uniforms);
        boolean hasDrawUbo = drawUniformName != null;
        String adaptedVs = adaptVertexShader(irisVertHlsl, inputs, hasDrawUbo, "ChunkSection".equals(drawUniformName));
        String alignedPs = IrisSpvBridge.alignPsInputToVsOutput(adaptedVs, irisFragHlsl);
        alignedPs = Dx12ShaderCompiler.alignPsInputsWithVsOutputs(adaptedVs, alignedPs);
        alignedPs = normalizeFragmentBindings(Dx12ShaderCompiler.fixFxcSwitchDiscard(alignedPs));
        adaptedVs = ensureVsCoversPsSemantics(adaptedVs, alignedPs);

        int writeMask = detectTargetWriteMask(alignedPs);
        int[] effectiveFormats = resolveEffectiveFormats(inputs.colorTargets, rtvFormats);
        Set<Integer> regs = new TreeSet<>(), cmpRegs = new TreeSet<>();
        regs.add(0); regs.add(1);
        collectRegisters(adaptedVs, ANY_T_REG_PAT, regs); collectRegisters(alignedPs, ANY_T_REG_PAT, regs);
        collectRegisters(adaptedVs, ANY_S_REG_PAT, regs); collectRegisters(alignedPs, ANY_S_REG_PAT, regs);
        collectRegisters(adaptedVs, CMP_SAMPLER_REG_PAT, cmpRegs); collectRegisters(alignedPs, CMP_SAMPLER_REG_PAT, cmpRegs);
        int cbufSlots = hasDrawUbo ? 2 : 1, idx = cbufSlots;
        int[] descTypes = new int[cbufSlots + regs.size()], descRegs = new int[cbufSlots + regs.size()];
        descTypes[0] = 0; descRegs[0] = 0;
        if (hasDrawUbo) { descTypes[1] = 0; descRegs[1] = 1; }
        for (int r : regs) { descTypes[idx] = cmpRegs.contains(r) ? 8 : 1; descRegs[idx++] = r; }
        OverrideBindings bindings = new OverrideBindings(
            hasDrawUbo, drawUniformName, writeMask, effectiveFormats.length, descTypes);
        return new AdaptedPipeline(packNativeDesc(inputs, adaptedVs, alignedPs, effectiveFormats, writeMask, descTypes, descRegs), bindings);
    }

    private static String adaptVertexShader(String vsHlsl, Dx12CompiledRenderPipeline.VariantInputs inputs,
                                            boolean hasDrawUbo, boolean isChunkSection) {
        List<FieldDecl> irisFields = parseInputFields(vsHlsl);
        List<String> vanSemantics = buildSemanticList(inputs);
        Map<String, String> semToVanField = new LinkedHashMap<>();
        StringBuilder newStruct = new StringBuilder("struct SPIRV_Cross_Input\n{\n");
        for (int i = 0; i < vanSemantics.size(); i++) {
            String sem = vanSemantics.get(i);
            String type = sem.toUpperCase(Locale.ROOT).startsWith("POSITION")
                || sem.toUpperCase(Locale.ROOT).startsWith("NORMAL") ? "float3" : "float4";
            String name = "dx12_in_" + i;
            semToVanField.put(sem.toUpperCase(Locale.ROOT), name);
            newStruct.append("    ").append(type).append(' ').append(name).append(" : ").append(sem).append(";\n");
        }
        newStruct.append("};");
        String posOffsetExpr = IrisGbufferVsTransforms.resolvePositionOffsetExpr(vsHlsl, hasDrawUbo, isChunkSection);
        String result = vsHlsl;
        Matcher sm = INPUT_STRUCT_PAT.matcher(result);
        if (sm.find() && !irisFields.isEmpty()) {
            result = result.substring(0, sm.start()) + newStruct + result.substring(sm.end());
            result = injectLocalAliases(result, irisFields, semToVanField, posOffsetExpr);
        }
        return IrisGbufferVsTransforms.applyDrawUboAndClipFix(result, hasDrawUbo, isChunkSection);
    }

    private static String injectLocalAliases(String vsHlsl, List<FieldDecl> irisFields,
                                             Map<String, String> semToVanField, @Nullable String posOffsetExpr) {
        String result = vsHlsl;
        for (FieldDecl f : irisFields) {
            String expr = resolveAttributeExpr(f, semToVanField);
            if (posOffsetExpr != null && isPositionField(f)) {
                if ("float4".equals(f.type)) expr = "(" + expr + " + float4(" + posOffsetExpr + ", 0.0))";
                else if ("float3".equals(f.type)) expr = "(" + expr + " + " + posOffsetExpr + ")";
            }
            result = result.replaceAll("\\bstage_input\\." + Pattern.quote(f.name) + "\\b", Matcher.quoteReplacement(expr));
        }
        return result;
    }

    private static String resolveAttributeExpr(FieldDecl f, Map<String, String> semMap) {
        String lower = f.name.toLowerCase(Locale.ROOT);
        if (lower.contains("mc_entity") || lower.contains("at_tangent") || lower.contains("mc_midtexcoord") || lower.contains("at_midblock")) return defaultConstant(f.type, lower);
        String direct = semMap.get(f.semantic.toUpperCase(Locale.ROOT));
        if (direct != null) return castExpr("stage_input." + direct, f.type);
        if (isPositionField(f)) return mappedOrDefault(semMap, f.type, lower, "POSITION", "POSITION0");
        if (lower.contains("color") || lower.contains("colour")) return mappedOrDefault(semMap, f.type, "color", "COLOR0", "COLOR");
        if (lower.contains("uv2") || lower.contains("lm") || lower.contains("lightmap")) return mappedOrDefault(semMap, f.type, "uv2", "TEXCOORD2", "TEXCOORD1");
        if (lower.contains("uv0") || lower.contains("texcoord") || lower.contains("uv")) return mappedOrDefault(semMap, f.type, "uv0", "TEXCOORD0", "UV0");
        if (lower.contains("normal")) return mappedOrDefault(semMap, f.type, "normal", "NORMAL0", "NORMAL");
        return defaultConstant(f.type, lower);
    }

    private static String mappedOrDefault(Map<String, String> semMap, String type, String key, String s1, String s2) {
        String v = semMap.get(s1);
        if (v == null) v = semMap.get(s2);
        return v != null ? castExpr("stage_input." + v, type) : defaultConstant(type, key);
    }

    private static String castExpr(String expr, String type) {
        return switch (type) {
            case "float4", "int4" -> type + "(" + expr + ".xyzw)";
            case "float3" -> "float3(" + expr + ".xyz)";
            case "float2", "int2", "uint2" -> type + "(" + expr + ".xy)";
            default -> "((" + type + ")(" + expr + "))";
        };
    }

    private static String defaultConstant(String type, String lowerName) {
        if (lowerName.contains("at_tangent")) return castVec(type, "1.0", "0.0", "0.0", "1.0");
        if (lowerName.contains("normal")) return castVec(type, "0.0", "1.0", "0.0", "0.0");
        if (lowerName.contains("color") || lowerName.contains("colour")) return castVec(type, "1.0", "1.0", "1.0", "1.0");
        if (lowerName.contains("uv2") || lowerName.contains("lightmap")) return (type.startsWith("int") || type.startsWith("uint")) ? type + "(240, 240)" : castVec(type, "240.0", "240.0", "0.0", "0.0");
        return "((" + type + ")0)";
    }

    private static String castVec(String type, String x, String y, String z, String w) {
        return switch (type) {
            case "float4" -> "float4(" + x + "," + y + "," + z + "," + w + ")";
            case "float3" -> "float3(" + x + "," + y + "," + z + ")";
            case "float2" -> "float2(" + x + "," + y + ")";
            default -> "((" + type + ")0)";
        };
    }

    private static String normalizeFragmentBindings(String psHlsl) {
        String r = CBUFFER_B0_PAT.matcher(psHlsl).find()
            ? psHlsl : "cbuffer IrisUniforms : register(b0) { float4 _dx12_irisPad0; };\n" + psHlsl;
        r = rebindNamedRegister(r, TEXTURE_REG_PAT, "t");
        return rebindNamedRegister(r, SAMPLER_REG_PAT, "s");
    }

    private static String rebindNamedRegister(String src, Pattern pat, String prefix) {
        Matcher m = pat.matcher(src);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String lower = m.group(2).toLowerCase(Locale.ROOT);
            String reg = (lower.contains("sampler0") || lower.contains("gtexture") || lower.equals("tex"))
                ? "0" : ((lower.contains("sampler2") || lower.contains("lightmap")) ? "1" : m.group(3));
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + prefix + reg));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static int detectTargetWriteMask(String psHlsl) {
        Matcher outStruct = OUTPUT_STRUCT_PAT.matcher(psHlsl);
        Matcher m = SV_TARGET_PAT.matcher(outStruct.find() ? outStruct.group(1) : psHlsl);
        int mask = 0;
        while (m.find()) mask |= (1 << (m.group(1).charAt(0) - '0'));
        return mask == 0 ? 1 : mask;
    }

    private static int[] resolveEffectiveFormats(List<ColorTargetState> vanillaTargets, @Nullable int[] rtvFormats) {
        if (rtvFormats != null && rtvFormats.length > 0) return rtvFormats;
        int[] out = new int[vanillaTargets.size()];
        for (int i = 0; i < out.length; i++) {
            ColorTargetState st = vanillaTargets.get(i);
            out[i] = st == null ? -1 : st.format().ordinal();
        }
        return out;
    }

    private static void collectRegisters(String hlsl, Pattern pat, Set<Integer> out) {
        Matcher m = pat.matcher(hlsl);
        while (m.find()) {
            try {
                int r = Integer.parseInt(m.group(1));
                if (r >= 0 && r < 64) out.add(r);
            } catch (NumberFormatException ignored) {}
        }
    }

    private static String ensureVsCoversPsSemantics(String vsHlsl, String psHlsl) {
        Matcher vsOut = OUTPUT_STRUCT_PAT.matcher(vsHlsl);
        Matcher psIn = INPUT_STRUCT_PAT.matcher(psHlsl);
        if (!vsOut.find() || !psIn.find()) return vsHlsl;
        Set<Integer> vsSlots = new TreeSet<>();
        for (String line : vsOut.group(1).split("\\r?\\n")) {
            Matcher fm = TEXCOORD_FIELD_PAT.matcher(line);
            if (!fm.matches()) continue;
            int base = Integer.parseInt(fm.group(4));
            String t = fm.group(2);
            int span = t.endsWith("4x4") ? 4 : (t.endsWith("3x3") ? 3 : (t.endsWith("2x2") ? 2 : 1));
            for (int k = 0; k < span; k++) vsSlots.add(base + k);
        }
        StringBuilder extraStructs = new StringBuilder(), extraFields = new StringBuilder(), extraAssigns = new StringBuilder();
        Set<String> copiedStructs = new TreeSet<>();
        for (String line : psIn.group(1).split("\\r?\\n")) {
            Matcher fm = TEXCOORD_FIELD_PAT.matcher(line);
            if (!fm.matches()) continue;
            int slot = Integer.parseInt(fm.group(4));
            if (vsSlots.contains(slot)) continue;
            String quals = fm.group(1), type = fm.group(2), fname = "_dx12_pad_tc" + slot;
            boolean builtin = type.matches("(?:float|int|uint|bool|half)(?:[1-4](?:x[1-4])?)?");
            if (!builtin && copiedStructs.add(type)) {
                Matcher stm = Pattern.compile("struct\\s+" + Pattern.quote(type) + "\\s*\\{[^}]*\\}\\s*;").matcher(psHlsl);
                if (stm.find() && !Pattern.compile("struct\\s+" + Pattern.quote(type) + "\\b").matcher(vsHlsl).find()) extraStructs.append(stm.group()).append('\n');
                else { type = "float4"; builtin = true; }
            }
            extraFields.append("    ").append(quals).append(type).append(' ').append(fname).append(" : TEXCOORD").append(slot).append(";\n");
            if (builtin) extraAssigns.append("    stage_output.").append(fname).append(" = (").append(type).append(")0;\n");
        }
        if (extraFields.length() == 0) return vsHlsl;
        String patched = vsHlsl.substring(0, vsOut.start(1)) + vsOut.group(1) + extraFields + vsHlsl.substring(vsOut.end(1));
        if (extraStructs.length() > 0) {
            int outIdx = patched.indexOf("struct SPIRV_Cross_Output");
            patched = outIdx < 0 ? extraStructs + patched : patched.substring(0, outIdx) + extraStructs + patched.substring(outIdx);
        }
        int retIdx = patched.lastIndexOf("return stage_output;");
        if (retIdx < 0) retIdx = patched.lastIndexOf("return o;");
        return (retIdx >= 0 && extraAssigns.length() > 0) ? patched.substring(0, retIdx) + extraAssigns + patched.substring(retIdx) : patched;
    }

    private static ByteBuffer packNativeDesc(Dx12CompiledRenderPipeline.VariantInputs inputs,
                                             String vsHlsl, String psHlsl, int[] rtvFormats,
                                             int targetWriteMask, int[] descTypes, int[] descRegs) {
        byte[] vsBytes = vsHlsl.getBytes(StandardCharsets.UTF_8);
        byte[] psBytes = psHlsl.getBytes(StandardCharsets.UTF_8);
        boolean hasDepth = inputs.depthStencilState != null;
        List<int[]> elements = buildInputElements(inputs.vertexBuffers, inputs.attribBindings);
        List<String> semantics = buildSemanticList(inputs);
        int semBytes = 0;
        for (String s : semantics) semBytes += s.getBytes(StandardCharsets.UTF_8).length;

        int size = 4 + vsBytes.length + 4 + psBytes.length + 4 + rtvFormats.length * 12
            + 1 + (hasDepth ? 14 : 0) + 9 + 4 + elements.size() * 24
            + 4 + semantics.size() * 4 + semBytes + 4 + descTypes.length * 2;
        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vsBytes.length).put(vsBytes).putInt(psBytes.length).put(psBytes).putInt(rtvFormats.length);
        for (int i = 0; i < rtvFormats.length; i++) {
            desc.putInt(rtvFormats[i]).put((byte) ((targetWriteMask & (1 << i)) != 0 ? 0x0F : 0x00));
            for (int b = 0; b < 7; b++) desc.put((byte) 0);
        }
        desc.put((byte) (hasDepth ? 1 : 0));
        if (hasDepth) {
            DepthStencilState dss = inputs.depthStencilState;
            desc.putInt(GpuFormat.D32_FLOAT.ordinal()).put((byte) (dss.writeDepth() ? 1 : 0))
                .put((byte) dss.depthTest().ordinal()).putFloat(dss.depthBiasScaleFactor()).putFloat(dss.depthBiasConstant());
        }
        desc.putInt(inputs.topology.ordinal()).put((byte) (inputs.cull ? 1 : 0)).putInt(inputs.polygonMode.ordinal());
        desc.putInt(elements.size());
        for (int[] e : elements) for (int v : e) desc.putInt(v);
        desc.putInt(semantics.size());
        for (String s : semantics) { byte[] b = s.getBytes(StandardCharsets.UTF_8); desc.putInt(b.length).put(b); }
        desc.putInt(descTypes.length);
        for (int i = 0; i < descTypes.length; i++) {
            desc.put((byte) descTypes[i]).put((byte) descRegs[i]);
        }
        desc.flip();
        return desc;
    }

    private static List<FieldDecl> parseInputFields(String vsHlsl) {
        List<FieldDecl> fields = new ArrayList<>();
        Matcher sm = INPUT_STRUCT_PAT.matcher(vsHlsl);
        if (!sm.find()) return fields;
        for (String line : sm.group(1).split("\\r?\\n")) {
            Matcher fm = FIELD_PAT.matcher(line);
            if (fm.matches()) fields.add(new FieldDecl(fm.group(1), fm.group(2), fm.group(3)));
        }
        return fields;
    }

    private static List<String> buildSemanticList(Dx12CompiledRenderPipeline.VariantInputs inputs) {
        List<String> out = new ArrayList<>(inputs.semanticNames);
        while (out.size() < inputs.attribBindings.size()) out.add("TEXCOORD" + out.size());
        return out;
    }

    private static List<int[]> buildInputElements(List<BackendRenderPipeline.CreateInfo.VertexBuffer> vbs,
                                                  List<BackendRenderPipeline.CreateInfo.AttribBinding> attribs) {
        int maxSlot = -1;
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : vbs) maxSlot = Math.max(maxSlot, vb.bufferSlot());
        int[] strides = new int[maxSlot + 1], rates = new int[maxSlot + 1];
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : vbs) {
            strides[vb.bufferSlot()] = vb.stride();
            rates[vb.bufferSlot()] = vb.stepRate();
        }
        List<int[]> elements = new ArrayList<>(attribs.size());
        for (BackendRenderPipeline.CreateInfo.AttribBinding ab : attribs) {
            int s = ab.bufferSlot();
            elements.add(new int[] {ab.location(), s, ab.format().ordinal(), ab.offset(),
                s >= 0 && s < strides.length ? strides[s] : 0, s >= 0 && s < rates.length ? rates[s] : 0});
        }
        return elements;
    }

    private static @Nullable String findDrawUniformName(List<BindGroupLayout.UniformDescription> uniforms) {
        String dynamic = null;
        for (BindGroupLayout.UniformDescription u : uniforms) {
            if ("ChunkSection".equals(u.name())) return "ChunkSection";
            if ("DynamicTransforms".equals(u.name())) dynamic = "DynamicTransforms";
        }
        return dynamic;
    }

    private static boolean isPositionField(FieldDecl f) {
        String lower = f.name.toLowerCase(Locale.ROOT);
        return lower.equals("pos") || lower.equals("position") || lower.contains("vaposition")
            || f.semantic.toUpperCase(Locale.ROOT).startsWith("POSITION");
    }
}
