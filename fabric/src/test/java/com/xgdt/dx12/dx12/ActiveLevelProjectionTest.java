package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ActiveLevelProjectionTest {

    @AfterEach
    void tearDown() {
        ActiveLevelProjection.clear();
    }

    @Test
    void setAndClearToggleActiveState() {
        assertFalse(ActiveLevelProjection.isActive());

        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);
        ActiveLevelProjection.set(proj);
        assertTrue(ActiveLevelProjection.isActive());

        ActiveLevelProjection.clear();
        assertFalse(ActiveLevelProjection.isActive());

        ActiveLevelProjection.set(proj);
        assertTrue(ActiveLevelProjection.isActive());
        ActiveLevelProjection.set(null);
        assertFalse(ActiveLevelProjection.isActive());
    }

    @Test
    void computeViewProjComposesTiltedProjectionAndViewRotation() {
        // Simulate projectionMatrix * bobHurt (Z-rotation)
        Matrix4f baseProj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);
        Matrix4f hurtRoll = new Matrix4f().rotateZ((float) Math.toRadians(14.0));
        Matrix4f tiltedProj = new Matrix4f(baseProj).mul(hurtRoll);

        Matrix4f viewRot = new Matrix4f().rotateX((float) Math.toRadians(20.0)).rotateY((float) Math.toRadians(-35.0));

        Matrix4f expected = new Matrix4f(tiltedProj).mul(viewRot);
        Matrix4f actual = new Matrix4f();
        ActiveLevelProjection.computeViewProj(tiltedProj, viewRot, actual);

        assertEquals(expected, actual);
    }

    @Test
    void setCopiesMatrixWithoutAliasingCaller() {
        Matrix4f caller = new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);
        Matrix4f expectedProj = new Matrix4f(caller);
        ActiveLevelProjection.set(caller);

        // Mutate caller matrix after set()
        caller.identity();

        assertTrue(ActiveLevelProjection.isActive());
        Matrix4f stored = new Matrix4f();
        assertTrue(ActiveLevelProjection.get(stored));
        assertEquals(expectedProj, stored);
    }
}
