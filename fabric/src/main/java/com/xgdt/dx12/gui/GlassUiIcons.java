package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.NativeImage;

/**
 * Supersampled SDF icon rasterizer for {@link GlassUiAtlas} (24x24 crisp vector icons).
 */
final class GlassUiIcons {
    private GlassUiIcons() {
    }

    static void bakeAll(NativeImage img) {
        for (GlassUiAtlas.Icon icon : GlassUiAtlas.Icon.values()) {
            int ox = icon.u();
            int oy = icon.v();
            for (int y = 0; y < GlassUiAtlas.ICON_SIZE; y++) {
                for (int x = 0; x < GlassUiAtlas.ICON_SIZE; x++) {
                    float cov = 0f;
                    for (int sy = 0; sy < 4; sy++) {
                        float py = (y + (sy + 0.5f) * 0.25f) / GlassUiAtlas.ICON_SIZE;
                        for (int sx = 0; sx < 4; sx++) {
                            float px = (x + (sx + 0.5f) * 0.25f) / GlassUiAtlas.ICON_SIZE;
                            if (iconSdf(icon, px, py) <= 0f) {
                                cov += 1f;
                            }
                        }
                    }
                    int a = Math.max(0, Math.min(255, Math.round(cov * 255f / 16f)));
                    img.setPixelABGR(ox + x, oy + y, (a << 24) | 0x00FFFFFF);
                }
            }
        }
    }

    /** Signed distance in normalized [0..1] icon space (<= 0 means inside ink). */
    private static float iconSdf(GlassUiAtlas.Icon icon, float x, float y) {
        float sw = 0.052f;
        return switch (icon) {
            case SEARCH -> Math.min(
                sdRing(x, y, 0.43f, 0.43f, 0.23f, sw),
                sdSeg(x, y, 0.60f, 0.60f, 0.80f, 0.80f, sw * 1.15f));
            case CLOSE -> Math.min(
                sdSeg(x, y, 0.28f, 0.28f, 0.72f, 0.72f, sw),
                sdSeg(x, y, 0.72f, 0.28f, 0.28f, 0.72f, sw));
            case CROSS -> Math.min(
                sdSeg(x, y, 0.30f, 0.30f, 0.70f, 0.70f, sw * 1.25f),
                sdSeg(x, y, 0.70f, 0.30f, 0.30f, 0.70f, sw * 1.25f));
            case CHECK -> Math.min(
                sdSeg(x, y, 0.22f, 0.52f, 0.42f, 0.72f, sw * 1.2f),
                sdSeg(x, y, 0.42f, 0.72f, 0.78f, 0.30f, sw * 1.2f));
            case CHEVRON_LEFT -> Math.min(
                sdSeg(x, y, 0.62f, 0.24f, 0.36f, 0.50f, sw * 1.1f),
                sdSeg(x, y, 0.36f, 0.50f, 0.62f, 0.76f, sw * 1.1f));
            case CHEVRON_RIGHT -> Math.min(
                sdSeg(x, y, 0.38f, 0.24f, 0.64f, 0.50f, sw * 1.1f),
                sdSeg(x, y, 0.64f, 0.50f, 0.38f, 0.76f, sw * 1.1f));
            case SUN -> {
                float d = (float) Math.hypot(x - 0.5f, y - 0.5f) - 0.16f;
                for (int i = 0; i < 8; i++) {
                    double a = i * Math.PI * 0.25;
                    float ca = (float) Math.cos(a);
                    float sa = (float) Math.sin(a);
                    d = Math.min(d, sdSeg(x, y, 0.5f + ca * 0.27f, 0.5f + sa * 0.27f,
                        0.5f + ca * 0.39f, 0.5f + sa * 0.39f, sw * 0.85f));
                }
                yield d;
            }
            case MOON -> {
                float outer = (float) Math.hypot(x - 0.48f, y - 0.50f) - 0.30f;
                float cut = (float) Math.hypot(x - 0.61f, y - 0.39f) - 0.26f;
                yield Math.max(outer, -cut);
            }
            case MONITOR -> min3(
                sdBoxFrame(x, y, 0.50f, 0.44f, 0.34f, 0.24f, sw),
                sdSeg(x, y, 0.50f, 0.68f, 0.50f, 0.80f, sw),
                sdSeg(x, y, 0.33f, 0.80f, 0.67f, 0.80f, sw));
            case SLIDERS -> min3(
                Math.min(sdSeg(x, y, 0.18f, 0.30f, 0.82f, 0.30f, sw * 0.85f),
                    (float) Math.hypot(x - 0.38f, y - 0.30f) - 0.09f),
                Math.min(sdSeg(x, y, 0.18f, 0.52f, 0.82f, 0.52f, sw * 0.85f),
                    (float) Math.hypot(x - 0.64f, y - 0.52f) - 0.09f),
                Math.min(sdSeg(x, y, 0.18f, 0.74f, 0.82f, 0.74f, sw * 0.85f),
                    (float) Math.hypot(x - 0.44f, y - 0.74f) - 0.09f));
            case SPARKLES -> Math.min(
                sdDiamond(x, y, 0.46f, 0.52f, 0.26f, 0.26f),
                sdDiamond(x, y, 0.75f, 0.26f, 0.11f, 0.11f));
            case ZAP -> min3(
                sdSeg(x, y, 0.57f, 0.16f, 0.28f, 0.53f, sw * 1.1f),
                sdSeg(x, y, 0.28f, 0.53f, 0.52f, 0.53f, sw * 1.1f),
                Math.min(sdSeg(x, y, 0.52f, 0.53f, 0.43f, 0.84f, sw * 1.1f),
                    sdSeg(x, y, 0.43f, 0.84f, 0.72f, 0.46f, sw * 1.1f)));
            case WAVE -> min3(
                sdSeg(x, y, 0.16f, 0.54f, 0.34f, 0.28f, sw),
                sdSeg(x, y, 0.34f, 0.28f, 0.54f, 0.72f, sw),
                Math.min(sdSeg(x, y, 0.54f, 0.72f, 0.72f, 0.36f, sw),
                    sdSeg(x, y, 0.72f, 0.36f, 0.84f, 0.52f, sw)));
            case DOTS -> min3(
                (float) Math.hypot(x - 0.34f, y - 0.34f) - 0.11f,
                (float) Math.hypot(x - 0.68f, y - 0.42f) - 0.09f,
                Math.min((float) Math.hypot(x - 0.42f, y - 0.69f) - 0.08f,
                    (float) Math.hypot(x - 0.70f, y - 0.70f) - 0.06f));
            case LAYERS -> min3(
                sdSeg(x, y, 0.50f, 0.22f, 0.80f, 0.38f, sw * 0.9f),
                sdSeg(x, y, 0.50f, 0.22f, 0.20f, 0.38f, sw * 0.9f),
                Math.min(
                    Math.min(sdSeg(x, y, 0.20f, 0.38f, 0.50f, 0.54f, sw * 0.9f),
                        sdSeg(x, y, 0.80f, 0.38f, 0.50f, 0.54f, sw * 0.9f)),
                    Math.min(sdSeg(x, y, 0.20f, 0.56f, 0.50f, 0.72f, sw * 0.9f),
                        sdSeg(x, y, 0.80f, 0.56f, 0.50f, 0.72f, sw * 0.9f))));
            case GEAR -> {
                float d = sdRing(x, y, 0.50f, 0.50f, 0.20f, sw * 1.15f);
                for (int i = 0; i < 6; i++) {
                    double a = i * Math.PI / 3.0;
                    float ca = (float) Math.cos(a);
                    float sa = (float) Math.sin(a);
                    d = Math.min(d, sdSeg(x, y, 0.5f + ca * 0.24f, 0.5f + sa * 0.24f,
                        0.5f + ca * 0.35f, 0.5f + sa * 0.35f, sw * 1.1f));
                }
                yield d;
            }
            case PRISM -> Math.min(
                sdDiamond(x, y, 0.50f, 0.50f, 0.30f, 0.32f),
                Math.max((float) Math.hypot(x - 0.50f, y - 0.50f) - 0.08f, -1f));
            case CHIP -> {
                float d = sdBoxFrame(x, y, 0.50f, 0.50f, 0.22f, 0.22f, sw);
                d = Math.min(d, Math.max(Math.abs(x - 0.50f), Math.abs(y - 0.50f)) - 0.08f);
                for (float p : new float[]{0.38f, 0.50f, 0.62f}) {
                    d = Math.min(d, sdSeg(x, y, p, 0.16f, p, 0.28f, sw * 0.75f));
                    d = Math.min(d, sdSeg(x, y, p, 0.72f, p, 0.84f, sw * 0.75f));
                    d = Math.min(d, sdSeg(x, y, 0.16f, p, 0.28f, p, sw * 0.75f));
                    d = Math.min(d, sdSeg(x, y, 0.72f, p, 0.84f, p, sw * 0.75f));
                }
                yield d;
            }
        };
    }

