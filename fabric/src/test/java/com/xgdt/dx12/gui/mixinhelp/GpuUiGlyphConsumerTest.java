package com.xgdt.dx12.gui.mixinhelp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GpuUiGlyphConsumerTest {

    private static void emitQuad(
            GpuUiGlyphConsumer c,
            float x0, float y0, float x1, float y1,
            float x2, float y2, float x3, float y3,
            int c0, int c1, int c2, int c3) {
        c.addVertex(x0, y0, 0.0f).setUv(0.0f, 0.0f).setColor(c0);
        c.addVertex(x1, y1, 0.0f).setUv(0.0f, 1.0f).setColor(c1);
        c.addVertex(x2, y2, 0.0f).setUv(1.0f, 1.0f).setColor(c2);
        c.addVertex(x3, y3, 0.0f).setUv(1.0f, 0.0f).setColor(c3);
    }

    @Test
    void acceptsAxisAlignedUniformColorQuad() {
        GpuUiGlyphConsumer c = new GpuUiGlyphConsumer();
        c.reset();
        emitQuad(c,
                10, 20, 10, 28,
                16, 28, 16, 20,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF);
        assertTrue(c.isAxisAlignedQuad());
        assertEquals(10.0f, c.vx[0]);
        assertEquals(16.0f, c.vx[2]);
    }

    @Test
    void rejectsItalicShearedGlyph() {
        GpuUiGlyphConsumer c = new GpuUiGlyphConsumer();
        c.reset();
        // Top vertices shifted right by 1px (italic shear)
        emitQuad(c,
                11, 20, 10, 28,
                16, 28, 17, 20,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF);
        assertFalse(c.isAxisAlignedQuad());
    }

    @Test
    void rejectsRotatedGlyph() {
        GpuUiGlyphConsumer c = new GpuUiGlyphConsumer();
        c.reset();
        emitQuad(c,
                10, 21, 11, 29,
                17, 28, 16, 20,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF);
        assertFalse(c.isAxisAlignedQuad());
    }

    @Test
    void rejectsNonUniformVertexColor() {
        GpuUiGlyphConsumer c = new GpuUiGlyphConsumer();
        c.reset();
        emitQuad(c,
                10, 20, 10, 28,
                16, 28, 16, 20,
                0xFFFFFFFF, 0xFFFF0000, 0xFFFFFFFF, 0xFFFFFFFF);
        assertFalse(c.isAxisAlignedQuad());
    }

    @Test
    void rejectsIncompleteAndOverflowQuadsAndResetsCleanly() {
        GpuUiGlyphConsumer c = new GpuUiGlyphConsumer();
        c.reset();
        c.addVertex(0, 0, 0);
        c.addVertex(0, 8, 0);
        assertFalse(c.isAxisAlignedQuad());

        c.reset();
        emitQuad(c,
                0, 0, 0, 8,
                8, 8, 8, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF);
        c.addVertex(10, 10, 0);
        assertFalse(c.isAxisAlignedQuad());

        c.reset();
        emitQuad(c,
                0, 0, 0, 8,
                8, 8, 8, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF);
        assertTrue(c.isAxisAlignedQuad());
    }

    @Test
    void rejectsNaNCoordinates() {
        GpuUiGlyphConsumer c = new GpuUiGlyphConsumer();
        c.reset();
        emitQuad(c,
                Float.NaN, 20, Float.NaN, 28,
                16, 28, 16, 20,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF);
        assertFalse(c.isAxisAlignedQuad());
    }
}
