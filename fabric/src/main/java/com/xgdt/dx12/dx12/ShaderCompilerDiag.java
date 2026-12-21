package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Diagnostic HLSL overrides and shader dump helpers extracted from {@link Dx12ShaderCompiler}.
 */
@Environment(EnvType.CLIENT)
final class ShaderCompilerDiag {
    // P20 诊断：所有 pipeline 强制输出纯绿色，区分"管线问题"vs"数据问题"。
    // 默认关闭（DX12_DIAG_GREEN=1 开启），避免正常游戏时闪绿屏。
    private static final boolean DIAG_GREEN = "1".equals(System.getenv("DX12_DIAG_GREEN"));
    // 诊断白色输出：验证管线通路（尤其 mojang_logo 管线）。
    // DX12_DIAG_WHITE=1 强制 fragment shader 输出纯白色，屏幕变白=管线通，仍红=纹理/上传问题。
    private static final boolean DIAG_WHITE = "1".equals(System.getenv("DX12_DIAG_WHITE"));
    // 诊断恒定中灰输出：只替换含 "terrain" 的管线 fragment 输出为恒定灰度。
    // 若截图中地形像素≈该灰度 → present/后期链路线性正确，变暗来自光照采样
    // （UV2/lightmap 乘积）；若显著低于该灰度 → 主世界 RT→屏幕链路系统性压暗。
    // 触发方式（任一）：
    //   1) 环境变量 DX12_DIAG_GRAY=0.5（0.0-1.0）；
    //   2) 在游戏运行目录（instance 根目录）创建空文件 dx12_diag_gray.flag（固定 0.5）。
    private static final String GRAY_FLAG_NAME = "dx12_diag_gray.flag";
    private static final float DIAG_GRAY;
    private static final String DIAG_GRAY_SRC;
    static {
        float f = -1.0f;
        String src = null;
        String env = System.getenv("DX12_DIAG_GRAY");
        if (env != null) {
            try {
                float v = Float.parseFloat(env.trim());
                if (v >= 0.0f && v <= 1.0f) { f = v; src = "env"; }
            } catch (NumberFormatException ignored) { }
        }
        if (f < 0.0f && new java.io.File(GRAY_FLAG_NAME).exists()) { f = 0.5f; src = "file"; }
        DIAG_GRAY = f;
        DIAG_GRAY_SRC = src;
    }

    // 光照贴图"全白"探针：把 Lightmap 更新 pass（pipeline/lightmap，每帧用 core/lightmap
    // 片段把光照状态画进 16×16 Lightmap 纹理）的 fragment 输出强制为常量白 → Lightmap
    // 内容整张变白 → 地形/方块采样的光照项恒等于 1.0，同时保留真实方块纹理与顶点色。
    // 若画面明显变亮 → 变暗来自光照乘积（lightmap 采样值 × UV2）；若仍偏暗 → 问题在
    // 更早链路（纹理/基色/上传）。触发方式（任一）：
    //   1) 环境变量 DX12_DIAG_WHITE_LIGHT=1；
    //   2) 在游戏运行目录（instance 根目录）创建空文件 dx12_diag_whitelight.flag。
    private static final String WHITE_LIGHT_FLAG_NAME = "dx12_diag_whitelight.flag";
    private static final boolean DIAG_WHITE_LIGHT;
    private static final String DIAG_WHITE_LIGHT_SRC;
    static {
        boolean on = false;
        String src = null;
        if ("1".equals(System.getenv("DX12_DIAG_WHITE_LIGHT"))) { on = true; src = "env"; }
        if (!on && new java.io.File(WHITE_LIGHT_FLAG_NAME).exists()) { on = true; src = "file"; }
        DIAG_WHITE_LIGHT = on;
        DIAG_WHITE_LIGHT_SRC = src;
    }

    // 诊断 dump：把 terrain 管线最终 HLSL（含 UV2 光照采样表达式）写到游戏运行目录，
    // 便于定位"光照乘积变暗"是 UV2 换算错还是采样坐标错。触发：运行目录存在
    // 空文件 dx12_diag_dumpshader.flag。每个管线只 dump 一次，文件名 = 管线末段 + _frag/_vert.hlsl。
    private static final String DUMP_SHADER_FLAG_NAME = "dx12_diag_dumpshader.flag";
    private static final boolean DIAG_DUMP_SHADER = new java.io.File(DUMP_SHADER_FLAG_NAME).exists();
    private static final java.util.Set<String> gDumpedTerrainShaders = new java.util.HashSet<>();