    private static float sdSeg(float px, float py, float ax, float ay, float bx, float by, float r) {
        float pax = px - ax;
        float pay = py - ay;
        float bax = bx - ax;
        float bay = by - ay;
        float denom = bax * bax + bay * bay;
        float h = denom > 1e-6f ? Math.max(0f, Math.min(1f, (pax * bax + pay * bay) / denom)) : 0f;
        return (float) Math.hypot(pax - bax * h, pay - bay * h) - r;
    }

    private static float sdRing(float px, float py, float cx, float cy, float r, float halfW) {
        return Math.abs((float) Math.hypot(px - cx, py - cy) - r) - halfW;
    }

    private static float sdBoxFrame(float px, float py, float cx, float cy,
                                    float hx, float hy, float halfW) {
        float dx = Math.abs(px - cx) - hx;
        float dy = Math.abs(py - cy) - hy;
        float outer = (float) Math.hypot(Math.max(dx, 0f), Math.max(dy, 0f))
            + Math.min(Math.max(dx, dy), 0f);
        return Math.abs(outer) - halfW;
    }

    private static float sdDiamond(float px, float py, float cx, float cy, float hx, float hy) {
        return (Math.abs(px - cx) / hx + Math.abs(py - cy) / hy - 1f) * Math.min(hx, hy) * 0.707f;
    }

    private static float min3(float a, float b, float c) {
        return Math.min(a, Math.min(b, c));
    }
}
