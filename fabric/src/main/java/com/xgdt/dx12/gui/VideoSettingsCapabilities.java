package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.Dx12Native;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * DX Support page: reads GPU DX12 / DX12 Ultimate capabilities and renders crisp rows.
 */
final class VideoSettingsCapabilities {
    private VideoSettingsCapabilities() {
    }

    record SupportEntry(String label, String value, boolean header, boolean supported) {
        static SupportEntry header(String label) {
            return new SupportEntry(label, "", true, true);
        }

        static SupportEntry feature(String label, String value, boolean supported) {
            return new SupportEntry(label, value, false, supported);
        }
    }

    static final class Capabilities {
        final boolean available;
        final String backend;
        final String adapter;
        final int featureLevelMajor;
        final int featureLevelMinor;
        final int raytracingTier;
        final boolean device5;
        final int meshShaderTier;
        final int vrsTier;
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

        int featureLevel() {
            return this.featureLevelMajor * 10 + this.featureLevelMinor;
        }

        String versionLabel() {
            return this.featureLevelMajor + "." + this.featureLevelMinor;
        }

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
                    : "Unable to read DirectX 12 capability info.";
            }
            return chinese
                ? "当前后端：" + caps.backend + "（DX12 特性不可用）"
                : "Active backend: " + caps.backend + " (DX12 unavailable)";
        }
        if (caps.fullySupportsUltimate()) {
            return chinese ? "显卡完全支持 DX12 Ultimate 全部特性"
                : "GPU fully supports DirectX 12 Ultimate";
        }
        return chinese
            ? "支持 DirectX " + caps.versionLabel() + "（部分 Ultimate 特性不可用）"
            : "Supports DirectX " + caps.versionLabel() + " (partial Ultimate)";
    }

    static int supportListTop(Font font, Capabilities caps, VideoSettingsLayout lay,
                              boolean chinese) {
        int bannerH = (caps.available && !caps.adapter.isEmpty()) ? 30 : 20;
        return Math.min(lay.headerBottom + VideoSettingsLayout.GROUP_GAP + bannerH
            + VideoSettingsLayout.GROUP_GAP, lay.listBottom);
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
        entries.add(SupportEntry.feature("Raytracing (DXR) 1.0", "", caps.raytracingTier >= 10));
        entries.add(SupportEntry.feature("Raytracing (DXR) 1.1", "", caps.raytracingTier >= 11));
        entries.add(SupportEntry.feature("Raytracing (DXR) 1.2", "", caps.raytracingTier >= 12));
        entries.add(SupportEntry.feature("Mesh Shader",
            caps.meshShaderTier > 0 ? "Tier 1" : "-", caps.meshShaderTier > 0));
        entries.add(SupportEntry.feature("Variable Rate Shading",
            caps.vrsTier > 0 ? "Tier " + caps.vrsTier : "-", caps.vrsTier > 0));
        entries.add(SupportEntry.feature("Sampler Feedback",
            caps.samplerFeedbackTier >= 100 ? "1.0" : caps.samplerFeedbackTier >= 90 ? "0.9" : "-",
            caps.samplerFeedbackTier > 0));

        entries.add(SupportEntry.header(chinese ? "光追管线" : "Ray Tracing Pipeline"));
        entries.add(SupportEntry.feature("BLAS / TLAS / RTPSO / DispatchRays", "", caps.device5));
        return entries;
    }

    static void drawSupportPage(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                                Capabilities caps, int scroll, int maxScroll, boolean chinese) {
        int statusColor = !caps.available ? VideoSettingsPalette.STATUS_ERR
            : caps.fullySupportsUltimate() ? VideoSettingsPalette.STATUS_OK
                : VideoSettingsPalette.WARN_TEXT;
        int bannerX = lay.listLeft;
        int bannerY = lay.headerBottom + VideoSettingsLayout.GROUP_GAP;
        int bannerW = lay.listRight - lay.listLeft;
        int bannerH = (caps.available && !caps.adapter.isEmpty()) ? 30 : 20;
        graphics.fill(bannerX, bannerY, bannerX + bannerW, bannerY + bannerH,
            VideoSettingsPalette.BG_DEFAULT);
        graphics.fill(bannerX, bannerY, bannerX + 2, bannerY + bannerH, statusColor);
        graphics.text(font, supportHeadline(caps, chinese),
            bannerX + VideoSettingsLayout.ROW_PAD_X + 2, bannerY + 6, statusColor, true);
        if (caps.available && !caps.adapter.isEmpty()) {
            graphics.text(font, font.plainSubstrByWidth(caps.adapter, bannerW - 16),
                bannerX + VideoSettingsLayout.ROW_PAD_X + 2, bannerY + 17,
                VideoSettingsPalette.FG_DISABLED, true);
        }

        int listTop = supportListTop(font, caps, lay, chinese);
        List<SupportEntry> entries = supportEntries(caps, chinese);

        graphics.enableScissor(lay.listLeft, listTop, lay.listRight, lay.listBottom);
        for (int i = 0; i < entries.size(); i++) {
            int rowY = listTop + i * VideoSettingsLayout.ROW_H - scroll;
            if (rowY + VideoSettingsLayout.ROW_H <= listTop || rowY >= lay.listBottom) {
                continue;
            }
            drawSupportEntry(graphics, font, entries.get(i), lay.listLeft, rowY, lay.listRight);
        }
        graphics.disableScissor();

        lay.drawScrollBar(graphics, listTop, scroll, maxScroll);
    }

    private static void drawSupportEntry(GuiGraphicsExtractor graphics, Font font,
                                         SupportEntry entry, int x, int y, int rowRight) {
        if (entry.header()) {
            graphics.fill(x, y, rowRight, y + VideoSettingsLayout.ROW_H,
                VideoSettingsPalette.BG_MEDIUM);
            int labelY = y + (VideoSettingsLayout.ROW_H - font.lineHeight) / 2 + 1;
            graphics.text(font, entry.label(), x + VideoSettingsLayout.ROW_PAD_X, labelY,
                VideoSettingsPalette.THEME, true);
            return;
        }
        graphics.fill(x, y, rowRight, y + VideoSettingsLayout.ROW_H,
            VideoSettingsPalette.BG_DEFAULT);
        int textY = y + (VideoSettingsLayout.ROW_H - font.lineHeight) / 2 + 1;
        graphics.text(font, entry.label(), x + VideoSettingsLayout.ROW_PAD_X, textY,
            VideoSettingsPalette.FG, true);

        int controlRight = rowRight - VideoSettingsLayout.ROW_PAD_X;
        String mark = entry.supported() ? "Yes" : "No";
        int markColor = entry.supported()
            ? VideoSettingsPalette.STATUS_OK : VideoSettingsPalette.STATUS_ERR;
        int markX = controlRight - font.width(mark);
        graphics.text(font, mark, markX, textY, markColor, true);
        if (!entry.value().isEmpty()) {
            graphics.text(font, entry.value(),
                markX - 8 - font.width(entry.value()), textY,
                VideoSettingsPalette.FG_DISABLED, true);
        }
    }
}