    // UV2 可视化探针：把 terrain 顶点着色器里的
    //   vertexColor = Color * sample_lightmap(Sampler2, ..., UV2)
    // 替换为直接输出 UV2 数值（除以 240 归一化）→ 画面亮度直接反映 UV2 真实取值：
    // 太阳直射面接近亮橙(≈1.0) 说明 UV2 确为 0..240；若整体发黑/很暗，说明 UV2
    // 数据范围或解码不对（如实际是 0..15 的光照级而非 ×16）。触发：运行目录存在
    // 空文件 dx12_diag_uv2viz.flag。
    private static final String UV2_VIZ_FLAG_NAME = "dx12_diag_uv2viz.flag";
    private static final boolean DIAG_UV2_VIZ = new java.io.File(UV2_VIZ_FLAG_NAME).exists();

    // Lightmap 可视化探针：terrain 顶点着色器不乘以顶点色，而是把 sample_lightmap(...)
    // 对 Sampler2 的"原始采样结果"直接当作 vertexColor 输出 → 画面颜色 = terrain 在
    // draw 时真正读到的光贴图纹素值。判读：向阳顶面若亮（接近白/暖）说明内容与绑定都
    // 正常，变暗在更下游；若大片暗 → 地形实际采样到的 16×16 内容本身是暗的/绑定错了。
    // 触发：运行目录存在空文件 dx12_diag_lightmapviz.flag。
    private static final String LIGHTMAP_VIZ_FLAG_NAME = "dx12_diag_lightmapviz.flag";
    private static final boolean DIAG_LIGHTMAP_VIZ = new java.io.File(LIGHTMAP_VIZ_FLAG_NAME).exists();

    private static final boolean ANY_DIAG_OVERRIDE = detectAnyDiagOverride();

    private ShaderCompilerDiag() {
    }

