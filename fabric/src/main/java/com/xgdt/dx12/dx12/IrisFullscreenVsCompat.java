package com.xgdt.dx12.dx12;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates a fullscreen-triangle HLSL vertex shader whose {@code VSOutput}
 * matches every semantic declared by a SPIRV-Cross {@code SPIRV_Cross_Input}
 * fragment input struct (including {@code TEXCOORD1..N} and matrix varyings).
 */
final class IrisFullscreenVsCompat {
    private static final Pattern PS_INPUT_STRUCT = Pattern.compile(
        "struct\\s+SPIRV_Cross_Input\\s*\\{([^}]*)\\}", Pattern.DOTALL);
    private static final Pattern FIELD_LINE = Pattern.compile(
        "^\\s*((?:(?:nointerpolation|noperspective|linear|centroid|sample)\\s+)*)"
            + "([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:\\s*"
            + "([A-Za-z_][A-Za-z0-9_]*)\\s*;\\s*$");

    private IrisFullscreenVsCompat() {
    }

    static String forFragment(String fallbackVs, String fragmentSource) {
        if (fragmentSource == null || fragmentSource.isEmpty()) {
            return fallbackVs;
        }
        Matcher m = PS_INPUT_STRUCT.matcher(fragmentSource);
        if (!m.find()) {
            return fallbackVs;
        }
        String body = m.group(1);
        List<String> fields = new ArrayList<>();
        String uv0Assign = null;
        for (String raw : body.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher fm = FIELD_LINE.matcher(line);
            if (!fm.matches()) {
                continue;
            }
            String quals = fm.group(1);
            String type = fm.group(2);
            String name = fm.group(3);
            String sem = fm.group(4);
            if (sem.equalsIgnoreCase("SV_Position") || sem.equalsIgnoreCase("SV_IsFrontFace")
                || sem.equalsIgnoreCase("SV_SampleIndex") || sem.equalsIgnoreCase("SV_PrimitiveID")
                || sem.equalsIgnoreCase("SV_Coverage")) {
                continue;
            }
            fields.add("    " + quals + type + " " + name + " : " + sem + ";");
            if (uv0Assign == null && sem.equalsIgnoreCase("TEXCOORD0")) {
                uv0Assign = switch (type) {
                    case "float2" -> "    output." + name + " = uv;";
                    case "float3" -> "    output." + name + " = float3(uv, 0.0);";
                    case "float4" -> "    output." + name + " = float4(uv, 0.0, 1.0);";
                    default -> null;
                };
            }
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append("struct VSOutput\n{\n");
        for (String f : fields) {
            sb.append(f).append('\n');
        }
        sb.append("    float4 position : SV_POSITION;\n");
        sb.append("};\n\n");
        sb.append("VSOutput main(uint vertexId : SV_VertexID)\n{\n");
        sb.append("    VSOutput output = (VSOutput)0;\n");
        sb.append("    float2 corner = float2((vertexId << 1) & 2, vertexId & 2);\n");
        sb.append("    float2 uv = float2(corner.x, 1.0 - corner.y);\n");
        sb.append("    output.position = float4(corner * 2.0 - 1.0, 0.0, 1.0);\n");
        if (uv0Assign != null) {
            sb.append(uv0Assign).append('\n');
        }
        sb.append("    return output;\n");
        sb.append("}\n");
        return sb.toString();
    }
}
