package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import java.util.List;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * Parses Iris {@code DRAWBUFFERS} / {@code RENDERTARGETS} directives, builds the shared
 * union MRT target table for RenderPearl passes (capped to 8 RTVs), remaps per-program
 * {@code SV_Target{k}} semantics onto union slots, and packs blend state bytes.
 */
@Environment(EnvType.CLIENT)
final class IrisGbufferTargets {
    static final int MAX_MRT = 8;
    static final int MAX_COLORTEX = 20;
    static final int[] DEFAULT_TARGETS = {0};

    private static final Pattern HEADER_PAT =
        Pattern.compile("//\\s*DX12_DRAWBUFFERS\\s*:\\s*([0-9,\\s]+)");
    private static final Pattern RT_COMMENT_PAT =
        Pattern.compile("/\\*\\s*RENDERTARGETS\\s*:\\s*([0-9,\\s]+)\\s*\\*/");
    private static final Pattern DB_COMMENT_PAT =
        Pattern.compile("/\\*\\s*DRAWBUFFERS\\s*:\\s*([0-9,\\s]+)\\s*\\*/");
    private static final Pattern OUTPUT_STRUCT_PAT =
        Pattern.compile("struct\\s+SPIRV_Cross_Output\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern OUTPUT_FIELD_PAT =
        Pattern.compile("([ \\t]*[A-Za-z0-9_]+\\s+([A-Za-z0-9_]+)\\s*:\\s*SV_Target([0-7])\\b\\s*;[ \\t]*\\r?\\n?)");
    private static final Pattern SV_TARGET_PAT =
        Pattern.compile("SV_Target([0-7])\\b");
    private static final Pattern VS_ATTRS_PAT = Pattern.compile("//\\s*DX12_VS_ATTRS\\s*:\\s*([^\\r\\n]+)");
    private static final Pattern FS_SAMPLERS_PAT = Pattern.compile("//\\s*DX12_FS_SAMPLERS\\s*:\\s*([^\\r\\n]+)");

    record RemappedFragment(String hlsl, int writeMask) {}

    private IrisGbufferTargets() {}

    static int[] parseDrawBuffers(@Nullable String fsHlsl) {
        if (fsHlsl == null || fsHlsl.isEmpty()) return DEFAULT_TARGETS;
        Matcher hm = HEADER_PAT.matcher(fsHlsl);
        if (hm.find()) return parseCommaSeparated(hm.group(1));
        Matcher rm = RT_COMMENT_PAT.matcher(fsHlsl);
        if (rm.find()) return parseCommaSeparated(rm.group(1));
        Matcher dm = DB_COMMENT_PAT.matcher(fsHlsl);
        if (dm.find()) {
            String raw = dm.group(1).trim();
            if (raw.indexOf(',') >= 0) return parseCommaSeparated(raw);
            return parseDigits(raw);
        }
        return DEFAULT_TARGETS;
    }

    private static int[] parseCommaSeparated(String raw) {
        int[] tmp = new int[MAX_MRT];
        int count = 0;
        for (String tok : raw.split("[,\\s]+")) {
            if (tok.isEmpty() || count >= MAX_MRT) continue;
            try {
                int v = Integer.parseInt(tok);
                if (v >= 0 && v < MAX_COLORTEX) tmp[count++] = v;
            } catch (NumberFormatException ignored) {}
        }
        return count == 0 ? DEFAULT_TARGETS : Arrays.copyOf(tmp, count);
    }

    private static int[] parseDigits(String raw) {
        int[] tmp = new int[MAX_MRT];
        int count = 0;
        for (int i = 0; i < raw.length() && count < MAX_MRT; i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') tmp[count++] = c - '0';
        }
        return count == 0 ? DEFAULT_TARGETS : Arrays.copyOf(tmp, count);
    }

    static int[] computeUnionTargets(Map<String, int[]> programDrawBuffers, int allocatedCount) {
        if (allocatedCount <= 0) return new int[0];
        TreeSet<Integer> unique = new TreeSet<>();
        for (int[] dbs : programDrawBuffers.values()) { if (dbs == null) continue; for (int idx : dbs) if (idx >= 0 && idx < allocatedCount) unique.add(idx); }
        if (unique.isEmpty()) return new int[] {0};
        int count = Math.min(MAX_MRT, unique.size()), out = 0;
        int[] union = new int[count];
        for (int idx : unique) { if (out >= count) break; union[out++] = idx; }
        return union;
    }

    static long[] selectHandles(int[] unionTargets, long[] allHandles) {
        long[] out = new long[unionTargets.length];
        for (int i = 0; i < unionTargets.length; i++) { int idx = unionTargets[i]; out[i] = (idx >= 0 && idx < allHandles.length) ? allHandles[idx] : allHandles[0]; }
        return out;
    }

    static int[] selectFormats(int[] unionTargets, int[] allFormats) {
        int[] out = new int[unionTargets.length];
        for (int i = 0; i < unionTargets.length; i++) { int idx = unionTargets[i]; out[i] = (idx >= 0 && idx < allFormats.length) ? allFormats[idx] : allFormats[0]; }
        return out;
    }

    static int maxRequiredTargets(Map<String, int[]> programDrawBuffers) {
        int max = -1;
        for (int[] dbs : programDrawBuffers.values()) { if (dbs == null) continue; for (int idx : dbs) if (idx > max && idx < MAX_COLORTEX) max = idx; }
        return max + 1;
    }

    static int findSlot(int[] unionTargets, int colortexIdx) {
        for (int i = 0; i < unionTargets.length; i++) if (unionTargets[i] == colortexIdx) return i;
        return -1;
    }

    /**
     * Rewrites {@code SV_Target{k}} inside the fragment shader output struct to its
     * slot inside {@code unionTargets} using {@code programDrawBuffers}, returning the
     * resulting HLSL and union-slot write mask.
     */
    static RemappedFragment remapFragmentTargets(
            String psHlsl, @Nullable int[] programDrawBuffers, @Nullable int[] unionTargets) {
        if (unionTargets == null || unionTargets.length == 0) {
            return new RemappedFragment(psHlsl, detectRawWriteMask(psHlsl));
        }
        int[] dbs = (programDrawBuffers != null && programDrawBuffers.length > 0)
            ? programDrawBuffers : DEFAULT_TARGETS;
        Matcher outStruct = OUTPUT_STRUCT_PAT.matcher(psHlsl);
        if (outStruct.find()) {
            Set<String> dropped = new LinkedHashSet<>();
            RemappedFragment inner = rewriteStructTargets(outStruct.group(1), dbs, unionTargets, dropped);
            String after = psHlsl.substring(outStruct.end(1));
            for (String field : dropped) {
                Pattern assignPat = Pattern.compile("\\b[A-Za-z0-9_]+\\." + Pattern.quote(field) + "\\s*=");
                after = assignPat.matcher(after).replaceAll("float4 _dx12_drop_" + field + " =");
            }
            String patched = psHlsl.substring(0, outStruct.start(1)) + inner.hlsl() + after;
            return new RemappedFragment(patched, inner.writeMask());
        }
        return rewriteTargetsInRange(psHlsl, dbs, unionTargets);
    }

    private static RemappedFragment rewriteStructTargets(
            String body, int[] dbs, int[] unionTargets, Set<String> droppedOut) {
        Matcher m = OUTPUT_FIELD_PAT.matcher(body);
        StringBuffer sb = new StringBuffer();
        Set<Integer> usedSlots = new HashSet<>();
        int mask = 0;
        while (m.find()) {
            String fullDecl = m.group(1);
            String fieldName = m.group(2);
            int k = m.group(3).charAt(0) - '0';
            int unionSlot = k < dbs.length ? findSlot(unionTargets, dbs[k]) : -1;
            if (unionSlot >= 0 && unionSlot < MAX_MRT && usedSlots.add(unionSlot)) {
                mask |= (1 << unionSlot);
                String rewritten = SV_TARGET_PAT.matcher(fullDecl).replaceFirst("SV_Target" + unionSlot);
                m.appendReplacement(sb, Matcher.quoteReplacement(rewritten));
            } else {
                droppedOut.add(fieldName);
                m.appendReplacement(sb, "");
            }
        }
        m.appendTail(sb);
        return new RemappedFragment(sb.toString(), mask);
    }

    private static RemappedFragment rewriteTargetsInRange(String src, int[] dbs, int[] unionTargets) {
        Matcher m = SV_TARGET_PAT.matcher(src);
        StringBuffer sb = new StringBuffer();
        Set<Integer> usedSlots = new HashSet<>();
        int mask = 0;
        while (m.find()) {
            int k = m.group(1).charAt(0) - '0';
            int unionSlot = k < dbs.length ? findSlot(unionTargets, dbs[k]) : -1;
            if (unionSlot >= 0 && unionSlot < MAX_MRT && usedSlots.add(unionSlot)) {
                mask |= (1 << unionSlot);
                m.appendReplacement(sb, "SV_Target" + unionSlot);
            } else {
                m.appendReplacement(sb, "");
            }
        }
        m.appendTail(sb);
        return new RemappedFragment(sb.toString(), mask);
    }

    private static int detectRawWriteMask(String psHlsl) {
        Matcher outStruct = OUTPUT_STRUCT_PAT.matcher(psHlsl);
        Matcher m = SV_TARGET_PAT.matcher(outStruct.find() ? outStruct.group(1) : psHlsl);
        int mask = 0;
        while (m.find()) mask |= (1 << (m.group(1).charAt(0) - '0'));
        return mask == 0 ? 1 : mask;
    }

    static void writeColorTargetDesc(ByteBuffer desc, int format, boolean written, @Nullable ColorTargetState vanillaColor0) {
        writeColorTargetDesc(desc, format, written, true, vanillaColor0);
    }

    static void writeColorTargetDesc(ByteBuffer desc, int format, boolean written,
                                     boolean allowBlend, @Nullable ColorTargetState vanillaColor0) {
        desc.putInt(format);
        desc.put((byte) (written ? 0x0F : 0x00));
        if (written && allowBlend && vanillaColor0 != null && vanillaColor0.blendFunction().isPresent()) {
            BlendFunction blend = vanillaColor0.blendFunction().get();
            desc.put((byte) 1);
            desc.put((byte) blend.color().sourceFactor().ordinal());
            desc.put((byte) blend.color().destFactor().ordinal());
            desc.put((byte) blend.color().op().ordinal());
            desc.put((byte) blend.alpha().sourceFactor().ordinal());
            desc.put((byte) blend.alpha().destFactor().ordinal());
            desc.put((byte) blend.alpha().op().ordinal());
        } else {
            for (int b = 0; b < 7; b++) desc.put((byte) 0);
        }
    }

    static void indexPackGbuffers(ShaderPack pack, Map<String, String> fragOut,
                                  Map<String, String> vertOut, Map<String, int[]> drawBuffersOut) {
        for (String program : IrisGbufferProgramMap.CORE_PROGRAMS) {
            loadVirtualHlsl(pack, program, "shaders/iris_generated/" + program + ".fs.hlsl", fragOut);
            loadVirtualHlsl(pack, program, "shaders/iris_generated/" + program + ".vs.hlsl", vertOut);
        }
        for (ShaderPackManifest.Pass pass : pack.manifest().passes()) {
            if (pass.enabled() && pass.name() != null && pass.name().startsWith("gbuffers_")) {
                loadVirtualHlsl(pack, pass.name(), pass.fragment(), fragOut);
                loadVirtualHlsl(pack, pass.name(), pass.vertex(), vertOut);
            }
        }
        drawBuffersOut.clear();
        for (Map.Entry<String, String> e : fragOut.entrySet()) {
            drawBuffersOut.put(e.getKey(), parseDrawBuffers(e.getValue()));
        }
    }

    private static void loadVirtualHlsl(ShaderPack pack, String program, String path, Map<String, String> target) {
        if (path == null) return;
        if (pack.irisData() != null) {
            String irisHlsl = pack.irisData().gbufferHlsl().get(path);
            if (irisHlsl != null && !irisHlsl.isEmpty()) { target.putIfAbsent(program, irisHlsl); return; }
        }
        if (!pack.isVirtual(path)) return;
        try {
            String hlsl = pack.readText(path);
            if (hlsl != null && !hlsl.isEmpty()) target.putIfAbsent(program, hlsl);
        } catch (IOException ignored) {}
    }

    static @Nullable GpuBufferSlice resolveUniformSlice(
            @Nullable String name, @Nullable Dx12CompiledRenderPipeline pipeline,
            RenderPassBindings bindings, boolean usingIndex, @Nullable RenderPassIndexBindings indexBindings) {
        if (name == null) return null;
        GpuBufferSlice s = (usingIndex && indexBindings != null) ? indexBindings.getUniformByName(pipeline, name) : null;
        return s != null ? s : bindings.getUniform(name);
    }

    static @Nullable Dx12GpuTextureView resolveTexView(
            String name, @Nullable Dx12CompiledRenderPipeline pipeline,
            RenderPassBindings bindings, boolean usingIndex, @Nullable RenderPassIndexBindings indexBindings) {
        Dx12GpuTextureView v = (usingIndex && indexBindings != null) ? indexBindings.getTextureViewByName(pipeline, name) : null;
        return v != null ? v : bindings.getTextureView(name);
    }

    static String formatKey(@Nullable int[] formats) {
        if (formats == null || formats.length == 0) return "";
        StringBuilder sb = new StringBuilder(formats.length * 4);
        for (int i = 0; i < formats.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(formats[i]);
        }
        return sb.toString();
    }

    static Map<Integer, String> parseVsAttrs(@Nullable String vsHlsl) { return parseIndexMap(vsHlsl, VS_ATTRS_PAT); }
    static Map<Integer, String> parseFsSamplers(@Nullable String fsHlsl) { return parseIndexMap(fsHlsl, FS_SAMPLERS_PAT); }
    static Map<Integer, Integer> parseFxTexRegs(@Nullable String fsHlsl) {
        Map<Integer, String> samplers = parseFsSamplers(fsHlsl);
        if (samplers.isEmpty()) return Map.of();
        Map<Integer, Integer> out = null;
        for (Map.Entry<Integer, String> e : samplers.entrySet()) {
            int fx = parseFxSlotIndex(e.getValue());
            if (fx >= 0) { if (out == null) out = new LinkedHashMap<>(); out.put(e.getKey(), fx); }
        }
        return out == null ? Map.of() : out;
    }
    static int parseFxSlotIndex(String l) {
        if (l.startsWith("colortex")) { try { int i = Integer.parseInt(l.substring(8)); return (i >= 0 && i < MAX_COLORTEX) ? i : -1; } catch (NumberFormatException ignored) { return -1; } }
        if (l.startsWith("gaux") && l.length() == 5) { char c = l.charAt(4); return (c >= '1' && c <= '4') ? (3 + (c - '0')) : -1; }
        return switch (l) { case "gcolor" -> 0; case "gdepth" -> 1; case "gnormal" -> 2; case "composite" -> 3; default -> -1; };
    }
    private static Map<Integer, String> parseIndexMap(@Nullable String hlsl, Pattern pat) {
        if (hlsl == null || hlsl.isEmpty()) return Map.of();
        Matcher m = pat.matcher(hlsl);
        if (!m.find()) return Map.of();
        Map<Integer, String> out = new LinkedHashMap<>();
        for (String entry : m.group(1).split(",")) {
            int eq = entry.indexOf('=');
            if (eq <= 0 || eq + 1 >= entry.length()) continue;
            try { int idx = Integer.parseInt(entry.substring(0, eq).trim()); String val = entry.substring(eq + 1).trim().toLowerCase(Locale.ROOT); if (idx >= 0 && !val.isEmpty()) out.put(idx, val); } catch (NumberFormatException ignored) {}
        }
        return out;
    }
    static int parseTexcoordIndex(String semantic) { String up = semantic.toUpperCase(Locale.ROOT); if (!up.startsWith("TEXCOORD")) return -1; try { return Integer.parseInt(up.substring(8)); } catch (NumberFormatException e) { return -1; } }
    static boolean isSampler0Name(String l) { return l.equals("gtexture") || l.equals("tex") || l.equals("texture") || l.equals("diffuse") || l.equals("sampler0"); }
    static boolean isSampler2Name(String l) { return l.equals("lightmap") || l.equals("lightmaptex") || l.equals("lm") || l.equals("sampler2"); }

    static boolean isNoiseName(String l) { return l.equals("noisetex") || l.equals("noise") || l.equals("noisetexture") || l.equals("gnoisetex"); }
    static boolean isNormalName(String l) { return l.equals("normals") || l.equals("normal") || l.equals("gnormals") || l.equals("normaltex") || l.equals("normalmap"); }
    static boolean isSpecularName(String l) { return l.equals("specular") || l.equals("speculartex") || l.equals("specularmap"); }
    static boolean isBlackFallbackName(String l) {
        return l.startsWith("shadowcolor") || l.startsWith("lighttex") || l.equals("voxel_sampler") || l.startsWith("floodfill_")
            || l.startsWith("wsr_") || l.equals("puddle_sampler") || l.equals("playeratlas_sampler") || l.equals("radiosity_indirect") || l.equals("debug_sampler");
    }

    static @Nullable GpuFormat formatForSlot(List<BackendRenderPipeline.CreateInfo.AttribBinding> attribs, int loc) {
        for (var ab : attribs) if (ab.location() == loc) return ab.format();
        return null;
    }

    static String inputTypeForSlot(List<BackendRenderPipeline.CreateInfo.AttribBinding> attribs, int loc, String sem) {
        var fmt = formatForSlot(attribs, loc);
        if (fmt == null) return (sem.toUpperCase(Locale.ROOT).startsWith("POSITION") || sem.toUpperCase(Locale.ROOT).startsWith("NORMAL")) ? "float3" : "float4";
        return switch (fmt) { case RGB32_FLOAT -> "float3"; case RG32_FLOAT -> "float2"; case RG16_SINT -> "int2"; case RGB32_SINT -> "int3"; case R32_FLOAT -> "float"; default -> "float4"; };
    }

    static String castExpr(String expr, String srcType, String dstType, String wFill) {
        boolean srcInt = srcType.startsWith("int") || srcType.startsWith("uint");
        int n = srcType.endsWith("4") ? 4 : (srcType.endsWith("3") ? 3 : (srcType.endsWith("2") ? 2 : 1));
        if (dstType.equals("float4")) return n == 4 ? "float4(" + expr + ".xyzw)" : (n == 3 ? "float4(" + (srcInt ? "float3(" + expr + ".xyz)" : expr + ".xyz") + ", " + wFill + ")" : (n == 2 ? "float4(" + (srcInt ? "float2(" + expr + ".xy)" : expr + ".xy") + ", 0.0, " + wFill + ")" : "float4((float)(" + expr + "), 0.0, 0.0, " + wFill + ")"));
        if (dstType.equals("float3")) return n >= 3 ? "float3(" + expr + ".xyz)" : (n == 2 ? "float3(" + (srcInt ? "float2(" + expr + ".xy)" : expr + ".xy") + ", 0.0)" : "float3((float)(" + expr + "), 0.0, 0.0)");
        if (dstType.equals("float2")) return n >= 2 ? "float2(" + expr + ".xy)" : "float2((float)(" + expr + "), 0.0)";
        if (dstType.equals("int4")) return n == 4 ? "int4(" + expr + ".xyzw)" : (n == 2 ? "int4(" + expr + ".xy, 0, 0)" : "((" + dstType + ")(" + expr + "))");
        if (dstType.equals("int2") || dstType.equals("uint2")) return n >= 2 ? dstType + "(" + expr + ".xy)" : dstType + "((" + (dstType.startsWith("u") ? "uint" : "int") + ")(" + expr + "), 0)";
        return "((" + dstType + ")(" + expr + "))";
    }
}
