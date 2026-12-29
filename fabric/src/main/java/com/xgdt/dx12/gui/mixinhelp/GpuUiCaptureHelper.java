package com.xgdt.dx12.gui.mixinhelp;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.Arrays;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2fc;
import org.joml.Matrix4f;

/**
 * Element capture helpers for GPU-driven 2D UI quads (blits, colored rects, and glyphs).
 * Extracted out of {@code GuiRendererGpuUiMixin} to stay outside {@code com.xgdt.dx12.mixin.*}.
 */
public final class GpuUiCaptureHelper {

    private static final int TEX_CACHE_SIZE = 64;
    private static final int TEX_CACHE_MASK = TEX_CACHE_SIZE - 1;

    private final long[] texCacheHandles = new long[TEX_CACHE_SIZE];
    private final int[] texCacheSlots = new int[TEX_CACHE_SIZE];
    private final Matrix4f tmpPose4f = new Matrix4f();
    private final GpuUiGlyphConsumer glyphConsumer = new GpuUiGlyphConsumer();

    public void resetTexCache() {
        Arrays.fill(this.texCacheHandles, 0L);
        Arrays.fill(this.texCacheSlots, -1);
    }

    /**
     * @return {@code 0} = vanilla fallback, {@code 1} = captured into GPU staging, {@code 2} = clipped empty (skip)
     */
    public int tryCaptureElement(
            GuiElementRenderState element,
            GpuUiTextManager mgr,
            int rtWidth,
            int rtHeight,
            float scaleX,
            float scaleY,
            boolean hudTextAllowed) {
        if (element instanceof BlitRenderState blit) {
            return captureBlit(blit, mgr, rtWidth, rtHeight, scaleX, scaleY);
        }
        if (element instanceof ColoredRectangleRenderState rect) {
            return captureColoredRect(rect, mgr, rtWidth, rtHeight, scaleX, scaleY);
        }
        if (element instanceof GlyphRenderState glyph && hudTextAllowed) {
            return captureGlyph(glyph, mgr, rtWidth, rtHeight, scaleX, scaleY);
        }
        return 0;
    }

    private int captureBlit(
            BlitRenderState blit, GpuUiTextManager mgr,
            int rtWidth, int rtHeight, float scaleX, float scaleY) {
        RenderPipeline pipeline = blit.pipeline();
        if (pipeline != RenderPipelines.GUI_TEXTURED
                && pipeline != RenderPipelines.GUI_OPAQUE_TEXTURED_BACKGROUND) {
            return 0;
        }
        TextureSetup ts = blit.textureSetup();
        if (ts == null || ts.texure1() != null || ts.texure2() != null) {
            return 0;
        }
        GpuTextureView tv0 = ts.texure0();
        if (!(tv0 instanceof Dx12GpuTextureView dx12Tv)) {
            return 0;
        }
        long handle = dx12Tv.handle();
        if (handle == 0L) {
            return 0;
        }
        Matrix3x2fc pose = blit.pose();
        if (pose == null || pose.m01() != 0.0f || pose.m10() != 0.0f
                || pose.m00() < 0.0f || pose.m11() < 0.0f) {
            return 0;
        }

        int scMinX = 0;
        int scMinY = 0;
        int scMaxX = rtWidth;
        int scMaxY = rtHeight;
        ScreenRectangle scissor = blit.scissorArea();
        if (scissor != null) {
            scMinX = Math.max(0, (int) Math.floor(scissor.left() * scaleX));
            scMinY = Math.max(0, (int) Math.floor(scissor.top() * scaleY));
            scMaxX = Math.min(rtWidth, (int) Math.ceil(scissor.right() * scaleX));
            scMaxY = Math.min(rtHeight, (int) Math.ceil(scissor.bottom() * scaleY));
            if (scMaxX <= scMinX || scMaxY <= scMinY) {
                return 2;
            }
        }

        int slot = resolveTexSlot(mgr, handle);
        if (slot < 0) {
            return 0;
        }

        float m00 = pose.m00();
        float m11 = pose.m11();
        float m20 = pose.m20();
        float m21 = pose.m21();
        float rx0 = Math.round((blit.x0() * m00 + m20) * scaleX);
        float ry0 = Math.round((blit.y0() * m11 + m21) * scaleY);
        float rx1 = Math.round((blit.x1() * m00 + m20) * scaleX);
        float ry1 = Math.round((blit.y1() * m11 + m21) * scaleY);
        int color = blit.color();
        return mgr.captureUiQuad(
                rx0, ry0, rx1, ry1,
                blit.u0(), blit.v0(), blit.u1(), blit.v1(),
                scMinX, scMinY, scMaxX, scMaxY,
                color, slot, 0, color) ? 1 : 0;
    }

