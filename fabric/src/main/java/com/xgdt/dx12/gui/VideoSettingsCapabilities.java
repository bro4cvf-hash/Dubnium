package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.Dx12Native;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/**
 * DX 支持页：读取显卡的 DX12 / DX12 Ultimate 能力并逐项展示。
 */
final class VideoSettingsCapabilities {
    private VideoSettingsCapabilities() {
    }

    /** DX 支持页的一行：分组标题 / 带对勾叉号的能力项。 */
    record SupportEntry(String label, String value, boolean header, boolean supported) {
        static SupportEntry header(String label) {
            return new SupportEntry(label, "", true, true);
        }

        static SupportEntry feature(String label, String value, boolean supported) {
            return new SupportEntry(label, value, false, supported);
        }
    }

    /** 解析 dx12GetCapabilities() 的 "key=value;..." 摘要。 */
    static final class Capabilities {
        final boolean available;
        final String backend;
        final String adapter;
        final int featureLevelMajor;
        final int featureLevelMinor;
        /** 0=不支持 / 10=DXR 1.0 / 11=DXR 1.1 */
        final int raytracingTier;
        final boolean device5;
        /** 0=不支持 / 10=Tier 1 */
        final int meshShaderTier;
        final int vrsTier;
        /** 0 / 90(0.9) / 100(1.0) */
        final int samplerFeedbackTier;

        private Capabilities(boolean available, String backend, String adapter,
                             int featureLevelMajor, int featureLevelMinor, int raytracingTier,
                             boolean device5, int meshShaderTier, int vrsTier,
                             int samplerFeedbackTier) {
            this.available = available;
            this.backend = backend;
            this.adapter = adapter;
            this.featureLevelMajor = featureLevelMajor;
            this.featureLevelMinor = featureLevelMinor;
            this.raytracingTier = raytracingTier;
            this.device5 = device5;
            this.meshShaderTier = meshShaderTier;
            this.vrsTier = vrsTier;
            this.samplerFeedbackTier = samplerFeedbackTier;
        }

        static Capabilities load() {
            String backend = "unknown";
            String adapter = "";
            try {
                var info = RenderSystem.getDevice().getDeviceInfo();
                backend = info.backendName();
                adapter = info.name();
            } catch (Throwable ignored) {
                // 设备信息不可用时保留默认值，下面按"不可用"展示。
            }
            if (!"DX12".equals(backend)) {
                return unavailable(backend, adapter);
            }
            try {
                return parse(Dx12Native.dx12GetCapabilities(), backend, adapter);
            } catch (Throwable t) {
                return unavailable(backend, adapter);
            }
        }

        private static Capabilities unavailable(String backend, String adapter) {
            return new Capabilities(false, backend, adapter, 0, 0, 0, false, 0, 0, 0);
        }

        private static Capabilities parse(String raw, String backend, String adapter) {
            Map<String, String> values = new HashMap<>();
            if (raw != null) {
                for (String part : raw.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        values.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
                    }
                }
            }
            int[] level = parsePair(values.getOrDefault("featureLevel", "0_0"), '_');
            int[] rt = parsePair(values.getOrDefault("raytracing", "0.0"), '.');
            int raytracing = rt[0] * 10 + rt[1];
            boolean device5 = "1".equals(values.getOrDefault("device5", "0"));
            int meshShader = "none".equalsIgnoreCase(values.getOrDefault("meshShader", "none"))
                ? 0 : 10;
            int vrs = parseInt(values.getOrDefault("vrs", "0"), 0);
            String feedback = values.getOrDefault("samplerFeedback", "none");
            int samplerFeedback = "1.0".equals(feedback) ? 100
                : "0.9".equals(feedback) ? 90 : 0;
            return new Capabilities(true, backend, adapter, level[0], level[1], raytracing,
                device5, meshShader, vrs, samplerFeedback);
        }

        /** 按分隔符拆分两个整数；不能用 String.split，"." 在正则里是通配符。 */
        private static int[] parsePair(String text, char separator) {
            int index = text.indexOf(separator);
            if (index < 0) {
                return new int[]{0, 0};
            }
            return new int[]{parseInt(text.substring(0, index), 0),
                parseInt(text.substring(index + 1), 0)};
        }

        private static int parseInt(String text, int fallback) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        /** FL 11_0 → 110，FL 12_2 → 122，便于比较。 */
        int featureLevel() {
            return this.featureLevelMajor * 10 + this.featureLevelMinor;
        }

        String versionLabel() {
            return this.featureLevelMajor + "." + this.featureLevelMinor;
        }