    private static boolean detectAnyDiagOverride() {
        if (DIAG_GREEN || DIAG_WHITE || DIAG_GRAY >= 0.0f || DIAG_WHITE_LIGHT
            || DIAG_UV2_VIZ || DIAG_LIGHTMAP_VIZ) {
            return true;
        }
        for (java.util.Map.Entry<String, String> entry : System.getenv().entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith("DX12_DIAG_") && "1".equals(entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    static boolean hasAnyDiagOverride() {
        return ANY_DIAG_OVERRIDE;
    }

    static boolean isDiagGreen() {
        return DIAG_GREEN;
    }

    static boolean isDiagWhite() {
        return DIAG_WHITE;
    }

    /**
     * Applies diagnostic HLSL overrides and dumps; returns {@code {vertexHlsl, fragmentHlsl}}.
     */
    static String[] applyDiagnostics(String pipelineLocation, boolean flipY,
        String vertexHlsl, String fragmentHlsl) {
        if (DIAG_GREEN || DIAG_WHITE) {
            // P6 诊断：强制输出纯绿/纯白，区分"管线问题"vs"数据问题"
            // 屏幕变绿/白 => 管线通路正常，问题在纹理数据；仍红 => 管线根本问题。
            System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                + " frag before= " + fragmentHlsl.length() + " bytes");
            int oldLen = fragmentHlsl.length();
            fragmentHlsl = DIAG_GREEN
                ? stripFragMainAndReplace(fragmentHlsl)
                : stripFragMainAndWhite(fragmentHlsl);
            System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                + " frag after= " + fragmentHlsl.length() + " bytes"
                + " changed=" + (fragmentHlsl.length() != oldLen));
            String head = fragmentHlsl.length() > 120
                ? fragmentHlsl.substring(0, 120) + "..."
                : fragmentHlsl;
            System.err.println("[dx12-java] [DIAG] " + pipelineLocation + " frag head=" + head);
            System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                + " frag forced " + (DIAG_GREEN ? "GREEN" : "WHITE") + " (all pipelines)");
        }
        // 中灰诊断：只覆盖地形管线（solid/cutout/translucent_terrain），保留 GUI/天空
        // 不受影响，便于同帧对比。用于区分"光照乘积变暗"vs"主世界合成/呈现链压暗"。
        if (DIAG_GRAY >= 0.0f && pipelineLocation.contains("terrain")) {
            fragmentHlsl = stripFragMainAndGray(fragmentHlsl, DIAG_GRAY);
            System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                + " frag forced gray=" + DIAG_GRAY + " (terrain only, via " + DIAG_GRAY_SRC + ")");
        }
        // Fix LIGHTMAP-VFLIP（正式修复，替代已确认的 lmflip 探针）：16×16 readback 证明
        // 光贴图内容亮暗渐变正确，但 sky=15 亮行写在与 terrain 采样端相反的一侧，导致白天
        // 方块采样到暗行（lightmapviz 实测 ≈26-46、whitelight 探针可恢复明亮、uv2viz 证明
        // UV2 无误）。根因同 P28/P31：GL bottom-up 约定在 D3D12 无自动翻转，而本 pass 无
        // 深度附件被 P31 的 flipY 判定（usage=13 且带深度）排除。修复：在 lightmap 更新 pass
        // 的 frag_main 入口把 texCoord.y 镜像（sky 轴整体反转），与 terrain 采样方位对齐；
        // 探针实测白天地形恢复明亮。用 !flipY 排除潜在 P31 变体的重复注入。
        if (pipelineLocation.contains("lightmap") && !flipY) {
            String needle = "void frag_main()\n{";
            String repl = needle + "\n    texCoord.y = 1.0f - texCoord.y;";
            if (fragmentHlsl.contains(needle)) {
                fragmentHlsl = fragmentHlsl.replace(needle, repl);
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.println("[dx12-java] [FIX] " + pipelineLocation
                        + " lightmap frag texCoord.y mirrored (LIGHTMAP-VFLIP)");
                    System.err.flush();
                }
            } else if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [FIX] WARN: frag_main needle not found for "
                    + pipelineLocation);
                System.err.flush();
            }
        }
        // 白光照探针：只把 Lightmap 更新 pass 的输出白化（fragment=1.0），使 terrain 随后
        // 采样到的光照项恒为 1.0；地形管线本身不注入，保留真实纹理与基色做对比。
        // 注意顺序：先查 gray/white/green 全覆盖诊断未开启（否则冲突），此处只处理含
        // "lightmap" 的管线（pipeline/lightmap），不影响 GUI/天空。
        if (DIAG_WHITE_LIGHT && pipelineLocation.contains("lightmap")) {
            fragmentHlsl = stripFragMainAndWhite(fragmentHlsl);
            System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                + " frag forced WHITE on lightmap pass (light=1.0 probe, via "
                + DIAG_WHITE_LIGHT_SRC + ")");
            System.err.flush();
        }
        // UV2 可视化探针：把 terrain VS 里的"光照乘积"一行替换为直接发射 UV2 自身数值
        //   vertexColor = float4(UV2/240, 1, 0)
        // 使画面颜色直接反映顶点里真实的光照坐标范围：白天直射面（sky≈15→240）应接近
        // 亮橙红（r≈1）；若整片地形仍然发黑/偏暗 => UV2 数值范围不对（例如实际是 0..15
        // 的光照级而非 ×16 的 0..240），或 R16G16_SINT 输入布局/顶点数据解码错位。
        // fragment 仍按 tex*vertexColor 输出，不改变采样通路。触发：运行目录存在空文件
        // dx12_diag_uv2viz.flag。
        if (DIAG_UV2_VIZ && pipelineLocation.contains("terrain")) {
            String uv2Needle = "vertexColor = Color * sample_lightmap(Sampler2, _Sampler2_sampler, param_2);";
            String uv2Repl = "vertexColor = float4((float2(UV2) / 240.0f), 1.0f, 0.0f);";
            if (vertexHlsl.contains(uv2Needle)) {
                vertexHlsl = vertexHlsl.replace(uv2Needle, uv2Repl);
                System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                    + " UV2-viz injected (vertexColor=UV2/240) via " + UV2_VIZ_FLAG_NAME);
            } else {
                System.err.println("[dx12-java] [DIAG] WARN: UV2-viz needle not found in "
                    + pipelineLocation + " vertex HLSL");
            }
            System.err.flush();
        }
        // Lightmap 可视化探针：直接输出 terrain 对 Sampler2 的原始采样值，用于确认
        // 地形 draw 时真正读到的那张 16×16 光贴图内容是否正常（uv2viz 已证明 UV2 正确）。
        if (DIAG_LIGHTMAP_VIZ && pipelineLocation.contains("terrain")) {
            String lmNeedle = "vertexColor = Color * sample_lightmap(Sampler2, _Sampler2_sampler, param_2);";
            String lmRepl = "vertexColor = float4(sample_lightmap(Sampler2, _Sampler2_sampler, param_2).rgb, 1.0f);";
            if (vertexHlsl.contains(lmNeedle)) {
                vertexHlsl = vertexHlsl.replace(lmNeedle, lmRepl);
                System.err.println("[dx12-java] [DIAG] " + pipelineLocation
                    + " lightmap-viz injected (vertexColor=sample_lightmap) via " + LIGHTMAP_VIZ_FLAG_NAME);
            } else {
                System.err.println("[dx12-java] [DIAG] WARN: lightmap-viz needle not found in "
                    + pipelineLocation + " vertex HLSL");
            }
            System.err.flush();
        }
        // 诊断 dump：把 terrain + lightmap 管线最终 HLSL 落盘（每管线一次）。terrain 用于查
        // UV2/光照采样换算；lightmap 用于查 LightmapInfo UBO 的 cbuffer 布局/寄存器是否与
        // CPU Std140 写入一致（怀疑 update pass 用错 uniform 写入了暗值）。
        if (DIAG_DUMP_SHADER && (pipelineLocation.contains("terrain") || pipelineLocation.contains("lightmap"))) {
            String tag = pipelineLocation.substring(pipelineLocation.lastIndexOf('/') + 1);
            if (gDumpedTerrainShaders.add(tag)) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(tag + "_frag.hlsl"), fragmentHlsl);
                    java.nio.file.Files.writeString(java.nio.file.Path.of(tag + "_vert.hlsl"), vertexHlsl);
                    System.err.println("[dx12-java] [DIAG] dumped HLSL for " + pipelineLocation);
                } catch (java.io.IOException e) {
                    System.err.println("[dx12-java] [DIAG] dump failed for " + pipelineLocation + ": " + e);
                }
            }
        }
        return new String[] { vertexHlsl, fragmentHlsl };
    }

    /** 精确匹配含嵌套花括号（for/条件块等）的 frag_main 函数体并替换为纯绿色输出 */
    private static String stripFragMainAndReplace(String hlsl) {
        return stripFragMainWithColor(hlsl, "0.0, 1.0, 0.0, 1.0");
    }

    /** 同 stripFragMainAndReplace，但输出纯白色（用于诊断 mojang_logo 管线）。 */
    private static String stripFragMainAndWhite(String hlsl) {
        return stripFragMainWithColor(hlsl, "1.0, 1.0, 1.0, 1.0");
    }

    /** 同 stripFragMainAndWhite，但输出恒定灰度（用于诊断主世界合成/呈现链路是否压暗中灰）。 */
    private static String stripFragMainAndGray(String hlsl, float gray) {
        String c = String.format(java.util.Locale.ROOT, "%.4f", gray);
        return stripFragMainWithColor(hlsl, c + ", " + c + ", " + c + ", 1.0");
    }

    /** 通用：把 spvc 生成的 frag_main 函数体替换为输出指定颜色常量。 */
    private static String stripFragMainWithColor(String hlsl, String colorExpr) {
        String[] lines = hlsl.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.matches("void\\s+frag_main\\(\\).*")) {
                int braceCount = 0;
                for (char c : lines[i].toCharArray()) {
                    if (c == '{') braceCount++;
                    else if (c == '}') braceCount--;
                }
                while (braceCount <= 0 && i + 1 < lines.length) {
                    i++;
                    for (char c : lines[i].toCharArray()) {
                        if (c == '{') braceCount++;
                        else if (c == '}') braceCount--;
                    }
                }
                sb.append("void frag_main() { fragColor = float4(").append(colorExpr).append("); }\n");
                i++;
                while (i < lines.length && braceCount > 0) {
                    for (char c : lines[i].toCharArray()) {
                        if (c == '{') braceCount++;
                        else if (c == '}') braceCount--;
                    }
                    i++;
                }
                continue;
            }
            sb.append(lines[i]).append('\n');
            i++;
        }
        return sb.toString();
    }
}
