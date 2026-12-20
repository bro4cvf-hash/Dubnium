package com.xgdt.dx12.particle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx12.particle.ParticleExtractGuard.MethodSig;
import org.junit.jupiter.api.Test;

/**
 * Pure JUnit 5 unit tests for {@link ParticleExtractGuard#hasOverride} using synthetic classes
 * (no Minecraft bootstrap required).
 */
class ParticleExtractGuardTest {

    private static final class DummyState {}

    private static final class DummyCamera {}

    private static final class DummyQuat {}

    private static final MethodSig[] GUARDED = new MethodSig[] {
        new MethodSig("extract", DummyState.class, DummyCamera.class, float.class),
        new MethodSig("extractRotatedQuad", DummyState.class, DummyCamera.class, DummyQuat.class, float.class),
        new MethodSig("extractRotatedQuad", DummyState.class, DummyQuat.class, float.class, float.class, float.class, float.class),
    };

    static class BaseQuad {
        public void extract(DummyState state, DummyCamera camera, float partialTick) {}

        protected void extractRotatedQuad(DummyState state, DummyCamera camera, DummyQuat q, float partialTick) {}

        protected void extractRotatedQuad(DummyState state, DummyQuat q, float x, float y, float z, float partialTick) {}

        public void tick() {}
    }

    static class SafeSub extends BaseQuad {}

    static class UnrelatedOverrideSub extends BaseQuad {
        @Override
        public void tick() {}
    }

    static class ExtractOverrideSub extends BaseQuad {
        @Override
        public void extract(DummyState state, DummyCamera camera, float partialTick) {}
    }

    static class RotatedCamOverrideSub extends BaseQuad {
        @Override
        protected void extractRotatedQuad(DummyState state, DummyCamera camera, DummyQuat q, float partialTick) {}
    }

    static class RotatedPosOverrideSub extends BaseQuad {
        @Override
        protected void extractRotatedQuad(DummyState state, DummyQuat q, float x, float y, float z, float partialTick) {}
    }

    static class DeepInheritedOverrideSub extends ExtractOverrideSub {}

    @Test
    void baseClassIsSafe() {
        assertFalse(ParticleExtractGuard.hasOverride(BaseQuad.class, BaseQuad.class, GUARDED));
    }

    @Test
    void subclassOverridingNothingIsSafe() {
        assertFalse(ParticleExtractGuard.hasOverride(SafeSub.class, BaseQuad.class, GUARDED));
    }

    @Test
    void subclassOverridingUnrelatedMethodIsSafe() {
        assertFalse(ParticleExtractGuard.hasOverride(UnrelatedOverrideSub.class, BaseQuad.class, GUARDED));
    }

    @Test
    void subclassOverridingExtractIsRejected() {
        assertTrue(ParticleExtractGuard.hasOverride(ExtractOverrideSub.class, BaseQuad.class, GUARDED));
    }

    @Test
    void subclassOverridingExtractRotatedQuadCameraIsRejected() {
        assertTrue(ParticleExtractGuard.hasOverride(RotatedCamOverrideSub.class, BaseQuad.class, GUARDED));
    }

    @Test
    void subclassOverridingExtractRotatedQuadPosIsRejected() {
        assertTrue(ParticleExtractGuard.hasOverride(RotatedPosOverrideSub.class, BaseQuad.class, GUARDED));
    }

    @Test
    void deepSubclassInheritingOverrideIsRejected() {
        assertTrue(ParticleExtractGuard.hasOverride(DeepInheritedOverrideSub.class, BaseQuad.class, GUARDED));
    }

    @Test
    void nullOrUnrelatedClassConservativelyRejected() {
        assertTrue(ParticleExtractGuard.hasOverride(null, BaseQuad.class, GUARDED));
        assertTrue(ParticleExtractGuard.hasOverride(Object.class, BaseQuad.class, GUARDED));
    }
}
