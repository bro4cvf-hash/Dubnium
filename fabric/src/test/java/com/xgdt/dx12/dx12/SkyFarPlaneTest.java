package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SkyFarPlaneTest {

    private static final String SKY_VSH = """
            void main() {
                gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                sphericalVertexDistance = fog_spherical_distance(Position);
            }
            """;

    @Test
    void patchesZeroToOneDepthToZero() {
        String patched = SkyFarPlane.patchVertexShader(SKY_VSH, true);
        assertTrue(patched.contains("gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);"));
        assertTrue(patched.contains("    " + SkyFarPlane.CLAMP_ZERO_TO_ONE));
        assertFalse(patched.contains("-gl_Position.w"));
    }

    @Test
    void patchesNegativeOneToOneDepthToNegW() {
        String patched = SkyFarPlane.patchVertexShader(SKY_VSH, false);
        assertTrue(patched.contains("gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);"));
        assertTrue(patched.contains("    " + SkyFarPlane.CLAMP_NEG_ONE_TO_ONE));
        assertFalse(patched.contains("gl_Position.z = 0.0;"));
    }

    @Test
    void patchingIsIdempotentForBothDepthModes() {
        String onceZero = SkyFarPlane.patchVertexShader(SKY_VSH, true);
        String twiceZero = SkyFarPlane.patchVertexShader(onceZero, true);
        assertEquals(onceZero, twiceZero);

        String onceNeg = SkyFarPlane.patchVertexShader(SKY_VSH, false);
        String twiceNeg = SkyFarPlane.patchVertexShader(onceNeg, false);
        assertEquals(onceNeg, twiceNeg);

        // Cross-mode second pass is also a no-op once the marker is present.
        assertEquals(onceZero, SkyFarPlane.patchVertexShader(onceZero, false));
    }

    @Test
    void patchesAllAssignmentsAndPreservesIndentation() {
        String multi = """
                void main() {
                    if (flag) {
                        gl_Position = a;
                    } else {
                        gl_Position = b;
                    }
                }
                """;
        String patched = SkyFarPlane.patchVertexShader(multi, true);
        int count = patched.split(SkyFarPlane.MARKER, -1).length - 1;
        assertEquals(2, count);
        assertTrue(patched.contains("        " + SkyFarPlane.CLAMP_ZERO_TO_ONE));
    }

    @Test
    void fallsBackSafelyWhenNoGlPositionOrBlank() {
        assertNull(SkyFarPlane.patchVertexShader(null, true));
        assertEquals("", SkyFarPlane.patchVertexShader("", true));
        assertEquals("   \n\t", SkyFarPlane.patchVertexShader("   \n\t", false));

        String noAssign = "void main() { vec4 tmp = vec4(1.0); }";
        assertEquals(noAssign, SkyFarPlane.patchVertexShader(noAssign, true));
        assertEquals(noAssign, SkyFarPlane.patchVertexShader(noAssign, false));
    }

    @Test
    void depthStateMatchesReverseZReadOnly() {
        DepthStencilState original = new DepthStencilState(CompareOp.ALWAYS_PASS, true);
        DepthStencilState patched = SkyFarPlane.patchDepthStencilState(original);
        assertEquals(CompareOp.GREATER_THAN_OR_EQUAL, patched.depthTest());
        assertFalse(patched.writeDepth());
        assertSame(SkyFarPlane.DEFERRED_DEPTH_STATE, patched);
    }

    @Test
    void recognizesOnlyVanillaSkyPipelines() {
        assertTrue(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/sky"));
        assertTrue(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/end_sky"));
        assertTrue(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/sunrise_sunset"));
        assertTrue(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/stars"));
        assertTrue(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/celestial"));
        assertTrue(SkyFarPlane.isSkyPipelineLocation("pipeline/sky"));

        assertFalse(SkyFarPlane.isSkyPipelineLocation("custom:pipeline/sky"));
        assertFalse(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/solid"));
        assertFalse(SkyFarPlane.isSkyPipelineLocation("minecraft:pipeline/sky_extra"));
        assertFalse(SkyFarPlane.isSkyPipelineLocation("minecraft2:pipeline/sky"));
        assertFalse(SkyFarPlane.isSkyPipelineLocation("   "));
        assertFalse(SkyFarPlane.isSkyPipelineLocation(null));
        assertFalse(SkyFarPlane.isSkyPipelineLocation(""));
    }

    @Test
    void pipelineKeyDistinguishesModesAndLocations() {
        Identifier sky = Identifier.withDefaultNamespace("pipeline/sky");
        Identifier stars = Identifier.withDefaultNamespace("pipeline/stars");

        SkyFarPlane.PipelineKey k1 = new SkyFarPlane.PipelineKey(sky, true, true);
        SkyFarPlane.PipelineKey k2 = new SkyFarPlane.PipelineKey(sky, true, true);
        SkyFarPlane.PipelineKey k3 = new SkyFarPlane.PipelineKey(sky, false, true);
        SkyFarPlane.PipelineKey k4 = new SkyFarPlane.PipelineKey(sky, true, false);
        SkyFarPlane.PipelineKey k5 = new SkyFarPlane.PipelineKey(stars, true, true);

        assertEquals(k1, k2);
        assertEquals(k1.hashCode(), k2.hashCode());
        assertNotEquals(k1, k3);
        assertNotEquals(k1, k4);
        assertNotEquals(k1, k5);
    }

    @Test
    void markPipelinePatchWiredReflectsBackendState() {
        boolean prev = SkyFarPlane.isPipelinePatchWired();
        try {
            SkyFarPlane.markPipelinePatchWired(true);
            assertTrue(SkyFarPlane.isPipelinePatchWired());
            SkyFarPlane.markPipelinePatchWired(false);
            assertFalse(SkyFarPlane.isPipelinePatchWired());
        } finally {
            SkyFarPlane.markPipelinePatchWired(prev);
        }
    }

    @Test
    void shouldUseDeferredPipelineRejectsFlipYAndInactivePass() {
        boolean prevActive = SkyFarPlane.isSkyPassActive();
        try {
            SkyFarPlane.setSkyPassActive(false);
            assertFalse(SkyFarPlane.shouldUseDeferredPipeline(null, false));
            assertFalse(SkyFarPlane.shouldUseDeferredPipeline(null, true));

            SkyFarPlane.setSkyPassActive(true);
            assertFalse(SkyFarPlane.shouldUseDeferredPipeline(null, false));
            assertFalse(SkyFarPlane.shouldUseDeferredPipeline(null, true));
        } finally {
            SkyFarPlane.setSkyPassActive(prevActive);
        }
    }
}
