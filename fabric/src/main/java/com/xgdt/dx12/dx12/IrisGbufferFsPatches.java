package com.xgdt.dx12.dx12;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Targeted HLSL patches for adapted Iris {@code gbuffers_*} programs: cutout alpha discard,
 * {@code ddx}/{@code ddy} flat face normals for normal-less {@code BLOCK} geometry,
 * depth/shadow sampler classification, and primary MRT blend-slot selection.
 */
@Environment(EnvType.CLIENT)
final class IrisGbufferFsPatches {
    private static final Pattern DISCARD_WORD_PAT = Pattern.compile("\\bdiscard\\b");
    private static final Pattern INPUT_STRUCT_PAT = Pattern.compile("struct\\s+SPIRV_Cross_Input\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern OUTPUT_STRUCT_PAT = Pattern.compile("struct\\s+SPIRV_Cross_Output\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern TEXCOORD_DECL_PAT = Pattern.compile(
        "^\\s*(?:(?:nointerpolation|linear|centroid|noperspective|sample)\\s+)*([A-Za-z0-9_]+)\\s+([A-Za-z0-9_]+)\\s*:\\s*TEXCOORD(\\d+)\\s*;\\s*$");
    private static final Pattern T0_TEX_PAT = Pattern.compile("Texture2D(?:<[^>]+>)?\\s+([A-Za-z0-9_]+)\\s*:\\s*register\\s*\\(\\s*t0\\s*\\)");
    private static final Pattern S0_SMP_PAT = Pattern.compile("SamplerState\\s+([A-Za-z0-9_]+)\\s*:\\s*register\\s*\\(\\s*s0\\s*\\)");
    private static final Pattern PS_MAIN_PAT = Pattern.compile("(SPIRV_Cross_Output\\s+main\\s*\\(\\s*SPIRV_Cross_Input\\s+stage_input\\s*\\)\\s*\\{)");
    private static final Pattern MV_FIELD_PAT = Pattern.compile("(?:row_major\\s+)?float4x4\\s+([A-Za-z0-9_]+)\\s*:\\s*packoffset\\s*\\(\\s*c0\\s*\\)\\s*;");
    private static final Pattern CBUFFER_B0_PAT = Pattern.compile("cbuffer\\s+IrisUniforms\\s*:\\s*register\\s*\\(\\s*b0\\s*\\)\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern SV_FIELD_PAT = Pattern.compile("(?m)^[^\\r\\n]*:\\s*SV_[A-Za-z0-9_]+\\s*;");

    private IrisGbufferFsPatches() {}

    static boolean isDepth1Name(String l) {
        return l.equals("depthtex1") || l.equals("depthtex2") || l.equals("gdepthtex1")
            || l.equals("depthtex0") || l.equals("gdepthtex0");
    }

    static boolean isShadowDepthName(String l) {
        return l.equals("shadowtex0") || l.equals("shadowtex1") || l.equals("shadowtex");
    }

    static boolean needsCutoutDiscard(@Nullable String pipelineName, String fsHlsl) {
        return pipelineName != null && pipelineName.toLowerCase(Locale.ROOT).contains("cutout")
            && !DISCARD_WORD_PAT.matcher(fsHlsl).find();
    }

    /** Returns the union slot eligible for alpha blending ({@code colortex0}, or {@code colortex1} if absent). */
    static int resolvePrimaryBlendSlot(@Nullable int[] unionTargets) {
        if (unionTargets == null || unionTargets.length == 0) return 0;
        int slot = IrisGbufferTargets.findSlot(unionTargets, 0);
        if (slot >= 0) return slot;
        slot = IrisGbufferTargets.findSlot(unionTargets, 1);
        return slot >= 0 ? slot : 0;
    }

    static void classifySamplers(Map<Integer, String> fsSamplers,
                                 Set<Integer> s0Regs, Set<Integer> s2Regs,
                                 Set<Integer> nRegs, Set<Integer> nmRegs,
                                 Set<Integer> bRegs, Set<Integer> zRegs,
                                 Set<Integer> d1Regs, Set<Integer> shRegs) {
        if (fsSamplers.isEmpty()) { s0Regs.add(0); s2Regs.add(1); return; }
        for (Map.Entry<Integer, String> e : fsSamplers.entrySet()) {
            String n = e.getValue();
            int k = e.getKey();
            if (IrisGbufferTargets.isSampler0Name(n)) s0Regs.add(k);
            else if (IrisGbufferTargets.isSampler2Name(n)) s2Regs.add(k);
            else if (isDepth1Name(n)) d1Regs.add(k);
            else if (isShadowDepthName(n)) shRegs.add(k);
            else if (IrisGbufferTargets.isNoiseName(n)) nRegs.add(k);
            else if (IrisGbufferTargets.isNormalName(n)) nmRegs.add(k);
            else if (IrisGbufferTargets.isSpecularName(n)) zRegs.add(k);
            else if (IrisGbufferTargets.isBlackFallbackName(n)) bRegs.add(k);
        }
    }

    static String[] applyGeometryPatches(@Nullable String pipelineName, String origIrisVs,
                                         String adaptedVs, String alignedPs,
                                         Map<Integer, String> vsAttrs,
                                         Map<String, String> roleMap, Map<String, String> typeMap,
                                         boolean hasNormalAttr, @Nullable String posOffsetExpr) {
        String[] cur = {adaptedVs, alignedPs};
        if (needsCutoutDiscard(pipelineName, cur[1])) {
            String uv0Var = roleMap.get("uv0");
            cur = injectCutoutDiscard(cur[0], cur[1], uv0Var, typeMap.getOrDefault(uv0Var, "float2"));
        }
        if (!hasNormalAttr && vsAttrs.containsValue("normal")) {
            String posVar = roleMap.get("position");
            cur = injectFlatFaceNormal(origIrisVs, cur[0], cur[1], vsAttrs,
                posVar, typeMap.getOrDefault(posVar, "float3"), posOffsetExpr);
        }
        return cur;
    }

    /** Injects early {@code if (tex0.Sample(smp0, uv0).a < 0.1f) discard;} when cutout FS lacks {@code discard}. */
    static String[] injectCutoutDiscard(String adaptedVs, String alignedPs, @Nullable String uv0Var, String uv0Type) {
        if (uv0Var == null) return new String[] {adaptedVs, alignedPs};
        Matcher t0 = T0_TEX_PAT.matcher(alignedPs), s0 = S0_SMP_PAT.matcher(alignedPs);
        if (!t0.find() || !s0.find()) return new String[] {adaptedVs, alignedPs};
        int slot = Math.max(maxTexcoordSlot(adaptedVs, OUTPUT_STRUCT_PAT), maxTexcoordSlot(alignedPs, INPUT_STRUCT_PAT)) + 1;
        if (slot < 0 || slot >= 31) return new String[] {adaptedVs, alignedPs};
        String uvExpr = IrisGbufferTargets.castExpr("stage_input." + uv0Var, uv0Type, "float2", "0.0");
        String field = "    float2 _dx12_cutoutUv : TEXCOORD" + slot + ";\n";
        String patchedVs = insertBeforeReturn(appendStructField(adaptedVs, OUTPUT_STRUCT_PAT, field),
            "    stage_output._dx12_cutoutUv = " + uvExpr + ";\n");
        String test = "\n    float _dx12_aTest = " + t0.group(1) + ".Sample(" + s0.group(1)
            + ", stage_input._dx12_cutoutUv).a;\n    if (_dx12_aTest < 0.1f) discard;\n";
        String patchedPs = insertAtPsMainStart(appendStructField(alignedPs, INPUT_STRUCT_PAT, field), test);
        return (patchedVs == null || patchedPs == null) ? new String[] {adaptedVs, alignedPs} : new String[] {patchedVs, patchedPs};
    }

    /** Derives view-space flat face normals via {@code ddx}/{@code ddy} for normal-less {@code BLOCK} vertices. */
    static String[] injectFlatFaceNormal(String origIrisVs, String adaptedVs, String alignedPs,
                                         Map<Integer, String> vsAttrs, @Nullable String posVar,
                                         String posType, @Nullable String posOffsetExpr) {
        if (posVar == null || !vsAttrs.containsValue("normal")) return new String[] {adaptedVs, alignedPs};
        String fsNormField = findDirectNormalFsField(origIrisVs, alignedPs, vsAttrs);
        String mvField = findMvField(adaptedVs);
        if (fsNormField == null || mvField == null || alignedPs.indexOf("frag_main();") < 0) return new String[] {adaptedVs, alignedPs};
        int slot = Math.max(maxTexcoordSlot(adaptedVs, OUTPUT_STRUCT_PAT), maxTexcoordSlot(alignedPs, INPUT_STRUCT_PAT)) + 1;
        if (slot < 0 || slot >= 31) return new String[] {adaptedVs, alignedPs};
        String field = "    float3 _dx12_flatPos : TEXCOORD" + slot + ";\n";
        String basePos = IrisGbufferTargets.castExpr("stage_input." + posVar, posType, "float3", "0.0");
        String worldPos = posOffsetExpr != null ? "(" + basePos + " + " + posOffsetExpr + ")" : basePos;
        String patchedVs = insertBeforeReturn(appendStructField(adaptedVs, OUTPUT_STRUCT_PAT, field),
            "    stage_output._dx12_flatPos = mul(float4(" + worldPos + ", 1.0f), " + mvField + ").xyz;\n");
        String patchedPs = appendStructField(alignedPs, INPUT_STRUCT_PAT, field);
        if (patchedVs == null || patchedPs == null) return new String[] {adaptedVs, alignedPs};
        int idx = patchedPs.indexOf("frag_main();");
        if (idx < 0) return new String[] {adaptedVs, alignedPs};
        String normPatch = "float3 _dx12_faceRaw = cross(ddx(stage_input._dx12_flatPos), ddy(stage_input._dx12_flatPos));\n"
            + "    float _dx12_faceLen2 = dot(_dx12_faceRaw, _dx12_faceRaw);\n"
            + "    if (_dx12_faceLen2 > 1e-12f) {\n"
            + "        float3 _dx12_faceV = _dx12_faceRaw * rsqrt(_dx12_faceLen2);\n"
            + "        if (dot(_dx12_faceV, -stage_input._dx12_flatPos) < 0.0f) _dx12_faceV = -_dx12_faceV;\n"
            + "        " + fsNormField + " = _dx12_faceV;\n"
            + "    }\n    ";
        return new String[] {patchedVs, patchedPs.substring(0, idx) + normPatch + patchedPs.substring(idx)};
    }

    private static @Nullable String findDirectNormalFsField(String origVs, String alignedPs, Map<Integer, String> vsAttrs) {
        int normSlot = -1;
        for (Map.Entry<Integer, String> e : vsAttrs.entrySet()) if ("normal".equals(e.getValue())) { normSlot = e.getKey(); break; }
        if (normSlot < 0) return null;
        String nIn = findStructFieldByTexcoord(origVs, INPUT_STRUCT_PAT, normSlot, null);
        if (nIn == null) return null;
        Matcher assign = Pattern.compile("(?m)^\\s*([A-Za-z0-9_]+)\\s*=\\s*normalize\\s*\\(\\s*mul\\s*\\(\\s*"
            + Pattern.quote(nIn) + "\\b").matcher(origVs);
        if (!assign.find()) return null;
        int outSlot = findTexcoordForField(origVs, OUTPUT_STRUCT_PAT, assign.group(1), "float3");
        return outSlot < 0 ? null : findStructFieldByTexcoord(alignedPs, INPUT_STRUCT_PAT, outSlot, "float3");
    }

    private static @Nullable String findStructFieldByTexcoord(String hlsl, Pattern structPat, int targetSlot, @Nullable String reqType) {
        Matcher sm = structPat.matcher(hlsl);
        if (!sm.find()) return null;
        for (String line : sm.group(1).split("\\r?\\n")) {
            Matcher fm = TEXCOORD_DECL_PAT.matcher(line);
            if (!fm.matches() || Integer.parseInt(fm.group(3)) != targetSlot) continue;
            if ((reqType != null && !reqType.equals(fm.group(1))) || line.contains("nointerpolation")) return null;
            return fm.group(2);
        }
        return null;
    }

    private static int findTexcoordForField(String hlsl, Pattern structPat, String fieldName, String reqType) {
        Matcher sm = structPat.matcher(hlsl);
        if (!sm.find()) return -1;
        for (String line : sm.group(1).split("\\r?\\n")) {
            Matcher fm = TEXCOORD_DECL_PAT.matcher(line);
            if (fm.matches() && reqType.equals(fm.group(1)) && fieldName.equals(fm.group(2)) && !line.contains("nointerpolation"))
                return Integer.parseInt(fm.group(3));
        }
        return -1;
    }

    private static int maxTexcoordSlot(String hlsl, Pattern structPat) {
        Matcher sm = structPat.matcher(hlsl);
        if (!sm.find()) return -1;
        int max = -1;
        for (String line : sm.group(1).split("\\r?\\n")) {
            Matcher fm = TEXCOORD_DECL_PAT.matcher(line);
            if (!fm.matches()) continue;
            String t = fm.group(1);
            int span = t.endsWith("4x4") ? 4 : (t.endsWith("3x3") ? 3 : (t.endsWith("2x2") ? 2 : 1));
            int end = Integer.parseInt(fm.group(3)) + span - 1;
            if (end > max) max = end;
        }
        return max;
    }

    private static @Nullable String findMvField(String vsHlsl) {
        Matcher b0 = CBUFFER_B0_PAT.matcher(vsHlsl);
        if (!b0.find()) return null;
        Matcher mv = MV_FIELD_PAT.matcher(b0.group(1));
        return mv.find() ? mv.group(1) : null;
    }

    private static @Nullable String appendStructField(String hlsl, Pattern structPat, String fieldLine) {
        Matcher sm = structPat.matcher(hlsl);
        if (!sm.find()) return null;
        Matcher sv = SV_FIELD_PAT.matcher(sm.group(1));
        int pos = sv.find() ? sm.start(1) + sv.start() : sm.end(1);
        return hlsl.substring(0, pos) + fieldLine + hlsl.substring(pos);
    }

    private static @Nullable String insertBeforeReturn(@Nullable String hlsl, String stmt) {
        if (hlsl == null) return null;
        int retIdx = hlsl.lastIndexOf("return stage_output;");
        if (retIdx < 0) retIdx = hlsl.lastIndexOf("return o;");
        return retIdx < 0 ? null : hlsl.substring(0, retIdx) + stmt + hlsl.substring(retIdx);
    }

    private static @Nullable String insertAtPsMainStart(@Nullable String hlsl, String stmt) {
        if (hlsl == null) return null;
        Matcher m = PS_MAIN_PAT.matcher(hlsl);
        return !m.find() ? null : hlsl.substring(0, m.end()) + stmt + hlsl.substring(m.end());
    }
}
