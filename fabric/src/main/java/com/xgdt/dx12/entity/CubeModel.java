package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.RenderThreadFast;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Shared-corner representation for {@code ModelPart.Cube} (VulkanMod port).
 *
 * <p>A standard 6-face cuboid has 24 face vertices across 6 quads, but only 8 unique
 * corner positions. Transforming each unique corner once per {@code compile} call cuts
 * {@link Matrix4f#transformPosition(float, float, float, Vector3f)} calls by 3x while
 * producing bit-for-bit identical vertex positions.
 *
 * <p>This class intentionally has no Minecraft imports so its deduplication and transform
 * math can be unit-tested directly without bootstrapping the game.
 */
public final class CubeModel {

    private static final int DEFAULT_CORNER_CAPACITY = 8;

    private final float[] cornerPos;
    private final int cornerCount;
    private final int[] polyOffsets;
    private final int[] polyCornerIndices;

    private static final Scratch RENDER_SCRATCH = new Scratch();
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private CubeModel(float[] cornerPos, int cornerCount, int[] polyOffsets, int[] polyCornerIndices) {
        this.cornerPos = cornerPos;
        this.cornerCount = cornerCount;
        this.polyOffsets = polyOffsets;
        this.polyCornerIndices = polyCornerIndices;
    }

    /**
     * Builds a {@code CubeModel} by deduplicating face vertex positions using exact IEEE-754
     * bit equality ({@link Float#floatToRawIntBits(float)}).
     *
     * @param facePositions flat {@code (x, y, z)} array of length {@code totalVertices * 3}
     * @param polyOffsets   prefix-sum offsets of length {@code polyCount + 1}
     */
    public static CubeModel fromFaceVertices(float[] facePositions, int[] polyOffsets) {
        int totalVertices = facePositions.length / 3;
        int[] indices = new int[totalVertices];

        // Most cubes have <= 8 unique corners; grow only if a custom cube has more.
        float[] corners = new float[DEFAULT_CORNER_CAPACITY * 3];
        int uniqueCount = 0;

        for (int v = 0; v < totalVertices; v++) {
            int vb = v * 3;
            float x = facePositions[vb];
            float y = facePositions[vb + 1];
            float z = facePositions[vb + 2];
            int xb = Float.floatToRawIntBits(x);
            int yb = Float.floatToRawIntBits(y);
            int zb = Float.floatToRawIntBits(z);

            int match = -1;
            for (int c = 0; c < uniqueCount; c++) {
                int cb = c * 3;
                if (Float.floatToRawIntBits(corners[cb]) == xb
                    && Float.floatToRawIntBits(corners[cb + 1]) == yb
                    && Float.floatToRawIntBits(corners[cb + 2]) == zb) {
                    match = c;
                    break;
                }
            }

            if (match < 0) {
                int needed = (uniqueCount + 1) * 3;
                if (needed > corners.length) {
                    float[] grown = new float[corners.length * 2];
                    System.arraycopy(corners, 0, grown, 0, uniqueCount * 3);
                    corners = grown;
                }
                int cb = uniqueCount * 3;
                corners[cb] = x;
                corners[cb + 1] = y;
                corners[cb + 2] = z;
                match = uniqueCount++;
            }

            indices[v] = match;
        }

        int finalLen = uniqueCount * 3;
        if (corners.length != finalLen) {
            float[] trimmed = new float[finalLen];
            System.arraycopy(corners, 0, trimmed, 0, finalLen);
            corners = trimmed;
        }

        return new CubeModel(corners, uniqueCount, polyOffsets.clone(), indices);
    }

    /**
     * Transforms all unique corners by {@code pose} into {@code outPositions}.
     */
    public void transformCorners(Matrix4f pose, float[] outPositions, Vector3f scratch) {
        for (int c = 0; c < this.cornerCount; c++) {
            int b = c * 3;
            pose.transformPosition(this.cornerPos[b], this.cornerPos[b + 1], this.cornerPos[b + 2], scratch);
            outPositions[b] = scratch.x;
            outPositions[b + 1] = scratch.y;
            outPositions[b + 2] = scratch.z;
        }
    }

    public Scratch acquireScratch() {
        Scratch s = RenderThreadFast.isRenderThread() ? RENDER_SCRATCH : SCRATCH.get();
        s.ensureCapacity(this.cornerCount);
        return s;
    }

    public int cornerCount() {
        return this.cornerCount;
    }

    public int polyCount() {
        return this.polyOffsets.length - 1;
    }

    public int totalFaceVertices() {
        return this.polyCornerIndices.length;
    }

    public int polyOffset(int polyIndex) {
        return this.polyOffsets[polyIndex];
    }

    public int cornerIndex(int flatVertexIndex) {
        return this.polyCornerIndices[flatVertexIndex];
    }

    public float cornerX(int cornerIndex) {
        return this.cornerPos[cornerIndex * 3];
    }

    public float cornerY(int cornerIndex) {
        return this.cornerPos[cornerIndex * 3 + 1];
    }

    public float cornerZ(int cornerIndex) {
        return this.cornerPos[cornerIndex * 3 + 2];
    }

    /**
     * Thread-local reusable buffer to avoid per-compile allocations.
     */
    public static final class Scratch {
        public float[] transformed = new float[DEFAULT_CORNER_CAPACITY * 3];
        public final Vector3f vec = new Vector3f();

        void ensureCapacity(int cornerCount) {
            int needed = cornerCount * 3;
            if (this.transformed.length < needed) {
                this.transformed = new float[needed];
            }
        }
    }
}
