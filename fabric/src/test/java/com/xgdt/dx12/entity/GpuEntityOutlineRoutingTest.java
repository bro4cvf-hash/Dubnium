package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class GpuEntityOutlineRoutingTest {

    @Test
    void outlinePassConstantsMatchContract() {
        assertEquals(6, GpuEntityPassRouter.PASS_OUTLINE_NO_CULL);
        assertEquals(7, GpuEntityPassRouter.PASS_COUNT);
        assertEquals(1 << 8, GpuEntityPassRouter.FLAG_OUTLINE);
    }

    @Test
    void outlineFlagTakesPrecedenceOverAllOtherFlags() {
        int allOther = GpuEntityPassRouter.FLAG_CUTOUT_DISCARD
                | GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL
                | GpuEntityPassRouter.FLAG_EMISSIVE
                | GpuEntityPassRouter.FLAG_TRANSLUCENT
                | GpuEntityPassRouter.FLAG_SPRITE_UV
                | GpuEntityPassRouter.FLAG_DEPTH_BIAS
                | GpuEntityPassRouter.FLAG_GLINT
                | GpuEntityPassRouter.FLAG_ARMOR_GLINT;

        assertEquals(
                GpuEntityPassRouter.PASS_OUTLINE_NO_CULL,
                GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_OUTLINE, false));
        assertEquals(
                GpuEntityPassRouter.PASS_OUTLINE_NO_CULL,
                GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_OUTLINE, true));
        assertEquals(
                GpuEntityPassRouter.PASS_OUTLINE_NO_CULL,
                GpuEntityPassRouter.resolvePass(
                        GpuEntityPassRouter.FLAG_OUTLINE | allOther, false));
        assertEquals(
                GpuEntityPassRouter.PASS_OUTLINE_NO_CULL,
                GpuEntityPassRouter.resolvePass(
                        GpuEntityPassRouter.FLAG_OUTLINE | allOther, true));
    }

    @Test
    void nonOutlineFlagsKeepExistingRouting() {
        assertEquals(
                GpuEntityPassRouter.PASS_GLINT,
                GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_GLINT, true));
        assertEquals(
                GpuEntityPassRouter.PASS_DECAL,
                GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_DEPTH_BIAS, true));
        assertEquals(
                GpuEntityPassRouter.PASS_TRANSLUCENT,
                GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_TRANSLUCENT, true));
        assertEquals(
                GpuEntityPassRouter.PASS_CUTOUT_CULL,
                GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_CUTOUT_DISCARD, true));
        assertEquals(
                GpuEntityPassRouter.PASS_CUTOUT,
                GpuEntityPassRouter.resolvePass(
                        GpuEntityPassRouter.FLAG_CUTOUT_DISCARD
                                | GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL,
                        true));
        assertEquals(
                GpuEntityPassRouter.PASS_SOLID,
                GpuEntityPassRouter.resolvePass(0, true));
    }
}
