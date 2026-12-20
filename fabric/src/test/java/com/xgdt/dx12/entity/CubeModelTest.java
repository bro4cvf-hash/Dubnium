package com.xgdt.dx12.entity;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CubeModelTest {

    private static float[] buildBoxFacePositions(float x0, float y0, float z0, float x1, float y1, float z1, boolean mirror) {
        if (mirror) {
            float tmp = x1;
            x1 = x0;
            x0 = tmp;
        }
        // Matches ModelPart.Cube.<init> corner order (divided by 16.0F for world coordinates)
        float[] v0 = {x0 / 16.0f, y0 / 16.0f, z0 / 16.0f};
        float[] v1 = {x1 / 16.0f, y0 / 16.0f, z0 / 16.0f};
        float[] v2 = {x1 / 16.0f, y1 / 16.0f, z0 / 16.0f};
        float[] v3 = {x0 / 16.0f, y1 / 16.0f, z0 / 16.0f};
        float[] v4 = {x0 / 16.0f, y0 / 16.0f, z1 / 16.0f};
        float[] v5 = {x1 / 16.0f, y0 / 16.0f, z1 / 16.0f};
        float[] v6 = {x1 / 16.0f, y1 / 16.0f, z1 / 16.0f};
        float[] v7 = {x0 / 16.0f, y1 / 16.0f, z1 / 16.0f};

        // 6 faces matching DOWN, UP, WEST, NORTH, EAST, SOUTH in ModelPart.Cube.<init>
        float[] out = new float[24 * 3];
        int o = 0;
        for (int f = 0; f < 6; f++) {
            float[][] quad = switch (f) {
                case 0 -> new float[][]{v5, v4, v0, v1};
                case 1 -> new float[][]{v2, v3, v7, v6};
                case 2 -> new float[][]{v0, v4, v7, v3};
                case 3 -> new float[][]{v1, v0, v3, v2};
                case 4 -> new float[][]{v5, v1, v2, v6};
                default -> new float[][]{v4, v5, v6, v7};
            };
            for (float[] v : quad) {
                out[o++] = v[0];
                out[o++] = v[1];
                out[o++] = v[2];
            }
        }
        return out;
    }

    private static int[] sixQuadOffsets() {
        return new int[]{0, 4, 8, 12, 16, 20, 24};
    }

    private static void assertBitIdenticalTransform(CubeModel model, float[] facePositions, Matrix4f pose) {
        CubeModel.Scratch scratch = model.acquireScratch();
        model.transformCorners(pose, scratch.transformed, scratch.vec);

        Vector3f expected = new Vector3f();
        for (int p = 0; p < model.polyCount(); p++) {
            int start = model.polyOffset(p);
            int end = model.polyOffset(p + 1);
            for (int v = start; v < end; v++) {
                int fb = v * 3;
                pose.transformPosition(facePositions[fb], facePositions[fb + 1], facePositions[fb + 2], expected);

                int cb = model.cornerIndex(v) * 3;
                assertEquals(
                    Float.floatToRawIntBits(expected.x),
                    Float.floatToRawIntBits(scratch.transformed[cb]),
                    "x mismatch at face vertex " + v
                );
                assertEquals(
                    Float.floatToRawIntBits(expected.y),
                    Float.floatToRawIntBits(scratch.transformed[cb + 1]),
                    "y mismatch at face vertex " + v
                );
                assertEquals(
                    Float.floatToRawIntBits(expected.z),
                    Float.floatToRawIntBits(scratch.transformed[cb + 2]),
                    "z mismatch at face vertex " + v
                );
            }
        }
    }

    @Test
    void standardCubeDeduplicatesToEightCornersAndMatchesBitForBit() {
        float[] facePositions = buildBoxFacePositions(-4.0f, -8.0f, -2.0f, 4.0f, 8.0f, 2.0f, false);
        CubeModel model = CubeModel.fromFaceVertices(facePositions, sixQuadOffsets());

        assertEquals(8, model.cornerCount());
        assertEquals(6, model.polyCount());
        assertEquals(24, model.totalFaceVertices());

        Matrix4f identity = new Matrix4f();
        Matrix4f translated = new Matrix4f().translate(12.375f, -4.125f, 99.5f);
        Matrix4f rotatedScaled = new Matrix4f()
            .translate(3.2f, 1.5f, -7.8f)
            .rotateXYZ(0.37f, -1.21f, 2.05f)
            .scale(0.9375f, 1.125f, 0.5f);
        Matrix4f perspectiveLike = new Matrix4f()
            .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f)
            .rotateY(0.75f)
            .translate(-1.25f, 0.5f, -4.0f);

        assertBitIdenticalTransform(model, facePositions, identity);
        assertBitIdenticalTransform(model, facePositions, translated);
        assertBitIdenticalTransform(model, facePositions, rotatedScaled);
        assertBitIdenticalTransform(model, facePositions, perspectiveLike);
    }

    @Test
    void mirroredCubeMatchesBitForBit() {
        float[] facePositions = buildBoxFacePositions(-3.5f, 0.0f, -1.5f, 5.25f, 12.0f, 3.75f, true);
        CubeModel model = CubeModel.fromFaceVertices(facePositions, sixQuadOffsets());

        assertEquals(8, model.cornerCount());
        assertEquals(24, model.totalFaceVertices());

        Matrix4f pose = new Matrix4f()
            .translate(-2.5f, 4.0f, 1.75f)
            .rotateYXZ(1.1f, -0.45f, 0.3f)
            .scale(1.0625f, 0.875f, 1.25f);
        assertBitIdenticalTransform(model, facePositions, pose);
    }

    @Test
    void partialCubeAndSignedZeroArePreserved() {
        // 2 faces sharing 2 edge vertices, plus distinct +0.0f vs -0.0f z coordinates.
        float[] facePositions = {
            0.0f, 0.0f,  0.0f,
            1.0f, 0.0f,  0.0f,
            1.0f, 1.0f,  0.0f,
            0.0f, 1.0f,  0.0f,

            0.0f, 0.0f, -0.0f,
            1.0f, 0.0f,  0.0f,
            1.0f, 1.0f,  0.0f,
            0.0f, 1.0f, -0.0f
        };
        int[] offsets = {0, 4, 8};
        CubeModel model = CubeModel.fromFaceVertices(facePositions, offsets);

        // 4 corners with +0.0f and 2 distinct corners with -0.0f = 6 unique corners
        assertEquals(6, model.cornerCount());
        assertEquals(8, model.totalFaceVertices());

        Matrix4f pose = new Matrix4f().scale(2.0f, 3.0f, 4.0f);
        assertBitIdenticalTransform(model, facePositions, pose);
    }
}
