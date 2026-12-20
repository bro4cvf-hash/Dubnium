package com.xgdt.dx12.dx12;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OutlineScissorTest {

    private static final int FB_W = 1280;
    private static final int FB_H = 720;

    @Test
    void projectsCenteredBoxWithMargin() {
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70.0), (float) FB_W / FB_H, 0.05f, 100.0f);
        // Box centered in front of camera at z = -10.
        OutlineScissor.Rect rect = OutlineScissor.projectAabb(
            proj,
            -1.0, -1.0, -11.0,
             1.0,  1.0,  -9.0,
            FB_W, FB_H
        );
        assertNotNull(rect);
        assertFalse(rect.isEmpty());
        // Symmetric around screen center.
        int centerX = (rect.minX() + rect.maxX()) / 2;
        int centerY = (rect.minY() + rect.maxY()) / 2;
        assertTrue(Math.abs(centerX - FB_W / 2) <= 2, "expected centered X, got " + centerX);
        assertTrue(Math.abs(centerY - FB_H / 2) <= 2, "expected centered Y, got " + centerY);
        assertTrue(rect.width() < FB_W / 2, "expected tightened width, got " + rect.width());
        assertTrue(rect.height() < FB_H / 2, "expected tightened height, got " + rect.height());

        // Compare exact margin expansion with orthographic projection.
        Matrix4f ortho = new Matrix4f().setOrtho(0.0f, FB_W, 0.0f, FB_H, -10.0f, 10.0f);
        OutlineScissor.Rect orthoRect = OutlineScissor.projectAabb(
            ortho,
            100.0, 200.0, -1.0,
            300.0, 400.0,  1.0,
            FB_W, FB_H
        );
        assertNotNull(orthoRect);
        assertEquals(100 - OutlineScissor.MARGIN, orthoRect.minX());
        assertEquals(200 - OutlineScissor.MARGIN, orthoRect.minY());
        assertTrue(Math.abs(orthoRect.maxX() - (300 + OutlineScissor.MARGIN)) <= 1);
        assertTrue(Math.abs(orthoRect.maxY() - (400 + OutlineScissor.MARGIN)) <= 1);
    }

    @Test
    void clampsToFramebufferBounds() {
        Matrix4f ortho = new Matrix4f().setOrtho(0.0f, FB_W, 0.0f, FB_H, -10.0f, 10.0f);
        OutlineScissor.Rect rect = OutlineScissor.projectAabb(
            ortho,
            -50.0, -20.0, -1.0,
             40.0,  30.0,  1.0,
            FB_W, FB_H
        );
        assertNotNull(rect);
        assertEquals(0, rect.minX());
        assertEquals(0, rect.minY());
        assertTrue(Math.abs(rect.maxX() - (40 + OutlineScissor.MARGIN)) <= 1);
        assertTrue(Math.abs(rect.maxY() - (30 + OutlineScissor.MARGIN)) <= 1);
    }

    @Test
    void returnsEmptyWhenCompletelyOffScreenAfterMargin() {
        Matrix4f ortho = new Matrix4f().setOrtho(0.0f, FB_W, 0.0f, FB_H, -10.0f, 10.0f);
        OutlineScissor.Rect offLeft = OutlineScissor.projectAabb(
            ortho,
            -100.0, 100.0, -1.0,
             -20.0, 200.0,  1.0,
            FB_W, FB_H
        );
        assertNotNull(offLeft);
        assertTrue(offLeft.isEmpty());

        // Edge halo: 5 px outside left edge should still include 3 px after MARGIN=8.
        OutlineScissor.Rect halo = OutlineScissor.projectAabb(
            ortho,
            -20.0, 100.0, -1.0,
             -5.0, 200.0,  1.0,
            FB_W, FB_H
        );
        assertNotNull(halo);
        assertFalse(halo.isEmpty());
        assertEquals(0, halo.minX());
        assertEquals(3, halo.maxX());
    }

    @Test
    void fallsOpenToFullScreenWhenBehindCameraOrStraddlingNearPlane() {
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70.0), (float) FB_W / FB_H, 0.05f, 100.0f);

        // Completely behind camera (positive Z in OpenGL view space).
        assertNull(OutlineScissor.projectAabb(proj, -1, -1, 5, 1, 1, 10, FB_W, FB_H));

        // Straddling the near plane (some corners clip.w <= MIN_CLIP_W, some > MIN_CLIP_W).
        assertNull(OutlineScissor.projectAabb(proj, -1, -1, -5, 1, 1, 2, FB_W, FB_H));

        // Right at MIN_CLIP_W boundary.
        assertNull(OutlineScissor.projectAabb(proj, -1, -1, -5, 1, 1, -OutlineScissor.MIN_CLIP_W, FB_W, FB_H));
    }

    @Test
    void emptySetSkipsAndUnionCombinesVisibleBoxes() {
        Matrix4f ortho = new Matrix4f().setOrtho(0.0f, FB_W, 0.0f, FB_H, -10.0f, 10.0f);

        OutlineScissor.Rect empty = OutlineScissor.computeUnionRect(ortho, new double[0], 0, FB_W, FB_H);
        assertNotNull(empty);
        assertTrue(empty.isEmpty());

        double[] twoBoxes = {
            100, 100, -1, 150, 150, 1,
            300, 250, -1, 360, 320, 1
        };
        OutlineScissor.Rect union = OutlineScissor.computeUnionRect(ortho, twoBoxes, 2, FB_W, FB_H);
        assertNotNull(union);
        assertEquals(100 - OutlineScissor.MARGIN, union.minX());
        assertEquals(100 - OutlineScissor.MARGIN, union.minY());
        assertTrue(Math.abs(union.maxX() - (360 + OutlineScissor.MARGIN)) <= 1);
        assertTrue(Math.abs(union.maxY() - (320 + OutlineScissor.MARGIN)) <= 1);
    }

    @Test
    void validatesVanillaOutlinePassAndShaderIds() {
        assertTrue(OutlineScissor.isVanillaOutlinePass("minecraft:entity_outline/0", "minecraft:post/entity_sobel"));
        assertTrue(OutlineScissor.isVanillaOutlinePass("minecraft:entity_outline/1", "minecraft:post/entity_outline_box_blur"));
        assertTrue(OutlineScissor.isVanillaOutlinePass("minecraft:entity_outline/3", "minecraft:post/blit"));
        assertFalse(OutlineScissor.isVanillaOutlinePass("minecraft:entity_outline/0", "custom:post/outline_glow"));
        assertFalse(OutlineScissor.isVanillaOutlinePass("minecraft:transparency/0", "minecraft:post/blit"));
    }
}