        /** DX12 Ultimate 要素（DXR / Mesh Shader / VRS / Sampler Feedback）+ Device5 全部具备。 */
        boolean fullySupportsUltimate() {
            return this.available
                && this.featureLevel() >= 122
                && this.raytracingTier >= 11
                && this.meshShaderTier > 0
                && this.vrsTier > 0
                && this.samplerFeedbackTier > 0
                && this.device5;
        }
    }

    static String supportHeadline(Capabilities caps, boolean chinese) {
        if (!caps.available) {
            if ("DX12".equals(caps.backend)) {
                return chinese ? "无法读取 DirectX 12 能力信息。"
                    : "Unable to read DirectX 12 capability information.";
            }
            return chinese
                ? "当前未运行在 DirectX 12 后端（" + caps.backend + "），无法读取 DX12 特性。"
                : "DirectX 12 backend is not active (" + caps.backend
                    + "); DX12 features are unavailable.";
        }
        if (caps.fullySupportsUltimate()) {
            return chinese ? "恭喜你！你的显卡完全支持 DX12 的所有特性！"
                : "Congratulations! Your GPU fully supports all DirectX 12 features!";
        }
        return chinese
            ? "你的显卡支持到 DirectX " + caps.versionLabel() + "，部分 DX12 Ultimate 特性不可用。"
            : "Your GPU supports up to DirectX " + caps.versionLabel()
                + "; some DX12 Ultimate features are unavailable.";
    }

    static List<String> supportHeadlineLines(Font font, Capabilities caps,
                                             int contentW, boolean chinese) {
        return VideoSettingsLayout.wrapText(font, supportHeadline(caps, chinese),
            Math.max(80, contentW - 20));
    }

    /** 标题 + 结论 + 显卡名占用的高度。 */
    static int supportHeaderHeight(Font font, Capabilities caps, int contentW, boolean chinese) {
        int height = 38;
        height += supportHeadlineLines(font, caps, contentW, chinese).size() * (font.lineHeight + 1);
        if (caps.available && !caps.adapter.isEmpty()) {
            height += font.lineHeight + 4;
        }
        return height + 6;
    }

    static int supportListTop(Font font, Capabilities caps, VideoSettingsLayout lay,
                              boolean chinese) {
        return Math.min(lay.contentY + supportHeaderHeight(font, caps, lay.contentW, chinese),
            lay.contentY + lay.contentH);
    }

    static List<SupportEntry> supportEntries(Capabilities caps, boolean chinese) {
        List<SupportEntry> entries = new ArrayList<>();
        if (!caps.available) {
            return entries;
        }
        entries.add(SupportEntry.header(chinese ? "Direct3D 版本" : "Direct3D Versions"));
        entries.add(SupportEntry.feature("DirectX 12 (FL 11_0)", "", caps.featureLevel() >= 110));
        entries.add(SupportEntry.feature("DirectX 12.1 (FL 12_1)", "", caps.featureLevel() >= 121));
        entries.add(SupportEntry.feature("DirectX 12.2 Ultimate (FL 12_2)", "", caps.featureLevel() >= 122));

        entries.add(SupportEntry.header("DX12 Ultimate"));
        entries.add(SupportEntry.feature("DirectX Raytracing (DXR) 1.0", "", caps.raytracingTier >= 10));
        entries.add(SupportEntry.feature("DirectX Raytracing (DXR) 1.1", "", caps.raytracingTier >= 11));
        entries.add(SupportEntry.feature("DirectX Raytracing (DXR) 1.2", "", caps.raytracingTier >= 12));
        entries.add(SupportEntry.feature(chinese ? "网格着色器 Mesh Shader" : "Mesh Shader",
            caps.meshShaderTier > 0 ? "Tier 1" : "-", caps.meshShaderTier > 0));
        entries.add(SupportEntry.feature(
            chinese ? "可变速率着色 VRS" : "Variable Rate Shading (VRS)",
            caps.vrsTier > 0 ? "Tier " + caps.vrsTier : "-", caps.vrsTier > 0));
        entries.add(SupportEntry.feature(
            chinese ? "采样器反馈 Sampler Feedback" : "Sampler Feedback",
            caps.samplerFeedbackTier >= 100 ? "1.0" : caps.samplerFeedbackTier >= 90 ? "0.9" : "-",
            caps.samplerFeedbackTier > 0));

        entries.add(SupportEntry.header(chinese ? "本模组光追管线" : "Mod RT Pipeline"));
        entries.add(SupportEntry.feature("BLAS / TLAS / RTPSO / DispatchRays", "", caps.device5));
        return entries;
    }

    static void drawSupportPage(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                                VideoSettingsPalette pal, Capabilities caps,
                                VideoSettingsTypes.Category category,
                                int scroll, int maxScroll, boolean chinese) {
        int centerX = lay.contentX + lay.contentW / 2;
        graphics.text(font, category.label(chinese),
            lay.contentX + VideoSettingsLayout.PANEL_PADDING, lay.contentY + 20, pal.text);

        int color = !caps.available ? 0xFFE05C5C
            : caps.fullySupportsUltimate() ? 0xFF7ED957 : 0xFFFFD37A;
        int y = lay.contentY + 38;
        for (String line : supportHeadlineLines(font, caps, lay.contentW, chinese)) {
            graphics.centeredText(font, Component.literal(line), centerX, y, color);
            y += font.lineHeight + 1;
        }
        if (caps.available && !caps.adapter.isEmpty()) {
            graphics.centeredText(font,
                Component.literal((chinese ? "显卡：" : "GPU: ") + caps.adapter),
                centerX, y + 3, pal.textDim);
        }

        int listTop = supportListTop(font, caps, lay, chinese);
        int listBottom = lay.listBottom;
        int rowX = lay.contentX + 12;
        int rowRight = rowX + lay.contentW - 24;
        List<SupportEntry> entries = supportEntries(caps, chinese);

        graphics.enableScissor(lay.contentX, listTop, lay.contentX + lay.contentW, listBottom);
        for (int i = 0; i < entries.size(); i++) {
            int rowY = listTop + i * VideoSettingsLayout.ROW_PITCH - scroll;
            if (rowY + VideoSettingsLayout.ROW_HEIGHT <= listTop || rowY >= listBottom) {
                continue;
            }
            drawSupportEntry(graphics, font, pal, entries.get(i), rowX, rowY, rowRight);
        }
        graphics.disableScissor();

        lay.drawScrollBar(graphics, listTop, scroll, maxScroll);
    }

    private static void drawSupportEntry(GuiGraphicsExtractor graphics, Font font,
                                         VideoSettingsPalette pal, SupportEntry entry,
                                         int x, int y, int rowRight) {
        int textY = y + (VideoSettingsLayout.ROW_HEIGHT - font.lineHeight) / 2;
        if (entry.header()) {
            graphics.text(font, entry.label(),
                x + VideoSettingsLayout.CONTROL_RIGHT_PADDING, textY, pal.textDim);
            return;
        }
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, VideoSettingsLayout.ROW_HEIGHT,
            VideoSettingsLayout.ROW_RADIUS, pal.rowBg);
        graphics.text(font, entry.label(),
            x + VideoSettingsLayout.CONTROL_RIGHT_PADDING, textY, pal.text);

        int controlRight = rowRight - VideoSettingsLayout.CONTROL_RIGHT_PADDING;
        int iconColor = entry.supported() ? 0xFF7ED957 : 0xFFE05C5C;
        int iconX = controlRight - 8;
        drawStatusIcon(graphics, iconX, y + (VideoSettingsLayout.ROW_HEIGHT - 8) / 2,
            entry.supported(), iconColor);
        if (!entry.value().isEmpty()) {
            graphics.text(font, entry.value(),
                iconX - 6 - font.width(entry.value()), textY, pal.textDim);
        }
    }

    /** 手绘 8×8 对勾/叉号（默认字体不含 U+2713/U+2717 字形）。 */
    private static void drawStatusIcon(GuiGraphicsExtractor graphics, int x, int y,
                                       boolean ok, int color) {
        if (ok) {
            graphics.fill(x, y + 4, x + 2, y + 6, color);
            graphics.fill(x + 2, y + 6, x + 4, y + 8, color);
            graphics.fill(x + 4, y + 4, x + 6, y + 6, color);
            graphics.fill(x + 6, y + 2, x + 8, y + 4, color);
            return;
        }
        graphics.fill(x, y, x + 2, y + 2, color);
        graphics.fill(x + 2, y + 2, x + 4, y + 4, color);
        graphics.fill(x + 4, y + 4, x + 6, y + 6, color);
        graphics.fill(x + 6, y + 6, x + 8, y + 8, color);
        graphics.fill(x + 6, y, x + 8, y + 2, color);
        graphics.fill(x + 4, y + 2, x + 6, y + 4, color);
        graphics.fill(x + 2, y + 4, x + 4, y + 6, color);
        graphics.fill(x, y + 6, x + 2, y + 8, color);
    }
}
