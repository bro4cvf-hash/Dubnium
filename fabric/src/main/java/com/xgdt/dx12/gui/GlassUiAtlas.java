package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/**
 * Procedural 256x256 RGBA8 alpha atlas with linear filtering for silky-smooth
 * anti-aliased rounded corners, hairline borders, diffused shadows, and crisp
 * vector UI icons at every GUI scale.
 *
 * <p>All RGB channels are pure white (255,255,255) so vertex-color tinting
 * blends cleanly with zero dark fringing.
 */
final class GlassUiAtlas {
    static final int SIZE = 256;
    static final Identifier TEXTURE_ID =
        Identifier.fromNamespaceAndPath("gl4dx12", "textures/gui/glass_atlas.png");

    // Large 64x64 filled circle (r=31.5 centered at 31.5,31.5)
    static final int CIRCLE_LG_X = 2;
    static final int CIRCLE_LG_Y = 2;
    static final int CIRCLE_LG_SIZE = 64;

    // Large 64x64 hairline ring for outer panel rims
    static final int RING_LG_X = 70;
    static final int RING_LG_Y = 2;
    static final int RING_LG_SIZE = 64;

    // Large 64x64 diffused shadow disc
    static final int SHADOW_X = 138;
    static final int SHADOW_Y = 2;
    static final int SHADOW_SIZE = 64;

    // Small 32x32 filled circle (r=15.5 centered at 15.5,15.5) for tight radii
    static final int CIRCLE_SM_X = 206;
    static final int CIRCLE_SM_Y = 2;
    static final int CIRCLE_SM_SIZE = 32;

    // Small 32x32 hairline ring for cards, buttons, and focus outlines
    static final int RING_SM_X = 206;
    static final int RING_SM_Y = 38;
    static final int RING_SM_SIZE = 32;

    // Solid white block for seam-free fills
    static final int WHITE_X = 242;
    static final int WHITE_Y = 42;
    static final int WHITE_SIZE = 8;

    // 24x24 SDF vector icons (two rows of 9, 2px gutter)
    static final int ICON_SIZE = 24;
    static final int ICON_STRIDE = 26;
    static final int ICON_BASE_X = 2;
    static final int ICON_ROW0_Y = 74;
    static final int ICON_ROW1_Y = 104;

    enum Icon {
        SEARCH(0),
        CLOSE(1),
        SUN(2),
        MOON(3),
        CHECK(4),
        CROSS(5),
        CHEVRON_LEFT(6),
        CHEVRON_RIGHT(7),
        SLIDERS(8),
        MONITOR(9),
        SPARKLES(10),
        ZAP(11),
        WAVE(12),
        DOTS(13),
        LAYERS(14),
        GEAR(15),
        PRISM(16),
        CHIP(17);

        final int index;

        Icon(int index) {
            this.index = index;
        }

        int u() {
            return ICON_BASE_X + (this.index % 9) * ICON_STRIDE;
        }

        int v() {
            return (this.index < 9) ? ICON_ROW0_Y : ICON_ROW1_Y;
        }
    }

    private static boolean registered;
    private static boolean failed;

    private GlassUiAtlas() {
    }

    static boolean ensureReady() {
        if (registered) {
            return true;
        }
        if (failed) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getTextureManager() == null) {
            return false;
        }
        try {
            NativeImage img = new NativeImage(NativeImage.Format.RGBA, SIZE, SIZE, true);
            bakeSolidWhite(img);
            bakeDisc(img, CIRCLE_LG_X, CIRCLE_LG_Y, CIRCLE_LG_SIZE, CIRCLE_LG_SIZE * 0.5f);
            bakeRing(img, RING_LG_X, RING_LG_Y, RING_LG_SIZE, CIRCLE_LG_SIZE * 0.5f, 2.4f);
            bakeShadowDisc(img, SHADOW_X, SHADOW_Y, SHADOW_SIZE);
            bakeDisc(img, CIRCLE_SM_X, CIRCLE_SM_Y, CIRCLE_SM_SIZE, CIRCLE_SM_SIZE * 0.5f);
            bakeRing(img, RING_SM_X, RING_SM_Y, RING_SM_SIZE, CIRCLE_SM_SIZE * 0.5f, 2.2f);
            GlassUiIcons.bakeAll(img);

            DynamicTexture tex = new LinearDynamicTexture("dx12_glass_atlas", img);
            mc.getTextureManager().register(TEXTURE_ID, tex);
            registered = true;
            return true;
        } catch (Throwable t) {
            failed = true;
            return false;
        }
    }

    /** DynamicTexture subclass that samples with ClampToEdge + LINEAR filtering. */
    private static final class LinearDynamicTexture extends DynamicTexture {
        LinearDynamicTexture(String label, NativeImage pixels) {
            super(() -> label, pixels);
            this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        }
    }

    private static void setAlpha(NativeImage img, int x, int y, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        img.setPixelABGR(x, y, (a << 24) | 0x00FFFFFF);
    }

    private static void bakeSolidWhite(NativeImage img) {
        for (int y = WHITE_Y - 2; y < WHITE_Y + WHITE_SIZE + 2; y++) {
            for (int x = WHITE_X - 2; x < WHITE_X + WHITE_SIZE + 2; x++) {
                setAlpha(img, x, y, 1f);
            }
        }
    }

    private static void bakeDisc(NativeImage img, int ox, int oy, int size, float radius) {
        float c = size * 0.5f;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                float cov = 0f;
                for (int sy = 0; sy < 4; sy++) {
                    float py = y + (sy + 0.5f) * 0.25f - c;
                    for (int sx = 0; sx < 4; sx++) {
                        float px = x + (sx + 0.5f) * 0.25f - c;
                        if (px * px + py * py <= radius * radius) {
                            cov += 1f;
                        }
                    }
                }
                setAlpha(img, ox + x, oy + y, cov / 16f);
            }
        }
    }

    private static void bakeRing(NativeImage img, int ox, int oy, int size,
                                 float outerR, float thickness) {
        float c = size * 0.5f;
        float innerR = outerR - thickness;
        float outSq = outerR * outerR;
        float inSq = innerR * innerR;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                float cov = 0f;
                for (int sy = 0; sy < 4; sy++) {
                    float py = y + (sy + 0.5f) * 0.25f - c;
                    for (int sx = 0; sx < 4; sx++) {
                        float px = x + (sx + 0.5f) * 0.25f - c;
                        float d2 = px * px + py * py;
                        if (d2 <= outSq && d2 >= inSq) {
                            cov += 1f;
                        }
                    }
                }
                setAlpha(img, ox + x, oy + y, cov / 16f);
            }
        }
    }

    private static void bakeShadowDisc(NativeImage img, int ox, int oy, int size) {
        float c = (size - 1) * 0.5f;
        float solidR = 12f;
        float fadeR = 31.2f;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                float d = (float) Math.hypot(x - c, y - c);
                float a;
                if (d <= solidR) {
                    a = 1f;
                } else if (d >= fadeR) {
                    a = 0f;
                } else {
                    float t = (d - solidR) / (fadeR - solidR);
                    a = (float) Math.pow(1f - t, 2.2);
                }
                setAlpha(img, ox + x, oy + y, a);
            }
        }
    }
}