    private int captureColoredRect(
            ColoredRectangleRenderState rect, GpuUiTextManager mgr,
            int rtWidth, int rtHeight, float scaleX, float scaleY) {
        if (rect.pipeline() != RenderPipelines.GUI) {
            return 0;
        }
        TextureSetup ts = rect.textureSetup();
        if (ts != null && ts.texure0() != null) {
            return 0;
        }
        Matrix3x2fc pose = rect.pose();
        if (pose == null || pose.m01() != 0.0f || pose.m10() != 0.0f
                || pose.m00() < 0.0f || pose.m11() < 0.0f) {
            return 0;
        }

        int scMinX = 0;
        int scMinY = 0;
        int scMaxX = rtWidth;
        int scMaxY = rtHeight;
        ScreenRectangle scissor = rect.scissorArea();
        if (scissor != null) {
            scMinX = Math.max(0, (int) Math.floor(scissor.left() * scaleX));
            scMinY = Math.max(0, (int) Math.floor(scissor.top() * scaleY));
            scMaxX = Math.min(rtWidth, (int) Math.ceil(scissor.right() * scaleX));
            scMaxY = Math.min(rtHeight, (int) Math.ceil(scissor.bottom() * scaleY));
            if (scMaxX <= scMinX || scMaxY <= scMinY) {
                return 2;
            }
        }

        float m00 = pose.m00();
        float m11 = pose.m11();
        float m20 = pose.m20();
        float m21 = pose.m21();
        float rx0 = Math.round((rect.x0() * m00 + m20) * scaleX);
        float ry0 = Math.round((rect.y0() * m11 + m21) * scaleY);
        float rx1 = Math.round((rect.x1() * m00 + m20) * scaleX);
        float ry1 = Math.round((rect.y1() * m11 + m21) * scaleY);
        int colTop = rect.col1();
        int colBottom = rect.col2();
        int flags = GpuUiTextManager.UI_FLAG_SOLID_NO_TEX
                | (colTop != colBottom ? GpuUiTextManager.UI_FLAG_VERTICAL_GRADIENT : 0);
        return mgr.captureUiQuad(
                rx0, ry0, rx1, ry1,
                0.0f, 0.0f, 0.0f, 0.0f,
                scMinX, scMinY, scMaxX, scMaxY,
                colTop, 0, flags, colBottom) ? 1 : 0;
    }

    private int captureGlyph(
            GlyphRenderState glyph, GpuUiTextManager mgr,
            int rtWidth, int rtHeight, float scaleX, float scaleY) {
        TextRenderable renderable = glyph.renderable();
        if (renderable == null || renderable.guiPipeline() != RenderPipelines.GUI_TEXT) {
            return 0;
        }
        GpuTextureView tv = renderable.textureView();
        if (!(tv instanceof Dx12GpuTextureView dx12Tv)) {
            return 0;
        }
        long handle = dx12Tv.handle();
        if (handle == 0L) {
            return 0;
        }
        Matrix3x2fc pose = glyph.pose();
        if (pose == null || pose.m01() != 0.0f || pose.m10() != 0.0f
                || pose.m00() < 0.0f || pose.m11() < 0.0f) {
            return 0;
        }

        int scMinX = 0;
        int scMinY = 0;
        int scMaxX = rtWidth;
        int scMaxY = rtHeight;
        ScreenRectangle scissor = glyph.scissorArea();
        if (scissor != null) {
            scMinX = Math.max(0, (int) Math.floor(scissor.left() * scaleX));
            scMinY = Math.max(0, (int) Math.floor(scissor.top() * scaleY));
            scMaxX = Math.min(rtWidth, (int) Math.ceil(scissor.right() * scaleX));
            scMaxY = Math.min(rtHeight, (int) Math.ceil(scissor.bottom() * scaleY));
            if (scMaxX <= scMinX || scMaxY <= scMinY) {
                return 2;
            }
        }

        GpuUiGlyphConsumer consumer = this.glyphConsumer;
        consumer.reset();
        // Fast diagonal+translation pose write (m01 == m10 == 0 verified above; tmpPose4f stays identity otherwise).
        this.tmpPose4f.m00(pose.m00()).m11(pose.m11()).m30(pose.m20()).m31(pose.m21());
        renderable.render(this.tmpPose4f, consumer, 15728880, true);
        if (!consumer.isAxisAlignedQuad()) {
            return 0;
        }
        int slot = resolveTexSlot(mgr, handle);
        if (slot < 0) {
            return 0;
        }
        float rx0 = Math.round(consumer.vx[0] * scaleX);
        float ry0 = Math.round(consumer.vy[0] * scaleY);
        float rx1 = Math.round(consumer.vx[2] * scaleX);
        float ry1 = Math.round(consumer.vy[2] * scaleY);
        int color = consumer.vc[0];
        return mgr.captureUiQuad(
                rx0, ry0, rx1, ry1,
                consumer.vu[0], consumer.vv[0], consumer.vu[2], consumer.vv[2],
                scMinX, scMinY, scMaxX, scMaxY,
                color, slot, 0, color) ? 1 : 0;
    }

    private int resolveTexSlot(GpuUiTextManager mgr, long texHandle) {
        long h = texHandle ^ (texHandle >>> 16) ^ (texHandle >>> 32);
        int idx = ((int) h) & TEX_CACHE_MASK;
        if (this.texCacheHandles[idx] == texHandle) {
            int cached = this.texCacheSlots[idx];
            if (cached >= 0) {
                return cached;
            }
        }
        int slot = mgr.registerUiTex(texHandle);
        if (slot >= 0) {
            this.texCacheHandles[idx] = texHandle;
            this.texCacheSlots[idx] = slot;
        }
        return slot;
    }
}
